package eu.kalafatic.evolution.controller.adaptation.backend;

import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;

/** Capabilities reported by the isolated worker. */
public final class BackendCapabilities {
    public boolean available;
    public String python = "";
    public String torch = "";
    public String cuda = "";
    public String transformers = "";
    public String peft = "";
    public String trl = "";
    public String bitsandbytes = "";
    public String gpuName = "";
    public int computeCapabilityMajor = -1;
    public int computeCapabilityMinor = -1;
    public boolean cudaAvailable;
    public boolean bf16;
    public boolean qlora;
    public String diagnostic = "";
    public final Map<String, String> raw = new LinkedHashMap<>();

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("available", available);
        o.put("python", python);
        o.put("torch", torch);
        o.put("cuda", cuda);
        o.put("transformers", transformers);
        o.put("peft", peft);
        o.put("trl", trl);
        o.put("bitsandbytes", bitsandbytes);
        o.put("gpuName", gpuName);
        o.put("computeCapabilityMajor", computeCapabilityMajor);
        o.put("computeCapabilityMinor", computeCapabilityMinor);
        o.put("cudaAvailable", cudaAvailable);
        o.put("bf16", bf16);
        o.put("qlora", qlora);
        o.put("diagnostic", diagnostic);
        o.put("raw", new JSONObject(raw));
        return o;
    }

    public static BackendCapabilities fromJson(JSONObject o) {
        BackendCapabilities b = new BackendCapabilities();
        if (o == null) return b;
        b.available = o.optBoolean("available", false);
        b.python = o.optString("python", "");
        b.torch = o.optString("torch", "");
        b.cuda = o.optString("cuda", "");
        b.transformers = o.optString("transformers", "");
        b.peft = o.optString("peft", "");
        b.trl = o.optString("trl", "");
        b.bitsandbytes = o.optString("bitsandbytes", "");
        b.gpuName = o.optString("gpuName", "");
        b.computeCapabilityMajor = o.optInt("computeCapabilityMajor", -1);
        b.computeCapabilityMinor = o.optInt("computeCapabilityMinor", -1);
        b.cudaAvailable = o.optBoolean("cudaAvailable", false);
        b.bf16 = o.optBoolean("bf16", false);
        b.qlora = o.optBoolean("qlora", false);
        b.diagnostic = o.optString("diagnostic", "");
        JSONObject raw = o.optJSONObject("raw");
        if (raw != null) for (Object k : raw.keySet()) b.raw.put(String.valueOf(k), raw.optString(String.valueOf(k)));
        return b;
    }
}
