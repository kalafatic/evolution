package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.service.EnrHttpEmbeddingProvider;
import eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig;
import eu.kalafatic.evolution.forge.data.impl.service.SemanticSimilarityStage;

import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Live ENR embedding integration. Skipped when no live ENR server/model is available.
 * Uses the actual running ENR HTTP API and a real embedding model; no mock provider.
 *
 * <p>Model selection: system property/env {@code evolution.test.enr.model} or
 * {@code ENR_TEST_MODEL}; defaults to MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0 only when the
 * live server advertises it. Base URL: {@code evolution.test.enr.url} / {@code ENR_TEST_URL}
 * or {@code http://127.0.0.1:28780}. Use {@code -Devolution.test.enr.force=true} to force
 * failure instead of skip when explicitly requested in a live verification run.</p>
 */
public class LiveEnrSemanticIntegrationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static String baseUrl() {
        String v = System.getProperty("evolution.test.enr.url", System.getenv("ENR_TEST_URL"));
        return (v == null || v.isBlank()) ? "http://127.0.0.1:28780" : v.trim();
    }

    private static String model() {
        String v = System.getProperty("evolution.test.enr.model", System.getenv("ENR_TEST_MODEL"));
        return (v == null || v.isBlank()) ? "MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0" : v.trim();
    }

    private static boolean force() {
        return Boolean.parseBoolean(System.getProperty("evolution.test.enr.force", "false"));
    }

    private static JSONObject postJson(String url, JSONObject body, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        try (java.io.OutputStream out = conn.getOutputStream()) { out.write(bytes); }
        int status = conn.getResponseCode();
        java.io.InputStream in = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
        String text = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        if (status < 200 || status >= 300) throw new IllegalStateException("HTTP " + status + ": " + text);
        return new JSONObject(text);
    }

    private static final class Pair {
        final String category; final String a; final String b; final String expected; // RELATED/DUPLICATE/REVIEW/UNRELATED
        Pair(String category, String a, String b, String expected) {
            this.category = category; this.a = a; this.b = b; this.expected = expected;
        }
    }

    private static List<Pair> labeledPairs() {
        List<Pair> pairs = new ArrayList<>();
        pairs.add(new Pair("exact_duplicate",
                "Licensed under the Apache License Version 2.0 you may not use this file except in compliance with the License.",
                "Licensed under the Apache License Version 2.0 you may not use this file except in compliance with the License.",
                "DUPLICATE"));
        pairs.add(new Pair("normalized_duplicate",
                "Licensed under the Apache License, Version 2.0 you may not use this file except in compliance with the License.",
                "Licensed under the Apache License Version 2.0 you may not use this file except in compliance with the License.",
                "DUPLICATE"));
        pairs.add(new Pair("lexical_near_duplicate",
                "The quick brown fox jumps over the lazy dog in the forest.",
                "The quick brown fox leaps over the lazy dog in the forest.",
                "DUPLICATE_OR_RELATED"));
        pairs.add(new Pair("paraphrase",
                "The cat sits quietly on the woven mat beside the window.",
                "A feline rests calmly on the rug near the window frame.",
                "RELATED"));
        pairs.add(new Pair("summary",
                "The distributed preparation pipeline streams records through disk backed indexes, verifies checksums, writes canonical archives and reports detailed diagnostics for every stage of processing.",
                "The pipeline streams records, verifies checksums, writes canonical archives and reports diagnostics.",
                "RELATED"));
        pairs.add(new Pair("translation",
                "The library preserves every source record without silent truncation.",
                "La biblioteca conserva cada registro de origen sin truncamiento silencioso.",
                "RELATED"));
        pairs.add(new Pair("derived",
                "A distributed cache invalidates stale entries after writes.",
                "How does a distributed cache invalidate stale entries after writes?",
                "RELATED_OR_REVIEW"));
        pairs.add(new Pair("technical_terminology",
                "The patient presents with acute dyspnea and elevated troponin levels.",
                "Acute shortness of breath with raised cardiac troponin indicates myocardial injury.",
                "RELATED_OR_REVIEW"));
        pairs.add(new Pair("same_topic_unrelated",
                "Database indexing strategies for write-heavy transaction workloads.",
                "Database indexing strategies for read-heavy analytics queries.",
                "UNRELATED"));
        pairs.add(new Pair("unrelated",
                "Volcanic eruptions release ash clouds and lava flows.",
                "The quarterly accounting report lists office furniture expenses.",
                "UNRELATED"));
        pairs.add(new Pair("multilingual_distinct",
                "Der Bericht beschreibt die Qualitätsmetriken und bestätigt die Vollständigkeit der Daten.",
                "The quarterly accounting report lists office furniture expenses.",
                "UNRELATED"));
        return pairs;
    }

    @Test
    public void liveEnrEmbeddingEndpointsContractsAndSemanticBenchmark() throws Exception {
        String base = baseUrl();
        String model = model();
        boolean reachable = false;
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(base + "/api/tags").toURL().openConnection();
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(5000);
            reachable = conn.getResponseCode() == 200;
        } catch (Exception ignored) {}
        if (!reachable) {
            if (force()) throw new AssertionError("Live ENR server is not reachable at " + base);
            Assume.assumeTrue("Live ENR server is not reachable at " + base, false);
            return;
        }
        // Verify the configured model can actually embed; otherwise skip/force-fail.
        SemanticSimilarityConfig config = new SemanticSimilarityConfig();
        config.setEnabled(true);
        config.setBaseUrl(base);
        config.setModelId(model);
        config.setTimeoutMs(120000);
        config.setMaxRetries(1);
        config.setRetryDelayMs(500);
        config.setExhaustiveComparison(true);
        EnrHttpEmbeddingProvider provider = new EnrHttpEmbeddingProvider(config);
        List<float[]> probe;
        try {
            probe = provider.embed(List.of("short probe"));
        } catch (Exception ex) {
            if (force()) throw new AssertionError("Live ENR model '" + model + "' embedding failed: " + ex.getMessage(), ex);
            Assume.assumeTrue("Live ENR model '" + model + "' is unavailable: " + ex.getMessage(), false);
            return;
        }
        assertEquals(1, probe.size());
        assertTrue(probe.get(0).length > 0);
        for (float x : probe.get(0)) assertTrue(Float.isFinite(x));
        JSONObject provenance = provider.provenance();
        assertEquals(base, provenance.optString("baseUrl"));
        assertEquals(model, provenance.optString("modelConfigured"));
        assertEquals("enr-http:/api/embed", provenance.optString("endpoint"));
        assertTrue(provenance.optInt("vectorDimension") > 0);
        assertTrue(provenance.optLong("batchRequests") >= 1);
        assertEquals(0, provenance.optLong("failedRequests"));

        // Live compatibility endpoints: /api/embeddings and /v1/embeddings on the same ENR server.
        JSONObject legacyReq = new JSONObject().put("model", model).put("prompt", "compatibility probe");
        JSONObject legacyResp = postJson(base + "/api/embeddings", legacyReq, 120000);
        JSONObject legacyVec = legacyResp.optJSONArray("embedding") != null
                ? new JSONObject().put("v", legacyResp.getJSONArray("embedding")) : null;
        assertTrue("/api/embeddings must return an embedding array", legacyResp.has("embedding"));
        assertTrue(legacyResp.getJSONArray("embedding").length() > 0);
        JSONObject openAiReq = new JSONObject().put("model", model)
                .put("input", new org.json.JSONArray(List.of("compatibility probe two")));
        JSONObject openAiResp = postJson(base + "/v1/embeddings", openAiReq, 120000);
        assertTrue("/v1/embeddings must return data[].embedding",
                openAiResp.has("data") && openAiResp.getJSONArray("data").length() == 1
                        && openAiResp.getJSONArray("data").getJSONObject(0).has("embedding"));

        List<Pair> pairs = labeledPairs();
        // Build deterministic train/validation spool records directly (semantic stage benchmark).
        List<NormalizedSample> train = new ArrayList<>();
        List<NormalizedSample> val = new ArrayList<>();
        for (Pair p : pairs) {
            NormalizedSample a = NormalizedSample.createTextSample(p.a, "a-" + p.category);
            NormalizedSample b = NormalizedSample.createTextSample(p.b, "b-" + p.category);
            train.add(a);
            val.add(b);
        }
        Path work = tempFolder.newFolder("live_enr_semantic_work").toPath();
        File trainSpool = tempFolder.newFile("live_train.jsonl");
        File valSpool = tempFolder.newFile("live_val.jsonl");
        writeSpool(trainSpool, train);
        writeSpool(valSpool, val);

        config.setDuplicateThreshold(0.985);
        config.setRelatedThreshold(0.90);
        config.setReviewThreshold(0.85);
        SemanticSimilarityStage.StageResult stage = SemanticSimilarityStage.run(
                trainSpool, valSpool, work, config, provider);
        System.out.println("[LIVE-ENR] provider=" + provider.provenance());
        System.out.println("[LIVE-ENR] stageReport=" + stage.report);
        assertEquals("COMPLETED", stage.report.optString("status"));
        assertEquals("enr-http:/api/embed", stage.report.optString("endpoint"));
        assertEquals(model, stage.report.optString("embeddingModelIdentity"));
        assertTrue(stage.report.optInt("vectorDimension") > 0);
        assertEquals(0, stage.report.optJSONObject("processingCounts").optLong("failureCount"));

        Map<String, JSONObject> pairOutcomes = new LinkedHashMap<>();
        if (stage.pairReportFile != null && stage.pairReportFile.isFile()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(stage.pairReportFile), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    JSONObject p = new JSONObject(line);
                    pairOutcomes.put(p.getInt("indexA") + ":" + p.getInt("indexB"), p);
                }
            }
        }
        // Pair records: train indices 0..10, val indices 11..21; pair i = i and 11+i.
        Map<String, int[]> metrics = new LinkedHashMap<>(); // tp fp fn
        Map<String, Integer> outcomeCounts = new LinkedHashMap<>();
        int totalPairs = pairs.size();
        int aggTp = 0, aggFp = 0, aggFn = 0, aggTn = 0;
        for (int i = 0; i < pairs.size(); i++) {
            Pair p = pairs.get(i);
            int ia = i, ib = pairs.size() + i;
            JSONObject rec = pairOutcomes.get(ia + ":" + ib);
            String outcome = rec == null ? "UNRELATED" : rec.optString("outcome", "UNRELATED");
            double score = rec == null ? Double.NaN : rec.optDouble("score", Double.NaN);
            boolean expectedCandidate = !"UNRELATED".equals(p.expected);
            boolean actualCandidate = !"UNRELATED".equals(outcome);
            int[] c = metrics.computeIfAbsent(p.category, k -> new int[3]);
            outcomeCounts.merge(outcome, 1, Integer::sum);
            if (expectedCandidate && actualCandidate) { c[0]++; aggTp++; }
            else if (!expectedCandidate && actualCandidate) { c[1]++; aggFp++; }
            else if (expectedCandidate && !actualCandidate) { c[2]++; aggFn++; }
            else { aggTn++; }
            System.out.printf(Locale.ROOT, "[LIVE-ENR] category=%s expected=%s actual=%s score=%s pairCount=%d%n",
                    p.category, p.expected, outcome, Double.isNaN(score) ? "n/a" : String.format(Locale.ROOT, "%.4f", score),
                    totalPairs);
        }
        double aggPrecision = (aggTp + aggFp) == 0 ? 0.0 : (double) aggTp / (aggTp + aggFp);
        double aggRecall = (aggTp + aggFn) == 0 ? 0.0 : (double) aggTp / (aggTp + aggFn);
        double aggF1 = aggPrecision + aggRecall == 0 ? 0.0
                : 2 * aggPrecision * aggRecall / (aggPrecision + aggRecall);
        double aggAccuracy = (double) (aggTp + aggTn) / Math.max(1, totalPairs);
        assertEquals("aggregate confusion matrix must cover every labeled pair",
                totalPairs, aggTp + aggFp + aggFn + aggTn);
        System.out.printf(Locale.ROOT,
                "[LIVE-ENR][AGGREGATE] labeledPairs=%d TP=%d FP=%d FN=%d TN=%d precision=%.4f recall=%.4f f1=%.4f accuracy=%.4f outcomes=%s%n",
                totalPairs, aggTp, aggFp, aggFn, aggTn, aggPrecision, aggRecall, aggF1, aggAccuracy, outcomeCounts);
        for (Map.Entry<String, int[]> e : metrics.entrySet()) {
            int tp = e.getValue()[0], fp = e.getValue()[1], fn = e.getValue()[2];
            double precision = tp + fp == 0 ? 0.0 : (double) tp / (tp + fp);
            double recall = tp + fn == 0 ? 0.0 : (double) tp / (tp + fn);
            double f1 = precision + recall == 0 ? 0.0 : 2 * precision * recall / (precision + recall);
            System.out.printf(Locale.ROOT, "[LIVE-ENR][METRICS] category=%s n=1 TP=%d FP=%d FN=%d precision=%.3f recall=%.3f f1=%.3f%n",
                    e.getKey(), tp, fp, fn, precision, recall, f1);
        }
        assertTrue("semantic stage must preserve all records", stage.report.optLong("recordsProcessed") == pairs.size() * 2);
        assertEquals(0, stage.report.optLong("autoRemovedRecords"));
    }

    private static void writeSpool(File file, List<NormalizedSample> samples) throws Exception {
        try (java.io.BufferedWriter w = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
            for (NormalizedSample s : samples) {
                w.write(s.toJsonLine());
                w.write('\n');
            }
        }
    }
}
