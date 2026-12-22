package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.math.core.SimpleTensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;
import org.junit.Assume;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Regression test for the CUDA sequential-session backward defects:
 * (a) output-norm backward reused dFinal as both forward input and upstream gradient;
 * (b) attention-norm backward received the forward normalized activations instead of
 *     the attention input gradient (b_dN1b instead of b_dN1grad);
 * (c) weight-gradient GEMMs overwrote dGrad instead of accumulating across samples.
 * These made multi-sample/masked GPU training silently diverge from CPU gradients.
 */
public class ForgeGpuBackwardAccumulationRegressionTest {

    @Test
    public void maskedMultiSampleAccumulationMatchesCpu() {
        Assume.assumeTrue("No CUDA device available", CudaDevice.isAvailable());
        final int V = 32, D = 16, H = 2, L = 1, F = 32;
        GpuTrainingEngine.Config cfg = new GpuTrainingEngine.Config();
        cfg.vocabSize = V; cfg.dModel = D; cfg.numHeads = H; cfg.numBlocks = L; cfg.dff = F;
        cfg.maxSeqLen = 32; cfg.useRoPE = true; cfg.seed = 42;
        cfg.learningRate = 1e-3f; cfg.weightDecay = 0.0f; cfg.maxGradNorm = 1.0f; cfg.clipFactor = 0.0f;

        EvoLlmArchitecture arch = new EvoLlmArchitecture(V, D, H, L, F, 32, "rope");
        EvoLlmModel model = new EvoLlmModel(arch);
        GpuTrainingAdapter adapter = new GpuTrainingAdapter(model);
        GpuTrainingEngine engine = new GpuTrainingEngine(cfg);
        float[] flat = engine.initWeights(cfg);
        adapter.restoreWeights(flat);

        int[] tok1 = {3, 7, 11, 15, 19, 23, 27, 31, 5, 9, 13, 17};
        int[] lab1 = {7, 11, 15, 19, 23, 27, 31, 5, 9, 13, 17, 2};
        float[] mask1 = new float[12];
        for (int i = 9; i < 12; i++) mask1[i] = 1f; // only answer positions supervised
        int[] tok2 = {4, 8, 12, 16, 20, 24, 28, 6, 10, 14};
        int[] lab2 = {8, 12, 16, 20, 24, 28, 6, 10, 14, 2};
        float[] mask2 = new float[10];
        for (int i = 7; i < 10; i++) mask2[i] = 1f;
        float totalValid = 3f + 3f;

        // GPU: two accumulate() calls contribute to one optimizer step.
        float gpuLoss;
        float[] gpuAfter;
        try (GpuTrainingEngine.Session s = engine.openSession(cfg)) {
            s.loadWeights(flat);
            gpuLoss = s.accumulate(tok1, lab1, mask1, tok1.length, totalValid, null)
                    + s.accumulate(tok2, lab2, mask2, tok2.length, totalValid, null);
            s.optimizerStep();
            gpuAfter = new float[flat.length];
            s.downloadWeights(gpuAfter);
        }

        // CPU: same two samples, same MEAN_PER_TOKEN normalization, same optimizer.
        adapter.restoreWeights(flat);
        for (Tensor p : model.parameters()) p.zeroGrad();
        double cpuLoss = 0.0;
        cpuLoss += backwardSample(model, tok1, lab1, mask1, totalValid);
        cpuLoss += backwardSample(model, tok2, lab2, mask2, totalValid);
        EvoLlmTrainer.ModelParameterGroups groups = EvoLlmTrainer.ModelParameterGroups.fromModel(model);
        EvoLlmTrainer.EmbeddedAdamW opt = new EvoLlmTrainer.EmbeddedAdamW(1e-3f, 0.9f, 0.95f, 1e-8f, 0.0f);
        opt.step(groups, 1.0f);
        float[] cpuAfter = adapter.flattenWeights();

        double maxWeightDiff = 0.0;
        for (int i = 0; i < cpuAfter.length; i++) {
            maxWeightDiff = Math.max(maxWeightDiff, Math.abs(gpuAfter[i] - cpuAfter[i]));
        }
        assertEquals("raw masked loss must match CPU", cpuLoss, gpuLoss, 1e-4);
        assertTrue("GPU multi-sample masked gradient/AdamW step must match CPU (maxDiff=" + maxWeightDiff + ")",
                maxWeightDiff < 1e-4);
    }

    private static double backwardSample(EvoLlmModel model, int[] tok, int[] lab, float[] mask, float norm) {
        float[] att = new float[tok.length];
        Arrays.fill(att, 1.0f);
        Tensor logits = model.forward(tok, att);
        float[] ld = logits.getData();
        int V = model.getVocabSize();
        int T = tok.length;
        float[] dl = new float[T * V];
        double loss = 0.0;
        for (int t = 0; t < T; t++) {
            if (mask[t] == 0.0f) continue;
            int off = t * V;
            float max = Float.NEGATIVE_INFINITY;
            for (int v = 0; v < V; v++) max = Math.max(max, ld[off + v]);
            float se = 0.0f;
            for (int v = 0; v < V; v++) se += (float) Math.exp(ld[off + v] - max);
            float lse = max + (float) Math.log(se);
            loss += lse - ld[off + lab[t]];
            for (int v = 0; v < V; v++) {
                float p = (float) Math.exp(ld[off + v] - lse);
                float target = (v == lab[t]) ? 1.0f : 0.0f;
                dl[off + v] = (p - target) * mask[t] / norm;
            }
        }
        SimpleTensor dLogits = new SimpleTensor(new long[]{T, V});
        System.arraycopy(dl, 0, dLogits.getData(), 0, dl.length);
        model.backward(dLogits);
        return loss;
    }
}
