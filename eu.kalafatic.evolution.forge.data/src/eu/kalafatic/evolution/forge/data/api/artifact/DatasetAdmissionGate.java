package eu.kalafatic.evolution.forge.data.api.artifact;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Forge dataset admission gate.
 *
 * <p>Training admission is a separate decision from preparation success. Only a structurally
 * valid qualification report with verdict {@code QUALIFIED} is auto-accepted. A
 * {@code QUALIFIED_WITH_WARNINGS} dataset is admitted only when an explicit opt-in policy is
 * configured. {@code REQUIRES_REVIEW}, {@code REJECTED}, {@code NOT_EVALUATED}, missing or
 * malformed reports are always blocked.</p>
 */
public final class DatasetAdmissionGate {

    private DatasetAdmissionGate() {}

    /**
     * Explicit opt-in policy enabling admission of {@code QUALIFIED_WITH_WARNINGS} datasets.
     * The default is {@code false}: warnings are never auto-accepted.
     */
    public static final String ALLOW_WARNINGS_PROPERTY = "evolution.forge.dataset.allowQualifiedWithWarnings";

    public static final class Result {
        private final boolean admitted;
        private final DatasetQualification.Verdict verdict;
        private final List<String> reasons;
        private final List<String> warnings;

        Result(boolean admitted, DatasetQualification.Verdict verdict, List<String> reasons, List<String> warnings) {
            this.admitted = admitted;
            this.verdict = verdict;
            this.reasons = Collections.unmodifiableList(reasons);
            this.warnings = Collections.unmodifiableList(warnings);
        }

        public boolean isAdmitted() { return admitted; }
        public DatasetQualification.Verdict getVerdict() { return verdict; }
        public List<String> getReasons() { return reasons; }
        public List<String> getWarnings() { return warnings; }

        public String summary() {
            return "admitted=" + admitted + ", verdict=" + verdict
                    + (reasons.isEmpty() ? "" : ", reasons=" + reasons);
        }
    }

    public static boolean allowWarningsFromSystemPolicy() {
        return Boolean.parseBoolean(System.getProperty(ALLOW_WARNINGS_PROPERTY, "false"));
    }

    public static Result evaluate(File artifactFile, boolean allowQualifiedWithWarnings) {
        if (artifactFile == null || !artifactFile.isFile()) {
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED,
                    List.of("canonical .evodata artifact file is missing"), List.of());
        }
        try {
            EvoDatasetArtifact artifact = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
            return evaluate(artifact, allowQualifiedWithWarnings);
        } catch (Exception ex) {
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED,
                    List.of("canonical .evodata artifact could not be loaded/validated: " + ex.getMessage()),
                    List.of());
        }
    }

    public static Result evaluate(EvoDatasetArtifact artifact, boolean allowQualifiedWithWarnings) {
        List<String> reasons = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (artifact == null) {
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED,
                    List.of("no canonical dataset artifact supplied"), warnings);
        }
        File file = artifact.getArtifactFile();
        if (file != null && file.exists()) {
            String loadDiag = artifact.getLoadDiagnostics();
            if (loadDiag != null && !loadDiag.isBlank()) {
                reasons.add("artifact load integrity diagnostics: " + loadDiag);
                return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings);
            }
        }
        JSONObject report = artifact.getQualificationReport();
        DatasetQualification.Verdict verdict = DatasetQualification.verdictOf(report);
        if (report == null) {
            reasons.add("dataset qualification report is missing (NOT_EVALUATED)");
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings);
        }
        if (!DatasetQualification.isStructurallyValid(report)) {
            reasons.add("dataset qualification report is malformed or NOT_EVALUATED (verdict=" + verdict + ")");
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings);
        }
        String artifactFingerprint = artifact.getDatasetFingerprint();
        String reportFingerprint = report.optString("datasetFingerprint", "");
        if (artifactFingerprint != null && !artifactFingerprint.isEmpty()
                && !artifactFingerprint.equals(reportFingerprint)) {
            reasons.add("dataset qualification report fingerprint does not match canonical artifact fingerprint");
            return new Result(false, DatasetQualification.Verdict.NOT_EVALUATED, reasons, warnings);
        }

        JSONArray warnArr = report.optJSONArray("warnings");
        if (warnArr != null) {
            for (int i = 0; i < warnArr.length(); i++) warnings.add(warnArr.optString(i));
        }
        JSONArray reasonArr = report.optJSONArray("qualificationReasons");
        List<String> qualificationReasons = new ArrayList<>();
        if (reasonArr != null) {
            for (int i = 0; i < reasonArr.length(); i++) qualificationReasons.add(reasonArr.optString(i));
        }

        switch (verdict) {
            case QUALIFIED:
                return new Result(true, verdict, reasons, warnings);
            case QUALIFIED_WITH_WARNINGS:
                if (allowQualifiedWithWarnings) {
                    reasons.add("dataset admitted under explicit warning policy (" + ALLOW_WARNINGS_PROPERTY + "=true)");
                    qualificationReasons.forEach(r -> reasons.add("qualificationReason: " + r));
                    return new Result(true, verdict, reasons, warnings);
                }
                reasons.add("dataset qualification verdict is QUALIFIED_WITH_WARNINGS and warning policy is not enabled");
                qualificationReasons.forEach(r -> reasons.add("qualificationReason: " + r));
                return new Result(false, verdict, reasons, warnings);
            case REQUIRES_REVIEW:
            case REJECTED:
            case NOT_EVALUATED:
            default:
                reasons.add("dataset qualification verdict is " + verdict + " (admission blocked)");
                qualificationReasons.forEach(r -> reasons.add("qualificationReason: " + r));
                return new Result(false, verdict, reasons, warnings);
        }
    }
}
