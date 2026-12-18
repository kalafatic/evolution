package eu.kalafatic.evolution.forge.data.impl.source;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.downloader.DataDownloader;
import eu.kalafatic.evolution.forge.data.api.downloader.DownloadRequest;
import eu.kalafatic.evolution.forge.data.api.downloader.DownloadResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSource;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.api.source.ResolvedSource;
import eu.kalafatic.evolution.forge.data.impl.downloader.HuggingFaceDownloader;
import eu.kalafatic.evolution.forge.data.impl.source.adapters.JSONLAdapter;
import eu.kalafatic.evolution.forge.data.impl.source.adapters.ParquetAdapter;
import eu.kalafatic.evolution.forge.data.impl.source.adapters.ParquetAdapter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Hugging Face Dataset Source supporting real public dataset streams via Hugging Face rows API or raw URL endpoints with pagination,
 * dynamic schema detection, multi-split traversal, full chunk-level accounting, and resilient failure recovery.
 */
public class HuggingFaceDatasetSource implements DatasetSource {

    private final DatasetSourceConfig config;
    private final DataDownloader downloader;
    private final DatasetSourceStats stats = new DatasetSourceStats();
    private volatile java.util.function.BooleanSupplier cancellationSupplier = () -> false;
    private final List<NormalizedSample> currentChunk = new ArrayList<>();
    private int currentChunkIndex = 0;
    private long currentOffset = 0;
    private boolean endOfStream = false;
    private boolean initialized = false;
    private String detectedSchemaInfo = "UNKNOWN";
    private String lastError = null;
    private String resolvedConfig = null;
    private String resolvedSplit = null;

    // Parquet API Fallback Recovery
    private boolean triedParquetFallback = false;
    private final List<String> pendingParquetUrls = new ArrayList<>();
    private int currentParquetUrlIndex = 0;

    // Hub Repository Tree API Fallback Recovery
    private boolean triedHubRepositoryFallback = false;
    private final List<String> pendingHubFileUrls = new ArrayList<>();
    private int currentHubFileIndex = 0;

    // Stream & Chunk Level Accounting
    private Iterator<NormalizedSample> activeFileIterator;
    private NormalizedSample activeIteratorBuffered;
    private long totalRowsFetched = 0;
    private long totalSamplesExtracted = 0;
    private long totalExtractionRejections = 0;
    private long totalRawBytesDownloaded = 0;

    public HuggingFaceDatasetSource(String repo) {
        this(new DatasetSourceConfig("HUGGING_FACE", repo != null ? repo : "wikitext"), new HuggingFaceDownloader());
    }

    public HuggingFaceDatasetSource(DatasetSourceConfig config) {
        this(config, new HuggingFaceDownloader());
    }

    public HuggingFaceDatasetSource(DatasetSourceConfig config, DataDownloader downloader) {
        this.config = config != null ? config : new DatasetSourceConfig("HUGGING_FACE", "wikitext");
        this.downloader = downloader != null ? downloader : new HuggingFaceDownloader();
    }

    public void setCancellationSupplier(java.util.function.BooleanSupplier supplier) {
        this.cancellationSupplier = supplier != null ? supplier : () -> false;
    }

    private DownloadRequest newDownloadRequest(String url) {
        return new DownloadRequest(url).setCancellationSupplier(cancellationSupplier);
    }

    @Override
    public String getSourceName() {
        return "Hugging Face: " + normalizeRepo(config.getRepository()) + " (" + (resolvedSplit != null ? resolvedSplit : config.getSplit()) + ")";
    }

    @Override
    public DatasetSourceConfig getConfig() {
        return config;
    }

    private static String normalizeRepo(String rawRepo) {
        if (rawRepo == null) return "Salesforce/wikitext";
        String repo = DatasetSourceConfig.sanitizeRepositoryName(rawRepo);
        if ("wikitext".equalsIgnoreCase(repo)) {
            return "Salesforce/wikitext";
        } else if ("fineweb".equalsIgnoreCase(repo) || "huggingfacefw/fineweb".equalsIgnoreCase(repo) || "huggingfacefw/fineWeb".equalsIgnoreCase(repo)) {
            return "HuggingFaceFW/fineweb";
        } else if ("gsm8k".equalsIgnoreCase(repo)) {
            return "openai/gsm8k";
        }
        return repo;
    }

    @Override
    public ResolvedSource preflight() {
        String rawRepo = config.getRepository();
        String requestedSplit = config.getSplit() != null ? config.getSplit() : "train";
        String requestedCfg = config.getConfiguration();

        String repo = normalizeRepo(rawRepo);

        String runId = config != null ? config.getRunId() : null;
        String runTag = runId != null && !runId.trim().isEmpty() ? runId : "UNKNOWN";

        if (repo.startsWith("http://") || repo.startsWith("https://")) {
            ResolvedSource res = new ResolvedSource("HUGGING_FACE", repo, requestedSplit, requestedSplit, "url", "main", repo, "raw", 0L, true, true, null);
            res.logPreflight(runId);
            return res;
        }

        try {
            String splitsUrl = "https://datasets-server.huggingface.co/splits?dataset=" + repo;
            System.out.printf("[HF-ACQ][run=%s][HTTP]\nrepository=%s\nconfig=%s\nsplit=%s\nrevision=%s\noffset=%d\nlimit=%d\n",
                    runTag, repo, requestedCfg != null ? requestedCfg : "default", requestedSplit, "main", 0, 100);

            long httpStartMs = System.currentTimeMillis();
            DownloadRequest req = newDownloadRequest(splitsUrl);
            DownloadResult result = downloader.download(req);
            long httpDurationMs = System.currentTimeMillis() - httpStartMs;

            System.out.printf("[HF-ACQ][run=%s][HTTP-RESULT]\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nhttpStatus=%d\nresponseBytes=%d\ndurationMs=%d\n",
                    runTag, 0, 100, 0, result.getStatusCode(), result.getDownloadedBytes(), httpDurationMs);

            if (!result.isSuccess()) {
                String errMsg = "HTTP " + result.getStatusCode() + ": " + result.getStatusMessage();
                if (result.getContentText() != null && !result.getContentText().trim().isEmpty()) {
                    try {
                        JSONObject errJson = new JSONObject(result.getContentText());
                        if (errJson.has("error")) {
                            errMsg = "HTTP " + result.getStatusCode() + " (" + errJson.getString("error") + "): " + result.getStatusMessage();
                        }
                    } catch (Exception ignored) {}
                }
                ResolvedSource res = new ResolvedSource("HUGGING_FACE", repo, requestedSplit, requestedSplit, requestedCfg, "main", splitsUrl, "json", 0L, false, false, errMsg);
                res.logPreflight(runId);
                return res;
            }

            JSONObject root = new JSONObject(result.getContentText());
            if (root.has("error")) {
                String err = root.getString("error");
                ResolvedSource res = new ResolvedSource("HUGGING_FACE", repo, requestedSplit, requestedSplit, requestedCfg, "main", splitsUrl, "json", 0L, false, false, err);
                res.logPreflight(runId);
                return res;
            }

            boolean configFound = false;
            boolean splitFound = false;
            String matchingCfg = null;
            String fallbackSplit = null;
            long estimatedSize = 0L;

            if (root.has("splits")) {
                JSONArray splits = root.getJSONArray("splits");
                List<JSONObject> matchingCfgSplits = new ArrayList<>();
                for (int i = 0; i < splits.length(); i++) {
                    JSONObject sObj = splits.getJSONObject(i);
                    String cfg = sObj.optString("config", "default");
                    String sp = sObj.optString("split", "train");

                    if (sObj.has("num_bytes")) {
                        estimatedSize = Math.max(estimatedSize, sObj.optLong("num_bytes", -1L));
                    }

                    if (requestedCfg != null && !requestedCfg.trim().isEmpty() && !requestedCfg.equalsIgnoreCase("default")) {
                        if (cfg.equalsIgnoreCase(requestedCfg)) {
                            configFound = true;
                            matchingCfg = cfg;
                            matchingCfgSplits.add(sObj);
                            if (sp.equalsIgnoreCase(requestedSplit)) {
                                splitFound = true;
                                fallbackSplit = sp;
                                break;
                            }
                        }
                    } else {
                        if ("Salesforce/wikitext".equalsIgnoreCase(repo) && cfg.contains("103")) {
                            matchingCfg = cfg;
                        } else if (matchingCfg == null) {
                            matchingCfg = cfg;
                        }
                        configFound = true;
                        if (cfg.equalsIgnoreCase(matchingCfg != null ? matchingCfg : "default")) {
                            matchingCfgSplits.add(sObj);
                        }
                        if (sp.equalsIgnoreCase(requestedSplit)) {
                            splitFound = true;
                            fallbackSplit = sp;
                            if (matchingCfg != null) break;
                        }
                    }
                }

                if (!splitFound) {
                    List<JSONObject> candidates = new ArrayList<>(matchingCfgSplits);
                    if (candidates.isEmpty()) {
                        for (int i = 0; i < splits.length(); i++) {
                            candidates.add(splits.getJSONObject(i));
                        }
                    }
                    for (JSONObject sObj : candidates) {
                        String sp = sObj.optString("split", "");
                        if (!sp.isEmpty() && (sp.toLowerCase().startsWith(requestedSplit.toLowerCase()) || sp.toLowerCase().contains(requestedSplit.toLowerCase()))) {
                            fallbackSplit = sp;
                            splitFound = true;
                            if (matchingCfg == null) matchingCfg = sObj.optString("config", "default");
                            break;
                        }
                    }
                    if (!splitFound && !candidates.isEmpty()) {
                        JSONObject sObj = candidates.get(0);
                        fallbackSplit = sObj.optString("split", "train");
                        splitFound = true;
                        if (matchingCfg == null) matchingCfg = sObj.optString("config", "default");
                    }
                }
            }

            if (matchingCfg != null) {
                this.resolvedConfig = matchingCfg;
            }
            this.resolvedSplit = fallbackSplit != null ? fallbackSplit : requestedSplit;

            if (!splitFound) {
                String reason = !configFound ? ("Config not found: " + requestedCfg) : ("Split not found in repository: " + requestedSplit);
                ResolvedSource res = new ResolvedSource("HUGGING_FACE", repo, requestedSplit, requestedSplit, matchingCfg != null ? matchingCfg : requestedCfg, "main", splitsUrl, "json", estimatedSize, false, false, reason);
                res.logPreflight(runId);
                return res;
            }

            ResolvedSource res = new ResolvedSource("HUGGING_FACE", repo, requestedSplit, this.resolvedSplit, this.resolvedConfig != null ? this.resolvedConfig : "default", "main", "https://datasets-server.huggingface.co/rows", "application/json", estimatedSize, true, true, null);
            res.logPreflight(runId);
            return res;

        } catch (Exception ex) {
            ResolvedSource res = new ResolvedSource("HUGGING_FACE", repo, requestedSplit, requestedSplit, requestedCfg, "main", "https://datasets-server.huggingface.co/splits", "json", 0L, false, false, ex.getMessage());
            res.logPreflight(runId);
            return res;
        }
    }

    @Override
    public DatasetSourceStats getStats() {
        return stats;
    }

    public String getDetectedSchemaInfo() {
        return detectedSchemaInfo;
    }

    public String getLastError() {
        return lastError;
    }

    public static String classifyError(int statusCode, String errorText) {
        if (statusCode == 401 || statusCode == 403) return "AUTHENTICATION_FAILED";
        if (statusCode == 404) return "NOT_FOUND";
        if (statusCode == 429) return "RATE_LIMITED";
        if (statusCode >= 500 && statusCode <= 504) return "SERVER_ERROR";
        if (errorText != null) {
            String lower = errorText.toLowerCase();
            if (lower.contains("401") || lower.contains("403") || lower.contains("unauthorized") || lower.contains("forbidden")) return "AUTHENTICATION_FAILED";
            if (lower.contains("404") || lower.contains("not found")) return "NOT_FOUND";
            if (lower.contains("429") || lower.contains("rate limit")) return "RATE_LIMITED";
            if (lower.contains("500") || lower.contains("502") || lower.contains("503") || lower.contains("server error")) return "SERVER_ERROR";
            if (lower.contains("parse") || lower.contains("json") || lower.contains("malformed")) return "PARSE_ERROR";
            if (lower.contains("connect") || lower.contains("timeout") || lower.contains("network")) return "NETWORK_ERROR";
        }
        return statusCode >= 400 ? "UNSUPPORTED" : "UNKNOWN";
    }

    public long getTotalRowsFetched() { return totalRowsFetched; }
    public long getTotalSamplesExtracted() { return totalSamplesExtracted; }
    public long getTotalExtractionRejections() { return totalExtractionRejections; }
    public long getTotalRawBytesDownloaded() { return totalRawBytesDownloaded; }

    @Override
    public void initialize() throws Exception {
        if (initialized) return;
        initialized = true;

        String rawRepo = config.getRepository();
        String repo = normalizeRepo(rawRepo);
        try {
            fetchNextChunk();
        } catch (Exception ex) {
            lastError = ex.getMessage();
            System.err.println("[HF DATASET SOURCE] Initial chunk fetch failed for " + repo + ": " + ex.getMessage());
            endOfStream = true;
        }
    }

    private boolean isBoundsExceeded() {
        if (config.getMaxSamples() > 0 && stats.getTotalSamplesRead() >= config.getMaxSamples()) {
            return true;
        }
        if (config.getMaxTokens() > 0 && stats.getEstimatedTokens() >= config.getMaxTokens()) {
            return true;
        }
        if (config.getMaxBytes() > 0 && stats.getAcceptedBytes() >= config.getMaxBytes()) {
            return true;
        }
        return false;
    }

    private void fetchNextChunk() throws IOException {
        currentChunk.clear();
        currentChunkIndex = 0;

        if (isBoundsExceeded()) {
            endOfStream = true;
            return;
        }

        String rawRepo = config.getRepository();
        String requestedSplit = config.getSplit() != null ? config.getSplit() : "train";
        String requestedCfg = config.getConfiguration();

        String repo = normalizeRepo(rawRepo);

        String cfg = resolvedConfig;
        if (cfg == null) {
            cfg = (requestedCfg != null && !requestedCfg.trim().isEmpty()) ? requestedCfg : "default";
            if ("Salesforce/wikitext".equalsIgnoreCase(repo) && ("default".equalsIgnoreCase(cfg) || "wikitext".equalsIgnoreCase(cfg))) {
                cfg = "wikitext-103-v1";
            }
            resolvedConfig = cfg;
        }

        String split = resolvedSplit != null ? resolvedSplit : requestedSplit;
        resolvedSplit = split;

        String runId = config != null ? config.getRunId() : null;
        String runTag = runId != null && !runId.trim().isEmpty() ? runId : "UNKNOWN";

        if (triedParquetFallback && !triedHubRepositoryFallback) {
            if (fetchNextParquetFileChunk(runTag)) {
                endOfStream = false;
                return;
            }
        }

        if (triedHubRepositoryFallback) {
            if (fetchNextHubFileChunk(runTag)) {
                endOfStream = false;
            } else {
                endOfStream = true;
            }
            return;
        }

        String targetUrl;
        if (repo.startsWith("http://") || repo.startsWith("https://")) {
            targetUrl = repo;
        } else {
            targetUrl = "https://datasets-server.huggingface.co/rows?dataset=" + repo + "&config=" + cfg + "&split=" + split + "&offset=" + currentOffset + "&length=100";
        }

        String rev = config != null && config.getRevision() != null ? config.getRevision() : "main";

        int requestedLength = 100;
        System.out.printf("[HF][ACQUISITION][run=%s] Attempting dataset acquisition dataset=%s config=%s split=%s revision=%s strategy=ROWS_API offset=%d limit=%d\n",
                runTag, repo, cfg, split, rev, currentOffset, requestedLength);

        long httpStartMs = System.currentTimeMillis();
        DownloadRequest req = newDownloadRequest(targetUrl);
        DownloadResult result = null;
        int pageAttempts = 0;
        int maxPageAttempts = 3;
        while (pageAttempts < maxPageAttempts) {
            pageAttempts++;
            try {
                result = downloader.download(req);
                break;
            } catch (IOException e) {
                lastError = e.getMessage();
                if (pageAttempts < maxPageAttempts) {
                    System.err.printf("[HF-SOURCE] Page fetch error at offset %d (attempt %d/%d): %s. Retrying...\n",
                            currentOffset, pageAttempts, maxPageAttempts, e.getMessage());
                    try {
                        Thread.sleep(500L * pageAttempts);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        endOfStream = true;
                        return;
                    }
                } else {
                    long httpDurationMs = System.currentTimeMillis() - httpStartMs;
                    String classification = classifyError(500, lastError);
                    System.out.printf("[HF][ACQUISITION][run=%s] Strategy=ROWS_API status=500 records=0 bytes=0 durationMs=%d failureReason=%s classification=%s\n",
                            runTag, httpDurationMs, lastError, classification);
                    if (!triedParquetFallback && tryFetchFromParquetApi(repo, cfg, split, runTag)) {
                        endOfStream = false;
                        return;
                    }
                    if (!triedHubRepositoryFallback && tryFetchFromHubRepositoryApi(repo, cfg, split, runTag)) {
                        endOfStream = false;
                        return;
                    }
                    endOfStream = true;
                    return;
                }
            }
        }
        long httpDurationMs = System.currentTimeMillis() - httpStartMs;

        String body = result.getContentText();
        long chunkBodyBytes = result.getDownloadedBytes() > 0 ? result.getDownloadedBytes() : body.getBytes(StandardCharsets.UTF_8).length;
        totalRawBytesDownloaded += chunkBodyBytes;

        int currentPage = (int) (currentOffset / requestedLength);
        long pageOffset = currentOffset;

        if (targetUrl.contains("raw.githubusercontent.com") || targetUrl.endsWith(".txt") || targetUrl.endsWith(".raw")) {
            detectedSchemaInfo = "text: string (raw lines)";
            int fetchedRows = 0;
            int extractedInChunk = 0;
            int rejectedInChunk = 0;
            long chunkExtractedBytes = 0;
            try (BufferedReader reader = new BufferedReader(new StringReader(body))) {
                String line;
                long skipped = 0;
                while (skipped < currentOffset && readBoundedLine(reader, "HF raw lines") != null) {
                    skipped++;
                }

                while ((line = readBoundedLine(reader, "HF raw lines")) != null && fetchedRows < requestedLength) {
                    fetchedRows++;
                    totalRowsFetched++;
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty() && !trimmed.startsWith("=") && trimmed.length() > 5) {
                        NormalizedSample sample = NormalizedSample.createTextSample(trimmed, getSourceName());
                        currentChunk.add(sample);
                        extractedInChunk++;
                        totalSamplesExtracted++;
                        byte[] fullTextBytes = sample.toFullText().getBytes(StandardCharsets.UTF_8);
                        chunkExtractedBytes += fullTextBytes.length;
                    } else {
                        rejectedInChunk++;
                        totalExtractionRejections++;
                    }
                }
                currentOffset += fetchedRows;
                if (fetchedRows == 0) {
                    endOfStream = true;
                }
            }
            stats.addDownloadedBytes(chunkBodyBytes);
            stats.addExtractedBytes(chunkExtractedBytes);

            System.out.printf("[HF-ACQ][run=%s][HTTP-RESULT]\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nhttpStatus=%d\nresponseBytes=%d\ndurationMs=%d\n",
                    runTag, pageOffset, requestedLength, fetchedRows, result.getStatusCode(), chunkBodyBytes, httpDurationMs);

            boolean continuation = fetchedRows > 0 && !endOfStream;
            String reason = continuation ? "CONTINUE" : (fetchedRows == 0 ? "NO_MORE_ROWS" : "END_OF_DATASET");
            System.out.printf("[HF-ACQ][run=%s][PAGE]\npage=%d\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nextractedSamples=%d\nrejectedSamples=%d\nnextOffset=%d\ncontinuation=%s\nreason=%s\n",
                    runTag, currentPage, pageOffset, requestedLength, fetchedRows, extractedInChunk, rejectedInChunk, currentOffset, continuation ? "YES" : "NO", reason);

            long targetUsableBytes = config.getMaxBytes();
            long remainingUsableBytes = targetUsableBytes > 0 ? Math.max(0, targetUsableBytes - stats.getAcceptedBytes()) : 0;

            System.out.printf("[HF-TRACE] repository=%s config=%s split=%s offset=%d pageFetchedRows=%d pageExtractedSamples=%d pageRejectedSamples=%d pageRawBytes=%d pageExtractedBytes=%d cumulativeRowsFetched=%d cumulativeSamplesExtracted=%d cumulativeExtractionRejections=%d cumulativeSamplesAccepted=%d cumulativeAcceptedBytes=%d cumulativeRawBytesDownloaded=%d currentChunkSize=%d currentChunkIndex=%d sourceExhausted=%b targetUsableBytes=%d remainingUsableBytes=%d\n",
                    repo, cfg, split, pageOffset, fetchedRows, extractedInChunk, rejectedInChunk, chunkBodyBytes, chunkExtractedBytes,
                    totalRowsFetched, totalSamplesExtracted, totalExtractionRejections, stats.getAcceptedRecords(), stats.getAcceptedBytes(),
                    totalRawBytesDownloaded, currentChunk.size(), currentChunkIndex, endOfStream, targetUsableBytes, remainingUsableBytes);
        } else {
            try {
                JSONObject root = new JSONObject(body);
                if (root.has("error")) {
                    lastError = root.getString("error");
                    System.out.printf("[HF-ACQ][run=%s][HTTP-RESULT]\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nhttpStatus=%d\nresponseBytes=%d\ndurationMs=%d\n",
                            runTag, pageOffset, requestedLength, 0, result.getStatusCode(), chunkBodyBytes, httpDurationMs);
                    System.out.printf("[HF-ACQ][run=%s][PAGE]\npage=%d\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nextractedSamples=0\nrejectedSamples=0\nnextOffset=%d\ncontinuation=NO\nreason=SOURCE_FAILURE\n",
                            runTag, currentPage, pageOffset, requestedLength, 0, currentOffset);
                    if (!triedParquetFallback && tryFetchFromParquetApi(repo, cfg, split, runTag)) {
                        endOfStream = false;
                        return;
                    }
                    if (!triedHubRepositoryFallback && tryFetchFromHubRepositoryApi(repo, cfg, split, runTag)) {
                        endOfStream = false;
                        return;
                    }
                    endOfStream = true;
                    return;
                }
                if (root.has("rows")) {
                    JSONArray rows = root.getJSONArray("rows");
                    int fetchedRows = rows.length();
                    int extractedInChunk = 0;
                    int rejectedInChunk = 0;
                    long chunkExtractedBytes = 0;

                    System.out.printf("[HF-ACQ][run=%s][HTTP-RESULT]\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nhttpStatus=%d\nresponseBytes=%d\ndurationMs=%d\n",
                            runTag, pageOffset, requestedLength, fetchedRows, result.getStatusCode(), chunkBodyBytes, httpDurationMs);

                    for (int i = 0; i < rows.length(); i++) {
                        totalRowsFetched++;
                        long globalRowIndex = totalRowsFetched;
                        JSONObject rowObj = rows.getJSONObject(i).optJSONObject("row");

                        boolean isSampledRow = (globalRowIndex <= 5 || globalRowIndex % 100 == 0);

                        if (rowObj != null) {
                            NormalizedSample sample = extractSampleFromRow(rowObj);
                            if (sample != null) {
                                currentChunk.add(sample);
                                extractedInChunk++;
                                totalSamplesExtracted++;
                                byte[] fullTextBytes = sample.toFullText().getBytes(StandardCharsets.UTF_8);
                                chunkExtractedBytes += fullTextBytes.length;

                                if (isSampledRow) {
                                    System.out.printf("[HF-ACQ][run=%s][ROW]\npage=%d\nrowIndex=%d\nglobalRowIndex=%d\nfields=%s\ntextField=%s\nrawTextLength=%d\nrawTextBytes=%d\ntextPresent=%b\n",
                                            runTag, currentPage, i, globalRowIndex, rowObj.keySet(), detectedSchemaInfo, sample.toFullText().length(), fullTextBytes.length, !sample.toFullText().isEmpty());
                                }
                            } else {
                                rejectedInChunk++;
                                totalExtractionRejections++;
                                if (isSampledRow) {
                                    System.out.printf("[HF-ACQ][run=%s][ROW]\npage=%d\nrowIndex=%d\nglobalRowIndex=%d\nfields=%s\ntextField=NONE\nrawTextLength=0\nrawTextBytes=0\ntextPresent=false\n",
                                            runTag, currentPage, i, globalRowIndex, rowObj.keySet());
                                }
                            }
                        } else {
                            rejectedInChunk++;
                            totalExtractionRejections++;
                            if (isSampledRow) {
                                System.out.printf("[HF-ACQ][run=%s][ROW]\npage=%d\nrowIndex=%d\nglobalRowIndex=%d\nfields=[]\ntextField=NONE\nrawTextLength=0\nrawTextBytes=0\ntextPresent=false\n",
                                        runTag, currentPage, i, globalRowIndex);
                            }
                        }
                    }

                    stats.addDownloadedBytes(chunkBodyBytes);
                    stats.addExtractedBytes(chunkExtractedBytes);

                    if (rows.length() == 0) {
                        if (!triedParquetFallback && tryFetchFromParquetApi(repo, cfg, split, runTag)) {
                            endOfStream = false;
                            return;
                        }
                        if (!triedHubRepositoryFallback && tryFetchFromHubRepositoryApi(repo, cfg, split, runTag)) {
                            endOfStream = false;
                            return;
                        }
                        endOfStream = true;
                    }

                    currentOffset += rows.length();

                    boolean continuation = fetchedRows > 0 && !endOfStream;
                    String reason = continuation ? "CONTINUE" : (fetchedRows == 0 ? "NO_MORE_ROWS" : "END_OF_DATASET");

                    System.out.printf("[HF-ACQ][run=%s][PAGE]\npage=%d\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nextractedSamples=%d\nrejectedSamples=%d\nnextOffset=%d\ncontinuation=%s\nreason=%s\n",
                            runTag, currentPage, pageOffset, requestedLength, fetchedRows, extractedInChunk, rejectedInChunk, currentOffset, continuation ? "YES" : "NO", reason);

                    long targetUsableBytes = config.getMaxBytes();
                    long remainingUsableBytes = targetUsableBytes > 0 ? Math.max(0, targetUsableBytes - stats.getAcceptedBytes()) : 0;

                    System.out.printf("[HF-TRACE] repository=%s config=%s split=%s offset=%d pageFetchedRows=%d pageExtractedSamples=%d pageRejectedSamples=%d pageRawBytes=%d pageExtractedBytes=%d cumulativeRowsFetched=%d cumulativeSamplesExtracted=%d cumulativeExtractionRejections=%d cumulativeSamplesAccepted=%d cumulativeAcceptedBytes=%d cumulativeRawBytesDownloaded=%d currentChunkSize=%d currentChunkIndex=%d sourceExhausted=%b targetUsableBytes=%d remainingUsableBytes=%d\n",
                            repo, cfg, split, pageOffset, fetchedRows, extractedInChunk, rejectedInChunk, chunkBodyBytes, chunkExtractedBytes,
                            totalRowsFetched, totalSamplesExtracted, totalExtractionRejections, stats.getAcceptedRecords(), stats.getAcceptedBytes(),
                            totalRawBytesDownloaded, currentChunk.size(), currentChunkIndex, endOfStream, targetUsableBytes, remainingUsableBytes);
                } else {
                    System.out.printf("[HF-ACQ][run=%s][HTTP-RESULT]\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nhttpStatus=%d\nresponseBytes=%d\ndurationMs=%d\n",
                            runTag, pageOffset, requestedLength, 0, result.getStatusCode(), chunkBodyBytes, httpDurationMs);
                    System.out.printf("[HF-ACQ][run=%s][PAGE]\npage=%d\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nextractedSamples=0\nrejectedSamples=0\nnextOffset=%d\ncontinuation=NO\nreason=NO_MORE_ROWS\n",
                            runTag, currentPage, pageOffset, requestedLength, 0, currentOffset);
                    if (!triedParquetFallback && tryFetchFromParquetApi(repo, cfg, split, runTag)) {
                        endOfStream = false;
                        return;
                    }
                    if (!triedHubRepositoryFallback && tryFetchFromHubRepositoryApi(repo, cfg, split, runTag)) {
                        endOfStream = false;
                        return;
                    }
                    endOfStream = true;
                }
            } catch (Exception e) {
                lastError = e.getMessage();
                System.out.printf("[HF-ACQ][run=%s][PAGE]\npage=%d\noffset=%d\nrequestedRows=%d\nreceivedRows=%d\nextractedSamples=0\nrejectedSamples=0\nnextOffset=%d\ncontinuation=NO\nreason=SOURCE_FAILURE\n",
                        runTag, currentPage, pageOffset, requestedLength, 0, currentOffset);
                if (!triedParquetFallback && tryFetchFromParquetApi(repo, cfg, split, runTag)) {
                    endOfStream = false;
                    return;
                }
                if (!triedHubRepositoryFallback && tryFetchFromHubRepositoryApi(repo, cfg, split, runTag)) {
                    endOfStream = false;
                    return;
                }
                endOfStream = true;
            }
        }
    }

    private NormalizedSample extractSampleFromRow(JSONObject row) {
        if (row == null) return null;

        // 1. Check for messages array
        if (row.has("messages")) {
            detectedSchemaInfo = "messages: JSONArray[{role, content}]";
            JSONArray msgsArray = row.optJSONArray("messages");
            if (msgsArray != null && msgsArray.length() > 0) {
                List<NormalizedSample.Message> msgList = parseMessagesArray(msgsArray, "role", "content");
                if (!msgList.isEmpty()) {
                    return NormalizedSample.createChatSample(msgList, getSourceName());
                }
            }
        }

        // 2. Check for conversations array
        if (row.has("conversations")) {
            detectedSchemaInfo = "conversations: JSONArray[{from/role, value/content}]";
            JSONArray convArray = row.optJSONArray("conversations");
            if (convArray != null && convArray.length() > 0) {
                List<NormalizedSample.Message> msgList = parseMessagesArray(convArray, "from", "value");
                if (msgList.isEmpty()) {
                    msgList = parseMessagesArray(convArray, "role", "content");
                }
                if (!msgList.isEmpty()) {
                    return NormalizedSample.createChatSample(msgList, getSourceName());
                }
            }
        }

        // 3. Instruction / Input / Output (a bare "response" without instruction/input
        //    is handled by the prompt/response branch below, never swallowed here)
        if (row.has("instruction") || row.has("output") || row.has("input")) {
            detectedSchemaInfo = "instruction / input / output";
            String inst = row.optString("instruction", "").trim();
            String input = row.optString("input", "").trim();
            String resp = row.optString("response", row.optString("output", "")).trim();

            if (!input.isEmpty() && !inst.isEmpty() && !inst.equals(input)) {
                inst = inst + "\n\nContext:\n" + input;
            } else if (inst.isEmpty() && !input.isEmpty()) {
                inst = input;
            }

            // Require BOTH non-empty instruction AND non-empty response
            if (!inst.isEmpty() && !resp.isEmpty()) {
                return NormalizedSample.createInstructionSample(inst, resp, getSourceName());
            } else {
                System.err.println("[HF-SOURCE] Rejected partial instruction row for missing instruction or response: fields=" + row.keySet());
                return null;
            }
        }

        // 4. Prompt / Response or Prompt / Completion
        if (row.has("prompt") && (row.has("response") || row.has("completion") || row.has("chosen"))) {
            detectedSchemaInfo = "prompt / response";
            String p = row.optString("prompt", "").trim();
            String r = row.optString("response", row.optString("completion", row.optString("chosen", ""))).trim();
            if (!p.isEmpty() && !r.isEmpty()) {
                return NormalizedSample.createInstructionSample(p, r, getSourceName());
            } else {
                System.err.println("[HF-SOURCE] Rejected partial prompt row: fields=" + row.keySet());
                return null;
            }
        }

        // 5. Question / Answer
        if (row.has("question") && row.has("answer")) {
            detectedSchemaInfo = "question / answer";
            String q = row.optString("question", "").trim();
            String a = row.optString("answer", "").trim();
            if (!q.isEmpty() && !a.isEmpty()) {
                return NormalizedSample.createInstructionSample(q, a, getSourceName());
            } else {
                System.err.println("[HF-SOURCE] Rejected partial Q&A row: fields=" + row.keySet());
                return null;
            }
        }

        // 6. Direct text schema keys
        String[] textKeys = {"text", "content", "sentence", "document", "passage", "article", "body", "summary", "dialogue", "context", "code", "solution", "raw"};
        for (String key : textKeys) {
            if (row.has(key)) {
                detectedSchemaInfo = key + ": string";
                String textVal = row.optString(key, null);
                if (textVal != null && !textVal.trim().isEmpty()) {
                    return NormalizedSample.createTextSample(textVal.trim(), getSourceName());
                }
            }
        }

        // 7. Chosen
        if (row.has("chosen")) {
            detectedSchemaInfo = "chosen: string/object";
            Object chosenObj = row.get("chosen");
            if (chosenObj instanceof String s && !s.trim().isEmpty()) {
                return NormalizedSample.createTextSample(s.trim(), getSourceName());
            } else if (chosenObj instanceof JSONArray arr) {
                List<NormalizedSample.Message> msgList = parseMessagesArray(arr, "role", "content");
                if (!msgList.isEmpty()) {
                    return NormalizedSample.createChatSample(msgList, getSourceName());
                }
            }
        }

        // 8. Nested JSONObject inspection (do NOT blindly accept arbitrary string fields as text)
        List<String> keys = new ArrayList<>(row.keySet());
        for (String key : keys) {
            Object val = row.get(key);
            if (val instanceof JSONObject nestedObj) {
                NormalizedSample nestedSample = extractSampleFromRow(nestedObj);
                if (nestedSample != null) {
                    return nestedSample;
                }
            }
        }

        detectedSchemaInfo = "UNKNOWN_SCHEMA: " + row.keySet();
        System.err.println("[HF-SOURCE] Rejected row with unhandled/unknown schema: fields=" + row.keySet());
        return null;
    }

    private List<NormalizedSample.Message> parseMessagesArray(JSONArray arr, String roleKey, String contentKey) {
        List<NormalizedSample.Message> msgList = new ArrayList<>();
        if (arr == null) return msgList;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject msgObj = arr.optJSONObject(i);
            if (msgObj != null) {
                String role = msgObj.optString(roleKey, msgObj.optString("role", msgObj.optString("from", "user")));
                String content = msgObj.optString(contentKey, msgObj.optString("content", msgObj.optString("value", "")));
                if (!content.trim().isEmpty()) {
                    if ("human".equalsIgnoreCase(role) || "user".equalsIgnoreCase(role)) role = "user";
                    else if ("gpt".equalsIgnoreCase(role) || "assistant".equalsIgnoreCase(role)) role = "assistant";
                    else if ("system".equalsIgnoreCase(role)) role = "system";

                    msgList.add(new NormalizedSample.Message(role, content.trim()));
                }
            }
        }
        return msgList;
    }

    @Override
    public boolean hasNext() {
        if (isBoundsExceeded()) {
            return false;
        }
        while (true) {
            if (activeIteratorBuffered != null) return true;
            if (activeFileIterator != null) {
                try {
                    if (activeFileIterator.hasNext()) {
                        NormalizedSample next = activeFileIterator.next();
                        if (next != null) {
                            activeIteratorBuffered = next;
                            totalSamplesExtracted++;
                            stats.addExtractedBytes(next.toFullText().getBytes(StandardCharsets.UTF_8).length);
                            return true;
                        }
                    }
                } catch (Exception e) {
                    lastError = e.getMessage();
                }
                closeActiveIterator();
            }
            if (currentChunkIndex < currentChunk.size()) return true;
            if (endOfStream) return false;
            try {
                fetchNextChunk();
            } catch (Exception e) {
                lastError = e.getMessage();
                endOfStream = true;
                return false;
            }
        }
    }

    @Override
    public NormalizedSample next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        NormalizedSample sample;
        if (activeIteratorBuffered != null) {
            sample = activeIteratorBuffered;
            activeIteratorBuffered = null;
        } else {
            sample = currentChunk.get(currentChunkIndex++);
        }
        byte[] bytes = sample.toFullText().getBytes(StandardCharsets.UTF_8);
        long sampleBytes = bytes.length;
        long sampleTokens = sample.getTokenCount() > 0 ? sample.getTokenCount() : (sampleBytes / 4);

        sample.setTokenCount((int) sampleTokens);
        stats.incrementSamplesRead();
        stats.incrementAccepted();
        stats.addBytesRead(sampleBytes);
        stats.addAcceptedBytes(sampleBytes);
        stats.addEstimatedTokens(sampleTokens);

        return sample;
    }

    private void closeActiveIterator() {
        activeFileIterator = null;
        activeIteratorBuffered = null;
    }

    private static int maxHfLineChars() {
        int configured = Integer.getInteger("evolution.dataset.hf.maxLineChars", -1);
        if (configured > 0) return configured;
        long adaptive = Math.max(1_048_576L, Runtime.getRuntime().maxMemory() / 16L);
        return (int) Math.min(Integer.MAX_VALUE - 8, adaptive);
    }

    private static String readBoundedLine(BufferedReader reader, String context) {
        int max = maxHfLineChars();
        StringBuilder sb = new StringBuilder();
        int c;
        boolean any = false;
        try {
        while ((c = reader.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c == '\r') {
                reader.mark(1);
                int next = reader.read();
                if (next >= 0 && next != '\n') reader.reset();
                break;
            }
            sb.append((char) c);
            if (sb.length() > max) {
                throw new IllegalStateException("HuggingFaceDatasetSource: line exceeds explicit limit "
                        + max + " chars in " + context + " (no silent truncation)");
            }
        }
        return any ? sb.toString() : null;
        } catch (java.io.IOException io) {
            throw new RuntimeException("HuggingFaceDatasetSource line read failed in " + context + ": " + io.getMessage(), io);
        }
    }

    /** Bounded-memory iterator over a persisted fallback file using line parsing. */
    private final class FileLineSampleIterator implements Iterator<NormalizedSample>, Closeable {
        private final BufferedReader reader;
        private NormalizedSample buffered;
        private boolean closed;

        FileLineSampleIterator(File file) throws IOException {
            this.reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8), 64 * 1024);
        }

        private void advance() {
            if (buffered != null || closed) return;
            try {
                String line;
                while ((line = readBoundedLine(reader, "HF fallback file")) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    NormalizedSample sample = null;
                    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                        try {
                            JSONObject json = new JSONObject(trimmed);
                            sample = extractSampleFromRow(json);
                        } catch (Exception ignored) {
                            sample = null;
                        }
                    } else if (trimmed.length() > 5) {
                        sample = NormalizedSample.createTextSample(trimmed, getSourceName());
                    }
                    if (sample != null) {
                        buffered = sample;
                        return;
                    }
                }
            } catch (Exception ex) {
                lastError = ex.getMessage();
            }
            close();
        }

        @Override public boolean hasNext() { advance(); return buffered != null; }

        @Override public NormalizedSample next() {
            advance();
            if (buffered == null) throw new NoSuchElementException();
            NormalizedSample out = buffered;
            buffered = null;
            return out;
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            try { reader.close(); } catch (Exception ignored) {}
        }
    }

    /**
     * Bounded-memory adapter stream iterator: runs an existing streaming adapter on a
     * persisted file in a background thread with a small bounded queue. Used for Parquet
     * fallback files so decoded rows are not accumulated in a list.
     */
    private final class AdapterStreamIterator implements Iterator<NormalizedSample>, Closeable {
        private static final Object END = new Object();
        private static final Object REJECT = new Object();
        private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(64);
        private final Thread producer;
        private Object nextItem;
        private boolean finished;
        private volatile boolean closed;

        AdapterStreamIterator(File file, String format) {
            this.producer = new Thread(() -> {
                try {
                    DatasetItem item = new DatasetItem(true, file.getAbsolutePath(), "PARQUET".equalsIgnoreCase(format) ? "PARQUET" : "FILE");
                    DatasetPreparationContext ctx = new DatasetPreparationContext();
                    ctx.setLogger(msg -> {});
                    ctx.setCancellationSupplier(() -> closed);
                    if ("PARQUET".equalsIgnoreCase(format)) {
                        new ParquetAdapter().stream(item, ctx, sample -> enqueue(sample));
                    } else {
                        // Non-parquet hub files are handled by FileLineSampleIterator.
                        enqueue(null);
                    }
                } catch (Throwable t) {
                    try { queue.put(t); } catch (InterruptedException ignored) {}
                } finally {
                    try { queue.put(END); } catch (InterruptedException ignored) {}
                }
            }, "HF-file-stream-reader");
            this.producer.setDaemon(true);
            this.producer.start();
        }

        private void enqueue(NormalizedSample sample) {
            if (closed) return;
            try {
                if (sample != null) queue.put(sample);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void advance() {
            if (nextItem != null && nextItem != END && nextItem != REJECT) return;
            if (finished) return;
            try {
                while (!closed) {
                    Object item = queue.poll(100, TimeUnit.MILLISECONDS);
                    if (item == null) continue;
                    if (item == END) { finished = true; close(); return; }
                    if (item instanceof Throwable) {
                        lastError = ((Throwable) item).getMessage();
                        finished = true;
                        close();
                        return;
                    }
                    if (item instanceof NormalizedSample) {
                        nextItem = item;
                        return;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                finished = true;
            }
        }

        @Override public boolean hasNext() {
            if (nextItem instanceof NormalizedSample) return true;
            advance();
            return nextItem instanceof NormalizedSample;
        }

        @Override public NormalizedSample next() {
            if (!hasNext()) throw new NoSuchElementException();
            NormalizedSample out = (NormalizedSample) nextItem;
            nextItem = null;
            return out;
        }

        @Override public void close() {
            if (closed) { finished = true; return; }
            closed = true;
            queue.clear();
            producer.interrupt();
        }
    }

    private boolean tryFetchFromParquetApi(String repo, String cfg, String split, String runTag) {
        triedParquetFallback = true;
        pendingParquetUrls.clear();
        currentParquetUrlIndex = 0;

        String parquetApiUrl = "https://datasets-server.huggingface.co/parquet?dataset=" + repo;
        System.out.printf("[HF-PARQUET-FALLBACK][run=%s] Querying Parquet API stream recovery for %s (cfg=%s, split=%s) at %s\n",
                runTag, repo, cfg, split, parquetApiUrl);

        try {
            DownloadRequest req = newDownloadRequest(parquetApiUrl).setReadTimeoutMs(15000);
            DownloadResult res = downloader.download(req);
            if (res != null && res.isSuccess() && res.getContentText() != null) {
                JSONObject root = new JSONObject(res.getContentText());
                if (root.has("parquet_files")) {
                    JSONArray files = root.getJSONArray("parquet_files");
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject fObj = files.getJSONObject(i);
                        String fileCfg = fObj.optString("config", "default");
                        String fileSplit = fObj.optString("split", "train");
                        String fileUrl = fObj.optString("url", null);

                        boolean configMatch = cfg == null || cfg.isEmpty() || "default".equalsIgnoreCase(cfg)
                                || fileCfg.equalsIgnoreCase(cfg) || fileCfg.equalsIgnoreCase("default");
                        boolean splitMatch = split == null || split.isEmpty() || fileSplit.equalsIgnoreCase(split);

                        if (fileUrl != null && configMatch && splitMatch) {
                            pendingParquetUrls.add(fileUrl);
                        }
                    }
                }
            }
        } catch (Exception ex) {
            System.err.printf("[HF-PARQUET-FALLBACK][run=%s] Failed to query Parquet API for %s: %s\n",
                    runTag, repo, ex.getMessage());
        }

        if (!pendingParquetUrls.isEmpty()) {
            System.out.printf("[HF-PARQUET-FALLBACK][run=%s] Discovered %d matching parquet files for %s (%s/%s)\n",
                    runTag, pendingParquetUrls.size(), repo, cfg, split);
            return fetchNextParquetFileChunk(runTag);
        } else {
            System.err.printf("[HF-PARQUET-FALLBACK][run=%s] No matching parquet files found for %s (%s/%s)\n",
                    runTag, repo, cfg, split);
            return false;
        }
    }

    public File getResolvedOutputDir() {
        String customDir = config != null ? config.getOutputDir() : null;
        String repo = config != null ? normalizeRepo(config.getRepository()) : "Salesforce/wikitext";
        return DatasetSourceConfig.resolveDatasetOutputDir(customDir, repo);
    }

    private boolean tryFetchFromHubRepositoryApi(String repo, String cfg, String split, String runTag) {
        triedHubRepositoryFallback = true;
        pendingHubFileUrls.clear();
        currentHubFileIndex = 0;

        String treeApiUrl = "https://huggingface.co/api/datasets/" + repo + "/tree/main";
        System.out.printf("[HF-HUB-FALLBACK][run=%s] Querying Hub repository tree API fallback for %s (cfg=%s, split=%s) at %s\n",
                runTag, repo, cfg, split, treeApiUrl);

        try {
            DownloadRequest req = newDownloadRequest(treeApiUrl).setReadTimeoutMs(15000);
            DownloadResult res = downloader.download(req);
            if (res != null && res.isSuccess() && res.getContentText() != null) {
                JSONArray tree = new JSONArray(res.getContentText());
                for (int i = 0; i < tree.length(); i++) {
                    JSONObject item = tree.getJSONObject(i);
                    String path = item.optString("path", "");
                    String type = item.optString("type", "file");

                    if ("file".equalsIgnoreCase(type) && path != null) {
                        String lowerPath = path.toLowerCase();
                        if (lowerPath.endsWith(".parquet") || lowerPath.endsWith(".jsonl") || lowerPath.endsWith(".json")
                                || lowerPath.endsWith(".csv") || lowerPath.endsWith(".txt")) {

                            boolean splitMatch = split == null || split.isEmpty() || lowerPath.contains(split.toLowerCase());
                            boolean cfgMatch = cfg == null || cfg.isEmpty() || "default".equalsIgnoreCase(cfg) || lowerPath.contains(cfg.toLowerCase());

                            if (splitMatch || cfgMatch) {
                                String resolveUrl = "https://huggingface.co/datasets/" + repo + "/resolve/main/" + path;
                                pendingHubFileUrls.add(resolveUrl);
                            }
                        }
                    }
                }
            }
        } catch (Exception ex) {
            System.err.printf("[HF-HUB-FALLBACK][run=%s] Failed to query Hub repository tree API for %s: %s\n",
                    runTag, repo, ex.getMessage());
        }

        if (!pendingHubFileUrls.isEmpty()) {
            System.out.printf("[HF-HUB-FALLBACK][run=%s] Discovered %d matching repository files for %s (%s/%s)\n",
                    runTag, pendingHubFileUrls.size(), repo, cfg, split);
            return fetchNextHubFileChunk(runTag);
        } else {
            System.err.printf("[HF-HUB-FALLBACK][run=%s] No matching repository files found for %s (%s/%s)\n",
                    runTag, repo, cfg, split);
            return false;
        }
    }

    private String extractHubFileName(String url, int index) {
        if (url != null && url.contains("/")) {
            String name = url.substring(url.lastIndexOf('/') + 1);
            if (name.contains("?")) {
                name = name.substring(0, name.indexOf('?'));
            }
            if (!name.isEmpty()) {
                return name;
            }
        }
        return String.format("%04d_hub_file", index);
    }

    private boolean fetchNextHubFileChunk(String runTag) {
        while (currentHubFileIndex < pendingHubFileUrls.size()) {
            if (isBoundsExceeded()) {
                endOfStream = true;
                return false;
            }
            String fileUrl = pendingHubFileUrls.get(currentHubFileIndex++);
            System.out.printf("[HF-HUB-STREAM][run=%s] Downloading hub file %d/%d: %s\n",
                    runTag, currentHubFileIndex, pendingHubFileUrls.size(), fileUrl);
            try {
                DownloadRequest req = newDownloadRequest(fileUrl).setReadTimeoutMs(60000);
                File targetDir = getResolvedOutputDir();
                String fileName = extractHubFileName(fileUrl, currentHubFileIndex - 1);
                File persistedFile = new File(targetDir, fileName);
                DownloadResult res;
                long dlBytes;
                if (downloader instanceof HuggingFaceDownloader) {
                    if (!targetDir.exists()) targetDir.mkdirs();
                    res = ((HuggingFaceDownloader) downloader).downloadToFile(req, persistedFile);
                    dlBytes = res.getDownloadedBytes();
                } else {
                    res = downloader.download(req);
                    if (res != null && res.isSuccess()) {
                        byte[] rawBytes = res.getRawBytes();
                        dlBytes = res.getDownloadedBytes() > 0 ? res.getDownloadedBytes() : (rawBytes != null ? rawBytes.length : 0);
                        if (rawBytes != null && rawBytes.length > 0) {
                            if (!targetDir.exists()) targetDir.mkdirs();
                            Files.write(persistedFile.toPath(), rawBytes);
                        }
                        res.close();
                    } else {
                        dlBytes = res != null ? res.getDownloadedBytes() : 0;
                    }
                }
                if (res != null && res.isSuccess() && persistedFile.isFile() && persistedFile.length() > 0) {
                    totalRawBytesDownloaded += dlBytes;
                    stats.addDownloadedBytes(dlBytes);
                    String lowerName = fileName.toLowerCase();
                    if (lowerName.endsWith(".parquet") && isRealParquetFile(persistedFile)) {
                        activeFileIterator = new AdapterStreamIterator(persistedFile, "PARQUET");
                    } else {
                        activeFileIterator = new FileLineSampleIterator(persistedFile);
                    }
                    activeIteratorBuffered = null;
                    System.out.printf("[HF-HUB-STREAM][run=%s] Streaming persisted hub file %s (%.1f KB, bounded iterator)\n",
                            runTag, persistedFile.getAbsolutePath(), persistedFile.length() / 1024.0);
                    return true;
                }
            } catch (Exception ex) {
                System.err.printf("[HF-HUB-STREAM][run=%s] Error fetching/parsing hub file %s: %s\n",
                        runTag, fileUrl, ex.getMessage());
            }
        }
        return false;
    }

    private static boolean isRealParquetFile(File file) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r")) {
            if (raf.length() < 8) return false;
            byte[] head = new byte[4];
            raf.readFully(head);
            if (!"PAR1".equals(new String(head, StandardCharsets.US_ASCII))) return false;
            raf.seek(raf.length() - 4);
            byte[] tail = new byte[4];
            raf.readFully(tail);
            return "PAR1".equals(new String(tail, StandardCharsets.US_ASCII));
        } catch (Exception e) {
            return false;
        }
    }

    private String extractParquetFileName(String url, int index) {
        if (url != null && url.contains("/")) {
            String name = url.substring(url.lastIndexOf('/') + 1);
            if (name.contains("?")) name = name.substring(0, name.indexOf('?'));
            if (!name.isEmpty() && name.endsWith(".parquet")) return name;
        }
        return String.format("%04d.parquet", index);
    }

    private boolean fetchNextParquetFileChunk(String runTag) {
        while (currentParquetUrlIndex < pendingParquetUrls.size()) {
            if (isBoundsExceeded()) {
                endOfStream = true;
                return false;
            }
            String fileUrl = pendingParquetUrls.get(currentParquetUrlIndex++);
            System.out.printf("[HF-PARQUET-STREAM][run=%s] Downloading parquet file %d/%d: %s\n",
                    runTag, currentParquetUrlIndex, pendingParquetUrls.size(), fileUrl);
            try {
                DownloadRequest req = newDownloadRequest(fileUrl).setReadTimeoutMs(60000);
                File targetDir = getResolvedOutputDir();
                String fileName = extractParquetFileName(fileUrl, currentParquetUrlIndex - 1);
                File persistedParquetFile = new File(targetDir, fileName);
                DownloadResult res;
                long dlBytes;
                if (downloader instanceof HuggingFaceDownloader) {
                    if (!targetDir.exists()) targetDir.mkdirs();
                    res = ((HuggingFaceDownloader) downloader).downloadToFile(req, persistedParquetFile);
                    dlBytes = res.getDownloadedBytes();
                } else {
                    res = downloader.download(req);
                    if (res != null && res.isSuccess()) {
                        byte[] rawBytes = res.getRawBytes();
                        dlBytes = res.getDownloadedBytes() > 0 ? res.getDownloadedBytes() : (rawBytes != null ? rawBytes.length : 0);
                        if (rawBytes != null && rawBytes.length > 0) {
                            if (!targetDir.exists()) targetDir.mkdirs();
                            Files.write(persistedParquetFile.toPath(), rawBytes);
                        }
                        res.close();
                    } else {
                        dlBytes = res != null ? res.getDownloadedBytes() : 0;
                    }
                }
                if (res != null && res.isSuccess() && persistedParquetFile.isFile() && persistedParquetFile.length() > 0) {
                    totalRawBytesDownloaded += dlBytes;
                    stats.addDownloadedBytes(dlBytes);
                    activeFileIterator = new AdapterStreamIterator(persistedParquetFile, "PARQUET");
                    activeIteratorBuffered = null;
                    System.out.printf("[HF-PARQUET-STREAM][run=%s] Streaming persisted parquet file %s (bounded iterator)\n",
                            runTag, persistedParquetFile.getAbsolutePath());
                    return true;
                }
            } catch (Exception ex) {
                System.err.printf("[HF-PARQUET-STREAM][run=%s] Error fetching/parsing parquet file %s: %s\n",
                        runTag, fileUrl, ex.getMessage());
            }
        }
        return false;
    }

    @Override
    public void close() {
        endOfStream = true;
        currentChunk.clear();
        if (activeFileIterator instanceof Closeable) {
            try { ((Closeable) activeFileIterator).close(); } catch (Exception ignored) {}
        }
        activeFileIterator = null;
        activeIteratorBuffered = null;
    }
}
