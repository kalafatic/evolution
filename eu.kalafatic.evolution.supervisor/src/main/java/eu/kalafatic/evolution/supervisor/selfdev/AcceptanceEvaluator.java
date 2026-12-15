package eu.kalafatic.evolution.supervisor.selfdev;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Supervisor acceptance decision.
 *
 * <p>Acceptance compares test identities and outcomes, not aggregate failure
 * counts. Pre-existing failures/errors are recognized as known; a test that
 * passed in the reference and now fails, errors or is skipped is a regression;
 * a new test that fails is a new failure; a missing test or incomplete
 * evidence blocks acceptance.</p>
 */
public final class AcceptanceEvaluator {

    private AcceptanceEvaluator() {
    }

    /** Immutable comparison result. */
    public static final class Comparison {
        private final boolean accepted;
        private final List<String> reasons;
        private final Set<String> newFailures;
        private final Set<String> newErrors;
        private final Set<String> regressions;
        private final Set<String> resolved;
        private final Set<String> notExecuted;
        private final Set<String> newTests;
        private final Set<String> existingFailures;
        private final Set<String> existingErrors;

        Comparison(boolean accepted, List<String> reasons, Set<String> newFailures,
                   Set<String> newErrors, Set<String> regressions, Set<String> resolved,
                   Set<String> notExecuted, Set<String> newTests,
                   Set<String> existingFailures, Set<String> existingErrors) {
            this.accepted = accepted;
            this.reasons = Collections.unmodifiableList(new ArrayList<>(reasons));
            this.newFailures = Collections.unmodifiableSet(new TreeSet<>(newFailures));
            this.newErrors = Collections.unmodifiableSet(new TreeSet<>(newErrors));
            this.regressions = Collections.unmodifiableSet(new TreeSet<>(regressions));
            this.resolved = Collections.unmodifiableSet(new TreeSet<>(resolved));
            this.notExecuted = Collections.unmodifiableSet(new TreeSet<>(notExecuted));
            this.newTests = Collections.unmodifiableSet(new TreeSet<>(newTests));
            this.existingFailures = Collections.unmodifiableSet(new TreeSet<>(existingFailures));
            this.existingErrors = Collections.unmodifiableSet(new TreeSet<>(existingErrors));
        }

        public boolean isAccepted() { return accepted; }
        public List<String> getReasons() { return reasons; }
        public Set<String> getNewFailures() { return newFailures; }
        public Set<String> getNewErrors() { return newErrors; }
        public Set<String> getRegressions() { return regressions; }
        public Set<String> getResolved() { return resolved; }
        public Set<String> getNotExecuted() { return notExecuted; }
        public Set<String> getNewTests() { return newTests; }
        public Set<String> getExistingFailures() { return existingFailures; }
        public Set<String> getExistingErrors() { return existingErrors; }

        /** All newly failing test ids: new failures, new errors and regressions. */
        public Set<String> allNewFailingTests() {
            Set<String> all = new TreeSet<>();
            all.addAll(newFailures);
            all.addAll(newErrors);
            all.addAll(regressions);
            return all;
        }

        public String describe() {
            StringBuilder sb = new StringBuilder(accepted ? "ACCEPTED" : "REJECTED");
            sb.append(" newFailures=").append(newFailures.size())
                    .append(" newErrors=").append(newErrors.size())
                    .append(" regressions=").append(regressions.size())
                    .append(" resolved=").append(resolved.size())
                    .append(" notExecuted=").append(notExecuted.size())
                    .append(" newTests=").append(newTests.size())
                    .append(" existingFailures=").append(existingFailures.size())
                    .append(" existingErrors=").append(existingErrors.size());
            if (!reasons.isEmpty()) {
                sb.append(" reasons=").append(reasons);
            }
            return sb.toString();
        }
    }

    /** Immutable acceptance decision (compatibility wrapper over {@link Comparison}). */
    public static final class Decision {
        private final Comparison comparison;
        private final int changedFileCount;

        Decision(Comparison comparison, int changedFileCount) {
            this.comparison = comparison;
            this.changedFileCount = changedFileCount;
        }

        public boolean isAccepted() {
            return comparison.isAccepted();
        }

        public List<String> getReasons() {
            return comparison.getReasons();
        }

        /** All newly failing test ids (new failures, new errors and regressions). */
        public Set<String> getNewFailures() {
            return comparison.allNewFailingTests();
        }

        public Set<String> getNewErrors() {
            return comparison.getNewErrors();
        }

        public Set<String> getNewFailuresOnly() {
            return comparison.getNewFailures();
        }

        public Set<String> getRegressions() {
            return comparison.getRegressions();
        }

        public Set<String> getResolvedFailures() {
            return comparison.getResolved();
        }

        public Set<String> getNotExecuted() {
            return comparison.getNotExecuted();
        }

        public Set<String> getNewTests() {
            return comparison.getNewTests();
        }

        public Set<String> getExistingFailures() {
            return comparison.getExistingFailures();
        }

        public Set<String> getExistingErrors() {
            return comparison.getExistingErrors();
        }

        public int getChangedFileCount() {
            return changedFileCount;
        }

        public Comparison getComparison() {
            return comparison;
        }

        public String describe() {
            StringBuilder sb = new StringBuilder(getAcceptedLabel());
            sb.append(" changedFiles=").append(changedFileCount);
            if (!getNewFailures().isEmpty()) {
                sb.append(" newFailures=").append(getNewFailures());
            }
            if (!comparison.getNewErrors().isEmpty()) {
                sb.append(" newErrors=").append(comparison.getNewErrors());
            }
            if (!comparison.getRegressions().isEmpty()) {
                sb.append(" regressions=").append(comparison.getRegressions());
            }
            if (!comparison.getResolved().isEmpty()) {
                sb.append(" resolvedFailures=").append(comparison.getResolved());
            }
            if (!comparison.getNotExecuted().isEmpty()) {
                sb.append(" notExecuted=").append(comparison.getNotExecuted());
            }
            if (!comparison.getReasons().isEmpty()) {
                sb.append(" reasons=").append(comparison.getReasons());
            }
            return sb.toString();
        }

        private String getAcceptedLabel() {
            return comparison.isAccepted() ? "ACCEPTED" : "REJECTED";
        }
    }

    /**
     * Compares a candidate verification against persisted reference outcomes
     * (test id -> PASS/FAILURE/ERROR/SKIPPED). No changed-files rule is applied.
     */
    public static Comparison compareOutcomes(Map<String, String> referenceOutcomes,
                                             BuildTestEvidence candidate) {
        List<String> reasons = new ArrayList<>();
        Set<String> newFailures = new TreeSet<>();
        Set<String> newErrors = new TreeSet<>();
        Set<String> regressions = new TreeSet<>();
        Set<String> resolved = new TreeSet<>();
        Set<String> notExecuted = new TreeSet<>();
        Set<String> newTests = new TreeSet<>();
        Set<String> existingFailures = new TreeSet<>();
        Set<String> existingErrors = new TreeSet<>();

        if (candidate == null) {
            reasons.add("candidate verification was not executed");
            return new Comparison(false, reasons, newFailures, newErrors, regressions,
                    resolved, notExecuted, newTests, existingFailures, existingErrors);
        }
        List<String> evidenceProblems = candidate.validationProblems();
        if (!evidenceProblems.isEmpty()) {
            reasons.add("candidate evidence is incomplete: " + String.join("; ", evidenceProblems));
        }
        Map<String, BuildTestEvidence.TestOutcome> candidateOutcomes = candidate.getOutcomes();
        if (referenceOutcomes == null || referenceOutcomes.isEmpty()) {
            reasons.add("reference test outcomes are unavailable; cannot verify regressions");
            return new Comparison(false, reasons, newFailures, newErrors, regressions,
                    resolved, notExecuted, newTests, existingFailures, existingErrors);
        }

        for (Map.Entry<String, String> entry : referenceOutcomes.entrySet()) {
            String id = entry.getKey();
            BuildTestEvidence.TestOutcome reference = parseOutcome(entry.getValue());
            BuildTestEvidence.TestOutcome actual = candidateOutcomes.get(id);
            if (actual == null) {
                notExecuted.add(id);
                if (reference == BuildTestEvidence.TestOutcome.PASS) {
                    regressions.add(id);
                }
                continue;
            }
            switch (actual) {
                case FAILURE -> {
                    if (reference == BuildTestEvidence.TestOutcome.PASS
                            || reference == BuildTestEvidence.TestOutcome.SKIPPED) {
                        if (reference == BuildTestEvidence.TestOutcome.PASS) {
                            regressions.add(id);
                        } else {
                            newFailures.add(id);
                        }
                    } else {
                        existingFailures.add(id);
                    }
                }
                case ERROR -> {
                    if (reference == BuildTestEvidence.TestOutcome.PASS
                            || reference == BuildTestEvidence.TestOutcome.SKIPPED) {
                        if (reference == BuildTestEvidence.TestOutcome.PASS) {
                            regressions.add(id);
                        } else {
                            newErrors.add(id);
                        }
                    } else {
                        existingErrors.add(id);
                    }
                }
                case PASS -> {
                    if (reference == BuildTestEvidence.TestOutcome.FAILURE
                            || reference == BuildTestEvidence.TestOutcome.ERROR) {
                        resolved.add(id);
                    }
                }
                case SKIPPED -> {
                    if (reference == BuildTestEvidence.TestOutcome.PASS) {
                        regressions.add(id);
                    }
                }
            }
        }
        for (Map.Entry<String, BuildTestEvidence.TestOutcome> entry : candidateOutcomes.entrySet()) {
            String id = entry.getKey();
            if (referenceOutcomes.containsKey(id)) {
                continue;
            }
            newTests.add(id);
            if (entry.getValue() == BuildTestEvidence.TestOutcome.FAILURE) {
                newFailures.add(id);
            } else if (entry.getValue() == BuildTestEvidence.TestOutcome.ERROR) {
                newErrors.add(id);
            }
        }
        if (!newFailures.isEmpty()) {
            reasons.add("new test failures: " + newFailures);
        }
        if (!newErrors.isEmpty()) {
            reasons.add("new test errors: " + newErrors);
        }
        if (!regressions.isEmpty()) {
            reasons.add("regressions (tests that previously passed now fail or are skipped): "
                    + regressions);
        }
        if (!notExecuted.isEmpty()) {
            reasons.add("reference tests were not executed in the candidate: " + notExecuted);
        }
        return new Comparison(reasons.isEmpty(), reasons, newFailures, newErrors, regressions,
                resolved, notExecuted, newTests, existingFailures, existingErrors);
    }

    /**
     * Acceptance against persisted reference outcomes with the changed-files rule.
     */
    public static Decision evaluateOutcomes(Map<String, String> referenceOutcomes,
                                            BuildTestEvidence acceptance,
                                            List<String> changedPaths) {
        List<String> reasons = new ArrayList<>();
        int changed = changedPaths == null ? 0 : changedPaths.size();
        if (changed == 0) {
            reasons.add("EVO reported completion but the workspace has no changes (task not implemented)");
        }
        Comparison comparison = compareOutcomes(referenceOutcomes, acceptance);
        reasons.addAll(comparison.getReasons());
        return new Decision(copyWithReasons(comparison, reasons), changed);
    }

    /**
     * Compatibility entry point for sessions that only persisted the failing test
     * ids. Known failures are treated as reference FAILURE outcomes.
     */
    public static Decision evaluateWithKnownFailures(Set<String> knownFailures,
                                                     BuildTestEvidence acceptance,
                                                     List<String> changedPaths) {
        Map<String, String> reference = new LinkedHashMap<>();
        if (knownFailures != null) {
            for (String id : knownFailures) {
                if (id != null && !id.isBlank()) {
                    reference.put(id, BuildTestEvidence.TestOutcome.FAILURE.name());
                }
            }
        }
        if (reference.isEmpty()) {
            // Preserve the ability to evaluate a green candidate against an empty
            // reference: every candidate test is new, failures are regressions.
            return evaluateOutcomesWithoutReferenceFailure(reference, acceptance, changedPaths);
        }
        return evaluateOutcomes(reference, acceptance, changedPaths);
    }

    private static Decision evaluateOutcomesWithoutReferenceFailure(Map<String, String> reference,
                                                                    BuildTestEvidence acceptance,
                                                                    List<String> changedPaths) {
        // Use the candidate's own outcomes as the reference only to avoid a
        // spurious "reference unavailable" reason; any failure/error is new.
        List<String> reasons = new ArrayList<>();
        int changed = changedPaths == null ? 0 : changedPaths.size();
        if (changed == 0) {
            reasons.add("EVO reported completion but the workspace has no changes (task not implemented)");
        }
        if (acceptance == null) {
            reasons.add("candidate verification was not executed");
            return new Decision(new Comparison(false, reasons, Set.of(), Set.of(), Set.of(),
                    Set.of(), Set.of(), Set.of(), Set.of(), Set.of()), changed);
        }
        List<String> problems = acceptance.validationProblems();
        if (!problems.isEmpty()) {
            reasons.add("candidate evidence is incomplete: " + String.join("; ", problems));
        }
        Set<String> newFailures = new TreeSet<>();
        Set<String> newErrors = new TreeSet<>();
        for (Map.Entry<String, BuildTestEvidence.TestOutcome> entry
                : acceptance.getOutcomes().entrySet()) {
            if (entry.getValue() == BuildTestEvidence.TestOutcome.FAILURE) {
                newFailures.add(entry.getKey());
            } else if (entry.getValue() == BuildTestEvidence.TestOutcome.ERROR) {
                newErrors.add(entry.getKey());
            }
        }
        if (!newFailures.isEmpty()) {
            reasons.add("new test failures: " + newFailures);
        }
        if (!newErrors.isEmpty()) {
            reasons.add("new test errors: " + newErrors);
        }
        Comparison comparison = new Comparison(reasons.isEmpty(), reasons, newFailures, newErrors,
                Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
        return new Decision(comparison, changed);
    }

    /**
     * Evaluates acceptance for the modified workspace.
     */
    public static Decision evaluate(BuildTestEvidence baseline, BuildTestEvidence acceptance,
                                    List<String> changedPaths) {
        Set<String> known = baseline == null
                ? Set.of()
                : baseline.getFailingTests();
        return evaluate(baseline, acceptance, changedPaths, known);
    }

    /**
     * Evaluates acceptance against a baseline and explicit known failures.
     */
    public static Decision evaluate(BuildTestEvidence baseline, BuildTestEvidence acceptance,
                                    List<String> changedPaths,
                                    Set<String> knownFailures) {
        Map<String, String> reference = new LinkedHashMap<>();
        if (baseline != null && baseline.getOutcomes() != null
                && !baseline.getOutcomes().isEmpty()) {
            for (Map.Entry<String, BuildTestEvidence.TestOutcome> entry
                    : baseline.getOutcomes().entrySet()) {
                reference.put(entry.getKey(), entry.getValue().name());
            }
        } else {
            Set<String> known = knownFailures == null ? Set.of() : knownFailures;
            for (String id : known) {
                if (id != null && !id.isBlank()) {
                    reference.put(id, BuildTestEvidence.TestOutcome.FAILURE.name());
                }
            }
        }
        int changed = changedPaths == null ? 0 : changedPaths.size();
        List<String> reasons = new ArrayList<>();
        if (changed == 0) {
            reasons.add("EVO reported completion but the workspace has no changes (task not implemented)");
        }
        if (baseline == null) {
            reasons.add("baseline evidence is missing");
        } else {
            if (baseline.isUnknown()) {
                reasons.add("baseline verification did not complete (status "
                        + baseline.getStatus() + ")");
            }
            if (!baseline.areTestsExecuted()) {
                reasons.add("baseline tests were not executed (unknown baseline)");
            }
        }
        Comparison comparison;
        if (reference.isEmpty()) {
            Decision decision = evaluateOutcomesWithoutReferenceFailure(reference, acceptance,
                    changedPaths);
            List<String> merged = new ArrayList<>(reasons);
            merged.addAll(decision.getReasons());
            return new Decision(copyWithReasons(decision.getComparison(), merged), changed);
        }
        comparison = compareOutcomes(reference, acceptance);
        reasons.addAll(comparison.getReasons());
        return new Decision(copyWithReasons(comparison, reasons), changed);
    }

    private static Comparison copyWithReasons(Comparison base, List<String> reasons) {
        return new Comparison(reasons.isEmpty(), reasons, base.getNewFailures(),
                base.getNewErrors(), base.getRegressions(), base.getResolved(),
                base.getNotExecuted(), base.getNewTests(), base.getExistingFailures(),
                base.getExistingErrors());
    }

    private static BuildTestEvidence.TestOutcome parseOutcome(String value) {
        if (value == null || value.isBlank()) {
            return BuildTestEvidence.TestOutcome.FAILURE;
        }
        try {
            return BuildTestEvidence.TestOutcome.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return BuildTestEvidence.TestOutcome.FAILURE;
        }
    }
}
