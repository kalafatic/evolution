package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlanner;

/**
 * Verifies the authoritative workload planner: exact batch/optimizer-step counts,
 * incomplete final batches, rejected (zero-loss) samples, and gradient accumulation —
 * the single source of truth shared by the orchestrator and the trainers.
 */
public class TrainingWorkloadPlannerTest {

    private static TrainingSample sample(int len, boolean valid) {
        int[] input = new int[len];
        int[] labels = new int[len];
        boolean[] mask = new boolean[len];
        float[] att = new float[len];
        for (int i = 0; i < len; i++) {
            input[i] = i % 100;
            labels[i] = (i + 1 < len) ? input[i + 1] : input[i];
            mask[i] = valid && (i + 1 < len); // last position always masked (next-token)
            att[i] = 1.0f;
        }
        return new TrainingSample(input, labels, mask, att);
    }

    private static List<TrainingSample> samples(int n, int len) {
        List<TrainingSample> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(sample(len, true));
        return out;
    }

    @Test
    public void exactBatchAndStepCounts() {
        // 10 samples, microBatch 4, accumulation 2 => effectiveBatch 8.
        TrainingWorkloadPlan p = TrainingWorkloadPlanner.plan(samples(10, 16), 4, 2, 3);
        assertEquals(10, p.totalSamples);
        assertEquals(10, p.acceptedSamples);
        assertEquals(0, p.rejectedSamples);
        assertEquals(8, p.effectiveBatchSize);
        assertEquals("ceil(10/4) = 3 micro-batches", 3, p.batchesPerEpoch);
        assertEquals("ceil(10/8) = 2 optimizer steps/epoch", 2, p.optimizerStepsPerEpoch);
        assertEquals("2 steps * 3 epochs = 6 total", 6, p.totalOptimizerSteps);
    }

    @Test
    public void incompleteFinalBatchIsCountedAsOneStep() {
        // 9 samples, microBatch 4 => 3 batches (last has 1), accumulation 1 => 3 steps.
        TrainingWorkloadPlan p = TrainingWorkloadPlanner.plan(samples(9, 16), 4, 1, 1);
        assertEquals(3, p.batchesPerEpoch);
        assertEquals(3, p.optimizerStepsPerEpoch);
        assertEquals(3, p.totalOptimizerSteps);
    }

    @Test
    public void rejectedZeroLossSamplesAreReportedNotDiscarded() {
        List<TrainingSample> list = samples(6, 16);
        list.add(sample(16, false)); // zero valid tokens
        TrainingWorkloadPlan p = TrainingWorkloadPlanner.plan(list, 4, 1, 1);
        assertEquals(7, p.totalSamples);
        assertEquals(6, p.acceptedSamples);
        assertEquals(1, p.rejectedSamples);
    }

    @Test
    public void gradientAccumulationMatchesEffectiveBatch() {
        // 12 samples, microBatch 4, accumulation 3 => effectiveBatch 12 => 1 step/epoch.
        TrainingWorkloadPlan p = TrainingWorkloadPlanner.plan(samples(12, 16), 4, 3, 2);
        assertEquals(12, p.effectiveBatchSize);
        assertEquals(1, p.optimizerStepsPerEpoch);
        assertEquals(2, p.totalOptimizerSteps);
    }

    @Test
    public void validTokenAccounting() {
        // 4 samples of length 8 => 7 valid tokens each => 28 valid tokens/epoch.
        TrainingWorkloadPlan p = TrainingWorkloadPlanner.plan(samples(4, 8), 2, 1, 1);
        assertEquals(28, p.validTokensPerEpoch);
        assertEquals(32, p.tokenPositionsPerEpoch);
        assertEquals(8, p.maxSeqLen);
    }

    @Test
    public void emptyDatasetProducesEmptyPlan() {
        TrainingWorkloadPlan p = TrainingWorkloadPlanner.plan(new ArrayList<>(), 4, 2, 3);
        assertEquals(0, p.totalSamples);
        assertEquals(0, p.totalOptimizerSteps);
    }
}
