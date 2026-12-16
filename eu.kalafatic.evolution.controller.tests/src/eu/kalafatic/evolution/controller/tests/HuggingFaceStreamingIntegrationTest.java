package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.tools.DatasetAcquisitionTool;
import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.downloader.DataDownloader;
import eu.kalafatic.evolution.forge.data.api.downloader.DownloadRequest;
import eu.kalafatic.evolution.forge.data.api.downloader.DownloadResult;
import eu.kalafatic.evolution.forge.data.api.preference.TrainingDataPreferences;
import eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionRequest;
import eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSource;

import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.service.TrainingDataAcquisitionServiceImpl;
import eu.kalafatic.evolution.forge.data.impl.downloader.HuggingFaceDownloader;
import eu.kalafatic.evolution.forge.data.impl.source.HuggingFaceDatasetSource;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 Hugging Face streaming acquisition integration: acquisition records flow through
 * the canonical StreamingPreparationSession into a canonical .evodata artifact, preserve
 * provenance/metadata/language/diagnostics, support lazy accepted-sample access, preserve
 * previous artifacts on cancellation, and stream fallback repository files without
 * list accumulation.
 */
public class HuggingFaceStreamingIntegrationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static DataDownloader multiPageDownloader(int pages, int rowsPerPage, int baseBytesEach) {
        return new DataDownloader() {
            @Override
            public DownloadResult download(DownloadRequest request) throws IOException {
                String url = request.getUrl();
                if (url.contains("/splits")) {
                    JSONObject splitsRoot = new JSONObject();
                    splitsRoot.put("splits", new JSONArray().put(new JSONObject()
                            .put("config", "default").put("split", "train").put("num_bytes", 100000)));
                    String splitsJson = splitsRoot.toString();
                    return new DownloadResult(200, "OK", splitsJson, splitsJson.getBytes(StandardCharsets.UTF_8), null,
                            splitsJson.length(), "application/json");
                }
                int offset = 0;
                if (url.contains("offset=")) {
                    String sub = url.substring(url.indexOf("offset=") + 7);
                    if (sub.contains("&")) sub = sub.substring(0, sub.indexOf('&'));
                    try { offset = Integer.parseInt(sub); } catch (Exception ignored) {}
                }
                JSONObject root = new JSONObject();
                JSONArray rows = new JSONArray();
                int page = offset / rowsPerPage;
                if (page < pages) {
                    for (int i = 0; i < rowsPerPage; i++) {
                        int idx = offset + i;
                        StringBuilder text = new StringBuilder();
                        text.append("HF streaming record ").append(idx).append(" unique content marker ").append(idx * 31)
                                .append(" discussing dataset preparation architecture and bounded memory pipeline.");
                        while (text.length() < baseBytesEach) text.append(" additional padding words alpha beta gamma.");
                        JSONObject row = new JSONObject();
                        row.put("text", text.toString());
                        rows.put(new JSONObject().put("row", row));
                    }
                }
                root.put("rows", rows);
                String json = root.toString();
                return new DownloadResult(200, "OK", json, json.getBytes(StandardCharsets.UTF_8), null,
                        json.getBytes(StandardCharsets.UTF_8).length, "application/json");
            }
        };
    }

    @Test
    public void huggingFaceAcquisitionStreamsToCanonicalArtifactWithMetadataAndDiagnostics() throws Exception {
        int pages = 3, rowsPerPage = 100, baseBytes = 220;
        DatasetSourceConfig cfg = new DatasetSourceConfig("HUGGING_FACE", "fake/streaming-repo");
        cfg.setSplit("train");
        cfg.setOutputDir(tempFolder.newFolder("hf_download").getAbsolutePath());
        HuggingFaceDatasetSource source = new HuggingFaceDatasetSource(cfg, multiPageDownloader(pages, rowsPerPage, baseBytes));
        File outDir = tempFolder.newFolder("hf_artifacts");
        File artifactFile = new File(outDir, "streaming.evodata");
        TrainingDataPreferences prefs = TrainingDataPreferences.builder()
                .minimumUsableBytes(20_000)
                .targetUsableBytes(20_000)
                .build();
        TrainingDataAcquisitionRequest request = new TrainingDataAcquisitionRequest()
                .setPreferences(prefs)
                .addSource(source)
                .setValidationSplitRatio(0.1)
                .setOutputDirectory(outDir)
                .setTargetArtifactFile(artifactFile);
        TrainingDataAcquisitionResult result = new TrainingDataAcquisitionServiceImpl().acquireDataset(request);
        System.out.printf(java.util.Locale.ROOT,
                "[HF-STREAMING] status=%s accepted=%d recordsRead=%d duplicates=%d rejected=%d artifact=%s lazy=%s hasArtifact=%s%n",
                result.getStatus(), result.getGlobalStats().getAcceptedRecords(), result.getGlobalStats().getTotalSamplesRead(),
                result.getGlobalStats().getDuplicateRecords(), result.getGlobalStats().getRejectedRecords(),
                result.getArtifactFile(), result.hasLazyAcceptedSamples(), result.getArtifactFile() != null);
        assertEquals(TrainingDataAcquisitionResult.Status.READY, result.getStatus());
        assertTrue(result.isTargetReached());
        assertNotNull("canonical artifact path must be published by acquisition", result.getArtifactFile());
        assertEquals(artifactFile, result.getArtifactFile());
        assertTrue("canonical artifact must exist", artifactFile.isFile());
        assertTrue("accepted samples must be lazy before explicit access", result.hasLazyAcceptedSamples());

        EvoDatasetArtifact artifact = EvoDatasetArtifact.load(artifactFile);
        assertNotNull(artifact);
        assertEquals(EvoDatasetArtifact.Status.READY, artifact.getStatus());
        JSONObject diag = artifact.getPreparationDiagnostics();
        assertNotNull("preparation diagnostics must be present in canonical artifact", diag);
        assertTrue(diag.optBoolean("streaming"));
        JSONObject leakage = diag.getJSONObject("leakageReport");
        assertTrue(leakage.getBoolean("verified"));
        assertEquals(0, leakage.getJSONObject("verification").getLong("crossPartitionGroupOverlap"));
        assertTrue(diag.has("performance"));
        assertTrue(diag.has("deduplication"));
        assertTrue(diag.has("languageDistribution"));
        JSONObject performance = diag.getJSONObject("performance");
        assertEquals(result.getGlobalStats().getTotalSamplesRead(), performance.optLong("recordsRead"));
        assertEquals(result.getGlobalStats().getAcceptedRecords(), performance.optLong("acceptedRecords"));
        assertTrue(performance.optLong("acceptedRecords") > 0);
        assertTrue(performance.optLong("stagedRecords") >= 0);

        // Validate canonical sample provenance/metadata/language/partition fields.
        List<NormalizedSample> samples = artifact.getSamples();
        assertTrue(samples.size() > 0);
        NormalizedSample first = samples.get(0);
        assertEquals("huggingface", first.getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT));
        assertEquals("fake/streaming-repo", first.getMetadata().get(CanonicalSampleMetadata.SOURCE_PATH));
        assertNotNull(first.getMetadata().get("detectedLanguage"));
        assertNotNull(first.getMetadata().get("languageConfidence"));
        assertNotNull(first.getMetadata().get("detectedScript"));
        assertTrue(String.valueOf(first.getMetadata().get("partitionGroupKey")).length() > 0);
        assertTrue("en".equals(first.getMetadata().get("detectedLanguage")) || "unknown".equals(first.getMetadata().get("detectedLanguage")));

        // Lazy sample materialization must agree with artifact counts.
        assertTrue("accepted samples should remain lazy until explicitly accessed", result.hasLazyAcceptedSamples());
        assertEquals(artifact.getStats().getAcceptedRecords(), result.getAcceptedSamples().size());
        assertFalse("explicit list access materializes the lazy view", result.hasLazyAcceptedSamples());
        assertTrue("partition counts in result must match artifact", result.getGlobalStats().getTrainingBytes() + result.getGlobalStats().getValidationBytes()
                == result.getGlobalStats().getAcceptedBytes());
    }

    @Test
    public void acquisitionCancellationPreservesPreviousValidArtifact() throws Exception {
        File outDir = tempFolder.newFolder("cancel_artifacts");
        File artifactFile = new File(outDir, "target.evodata");
        DatasetSource finite = new DatasetSource() {
            private int idx = 0;
            private final DatasetSourceConfig cfg = new DatasetSourceConfig("MOCK", "finite-cancel/repo");
            private final DatasetSourceStats st = new DatasetSourceStats();
            @Override public String getSourceName() { return "finite-cancel/repo"; }
            @Override public DatasetSourceConfig getConfig() { return cfg; }
            @Override public DatasetSourceStats getStats() { return st; }
            @Override public void initialize() {}
            @Override public boolean hasNext() { return idx < 20; }
            @Override public NormalizedSample next() {
                idx++;
                return NormalizedSample.createTextSample("Cancellation baseline record number " + idx + " with unique content " + (idx * 7), "finite-cancel/repo");
            }
            @Override public void close() {}
        };
        TrainingDataAcquisitionRequest firstReq = new TrainingDataAcquisitionRequest()
                .setMinimumUsableBytes(500)
                .addSource(finite)
                .setTargetArtifactFile(artifactFile);
        TrainingDataAcquisitionResult first = new TrainingDataAcquisitionServiceImpl().acquireDataset(firstReq);
        assertEquals(TrainingDataAcquisitionResult.Status.READY, first.getStatus());
        assertTrue(artifactFile.isFile());
        byte[] originalBytes = Files.readAllBytes(artifactFile.toPath());

        // Infinite source cancelled after a short time; previous valid artifact must remain untouched.
        DatasetSource infinite = new DatasetSource() {
            private long idx = 0;
            private final DatasetSourceConfig cfg = new DatasetSourceConfig("MOCK", "infinite-cancel/repo");
            private final DatasetSourceStats st = new DatasetSourceStats();
            @Override public String getSourceName() { return "infinite-cancel/repo"; }
            @Override public DatasetSourceConfig getConfig() { return cfg; }
            @Override public DatasetSourceStats getStats() { return st; }
            @Override public void initialize() {}
            @Override public boolean hasNext() { return true; }
            @Override public NormalizedSample next() {
                idx++;
                return NormalizedSample.createTextSample("Infinite cancellation record " + idx + " unique streaming content value " + (idx * 13)
                        + " with additional meaningful words for filter acceptance.", "infinite-cancel/repo");
            }
            @Override public void close() {}
        };
        TrainingDataAcquisitionRequest cancelReq = new TrainingDataAcquisitionRequest()
                .setMinimumUsableBytes(1_000_000_000L)
                .addSource(infinite)
                .setTargetArtifactFile(artifactFile);
        Thread canceller = new Thread(() -> {
            try { Thread.sleep(150); } catch (InterruptedException ignored) {}
            cancelReq.cancel();
        });
        canceller.start();
        TrainingDataAcquisitionResult cancelled = new TrainingDataAcquisitionServiceImpl().acquireDataset(cancelReq);
        canceller.join(5000);
        assertEquals(TrainingDataAcquisitionResult.Status.CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isTargetReached());
        assertTrue("cancellation must leave previous artifact byte-identical",
                java.util.Arrays.equals(originalBytes, Files.readAllBytes(artifactFile.toPath())));
        assertTrue("cancelled target must not be published as artifact", cancelled.getArtifactFile() == null);
        assertEquals(EvoDatasetArtifact.Status.READY, EvoDatasetArtifact.load(artifactFile).getStatus());
    }

    @Test
    public void huggingFaceRepositoryFallbackStreamsLargeFileWithBoundedIterator() throws Exception {
        final int lines = 4000;
        DataDownloader downloader = new DataDownloader() {
            @Override
            public DownloadResult download(DownloadRequest request) throws IOException {
                String url = request.getUrl();
                if (url.contains("/rows")) {
                    JSONObject root = new JSONObject();
                    root.put("rows", new JSONArray());
                    String json = root.toString();
                    return new DownloadResult(200, "OK", json, json.getBytes(StandardCharsets.UTF_8), null, json.length(), "application/json");
                }
                if (url.contains("/parquet?dataset=")) {
                    JSONObject root = new JSONObject();
                    JSONArray files = new JSONArray();
                    files.put(new JSONObject().put("config", "default").put("split", "train")
                            .put("url", "https://mock.hf.co/large-fallback.parquet"));
                    root.put("parquet_files", files);
                    String json = root.toString();
                    return new DownloadResult(200, "OK", json, json.getBytes(StandardCharsets.UTF_8), null, json.length(), "application/json");
                }
                if (url.contains("/tree/main")) {
                    String body = "[]";
                    return new DownloadResult(200, "OK", body, body.getBytes(StandardCharsets.UTF_8), null, body.length(), "application/json");
                }
                if (url.contains("large-fallback")) {
                    StringBuilder sb = new StringBuilder(lines * 80);
                    for (int i = 0; i < lines; i++) {
                        sb.append("{\"id\":\"fb").append(i).append("\",\"text\":\"Fallback streaming record ")
                                .append(i).append(" unique content café naïve value ").append(i * 17).append("\"}\n");
                    }
                    byte[] raw = sb.toString().getBytes(StandardCharsets.UTF_8);
                    return new DownloadResult(200, "OK", null, raw, null, raw.length, "application/octet-stream");
                }
                throw new IOException("404 Not Found: " + url);
            }
        };
        DatasetSourceConfig cfg = new DatasetSourceConfig("HUGGING_FACE", "mock/fallback-large");
        cfg.setSplit("train");
        cfg.setOutputDir(tempFolder.newFolder("hf_fallback_downloads").getAbsolutePath());
        try (HuggingFaceDatasetSource source = new HuggingFaceDatasetSource(cfg, downloader)) {
            source.initialize();
            int consumed = 0;
            while (source.hasNext()) {
                NormalizedSample s = source.next();
                assertNotNull(s);
                consumed++;
            }
            assertEquals("all fallback lines must stream without truncation", lines, consumed);
            assertEquals(lines, source.getTotalSamplesExtracted());
            System.out.printf(java.util.Locale.ROOT,
                    "[HF-STREAMING] fallback-lines=%d consumed=%d totalExtracted=%d downloadedBytes=%d%n",
                    lines, consumed, source.getTotalSamplesExtracted(), source.getStats().getDownloadedBytes());
        }
        File persisted = new File(DatasetSourceConfig.resolveDatasetOutputDir(cfg.getOutputDir(), "mock/fallback-large"),
                "large-fallback.parquet");
        assertTrue("fallback file must remain persisted on disk", persisted.isFile());
        assertTrue(persisted.length() > 100_000);
    }

    @Test
    public void datasetAcquisitionToolWritesCanonicalArtifactAndStreamsRawJsonl() throws Exception {
        File sourceDir = tempFolder.newFolder("tool_local_source");
        for (int i = 0; i < 15; i++) {
            Files.writeString(new File(sourceDir, String.format("doc_%02d.txt", i)).toPath(),
                    "Tool production acquisition document " + i + " with unique content words alpha beta gamma "
                            + "and sufficient meaningful text for canonical preparation " + (i * 41) + ".",
                    StandardCharsets.UTF_8);
        }
        File outBase = tempFolder.newFolder("tool_output");
        JSONObject cmd = new JSONObject();
        cmd.put("sourceType", "LOCAL");
        cmd.put("repository", sourceDir.getAbsolutePath());
        cmd.put("split", "train");
        cmd.put("targetUsableBytes", 600);
        cmd.put("outputDir", outBase.getAbsolutePath());
        File expectedDir = DatasetAcquisitionTool.resolveDatasetOutputDir(outBase.getAbsolutePath(), sourceDir.getAbsolutePath());
        JSONObject response = new JSONObject(new DatasetAcquisitionTool().execute(cmd.toString(), outBase, null));
        System.out.printf(java.util.Locale.ROOT, "[HF-STREAMING] tool-result=%s%n", response);
        assertTrue("tool result should indicate READY/target reached: " + response,
                "READY".equals(response.optString("status")) || response.optBoolean("targetReached", false));
        File[] artifacts = expectedDir.listFiles((d, name) -> name.endsWith(".evodata"));
        assertNotNull("expected output directory must exist: " + expectedDir, artifacts);
        assertTrue("canonical .evodata artifact must be produced by DatasetAcquisitionTool", artifacts.length > 0);
        EvoDatasetArtifact artifact = EvoDatasetArtifact.load(artifacts[0]);
        assertEquals(EvoDatasetArtifact.Status.READY, artifact.getStatus());
        JSONObject diag = artifact.getPreparationDiagnostics();
        assertNotNull(diag);
        assertTrue(diag.getJSONObject("leakageReport").getBoolean("verified"));
        assertTrue(diag.has("performance"));
        File rawJsonl = new File(expectedDir, "train.jsonl");
        assertTrue("raw jsonl must be streamed from canonical artifact", rawJsonl.isFile() && rawJsonl.length() > 0);
    }

    @Test
    public void productionDownloaderStreamsLargeResponseDirectlyToDisk() throws Exception {
        final int payloadBytes = 256 * 1024;
        final byte[] payload = new byte[payloadBytes];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) ('a' + (i % 26));
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            Thread responder = new Thread(() -> {
                try (java.net.Socket socket = server.accept()) {
                    java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
                    String line;
                    while ((line = br.readLine()) != null && !line.isEmpty()) { /* drain request headers */ }
                    java.io.OutputStream out = socket.getOutputStream();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + payloadBytes
                            + "\r\nContent-Type: application/octet-stream\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    out.write(payload);
                    out.flush();
                } catch (Exception ignored) {}
            }, "hf-download-stream-test");
            responder.setDaemon(true);
            responder.start();
            File target = new File(tempFolder.getRoot(), "downloaded-large.bin");
            DownloadResult result = new HuggingFaceDownloader().downloadToFile(
                    new DownloadRequest("http://127.0.0.1:" + port + "/large-file.parquet"), target);
            responder.join(5000);
            assertTrue(result.isSuccess());
            assertEquals(payloadBytes, result.getDownloadedBytes());
            assertEquals(payloadBytes, target.length());
            assertTrue("streamed download must not retain rawBytes in heap", result.getRawBytes().length == 0);
            assertEquals("streamed download must not retain contentText", null, result.getContentText());
            System.out.printf(java.util.Locale.ROOT, "[HF-STREAMING] downloadToFile streamedBytes=%d rawBytesRetained=%d%n",
                    result.getDownloadedBytes(), result.getRawBytes().length);
        }
    }
}
