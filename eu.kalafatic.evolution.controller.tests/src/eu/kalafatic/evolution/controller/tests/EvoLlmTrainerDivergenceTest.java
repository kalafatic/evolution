package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TerminationReason;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

/**
 * Verifies the trainer's numerical-stability guards: non-finite loss/gradients must abort
 * with an explicit failure (never silently accepted), and per-epoch telemetry (LR, gradient
 * norm, clipping, steps, tokens) must be recorded so divergence can be diagnosed after the
 * fact.
 */
public class EvoLlmTrainerDivergenceTest {

    private static EvoLlmTrainer newTrainer(EvoLlmModel model) {
        return new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
    }

    private static List<int[]> buildSamples(SimpleBPETokenizer tokenizer, String corpus) {
        List<Integer> all = tokenizer.encode(corpus);
        List<int[]> samples = new ArrayList<>();
        int seqLen = 8;
        for (int i = 0; i + seqLen <= all.size(); i += 4) {
            int[] w = new int[seqLen];
            for (int j = 0; j < seqLen; j++) w[j] = all.get(i + j);
            samples.add(w);
        }
        return samples;
    }

    private static EvoLlmModel newModel(SimpleBPETokenizer tokenizer) {
        EvoLlmModel model = new EvoLlmModel(tokenizer.getVocabSize(), 32, 2, 1, 64, 32,
                EvoLlmArchitecture.POSITIONAL_ROPE);
        model.getIdToToken().putAll(tokenizer.getInvVocab());
        return model;
    }

    @Test
    public void testDivergentLearningRateAbortsWithExplicitFailure() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train("the quick brown fox jumps over the lazy dog and then runs away", 64);
        List<int[]> samples = buildSamples(tokenizer, "the quick brown fox jumps over the lazy dog and then runs away");

        EvoLlmTrainer trainer = newTrainer(newModel(tokenizer));
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setBaseSeed(7);
        trainer.setValidationSplitRatio(0.0f);
        trainer.setLearningRate(1e6f); // absurd LR -> NaN/Inf loss or params

        TrainingResult result = trainer.train(samples, 3);

        assertFalse("an exploding run must not be marked model-valid", result.isModelValid());
        assertTrue("termination must be an explicit numeric failure, was " + result.getTerminationReason(),
                result.getTerminationReason() == TerminationReason.NAN_OR_INF_LOSS
                        || result.getTerminationReason() == TerminationReason.PARAM_NOT_FINITE);
        assertFalse("failure details must be present", result.getFailureDetails().isEmpty());
    }

    @Test
    public void testEpochMetricsAreRecorded() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train("artificial intelligence and machine learning are transforming software engineering", 64);
        List<int[]> samples = buildSamples(tokenizer,
                "artificial intelligence and machine learning are transforming software engineering");

        EvoLlmTrainer trainer = newTrainer(newModel(tokenizer));
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setBaseSeed(42);
        trainer.setValidationSplitRatio(0.0f);

        TrainingResult result = trainer.train(samples, 2);

        assertTrue(result.isCompletedNormally());
        assertEquals("one metric entry per completed epoch", 2, result.getEpochMetrics().size());
        for (TrainingResult.EpochMetrics m : result.getEpochMetrics()) {
            assertTrue("train loss must be finite and positive", Double.isFinite(m.trainLoss) && m.trainLoss > 0.0);
            assertTrue("learning rate must be positive", m.learningRate > 0.0f);
            assertTrue("gradient norm must be non-negative and finite", m.gradNorm >= 0.0f && Float.isFinite(m.gradNorm));
            assertTrue("optimizer steps must be positive", m.optimizerSteps > 0);
            assertTrue("processed tokens must be positive", m.processedTokens > 0);
            assertTrue("processed samples must be positive", m.processedSamples > 0);
        }
    }

    @Test
    public void testTrainWithRecoveryConvergingRun() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train("the quick brown fox jumps over the lazy dog", 64);
        List<int[]> samples = buildSamples(tokenizer, "the quick brown fox jumps over the lazy dog the quick brown fox");

        EvoLlmTrainer trainer = newTrainer(newModel(tokenizer));
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setBaseSeed(42);
        trainer.setValidationSplitRatio(0.2f);

        TrainingResult result = trainer.trainWithRecovery(samples, 2, 2);
        assertTrue(result.isCompletedNormally());
        assertEquals("no recovery should be triggered for a converging run",
                0, result.getMetadata().get("divergenceRecoveries"));
    }

    @Test
    public void testTrainWithRecoveryDoesNotThrowOnExplodingRun() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train("the quick brown fox jumps over the lazy dog", 64);
        List<int[]> samples = buildSamples(tokenizer, "the quick brown fox jumps over the lazy dog the quick brown fox");

        EvoLlmTrainer trainer = newTrainer(newModel(tokenizer));
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setBaseSeed(7);
        trainer.setValidationSplitRatio(0.2f);
        trainer.setLearningRate(1e6f); // explode -> NaN loss (no best checkpoint -> no recovery loop)
        trainer.setDivergenceThreshold(1.05f);
        trainer.setDivergencePatience(1);

        TrainingResult result = trainer.trainWithRecovery(samples, 3, 2);
        assertNotNull(result);
        assertFalse("exploding run must not be model-valid", result.isModelValid());
        assertNotNull("recovery metadata must be present", result.getMetadata().get("divergenceRecoveries"));
    }
}
