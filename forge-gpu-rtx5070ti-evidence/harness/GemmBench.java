import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Microbenchmark of the generic GEMM kernel vs the SM120 tiled32 specialization. */
public class GemmBench {
    public static void main(String[] args) throws Exception {
        String outCsv = args.length > 0 ? args[0] : "/tmp/evo-forge-gpu/results/gemm_microbench.csv";
        int repeats = args.length > 1 ? Integer.parseInt(args[1]) : 30;
        CudaDevice dev = CudaDevice.tryCreate();
        if (dev == null) throw new IllegalStateException("no CUDA device");
        String src = GpuTrainingEngine.cudaSourceForTest().replace("__MAXT__", "64");
        CudaDevice.Module mod = dev.compile("evo_transformer", src);

        int[][] sizes = {
                // M, N, K, ta, tb, label
                {256, 1024, 256, 0, 0},
                {256, 256, 1024, 0, 1},
                {256, 256, 256, 0, 0},
                {256, 1024, 256, 0, 1},
                {256, 256, 256, 1, 0},
                {256, 1024, 1024, 0, 0},
                {512, 2048, 512, 0, 0}
        };
        try (PrintWriter csv = new PrintWriter(new FileWriter(outCsv))) {
            csv.println("M,N,K,ta,tb,kernel,repeats,avg_ms,gflops,max_abs_diff_vs_generic");
            for (int[] sz : sizes) {
                int M = sz[0], N = sz[1], K = sz[2], ta = sz[3], tb = sz[4];
                float[] hA = new float[M * K];
                float[] hB = new float[K * N];
                Random r = new Random(1234 + M + N + K);
                for (int i = 0; i < hA.length; i++) hA[i] = (r.nextFloat() - 0.5f) * 0.2f;
                for (int i = 0; i < hB.length; i++) hB[i] = (r.nextFloat() - 0.5f) * 0.2f;
                long dA = dev.alloc((long) hA.length * 4L);
                long dB = dev.alloc((long) hB.length * 4L);
                long dC = dev.alloc((long) M * N * 4L);
                dev.memcpyHtoD(dA, hA);
                dev.memcpyHtoD(dB, hB);
                float[] outGeneric = new float[M * N];
                float[] outTiled = new float[M * N];
                for (String kernel : new String[]{"gemm", "gemm_tiled32"}) {
                    int tile = "gemm_tiled32".equals(kernel) ? 32 : 16;
                    int block = "gemm_tiled32".equals(kernel) ? 16 : 16;
                    int gridX = (N + tile - 1) / tile;
                    int gridY = (M + tile - 1) / tile;
                    int sharedBytes = "gemm_tiled32".equals(kernel) ? 2 * 32 * 33 * 4 : 2 * 16 * 16 * 4;
                    // Warmup and numerical check.
                    mod.function(kernel).launchGrid2D(gridX, gridY, block, block, sharedBytes,
                            List.of(dA, dB, dC, M, N, K, ta, tb));
                    dev.synchronize();
                    float[] out = new float[M * N];
                    dev.memcpyDtoH(out, dC);
                    if ("gemm".equals(kernel)) System.arraycopy(out, 0, outGeneric, 0, out.length);
                    else System.arraycopy(out, 0, outTiled, 0, out.length);
                    double maxAbsDiff = 0;
                    if ("gemm_tiled32".equals(kernel)) {
                        for (int i = 0; i < out.length; i++) {
                            maxAbsDiff = Math.max(maxAbsDiff, Math.abs(outGeneric[i] - outTiled[i]));
                        }
                    }
                    // Timed launches.
                    long ev0 = dev.createEvent();
                    long ev1 = dev.createEvent();
                    dev.recordEvent(ev0);
                    for (int i = 0; i < repeats; i++) {
                        mod.function(kernel).launchGrid2D(gridX, gridY, block, block, sharedBytes,
                                List.of(dA, dB, dC, M, N, K, ta, tb));
                    }
                    dev.recordEvent(ev1);
                    dev.synchronize();
                    double totalMs = dev.eventElapsedMs(ev0, ev1);
                    dev.destroyEvent(ev0);
                    dev.destroyEvent(ev1);
                    double avgMs = totalMs / repeats;
                    double gflops = 2.0 * M * N * K / (avgMs / 1000.0) / 1e9;
                    csv.printf("%d,%d,%d,%d,%d,%s,%d,%.5f,%.3f,%.9g%n",
                            M, N, K, ta, tb, kernel, repeats, avgMs, gflops, maxAbsDiff);
                    System.out.printf("M=%d N=%d K=%d ta=%d tb=%d %-12s avg=%.5f ms %.1f GFLOP/s maxDiff=%.3g%n",
                            M, N, K, ta, tb, kernel, avgMs, gflops, maxAbsDiff);
                }
                dev.free(dA); dev.free(dB); dev.free(dC);
            }
        }
        System.out.println("WROTE " + outCsv);
    }
}
