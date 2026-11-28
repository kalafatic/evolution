package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import eu.kalafatic.evolution.forge.controller.service.impl.agents.TrainingEtaEstimator;

/**
 * Pure-logic tests for the ETA estimator: confidence classification, initial calibration
 * based estimates, outlier-resistant rolling-window throughput, and honest "unavailable"
 * results when there is no evidence (never fabricated values).
 */
public class TrainingEtaEstimatorTest {

    @Test
    public void confidenceClassificationIsLowMediumHigh() {
        assertEquals("HIGH", TrainingEtaEstimator.classifyConfidence(0.9));
        assertEquals("MEDIUM", TrainingEtaEstimator.classifyConfidence(0.6));
        assertEquals("MEDIUM", TrainingEtaEstimator.classifyConfidence(0.4));
        assertEquals("LOW", TrainingEtaEstimator.classifyConfidence(0.2));
        assertEquals("LOW", TrainingEtaEstimator.classifyConfidence(0.0));
    }

    @Test
    public void initialEstimateFromCalibrationThroughput() {
        // 500 tokens/sec, 50,000 total tokens => 100 seconds.
        TrainingEtaEstimator.EtaEstimate e = TrainingEtaEstimator.initialEstimate(500.0, 50_000L);
        assertTrue(e.isAvailable());
        assertEquals(100.0, e.remainingSeconds, 0.001);
        assertEquals(500.0, e.effectiveTokensPerSec, 0.001);
        assertEquals("initial estimate from calibration is LOW confidence", "LOW", e.confidenceLabel);
        assertEquals("calibration-throughput", e.basis);
    }

    @Test
    public void initialEstimateUnavailableWithoutThroughput() {
        assertFalse(TrainingEtaEstimator.initialEstimate(0.0, 50_000L).isAvailable());
        assertFalse(TrainingEtaEstimator.initialEstimate(-1.0, 50_000L).isAvailable());
        assertFalse(TrainingEtaEstimator.initialEstimate(500.0, 0L).isAvailable());
        assertFalse(TrainingEtaEstimator.initialEstimate(Double.NaN, 50_000L).isAvailable());
    }

    @Test
    public void computeUnavailableWithNoSamples() {
        TrainingEtaEstimator.EtaEstimate e = TrainingEtaEstimator.compute(
                new ArrayList<>(), 0, 0, 1000, 100, System.currentTimeMillis());
        assertFalse(e.isAvailable());
        assertEquals("no-measurements", e.basis);
    }

    @Test
    public void computeUsesMeasuredTokenThroughput() {
        long now = System.currentTimeMillis();
        List<TrainingEtaEstimator.Sample> samples = new ArrayList<>();
        // 2 samples 10s apart, 1000 tokens processed in between => 100 tok/s.
        samples.add(new TrainingEtaEstimator.Sample(now - 10_000, 0, 0, 10_000, 100));
        samples.add(new TrainingEtaEstimator.Sample(now, 1000, 10, 10_000, 100));

        TrainingEtaEstimator.EtaEstimate e = TrainingEtaEstimator.compute(samples, 1000, 10, 10_000, 100, now);
        assertTrue(e.isAvailable());
        assertEquals("measured-token-throughput", e.basis);
        // 9000 remaining tokens at ~100 tok/s => ~90s.
        assertTrue("remaining ~90s", e.remainingSeconds > 80 && e.remainingSeconds < 100);
    }

    @Test
    public void computeIsOutlierResistantWithRollingWindow() {
        long now = System.currentTimeMillis();
        List<TrainingEtaEstimator.Sample> samples = new ArrayList<>();
        samples.add(new TrainingEtaEstimator.Sample(now - 200_000, 0, 0, 100_000, 1000));
        samples.add(new TrainingEtaEstimator.Sample(now - 100_000, 1000, 10, 100_000, 1000));
        // A sudden slow step: only 10 tokens in 100s.
        samples.add(new TrainingEtaEstimator.Sample(now - 1_000, 2000, 20, 100_000, 1000));
        samples.add(new TrainingEtaEstimator.Sample(now, 2010, 21, 100_000, 1000));

        TrainingEtaEstimator.EtaEstimate e = TrainingEtaEstimator.compute(samples, 2010, 21, 100_000, 1000, now);
        // The rolling window (120s) includes the slow step; throughput must remain finite
        // and the estimate must be available (no division-by-zero, no fabricated precision).
        assertTrue("estimate must remain finite", e.isAvailable());
        assertTrue("throughput must be positive", e.effectiveTokensPerSec > 0);
    }
}
