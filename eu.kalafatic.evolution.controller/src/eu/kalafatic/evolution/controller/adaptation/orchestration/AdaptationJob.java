package eu.kalafatic.evolution.controller.adaptation.orchestration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Durable adaptation job record. It is the single source of truth for the Java side. */
public final class AdaptationJob {
    public String jobId = "";
    public String sessionId = "";
    public String name = "";
    public long createdAt;
    public long updatedAt;
    public AdaptationState state = AdaptationState.CREATED;
    public String phase = "";
    public int progressPercent;
    public String message = "";

    public String modelPath = "";
    public String modelId = "";
    public String modelConfigHash = "";
    public String tokenizerHash = "";
    public String modelFamily = "";
    public String architecture = "";
    public long parameterCount;
    public String precision = "";
    public boolean remoteCodeApproved;

    public String datasetPath = "";
    public String datasetFingerprint = "";
    public String datasetType = "";
    public String objective = "CPT";
    public String method = "LORA";

    public int maxSeqLen = 512;
    public int batchSize = 1;
    public int gradientAccumulation = 8;
    public int epochs = 1;
    public int maxSteps = 20;
    public double learningRate = 0.0002;
    public int loraRank = 16;
    public int loraAlpha = 32;
    public double loraDropout = 0.05;
    public String targetModules = "";
    public String trainingFormat = "";
    public String precisionMode = "bf16";
    public int checkpointInterval = 10;

    public String jobDir = "";
    public long workerPid = -1;
    public long workerStartedAt;
    public String backendVersion = "";
    public String torchVersion = "";
    public String cudaVersion = "";
    public String gpuName = "";
    public String backendState = "";

    public int step;
    public int totalSteps;
    public double epoch;
    public double loss = -1;
    public double valLoss = -1;
    public double learningRateCurrent = -1;
    public double gradNorm = -1;
    public double tokensPerSec = -1;
    public long vramUsedBytes = -1;
    public long ramUsedBytes = -1;
    public long elapsedMs;
    public double etaSeconds = -1;

    public String latestCheckpoint = "";
    public String adapterPath = "";
    public String mergedPath = "";
    public String exportPath = "";
    public String evaluationBaselinePath = "";
    public String evaluationAdaptedPath = "";
    public String comparisonPath = "";
    public String promotionDecision = "";
    public String deploymentStatus = "";

    public final List<String> checkpoints = new ArrayList<>();
    public final List<String> warnings = new ArrayList<>();
    public final List<String> errors = new ArrayList<>();
    public final List<String> securityWarnings = new ArrayList<>();
    public final Map<String, String> backendCapabilities = new LinkedHashMap<>();

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("jobId", jobId);
        o.put("sessionId", sessionId);
        o.put("name", name);
        o.put("createdAt", createdAt);
        o.put("updatedAt", updatedAt);
        o.put("state", state.name());
        o.put("phase", phase);
        o.put("progressPercent", progressPercent);
        o.put("message", message);

        o.put("modelPath", modelPath);
        o.put("modelId", modelId);
        o.put("modelConfigHash", modelConfigHash);
        o.put("tokenizerHash", tokenizerHash);
        o.put("modelFamily", modelFamily);
        o.put("architecture", architecture);
        o.put("parameterCount", parameterCount);
        o.put("precision", precision);
        o.put("remoteCodeApproved", remoteCodeApproved);

        o.put("datasetPath", datasetPath);
        o.put("datasetFingerprint", datasetFingerprint);
        o.put("datasetType", datasetType);
        o.put("objective", objective);
        o.put("method", method);

        o.put("maxSeqLen", maxSeqLen);
        o.put("batchSize", batchSize);
        o.put("gradientAccumulation", gradientAccumulation);
        o.put("epochs", epochs);
        o.put("maxSteps", maxSteps);
        o.put("learningRate", learningRate);
        o.put("loraRank", loraRank);
        o.put("loraAlpha", loraAlpha);
        o.put("loraDropout", loraDropout);
        o.put("targetModules", targetModules);
        o.put("trainingFormat", trainingFormat);
        o.put("precisionMode", precisionMode);
        o.put("checkpointInterval", checkpointInterval);

        o.put("jobDir", jobDir);
        o.put("workerPid", workerPid);
        o.put("workerStartedAt", workerStartedAt);
        o.put("backendVersion", backendVersion);
        o.put("torchVersion", torchVersion);
        o.put("cudaVersion", cudaVersion);
        o.put("gpuName", gpuName);
        o.put("backendState", backendState);

        o.put("step", step);
        o.put("totalSteps", totalSteps);
        o.put("epoch", epoch);
        o.put("loss", loss);
        o.put("valLoss", valLoss);
        o.put("learningRateCurrent", learningRateCurrent);
        o.put("gradNorm", gradNorm);
        o.put("tokensPerSec", tokensPerSec);
        o.put("vramUsedBytes", vramUsedBytes);
        o.put("ramUsedBytes", ramUsedBytes);
        o.put("elapsedMs", elapsedMs);
        o.put("etaSeconds", etaSeconds);

        o.put("latestCheckpoint", latestCheckpoint);
        o.put("adapterPath", adapterPath);
        o.put("mergedPath", mergedPath);
        o.put("exportPath", exportPath);
        o.put("evaluationBaselinePath", evaluationBaselinePath);
        o.put("evaluationAdaptedPath", evaluationAdaptedPath);
        o.put("comparisonPath", comparisonPath);
        o.put("promotionDecision", promotionDecision);
        o.put("deploymentStatus", deploymentStatus);

        o.put("checkpoints", new JSONArray(checkpoints));
        o.put("warnings", new JSONArray(warnings));
        o.put("errors", new JSONArray(errors));
        o.put("securityWarnings", new JSONArray(securityWarnings));
        o.put("backendCapabilities", new JSONObject(backendCapabilities));
        return o;
    }

    public static AdaptationJob fromJson(JSONObject o) {
        AdaptationJob j = new AdaptationJob();
        if (o == null) return j;
        j.jobId = o.optString("jobId", "");
        j.sessionId = o.optString("sessionId", "");
        j.name = o.optString("name", "");
        j.createdAt = o.optLong("createdAt", 0);
        j.updatedAt = o.optLong("updatedAt", 0);
        try { j.state = AdaptationState.valueOf(o.optString("state", "CREATED")); } catch (Exception ignored) {}
        j.phase = o.optString("phase", "");
        j.progressPercent = o.optInt("progressPercent", 0);
        j.message = o.optString("message", "");
        j.modelPath = o.optString("modelPath", "");
        j.modelId = o.optString("modelId", "");
        j.modelConfigHash = o.optString("modelConfigHash", "");
        j.tokenizerHash = o.optString("tokenizerHash", "");
        j.modelFamily = o.optString("modelFamily", "");
        j.architecture = o.optString("architecture", "");
        j.parameterCount = o.optLong("parameterCount", 0);
        j.precision = o.optString("precision", "");
        j.remoteCodeApproved = o.optBoolean("remoteCodeApproved", false);
        j.datasetPath = o.optString("datasetPath", "");
        j.datasetFingerprint = o.optString("datasetFingerprint", "");
        j.datasetType = o.optString("datasetType", "");
        j.objective = o.optString("objective", "CPT");
        j.method = o.optString("method", "LORA");
        j.maxSeqLen = o.optInt("maxSeqLen", 512);
        j.batchSize = o.optInt("batchSize", 1);
        j.gradientAccumulation = o.optInt("gradientAccumulation", 8);
        j.epochs = o.optInt("epochs", 1);
        j.maxSteps = o.optInt("maxSteps", 20);
        j.learningRate = o.optDouble("learningRate", 0.0002);
        j.loraRank = o.optInt("loraRank", 16);
        j.loraAlpha = o.optInt("loraAlpha", 32);
        j.loraDropout = o.optDouble("loraDropout", 0.05);
        j.targetModules = o.optString("targetModules", "");
        j.trainingFormat = o.optString("trainingFormat", "");
        j.precisionMode = o.optString("precisionMode", "bf16");
        j.checkpointInterval = o.optInt("checkpointInterval", 10);
        j.jobDir = o.optString("jobDir", "");
        j.workerPid = o.optLong("workerPid", -1);
        j.workerStartedAt = o.optLong("workerStartedAt", 0);
        j.backendVersion = o.optString("backendVersion", "");
        j.torchVersion = o.optString("torchVersion", "");
        j.cudaVersion = o.optString("cudaVersion", "");
        j.gpuName = o.optString("gpuName", "");
        j.backendState = o.optString("backendState", "");
        j.step = o.optInt("step", 0);
        j.totalSteps = o.optInt("totalSteps", 0);
        j.epoch = o.optDouble("epoch", 0);
        j.loss = o.optDouble("loss", -1);
        j.valLoss = o.optDouble("valLoss", -1);
        j.learningRateCurrent = o.optDouble("learningRateCurrent", -1);
        j.gradNorm = o.optDouble("gradNorm", -1);
        j.tokensPerSec = o.optDouble("tokensPerSec", -1);
        j.vramUsedBytes = o.optLong("vramUsedBytes", -1);
        j.ramUsedBytes = o.optLong("ramUsedBytes", -1);
        j.elapsedMs = o.optLong("elapsedMs", 0);
        j.etaSeconds = o.optDouble("etaSeconds", -1);
        j.latestCheckpoint = o.optString("latestCheckpoint", "");
        j.adapterPath = o.optString("adapterPath", "");
        j.mergedPath = o.optString("mergedPath", "");
        j.exportPath = o.optString("exportPath", "");
        j.evaluationBaselinePath = o.optString("evaluationBaselinePath", "");
        j.evaluationAdaptedPath = o.optString("evaluationAdaptedPath", "");
        j.comparisonPath = o.optString("comparisonPath", "");
        j.promotionDecision = o.optString("promotionDecision", "");
        j.deploymentStatus = o.optString("deploymentStatus", "");
        JSONArray cp = o.optJSONArray("checkpoints");
        if (cp != null) for (int i = 0; i < cp.length(); i++) j.checkpoints.add(cp.optString(i));
        JSONArray w = o.optJSONArray("warnings");
        if (w != null) for (int i = 0; i < w.length(); i++) j.warnings.add(w.optString(i));
        JSONArray e = o.optJSONArray("errors");
        if (e != null) for (int i = 0; i < e.length(); i++) j.errors.add(e.optString(i));
        JSONArray s = o.optJSONArray("securityWarnings");
        if (s != null) for (int i = 0; i < s.length(); i++) j.securityWarnings.add(s.optString(i));
        JSONObject bc = o.optJSONObject("backendCapabilities");
        if (bc != null) for (Object k : bc.keySet()) j.backendCapabilities.put(String.valueOf(k), bc.optString(String.valueOf(k)));
        return j;
    }
}
