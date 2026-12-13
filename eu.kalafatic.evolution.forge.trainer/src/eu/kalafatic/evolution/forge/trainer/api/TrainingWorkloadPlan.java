package eu.kalafatic.evolution.forge.trainer.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable workload plan for one training phase. Single authority for batch-count and
 * optimizer-step accounting so the orchestrator's workload report and the trainers'
 * executed step counts always agree.
 *
 * <p>The authoritative optimizer-step formula is {@code ceil(acceptedSamples / (microBatch *
 * accumulation))}; this is mathematically identical to the trainer loop's
 * {@code ceil(ceil(N/microBatch)/accumulation)} (ceiling identity), so the plan and the
 * executed step count can never diverge except for explicitly recorded skips and
 * early termination (cancelled / failed steps).</p>
 */
public final class TrainingWorkloadPlan {

    /** Total samples supplied for training (before any filtering). */
    public final int totalSamples;
    /** Samples that contribute at least one valid loss position. */
    public final int acceptedSamples;
    /** Samples with zero valid loss positions (never silently discarded; reported). */
    public final int rejectedSamples;
    /** Samples held out for validation (provided separately by the orchestrator). */
    public final int validationSamples;

    public final int microBatchSize;
    public final int accumulationSteps;
    /** microBatchSize * accumulationSteps. */
    public final int effectiveBatchSize;
    public final int epochs;

    /** Micro-batches per epoch: ceil(acceptedSamples / microBatchSize). */
    public final int batchesPerEpoch;
    /** Optimizer steps per epoch: ceil(acceptedSamples / effectiveBatchSize). */
    public final int optimizerStepsPerEpoch;
    /** Total optimizer steps across all epochs. */
    public final int totalOptimizerSteps;

    /** Sum of valid loss positions over all training samples (one epoch). */
    public final long validTokensPerEpoch;
    /** validTokensPerEpoch * epochs. */
    public final long totalValidTokens;
    /** Sum of input token positions (actual, unpadded) across training samples, one epoch. */
    public final long tokenPositionsPerEpoch;
    /** Estimated padded token positions (padding added by intra-batch length alignment). */
    public final long paddedTokenPositionsPerEpoch;

    /** Maximum sequence length across all training samples. */
    public final int maxSeqLen;

    public TrainingWorkloadPlan(int totalSamples, int acceptedSamples, int rejectedSamples,
                                int validationSamples, int microBatchSize, int accumulationSteps,
                                int epochs, int batchesPerEpoch, int optimizerStepsPerEpoch,
                                int totalOptimizerSteps, long validTokensPerEpoch, long totalValidTokens,
                                long tokenPositionsPerEpoch, long paddedTokenPositionsPerEpoch, int maxSeqLen) {
        this.totalSamples = totalSamples;
        this.acceptedSamples = acceptedSamples;
        this.rejectedSamples = rejectedSamples;
        this.validationSamples = validationSamples;
        this.microBatchSize = microBatchSize;
        this.accumulationSteps = accumulationSteps;
        this.effectiveBatchSize = microBatchSize * accumulationSteps;
        this.epochs = epochs;
        this.batchesPerEpoch = batchesPerEpoch;
        this.optimizerStepsPerEpoch = optimizerStepsPerEpoch;
        this.totalOptimizerSteps = totalOptimizerSteps;
        this.validTokensPerEpoch = validTokensPerEpoch;
        this.totalValidTokens = totalValidTokens;
        this.tokenPositionsPerEpoch = tokenPositionsPerEpoch;
        this.paddedTokenPositionsPerEpoch = paddedTokenPositionsPerEpoch;
        this.maxSeqLen = maxSeqLen;
    }

    /**
     * Absolute optimizer-step horizon for a streaming (measured, not precomputed) phase.
     *
     * <p>Streaming sources cannot report an up-front horizon, so the horizon is calibrated
     * after the first executed epoch. The result is ABSOLUTE: it includes the steps already
     * performed (including steps restored from a checkpoint) plus the steps still to be
     * executed in the remaining epochs. This is the only correct input for a cosine schedule
     * whose progress term is {@code step / horizon}: using a relative horizon after a resume
     * makes {@code step > horizon} immediately, which pins the LR to its floor.</p>
     *
     * @param stepsDoneSoFar  absolute optimizer steps completed after the first executed epoch
     * @param stepsPerEpoch   optimizer steps observed in that first executed epoch
     * @param epochsRemaining number of epochs still to execute after that first epoch
     * @return absolute total optimizer steps for the whole phase
     */
    public static int streamingAbsoluteHorizon(int stepsDoneSoFar, int stepsPerEpoch, int epochsRemaining) {
        int done = Math.max(0, stepsDoneSoFar);
        int perEpoch = Math.max(0, stepsPerEpoch);
        int remaining = Math.max(0, epochsRemaining);
        long horizon = (long) done + (long) perEpoch * remaining;
        return horizon > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) horizon;
    }

    @Override
    public String toString() {
        return String.format(
                "TrainingWorkloadPlan[samples=%d (accepted=%d, rejected=%d, val=%d), seqLen=%d, "
                        + "microBatch=%d, accumulation=%d, effectiveBatch=%d, epochs=%d, "
                        + "batches/epoch=%d, steps/epoch=%d, totalSteps=%d, validTokens/epoch=%d, "
                        + "paddedPositions/epoch=%d]",
                totalSamples, acceptedSamples, rejectedSamples, validationSamples, maxSeqLen,
                microBatchSize, accumulationSteps, effectiveBatchSize, epochs,
                batchesPerEpoch, optimizerStepsPerEpoch, totalOptimizerSteps,
                validTokensPerEpoch, paddedTokenPositionsPerEpoch);
    }
}
