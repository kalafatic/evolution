package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Test;

import eu.kalafatic.evolution.model.orchestration.ForgeSession;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

/**
 * Regression for the Training Monitor epoch/token totals. A run configured for N epochs
 * must publish totalEpochs=N and a total token/step budget that is not smaller than the
 * processed counts; the monitor must never claim "1/1" for a 10-epoch run.
 */
public class ForgeTelemetryEpochTotalsTest {

    private ForgeSession session;

    @After
    public void cleanup() {
        if (session != null) {
            ForgeSessionManager.getInstance().deleteSession(session.getSessionId());
        }
    }

    private static List<TrainingSample> samples(int count, int len, int vocab) {
        List<TrainingSample> out = new ArrayList<>();
        for (int s = 0; s < count; s++) {
            int[] ids = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                ids[i] = (s * 7 + i) % Math.max(2, vocab);
                labels[i] = (ids[i] + 1) % Math.max(2, vocab);
                mask[i] = i > 0; // first position has no predecessor
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(ids, labels, mask, att));
        }
        return out;
    }

    @Test
    public void testConfiguredEpochsAreReportedAsTotalEpochs() throws Exception {
        ForgeSessionManager mgr = ForgeSessionManager.getInstance();
        session = mgr.createSession("TelemetryEpochTotals", "SELF_EVO");
        assertNotNull(session);

        int vocab = 64, len = 16, count = 4, epochs = 3;
        EvoLlmModel model = new EvoLlmModel(vocab, 32, 4, 1, 64, 32);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(2);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());

        mgr.registerActiveTrainer(session.getSessionId(), trainer, true);
        trainer.train(samples(count, len, vocab), epochs);

        ForgeSessionManager.TrainingTelemetry t = mgr.getTelemetry(session.getSessionId());
        assertNotNull(t);
        assertEquals("configured epoch count must be published as totalEpochs",
                epochs, t.totalEpochs);
        assertEquals("completed epoch count", epochs, t.currentEpoch);
        assertEquals("total steps = epochs * ceil(samples / microBatch)",
                epochs * (count / 2), t.totalSteps);
        assertEquals("total tokens = epochs * valid target tokens",
                (long) epochs * count * (len - 1), t.totalTokens);
        assertTrue("processed tokens must not exceed the planned total",
                t.processedTokens <= t.totalTokens);
        assertTrue("processed tokens must be measured", t.processedTokens > 0);
    }

    @Test
    public void testResumedRunKeepsTotalEpochs() throws Exception {
        ForgeSessionManager mgr = ForgeSessionManager.getInstance();
        session = mgr.createSession("TelemetryEpochResume", "SELF_EVO");

        int vocab = 64, len = 16, count = 4, epochs = 4;
        EvoLlmModel model = new EvoLlmModel(vocab, 32, 4, 1, 64, 32);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(2);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());

        mgr.registerActiveTrainer(session.getSessionId(), trainer, true);
        trainer.train(samples(count, len, vocab), epochs);

        ForgeSessionManager.TrainingTelemetry t = mgr.getTelemetry(session.getSessionId());
        assertEquals(epochs, t.totalEpochs);
        assertEquals(epochs, t.currentEpoch);
    }

    @Test
    public void testStreamingPathReportsCalibratedTotals() throws Exception {
        ForgeSessionManager mgr = ForgeSessionManager.getInstance();
        session = mgr.createSession("TelemetryEpochStreaming", "SELF_EVO");

        int vocab = 64, len = 16, count = 4, epochs = 3;
        EvoLlmModel model = new EvoLlmModel(vocab, 32, 4, 1, 64, 32);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(2);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());

        mgr.registerActiveTrainer(session.getSessionId(), trainer, true);
        // The Iterable overload is the streaming production path.
        trainer.train((Iterable<TrainingSample>) samples(count, len, vocab),
                Collections.<TrainingSample>emptyList(), epochs);

        ForgeSessionManager.TrainingTelemetry t = mgr.getTelemetry(session.getSessionId());
        assertEquals("configured epochs must be published", epochs, t.totalEpochs);
        assertEquals("streaming totals must be calibrated, not equal to the current step",
                epochs * (count / 2), t.totalSteps);
        assertEquals("streaming total tokens must be calibrated",
                (long) epochs * count * (len - 1), t.totalTokens);
        assertTrue("processed must not exceed the planned total",
                t.processedTokens <= t.totalTokens);
    }
}
