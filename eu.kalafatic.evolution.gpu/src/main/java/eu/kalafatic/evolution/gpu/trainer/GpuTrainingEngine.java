package eu.kalafatic.evolution.gpu.trainer;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice.Module;

import java.util.ArrayList;
import java.util.List;

/**
 * Genuine GPU-accelerated transformer trainer.
 *
 * <p>Executes the complete training math — forward pass, cross-entropy loss,
 * backpropagation and AdamW optimisation — as CUDA kernels running on the NVIDIA
 * GPU. The mathematical operations mirror the EVO native {@code EvoLlmModel}
 * (pre-norm Transformer with RMSNorm, RoPE, causal multi-head attention, SwiGLU
 * feed-forward and an un-tied output projection), so trained weights remain fully
 * compatible with the EVO native model format and GGUF export.</p>
 *
 * <p>This is NOT device detection and NOT a simulated loop: every parameter tensor,
 * intermediate activation and gradient lives in device memory, and all arithmetic
 * (matmul, softmax, RMSNorm, RoPE, SwiGLU, cross-entropy, AdamW) is performed by
 * {@code __global__} kernels launched through {@link CudaDevice}. The only host-side
 * work per step is a single loss read-back.</p>
 */
public final class GpuTrainingEngine {

    /** Tile size for tiled GEMM kernel (must match #define TILE in CUDA source). */
    public static final int TILE = 16;

    private static final String CUDA_SOURCE = """
            #define TILE 16
            extern "C" __global__ void gemm(const float* A, const float* B, float* C,
                                            int M, int N, int K, int ta, int tb) {
                // Tiled GEMM with shared memory for A and B tiles.
                // Each thread block computes a TILE x TILE block of C.
                extern __shared__ float smem[];
                float* As = smem;
                float* Bs = smem + TILE * TILE;

                int bx = blockIdx.x, by = blockIdx.y;
                int tx = threadIdx.x, ty = threadIdx.y;

                int row = by * TILE + ty;
                int col = bx * TILE + tx;

                float acc = 0.0f;

                for (int t = 0; t < (K + TILE - 1) / TILE; t++) {
                    // Load tile of A into shared memory.
                    int aRow = row;
                    int aCol = t * TILE + tx;
                    if (ta) {
                        // A is transposed: A[row, k] = A_orig[k, row]
                        int aIdx = aCol * M + aRow;
                        if (aCol < K && aRow < M) {
                            As[ty * TILE + tx] = A[aIdx];
                        } else {
                            As[ty * TILE + tx] = 0.0f;
                        }
                    } else {
                        if (aRow < M && aCol < K) {
                            As[ty * TILE + tx] = A[aRow * K + aCol];
                        } else {
                            As[ty * TILE + tx] = 0.0f;
                        }
                    }

                    // Load tile of B into shared memory.
                    int bRow = t * TILE + ty;
                    int bCol = col;
                    if (tb) {
                        // B is transposed: B[k, col] = B_orig[col, k]
                        int bIdx = bCol * K + bRow;
                        if (bRow < K && bCol < N) {
                            Bs[ty * TILE + tx] = B[bIdx];
                        } else {
                            Bs[ty * TILE + tx] = 0.0f;
                        }
                    } else {
                        if (bRow < K && bCol < N) {
                            Bs[ty * TILE + tx] = B[bRow * N + bCol];
                        } else {
                            Bs[ty * TILE + tx] = 0.0f;
                        }
                    }

                    __syncthreads();

                    for (int k = 0; k < TILE; k++) {
                        acc += As[ty * TILE + k] * Bs[k * TILE + tx];
                    }

                    __syncthreads();
                }

                if (row < M && col < N) {
                    C[row * N + col] = acc;
                }
            }

            // Weight-gradient GEMM that ACCUMULATES into C instead of overwriting it.
            extern "C" __global__ void gemm_acc(const float* A, const float* B, float* C,
                                                int M, int N, int K, int ta, int tb) {
                extern __shared__ float smem_acc[];
                float* As = smem_acc;
                float* Bs = smem_acc + TILE * TILE;
                int bx = blockIdx.x, by = blockIdx.y;
                int tx = threadIdx.x, ty = threadIdx.y;
                int row = by * TILE + ty;
                int col = bx * TILE + tx;
                float acc = 0.0f;
                for (int t = 0; t < (K + TILE - 1) / TILE; t++) {
                    int aRow = row;
                    int aCol = t * TILE + tx;
                    if (ta) {
                        int aIdx = aCol * M + aRow;
                        As[ty * TILE + tx] = (aCol < K && aRow < M) ? A[aIdx] : 0.0f;
                    } else {
                        As[ty * TILE + tx] = (aRow < M && aCol < K) ? A[aRow * K + aCol] : 0.0f;
                    }
                    int bRow = t * TILE + ty;
                    int bCol = col;
                    if (tb) {
                        int bIdx = bCol * K + bRow;
                        Bs[ty * TILE + tx] = (bRow < K && bCol < N) ? B[bIdx] : 0.0f;
                    } else {
                        Bs[ty * TILE + tx] = (bRow < K && bCol < N) ? B[bRow * N + bCol] : 0.0f;
                    }
                    __syncthreads();
                    for (int k = 0; k < TILE; k++) {
                        acc += As[ty * TILE + k] * Bs[k * TILE + tx];
                    }
                    __syncthreads();
                }
                if (row < M && col < N) {
                    C[row * N + col] += acc;
                }
            }

            // SM120/Blackwell exact-architecture tiled GEMM (32x32 tile, 16x16 threads,
            // 2x2 outputs per thread, padded shared memory to avoid bank conflicts).
            // Same FP32 accumulation semantics as the generic 16x16 kernel; selected by
            // the capability-driven ENR kernel registry on SM 12.0 after numerical checks.
            #define TILE32 32
            #define LD32 33
            extern "C" __global__ void gemm_tiled32(const float* A, const float* B, float* C,
                                                     int M, int N, int K, int ta, int tb) {
                __shared__ float As[TILE32 * LD32];
                __shared__ float Bs[TILE32 * LD32];
                int tx = threadIdx.x;
                int ty = threadIdx.y;
                int baseRow = blockIdx.y * TILE32;
                int baseCol = blockIdx.x * TILE32;
                int tid = ty * 16 + tx;
                float acc00 = 0.0f, acc01 = 0.0f, acc10 = 0.0f, acc11 = 0.0f;
                for (int kt = 0; kt < (K + TILE32 - 1) / TILE32; kt++) {
                    int kBase = kt * TILE32;
                    for (int i = 0; i < 4; i++) {
                        int p = tid + i * 256;
                        int r = p / TILE32;
                        int c = p - r * TILE32;
                        int ar = baseRow + r;
                        int ac = kBase + c;
                        float av = 0.0f;
                        if (ar < M && ac < K) {
                            av = ta ? A[ac * M + ar] : A[ar * K + ac];
                        }
                        As[r * LD32 + c] = av;
                        int br = kBase + r;
                        int bc = baseCol + c;
                        float bv = 0.0f;
                        if (br < K && bc < N) {
                            bv = tb ? B[bc * K + br] : B[br * N + bc];
                        }
                        Bs[r * LD32 + c] = bv;
                    }
                    __syncthreads();
                    #pragma unroll
                    for (int k = 0; k < TILE32; k++) {
                        float a0 = As[(ty * 2) * LD32 + k];
                        float a1 = As[(ty * 2 + 1) * LD32 + k];
                        float b0 = Bs[k * LD32 + (tx * 2)];
                        float b1 = Bs[k * LD32 + (tx * 2 + 1)];
                        acc00 += a0 * b0;
                        acc01 += a0 * b1;
                        acc10 += a1 * b0;
                        acc11 += a1 * b1;
                    }
                    __syncthreads();
                }
                int r0 = baseRow + ty * 2;
                int r1 = r0 + 1;
                int c0 = baseCol + tx * 2;
                int c1 = c0 + 1;
                if (r0 < M && c0 < N) C[r0 * N + c0] = acc00;
                if (r0 < M && c1 < N) C[r0 * N + c1] = acc01;
                if (r1 < M && c0 < N) C[r1 * N + c0] = acc10;
                if (r1 < M && c1 < N) C[r1 * N + c1] = acc11;
            }

            extern "C" __global__ void addv(const float* a, const float* b, float* c, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i < n) c[i] = a[i] + b[i];
            }

            extern "C" __global__ void add_into(float* out, const float* add, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i < n) out[i] += add[i];
            }

            extern "C" __global__ void copy_f32(const float* src, float* dst, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i < n) dst[i] = src[i];
            }

            extern "C" __global__ void zero(float* a, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i < n) a[i] = 0.0f;
            }

            extern "C" __global__ void embed_fwd(const float* W, const int* tokens, float* x, int T, int D) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i >= T * D) return;
                int t = i / D, d = i % D;
                x[i] = W[tokens[t] * D + d];
            }

            extern "C" __global__ void embed_bwd(const int* tokens, const float* dx, float* dW, int T, int D) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i >= T * D) return;
                int t = i / D, d = i % D;
                atomicAdd(&dW[tokens[t] * D + d], dx[i]);
            }

            extern "C" __global__ void posenc_fwd(float* x, const float* pe, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i < n) x[i] += pe[i];
            }

            extern "C" __global__ void rmsnorm_fwd(const float* x, const float* w, float* y,
                                                   int rows, int dim, float eps) {
                int r = blockIdx.x * blockDim.x + threadIdx.x;
                if (r >= rows) return;
                int off = r * dim;
                float sumSq = 0.0f;
                for (int i = 0; i < dim; i++) { float v = x[off + i]; sumSq += v * v; }
                float rms = sqrtf(sumSq / dim + eps);
                for (int i = 0; i < dim; i++) y[off + i] = (x[off + i] / rms) * w[i];
            }

            extern "C" __global__ void rmsnorm_bwd(const float* x, const float* w, const float* dy,
                                                   float* dx, float* dw, int rows, int dim, float eps) {
                int r = blockIdx.x * blockDim.x + threadIdx.x;
                if (r >= rows) return;
                int off = r * dim;
                float sumSq = 0.0f;
                for (int i = 0; i < dim; i++) { float v = x[off + i]; sumSq += v * v; }
                float rms = sqrtf(sumSq / dim + eps);
                float dot = 0.0f;
                for (int i = 0; i < dim; i++) {
                    float normX = x[off + i] / rms;
                    float dNorm = dy[off + i] * w[i];
                    dot += dNorm * normX;
                    atomicAdd(&dw[i], dy[off + i] * normX);
                }
                for (int i = 0; i < dim; i++) {
                    float normX = x[off + i] / rms;
                    float dNorm = dy[off + i] * w[i];
                    dx[off + i] = (dNorm - normX * dot / dim) / rms;
                }
            }

            // LayerNorm forward/backward (used by dense models that prefer affine
            // mean/variance normalization instead of RMSNorm; same layout as rmsnorm).
            extern "C" __global__ void layernorm_fwd(const float* x, const float* w, const float* b,
                                                     float* y, int rows, int dim, float eps) {
                int r = blockIdx.x * blockDim.x + threadIdx.x;
                if (r >= rows) return;
                int off = r * dim;
                float mean = 0.0f;
                for (int i = 0; i < dim; i++) mean += x[off + i];
                mean /= (float) dim;
                float var = 0.0f;
                for (int i = 0; i < dim; i++) {
                    float v = x[off + i] - mean;
                    var += v * v;
                }
                float inv = rsqrtf(var / (float) dim + eps);
                for (int i = 0; i < dim; i++) {
                    float norm = (x[off + i] - mean) * inv;
                    float wv = w != 0 ? w[i] : 1.0f;
                    y[off + i] = norm * wv + (b != 0 ? b[i] : 0.0f);
                }
            }

            extern "C" __global__ void layernorm_bwd(const float* x, const float* w, const float* dy,
                                                     float* dx, float* dw, float* db,
                                                     int rows, int dim, float eps) {
                int r = blockIdx.x * blockDim.x + threadIdx.x;
                if (r >= rows) return;
                int off = r * dim;
                float mean = 0.0f;
                for (int i = 0; i < dim; i++) mean += x[off + i];
                mean /= (float) dim;
                float var = 0.0f;
                for (int i = 0; i < dim; i++) {
                    float v = x[off + i] - mean;
                    var += v * v;
                }
                float inv = rsqrtf(var / (float) dim + eps);
                float sumDy = 0.0f, sumDyNorm = 0.0f;
                for (int i = 0; i < dim; i++) {
                    float norm = (x[off + i] - mean) * inv;
                    float wv = w != 0 ? w[i] : 1.0f;
                    float g = dy[off + i] * wv;
                    sumDy += g;
                    sumDyNorm += g * norm;
                    if (dw != 0) atomicAdd(&dw[i], dy[off + i] * norm);
                    if (db != 0) atomicAdd(&db[i], dy[off + i]);
                }
                for (int i = 0; i < dim; i++) {
                    float norm = (x[off + i] - mean) * inv;
                    float wv = w != 0 ? w[i] : 1.0f;
                    float g = dy[off + i] * wv;
                    dx[off + i] = (g - sumDy / (float) dim - norm * sumDyNorm / (float) dim) * inv;
                }
            }

            extern "C" __global__ void rope_fwd(float* data, const float* cosT, const float* sinT,
                                                int dModel, int numHeads, int seqLen, int startPos) {
                int idx = blockIdx.x * blockDim.x + threadIdx.x;
                if (idx >= seqLen * numHeads) return;
                int r = idx / numHeads, h = idx % numHeads;
                int headDim = dModel / numHeads, pairs = headDim / 2;
                int rowBase = r * dModel + h * headDim;
                int tb = (startPos + r) * pairs;
                for (int i = 0; i < pairs; i++) {
                    float c = cosT[tb + i], s = sinT[tb + i];
                    int p = rowBase + 2 * i;
                    float x0 = data[p], x1 = data[p + 1];
                    data[p] = x0 * c - x1 * s;
                    data[p + 1] = x0 * s + x1 * c;
                }
            }

            extern "C" __global__ void rope_bwd(float* data, const float* cosT, const float* sinT,
                                                int dModel, int numHeads, int seqLen, int startPos) {
                int idx = blockIdx.x * blockDim.x + threadIdx.x;
                if (idx >= seqLen * numHeads) return;
                int r = idx / numHeads, h = idx % numHeads;
                int headDim = dModel / numHeads, pairs = headDim / 2;
                int rowBase = r * dModel + h * headDim;
                int tb = (startPos + r) * pairs;
                for (int i = 0; i < pairs; i++) {
                    float c = cosT[tb + i], s = sinT[tb + i];
                    int p = rowBase + 2 * i;
                    float d0 = data[p], d1 = data[p + 1];
                    data[p] = d0 * c + d1 * s;
                    data[p + 1] = -d0 * s + d1 * c;
                }
            }

            extern "C" __global__ void attn_fwd(const float* Q, const float* K, const float* V, float* out,
                                                float* probs, const int* blockIds,
                                                int seqLen, int dModel, int numHeads, float scale) {
                int idx = blockIdx.x * blockDim.x + threadIdx.x;
                if (idx >= seqLen * numHeads) return;
                int r = idx / numHeads, h = idx % numHeads;
                int headDim = dModel / numHeads, ho = h * headDim;
                int rBlock = blockIds[r];
                // Compute each Q.K dot product exactly once into a per-row score buffer,
                // then reuse it for the max, softmax and output passes. Block-diagonal
                // masking: only attend within the same packed sequence block.
                float scores[__MAXT__];
                float maxv = -1e30f;
                int validCount = 0;
                for (int c = 0; c <= r; c++) {
                    if (blockIds[c] != rBlock) continue;
                    float dot = 0.0f;
                    for (int d = 0; d < headDim; d++) dot += Q[r * dModel + ho + d] * K[c * dModel + ho + d];
                    float s = dot * scale;
                    scores[c] = s;
                    if (s > maxv) maxv = s;
                    validCount++;
                }
                float sum = 0.0f;
                for (int c = 0; c <= r; c++) {
                    if (blockIds[c] != rBlock) continue;
                    float p = expf(scores[c] - maxv);
                    scores[c] = p;
                    sum += p;
                }
                // Persist NORMALIZED softmax probabilities (p / sum) so the backward
                // kernels can reuse them directly.
                for (int c = 0; c <= r; c++) {
                    if (blockIds[c] != rBlock) continue;
                    probs[(h * seqLen + r) * seqLen + c] = scores[c] / sum;
                }
                for (int d = 0; d < headDim; d++) {
                    float acc = 0.0f;
                    for (int c = 0; c <= r; c++) {
                        if (blockIds[c] != rBlock) continue;
                        acc += scores[c] * V[c * dModel + ho + d];
                    }
                    out[r * dModel + ho + d] = acc / sum;
                }
            }

            extern "C" __global__ void attn_bwd_dv(const float* probs, const float* dConcat,
                                                   const int* blockIds,
                                                   float* dV, int seqLen, int dModel, int numHeads) {
                int idx = blockIdx.x * blockDim.x + threadIdx.x;
                int headDim = dModel / numHeads;
                int total = numHeads * seqLen * headDim;
                if (idx >= total) return;
                int hd = idx % headDim;
                int tmp = idx / headDim;
                int c = tmp % seqLen, h = tmp / seqLen;
                int ho = h * headDim;
                int cBlock = blockIds[c];
                // dV_h[c,:] = sum_r probs[r,c] * dConcat[r,:]  (no softmax recomputation).
                // Block-diagonal: only accumulate from positions r in the same block.
                float acc = 0.0f;
                for (int r = c; r < seqLen; r++) {
                    if (blockIds[r] != cBlock) continue;
                    float p = probs[(h * seqLen + r) * seqLen + c];
                    acc += p * dConcat[r * dModel + ho + hd];
                }
                dV[c * dModel + ho + hd] = acc;
            }

            // Attention backward dQ pass: one thread per (row, head) computes dScore for
            // the causal row and accumulates dQ without atomics. It also stores dScore in
            // the persisted-probability scratch buffer (safe because attn_bwd_dv has
            // already consumed the probabilities) for the parallel dK pass. Block-diagonal
            // masking keeps packed sequence blocks isolated.
            extern "C" __global__ void attn_bwd_dq(const float* Q, const float* K, const float* V,
                                                   const float* dConcat, float* probs,
                                                   const int* blockIds, float* dQ,
                                                   int seqLen, int dModel, int numHeads, float scale) {
                int idx = blockIdx.x * blockDim.x + threadIdx.x;
                if (idx >= seqLen * numHeads) return;
                int r = idx / numHeads, h = idx % numHeads;
                int headDim = dModel / numHeads, ho = h * headDim;
                int rBlock = blockIds[r];
                float dsArr[__MAXT__];
                float dotSum = 0.0f;
                for (int c = 0; c <= r; c++) {
                    if (blockIds[c] != rBlock) continue;
                    float ds = 0.0f;
                    for (int d = 0; d < headDim; d++) ds += dConcat[r * dModel + ho + d] * V[c * dModel + ho + d];
                    dsArr[c] = ds;
                    dotSum += ds * probs[(h * seqLen + r) * seqLen + c];
                }
                for (int c = 0; c <= r; c++) {
                    if (blockIds[c] != rBlock) continue;
                    float p = probs[(h * seqLen + r) * seqLen + c];
                    float dScore = p * (dsArr[c] - dotSum) * scale;
                    probs[(h * seqLen + r) * seqLen + c] = dScore;
                    for (int d = 0; d < headDim; d++) {
                        dQ[r * dModel + ho + d] += dScore * K[c * dModel + ho + d];
                    }
                }
            }

            // Attention backward dK pass: one thread per (column, head, head-dim) sums
            // dScore[r,c] * Q[r] over r >= c. No global atomics and full-grid parallelism
            // across all positions/heads/dimensions.
            extern "C" __global__ void attn_bwd_dk(const float* Q, const int* blockIds,
                                                   const float* dScores, float* dK,
                                                   int seqLen, int dModel, int numHeads) {
                int idx = blockIdx.x * blockDim.x + threadIdx.x;
                int headDim = dModel / numHeads;
                int total = numHeads * seqLen * headDim;
                if (idx >= total) return;
                int hd = idx % headDim;
                int tmp = idx / headDim;
                int c = tmp % seqLen, h = tmp / seqLen;
                int ho = h * headDim;
                int cBlock = blockIds[c];
                float acc = 0.0f;
                for (int r = c; r < seqLen; r++) {
                    if (blockIds[r] != cBlock) continue;
                    float dScore = dScores[(h * seqLen + r) * seqLen + c];
                    acc += dScore * Q[r * dModel + ho + hd];
                }
                dK[c * dModel + ho + hd] = acc;
            }

            // Pre-optimization baseline attention backward (kept for reproducible
            // baseline-vs-optimized benchmarks via -Devo.forge.kernel.set=legacy).
            extern "C" __global__ void attn_bwd_dqdk_legacy(const float* Q, const float* K, const float* V,
                                                            const float* dConcat, const float* probs,
                                                            const int* blockIds,
                                                            float* dQ, float* dK,
                                                            int seqLen, int dModel, int numHeads, float scale) {
                int idx = blockIdx.x * blockDim.x + threadIdx.x;
                if (idx >= seqLen * numHeads) return;
                int r = idx / numHeads, h = idx % numHeads;
                int headDim = dModel / numHeads, ho = h * headDim;
                int rBlock = blockIds[r];
                float dsArr[__MAXT__];
                float dotSum = 0.0f;
                for (int c = 0; c <= r; c++) {
                    if (blockIds[c] != rBlock) continue;
                    float ds = 0.0f;
                    for (int d = 0; d < headDim; d++) ds += dConcat[r * dModel + ho + d] * V[c * dModel + ho + d];
                    dsArr[c] = ds;
                    dotSum += ds * probs[(h * seqLen + r) * seqLen + c];
                }
                for (int c = 0; c <= r; c++) {
                    if (blockIds[c] != rBlock) continue;
                    float p = probs[(h * seqLen + r) * seqLen + c];
                    float dScore = p * (dsArr[c] - dotSum) * scale;
                    for (int d = 0; d < headDim; d++) {
                        dQ[r * dModel + ho + d] += dScore * K[c * dModel + ho + d];
                        atomicAdd(&dK[c * dModel + ho + d], dScore * Q[r * dModel + ho + d]);
                    }
                }
            }

            extern "C" __global__ void swiglu_fwd(const float* gate, const float* up, float* h, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i >= n) return;
                float z = gate[i];
                float sig = 1.0f / (1.0f + expf(-z));
                h[i] = (z * sig) * up[i];
            }

            extern "C" __global__ void swiglu_bwd(const float* gate, const float* up, const float* dh,
                                                  float* dGate, float* dUp, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i >= n) return;
                float z = gate[i];
                float sig = 1.0f / (1.0f + expf(-z));
                float swish = z * sig;
                dUp[i] = dh[i] * swish;
                dGate[i] = dh[i] * up[i] * (sig * (1.0f + z * (1.0f - sig)));
            }

            extern "C" __global__ void softmax_ce(const float* logits, const int* labels, const float* mask,
                                                  float* dLogits, float* loss_out, int seqLen, int vocab, float normFactor) {
                int t = blockIdx.x * blockDim.x + threadIdx.x;
                if (t >= seqLen) return;
                int off = t * vocab;
                if (mask[t] == 0.0f) {
                    // Masked positions contribute no gradient; explicitly zero the row
                    // instead of leaving stale values from recycled/pooled device memory.
                    for (int v = 0; v < vocab; v++) dLogits[off + v] = 0.0f;
                    return;
                }
                float maxLogit = -1e30f;
                for (int v = 0; v < vocab; v++) { float l = logits[off + v]; if (l > maxLogit) maxLogit = l; }
                float sumExp = 0.0f;
                for (int v = 0; v < vocab; v++) sumExp += expf(logits[off + v] - maxLogit);
                float logSumExp = maxLogit + logf(sumExp);
                int target = labels[t];
                atomicAdd(loss_out, (logSumExp - logits[off + target]));
                for (int v = 0; v < vocab; v++) {
                    float prob = expf(logits[off + v] - logSumExp);
                    float targetDist = (v == target) ? 1.0f : 0.0f;
                    dLogits[off + v] = (prob - targetDist) * mask[t] / normFactor;
                }
            }

            extern "C" __global__ void grad_norm_sq(const float* grad, float* out, int n) {
                // Block-level reduction followed by one atomic per block. The previous
                // per-element atomicAdd serialized millions of threads onto one address.
                __shared__ float s[256];
                int tid = threadIdx.x;
                int i = blockIdx.x * blockDim.x + tid;
                float g = (i < n) ? grad[i] : 0.0f;
                s[tid] = g * g;
                __syncthreads();
                for (int stride = blockDim.x / 2; stride > 0; stride >>= 1) {
                    if (tid < stride) s[tid] += s[tid + stride];
                    __syncthreads();
                }
                if (tid == 0) atomicAdd(out, s[0]);
            }

            // Pre-optimization baseline gradient-norm reduction (per-element atomic).
            extern "C" __global__ void grad_norm_sq_legacy(const float* grad, float* out, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i >= n) return;
                float g = grad[i];
                atomicAdd(out, g * g);
            }

            extern "C" __global__ void adamw(float* data, const float* grad, float* m, float* v,
                                             const int* decayMask, float lr, float beta1, float beta2, float eps, float wd,
                                             float clipScale, float bias1, float bias2, int n) {
                int i = blockIdx.x * blockDim.x + threadIdx.x;
                if (i >= n) return;
                float g = grad[i] * clipScale;
                float mVal = beta1 * m[i] + (1.0f - beta1) * g;
                float vVal = beta2 * v[i] + (1.0f - beta2) * g * g;
                m[i] = mVal; v[i] = vVal;
                float mHat = mVal / bias1;
                float vHat = vVal / bias2;
                float update = mHat / (sqrtf(vHat) + eps);
                if (decayMask[i]) data[i] -= lr * (update + wd * data[i]);
                else data[i] -= lr * update;
            }
            """;

    /**
     * Builds the CUDA source for a given max sequence length, substituting the
     * compile-time per-row score buffer size used by the attention kernels. Templating
     * the buffer to the actual model max sequence length avoids over/under-allocation of
     * per-thread local memory while removing the redundant Q.K recomputation.
     */
    private static String cudaSource(int maxSeqLen) {
        int maxT = Math.max(64, Math.min(4096, maxSeqLen));
        return CUDA_SOURCE.replace("__MAXT__", Integer.toString(maxT));
    }

    /**
     * Exposes the raw CUDA kernel source to same-package tests so they can statically
     * verify that correctness-critical kernel details (e.g. the softmax-normalisation in
     * {@code attn_fwd}) are present without requiring a GPU at test time.
     */
    public static String cudaSourceForTest() {
        return CUDA_SOURCE;
    }

    // =====================================================================
    // Configuration
    // =====================================================================
    public static final class Config {
        public int vocabSize = 256;
        public int dModel = 64;
        public int numHeads = 4;
        public int numBlocks = 2;
        public int dff = 128;
        public int maxSeqLen = 64;
        public float learningRate = 1e-3f;
        public float weightDecay = 0.01f;
        public float beta1 = 0.9f;
        public float beta2 = 0.95f;
        public float eps = 1e-8f;
        public float maxGradNorm = 1.0f;
        /**
         * Adaptive gradient-clipping factor. When {@code > 0}, the clip threshold is a
         * multiple of an exponential moving average of the observed global gradient norm
         * (so it adapts to the actual gradient scale instead of a fixed 1.0). A value of
         * {@code 0} disables adaptive clipping and uses the fixed {@link #maxGradNorm}.
         */
        public float clipFactor = 4.0f;
        public int epochs = 3;
        public long seed = 42L;

        /**
         * Positional-encoding mode. {@code true} uses rotary embeddings (RoPE) applied
         * to Q/K inside attention; {@code false} uses the additive sinusoidal absolute
         * encoding that the canonical {@code EvoLlmModel} default constructor applies
         * to the embeddings (matching {@code PositionalEncoding}). The canonical Forge
         * training path constructs the model with the 6-argument constructor, i.e.
         * sinusoidal; the adapter must therefore set this to {@code false} to match.
         */
        public boolean useRoPE = true;
    }

    public static final class Sample {
        public final int[] tokens;
        public Sample(int[] tokens) { this.tokens = tokens; }
    }

    public static final class Result {
        public boolean gpuUsed;
        public String deviceName;
        public int computeCapabilityMajor;
        public int computeCapabilityMinor;
        public long totalMemBytes;
        public long freeMemBytesBefore;
        public long freeMemBytesAfter;
        public List<Double> lossHistory = new ArrayList<>();
        public float finalLoss;
        public long durationMs;
        public long totalTokens;
        public double tokensPerSecond;
        public float[] flatWeights;
        public String failureReason;
    }

    private final int V, D, H, L, F, headDim;
    private final int embSize, qkvSize, w1Size, w2Size, normSize, headSize;
    private final int totalParams;

    // Device scratch buffers allocated by a() and freed in bulk via freeScratch().
    // Every forward/backward step allocates ~40 temporary device buffers; without
    // freeing them the device VRAM grows without bound and the run eventually fails.
    private final List<Long> scratchPointers = new ArrayList<>();

    public GpuTrainingEngine(Config cfg) {
        this.V = cfg.vocabSize;
        this.D = cfg.dModel;
        this.H = cfg.numHeads;
        this.L = cfg.numBlocks;
        this.F = cfg.dff;
        this.headDim = D / H;
        this.embSize = V * D;
        this.qkvSize = D * D;
        this.w1Size = D * F;
        this.w2Size = F * D;
        this.normSize = D;
        this.headSize = D * V;
        this.totalParams = embSize + L * (normSize + 4 * qkvSize + normSize + 2 * w1Size + w2Size) + normSize + headSize;
    }

    public int getTotalParams() { return totalParams; }

    /**
     * Opens a fine-grained training session over this engine's kernels. The session
     * holds a CUDA context, device weight/gradient/moment buffers and the positional
     * encoding tables; it exposes {@link Session#accumulate} (forward+backward) and
     * {@link Session#optimizerStep} (AdamW) so a caller can replicate the canonical
     * {@code EvoLlmTrainer} micro-batch / gradient-accumulation semantics exactly.
     */
    public Session openSession(Config cfg) {
        return new Session(cfg);
    }

    public float[] initWeights(Config cfg) {
        float[] w = new float[totalParams];
        java.util.Random r = new java.util.Random(cfg.seed);
        int off = 0;
        gauss(w, off, embSize, r, 1.0f / (float) Math.sqrt(D)); off += embSize;
        for (int b = 0; b < L; b++) {
            ones(w, off, normSize); off += normSize;
            for (int q = 0; q < 4; q++) { gauss(w, off, qkvSize, r, 1.0f / (float) Math.sqrt(D)); off += qkvSize; }
            ones(w, off, normSize); off += normSize;
            gauss(w, off, w1Size, r, 1.0f / (float) Math.sqrt(D)); off += w1Size;
            gauss(w, off, w1Size, r, 1.0f / (float) Math.sqrt(D)); off += w1Size;
            gauss(w, off, w2Size, r, 1.0f / (float) Math.sqrt(F)); off += w2Size;
        }
        ones(w, off, normSize); off += normSize;
        gauss(w, off, headSize, r, (float) Math.sqrt(2.0 / (D + V))); off += headSize;
        return w;
    }

    private static void gauss(float[] w, int off, int n, java.util.Random r, float std) {
        for (int i = 0; i < n; i++) w[off + i] = (float) (r.nextGaussian() * std);
    }
    private static void ones(float[] w, int off, int n) { java.util.Arrays.fill(w, off, off + n, 1.0f); }

    // =====================================================================
    // Training
    // =====================================================================
    public Result train(Config cfg, List<Sample> samples) {
        Result result = new Result();
        CudaDevice dev = CudaDevice.tryCreate();
        if (dev == null) {
            result.gpuUsed = false;
            result.failureReason = "No CUDA device available";
            return result;
        }
        result.gpuUsed = true;
        result.deviceName = dev.getDeviceName();
        result.computeCapabilityMajor = dev.getComputeCapabilityMajor();
        result.computeCapabilityMinor = dev.getComputeCapabilityMinor();
        result.totalMemBytes = dev.getTotalMemBytes();
        result.freeMemBytesBefore = dev.memGetInfo()[0];

        long start = System.currentTimeMillis();
        try {
            Module mod = dev.compile("evo_transformer", cudaSource(cfg.maxSeqLen));
            float[] flat = initWeights(cfg);

            int T = 0;
            for (Sample s : samples) T = Math.max(T, s.tokens.length);
            T = Math.min(T, cfg.maxSeqLen);

            long dW = dev.alloc(totalParams * 4L);
            long dGrad = dev.alloc(totalParams * 4L);
            long dM = dev.alloc(totalParams * 4L);
            long dV = dev.alloc(totalParams * 4L);
            dev.memcpyHtoD(dW, flat);
            zero(dev, mod, dGrad, totalParams);
            zero(dev, mod, dM, totalParams);
            zero(dev, mod, dV, totalParams);

            int pairs = headDim / 2;
            float[] cosT = new float[cfg.maxSeqLen * pairs];
            float[] sinT = new float[cfg.maxSeqLen * pairs];
            for (int p = 0; p < cfg.maxSeqLen; p++)
                for (int i = 0; i < pairs; i++) {
                    double theta = p / Math.pow(10000.0, (2.0 * i) / headDim);
                    cosT[p * pairs + i] = (float) Math.cos(theta);
                    sinT[p * pairs + i] = (float) Math.sin(theta);
                }
            long dCos = dev.alloc(cosT.length * 4L);
            long dSin = dev.alloc(sinT.length * 4L);
            dev.memcpyHtoD(dCos, cosT);
            dev.memcpyHtoD(dSin, sinT);

            long totalTokens = 0;
            int step = 0;
            for (int epoch = 0; epoch < cfg.epochs; epoch++) {
                for (Sample sample : samples) {
                    int t = Math.min(sample.tokens.length, T);
                    int[] tokens = sample.tokens;
                    int[] labels = new int[t];
                    float[] mask = new float[t];
                    for (int i = 0; i < t; i++) {
                        labels[i] = (i + 1 < t) ? tokens[i + 1] : tokens[i];
                        mask[i] = (i + 1 < t) ? 1.0f : 0.0f;
                    }
                    int validTokens = Math.max(1, t - 1);
                    totalTokens += validTokens;

                    float loss = step(dev, mod, dW, dGrad, tokens, labels, mask, t, dCos, dSin, validTokens);
                    step++;
                    adamw(dev, mod, dW, dGrad, dM, dV, cfg, step);
                    result.lossHistory.add((double) loss);
                }
            }

            dev.synchronize();
            dev.memcpyDtoH(flat, dW);
            result.flatWeights = flat;
            result.finalLoss = result.lossHistory.isEmpty() ? 0f : (float) (double) result.lossHistory.get(result.lossHistory.size() - 1);
            result.totalTokens = totalTokens;
            result.durationMs = System.currentTimeMillis() - start;
            result.tokensPerSecond = result.durationMs > 0 ? (totalTokens * 1000.0 / result.durationMs) : 0.0;
            result.freeMemBytesAfter = dev.memGetInfo()[0];

            dev.free(dW); dev.free(dGrad); dev.free(dM); dev.free(dV); dev.free(dCos); dev.free(dSin);
            // Synchronize so the cuMemFree calls are fully observed by the driver before
            // returning. Without this, a caller's immediate memGetInfo() may still report
            // the freed memory as allocated (the driver may retire async frees lazily),
            // which made device-memory-release checks (e.g. the SMALL-profile smoke test)
            // flaky when many GPU tests ran back-to-back in one JVM.
            dev.synchronize();
        } catch (Throwable t) {
            result.gpuUsed = false;
            result.failureReason = t.toString();
        }
        return result;
    }

    /** One forward + backward pass, accumulating gradients into dGrad. Returns mean per-token loss. */
    private float step(CudaDevice dev, Module mod, long dW, long dGrad, int[] tokens, int[] labels, float[] mask,
                       int T, long dCos, long dSin, int validTokens) {
        try {
        final float scale = 1.0f / (float) Math.sqrt(headDim);
        long dTokens = a(dev, T);
        long dLabels = a(dev, T);
        long dMask = a(dev, T);
        dev.memcpyHtoD(dTokens, tokens);
        dev.memcpyHtoD(dLabels, labels);
        dev.memcpyHtoD(dMask, mask, T);

        // Per-block forward activations (distinct buffers, no aliasing).
        long[] fX = new long[L + 1];          // fX[0] = embedding, fX[b+1] = block b output
        long[] fN1 = new long[L], fQ = new long[L], fK = new long[L], fV = new long[L], fAttnOut = new long[L];
        long[] fAttnProj = new long[L], fAfterAttn = new long[L], fN2 = new long[L];
        long[] fGate = new long[L], fUp = new long[L], fH = new long[L], fFfnOut = new long[L];
        long[] fProbs = new long[L];          // softmax probabilities [H, T, T] reused by backward
        for (int b = 0; b < L; b++) {
            fN1[b] = a(dev, T * D); fQ[b] = a(dev, T * D); fK[b] = a(dev, T * D); fV[b] = a(dev, T * D);
            fAttnOut[b] = a(dev, T * D); fAttnProj[b] = a(dev, T * D); fAfterAttn[b] = a(dev, T * D);
            fN2[b] = a(dev, T * D);
            fGate[b] = a(dev, T * F); fUp[b] = a(dev, T * F); fH[b] = a(dev, T * F); fFfnOut[b] = a(dev, T * D);
            fX[b + 1] = a(dev, T * D);
            fProbs[b] = a(dev, H * T * T);
        }
        fX[0] = a(dev, T * D);
        long dFinal = a(dev, T * D), dLogits = a(dev, T * V), dDLogits = a(dev, T * V);
        long dLoss = a(dev, 1);

        // ---- Forward ----
        // Single-sequence training still feeds the kernel's block-id mask with all-zero
        // block IDs (one causal block) so the packed-sequence kernel contract is uniform.
        long dBlockIds = a(dev, T);
        dev.memcpyHtoD(dBlockIds, new int[T]);
        mod.function("embed_fwd").launch(T * D, List.of(dW, dTokens, fX[0], T, D));
        for (int b = 0; b < L; b++) {
            rmsFwd(dev, mod, fX[b], dW + offAttnNorm(b) * 4L, fN1[b], T, D);
            gemm(dev, mod, fN1[b], dW + offWQ(b) * 4L, fQ[b], T, D, D, 0, 0);
            gemm(dev, mod, fN1[b], dW + offWK(b) * 4L, fK[b], T, D, D, 0, 0);
            gemm(dev, mod, fN1[b], dW + offWV(b) * 4L, fV[b], T, D, D, 0, 0);
            mod.function("rope_fwd").launch(T * H, List.of(fQ[b], dCos, dSin, D, H, T, 0));
            mod.function("rope_fwd").launch(T * H, List.of(fK[b], dCos, dSin, D, H, T, 0));
            attnFwd(mod, fQ[b], fK[b], fV[b], fAttnOut[b], fProbs[b], dBlockIds, T, scale);
            gemm(dev, mod, fAttnOut[b], dW + offWO(b) * 4L, fAttnProj[b], T, D, D, 0, 0);
            mod.function("addv").launch(T * D, List.of(fX[b], fAttnProj[b], fAfterAttn[b], T * D));
            rmsFwd(dev, mod, fAfterAttn[b], dW + offFfnNorm(b) * 4L, fN2[b], T, D);
            gemm(dev, mod, fN2[b], dW + offW1(b) * 4L, fGate[b], T, F, D, 0, 0);
            gemm(dev, mod, fN2[b], dW + offW3(b) * 4L, fUp[b], T, F, D, 0, 0);
            mod.function("swiglu_fwd").launch(T * F, List.of(fGate[b], fUp[b], fH[b], T * F));
            gemm(dev, mod, fH[b], dW + offW2(b) * 4L, fFfnOut[b], T, D, F, 0, 0);
            mod.function("addv").launch(T * D, List.of(fAfterAttn[b], fFfnOut[b], fX[b + 1], T * D));
        }
        rmsFwd(dev, mod, fX[L], dW + offOutNorm() * 4L, dFinal, T, D);
        gemm(dev, mod, dFinal, dW + offLmHead() * 4L, dLogits, T, V, D, 0, 0);

        // ---- Loss + dLogits ----
        float[] zeroOne = {0.0f};
        dev.memcpyHtoD(dLoss, zeroOne);
        mod.function("softmax_ce").launch(T, List.of(dLogits, dLabels, dMask, dDLogits, dLoss, T, V, (float) validTokens));

        // ---- Backward ----
        gemm(dev, mod, dFinal, dDLogits, dGrad + offLmHead() * 4L, D, V, T, 1, 0);  // dLmHead
        long dDFinal = a(dev, T * D);
        gemm(dev, mod, dDLogits, dW + offLmHead() * 4L, dDFinal, T, D, V, 0, 1);   // dFinal
        long dDX = a(dev, T * D);
        rmsBwd(dev, mod, dFinal, dW + offOutNorm() * 4L, dGrad + offOutNorm() * 4L, dDFinal, dDX, T, D);

        long dOut = dDX;
        for (int b = L - 1; b >= 0; b--) {
            // FFN backward
            long dDh = a(dev, T * F);
            gemm(dev, mod, dOut, dW + offW2(b) * 4L, dDh, T, F, D, 0, 1);            // dh = dOut @ W2^T
            gemm(dev, mod, fH[b], dOut, dGrad + offW2(b) * 4L, F, D, T, 1, 0);       // dW2 = H^T @ dOut
            long dDGate = a(dev, T * F), dDUp = a(dev, T * F);
            mod.function("swiglu_bwd").launch(T * F, List.of(fGate[b], fUp[b], dDh, dDGate, dDUp, T * F));
            long dN2b = a(dev, T * D);
            rmsFwd(dev, mod, fAfterAttn[b], dW + offFfnNorm(b) * 4L, dN2b, T, D);
            gemm(dev, mod, dN2b, dDGate, dGrad + offW1(b) * 4L, D, F, T, 1, 0);     // dW1
            gemm(dev, mod, dN2b, dDUp, dGrad + offW3(b) * 4L, D, F, T, 1, 0);       // dW3
            long dN2grad = a(dev, T * D);
            gemm(dev, mod, dDGate, dW + offW1(b) * 4L, dN2grad, T, D, F, 0, 1);
            long dN2grad2 = a(dev, T * D);
            gemm(dev, mod, dDUp, dW + offW3(b) * 4L, dN2grad2, T, D, F, 0, 1);
            mod.function("addv").launch(T * D, List.of(dN2grad, dN2grad2, dN2grad, T * D));
            long dAfterAttnB = a(dev, T * D);
            rmsBwd(dev, mod, fAfterAttn[b], dW + offFfnNorm(b) * 4L, dGrad + offFfnNorm(b) * 4L, dN2grad, dAfterAttnB, T, D);
            mod.function("add_into").launch(T * D, List.of(dAfterAttnB, dOut, T * D));

            // Attention backward
            gemm(dev, mod, fAttnOut[b], dAfterAttnB, dGrad + offWO(b) * 4L, D, D, T, 1, 0);  // dWO
            long dConcat = a(dev, T * D);
            gemm(dev, mod, dAfterAttnB, dW + offWO(b) * 4L, dConcat, T, D, D, 0, 1);          // dConcat
            long dDQ = a(dev, T * D), dDK = a(dev, T * D), dDV = a(dev, T * D);
            zero(dev, mod, dDQ, T * D); zero(dev, mod, dDK, T * D); zero(dev, mod, dDV, T * D);
            attnBwdDv(mod, fProbs[b], dConcat, dDV, dBlockIds, T);
            attnBwdDqdk(mod, fQ[b], fK[b], fV[b], dConcat, fProbs[b], dDQ, dDK, dBlockIds, T, scale);
            mod.function("rope_bwd").launch(T * H, List.of(dDQ, dCos, dSin, D, H, T, 0));
            mod.function("rope_bwd").launch(T * H, List.of(dDK, dCos, dSin, D, H, T, 0));
            long dN1b = a(dev, T * D);
            rmsFwd(dev, mod, fX[b], dW + offAttnNorm(b) * 4L, dN1b, T, D);
            gemm(dev, mod, dN1b, dDQ, dGrad + offWQ(b) * 4L, D, D, T, 1, 0);   // dWQ
            gemm(dev, mod, dN1b, dDK, dGrad + offWK(b) * 4L, D, D, T, 1, 0);   // dWK
            gemm(dev, mod, dN1b, dDV, dGrad + offWV(b) * 4L, D, D, T, 1, 0);   // dWV
            long dN1grad = a(dev, T * D);
            gemm(dev, mod, dDQ, dW + offWQ(b) * 4L, dN1grad, T, D, D, 0, 1);
            long tmp = a(dev, T * D);
            gemm(dev, mod, dDK, dW + offWK(b) * 4L, tmp, T, D, D, 0, 1);
            mod.function("add_into").launch(T * D, List.of(dN1grad, tmp, T * D));
            gemm(dev, mod, dDV, dW + offWV(b) * 4L, tmp, T, D, D, 0, 1);
            mod.function("add_into").launch(T * D, List.of(dN1grad, tmp, T * D));
            long dXAttn = a(dev, T * D);
            rmsBwd(dev, mod, fX[b], dW + offAttnNorm(b) * 4L, dGrad + offAttnNorm(b) * 4L, dN1grad, dXAttn, T, D);
            long dBlockIn = a(dev, T * D);
            mod.function("addv").launch(T * D, List.of(dAfterAttnB, dXAttn, dBlockIn, T * D));
            dOut = dBlockIn;
        }
        mod.function("embed_bwd").launch(T * D, List.of(dTokens, dOut, dGrad, T, D));

        dev.synchronize();
        float[] lossBuf = new float[1];
        dev.memcpyDtoH(lossBuf, dLoss);
        float loss = lossBuf[0] / validTokens;
        return loss;
        } finally {
            freeScratch(dev);
        }
    }

    /**
     * Forward-only pass: returns logits [T, V] for the given token sequence using the
     * supplied (already-initialised) flat weights. Used by tests to verify the GPU
     * forward kernels against an independent CPU reference.
     */
    public float[] forwardLogits(Config cfg, float[] flatWeights, int[] tokens) {
        CudaDevice dev = CudaDevice.tryCreate();
        if (dev == null) throw new IllegalStateException("No CUDA device");
        final float scale = 1.0f / (float) Math.sqrt(headDim);
        int T = tokens.length;
        long dW = 0L, dCos = 0L, dSin = 0L;
        try {
            Module mod = dev.compile("evo_transformer", cudaSource(cfg.maxSeqLen));
            dW = dev.alloc(flatWeights.length * 4L);
            dev.memcpyHtoD(dW, flatWeights);
            int pairs = headDim / 2;
            float[] cosT = new float[cfg.maxSeqLen * pairs], sinT = new float[cfg.maxSeqLen * pairs];
            for (int p = 0; p < cfg.maxSeqLen; p++) for (int i = 0; i < pairs; i++) {
                double theta = p / Math.pow(10000.0, (2.0 * i) / headDim);
                cosT[p * pairs + i] = (float) Math.cos(theta); sinT[p * pairs + i] = (float) Math.sin(theta);
            }
            dCos = dev.alloc(cosT.length * 4L);
            dSin = dev.alloc(sinT.length * 4L);
            dev.memcpyHtoD(dCos, cosT); dev.memcpyHtoD(dSin, sinT);

            long dTokens = a(dev, T);
            dev.memcpyHtoD(dTokens, tokens);
            long[] fX = new long[L + 1];
            long dFinal = a(dev, T * D), dLogits = a(dev, T * V);
            for (int b = 0; b <= L; b++) fX[b] = a(dev, T * D);
            long dN1 = a(dev, T * D), dQ = a(dev, T * D), dK = a(dev, T * D), dVb = a(dev, T * D);
            long dAttnOut = a(dev, T * D), dAttnProj = a(dev, T * D), dAfterAttn = a(dev, T * D);
            long dN2 = a(dev, T * D), dGate = a(dev, T * F), dUp = a(dev, T * F), dH = a(dev, T * F), dFfnOut = a(dev, T * D);
            long dProbs = a(dev, H * T * T);
            long dBlockIds = a(dev, T);
            dev.memcpyHtoD(dBlockIds, new int[T]);

            mod.function("embed_fwd").launch(T * D, List.of(dW, dTokens, fX[0], T, D));
            for (int b = 0; b < L; b++) {
                rmsFwd(dev, mod, fX[b], dW + offAttnNorm(b) * 4L, dN1, T, D);
                gemm(dev, mod, dN1, dW + offWQ(b) * 4L, dQ, T, D, D, 0, 0);
                gemm(dev, mod, dN1, dW + offWK(b) * 4L, dK, T, D, D, 0, 0);
                gemm(dev, mod, dN1, dW + offWV(b) * 4L, dVb, T, D, D, 0, 0);
                mod.function("rope_fwd").launch(T * H, List.of(dQ, dCos, dSin, D, H, T, 0));
                mod.function("rope_fwd").launch(T * H, List.of(dK, dCos, dSin, D, H, T, 0));
                attnFwd(mod, dQ, dK, dVb, dAttnOut, dProbs, dBlockIds, T, scale);
                gemm(dev, mod, dAttnOut, dW + offWO(b) * 4L, dAttnProj, T, D, D, 0, 0);
                mod.function("addv").launch(T * D, List.of(fX[b], dAttnProj, dAfterAttn, T * D));
                rmsFwd(dev, mod, dAfterAttn, dW + offFfnNorm(b) * 4L, dN2, T, D);
                gemm(dev, mod, dN2, dW + offW1(b) * 4L, dGate, T, F, D, 0, 0);
                gemm(dev, mod, dN2, dW + offW3(b) * 4L, dUp, T, F, D, 0, 0);
                mod.function("swiglu_fwd").launch(T * F, List.of(dGate, dUp, dH, T * F));
                gemm(dev, mod, dH, dW + offW2(b) * 4L, dFfnOut, T, D, F, 0, 0);
                mod.function("addv").launch(T * D, List.of(dAfterAttn, dFfnOut, fX[b + 1], T * D));
            }
            rmsFwd(dev, mod, fX[L], dW + offOutNorm() * 4L, dFinal, T, D);
            gemm(dev, mod, dFinal, dW + offLmHead() * 4L, dLogits, T, V, D, 0, 0);
            dev.synchronize();
            float[] logits = new float[T * V];
            dev.memcpyDtoH(logits, dLogits);
            return logits;
        } finally {
            freeScratch(dev);
            if (dSin != 0L) dev.free(dSin);
            if (dCos != 0L) dev.free(dCos);
            if (dW != 0L) dev.free(dW);
        }
    }

    private void adamw(CudaDevice dev, Module mod, long dW, long dGrad, long dM, long dV, Config cfg, int step) {
        long dNorm = a(dev, 1);
        float[] z = {0.0f};
        dev.memcpyHtoD(dNorm, z);
        gradNormSq(mod, dGrad, dNorm, totalParams);
        dev.synchronize();
        float[] nb = new float[1];
        dev.memcpyDtoH(nb, dNorm);
        float globalNorm = (float) Math.sqrt(nb[0]);
        float clipScale = (cfg.maxGradNorm > 0 && globalNorm > cfg.maxGradNorm) ? (cfg.maxGradNorm / globalNorm) : 1.0f;
        float bias1 = 1.0f - (float) Math.pow(cfg.beta1, step);
        float bias2 = 1.0f - (float) Math.pow(cfg.beta2, step);
        // Legacy path: apply weight decay uniformly (all-ones mask) to preserve the
        // historical standalone-trainer behaviour.
        long dDecayMask = dev.alloc(totalParams * 4L);
        int[] decayMask = new int[totalParams];
        java.util.Arrays.fill(decayMask, 1);
        dev.memcpyHtoD(dDecayMask, decayMask);
        mod.function("adamw").launch(totalParams, List.of(dW, dGrad, dM, dV, dDecayMask,
                cfg.learningRate, cfg.beta1, cfg.beta2, cfg.eps, cfg.weightDecay, clipScale, bias1, bias2, totalParams));
        dev.free(dDecayMask);
        zero(dev, mod, dGrad, totalParams);
        freeScratch(dev);
    }

    // ---- helpers ----
    private long a(CudaDevice dev, int elems) {
        long p = dev.alloc(elems * 4L);
        scratchPointers.add(p);
        return p;
    }

    private void freeScratch(CudaDevice dev) {
        for (long p : scratchPointers) dev.free(p);
        scratchPointers.clear();
    }
    private void zero(CudaDevice dev, Module mod, long buf, int n) { mod.function("zero").launch(n, List.of(buf, n)); }
    private void gemm(CudaDevice dev, Module mod, long A, long B, long C, int M, int N, int K, int ta, int tb) {
        String kernelName = eu.kalafatic.evolution.gpu.adapter.GpuTrainingKernelPolicy.gemmKernelName();
        if ("gemm_tiled32".equals(kernelName)) {
            int gridX = (N + 31) / 32;
            int gridY = (M + 31) / 32;
            int sharedMemBytes = 2 * 32 * 33 * 4;
            mod.function(kernelName).launchGrid2D(gridX, gridY, 16, 16, sharedMemBytes,
                    List.of(A, B, C, M, N, K, ta, tb));
            return;
        }
        int gridX = (N + TILE - 1) / TILE;
        int gridY = (M + TILE - 1) / TILE;
        int blockX = TILE, blockY = TILE;
        int sharedMemBytes = 2 * TILE * TILE * 4; // two float tiles
        mod.function(kernelName).launchGrid2D(gridX, gridY, blockX, blockY, sharedMemBytes, List.of(A, B, C, M, N, K, ta, tb));
    }
    /** GEMM variant that accumulates into C (for weight gradients across accumulate() calls). */
    private void gemmAcc(CudaDevice dev, Module mod, long A, long B, long C, int M, int N, int K, int ta, int tb) {
        int gridX = (N + TILE - 1) / TILE;
        int gridY = (M + TILE - 1) / TILE;
        int sharedMemBytes = 2 * TILE * TILE * 4;
        mod.function("gemm_acc").launchGrid2D(gridX, gridY, TILE, TILE, sharedMemBytes,
                List.of(A, B, C, M, N, K, ta, tb));
    }
    private void rmsFwd(CudaDevice dev, Module mod, long x, long w, long y, int rows, int dim) {
        mod.function("rmsnorm_fwd").launch(rows, List.of(x, w, y, rows, dim, 1e-5f));
    }
    private void rmsBwd(CudaDevice dev, Module mod, long x, long w, long dw, long dy, long dx, int rows, int dim) {
        mod.function("rmsnorm_bwd").launch(rows, List.of(x, w, dy, dx, dw, rows, dim, 1e-5f));
    }
    private void attnFwd(Module mod, long q, long k, long v, long out, long probs,
                         long blockIds, int t, float scale) {
        mod.function("attn_fwd").launch(t * H,
                List.of(q, k, v, out, probs, blockIds, t, D, H, scale));
    }
    private void attnBwdDv(Module mod, long probs, long dConcat, long dV,
                           long blockIds, int t) {
        mod.function("attn_bwd_dv").launch(H * t * headDim,
                List.of(probs, dConcat, blockIds, dV, t, D, H));
    }
    private void gradNormSq(Module mod, long dGrad, long dNorm, int n) {
        String fn = eu.kalafatic.evolution.gpu.adapter.GpuTrainingKernelPolicy.legacyKernelSet()
                ? "grad_norm_sq_legacy" : "grad_norm_sq";
        mod.function(fn).launch(n, List.of(dGrad, dNorm, n));
    }
    private void attnBwdDqdk(Module mod, long q, long k, long v, long dConcat, long probs,
                             long dQ, long dK, long blockIds, int t, float scale) {
        if (eu.kalafatic.evolution.gpu.adapter.GpuTrainingKernelPolicy.legacyKernelSet()) {
            mod.function("attn_bwd_dqdk_legacy").launch(t * H,
                    List.of(q, k, v, dConcat, probs, blockIds, dQ, dK, t, D, H, scale));
            return;
        }
        // Split attention backward into an atomic-free dQ pass and a fully parallel dK
        // pass. The dQ pass overwrites `probs` with dScore after attn_bwd_dv consumed it.
        mod.function("attn_bwd_dq").launch(t * H,
                List.of(q, k, v, dConcat, probs, blockIds, dQ, t, D, H, scale));
        mod.function("attn_bwd_dk").launch(t * D,
                List.of(q, blockIds, probs, dK, t, D, H));
    }

    // Weight offsets (in floats).
    private int offAttnNorm(int b) { return embSize + b * (normSize + 4 * qkvSize + normSize + 2 * w1Size + w2Size); }
    private int offWQ(int b) { return offAttnNorm(b) + normSize; }
    private int offWK(int b) { return offWQ(b) + qkvSize; }
    private int offWV(int b) { return offWK(b) + qkvSize; }
    private int offWO(int b) { return offWV(b) + qkvSize; }
    private int offFfnNorm(int b) { return offWO(b) + qkvSize; }
    private int offW1(int b) { return offFfnNorm(b) + normSize; }
    private int offW3(int b) { return offW1(b) + w1Size; }
    private int offW2(int b) { return offW3(b) + w1Size; }
    private int offOutNorm() { return embSize + L * (normSize + 4 * qkvSize + normSize + 2 * w1Size + w2Size); }
    private int offLmHead() { return offOutNorm() + normSize; }

    // =====================================================================
    // Sinusoidal positional encoding (matches PositionalEncoding.calculateEncodings)
    // =====================================================================
    static float[] buildPositionalEncoding(int maxSeqLen, int dModel) {
        float[] pe = new float[maxSeqLen * dModel];
        for (int pos = 0; pos < maxSeqLen; pos++) {
            for (int i = 0; i < dModel; i += 2) {
                double divTerm = Math.pow(10000.0, (double) i / dModel);
                pe[pos * dModel + i] = (float) Math.sin(pos / divTerm);
                if (i + 1 < dModel) pe[pos * dModel + i + 1] = (float) Math.cos(pos / divTerm);
            }
        }
        return pe;
    }

    /**
     * Per-parameter weight-decay mask matching {@code EvoLlmTrainer.ModelParameterGroups}:
     * rank-1 parameters (the RMSNorm weights) are excluded from weight decay; all other
     * parameters (embedding, Q/K/V/O, gate/up/down, output head) are decayed.
     */
    int[] buildDecayMask() {
        int[] mask = new int[totalParams];
        int off = 0;
        java.util.Arrays.fill(mask, off, off + embSize, 1); off += embSize;
        for (int b = 0; b < L; b++) {
            off += normSize;                                   // attn_norm (no decay)
            java.util.Arrays.fill(mask, off, off + 4 * qkvSize, 1); off += 4 * qkvSize; // WQ,WK,WV,WO
            off += normSize;                                   // ffn_norm (no decay)
            java.util.Arrays.fill(mask, off, off + 2 * w1Size + w2Size, 1); off += 2 * w1Size + w2Size; // W1,W3,W2
        }
        off += normSize;                                       // output_norm (no decay)
        java.util.Arrays.fill(mask, off, off + headSize, 1); off += headSize; // lm_head
        return mask;
    }

    // =====================================================================
    // Session — fine-grained GPU training backend.
    // Exposes forward+backward (accumulate) and AdamW (optimizerStep) at the
    // single-sequence granularity so an adapter can replicate EvoLlmTrainer's
    // micro-batch / gradient-accumulation / MEAN_PER_TOKEN semantics exactly.
    // Handles both RoPE and additive sinusoidal positional encoding.
    // =====================================================================
    public final class Session implements AutoCloseable {
        private final CudaDevice dev;
        private final Module mod;
        private final Config cfg;
        private final long dW, dGrad, dM, dV;
        private final long dCos, dSin, dPosEnc, dDecayMask;
        private final boolean useRoPE;
        private final int maxSeqLen;
        // Reusable scratch buffers allocated once in the constructor and reused across
        // accumulate() calls. This avoids ~40 cuMemAlloc/cuMemFree pairs per forward+
        // backward pass, which was a significant host-side overhead.
        private long dTokens, dLabels, dMask, dBlockIds;
        private long[] fX, fN1, fQ, fK, fV, fAttnOut, fAttnProj, fAfterAttn, fN2;
        private long[] fGate, fUp, fH, fFfnOut, fProbs;
        private long dFinal, dLogits, dDLogits, dLoss;
        // Backward pass scratch buffers (pre-allocated, reused across accumulate() calls).
        // Indexed 0..15 for the backward pass temporaries.
        private long[] bScratch = new long[16];
        private int scratchMaxSeqLen = -1;
        private int stepCount = 0;
        private boolean closed = false;
        private float currentLr;
        // Adaptive gradient-clipping state: an EMA of the global gradient norm and the
        // effective clip threshold applied last step (for observability).
        private float runningGradNorm = -1.0f;
        private float lastGradNorm = -1.0f;
        private float lastClipThreshold = -1.0f;

        public Session(Config cfg) {
            this.cfg = cfg;
            this.useRoPE = cfg.useRoPE;
            this.currentLr = cfg.learningRate;
            this.maxSeqLen = cfg.maxSeqLen;
            this.dev = CudaDevice.tryCreate();
            if (dev == null) throw new IllegalStateException("No CUDA device available");
            this.mod = dev.compile("evo_transformer", cudaSource(cfg.maxSeqLen));
            this.dW = dev.alloc(totalParams * 4L);
            this.dGrad = dev.alloc(totalParams * 4L);
            this.dM = dev.alloc(totalParams * 4L);
            this.dV = dev.alloc(totalParams * 4L);
            zero(dev, mod, dGrad, totalParams);
            zero(dev, mod, dM, totalParams);
            zero(dev, mod, dV, totalParams);

            int[] decayMask = buildDecayMask();
            this.dDecayMask = dev.alloc(decayMask.length * 4L);
            dev.memcpyHtoD(dDecayMask, decayMask);

            if (useRoPE) {
                int pairs = headDim / 2;
                float[] cosT = new float[cfg.maxSeqLen * pairs];
                float[] sinT = new float[cfg.maxSeqLen * pairs];
                for (int p = 0; p < cfg.maxSeqLen; p++)
                    for (int i = 0; i < pairs; i++) {
                        double theta = p / Math.pow(10000.0, (2.0 * i) / headDim);
                        cosT[p * pairs + i] = (float) Math.cos(theta);
                        sinT[p * pairs + i] = (float) Math.sin(theta);
                    }
                this.dCos = dev.alloc(cosT.length * 4L);
                this.dSin = dev.alloc(sinT.length * 4L);
                dev.memcpyHtoD(dCos, cosT);
                dev.memcpyHtoD(dSin, sinT);
                this.dPosEnc = 0;
            } else {
                this.dCos = 0;
                this.dSin = 0;
                float[] pe = buildPositionalEncoding(cfg.maxSeqLen, D);
                this.dPosEnc = dev.alloc(pe.length * 4L);
                dev.memcpyHtoD(dPosEnc, pe);
            }

            // Pre-allocate scratch buffers for the maximum sequence length. These are
            // reused across accumulate() calls to avoid per-call cuMemAlloc/cuMemFree.
            allocateScratch(cfg.maxSeqLen);
        }

        /** Allocate (or reallocate) scratch buffers for the given sequence length. */
        private void allocateScratch(int maxT) {
            if (maxT <= scratchMaxSeqLen) return;
            // Free old buffers if reallocating.
            if (scratchMaxSeqLen > 0) {
                freeScratchBuffers();
            }
            scratchMaxSeqLen = maxT;
            long perBlockF = (long) maxT * F * 4L;   // size of a t*F buffer
            long perBlockD = (long) maxT * D * 4L;   // size of a t*D buffer

            dTokens = dev.alloc((long) maxT * 4L);
            dLabels = dev.alloc((long) maxT * 4L);
            dMask = dev.alloc((long) maxT * 4L);
            dBlockIds = dev.alloc((long) maxT * 4L);

            fX = new long[L + 1];
            fN1 = new long[L]; fQ = new long[L]; fK = new long[L]; fV = new long[L];
            fAttnOut = new long[L]; fAttnProj = new long[L]; fAfterAttn = new long[L];
            fN2 = new long[L];
            fGate = new long[L]; fUp = new long[L]; fH = new long[L]; fFfnOut = new long[L];
            fProbs = new long[L];
            for (int b = 0; b < L; b++) {
                fN1[b] = dev.alloc(perBlockD);
                fQ[b] = dev.alloc(perBlockD);
                fK[b] = dev.alloc(perBlockD);
                fV[b] = dev.alloc(perBlockD);
                fAttnOut[b] = dev.alloc(perBlockD);
                fAttnProj[b] = dev.alloc(perBlockD);
                fAfterAttn[b] = dev.alloc(perBlockD);
                fN2[b] = dev.alloc(perBlockD);
                fGate[b] = dev.alloc(perBlockF);
                fUp[b] = dev.alloc(perBlockF);
                fH[b] = dev.alloc(perBlockF);
                fFfnOut[b] = dev.alloc(perBlockD);
                fX[b + 1] = dev.alloc(perBlockD);
                fProbs[b] = dev.alloc((long) H * maxT * maxT * 4L);
            }
            fX[0] = dev.alloc((long) maxT * D * 4L);
            dFinal = dev.alloc((long) maxT * D * 4L);
            dLogits = dev.alloc((long) maxT * V * 4L);
            dDLogits = dev.alloc((long) maxT * V * 4L);
            dLoss = dev.alloc(4L);

            // Backward pass scratch buffers (3 of t*F + 13 of t*D per block).
            bScratch = new long[16];
            for (int b = 0; b < 16; b++) {
                // Buffers 0-2: t*F (dDh, dDGate, dDUp); buffers 3-15: t*D
                long bufSize = (b < 3) ? perBlockF : perBlockD;
                bScratch[b] = dev.alloc(bufSize);
            }
        }

        private void freeScratchBuffers() {
            dev.free(dTokens); dev.free(dLabels); dev.free(dMask); dev.free(dBlockIds);
            for (int b = 0; b < L; b++) {
                dev.free(fN1[b]); dev.free(fQ[b]); dev.free(fK[b]); dev.free(fV[b]);
                dev.free(fAttnOut[b]); dev.free(fAttnProj[b]); dev.free(fAfterAttn[b]);
                dev.free(fN2[b]);
                dev.free(fGate[b]); dev.free(fUp[b]); dev.free(fH[b]); dev.free(fFfnOut[b]);
                dev.free(fX[b + 1]); dev.free(fProbs[b]);
            }
            dev.free(fX[0]); dev.free(dFinal); dev.free(dLogits); dev.free(dDLogits); dev.free(dLoss);
            for (int b = 0; b < 16; b++) {
                if (bScratch[b] != 0) dev.free(bScratch[b]);
            }
        }

        public String deviceName() { return dev.getDeviceName(); }
        public long totalMemBytes() { return dev.getTotalMemBytes(); }
        public long freeMemBytes() { return dev.memGetInfo()[0]; }
        public int getStepCount() { return stepCount; }
        public boolean usesRoPE() { return useRoPE; }
        /** Maximum sequence length this session was configured with. */
        public int getMaxSeqLen() { return maxSeqLen; }

        /** Override the learning rate used by subsequent {@link #optimizerStep()} calls. */
        public void setLearningRate(float lr) { this.currentLr = lr; }

        /** Copy host flat weights (in EVO layout) into device memory. */
        public void loadWeights(float[] flat) {
            if (flat.length != totalParams)
                throw new IllegalArgumentException("Expected " + totalParams + " floats, got " + flat.length);
            dev.memcpyHtoD(dW, flat);
        }

        /** Copy device weights back to a host flat buffer (in EVO layout). */
        public void downloadWeights(float[] out) {
            if (out.length != totalParams)
                throw new IllegalArgumentException("Expected " + totalParams + " floats, got " + out.length);
            dev.synchronize();
            dev.memcpyDtoH(out, dW);
        }

        /** Copy device AdamW first/second moments back to host flat buffers (in EVO layout). */
        public void downloadMoments(float[] m, float[] v) {
            if (m.length != totalParams || v.length != totalParams)
                throw new IllegalArgumentException("Expected " + totalParams + " floats per moment vector");
            dev.synchronize();
            dev.memcpyDtoH(m, dM);
            dev.memcpyDtoH(v, dV);
        }

        /** Upload host AdamW first/second moments into device memory (in EVO layout). */
        public void loadMoments(float[] m, float[] v) {
            if (m.length != totalParams || v.length != totalParams)
                throw new IllegalArgumentException("Expected " + totalParams + " floats per moment vector");
            dev.memcpyHtoD(dM, m);
            dev.memcpyHtoD(dV, v);
        }

        /** Restores the optimizer step counter (for resumed runs). */
        public void setStepCount(int stepCount) {
            this.stepCount = stepCount;
        }

        /**
         * GPU-side phase timing for a single accumulate() call, separated by CUDA events
         * recorded on the device stream. {@link #forwardNanos} covers the forward pass
         * (embedding through softmax/cross-entropy); {@link #backwardNanos} covers the
         * backward pass. Both exclude host-side transfers and synchronization.
         */
        public static final class Timings {
            public long forwardNanos;
            public long backwardNanos;
        }

        /** Forward + loss + backward for one sequence; accumulates grads into dGrad. Returns raw loss sum. */
        public float accumulate(int[] tokens, int[] labels, float[] mask, int t, float normFactor) {
            return accumulate(tokens, labels, mask, null, t, normFactor, null);
        }

        /** Forward + loss + backward for one sequence with timing info. */
        public float accumulate(int[] tokens, int[] labels, float[] mask, int t, float normFactor, Timings timings) {
            return accumulate(tokens, labels, mask, null, t, normFactor, timings);
        }

        /**
         * Forward + loss + backward for one packed sequence window, with optional GPU-event
         * phase timing. When {@code blockIds} is non-null, attention is block-diagonal:
         * positions in the same block attend to each other, positions in different blocks
         * do not. This enables sequence packing: multiple short conversations are
         * concatenated into one window with block IDs separating them.
         *
         * @param tokens     concatenated input token IDs for all sequences in the window
         * @param labels     concatenated next-token label IDs
         * @param mask       loss mask (1.0 for valid next-token positions, 0.0 for padding/EOS)
         * @param blockIds   block ID per position (null = single sequence, causal masking)
         * @param t          total number of positions in the window
         * @param normFactor gradient normalization factor (typically valid token count)
         * @param timings    optional timing collector
         */
        public float accumulate(int[] tokens, int[] labels, float[] mask, int[] blockIds,
                                int t, float normFactor, Timings timings) {
            // Ensure scratch buffers are large enough for this sequence length.
            if (t > scratchMaxSeqLen) allocateScratch(t);

            long evStart = 0, evFwdEnd = 0, evBwdEnd = 0;
            try {
            final float scale = 1.0f / (float) Math.sqrt(headDim);
            dev.memcpyHtoD(dTokens, tokens, t);
            dev.memcpyHtoD(dLabels, labels, t);
            dev.memcpyHtoD(dMask, mask, t);
            if (blockIds != null) {
                dev.memcpyHtoD(dBlockIds, blockIds, t);
            } else {
                // One causal block covering all positions: identical semantics to
                // single-sequence causal attention while satisfying the packed-sequence
                // kernel parameter contract.
                dev.memcpyHtoD(dBlockIds, new int[t]);
            }

            // ---- Forward ----
            if (timings != null) {
                evStart = dev.createEvent();
                evFwdEnd = dev.createEvent();
                evBwdEnd = dev.createEvent();
                dev.recordEvent(evStart);
            }
            mod.function("embed_fwd").launch(t * D, List.of(dW, dTokens, fX[0], t, D));
            if (!useRoPE) mod.function("posenc_fwd").launch(t * D, List.of(fX[0], dPosEnc, t * D));
            for (int b = 0; b < L; b++) {
                rmsFwd(dev, mod, fX[b], dW + offAttnNorm(b) * 4L, fN1[b], t, D);
                gemm(dev, mod, fN1[b], dW + offWQ(b) * 4L, fQ[b], t, D, D, 0, 0);
                gemm(dev, mod, fN1[b], dW + offWK(b) * 4L, fK[b], t, D, D, 0, 0);
                gemm(dev, mod, fN1[b], dW + offWV(b) * 4L, fV[b], t, D, D, 0, 0);
                if (useRoPE) {
                    mod.function("rope_fwd").launch(t * H, List.of(fQ[b], dCos, dSin, D, H, t, 0));
                    mod.function("rope_fwd").launch(t * H, List.of(fK[b], dCos, dSin, D, H, t, 0));
                }
                attnFwd(mod, fQ[b], fK[b], fV[b], fAttnOut[b], fProbs[b], dBlockIds, t, scale);
                gemm(dev, mod, fAttnOut[b], dW + offWO(b) * 4L, fAttnProj[b], t, D, D, 0, 0);
                mod.function("addv").launch(t * D, List.of(fX[b], fAttnProj[b], fAfterAttn[b], t * D));
                rmsFwd(dev, mod, fAfterAttn[b], dW + offFfnNorm(b) * 4L, fN2[b], t, D);
                gemm(dev, mod, fN2[b], dW + offW1(b) * 4L, fGate[b], t, F, D, 0, 0);
                gemm(dev, mod, fN2[b], dW + offW3(b) * 4L, fUp[b], t, F, D, 0, 0);
                mod.function("swiglu_fwd").launch(t * F, List.of(fGate[b], fUp[b], fH[b], t * F));
                gemm(dev, mod, fH[b], dW + offW2(b) * 4L, fFfnOut[b], t, D, F, 0, 0);
                mod.function("addv").launch(t * D, List.of(fAfterAttn[b], fFfnOut[b], fX[b + 1], t * D));
            }
            rmsFwd(dev, mod, fX[L], dW + offOutNorm() * 4L, dFinal, t, D);
            gemm(dev, mod, dFinal, dW + offLmHead() * 4L, dLogits, t, V, D, 0, 0);

            // ---- Loss + dLogits ----
            float[] zeroOne = {0.0f};
            dev.memcpyHtoD(dLoss, zeroOne);
            mod.function("softmax_ce").launch(t, List.of(dLogits, dLabels, dMask, dDLogits, dLoss, t, V, normFactor));
            if (timings != null) dev.recordEvent(evFwdEnd);

            // ---- Backward ----
            // Use backward scratch buffers (pre-allocated) instead of per-call alloc/free.
            long b_dDh   = bScratch[0];      // backward scratch buffer 0
            long b_dDGate = bScratch[1];     // backward scratch buffer 1
            long b_dDUp   = bScratch[2];     // backward scratch buffer 2
            long b_dN2b   = bScratch[3];     // backward scratch buffer 3
            long b_dN2grad = bScratch[4];    // backward scratch buffer 4
            long b_dN2grad2 = bScratch[5];   // backward scratch buffer 5
            long b_dAfterAttnB = bScratch[6];// backward scratch buffer 6
            long b_dConcat = bScratch[7];    // backward scratch buffer 7
            long b_dDQ = bScratch[8];        // backward scratch buffer 8
            long b_dDK = bScratch[9];        // backward scratch buffer 9
            long b_dDV = bScratch[10];       // backward scratch buffer 10
            long b_dN1b = bScratch[11];      // backward scratch buffer 11
            long b_dN1grad = bScratch[12];   // backward scratch buffer 12
            long b_tmp = bScratch[13];       // backward scratch buffer 13
            long b_dXAttn = bScratch[14];    // backward scratch buffer 14
            long b_dBlockIn = bScratch[15];  // backward scratch buffer 15

            gemmAcc(dev, mod, dFinal, dDLogits, dGrad + offLmHead() * 4L, D, V, t, 1, 0);   // dLmHead
            // Upstream gradient w.r.t. output-norm must go into a SEPARATE buffer; the
            // output-norm backward also needs the forward input fX[L] (not the upstream
            // gradient). Reusing dFinal for both corrupted every downstream gradient.
            long dFinalUp = bScratch[14]; // temporary; reused later as b_dXAttn inside blocks
            gemm(dev, mod, dDLogits, dW + offLmHead() * 4L, dFinalUp, t, D, V, 0, 1);    // dFinal
            rmsBwd(dev, mod, fX[L], dW + offOutNorm() * 4L, dGrad + offOutNorm() * 4L, dFinalUp, dFinal, t, D);

            long dOut = dFinal;
            for (int b = L - 1; b >= 0; b--) {
                gemm(dev, mod, dOut, dW + offW2(b) * 4L, b_dDh, t, F, D, 0, 1);             // dh = dOut @ W2^T
                gemmAcc(dev, mod, fH[b], dOut, dGrad + offW2(b) * 4L, F, D, t, 1, 0);        // dW2
                mod.function("swiglu_bwd").launch(t * F, List.of(fGate[b], fUp[b], b_dDh, b_dDGate, b_dDUp, t * F));
                rmsFwd(dev, mod, fAfterAttn[b], dW + offFfnNorm(b) * 4L, b_dN2b, t, D);
                gemmAcc(dev, mod, b_dN2b, b_dDGate, dGrad + offW1(b) * 4L, D, F, t, 1, 0);        // dW1
                gemmAcc(dev, mod, b_dN2b, b_dDUp, dGrad + offW3(b) * 4L, D, F, t, 1, 0);         // dW3
                gemm(dev, mod, b_dDGate, dW + offW1(b) * 4L, b_dN2grad, t, D, F, 0, 1);
                gemm(dev, mod, b_dDUp, dW + offW3(b) * 4L, b_dN2grad2, t, D, F, 0, 1);
                mod.function("addv").launch(t * D, List.of(b_dN2grad, b_dN2grad2, b_dN2grad, t * D));
                rmsBwd(dev, mod, fAfterAttn[b], dW + offFfnNorm(b) * 4L, dGrad + offFfnNorm(b) * 4L, b_dN2grad, b_dAfterAttnB, t, D);
                mod.function("add_into").launch(t * D, List.of(b_dAfterAttnB, dOut, t * D));

                gemmAcc(dev, mod, fAttnOut[b], b_dAfterAttnB, dGrad + offWO(b) * 4L, D, D, t, 1, 0);  // dWO
                gemm(dev, mod, b_dAfterAttnB, dW + offWO(b) * 4L, b_dConcat, t, D, D, 0, 1);          // dConcat
                zero(dev, mod, b_dDQ, t * D); zero(dev, mod, b_dDK, t * D); zero(dev, mod, b_dDV, t * D);
                attnBwdDv(mod, fProbs[b], b_dConcat, b_dDV, dBlockIds, t);
                attnBwdDqdk(mod, fQ[b], fK[b], fV[b], b_dConcat, fProbs[b], b_dDQ, b_dDK, dBlockIds, t, scale);
                if (useRoPE) {
                    mod.function("rope_bwd").launch(t * H, List.of(b_dDQ, dCos, dSin, D, H, t, 0));
                    mod.function("rope_bwd").launch(t * H, List.of(b_dDK, dCos, dSin, D, H, t, 0));
                }
                rmsFwd(dev, mod, fX[b], dW + offAttnNorm(b) * 4L, b_dN1b, t, D);
                gemmAcc(dev, mod, b_dN1b, b_dDQ, dGrad + offWQ(b) * 4L, D, D, t, 1, 0);   // dWQ
                gemmAcc(dev, mod, b_dN1b, b_dDK, dGrad + offWK(b) * 4L, D, D, t, 1, 0);   // dWK
                gemmAcc(dev, mod, b_dN1b, b_dDV, dGrad + offWV(b) * 4L, D, D, t, 1, 0);   // dWV
                gemm(dev, mod, b_dDQ, dW + offWQ(b) * 4L, b_dN1grad, t, D, D, 0, 1);
                gemm(dev, mod, b_dDK, dW + offWK(b) * 4L, b_tmp, t, D, D, 0, 1);
                mod.function("add_into").launch(t * D, List.of(b_dN1grad, b_tmp, t * D));
                gemm(dev, mod, b_dDV, dW + offWV(b) * 4L, b_tmp, t, D, D, 0, 1);
                mod.function("add_into").launch(t * D, List.of(b_dN1grad, b_tmp, t * D));
                rmsBwd(dev, mod, fX[b], dW + offAttnNorm(b) * 4L, dGrad + offAttnNorm(b) * 4L, b_dN1grad, b_dXAttn, t, D);
                mod.function("addv").launch(t * D, List.of(b_dAfterAttnB, b_dXAttn, b_dBlockIn, t * D));
                dOut = b_dBlockIn;
            }
            mod.function("embed_bwd").launch(t * D, List.of(dTokens, dOut, dGrad, t, D));
            if (timings != null) dev.recordEvent(evBwdEnd);

            dev.synchronize();
            if (timings != null) {
                timings.forwardNanos = (long) (dev.eventElapsedMs(evStart, evFwdEnd) * 1_000_000.0);
                timings.backwardNanos = (long) (dev.eventElapsedMs(evFwdEnd, evBwdEnd) * 1_000_000.0);
            }
            float[] lossBuf = new float[1];
            dev.memcpyDtoH(lossBuf, dLoss);
            return lossBuf[0];
            } finally {
                // Note: scratch buffers are pre-allocated and reused, not freed per call.
                // CUDA events are still destroyed to avoid resource leaks.
                if (timings != null) {
                    dev.destroyEvent(evStart);
                    dev.destroyEvent(evFwdEnd);
                    dev.destroyEvent(evBwdEnd);
                }
            }
        }

        /**
         * Forward-only pass for validation: computes the cross-entropy loss sum for one
         * sequence on the device WITHOUT running the backward pass. Used for validation so
         * that evaluating the model does not allocate the large CPU-side attention
         * activations (which would exhaust the JVM heap at long sequence lengths).
         * Returns the raw loss sum over the valid (unmasked) positions.
         */
        public float forwardLoss(int[] tokens, int[] labels, float[] mask, int t) {
            List<Long> sc = new ArrayList<>();
            java.util.function.IntFunction<Long> s = n -> { long p = dev.alloc(n * 4L); sc.add(p); return p; };
            try {
                final float scale = 1.0f / (float) Math.sqrt(headDim);
                long dTokens = s.apply(t), dLabels = s.apply(t), dMask = s.apply(t);
                long dBlockIds = s.apply(t);
                dev.memcpyHtoD(dTokens, tokens);
                dev.memcpyHtoD(dLabels, labels);
                dev.memcpyHtoD(dMask, mask, t);
                dev.memcpyHtoD(dBlockIds, new int[t]);

                long[] fX = new long[L + 1];
                long[] fN1 = new long[L], fQ = new long[L], fK = new long[L], fV = new long[L], fAttnOut = new long[L];
                long[] fAttnProj = new long[L], fAfterAttn = new long[L], fN2 = new long[L];
                long[] fGate = new long[L], fUp = new long[L], fH = new long[L], fFfnOut = new long[L];
                long[] fProbs = new long[L];
                for (int b = 0; b < L; b++) {
                    fN1[b] = s.apply(t * D); fQ[b] = s.apply(t * D); fK[b] = s.apply(t * D); fV[b] = s.apply(t * D);
                    fAttnOut[b] = s.apply(t * D); fAttnProj[b] = s.apply(t * D); fAfterAttn[b] = s.apply(t * D);
                    fN2[b] = s.apply(t * D);
                    fGate[b] = s.apply(t * F); fUp[b] = s.apply(t * F); fH[b] = s.apply(t * F); fFfnOut[b] = s.apply(t * D);
                    fX[b + 1] = s.apply(t * D);
                    fProbs[b] = s.apply(H * t * t);
                }
                fX[0] = s.apply(t * D);
                long dFinal = s.apply(t * D), dLogits = s.apply(t * V), dDLogits = s.apply(t * V);
                long dLoss = s.apply(1);

                mod.function("embed_fwd").launch(t * D, List.of(dW, dTokens, fX[0], t, D));
                if (!useRoPE) mod.function("posenc_fwd").launch(t * D, List.of(fX[0], dPosEnc, t * D));
                for (int b = 0; b < L; b++) {
                    rmsFwd(dev, mod, fX[b], dW + offAttnNorm(b) * 4L, fN1[b], t, D);
                    gemm(dev, mod, fN1[b], dW + offWQ(b) * 4L, fQ[b], t, D, D, 0, 0);
                    gemm(dev, mod, fN1[b], dW + offWK(b) * 4L, fK[b], t, D, D, 0, 0);
                    gemm(dev, mod, fN1[b], dW + offWV(b) * 4L, fV[b], t, D, D, 0, 0);
                    if (useRoPE) {
                        mod.function("rope_fwd").launch(t * H, List.of(fQ[b], dCos, dSin, D, H, t, 0));
                        mod.function("rope_fwd").launch(t * H, List.of(fK[b], dCos, dSin, D, H, t, 0));
                    }
                    attnFwd(mod, fQ[b], fK[b], fV[b], fAttnOut[b], fProbs[b], dBlockIds, t, scale);
                    gemm(dev, mod, fAttnOut[b], dW + offWO(b) * 4L, fAttnProj[b], t, D, D, 0, 0);
                    mod.function("addv").launch(t * D, List.of(fX[b], fAttnProj[b], fAfterAttn[b], t * D));
                    rmsFwd(dev, mod, fAfterAttn[b], dW + offFfnNorm(b) * 4L, fN2[b], t, D);
                    gemm(dev, mod, fN2[b], dW + offW1(b) * 4L, fGate[b], t, F, D, 0, 0);
                    gemm(dev, mod, fN2[b], dW + offW3(b) * 4L, fUp[b], t, F, D, 0, 0);
                    mod.function("swiglu_fwd").launch(t * F, List.of(fGate[b], fUp[b], fH[b], t * F));
                    gemm(dev, mod, fH[b], dW + offW2(b) * 4L, fFfnOut[b], t, D, F, 0, 0);
                    mod.function("addv").launch(t * D, List.of(fAfterAttn[b], fFfnOut[b], fX[b + 1], t * D));
                }
                rmsFwd(dev, mod, fX[L], dW + offOutNorm() * 4L, dFinal, t, D);
                gemm(dev, mod, dFinal, dW + offLmHead() * 4L, dLogits, t, V, D, 0, 0);

                float[] zeroOne = {0.0f};
                dev.memcpyHtoD(dLoss, zeroOne);
                mod.function("softmax_ce").launch(t, List.of(dLogits, dLabels, dMask, dDLogits, dLoss, t, V, 1.0f));

                dev.synchronize();
                float[] lossBuf = new float[1];
                dev.memcpyDtoH(lossBuf, dLoss);
                return lossBuf[0];
            } finally {
                for (long p : sc) dev.free(p);
            }
        }

        /** AdamW step: grad-norm clip + update + zero grads (respecting the decay mask). */
        public void optimizerStep() {
            stepCount++;
            long dNorm = dev.alloc(4L);
            float[] z = {0.0f};
            dev.memcpyHtoD(dNorm, z);
            gradNormSq(mod, dGrad, dNorm, totalParams);
            dev.synchronize();
            float[] nb = new float[1];
            dev.memcpyDtoH(nb, dNorm);
            float globalNorm = (float) Math.sqrt(nb[0]);
            lastGradNorm = globalNorm;

            // Adaptive gradient clipping: clip at `clipFactor × EMA(globalNorm)`, so the
            // threshold tracks the actual gradient scale instead of a fixed 1.0. The EMA is
            // seeded from the first observed norm; NaN/Inf norms fall back to no clipping
            // (the caller detects non-finite loss/gradients separately).
            float clipScale;
            if (Float.isNaN(globalNorm) || Float.isInfinite(globalNorm)) {
                clipScale = 1.0f;
                lastClipThreshold = -1.0f;
            } else if (cfg.clipFactor > 0.0f) {
                if (runningGradNorm < 0.0f || stepCount == 1) {
                    runningGradNorm = globalNorm;
                } else {
                    // Slow EMA (decay 0.99) tracks the *stable* gradient scale; a sudden
                    // spike barely moves it, so the spike is clipped back to the threshold.
                    runningGradNorm = runningGradNorm * 0.99f + globalNorm * 0.01f;
                }
                float threshold = cfg.clipFactor * Math.max(runningGradNorm, 1e-6f);
                lastClipThreshold = threshold;
                clipScale = globalNorm > threshold ? threshold / globalNorm : 1.0f;
            } else {
                lastClipThreshold = cfg.maxGradNorm;
                clipScale = (cfg.maxGradNorm > 0 && globalNorm > cfg.maxGradNorm)
                        ? (cfg.maxGradNorm / globalNorm) : 1.0f;
            }

            float bias1 = 1.0f - (float) Math.pow(cfg.beta1, stepCount);
            float bias2 = 1.0f - (float) Math.pow(cfg.beta2, stepCount);
            mod.function("adamw").launch(totalParams, List.of(dW, dGrad, dM, dV, dDecayMask,
                    currentLr, cfg.beta1, cfg.beta2, cfg.eps, cfg.weightDecay, clipScale, bias1, bias2, totalParams));
            zero(dev, mod, dGrad, totalParams);
            dev.free(dNorm);
        }

        /** Global gradient norm observed at the last optimizer step (or -1 before any step). */
        public float getLastGradNorm() { return lastGradNorm; }

        /** Effective clip threshold applied at the last optimizer step (or -1). */
        public float getLastClipThreshold() { return lastClipThreshold; }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            // Buffers may still be referenced by queued kernels (e.g. constructor zeroing
            // or a caller's last accumulate/optimizerStep without a final sync). Wait for
            // the device before returning memory to the shared ENR allocator so a later
            // session cannot reallocate an address that is still being written.
            try {
                dev.synchronize();
            } catch (Throwable ignored) {
            }
            if (scratchMaxSeqLen > 0) {
                freeScratchBuffers();
                scratchMaxSeqLen = -1;
            }
            dev.free(dW);
            dev.free(dGrad);
            dev.free(dM);
            dev.free(dV);
            dev.free(dDecayMask);
            if (dCos != 0) dev.free(dCos);
            if (dSin != 0) dev.free(dSin);
            if (dPosEnc != 0) dev.free(dPosEnc);
        }
    }
}
