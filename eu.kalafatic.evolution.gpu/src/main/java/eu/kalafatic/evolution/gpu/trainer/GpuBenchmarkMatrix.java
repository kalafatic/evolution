package eu.kalafatic.evolution.gpu.trainer;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;

/**
 * Reproducible SMALL-architecture benchmark matrix runner.
 *
 * <p>Runs the native training calibration benchmark at the actual SMALL dimensions
 * (vocab 15000, dModel 512, 8 heads, 8 blocks, dff 2048) across the requested sequence
 * length / batch matrix, printing per-configuration throughput, phase timing and peak VRAM.
 * Used for before/after comparison of the attention optimization.</p>
 *
 * <p>Usage: {@code java GpuBenchmarkMatrix [warmupSteps] [measuredSteps]}</p>
 */
public final class GpuBenchmarkMatrix {

    private GpuBenchmarkMatrix() {}

    public static void main(String[] args) {
        int warmup = args.length > 0 ? Integer.parseInt(args[0]) : 2;
        int measured = args.length > 1 ? Integer.parseInt(args[1]) : 10;

        if (!CudaDevice.isAvailable()) {
            System.out.println("No CUDA device available — benchmark NOT RUN.");
            return;
        }
        CudaDevice dev = CudaDevice.tryCreate();
        System.out.println("GPU: " + dev.getDeviceName() + " CC " + dev.getComputeCapabilityMajor()
                + "." + dev.getComputeCapabilityMinor() + " VRAM " + (dev.getTotalMemBytes() / (1024 * 1024)) + " MiB");

        int[][] matrix = {
                {128, 8, 1},
                {256, 8, 1},
                {512, 8, 1},
                {1024, 4, 1},
                {1024, 8, 1},
                {1024, 16, 1},
        };

        System.out.printf("%-8s %-7s %-12s %-12s %-12s %-12s %-12s %-12s %-10s%n",
                "seqLen", "batch", "avgStepMs", "fwdMs", "bwdMs", "optMs", "tok/s", "samples/s", "peakMB");
        for (int[] c : matrix) {
            try {
                GpuCalibrationBenchmark.Config cfg = new GpuCalibrationBenchmark.Config();
                cfg.engine.vocabSize = 15000;
                cfg.engine.dModel = 512;
                cfg.engine.numHeads = 8;
                cfg.engine.numBlocks = 8;
                cfg.engine.dff = 2048;
                cfg.engine.maxSeqLen = 1024;
                cfg.sequenceLength = c[0];
                cfg.configuredBatchSize = c[1];
                cfg.accumulationSteps = c[2];
                cfg.warmupSteps = warmup;
                cfg.measuredSteps = measured;
                cfg.seed = 42;

                GpuCalibrationResult r = new GpuCalibrationBenchmark().calibrate(cfg);
                if (!r.finite) {
                    System.out.printf("%-8d %-7d FAILED: %s%n", c[0], c[1], r.errors);
                    continue;
                }
                System.out.printf("%-8d %-7d %-12.1f %-12.1f %-12.1f %-12.1f %-12.0f %-12.2f %-10d%n",
                        c[0], c[1], r.averageStepMs, r.forwardMs, r.backwardMs, r.optimizerMs,
                        r.tokensPerSecond, r.samplesPerSecond, r.peakVramBytes / (1024 * 1024));
            } catch (Throwable t) {
                System.out.printf("%-8d %-7d ERROR: %s%n", c[0], c[1], t);
            }
        }
    }
}
