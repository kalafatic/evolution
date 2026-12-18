package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.service.EnrHttpEmbeddingProvider;
import eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider;
import eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.SemanticSimilarityStage;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Phase 4 optional local semantic similarity validation: labeled paraphrase/summary/
 * translation/derived/terminology/boilerplate/same-topic/multilingual metrics, provenance,
 * cross-partition grouping, non-destructive policy, UNAVAILABLE honesty and ENR HTTP reuse.
 */
public class SemanticSimilarityValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class PairSpec {
        final String category;
        final String a, b;
        final double expectedSimilarity;
        final String expectedOutcome;
        final boolean expectCandidate;
        final boolean crossPartition;
        int indexA = -1, indexB = -1;

        PairSpec(String category, String a, String b, double cos, String expectedOutcome,
                 boolean expectCandidate, boolean crossPartition) {
            this.category = category; this.a = a; this.b = b;
            this.expectedSimilarity = cos; this.expectedOutcome = expectedOutcome;
            this.expectCandidate = expectCandidate; this.crossPartition = crossPartition;
        }
    }

    private static List<PairSpec> labeledPairs() {
        List<PairSpec> list = new ArrayList<>();
        list.add(new PairSpec("paraphrase",
                "A cat rests quietly on the woven mat beside the window.",
                "A feline sits calmly on the rug near the window frame.",
                0.90, "RELATED", true, true));
        list.add(new PairSpec("summary",
                "The distributed preparation pipeline streams records through disk backed indexes, verifies checksums, writes canonical archives and reports detailed diagnostics for every stage.",
                "The pipeline streams records, verifies checksums, writes canonical archives and reports diagnostics.",
                0.88, "RELATED", true, false));
        list.add(new PairSpec("translation",
                "The library preserves every source record without silent truncation.",
                "La biblioteca conserva cada registro de origen sin truncamiento silencioso.",
                0.88, "RELATED", true, true));
        list.add(new PairSpec("derived",
                "The document explains how a distributed cache invalidates stale entries after writes.",
                "Question: how does a distributed cache invalidate stale entries after writes?",
                0.78, "REVIEW", true, false));
        list.add(new PairSpec("terminology",
                "The patient presents with acute dyspnea and elevated troponin levels.",
                "Acute shortness of breath with raised cardiac troponin indicates myocardial injury.",
                0.75, "REVIEW", true, false));
        list.add(new PairSpec("boilerplate",
                "Licensed under the Apache License Version 2.0 you may not use this file except in compliance with the License.",
                "Licensed under the Apache License Version 2.0 you may not use this file except in compliance with the License.",
                0.995, "DUPLICATE", true, false));
        list.add(new PairSpec("same-topic",
                "This article compares several database indexing strategies for write heavy workloads.",
                "This article compares several database indexing strategies for read heavy analytics queries.",
                0.62, "UNRELATED", false, false));
        list.add(new PairSpec("multilingual-distinct",
                "Bonjour tout le monde, comment allez vous aujourd hui?",
                "今天天气很好我们一起去公园散步吧。",
                0.10, "UNRELATED", false, false));
        list.add(new PairSpec("unrelated",
                "Volcanic eruptions release ash clouds and lava flows.",
                "The quarterly accounting report lists office furniture expenses.",
                0.05, "UNRELATED", false, false));
        return list;
    }

    private static final class LabeledProvider implements SemanticEmbeddingProvider {
        final Map<String, float[]> vectors = new HashMap<>();
        final String model;
        int calls;

        LabeledProvider(List<PairSpec> pairs, int dims, String model) {
            this.model = model;
            int n = pairs.size();
            for (int i = 0; i < n; i++) {
                PairSpec p = pairs.get(i);
                int base = i * 4;
                int axisA = base % dims;
                int axisB = (base + 1) % dims;
                float[] va = new float[dims];
                va[axisA] = 1.0f;
                if (p.expectCandidate) {
                    // Avoid the duplicate axis conflict for identical boilerplate vectors.
                    float[] vb = new float[dims];
                    if ("DUPLICATE".equals(p.expectedOutcome)) {
                        vb[axisA] = 1.0f;
                    } else {
                        double c = p.expectedSimilarity;
                        vb[axisA] = (float) c;
                        vb[axisB] = (float) Math.sqrt(Math.max(0.0, 1.0 - c * c));
                    }
                    vectors.put(p.a, va);
                    vectors.put(p.b, vb);
                } else {
                    // Negative pairs share orthogonal axes with a controlled cosine.
                    double c = p.expectedSimilarity;
                    float[] vb = new float[dims];
                    int axisC = (base + 2) % dims;
                    int axisD = (base + 3) % dims;
                    // Keep negative pair cosine low by placing vectors on orthogonal axes
                    // (or small controlled overlap for same-topic).
                    if (c > 0.01) {
                        va[axisA] = (float) c;
                        va[axisB] = (float) Math.sqrt(Math.max(0.0, 1.0 - c * c));
                    }
                    vb[axisC] = 1.0f;
                    vectors.put(p.a, va);
                    vectors.put(p.b, vb);
                }
            }
        }

        @Override public String method() { return "injected-labeled-provider"; }
        @Override public String modelId() { return model; }

        @Override
        public List<float[]> embed(List<String> texts) {
            calls++;
            List<float[]> out = new ArrayList<>();
            for (String t : texts) {
                float[] v = vectors.get(t);
                if (v == null) {
                    v = new float[32];
                    v[0] = 1.0f;
                }
                out.add(v.clone());
            }
            return out;
        }
    }

    @Test
    public void labeledSemanticBenchmarkMeasuresOutcomesAndProvenance() throws Exception {
        List<PairSpec> pairs = labeledPairs();
        int dims = 128;
        LabeledProvider provider = new LabeledProvider(pairs, dims, "labeled-test-model");
        List<NormalizedSample> train = new ArrayList<>();
        List<NormalizedSample> val = new ArrayList<>();
        List<NormalizedSample> allOrder = new ArrayList<>();
        Map<String, IndexedSample> byText = new LinkedHashMap<>();
        List<String> pending = new ArrayList<>();
        for (PairSpec p : pairs) {
            pending.add(p.a);
            pending.add(p.b);
        }
        // First 16 records in training, remaining 2 val? Use 16/4 to exercise cross-partition.
        for (String text : pending) {
            if (train.size() < 16) {
                NormalizedSample s = NormalizedSample.createTextSample(text, "train-" + train.size());
                train.add(s);
                allOrder.add(s);
            } else {
                NormalizedSample s = NormalizedSample.createTextSample(text, "val-" + val.size());
                val.add(s);
                allOrder.add(s);
            }
        }
        // Records were written in pending order (all pairs first 16 train, last 4 val),
        // so combined stage index order equals 2*i / 2*i+1 even for identical texts.
        for (int i = 0; i < pairs.size(); i++) {
            pairs.get(i).indexA = i * 2;
            pairs.get(i).indexB = i * 2 + 1;
        }
        Path work = tempFolder.newFolder("semantic_stage_work").toPath();
        Path dataDir = tempFolder.newFolder("semantic_stage_spools").toPath();
        File trainSpool = dataDir.resolve("train.jsonl").toFile();
        File valSpool = dataDir.resolve("val.jsonl").toFile();
        writeSpool(trainSpool, train);
        writeSpool(valSpool, val);
        byte[] trainBefore = Files.readAllBytes(trainSpool.toPath());
        byte[] valBefore = Files.readAllBytes(valSpool.toPath());

        SemanticSimilarityConfig cfg = new SemanticSimilarityConfig();
        cfg.setEnabled(true);
        cfg.setModelId("labeled-test-model");
        cfg.setExhaustiveComparison(true);
        cfg.setDuplicateThreshold(0.95);
        cfg.setRelatedThreshold(0.85);
        cfg.setReviewThreshold(0.70);
        cfg.setRemoveDuplicates(true); // must be refused: records always preserved
        SemanticSimilarityStage.StageResult result = SemanticSimilarityStage.run(
                trainSpool, valSpool, work, cfg, provider);
        assertEquals("COMPLETED", result.report.optString("status"));
        assertTrue(result.available);
        assertEquals("injected-labeled-provider", result.report.optString("method"));
        assertEquals("labeled-test-model", result.report.optString("model"));
        assertEquals("PRESERVE_ALL_RECORDS", result.report.optString("removalPolicy"));
        assertEquals(0, result.report.optLong("autoRemovedRecords"));
        assertTrue(result.report.optString("removeDuplicatesPolicy").startsWith("REFUSED_NO_VERIFIED_POLICY"));
        assertNotNull(result.pairReportFile);
        assertTrue(result.pairReportFile.isFile());
        assertTrue(java.util.Arrays.equals(trainBefore, Files.readAllBytes(trainSpool.toPath())));
        assertTrue(java.util.Arrays.equals(valBefore, Files.readAllBytes(valSpool.toPath())));

        Map<String, JSONObject> pairByIndexes = new HashMap<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(result.pairReportFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                JSONObject p = new JSONObject(line);
                int ia = p.getInt("indexA"), ib = p.getInt("indexB");
                pairByIndexes.put(Math.min(ia, ib) + ":" + Math.max(ia, ib), p);
                assertEquals("PRESERVED_NOT_REMOVED", p.optString("decision"));
                assertTrue(p.has("score"));
                assertTrue(p.has("method"));
                assertTrue(p.has("model"));
                assertTrue(p.has("thresholds"));
                assertTrue(p.has("partitionA"));
                assertTrue(p.has("partitionB"));
            }
        }

        // Per-category precision/recall/FN/FP over labeled pairs.
        Map<String, int[]> categoryCounts = new LinkedHashMap<>(); // TP, FP, FN, TN
        for (PairSpec p : pairs) {
            String key = Math.min(p.indexA, p.indexB) + ":" + Math.max(p.indexA, p.indexB);
            JSONObject rec = pairByIndexes.get(key);
            String actualOutcome = rec == null ? "UNRELATED" : rec.getString("outcome");
            boolean actualCandidate = !"UNRELATED".equals(actualOutcome);
            int[] c = categoryCounts.computeIfAbsent(p.category, k -> new int[4]);
            if (p.expectCandidate) {
                if (actualCandidate) c[0]++; else c[2]++; // TP / FN
            } else {
                if (actualCandidate) c[1]++; else c[3]++; // FP / TN
            }
            // Exact outcome assertions for clear cases.
            if ("DUPLICATE".equals(p.expectedOutcome)) {
                assertEquals("boilerplate duplicate outcome", "DUPLICATE", actualOutcome);
            }
            if ("UNRELATED".equals(p.expectedOutcome)) {
                assertEquals("negative pair '" + p.category + "' must remain out of candidate thresholds",
                        "UNRELATED", actualOutcome);
            } else if ("REVIEW".equals(p.expectedOutcome)) {
                assertEquals("derived/terminology should be REVIEW", "REVIEW", actualOutcome);
            } else if ("RELATED".equals(p.expectedOutcome)) {
                assertEquals("paraphrase/summary/translation should be RELATED", "RELATED", actualOutcome);
            }
        }
        for (Map.Entry<String, int[]> e : categoryCounts.entrySet()) {
            int[] c = e.getValue();
            double precision = (c[0] + c[1]) == 0 ? 1.0 : (double) c[0] / (c[0] + c[1]);
            double recall = (c[0] + c[2]) == 0 ? 1.0 : (double) c[0] / (c[0] + c[2]);
            assertEquals("category " + e.getKey() + " should have no false negatives", 0, c[2]);
            assertEquals("category " + e.getKey() + " should have no false positives", 0, c[1]);
            assertTrue(precision >= 0.99 && recall >= 0.99);
        }
        assertEquals(9, categoryCounts.size());
        assertTrue(result.report.optLong("crossPartitionCandidatePairsBeforeGrouping") > 0);
        assertEquals(1, result.report.optJSONObject("outcomes").optLong("DUPLICATE"));
        assertEquals(3, result.report.optJSONObject("outcomes").optLong("RELATED"));
        assertEquals(2, result.report.optJSONObject("outcomes").optLong("REVIEW"));
        // Source records are preserved: no removal, no mutation by the stage itself.
        assertEquals(train.size() + val.size(), result.report.optLong("recordsProcessed"));
    }

    @Test
    public void semanticStageGroupsCandidatesAtomicallyAndPersistsProvenanceInArtifact() throws Exception {
        File sourceDir = tempFolder.newFolder("semantic_pipeline_source");
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String a = "Semantic group " + i + " main document describes distributed storage engine number " + i + " with checksums and replication.";
            String b = "Semantic group " + i + " near duplicate variant describes distributed storage engine number " + i + " with checksums and replication.";
            File fa = new File(sourceDir, String.format("g%02d_a.txt", i));
            File fb = new File(sourceDir, String.format("g%02d_b.txt", i));
            Files.writeString(fa.toPath(), a, StandardCharsets.UTF_8);
            Files.writeString(fb.toPath(), b, StandardCharsets.UTF_8);
            texts.add(a); texts.add(b);
        }
        // Map near-duplicate variants to a high-cosine vector shared across each pair.
        // Use distinct axes per group to avoid cross-group similarity.
        int dim = 128;
        FixedTextProvider fp = new FixedTextProvider(dim, "semantic-pipeline-model");
        for (int i = 0; i < 20; i++) {
            float[] va = new float[dim];
            va[(i * 2) % dim] = 1f;
            float[] vb = new float[dim];
            vb[(i * 2) % dim] = 0.96f;
            vb[(i * 2 + 1) % dim] = (float) Math.sqrt(1.0 - 0.96 * 0.96);
            fp.put(texts.get(i * 2), va);
            fp.put(texts.get(i * 2 + 1), vb);
        }
        File outDir = tempFolder.newFolder("semantic_pipeline_out");
        SemanticSimilarityConfig cfg = new SemanticSimilarityConfig();
        cfg.setEnabled(true);
        cfg.setModelId("semantic-pipeline-model");
        cfg.setExhaustiveComparison(true);
        cfg.setDuplicateThreshold(0.98);
        cfg.setRelatedThreshold(0.85);
        cfg.setReviewThreshold(0.70);
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setValidationSplitRatio(0.5);
        ctx.setSemanticSimilarityConfig(cfg);
        ctx.setSemanticEmbeddingProvider(fp);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, sourceDir.getAbsolutePath(), "FOLDER")), ctx, outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        File artifactFile = new File(result.getOutputPath());
        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        JSONObject report = meta.getQualificationReport();
        JSONObject sem = report.optJSONObject("semanticSimilarity");
        assertNotNull(sem);
        assertEquals("COMPLETED", sem.optString("status"));
        assertTrue(sem.getBoolean("repartitioned"));
        assertEquals(0, sem.optLong("crossPartitionCandidatePairsAfterGrouping"));
        assertTrue(sem.getLong("crossPartitionCandidatePairsBeforeGrouping") > 0);
        assertEquals("PRESERVE_ALL_RECORDS", sem.optString("removalPolicy"));
        assertEquals(0, sem.optLong("autoRemovedRecords"));
        assertEquals("semantic-pipeline-model", sem.optString("model"));
        assertEquals("injected-fixed-provider", sem.optString("method"));
        assertTrue(sem.has("thresholds"));
        assertEquals(true, report.optJSONObject("leakage").optBoolean("verified"));

        // All original records preserved and every grouped pair is partition-atomic.
        EvoDatasetArtifact full = EvoDatasetArtifact.load(artifactFile);
        assertEquals(40, full.getTrainSamples().size() + full.getValSamples().size());
        Map<String, String> partitionByText = new HashMap<>();
        Map<String, String> groupByText = new HashMap<>();
        List<NormalizedSample> all = new ArrayList<>();
        all.addAll(full.getTrainSamples()); all.addAll(full.getValSamples());
        for (NormalizedSample s : all) {
            String key = s.toFullText().trim();
            partitionByText.put(key, String.valueOf(s.getMetadata().get("partition")));
            groupByText.put(key, String.valueOf(s.getMetadata().get("partitionGroupKey")));
        }
        for (int i = 0; i < 20; i++) {
            String a = texts.get(i * 2).trim();
            String b = texts.get(i * 2 + 1).trim();
            assertTrue("record preserved: group " + i, partitionByText.containsKey(a) && partitionByText.containsKey(b));
            assertEquals("semantic pair must remain in one partition", partitionByText.get(a), partitionByText.get(b));
            assertEquals("semantic pair must share atomic group key", groupByText.get(a), groupByText.get(b));
            assertTrue(groupByText.get(a).startsWith("semanticcluster:"));
        }
        // Pair report must be persisted inside the canonical artifact.
        assertNotNull("semantic report entry checksum persisted", meta.getSemanticReportSha256());
        boolean foundEntry = false;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(artifactFile), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if ("semantic_report.jsonl".equals(e.getName())) {
                    foundEntry = true;
                    String content = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    assertTrue(content.contains("\"score\""));
                    assertTrue(content.contains("\"outcome\""));
                    assertTrue(content.contains("\"decision\":\"PRESERVED_NOT_REMOVED\""));
                }
            }
        }
        assertTrue("semantic_report.jsonl entry must be stored in .evodata", foundEntry);
    }

    private static final class FixedTextProvider implements SemanticEmbeddingProvider {
        final Map<String, float[]> vecs = new HashMap<>();
        final int dim;
        final String model;
        FixedTextProvider(int dim, String model) { this.dim = dim; this.model = model; }
        void put(String text, float[] v) { vecs.put(text, v); }
        @Override public String method() { return "injected-fixed-provider"; }
        @Override public String modelId() { return model; }
        @Override public List<float[]> embed(List<String> texts) {
            List<float[]> out = new ArrayList<>();
            for (String t : texts) {
                float[] v = vecs.get(t.trim());
                if (v == null) {
                    for (Map.Entry<String, float[]> e : vecs.entrySet()) {
                        if (e.getKey().contains(t) || t.contains(e.getKey())) { v = e.getValue(); break; }
                    }
                }
                if (v == null) {
                    v = new float[dim];
                    v[dim - 1] = 1f;
                }
                out.add(v.clone());
            }
            return out;
        }
    }

    @Test
    public void unavailableSemanticStageIsReportedHonestlyAndLeavesRecordsUntouched() throws Exception {
        File sourceDir = tempFolder.newFolder("semantic_unavailable_source");
        for (int i = 0; i < 30; i++) {
            File f = new File(sourceDir, String.format("u%02d.txt", i));
            Files.writeString(f.toPath(), "Unavailable semantic test document " + i
                    + " contains natural language prose suitable for the pipeline. Unique "
                    + (7919 * i + 3) + " value.", StandardCharsets.UTF_8);
        }
        SemanticSimilarityConfig cfg = new SemanticSimilarityConfig();
        cfg.setEnabled(true);
        cfg.setBaseUrl("http://127.0.0.1:1");
        cfg.setModelId("missing-model");
        cfg.setTimeoutMs(500);
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setSemanticSimilarityConfig(cfg);
        File outDir = tempFolder.newFolder("semantic_unavailable_out");
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, sourceDir.getAbsolutePath(), "FOLDER")), ctx, outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertEquals(30, result.getRecordsAccepted());
        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(new File(result.getOutputPath()));
        JSONObject qual = meta.getQualificationReport();
        JSONObject sem = qual.optJSONObject("semanticSimilarity");
        assertNotNull(sem);
        assertEquals("UNAVAILABLE", sem.optString("status"));
        assertFalse(sem.optBoolean("available", true));
        assertTrue(sem.optString("reason").length() > 0);
        assertTrue(qual.getJSONArray("warnings").toString().contains("SEMANTIC_SIMILARITY_UNAVAILABLE"));
        assertFalse("UNAVAILABLE semantic stage must not reject the dataset",
                "REJECTED".equals(qual.optString("verdict")));
        assertEquals(null, meta.getSemanticReportSha256());
        EvoDatasetArtifact full = EvoDatasetArtifact.load(new File(result.getOutputPath()));
        assertEquals(30, full.getReportedTrainSampleCount() + full.getReportedValSampleCount());
    }

    @Test
    public void enrHttpEmbeddingProviderUsesExistingEmbedRouteWithOpenAiFallback() throws Exception {
        try (MockHttpServer server = new MockHttpServer()) {
            server.start();
            SemanticSimilarityConfig cfg = new SemanticSimilarityConfig();
            cfg.setBaseUrl("http://127.0.0.1:" + server.port());
            cfg.setModelId("local-embed-model");
            EnrHttpEmbeddingProvider provider = new EnrHttpEmbeddingProvider(cfg);
            List<float[]> out = provider.embed(List.of("alpha", "beta"));
            assertEquals(2, out.size());
            assertEquals(3, out.get(0).length);
            assertEquals(0.5f, out.get(0)[0], 0.0001f);
            assertTrue(server.lastBody.contains("\"model\":\"local-embed-model\""));
            assertEquals("enr-http:/api/embed", provider.method());

            // Fallback /v1/embeddings when /api/embed is not implemented.
            server.embedNotFound = true;
            List<float[]> fallback = provider.embed(List.of("gamma"));
            assertEquals(1, fallback.size());
            assertEquals(0.25f, fallback.get(0)[0], 0.0001f);
            assertEquals("enr-http:/v1/embeddings", provider.method());

            // Missing model configuration must fail explicitly (never fabricate embeddings).
            SemanticSimilarityConfig noModel = new SemanticSimilarityConfig();
            noModel.setBaseUrl("http://127.0.0.1:" + server.port());
            noModel.setModelId("");
            try {
                new EnrHttpEmbeddingProvider(noModel).embed(List.of("x"));
                fail("expected explicit missing-model failure");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("No ENR embedding model"));
            }
        }
        // Unreachable endpoint must throw, not fabricate.
        SemanticSimilarityConfig dead = new SemanticSimilarityConfig();
        dead.setBaseUrl("http://127.0.0.1:1");
        dead.setModelId("m");
        dead.setTimeoutMs(300);
        try {
            new EnrHttpEmbeddingProvider(dead).embed(List.of("x"));
            fail("expected connection failure");
        } catch (Exception expected) {
            assertTrue(expected.getMessage() != null && !expected.getMessage().isEmpty());
        }
    }

    @Test
    public void enrHttpProviderSupportsLegacyEndpointRetryAndFailureProvenance() throws Exception {
        try (MockHttpServer server = new MockHttpServer()) {
            server.embedNotFound = true;
            server.openAiNotFound = true;
            server.legacyMode = true;
            server.start();
            SemanticSimilarityConfig cfg = new SemanticSimilarityConfig();
            cfg.setBaseUrl("http://127.0.0.1:" + server.port());
            cfg.setModelId("local-embed-model");
            cfg.setMaxRetries(1);
            cfg.setRetryDelayMs(5);
            EnrHttpEmbeddingProvider provider = new EnrHttpEmbeddingProvider(cfg);
            List<float[]> out = provider.embed(List.of("legacy-a", "legacy-b"));
            assertEquals(2, out.size());
            assertEquals(3, out.get(0).length);
            assertEquals("enr-http:/api/embeddings", provider.method());
            JSONObject prov = provider.provenance();
            assertEquals("enr-http:/api/embeddings", prov.optString("endpoint"));
            assertTrue(prov.optLong("endpointFallbacks") >= 2);
            assertEquals(3, prov.optInt("vectorDimension"));
            assertEquals(0, prov.optLong("failedRequests"));

            // Server restart/transient 503: provider retries and recovers, recording provenance.
            server.embedNotFound = false;
            server.openAiNotFound = false;
            server.legacyMode = false;
            server.failFirstRequests = 1;
            server.failStatus = 503;
            EnrHttpEmbeddingProvider retryProvider = new EnrHttpEmbeddingProvider(cfg);
            List<float[]> retried = retryProvider.embed(List.of("after-restart"));
            assertEquals(1, retried.size());
            // fixed-size successful mock returns two embeddings for /api/embed only when body has two inputs;
            // server response adapts to input count below.
            JSONObject retryProv = retryProvider.provenance();
            assertEquals("enr-http:/api/embed", retryProv.optString("endpoint"));
            assertTrue("retry count must be recorded", retryProv.optLong("retries") >= 1);
            assertTrue("restart recovery must be recorded", retryProv.optLong("serverRestartRecoveries") >= 1);

            // Malformed JSON response is an explicit failure, never zero-vector success.
            server.malformed = true;
            EnrHttpEmbeddingProvider badProvider = new EnrHttpEmbeddingProvider(cfg);
            try {
                badProvider.embed(List.of("bad-json"));
                fail("malformed embedding response must fail");
            } catch (Exception expected) {
                assertTrue(expected.getMessage().toLowerCase(Locale.ROOT).contains("invalid")
                        || expected.getMessage().toLowerCase(Locale.ROOT).contains("json"));
            }
            assertTrue(badProvider.provenance().optLong("failedRequests") >= 1);
            server.malformed = false;

            // HTTP 500 permanent failure (after retries) is explicit and counted.
            server.embedNotFound = false;
            server.openAiNotFound = false;
            server.legacyMode = false;
            server.failStatus = 500;
            server.failFirstRequests = 100;
            EnrHttpEmbeddingProvider errProvider = new EnrHttpEmbeddingProvider(cfg);
            try {
                errProvider.embed(List.of("http-error"));
                fail("HTTP 500 must fail");
            } catch (Exception expected) {
                assertTrue(expected.getMessage().contains("500"));
            }
            assertTrue(errProvider.provenance().optLong("failedRequests") >= 1);
        }
    }

    @Test
    public void semanticStageReportsProviderFailureAsUnavailableNotZeroSimilarity() throws Exception {
        File dir = tempFolder.newFolder("semantic_failure");
        File train = new File(dir, "train.jsonl");
        File val = new File(dir, "val.jsonl");
        writeSpool(train, List.of(NormalizedSample.createTextSample("Failure test document one about systems.", "1")));
        writeSpool(val, List.of(NormalizedSample.createTextSample("Failure test document two about systems.", "2")));
        SemanticSimilarityConfig cfg = new SemanticSimilarityConfig();
        cfg.setEnabled(true);
        cfg.setModelId("failure-model");
        cfg.setExhaustiveComparison(true);
        SemanticEmbeddingProvider failing = new SemanticEmbeddingProvider() {
            @Override public String method() { return "failing-provider"; }
            @Override public String modelId() { return "failure-model"; }
            @Override public List<float[]> embed(List<String> texts) { throw new IllegalStateException("simulated provider outage"); }
        };
        Path work = tempFolder.newFolder("semantic_failure_work").toPath();
        SemanticSimilarityStage.StageResult result = SemanticSimilarityStage.run(train, val, work,
                cfg, failing, () -> false);
        assertEquals("UNAVAILABLE", result.report.optString("status"));
        assertFalse(result.available);
        assertTrue(result.report.optString("reason").contains("simulated provider outage"));
        assertEquals(1, result.report.optLong("failureCount"));
        assertEquals(0, result.report.optJSONObject("outcomes").optLong("DUPLICATE"));
        assertEquals(0, result.report.optJSONObject("outcomes").optLong("RELATED"));
        assertNull(result.pairReportFile);
        // No partial temporary report should remain.
        assertFalse(new File(work.toFile(), "semantic_report.jsonl").exists());
        assertFalse(new File(work.toFile(), "semantic.groups.tsv").exists());
    }

    @Test
    public void semanticStageCancellationAbortsCleanlyAndPreservesPreviousArtifact() throws Exception {
        File sourceDir = tempFolder.newFolder("semantic_cancel_src");
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String a = "Cancellation semantic document " + i + " group pair main with unique content " + (i * 37 + 1) + ".";
            String b = "Cancellation semantic document " + i + " near variant with unique content " + (i * 37 + 2) + ".";
            Files.writeString(new File(sourceDir, String.format("c%02d_a.txt", i)).toPath(), a, StandardCharsets.UTF_8);
            Files.writeString(new File(sourceDir, String.format("c%02d_b.txt", i)).toPath(), b, StandardCharsets.UTF_8);
            texts.add(a); texts.add(b);
        }
        File outDir = tempFolder.newFolder("semantic_cancel_out");
        File target = new File(outDir, "cancel_target.evodata");
        // First produce a previous valid artifact (semantic disabled), preserving it through cancellation.
        DatasetPreparationContext baselineCtx = new DatasetPreparationContext(0, null);
        baselineCtx.setTargetOutputFile(target);
        DatasetPreparationResult baseline = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, sourceDir.getAbsolutePath(), "FOLDER")), baselineCtx, outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, baseline.getStatus());
        assertTrue(target.isFile());
        byte[] previousBytes = Files.readAllBytes(target.toPath());

        java.util.concurrent.atomic.AtomicBoolean cancelFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
        SemanticSimilarityConfig cfg = new SemanticSimilarityConfig();
        cfg.setEnabled(true);
        cfg.setModelId("cancel-model");
        cfg.setExhaustiveComparison(true);
        cfg.setBatchSize(2);
        SemanticEmbeddingProvider provider = new SemanticEmbeddingProvider() {
            @Override public String method() { return "cancel-provider"; }
            @Override public String modelId() { return "cancel-model"; }
            @Override public List<float[]> embed(List<String> batch) {
                cancelFlag.set(true); // cancellation triggered during semantic analysis
                List<float[]> out = new ArrayList<>();
                for (int i = 0; i < batch.size(); i++) out.add(new float[]{1f, 0f, 0f});
                return out;
            }
        };
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setTargetOutputFile(target);
        ctx.setSemanticSimilarityConfig(cfg);
        ctx.setSemanticEmbeddingProvider(provider);
        ctx.setCancellationSupplier(cancelFlag::get);
        DatasetPreparationResult cancelled = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, sourceDir.getAbsolutePath(), "FOLDER")), ctx, outDir);
        assertEquals(DatasetPreparationResult.Status.CANCELLED, cancelled.getStatus());
        assertTrue("previous valid artifact must remain byte-identical after semantic cancellation",
                java.util.Arrays.equals(previousBytes, Files.readAllBytes(target.toPath())));
        assertFalse("cancelled artifact write must not leave deterministic temp artifacts named target.evodata.tmp",
                new File(target.getAbsolutePath() + ".tmp").exists());
    }

    private static final class MockHttpServer implements AutoCloseable {
        volatile boolean embedNotFound;
        volatile boolean openAiNotFound;
        volatile boolean legacyMode;
        volatile boolean malformed;
        volatile int failFirstRequests;
        volatile int failStatus = 503;
        volatile String lastBody = "";
        private ServerSocket socket;
        private Thread thread;
        private volatile boolean running = true;

        int port() { return socket.getLocalPort(); }

        void start() throws Exception {
            socket = new ServerSocket(0);
            thread = new Thread(() -> {
                while (running) {
                    try (Socket s = socket.accept()) {
                        handle(s);
                    } catch (Exception ignored) {
                        if (!running) break;
                    }
                }
            }, "mock-enr-http");
            thread.setDaemon(true);
            thread.start();
        }

        private void handle(Socket s) throws Exception {
            InputStream in = s.getInputStream();
            StringBuilder req = new StringBuilder();
            int prev = -1, c;
            while ((c = in.read()) >= 0) {
                req.append((char) c);
                if (req.length() >= 4 && req.substring(req.length() - 4).equals("\r\n\r\n")) break;
            }
            String header = req.toString();
            int length = 0;
            for (String line : header.split("\r\n")) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    length = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                }
            }
            byte[] bodyBytes = in.readNBytes(length);
            lastBody = new String(bodyBytes, StandardCharsets.UTF_8);
            String path = header.split(" ")[1];
            int status = 200;
            String response;
            int inputCount = 1;
            try {
                JSONObject bodyJson = new JSONObject(lastBody);
                if (bodyJson.has("input")) {
                    if (bodyJson.get("input") instanceof JSONArray arr) inputCount = Math.max(1, arr.length());
                    else inputCount = 1;
                }
            } catch (Exception ignored) {}
            if (failFirstRequests > 0) {
                failFirstRequests--;
                status = failStatus;
                response = "{\"error\":\"temporary server failure\"}";
            } else if (malformed) {
                response = "{not-json";
            } else if (path.equals("/api/embed")) {
                if (embedNotFound) {
                    status = 404;
                    response = "{\"error\":\"not found\"}";
                } else {
                    JSONArray embs = new JSONArray();
                    for (int i = 0; i < inputCount; i++) {
                        embs.put(new JSONArray(List.of(0.5, 0.5, 0.5)));
                    }
                    response = new JSONObject().put("model", "local-embed-model").put("embeddings", embs).toString();
                }
            } else if (path.equals("/v1/embeddings")) {
                if (openAiNotFound) {
                    status = 404;
                    response = "{\"error\":\"not found\"}";
                } else {
                    JSONArray data = new JSONArray();
                    for (int i = 0; i < inputCount; i++) {
                        data.put(new JSONObject().put("index", i)
                                .put("embedding", new JSONArray(List.of(0.25, 0.5, 0.75))));
                    }
                    response = new JSONObject().put("object", "list").put("data", data).toString();
                }
            } else if (path.equals("/api/embeddings") && legacyMode) {
                response = "{\"embedding\":[0.125,0.25,0.5]}";
            } else {
                status = 404;
                response = "{\"error\":\"unknown\"}";
            }
            byte[] resp = response.getBytes(StandardCharsets.UTF_8);
            OutputStream out = s.getOutputStream();
            out.write(("HTTP/1.1 " + status + " OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + resp.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(resp);
            out.flush();
        }

        @Override
        public void close() throws Exception {
            running = false;
            if (socket != null) socket.close();
        }
    }

    private static void writeSpool(File file, List<NormalizedSample> samples) throws Exception {
        try (java.io.BufferedWriter w = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
            for (NormalizedSample s : samples) {
                w.write(s.toJsonLine());
                w.write('\n');
            }
        }
    }

    private static final class IndexedSample {
        final NormalizedSample sample;
        IndexedSample(NormalizedSample s) { this.sample = s; }
    }
}
