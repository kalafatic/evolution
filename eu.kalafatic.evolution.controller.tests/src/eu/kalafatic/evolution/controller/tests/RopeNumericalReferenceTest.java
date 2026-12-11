package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.model.llm.RoPEPositionalEncoding;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Independent numerical reference for the RoPE rotary positional encoding.
 *
 * <p>The production {@link RoPEPositionalEncoding} is verified here against a hand-written
 * reference computed directly from the documented rotation equations — NOT by reusing the
 * production implementation as its own oracle:</p>
 *
 * <pre>
 *   theta_i = base^(-2i/headDim), base = 10000
 *   x'[2i]   = x[2i] * cos(p*theta_i) - x[2i+1] * sin(p*theta_i)
 *   x'[2i+1] = x[2i] * sin(p*theta_i) + x[2i+1] * cos(p*theta_i)
 * </pre>
 *
 * <p>It also verifies the defining property that makes RoPE positional <em>relative</em>: the
 * dot product (q_i . k_j) depends only on the relative offset (j - i), so a uniform shift of
 * every position must leave all attention scores unchanged.</p>
 */
public class RopeNumericalReferenceTest {

    private static final float BASE = 10000.0f;

    /** Independent reference rotation, computed straight from the equations. */
    private static float[] rotateReference(float[] data, int dModel, int numHeads, int seqLen, int startPos) {
        int headDim = dModel / numHeads;
        int pairs = headDim / 2;
        float[] out = data.clone();
        for (int r = 0; r < seqLen; r++) {
            int pos = startPos + r;
            for (int h = 0; h < numHeads; h++) {
                int headBase = r * dModel + h * headDim;
                for (int i = 0; i < pairs; i++) {
                    double theta = pos / Math.pow(BASE, (2.0 * i) / headDim);
                    float cos = (float) Math.cos(theta);
                    float sin = (float) Math.sin(theta);
                    int idx = headBase + 2 * i;
                    float x0 = out[idx];
                    float x1 = out[idx + 1];
                    out[idx] = x0 * cos - x1 * sin;
                    out[idx + 1] = x0 * sin + x1 * cos;
                }
            }
        }
        return out;
    }

    private static double dotRow(float[] q, int dModel, int i, float[] k, int j) {
        double sum = 0.0;
        for (int d = 0; d < dModel; d++) sum += q[i * dModel + d] * k[j * dModel + d];
        return sum;
    }

    /** Attention score of query at position p+1 attending key at position p (relative offset -1). */
    private static double relativeScore(RoPEPositionalEncoding rope, float[] q, float[] k,
                                        int dModel, int numHeads, int seqLen, int p) {
        float[] qq = q.clone();
        float[] kk = k.clone();
        rope.rotateInPlace(qq, dModel, numHeads, seqLen, p);
        rope.rotateInPlace(kk, dModel, numHeads, seqLen, p);
        return dotRow(qq, dModel, 1, kk, 0);
    }

    // 4.6 — Independent RoPE reference: production rotation must equal hand-computed rotation.
    @Test
    public void testRopeRotationMatchesIndependentReference() {
        int dModel = 16, numHeads = 4, seqLen = 5, maxSeqLen = 32;
        int headDim = dModel / numHeads;
        RoPEPositionalEncoding rope = new RoPEPositionalEncoding(maxSeqLen, headDim);

        Random r = new Random(7);
        float[] data = new float[seqLen * dModel];
        for (int i = 0; i < data.length; i++) data[i] = r.nextFloat() * 2.0f - 1.0f;

        float[] prod = data.clone();
        rope.rotateInPlace(prod, dModel, numHeads, seqLen, 0);

        float[] ref = rotateReference(data, dModel, numHeads, seqLen, 0);

        double maxDiff = 0.0;
        for (int i = 0; i < prod.length; i++) maxDiff = Math.max(maxDiff, Math.abs(prod[i] - ref[i]));
        assertTrue("RoPE rotation must match independent reference (maxDiff=" + maxDiff + ")", maxDiff < 1e-5);
        System.out.println("[ROPE-REF] production rotation vs hand reference: maxAbsDiff=" + maxDiff);
    }

    // 4.1 / 4.2 — Uniform shift invariance: relative attention must be preserved under a
    // uniform position shift of every query and key.
    @Test
    public void testRopeUniformShiftInvariance() {
        int dModel = 16, numHeads = 4, seqLen = 6, maxSeqLen = 64;
        int headDim = dModel / numHeads;
        RoPEPositionalEncoding rope = new RoPEPositionalEncoding(maxSeqLen, headDim);

        Random r = new Random(11);
        float[] q = new float[seqLen * dModel];
        float[] k = new float[seqLen * dModel];
        for (int i = 0; i < q.length; i++) { q[i] = r.nextFloat() * 2 - 1; k[i] = r.nextFloat() * 2 - 1; }

        float[] q0 = q.clone(), k0 = k.clone();
        float[] qs = q.clone(), ks = k.clone();
        rope.rotateInPlace(q0, dModel, numHeads, seqLen, 0);
        rope.rotateInPlace(k0, dModel, numHeads, seqLen, 0);
        int shift = 6;
        rope.rotateInPlace(qs, dModel, numHeads, seqLen, shift);
        rope.rotateInPlace(ks, dModel, numHeads, seqLen, shift);

        double maxDiff = 0.0;
        for (int i = 0; i < seqLen; i++) {
            for (int j = 0; j < seqLen; j++) {
                double a = dotRow(q0, dModel, i, k0, j);
                double b = dotRow(qs, dModel, i, ks, j);
                maxDiff = Math.max(maxDiff, Math.abs(a - b));
            }
        }
        assertTrue("uniform RoPE shift must preserve all attention scores (maxDiff=" + maxDiff + ")",
                maxDiff < 1e-4);
        System.out.println("[ROPE-SHIFT] uniform position shift (" + 0 + " -> " + shift
                + ") attention maxAbsDiff=" + maxDiff);
    }

    // 4.2 — Relative-distance preservation: same relative offset (1) at (0,1), (6,7), (20,21)
    // must give the same attention score.
    @Test
    public void testRopeRelativeDistancePreservation() {
        int dModel = 8, numHeads = 2, seqLen = 2, maxSeqLen = 64;
        int headDim = dModel / numHeads;
        RoPEPositionalEncoding rope = new RoPEPositionalEncoding(maxSeqLen, headDim);

        Random r = new Random(3);
        float[] q = new float[seqLen * dModel];
        float[] k = new float[seqLen * dModel];
        for (int i = 0; i < q.length; i++) { q[i] = r.nextFloat() * 2 - 1; k[i] = r.nextFloat() * 2 - 1; }

        double s01 = relativeScore(rope, q, k, dModel, numHeads, seqLen, 0);
        double s67 = relativeScore(rope, q, k, dModel, numHeads, seqLen, 6);
        double s2021 = relativeScore(rope, q, k, dModel, numHeads, seqLen, 20);
        assertTrue("relative-distance scores must match across absolute positions", Math.abs(s01 - s67) < 1e-4);
        assertTrue("relative-distance scores must match across absolute positions", Math.abs(s01 - s2021) < 1e-4);
        System.out.println("[ROPE-DIST] scores at (0,1)=" + s01 + " (6,7)=" + s67 + " (20,21)=" + s2021);
    }

    // 4.5 — Position boundary handling: position 0/1 valid; beyond maxSeqLen must throw;
    // head-dimension mismatch must throw.
    @Test
    public void testRopeBoundaryHandling() {
        int maxSeqLen = 8, headDim = 4, dModel = 8, numHeads = 2;
        RoPEPositionalEncoding rope = new RoPEPositionalEncoding(maxSeqLen, headDim);

        // Position 0,1 valid.
        float[] ok = new float[2 * dModel];
        rope.rotateInPlace(ok, dModel, numHeads, 2, 0);
        rope.rotateInPlace(ok, dModel, numHeads, 2, 1);

        // startPos + seqLen > maxSeqLen must be rejected.
        try {
            rope.rotateInPlace(new float[2 * dModel], dModel, numHeads, 2, maxSeqLen); // 8+2=10 > 8
            fail("expected IllegalArgumentException for positions beyond maxSeqLen");
        } catch (IllegalArgumentException expected) {
            // ok
        }

        // Negative start position must be rejected.
        try {
            rope.rotateInPlace(new float[2 * dModel], dModel, numHeads, 2, -1);
            fail("expected IllegalArgumentException for negative start position");
        } catch (IllegalArgumentException expected) {
            // ok
        }

        // Head-dimension mismatch must be rejected.
        try {
            rope.rotateInPlace(new float[2 * dModel], dModel, numHeads + 1, 2, 0); // headDim becomes 8/3
            fail("expected IllegalArgumentException for head-dimension mismatch");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        System.out.println("[ROPE-BOUND] position 0/1 accepted; beyond-limit, negative, and head-mismatch rejected");
    }
}
