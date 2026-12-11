package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Production CPU/GPU parity test: proves that the {@link GpuTrainingAdapter} bridges the
 * verified CPU {@link EvoLlmModel} to the verified CUDA {@link GpuTrainingEngine} with an
 * identical weight layout, so GPU training optimizes the SAME model the CPU reference
 * implements.
 *
 * <p>The kernel-level parity (GpuTrainingEngine vs an independent CPU reference) is already
 * covered by {@code GpuTrainingFunctionalTest} in the GPU module; this test closes the
 * remaining gap — that {@code EvoLlmModel.parameters()} (as flattened by the adapter) maps
 * 1:1 onto the GPU engine's flat weight layout.</p>
 */
public class GpuAdapterCpuParityTest {

    private static GpuTrainingEngine.Config buildConfig(EvoLlmModel m) {
        GpuTrainingEngine.Config c = new GpuTrainingEngine.Config();
        c.vocabSize = m.getVocabSize();
        c.dModel = m.getDModel();
        c.numHeads = m.getNumHeads();
        c.numBlocks = m.getNumBlocks();
        c.dff = m.getDff();
        c.maxSeqLen = Math.max(1, m.getMaxSeqLen());
        c.useRoPE = m.getArchitecture().usesRoPE();
        return c;
    }

    @Test
    public void testCpuModelForwardMatchesGpuEngineForwardWithSameWeights() {
        Assume.assumeTrue("No CUDA device available", CudaDevice.isAvailable());

        // Untied-embedding model (separate lmHead), matching the GPU engine's layout.
        EvoLlmModel model = new EvoLlmModel(32, 16, 2, 1, 32, 16, "rope");
        GpuTrainingAdapter adapter = new GpuTrainingAdapter(model);
        GpuTrainingEngine.Config cfg = buildConfig(model);
        GpuTrainingEngine engine = new GpuTrainingEngine(cfg);

        // Use the GPU engine's own deterministic init as the single source of truth, then
        // restore it into the CPU model via the adapter. If the weight layouts disagree,
        // the restored model will not match the engine and this test fails.
        float[] flat = engine.initWeights(cfg);
        assertEquals("flattened CPU parameter count must equal the GPU flat weight count",
                flat.length, adapter.flattenWeights().length);

        adapter.restoreWeights(flat);

        int[] tokens = { 1, 5, 9, 3, 7, 2, 8, 4, 6, 0, 10, 11 };
        Tensor cpuLogits = model.forward(tokens);                 // [seqLen, vocab]
        float[] gpuLogits = engine.forwardLogits(cfg, flat, tokens); // [seqLen*vocab]

        int seqLen = tokens.length;
        int vocab = model.getVocabSize();
        assertEquals(seqLen * vocab, gpuLogits.length);

        float[] cpuData = cpuLogits.getData();
        double maxAbsDiff = 0.0;
        for (int i = 0; i < gpuLogits.length; i++) {
            double diff = Math.abs(cpuData[i] - gpuLogits[i]);
            maxAbsDiff = Math.max(maxAbsDiff, diff);
        }
        assertTrue("CPU EvoLlmModel forward must match GPU GpuTrainingEngine forward "
                + "(max abs diff " + maxAbsDiff + ")", maxAbsDiff < 1e-3);

        System.out.println("[GPU-CPU-PARITY] EvoLlmModel.forward == GpuTrainingEngine.forwardLogits "
                + "(maxAbsDiff=" + maxAbsDiff + ", weights=" + flat.length + ", tokens=" + seqLen + ")");
    }
}
