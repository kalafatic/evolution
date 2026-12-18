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
    public static final String QUALITY_POLICY_VERSION = "evodata-quality-policy-8";
    public static final String PREPARATION_VERSION = "phase-4.7";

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

    /** Extracts the stable warning code from a persisted warning string. */
    public static String warningCode(String warning) {
        if (warning == null) return "UNKNOWN";
        String s = warning.trim();
        if (s.isEmpty()) return "UNKNOWN";
        int colon = s.indexOf(':');
        if (colon > 0) return s.substring(0, colon).trim();
        int space = s.indexOf(' ');
        return space > 0 ? s.substring(0, space) : s;
    }

    /** Category used for explicit, category-limited warning admission policies. */
    public static String warningCategory(String codeOrWarning) {
        String code = warningCode(codeOrWarning);
        switch (code) {
            case "PREPARATION":
            case "EXTRACTION_WARNINGS":
                return "PREPARATION";
            case "SEMANTIC_SIMILARITY_UNAVAILABLE":
                return "SEMANTIC";
            case "LEAKAGE_UNVERIFIED":
                return "INTEGRITY";
            case "VALIDATION_EMPTY":
            case "VALIDATION_SMALL":
            case "TRAIN_VALIDATION_DISTRIBUTION_DIVERGENCE":
                return "PARTITION";
            case "FAILED_SOURCES":
                return "SOURCE";
            case "LANGUAGE_MISMATCH":
            case "LANGUAGE_DECLARATION_MISMATCH":
                return "LANGUAGE";
            case "QUALITY_WARNING_RECORDS":
                return "CONTENT_QUALITY";
            case "REVIEW_RECORDS":
                return "CONTENT_REVIEW";
            case "REJECT_RECORDS":
                return "CONTENT_REJECTION";
            case "METADATA_OVERHEAD":
            case "METADATA_ONLY":
                return "METADATA";
            case "TOKENIZER_NOT_EVALUATED":
            case "TOKENIZER_SUITABILITY":
                return "TOKENIZER";
            default:
                return "GENERAL";
        }
    }

    /** Severity of a warning code: INFO, WARNING, REVIEW or ERROR. */
    public static String warningSeverity(String codeOrWarning) {
        String code = warningCode(codeOrWarning);
        switch (code) {
            case "REVIEW_RECORDS":
                return "REVIEW";
            case "REJECT_RECORDS":
            case "LEAKAGE_UNVERIFIED":
            case "TOKENIZER_NOT_EVALUATED":
            case "TOKENIZER_SUITABILITY":
                return "ERROR";
            default:
                return "WARNING";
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
