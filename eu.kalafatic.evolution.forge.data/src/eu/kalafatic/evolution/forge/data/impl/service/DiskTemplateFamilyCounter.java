package eu.kalafatic.evolution.forge.data.impl.service;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Bounded-memory, disk-backed exact template-family counter.
 *
 * <p>Template diagnostics must not impose an arbitrary in-memory cap that either truncates
 * statistics or becomes a dataset-quality warning. Keys are buffered in a bounded chunk,
 * sorted, spilled to temporary sorted files, and merged exactly at finalization. Memory is
 * bounded by the chunk size regardless of the number of distinct template keys; temporary
 * files live under the preparation work directory and are removed after merge.</p>
 */
public final class DiskTemplateFamilyCounter implements Closeable {

    private static final int DEFAULT_CHUNK_KEYS = Integer.getInteger(
            "evolution.dataset.template.sortChunkKeys", 10000);
    private static final int TOP_FAMILIES = 25;

    private final Path workDir;
    private final String filePrefix;
    private final int chunkKeys;
    private final List<String> buffer = new ArrayList<>();
    private final List<File> chunkFiles = new ArrayList<>();
    private long keysObserved;
    private int chunkSequence;
    private boolean closed;
    private boolean failed;
    private String failureReason;
    private JSONObject cachedSummary;

    public DiskTemplateFamilyCounter(Path workDir, String filePrefix) {
        this(workDir, filePrefix, DEFAULT_CHUNK_KEYS);
    }

    public DiskTemplateFamilyCounter(Path workDir, String filePrefix, int chunkKeys) {
        this.workDir = workDir;
        this.filePrefix = filePrefix == null || filePrefix.isBlank() ? "templates" : filePrefix;
        this.chunkKeys = Math.max(256, chunkKeys);
    }

    /** Adds one observed template key. Blank keys are ignored (not a template). */
    public synchronized void observe(String key) {
        if (closed || key == null || key.isBlank()) return;
        keysObserved++;
        if (failed) return;
        buffer.add(key);
        if (buffer.size() >= chunkKeys) {
            try {
                flushChunk();
            } catch (IOException ex) {
                failed = true;
                failureReason = ex.getMessage();
                buffer.clear();
            }
        }
    }

    private void flushChunk() throws IOException {
        if (buffer.isEmpty()) return;
        buffer.sort(Comparator.naturalOrder());
        File file = workDir.resolve(filePrefix + ".sort." + (chunkSequence++) + ".txt").toFile();
        try (BufferedWriter w = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
            for (String key : buffer) {
                w.write(key);
                w.write('\n');
            }
        }
        chunkFiles.add(file);
        buffer.clear();
    }

    /**
     * Finalizes exact grouping and returns diagnostics-ready fields:
     * observed keys, exactly tracked distinct keys, estimated, unclassified, limitation flag,
     * family count/documents and the top families. The result is cached and idempotent.
     */
    public synchronized JSONObject summary() {
        if (cachedSummary != null) return new JSONObject(cachedSummary.toString());
        if (!failed) {
            try {
                flushChunk();
            } catch (IOException ex) {
                failed = true;
                failureReason = ex.getMessage();
                buffer.clear();
            }
        }
        JSONObject out = new JSONObject();
        out.put("templateKeyOccurrencesObserved", keysObserved);
        if (failed) {
            out.put("templateKeysObserved", keysObserved);
            out.put("templateKeysTrackedExactly", 0L);
            out.put("templateKeysEstimated", 0L);
            out.put("templateKeysNotClassified", keysObserved);
            out.put("templateFamilyTrackingLimited", true);
            out.put("templateFamilyTrackingFailure", failureReason == null ? "unknown disk error" : failureReason);
            out.put("templateFamiliesCount", 0);
            out.put("templateFamilyDocuments", 0L);
            out.put("templateFamilies", new JSONArray());
            cachedSummary = out;
            cleanupChunks();
            return new JSONObject(cachedSummary.toString());
        }
        long distinct = 0;
        long familyDocs = 0;
        int familyCount = 0;
        List<Map.Entry<String, Integer>> top = new ArrayList<>();
        PriorityQueue<MergeEntry> pq = new PriorityQueue<>(Comparator.comparing(e -> e.key));
        List<BufferedReader> readers = new ArrayList<>();
        try {
            for (File f : chunkFiles) {
                BufferedReader r = Files.newBufferedReader(f.toPath(), StandardCharsets.UTF_8);
                readers.add(r);
                String line = r.readLine();
                if (line != null) pq.add(new MergeEntry(line, r));
            }
            String currentKey = null;
            long currentCount = 0;
            while (!pq.isEmpty()) {
                MergeEntry e = pq.poll();
                if (currentKey == null) {
                    currentKey = e.key;
                    currentCount = 1;
                } else if (currentKey.equals(e.key)) {
                    currentCount++;
                } else {
                    distinct++;
                    if (currentCount >= 2) {
                        familyCount++;
                        familyDocs += currentCount;
                        rememberTop(top, currentKey, (int) Math.min(Integer.MAX_VALUE, currentCount));
                    }
                    currentKey = e.key;
                    currentCount = 1;
                }
                String next = e.reader.readLine();
                if (next != null) {
                    e.key = next;
                    pq.add(e);
                } else {
                    e.reader.close();
                    readers.remove(e.reader);
                }
            }
            if (currentKey != null) {
                distinct++;
                if (currentCount >= 2) {
                    familyCount++;
                    familyDocs += currentCount;
                    rememberTop(top, currentKey, (int) Math.min(Integer.MAX_VALUE, currentCount));
                }
            }
        } catch (IOException ex) {
            failed = true;
            failureReason = ex.getMessage();
        } finally {
            for (BufferedReader r : readers) {
                try { r.close(); } catch (Exception ignored) {}
            }
            cleanupChunks();
        }
        if (failed) {
            out.put("templateKeysTrackedExactly", 0L);
            out.put("templateKeysEstimated", 0L);
            out.put("templateKeysNotClassified", keysObserved);
            out.put("templateFamilyTrackingLimited", true);
            out.put("templateFamilyTrackingFailure", failureReason == null ? "unknown disk error" : failureReason);
            out.put("templateFamiliesCount", 0);
            out.put("templateFamilyDocuments", 0L);
            out.put("templateFamilies", new JSONArray());
        } else {
            out.put("templateKeysObserved", distinct);
            out.put("templateKeysTrackedExactly", distinct);
            out.put("templateKeysEstimated", 0L);
            out.put("templateKeysNotClassified", 0L);
            out.put("templateFamilyTrackingLimited", false);
            out.put("templateFamiliesCount", familyCount);
            out.put("templateFamilyDocuments", familyDocs);
            JSONArray families = new JSONArray();
            top.sort((a, b) -> {
                int c = Integer.compare(b.getValue(), a.getValue());
                return c != 0 ? c : a.getKey().compareTo(b.getKey());
            });
            for (Map.Entry<String, Integer> e : top) {
                JSONObject fam = new JSONObject();
                fam.put("template", e.getKey());
                fam.put("documents", e.getValue());
                fam.put("decision", "REVIEW");
                families.put(fam);
            }
            out.put("templateFamilies", families);
        }
        cachedSummary = new JSONObject(out.toString());
        return out;
    }

    private static void rememberTop(List<Map.Entry<String, Integer>> top, String key, int count) {
        // Keep at most TOP_FAMILIES entries in memory; replace the smallest when larger.
        if (top.size() < TOP_FAMILIES) {
            top.add(new java.util.AbstractMap.SimpleImmutableEntry<>(key, count));
            return;
        }
        int minIdx = 0;
        for (int i = 1; i < top.size(); i++) {
            if (top.get(i).getValue() < top.get(minIdx).getValue()) minIdx = i;
        }
        if (count > top.get(minIdx).getValue()) {
            top.set(minIdx, new java.util.AbstractMap.SimpleImmutableEntry<>(key, count));
        }
    }

    private void cleanupChunks() {
        for (File f : chunkFiles) {
            try { Files.deleteIfExists(f.toPath()); } catch (Exception ignored) {}
        }
        chunkFiles.clear();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
            // Flush a final chunk only when summary was not already computed; otherwise
            // summary() owns flushing/merging. On early close (e.g. cancelled preparation),
            // temporary chunk files are simply removed.
        cleanupChunks();
        buffer.clear();
    }

    private static final class MergeEntry {
        String key;
        final BufferedReader reader;
        MergeEntry(String key, BufferedReader reader) {
            this.key = key;
            this.reader = reader;
        }
    }
}
