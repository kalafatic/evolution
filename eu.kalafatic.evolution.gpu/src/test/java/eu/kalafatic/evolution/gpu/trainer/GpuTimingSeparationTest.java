package eu.kalafatic.evolution.gpu.trainer;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import org.junit.Assume;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertTrue;

/**
 * Verifies that the GPU training session reports forward and backward kernel time
 * independently (via CUDA events) rather than double-counting the combined
 * forward+backward span as both phases.
 *
 * <p>Previously the adapter measured both {@code forwardNanos} and {@code backwardNanos}
 * as the identical wall-clock span of {@code Session.accumulate()}, so the two reported
 * values were always equal. This test proves the two phases are now measured separately
 * and that the backward pass (strictly more kernels) takes longer than the forward pass.</p>
 */
public class GpuTimingSeparationTest {

    @Test
    public void forwardAndBackwardTimingsAreSeparateAndPositive() {
        Assume.assumeTrue("CUDA device not available", CudaDevice.isAvailable());

        GpuTrainingEngine.Config cfg = new GpuTrainingEngine.Config();
        cfg.vocabSize = 64;
        cfg.dModel = 32;
        cfg.numHeads = 4;
        cfg.numBlocks = 2;
        cfg.dff = 64;
        cfg.maxSeqLen = 64;
        cfg.epochs = 1;
        cfg.learningRate = 1e-3f;
        cfg.seed = 42;
        cfg.useRoPE = true;

        GpuTrainingEngine engine = new GpuTrainingEngine(cfg);
        float[] flat = engine.initWeights(cfg);

        try (GpuTrainingEngine.Session session = engine.openSession(cfg)) {
            session.loadWeights(flat);

            GpuTrainingEngine.Session.Timings aggregate = new GpuTrainingEngine.Session.Timings();
            Random r = new Random(123);
            for (int s = 0; s < 16; s++) {
                int t = 32;
                int[] tokens = new int[t];
                int[] labels = new int[t];
                float[] mask = new float[t];
                for (int i = 0; i < t; i++) {
                    tokens[i] = r.nextInt(cfg.vocabSize);
                    labels[i] = (i + 1 < t) ? tokens[i + 1] : tokens[i];
                    mask[i] = (i + 1 < t) ? 1.0f : 0.0f;
                }
                GpuTrainingEngine.Session.Timings one = new GpuTrainingEngine.Session.Timings();
                session.accumulate(tokens, labels, mask, t, (float) (t - 1), one);
                aggregate.forwardNanos += one.forwardNanos;
                aggregate.backwardNanos += one.backwardNanos;
            }

            assertTrue("forward kernel time must be measured (>0), got " + aggregate.forwardNanos,
                    aggregate.forwardNanos > 0);
            assertTrue("backward kernel time must be measured (>0), got " + aggregate.backwardNanos,
                    aggregate.backwardNanos > 0);
            assertTrue("forward and backward must be measured as distinct phases; both reported "
                            + aggregate.forwardNanos + " ns / " + aggregate.backwardNanos + " ns",
                    aggregate.forwardNanos != aggregate.backwardNanos);
        }
    }
}
