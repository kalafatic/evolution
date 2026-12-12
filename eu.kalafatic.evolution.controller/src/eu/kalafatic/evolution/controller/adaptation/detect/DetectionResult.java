package eu.kalafatic.evolution.controller.adaptation.detect;

/** Result of input-mode detection. */
public final class DetectionResult {
    public TrainingMode requested = TrainingMode.AUTO;
    public TrainingMode resolved = TrainingMode.TRAIN_FROM_SCRATCH;
    public boolean confirmationRequired;
    public String reason = "";
    public String modelPath = "";
    public ModelCompatibilityReport report;

    public org.json.JSONObject toJson() {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("requested", requested.name());
        o.put("resolved", resolved.name());
        o.put("confirmationRequired", confirmationRequired);
        o.put("reason", reason);
        o.put("modelPath", modelPath);
        if (report != null) o.put("report", report.toJson());
        return o;
    }
}
