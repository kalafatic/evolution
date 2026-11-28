package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

/**
 * Regression tests for training-step accounting and validation-loss correctness.
 *
 * <p>These lock in the fixes for the observed discrepancy where a candidate-screening run
 * planned 290 optimizer steps but executed 260: the trainers used to re-split an already
 * split dataset (a second 10% hold-out), silently training on fewer samples than reported.
 * With {@code setValidationSplitRatio(0.0f)} the trainer uses every provided sample, so the
 * planned and executed optimizer-step counts agree exactly.</p>
 */
public class ForgeStepAccountingAndLossCorrectnessTest {

    private static EvoLlmModel smallModel(int vocabSize, int seqLen) {
        return new EvoLlmModel(vocabSize, 32, 2, 1, 64, seqLen, EvoLlmArchitecture.POSITIONAL_ROPE);
    }

    private static List<int[]> slidingSamples(List<Integer> tokens, int seqLen, int stride, int max) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i + seqLen <= tokens.size() && out.size() < max; i += stride) {
            int[] w = new int[seqLen];
            for (int j = 0; j < seqLen; j++) w[j] = tokens.get(i + j);
            out.add(w);
        }
        return out;
    }

    private static final String CORPUS =
            "the quick brown fox jumps over the lazy dog in the cold winter morning "
            + "artificial intelligence learns patterns from data and predicts outcomes "
            + "software engineering requires careful design testing and maintenance";

    @Test
    public void plannedStepsEqualExecutedStepsWhenNotResplit() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(CORPUS, 64);
        List<Integer> all = tokenizer.encode(CORPUS);
        List<int[]> samples = slidingSamples(all, 16, 8, 64);
        assertTrue("need enough samples", samples.size() >= 8);

        EvoLlmModel model = smallModel(tokenizer.getVocabSize(), 16);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(2);
        trainer.setBaseSeed(42);
        trainer.setValidationSplitRatio(0.0f); // caller already split; do not re-split

        TrainingResult result = trainer.train(samples, 3);

        // Authoritative formula: batches = ceil(N/4), steps/epoch = ceil(batches/2), total = 3 * that.
        int batches = (samples.size() + 3) / 4;
        int stepsPerEpoch = (batches + 1) / 2;
        int expectedSteps = 3 * stepsPerEpoch;

        assertEquals("completed steps must match planned steps", expectedSteps, result.getCompletedSteps());
        assertEquals("planned steps must match the authoritative formula", expectedSteps, result.getPlannedSteps());
        assertEquals("optimizer steps executed must equal planned", expectedSteps, trainer.getOptimizerStepsExecuted());
        assertEquals("no batches may be silently skipped for a full-corpus dataset", 0, trainer.getSkippedWindows());
        assertEquals("all 3 epochs must complete", 3, result.getCompletedEpochs());
    }

    @Test
    public void validationSplitZeroTrainsOnAllSamples() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(CORPUS, 64);
        List<Integer> all = tokenizer.encode(CORPUS);
        List<int[]> samples = slidingSamples(all, 8, 4, 16);
        assertTrue("need enough samples", samples.size() >= 4);

        EvoLlmModel model = smallModel(tokenizer.getVocabSize(), 8);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(2);
        trainer.setAccumulationSteps(1);
        trainer.setBaseSeed(42);
        trainer.setValidationSplitRatio(0.0f);

        trainer.train(samples, 1);

        // ceil(samples.size()/2) windows per epoch, one optimizer step each (accumulation=1).
        int expected = (samples.size() + 1) / 2;
        assertEquals("with zero validation split every sample is trained (no silent hold-out)",
                expected, trainer.getOptimizerStepsExecuted());
    }

    @Test
    public void skippedWindowsAreRecordedNotSilentlyDiscarded() {
        EvoLlmModel model = smallModel(64, 8);

        List<TrainingSample> samples = new ArrayList<>();
        // Three valid samples (lossMask true on all but the last position).
        for (int s = 0; s < 3; s++) {
            int[] input = {1, 2, 3, 4, 5, 6, 7, 8};
            int[] labels = {2, 3, 4, 5, 6, 7, 8, 8};
            boolean[] lossMask = {true, true, true, true, true, true, true, false};
            float[] attMask = {1, 1, 1, 1, 1, 1, 1, 1};
            samples.add(new TrainingSample(input, labels, lossMask, attMask));
        }
        // Two fully-masked samples (prompt-only, nothing to predict).
        for (int s = 0; s < 2; s++) {
            int[] input = {1, 2, 3, 4, 5, 6, 7, 8};
            int[] labels = {2, 3, 4, 5, 6, 7, 8, 8};
            boolean[] lossMask = {false, false, false, false, false, false, false, false};
            float[] attMask = {1, 1, 1, 1, 1, 1, 1, 1};
            samples.add(new TrainingSample(input, labels, lossMask, attMask));
        }

        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        // microBatch=1 makes each sample its own accumulation window, so the skip
        // outcome is independent of the deterministic shuffle order.
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setBaseSeed(42);
        trainer.setValidationSplitRatio(0.0f);

        TrainingResult result = trainer.train(samples, 1);

        assertEquals("exactly the two fully-masked samples are skipped", 2, trainer.getSkippedWindows());
        assertEquals("skip reasons must be recorded", 2, trainer.getSkippedWindowReasons().size());
        assertEquals("only the three valid samples produce optimizer steps", 3, trainer.getOptimizerStepsExecuted());
        assertTrue("completed steps < planned (skipped windows reduce executed steps)",
                result.getCompletedSteps() < result.getPlannedSteps());
    }

    @Test
    public void validationLossIsFiniteMeanPerTokenNllAndPerplexityIsExponential() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(CORPUS, 64);
        List<Integer> all = tokenizer.encode(CORPUS);
        List<int[]> samples = slidingSamples(all, 8, 4, 8);
        assertTrue("need enough samples", samples.size() >= 4);

        EvoLlmModel model = smallModel(tokenizer.getVocabSize(), 8);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(2);
        trainer.setAccumulationSteps(1);
        trainer.setBaseSeed(42);
        trainer.setValidationSplitRatio(0.0f);

        trainer.train(samples, 1);

        // Convert int[] windows into TrainingSample with next-token labels/masks.
        List<TrainingSample> val = new ArrayList<>();
        for (int[] w : samples) {
            int[] labels = new int[w.length];
            boolean[] mask = new boolean[w.length];
            float[] att = new float[w.length];
            for (int i = 0; i < w.length; i++) {
                labels[i] = (i + 1 < w.length) ? w[i + 1] : w[i];
                mask[i] = (i + 1 < w.length);
                att[i] = 1.0f;
            }
            val.add(new TrainingSample(w, labels, mask, att));
        }

        double valLoss = trainer.evaluateValidation(val);
        assertTrue("validation loss must be finite", Double.isFinite(valLoss));
        assertTrue("validation loss must be positive NLL", valLoss > 0.0);

        double perplexity = Math.exp(valLoss);
        assertTrue("perplexity = exp(NLL) must be finite and >= 1", Double.isFinite(perplexity) && perplexity >= 1.0);
    }
}
