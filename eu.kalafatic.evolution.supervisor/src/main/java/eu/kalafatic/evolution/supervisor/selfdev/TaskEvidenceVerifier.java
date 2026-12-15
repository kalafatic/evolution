package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.util.Locale;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Verifies that the evidence a task was created from is actually resolved.
 *
 * <p>Only evidence whose absence is a meaningful resolution signal is checked:
 * a failing test report and a TODO/FIXME marker. Logs, historical build
 * artefacts, defect registers and performance documents are not required to
 * disappear (deleting a log or a measurement document is not a fix), so the
 * generic build/test acceptance contract and the task-specific criteria apply.
 * The check complements the acceptance contract; it does not replace it.</p>
 */
public final class TaskEvidenceVerifier {

    public enum Outcome {
        /** The task's evidence is no longer observed. */
        RESOLVED,
        /** The task's evidence is still present after the change. */
        STILL_PRESENT,
        /** The evidence is not a resolution signal; the generic contract applies. */
        NOT_APPLICABLE
    }

    private final EvidenceCollector collector;

    public TaskEvidenceVerifier() {
        this(new EvidenceCollector());
    }

    public TaskEvidenceVerifier(EvidenceCollector collector) {
        this.collector = collector == null ? new EvidenceCollector() : collector;
    }

    public Outcome verify(DevelopmentTask task, File workspace, File sessionDir,
                          String sourceHead) {
        return verify(task, workspace, sessionDir, sourceHead, null);
    }

    public Outcome verify(DevelopmentTask task, File workspace, File sessionDir,
                          String sourceHead, BuildTestEvidence acceptanceEvidence) {
        if (task == null || task.getFingerprint() == null || task.getFingerprint().isBlank()) {
            return Outcome.NOT_APPLICABLE;
        }
        if (!isVerifiable(task)) {
            return Outcome.NOT_APPLICABLE;
        }
        String fingerprint = task.getFingerprint();
        if (fingerprint.regionMatches(true, 0, "TEST|", 0, 5)
                && acceptanceEvidence != null) {
            String testId = fingerprint.substring(5);
            return acceptanceEvidence.getFailingTests().contains(testId)
                    ? Outcome.STILL_PRESENT : Outcome.RESOLVED;
        }
        if (workspace == null || !workspace.isDirectory()) {
            return Outcome.NOT_APPLICABLE;
        }
        EvidenceReport report = collector.collect(workspace, sessionDir, sourceHead);
        for (EvidenceItem item : report.getItems()) {
            if (fingerprint.equals(item.getFingerprint())) {
                return Outcome.STILL_PRESENT;
            }
        }
        return Outcome.RESOLVED;
    }

    /**
     * True only for evidence whose disappearance is a meaningful resolution:
     * a failing test or a TODO/FIXME marker.
     */
    static boolean isVerifiable(DevelopmentTask task) {
        if (task == null || task.getFingerprint() == null) {
            return false;
        }
        DevelopmentCategory category = task.categoryOrFallback();
        String upper = task.getFingerprint().toUpperCase(Locale.ROOT);
        if (upper.startsWith("TEST|")) {
            return category == DevelopmentCategory.CORRECTNESS
                    || category == DevelopmentCategory.STABILIZATION;
        }
        if (upper.startsWith("TODO|")) {
            return category == DevelopmentCategory.IMPROVEMENT
                    || category == DevelopmentCategory.REFACTORING;
        }
        return false;
    }

    /** True when the evidence source is re-observed by the discovery cycle. */
    static boolean isReobservable(DevelopmentTask task) {
        if (task == null) {
            return false;
        }
        if (Boolean.TRUE.equals(task.getMetadata().get("reobservable"))) {
            return true;
        }
        String fingerprint = task.getFingerprint();
        if (fingerprint == null) {
            return false;
        }
        String upper = fingerprint.toUpperCase(Locale.ROOT);
        return upper.startsWith("TEST|") || upper.startsWith("TODO|")
                || upper.startsWith("BUILD|") || upper.startsWith("DEFECT|")
                || upper.startsWith("PERF|");
    }
}
