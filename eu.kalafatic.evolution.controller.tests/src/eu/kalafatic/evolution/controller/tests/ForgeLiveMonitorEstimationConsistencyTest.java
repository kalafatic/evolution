package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.MetricSample;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.TrainingTelemetry;
import eu.kalafatic.evolution.forge.controller.service.impl.agents.ForgeTrainingEstimationAgent;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.model.orchestration.ForgeSession;
import eu.kalafatic.evolution.view.dialogs.ForgeSettingsDialog;
import eu.kalafatic.evolution.view.dialogs.ForgeTelemetrySnapshot;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for the live Forge monitor estimation/data defects observed during
 * an active run:
 * <ul>
 *   <li>the summary bar showed the preliminary analytical total ("25 days", "EXCEEDS BUDGET")
 *       while the authoritative capacity-budget card showed the measured total (8h59m / ON TRACK);</li>
 *   <li>throughput showed the analytical preliminary baseline (47.5 tok/s) even though the
 *       running streaming trainer never published its measured speed;</li>
 *   <li>Model-Auto displayed the SMALL preset parameter count (48.9M) instead of the actual
 *       architecture being trained;</li>
 *   <li>Model-Auto throughput measurement lookups missed the SMALL-keyed measured history.</li>
 * </ul>
 */
public class ForgeLiveMonitorEstimationConsistencyTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private ForgeSession session;

    @After
    public void cleanup() {
        ForgeTrainingEstimationAgent.getInstance().resetMeasurementsForTesting();
        if (session != null) {
            ForgeSessionManager.getInstance().deleteSession(session.getSessionId());
        }
    }

    private static ForgeTelemetrySnapshot activeSnapshot(double elapsedSeconds, int currentStep, int totalSteps,
                                                         long processedTokens, long totalTokens,
                                                         double tokensPerSec, int historyPoints) {
        ForgeTelemetrySnapshot.Builder b = new ForgeTelemetrySnapshot.Builder();
        b.sessionId = "monitor-consistency";
        b.status = "RUNNING";
        b.startTimeMs = System.currentTimeMillis() - (long) (elapsedSeconds * 1000.0);
        b.currentEpoch = 10;
        b.totalEpochs = 10;
        b.currentStep = currentStep;
        b.totalSteps = totalSteps;
        b.processedTokens = processedTokens;
        b.totalTokens = totalTokens;
        b.currentLoss = 2.8825;
        b.valLoss = 3.5170;
        b.learningRate = 0.000025;
        b.tokensPerSec = tokensPerSec;
        b.stepsPerSec = 0.86;
        b.ramUsedMb = 4000;
        b.ramTotalMb = 8192;
        b.cpuPercent = 50.0;
        b.configuredModelSize = "AUTO";
        b.configuredEpochs = 10;
        b.configuredDesiredLoss = 1.0;
        b.configuredTimeBudgetHours = 12.0;
        b.totalDatasetBytes = 39_665_000L;
        b.modelParamCount = 14_290_432L;
        b.modelVocabSize = 1664;
        b.modelDModel = 512;
        b.modelLayers = 3;
        b.modelHeads = 8;
        b.modelMaxSeqLen = 2048;
        b.modelEffectiveBatch = 8;
        long now = System.currentTimeMillis();
        for (int i = 0; i < historyPoints; i++) {
            MetricSample s = new MetricSample();
            s.timestamp = now - (historyPoints - i) * 5_000L;
            s.epoch = 10;
            s.step = currentStep - (historyPoints - i) * 4;
            s.loss = 2.95 - i * 0.01;
            s.valLoss = 3.52;
            s.tokensPerSec = tokensPerSec;
            s.stepsPerSec = 0.86;
            s.ramMb = 4000;
            s.cpuPct = 50.0;
            s.learningRate = 0.000025;
            b.history.add(new ForgeTelemetrySnapshot.HistoryPoint(
                    s.timestamp, s.epoch, s.step, s.loss, s.valLoss, s.tokensPerSec,
                    s.stepsPerSec, s.ramMb, s.cpuPct, s.learningRate));
        }
        return b.build();
    }

    @Test
    public void activeRunSummaryUsesMeasuredTotalAndActualArchitectureNotPreliminary() {
        ForgeTelemetrySnapshot snap = activeSnapshot(8 * 3600 + 51 * 60, 26991, 27460,
                98_000_000L, 100_000_000L, 3000.0, 8);

        assertTrue("measured ETA must be available", snap.estimatedRemainingSeconds >= 0.0);
        assertEquals(ForgeTelemetrySnapshot.BudgetState.ON_TRACK, snap.budgetState);
        assertTrue("measured total must be about the elapsed+remaining duration, got " + snap.estimatedTotalSeconds,
                snap.estimatedTotalSeconds < 12 * 3600.0);
        assertEquals(14_290_432L, snap.modelParamCount);

        ForgeSettingsDialog dialog = new ForgeSettingsDialog(null, "AUTO", 10, "Stage 1", 1.0, null, null);
        String html = dialog.generateGraphHtml(snap);

        String summary = summaryBar(html);
        assertNotNull("summary bar must exist", summary);
        assertFalse("summary must not show the preliminary 25-day estimate: " + summary,
                summary.contains("25 days"));
        assertFalse("summary must not claim EXCEEDS BUDGET when authoritative state is ON TRACK: " + summary,
                summary.contains("EXCEEDS BUDGET"));
        assertTrue("summary must show the authoritative ON TRACK state: " + summary,
                summary.contains("ON TRACK"));
        assertTrue("summary must show the actual parameter count, not the SMALL preset default: " + summary,
                summary.contains("14.3M"));
        assertFalse("summary must not display the fabricated SMALL preset default 48.9M: " + summary,
                summary.contains("48.9M"));
        assertTrue("summary must show the actual effective batch size (8), not an unrelated default: " + summary,
                summary.contains("Batch Size:</span> <span class=\"summary-value\">8</span>"));
        assertTrue("summary must mark the estimate as measured: " + summary,
                summary.contains("(measured)"));
        assertTrue("summary throughput must be the measured live value: " + summary,
                summary.contains("3000.0 tok/s (measured)"));
    }

    @Test
    public void etaBasisReportsMeasuredNotAnalyticalPreliminary() {
        ForgeTelemetrySnapshot snap = activeSnapshot(600.0, 400, 4000, 400_000L, 1_000_000L, 1200.0, 8);
        assertEquals(ForgeTelemetrySnapshot.ThroughputBasis.MEASURED_LIVE, snap.throughputBasis);
        assertTrue("measured ETA basis must be reported, got " + snap.etaBasis,
                snap.etaBasis != null && snap.etaBasis.startsWith("measured"));
        assertEquals(1_000_000L - 400_000L, Math.max(0, snap.totalTokens - snap.processedTokens));
    }

    @Test
    public void modelAutoMeasurementLookupFallsBackToDefaultFamilyHistory() throws Exception {
        ForgeTrainingEstimationAgent agent = ForgeTrainingEstimationAgent.getInstance();
        agent.resetMeasurementsForTesting();
        try {
            agent.configureMeasurementsStore(tempFolder.newFolder("measure").toPath());
            agent.recordTrainingMeasurement("SMALL", 2500.0, 2.0, 60_000L);
            assertEquals("AUTO must reuse measured history recorded for the default family",
                    2500.0, agent.getMeasuredTokensPerSecond("AUTO"), 0.01);
            assertTrue(agent.getThroughputConfidence("AUTO") > 0.0);
        } finally {
            agent.resetMeasurementsForTesting();
        }
    }

    @Test
    public void streamingTrainerPublishesMeasuredThroughputAndCalibratedTotals() throws Exception {
        ForgeSessionManager mgr = ForgeSessionManager.getInstance();
        session = mgr.createSession("TelemetryStreamingSpeed", "SELF_EVO");
        assertNotNull(session);

        int vocab = 64, len = 32, count = 96, epochs = 2;
        List<TrainingSample> samples = new ArrayList<>();
        for (int s = 0; s < count; s++) {
            int[] ids = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                ids[i] = (s * 7 + i) % vocab;
                labels[i] = (ids[i] + 1) % vocab;
                mask[i] = i > 0;
                att[i] = 1.0f;
            }
            samples.add(new TrainingSample(ids, labels, mask, att));
        }
        EvoLlmModel model = new EvoLlmModel(new EvoLlmArchitecture(vocab, 64, 4, 2, 128, len));
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(8);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());

        mgr.registerActiveTrainer(session.getSessionId(), trainer, true);
        trainer.train((Iterable<TrainingSample>) samples, java.util.Collections.<TrainingSample>emptyList(), epochs);

        TrainingTelemetry t = mgr.getTelemetry(session.getSessionId());
        assertNotNull(t);
        assertTrue("streaming trainer must publish measured throughput, got " + t.tokensPerSec,
                t.tokensPerSec > 0.0);
        assertTrue("streaming trainer must publish calibrated total tokens, got " + t.totalTokens,
                t.totalTokens > 0);
        assertTrue("processed tokens must not exceed calibrated total",
                t.processedTokens <= t.totalTokens);
    }

    private static String summaryBar(String html) {
        int start = html.indexOf("<div class=\"summary-bar\">");
        if (start < 0) return null;
        int end = html.indexOf("<!-- CARD:", start);
        if (end < 0) end = html.length();
        return html.substring(start, end);
    }
}
