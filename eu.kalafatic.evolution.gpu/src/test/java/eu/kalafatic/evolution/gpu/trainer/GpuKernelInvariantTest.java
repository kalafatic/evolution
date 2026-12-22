package eu.kalafatic.evolution.gpu.trainer;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import org.junit.Assume;
import org.junit.Test;

import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Real-GPU kernel contract regressions that are independent of model training.
 *
 * <p>{@code softmax_ce} previously returned early for masked positions without
 * writing their {@code dLogits} row. On fresh device memory that row happened to
 * be zero, but once ENR's shared allocator recycled a buffer that had held real
 * gradients (e.g. after closing a training session), the stale row leaked into
 * the next backward pass and corrupted training. The kernel must explicitly
 * zero masked rows.</p>
 */
public class GpuKernelInvariantTest {

    @Test
    public void softmaxCeZeroesMaskedDLogitRowsEvenOnDirtyBuffers() {
        Assume.assumeTrue("CUDA device not available", CudaDevice.isAvailable());
        CudaDevice dev = CudaDevice.tryCreate();
        String src = GpuTrainingEngine.cudaSourceForTest().replace("__MAXT__", "64");
        CudaDevice.Module mod = dev.compile("kernel_invariant_test", src);

        int T = 8, V = 16;
        float[] logits = new float[T * V];
        Random r = new Random(11);
        for (int i = 0; i < logits.length; i++) logits[i] = (r.nextFloat() - 0.5f) * 4.0f;
        int[] labels = new int[T];
        float[] mask = new float[T];
        boolean[] masked = {true, true, false, true, false, false, false, false};
        for (int t = 0; t < T; t++) {
            labels[t] = t % V;
            mask[t] = masked[t] ? 1.0f : 0.0f;
        }
        float[] sentinel = new float[T * V];
        java.util.Arrays.fill(sentinel, 123.25f);

        long dLogitsIn = dev.alloc((long) logits.length * 4L);
        long dLabels = dev.alloc((long) T * 4L);
        long dMask = dev.alloc((long) T * 4L);
        long dDLogits = dev.alloc((long) T * V * 4L);
        long dLoss = dev.alloc(4L);
        try {
            dev.memcpyHtoD(dLogitsIn, logits);
            dev.memcpyHtoD(dLabels, labels);
            dev.memcpyHtoD(dMask, mask, T);
            dev.memcpyHtoD(dDLogits, sentinel);
            dev.memcpyHtoD(dLoss, new float[]{0.0f});
            mod.function("softmax_ce").launch(T,
                    List.of(dLogitsIn, dLabels, dMask, dDLogits, dLoss, T, V, 1.0f));
            dev.synchronize();
            float[] out = new float[T * V];
            dev.memcpyDtoH(out, dDLogits);
            for (int t = 0; t < T; t++) {
                for (int v = 0; v < V; v++) {
                    float got = out[t * V + v];
                    if (!masked[t]) {
                        assertEquals("masked row t=" + t + " v=" + v + " must be zeroed", 0.0f, got, 0.0f);
                    } else {
                        assertTrue("unmasked gradient must be finite", Float.isFinite(got));
                        assertTrue("unmasked row must have been overwritten from sentinel",
                                Math.abs(got - sentinel[t * V + v]) > 1e-6f);
                    }
                }
            }
            float[] lossOut = new float[1];
            dev.memcpyDtoH(lossOut, dLoss);
            assertTrue("loss must be finite and positive", Float.isFinite(lossOut[0]) && lossOut[0] > 0f);
        } finally {
            dev.free(dLogitsIn);
            dev.free(dLabels);
            dev.free(dMask);
            dev.free(dDLogits);
            dev.free(dLoss);
        }
    }
}
