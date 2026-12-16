package eu.kalafatic.evolution.controller.tools;

import java.io.File;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.cognitive.loop.CognitiveFailureType;
import eu.kalafatic.evolution.forge.data.api.preference.TrainingDataPreferences;
import eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionRequest;
import eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionResult;
import eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionService;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.impl.service.TrainingDataAcquisitionServiceImpl;
import eu.kalafatic.evolution.forge.data.impl.source.HuggingFaceDatasetSource;
import eu.kalafatic.evolution.forge.data.impl.source.LocalDatasetSource;

/**
 * System tool capability for dataset acquisition and preparation.
 * Interacts with TrainingDataAcquisitionService to download, extract,
 * clean, deduplicate, and package training datasets into .evodata artifacts.
 */
public class DatasetAcquisitionTool implements ITool {

    public static final String NAME = "dataset_acquisition";

    private final TrainingDataAcquisitionService acquisitionService;

    public DatasetAcquisitionTool() {
        this(new TrainingDataAcquisitionServiceImpl());
    }

    public DatasetAcquisitionTool(TrainingDataAcquisitionService acquisitionService) {
        this.acquisitionService = acquisitionService;
    }

    @Override
    public String getName() {
        return NAME;
    }

    public static File resolveDatasetOutputDir(String baseOutputDir, String repo) {
        return DatasetSourceConfig.resolveDatasetOutputDir(baseOutputDir, repo);
    }

    private void persistRawJsonlDataset(File targetOutputDir, String split, List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> samples) {
        if (samples == null || samples.isEmpty()) return;
        boolean hasExistingRawFile = false;
        File[] children = targetOutputDir.listFiles();
        if (children != null) {
            for (File child : children) {
                String name = child.getName().toLowerCase();
                if (name.endsWith(".parquet") || name.endsWith(".jsonl") || name.endsWith(".json") || name.endsWith(".csv") || name.endsWith(".txt")) {
                    hasExistingRawFile = true;
                    break;
                }
            }
        }
        if (!hasExistingRawFile) {
            String splitName = (split != null && !split.trim().isEmpty()) ? split.trim() : "train";
            File jsonlFile = new File(targetOutputDir, splitName + ".jsonl");
            try (java.io.PrintWriter writer = new java.io.PrintWriter(new java.io.OutputStreamWriter(new java.io.FileOutputStream(jsonlFile), java.nio.charset.StandardCharsets.UTF_8))) {
                for (eu.kalafatic.evolution.forge.data.api.NormalizedSample sample : samples) {
                    JSONObject row = new JSONObject();
                    if (sample.getInstruction() != null) row.put("instruction", sample.getInstruction());
                    if (sample.getResponse() != null) row.put("response", sample.getResponse());
                    if (sample.getText() != null) row.put("text", sample.getText());
                    if (sample.getMessages() != null && !sample.getMessages().isEmpty()) {
                        JSONArray msgs = new JSONArray();
                        for (var m : sample.getMessages()) {
                            msgs.put(new JSONObject().put("role", m.getRole()).put("content", m.getContent()));
                        }
                        row.put("messages", msgs);
                    }
                    writer.println(row.toString());
                }
                System.out.printf("[DATASET TOOL] Persisted %d downloaded raw samples to %s\n", samples.size(), jsonlFile.getAbsolutePath());
            } catch (Exception ex) {
                System.err.println("[DATASET TOOL] Failed to persist raw jsonl dataset to " + jsonlFile + ": " + ex.getMessage());
            }
        }
    }

    private static int verifyAcceptedCount(TrainingDataAcquisitionResult result) {
        return result != null && result.getGlobalStats() != null
                ? (int) Math.min(Integer.MAX_VALUE, result.getGlobalStats().getAcceptedSamples()) : 0;
    }

    /**
     * Streams accepted samples from the canonical .evodata artifact into the raw JSONL
     * persistence file without materializing the complete sample list in heap.
     */
    private void persistRawJsonlDatasetFromArtifact(File targetOutputDir, String split, File artifactFile, int expectedCount) {
        try {
            boolean hasExistingRawFile = false;
            File[] children = targetOutputDir.listFiles();
            if (children != null) {
                for (File child : children) {
                    String name = child.getName().toLowerCase();
                    if (name.endsWith(".parquet") || name.endsWith(".jsonl") || name.endsWith(".json") || name.endsWith(".csv") || name.endsWith(".txt")) {
                        hasExistingRawFile = true;
                        break;
                    }
                }
            }
            if (hasExistingRawFile || expectedCount <= 0) return;
            String splitName = (split != null && !split.trim().isEmpty()) ? split.trim() : "train";
            File jsonlFile = new File(targetOutputDir, splitName + ".jsonl");
            int written = 0;
            try (java.io.PrintWriter writer = new java.io.PrintWriter(new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(jsonlFile), java.nio.charset.StandardCharsets.UTF_8))) {
                eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData stream =
                        new eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData(
                                artifactFile, "data.jsonl", "val_data.jsonl");
                for (eu.kalafatic.evolution.forge.data.api.NormalizedSample sample : stream) {
                    JSONObject row = new JSONObject();
                    if (sample.getInstruction() != null) row.put("instruction", sample.getInstruction());
                    if (sample.getResponse() != null) row.put("response", sample.getResponse());
                    if (sample.getText() != null) row.put("text", sample.getText());
                    if (sample.getMessages() != null && !sample.getMessages().isEmpty()) {
                        JSONArray msgs = new JSONArray();
                        for (var m : sample.getMessages()) {
                            msgs.put(new JSONObject().put("role", m.getRole()).put("content", m.getContent()));
                        }
                        row.put("messages", msgs);
                    }
                    writer.println(row.toString());
                    written++;
                }
            }
            System.out.printf("[DATASET TOOL] Streamed %d downloaded raw samples from canonical artifact to %s%n",
                    written, jsonlFile.getAbsolutePath());
        } catch (Exception ex) {
            System.err.println("[DATASET TOOL] Failed to persist raw jsonl dataset to " + targetOutputDir + ": " + ex.getMessage());
        }
    }

    @Override
    public String execute(String command, File workingDir, TaskContext context) throws Exception {
        JSONObject params = new JSONObject();
        if (command != null && !command.trim().isEmpty() && command.trim().startsWith("{")) {
            try {
                params = new JSONObject(command);
            } catch (Exception ignored) {}
        }

        Map<String, Object> metadata = context != null ? context.getMetadata() : Map.of();

        String sourceType = params.optString("sourceType", null);
        if (sourceType == null || sourceType.trim().isEmpty()) {
            sourceType = (String) metadata.get("sourceType");
        }
        if (sourceType == null || sourceType.trim().isEmpty()) {
            sourceType = "HUGGING_FACE";
        }

        String repo = params.optString("repository", null);
        if (repo == null || repo.trim().isEmpty()) {
            repo = (String) metadata.get("repository");
        }

        // Only fall back to domain if repository is completely absent AND domain looks like an explicit repo ID (contains '/')
        if (repo == null || repo.trim().isEmpty()) {
            String domainParam = params.optString("domain", null);
            if (domainParam == null || domainParam.trim().isEmpty()) {
                domainParam = (String) metadata.get("domain");
            }
            if (domainParam != null && domainParam.contains("/")) {
                repo = domainParam.trim();
            }
        }

        if (repo != null && !repo.trim().isEmpty()) {
            repo = DatasetSourceConfig.sanitizeRepositoryName(repo);
        }

        if (repo == null || repo.trim().isEmpty()) {
            JSONObject errObj = new JSONObject();
            errObj.put("status", "FAILED");
            errObj.put("requestedMinimumUsableBytes", 0);
            errObj.put("usableContentBytes", 0);
            errObj.put("quantity", 0);
            errObj.put("sourceType", sourceType);
            errObj.put("repository", "");
            errObj.put("split", "");
            errObj.put("isSourceExhausted", true);
            errObj.put("failureType", CognitiveFailureType.INVALID_CONFIGURATION.name());
            errObj.put("failureReason", "INVALID_CONFIGURATION: Missing mandatory dataset repository or valid target ID.");
            errObj.put("recommendedNextActions", new JSONArray(List.of("PROVIDE_VALID_REPOSITORY")));

            if (context != null) {
                context.getMetadata().put("usableContentBytes", 0L);
                context.getMetadata().put("quantity", 0L);
                context.getMetadata().put("sourceType", sourceType);
                context.getMetadata().put("failureType", CognitiveFailureType.INVALID_CONFIGURATION.name());
                context.getMetadata().put("isSourceExhausted", true);
            }
            return errObj.toString();
        }

        String split = params.optString("split", null);
        if (split == null || split.trim().isEmpty()) {
            split = (String) metadata.get("split");
        }
        if (split == null || split.trim().isEmpty()) {
            split = "train";
        }

        long targetUsableBytes = 0;
        if (params.has("targetUsableBytes")) {
            targetUsableBytes = params.getLong("targetUsableBytes");
        } else if (params.has("targetMetric")) {
            targetUsableBytes = params.getLong("targetMetric");
        } else if (metadata.containsKey("targetUsableBytes")) {
            targetUsableBytes = ((Number) metadata.get("targetUsableBytes")).longValue();
        } else if (metadata.containsKey("targetMetric")) {
            targetUsableBytes = ((Number) metadata.get("targetMetric")).longValue();
        }

        long minUsableBytes = 0;
        if (params.has("minimumUsableBytes")) {
            minUsableBytes = params.getLong("minimumUsableBytes");
        } else if (metadata.containsKey("minimumUsableBytes")) {
            minUsableBytes = ((Number) metadata.get("minimumUsableBytes")).longValue();
        } else {
            minUsableBytes = targetUsableBytes;
        }

        String customOutputDir = params.optString("outputDir", null);
        if (customOutputDir == null || customOutputDir.trim().isEmpty()) {
            customOutputDir = (String) metadata.get("outputDir");
        }
        if (customOutputDir == null || customOutputDir.trim().isEmpty()) {
            customOutputDir = (String) metadata.get("customOutputDir");
        }

        File targetOutputDir = resolveDatasetOutputDir(customOutputDir, repo);

        double minQuality = 0.5;
        if (params.has("minQuality")) {
            minQuality = params.optDouble("minQuality", 0.5);
        } else if (metadata.containsKey("minQuality") && metadata.get("minQuality") instanceof Number) {
            minQuality = ((Number) metadata.get("minQuality")).doubleValue();
        }
        double validationSplit = 0.02;
        if (params.has("validationSplit")) {
            validationSplit = params.optDouble("validationSplit", 0.02);
        } else if (metadata.containsKey("validationSplit") && metadata.get("validationSplit") instanceof Number) {
            validationSplit = ((Number) metadata.get("validationSplit")).doubleValue();
        }
        validationSplit = Math.max(0.0, Math.min(0.5, validationSplit));
        minQuality = Math.max(0.0, Math.min(1.0, minQuality));
        String language = params.optString("language", null);
        if (language == null || language.trim().isEmpty()) {
            Object lm = metadata.get("language");
            if (lm instanceof String) language = (String) lm;
        }

        TrainingDataPreferences.Builder builder = TrainingDataPreferences.builder()
                .minimumUsableBytes(minUsableBytes)
                .targetUsableBytes(targetUsableBytes)
                .minQualityThreshold(minQuality)
                .validationSplitRatio(validationSplit);
        if (language != null && !language.trim().isEmpty()) {
            builder.requiredLanguage(language.trim());
        }

        if (sourceType != null && !sourceType.trim().isEmpty()) {
            builder.addProvider(sourceType.trim());
        }

        if (repo != null && !repo.trim().isEmpty()) {
            builder.addDomain(repo.trim());
        }

        if (split != null && !split.trim().isEmpty()) {
            builder.contentType(split.trim());
        }

        String artifactName = repo.replace('/', '_').replaceAll("[^a-zA-Z0-9_.-]", "_") + ".evodata";
        File canonicalArtifact = new File(targetOutputDir, artifactName);
        TrainingDataAcquisitionRequest request = new TrainingDataAcquisitionRequest()
                .setPreferences(builder.build())
                .setValidationSplitRatio(validationSplit)
                .setOutputDirectory(targetOutputDir)
                .setTargetArtifactFile(canonicalArtifact);

        if ("HUGGING_FACE".equalsIgnoreCase(sourceType)) {
            DatasetSourceConfig cfg = new DatasetSourceConfig("HUGGING_FACE", repo);
            cfg.setSplit(split);
            cfg.setMaxBytes(targetUsableBytes);
            cfg.setOutputDir(targetOutputDir.getAbsolutePath());
            request.addSource(new HuggingFaceDatasetSource(cfg));
        } else if ("LOCAL".equalsIgnoreCase(sourceType)) {
            DatasetSourceConfig cfg = new DatasetSourceConfig("LOCAL", repo);
            cfg.setMaxBytes(targetUsableBytes);
            cfg.setOutputDir(targetOutputDir.getAbsolutePath());
            request.addSource(new LocalDatasetSource(cfg));
        }

        TrainingDataAcquisitionResult result;
        try {
            result = acquisitionService.acquireDataset(request);
        } catch (Exception ex) {
            String exMsg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
            CognitiveFailureType failureType = (exMsg.contains("Connect") || exMsg.contains("Timeout") || exMsg.contains("Network"))
                    ? CognitiveFailureType.NETWORK_FAILURE
                    : CognitiveFailureType.CAPABILITY_FAILURE;

            JSONObject errObj = new JSONObject();
            errObj.put("status", "FAILED");
            errObj.put("requestedMinimumUsableBytes", targetUsableBytes);
            errObj.put("usableContentBytes", 0);
            errObj.put("quantity", 0);
            errObj.put("remainingBytes", targetUsableBytes);
            errObj.put("sourceType", sourceType);
            errObj.put("repository", repo);
            errObj.put("split", split);
            errObj.put("isSourceExhausted", true);
            errObj.put("failureType", failureType.name());
            errObj.put("failureReason", exMsg);
            errObj.put("recommendedNextActions", new JSONArray(List.of("TRY_OTHER_DATASET", "TRY_OTHER_SOURCE")));

            if (context != null) {
                context.getMetadata().put("usableContentBytes", 0L);
                context.getMetadata().put("quantity", 0L);
                context.getMetadata().put("remainingBytes", targetUsableBytes);
                context.getMetadata().put("sourceType", sourceType);
                context.getMetadata().put("repository", repo);
                context.getMetadata().put("split", split);
                context.getMetadata().put("failureType", failureType.name());
                context.getMetadata().put("isSourceExhausted", true);
            }
            return errObj.toString();
        }

        long usableBytes = result.getAcceptedContentBytes();
        long remaining = Math.max(0, targetUsableBytes - usableBytes);
        boolean targetReached = result.isTargetReached() || (targetUsableBytes > 0 && usableBytes >= targetUsableBytes);

        if (usableBytes > 0 && targetOutputDir != null) {
            targetOutputDir.mkdirs();
            try {
                String fallbackArtifactName = repo.replace('/', '_').replaceAll("[^a-zA-Z0-9_.-]", "_") + ".evodata";
                File producedArtifact = result.getArtifactFile();
                if (producedArtifact != null && producedArtifact.isFile()) {
                    // Canonical streaming preparation already wrote the .evodata artifact.
                } else {
                    File targetEvodataFile = new File(targetOutputDir, fallbackArtifactName);
                    DatasetSourceConfig srcCfg = new DatasetSourceConfig("HUGGING_FACE", repo);
                    srcCfg.setSplit(split);
                    eu.kalafatic.evolution.forge.data.impl.writer.EvoDataWriter writer = new eu.kalafatic.evolution.forge.data.impl.writer.EvoDataWriter();
                    writer.write(targetEvodataFile, result.getAcceptedSamples(), srcCfg, result.getGlobalStats(), validationSplit > 0 ? validationSplit : 0.02);
                }
            } catch (Exception ex) {
                System.err.println("[DATASET TOOL] Failed to write .evodata artifact to " + targetOutputDir + ": " + ex.getMessage());
            }
            if (result.getArtifactFile() != null && result.getArtifactFile().isFile()) {
                persistRawJsonlDatasetFromArtifact(targetOutputDir, split, result.getArtifactFile(),
                        verifyAcceptedCount(result));
            } else {
                persistRawJsonlDataset(targetOutputDir, split, result.getAcceptedSamples());
            }
        }

        CognitiveFailureType failureType;
        String reasonStr = result.getFailureReason() != null ? result.getFailureReason() : "";
        if (targetReached) {
            failureType = CognitiveFailureType.TARGET_REACHED;
        } else if (reasonStr.contains("HTTP 401") || reasonStr.contains("HTTP 403") || reasonStr.contains("Unauthorized") || reasonStr.contains("Forbidden")) {
            failureType = CognitiveFailureType.AUTHENTICATION_FAILURE;
        } else if (reasonStr.contains("HTTP 404") || reasonStr.contains("SOURCE_INACCESSIBLE") || reasonStr.contains("Not Found")) {
            failureType = CognitiveFailureType.SOURCE_INACCESSIBLE;
        } else if (reasonStr.contains("EmptyDatasetError") || (result.getDownloadedBytes() == 0 && result.getExtractedBytes() == 0 && usableBytes == 0)) {
            failureType = CognitiveFailureType.SOURCE_EMPTY;
        } else if (result.getExtractedBytes() > 0 && usableBytes == 0) {
            failureType = CognitiveFailureType.FILTER_REJECTED_ALL;
        } else if (result.isSourceExhausted() || usableBytes > 0) {
            failureType = CognitiveFailureType.SOURCE_EXHAUSTED;
        } else {
            failureType = CognitiveFailureType.CAPABILITY_FAILURE;
        }

        List<String> nextActions = targetReached ? List.of() : List.of("TRY_OTHER_SPLIT", "TRY_OTHER_DATASET", "TRY_OTHER_SOURCE");

        JSONObject resObj = new JSONObject();
        resObj.put("status", result.getStatus().name());
        resObj.put("requestedMinimumUsableBytes", result.getRequestedMinimumUsableBytes());
        resObj.put("downloadedBytes", result.getDownloadedBytes());
        resObj.put("extractedBytes", result.getExtractedBytes());
        resObj.put("usableContentBytes", usableBytes);
        resObj.put("quantity", usableBytes);
        resObj.put("remainingBytes", remaining);
        resObj.put("rejectedBytes", result.getRejectedBytes());
        resObj.put("duplicateBytes", result.getDuplicateBytes());
        resObj.put("trainingBytes", result.getTrainingBytes());
        resObj.put("validationBytes", result.getValidationBytes());
        resObj.put("sourcesUsed", result.getSourcesUsed());
        resObj.put("sourceType", sourceType);
        resObj.put("repository", repo);
        resObj.put("split", split);
        resObj.put("isSourceExhausted", result.isSourceExhausted());
        resObj.put("failureType", failureType.name());
        resObj.put("failureReason", result.getFailureReason() != null ? result.getFailureReason() : "");
        resObj.put("recommendedNextActions", new JSONArray(nextActions));
        resObj.put("warnings", new JSONArray(result.getWarnings() != null ? result.getWarnings() : List.of()));
        File artifactOut = result.getArtifactFile();
        if (artifactOut == null) artifactOut = canonicalArtifact;
        if (artifactOut != null && artifactOut.isFile()) {
            try {
                eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact meta =
                        eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact.loadMetadataOnly(artifactOut);
                resObj.put("artifactPath", artifactOut.getAbsolutePath());
                resObj.put("datasetFingerprint", meta.getDatasetFingerprint());
                resObj.put("qualificationVerdict", meta.getQualificationVerdict().name());
                org.json.JSONObject qual = meta.getQualificationReport();
                if (qual != null) {
                    resObj.put("qualification", qual);
                    org.json.JSONObject sem = qual.optJSONObject("semanticSimilarity");
                    if (sem != null) resObj.put("semanticStatus", sem.optString("status", "UNKNOWN"));
                }
                if (context != null) {
                    context.getMetadata().put("artifactPath", artifactOut.getAbsolutePath());
                    context.getMetadata().put("datasetFingerprint", meta.getDatasetFingerprint());
                    context.getMetadata().put("qualificationVerdict", meta.getQualificationVerdict().name());
                }
            } catch (Exception metaEx) {
                resObj.put("qualificationError", metaEx.getMessage());
            }
        }

        if (context != null) {
            context.getMetadata().put("usableContentBytes", usableBytes);
            context.getMetadata().put("quantity", usableBytes);
            context.getMetadata().put("remainingBytes", remaining);
            context.getMetadata().put("sourceType", sourceType);
            context.getMetadata().put("repository", repo);
            context.getMetadata().put("split", split);
            context.getMetadata().put("acquisitionStatus", result.getStatus().name());
            context.getMetadata().put("isSourceExhausted", result.isSourceExhausted());
            context.getMetadata().put("failureType", failureType.name());
            context.getMetadata().put("recommendedNextActions", nextActions);
            context.getMetadata().put("acquisitionResult", result);
        }

        return resObj.toString();
    }
}
