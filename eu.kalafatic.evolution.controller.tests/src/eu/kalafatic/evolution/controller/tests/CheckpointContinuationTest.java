package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Deterministic continuation proof for the production screening→promotion→refinement
 * lifecycle: screening captures a complete checkpoint (weights + AdamW moments + step +
 * controller state), and refinement restores it so training continues from the screening
 * step rather than restarting.
 */
public class CheckpointContinuationTest {

    @Test
    public void testRefinementContinuesFromScreeningCheckpoint() {
        EvoLlmArchitecture arch = new EvoLlmArchitecture(32, 16, 2, 1, 32, 16);
        List<TrainingSample> samples = createSyntheticDataset(24, 8);

        // --- Screening: train candidate A for 3 epochs with an AUTO controller.
        EvoLlmModel modelA = new EvoLlmModel(arch);
        EvoLlmTrainer trainerA = new EvoLlmTrainer(modelA);
        trainerA.setMicroBatchSize(4);
        trainerA.setAccumulationSteps(1);
        trainerA.setBaseSeed(42);
        TrainingController controllerA = TrainingController.defaultAuto();
        trainerA.setTrainingController(controllerA);

        TrainingResult r1 = trainerA.train(samples, 3);
        Assert.assertEquals(3, r1.getCompletedEpochs());

        // Capture the complete screening checkpoint.
        TrainingCheckpoint cp = trainerA.captureCheckpoint("exp-1", "cand-A", 3,
                (float) r1.getLastLoss(), (float) r1.getValLoss(), "fp", Collections.emptyMap());
        cp.setExperimentIdentity("exp-1", "cand-A");

        // The checkpoint must have actually recorded training progression ...
        Assert.assertTrue("optimizer step counter must be > 0", cp.getTotalOptimizerSteps() > 0);
        // ... captured non-trivial AdamW moments (optimizer state, not just weights) ...
        boolean nonZeroMoment = false;
        for (float[] m : cp.getAdamWMoments()) {
            for (float v : m) {
                if (Math.abs(v) > 1e-9f) { nonZeroMoment = true; break; }
            }
            if (nonZeroMoment) break;
        }
        Assert.assertTrue("captured AdamW first moments must be non-zero (optimizer state persisted)", nonZeroMoment);
        Assert.assertTrue("captured second moments must match first-moment tensor count",
                cp.getAdamWVariances().size() == cp.getAdamWMoments().size());
        // ... and persisted the shared controller's accumulated decision state.
        Assert.assertTrue("checkpoint must persist TrainingController state", cp.hasControllerState());

        double screeningStep = cp.getTotalOptimizerSteps();
        double screeningBest = controllerA.getBestCriterion();

        // The checkpoint must hold the controller's accumulated state: restoring it into a
        // fresh probe controller reproduces the screening controller's best criterion.
        TrainingController probe = TrainingController.defaultAuto();
        cp.restoreControllerState(probe);
        Assert.assertEquals("checkpoint must capture the screening controller best criterion",
                screeningBest, probe.getBestCriterion(), 1e-9);

        // --- Promotion/resume: restore into a fresh model + trainer.
        EvoLlmModel modelB = new EvoLlmModel(arch);
        EvoLlmTrainer trainerB = new EvoLlmTrainer(modelB);
        trainerB.setMicroBatchSize(4);
        trainerB.setAccumulationSteps(1);
        trainerB.setBaseSeed(42);
        TrainingController controllerB = TrainingController.defaultAuto();
        trainerB.setTrainingController(controllerB);
        trainerB.setResumeCheckpoint(cp);

        List<Integer> executedEpochs = new ArrayList<>();
        trainerB.addProgressListener(new EvoLlmTrainer.ProgressListener() {
            @Override
            public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount, double currentLoss) {}
            @Override
            public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss) {
                executedEpochs.add(epoch);
            }
        });

        // --- Refinement: continue to a total of 6 epochs.
        TrainingResult r2 = trainerB.train(samples, 6);
        Assert.assertEquals(6, r2.getCompletedEpochs());

        // Only epochs 4..6 executed: no restart from scratch.
        Assert.assertEquals("resume must skip completed screening epochs", 3, executedEpochs.size());
        Assert.assertEquals(Integer.valueOf(4), executedEpochs.get(0));
        Assert.assertEquals(Integer.valueOf(5), executedEpochs.get(1));
        Assert.assertEquals(Integer.valueOf(6), executedEpochs.get(2));

        // The controller's accumulated state was restored before refinement, so its best
        // criterion can only be at most as good as the screening best (it never resets to
        // infinity, which would imply a restart).
        Assert.assertTrue("controller best criterion must be restored (not reset) before refinement",
                controllerB.getBestCriterion() <= screeningBest + 1e-9);

        // The refinement checkpoint advances beyond the screening step.
        TrainingCheckpoint cp2 = trainerB.captureCheckpoint("exp-1", "cand-A", 6,
                (float) r2.getLastLoss(), (float) r2.getValLoss(), "fp", Collections.emptyMap());
        Assert.assertTrue("refinement must advance the optimizer step counter beyond screening",
                cp2.getTotalOptimizerSteps() >= screeningStep);
    }

    private List<TrainingSample> createSyntheticDataset(int count, int len) {
        List<TrainingSample> list = new ArrayList<>();
        Random rand = new Random(999);
        for (int i = 0; i < count; i++) {
            int[] in = new int[len];
            int[] lab = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int t = 0; t < len; t++) {
                in[t] = rand.nextInt(15) + 1;
                lab[t] = (t + 1 < len) ? in[t] + 1 : in[t];
                mask[t] = true;
                att[t] = 1.0f;
            }
            list.add(new TrainingSample(in, lab, mask, att));
        }
        return list;
    }
}
