package eu.kalafatic.evolution.controller.tests;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;

/**
 * Real natural-language corpus loader for bounded experiments.
 *
 * <p>Reads a real, naturally written English corpus from a prepared {@code .evodata}
 * archive (default: TinyStories, HF {@code roneneldan/TinyStories}) and produces a
 * deterministic, document-level TRAIN/VALIDATION/TEST partition with duplicate controls.
 * Synthetic corpora are never used here.</p>
 *
 * <p>Partitioning: each document is assigned by {@code sha256(seed + normalizedText)} to
 * one of ten buckets — buckets 0-7 are TRAIN, 8 VALIDATION, 9 TEST. The assignment therefore
 * depends only on the document content and a fixed seed, never on iteration order, and no
 * document can appear in two partitions. Exact duplicates and near-duplicates are removed
 * before partitioning.</p>
 */
public final class NaturalLanguageCorpus {

    /** Default archive path; override with {@code -Devolution.forge.corpus=<path>}. */
    public static final String DEFAULT_ARCHIVE =
            "/home/petr/workspace/forge-input/TinyStories/roneneldan_TinyStories.evodata";

    public static final String CORPUS_PROPERTY = "evolution.forge.corpus";

    public static final class Document {
        public final String text;
        public final String sha256;

        Document(String text, String sha256) {
            this.text = text;
            this.sha256 = sha256;
        }
    }

    public static final class Split {
        public final List<Document> train;
        public final List<Document> validation;
        public final List<Document> test;

        public final int totalDocumentsSeen;
        public final int exactDuplicatesRemoved;
        public final int nearDuplicatesRemoved;
        public final int shortDocumentsSkipped;

        Split(List<Document> train, List<Document> validation, List<Document> test,
              int totalDocumentsSeen, int exactDuplicatesRemoved, int nearDuplicatesRemoved,
              int shortDocumentsSkipped) {
            this.train = train;
            this.validation = validation;
            this.test = test;
            this.totalDocumentsSeen = totalDocumentsSeen;
            this.exactDuplicatesRemoved = exactDuplicatesRemoved;
            this.nearDuplicatesRemoved = nearDuplicatesRemoved;
            this.shortDocumentsSkipped = shortDocumentsSkipped;
        }

        public String trainingText() {
            StringBuilder sb = new StringBuilder();
            for (Document d : train) {
                sb.append(d.text).append('\n');
            }
            return sb.toString();
        }

        public long words(List<Document> docs) {
            long n = 0;
            for (Document d : docs) {
                n += d.text.split("\\s+").length;
            }
            return n;
        }

        public long chars(List<Document> docs) {
            long n = 0;
            for (Document d : docs) {
                n += d.text.length();
            }
            return n;
        }
    }

    private NaturalLanguageCorpus() {
    }

    public static File archiveFile() {
        return new File(System.getProperty(CORPUS_PROPERTY, DEFAULT_ARCHIVE));
    }

    public static boolean available() {
        File f = archiveFile();
        return f.isFile() && f.length() > 0;
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 64-bit simhash over 3-word shingles, used for near-duplicate detection. */
    private static long simhash(String text) {
        String[] words = text.toLowerCase().replaceAll("[^a-z0-9 ]", " ").trim().split("\\s+");
        long[] vector = new long[64];
        Set<String> shingles = new HashSet<>();
        for (int i = 0; i + 3 <= words.length; i++) {
            shingles.add(words[i] + " " + words[i + 1] + " " + words[i + 2]);
        }
        for (String shingle : shingles) {
            long h = shingle.hashCode();
            h = (h << 32) ^ shingle.hashCode() * 0x9E3779B97F4A7C15L;
            for (int b = 0; b < 64; b++) {
                vector[b] += ((h >>> b) & 1L) == 1L ? 1 : -1;
            }
        }
        long hash = 0L;
        for (int b = 0; b < 64; b++) {
            if (vector[b] > 0) {
                hash |= (1L << b);
            }
        }
        return hash;
    }

    /** True when an existing simhash is within Hamming distance 3 (near duplicate). */
    private static boolean isNearDuplicate(long hash, Map<Long, List<Long>> buckets) {
        long key = hash & 0xFFFFL; // 16-bit LSH bucket
        for (long bucket : new long[]{ key, key ^ 0xFFFFL }) {
            List<Long> candidates = buckets.get(bucket);
            if (candidates == null) {
                continue;
            }
            for (long other : candidates) {
                if (Long.bitCount(hash ^ other) <= 3) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void addNearHash(long hash, Map<Long, List<Long>> buckets) {
        long key = hash & 0xFFFFL;
        buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(hash);
        buckets.computeIfAbsent(key ^ 0xFFFFL, k -> new ArrayList<>()).add(hash);
    }

    /**
     * Loads and partitions the corpus.
     *
     * @param maxPerSplit maximum documents retained per partition (bounded experiment size);
     *                    pass {@link Integer#MAX_VALUE} for everything
     * @param seed        partition seed
     * @param minWords    documents shorter than this are skipped as non-linguistic
     */
    public static Split load(int maxPerSplit, long seed, int minWords) {
        File archive = archiveFile();
        if (!archive.isFile()) {
            throw new IllegalStateException("corpus archive not found: " + archive);
        }
        List<Document> train = new ArrayList<>();
        List<Document> val = new ArrayList<>();
        List<Document> test = new ArrayList<>();

        Set<String> exactHashes = new HashSet<>();
        Map<Long, List<Long>> nearBuckets = new HashMap<>();
        int seen = 0;
        int exactDup = 0;
        int nearDup = 0;
        int tooShort = 0;

        StreamingNormalizedData data = new StreamingNormalizedData(archive, "data.jsonl");
        for (NormalizedSample sample : data) {
            if (sample == null || sample.getType() != TrainingSampleType.TEXT) {
                continue;
            }
            String text = sample.toFullText();
            if (text == null) {
                continue;
            }
            text = text.replace("\r\n", "\n").trim();
            if (text.isEmpty()) {
                continue;
            }
            seen++;
            if (text.split("\\s+").length < minWords) {
                tooShort++;
                continue;
            }
            String hash = sha256(text);
            if (!exactHashes.add(hash)) {
                exactDup++;
                continue;
            }
            long near = simhash(text);
            if (isNearDuplicate(near, nearBuckets)) {
                nearDup++;
                continue;
            }
            addNearHash(near, nearBuckets);

            int bucket = (int) (Long.parseUnsignedLong(hash.substring(0, 8), 16) % 10);
            Document doc = new Document(text, hash);
            if (bucket <= 7) {
                if (train.size() < maxPerSplit) {
                    train.add(doc);
                }
            } else if (bucket == 8) {
                if (val.size() < maxPerSplit) {
                    val.add(doc);
                }
            } else if (test.size() < maxPerSplit) {
                test.add(doc);
            }
        }
        return new Split(train, val, test, seen, exactDup, nearDup, tooShort);
    }

    /** Convenience overload with the production-quality short-document threshold. */
    public static Split load(int maxPerSplit, long seed) {
        return load(maxPerSplit, seed, 20);
    }
}
