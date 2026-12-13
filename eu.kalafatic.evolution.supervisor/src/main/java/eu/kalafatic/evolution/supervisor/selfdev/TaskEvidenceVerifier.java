package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.util.Locale;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Verifies that the evidence a task was created from is actually resolved.
 *
 * <p>Only re-observable project evidence (test reports, build evidence, TODO
 * markers, defect registers, performance documents) is checked. Logs and
 * rejected-iteration records are not required to disappear, because deleting a
 * log is not a fix. The check complements the generic build/test acceptance
 * contract; it does not replace it.</p>
 */
public final class TaskEvidenceVerifier {

    public enum Outcome {
        /** The task's evidence is no longer observed. */
        RESOLVED,
        /** The task's evidence is still present after the change. */
        STILL_PRESENT,
        /** The evidence is not re-observable; the generic contract applies. */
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
        if (task == null || task.getFingerprint() == null || task.getFingerprint().isBlank()) {
            return Outcome.NOT_APPLICABLE;
        }
        if (!isReobservable(task)) {
            return Outcome.NOT_APPLICABLE;
        }
        if (workspace == null || !workspace.isDirectory()) {
            return Outcome.NOT_APPLICABLE;
        }
        EvidenceReport report = collector.collect(workspace, sessionDir, sourceHead);
        for (EvidenceItem item : report.getItems()) {
            if (task.getFingerprint().equals(item.getFingerprint())) {
                return Outcome.STILL_PRESENT;
            }
        }
        return Outcome.RESOLVED;
    }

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
