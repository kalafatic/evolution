package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.api.TrainingTerminationStatus;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the streaming trainer overload: incremental batching, final partial batches,
 * iterator-exhaustion epoch completion, empty-source failure, and re-iteration per epoch.
 */
public class StreamingTrainingTest {

    private static EvoLlmModel smallModel() {
        return new EvoLlmModel(64, 32, 2, 1, 64, 16, EvoLlmArchitecture.POSITIONAL_ROPE);
    }

    private static List<TrainingSample> syntheticSamples(int count, int len) {
        List<TrainingSample> list = new ArrayList<>();
        java.util.Random r = new java.util.Random(1234);
        for (int i = 0; i < count; i++) {
            int[] ids = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int t = 0; t < len; t++) {
                ids[t] = r.nextInt(63) + 1;
                labels[t] = (t + 1 < len) ? ids[t + 1] : ids[t];
                mask[t] = true;
                att[t] = 1.0f;
            }
            list.add(new TrainingSample(ids, labels, mask, att));
        }
        return list;
    }

    @Test
    public void testStreamingMultipleEpochsAndPartialBatch() {
        EvoLlmModel model = smallModel();
        EvoLlmTrainer trainer = new EvoLlmTrainer(model);
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(2);
        trainer.setBaseSeed(42);

        // 10 samples with microBatch 4 / accumulation 2 -> windows of [4,4],[2] per epoch,
        // exercising the final partial accumulation window.
        List<TrainingSample> samples = syntheticSamples(10, 8);
        Iterable<TrainingSample> source = samples; // a re-openable Iterable

        TrainingResult result = trainer.train(source, Collections.emptyList(), 3);

        assertEquals(TrainingTerminationStatus.TRAINING_COMPLETED, result.getTerminationStatus());
        assertEquals(3, result.getCompletedEpochs());
        assertTrue("optimizer steps must be executed", trainer.getOptimizerStepsExecuted() > 0);
        assertEquals("loss history must record one entry per completed epoch", 3, trainer.getLossHistory().size());
    }

    @Test
    public void testStreamingEmptySourceFailsExplicitly() {
        EvoLlmModel model = smallModel();
        EvoLlmTrainer trainer = new EvoLlmTrainer(model);
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(2);

        TrainingResult result = trainer.train(Collections.emptyList(), Collections.emptyList(), 2);
        assertEquals(TrainingTerminationStatus.TRAINING_FAILED, result.getTerminationStatus());
        assertEquals(0, result.getCompletedEpochs());
    }

    @Test
    public void testStreamingNullSourceFailsExplicitly() {
        EvoLlmModel model = smallModel();
        EvoLlmTrainer trainer = new EvoLlmTrainer(model);
        TrainingResult result = trainer.train((Iterable<TrainingSample>) null, Collections.emptyList(), 1);
        assertEquals(TrainingTerminationStatus.TRAINING_FAILED, result.getTerminationStatus());
    }
}
