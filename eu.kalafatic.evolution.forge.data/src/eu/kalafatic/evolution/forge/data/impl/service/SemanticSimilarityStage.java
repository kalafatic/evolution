package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider;
import eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Optional local semantic similarity stage.
 *
 * <p>Uses a local embedding provider (default: existing ENR HTTP embedding route) and a
 * disk-backed vector store plus multi-table sign-LSH candidate index. All candidate pairs
 * are scored with exact cosine similarity and recorded with score/method/model/threshold/
 * decision provenance in {@code semantic_report.jsonl}. Records are never modified or
 * removed by this stage; partition grouping is handled by the canonical preparation
 * session so semantic candidates cannot leak across partitions.</p>
 */
public final class SemanticSimilarityStage {

    private static final int LSH_TABLES = 16;
    private static final int LSH_BITS = 8;
    private static final int LSH_BUCKETS = 1 << LSH_BITS;
    private static final int BITS_PER_TABLE = LSH_BITS;

    private static final int OUTCOME_NONE = 0;
    private static final int OUTCOME_UNRELATED = 1;
    private static final int OUTCOME_REVIEW = 2;
    private static final int OUTCOME_RELATED = 3;
    private static final int OUTCOME_DUPLICATE = 4;

    private static final int STATE_BYTES = 8; // float maxScore + byte outcome + byte partition + 2 reserved

    private SemanticSimilarityStage() {}

    public static final class StageResult {
        public JSONObject report;
        public File pairReportFile;
        public File groupFile;
        public long recordsProcessed;
        public boolean available;
        public boolean disabled;
        public boolean repartitionRequired;
    }

    public static StageResult run(File trainSpool, File valSpool, Path workDir,
                                  SemanticSimilarityConfig config, SemanticEmbeddingProvider provider) {
        return run(trainSpool, valSpool, workDir, config, provider, null);
    }

    public static StageResult run(File trainSpool, File valSpool, Path workDir,
                                  SemanticSimilarityConfig config, SemanticEmbeddingProvider provider,
                                  java.util.function.BooleanSupplier cancellationSupplier) {
        final java.util.function.BooleanSupplier cancellation = cancellationSupplier != null
                ? cancellationSupplier : () -> false;
        StageResult result = new StageResult();
        JSONObject report = new JSONObject();
        report.put("schemaVersion", "evodata-semantic-similarity-1");
        if (config != null) report.put("config", config.toJson());
        else report.put("config", new JSONObject().put("enabled", false));
        result.report = report;
        if (config == null || !config.isEnabled()) {
            report.put("status", "DISABLED");
            report.put("reason", "semantic similarity stage disabled");
            result.disabled = true;
            return report(report, result);
        }
        if (config.isRemoveDuplicates()) {
            report.put("removeDuplicatesPolicy", "REFUSED_NO_VERIFIED_POLICY: source records are always preserved");
        } else {
            report.put("removeDuplicatesPolicy", "NOT_REQUESTED: source records are preserved");
        }
        if (provider == null) {
            result.report = unavailable(report, "no embedding provider configured");
            return result;
        }
        try {
            config.validate();
        } catch (Exception ex) {
            result.report = unavailable(report, "invalid semantic configuration: " + ex.getMessage());
            return result;
        }
        report.put("configuredThresholds", new JSONObject()
                .put("duplicate", config.getDuplicateThreshold())
                .put("related", config.getRelatedThreshold())
                .put("review", config.getReviewThreshold()));
        report.put("embeddingInput", new JSONObject()
                .put("method", "deterministic head/middle/tail excerpt per record")
                .put("excerptChars", config.getEmbeddingExcerptChars())
                .put("sourceRecordsPreserved", true));
        report.put("candidateGeneration", config.isExhaustiveComparison()
                ? new JSONObject().put("method", "exhaustive exact cosine against all previous records")
                        .put("approximateRecallDisclosed", false)
                : new JSONObject()
                        .put("method", "multi-table sign-LSH over disk-backed vectors; exact cosine rescoring")
                        .put("tables", LSH_TABLES).put("bitsPerTable", LSH_BITS)
                        .put("oneBitNeighbourProbing", true)
                        .put("approximateRecallDisclosed", true));
        report.put("removalPolicy", "PRESERVE_ALL_RECORDS");
        report.put("autoRemovedRecords", 0L);

        Path vectorsFile = workDir.resolve("semantic.vectors.bin");
        Path chainFile = workDir.resolve("semantic.lsh.bin");
        Path stateFile = workDir.resolve("semantic.state.bin");
        Path unionFile = workDir.resolve("semantic.union.bin");
        Path hashFile = workDir.resolve("semantic.hash.bin");
        Path pairsFile = workDir.resolve("semantic_report.jsonl");
        Path groupsFile = workDir.resolve("semantic.groups.tsv");

        RandomAccessFile vectors = null;
        RandomAccessFile chain = null;
        RandomAccessFile states = null;
        RandomAccessFile union = null;
        RandomAccessFile hashes = null;
        BufferedWriter pairWriter = null;
        long[] progress = new long[2]; // records parsed, provider batches
        try {
            Files.deleteIfExists(vectorsFile);
            Files.deleteIfExists(chainFile);
            Files.deleteIfExists(stateFile);
            Files.deleteIfExists(unionFile);
            Files.deleteIfExists(hashFile);
            Files.deleteIfExists(pairsFile);
            Files.deleteIfExists(groupsFile);

            vectors = new RandomAccessFile(vectorsFile.toFile(), "rw");
            chain = new RandomAccessFile(chainFile.toFile(), "rw");
            states = new RandomAccessFile(stateFile.toFile(), "rw");
            union = new RandomAccessFile(unionFile.toFile(), "rw");
            hashes = new RandomAccessFile(hashFile.toFile(), "rw");
            pairWriter = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(pairsFile.toFile()), StandardCharsets.UTF_8));

            long[][] heads = new long[LSH_TABLES][LSH_BUCKETS];
            for (long[] h : heads) java.util.Arrays.fill(h, -1L);
            final int batchSize = config.getBatchSize();
            final int excerptChars = config.getEmbeddingExcerptChars();
            long recordIndex = 0;
            long candidateComparisons = 0;
            long candidatePairs = 0;
            long[] outcomeCounts = new long[5];
            long crossPartitionPairsBefore = 0;
            int dimension = -1;
            String activeMethod = provider.method();
            String activeModel = provider.modelId();
            long trainLineCount = 0;

            List<String> batchTexts = new ArrayList<>(batchSize);
            List<String> batchExcerpts = new ArrayList<>(batchSize);
            List<String> batchHashes = new ArrayList<>(batchSize);
            List<Boolean> batchVal = new ArrayList<>(batchSize);
            List<Long> batchIndexes = new ArrayList<>(batchSize);

            File[] spools = new File[]{trainSpool, valSpool};
            boolean[] spoolVal = new boolean[]{false, true};
            for (int sp = 0; sp < spools.length; sp++) {
                File spool = spools[sp];
                if (spool == null || !spool.isFile()) continue;
                try (BufferedReader br = new BufferedReader(new InputStreamReader(
                        new FileInputStream(spool), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isBlank()) continue;
                        NormalizedSample sample;
                        try {
                            sample = eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData.parseLine(line, spoolVal[sp] ? "val_data.jsonl" : "data.jsonl");
                        } catch (Exception ex) {
                            throw new IllegalStateException("Semantic stage could not parse accepted record at index "
                                    + recordIndex + ": " + ex.getMessage(), ex);
                        }
                        String full = sample.toFullText();
                        if (full == null) full = "";
                        batchTexts.add(excerpt(full, excerptChars));
                        batchExcerpts.add(excerpt(full, excerptChars));
                        batchHashes.add(recordHashHex(sample, full));
                        batchVal.add(spoolVal[sp]);
                        batchIndexes.add(recordIndex);
                        recordIndex++;
                        progress[0] = recordIndex;
                        if (cancellation.getAsBoolean()) throw new java.util.concurrent.CancellationException("Semantic similarity cancelled");
                        if (!spoolVal[sp]) trainLineCount++;
                        if (batchTexts.size() >= batchSize) {
                            if (cancellation.getAsBoolean()) throw new java.util.concurrent.CancellationException("Semantic similarity cancelled");
                            List<float[]> vecs = provider.embed(new ArrayList<>(batchTexts));
                            progress[1]++;
                            if (cancellation.getAsBoolean()) throw new java.util.concurrent.CancellationException("Semantic similarity cancelled");
                            if (vecs == null || vecs.size() != batchTexts.size()) {
                                throw new IllegalStateException("embedding provider returned "
                                        + (vecs == null ? "null" : vecs.size())
                                        + " vectors for " + batchTexts.size() + " inputs");
                            }
                            activeMethod = provider.method();
                            activeModel = provider.modelId();
                            for (int bi = 0; bi < vecs.size(); bi++) {
                                float[] v = normalize(vecs.get(bi), dimension);
                                if (dimension < 0) dimension = v.length;
                                long idx = batchIndexes.get(bi);
                                long[] stats = processVector(idx, v, heads, vectors, chain, states,
                                        union, hashes, pairWriter, spoolValFor(idx, trainLineCount),
                                        config, activeMethod, activeModel, batchHashes.get(bi));
                                candidateComparisons += stats[0];
                                candidatePairs += stats[1];
                                crossPartitionPairsBefore += stats[2];
                                for (int o = 1; o <= 4; o++) outcomeCounts[o] += stats[3 + o];
                            }
                            batchTexts.clear();
                            batchExcerpts.clear();
                            batchHashes.clear();
                            batchVal.clear();
                            batchIndexes.clear();
                        }
                    }
                }
            }
            if (!batchTexts.isEmpty()) {
                if (cancellation.getAsBoolean()) throw new java.util.concurrent.CancellationException("Semantic similarity cancelled");
                List<float[]> vecs = provider.embed(new ArrayList<>(batchTexts));
                progress[1]++;
                if (cancellation.getAsBoolean()) throw new java.util.concurrent.CancellationException("Semantic similarity cancelled");
                if (vecs == null || vecs.size() != batchTexts.size()) {
                    throw new IllegalStateException("embedding provider returned "
                            + (vecs == null ? "null" : vecs.size())
                            + " vectors for " + batchTexts.size() + " inputs");
                }
                activeMethod = provider.method();
                activeModel = provider.modelId();
                for (int bi = 0; bi < vecs.size(); bi++) {
                    float[] v = normalize(vecs.get(bi), dimension);
                    if (dimension < 0) dimension = v.length;
                    long idx = batchIndexes.get(bi);
                    long[] stats = processVector(idx, v, heads, vectors, chain, states,
                            union, hashes, pairWriter, spoolValFor(idx, trainLineCount),
                            config, activeMethod, activeModel, batchHashes.get(bi));
                    candidateComparisons += stats[0];
                    candidatePairs += stats[1];
                    crossPartitionPairsBefore += stats[2];
                    for (int o = 1; o <= 4; o++) outcomeCounts[o] += stats[3 + o];
                }
            }
            pairWriter.flush();
            pairWriter.close();
            pairWriter = null;

            // Resolve components using disk-backed root/state arrays (bounded heap).
            Path sizesFile = workDir.resolve("semantic.sizes.bin");
            Files.deleteIfExists(sizesFile);
            long multiClusters = 0, groupedRecords = 0, crossPartitionEdges = 0;
            try (RandomAccessFile sizes = new RandomAccessFile(sizesFile.toFile(), "rw")) {
                sizes.setLength(recordIndex * 8L);
                for (long i = 0; i < recordIndex; i++) {
                    int root = unionFind(union, (int) i);
                    sizes.seek((long) root * 8L);
                    long cur = sizes.readLong();
                    sizes.seek((long) root * 8L);
                    sizes.writeLong(cur + 1);
                }
                try (BufferedWriter gw = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(groupsFile.toFile()), StandardCharsets.UTF_8))) {
                    for (long i = 0; i < recordIndex; i++) {
                        int root = unionFind(union, (int) i);
                        sizes.seek((long) root * 8L);
                        long size = sizes.readLong();
                        byte[] st = new byte[STATE_BYTES];
                        states.seek(i * STATE_BYTES);
                        states.readFully(st);
                        float maxScore = readFloat(st, 0);
                        int outcome = st[4] & 0xFF;
                        int part = st[5] & 0xFF;
                        if (size > 1) groupedRecords++;
                        if (root == i && size > 1) multiClusters++;
                        gw.write(i + "\t" + root + "\t" + size + "\t" + outcomeName(outcome)
                                + "\t" + maxScore + "\t" + part + "\n");
                    }
                }
            }
            Files.deleteIfExists(sizesFile);
            // Cross-partition edges after clustering: a cluster must be atomic, so any pair
            // whose members originally differed must be resolved by repartitioning.
            if (crossPartitionPairsBefore > 0) {
                crossPartitionEdges = crossPartitionPairsBefore;
            }

            JSONObject outcomeJson = new JSONObject();
            outcomeJson.put("DUPLICATE", outcomeCounts[OUTCOME_DUPLICATE]);
            outcomeJson.put("RELATED", outcomeCounts[OUTCOME_RELATED]);
            outcomeJson.put("REVIEW", outcomeCounts[OUTCOME_REVIEW]);
            outcomeJson.put("UNRELATED", outcomeCounts[OUTCOME_UNRELATED]);
            report.put("status", "COMPLETED");
            report.put("available", true);
            report.put("method", activeMethod);
            report.put("model", activeModel);
            report.put("embeddingModelIdentity", activeModel);
            report.put("endpoint", activeMethod);
            report.put("providerModel", activeModel);
            report.put("provider", provider.provenance());
            report.put("processingCounts", new JSONObject()
                    .put("recordsProcessed", recordIndex)
                    .put("providerBatches", progress[1])
                    .put("failureCount", 0));
            report.put("recordsProcessed", recordIndex);
            report.put("dimension", dimension);
            report.put("vectorDimension", dimension);
            report.put("candidateComparisons", candidateComparisons);
            report.put("candidatePairs", candidatePairs);
            report.put("outcomes", outcomeJson);
            report.put("recordsInMultiRecordClusters", groupedRecords);
            report.put("clusterCount", multiClusters);
            report.put("crossPartitionCandidatePairsBeforeGrouping", crossPartitionPairsBefore);
            report.put("semanticGroupingRequired", crossPartitionPairsBefore > 0);
            report.put("thresholds", new JSONObject()
                    .put("duplicate", config.getDuplicateThreshold())
                    .put("related", config.getRelatedThreshold())
                    .put("review", config.getReviewThreshold()));
            report.put("decisionProvenance", new JSONObject()
                    .put("pairReportEntry", "semantic_report.jsonl")
                    .put("fields", new JSONArray(List.of("indexA", "indexB", "hashA", "hashB",
                            "partitions", "score", "outcome", "method", "model", "thresholds", "decision")))
                    .put("decision", "PRESERVED_NOT_REMOVED")
                    .put("note", "Candidate pairs are diagnostic/grouping evidence; no record was removed."));
            report.put("partitionGroupingPolicy",
                    "group ALL semantic candidates (DUPLICATE/RELATED/REVIEW) atomically to prevent partition leakage");

            result.report = report;
            result.pairReportFile = pairsFile.toFile();
            result.groupFile = groupsFile.toFile();
            result.recordsProcessed = recordIndex;
            result.available = true;
            result.repartitionRequired = crossPartitionPairsBefore > 0;

            // Clean large temporary index files; pair/group files remain for artifact/grouping.
            closeQuietly(vectors); vectors = null;
            closeQuietly(chain); chain = null;
            closeQuietly(states); states = null;
            closeQuietly(union); union = null;
            closeQuietly(hashes); hashes = null;
            Files.deleteIfExists(vectorsFile);
            Files.deleteIfExists(chainFile);
            Files.deleteIfExists(stateFile);
            Files.deleteIfExists(unionFile);
            Files.deleteIfExists(hashFile);
            return result;
        } catch (Throwable ex) {
            closeQuietly(pairWriter);
            closeQuietly(vectors);
            closeQuietly(chain);
            closeQuietly(states);
            closeQuietly(union);
            closeQuietly(hashes);
            try { Files.deleteIfExists(vectorsFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(chainFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(stateFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(unionFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(hashFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(pairsFile); } catch (Exception ignored) {}
            try { Files.deleteIfExists(groupsFile); } catch (Exception ignored) {}
            result.pairReportFile = null;
            result.groupFile = null;
            result.repartitionRequired = false;
            result.available = false;
            if (ex instanceof java.util.concurrent.CancellationException) {
                report.put("status", "CANCELLED");
                report.put("available", false);
                report.put("cancelled", true);
                report.put("reason", ex.getMessage() != null ? ex.getMessage() : "cancelled");
                report.put("recordsProcessedBeforeCancel", progress[0]);
                report.put("providerBatchesBeforeCancel", progress[1]);
                report.put("provider", provider != null ? provider.provenance() : new JSONObject());
                report.put("removalPolicy", "PRESERVE_ALL_RECORDS");
                report.put("autoRemovedRecords", 0L);
                result.report = report;
                return result;
            }
            JSONObject unavailableReport = unavailable(report,
                    ex.getClass().getSimpleName() + ": " + ex.getMessage());
            unavailableReport.put("failureCount", 1);
            unavailableReport.put("processedBeforeFailure", progress[0]);
            unavailableReport.put("providerBatchesBeforeFailure", progress[1]);
            unavailableReport.put("provider", provider != null ? provider.provenance() : new JSONObject());
            result.report = unavailableReport;
            return result;
        }
    }

    private static StageResult report(JSONObject report, StageResult result) {
        result.report = report;
        return result;
    }

    private static JSONObject unavailable(JSONObject report, String reason) {
        report.put("status", "UNAVAILABLE");
        report.put("available", false);
        report.put("reason", reason == null ? "unknown" : reason);
        report.put("recordsProcessed", 0L);
        report.put("candidatePairs", 0L);
        report.put("candidateComparisons", 0L);
        report.put("outcomes", new JSONObject()
                .put("DUPLICATE", 0).put("RELATED", 0)
                .put("REVIEW", 0).put("UNRELATED", 0));
        report.put("removalPolicy", "PRESERVE_ALL_RECORDS");
        report.put("autoRemovedRecords", 0L);
        report.put("note", "Semantic stage unavailable; records and partitions are unchanged.");
        return report;
    }

    private static boolean spoolValFor(long index, long trainLineCount) {
        return index >= trainLineCount;
    }

    private static String activePartitionString(boolean val) {
        return val ? "validation" : "training";
    }

    private static long[] processVector(long idx, float[] v, long[][] heads,
                                        RandomAccessFile vectors, RandomAccessFile chain,
                                        RandomAccessFile states, RandomAccessFile union,
                                        RandomAccessFile hashes, BufferedWriter pairWriter,
                                        boolean originalVal, SemanticSimilarityConfig config,
                                        String method, String model, String contentHash) throws Exception {
        long comparisons = 0, pairs = 0, crossPartition = 0;
        long[] outcomes = new long[5];
        int dimension = v.length;
        // Append vector.
        vectors.seek(idx * dimension * 4L);
        for (int d = 0; d < dimension; d++) vectors.writeFloat(v[d]);
        // Append metadata state (initial).
        byte[] state = new byte[STATE_BYTES];
        writeFloat(state, 0, -1.0f);
        state[4] = OUTCOME_NONE;
        state[5] = (byte) (originalVal ? 1 : 0);
        states.seek(idx * STATE_BYTES);
        states.write(state);
        hashes.seek(idx * 8L);
        hashes.writeLong(Long.parseUnsignedLong(contentHash, 16));
        union.seek(idx * 4L);
        union.writeInt(-1);

        // Query candidate buckets before adding this vector (all pairs found once).
        int[] sigs = signatures(v);
        Set<Integer> candidates = new HashSet<>();
        if (config.isExhaustiveComparison()) {
            for (int p = 0; p < idx && p <= Integer.MAX_VALUE; p++) candidates.add(p);
        } else {
            for (int t = 0; t < LSH_TABLES; t++) {
                int base = sigs[t];
                collectBucket(heads, chain, t, base, candidates);
                for (int bit = 0; bit < LSH_BITS; bit++) {
                    collectBucket(heads, chain, t, base ^ (1 << bit), candidates);
                }
            }
        }
        long hA = Long.parseUnsignedLong(contentHash, 16);
        for (int other : candidates) {
            if (other >= idx) continue;
            float[] ov = new float[dimension];
            vectors.seek((long) other * dimension * 4L);
            for (int d = 0; d < dimension; d++) ov[d] = vectors.readFloat();
            float cosine = dot(v, ov);
            comparisons++;
            String outcome;
            if (cosine >= config.getDuplicateThreshold()) outcome = "DUPLICATE";
            else if (cosine >= config.getRelatedThreshold()) outcome = "RELATED";
            else if (cosine >= config.getReviewThreshold()) outcome = "REVIEW";
            else outcome = "UNRELATED";
            int outcomeCode = outcomeCode(outcome);
            outcomes[outcomeCode]++;
            pairs++;
            boolean otherVal = readPartition(states, other);
            boolean differentPartition = otherVal != originalVal;
            if (differentPartition) crossPartition++;
            long hB = readHash(hashes, other);
            if (outcomeCode != OUTCOME_UNRELATED) {
                JSONObject pair = new JSONObject();
                pair.put("indexA", other).put("indexB", idx);
                pair.put("hashA", String.format("%016x", hB));
                pair.put("hashB", String.format("%016x", hA));
                pair.put("partitionA", activePartitionString(otherVal));
                pair.put("partitionB", activePartitionString(originalVal));
                pair.put("score", Math.round(cosine * 1_000_000.0) / 1_000_000.0);
                pair.put("outcome", outcome);
                pair.put("method", method);
                pair.put("model", model);
                pair.put("thresholds", new JSONObject()
                        .put("duplicate", config.getDuplicateThreshold())
                        .put("related", config.getRelatedThreshold())
                        .put("review", config.getReviewThreshold()));
                pair.put("decision", "PRESERVED_NOT_REMOVED");
                pairWriter.write(pair.toString());
                pairWriter.newLine();
                // Every semantic candidate outcome (DUPLICATE/RELATED/REVIEW) is grouped
                // so semantic candidates can never leak across canonical partitions.
                unionFindUnion(union, (int) other, (int) idx);
                updateStateMax(states, other, cosine, outcomeCode);
                updateStateMax(states, (int) idx, cosine, outcomeCode);
            }
        }
        // Add to LSH index.
        for (int t = 0; t < LSH_TABLES; t++) {
            int sig = sigs[t];
            long entryId = idx * LSH_TABLES + t;
            long next = heads[t][sig];
            chain.seek(entryId * 8L);
            chain.writeLong(next);
            heads[t][sig] = entryId;
        }
        long[] out = new long[9];
        out[0] = comparisons;
        out[1] = pairs;
        out[2] = crossPartition;
        out[3] = 0;
        for (int o = 1; o <= 4; o++) out[3 + o] = outcomes[o];
        return out;
    }

    private static void collectBucket(long[][] heads, RandomAccessFile chain, int table, int bucket,
                                      Set<Integer> out) throws Exception {
        long entry = heads[table][bucket];
        while (entry >= 0) {
            long doc = entry / LSH_TABLES;
            if (doc <= Integer.MAX_VALUE) out.add((int) doc);
            chain.seek(entry * 8L);
            entry = chain.readLong();
        }
    }

    private static void updateStateMax(RandomAccessFile states, int index, float score, int outcome) throws Exception {
        byte[] st = new byte[STATE_BYTES];
        states.seek((long) index * STATE_BYTES);
        states.readFully(st);
        float prev = readFloat(st, 0);
        if (score > prev) {
            writeFloat(st, 0, score);
            st[4] = (byte) outcome;
            states.seek((long) index * STATE_BYTES);
            states.write(st);
        }
    }

    private static boolean readPartition(RandomAccessFile states, int index) throws Exception {
        states.seek((long) index * STATE_BYTES + 5);
        return states.readByte() != 0;
    }

    private static long readHash(RandomAccessFile hashes, int index) throws Exception {
        hashes.seek((long) index * 8L);
        return hashes.readLong();
    }

    private static int outcomeCode(String outcome) {
        switch (outcome) {
            case "DUPLICATE": return OUTCOME_DUPLICATE;
            case "RELATED": return OUTCOME_RELATED;
            case "REVIEW": return OUTCOME_REVIEW;
            default: return OUTCOME_UNRELATED;
        }
    }

    private static String outcomeName(int code) {
        switch (code) {
            case OUTCOME_DUPLICATE: return "DUPLICATE";
            case OUTCOME_RELATED: return "RELATED";
            case OUTCOME_REVIEW: return "REVIEW";
            case OUTCOME_UNRELATED: return "UNRELATED";
            default: return "NONE";
        }
    }

    private static int unionFind(RandomAccessFile union, int i) throws Exception {
        int cur = i;
        for (int hops = 0; hops < 1_000_000; hops++) {
            union.seek((long) cur * 4L);
            int parent = union.readInt();
            if (parent < 0 || parent == cur) return cur;
            cur = parent;
        }
        return cur;
    }

    private static void unionFindUnion(RandomAccessFile union, int a, int b) throws Exception {
        int ra = unionFind(union, a);
        int rb = unionFind(union, b);
        if (ra == rb) return;
        int min = Math.min(ra, rb), max = Math.max(ra, rb);
        union.seek((long) min * 4L);
        union.writeInt(min);
        union.seek((long) max * 4L);
        union.writeInt(min);
    }

    private static int[] signatures(float[] v) {
        int[] out = new int[LSH_TABLES];
        for (int t = 0; t < LSH_TABLES; t++) {
            int sig = 0;
            for (int b = 0; b < BITS_PER_TABLE; b++) {
                long seed = mix64(((long) t << 32) ^ ((long) b * 0x9E3779B97F4A7C15L) ^ v.length);
                float dot = 0f;
                for (int k = 0; k < 8; k++) {
                    seed = mix64(seed + 0x9E3779B97F4A7C15L);
                    int dim = (int) Long.remainderUnsigned(seed, Math.max(1, v.length));
                    dot += (seed & 1L) == 0 ? v[dim] : -v[dim];
                }
                if (dot > 0f) sig |= (1 << b);
            }
            out[t] = sig;
        }
        return out;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return z ^ (z >>> 33);
    }

    private static float[] normalize(float[] v, int expectedDim) {
        if (v == null || v.length == 0) throw new IllegalStateException("empty embedding vector");
        if (expectedDim >= 0 && v.length != expectedDim) {
            throw new IllegalStateException("inconsistent embedding dimension: expected "
                    + expectedDim + " got " + v.length);
        }
        double sum = 0;
        for (float x : v) {
            if (Float.isNaN(x) || Float.isInfinite(x)) {
                throw new IllegalStateException("non-finite embedding component");
            }
            sum += x * (double) x;
        }
        double norm = Math.sqrt(sum);
        float[] out = new float[v.length];
        if (norm < 1e-12) return out;
        for (int i = 0; i < v.length; i++) out[i] = (float) (v[i] / norm);
        return out;
    }

    private static float dot(float[] a, float[] b) {
        double s = 0;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) s += a[i] * (double) b[i];
        return (float) s;
    }

    private static String excerpt(String text, int budget) {
        if (text == null) return "";
        if (text.length() <= budget) return text;
        int part = Math.max(1, budget / 3);
        String head = text.substring(0, part);
        int middleStart = Math.max(0, text.length() / 2 - part / 2);
        String middle = text.substring(Math.min(text.length(), middleStart),
                Math.min(text.length(), middleStart + part));
        String tail = text.substring(Math.max(0, text.length() - part));
        return head + "\n" + middle + "\n" + tail;
    }

    private static String recordHashHex(NormalizedSample sample, String full) {
        String h = sample != null ? sample.getHash() : null;
        if (h == null || h.isEmpty()) {
            h = StreamingPreparationPipeline.sha256Hex(full == null ? "" : full);
        }
        // Use 16 hex chars; if present hash is not hex, hash it deterministically.
        String hex = h.replaceAll("[^0-9a-fA-F]", "");
        if (hex.length() < 16) {
            hex = StreamingPreparationPipeline.sha256Hex(h);
        }
        return hex.substring(0, 16).toLowerCase(java.util.Locale.ROOT);
    }

    private static void writeFloat(byte[] b, int off, float v) {
        int bits = Float.floatToIntBits(v);
        b[off] = (byte) (bits >>> 24);
        b[off + 1] = (byte) (bits >>> 16);
        b[off + 2] = (byte) (bits >>> 8);
        b[off + 3] = (byte) bits;
    }

    private static float readFloat(byte[] b, int off) {
        int bits = ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
        return Float.intBitsToFloat(bits);
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Exception ignored) {}
    }
}
