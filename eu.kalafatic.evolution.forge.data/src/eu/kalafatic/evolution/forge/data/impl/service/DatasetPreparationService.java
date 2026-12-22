package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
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

import org.json.JSONObject;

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
import java.util.Map;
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

        if (context.isCancelled()) {
            result.setStatus(DatasetPreparationResult.Status.CANCELLED);
            context.log("[FORGE-PROCESS] Dataset preparation cancelled before start; existing artifacts untouched.");
            return result;
        }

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
        // Cache key includes the preparation/qualification policy version and the cleaning
        // pipeline version so artifacts produced by an older pipeline implementation are never
        // silently reused after logic fixes.
        cacheKey = cacheKey + "_prep_" + eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification.PREPARATION_VERSION
                + "_qual_" + eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification.QUALITY_POLICY_VERSION
                + "_clean_" + eu.kalafatic.evolution.forge.data.impl.service.PreparationDiagnostics.CLEANING_PIPELINE_VERSION;
        eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig cacheSemantic = context.getSemanticSimilarityConfig();
        if (cacheSemantic != null && cacheSemantic.isEnabled()) {
            cacheKey = cacheKey + "_sem_" + Integer.toHexString(cacheSemantic.toJson().toString().hashCode());
        }
        if (context.getAdaptationMetadata() != null) {
            cacheKey = cacheKey + "_" + Integer.toHexString(context.getAdaptationMetadata().toString().hashCode());
        }
        File cacheFile = new File(outputDir, "prepared_" + cacheKey + ".evodata");

        // Re-use cached evodata artifact if exact sources & configuration match AND the
        // cached artifact reflects the current cleaning/qualification pipeline. A stale
        // cached qualification verdict is never trusted blindly.
        if (cacheFile.exists() && cacheFile.length() > 0) {
            try {
                EvoDatasetArtifact cachedArtifact = EvoDatasetArtifact.loadMetadataOnly(cacheFile);
                if (cachedArtifact != null
                        && cachedArtifact.getStatus() != EvoDatasetArtifact.Status.FAILED
                        && cachedArtifact.getStatus() != EvoDatasetArtifact.Status.CORRUPTED
                        && cachedArtifact.getReportedTrainSampleCount() > 0
                        && cachedArtifact.getQualificationReport() != null
                        && isCurrentCleaningPipeline(cachedArtifact.getPreparationDiagnostics())) {
                    context.log("[FORGE-COMPILER] Reusing cached prepared dataset artifact: " + cacheFile.getName());
                    // When the caller requested an explicit target output file, publish a
                    // canonical copy at that path atomically (never silently return only the
                    // internal cache path, and never destroy a previous target on failure).
                    EvoDatasetArtifact effectiveArtifact = cachedArtifact;
                    File effectiveFile = cacheFile;
                    if (context.getTargetOutputFile() != null) {
                        File requested = context.getTargetOutputFile();
                        if (!requested.getCanonicalFile().equals(cacheFile.getCanonicalFile())) {
                            if (requested.getParentFile() != null) requested.getParentFile().mkdirs();
                            java.nio.file.Path tmp = java.nio.file.Paths.get(requested.getAbsolutePath()
                                    + ".cachecopy." + java.util.UUID.randomUUID().toString() + ".tmp");
                            try {
                                java.nio.file.Files.copy(cacheFile.toPath(), tmp,
                                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                try {
                                    java.nio.file.Files.move(tmp, requested.toPath(),
                                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                } catch (java.nio.file.AtomicMoveNotSupportedException am) {
                                    java.nio.file.Files.move(tmp, requested.toPath(),
                                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                }
                            } catch (Exception copyEx) {
                                try { java.nio.file.Files.deleteIfExists(tmp); } catch (Exception ignored) {}
                                throw copyEx;
                            }
                            effectiveFile = requested;
                            effectiveArtifact = EvoDatasetArtifact.loadMetadataOnly(requested);
                        }
                    }
                    result.setArtifact(effectiveArtifact);
                    final EvoDatasetArtifact lazyArtifact = effectiveArtifact;
                    // Lazy view: the canonical artifact remains on disk; samples are materialized
                    // only if a caller explicitly asks for the legacy list view.
                    result.setSamplesSupplier(lazyArtifact::getSamples);
                    result.setStatus(DatasetPreparationResult.Status.SUCCESS);
                    result.setOutputPath(effectiveFile.getAbsolutePath());
                    cachedArtifact = effectiveArtifact;

                    for (DatasetItem item : checkedItems) {
                        result.getSuccessfulSources().add(item.getPath());
                    }
                    result.setSourcesProcessed(checkedItems.size());
                    result.setTrainSamplesCount((int) Math.min(Integer.MAX_VALUE, cachedArtifact.getReportedTrainSampleCount()));
                    result.setValSamplesCount((int) Math.min(Integer.MAX_VALUE, cachedArtifact.getReportedValSampleCount()));
                    JSONObject cachedPrep = cachedArtifact.getPreparationDiagnostics();
                    if (cachedPrep != null && cachedPrep.optJSONObject("sourceAccounting") != null) {
                        result.setSourceAccounting(new JSONObject(cachedPrep.getJSONObject("sourceAccounting").toString()));
                    }
                    DatasetSourceStats cachedStats = cachedArtifact.getStats();
                    if (cachedStats != null) {
                        result.setAcceptedBytes(cachedStats.getAcceptedBytes());
                        result.setEstimatedTokens(cachedStats.getEstimatedTokens());
                        result.setRecordsRead(cachedStats.getTotalSamplesRead() > 0
                                ? cachedStats.getTotalSamplesRead()
                                : cachedStats.getAcceptedRecords() + cachedStats.getRejectedRecords() + cachedStats.getDuplicateRecords());
                        result.setRecordsAccepted(cachedStats.getAcceptedRecords());
                        result.setRecordsRejected(cachedStats.getRejectedRecords());
                        result.setDuplicateCount(cachedStats.getDuplicateRecords());
                        result.setDuplicateBytes(cachedStats.getDuplicateBytes());
                    }
                    logFinalSummary(context, result, effectiveFile.getAbsolutePath());
                    return result;
                } else if (cachedArtifact != null) {
                    context.log("[FORGE-COMPILER] Cached artifact lacks current cleaning/qualification pipeline or is unusable; rebuilding: " + cacheFile.getName());
                }
            } catch (Exception ex) {
                context.log("[FORGE-COMPILER] Cache artifact loading failed, rebuilding: " + ex.getMessage());
            }
        }

        // 2-5. STREAMING PREPARATION:
        //   Source → streaming adapter → canonical sample → quality screening →
        //   disk-backed dedup (exact/normalized + SimHash LSH) → group-safe partition →
        //   spool → streaming .evodata writer. Bounded memory: no full corpus in heap.
        DatasetSourceConfig sourceConfig3 = new DatasetSourceConfig("MULTI_SOURCE", "checked_sources_" + checkedItems.size());
        DatasetSourceStats stats3 = context.getStats();
        if (stats3 == null) stats3 = new DatasetSourceStats();
        try {
            StreamingPreparationPipeline.prepare(evodataFile, cacheFile, checkedItems, context, result,
                    registry, sourceConfig3, stats3, context.getTargetUsableBytes(),
                    context.getValidationSplitRatio(), context.getMinQualityScore());
        } catch (Exception ex) {
            String msg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            context.log("[FORGE-IO] Dataset preparation failed with an explicit I/O or pipeline error: " + msg);
            result.setStatus(DatasetPreparationResult.Status.FAILED);
            result.getErrors().add("Dataset preparation failed (I/O or pipeline error): " + msg);
            if (result.getArtifact() == null && evodataFile != null) {
                result.setOutputPath(evodataFile.getAbsolutePath());
            }
            return result;
        }
        if (result.getStatus() == DatasetPreparationResult.Status.CANCELLED
                || result.getStatus() == DatasetPreparationResult.Status.FAILED) {
            return result;
        }
        long targetBytes = context.getTargetUsableBytes();
        if (targetBytes > 0) {
            double coverage = (result.getAcceptedBytes() * 100.0 / targetBytes);
            String quantityStatus = (result.getAcceptedBytes() < targetBytes) ? "INSUFFICIENT_DATA" : "TARGET_REACHED";
            context.log(String.format("[FORGE-QUANTITY] targetBytes=%d actualBytes=%d coverage=%.2f%% status=%s",
                    targetBytes, result.getAcceptedBytes(), coverage, quantityStatus));
        } else {
            context.log(String.format("[FORGE-QUANTITY] targetBytes=unlimited actualBytes=%d status=READY",
                    result.getAcceptedBytes()));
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
        JSONObject sa = result.getSourceAccounting();
        if (sa != null && sa.length() > 0) {
            context.log("Physical Source Lines: " + sa.optLong("totalPhysicalLines", 0)
                    + " (empty: " + sa.optLong("totalEmptyLines", 0)
                    + ", skipped records: " + sa.optLong("totalSkippedRecords", 0) + ")");
        }
        context.log("Usable Bytes: " + result.getAcceptedBytes());
        context.log("Target Bytes: " + (result.getTargetBytes() > 0 ? String.valueOf(result.getTargetBytes()) : "unlimited"));
        context.log("Output: " + outputPath);
        context.log("Status: " + result.getStatus().name());
    }

    private static long countWords(String text) {
        if (text == null || text.isBlank()) return 0;
        return text.trim().split("\\s+").length;
    }

    /** Best-effort format id for canonical metadata when the adapter did not set one. */
    private static String formatFromAdapter(DatasetSourceAdapter adapter, DatasetItem item) {
        String name = adapter.getClass().getSimpleName();
        if (name.endsWith("Adapter")) name = name.substring(0, name.length() - "Adapter".length());
        String normalized = name.toLowerCase(Locale.ROOT);
        if (normalized.equals("text") || normalized.equals("folder") || normalized.equals("jsonl")
                || normalized.equals("json") || normalized.equals("csv") || normalized.equals("evodata")
                || normalized.equals("parquet") || normalized.equals("oasst1") || normalized.equals("git")
                || normalized.equals("huggingface")) {
            if (normalized.equals("oasst1") || normalized.equals("huggingface") || normalized.equals("git")) {
                return normalized;
            }
        }
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        if (f != null && f.isFile()) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            int dot = n.lastIndexOf('.');
            if (dot >= 0) return n.substring(dot + 1);
        }
        return normalized;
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
                    // Mirror FolderAdapter's security model: never follow symbolic links and
                    // never hash files resolving outside the selected root. Otherwise the
                    // cache-key walk would read external targets that preparation ignores.
                    try {
                        Path root = f.toPath().toAbsolutePath().normalize();
                        Path realRoot = root.toRealPath();
                        List<Path> childFiles;
                        try (Stream<Path> walk = Files.walk(root)) {
                            childFiles = walk
                                    .filter(p -> !Files.isSymbolicLink(p))
                                    .filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                                    .filter(p -> !DatasetMetadataFilter.isMetadataFile(p))
                                    .filter(p -> {
                                        try {
                                            return p.toRealPath().startsWith(realRoot);
                                        } catch (Exception e) {
                                            return false;
                                        }
                                    })
                                    .sorted()
                                    .collect(Collectors.toList());
                        }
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

    /**
     * A cached artifact is reusable only when its preparation diagnostics record the current
     * cleaning pipeline version. Artifacts produced by an older cleaning implementation must
     * be rebuilt rather than silently reusing a stale qualification verdict.
     */
    private static boolean isCurrentCleaningPipeline(JSONObject preparationDiagnostics) {
        if (preparationDiagnostics == null) return false;
        JSONObject cleaning = preparationDiagnostics.optJSONObject("cleaning");
        if (cleaning == null) return false;
        String version = cleaning.optString("version", "");
        return PreparationDiagnostics.CLEANING_PIPELINE_VERSION.equals(version);
    }
}
