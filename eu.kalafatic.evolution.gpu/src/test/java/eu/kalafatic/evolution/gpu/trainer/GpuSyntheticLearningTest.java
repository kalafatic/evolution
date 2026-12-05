package eu.kalafatic.evolution.gpu.trainer;

import org.junit.Assume;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Deterministic synthetic learning test.
 *
 * <p>This is the single most important guard in the Forge training pipeline: it proves
 * that the GPU trainer can actually <em>learn</em> a deliberately simple, fully
 * deterministic pattern (a cyclic next-token task where {@code token[i+1] = (token[i]+1)
 * mod K}). If this test does not reduce the loss far below the uniform baseline
 * {@code ln(vocab)}, then no amount of additional OASST training will ever produce a
 * useful language model — the gradient is broken and must be fixed first.</p>
 *
 * <p>The test deliberately uses a long sequence ({@code seqLen = 256}) because the
 * historical attention-backward defect (softmax probabilities persisted without the
 * {@code 1/sum} denominator) only became fatal at longer sequence lengths: at
 * {@code seqLen <= 32} the corrupt gradient was small enough that the model still
 * learned, while at {@code seqLen >= 256} the loss stayed at or above the uniform
 * baseline. A short-sequence test would therefore give a false "pass" for a trainer
 * that is broken for real workloads.</p>
 *
 * <p>The test is skipped (via {@link Assume}) when no CUDA device is present.</p>
 */
public class GpuSyntheticLearningTest {

    /**
     * A cyclic sequence where every next token is a deterministic function of the
     * previous one. The uniform next-token baseline is {@code ln(vocabSize)}; a working
     * trainer must drive the loss far below that baseline.
     */
    @Test
    public void testDeterministicCycleIsLearned() {
        Assume.assumeTrue("No CUDA device available",
                eu.kalafatic.evolution.gpu.cuda.CudaDevice.isAvailable());

        final int K = 8;          // cycle length == vocab size (only tokens 0..7 are used)
        final int seqLen = 256;   // long enough to expose the attention-backward defect

        GpuTrainingEngine.Config cfg = new GpuTrainingEngine.Config();
        cfg.vocabSize = K;
        cfg.dModel = 32;
        cfg.numHeads = 4;
        cfg.numBlocks = 2;
        cfg.dff = 64;
        cfg.maxSeqLen = 256;
        cfg.epochs = 20;
        cfg.learningRate = 5e-3f;
        cfg.weightDecay = 0.0f; // disable decay for the synthetic task
        cfg.seed = 42;
        cfg.useRoPE = true;

        List<GpuTrainingEngine.Sample> samples = new ArrayList<>();
        // Rotations of the 8-cycle, each length seqLen. Every next token is (prev+1) % 8,
        // independent of position, so a working gradient must learn it quickly.
        for (int s = 0; s < 8; s++) {
            int[] tok = new int[seqLen];
            for (int i = 0; i < seqLen; i++) {
                tok[i] = (s + i) % K;
            }
            samples.add(new GpuTrainingEngine.Sample(tok));
        }

        GpuTrainingEngine engine = new GpuTrainingEngine(cfg);
        GpuTrainingEngine.Result res = engine.train(cfg, samples);

        assertTrue("Training must run on the GPU: " + res.failureReason, res.gpuUsed);
        assertTrue("Loss history must be populated", res.lossHistory != null && !res.lossHistory.isEmpty());

        double first = res.lossHistory.get(0);
        double last = res.finalLoss;
        double uniformBaseline = Math.log(K);

        assertTrue(String.format("Loss must decrease on the deterministic cycle (first=%.4f last=%.4f)",
                first, last), last < first);
        assertTrue(String.format(
                "Trainer must learn the cycle: final loss %.4f must be far below the uniform baseline %.4f",
                last, uniformBaseline), last < uniformBaseline - 1.0);
    }

    /**
     * Sanity check: a freshly initialised model must report a loss near the uniform
     * baseline {@code ln(vocab)}. This anchors the interpretation of the training loss:
     * a value at or above the baseline means "no learning", never "success".
     */
    @Test
    public void testInitialLossIsNearUniformBaseline() {
        Assume.assumeTrue("No CUDA device available",
                eu.kalafatic.evolution.gpu.cuda.CudaDevice.isAvailable());

        final int V = 64;
        GpuTrainingEngine.Config cfg = new GpuTrainingEngine.Config();
        cfg.vocabSize = V;
        cfg.dModel = 32;
        cfg.numHeads = 4;
        cfg.numBlocks = 2;
        cfg.dff = 64;
        cfg.maxSeqLen = 32;
        cfg.epochs = 1;
        cfg.learningRate = 0.0f; // no weight update: measures the init loss only
        cfg.seed = 42;

        List<GpuTrainingEngine.Sample> samples = new ArrayList<>();
        java.util.Random r = new java.util.Random(7);
        for (int s = 0; s < 8; s++) {
            int[] tok = new int[16];
            for (int i = 0; i < 16; i++) tok[i] = r.nextInt(V);
            samples.add(new GpuTrainingEngine.Sample(tok));
        }

        GpuTrainingEngine engine = new GpuTrainingEngine(cfg);
        GpuTrainingEngine.Result res = engine.train(cfg, samples);

        assertTrue("Training must run on the GPU: " + res.failureReason, res.gpuUsed);
        double uniformBaseline = Math.log(V);
        double last = res.finalLoss;
        // Random init with near-zero logits -> cross-entropy ≈ ln(V). Allow generous
        // tolerance for the finite model's slight non-uniformity at init.
        assertEquals("Initial loss must sit near the uniform baseline ln(vocab)",
                uniformBaseline, last, 0.35);
    }
}
