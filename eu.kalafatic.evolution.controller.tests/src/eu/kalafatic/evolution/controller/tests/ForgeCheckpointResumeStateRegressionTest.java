package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.*;

import static org.junit.Assert.*;

/**
 * F1 regression: complete resume state (scheduler horizon, loss history, optimizer
 * moments, processed tokens, partial epoch cursor) must survive serialization and
 * continue the exact trajectory, including interruption mid gradient-accumulation.
 */
public class ForgeCheckpointResumeStateRegressionTest {
    @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void midAccumulationInterruptedResumeMatchesUninterruptedExactly() throws Exception {
        List<TrainingSample> samples = synthetic(16, 12);
        Map<String, Integer> vocab = new LinkedHashMap<>();
        for (int i = 0; i < 32; i++) vocab.put("t" + i, i);
        String fingerprint = "sha256:resume-test";
        int epochs = 3, targetStep = 10, snapshotStep = 5;
        int effective = 2 * 2;

        // Uninterrupted run to step 10.
        EvoLlmModel modelU = new EvoLlmModel(32, 16, 2, 1, 32, 16, "rope");
        EvoLlmTrainer trainerU = trainer(modelU);
        final EvoLlmTrainer[] hU = {trainerU};
        trainerU.addProgressListener(stopAt(hU, targetStep));
        trainerU.train(samples, (Iterable<TrainingSample>) samples, epochs);
        TrainingResult ru = trainerU.getLastTrainingResult();
        TrainingCheckpoint finalU = trainerU.captureCheckpoint("r", "m", ru.getCompletedEpochs(),
                (float) ru.getLastLoss(), -1f, fingerprint, vocab);

        // Interrupted run: stop inside accumulation after snapshotStep optimizer steps.
        EvoLlmModel modelI = new EvoLlmModel(32, 16, 2, 1, 32, 16, "rope");
        EvoLlmTrainer trainerI = trainer(modelI);
        final EvoLlmTrainer[] hI = {trainerI};
        final int stopSampleIndex = snapshotStep * effective + 1; // second sample of next accumulation window
        final int[] callIndex = {0};
        Iterable<TrainingSample> interruptingSource = () -> {
            Iterator<TrainingSample> it = samples.iterator();
            return new Iterator<>() {
                public boolean hasNext() { return it.hasNext(); }
                public TrainingSample next() {
                    int idx = callIndex[0]++;
                    if (idx == stopSampleIndex) hI[0].requestStop();
                    return it.next();
                }
            };
        };
        trainerI.train(interruptingSource, (Iterable<TrainingSample>) null, epochs);
        TrainingResult ri = trainerI.getLastTrainingResult();
        assertEquals("interrupted run must stop at snapshot step", snapshotStep, ri.getCompletedSteps());
        TrainingCheckpoint interrupted = trainerI.captureCheckpoint("r", "m", ri.getCompletedEpochs(),
                (float) ri.getLastLoss(), -1f, fingerprint, vocab);
        assertTrue("checkpoint must record scheduler horizon", interrupted.hasSchedulerState());
        assertTrue("checkpoint must record partial epoch cursor", interrupted.hasPartialEpochState());
        Path file = tempFolder.newFolder("resume").toPath().resolve("state.chk");
        interrupted.saveAtomic(file);
        TrainingCheckpoint loaded = TrainingCheckpoint.load(file);
        assertEquals(interrupted.getSchedulerTotalSteps(), loaded.getSchedulerTotalSteps());
        assertEquals(interrupted.getPartialSamplesConsumed(), loaded.getPartialSamplesConsumed());
        assertEquals(interrupted.getLossHistory(), loaded.getLossHistory());

        // Resume into a fresh model/trainer from disk.
        EvoLlmModel modelR = new EvoLlmModel(32, 16, 2, 1, 32, 16, "rope");
        EvoLlmTrainer resumed = trainer(modelR);
        resumed.setResumeCheckpoint(loaded);
        resumed.setResumeIdentity(fingerprint, vocab);
        final EvoLlmTrainer[] hR = {resumed};
        resumed.addProgressListener(stopAt(hR, targetStep));
        resumed.train(samples, (Iterable<TrainingSample>) null, epochs);
        TrainingResult rr = resumed.getLastTrainingResult();
        assertEquals("resumed run must reach target step", targetStep, rr.getCompletedSteps());
        TrainingCheckpoint finalR = resumed.captureCheckpoint("r", "m", rr.getCompletedEpochs(),
                (float) rr.getLastLoss(), -1f, fingerprint, vocab);

        assertEquals("final optimizer step", finalU.getTotalOptimizerSteps(), finalR.getTotalOptimizerSteps());
        assertEquals("scheduler horizon", finalU.getSchedulerTotalSteps(), finalR.getSchedulerTotalSteps());
        assertEquals("scheduler warmup", finalU.getSchedulerWarmupSteps(), finalR.getSchedulerWarmupSteps());
        assertEquals("learning rate", finalU.getCurrentLr(), finalR.getCurrentLr(), 0f);
        assertEquals("processed tokens", finalU.getProcessedTokens(), finalR.getProcessedTokens());
        assertEquals("loss history", finalU.getLossHistory(), finalR.getLossHistory());
        assertEquals("partial epoch index", finalU.getPartialEpochIndex(), finalR.getPartialEpochIndex());
        assertEquals("partial samples", finalU.getPartialSamplesConsumed(), finalR.getPartialSamplesConsumed());
        assertEquals("partial valid tokens", finalU.getPartialEpochValidTokens(), finalR.getPartialEpochValidTokens(), 0.0);
        assertEquals("weights exact", 0.0, compareWeights(finalU, finalR), 0.0);
        assertEquals("moments exact", 0.0, compareMoments(finalU, finalR), 0.0);

        // Identity binding and incomplete optimizer state checks.
        EvoLlmModel fresh = new EvoLlmModel(32, 16, 2, 1, 32, 16, "rope");
        try {
            loaded.validateCompatibility(fresh, "sha256:different", vocab);
            fail("dataset fingerprint mismatch must be rejected");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("fingerprint"));
        }
        Map<String, Integer> other = new LinkedHashMap<>(vocab);
        other.put("extra", 99);
        try {
            loaded.validateCompatibility(fresh, fingerprint, other);
            fail("tokenizer identity mismatch must be rejected");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("tokenizer"));
        }
        try {
            loaded.validateCompatibility(new EvoLlmModel(32, 32, 2, 1, 64, 16, "rope"), fingerprint, vocab);
            fail("architecture mismatch must be rejected");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("architecture"));
        }
    }

    private static EvoLlmTrainer.ProgressListener stopAt(EvoLlmTrainer[] holder, int targetStep) {
        return new EvoLlmTrainer.ProgressListener() {
            @Override public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount, double currentLoss) {}
            @Override public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                    long processedTokens, long totalTokens, double tps, double sps, double remaining, double loss, double lr) {
                if (currentStep >= targetStep) holder[0].requestStop();
            }
        };
    }

    private static EvoLlmTrainer trainer(EvoLlmModel model) {
        EvoLlmTrainer t = new EvoLlmTrainer(model);
        t.setMicroBatchSize(2);
        t.setAccumulationSteps(2);
        t.setBaseSeed(42L);
        t.setValidationSplitRatio(0.0f);
        t.setLearningRate(1e-3f);
        t.setEarlyStoppingEnabled(false);
        return t;
    }

    private static List<TrainingSample> synthetic(int count, int len) {
        List<TrainingSample> out = new ArrayList<>();
        Random r = new Random(20261222L);
        for (int i = 0; i < count; i++) {
            int[] in = new int[len], lab = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int t = 0; t < len; t++) {
                in[t] = r.nextInt(30) + 1;
                lab[t] = r.nextInt(30) + 1;
                mask[t] = t >= len - 4;
                att[t] = 1.0f;
            }
            out.add(new TrainingSample(in, lab, mask, att));
        }
        return out;
    }

    private static double compareWeights(TrainingCheckpoint a, TrainingCheckpoint b) {
        if (a.getModelWeights().size() != b.getModelWeights().size()) return Double.POSITIVE_INFINITY;
        double max = 0;
        for (int i = 0; i < a.getModelWeights().size(); i++) {
            float[] x = a.getModelWeights().get(i), y = b.getModelWeights().get(i);
            if (x.length != y.length) return Double.POSITIVE_INFINITY;
            for (int j = 0; j < x.length; j++) max = Math.max(max, Math.abs(x[j] - y[j]));
        }
        return max;
    }
    private static double compareMoments(TrainingCheckpoint a, TrainingCheckpoint b) {
        if (a.getAdamWMoments().size() != b.getAdamWMoments().size()) return Double.POSITIVE_INFINITY;
        double max = 0;
        for (int i = 0; i < a.getAdamWMoments().size(); i++) {
            float[] xm = a.getAdamWMoments().get(i), ym = b.getAdamWMoments().get(i);
            float[] xv = a.getAdamWVariances().get(i), yv = b.getAdamWVariances().get(i);
            if (xm.length != ym.length || xv.length != yv.length) return Double.POSITIVE_INFINITY;
            for (int j = 0; j < xm.length; j++) {
                max = Math.max(max, Math.abs(xm[j] - ym[j]));
                max = Math.max(max, Math.abs(xv[j] - yv[j]));
            }
        }
        return max;
    }
}
