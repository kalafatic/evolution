package eu.kalafatic.evolution.forge.model.llm;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.math.core.SimpleTensor;
import eu.kalafatic.evolution.forge.model.inference.KVCache;

import java.util.Objects;
import java.util.Random;

/**
 * Mathematically verified Canonical Multi-Head Attention implementation.
 * Projects input x [seqLen, dModel] to Q, K, V [seqLen, dModel],
 * splits into numHeads subspaces of dimension headDim = dModel / numHeads,
 * computes scaled dot-product attention per head with causal masking,
 * concatenates head outputs [seqLen, dModel], and projects with WO.
 *
 * Provides analytical backward propagation w.r.t WO, WV, WK, WQ and input X.
 */
public class MultiHeadAttention {
    private final Tensor WQ, WK, WV, WO;
    private final int dModel;
    private final int numHeads;
    private final int headDim;
    private final float scale;

    /** Optional rotary positional encoding (null = legacy additive sinusoidal PE outside attention). */
    private final RoPEPositionalEncoding rope;

    // Cached activations for backward pass. Attention softmax matrices are NOT retained:
    // they are recomputed row-by-row from cached Q/K during backward. This removes the
    // O(numHeads * seqLen^2) live activation footprint and huge humongous allocations.
    private Tensor lastX;
    private Tensor lastQ, lastK, lastV;
    private Tensor lastConcatAttn;       // [seqLen, dModel]
    private float[] lastAttentionMask;   // length seqLen or null

    public MultiHeadAttention(int dModel, int numHeads) {
        this(dModel, numHeads, null);
    }

    public MultiHeadAttention(int dModel, int numHeads, RoPEPositionalEncoding rope) {
        this(dModel, numHeads, rope, new Random(42));
    }

    /**
     * Constructor with an explicit RNG so a parent model can pass a single shared
     * stream and keep every layer's weights distinct (see weight-init symmetry).
     */
    public MultiHeadAttention(int dModel, int numHeads, RoPEPositionalEncoding rope, Random rng) {
        if (dModel <= 0) {
            throw new IllegalArgumentException("dModel must be positive: " + dModel);
        }
        if (numHeads <= 0) {
            throw new IllegalArgumentException("numHeads must be positive: " + numHeads);
        }
        if (dModel % numHeads != 0) {
            throw new IllegalArgumentException(String.format(
                    "dModel (%d) must be divisible by numHeads (%d)", dModel, numHeads));
        }

        this.dModel = dModel;
        this.numHeads = numHeads;
        this.headDim = dModel / numHeads;
        this.scale = 1.0f / (float) Math.sqrt(headDim);
        this.rope = rope;

        // Weight matrices: [dModel, dModel]
        this.WQ = new SimpleTensor(dModel, dModel);
        this.WK = new SimpleTensor(dModel, dModel);
        this.WV = new SimpleTensor(dModel, dModel);
        this.WO = new SimpleTensor(dModel, dModel);

        // Xavier/He Normal Initialization
        Random r = rng != null ? rng : new Random(42);
        float stdIn = (float) (1.0 / Math.sqrt(dModel));
        for (Tensor t : new Tensor[]{WQ, WK, WV, WO}) {
            float[] data = t.getData();
            for (int i = 0; i < data.length; i++) {
                data[i] = (float) (r.nextGaussian() * stdIn);
            }
        }
    }

    public Tensor forward(Tensor x) {
        return forward(x, null);
    }

    /**
     * Single sequence forward pass with an optional per-position attention mask
     * (length == seqLen, 1.0 = attend, 0.0 = masked). The caller mask is combined
     * with the causal mask: a position is attendable only if it is not in the
     * future AND not masked by the caller.
     *
     * <p>Memory architecture: attention probabilities are computed one query row at a
     * time into reusable O(seqLen) scratch arrays and accumulated directly into the
     * concatenated head output. No O(seqLen^2) per-head probability tensor is allocated
     * or retained; backward recomputes each row's probabilities from cached Q/K.</p>
     */
    public Tensor forward(Tensor x, float[] attentionMask) {
        Objects.requireNonNull(x, "Input tensor x cannot be null");
        if (attentionMask != null && attentionMask.length != x.getShape()[0]) {
            throw new IllegalArgumentException("Attention mask length (" + attentionMask.length
                    + ") must match sequence length (" + x.getShape()[0] + ")");
        }
        this.lastX = x;
        int seqLen = (int) x.getShape()[0];
        this.lastAttentionMask = attentionMask != null ? attentionMask.clone() : null;

        // 1. Linear projections: [seqLen, dModel]
        this.lastQ = x.matmul(WQ);
        this.lastK = x.matmul(WK);
        this.lastV = x.matmul(WV);

        if (rope != null) {
            rope.rotateInPlace(this.lastQ.getData(), dModel, numHeads, seqLen, 0);
            rope.rotateInPlace(this.lastK.getData(), dModel, numHeads, seqLen, 0);
        }

        float[] qData = lastQ.getData();
        float[] kData = lastK.getData();
        float[] vData = lastV.getData();

        this.lastConcatAttn = SimpleTensor.dataOnly(seqLen, dModel);
        float[] concatData = lastConcatAttn.getData();
        float[] rowProbs = new float[seqLen];

        // 2. Multi-head scaled dot-product attention per head, row-wise.
        for (int h = 0; h < numHeads; h++) {
            int headOffset = h * headDim;
            for (int r = 0; r < seqLen; r++) {
                computeSoftmaxRow(qData, kData, r, headOffset, seqLen, this.lastAttentionMask, rowProbs);
                int outRowOffset = r * dModel + headOffset;
                for (int c = 0; c <= r; c++) {
                    float p = rowProbs[c];
                    if (p == 0.0f) continue;
                    int vRowOffset = c * dModel + headOffset;
                    for (int d = 0; d < headDim; d++) {
                        concatData[outRowOffset + d] += p * vData[vRowOffset + d];
                    }
                }
            }
        }

        // 3. Final linear projection: [seqLen, dModel] * WO [dModel, dModel]
        return lastConcatAttn.matmul(WO);
    }

    /**
     * Computes causal-masked scaled dot-product probabilities for one query row into
     * {@code outProbs}. Uses the exact same masking, scaling, max/subtraction and
     * normalization order as the original attention implementation.
     */
    private void computeSoftmaxRow(float[] qData, float[] kData, int r, int headOffset,
                                   int keyLen, float[] attentionMask, float[] outProbs) {
        int qRowOffset = r * dModel + headOffset;
        float maxVal = Float.NEGATIVE_INFINITY;
        boolean anyAttendable = false;
        for (int c = 0; c < keyLen; c++) {
            boolean masked = c > r || (attentionMask != null && attentionMask[c] == 0.0f);
            if (masked) {
                outProbs[c] = -1e9f;
                continue;
            }
            anyAttendable = true;
            int kRowOffset = c * dModel + headOffset;
            float dot = 0.0f;
            for (int d = 0; d < headDim; d++) {
                dot += qData[qRowOffset + d] * kData[kRowOffset + d];
            }
            float scaledScore = dot * scale;
            outProbs[c] = scaledScore;
            if (scaledScore > maxVal) {
                maxVal = scaledScore;
            }
        }
        if (!anyAttendable) {
            for (int c = 0; c < keyLen; c++) outProbs[c] = 0.0f;
            return;
        }
        float sumExp = 0.0f;
        for (int c = 0; c < keyLen; c++) {
            if (outProbs[c] == -1e9f) continue;
            float expVal = (float) Math.exp(outProbs[c] - maxVal);
            outProbs[c] = expVal;
            sumExp += expVal;
        }
        if (sumExp > 0.0f) {
            for (int c = 0; c < keyLen; c++) {
                if (outProbs[c] == -1e9f) {
                    outProbs[c] = 0.0f;
                } else {
                    outProbs[c] /= sumExp;
                }
            }
        }
    }

    public Tensor forwardWithCache(Tensor x, KVCache.LayerKVCache cache) {
        if (cache == null) {
            return forward(x);
        }

        Tensor q = x.matmul(WQ);
        Tensor k = x.matmul(WK);
        Tensor v = x.matmul(WV);

        int freshStartPos = (cache.getKeyCache() != null) ? (int) cache.getKeyCache().getShape()[0] : 0;
        if (rope != null) {
            int freshLen = (int) q.getShape()[0];
            rope.rotateInPlace(q.getData(), dModel, numHeads, freshLen, freshStartPos);
            rope.rotateInPlace(k.getData(), dModel, numHeads, freshLen, freshStartPos);
        }

        Tensor K, V;
        if (cache.getKeyCache() == null) {
            cache.setKeyCache(k);
            cache.setValueCache(v);
            K = k;
            V = v;
        } else {
            K = SimpleTensor.concatRowWise(cache.getKeyCache(), k);
            V = SimpleTensor.concatRowWise(cache.getValueCache(), v);
            cache.setKeyCache(K);
            cache.setValueCache(V);
        }

        int qSeqLen = (int) q.getShape()[0];
        int kSeqLen = (int) K.getShape()[0];
        int startPos = kSeqLen - qSeqLen;

        float[] qData = q.getData();
        float[] kData = K.getData();
        float[] vData = V.getData();

        Tensor concatAttn = SimpleTensor.dataOnly(qSeqLen, dModel);
        float[] concatData = concatAttn.getData();

        for (int h = 0; h < numHeads; h++) {
            int headOffset = h * headDim;

            Tensor softProbs = SimpleTensor.dataOnly(qSeqLen, kSeqLen);
            float[] softData = softProbs.getData();

            for (int r = 0; r < qSeqLen; r++) {
                int absolutePos = startPos + r;
                int qRowOffset = r * dModel + headOffset;
                int scoreRowOffset = r * kSeqLen;
                float maxVal = Float.NEGATIVE_INFINITY;

                for (int c = 0; c < kSeqLen; c++) {
                    if (c > absolutePos) {
                        softData[scoreRowOffset + c] = -1e9f;
                    } else {
                        int kRowOffset = c * dModel + headOffset;
                        float dot = 0.0f;
                        for (int d = 0; d < headDim; d++) {
                            dot += qData[qRowOffset + d] * kData[kRowOffset + d];
                        }
                        float scaled = dot * scale;
                        softData[scoreRowOffset + c] = scaled;
                        if (scaled > maxVal) {
                            maxVal = scaled;
                        }
                    }
                }

                float sumExp = 0.0f;
                for (int c = 0; c <= absolutePos && c < kSeqLen; c++) {
                    float expVal = (float) Math.exp(softData[scoreRowOffset + c] - maxVal);
                    softData[scoreRowOffset + c] = expVal;
                    sumExp += expVal;
                }
                for (int c = absolutePos + 1; c < kSeqLen; c++) {
                    softData[scoreRowOffset + c] = 0.0f;
                }

                if (sumExp > 0.0f) {
                    for (int c = 0; c <= absolutePos && c < kSeqLen; c++) {
                        softData[scoreRowOffset + c] /= sumExp;
                    }
                }
            }

            for (int r = 0; r < qSeqLen; r++) {
                int scoreRowOffset = r * kSeqLen;
                int targetOffset = r * dModel + headOffset;
                for (int c = 0; c < kSeqLen; c++) {
                    float p = softData[scoreRowOffset + c];
                    if (p == 0.0f) continue;
                    int vRowOffset = c * dModel + headOffset;
                    for (int d = 0; d < headDim; d++) {
                        concatData[targetOffset + d] += p * vData[vRowOffset + d];
                    }
                }
            }
        }

        return concatAttn.matmul(WO);
    }

    public Tensor backward(Tensor dOutput) {
        if (lastX == null || dOutput == null) return dOutput;

        int seqLen = (int) lastX.getShape()[0];

        // 1. dWO = lastConcatAttn^T * dOutput: [dModel, seqLen] * [seqLen, dModel] -> [dModel, dModel]
        Tensor dWO = lastConcatAttn.transposeMatmul(dOutput);
        float[] woGrad = WO.getGrad();
        float[] dWOData = dWO.getData();
        for (int i = 0; i < woGrad.length; i++) {
            woGrad[i] += dWOData[i];
        }

        // 2. dConcatAttn = dOutput * WO^T: [seqLen, dModel] * [dModel, dModel] -> [seqLen, dModel]
        Tensor dConcatAttn = dOutput.matmulTranspose(WO);
        float[] dConcatData = dConcatAttn.getData();

        // Gradient accumulation buffers for Q, K, V
        Tensor dQ = SimpleTensor.dataOnly(seqLen, dModel);
        Tensor dK = SimpleTensor.dataOnly(seqLen, dModel);
        Tensor dV = SimpleTensor.dataOnly(seqLen, dModel);

        float[] dQData = dQ.getData();
        float[] dKData = dK.getData();
        float[] dVData = dV.getData();

        float[] qData = lastQ.getData();
        float[] kData = lastK.getData();
        float[] vData = lastV.getData();

        // Per-head backward using O(seqLen) row scratch buffers. Softmax rows are
        // recomputed from cached Q/K exactly as in forward, avoiding retained seqLen^2
        // tensors and avoiding per-head large temporary arrays.
        float[] probsRow = new float[seqLen];
        float[] dSoftRow = new float[seqLen];
        float[] dScoresRow = new float[seqLen];

        // 3. Backward propagation per head
        for (int h = 0; h < numHeads; h++) {
            int headOffset = h * headDim;
            for (int r = 0; r < seqLen; r++) {
                computeSoftmaxRow(qData, kData, r, headOffset, seqLen, lastAttentionMask, probsRow);
                int dHeadRowOffset = r * dModel + headOffset;
                int qRowOffset = r * dModel + headOffset;

                // dV_h accumulation: dV_h[c,:] += Softmax_h[r,c] * dHeadAttn[r,:]
                for (int c = 0; c <= r; c++) {
                    float p = probsRow[c];
                    if (p == 0.0f) continue;
                    int vRowOffset = c * dModel + headOffset;
                    for (int d = 0; d < headDim; d++) {
                        dVData[vRowOffset + d] += p * dConcatData[dHeadRowOffset + d];
                    }
                }

                // dSoftmax_h[r,c] = dHeadAttn[r,:] . V_h[c,:]
                for (int c = 0; c <= r; c++) {
                    int vRowOffset = c * dModel + headOffset;
                    float dot = 0.0f;
                    for (int d = 0; d < headDim; d++) {
                        dot += dConcatData[dHeadRowOffset + d] * vData[vRowOffset + d];
                    }
                    dSoftRow[c] = dot;
                }

                // dScores_h[r,c] = Softmax_h[r,c] * (dSoftmax_h[r,c] - dot) * scale
                float softmaxDot = 0.0f;
                for (int c = 0; c <= r; c++) {
                    softmaxDot += dSoftRow[c] * probsRow[c];
                }
                for (int c = 0; c <= r; c++) {
                    float s = probsRow[c];
                    dScoresRow[c] = s * (dSoftRow[c] - softmaxDot) * scale;
                }

                // dQ_h and dK_h accumulation
                for (int c = 0; c <= r; c++) {
                    float dScore = dScoresRow[c];
                    if (dScore == 0.0f) continue;
                    int kRowOffset = c * dModel + headOffset;
                    for (int d = 0; d < headDim; d++) {
                        dQData[qRowOffset + d] += dScore * kData[kRowOffset + d];
                        dKData[kRowOffset + d] += dScore * qData[qRowOffset + d];
                    }
                }
            }
        }

        // 4. Parameter gradients for WQ, WK, WV: lastX^T * dQ, lastX^T * dK, lastX^T * dV
        if (rope != null) {
            rope.rotateBackwardInPlace(dQ.getData(), dModel, numHeads, seqLen, 0);
            rope.rotateBackwardInPlace(dK.getData(), dModel, numHeads, seqLen, 0);
        }

        Tensor dWQ = lastX.transposeMatmul(dQ);
        float[] wqGrad = WQ.getGrad();
        float[] dWQData = dWQ.getData();
        for (int i = 0; i < wqGrad.length; i++) {
            wqGrad[i] += dWQData[i];
        }

        Tensor dWK = lastX.transposeMatmul(dK);
        float[] wkGrad = WK.getGrad();
        float[] dWKData = dWK.getData();
        for (int i = 0; i < wkGrad.length; i++) {
            wkGrad[i] += dWKData[i];
        }

        Tensor dWV = lastX.transposeMatmul(dV);
        float[] wvGrad = WV.getGrad();
        float[] dWVData = dWV.getData();
        for (int i = 0; i < wvGrad.length; i++) {
            wvGrad[i] += dWVData[i];
        }

        // 5. Input gradient w.r.t X: dX = dQ * WQ^T + dK * WK^T + dV * WV^T
        Tensor dXQ = dQ.matmulTranspose(WQ);
        Tensor dXK = dK.matmulTranspose(WK);
        Tensor dXV = dV.matmulTranspose(WV);

        return dXQ.add(dXK).add(dXV);
    }

    public Tensor getWQ() { return WQ; }
    public Tensor getWK() { return WK; }
    public Tensor getWV() { return WV; }
    public Tensor getWO() { return WO; }

    public RoPEPositionalEncoding getRope() { return rope; }

    public int getDModel() { return dModel; }
    public int getNumHeads() { return numHeads; }
    public int getHeadDim() { return headDim; }
}
