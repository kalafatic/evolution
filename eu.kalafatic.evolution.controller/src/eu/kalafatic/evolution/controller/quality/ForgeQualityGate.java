package eu.kalafatic.evolution.controller.quality;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Staged quality gate for a trained Forge model.
 *
 * <p>The previous gate collapsed several very different questions into one PASS string:
 * "training finished", "the loss beat a baseline", "the output was not empty/garbage" and
 * "the model is good enough to publish". A model could therefore be registered as the
 * production {@code evo} model while generating incoherent text, because a structural
 * check was the only generation evidence required.</p>
 *
 * <p>This gate keeps the stages separate and makes publication a distinct decision:</p>
 *
 * <ol>
 *   <li>{@link State#TRAINING_COMPLETED} — the training pipeline ran and produced finite
 *       metrics.</li>
 *   <li>{@link State#NUMERIC_VALIDATION_PASSED} — the final loss beats the empirical unigram
 *       baseline (numerical optimisation only).</li>
 *   <li>{@link State#GENERATION_INTEGRITY_PASSED} — generation ran and produced structurally
 *       valid text (non-empty, no control characters, no degenerate repetition).</li>
 *   <li>{@link State#SEMANTIC_QUALITY_VERIFIED} — an independent evaluator verified actual
 *       language quality against held-out references.</li>
 *   <li>{@link State#PUBLICATION_APPROVED} — every preceding stage passed, therefore the
 *       model may replace the production alias.</li>
 *   <li>{@link State#QUALITY_NOT_VERIFIED} — training/numerical/integrity passed but semantic
 *       quality was not established. The artifact stays an unaccepted candidate.</li>
 * </ol>
 *
 * <p>Semantic verification is a hard requirement: without it, {@code isPublicationApproved()}
 * is always {@code false}.</p>
 */
public final class ForgeQualityGate {

    /** Individual quality stages. */
    public enum State {
        TRAINING_COMPLETED,
        NUMERIC_VALIDATION_PASSED,
        CHECKPOINT_RESTORE_VERIFIED,
        EXPORT_RELOAD_PARITY_VERIFIED,
        GENERATION_INTEGRITY_PASSED,
        SEMANTIC_QUALITY_VERIFIED,
        CONTEXTUAL_QUALITY_VERIFIED,
        PUBLICATION_APPROVED,
        QUALITY_NOT_VERIFIED
    }

    /** Overall verdict. */
    public enum Verdict {
        /** All stages including semantic verification passed. */
        PASS,
        /** Training/numerical/integrity passed, semantic quality not established. */
        QUALITY_NOT_VERIFIED,
        /** A required stage definitively failed. */
        FAILED,
        /** Validation could not be completed (e.g. registration/query error, non-finite loss). */
        ERROR,
        /** Generation validation was never reached. */
        NOT_VALIDATED
    }

    private final Set<State> states;
    private final Verdict verdict;
    private final List<String> reasons;

    private ForgeQualityGate(Set<State> states, Verdict verdict, List<String> reasons) {
        this.states = Collections.unmodifiableSet(states);
        this.verdict = verdict;
        this.reasons = Collections.unmodifiableList(reasons);
    }

    public boolean isPublicationApproved() {
        return verdict == Verdict.PASS && states.contains(State.PUBLICATION_APPROVED);
    }

    /**
     * True when semantic evidence exists and demonstrates a failure (as opposed to missing
     * evidence, which yields {@link Verdict#QUALITY_NOT_VERIFIED}).
     */
    public boolean isQualityFailed() {
        return verdict == Verdict.FAILED;
    }

    /**
     * Human/telemetry label for the semantic stage: VERIFIED, FAILED (demonstrated semantic
     * failure), or NOT_VERIFIED (missing/insufficient evidence). Avoids reporting a failed
     * semantic gate as "NOT_VERIFIED".
     */
    public String summaryLabel() {
        if (passed(State.SEMANTIC_QUALITY_VERIFIED)) {
            return "VERIFIED";
        }
        return isQualityFailed() ? "FAILED" : "NOT_VERIFIED";
    }

    /**
     * Normalised final quality status required by the publication contract:
     * QUALITY_VERIFIED, QUALITY_FAILED or QUALITY_NOT_VERIFIED. Missing evidence is never
     * upgraded to verified.
     */
    public String qualityStatus() {
        if (isPublicationApproved()) {
            return "QUALITY_VERIFIED";
        }
        if (verdict == Verdict.FAILED) {
            return "QUALITY_FAILED";
        }
        return "QUALITY_NOT_VERIFIED";
    }

    public Verdict getVerdict() {
        return verdict;
    }

    public Set<State> getStates() {
        return states;
    }

    public List<String> getReasons() {
        return reasons;
    }

    public boolean passed(State state) {
        return states.contains(state);
    }

    /** One line per stage, for logs and the training report. */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("verdict=").append(verdict);
        for (State s : State.values()) {
            sb.append(" | ").append(s).append('=').append(states.contains(s) ? "YES" : "NO");
        }
        if (!reasons.isEmpty()) {
            sb.append(" | reasons=").append(String.join("; ", reasons));
        }
        return sb.toString();
    }

    /**
     * Evaluates the gate from the independently measured stage inputs.
     *
     * @param trainingCompleted true when training ran and produced finite metrics
     * @param numericalPass     true when final loss beat the unigram/uniform baseline
     * @param generationIntegrityPassed true when generated text passed the structural check;
     *                          {@code null} when generation validation never ran
     * @param semanticReport    independent semantic evaluation, or {@code null}/{@code NOT_VERIFIED}
     *                          when no reliable verification exists
     */
    public static ForgeQualityGate evaluate(boolean trainingCompleted,
                                            boolean numericalPass,
                                            Boolean generationIntegrityPassed,
                                            SemanticQualityEvaluator.Report semanticReport) {
        return evaluateSet(trainingCompleted, numericalPass, generationIntegrityPassed,
                semanticReport == null ? null : singleCase(semanticReport));
    }

    /** Wraps a single evaluation as a one-case set (used by the single-report overload). */
    private static SemanticQualityEvaluator.SetReport singleCase(SemanticQualityEvaluator.Report report) {
        return new SemanticQualityEvaluator.SetReport(java.util.Collections.singletonList(report),
                report.status, report.reasons);
    }

    /**
     * Gate evaluation from a multi-case semantic verification (the normal production path:
     * several held-out continuations must be verified, not one).
     */
    public static ForgeQualityGate evaluateSet(boolean trainingCompleted,
                                               boolean numericalPass,
                                               Boolean generationIntegrityPassed,
                                               SemanticQualityEvaluator.SetReport semanticSet) {
        // Legacy signature: checkpoint/export/contextual evidence is not supplied, so a
        // publication approval can never result from this overload (missing evidence).
        return evaluateFull(trainingCompleted, numericalPass, null, null,
                generationIntegrityPassed, semanticSet, null);
    }

    /**
     * Full production gate evaluation (Phase H). Every condition is independent; missing
     * evidence (null / unverified) yields QUALITY_NOT_VERIFIED and never publication approval.
     */
    public static ForgeQualityGate evaluateFull(boolean trainingCompleted,
                                                boolean numericalPass,
                                                Boolean checkpointRestoreVerified,
                                                Boolean exportReloadParityVerified,
                                                Boolean generationIntegrityPassed,
                                                SemanticQualityEvaluator.SetReport semanticSet,
                                                Boolean contextualQualityVerified) {
        EnumSet<State> states = EnumSet.noneOf(State.class);
        List<String> reasons = new ArrayList<>();

        if (!trainingCompleted) {
            reasons.add("training did not complete with finite metrics");
            return new ForgeQualityGate(states, Verdict.ERROR, reasons);
        }
        states.add(State.TRAINING_COMPLETED);

        boolean failed = false;
        if (!numericalPass) {
            failed = true;
            reasons.add("numerical validation failed: final loss did not beat the baseline");
        } else {
            states.add(State.NUMERIC_VALIDATION_PASSED);
        }

        boolean missing = false;
        // Export/reload parity
        if (exportReloadParityVerified == null) {
            missing = true;
            reasons.add("export/reload parity was not verified");
        } else if (exportReloadParityVerified) {
            states.add(State.EXPORT_RELOAD_PARITY_VERIFIED);
        } else {
            failed = true;
            reasons.add("export/reload parity verification failed");
        }
        // Checkpoint restore verification
        if (checkpointRestoreVerified == null) {
            missing = true;
            reasons.add("checkpoint restore was not verified");
        } else if (checkpointRestoreVerified) {
            states.add(State.CHECKPOINT_RESTORE_VERIFIED);
        } else {
            failed = true;
            reasons.add("checkpoint restore verification failed");
        }
        // Generation integrity
        if (generationIntegrityPassed == null) {
            missing = true;
            reasons.add("generation validation was not performed");
        } else if (generationIntegrityPassed) {
            states.add(State.GENERATION_INTEGRITY_PASSED);
        } else {
            failed = true;
            reasons.add("generation integrity validation failed (empty/invalid/degenerate output)");
        }
        // Semantic quality
        boolean semanticVerified = semanticSet != null
                && semanticSet.status == SemanticQualityEvaluator.Status.VERIFIED;
        if (semanticVerified) {
            states.add(State.SEMANTIC_QUALITY_VERIFIED);
        } else if (semanticSet != null && semanticSet.status == SemanticQualityEvaluator.Status.FAILED) {
            failed = true;
            reasons.add("semantic quality failed: " + String.join("; ", semanticSet.reasons));
        } else {
            missing = true;
            reasons.add("semantic quality was not verified against held-out references");
        }
        // Contextual quality
        if (contextualQualityVerified == null) {
            missing = true;
            reasons.add("contextual quality was not verified");
        } else if (contextualQualityVerified) {
            states.add(State.CONTEXTUAL_QUALITY_VERIFIED);
        } else {
            failed = true;
            reasons.add("contextual quality verification failed");
        }

        Verdict verdict;
        if (failed) {
            verdict = Verdict.FAILED;
        } else if (generationIntegrityPassed == null) {
            verdict = Verdict.NOT_VALIDATED;
            states.add(State.QUALITY_NOT_VERIFIED);
        } else if (missing) {
            verdict = Verdict.QUALITY_NOT_VERIFIED;
            states.add(State.QUALITY_NOT_VERIFIED);
        } else {
            verdict = Verdict.PASS;
            states.add(State.PUBLICATION_APPROVED);
        }
        return new ForgeQualityGate(states, verdict, reasons);
    }
}
