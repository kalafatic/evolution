package eu.kalafatic.evolution.gpu.trainer;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Native GPU training calibration benchmark.
 *
 * <p>Measures the actual execution of the real transformer training kernels (forward,
 * backward, AdamW) at the actual model dimensions, sequence length and batch
 * configuration — NOT an unrelated synthetic matmul. It reuses the same
 * {@link GpuTrainingEngine.Session} (and its CUDA-event phase timing) that the production
 * {@code GpuTrainingAdapter} uses, so the reported throughput is representative of real
 * training.</p>
 */
public final class GpuCalibrationBenchmark {

    /** Fast calibration default: measured steps for small workloads. */
    public static final int DEFAULT_FAST_MEASURED_STEPS = 20;
    /** Default measured steps for representative workloads. */
    public static final int DEFAULT_MEASURED_STEPS = 30;
    /** Default warm-up steps (eliminate first-use JIT/alloc effects). */
    public static final int DEFAULT_WARMUP_STEPS = 3;

    public static final class Config {
        public GpuTrainingEngine.Config engine = new GpuTrainingEngine.Config();
        public int sequenceLength = 128;
        public int configuredBatchSize = 8;
        public int accumulationSteps = 1;
        public int warmupSteps = DEFAULT_WARMUP_STEPS;
        public int measuredSteps = DEFAULT_MEASURED_STEPS;
        public long seed = 42L;
    }

    /**
     * Runs calibration on the actual model config. Returns a result with {@code finite == false}
     * and an {@code errors} entry when CUDA is unavailable or the run fails.
     */
    public GpuCalibrationResult calibrate(Config cfg) {
        GpuCalibrationResult r = new GpuCalibrationResult();
        GpuTrainingEngine.Config ec = cfg.engine;

        r.vocabSize = ec.vocabSize;
        r.dModel = ec.dModel;
        r.numHeads = ec.numHeads;
        r.numBlocks = ec.numBlocks;
        r.dff = ec.dff;
        r.maxSeqLen = ec.maxSeqLen;
        r.sequenceLength = Math.min(cfg.sequenceLength, Math.max(1, ec.maxSeqLen));
        r.configuredBatchSize = Math.max(1, cfg.configuredBatchSize);
        r.accumulationSteps = Math.max(1, cfg.accumulationSteps);
        r.effectiveBatchSize = r.configuredBatchSize * r.accumulationSteps;
        r.useRoPE = ec.useRoPE;
        r.warmupSteps = Math.max(0, cfg.warmupSteps);
        r.measuredSteps = Math.max(1, cfg.measuredSteps);

        CudaDevice dev = CudaDevice.tryCreate();
        if (dev == null) {
            r.finite = false;
            r.errors.add("No CUDA device available");
            r.confidenceLabel = "LOW";
            return r;
        }

        r.gpuName = dev.getDeviceName();
        r.computeCapabilityMajor = dev.getComputeCapabilityMajor();
        r.computeCapabilityMinor = dev.getComputeCapabilityMinor();
        long[] mem = dev.memGetInfo();
        r.freeVramBeforeBytes = mem[0];
        r.totalVramBytes = dev.getTotalMemBytes();

        int T = r.sequenceLength;
        int B = r.effectiveBatchSize;
        int V = ec.vocabSize;

        try (GpuTrainingEngine.Session session = new GpuTrainingEngine(ec).openSession(ec)) {
            session.loadWeights(new GpuTrainingEngine(ec).initWeights(ec));

            // Representative training tensors: B sequences of length T, next-token labels.
            Random rand = new Random(cfg.seed);
            List<int[]> tokensList = new ArrayList<>(B);
            List<int[]> labelsList = new ArrayList<>(B);
            List<float[]> maskList = new ArrayList<>(B);
            for (int b = 0; b < B; b++) {
                int[] toks = new int[T];
                int[] labs = new int[T];
                float[] msk = new float[T];
                for (int i = 0; i < T; i++) {
                    toks[i] = rand.nextInt(Math.max(1, V));
                    labs[i] = (i + 1 < T) ? toks[i + 1] : toks[i];
                    msk[i] = (i + 1 < T) ? 1.0f : 0.0f;
                }
                tokensList.add(toks);
                labelsList.add(labs);
                maskList.add(msk);
            }

            // Warm-up (excluded from steady-state measurement).
            for (int w = 0; w < r.warmupSteps; w++) {
                runStep(session, tokensList, labelsList, maskList, T, new GpuTrainingEngine.Session.Timings());
            }

            // Measured steps.
            List<Long> stepNanos = new ArrayList<>(r.measuredSteps);
            long forwardNanos = 0, backwardNanos = 0, optimizerNanos = 0;
            long minFree = Long.MAX_VALUE;
            for (int s = 0; s < r.measuredSteps; s++) {
                GpuTrainingEngine.Session.Timings tm = new GpuTrainingEngine.Session.Timings();
                long start = System.nanoTime();
                long opt = runStep(session, tokensList, labelsList, maskList, T, tm);
                long total = System.nanoTime() - start;
                stepNanos.add(total);
                forwardNanos += tm.forwardNanos;
                backwardNanos += tm.backwardNanos;
                optimizerNanos += opt;

                long[] m = dev.memGetInfo();
                minFree = Math.min(minFree, m[0]);
            }

            dev.synchronize();
            long[] after = dev.memGetInfo();
            r.freeVramAfterBytes = after[0];
            // Our incremental peak allocation = free-before minus the minimum free observed.
            // (Total - minFree would also include other processes' VRAM, which we do not own.)
            r.peakVramBytes = Math.max(0, r.freeVramBeforeBytes - minFree);

            int n = stepNanos.size();
            List<Long> sorted = new ArrayList<>(stepNanos);
            Collections.sort(sorted);
            double sumMs = 0.0;
            for (long ns : stepNanos) sumMs += ns / 1_000_000.0;
            r.averageStepMs = sumMs / n;
            r.medianStepMs = sorted.get(n / 2) / 1_000_000.0;
            int p90Idx = Math.min(n - 1, (int) Math.ceil(0.90 * n) - 1);
            r.p90StepMs = sorted.get(p90Idx) / 1_000_000.0;

            r.forwardMs = forwardNanos / 1_000_000.0;
            r.backwardMs = backwardNanos / 1_000_000.0;
            r.optimizerMs = optimizerNanos / 1_000_000.0;

            double stepSec = r.averageStepMs / 1000.0;
            if (stepSec > 0) {
                r.samplesPerSecond = B / stepSec;
                r.tokensPerSecond = (double) B * (T - 1) / stepSec;
            }

            // Confidence from sample-count and step-time variability.
            double mean = r.averageStepMs;
            double variance = 0.0;
            for (long ns : stepNanos) {
                double d = ns / 1_000_000.0 - mean;
                variance += d * d;
            }
            variance /= n;
            double cv = mean > 0 ? Math.sqrt(variance) / mean : Double.POSITIVE_INFINITY;

            if (n >= 10 && cv < 0.15) {
                r.confidence = 0.9;
                r.confidenceLabel = "HIGH";
            } else if (n >= 5 && cv < 0.35) {
                r.confidence = 0.6;
                r.confidenceLabel = "MEDIUM";
            } else {
                r.confidence = 0.3;
                r.confidenceLabel = "LOW";
            }

            if (r.sequenceLength < ec.maxSeqLen) {
                r.warnings.add("Calibrated at sequenceLength=" + r.sequenceLength
                        + " < maxSeqLen=" + ec.maxSeqLen + "; throughput is length-dependent.");
            }
        } catch (Throwable t) {
            r.finite = false;
            r.errors.add(t.toString());
            r.confidenceLabel = "LOW";
        }
        return r;
    }

    /** Executes one optimizer step (accumulate effectiveBatch sequences + AdamW). Returns optimizer wall-time ns. */
    private long runStep(GpuTrainingEngine.Session session, List<int[]> tokens, List<int[]> labels,
                         List<float[]> masks, int T, GpuTrainingEngine.Session.Timings tm) {
        int B = tokens.size();
        int valid = T - 1;
        double windowLoss = 0.0;
        for (int b = 0; b < B; b++) {
            tm.forwardNanos = 0;
            tm.backwardNanos = 0;
            windowLoss += session.accumulate(tokens.get(b), labels.get(b), masks.get(b), T, (float) (valid * B), tm);
        }
        long o0 = System.nanoTime();
        session.optimizerStep();
        return System.nanoTime() - o0;
    }
}
