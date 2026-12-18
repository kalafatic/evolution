package eu.kalafatic.evolution.forge.data.impl.source;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSource;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * Local source implementation reading text, markdown, json, jsonl or directory tree.
 *
 * <p>File contents are streamed: JSONL is read one bounded line at a time and plain
 * text/markdown/code files are emitted in deterministic bounded chunks with explicit
 * chunk provenance. Directory/file discovery does not read file content into heap; a
 * single oversized line or input that cannot be safely chunked fails explicitly instead of
 * silently truncating or risking OOM.</p>
 */
public class LocalDatasetSource implements DatasetSource {

    private final DatasetSourceConfig config;
    private final DatasetSourceStats stats = new DatasetSourceStats();
    private List<File> filesToProcess = new ArrayList<>();
    private int currentFileIdx = 0;
    private BufferedReader currentReader = null;
    private File currentFile = null;
    private boolean currentIsJsonl = false;
    private NormalizedSample nextBufferedSample = null;
    private NormalizedSample pendingShortRecord = null;
    private final StringBuilder currentChunk = new StringBuilder();
    private boolean currentFileChunked = false;
    private int currentFileChunkIndex = 0;

    public LocalDatasetSource(String path) {
        this(new DatasetSourceConfig("LOCAL", path != null ? path : "."));
    }

    public LocalDatasetSource(DatasetSourceConfig config) {
        this.config = config != null ? config : new DatasetSourceConfig("LOCAL", ".");
    }

    @Override public String getSourceName() { return "Local: " + config.getRepository(); }
    @Override public DatasetSourceConfig getConfig() { return config; }
    @Override public DatasetSourceStats getStats() { return stats; }

    private static int chunkChars() {
        int configured = Integer.getInteger("evolution.dataset.local.chunkChars", -1);
        if (configured > 0) return configured;
        long adaptive = Math.max(65_536L, Math.min(1_000_000L,
                Runtime.getRuntime().maxMemory() / 64L));
        return (int) Math.min(Integer.MAX_VALUE - 8, adaptive);
    }

    private static int maxLineChars() {
        int configured = Integer.getInteger("evolution.dataset.local.maxLineChars", -1);
        if (configured > 0) return configured;
        long adaptive = Math.max(1_048_576L, Runtime.getRuntime().maxMemory() / 16L);
        return (int) Math.min(Integer.MAX_VALUE - 8, adaptive);
    }

    @Override
    public void initialize() throws Exception {
        File root = new File(config.getRepository());
        filesToProcess.clear();
        if (root.exists()) {
            if (root.isFile()) filesToProcess.add(root);
            else if (root.isDirectory()) scanDirectory(root);
        }
        currentFileIdx = 0;
        currentReader = null;
        currentFile = null;
        currentChunk.setLength(0);
        pendingShortRecord = null;
        advanceToNextSample();
    }

    private void scanDirectory(File dir) {
        File[] children = dir.listFiles();
        if (children == null) return;
        java.util.Arrays.sort(children, java.util.Comparator.comparing(File::getName));
        for (File child : children) {
            if (child.isDirectory()) {
                if (!child.getName().startsWith(".") && !"target".equals(child.getName())
                        && !"build".equals(child.getName())) scanDirectory(child);
            } else if (child.isFile()) {
                String name = child.getName().toLowerCase(java.util.Locale.ROOT);
                if (name.endsWith(".txt") || name.endsWith(".md") || name.endsWith(".json")
                        || name.endsWith(".jsonl") || name.endsWith(".java") || name.endsWith(".py")
                        || name.endsWith(".js") || name.endsWith(".ts")) {
                    filesToProcess.add(child);
                }
            }
        }
    }

    private void advanceToNextSample() {
        nextBufferedSample = null;
        if (pendingShortRecord != null) {
            NormalizedSample s = pendingShortRecord;
            pendingShortRecord = null;
            emitSample(s);
            return;
        }
        while (true) {
            if (config.getMaxSamples() > 0 && stats.getTotalSamplesRead() >= config.getMaxSamples()) return;
            if (config.getMaxBytes() > 0 && stats.getAcceptedBytes() >= config.getMaxBytes()) return;
            if (currentReader != null) {
                try {
                    if (currentIsJsonl) {
                        String line;
                        while ((line = readBoundedLine(currentReader, maxLineChars(), currentFile.getName())) != null) {
                            if (line.trim().isEmpty()) continue;
                            NormalizedSample sample = parseJsonlLine(line.trim(), currentFile.getAbsolutePath());
                            stats.addBytesRead(line.getBytes(StandardCharsets.UTF_8).length);
                            emitSample(sample);
                            return;
                        }
                        finishCurrentFile();
                        continue;
                    } else {
                        String line;
                        while ((line = readBoundedLine(currentReader, maxLineChars(), currentFile.getName())) != null) {
                            String trimmed = line.trim();
                            if (trimmed.isEmpty()) continue;
                            if (trimmed.length() <= 3) {
                                if (currentChunk.length() > 0) {
                                    pendingShortRecord = NormalizedSample.createTextSample(
                                            trimmed, currentFile.getAbsolutePath() + "#short-record");
                                    currentFileChunked = true;
                                    NormalizedSample chunkSample = buildChunkRecord(splitChunk(currentChunk), currentFile);
                                    emitSample(chunkSample);
                                    return;
                                }
                                emitSample(NormalizedSample.createTextSample(
                                        trimmed, currentFile.getAbsolutePath() + "#short-record"));
                                return;
                            }
                            currentChunk.append(line).append('\n');
                            if (currentChunk.length() >= chunkChars()) {
                                currentFileChunked = true;
                                NormalizedSample chunkSample = buildChunkRecord(splitChunk(currentChunk), currentFile);
                                if (!chunkSample.toFullText().isEmpty()) {
                                    emitSample(chunkSample);
                                    return;
                                }
                            }
                        }
                        // EOF for this file: emit remaining chunk if any.
                        if (currentChunk.length() > 0) {
                            String remainder = currentChunk.toString().trim();
                            currentChunk.setLength(0);
                            NormalizedSample chunkSample = buildChunkRecord(remainder, currentFile);
                            finishCurrentFile();
                            if (!chunkSample.toFullText().isEmpty()) {
                                emitSample(chunkSample);
                                return;
                            }
                        } else {
                            finishCurrentFile();
                        }
                        continue;
                    }
                } catch (Exception e) {
                    if (currentReader != null) {
                        try { currentReader.close(); } catch (Exception ignored) {}
                    }
                    currentReader = null;
                    currentFile = null;
                    currentChunk.setLength(0);
                    pendingShortRecord = null;
                    if (e instanceof RuntimeException re) throw re;
                    throw new RuntimeException("LocalDatasetSource failed reading "
                            + (currentFile != null ? currentFile.getAbsolutePath() : "file") + ": " + e.getMessage(), e);
                }
            }
            // Open next file.
            if (currentFileIdx >= filesToProcess.size()) return;
            currentFile = filesToProcess.get(currentFileIdx++);
            currentIsJsonl = currentFile.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".jsonl");
            currentChunk.setLength(0);
            currentFileChunked = false;
            currentFileChunkIndex = 0;
            pendingShortRecord = null;
            try {
                currentReader = new BufferedReader(new InputStreamReader(
                        new FileInputStream(currentFile), StandardCharsets.UTF_8), 65536);
            } catch (Exception openError) {
                currentReader = null;
                currentFile = null;
                continue;
            }
        }
    }

    private void finishCurrentFile() {
        if (currentReader != null) {
            try { currentReader.close(); } catch (Exception ignored) {}
        }
        currentReader = null;
        currentFile = null;
        currentChunk.setLength(0);
        currentFileChunked = false;
        currentFileChunkIndex = 0;
    }

    private void emitSample(NormalizedSample sample) {
        if (sample == null) return;
        File provenanceFile = currentFile;
        if (provenanceFile == null && sample.getSource() != null) {
            File maybe = new File(sample.getSource());
            if (maybe.isFile()) provenanceFile = maybe;
        }
        if (!sample.getMetadata().containsKey(CanonicalSampleMetadata.SOURCE_FORMAT)) {
            String format = "text";
            if (provenanceFile != null) {
                String n = provenanceFile.getName().toLowerCase(java.util.Locale.ROOT);
                int dot = n.lastIndexOf('.');
                format = dot >= 0 && dot + 1 < n.length() ? n.substring(dot + 1) : "text";
            }
            CanonicalSampleMetadata.applyProvenance(sample, format, null,
                    provenanceFile != null ? provenanceFile.getAbsolutePath() : sample.getSource(), null);
        }
        if (!sample.getMetadata().containsKey(CanonicalSampleMetadata.SOURCE_SPLIT)) {
            String inferred = null;
            File sourceFile = currentFile;
            if (sourceFile == null && sample.getSource() != null) {
                File maybe = new File(sample.getSource());
                if (maybe.isFile()) sourceFile = maybe;
            }
            if (sourceFile != null) {
                try {
                    File root = new File(config.getRepository());
                    String relative = root.isDirectory()
                            ? root.toPath().toAbsolutePath().normalize()
                                    .relativize(sourceFile.toPath().toAbsolutePath().normalize()).toString()
                            : sourceFile.getName();
                    inferred = CanonicalSampleMetadata.inferSplitFromPath(relative);
                } catch (Exception ignored) {
                    inferred = CanonicalSampleMetadata.inferSplitFromPath(sourceFile.getName());
                }
            }
            if (inferred == null && sample.getSource() != null) {
                inferred = CanonicalSampleMetadata.inferSplitFromPath(sample.getSource());
            }
            if (inferred != null) {
                sample.getMetadata().put(CanonicalSampleMetadata.SOURCE_SPLIT, inferred);
            }
        }
        stats.incrementSamplesRead();
        stats.addBytesRead(sample.toFullText().getBytes(StandardCharsets.UTF_8).length);
        nextBufferedSample = sample;
    }

    private NormalizedSample buildChunkRecord(String content, File file) {
        NormalizedSample sample = NormalizedSample.createTextSample(content, file.getAbsolutePath());
        if (file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".java")
                || file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".py")
                || file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".js")
                || file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".ts")) {
            sample.setType(TrainingSampleType.CODE);
        }
        if (currentFileChunked) {
            CanonicalSampleMetadata.addTransformation(sample, "large-document-chunking");
            sample.getMetadata().put("largeDocumentChunking", true);
            sample.getMetadata().put("sourceDocumentId", file.getName());
            sample.getMetadata().put("chunkIndex", currentFileChunkIndex++);
            sample.getMetadata().put("chunkingPreservesContent", true);
        }
        return sample;
    }

    private static String splitChunk(StringBuilder chunk) {
        int len = chunk.length();
        int limit = chunkChars();
        if (len <= limit) {
            String all = chunk.toString();
            chunk.setLength(0);
            return all;
        }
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
        if (split <= 0 || split >= len) split = Math.min(len, limit);
        String part = chunk.substring(0, split);
        String rest = chunk.substring(split);
        chunk.setLength(0);
        chunk.append(rest);
        return part;
    }

    private static String readBoundedLine(BufferedReader reader, int maxChars, String fileName) throws Exception {
        StringBuilder sb = new StringBuilder();
        int c;
        boolean any = false;
        while ((c = reader.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c == '\r') {
                // preserve CR normalization: skip CR in CRLF, treat lone CR as newline
                reader.mark(1);
                int next = reader.read();
                if (next >= 0 && next != '\n') reader.reset();
                break;
            }
            sb.append((char) c);
            if (sb.length() > maxChars) {
                throw new IllegalStateException("LocalDatasetSource: line exceeds explicit line limit "
                        + maxChars + " chars in " + fileName + " (no silent truncation)");
            }
        }
        if (!any) return null;
        return sb.toString();
    }

    @Override
    public boolean hasNext() {
        return nextBufferedSample != null;
    }

    @Override
    public NormalizedSample next() {
        if (!hasNext()) throw new NoSuchElementException();
        NormalizedSample current = nextBufferedSample;
        advanceToNextSample();
        return current;
    }

    private NormalizedSample parseJsonlLine(String line, String sourcePath) {
        if (line.startsWith("{") && line.endsWith("}")) {
            try {
                org.json.JSONObject obj = new org.json.JSONObject(line);
                NormalizedSample parsed = eu.kalafatic.evolution.forge.data.impl.source.adapters.JSONLAdapter
                        .parseJsonObject(obj, sourcePath);
                if (parsed != null) {
                    if (parsed.getSource() == null || parsed.getSource().isBlank()) parsed.setSource(sourcePath);
                    parsed.getMetadata().putIfAbsent(CanonicalSampleMetadata.SOURCE_PATH, sourcePath);
                    return parsed;
                }
            } catch (Exception ignored) {}
        }
        return NormalizedSample.createTextSample(line, sourcePath);
    }

    @Override
    public void close() {
        if (currentReader != null) {
            try { currentReader.close(); } catch (Exception ignored) {}
            currentReader = null;
        }
        currentChunk.setLength(0);
        pendingShortRecord = null;
        nextBufferedSample = null;
    }
}
