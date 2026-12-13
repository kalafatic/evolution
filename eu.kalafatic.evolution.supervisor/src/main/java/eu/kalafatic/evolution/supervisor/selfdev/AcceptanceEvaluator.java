package eu.kalafatic.evolution.supervisor.selfdev;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Supervisor acceptance decision.
 *
 * <p>Baseline and acceptance evidence are compared explicitly: only failures
 * that did not exist in the baseline count as regressions. An unchanged
 * pre-existing failure is not a regression, but an unexecuted or unknown
 * verification is never accepted.</p>
 */
public final class AcceptanceEvaluator {

    private AcceptanceEvaluator() {
    }

    /** Immutable acceptance decision. */
    public static final class Decision {
        private final boolean accepted;
        private final List<String> reasons;
        private final Set<String> newFailures;
        private final Set<String> resolvedFailures;
        private final int changedFileCount;

        Decision(boolean accepted, List<String> reasons, Set<String> newFailures,
                 Set<String> resolvedFailures, int changedFileCount) {
            this.accepted = accepted;
            this.reasons = Collections.unmodifiableList(new ArrayList<>(reasons));
            this.newFailures = Collections.unmodifiableSet(new TreeSet<>(newFailures));
            this.resolvedFailures = Collections.unmodifiableSet(new TreeSet<>(resolvedFailures));
            this.changedFileCount = changedFileCount;
        }

        public boolean isAccepted() {
            return accepted;
        }

        public List<String> getReasons() {
            return reasons;
        }

        public Set<String> getNewFailures() {
            return newFailures;
        }

        public Set<String> getResolvedFailures() {
            return resolvedFailures;
        }

        public int getChangedFileCount() {
            return changedFileCount;
        }

        public String describe() {
            StringBuilder sb = new StringBuilder(accepted ? "ACCEPTED" : "REJECTED");
            sb.append(" changedFiles=").append(changedFileCount);
            if (!newFailures.isEmpty()) {
                sb.append(" newFailures=").append(newFailures);
            }
            if (!resolvedFailures.isEmpty()) {
                sb.append(" resolvedFailures=").append(resolvedFailures);
            }
            if (!reasons.isEmpty()) {
                sb.append(" reasons=").append(reasons);
            }
            return sb.toString();
        }
    }

    /**
     * Acceptance against a known-failure set only (used after the baseline has
     * been established and persisted). The baseline object is not required.
     */
    public static Decision evaluateWithKnownFailures(java.util.Set<String> knownFailures,
                                                     BuildTestEvidence acceptance,
                                                     List<String> changedPaths) {
        List<String> reasons = new ArrayList<>();
        int changed = changedPaths == null ? 0 : changedPaths.size();
        if (changed == 0) {
            reasons.add("EVO reported completion but the workspace has no changes (task not implemented)");
        }
        if (acceptance == null) {
            reasons.add("acceptance verification was not executed");
            return new Decision(false, reasons, Set.of(), Set.of(), changed);
        }
        if (acceptance.isUnknown()) {
            reasons.add("acceptance verification did not complete (status " + acceptance.getStatus() + ")");
        }
        if (!acceptance.isBuildSuccess()) {
            reasons.add("acceptance build failed (exit " + acceptance.getExitCode() + ")");
        }
        if (!acceptance.areTestsExecuted()) {
            reasons.add("acceptance tests were not executed (no Surefire/Tycho reports)");
        }
        java.util.Set<String> known = knownFailures == null ? java.util.Set.of() : knownFailures;
        java.util.Set<String> newFailures = new java.util.TreeSet<>(acceptance.getFailingTests());
        newFailures.removeAll(known);
        java.util.Set<String> resolved = new java.util.TreeSet<>(known);
        resolved.removeAll(acceptance.getFailingTests());
        if (!newFailures.isEmpty()) {
            reasons.add("acceptance introduced new test failures: " + newFailures);
        }
        return new Decision(reasons.isEmpty(), reasons, newFailures, resolved, changed);
    }

    /**
     * Evaluates acceptance for the modified workspace.
     *
     * @param baseline     evidence recorded before task delivery
     * @param acceptance   evidence recorded after EVO reported completion
     * @param changedPaths exact changed paths reported by Git
     */
    public static Decision evaluate(BuildTestEvidence baseline, BuildTestEvidence acceptance,
                                    List<String> changedPaths) {
        java.util.Set<String> known = baseline == null
                ? java.util.Set.of()
                : baseline.getFailingTests();
        return evaluate(baseline, acceptance, changedPaths, known);
    }

    /**
     * Acceptance against an explicit set of known (already accepted) failures.
     * The engine passes the union of the baseline failures and the failures of
     * the last accepted iteration, so a previously accepted failure is not
     * re-reported as a new regression.
     */
    public static Decision evaluate(BuildTestEvidence baseline, BuildTestEvidence acceptance,
                                    List<String> changedPaths,
                                    java.util.Set<String> knownFailures) {
        List<String> reasons = new ArrayList<>();
        int changed = changedPaths == null ? 0 : changedPaths.size();

        if (changed == 0) {
            reasons.add("EVO reported completion but the workspace has no changes (task not implemented)");
        }
        if (acceptance == null) {
            reasons.add("acceptance verification was not executed");
            return new Decision(false, reasons, Set.of(), Set.of(), changed);
        }
        if (acceptance.isUnknown()) {
            reasons.add("acceptance verification did not complete (status " + acceptance.getStatus() + ")");
        }
        if (!acceptance.isBuildSuccess()) {
            reasons.add("acceptance build failed (exit " + acceptance.getExitCode() + ")");
        }
        if (!acceptance.areTestsExecuted()) {
            reasons.add("acceptance tests were not executed (no Surefire/Tycho reports)");
        }
        if (baseline == null) {
            reasons.add("baseline evidence is missing");
            return new Decision(false, reasons, Set.of(), Set.of(), changed);
        }
        if (baseline.isUnknown()) {
            reasons.add("baseline verification did not complete (status " + baseline.getStatus() + ")");
        }
        if (!baseline.areTestsExecuted()) {
            reasons.add("baseline tests were not executed (unknown baseline)");
        }

        Set<String> known = knownFailures == null ? java.util.Set.of() : knownFailures;
        Set<String> newFailures = new java.util.TreeSet<>(acceptance.getFailingTests());
        newFailures.removeAll(known);
        Set<String> resolved = new java.util.TreeSet<>(known);
        resolved.removeAll(acceptance.getFailingTests());
        if (!newFailures.isEmpty()) {
            reasons.add("acceptance introduced new test failures: " + newFailures);
        }
        return new Decision(reasons.isEmpty(), reasons, newFailures, resolved, changed);
    }
}
