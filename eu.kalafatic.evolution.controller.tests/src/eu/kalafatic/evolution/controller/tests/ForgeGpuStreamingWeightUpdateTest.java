package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Assume;
import org.junit.Test;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;

/**
 * Regression for a critical export defect: the STREAMING GPU train path restored the
 * best weights only into the device session and never copied them back to the host model.
 * The host model (used to build the .evo artifact) therefore kept its PRE-training weights.
 * This test proves the host model actually changes after a streaming GPU run.
 */
public class ForgeGpuStreamingWeightUpdateTest {

    private static TrainingSample sample(int[] ids, int vocab) {
        int len = ids.length;
        int[] labels = new int[len];
        boolean[] mask = new boolean[len];
        float[] att = new float[len];
        for (int i = 0; i < len; i++) {
            labels[i] = (i + 1 < len) ? ids[i + 1] : (ids[i] + 1) % vocab;
            mask[i] = true;
            att[i] = 1.0f;
        }
        return new TrainingSample(ids, labels, mask, att);
    }

    private static double maxAbsDiff(float[] a, float[] b) {
        double m = 0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            m = Math.max(m, Math.abs(a[i] - b[i]));
        }
        return m;
    }

    @Test
    public void testStreamingGpuTrainingUpdatesHostModel() throws Exception {
        int vocab = 64, dModel = 32, heads = 2, blocks = 1, dff = 64, seq = 32;
        EvoLlmModel model = new EvoLlmModel(vocab, dModel, heads, blocks, dff, seq, "rope");

        GpuTrainingAdapter gpu;
        try {
            gpu = new GpuTrainingAdapter(model);
            gpu.setMicroBatchSize(1);
            gpu.setAccumulationSteps(1);
            gpu.setCaptureCheckpointEnabled(true);
        } catch (Throwable t) {
            Assume.assumeNoException("EVO-CUDA runtime unavailable in this JVM", t);
            return;
        }

        List<TrainingSample> samples = new ArrayList<>();
        for (int s = 0; s < 16; s++) {
            int[] ids = new int[seq];
            for (int i = 0; i < seq; i++) ids[i] = (s * 7 + i * 3) % vocab;
            samples.add(sample(ids, vocab));
        }

        float[] before = gpu.flattenWeights().clone();
        gpu.train((Iterable<TrainingSample>) samples, Collections.<TrainingSample>emptyList(), 1);
        float[] after = gpu.flattenWeights();

        assertTrue("optimizer steps must execute", gpu.getOptimizerStepsExecuted() > 0);
        double diff = maxAbsDiff(before, after);
        System.out.println("[GPU-HOST] stepCount=" + gpu.getOptimizerStepsExecuted()
                + " hostWeightDelta=" + diff);
        assertTrue("the host model must receive the GPU-trained weights "
                + "(otherwise the exported artifact is the pre-training model); delta=" + diff,
                diff > 1e-6);

        // Checkpoint capture must contain the real optimizer step and AdamW moments.
        TrainingCheckpoint cp = gpu.captureCheckpoint("gpu-host-test", "m", 1, 0f, 0f, "", Collections.emptyMap());
        assertEquals("checkpoint must record the real optimizer step count",
                gpu.getOptimizerStepsExecuted(), cp.getTotalOptimizerSteps());
        assertTrue("checkpoint must record processed tokens", cp.getProcessedTokens() > 0);
        Map<String, float[]> outM = new HashMap<>();
        Map<String, float[]> outV = new HashMap<>();
        cp.restoreInto(model, outM, outV);
        boolean anyMomentNonZero = false;
        for (float[] vals : outM.values()) {
            for (float x : vals) {
                if (x != 0.0f) { anyMomentNonZero = true; break; }
            }
            if (anyMomentNonZero) break;
        }
        assertTrue("checkpoint must carry real AdamW first moments, not zeros", anyMomentNonZero);
        System.out.println("[GPU-HOST] checkpointSteps=" + cp.getTotalOptimizerSteps()
                + " processedTokens=" + cp.getProcessedTokens() + " momentsNonZero=" + anyMomentNonZero);
    }
}
