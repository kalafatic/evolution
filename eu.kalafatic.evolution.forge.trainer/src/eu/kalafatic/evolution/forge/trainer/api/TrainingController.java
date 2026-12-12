package eu.kalafatic.evolution.forge.trainer.api;

/**
 * Shared, deterministic training-control decision logic used by both the CPU
 * {@code EvoLlmTrainer} and the GPU {@code GpuTrainingAdapter}, so the two backends make
 * identical control decisions for identical metric sequences.
 *
 * <p>Each completed epoch reports {@link #observe(int, double, double)} with its training
 * and validation loss. The controller returns an {@link Action} the caller acts upon. All
 * state (best loss, stagnation/overfit counters, LR multiplier, recovery count) lives
 * here, so it is pure, unit-testable, and never duplicated across backends.</p>
 */
public final class TrainingController {

    /** The decision the training loop must take for the reported epoch. */
    public enum Action {
        /** Keep training; no special handling. */
        CONTINUE,
        /** The loss improved; capture/refresh the best checkpoint. */
        IMPROVED,
        /** Loss stagnated; halve the learning rate and keep training. */
        REDUCE_LR,
        /** Loss diverged (spike); restore the best checkpoint and halve the learning rate. */
        RECOVER_DIVERGED,
        /** Validation loss rose while training loss fell; stop (overfitting). */
        STOP_OVERFIT,
        /** Loss stagnated with the learning rate at its floor; stop. */
        STOP_STAGNATED
    }

    private final double minDelta;
    private final double divergenceFactor;
    private final double overfitRatio;
    private final int stagnationPatience;
    private final int overfitPatience;
    private final float lrFloor;
    private final boolean adaptiveLrEnabled;
    private final boolean earlyStoppingEnabled;

    private double bestCriterion = Double.POSITIVE_INFINITY;
    private double bestValLoss = Double.POSITIVE_INFINITY;
    private double bestTrainLoss = Double.POSITIVE_INFINITY;
    private int stagnantEpochs = 0;
    private int overfitEpochs = 0;
    private float lrMultiplier = 1.0f;
    private int reducedLrCount = 0;
    private int recoveryCount = 0;
    private int bestEpoch = -1;
    private double bestLoss = Double.POSITIVE_INFINITY;
    private String lastReason = "";

    public TrainingController(double minDelta, double divergenceFactor, double overfitRatio,
                              int stagnationPatience, int overfitPatience, float lrFloor,
                              boolean adaptiveLrEnabled, boolean earlyStoppingEnabled) {
        this.minDelta = minDelta;
        this.divergenceFactor = divergenceFactor;
        this.overfitRatio = overfitRatio;
        this.stagnationPatience = stagnationPatience;
        this.overfitPatience = overfitPatience;
        this.lrFloor = lrFloor;
        this.adaptiveLrEnabled = adaptiveLrEnabled;
        this.earlyStoppingEnabled = earlyStoppingEnabled;
    }

    /** Default controller matching the production AUTO-mode policy. */
    public static TrainingController defaultAuto() {
        return new TrainingController(0.0005, 2.0, 0.10, 3, 2, 0.0625f, true, true);
    }

    /** Fixed-epoch controller (explicit presets): no early stop, no adaptive LR. */
    public static TrainingController fixed() {
        return new TrainingController(0.0005, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                3, Integer.MAX_VALUE, 0.0625f, false, false);
    }

    /**
     * Reports one completed epoch and returns the required action.
     *
     * @param epoch     1-based epoch number
     * @param trainLoss mean training loss for the epoch (nats/token)
     * @param valLoss   mean validation loss for the epoch, or {@link Double#NaN} if none
     */
    public Action observe(int epoch, double trainLoss, double valLoss) {
        double criterion = Double.isFinite(valLoss) ? valLoss : trainLoss;

        // 1. Divergence: a large spike vs the best-seen criterion.
        if (bestCriterion != Double.POSITIVE_INFINITY && criterion > bestCriterion * divergenceFactor) {
            recoveryCount++;
            lrMultiplier = Math.max(lrFloor, lrMultiplier * 0.5f);
            reducedLrCount++;
            stagnantEpochs = 0;
            lastReason = "divergence";
            return Action.RECOVER_DIVERGED;
        }

        // 2. Overfitting: validation rising above its best while training still falls.
        if (Double.isFinite(valLoss)) {
            bestValLoss = Math.min(bestValLoss, valLoss);
        }
        // "Still falling" must be measured against the PREVIOUS best train loss. Updating
        // bestTrainLoss first makes `trainLoss < bestTrainLoss - minDelta` unsatisfiable
        // (bestTrainLoss <= trainLoss by construction), so overfitting could never fire.
        boolean trainStillFalling = trainLoss < bestTrainLoss - minDelta;
        bestTrainLoss = Math.min(bestTrainLoss, trainLoss);
        boolean overfitting = Double.isFinite(valLoss) && bestValLoss > 0.0
                && valLoss > bestValLoss * (1.0 + overfitRatio)
                && trainStillFalling;
        overfitEpochs = overfitting ? overfitEpochs + 1 : 0;
        if (earlyStoppingEnabled && overfitEpochs >= overfitPatience) {
            lastReason = "overfitting";
            return Action.STOP_OVERFIT;
        }

        // 3. Improvement.
        if (criterion < bestCriterion - minDelta) {
            bestCriterion = criterion;
            bestLoss = criterion;
            bestEpoch = epoch;
            stagnantEpochs = 0;
            return Action.IMPROVED;
        }
        stagnantEpochs++;

        // 4. Stagnation: adaptive LR, then stop at the LR floor.
        if (earlyStoppingEnabled && stagnantEpochs >= stagnationPatience) {
            if (adaptiveLrEnabled && lrMultiplier > lrFloor) {
                lrMultiplier = Math.max(lrFloor, lrMultiplier * 0.5f);
                reducedLrCount++;
                stagnantEpochs = 0;
                lastReason = "reduce-lr";
                return Action.REDUCE_LR;
            }
            lastReason = "stagnated";
            return Action.STOP_STAGNATED;
        }
        return Action.CONTINUE;
    }

    public float getLrMultiplier() { return lrMultiplier; }
    public int getBestEpoch() { return bestEpoch; }
    public double getBestLoss() { return bestLoss; }
    public int getReducedLrCount() { return reducedLrCount; }
    public int getRecoveryCount() { return recoveryCount; }
    public String getLastReason() { return lastReason; }
    public double getBestValLoss() { return bestValLoss; }
    public double getBestTrainLoss() { return bestTrainLoss; }
    public int getStagnantEpochs() { return stagnantEpochs; }
    public int getOverfitEpochs() { return overfitEpochs; }
    public double getBestCriterion() { return bestCriterion; }

    /**
     * Restores the controller's accumulated decision state (for checkpoint resume). This
     * is the complement of the per-field getters used to capture a checkpoint.
     */
    public void restoreState(double bestCriterion, double bestValLoss, double bestTrainLoss,
                             int stagnantEpochs, int overfitEpochs, float lrMultiplier,
                             int reducedLrCount, int recoveryCount, int bestEpoch, double bestLoss) {
        this.bestCriterion = bestCriterion;
        this.bestValLoss = bestValLoss;
        this.bestTrainLoss = bestTrainLoss;
        this.stagnantEpochs = stagnantEpochs;
        this.overfitEpochs = overfitEpochs;
        this.lrMultiplier = lrMultiplier;
        this.reducedLrCount = reducedLrCount;
        this.recoveryCount = recoveryCount;
        this.bestEpoch = bestEpoch;
        this.bestLoss = bestLoss;
    }
}
