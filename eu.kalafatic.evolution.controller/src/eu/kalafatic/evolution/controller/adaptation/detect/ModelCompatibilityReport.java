package eu.kalafatic.evolution.controller.adaptation.detect;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Structured, evidence-based compatibility report for a pretrained model.
 * Facts (FACT) are separated from estimates (ESTIMATE) by the note/confidence fields.
 */
public final class ModelCompatibilityReport {
    public String modelPath = "";
    public String modelId = "";
    public String modelFamily = "";
    public String architecture = "";
    public ArchitectureType architectureType = ArchitectureType.UNKNOWN;
    public ModelFormat modelFormat = ModelFormat.UNKNOWN;
    public long parameterCount;
    public int hiddenSize;
    public int numLayers;
    public int numHeads;
    public int vocabSize;
    public String precision = "";
    public String quantization = "";
    public int shardCount;
    public String configHash = "";
    public String weightsChecksumNote = "";
    public TokenizerIdentity tokenizer = new TokenizerIdentity();
    public boolean remoteCodeRequired;
    public String remoteCodeHash = "";
    public String license = "";
    public final Map<String, CapabilityStatus> objectives = new LinkedHashMap<>();
    public final List<String> securityWarnings = new ArrayList<>();
    public final List<String> limitations = new ArrayList<>();
    public HardwareEstimate hardware = new HardwareEstimate();
    public Compatibility overallCompatibility = Compatibility.INCOMPATIBLE;
    public String summary = "";
    public long inspectedAt = System.currentTimeMillis();

    public ModelCompatibilityReport() {
        objectives.put("CPT", CapabilityStatus.NOT_VERIFIED);
        objectives.put("SFT", CapabilityStatus.NOT_VERIFIED);
        objectives.put("LoRA", CapabilityStatus.NOT_VERIFIED);
        objectives.put("QLoRA", CapabilityStatus.NOT_VERIFIED);
        objectives.put("FULL_FINE_TUNE", CapabilityStatus.NOT_VERIFIED);
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("modelPath", modelPath);
        o.put("modelId", modelId);
        o.put("modelFamily", modelFamily);
        o.put("architecture", architecture);
        o.put("architectureType", architectureType.name());
        o.put("modelFormat", modelFormat.name());
        o.put("parameterCount", parameterCount);
        o.put("hiddenSize", hiddenSize);
        o.put("numLayers", numLayers);
        o.put("numHeads", numHeads);
        o.put("vocabSize", vocabSize);
        o.put("precision", precision);
        o.put("quantization", quantization);
        o.put("shardCount", shardCount);
        o.put("configHash", configHash);
        o.put("weightsChecksumNote", weightsChecksumNote);
        o.put("tokenizer", tokenizer.toJson());
        o.put("remoteCodeRequired", remoteCodeRequired);
        o.put("remoteCodeHash", remoteCodeHash);
        o.put("license", license);
        JSONObject obj = new JSONObject();
        for (Map.Entry<String, CapabilityStatus> e : objectives.entrySet()) obj.put(e.getKey(), e.getValue().name());
        o.put("objectives", obj);
        o.put("securityWarnings", new JSONArray(securityWarnings));
        o.put("limitations", new JSONArray(limitations));
        o.put("hardware", hardware.toJson());
        o.put("overallCompatibility", overallCompatibility.name());
        o.put("summary", summary);
        o.put("inspectedAt", inspectedAt);
        return o;
    }

    public static ModelCompatibilityReport fromJson(JSONObject o) {
        ModelCompatibilityReport r = new ModelCompatibilityReport();
        if (o == null) return r;
        r.modelPath = o.optString("modelPath", "");
        r.modelId = o.optString("modelId", "");
        r.modelFamily = o.optString("modelFamily", "");
        r.architecture = o.optString("architecture", "");
        try { r.architectureType = ArchitectureType.valueOf(o.optString("architectureType", "UNKNOWN")); } catch (Exception ignored) {}
        try { r.modelFormat = ModelFormat.valueOf(o.optString("modelFormat", "UNKNOWN")); } catch (Exception ignored) {}
        r.parameterCount = o.optLong("parameterCount", 0);
        r.hiddenSize = o.optInt("hiddenSize", 0);
        r.numLayers = o.optInt("numLayers", 0);
        r.numHeads = o.optInt("numHeads", 0);
        r.vocabSize = o.optInt("vocabSize", 0);
        r.precision = o.optString("precision", "");
        r.quantization = o.optString("quantization", "");
        r.shardCount = o.optInt("shardCount", 0);
        r.configHash = o.optString("configHash", "");
        r.weightsChecksumNote = o.optString("weightsChecksumNote", "");
        r.tokenizer = TokenizerIdentity.fromJson(o.optJSONObject("tokenizer"));
        r.remoteCodeRequired = o.optBoolean("remoteCodeRequired", false);
        r.remoteCodeHash = o.optString("remoteCodeHash", "");
        r.license = o.optString("license", "");
        JSONObject obj = o.optJSONObject("objectives");
        if (obj != null) {
            for (Object k : obj.keySet()) {
                try { r.objectives.put(String.valueOf(k), CapabilityStatus.valueOf(obj.optString(String.valueOf(k)))); } catch (Exception ignored) {}
            }
        }
        JSONArray sw = o.optJSONArray("securityWarnings");
        if (sw != null) for (int i = 0; i < sw.length(); i++) r.securityWarnings.add(sw.optString(i));
        JSONArray lim = o.optJSONArray("limitations");
        if (lim != null) for (int i = 0; i < lim.length(); i++) r.limitations.add(lim.optString(i));
        r.hardware = HardwareEstimate.fromJson(o.optJSONObject("hardware"));
        try { r.overallCompatibility = Compatibility.valueOf(o.optString("overallCompatibility", "INCOMPATIBLE")); } catch (Exception ignored) {}
        r.summary = o.optString("summary", "");
        r.inspectedAt = o.optLong("inspectedAt", System.currentTimeMillis());
        return r;
    }
}
