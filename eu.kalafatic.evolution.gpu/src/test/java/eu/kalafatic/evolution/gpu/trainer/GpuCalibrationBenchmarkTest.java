package eu.kalafatic.evolution.gpu.trainer;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Verifies the native GPU training calibration benchmark: it measures real transformer
 * training execution with separated forward/backward/optimizer timings, computes a
 * hardware+workload fingerprint, and persists/retrieves compatible results while
 * rejecting incompatible ones.
 */
public class GpuCalibrationBenchmarkTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static GpuCalibrationBenchmark.Config smallConfig() {
        GpuCalibrationBenchmark.Config c = new GpuCalibrationBenchmark.Config();
        c.engine.vocabSize = 128;
        c.engine.dModel = 32;
        c.engine.numHeads = 4;
        c.engine.numBlocks = 2;
        c.engine.dff = 64;
        c.engine.maxSeqLen = 32;
        c.sequenceLength = 32;
        c.configuredBatchSize = 2;
        c.accumulationSteps = 1;
        c.warmupSteps = 2;
        c.measuredSteps = 10;
        return c;
    }

    @Test
    public void calibrationMeasuresRealTrainingWithSeparatedTimings() {
        Assume.assumeTrue("CUDA device not available", CudaDevice.isAvailable());

        GpuCalibrationResult r = new GpuCalibrationBenchmark().calibrate(smallConfig());

        assertTrue("calibration must be finite: " + r.errors, r.finite);
        assertTrue("GPU name must be populated", !r.gpuName.isEmpty());
        assertTrue("measured steps must match config", r.measuredSteps == 10);
        assertTrue("average step time must be > 0", r.averageStepMs > 0);
        assertTrue("median step time must be > 0", r.medianStepMs > 0);
        assertTrue("p90 step time must be > 0", r.p90StepMs > 0);
        assertTrue("forward time must be measured separately (>0)", r.forwardMs > 0);
        assertTrue("backward time must be measured separately (>0)", r.backwardMs > 0);
        assertTrue("forward and backward must be distinct phases", r.forwardMs != r.backwardMs);
        assertTrue("optimizer time must be measured (>0)", r.optimizerMs > 0);
        assertTrue("tokens/sec must be positive", r.tokensPerSecond > 0);
        assertTrue("samples/sec must be positive", r.samplesPerSecond > 0);
        assertTrue("total VRAM must be reported", r.totalVramBytes > 0);
        assertTrue("peak VRAM must be a non-negative value", r.peakVramBytes >= 0);
        assertTrue("confidence label must be LOW/MEDIUM/HIGH",
                r.confidenceLabel.equals("LOW") || r.confidenceLabel.equals("MEDIUM") || r.confidenceLabel.equals("HIGH"));
    }

    @Test
    public void fingerprintInvalidatesOnWorkloadChange() {
        Assume.assumeTrue("CUDA device not available", CudaDevice.isAvailable());
        GpuCalibrationBenchmark bench = new GpuCalibrationBenchmark();

        GpuCalibrationBenchmark.Config a = smallConfig();
        GpuCalibrationResult ra = bench.calibrate(a);

        GpuCalibrationBenchmark.Config b = smallConfig();
        b.sequenceLength = 16; // different sequence length -> different workload
        GpuCalibrationResult rb = bench.calibrate(b);

        assertFalse("different sequence length must yield a different fingerprint",
                ra.fingerprint().equals(rb.fingerprint()));
        assertFalse("changed workload must not be treated as compatible", ra.isCompatibleWith(rb.fingerprint()));

        GpuCalibrationBenchmark.Config c = smallConfig(); // same as a
        GpuCalibrationResult rc = bench.calibrate(c);
        assertEquals("identical workload must yield the same fingerprint",
                ra.fingerprint(), rc.fingerprint());
        assertTrue("identical workload must be compatible", rc.isCompatibleWith(ra.fingerprint()));
    }

    @Test
    public void storePersistsAndRetrievesCompatibleResult() throws Exception {
        Assume.assumeTrue("CUDA device not available", CudaDevice.isAvailable());
        GpuCalibrationBenchmark bench = new GpuCalibrationBenchmark();

        GpuCalibrationResult r = bench.calibrate(smallConfig());
        assertTrue(r.finite);

        GpuCalibrationStore store = new GpuCalibrationStore(tmp.newFolder("calib").toPath());
        store.save(r);

        GpuCalibrationResult loaded = store.findCompatible(r.fingerprint());
        assertNotNull("compatible result must be retrievable", loaded);
        assertEquals("retrieved result must match fingerprint", r.fingerprint(), loaded.fingerprint());
        assertTrue("retrieved throughput must be preserved", loaded.tokensPerSecond > 0);

        // Incompatible fingerprint must not match.
        assertNull("incompatible fingerprint must not match",
                store.findCompatible("nonexistent|0.0|EVO-CUDA|1|1|1|1|1|1|1|1|1|fp32|adamw|true"));
    }

    @Test
    public void calibrationReportsUnavailableWhenNoCuda() {
        // This is a pure-logic check: without CUDA the result must be non-finite with an error,
        // never a fabricated throughput. Only exercised when CUDA is absent (skipped otherwise).
        if (CudaDevice.isAvailable()) {
            return;
        }
        GpuCalibrationResult r = new GpuCalibrationBenchmark().calibrate(smallConfig());
        assertFalse("no CUDA -> non-finite result", r.finite);
        assertFalse("no CUDA -> errors populated", r.errors.isEmpty());
        assertEquals("no CUDA -> zero throughput", 0.0, r.tokensPerSecond, 0.0);
    }
}
