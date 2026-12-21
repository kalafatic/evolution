package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for Priority 2: preserve and restore the best validation checkpoint.
 *
 * <p>Incident {@code 20261217-2047_task} shows validation loss bottoming at epoch 6
 * ({@code 3.4803}) and deteriorating to {@code 3.5126} by epoch 10, while training loss kept
 * falling ({@code 2.9464}). The exported model came from epoch 10.</p>
 *
 * <p>These tests prove that:</p>
 * <ul>
 *   <li>a best-validation checkpoint is captured when validation loss improves;</li>
 *   <li>restoring the best checkpoint returns the model to the best-epoch weights, not the
 *       final-epoch (possibly overfit) weights;</li>
 *   <li>restoring is a safe no-op when no best checkpoint exists.</li>
 * </ul>
 */
public class ForgeBestCheckpointRestoreTest {

    private static TrainingSample[] buildSamples(int count, int len, int vocab) {
        TrainingSample[] out = new TrainingSample[count];
        for (int s = 0; s < count; s++) {
            int[] ids = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                ids[i] = (s * 3 + i) % Math.max(2, vocab);
                labels[i] = (ids[i] + 1) % Math.max(2, vocab);
                mask[i] = i > 0;
                att[i] = 1.0f;
            }
            out[s] = new TrainingSample(ids, labels, mask, att);
        }
        return out;
    }

    private static double[][] snapshot(EvoLlmModel model) {
        double[][] w = new double[model.parameters().size()][];
        for (int i = 0; i < model.parameters().size(); i++) {
            float[] data = model.parameters().get(i).getData();
            w[i] = new double[data.length];
            for (int j = 0; j < data.length; j++) {
                w[i][j] = data[j];
            }
        }
        return w;
    }

    private static boolean weightsEqual(double[][] a, double[][] b) {
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (a[i] == null || b[i] == null || a[i].length != b[i].length) {
                return false;
            }
            for (int j = 0; j < a[i].length; j++) {
                if (a[i][j] != b[i][j]) {
                    return false;
                }
            }
        }
        return true;
    }

    @Test
    public void bestValidationCheckpointIsRestoredInsteadOfFinalEpoch() throws Exception {
        int vocab = 16, dModel = 8, len = 8, count = 64, epochs = 10;
        TrainingSample[] samples = buildSamples(count, len, vocab);

        EvoLlmModel model = new EvoLlmModel(new EvoLlmArchitecture(vocab, dModel, 2, 1, 32, len));
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setValidationSplitRatio(0.25f);
        trainer.setTrainingController(TrainingController.fixed());
        trainer.setEarlyStoppingEnabled(false);
        trainer.setWarmupSteps(0);

        // Snapshot weights at each epoch and record validation loss, to identify the
        // best epoch independently of the trainer's internal bookkeeping.
        java.util.List<double[][]> epochWeights = new java.util.ArrayList<>();
        java.util.List<Double> epochValLoss = new java.util.ArrayList<>();
        final int[] bestEpoch = new int[]{0};
        trainer.addProgressListener(new EvoLlmTrainer.ProgressListener() {
            @Override
            public void onProgress(int epoch, int totalEpochs, int sampleIndex,
                                   int totalSamplesCount, double currentLoss) {
                // legacy callback, not used
            }

            @Override
            public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss,
                                         double valLoss, long durationMs) {
                epochWeights.add(snapshot(model));
                epochValLoss.add(valLoss);
                if (valLoss > 0.0
                        && (bestEpoch[0] == 0 || valLoss < epochValLoss.get(bestEpoch[0] - 1))) {
                    bestEpoch[0] = epoch;
                }
            }
        });

        TrainingResult result = trainer.train(java.util.Arrays.asList(samples), epochs);

        assertNotNull("training must produce a result", result);
        assertTrue("trainer must have captured a best checkpoint", trainer.hasBestCheckpoint());
        assertTrue("best epoch must have been recorded", trainer.getBestEpoch() > 0);
        assertEquals("trainer's best epoch must match the independently tracked best epoch",
                bestEpoch[0], trainer.getBestEpoch());

        // The model currently holds the FINAL epoch's weights (CPU path does not restore
        // best weights at end of train(); that is what this fix adds at the orchestration
        // layer).
        double[][] finalWeights = snapshot(model);

        // Restore the best-validation checkpoint.
        trainer.restoreBestCheckpoint();

        double[][] restoredWeights = snapshot(model);
        double[][] bestWeights = epochWeights.get(bestEpoch[0] - 1);

        // Restored weights must equal the best-epoch weights.
        assertTrue("restored weights must match the best-epoch weights (epoch "
                        + bestEpoch[0] + "), not the final epoch (" + epochs + ")",
                weightsEqual(restoredWeights, bestWeights));

        // When the best epoch is not the final epoch (overfitting/divergence), the restored
        // weights must differ from the divergent final-epoch weights. With small random data
        // the best epoch may legitimately be the final epoch, in which case this comparison
        // is vacuous.
        if (bestEpoch[0] < epochs) {
            assertFalse("restored weights must differ from the divergent final-epoch weights "
                            + "(best epoch " + bestEpoch[0] + " vs final " + epochs + ")",
                    weightsEqual(restoredWeights, finalWeights));
        }
    }

    @Test
    public void restoreBestCheckpointIsNoOpWhenNoneCaptured() {
        EvoLlmModel model = new EvoLlmModel(new EvoLlmArchitecture(16, 8, 2, 1, 32, 8));
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setTrainingController(TrainingController.fixed());
        trainer.setEarlyStoppingEnabled(false);
        trainer.setWarmupSteps(0);
        trainer.setValidationSplitRatio(0.0f);

        double[][] before = snapshot(model);

        // No validation split → no best checkpoint can ever be captured.
        TrainingResult result = trainer.train(java.util.Arrays.asList(buildSamples(16, 8, 16)), 3);
        assertNotNull(result);
        assertFalse("without validation there is no best checkpoint",
                trainer.hasBestCheckpoint());

        // Restoring when nothing was captured must not throw and must not corrupt weights.
        double[][] afterTrain = snapshot(model);
        trainer.restoreBestCheckpoint();
        assertTrue("model weights must be unchanged by a no-op restore",
                weightsEqual(afterTrain, snapshot(model)));
    }
}
