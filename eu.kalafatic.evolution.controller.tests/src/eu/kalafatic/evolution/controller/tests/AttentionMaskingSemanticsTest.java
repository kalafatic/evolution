package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertTrue;

/**
 * Attention, masking and padding correctness at the production {@link EvoLlmModel} level.
 *
 * <p>The A/B/C/D position/context experiment (RopeVsContextIsolationTest) uses masked padding to
 * place a target sequence at shifted positions. That method is only valid if two facts hold:
 * (1) a token never attends a future token (causal masking), and (2) a masked token contributes
 * nothing to any prediction. These are proven here directly against the production forward path,
 * so the A/B/C/D conclusions cannot be an artifact of a broken mask.</p>
 */
public class AttentionMaskingSemanticsTest {

    private static float[] lastRow(Tensor logits, int vocab) {
        float[] d = logits.getData();
        int seqLen = (int) logits.getShape()[0];
        float[] out = new float[vocab];
        System.arraycopy(d, (seqLen - 1) * vocab, out, 0, vocab);
        return out;
    }

    // 5.1 — Causal masking: a token's logits must not depend on any future token.
    @Test
    public void testCausalMaskingAtModelLevel() {
        EvoLlmModel model = new EvoLlmModel(16, 16, 2, 1, 32, 16, "rope");
        int[] seq = { 2, 5, 8, 3 };
        Tensor base = model.forward(seq);
        float[] baseData = base.getData().clone();

        // Perturb the LAST token (future for positions 0..2) aggressively.
        int[] mod = seq.clone();
        mod[3] = 15;
        Tensor perturbed = model.forward(mod);
        float[] perturbedData = perturbed.getData();

        int vocab = model.getVocabSize();
        int dModel = model.getDModel();
        // Rows 0..2 (all but the last) must be bit-identical regardless of the future token.
        double maxDiff = 0.0;
        for (int t = 0; t < 3; t++) {
            for (int v = 0; v < vocab; v++) {
                maxDiff = Math.max(maxDiff, Math.abs(baseData[t * vocab + v] - perturbedData[t * vocab + v]));
            }
        }
        assertTrue("causal masking violated: earlier logits depend on a future token (maxDiff=" + maxDiff + ")",
                maxDiff < 1e-5);
        System.out.println("[ATTN-CAUSAL] future-token perturbation leaves earlier logits unchanged (maxDiff=" + maxDiff + ")");
        // sanity: dModel is used to keep the helper meaningful
        assertTrue(dModel > 0);
    }

    // 5.2 — Masked padding contributes nothing: valid-token logits are unchanged when masked
    // padding is prepended (positions shift, but RoPE is relative and masked tokens are inert).
    @Test
    public void testMaskedPaddingDoesNotInfluencePredictions() {
        EvoLlmModel model = new EvoLlmModel(16, 16, 2, 1, 32, 24, "rope");
        int vocab = model.getVocabSize();

        int[] valid = { 3, 7, 2, 9 };
        Tensor plain = model.forward(valid);
        float[] plainLogits = lastRow(plain, vocab);

        // Left padding of 4 masked tokens; valid tokens shifted to positions 4..7.
        int padLen = 4;
        int[] padded = new int[padLen + valid.length];
        float[] mask = new float[padLen + valid.length];
        for (int i = 0; i < padLen; i++) { padded[i] = 0; mask[i] = 0.0f; }
        for (int i = 0; i < valid.length; i++) { padded[padLen + i] = valid[i]; mask[padLen + i] = 1.0f; }
        Tensor masked = model.forward(padded, mask);
        float[] maskedLogits = lastRow(masked, vocab);

        double maxDiff = 0.0;
        for (int v = 0; v < vocab; v++) maxDiff = Math.max(maxDiff, Math.abs(plainLogits[v] - maskedLogits[v]));
        assertTrue("masked left-padding must not change the last-token logits (maxDiff=" + maxDiff + ")",
                maxDiff < 1e-4);

        // The padding token CONTENT must be irrelevant: swap pad ids to a different valid id.
        for (int i = 0; i < padLen; i++) padded[i] = 6;
        Tensor masked2 = model.forward(padded, mask);
        float[] masked2Logits = lastRow(masked2, vocab);
        double maxDiff2 = 0.0;
        for (int v = 0; v < vocab; v++) maxDiff2 = Math.max(maxDiff2, Math.abs(maskedLogits[v] - masked2Logits[v]));
        assertTrue("masked padding content must be irrelevant (maxDiff=" + maxDiff2 + ")", maxDiff2 < 1e-6);
        System.out.println("[ATTN-PAD] masked left-padding leaves logits unchanged (maxDiff=" + maxDiff
                + "), pad content irrelevant (maxDiff=" + maxDiff2 + ")");
    }

    // 5.3 — Mask semantics and numerical stability: 0.0 masks, 1.0 attends; edge cases
    // (single valid token, all masked) must produce finite logits with no NaN/Inf.
    @Test
    public void testMaskSemanticsAndNumericalStability() {
        EvoLlmModel model = new EvoLlmModel(16, 16, 2, 1, 32, 16, "rope");
        int vocab = model.getVocabSize();

        // Single valid token, no mask: finite.
        Tensor single = model.forward(new int[]{ 4 });
        assertFinite(single.getData(), "single-token forward");

        // Single valid token with one masked lead.
        int[] s2 = { 0, 4 };
        float[] m2 = { 0.0f, 1.0f };
        Tensor s2t = model.forward(s2, m2);
        assertFinite(s2t.getData(), "masked-lead forward");

        // All positions masked: must not produce NaN/Inf (the implementation zeroes the
        // softmax row when nothing is attendable).
        int[] s3 = { 4, 5, 6 };
        float[] m3 = { 0.0f, 0.0f, 0.0f };
        Tensor s3t = model.forward(s3, m3);
        assertFinite(s3t.getData(), "all-masked forward");

        // Mixed padding: left masked, middle valid, right masked.
        int[] s4 = { 0, 4, 5, 0 };
        float[] m4 = { 0.0f, 1.0f, 1.0f, 0.0f };
        Tensor s4t = model.forward(s4, m4);
        assertFinite(s4t.getData(), "mixed-padding forward");

        // Right-masked position must not affect earlier (valid) positions: compare a valid
        // sequence with itself plus a trailing masked token.
        int[] s5 = { 4, 5, 6 };
        Tensor s5t = model.forward(s5);
        int[] s6 = { 4, 5, 6, 0 };
        float[] m6 = { 1.0f, 1.0f, 1.0f, 0.0f };
        Tensor s6t = model.forward(s6, m6);
        float[] d5 = s5t.getData();
        float[] d6 = s6t.getData();
        double maxDiff = 0.0;
        for (int t = 0; t < 3; t++) {
            for (int v = 0; v < vocab; v++) {
                maxDiff = Math.max(maxDiff, Math.abs(d5[t * vocab + v] - d6[t * vocab + v]));
            }
        }
        assertTrue("trailing masked token must not alter earlier logits (maxDiff=" + maxDiff + ")", maxDiff < 1e-4);
        System.out.println("[ATTN-MASK] single/all-masked/mixed masks finite; trailing mask inert (maxDiff=" + maxDiff + ")");
    }

    private static void assertFinite(float[] data, String label) {
        for (float v : data) {
            assertTrue(label + " produced NaN/Inf", Float.isFinite(v));
        }
    }
}
