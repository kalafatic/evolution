package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.MetricSample;
import eu.kalafatic.evolution.view.dialogs.ForgeSettingsDialog;
import eu.kalafatic.evolution.view.dialogs.ForgeTelemetrySnapshot;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for the live Forge graph feedback:
 * - long-run telemetry keeps an early-to-late trajectory instead of only the last ~1000 steps,
 * - the loss graph x-axis fits the measured window instead of rendering mostly empty space,
 * - the capacity-budget labels are left of the bars (not covered/reduced to single letters),
 * - the loss projection is bounded (stops at target/floor, no vertical plunge to zero).
 */
public class ForgeGraphFeedbackRegressionTest {

    private static MetricSample sample(int epoch, int step, double loss) {
        MetricSample s = new MetricSample();
        s.timestamp = 1_000_000L + step * 1000L;
        s.epoch = epoch;
        s.step = step;
        s.loss = loss;
        s.valLoss = 0.0;
        s.tokensPerSec = 100.0;
        s.stepsPerSec = 1.0;
        s.ramMb = 2000.0;
        s.cpuPct = 50.0;
        s.learningRate = 0.001;
        return s;
    }

    private static ForgeTelemetrySnapshot snapshot(List<ForgeTelemetrySnapshot.HistoryPoint> history,
                                                   int currentStep, int totalSteps, int epoch, int totalEpochs,
                                                   double currentLoss, double desiredLoss, double budgetHours,
                                                   double elapsedSeconds) {
        ForgeTelemetrySnapshot.Builder b = new ForgeTelemetrySnapshot.Builder();
        b.sessionId = "graph-test";
        b.status = "RUNNING";
        b.startTimeMs = System.currentTimeMillis() - (long) (elapsedSeconds * 1000.0);
        b.currentEpoch = epoch;
        b.totalEpochs = totalEpochs;
        b.currentStep = currentStep;
        b.totalSteps = totalSteps;
        b.processedTokens = 10_000;
        b.totalTokens = 20_000;
        b.currentLoss = currentLoss;
        b.learningRate = 0.001;
        b.tokensPerSec = 100.0;
        b.stepsPerSec = 1.0;
        b.ramUsedMb = 2000;
        b.ramTotalMb = 8192;
        b.cpuPercent = 50.0;
        b.configuredModelSize = "SMALL";
        b.configuredEpochs = totalEpochs;
        b.configuredDesiredLoss = desiredLoss;
        b.configuredTimeBudgetHours = budgetHours;
        b.history = history;
        b.totalDatasetBytes = 8 * 1024 * 1024L;
        return b.build();
    }

    @Test
    public void longRunTelemetryRetainsEarlyTrajectoryWithinBoundedHistory() {
        ForgeSessionManager.TrainingTelemetry t = new ForgeSessionManager.TrainingTelemetry("long-run");
        for (int i = 1; i <= 1500; i++) {
            t.addSample(sample(1 + (i - 1) / 150, i, 8.0 - (i - 1) * 0.003));
        }
        assertTrue("history must stay bounded", t.history.size() <= 1000);
        assertEquals("oldest sample must be preserved", 1, t.history.get(0).step);
        assertEquals("newest sample must be preserved", 1500, t.history.get(t.history.size() - 1).step);
        boolean hasEarly = false;
        boolean hasMiddle = false;
        for (MetricSample s : t.history) {
            if (s.step <= 20) hasEarly = true;
            if (s.step >= 600 && s.step <= 900) hasMiddle = true;
        }
        assertTrue("compacted history must retain early training samples", hasEarly);
        assertTrue("compacted history must retain mid-run samples", hasMiddle);
    }

    @Test
    public void lossGraphFitsTheMeasuredWindowInsteadOfMostlyEmptySpace() {
        List<ForgeTelemetrySnapshot.HistoryPoint> hist = new ArrayList<>();
        // Simulate the incident: a long run whose bounded history starts late around step 14k.
        for (int i = 0; i < 200; i++) {
            int step = 13920 + i;
            hist.add(new ForgeTelemetrySnapshot.HistoryPoint(
                    1_000_000L + step * 1000L, 9, step, 3.4 - (i % 10) * 0.01, 0, 100, 1, 2000, 50, 0.001));
        }
        ForgeTelemetrySnapshot snap = snapshot(hist, 15156, 17400, 9, 10, 3.2, 1.0, 12.0, 21300.0);
        ForgeSettingsDialog dialog = new ForgeSettingsDialog(null, "SMALL", 10, "Stage 1", 1.0, null, null);
        String html = dialog.generateGraphHtml(snap);

        // Extract the actual-loss polyline and verify its first point is drawn near the
        // left edge of the plot (x ~ 60), not crammed at the far right (~560).
        String lossPoly = firstPolyline(html, "#60a5fa");
        assertTrue("measured loss polyline must exist", lossPoly != null);
        int firstX = Integer.parseInt(lossPoly.trim().split("[ ,]")[0]);
        assertTrue("first measured point should be near the left of the fitted x-axis, got x=" + firstX,
                firstX < 200);
    }

    @Test
    public void capacityBudgetLabelsAreOutsideBarsAndReadable() {
        List<ForgeTelemetrySnapshot.HistoryPoint> hist = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            hist.add(new ForgeTelemetrySnapshot.HistoryPoint(
                    1_000_000L + i * 1000L, 9, i, 4.0 - i * 0.05, 0, 100, 1, 2000, 50, 0.001));
        }
        ForgeTelemetrySnapshot snap = snapshot(hist, 15156, 17400, 9, 10, 3.2, 1.0, 12.0, 21300.0);
        ForgeSettingsDialog dialog = new ForgeSettingsDialog(null, "SMALL", 10, "Stage 1", 1.0, null, null);
        String html = dialog.generateGraphHtml(snap);

        assertTrue("elapsed label must be right-aligned outside the bar area",
                html.contains("text-anchor=\"end\">Actual Elapsed (measured)</text>"));
        assertTrue(html.contains("text-anchor=\"end\">Estimated Remaining (measured ETA)</text>"));
        assertTrue(html.contains("text-anchor=\"end\">Estimated Total Duration</text>"));
        assertTrue("budget subtitle should identify projected budget use",
                html.contains("Projected budget use:"));
        assertTrue("budget reference label must not overlap the bars",
                html.contains("text-anchor=\"end\">Target Duration Budget:"));
        assertFalse("budget bar value must not be drawn in dark text inside a tiny bar",
                html.contains("fill=\"#0b1220\">50 min"));
    }

    @Test
    public void lossProjectionStopsAtTargetInsteadOfPlungingToZero() {
        List<ForgeTelemetrySnapshot.HistoryPoint> hist = new ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            hist.add(new ForgeTelemetrySnapshot.HistoryPoint(
                    1_000_000L + i * 1000L, 1, i, 6.0 - (i - 1) * (3.0 / 59.0), 0, 100, 1, 2000, 50, 0.001));
        }
        ForgeTelemetrySnapshot snap = snapshot(hist, 60, 400, 1, 8, 3.0, 1.0, 12.0, 600.0);
        ForgeSettingsDialog dialog = new ForgeSettingsDialog(null, "SMALL", 8, "Stage 1", 1.0, null, null);
        String html = dialog.generateGraphHtml(snap);

        assertTrue("projection must still be labeled as a measured fit",
                html.contains("Projected (linear fit of last"));
        String projected = firstPolyline(html, "#c084fc");
        assertTrue("projected polyline must exist", projected != null);
        String[] pts = projected.trim().split(" ");
        int lastY = Integer.parseInt(pts[pts.length - 1].split(",")[1]);
        // The plot bottom is y=290 (zero loss). A bounded projection toward target 1.0
        // must stop well above zero instead of running flat along the bottom.
        assertTrue("projection must not plunge to zero/bottom, lastY=" + lastY, lastY < 280);
    }

    private static String firstPolyline(String html, String stroke) {
        Pattern p = Pattern.compile("<polyline points=\"([^\"]*)\"([^>]*)>");
        Matcher m = p.matcher(html);
        while (m.find()) {
            if (m.group(2).contains("stroke=\"" + stroke + "\"")) {
                return m.group(1);
            }
        }
        return null;
    }
}
