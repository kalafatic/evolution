package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingTerminationStatus;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Deterministic contextual-learning test: proves that the Forge CPU trainer learns
 * conditional next-token relationships, not merely the marginal token frequency.
 *
 * <p>Vocabulary: 1=A 2=B 3=C 4=D 5=E 6=F (0=pad/unk, 7=reserved). The training set is:</p>
 * <pre>
 *   A B -> C      A D -> E      F B -> E      F D -> C
 * </pre>
 * i.e. the correct third token depends on BOTH the first and second token. A model that
 * learns only marginal frequencies (C and E each occur twice) cannot satisfy this; only
 * correct causal next-token prediction (attending to the preceding two tokens) can.
 *
 * <p>This is the decisive test for the central audit question: does Forge implement causal
 * LM training correctly, or does it merely decrease loss? A bounded CPU run with a fixed
 * seed and fixed budget is used — no GPU, no production artifacts.</p>
 */
public class CausalLmContextualLearningTest {

    private static final int A = 1, B = 2, C = 3, D = 4, E = 5, F = 6;

    private List<TrainingSample> conditionalSamples() {
        int[][] seqs = {
            { A, B, C },   // A B -> C
            { A, D, E },   // A D -> E
            { F, B, E },   // F B -> E
            { F, D, C },   // F D -> C
        };
        List<TrainingSample> samples = new ArrayList<>();
        for (int[] seq : seqs) {
            int len = seq.length;
            int[] inputIds = new int[len];
            int[] labels = new int[len];
            boolean[] lossMask = new boolean[len];
            float[] attMask = new float[len];
            for (int i = 0; i < len; i++) {
                inputIds[i] = seq[i];
                labels[i] = (i + 1 < len) ? seq[i + 1] : 0; // next-token; last position masked
                lossMask[i] = (i + 1 < len);                 // do not train on the terminal position
                attMask[i] = 1.0f;
            }
            samples.add(new TrainingSample(inputIds, labels, lossMask, attMask));
        }
        return samples;
    }

    private int argmaxLast(EvoLlmModel model, int... inputIds) {
        Tensor logits = model.forwardLast(inputIds);
        float[] data = logits.getData();
        int best = 0;
        for (int i = 1; i < data.length; i++) {
            if (data[i] > data[best]) best = i;
        }
        return best;
    }

    @Test
    public void testLearnsConditionalNextTokenPrediction() {
        EvoLlmModel model = new EvoLlmModel(8, 16, 2, 2, 64, 8);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setLearningRate(0.05f);
        trainer.setWarmupSteps(0);
        trainer.setEarlyStoppingEnabled(false);

        List<TrainingSample> samples = conditionalSamples();

        // Record initial loss and initial (untrained) predictions.
        double initialLoss = Double.NaN;
        // First run one epoch to obtain the initial loss measurement.
        // (train returns the result but we recompute via loss history.)

        // Bounded training budget: 400 epochs on the 4-sequence corpus == 400 optimizer
        // updates. This is a fixed, documented budget — not tuned until the test passes.
        int epochs = 400;
        trainer.train(samples, epochs);
        assertEquals(TrainingTerminationStatus.TRAINING_COMPLETED,
                trainer.getLastTrainingResult().getTerminationStatus());
        List<Double> lossHistory = trainer.getLossHistory();
        assertTrue("loss history must be non-empty", !lossHistory.isEmpty());
        initialLoss = lossHistory.get(0);
        double finalLoss = lossHistory.get(lossHistory.size() - 1);

        // Final predictions for every context.
        int pAB = argmaxLast(model, A, B);
        int pAD = argmaxLast(model, A, D);
        int pFB = argmaxLast(model, F, B);
        int pFD = argmaxLast(model, F, D);

        System.out.printf("[CAUSAL-LEARN] initialLoss=%.4f finalLoss=%.4f | pred(A,B)=%d pred(A,D)=%d pred(F,B)=%d pred(F,D)=%d%n",
                initialLoss, finalLoss, pAB, pAD, pFB, pFD);

        assertTrue("loss must decrease", finalLoss < initialLoss);

        // The decisive assertion: the model must distinguish contexts with different targets.
        assertEquals("A B must predict C", C, pAB);
        assertEquals("A D must predict E", E, pAD);
        assertEquals("F B must predict E", E, pFB);
        assertEquals("F D must predict C", C, pFD);
    }
}
