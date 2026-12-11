package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * CPU-only reference parity: verifies that {@link EvoLlmModel#forward} (the production CPU
 * model, whose weights are flattened and trained by the CUDA engine via
 * {@code GpuTrainingAdapter}) implements EXACTLY the transformer math that the CUDA kernels
 * implement (independently proven correct by {@code CpuReference} in the GPU module).
 *
 * <p>The reference below is a plain-Java mirror of the GPU engine's forward math: embedding
 * → per-block [RMSNorm → QKV → RoPE(NeoX) → causal scaled-dot-product attention → output
 * projection → residual] → [RMSNorm → W1/W3 → SwiGLU → W2 → residual] → output RMSNorm →
 * lmHead. It consumes the SAME flat weight layout the adapter produces by concatenating
 * {@code EvoLlmModel#parameters()}.</p>
 */
public class EvoLlmModelReferenceParityTest {

    private final int V = 32, D = 16, H = 2, L = 1, F = 32;
    private final int qkv = D * D, w1 = D * F, w2 = F * D, norm = D;

    private int[] offsets(int b) {
        int emb = V * D;
        int perBlock = norm + 4 * qkv + norm + 2 * w1 + w2;
        int oAttnNorm = emb + b * perBlock;
        int oWQ = oAttnNorm + norm, oWK = oWQ + qkv, oWV = oWK + qkv, oWO = oWV + qkv;
        int oFfnNorm = oWO + qkv, oW1 = oFfnNorm + norm, oW3 = oW1 + w1, oW2 = oW3 + w1;
        int oOutNorm = emb + L * perBlock;
        int oHead = oOutNorm + norm;
        return new int[]{ oAttnNorm, oWQ, oWK, oWV, oWO, oFfnNorm, oW1, oW3, oW2, oOutNorm, oHead };
    }

    private float[] rmsnorm(float[] x, float[] w, int wOff, int T, int dim) {
        float[] y = new float[T * dim];
        for (int r = 0; r < T; r++) {
            float sumSq = 0;
            for (int i = 0; i < dim; i++) { float v = x[r * dim + i]; sumSq += v * v; }
            float rms = (float) Math.sqrt(sumSq / dim + 1e-5f);
            for (int i = 0; i < dim; i++) y[r * dim + i] = (x[r * dim + i] / rms) * w[wOff + i];
        }
        return y;
    }

    private float[] matmul(float[] A, float[] B, int bOff, int M, int N, int K) {
        float[] C = new float[M * N];
        for (int r = 0; r < M; r++)
            for (int c = 0; c < N; c++) {
                float s = 0;
                for (int k = 0; k < K; k++) s += A[r * K + k] * B[bOff + k * N + c];
                C[r * N + c] = s;
            }
        return C;
    }

    private void rope(float[] data, int T, int dim, int heads) {
        int HD = dim / heads, pairs = HD / 2;
        for (int r = 0; r < T; r++)
            for (int h = 0; h < heads; h++) {
                int base = r * dim + h * HD;
                for (int i = 0; i < pairs; i++) {
                    double theta = r / Math.pow(10000.0, (2.0 * i) / HD);
                    float c = (float) Math.cos(theta), s = (float) Math.sin(theta);
                    int p = base + 2 * i;
                    float x0 = data[p], x1 = data[p + 1];
                    data[p] = x0 * c - x1 * s;
                    data[p + 1] = x0 * s + x1 * c;
                }
            }
    }

    private float[] referenceForward(float[] w, int[] tokens) {
        int T = tokens.length;
        float[] x = new float[T * D];
        for (int t = 0; t < T; t++) System.arraycopy(w, tokens[t] * D, x, t * D, D);

        for (int b = 0; b < L; b++) {
            int[] o = offsets(b);
            float[] n1 = rmsnorm(x, w, o[0], T, D);
            float[] Q = matmul(n1, w, o[1], T, D, D);
            float[] K = matmul(n1, w, o[2], T, D, D);
            float[] Vv = matmul(n1, w, o[3], T, D, D);
            rope(Q, T, D, H);
            rope(K, T, D, H);
            float[] attn = attention(Q, K, Vv, T, D, H);
            float[] attnProj = matmul(attn, w, o[4], T, D, D);
            x = add(x, attnProj);

            float[] n2 = rmsnorm(x, w, o[5], T, D);
            float[] gate = matmul(n2, w, o[6], T, F, D);
            float[] up = matmul(n2, w, o[7], T, F, D);
            float[] h = swiglu(gate, up);
            float[] ffnOut = matmul(h, w, o[8], T, D, F);
            x = add(x, ffnOut);
        }
        float[] fin = rmsnorm(x, w, offsets(0)[9], T, D);
        return matmul(fin, w, offsets(0)[10], T, V, D);
    }

    private float[] attention(float[] Q, float[] K, float[] Vv, int T, int dim, int heads) {
        int HD = dim / heads;
        float scale = 1.0f / (float) Math.sqrt(HD);
        float[] out = new float[T * dim];
        for (int h = 0; h < heads; h++) {
            int ho = h * HD;
            for (int r = 0; r < T; r++) {
                float maxv = -1e30f;
                for (int c = 0; c <= r; c++) {
                    float dot = 0;
                    for (int d = 0; d < HD; d++) dot += Q[r * dim + ho + d] * K[c * dim + ho + d];
                    float s = dot * scale;
                    if (s > maxv) maxv = s;
                }
                float sum = 0;
                for (int c = 0; c <= r; c++) {
                    float dot = 0;
                    for (int d = 0; d < HD; d++) dot += Q[r * dim + ho + d] * K[c * dim + ho + d];
                    sum += Math.exp(dot * scale - maxv);
                }
                for (int d = 0; d < HD; d++) {
                    float acc = 0;
                    for (int c = 0; c <= r; c++) {
                        float dot = 0;
                        for (int dd = 0; dd < HD; dd++) dot += Q[r * dim + ho + dd] * K[c * dim + ho + dd];
                        acc += Math.exp(dot * scale - maxv) * Vv[c * dim + ho + d];
                    }
                    out[r * dim + ho + d] = acc / sum;
                }
            }
        }
        return out;
    }

    private float[] swiglu(float[] gate, float[] up) {
        float[] h = new float[gate.length];
        for (int i = 0; i < gate.length; i++) {
            float z = gate[i];
            float sig = 1.0f / (1.0f + (float) Math.exp(-z));
            h[i] = (z * sig) * up[i];
        }
        return h;
    }

    private float[] add(float[] a, float[] b) {
        float[] c = new float[a.length];
        for (int i = 0; i < a.length; i++) c[i] = a[i] + b[i];
        return c;
    }

    @Test
    public void testEvoLlmModelForwardMatchesGpuEngineReference() {
        EvoLlmModel model = new EvoLlmModel(V, D, H, L, F, 16, "rope");

        // Flatten the model's parameters into the same layout the GpuTrainingAdapter
        // produces (concatenation of model.parameters() in order).
        List<Tensor> params = model.parameters();
        int n = 0;
        for (Tensor p : params) n += p.getData().length;
        float[] flat = new float[n];
        int off = 0;
        for (Tensor p : params) {
            System.arraycopy(p.getData(), 0, flat, off, p.getData().length);
            off += p.getData().length;
        }

        // Verify the flattened size matches the GPU engine's flat layout.
        int expected = V * D + L * (norm + 4 * qkv + norm + 2 * w1 + w2) + norm + V * D;
        assertEquals("flattened parameter count must match the GPU engine layout", expected, n);

        // Deterministic weights (must be identical for both paths; we use the model's own).
        java.util.Random r = new java.util.Random(123);
        for (Tensor p : params) {
            float[] d = p.getData();
            for (int i = 0; i < d.length; i++) d[i] = (float) (r.nextGaussian() * 0.5);
        }
        // Re-flatten after filling.
        off = 0;
        for (Tensor p : params) { System.arraycopy(p.getData(), 0, flat, off, p.getData().length); off += p.getData().length; }

        int[] tokens = { 1, 5, 9, 3, 7, 2, 8, 4 };
        Tensor cpu = model.forward(tokens);
        float[] ref = referenceForward(flat, tokens);

        float[] cpuData = cpu.getData();
        double maxAbsDiff = 0.0;
        for (int i = 0; i < ref.length; i++) {
            maxAbsDiff = Math.max(maxAbsDiff, Math.abs(cpuData[i] - ref[i]));
        }
        assertTrue("EvoLlmModel.forward must match the GPU engine's reference math "
                + "(max abs diff " + maxAbsDiff + ")", maxAbsDiff < 1e-3);

        System.out.println("[MODEL-REF-PARITY] EvoLlmModel.forward == GPU-engine reference (maxAbsDiff="
                + maxAbsDiff + ", params=" + n + ")");
    }
}
