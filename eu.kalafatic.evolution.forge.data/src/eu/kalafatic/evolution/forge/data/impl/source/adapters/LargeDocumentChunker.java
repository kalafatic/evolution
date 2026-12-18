package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Bounded-memory streaming chunker for very large individual text-like documents.
 *
 * <p>Large documents are split into deterministic chunks with explicit transformation and
 * provenance metadata (source document id, chunk index/count, character offsets). No text is
 * silently truncated or discarded: concatenating all chunk texts (with global leading/trailing
 * whitespace trimmed) reproduces the source document. The chunk size is adaptive to the JVM
 * max heap so a single huge document cannot exhaust a constrained heap.</p>
 */
final class LargeDocumentChunker {

    private LargeDocumentChunker() {}

    static int chunkChars() {
        int configured = Integer.getInteger("evolution.dataset.largeDocumentChunkChars", -1);
        if (configured > 0) return configured;
        long heap = Runtime.getRuntime().maxMemory();
        long adaptive = Math.max(65_536L, Math.min(1_000_000L, heap / 64L));
        return (int) Math.min(Integer.MAX_VALUE - 8, adaptive);
    }

    static long maxSafeInMemoryBytes() {
        long configured = Long.getLong("evolution.dataset.maxInMemoryDocumentBytes", 128L * 1024 * 1024);
        long heap = Runtime.getRuntime().maxMemory();
        long adaptive = Math.max(4L * 1024 * 1024, heap / 8L);
        return Math.min(configured, adaptive);
    }

    static void requireWithinSafeInMemory(File file, String adapter) {
        long limit = maxSafeInMemoryBytes();
        if (file != null && file.isFile() && file.length() > limit) {
            throw new AdapterSupport.ResourceLimitException(adapter + ": document '" + file.getName()
                    + "' (" + file.length() + " bytes) exceeds the safe in-memory extraction limit ("
                    + limit + " bytes) for the current heap; explicit failure instead of risking OOM");
        }
    }


    /**
     * Splits an already converted text sample into bounded chunks with explicit provenance
     * when it exceeds the large-document chunk budget. Small samples are passed unchanged.
     */
    static void splitAndEmit(NormalizedSample sample, java.util.function.Consumer<NormalizedSample> sink) {
        if (sample == null) return;
        String text = sample.toFullText();
        if (text == null) text = "";
        int chunkChars = chunkChars();
        if (text.length() <= chunkChars) {
            sink.accept(sample);
            return;
        }
        int count = 0;
        StringBuilder scan = new StringBuilder();
        boolean started = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!started) {
                if (Character.isWhitespace(c)) continue;
                started = true;
            }
            scan.append(c);
            if (scan.length() >= chunkChars) {
                int split = splitStringBoundary(scan, chunkChars);
                if (split > 0) count++;
                scan.delete(0, split);
            }
        }
        if (scan.toString().stripTrailing().length() > 0) count++;
        if (count <= 1) { sink.accept(sample); return; }
        int index = 0;
        started = false;
        int chunkStart = 0;
        StringBuilder chunk = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i++);
            if (!started) {
                if (Character.isWhitespace(c)) { chunkStart++; continue; }
                started = true;
            }
            chunk.append(c);
            if (chunk.length() >= chunkChars) {
                int split = splitStringBoundary(chunk, chunkChars);
                String part = chunk.substring(0, split);
                String rest = chunk.substring(split);
                chunk.setLength(0);
                chunk.append(rest);
                emitSplit(sample, part, index++, count, chunkStart, chunkStart + part.length(), sink);
                chunkStart += part.length();
            }
        }
        if (chunk.length() > 0) {
            String part = chunk.toString().stripTrailing();
            if (!part.isEmpty()) {
                emitSplit(sample, part, index++, Math.max(count, index), chunkStart,
                        chunkStart + part.length(), sink);
            }
        }
    }

    private static boolean hasNonWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) if (!Character.isWhitespace(text.charAt(i))) return true;
        return false;
    }

    private static int splitStringBoundary(StringBuilder chunk, int chunkChars) {
        int len = chunk.length();
        int min = Math.max(0, len - Math.max(4096, len / 10));
        int split = -1;
        for (int i = len - 1; i >= min; i--) if (chunk.charAt(i) == '\n') { split = i + 1; break; }
        if (split <= 0) {
            for (int i = len - 1; i >= min; i--) if (Character.isWhitespace(chunk.charAt(i))) { split = i + 1; break; }
        }
        if (split <= 0 || split >= len) split = Math.min(len, chunkChars);
        return split;
    }

    private static void emitSplit(NormalizedSample original, String part, int chunkIndex, int chunkCount,
                                  long start, long end, java.util.function.Consumer<NormalizedSample> sink) {
        NormalizedSample copy = new NormalizedSample();
        copy.setId(original.getId());
        copy.setType(original.getType());
        copy.setText(part);
        copy.setSource(original.getSource());
        copy.setQualityScore(original.getQualityScore());
        if (original.getLanguage() != null) copy.setLanguage(original.getLanguage());
        if (original.getCategory() != null) copy.setCategory(original.getCategory());
        for (Map.Entry<String, Object> e : original.getMetadata().entrySet()) {
            Object v = e.getValue();
            if (v instanceof List<?> list) copy.getMetadata().put(e.getKey(), new java.util.ArrayList<>(list));
            else copy.getMetadata().put(e.getKey(), v);
        }
        CanonicalSampleMetadata.addTransformation(copy, "large-document-chunking");
        Map<String, Object> meta = copy.getMetadata();
        meta.put("largeDocumentChunking", true);
        meta.put("sourceDocumentId", original.getSource() != null ? original.getSource() : "document");
        meta.put("chunkIndex", chunkIndex);
        meta.put("chunkCount", chunkCount);
        meta.put("chunkCharStart", start);
        meta.put("chunkCharEnd", end);
        meta.put("chunkingPreservesContent", true);
        sink.accept(copy);
    }

    static void streamPlainText(File file, DatasetPreparationContext context,
                                Consumer<NormalizedSample> sink, boolean markdown) throws Exception {
        int chunkChars = chunkChars();
        CountResult count = scan(file, chunkChars, markdown);
        long offset = 0;
        int chunkIndex = 0;
        ChunkSplitter splitter = new ChunkSplitter(chunkChars);
        try (Reader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8), 65536)) {
            char[] buf = new char[16384];
            int n;
            while ((n = reader.read(buf)) >= 0) {
                for (int i = 0; i < n; i++) {
                    char c = buf[i];
                    if (markdown && c == '\r') continue;
                    splitter.feed(c);
                    if (splitter.ready()) {
                        String part = splitter.take();
                        if (part.isEmpty()) continue;
                        emitChunk(file, part, markdown, chunkIndex, count.chunks,
                                offset, offset + part.length(), count.totalChars, sink);
                        offset += part.length();
                        chunkIndex++;
                    }
                }
            }
            String tail = splitter.finish();
            if (!tail.isEmpty()) {
                emitChunk(file, tail, markdown, chunkIndex, count.chunks,
                        offset, offset + tail.length(), count.totalChars, sink);
                chunkIndex++;
            }
        }
        if (chunkIndex != count.chunks) {
            throw new IllegalStateException("Large document chunking mismatch for " + file.getName()
                    + ": counted " + count.chunks + " but emitted " + chunkIndex);
        }
        if (context != null) {
            context.log("[forge.dataset] Chunked large document " + file.getName() + ": chunks="
                    + chunkIndex + " chars=" + count.totalChars + " chunkChars=" + chunkChars);
        }
    }

    private static final class ChunkSplitter {
        final int limit;
        final StringBuilder chunk = new StringBuilder();
        boolean started;

        ChunkSplitter(int limit) { this.limit = limit; }

        void feed(char c) {
            if (!started) {
                if (Character.isWhitespace(c)) return;
                started = true;
            }
            chunk.append(c);
        }

        boolean ready() { return started && chunk.length() >= limit; }

        String take() {
            int len = chunk.length();
            int min = Math.max(0, len - Math.max(4096, len / 10));
            int split = -1;
            for (int i = len - 1; i >= min; i--) {
                if (chunk.charAt(i) == '\n') { split = i + 1; break; }
            }
            if (split <= 0) {
                for (int i = len - 1; i >= min; i--) {
                    char c = chunk.charAt(i);
                    if (Character.isWhitespace(c)) { split = i + 1; break; }
                }
            }
            if (split <= 0 || split >= len) split = len;
            String part = chunk.substring(0, split);
            String rest = chunk.substring(split);
            chunk.setLength(0);
            chunk.append(rest);
            return part;
        }

        String finish() {
            if (!started) return "";
            String s = chunk.toString();
            chunk.setLength(0);
            return s.stripTrailing();
        }
    }

    private static final class CountResult {
        int chunks;
        long totalChars;
    }

    private static CountResult scan(File file, int chunkChars, boolean markdown) throws Exception {
        CountResult r = new CountResult();
        ChunkSplitter splitter = new ChunkSplitter(chunkChars);
        try (Reader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8), 65536)) {
            char[] buf = new char[16384];
            int n;
            while ((n = reader.read(buf)) >= 0) {
                for (int i = 0; i < n; i++) {
                    char c = buf[i];
                    if (markdown && c == '\r') continue;
                    splitter.feed(c);
                    if (splitter.ready()) {
                        String part = splitter.take();
                        if (part.isEmpty()) continue;
                        r.chunks++;
                        r.totalChars += part.length();
                    }
                }
            }
            String tail = splitter.finish();
            if (!tail.isEmpty()) {
                r.chunks++;
                r.totalChars += tail.length();
            }
        }
        return r;
    }

    private static void emitChunk(File file, String text, boolean markdown, int chunkIndex,
                                  int chunkCount, long startOffset, long endOffset,
                                  long sourceChars, Consumer<NormalizedSample> sink) {
        NormalizedSample sample = AdapterSupport.textSample(text, file,
                markdown ? "markdown" : "text",
                markdown ? "text/markdown" : "text/plain",
                markdown ? 1.0 : 1.0, null,
                markdown ? markdownMetadata(text) : null);
        if (!markdown) {
            AdapterSupport.applyCommon(sample, file, AdapterSupport.ext(file), "text/plain", 1.0, null);
            CanonicalSampleMetadata.addTransformation(sample, "text-read-trim");
        } else {
            CanonicalSampleMetadata.addTransformation(sample, "line-ending-normalization");
        }
        CanonicalSampleMetadata.addTransformation(sample, "large-document-chunking");
        Map<String, Object> meta = sample.getMetadata();
        meta.put("largeDocumentChunking", true);
        meta.put("sourceDocumentId", file.getName());
        meta.put("chunkIndex", chunkIndex);
        meta.put("chunkCount", chunkCount);
        meta.put("chunkCharStart", startOffset);
        meta.put("chunkCharEnd", endOffset);
        meta.put("sourceDocumentChars", sourceChars);
        meta.put("chunkingPreservesContent", true);
        sink.accept(sample);
    }

    private static Map<String, Object> markdownMetadata(String text) {
        int headings = 0, codeFences = 0, listItems = 0, tableRows = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.startsWith("#")) headings++;
            else if (t.startsWith("```") || t.startsWith("~~~")) codeFences++;
            else if (t.startsWith("- ") || t.startsWith("* ") || t.matches("\\d+\\.\\s+.*")) listItems++;
            else if (t.startsWith("|") && t.endsWith("|")) tableRows++;
        }
        Map<String, Object> structure = new LinkedHashMap<>();
        structure.put("headings", headings);
        structure.put("codeFences", codeFences / 2);
        structure.put("listItems", listItems);
        structure.put("tableRows", tableRows);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("structure", structure);
        m.put("chunkStructureCounts", true);
        return m;
    }
}
