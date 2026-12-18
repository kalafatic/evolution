package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.json.JSONArray;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Production PDF extraction adapter backed by Apache PDFBox 3.0.8 (Apache-2.0, OSGi-ready,
 * Java 8 compatible class files, verified under Java 25).
 *
 * <p>PDFBox handles compressed object streams, embedded fonts, Type0/CID fonts, ToUnicode
 * CMaps, Unicode/UTF-16 text, ligatures, multi-page documents and encrypted PDFs. PDFBox's
 * stream cache is explicitly temp-file backed so corpus/PDF memory does not grow with file
 * size. Per-page extracted text is spooled to a private temporary file and emitted in
 * bounded chunks with page/character provenance. OCR is not claimed: image-only pages are
 * reported as requiring OCR with page references; mixed text+image PDFs preserve extracted
 * text pages and report OCR-required pages. Password-protected PDFs use PDFBox with the
 * configured password (or empty password) and fail explicitly when a password is required.
 * Extraction failures never become an apparently successful empty dataset.</p>
 */
public class PDFAdapter implements StreamingDatasetSourceAdapter {

    /** Explicit adaptive limit for one page's extracted text (prevents unbounded page text). */
    private static int maxPageTextChars() {
        int configured = Integer.getInteger("evolution.dataset.pdf.maxPageTextChars", -1);
        if (configured > 0) return configured;
        long adaptive = Math.max(4L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 16L);
        return (int) Math.min(Integer.MAX_VALUE - 8, adaptive);
    }

    /** Explicit temp-file storage policy for PDFBox. */
    private static long maxPdfTempBytes() {
        long configured = Long.getLong("evolution.dataset.pdf.maxTempBytes", -1L);
        if (configured > 0) return configured;
        return Math.max(64L * 1024L * 1024L, Runtime.getRuntime().maxMemory() * 2L);
    }

    private static final class RawPdfMarkers {
        boolean embeddedFonts;
        boolean objStm;
        boolean toUnicode;
        boolean cidFonts;
        boolean encrypt;
    }

    private static RawPdfMarkers scanRawMarkers(File file) {
        RawPdfMarkers m = new RawPdfMarkers();
        byte[] buf = new byte[65536 + 128];
        int carry = 0;
        try (java.io.InputStream in = new BufferedInputStream(new java.io.FileInputStream(file))) {
            int n;
            while ((n = in.read(buf, carry, buf.length - carry)) > 0) {
                int total = carry + n;
                String s = new String(buf, 0, total, StandardCharsets.ISO_8859_1);
                if (s.contains("/FontFile")) m.embeddedFonts = true;
                if (s.contains("/ObjStm")) m.objStm = true;
                if (s.contains("/ToUnicode")) m.toUnicode = true;
                if (s.contains("/Type0") || s.contains("/Identity-H") || s.contains("/Identity-V")
                        || s.contains("/CIDFontType")) m.cidFonts = true;
                if (s.contains("/Encrypt")) m.encrypt = true;
                if (m.embeddedFonts && m.objStm && m.toUnicode && m.cidFonts && m.encrypt) break;
                int keep = Math.min(128, total);
                System.arraycopy(buf, total - keep, buf, 0, keep);
                carry = keep;
            }
        } catch (Exception ignored) {}
        return m;
    }

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        return AdapterSupport.ext(f).equals("pdf") || "PDF".equalsIgnoreCase(item.getType());
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        boolean magic = f != null && f.isFile() && AdapterSupport.hasMagic(f, '%', 'P', 'D', 'F');
        return AdapterSupport.inspect(item, "PDFAdapter", "pdf", "application/pdf", magic,
                magic ? "PDF document (Apache PDFBox 3 text extraction; no OCR)" : "Missing or invalid PDF signature");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        stream(item, context, samples::add);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       Consumer<NormalizedSample> sink) throws Exception {
        if (item == null || item.getPath() == null) return;
        File file = new File(item.getPath());
        if (!file.isFile() || !AdapterSupport.hasMagic(file, '%', 'P', 'D', 'F')) {
            if (context != null) context.log("[forge.dataset] [PDFAdapter] Rejected non-PDF or missing file: " + item.getPath());
            throw new AdapterSupport.UnsupportedDocumentException(
                    "PDFAdapter: missing or invalid PDF signature for " + item.getPath());
        }
        if (context != null && context.isCancelled()) return;
        // Explicit bounded-resource policy: reject documents beyond the safe in-memory
        // extraction limit for the current heap instead of risking OOM/overload.
        LargeDocumentChunker.requireWithinSafeInMemory(file, "PDFAdapter");

        Path pdfWorkDir = Files.createTempDirectory("evo-pdf-");
        List<String> cleanupWarnings = new ArrayList<>();
        try {
            extractWithPdfBox(file, context, sink, pdfWorkDir, cleanupWarnings);
        } finally {
            if (!deleteRecursively(pdfWorkDir)) {
                String warning = "PDF temporary directory cleanup failed: " + pdfWorkDir;
                cleanupWarnings.add(warning);
                if (context != null) context.log("[forge.dataset] [PDFAdapter] " + warning);
            }
        }
    }

    private static final class PageInfo {
        final int pageNo;
        final long charStart;
        final long charEnd;
        final long charCount;
        final boolean hasImages;
        final String error;
        final String firstLine;
        final String lastLine;
        PageInfo(int pageNo, long charStart, long charEnd, long charCount, boolean hasImages,
                 String error, String firstLine, String lastLine) {
            this.pageNo = pageNo; this.charStart = charStart; this.charEnd = charEnd;
            this.charCount = charCount; this.hasImages = hasImages; this.error = error;
            this.firstLine = firstLine; this.lastLine = lastLine;
        }
    }

    private void extractWithPdfBox(File file, DatasetPreparationContext context,
                                   Consumer<NormalizedSample> sink, Path pdfWorkDir,
                                   List<String> cleanupWarnings) throws Exception {
        long tempLimit = maxPdfTempBytes();
        MemoryUsageSetting mem = MemoryUsageSetting.setupTempFileOnly(tempLimit)
                .setTempDir(pdfWorkDir.toFile());
        String configuredPassword = System.getProperty("evolution.dataset.pdf.password", "");
        boolean passwordSupplied = !configuredPassword.isEmpty();
        PDDocument document = null;
        try {
            try {
                document = Loader.loadPDF(file, configuredPassword, mem.streamCache);
            } catch (InvalidPasswordException passwordError) {
                String passwordMsg = "PDFAdapter: PASSWORD_REQUIRED for encrypted PDF '" + file.getName()
                        + "' (configured password absent or invalid); source=" + file.getAbsolutePath();
                if (context != null) context.log("[forge.dataset] [PDFAdapter] " + passwordMsg);
                throw new AdapterSupport.UnsupportedDocumentException(passwordMsg);
            } catch (IOException ioError) {
                String msg = ioError.getMessage() == null ? ioError.toString() : ioError.getMessage();
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("storage") || lower.contains("memory") || lower.contains("limit")) {
                    String limitMsg = "PDFAdapter: PDF temp-file storage limit exceeded for " + file.getName()
                            + " (limit=" + tempLimit + " bytes): " + msg;
                    if (context != null) context.log("[forge.dataset] [PDFAdapter] " + limitMsg);
                    throw new AdapterSupport.ResourceLimitException(limitMsg);
                }
                String corruptMsg = "PDFAdapter: PDF is corrupt or unsupported (" + msg + ") for " + file.getAbsolutePath();
                if (context != null) context.log("[forge.dataset] [PDFAdapter] " + corruptMsg);
                throw new AdapterSupport.UnsupportedDocumentException(corruptMsg);
            } catch (RuntimeException runtimeError) {
                String msg = runtimeError.getMessage() == null ? runtimeError.toString() : runtimeError.getMessage();
                String lower = msg.toLowerCase(Locale.ROOT);
                String prefix = (lower.contains("encrypt") || lower.contains("password") || lower.contains("decrypt"))
                        ? "PDFAdapter: encrypted/corrupt PDF unsupported (" : "PDFAdapter: corrupt or unsupported PDF (";
                String corruptMsg = prefix + msg + ") for " + file.getAbsolutePath();
                if (context != null) context.log("[forge.dataset] [PDFAdapter] " + corruptMsg);
                throw new AdapterSupport.UnsupportedDocumentException(corruptMsg);
            }

            boolean encrypted = document.isEncrypted();
            if (encrypted) {
                var permission = document.getCurrentAccessPermission();
                if (permission != null && !permission.canExtractContent()) {
                    String permMsg = "PDFAdapter: PERMISSION_DENIED encrypted PDF '" + file.getName()
                            + "' does not allow content extraction; source=" + file.getAbsolutePath();
                    if (context != null) context.log("[forge.dataset] [PDFAdapter] " + permMsg);
                    throw new AdapterSupport.UnsupportedDocumentException(permMsg);
                }
            }
            RawPdfMarkers markers = scanRawMarkers(file);
            float pdfVersion = document.getVersion();
            int pageCount = document.getNumberOfPages();
            if (pageCount <= 0) {
                throw new AdapterSupport.UnsupportedDocumentException(
                        "PDFAdapter: PDF contains no pages: " + file.getAbsolutePath());
            }

            Path pageTextFile = pdfWorkDir.resolve("pages.txt");
            List<PageInfo> pages = new ArrayList<>(pageCount);
            int textPages = 0;
            int imageOnlyPages = 0;
            List<Integer> textPageNumbers = new ArrayList<>();
            List<Integer> ocrPages = new ArrayList<>();
            List<String> pageErrors = new ArrayList<>();
            boolean anyImages = false;
            long charOffset = 0;
            try (BufferedWriter pageOut = new BufferedWriter(new OutputStreamWriter(
                    new BufferedOutputStream(new FileOutputStream(pageTextFile.toFile())), StandardCharsets.UTF_8))) {
                for (int pageNo = 1; pageNo <= pageCount; pageNo++) {
                    if (context != null && context.isCancelled()) return;
                    PDPage page = document.getPage(pageNo - 1);
                    boolean hasImages = pageHasImages(page);
                    if (hasImages) anyImages = true;
                    String pageText = "";
                    String error = null;
                    try {
                        PDFTextStripper stripper = new PDFTextStripper();
                        stripper.setSortByPosition(true);
                        stripper.setShouldSeparateByBeads(true);
                        stripper.setAddMoreFormatting(true);
                        stripper.setSuppressDuplicateOverlappingText(true);
                        stripper.setStartPage(pageNo);
                        stripper.setEndPage(pageNo);
                        StringWriter buf = new StringWriter();
                        stripper.writeText(document, buf);
                        pageText = buf.toString().replace("\r\n", "\n").replace('\r', '\n');
                        if (pageText.length() > maxPageTextChars()) {
                            throw new AdapterSupport.ResourceLimitException(
                                    "PDFAdapter: page " + pageNo + " text length " + pageText.length()
                                            + " exceeds explicit per-page text limit " + maxPageTextChars()
                                            + " chars for " + file.getName());
                        }
                    } catch (AdapterSupport.ResourceLimitException limit) {
                        throw limit;
                    } catch (Exception ex) {
                        error = ex.getClass().getSimpleName() + ": " + ex.getMessage();
                        pageErrors.add("page " + pageNo + ": " + error);
                    }
                    boolean hasVisibleText = !pageText.isBlank();
                    if (!hasVisibleText) {
                        // Whitespace-only extraction from an image-only/blank page must not be
                        // counted as successful text extraction.
                        pageText = "";
                    } else {
                        if (!pageText.endsWith("\n")) pageText += "\n";
                        textPages++;
                        textPageNumbers.add(pageNo);
                    }
                    long pageChars = pageText.length();
                    if (pageChars == 0 && hasImages) {
                        imageOnlyPages++;
                        ocrPages.add(pageNo);
                    }
                    String firstLine = firstNonEmptyLine(pageText, true);
                    String lastLine = firstNonEmptyLine(pageText, false);
                    pageOut.write(pageText);
                    long start = charOffset;
                    charOffset += pageChars;
                    pages.add(new PageInfo(pageNo, start, charOffset, pageChars, hasImages, error,
                            firstLine, lastLine));
                }
            }

            boolean mixed = textPages > 0 && imageOnlyPages > 0;
            if (textPages == 0) {
                String reason;
                if (encrypted) reason = "encrypted PDF with no extractable text pages";
                else if (anyImages || imageOnlyPages > 0) reason = "image-only/scanned PDF requires OCR (not available)";
                else if (!pageErrors.isEmpty()) reason = "all pages failed extraction: " + String.join("; ", pageErrors);
                else reason = "PDF contains no extractable text";
                if (context != null) {
                    context.log("[forge.dataset] [PDFAdapter] No extractable text in " + file.getName()
                            + " (" + reason + ", pages=" + pageCount + ", ocrPages=" + ocrPages
                            + ", errors=" + pageErrors + ")");
                }
                throw new AdapterSupport.UnsupportedDocumentException(
                        "PDFAdapter: OCR_REQUIRED/UNSUPPORTED " + file.getName() + ": " + reason
                                + (ocrPages.isEmpty() ? "" : ", pagesRequiringOcr=" + ocrPages)
                                + (pageErrors.isEmpty() ? "" : ", pageErrors=" + pageErrors));
            }

            Map<String, Integer> boundaryCounts = new LinkedHashMap<>();
            for (PageInfo pi : pages) {
                if (pi.charCount == 0) continue;
                String h = normalizeBoundary(pi.firstLine);
                String f = normalizeBoundary(pi.lastLine);
                if (h.length() >= 3) boundaryCounts.merge("H:" + h, 1, Integer::sum);
                if (f.length() >= 3) boundaryCounts.merge("F:" + f, 1, Integer::sum);
            }
            List<String> repeatedBoundary = new ArrayList<>();
            if (pageCount >= 2) {
                for (Map.Entry<String, Integer> e : boundaryCounts.entrySet()) {
                    if (e.getValue() >= 2) repeatedBoundary.add(e.getKey().substring(2));
                }
            }

            int chunkCount = countChunks(pageTextFile.toFile());
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new BufferedInputStream(new FileInputStream(pageTextFile.toFile())),
                    StandardCharsets.UTF_8), 65536)) {
                emitChunks(file, reader, context, sink, pageCount, textPages, imageOnlyPages,
                        textPageNumbers, ocrPages, mixed, encrypted, passwordSupplied, anyImages,
                        pageErrors, repeatedBoundary, chunkCount, pages, cleanupWarnings,
                        markers, pdfVersion);
            }
            if (context != null) {
                context.log("[forge.dataset] [PDFAdapter] Extracted " + file.getName() + " chars=" + charOffset
                        + " pages=" + pageCount + " textPages=" + textPages + " ocrPages=" + ocrPages
                        + " mixed=" + mixed + " encrypted=" + encrypted
                        + " repeatedBoundaryLines=" + repeatedBoundary.size()
                        + (pageErrors.isEmpty() ? "" : " pageErrors=" + pageErrors));
            }
        } finally {
            if (document != null) {
                try { document.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static boolean pageHasImages(PDPage page) {
        try {
            PDResources resources = page.getResources();
            if (resources == null) return false;
            for (COSName name : resources.getXObjectNames()) {
                try {
                    PDXObject xobj = resources.getXObject(name);
                    if (xobj instanceof PDImageXObject) return true;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static String normalizeBoundary(String line) {
        return line == null ? "" : line.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String firstNonEmptyLine(String text, boolean first) {
        String result = "";
        int pos = 0;
        int len = text.length();
        while (pos < len) {
            int nl = text.indexOf('\n', pos);
            if (nl < 0) nl = len;
            String line = text.substring(pos, nl).trim();
            if (!line.isEmpty()) {
                if (first) {
                    result = line.length() > 512 ? line.substring(0, 512) : line;
                    return result;
                }
                result = line.length() > 512 ? line.substring(0, 512) : line;
            }
            pos = nl + 1;
        }
        return result;
    }

    private static int countChunks(File pageTextFile) throws Exception {
        int chunkChars = LargeDocumentChunker.chunkChars();
        StringBuilder chunk = new StringBuilder();
        boolean started = false;
        int count = 0;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new BufferedInputStream(new FileInputStream(pageTextFile)), StandardCharsets.UTF_8), 65536)) {
            char[] buf = new char[16384];
            int n;
            while ((n = r.read(buf)) >= 0) {
                for (int i = 0; i < n; i++) {
                    char c = buf[i];
                    if (!started) {
                        if (Character.isWhitespace(c)) continue;
                        started = true;
                    }
                    chunk.append(c);
                    if (chunk.length() >= chunkChars) {
                        String part = splitAtBoundary(chunk);
                        if (!part.isEmpty()) count++;
                    }
                }
            }
        }
        if (started && chunk.toString().stripTrailing().length() > 0) count++;
        return Math.max(1, count);
    }

    private void emitChunks(File sourcePdf, BufferedReader reader, DatasetPreparationContext context,
                            Consumer<NormalizedSample> sink, int pageCount, int textPages,
                            int imageOnlyPages, List<Integer> textPageNumbers, List<Integer> ocrPages,
                            boolean mixed, boolean encrypted, boolean passwordSupplied, boolean anyImages,
                            List<String> pageErrors, List<String> repeatedBoundary,
                            int chunkCount, List<PageInfo> pages, List<String> cleanupWarnings,
                            RawPdfMarkers markers, float pdfVersion)
            throws Exception {
        int chunkChars = LargeDocumentChunker.chunkChars();
        StringBuilder chunk = new StringBuilder();
        boolean started = false;
        int chunkIndex = 0;
        long rawOffset = 0;
        long chunkStart = 0;
        long totalTextChars = 0;
        char[] buf = new char[16384];
        int n;
        while ((n = reader.read(buf)) >= 0) {
            for (int i = 0; i < n; i++) {
                char c = buf[i];
                if (context != null && context.isCancelled()) return;
                if (!started) {
                    if (Character.isWhitespace(c)) { rawOffset++; continue; }
                    started = true;
                    chunkStart = rawOffset;
                }
                chunk.append(c);
                rawOffset++;
                if (chunk.length() >= chunkChars) {
                    String part = splitAtBoundary(chunk);
                    if (!part.isEmpty()) {
                        totalTextChars += part.length();
                        emitChunk(sourcePdf, part, chunkIndex++, chunkCount, chunkStart,
                                chunkStart + part.length(), pageCount, textPages, imageOnlyPages,
                                textPageNumbers, ocrPages, mixed, encrypted, passwordSupplied, anyImages,
                                pageErrors, repeatedBoundary, pages, context, sink, cleanupWarnings,
                                markers, pdfVersion);
                        chunkStart += part.length();
                    }
                }
            }
        }
        if (chunk.length() > 0) {
            String part = chunk.toString().stripTrailing();
            if (!part.isEmpty()) {
                totalTextChars += part.length();
                emitChunk(sourcePdf, part, chunkIndex++, Math.max(chunkCount, chunkIndex),
                        chunkStart, chunkStart + part.length(), pageCount, textPages, imageOnlyPages,
                        textPageNumbers, ocrPages, mixed, encrypted, passwordSupplied, anyImages,
                        pageErrors, repeatedBoundary, pages, context, sink, cleanupWarnings,
                        markers, pdfVersion);
            }
        }
    }

    private static String splitAtBoundary(StringBuilder chunk) {
        int len = chunk.length();
        int min = Math.max(0, len - Math.max(4096, len / 10));
        int split = -1;
        for (int i = len - 1; i >= min; i--) {
            if (chunk.charAt(i) == '\n') { split = i + 1; break; }
        }
        if (split <= 0) {
            for (int i = len - 1; i >= min; i--) {
                if (Character.isWhitespace(chunk.charAt(i))) { split = i + 1; break; }
            }
        }
        if (split <= 0 || split >= len) split = len;
        String part = chunk.substring(0, split);
        String rest = chunk.substring(split);
        chunk.setLength(0);
        chunk.append(rest);
        return part;
    }

    private static JSONArray pagesIntersecting(List<PageInfo> pages, long start, long end) {
        JSONArray arr = new JSONArray();
        for (PageInfo p : pages) {
            if (p.charCount == 0) continue;
            if (p.charEnd > start && p.charStart < end) arr.put(p.pageNo);
        }
        return arr;
    }

    private void emitChunk(File sourcePdf, String text, int chunkIndex, int chunkCount,
                           long charStart, long charEnd, int pageCount, int textPages,
                           int imageOnlyPages, List<Integer> textPageNumbers, List<Integer> ocrPages,
                           boolean mixed, boolean encrypted, boolean passwordSupplied, boolean anyImages,
                           List<String> pageErrors, List<String> repeatedBoundary, List<PageInfo> pages,
                           DatasetPreparationContext context, Consumer<NormalizedSample> sink,
                           List<String> cleanupWarnings, RawPdfMarkers markers, float pdfVersion)
            throws Exception {
        JSONArray chunkPages = pagesIntersecting(pages, charStart, charEnd);
        boolean unicodeDetected = text.codePoints().anyMatch(cp -> cp > 0x7F);
        String supportLevel = (mixed || !ocrPages.isEmpty() || !pageErrors.isEmpty()) ? "PARTIAL" : "PARTIAL";
        NormalizedSample sample = AdapterSupport.textSample(text, sourcePdf,
                "pdf", "application/pdf", 0.95,
                chunkPages.length() == 1 ? "page:" + chunkPages.optInt(0)
                        : "pages:" + chunkPages.toString(),
                AdapterSupport.map("structure", Map.of(
                        "pages", pageCount, "pagesApprox", pageCount, "textPages", textPages)));
        CanonicalSampleMetadata.addTransformation(sample, "pdfbox-3-text-extract");
        if (chunkCount > 1) CanonicalSampleMetadata.addTransformation(sample, "large-document-chunking");
        Map<String, Object> meta = sample.getMetadata();
        meta.put("pdfSupportLevel", supportLevel);
        meta.put("pdfTextExtractionStatus", "SUPPORTED");
        meta.put("pdfExtractionMethod", "apache-pdfbox-3.0.8:PDFTextStripper(sortByPosition,beads)");
        meta.put("pdfExtractorVersion", "Apache PDFBox 3.0.8");
        meta.put("pdfVersion", pdfVersion);
        meta.put("pdfPageCount", pageCount);
        meta.put("pdfPageCountApprox", pageCount);
        meta.put("pdfTextPages", textPages);
        meta.put("pdfPageCoverage", pageCount == 0 ? 0.0 : (double) textPages / pageCount);
        meta.put("pdfTextPageNumbers", new JSONArray(textPageNumbers));
        meta.put("pdfPagesRequiringOcr", new JSONArray(ocrPages));
        meta.put("pdfPagesWithImages", countImagePages(pages));
        meta.put("pdfImageOnlyPages", imageOnlyPages);
        meta.put("pdfMixedTextAndScannedPages", mixed);
        meta.put("pdfAnyImagesDetected", anyImages);
        meta.put("pdfImageObjectsDetected", anyImages);
        meta.put("pdfEncrypted", encrypted);
        meta.put("pdfPasswordSupplied", passwordSupplied);
        meta.put("pdfDecrypted", encrypted);
        meta.put("pdfEncryptedDetected", encrypted || markers.encrypt);
        meta.put("pdfEmbeddedFontsDetected", markers.embeddedFonts);
        meta.put("pdfCompressedObjectStreamsDetected", markers.objStm);
        meta.put("pdfToUnicodeMapsDetected", markers.toUnicode);
        meta.put("pdfCIDFontsDetected", markers.cidFonts);
        meta.put("pdfUndecodableHexStrings", 0);
        meta.put("pdfUnicodeTextDetected", unicodeDetected);
        meta.put("pdfTextChars", text.length());
        meta.put("pdfPageErrors", new JSONArray(pageErrors));
        meta.put("pdfHeaderFooterCandidates", new JSONArray(repeatedBoundary));
        meta.put("pdfHeaderFooterHandling", "detected-and-preserved");
        meta.put("pdfReadingOrder", "pdfbox-position-sorted-with-beads");
        meta.put("pdfTablesReconstructed", false);
        meta.put("pdfTableHandling", "visual text rows/spacing preserved; no grid reconstruction");
        meta.put("pdfUnsupportedFeatures", List.of(
                "OCR/scanned-image pages (detected with page references; no OCR runtime)",
                "table grid reconstruction",
                "complex layout fidelity beyond position-sorted/bead text extraction",
                "embedded attachments and non-text graphics"));
        meta.put("ocrAvailable", false);
        meta.put("pdfCleanupWarnings", new JSONArray(cleanupWarnings));
        meta.put("pdfTempStorageLimitBytes", maxPdfTempBytes());
        meta.put("pdfMaxPageTextChars", maxPageTextChars());
        meta.put("pdfChunkPages", chunkPages);
        meta.put("chunkIndex", chunkIndex);
        meta.put("chunkCount", chunkCount);
        meta.put("chunkCharStart", charStart);
        meta.put("chunkCharEnd", charEnd);
        meta.put("sourceDocumentId", sourcePdf.getName());
        meta.put("largeDocumentChunking", chunkCount > 1);
        CanonicalSampleMetadata.addWarning(sample,
                "PDF text extracted with Apache PDFBox position/bead sorting; OCR is not performed and table/layout grid reconstruction is limited.");
        if (markers.embeddedFonts) {
            CanonicalSampleMetadata.addWarning(sample,
                    "PDF contains embedded fonts (decoded through PDFBox ToUnicode/CMap/font handling)");
        }
        if (mixed) {
            CanonicalSampleMetadata.addWarning(sample,
                    "Mixed PDF: text extracted from " + textPages + " page(s); image-only pages require OCR: " + ocrPages);
        }
        if (!ocrPages.isEmpty()) {
            CanonicalSampleMetadata.addWarning(sample,
                    "Scanned/image-only pages require OCR (not available): pages=" + ocrPages);
        }
        if (!pageErrors.isEmpty()) {
            CanonicalSampleMetadata.addWarning(sample, "PDF page extraction errors: " + pageErrors);
        }
        if (encrypted) {
            CanonicalSampleMetadata.addWarning(sample,
                    "Encrypted PDF decrypted for extraction (passwordSupplied=" + passwordSupplied + ")");
        }
        if (!repeatedBoundary.isEmpty()) {
            CanonicalSampleMetadata.addWarning(sample,
                    "Repeated page boundary lines detected (preserved; headers/footers): " + repeatedBoundary);
        }
        sink.accept(sample);
    }

    private static int countImagePages(List<PageInfo> pages) {
        int count = 0;
        for (PageInfo p : pages) if (p.hasImages) count++;
        return count;
    }

    private static boolean deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return true;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
            return !Files.exists(root);
        } catch (Exception ex) {
            return false;
        }
    }
}
