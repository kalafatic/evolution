package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.inference.KVCache;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Diagnostic: training uses the full-sequence forward pass, native inference uses the
 * KV-cached incremental pass. The existing consistency test covers the DEFAULT positional
 * encoding; production models are trained with RoPE. If RoPE + cache divergence exists, a
 * model is trained with one position scheme and decoded with another — which would show up
 * exactly as the observed failure mode (low teacher-forced loss, incoherent free-running
 * generation).
 *
 * <p>This test compares, for a RoPE model, the full-sequence logits against the cached
 * incremental logits for the same sequence, at every position.</p>
 */
public class RopeCacheParityTest {

    private static double maxAbsDiff(float[] a, int aOffset, float[] b, int bOffset, int n) {
        double max = 0.0;
        for (int i = 0; i < n; i++) {
            max = Math.max(max, Math.abs(a[aOffset + i] - b[bOffset + i]));
        }
        return max;
    }

    @Test
    public void ropeModelCachedForwardMatchesFullForward() {
        EvoLlmModel model = new EvoLlmModel(32, 32, 4, 2, 128, 32, "rope");
        int[] sequence = { 1, 5, 7, 3, 9, 11, 2, 4, 6, 8, 10, 12 };

        Tensor full = model.forward(sequence);
        int vocab = model.getVocabSize();
        assertEquals(sequence.length, full.getShape()[0]);

        KVCache cache = new KVCache(2);
        double worst = 0.0;
        int worstPos = -1;
        for (int i = 0; i < sequence.length; i++) {
            Tensor last = model.forwardWithCache(new int[]{ sequence[i] }, cache);
            double diff = maxAbsDiff(full.getData(), i * vocab, last.getData(), 0, vocab);
            if (diff > worst) {
                worst = diff;
                worstPos = i;
            }
        }
        System.out.println("[ROPE-CACHE-PARITY] worst |full - cached| = " + worst + " at position " + worstPos);
        assertTrue("RoPE KV-cached inference must match the training forward pass "
                        + "(worst diff " + worst + " at position " + worstPos + ")",
                worst < 1e-3);
    }

    @Test
    public void ropeModelPrefillThenCachedStepMatchesFullForward() {
        // Reproduce the inference engine's actual call pattern: one prefill call for the
        // whole prompt, then single-token steps.
        EvoLlmModel model = new EvoLlmModel(32, 32, 4, 2, 128, 32, "rope");
        int[] sequence = { 3, 6, 9, 12, 15, 18, 21, 24 };

        Tensor full = model.forward(sequence);
        int vocab = model.getVocabSize();

        KVCache cache = new KVCache(2);
        int prefill = 5;
        int[] prompt = java.util.Arrays.copyOfRange(sequence, 0, prefill);
        Tensor prefillLogits = model.forwardWithCache(prompt, cache);

        double prefillDiff = maxAbsDiff(full.getData(), (prefill - 1) * vocab,
                prefillLogits.getData(), 0, vocab);
        System.out.println("[ROPE-CACHE-PARITY] prefill last-row diff = " + prefillDiff);
        assertTrue("prefill logits must match the training forward at the last prompt position",
                prefillDiff < 1e-3);

        for (int i = prefill; i < sequence.length; i++) {
            Tensor step = model.forwardWithCache(new int[]{ sequence[i] }, cache);
            double diff = maxAbsDiff(full.getData(), i * vocab, step.getData(), 0, vocab);
            System.out.println("[ROPE-CACHE-PARITY] step position " + i + " diff = " + diff);
            assertTrue("cached step at position " + i + " must match the training forward",
                    diff < 1e-3);
        }
    }
}
