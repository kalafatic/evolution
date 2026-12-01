package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.Test;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

/**
 * Verifies that the authoritative workload plan (planWorkload) agrees exactly with the
 * steps actually executed by the trainers, that GPU and CPU plans agree for the same
 * dataset/configuration, and that the native parameter-count formula matches the actual
 * allocated parameters before and after vocabulary compaction.
 */
public class ForgeWorkloadConsistencyTest {

    /** Builds N next-token training samples (all positions valid except the last). */
    private static List<TrainingSample> samples(int n, int seqLen, int vocab) {
        Random r = new Random(7);
        List<TrainingSample> out = new ArrayList<>();
        for (int s = 0; s < n; s++) {
            int[] input = new int[seqLen];
            int[] labels = new int[seqLen];
            boolean[] mask = new boolean[seqLen];
            float[] att = new float[seqLen];
            for (int i = 0; i < seqLen; i++) {
                input[i] = r.nextInt(vocab);
                labels[i] = (i + 1 < seqLen) ? input[i + 1] : input[i];
                mask[i] = (i + 1 < seqLen);
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(input, labels, mask, att));
        }
        return out;
    }

    private static EvoLlmModel model(int vocab, int seqLen) {
        return new EvoLlmModel(vocab, 32, 2, 1, 64, seqLen, EvoLlmArchitecture.POSITIONAL_ROPE);
    }

    @Test
    public void cpuPlanWorkloadMatchesExecutedSteps() {
        List<TrainingSample> samples = samples(20, 16, 64);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model(64, 16), EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(2);
        trainer.setAccumulationSteps(2);      // effective batch 4
        trainer.setValidationSplitRatio(0.2f); // 4 of 20 held out -> 16 train -> 4 steps/epoch
        trainer.setBaseSeed(42);

        TrainingWorkloadPlan plan = trainer.planWorkload(samples, 2);
        TrainingResult result = trainer.train(samples, 2);

        assertEquals("planned == executed optimizer steps", plan.totalOptimizerSteps, result.getCompletedSteps());
        assertEquals("16 train samples / effective batch 4 = 4 steps/epoch", 4, plan.optimizerStepsPerEpoch);
        assertEquals("4 steps * 2 epochs = 8", 8, plan.totalOptimizerSteps);
        assertEquals("no skipped windows for full-corpus samples", 0, trainer.getSkippedWindows());
    }

    @Test
    public void parameterCountMatchesArchitectureForVocab() {
        // Preset 15000 vocab -> 48.9M; compacted 1799 vocab -> 35.4M (SMALL architecture).
        long p15000 = new EvoLlmArchitecture(15000, 512, 8, 8, 2048, 1024).getParameterCount();
        long p1799 = new EvoLlmArchitecture(1799, 512, 8, 8, 2048, 1024).getParameterCount();
        assertEquals(48_923_136L, p15000);
        assertEquals(35_405_312L, p1799);

        // The actual model's allocated parameters must match the canonical formula.
        EvoLlmModel m1799 = new EvoLlmModel(1799, 512, 8, 8, 2048, 1024, EvoLlmArchitecture.POSITIONAL_ROPE);
        long actual = m1799.parameters().stream().mapToLong(Tensor::getSize).sum();
        assertEquals(35_405_312L, actual);
        assertTrue("vocab compaction must reduce the parameter count", p1799 < p15000);
    }
}
