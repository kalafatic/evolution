package eu.kalafatic.evolution.forge.controller.service.impl;

import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingFailureClass;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingFailureClassifier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded, resource-aware successive-halving orchestrator for autonomous multi-candidate
 * optimization.
 *
 * <p>Stage A screens every candidate with a small, comparable budget; clearly divergent or
 * invalid candidates are eliminated. Stage B promotes the strongest survivors. Stage C
 * refines the promoted candidates with a larger budget. Stage D selects the best by
 * validation quality (falling back to training loss only when validation is unavailable).
 *
 * <p>The orchestrator is pure and deterministic: it drives training through the
 * {@link CandidateRunner} seam, so the same logic is exercised by the real GPU/CPU trainers
 * and by fast unit tests with mock runners.</p>
 */
public final class SuccessiveHalvingSearch {

    /** Search stage being requested from the runner. */
    public enum StageType { SCREEN, REFINE }

    /** Signals that the search cannot safely continue (e.g. JVM heap pressure). */
    public static final class SearchInterruptedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public final CandidateConfig candidate;
        public final TrainingFailureClass failureClass;

        public SearchInterruptedException(String message, CandidateConfig candidate,
                                          TrainingFailureClass failureClass) {
            super(message);
            this.candidate = candidate;
            this.failureClass = failureClass == null
                    ? TrainingFailureClass.RESOURCE_UNAVAILABLE : failureClass;
        }
    }

    /** Runs one candidate for {@code epochs} epochs and reports its metrics. */
    public interface CandidateRunner {
        CandidateMetrics run(CandidateConfig config, int epochs);

        /**
         * Stage-aware entry point used by the search. Existing runners only implement
         * {@link #run(CandidateConfig, int)} and remain compatible via this default.
         * Durable-recovery runners override this to reuse completed stages without
         * re-executing training.
         */
        default CandidateMetrics runStage(CandidateConfig config, StageType stage, int epochs) {
            return run(config, epochs);
        }
    }

    /** Per-run metrics used for ranking, elimination and accounting. */
    public static final class CandidateMetrics {
        public final double trainLoss;
        public final double valLoss;
        public final int epochs;
        public final long steps;
        public final long tokens;
        public final boolean diverged;
        public final boolean overfit;
        public final String stopReason;
        /** Wall-clock duration of this candidate's training run (0 when not measured). */
        public final long durationMs;
        /** Authoritative outcome classification (never null for runner-produced metrics). */
        public final TrainingFailureClass failureClass;
        /** False when admission failed before any training step was executed. */
        public final boolean started;

        public CandidateMetrics(double trainLoss, double valLoss, int epochs, long steps,
                                long tokens, boolean diverged, boolean overfit, String stopReason) {
            this(trainLoss, valLoss, epochs, steps, tokens, diverged, overfit, stopReason, 0L);
        }

        public CandidateMetrics(double trainLoss, double valLoss, int epochs, long steps,
                                long tokens, boolean diverged, boolean overfit, String stopReason,
                                long durationMs) {
            this(trainLoss, valLoss, epochs, steps, tokens, diverged, overfit, stopReason,
                    durationMs, legacyClassification(trainLoss, valLoss, diverged), true);
        }

        public CandidateMetrics(double trainLoss, double valLoss, int epochs, long steps,
                                long tokens, boolean diverged, boolean overfit, String stopReason,
                                long durationMs, TrainingFailureClass failureClass, boolean started) {
            this.trainLoss = trainLoss;
            this.valLoss = valLoss;
            this.epochs = epochs;
            this.steps = steps;
            this.tokens = tokens;
            this.diverged = diverged;
            this.overfit = overfit;
            this.stopReason = stopReason;
            this.durationMs = durationMs;
            this.started = started;
            this.failureClass = failureClass != null ? failureClass
                    : legacyClassification(trainLoss, valLoss, diverged);
        }

        private static TrainingFailureClass legacyClassification(double trainLoss, double valLoss,
                                                                 boolean diverged) {
            if (diverged) return TrainingFailureClass.NUMERICAL_DIVERGENCE;
            double criterion = Double.isFinite(valLoss) ? valLoss : trainLoss;
            return Double.isFinite(criterion) ? TrainingFailureClass.SUCCESS
                    : TrainingFailureClass.TRAINING_FAILED;
        }

        /** Ranking criterion: validation loss when finite, otherwise training loss. */
        public double criterion() {
            return Double.isFinite(valLoss) ? valLoss : trainLoss;
        }

        public boolean usable() {
            return started && !diverged && failureClass == TrainingFailureClass.SUCCESS
                    && Double.isFinite(criterion());
        }
    }

    /** One stage of the search, for auditability. */
    public static final class Stage {
        public final String name;
        public final Map<String, Double> criteria = new LinkedHashMap<>();
        public final Map<String, TrainingFailureClass> classifications = new LinkedHashMap<>();

        Stage(String name) {
            this.name = name;
        }
    }

    /** Final result: the selected candidate and the full stage history. */
    public static final class SearchResult {
        public final CandidateConfig winner;
        public final CandidateMetrics winnerMetrics;
        public final List<Stage> stages;
        public final String reason;
        /** Last observed classification per candidate signature (screen or refinement). */
        public final Map<String, TrainingFailureClass> classifications;
        /** True when no candidate in any stage started training (all resource-blocked). */
        public final boolean notStarted;
        /** True when a runner aborted the search for a transient resource limitation. */
        public final boolean interrupted;

        SearchResult(CandidateConfig winner, CandidateMetrics winnerMetrics, List<Stage> stages,
                     String reason, Map<String, TrainingFailureClass> classifications,
                     boolean notStarted) {
            this(winner, winnerMetrics, stages, reason, classifications, notStarted, false);
        }

        SearchResult(CandidateConfig winner, CandidateMetrics winnerMetrics, List<Stage> stages,
                     String reason, Map<String, TrainingFailureClass> classifications,
                     boolean notStarted, boolean interrupted) {
            this.winner = winner;
            this.winnerMetrics = winnerMetrics;
            this.stages = stages;
            this.reason = reason;
            this.classifications = classifications == null ? Map.of()
                    : Map.copyOf(classifications);
            this.notStarted = notStarted;
            this.interrupted = interrupted;
        }

        public boolean allResourceBlocked() {
            if (classifications.isEmpty()) return false;
            for (TrainingFailureClass c : classifications.values()) {
                if (c == null || !c.isResourceBlocked()) return false;
            }
            return true;
        }

        public TrainingFailureClass dominantFailureClass() {
            Map<TrainingFailureClass, Integer> counts = new LinkedHashMap<>();
            for (TrainingFailureClass c : classifications.values()) {
                if (c != null) counts.merge(c, 1, Integer::sum);
            }
            TrainingFailureClass best = TrainingFailureClass.TRAINING_FAILED;
            int bestCount = -1;
            for (Map.Entry<TrainingFailureClass, Integer> e : counts.entrySet()) {
                if (e.getValue() > bestCount) {
                    best = e.getKey();
                    bestCount = e.getValue();
                }
            }
            return best;
        }

        public String classificationSummary() {
            StringBuilder sb = new StringBuilder();
            boolean first = true;
            for (Map.Entry<String, TrainingFailureClass> e : classifications.entrySet()) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }
    }

    private final int screenEpochs;
    private final int refineEpochs;
    private final int promoteCount;

    public SuccessiveHalvingSearch(int screenEpochs, int refineEpochs, int promoteCount) {
        this.screenEpochs = Math.max(1, screenEpochs);
        this.refineEpochs = Math.max(1, refineEpochs);
        this.promoteCount = Math.max(1, promoteCount);
    }

    public SearchResult search(List<CandidateConfig> candidates, CandidateRunner runner) {
        List<Stage> stages = new ArrayList<>();
        Map<String, TrainingFailureClass> classifications = new LinkedHashMap<>();
        if (candidates == null || candidates.isEmpty()) {
            return new SearchResult(null, null, stages, "no candidates", classifications, true);
        }

        // Stage A — screening.
        Stage screenStage = new Stage("SCREEN");
        Map<CandidateConfig, CandidateMetrics> screen = new LinkedHashMap<>();
        for (CandidateConfig c : candidates) {
            CandidateMetrics m;
            try {
                m = runner.runStage(c, StageType.SCREEN, screenEpochs);
            } catch (SearchInterruptedException interrupted) {
                screenStage.classifications.put(c.signature(), interrupted.failureClass);
                classifications.put(c.signature(), interrupted.failureClass);
                stages.add(screenStage);
                return new SearchResult(null, null, stages,
                        "search interrupted during screening: " + interrupted.getMessage(),
                        classifications, false, true);
            }
            screen.put(c, m);
            screenStage.criteria.put(c.signature(), m == null ? Double.NaN : m.criterion());
            screenStage.classifications.put(c.signature(), classificationOf(m));
            classifications.put(c.signature(), classificationOf(m));
        }
        stages.add(screenStage);

        // Eliminate diverged / invalid / unstarted resource-blocked candidates.
        List<CandidateConfig> survivors = new ArrayList<>();
        for (CandidateConfig c : candidates) {
            CandidateMetrics m = screen.get(c);
            if (m != null && m.usable()) {
                survivors.add(c);
            }
        }
        if (survivors.isEmpty()) {
            boolean notStarted = true;
            for (CandidateMetrics m : screen.values()) {
                if (m != null && m.started) notStarted = false;
            }
            return new SearchResult(null, null, stages,
                    "all candidates failed during screening: " + summarize(classifications),
                    classifications, notStarted);
        }
        survivors.sort(Comparator.comparingDouble(c -> screen.get(c).criterion()));

        // Stage B — promotion.
        int promote = Math.min(promoteCount, survivors.size());
        List<CandidateConfig> promoted = new ArrayList<>(survivors.subList(0, promote));
        Stage promoteStage = new Stage("PROMOTE");
        for (CandidateConfig c : promoted) {
            promoteStage.criteria.put(c.signature(), screen.get(c).criterion());
            promoteStage.classifications.put(c.signature(), classificationOf(screen.get(c)));
        }
        stages.add(promoteStage);

        // Stage C — refinement.
        Stage refineStage = new Stage("REFINE");
        Map<CandidateConfig, CandidateMetrics> refine = new LinkedHashMap<>();
        for (CandidateConfig c : promoted) {
            CandidateMetrics m;
            try {
                m = runner.runStage(c, StageType.REFINE, refineEpochs);
            } catch (SearchInterruptedException interrupted) {
                refineStage.classifications.put(c.signature(), interrupted.failureClass);
                classifications.put(c.signature(), interrupted.failureClass);
                stages.add(refineStage);
                return new SearchResult(null, null, stages,
                        "search interrupted during refinement: " + interrupted.getMessage(),
                        classifications, false, true);
            }
            refine.put(c, m);
            refineStage.criteria.put(c.signature(), m == null ? Double.NaN : m.criterion());
            refineStage.classifications.put(c.signature(), classificationOf(m));
            classifications.put(c.signature(), classificationOf(m));
        }
        stages.add(refineStage);

        // Stage D — final selection by validation (fallback train) quality.
        CandidateConfig winner = null;
        CandidateMetrics winnerMetrics = null;
        double best = Double.POSITIVE_INFINITY;
        for (CandidateConfig c : promoted) {
            CandidateMetrics m = refine.get(c);
            if (m != null && m.usable() && m.criterion() < best) {
                best = m.criterion();
                winner = c;
                winnerMetrics = m;
            }
        }
        if (winner == null) {
            return new SearchResult(null, null, stages,
                    "no promoted candidate produced a usable refined result: " + summarize(classifications),
                    classifications, false);
        }
        return new SearchResult(winner, winnerMetrics, stages,
                "selected candidate with best validation criterion " + String.format("%.4f", best),
                classifications, false);
    }

    private static TrainingFailureClass classificationOf(CandidateMetrics m) {
        if (m == null) return TrainingFailureClass.TRAINING_FAILED;
        return m.failureClass != null ? m.failureClass : TrainingFailureClassifier.forStopReason(
                m.stopReason, m.diverged, m.started, false);
    }

    private static String summarize(Map<String, TrainingFailureClass> classifications) {
        Map<TrainingFailureClass, Integer> counts = new LinkedHashMap<>();
        for (TrainingFailureClass c : classifications.values()) {
            counts.merge(c, 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<TrainingFailureClass, Integer> e : counts.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getKey()).append('x').append(e.getValue());
        }
        return sb.toString();
    }
}
