package eu.kalafatic.evolution.gpu.trainer;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import org.junit.Assume;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.*;

/**
 * Verifies the GPU optimizer-state persistence mechanism used by checkpoint save/restore:
 * AdamW moments can be downloaded from one session and uploaded into a fresh session, and
 * the optimizer step counter is restored, so an interrupted GPU run can resume rather than
 * silently restart from initialization.
 */
public class GpuCheckpointStateTest {

    @Test
    public void momentsAndStepCounterRoundTripAcrossSessions() {
        Assume.assumeTrue("CUDA device not available", CudaDevice.isAvailable());

        GpuTrainingEngine.Config cfg = new GpuTrainingEngine.Config();
        cfg.vocabSize = 64;
        cfg.dModel = 32;
        cfg.numHeads = 4;
        cfg.numBlocks = 2;
        cfg.dff = 64;
        cfg.maxSeqLen = 32;
        cfg.epochs = 1;
        cfg.learningRate = 1e-3f;
        cfg.seed = 42;

        GpuTrainingEngine engine = new GpuTrainingEngine(cfg);
        float[] flat = engine.initWeights(cfg);
        int totalParams = flat.length;

        float[] mA, vA;
        int stepA;
        try (GpuTrainingEngine.Session a = engine.openSession(cfg)) {
            a.loadWeights(flat);
            Random r = new Random(7);
            for (int s = 0; s < 3; s++) {
                int t = 16;
                int[] toks = new int[t], labs = new int[t];
                float[] msk = new float[t];
                for (int i = 0; i < t; i++) {
                    toks[i] = r.nextInt(cfg.vocabSize);
                    labs[i] = (i + 1 < t) ? toks[i + 1] : toks[i];
                    msk[i] = (i + 1 < t) ? 1.0f : 0.0f;
                }
                a.accumulate(toks, labs, msk, t, (float) (t - 1));
                a.optimizerStep();
            }
            mA = new float[totalParams];
            vA = new float[totalParams];
            a.downloadMoments(mA, vA);
            stepA = a.getStepCount();
        }

        assertEquals("three optimizer steps executed", 3, stepA);
        boolean anyNonZero = false;
        for (int i = 0; i < totalParams; i++) if (mA[i] != 0.0f || vA[i] != 0.0f) { anyNonZero = true; break; }
        assertTrue("moments must be non-zero after optimizer steps", anyNonZero);

        // Fresh session (simulated restart): restore moments + step counter.
        try (GpuTrainingEngine.Session b = engine.openSession(cfg)) {
            b.loadWeights(flat);
            b.loadMoments(mA, vA);
            b.setStepCount(stepA);

            float[] mB = new float[totalParams];
            float[] vB = new float[totalParams];
            b.downloadMoments(mB, vB);
            assertArrayEquals("first moments must round-trip", mA, mB, 0.0f);
            assertArrayEquals("second moments must round-trip", vA, vB, 0.0f);
            assertEquals("step counter must round-trip", stepA, b.getStepCount());
        }
    }
}
