package eu.kalafatic.evolution.forge.data.api.artifact;

import org.json.JSONObject;

/**
 * Canonical dataset qualification verdict contract persisted inside {@code .evodata}.
 *
 * <p>Preparation success is not training suitability. A missing, malformed or
 * {@code NOT_EVALUATED} qualification report must never be interpreted as qualified.</p>
 */
public final class DatasetQualification {

    private DatasetQualification() {}

    public static final String SCHEMA_VERSION = "evodata-qualification-1";
    public static final String QUALITY_POLICY_VERSION = "evodata-quality-policy-1";
    public static final String PREPARATION_VERSION = "phase-4";

    public enum Verdict {
        QUALIFIED,
        QUALIFIED_WITH_WARNINGS,
        REQUIRES_REVIEW,
        REJECTED,
        NOT_EVALUATED
    }

    public static Verdict verdictOf(JSONObject report) {
        if (report == null || report.length() == 0) return Verdict.NOT_EVALUATED;
        if (!SCHEMA_VERSION.equals(report.optString("schemaVersion", ""))) return Verdict.NOT_EVALUATED;
        String v = report.optString("verdict", "");
        try {
            Verdict parsed = Verdict.valueOf(v);
            return parsed == null ? Verdict.NOT_EVALUATED : parsed;
        } catch (Exception e) {
            return Verdict.NOT_EVALUATED;
        }
    }

    public static boolean isStructurallyValid(JSONObject report) {
        if (report == null) return false;
        if (!SCHEMA_VERSION.equals(report.optString("schemaVersion", ""))) return false;
        if (report.optString("datasetFingerprint", "").isEmpty()) return false;
        if (verdictOf(report) == Verdict.NOT_EVALUATED) {
            return false;
        }
        return report.has("contentQuality") && report.has("leakage") && report.has("trainValidation");
    }
}
