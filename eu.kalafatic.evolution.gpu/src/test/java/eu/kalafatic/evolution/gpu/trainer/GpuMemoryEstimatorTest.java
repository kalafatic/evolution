package eu.kalafatic.evolution.gpu.trainer;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Pure-logic tests for the GPU memory estimator: it accounts for parameters, gradients,
 * AdamW moments and per-sequence activation scratch, applies a safety margin, and reports
 * whether the configuration fits the available VRAM. No CUDA device is required.
 */
public class GpuMemoryEstimatorTest {

    @Test
    public void smallProfileEstimateIsPositiveAndConsistent() {
        int totalParams = 48_923_136; // SMALL
        long available = 10L * 1024 * 1024 * 1024; // 10 GiB

        GpuMemoryEstimator.MemoryEstimate e = GpuMemoryEstimator.estimate(
                totalParams, 15000, 512, 8, 8, 2048, 1024, available);

        assertEquals("params = totalParams * 4 bytes", (long) totalParams * 4L, e.paramBytes);
        assertEquals("gradients = totalParams * 4 bytes", (long) totalParams * 4L, e.gradBytes);
        assertEquals("moments = 2 * totalParams * 4 bytes", 2L * totalParams * 4L, e.momentBytes);
        assertTrue("activation scratch must be positive for seqLen 1024", e.activationBytes > 0);
        assertTrue("total = sum of components", e.totalBytes == e.paramBytes + e.gradBytes
                + e.momentBytes + e.activationBytes + (long) totalParams * 4L);
        assertTrue("SMALL at seqLen 1024 must fit in 10 GiB", e.fits);
        assertTrue("margin must be positive when it fits", e.marginBytes > 0);
    }

    @Test
    public void insufficientVramDoesNotFit() {
        int totalParams = 48_923_136;
        long available = 512L * 1024 * 1024; // only 512 MiB available

        GpuMemoryEstimator.MemoryEstimate e = GpuMemoryEstimator.estimate(
                totalParams, 15000, 512, 8, 8, 2048, 1024, available);

        assertFalse("SMALL cannot fit in 512 MiB", e.fits);
        assertTrue("margin must be negative when it does not fit", e.marginBytes < 0);
    }

    @Test
    public void safetyMarginReservesHeadroom() {
        int totalParams = 1_000_000;
        long available = 1_000_000_000L; // 1 GB
        GpuMemoryEstimator.MemoryEstimate e = GpuMemoryEstimator.estimate(
                totalParams, 256, 64, 4, 2, 128, 64, available);
        // usable = available * (1 - 0.10)
        assertEquals("usable VRAM reserves 10% safety margin",
                (long) (available * (1.0 - GpuMemoryEstimator.SAFETY_MARGIN_FRACTION)), e.usableBytes);
    }
}
