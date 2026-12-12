package eu.kalafatic.evolution.controller.adaptation.detect;

import org.json.JSONObject;

/** Model/hardware size estimate. Values are estimates unless explicitly measured. */
public final class HardwareEstimate {
    public long modelBytes;
    public long estimatedWeightsBytes;
    public long estimatedVramBytes;
    public long estimatedRamBytes;
    public long availableVramBytes = -1;
    public long availableRamBytes = -1;
    public String recommendedStrategy = "";
    public String confidence = "LOW";
    public String note = "";

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("modelBytes", modelBytes);
        o.put("estimatedWeightsBytes", estimatedWeightsBytes);
        o.put("estimatedVramBytes", estimatedVramBytes);
        o.put("estimatedRamBytes", estimatedRamBytes);
        o.put("availableVramBytes", availableVramBytes);
        o.put("availableRamBytes", availableRamBytes);
        o.put("recommendedStrategy", recommendedStrategy);
        o.put("confidence", confidence);
        o.put("note", note);
        return o;
    }

    public static HardwareEstimate fromJson(JSONObject o) {
        HardwareEstimate h = new HardwareEstimate();
        if (o == null) return h;
        h.modelBytes = o.optLong("modelBytes", 0);
        h.estimatedWeightsBytes = o.optLong("estimatedWeightsBytes", 0);
        h.estimatedVramBytes = o.optLong("estimatedVramBytes", 0);
        h.estimatedRamBytes = o.optLong("estimatedRamBytes", 0);
        h.availableVramBytes = o.optLong("availableVramBytes", -1);
        h.availableRamBytes = o.optLong("availableRamBytes", -1);
        h.recommendedStrategy = o.optString("recommendedStrategy", "");
        h.confidence = o.optString("confidence", "LOW");
        h.note = o.optString("note", "");
        return h;
    }
}
