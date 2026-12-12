package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import eu.kalafatic.evolution.forge.data.impl.source.DatasetMetadataFilter;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Authoritative dataset preparation service converting user-selected dataset items into a unified EVO native .evodata dataset artifact.
 * Handles intelligent source discovery, format detection, adapter selection, normalization, deduplication,
 * multi-source merging, target limiting, and failure isolation.
 */
public class DatasetPreparationService {

    private final SourceAdapterRegistry registry;

    public DatasetPreparationService() {
        this(SourceAdapterRegistry.createDefaultRegistry());
    }

    public DatasetPreparationService(SourceAdapterRegistry registry) {
        this.registry = registry != null ? registry : SourceAdapterRegistry.createDefaultRegistry();
    }

    public DatasetPreparationResult prepareDatasets(List<DatasetItem> datasetItems, DatasetPreparationContext context, File outputDir) throws Exception {
        DatasetPreparationResult result = new DatasetPreparationResult();
        if (context == null) {
            context = new DatasetPreparationContext();
        }

        if (outputDir == null) {
            outputDir = new File(System.getProperty("user.home"), "workspace/datasets");
        }
        if (!outputDir.exists()) {
            outputDir.mkdirs();
        }

        // 1. Filter to checked items while strictly preserving user-defined order
        List<DatasetItem> checkedItems = new ArrayList<>();
        if (datasetItems != null) {
            for (DatasetItem item : datasetItems) {
                if (item != null && item.isChecked() && item.getPath() != null && !item.getPath().trim().isEmpty()) {
                    checkedItems.add(item);
                }
            }
        }

        context.log("[forge.dataset] Selected dataset items: " + checkedItems.size());
        result.setTargetBytes(context.getTargetUsableBytes());

        if (checkedItems.isEmpty()) {
            context.log("[FORGE-COMPILER] Warning: No checked dataset sources selected.");
            result.setStatus(DatasetPreparationResult.Status.INSUFFICIENT_DATA);
            result.getWarnings().add("No checked dataset sources selected.");
            return result;
        }

        // Reject model directories BEFORE the cache-key walk. The cache key hashes every
        // source file, and walking a 59 GB model directory as data is both wrong and slow.
        for (java.util.Iterator<DatasetItem> it = checkedItems.iterator(); it.hasNext(); ) {
            DatasetItem item = it.next();
            if (isPretrainedModelDirectory(item.getPath())) {
                context.log(String.format("[FORGE-SOURCE] source=%s status=REJECTED reason=pretrained-model-directory", item.getPath()));
                result.getFailedSources().add(item.getPath());
                result.getErrors().add("Pretrained model directory cannot be used as a training-data source: " + item.getPath());
                it.remove();
            }
        }
        if (checkedItems.isEmpty()) {
            result.setStatus(DatasetPreparationResult.Status.FAILED);
            return result;
        }

        // Generate canonical output evodata file (custom named file if specified, else timestamped)
        File evodataFile;
        if (context.getTargetOutputFile() != null) {
            evodataFile = context.getTargetOutputFile();
            if (evodataFile.getParentFile() != null && !evodataFile.getParentFile().exists()) {
                evodataFile.getParentFile().mkdirs();
            }
            outputDir = evodataFile.getParentFile() != null ? evodataFile.getParentFile() : outputDir;
        } else {
            String timestampStr = new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date());
            evodataFile = new File(outputDir, timestampStr + ".evodata");
        }

        String cacheKey = computeCacheKey(checkedItems, context.getTargetUsableBytes(), context.getValidationSplitRatio(), context.getMinQualityScore());
        if (context.getAdaptationMetadata() != null) {
            cacheKey = cacheKey + "_" + Integer.toHexString(context.getAdaptationMetadata().toString().hashCode());
        }
        File cacheFile = new File(outputDir, "prepared_" + cacheKey + ".evodata");

        // Re-use cached evodata artifact if exact sources & configuration match
        if (cacheFile.exists() && cacheFile.length() > 0) {
            try {
                EvoDatasetArtifact cachedArtifact = EvoDatasetArtifact.load(cacheFile);
                if (cachedArtifact != null && cachedArtifact.getStatus() != EvoDatasetArtifact.Status.FAILED && !cachedArtifact.getTrainSamples().isEmpty()) {
                    context.log("[FORGE-COMPILER] Reusing cached prepared dataset artifact: " + cacheFile.getName());
                    result.setArtifact(cachedArtifact);
                    result.setSamples(cachedArtifact.getSamples());
                    result.setStatus(DatasetPreparationResult.Status.SUCCESS);
                    result.setOutputPath(cacheFile.getAbsolutePath());

                    for (DatasetItem item : checkedItems) {
                        result.getSuccessfulSources().add(item.getPath());
                    }
                    populateResultMetrics(result, cachedArtifact.getSamples(), checkedItems.size());
                    // Restore the record/duplicate counters from the cached artifact's
                    // statistics so the cache-reuse path does not log a misleading
                    // "Records Read: 0" (the records were read on the original run).
                    DatasetSourceStats cachedStats = cachedArtifact.getStats();
                    if (cachedStats != null) {
                        result.setRecordsRead(cachedStats.getTotalSamplesRead() > 0
                                ? cachedStats.getTotalSamplesRead()
                                : cachedStats.getAcceptedRecords() + cachedStats.getRejectedRecords() + cachedStats.getDuplicateRecords());
                        result.setRecordsAccepted(cachedStats.getAcceptedRecords());
                        result.setRecordsRejected(cachedStats.getRejectedRecords());
                        result.setDuplicateCount(cachedStats.getDuplicateRecords());
                        result.setDuplicateBytes(cachedStats.getDuplicateBytes());
                    }
                    logFinalSummary(context, result, cacheFile.getAbsolutePath());
                    return result;
                }
            } catch (Exception ex) {
                context.log("[FORGE-COMPILER] Cache artifact loading failed, rebuilding: " + ex.getMessage());
            }
        }

        // 2. DISCOVER, IDENTIFY, ANALYZE: First analysis phase before conversion
        context.log("[FORGE-ANALYSIS] Analyzing " + checkedItems.size() + " selected sources...");
        List<NormalizedSample> allRawSamples = new ArrayList<>();
        long totalRecordsRead = 0;

        for (DatasetItem item : checkedItems) {
            if (context.isCancelled()) {
                context.log("[FORGE-PROCESS] Dataset preparation cancelled.");
                result.setStatus(DatasetPreparationResult.Status.CANCELLED);
                return result;
            }

            if (isPretrainedModelDirectory(item.getPath())) {
                context.log(String.format("[FORGE-SOURCE] source=%s status=REJECTED reason=pretrained-model-directory", item.getPath()));
                result.getFailedSources().add(item.getPath());
                result.getErrors().add("Pretrained model directory cannot be used as a training-data source: " + item.getPath());
                continue;
            }

            DatasetSourceAdapter adapter = registry.findAdapter(item);
            String adapterName = adapter != null ? adapter.getClass().getSimpleName() : "NONE";

            context.log(String.format("[FORGE-SOURCE] source=%s type=%s format=%s", item.getPath(), item.getType(), adapterName));

            if (adapter == null) {
                context.log(String.format("[FORGE-ANALYSIS] source=%s adapter=NONE estimatedBytes=0 status=SKIPPED", item.getPath()));
                result.getSkippedSources().add(item.getPath());
                continue;
            }

            DatasetInspection inspection = adapter.inspect(item);
            context.log(String.format("[FORGE-ANALYSIS] source=%s adapter=%s estimatedBytes=%d status=%s",
                    item.getPath(), adapterName, inspection.getEstimatedBytes(),
                    inspection.isSupported() ? "VALID" : "INVALID"));

            if (!inspection.isSupported() || !inspection.isExists()) {
                context.log(String.format("[FORGE-ADAPTER] source=%s adapter=%s status=FAILED error=%s", item.getPath(), adapterName, inspection.getDetails()));
                result.getFailedSources().add(item.getPath());
                result.getErrors().add("Source inaccessible or unsupported: " + item.getPath() + " (" + inspection.getDetails() + ")");
                continue;
            }

            // 3. CONVERT via Adapter with Failure Isolation
            try {
                context.log(String.format("[FORGE-ADAPTER] source=%s adapter=%s status=PROCESSING", item.getPath(), adapterName));
                List<NormalizedSample> converted = adapter.convert(item, context);
                int count = converted != null ? converted.size() : 0;
                totalRecordsRead += count;

                if (count == 0) {
                    // A source that yields zero normalized records was not successfully
                    // processed; it is treated as a failed source so callers never treat an
                    // empty dataset as usable training data.
                    context.log(String.format("[FORGE-PROCESS] source=%s recordsRead=0 status=EMPTY (source produced no usable records)",
                            item.getPath()));
                    result.getFailedSources().add(item.getPath());
                    result.getErrors().add("Source produced no records: " + item.getPath());
                } else {
                    context.log(String.format("[FORGE-PROCESS] source=%s recordsRead=%d status=READ (dedup/rejection applied in merge stage)",
                            item.getPath(), count));
                    allRawSamples.addAll(converted);
                    result.getSuccessfulSources().add(item.getPath());
                }
            } catch (Exception ex) {
                context.log(String.format("[FORGE-ADAPTER] source=%s adapter=%s status=FAILED error=%s", item.getPath(), adapterName, ex.getMessage()));
                result.getFailedSources().add(item.getPath());
                result.getErrors().add("Adapter error on " + item.getPath() + ": " + ex.getMessage());
            }
        }

        // 4. MERGE, CLEAN, FILTER, DEDUPLICATE Quality Pipeline
        Set<String> seenHashes = new HashSet<>();
        Set<String> seenNormalizedTextHashes = new HashSet<>();
        List<NormalizedSample> deduplicatedSamples = new ArrayList<>();
        long totalRecordsRejected = 0;
        long duplicateCount = 0;
        long normalizedDuplicateCount = 0;
        long duplicateBytes = 0;
        long currentUsableBytes = 0;
        long targetBytes = context.getTargetUsableBytes();
        double minQualityScore = context.getMinQualityScore();

        for (NormalizedSample sample : allRawSamples) {
            if (context.isCancelled()) break;

            if (sample == null || sample.toFullText().trim().isEmpty()) {
                totalRecordsRejected++;
                continue;
            }

            if (minQualityScore > 0.0 && sample.getQualityScore() < minQualityScore) {
                totalRecordsRejected++;
                continue;
            }

            byte[] sampleBytes = sample.toFullText().getBytes(StandardCharsets.UTF_8);

            // Exact hash deduplication
            String h = sample.getHash();
            if (h != null && !h.isEmpty() && seenHashes.contains(h)) {
                duplicateBytes += sampleBytes.length;
                duplicateCount++;
                continue;
            }

            // Normalized text deduplication (lowercase + alphanumeric stripping)
            String normText = sample.toFullText().toLowerCase().replaceAll("[^a-z0-9]", "");
            if (!normText.isEmpty() && seenNormalizedTextHashes.contains(normText)) {
                duplicateBytes += sampleBytes.length;
                normalizedDuplicateCount++;
                continue;
            }

            if (h != null && !h.isEmpty()) {
                seenHashes.add(h);
            }
            if (!normText.isEmpty()) {
                seenNormalizedTextHashes.add(normText);
            }

            // Deterministic target limit truncation
            if (targetBytes > 0 && currentUsableBytes + sampleBytes.length > targetBytes && !deduplicatedSamples.isEmpty()) {
                break;
            }

            deduplicatedSamples.add(sample);
            currentUsableBytes += sampleBytes.length;
        }

        long totalDuplicateCount = duplicateCount + normalizedDuplicateCount;

        result.setRecordsRead(totalRecordsRead);
        result.setRecordsAccepted(deduplicatedSamples.size());
        result.setRecordsRejected(totalRecordsRejected);
        result.setDuplicateCount(totalDuplicateCount);
        result.setDuplicateBytes(duplicateBytes);

        context.log(String.format("[FORGE-DEDUPE] inputRecords=%d duplicates=%d rejected=%d uniqueRecords=%d",
                totalRecordsRead, duplicateCount, totalRecordsRejected, deduplicatedSamples.size()));

        context.log(String.format("[FORGE-MERGE] sources=%d records=%d usableBytes=%d",
                result.getSuccessfulSources().size(), deduplicatedSamples.size(), currentUsableBytes));

        // Data-driven dataset profile: information content, diversity and redundancy.
        // This drives the architecture/vocabulary/training decisions, so a redundant
        // large corpus is not over-valued relative to a smaller, diverse one.
        eu.kalafatic.evolution.forge.data.api.DatasetProfile profile =
                eu.kalafatic.evolution.forge.data.api.DatasetProfile.compute(deduplicatedSamples);
        context.log("[FORGE-PROFILE] " + profile.summarize());

        if (deduplicatedSamples.isEmpty()) {
            context.log("[FORGE-COMPILER] Error: No usable normalized samples generated from sources.");
            result.setStatus(DatasetPreparationResult.Status.FAILED);
            result.getErrors().add("No usable normalized samples generated from checked sources.");
            return result;
        }

        // Compute total estimated tokens for stats before saving artifact
        long totalTokens = 0;
        for (NormalizedSample s : deduplicatedSamples) {
            byte[] b = s.toFullText().getBytes(StandardCharsets.UTF_8);
            totalTokens += s.getTokenCount() > 0 ? s.getTokenCount() : (b.length / 4);
        }

        // 5. EVO NATIVE DATASET COMPILATION -> timestamp.evodata
        DatasetSourceConfig sourceConfig = new DatasetSourceConfig("MULTI_SOURCE", "checked_sources_" + checkedItems.size());
        DatasetSourceStats stats = context.getStats();
        if (stats == null) stats = new DatasetSourceStats();
        stats.setRequestedUsableBytes(targetBytes);
        stats.setAcceptedBytes(currentUsableBytes);
        stats.setDuplicateBytes(duplicateBytes);
        stats.setAcceptedSamples(deduplicatedSamples.size());
        stats.setRejectedSamples(totalRecordsRejected);
        stats.setExactDuplicates(duplicateCount);
        stats.setNormalizedDuplicates(normalizedDuplicateCount);
        stats.setEstimatedTokens(totalTokens);

        EvoDatasetArtifact artifact = new EvoDatasetArtifact(evodataFile);
        if (context.getAdaptationMetadata() != null) {
            artifact.setAdaptationMetadata(context.getAdaptationMetadata());
        }
        artifact.save(deduplicatedSamples, sourceConfig, stats, context.getValidationSplitRatio());

        // Also update cache file for fast re-use
        EvoDatasetArtifact cacheArtifact = new EvoDatasetArtifact(cacheFile);
        if (context.getAdaptationMetadata() != null) {
            cacheArtifact.setAdaptationMetadata(context.getAdaptationMetadata());
        }
        cacheArtifact.save(deduplicatedSamples, sourceConfig, stats, context.getValidationSplitRatio());

        result.setArtifact(artifact);
        result.setSamples(artifact.getSamples());
        result.setOutputPath(evodataFile.getAbsolutePath());

        // Process status: PARTIAL if some sources failed; INSUFFICIENT_DATA if artifact status is INSUFFICIENT_SOURCE_DATA; SUCCESS if all non-skipped sources succeeded and target reached
        if (!result.getFailedSources().isEmpty() && !result.getSuccessfulSources().isEmpty()) {
            result.setStatus(DatasetPreparationResult.Status.PARTIAL);
        } else if (artifact.getStatus() == EvoDatasetArtifact.Status.INSUFFICIENT_SOURCE_DATA) {
            result.setStatus(DatasetPreparationResult.Status.INSUFFICIENT_DATA);
        } else {
            result.setStatus(DatasetPreparationResult.Status.SUCCESS);
        }

        populateResultMetrics(result, deduplicatedSamples, checkedItems.size());

        context.log(String.format("[FORGE-COMPILER] output=%s usableBytes=%d status=SUCCESS",
                evodataFile.getName(), result.getAcceptedBytes()));

        if (targetBytes > 0) {
            double coverage = (currentUsableBytes * 100.0 / targetBytes);
            String quantityStatus = (currentUsableBytes < targetBytes) ? "INSUFFICIENT_DATA" : "TARGET_REACHED";
            context.log(String.format("[FORGE-QUANTITY] targetBytes=%d actualBytes=%d coverage=%.2f%% status=%s",
                    targetBytes, currentUsableBytes, coverage, quantityStatus));
        } else {
            // No explicit target: report the actual data volume without inventing a
            // misleading "coverage %" against an arbitrary cap.
            context.log(String.format("[FORGE-QUANTITY] targetBytes=unlimited actualBytes=%d status=READY",
                    currentUsableBytes));
        }

        logFinalSummary(context, result, evodataFile.getAbsolutePath());
        return result;
    }

    /**
     * A Hugging Face model directory must never be ingested as ordinary text data. The
     * model path belongs to the adaptation model selector, not the dataset table.
     */
    private static boolean isPretrainedModelDirectory(String path) {
        if (path == null || path.isBlank()) return false;
        File f = new File(path);
        if (!f.isDirectory()) return false;
        if (!new File(f, "config.json").isFile()) return false;
        File[] files = f.listFiles();
        if (files == null) return false;
        for (File c : files) {
            String n = c.getName().toLowerCase(Locale.ROOT);
            if (n.endsWith(".safetensors") || n.equals("model.safetensors.index.json")
                    || n.equals("pytorch_model.bin.index.json")) {
                return true;
            }
        }
        return false;
    }

    private void populateResultMetrics(DatasetPreparationResult result, List<NormalizedSample> samples, int sourcesCount) {
        result.setSourcesProcessed(sourcesCount);
        result.setSamples(samples);

        int convCount = 0;
        int msgCount = 0;
        long totalBytes = 0;
        long tokens = 0;

        for (NormalizedSample s : samples) {
            byte[] b = s.toFullText().getBytes(StandardCharsets.UTF_8);
            totalBytes += b.length;
            tokens += s.getTokenCount() > 0 ? s.getTokenCount() : (b.length / 4);

            if (s.getType() == TrainingSampleType.CONVERSATION) {
                convCount++;
                if (s.getConversationMessages() != null) {
                    msgCount += s.getConversationMessages().size();
                }
            } else if (s.getMessages() != null && !s.getMessages().isEmpty()) {
                convCount++;
                msgCount += s.getMessages().size();
            }
        }

        result.setAcceptedBytes(totalBytes);
        result.setEstimatedTokens(tokens);
        result.setConversationsCount(convCount);
        result.setMessagesCount(msgCount);
        if (result.getArtifact() != null) {
            result.setTrainSamplesCount(result.getArtifact().getTrainSamples().size());
            result.setValSamplesCount(result.getArtifact().getValSamples().size());
        } else {
            result.setTrainSamplesCount(samples.size());
            result.setValSamplesCount(0);
        }
    }

    private void logFinalSummary(DatasetPreparationContext context, DatasetPreparationResult result, String outputPath) {
        context.log("[forge.dataset]");
        context.log("[forge.dataset] Native preparation complete");
        context.log("Successful Sources: " + result.getSuccessfulSources().size());
        context.log("Failed Sources: " + result.getFailedSources().size());
        context.log("Skipped Sources: " + result.getSkippedSources().size());
        context.log("Records Read: " + result.getRecordsRead());
        context.log("Records Accepted: " + result.getRecordsAccepted());
        context.log("Records Rejected: " + result.getRecordsRejected());
        context.log("Duplicate Count: " + result.getDuplicateCount());
        context.log("Usable Bytes: " + result.getAcceptedBytes());
        context.log("Target Bytes: " + (result.getTargetBytes() > 0 ? String.valueOf(result.getTargetBytes()) : "unlimited"));
        context.log("Output: " + outputPath);
        context.log("Status: " + result.getStatus().name());
    }

    public static final String SCHEMA_VERSION = "2.0";

    private String computeCacheKey(List<DatasetItem> items, long targetBytes, double valSplitRatio, double minQualityScore) {
        StringBuilder sb = new StringBuilder();
        sb.append("schema=").append(SCHEMA_VERSION).append(";");
        sb.append("target=").append(targetBytes).append(";");
        sb.append("val=").append(valSplitRatio).append(";");
        sb.append("qual=").append(minQualityScore).append(";");
        if (registry != null && registry.getAdapters() != null) {
            sb.append("adapters=");
            for (DatasetSourceAdapter a : registry.getAdapters()) {
                sb.append(a.getClass().getSimpleName()).append(",");
            }
            sb.append(";");
        }
        for (DatasetItem item : items) {
            sb.append(item.getType()).append(":").append(item.getPath()).append(":");
            File f = new File(item.getPath());
            if (f.exists()) {
                if (f.isDirectory()) {
                    try (Stream<Path> walk = Files.walk(f.toPath())) {
                        List<Path> childFiles = walk.filter(Files::isRegularFile)
                                .filter(p -> !DatasetMetadataFilter.isMetadataFile(p))
                                .sorted()
                                .collect(Collectors.toList());
                        for (Path cp : childFiles) {
                            sb.append(cp.toString()).append(":").append(sha256FileContent(cp.toFile())).append(";");
                        }
                    } catch (Exception ignored) {
                        sb.append(f.getAbsolutePath()).append(":").append(sha256FileContent(f));
                    }
                } else {
                    sb.append(f.getAbsolutePath()).append(":").append(sha256FileContent(f));
                }
            }
            sb.append(";");
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                String h = Integer.toHexString(0xff & b);
                if (h.length() == 1) hex.append('0');
                hex.append(h);
            }
            return hex.substring(0, 16);
        } catch (Exception ex) {
            return String.valueOf(sb.toString().hashCode());
        }
    }

    /**
     * Content-based file fingerprint: a change to the file content invalidates the
     * cache even when timestamps/sizes are preserved (copy/sync tooling).
     */
    private String sha256FileContent(File file) {
        try (InputStream in = Files.newInputStream(file.toPath())) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) > 0) {
                md.update(buf, 0, read);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : md.digest()) {
                String h = Integer.toHexString(0xff & b);
                if (h.length() == 1) hex.append('0');
                hex.append(h);
            }
            return hex.toString();
        } catch (Exception ex) {
            // Fall back to size+mtime when content cannot be read.
            return "unreadable:" + file.lastModified() + ":" + file.length();
        }
    }
}
