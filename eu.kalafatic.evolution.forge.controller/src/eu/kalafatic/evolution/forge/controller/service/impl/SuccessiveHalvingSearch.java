package eu.kalafatic.evolution.forge.controller.service.impl;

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

    /** Runs one candidate for {@code epochs} epochs and reports its metrics. */
    public interface CandidateRunner {
        CandidateMetrics run(CandidateConfig config, int epochs);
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

        public CandidateMetrics(double trainLoss, double valLoss, int epochs, long steps,
                                long tokens, boolean diverged, boolean overfit, String stopReason) {
            this(trainLoss, valLoss, epochs, steps, tokens, diverged, overfit, stopReason, 0L);
        }

        public CandidateMetrics(double trainLoss, double valLoss, int epochs, long steps,
                                long tokens, boolean diverged, boolean overfit, String stopReason,
                                long durationMs) {
            this.trainLoss = trainLoss;
            this.valLoss = valLoss;
            this.epochs = epochs;
            this.steps = steps;
            this.tokens = tokens;
            this.diverged = diverged;
            this.overfit = overfit;
            this.stopReason = stopReason;
            this.durationMs = durationMs;
        }

        /** Ranking criterion: validation loss when finite, otherwise training loss. */
        public double criterion() {
            return Double.isFinite(valLoss) ? valLoss : trainLoss;
        }

        public boolean usable() {
            return !diverged && Double.isFinite(criterion());
        }
    }

    /** One stage of the search, for auditability. */
    public static final class Stage {
        public final String name;
        public final Map<String, Double> criteria = new LinkedHashMap<>();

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

        SearchResult(CandidateConfig winner, CandidateMetrics winnerMetrics, List<Stage> stages, String reason) {
            this.winner = winner;
            this.winnerMetrics = winnerMetrics;
            this.stages = stages;
            this.reason = reason;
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
        if (candidates == null || candidates.isEmpty()) {
            return new SearchResult(null, null, stages, "no candidates");
        }

        // Stage A — screening.
        Stage screenStage = new Stage("SCREEN");
        Map<CandidateConfig, CandidateMetrics> screen = new LinkedHashMap<>();
        for (CandidateConfig c : candidates) {
            CandidateMetrics m = runner.run(c, screenEpochs);
            screen.put(c, m);
            screenStage.criteria.put(c.signature(), m == null ? Double.NaN : m.criterion());
        }
        stages.add(screenStage);

        // Eliminate diverged / invalid candidates.
        List<CandidateConfig> survivors = new ArrayList<>();
        for (CandidateConfig c : candidates) {
            CandidateMetrics m = screen.get(c);
            if (m != null && m.usable()) {
                survivors.add(c);
            }
        }
        if (survivors.isEmpty()) {
            return new SearchResult(null, null, stages, "all candidates diverged or failed during screening");
        }
        survivors.sort(Comparator.comparingDouble(c -> screen.get(c).criterion()));

        // Stage B — promotion.
        int promote = Math.min(promoteCount, survivors.size());
        List<CandidateConfig> promoted = new ArrayList<>(survivors.subList(0, promote));
        Stage promoteStage = new Stage("PROMOTE");
        for (CandidateConfig c : promoted) {
            promoteStage.criteria.put(c.signature(), screen.get(c).criterion());
        }
        stages.add(promoteStage);

        // Stage C — refinement.
        Stage refineStage = new Stage("REFINE");
        Map<CandidateConfig, CandidateMetrics> refine = new LinkedHashMap<>();
        for (CandidateConfig c : promoted) {
            CandidateMetrics m = runner.run(c, refineEpochs);
            refine.put(c, m);
            refineStage.criteria.put(c.signature(), m == null ? Double.NaN : m.criterion());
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
            return new SearchResult(null, null, stages, "no promoted candidate produced a usable refined result");
        }
        return new SearchResult(winner, winnerMetrics, stages,
                "selected candidate with best validation criterion " + String.format("%.4f", best));
    }
}
