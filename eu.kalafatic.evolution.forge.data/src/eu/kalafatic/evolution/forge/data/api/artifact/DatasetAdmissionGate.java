package eu.kalafatic.evolution.forge.data.api.artifact;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Forge dataset admission gate.
 *
 * <p>Training admission is a separate decision from preparation success. A structurally
 * valid qualification report is admitted when the dataset is technically usable:
 * <ul>
 *   <li>{@code QUALIFIED} and {@code QUALIFIED_WITH_WARNINGS} are admitted when the dataset
 *       passes fundamental integrity checks (leakage verified, no severe content rejection,
 *       tokenizer compatibility evaluated and suitable).</li>
 *   <li>Advisory warnings (language declaration mismatches, isolated record-level quality
 *       warnings/review, metadata limitations, extraction limitations, partition sizing)
 *       are recorded but do not block admission.</li>
 *   <li>{@code REQUIRES_REVIEW}, {@code REJECTED}, {@code NOT_EVALUATED}, missing or malformed
 *       reports, stale/fingerprint mismatches and tokenizer incompatibility are always
 *       blocked with a specific technical reason.</li>
 * </ul>
 * The overall warning verdict is never used as a substitute for checking actual technical
 * usability: isolated record defects are repaired or excluded during preparation, and only
 * genuine integrity failures block admission.</p>
 */
public final class DatasetAdmissionGate {

    private DatasetAdmissionGate() {}

    /**
     * Legacy opt-in policy property. Retained for configuration compatibility: advisory
     * warnings no longer block admission, so this property has no effect on the admission
     * decision for technically usable datasets. Only fundamental integrity failures block.
     */
    public static final String ALLOW_WARNINGS_PROPERTY = "evolution.forge.dataset.allowQualifiedWithWarnings";
    public static final String ALLOWED_WARNING_CATEGORIES_PROPERTY = "evolution.forge.dataset.allowedWarningCategories";

    /** Retained warning-policy abstraction. Advisory warning categories no longer block
     * admission (see {@link #blockingWarningCategories(List)}); the policy is preserved for
     * API compatibility and provenance reporting only. */
    public static final class WarningPolicy {
        private final boolean allowWarnings;
        private final Set<String> allowedCategories;
        private final String provenance;

        public WarningPolicy(boolean allowWarnings, Collection<String> allowedCategories, String provenance) {
            this.allowWarnings = allowWarnings;
            Set<String> cats = new LinkedHashSet<>();
            if (allowedCategories != null) {
                for (String c : allowedCategories) {
                    if (c != null && !c.isBlank()) cats.add(c.trim().toUpperCase(Locale.ROOT));
                }
            }
            this.allowedCategories = Collections.unmodifiableSet(cats);
            this.provenance = provenance == null || provenance.isBlank() ? "unspecified" : provenance;
        }

        public static WarningPolicy strict(String provenance) {
            return new WarningPolicy(false, null, provenance);
        }

        public static WarningPolicy explicitAll(String provenance) {
            return new WarningPolicy(true, null, provenance);
        }

        public static WarningPolicy explicit(String provenance, Collection<String> categories) {
            return new WarningPolicy(true, categories, provenance);
        }

        public static WarningPolicy fromForge(boolean allowQualifiedWithWarnings, String allowedCategoriesCsv,
                                              String provenance) {
            boolean allow = allowQualifiedWithWarnings || allowWarningsFromSystemPolicy();
            String csv = allowedCategoriesCsv;
            String source = provenance == null ? "Forge" : provenance;
            if ((csv == null || csv.isBlank())) {
                csv = System.getProperty(ALLOWED_WARNING_CATEGORIES_PROPERTY, "");
                if (!csv.isBlank()) source += "+system";
            }
            if (allowWarningsFromSystemPolicy()) source += "+system";
            Set<String> categories = parseCategories(csv);
            return new WarningPolicy(allow, categories, source);
        }

        public boolean isAllowWarnings() { return allowWarnings; }
        public Set<String> getAllowedCategories() { return allowedCategories; }
        public String getProvenance() { return provenance; }

        public boolean allowsCategory(String category) {
            if (!allowWarnings) return false;
            if (allowedCategories.isEmpty()) return true;
            if (category == null) return false;
            return allowedCategories.contains(category.trim().toUpperCase(Locale.ROOT));
        }
    }

    public static final class Result {
        private final boolean admitted;
        private final DatasetQualification.Verdict verdict;
        private final List<String> reasons;
        private final List<String> warnings;
        private final String artifactFingerprint;
        private final List<String> warningCategories;
        private final List<String> blockedWarningCategories;
        private final String policyProvenance;

        Result(boolean admitted, DatasetQualification.Verdict verdict, List<String> reasons, List<String> warnings) {
            this(admitted, verdict, reasons, warnings, null);
        }

        Result(boolean admitted, DatasetQualification.Verdict verdict, List<String> reasons,
               List<String> warnings, String artifactFingerprint) {
            this(admitted, verdict, reasons, warnings, artifactFingerprint,
                    List.of(), List.of(), "legacy");
        }

        Result(boolean admitted, DatasetQualification.Verdict verdict, List<String> reasons,
               List<String> warnings, String artifactFingerprint,
               List<String> warningCategories, List<String> blockedWarningCategories,
               String policyProvenance) {
            this.admitted = admitted;
            this.verdict = verdict;
            this.reasons = Collections.unmodifiableList(reasons);
            this.warnings = Collections.unmodifiableList(warnings);
            this.artifactFingerprint = artifactFingerprint;
            this.warningCategories = Collections.unmodifiableList(warningCategories);
            this.blockedWarningCategories = Collections.unmodifiableList(blockedWarningCategories);
            this.policyProvenance = policyProvenance == null ? "unspecified" : policyProvenance;
        }

        public boolean isAdmitted() { return admitted; }
        public DatasetQualification.Verdict getVerdict() { return verdict; }
        public List<String> getReasons() { return reasons; }
        public List<String> getWarnings() { return warnings; }
        public String getArtifactFingerprint() { return artifactFingerprint; }
        public List<String> getWarningCategories() { return warningCategories; }
        public List<String> getBlockedWarningCategories() { return blockedWarningCategories; }
        public String getPolicyProvenance() { return policyProvenance; }

        public String summary() {
            return "admitted=" + admitted + ", verdict=" + verdict
                    + (warningCategories.isEmpty() ? "" : ", warningCategories=" + warningCategories)
                    + (blockedWarningCategories.isEmpty() ? "" : ", blockedWarningCategories=" + blockedWarningCategories)
                    + (reasons.isEmpty() ? "" : ", reasons=" + reasons);
        }
    }

    public static boolean allowWarningsFromSystemPolicy() {
        return Boolean.parseBoolean(System.getProperty(ALLOW_WARNINGS_PROPERTY, "false"));
    }

    public static Result evaluate(File artifactFile, boolean allowQualifiedWithWarnings) {
        return evaluate(artifactFile, allowQualifiedWithWarnings
                ? WarningPolicy.explicitAll("legacy-boolean-opt-in")
                : WarningPolicy.strict("strict-default"));
    }

    public static Result evaluate(File artifactFile, WarningPolicy policy) {
        WarningPolicy effective = policy != null ? policy : WarningPolicy.strict("strict-default");
        if (artifactFile == null || !artifactFile.isFile()) {
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED,
                    List.of("canonical .evodata artifact file is missing"), List.of(), null,
                    List.of(), List.of(), effective.getProvenance());
        }
        try {
            EvoDatasetArtifact artifact = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
            return evaluate(artifact, effective);
        } catch (Exception ex) {
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED,
                    List.of("canonical .evodata artifact could not be loaded/validated: " + ex.getMessage()),
                    List.of(), null, List.of(), List.of(), effective.getProvenance());
        }
    }

    public static Result evaluate(EvoDatasetArtifact artifact, boolean allowQualifiedWithWarnings) {
        return evaluate(artifact, allowQualifiedWithWarnings
                ? WarningPolicy.explicitAll("legacy-boolean-opt-in")
                : WarningPolicy.strict("strict-default"));
    }

    /**
     * Basic dataset integrity/qualification admission check executed before expensive
     * tokenizer construction or model work. It validates artifact integrity, qualification
     * structural validity, stale/fingerprint checks, verdict and warning policy but does not
     * require tokenizer compatibility evaluation (that is verified after tokenizer loading
     * by {@link #evaluate(EvoDatasetArtifact, WarningPolicy)}).
     */
    public static Result evaluatePreTokenizer(File artifactFile, WarningPolicy policy) {
        WarningPolicy effective = policy != null ? policy : WarningPolicy.strict("strict-default");
        if (artifactFile == null || !artifactFile.isFile()) {
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED,
                    List.of("canonical .evodata artifact file is missing"), List.of(), null,
                    List.of(), List.of(), effective.getProvenance());
        }
        try {
            EvoDatasetArtifact artifact = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
            return evaluateInternal(artifact, effective, false);
        } catch (Exception ex) {
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED,
                    List.of("canonical .evodata artifact could not be loaded/validated: " + ex.getMessage()),
                    List.of(), null, List.of(), List.of(), effective.getProvenance());
        }
    }

    public static Result evaluatePreTokenizer(EvoDatasetArtifact artifact, WarningPolicy policy) {
        return evaluateInternal(artifact, policy, false);
    }

    public static Result evaluate(EvoDatasetArtifact artifact, WarningPolicy policy) {
        return evaluateInternal(artifact, policy, true);
    }

    private static Result evaluateInternal(EvoDatasetArtifact artifact, WarningPolicy policy, boolean requireTokenizer) {
        WarningPolicy effective = policy != null ? policy : WarningPolicy.strict("strict-default");
        List<String> reasons = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (artifact == null) {
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED,
                    List.of("no canonical dataset artifact supplied"), warnings,
                    null, List.of(), List.of(), effective.getProvenance());
        }
        File file = artifact.getArtifactFile();
        if (file != null && file.exists()) {
            String loadDiag = artifact.getLoadDiagnostics();
            if (loadDiag != null && !loadDiag.isBlank()) {
                reasons.add("artifact load integrity diagnostics: " + loadDiag);
                return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings,
                        null, List.of(), List.of(), effective.getProvenance());
            }
        }
        JSONObject report = artifact.getQualificationReport();
        DatasetQualification.Verdict verdict = DatasetQualification.verdictOf(report);
        if (report == null) {
            reasons.add("dataset qualification report is missing (NOT_EVALUATED)");
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings,
                    null, List.of(), List.of(), effective.getProvenance());
        }
        if (!DatasetQualification.isStructurallyValid(report)) {
            reasons.add("dataset qualification report is malformed or NOT_EVALUATED (verdict=" + verdict + ")");
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings,
                    null, List.of(), List.of(), effective.getProvenance());
        }
        String artifactFingerprint = artifact.getDatasetFingerprint();
        String reportFingerprint = report.optString("datasetFingerprint", "");
        if (artifactFingerprint != null && !artifactFingerprint.isEmpty()
                && !artifactFingerprint.equals(reportFingerprint)) {
            reasons.add("dataset qualification report fingerprint does not match canonical artifact fingerprint");
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings,
                    artifactFingerprint, List.of(), List.of(), effective.getProvenance());
        }
        String reportPrepVersion = report.optString("preparationVersion", "");
        String reportPolicyVersion = report.optString("qualityPolicyVersion", "");
        if (!DatasetQualification.PREPARATION_VERSION.equals(reportPrepVersion)
                || !DatasetQualification.QUALITY_POLICY_VERSION.equals(reportPolicyVersion)) {
            reasons.add("dataset qualification report is stale: report preparation/quality policy="
                    + reportPrepVersion + "/" + reportPolicyVersion + ", current="
                    + DatasetQualification.PREPARATION_VERSION + "/"
                    + DatasetQualification.QUALITY_POLICY_VERSION + " (re-evaluate or rebuild the dataset)");
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings,
                    artifactFingerprint, List.of(), List.of(), effective.getProvenance());
        }

        // Tokenizer compatibility must be explicitly evaluated against the current
        // tokenizer identity. A missing/NOT_EVALUATED/mismatched tokenizer report cannot be
        // bypassed by the warning opt-in policy. Pre-tokenizer basic admission intentionally
        // skips this check so expensive tokenizer construction only happens for structurally
        // valid, policy-admitted datasets; the full gate re-checks it after tokenizer load.
        if (requireTokenizer) {
            JSONObject tok = report.optJSONObject("tokenizerCompatibility");
            if (tok == null || !"EVALUATED".equals(tok.optString("status", ""))) {
                reasons.add("tokenizer compatibility was not evaluated (status="
                        + (tok == null ? "missing" : tok.optString("status", "missing")) + ")");
                return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings,
                        artifactFingerprint, List.of(), List.of(), effective.getProvenance());
            }
            String artTokType = artifact.getTokenizerType();
            int artTokVocab = artifact.getTokenizerVocabSize();
            String repTokType = tok.optString("tokenizerType", "");
            int repTokVocab = tok.optInt("vocabSize", -1);
            if (artTokType == null || artTokType.isBlank() || !artTokType.equals(repTokType)
                    || (repTokVocab > 0 && artTokVocab != repTokVocab)) {
                reasons.add("tokenizer compatibility report is not bound to the artifact tokenizer identity"
                        + " (artifact=" + artTokType + "/" + artTokVocab + ", report=" + repTokType + "/" + repTokVocab + ")");
                return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings,
                        artifactFingerprint, List.of(), List.of(), effective.getProvenance());
            }
            if (tok.has("suitable") && !tok.optBoolean("suitable", true)) {
                reasons.add("tokenizer suitability failed: " + tok.optString("suitabilityReason", "unsuitable"));
                return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings,
                        artifactFingerprint, List.of(), List.of(), effective.getProvenance());
            }
        }

        JSONArray warnArr = report.optJSONArray("warnings");
        if (warnArr != null) {
            for (int i = 0; i < warnArr.length(); i++) {
                String w = warnArr.optString(i);
                if (!requireTokenizer && DatasetQualification.warningCode(w).startsWith("TOKENIZER_")) continue;
                warnings.add(w);
            }
        }
        List<String> warningCategories = warningCategories(report, warnings, requireTokenizer);
        if (!requireTokenizer && "QUALIFIED_WITH_WARNINGS".equals(verdict.name())
                && warnings.isEmpty() && warningCategories.isEmpty()) {
            // The only warning was tokenizer-not-evaluated (removed by tokenizer evaluation
            // after the pre-tokenizer basic admission check).
            verdict = DatasetQualification.Verdict.QUALIFIED;
        }
        JSONArray reasonArr = report.optJSONArray("qualificationReasons");
        List<String> qualificationReasons = new ArrayList<>();
        if (reasonArr != null) {
            for (int i = 0; i < reasonArr.length(); i++) qualificationReasons.add(reasonArr.optString(i));
        }

        switch (verdict) {
            case QUALIFIED:
                return new Result(true, verdict, reasons, warnings, artifactFingerprint,
                        warningCategories, List.of(), effective.getProvenance());
            case QUALIFIED_WITH_WARNINGS:
                // Usable training data with advisory warnings is admitted. Fundamental
                // integrity failures (leakage, severe content rejection) already produce
                // REJECTED/REQUIRES_REVIEW verdicts above; only genuinely blocking warning
                // categories are rejected here. The warning verdict is not used as a
                // substitute for checking technical usability.
                List<String> blockedCategories = blockingWarningCategories(warningCategories);
                if (!blockedCategories.isEmpty()) {
                    reasons.add("dataset warning categories indicate a fundamental integrity problem: " + blockedCategories);
                    qualificationReasons.forEach(r -> reasons.add("qualificationReason: " + r));
                    return new Result(false, verdict, reasons, warnings, artifactFingerprint,
                            warningCategories, blockedCategories, effective.getProvenance());
                }
                reasons.add("dataset admitted with advisory warnings (categories="
                        + (warningCategories.isEmpty() ? "none-recorded" : warningCategories) + ")");
                qualificationReasons.forEach(r -> reasons.add("qualificationReason: " + r));
                return new Result(true, verdict, reasons, warnings, artifactFingerprint,
                        warningCategories, List.of(), effective.getProvenance());
            case REQUIRES_REVIEW:
            case REJECTED:
            case NOT_EVALUATED:
            default:
                reasons.add("dataset qualification verdict is " + verdict + " (admission blocked)");
                qualificationReasons.forEach(r -> reasons.add("qualificationReason: " + r));
                return new Result(false, verdict, reasons, warnings, artifactFingerprint,
                        warningCategories, List.of(), effective.getProvenance());
        }
    }

    /**
     * Warning categories that represent fundamental dataset integrity problems and therefore
     * block a {@code QUALIFIED_WITH_WARNINGS} dataset. Advisory categories (LANGUAGE,
     * CONTENT_QUALITY, CONTENT_REVIEW, METADATA, PARTITION, SOURCE, PREPARATION, SEMANTIC,
     * TOKENIZER-not-evaluated) are recorded but never block admission: isolated record-level
     * defects are repaired or excluded during preparation, and only genuine integrity
     * failures block. TOKENIZER unsuitability is handled separately by the full gate.
     */
    private static List<String> blockingWarningCategories(List<String> categories) {
        List<String> out = new ArrayList<>();
        for (String category : categories) {
            if ("INTEGRITY".equals(category) || "CONTENT_REJECTION".equals(category)) {
                if (!out.contains(category)) out.add(category);
            }
        }
        return out;
    }

    private static Set<String> parseCategories(String csv) {
        Set<String> out = new LinkedHashSet<>();
        if (csv == null) return out;
        for (String part : csv.split(",")) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            if ("*".equals(t) || "ALL".equalsIgnoreCase(t)) return new LinkedHashSet<>();
            out.add(t.toUpperCase(Locale.ROOT));
        }
        return out;
    }

    private static List<String> warningCategories(JSONObject report, List<String> warnings, boolean includeTokenizer) {
        Set<String> cats = new LinkedHashSet<>();
        JSONArray details = report.optJSONArray("warningDetails");
        if (details != null) {
            for (int i = 0; i < details.length(); i++) {
                JSONObject d = details.optJSONObject(i);
                if (d == null) continue;
                String code = d.optString("code", "");
                if (!includeTokenizer && code.startsWith("TOKENIZER_")) continue;
                String category = d.optString("category", "");
                if (category.isBlank()) category = DatasetQualification.warningCategory(code);
                if (!category.isBlank()) cats.add(category);
            }
        } else {
            for (String w : warnings) {
                if (!includeTokenizer && DatasetQualification.warningCode(w).startsWith("TOKENIZER_")) continue;
                cats.add(DatasetQualification.warningCategory(w));
            }
        }
        return new ArrayList<>(cats);
    }
}
