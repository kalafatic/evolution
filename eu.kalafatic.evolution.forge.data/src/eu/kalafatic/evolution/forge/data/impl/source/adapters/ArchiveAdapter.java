package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Safe, resource-aware archive adapter for ZIP, TAR, TAR.GZ/TGZ and GZIP.
 *
 * <p>Security: entries are written only inside a private temporary directory (path traversal
 * and absolute paths rejected), duplicate entry names are processed once, and configurable
 * limits bound entry count, per-entry expanded size and total expanded bytes (zip-bomb
 * protection). Nothing is written to the user's filesystem outside the temp sandbox, and the
 * sandbox is deleted after conversion. Extracted regular files are delegated to the
 * registered format adapters (nested archives allowed up to a bounded depth).</p>
 */
public class ArchiveAdapter implements StreamingDatasetSourceAdapter {

    private final SourceAdapterRegistry registry;
    private static final ThreadLocal<Integer> NESTING = ThreadLocal.withInitial(() -> 0);

    private static final int MAX_ENTRIES = Integer.getInteger("evolution.dataset.archive.maxEntries", 10000);
    private static final long MAX_ENTRY_BYTES = Long.getLong("evolution.dataset.archive.maxEntryBytes", 64L * 1024 * 1024);
    private static final long MAX_TOTAL_BYTES = Long.getLong("evolution.dataset.archive.maxTotalBytes", 512L * 1024 * 1024);
    private static final int MAX_NESTING_DEPTH = Integer.getInteger("evolution.dataset.archive.maxDepth", 2);

    public ArchiveAdapter(SourceAdapterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        String lower = f.getName().toLowerCase(Locale.ROOT);
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        return lower.endsWith(".zip") || lower.endsWith(".tar") || lower.endsWith(".tar.gz")
                || lower.endsWith(".tgz") || (lower.endsWith(".gz") && !lower.endsWith(".tar.gz"))
                || "ARCHIVE".equals(type);
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        String lower = f != null ? f.getName().toLowerCase(Locale.ROOT) : "";
        String format = lower.endsWith(".zip") ? "zip" : (lower.endsWith(".tar") ? "tar"
                : (lower.endsWith(".gz") || lower.endsWith(".tgz") ? "gzip" : "archive"));
        return AdapterSupport.inspect(item, "ArchiveAdapter", format,
                CanonicalSampleMetadata.guessMime(format), true, "Archive container");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        stream(item, context, samples::add);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       java.util.function.Consumer<NormalizedSample> sink) throws Exception {
        final int[] emitted = new int[]{0};
        File file = new File(item.getPath());
        if (!file.isFile()) return;
        int depth = NESTING.get();
        if (depth >= MAX_NESTING_DEPTH) {
            context.log("[forge.dataset] [ArchiveAdapter] Max nesting depth reached; skipping " + file.getName());
            return;
        }
        NESTING.set(depth + 1);
        Path tempRoot = Files.createTempDirectory("evo-archive-");
        List<String> warnings = new ArrayList<>();
        try {
            String lower = file.getName().toLowerCase(Locale.ROOT);
            List<File> extracted = new ArrayList<>();
            List<String> entryNames = new ArrayList<>();
            if (lower.endsWith(".zip")) {
                if (!AdapterSupport.isZip(file)) {
                    warnings.add("not a valid ZIP archive (bad signature)");
                } else {
                    extractZip(file, tempRoot, extracted, entryNames, warnings);
                }
            } else if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
                if (!AdapterSupport.isGzip(file)) warnings.add("not a valid GZIP archive (bad signature)");
                else {
                    try (InputStream in = new GZIPInputStream(new BufferedInputStream(new FileInputStream(file)))) {
                        extractTar(in, tempRoot, extracted, entryNames, warnings);
                    }
                }
            } else if (lower.endsWith(".gz")) {
                if (!AdapterSupport.isGzip(file)) warnings.add("not a valid GZIP archive (bad signature)");
                else {
                    String base = file.getName().substring(0, file.getName().length() - 3);
                    if (base.isEmpty()) base = "data";
                    File out = tempRoot.resolve(sanitize(base)).toFile();
                    try (InputStream in = new GZIPInputStream(new BufferedInputStream(new FileInputStream(file)));
                         OutputStream os = new FileOutputStream(out)) {
                        if (copyLimited(in, os, 0, MAX_ENTRY_BYTES, warnings, base)) {
                            extracted.add(out);
                            entryNames.add(base);
                        }
                    }
                }
            } else if (lower.endsWith(".tar")) {
                try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
                    extractTar(in, tempRoot, extracted, entryNames, warnings);
                }
            } else {
                warnings.add("unsupported archive format");
            }

            int unsupported = 0;
            for (int i = 0; i < extracted.size(); i++) {
                File extractedFile = extracted.get(i);
                String entryName = entryNames.get(i);
                if (extractedFile == null || !extractedFile.isFile()) continue;
                DatasetItem subItem = new DatasetItem(true, extractedFile.getAbsolutePath(), "FILE");
                DatasetSourceAdapter adapter = registry != null ? registry.findAdapter(subItem) : null;
                if (adapter == null || adapter instanceof ArchiveAdapter && depth + 1 >= MAX_NESTING_DEPTH) {
                    unsupported++;
                    continue;
                }
                try {
                    java.util.function.Consumer<NormalizedSample> emit = s -> {
                        String entryFormat = null;
                        if (!s.getMetadata().containsKey(CanonicalSampleMetadata.SOURCE_FORMAT)) {
                            int dot = entryName.lastIndexOf('.');
                            if (dot >= 0 && dot + 1 < entryName.length()) {
                                entryFormat = entryName.substring(dot + 1).toLowerCase(Locale.ROOT);
                            }
                        }
                        CanonicalSampleMetadata.applyProvenance(s, entryFormat, null, file.getAbsolutePath(), entryName);
                        // Provenance points to the ORIGINAL archive, not the temp extraction.
                        s.getMetadata().put(CanonicalSampleMetadata.SOURCE_PATH, file.getAbsolutePath());
                        s.getMetadata().put(CanonicalSampleMetadata.SOURCE_LOCATION, entryName);
                        s.getMetadata().put("archivePath", file.getAbsolutePath());
                        s.getMetadata().put("archiveEntry", entryName);
                        s.setSource(file.getName() + ":" + entryName);
                        for (String w : warnings) CanonicalSampleMetadata.addWarning(s, w);
                        emitted[0]++;
                        sink.accept(s);
                    };
                    if (adapter instanceof StreamingDatasetSourceAdapter) {
                        ((StreamingDatasetSourceAdapter) adapter).stream(subItem, context, emit);
                    } else {
                        List<NormalizedSample> conv = adapter.convert(subItem, context);
                        if (conv != null) for (NormalizedSample s : conv) emit.accept(s);
                    }
                } catch (Exception ex) {
                    warnings.add("entry " + entryName + " failed: " + ex.getMessage());
                }
            }
            if (emitted[0] == 0) {
                context.log("[forge.dataset] [ArchiveAdapter] No supported content extracted from "
                        + file.getName() + " (entries=" + entryNames.size() + ", warnings=" + warnings + ")");
            } else {
                context.log("[forge.dataset] [ArchiveAdapter] Extracted " + emitted[0]
                        + " sample(s) from " + file.getName() + " entries=" + extracted.size()
                        + (unsupported > 0 ? " unsupportedEntries=" + unsupported : "")
                        + (warnings.isEmpty() ? "" : " warnings=" + warnings));
            }
        } finally {
            NESTING.set(depth);
            deleteRecursively(tempRoot);
        }
    }

    // ------------------------------------------------------------------
    // ZIP
    // ------------------------------------------------------------------
    private void extractZip(File zip, Path root, List<File> extracted, List<String> names,
                            List<String> warnings) {
        Set<String> seen = new HashSet<>();
        long total = 0;
        int entries = 0;
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)), StandardCharsets.UTF_8)) {
            ZipEntry ze;
            while ((ze = zis.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) {
                    warnings.add("entry limit exceeded (" + MAX_ENTRIES + "); remaining entries skipped");
                    break;
                }
                String name = ze.getName();
                if (ze.isDirectory()) continue;
                if (!isSafeEntryName(name)) {
                    warnings.add("rejected unsafe entry path: " + name);
                    continue;
                }
                if (!seen.add(name)) continue;
                if (ze.getSize() > MAX_ENTRY_BYTES) {
                    warnings.add("entry rejected (declared size exceeds limit): " + name);
                    continue;
                }
                if (total >= MAX_TOTAL_BYTES) {
                    warnings.add("total expanded size limit reached; remaining entries skipped");
                    break;
                }
                Path target = root.resolve(name).normalize();
                if (!target.startsWith(root)) {
                    warnings.add("rejected path traversal entry: " + name);
                    continue;
                }
                Files.createDirectories(target.getParent());
                long remaining = Math.min(MAX_ENTRY_BYTES, MAX_TOTAL_BYTES - total);
                try (OutputStream os = new FileOutputStream(target.toFile())) {
                    long copied = copyCounted(zis, os, remaining, warnings, name);
                    if (copied < 0) {
                        Files.deleteIfExists(target);
                    } else {
                        total += copied;
                        extracted.add(target.toFile());
                        names.add(name);
                    }
                }
            }
        } catch (Exception ex) {
            warnings.add("zip extraction error: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // TAR (streamed)
    // ------------------------------------------------------------------
    private void extractTar(InputStream in, Path root, List<File> extracted, List<String> names,
                            List<String> warnings) {
        Set<String> seen = new HashSet<>();
        long total = 0;
        int entries = 0;
        try {
            byte[] header = new byte[512];
            while (readFully(in, header)) {
                boolean allZero = true;
                for (byte b : header) if (b != 0) { allZero = false; break; }
                if (allZero) break;
                if (++entries > MAX_ENTRIES) { warnings.add("entry limit exceeded (" + MAX_ENTRIES + ")"); break; }
                String name = cString(header, 0, 100);
                String prefix = cString(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                long size = parseOctal(header, 124, 12);
                char type = (char) (header[156] & 0xFF);
                long padded = (size + 511) / 512 * 512;
                boolean regular = type == '0' || type == 0;
                boolean safe = isSafeEntryName(name);
                if (!regular) {
                    skipFully(in, padded);
                    continue;
                }
                if (!safe) {
                    warnings.add("rejected unsafe tar entry path: " + name);
                    skipFully(in, padded);
                    continue;
                }
                if (!seen.add(name)) { skipFully(in, padded); continue; }
                if (size > MAX_ENTRY_BYTES) {
                    warnings.add("entry rejected (size exceeds limit): " + name);
                    skipFully(in, padded);
                    continue;
                }
                if (total + size > MAX_TOTAL_BYTES) {
                    warnings.add("total expanded size limit reached; remaining entries skipped");
                    break;
                }
                Path target = root.resolve(name).normalize();
                if (!target.startsWith(root)) {
                    warnings.add("rejected path traversal entry: " + name);
                    skipFully(in, padded);
                    continue;
                }
                Files.createDirectories(target.getParent());
                try (OutputStream os = new FileOutputStream(target.toFile())) {
                    long remaining = size;
                    byte[] buf = new byte[8192];
                    while (remaining > 0) {
                        int r = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                        if (r < 0) break;
                        os.write(buf, 0, r);
                        remaining -= r;
                    }
                    if (remaining > 0) {
                        warnings.add("truncated tar entry: " + name);
                        Files.deleteIfExists(target);
                        break;
                    }
                }
                long padRest = padded - size;
                skipFully(in, padRest);
                total += size;
                extracted.add(target.toFile());
                names.add(name);
            }
        } catch (Exception ex) {
            warnings.add("tar extraction error: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Limits / helpers
    // ------------------------------------------------------------------
    private boolean copyLimited(InputStream in, OutputStream os, long already, long limit,
                                List<String> warnings, String name) throws Exception {
        long total = already;
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) {
            total += r;
            if (total > limit) {
                warnings.add("gzip output exceeds size limit: " + name);
                return false;
            }
            os.write(buf, 0, r);
        }
        return true;
    }

    private long copyCounted(InputStream in, OutputStream os, long limit,
                             List<String> warnings, String name) throws Exception {
        long total = 0;
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) {
            total += r;
            if (total > limit) {
                warnings.add("entry exceeds expanded size limit: " + name);
                return -1;
            }
            os.write(buf, 0, r);
        }
        return total;
    }

    private static boolean isSafeEntryName(String name) {
        if (name == null || name.isBlank()) return false;
        String n = name.replace('\\', '/');
        if (n.startsWith("/") || n.matches("^[A-Za-z]:.*") || n.indexOf('\0') >= 0) return false;
        for (String part : n.split("/")) {
            if ("..".equals(part)) return false;
        }
        return true;
    }

    private static String sanitize(String name) {
        String n = name.replace('\\', '/');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.replace("..", "_");
        return n.isEmpty() ? "data" : n;
    }

    private static String cString(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && end < b.length && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long parseOctal(byte[] b, int off, int len) {
        String s = cString(b, off, len).trim();
        if (s.isEmpty()) return 0;
        try {
            return Long.parseLong(s, 8);
        } catch (Exception e) {
            return 0;
        }
    }

    private static boolean readFully(InputStream in, byte[] buf) throws Exception {
        int total = 0;
        while (total < buf.length) {
            int r = in.read(buf, total, buf.length - total);
            if (r < 0) return total > 0;
            total += r;
        }
        return true;
    }

    private static void skipFully(InputStream in, long n) {
        try {
            while (n > 0) {
                long skipped = in.skip(n);
                if (skipped <= 0) {
                    if (in.read() < 0) return;
                    skipped = 1;
                }
                n -= skipped;
            }
        } catch (Exception ignored) {}
    }

    private static void deleteRecursively(Path root) {
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
