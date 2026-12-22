import eu.kalafatic.evolution.gpu.adapter.EnrCudaRuntimeBridge;
import eu.kalafatic.evolution.gpu.adapter.ForgeTrainingRuntime;
import eu.kalafatic.evolution.gpu.adapter.GpuExecutionPlan;
import eu.kalafatic.evolution.gpu.adapter.GpuTrainingKernelPolicy;
import eu.kalafatic.evolution.gpu.adapter.TrainingRequirements;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

import java.io.BufferedReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded Forge GPU benchmark harness. It runs the real GpuTrainingEngine
 * session through ForgeTrainingRuntime (and its ENR-shared CUDA allocator),
 * samples live GPU utilization/VRAM/power via nvidia-smi, and writes per-step
 * CSV plus a JSON summary for baseline-vs-optimized comparison.
 */
public class Bench {

    static final class Sample {
        long elapsedMs;
        String raw;
        int utilGpu;
        int utilMem;
        int memUsedMiB;
        int memFreeMiB;
        double powerW;
        int tempC;
        int smClockMHz;
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new LinkedHashMap<>();
        for (String s : args) {
            if (s.startsWith("--")) {
                int i = s.indexOf('=');
                if (i > 0) a.put(s.substring(2, i), s.substring(i + 1));
            }
        }
        String mode = a.getOrDefault("mode", "optimized");
        String outPrefix = a.getOrDefault("out", "/tmp/evo-forge-gpu/results/bench_" + mode);
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "3"));
        int steps = Integer.parseInt(a.getOrDefault("steps", "20"));
        int V = Integer.parseInt(a.getOrDefault("vocab", "2048"));
        int D = Integer.parseInt(a.getOrDefault("dmodel", "256"));
        int H = Integer.parseInt(a.getOrDefault("heads", "8"));
        int L = Integer.parseInt(a.getOrDefault("blocks", "4"));
        int F = Integer.parseInt(a.getOrDefault("dff", "1024"));
        int T = Integer.parseInt(a.getOrDefault("seq", "256"));
        int B = Integer.parseInt(a.getOrDefault("batch", "4"));
        long seed = Long.parseLong(a.getOrDefault("seed", "42"));
        float lr = Float.parseFloat(a.getOrDefault("lr", "0.001"));
        int samplerMs = Integer.parseInt(a.getOrDefault("samplerMs", "100"));

        Path outDir = Path.of(outPrefix).toAbsolutePath().getParent();
        if (outDir != null) Files.createDirectories(outDir);

        GpuTrainingEngine.Config cfg = new GpuTrainingEngine.Config();
        cfg.vocabSize = V;
        cfg.dModel = D;
        cfg.numHeads = H;
        cfg.numBlocks = L;
        cfg.dff = F;
        cfg.maxSeqLen = T;
        cfg.useRoPE = true;
        cfg.learningRate = lr;
        cfg.weightDecay = 0.01f;
        cfg.seed = (int) seed;

        GpuTrainingEngine engine = new GpuTrainingEngine(cfg);
        String executedKernel = GpuTrainingKernelPolicy.gemmKernelName();
        String executedKernelSet = GpuTrainingKernelPolicy.activeKernelSetName();

        EnrCudaRuntimeBridge bridge = EnrCudaRuntimeBridge.tryGet();
        long bridgeBytesBefore = bridge.available() ? bridge.allocatedBytes() : -1L;
        long bridgeCountBefore = bridge.available() ? bridge.activeAllocationCount() : -1L;

        // Sampler process.
        List<Sample> samples = new CopyOnWriteArrayList<>();
        long samplerStartEpoch = System.currentTimeMillis();
        Process samplerProc = null;
        Thread samplerThread = null;
        AtomicBoolean stopSampler = new AtomicBoolean(false);
        if (a.getOrDefault("sample", "true").equalsIgnoreCase("true")) {
            try {
                ProcessBuilder pb = new ProcessBuilder("nvidia-smi",
                        "--query-gpu=timestamp,utilization.gpu,utilization.memory,memory.used,memory.free,power.draw,temperature.gpu,clocks.current.sm",
                        "--format=csv,noheader,nounits", "-lms", Integer.toString(samplerMs));
                pb.redirectErrorStream(true);
                samplerProc = pb.start();
                final Process sp = samplerProc;
                samplerThread = new Thread(() -> {
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(sp.getInputStream()))) {
                        String line;
                        while ((line = r.readLine()) != null) {
                            if (stopSampler.get()) break;
                            String[] parts = line.split(",");
                            if (parts.length < 8) continue;
                            try {
                                Sample s = new Sample();
                                s.elapsedMs = System.currentTimeMillis() - samplerStartEpoch;
                                s.raw = line;
                                s.utilGpu = Integer.parseInt(parts[1].trim());
                                s.utilMem = Integer.parseInt(parts[2].trim());
                                s.memUsedMiB = Integer.parseInt(parts[3].trim());
                                s.memFreeMiB = Integer.parseInt(parts[4].trim());
                                s.powerW = Double.parseDouble(parts[5].trim());
                                s.tempC = Integer.parseInt(parts[6].trim());
                                s.smClockMHz = Integer.parseInt(parts[7].trim());
                                samples.add(s);
                            } catch (Throwable ignored) {
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }, "gpu-sampler");
                samplerThread.setDaemon(true);
                samplerThread.start();
            } catch (Throwable t) {
                samples.clear();
                samplerProc = null;
            }
        }

        // Prepare deterministic data and run the benchmark.
        CudaDevice dev = CudaDevice.tryCreate();
        long[] memBefore = dev.memGetInfo();
        long tOpen0 = System.nanoTime();
        ForgeTrainingRuntime runtime = ForgeTrainingRuntime.open(
                ForgeTrainingRuntime.requirementsFrom(cfg, B, 1, 1), "forge-benchmark-" + mode);
        long openMs = (System.nanoTime() - tOpen0) / 1_000_000L;
        GpuExecutionPlan plan = runtime.plan();
        GpuTrainingEngine.Session session = runtime.openSession(cfg);
        long tLoad0 = System.nanoTime();
        float[] initialWeights = engine.initWeights(cfg);
        session.loadWeights(initialWeights);
        long loadMs = (System.nanoTime() - tLoad0) / 1_000_000L;

        Random dataRnd = new Random(seed ^ 0x5EEDL);
        List<int[]> trainTokens = new ArrayList<>();
        List<int[]> trainLabels = new ArrayList<>();
        List<float[]> trainMasks = new ArrayList<>();
        for (int b = 0; b < B; b++) {
            int[] tok = new int[T];
            int[] lab = new int[T];
            float[] mask = new float[T];
            // Structured pattern plus noise: learnable, deterministic across modes.
            for (int t = 0; t < T; t++) {
                tok[t] = (b * 131 + t * 17 + dataRnd.nextInt(7)) % V;
                lab[t] = (t + 1 < T) ? (tok[t] + 1) % V : tok[t];
                mask[t] = (t + 1 < T) ? 1.0f : 0.0f;
            }
            trainTokens.add(tok);
            trainLabels.add(lab);
            trainMasks.add(mask);
        }
        List<int[]> valTokens = new ArrayList<>();
        List<int[]> valLabels = new ArrayList<>();
        List<float[]> valMasks = new ArrayList<>();
        Random valRnd = new Random(seed ^ 0xCAFEL);
        for (int b = 0; b < Math.max(1, B / 2); b++) {
            int[] tok = new int[T];
            int[] lab = new int[T];
            float[] mask = new float[T];
            for (int t = 0; t < T; t++) {
                tok[t] = (b * 97 + t * 13 + valRnd.nextInt(5)) % V;
                lab[t] = (t + 1 < T) ? (tok[t] + 1) % V : tok[t];
                mask[t] = (t + 1 < T) ? 1.0f : 0.0f;
            }
            valTokens.add(tok);
            valLabels.add(lab);
            valMasks.add(mask);
        }

        double valLossBefore = meanForwardLoss(session, valTokens, valLabels, valMasks, T);

        // Warmup.
        long warmupStartMs = System.currentTimeMillis();
        for (int s = 0; s < warmup; s++) {
            runStep(session, trainTokens, trainLabels, trainMasks, T, new GpuTrainingEngine.Session.Timings());
        }
        long warmupEndMs = System.currentTimeMillis();

        // Measured steps.
        long measuredStartMs = System.currentTimeMillis();
        List<Double> stepWallMs = new ArrayList<>();
        List<Double> stepForwardMs = new ArrayList<>();
        List<Double> stepBackwardMs = new ArrayList<>();
        List<Double> stepOptimizerMs = new ArrayList<>();
        List<Double> stepLoss = new ArrayList<>();
        List<Long> stepFreeBytes = new ArrayList<>();
        List<Long> stepEnrBytes = new ArrayList<>();
        long minFree = Long.MAX_VALUE;
        try (PrintWriter csv = new PrintWriter(new FileWriter(outPrefix + "_steps.csv"))) {
            csv.println("mode,step,wall_ms,forward_ms,backward_ms,optimizer_ms,loss,valid_tokens,tokens_per_sec,free_bytes,enr_allocated_bytes");
            for (int s = 1; s <= steps; s++) {
                GpuTrainingEngine.Session.Timings tm = new GpuTrainingEngine.Session.Timings();
                long t0 = System.nanoTime();
                double[] res = runStep(session, trainTokens, trainLabels, trainMasks, T, tm);
                long t1 = System.nanoTime();
                double wallMs = (t1 - t0) / 1_000_000.0;
                double optMs = res[0] / 1_000_000.0;
                double meanLoss = res[1];
                long free = dev.memGetInfo()[0];
                long enrBytes = bridge.available() ? bridge.allocatedBytes() : -1L;
                minFree = Math.min(minFree, free);
                int validTokens = B * (T - 1);
                double tps = validTokens / (wallMs / 1000.0);
                stepWallMs.add(wallMs);
                stepForwardMs.add(tm.forwardNanos / 1_000_000.0);
                stepBackwardMs.add(tm.backwardNanos / 1_000_000.0);
                stepOptimizerMs.add(optMs);
                stepLoss.add(meanLoss);
                stepFreeBytes.add(free);
                stepEnrBytes.add(enrBytes);
                csv.printf("%s,%d,%.4f,%.4f,%.4f,%.4f,%.8f,%d,%.3f,%d,%d%n",
                        mode, s, wallMs, tm.forwardNanos / 1_000_000.0,
                        tm.backwardNanos / 1_000_000.0, optMs, meanLoss,
                        validTokens, tps, free, enrBytes);
                csv.flush();
            }
        }
        long measuredEndMs = System.currentTimeMillis();
        double valLossAfter = meanForwardLoss(session, valTokens, valLabels, valMasks, T);

        dev.synchronize();
        float[] finalWeights = new float[initialWeights.length];
        session.downloadWeights(finalWeights);
        try (java.io.DataOutputStream dos = new java.io.DataOutputStream(
                new java.io.BufferedOutputStream(Files.newOutputStream(Path.of(outPrefix + "_weights.bin"))))) {
            for (float w : finalWeights) dos.writeFloat(w);
        }

        long[] memAfter = dev.memGetInfo();
        Map<String, String> selected = new LinkedHashMap<>();
        plan.selectedKernels().forEach((k, v) -> selected.put(String.valueOf(k), v));
        String planSummary = plan.diagnosticSummary();
        long bridgeBytesDuringSession = bridge.available() ? bridge.allocatedBytes() : -1L;
        session.close();
        long bridgeBytesMid = bridge.available() ? bridge.allocatedBytes() : -1L;
        runtime.close();
        long bridgeBytesAfter = bridge.available() ? bridge.allocatedBytes() : -1L;
        long bridgeCountAfter = bridge.available() ? bridge.activeAllocationCount() : -1L;
        long[] memAfterClose = dev.memGetInfo();

        stopSampler.set(true);
        if (samplerProc != null) {
            samplerProc.destroy();
            try { samplerProc.waitFor(2, TimeUnit.SECONDS); } catch (Throwable ignored) {}
            if (samplerProc.isAlive()) samplerProc.destroyForcibly();
        }
        if (samplerThread != null) samplerThread.join(2000);

        // Sampler CSV + statistics.
        List<Sample> measuredSamples = new ArrayList<>();
        for (Sample s : samples) {
            long absMs = samplerStartEpoch + s.elapsedMs;
            if (absMs >= measuredStartMs - samplerMs && absMs <= measuredEndMs + samplerMs) {
                measuredSamples.add(s);
            }
        }
        double[] gpuStats = sampleStats(samples, true);
        double[] measuredStats = sampleStats(measuredSamples.isEmpty() ? samples : measuredSamples, true);
        try (PrintWriter csv = new PrintWriter(new FileWriter(outPrefix + "_gpu_samples.csv"))) {
            csv.println("elapsed_ms,util_gpu_pct,util_mem_pct,mem_used_mib,mem_free_mib,power_w,temp_c,sm_clock_mhz");
            for (Sample s : samples) {
                csv.printf("%d,%d,%d,%d,%d,%.2f,%d,%d%n", s.elapsedMs, s.utilGpu, s.utilMem,
                        s.memUsedMiB, s.memFreeMiB, s.powerW, s.tempC, s.smClockMHz);
            }
        }

        double[] wallStats = stats(stepWallMs);
        double[] fwdStats = stats(stepForwardMs);
        double[] bwdStats = stats(stepBackwardMs);
        double[] optStats = stats(stepOptimizerMs);

        StringBuilder json = new StringBuilder();
        json.append("{\n");
        json.append("  \"mode\": \"").append(esc(mode)).append("\",\n");
        json.append("  \"executedGemmKernel\": \"").append(esc(executedKernel)).append("\",\n");
        json.append("  \"executedKernelSet\": \"").append(esc(executedKernelSet)).append("\",\n");
        json.append("  \"config\": {\"vocabSize\":").append(V).append(",\"dModel\":").append(D)
                .append(",\"numHeads\":").append(H).append(",\"numBlocks\":").append(L)
                .append(",\"dff\":").append(F).append(",\"seqLen\":").append(T)
                .append(",\"batch\":").append(B).append(",\"warmupSteps\":").append(warmup)
                .append(",\"measuredSteps\":").append(steps).append(",\"seed\":").append(seed)
                .append(",\"learningRate\":").append(lr)
                .append(",\"totalParams\":").append(engine.getTotalParams()).append("},\n");
        json.append("  \"device\": {\"name\": \"").append(esc(dev.getDeviceName()))
                .append("\",\"computeCapability\":\"").append(dev.getComputeCapabilityMajor())
                .append(".").append(dev.getComputeCapabilityMinor()).append("\",\"usesSharedEnrRuntime\":")
                .append(dev.usesSharedEnrRuntime()).append(",\"totalVramBytes\":").append(memBefore[1])
                .append(",\"freeVramBeforeBytes\":").append(memBefore[0])
                .append(",\"freeVramAfterCloseBytes\":").append(memAfterClose[0]).append("},\n");
        json.append("  \"adapter\": {\"backendName\":\"").append(esc(runtime.adapter().backendName()))
                .append("\",\"adapterId\":\"").append(esc(runtime.adapter().adapterId()))
                .append("\",\"openPlanMs\":").append(openMs)
                .append(",\"loadWeightsMs\":").append(loadMs)
                .append(",\"fits\":").append(plan.fits())
                .append(",\"selectedKernels\":").append(jsonMap(selected))
                .append(",\"planSummary\":\"").append(esc(planSummary)).append("\"},\n");
        json.append("  \"enrCoexistence\": {\"bridgeAvailable\":").append(bridge.available())
                .append(",\"sharedContextHandle\":\"").append(Long.toHexString(bridge.sharedContextHandle()))
                .append("\",\"allocatedBytesBefore\":").append(bridgeBytesBefore)
                .append(",\"allocatedBytesDuringSession\":").append(bridgeBytesDuringSession)
                .append(",\"allocatedBytesAfterSessionClose\":").append(bridgeBytesMid)
                .append(",\"allocatedBytesAfterClose\":").append(bridgeBytesAfter)
                .append(",\"activeCountBefore\":").append(bridgeCountBefore)
                .append(",\"activeCountAfterClose\":").append(bridgeCountAfter)
                .append(",\"allocationLeakBytes\":").append(bridgeBytesAfter - bridgeBytesBefore).append("},\n");
        json.append("  \"timing\": {\"warmupMs\":").append(warmupEndMs - warmupStartMs)
                .append(",\"measuredWallMs\":").append(measuredEndMs - measuredStartMs)
                .append(",\"stepWallMs\":{\"min\":").append(fmt(wallStats[0])).append(",\"avg\":").append(fmt(wallStats[1]))
                .append(",\"median\":").append(fmt(wallStats[2])).append(",\"p90\":").append(fmt(wallStats[3]))
                .append(",\"max\":").append(fmt(wallStats[4])).append("}")
                .append(",\"forwardMs\":{\"min\":").append(fmt(fwdStats[0])).append(",\"avg\":").append(fmt(fwdStats[1]))
                .append(",\"median\":").append(fmt(fwdStats[2])).append(",\"p90\":").append(fmt(fwdStats[3]))
                .append(",\"max\":").append(fmt(fwdStats[4])).append("}")
                .append(",\"backwardMs\":{\"min\":").append(fmt(bwdStats[0])).append(",\"avg\":").append(fmt(bwdStats[1]))
                .append(",\"median\":").append(fmt(bwdStats[2])).append(",\"p90\":").append(fmt(bwdStats[3]))
                .append(",\"max\":").append(fmt(bwdStats[4])).append("}")
                .append(",\"optimizerMs\":{\"min\":").append(fmt(optStats[0])).append(",\"avg\":").append(fmt(optStats[1]))
                .append(",\"median\":").append(fmt(optStats[2])).append(",\"p90\":").append(fmt(optStats[3]))
                .append(",\"max\":").append(fmt(optStats[4])).append("}")
                .append(",\"throughput\":{\"tokensPerSecAvg\":")
                .append(fmt((double) B * (T - 1) * 1000.0 / wallStats[1]))
                .append(",\"stepsPerSecAvg\":").append(fmt(1000.0 / wallStats[1]))
                .append(",\"tokensPerSecMedian\":").append(fmt((double) B * (T - 1) * 1000.0 / wallStats[2])).append("}},\n");
        json.append("  \"memory\": {\"peakForgeUsedBytes\":").append(Math.max(0L, memBefore[0] - minFree))
                .append(",\"minFreeBytesDuringRun\":").append(minFree)
                .append(",\"enrAllocatedBytesPeakInSteps\":").append(maxLong(stepEnrBytes))
                .append(",\"freeBytesAfterClose\":").append(memAfterClose[0])
                .append(",\"freeDeltaBeforeVsAfterCloseBytes\":")
                .append(memAfterClose[0] - memBefore[0]).append("},\n");
        json.append("  \"quality\": {\"lossFirst\":").append(fmt(stepLoss.isEmpty() ? Double.NaN : stepLoss.get(0)))
                .append(",\"lossLast\":").append(fmt(stepLoss.isEmpty() ? Double.NaN : stepLoss.get(stepLoss.size() - 1)))
                .append(",\"lossMin\":").append(fmt(stepLoss.stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN)))
                .append(",\"lossMax\":").append(fmt(stepLoss.stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN)))
                .append(",\"lossAllFinite\":").append(stepLoss.stream().allMatch(Double::isFinite))
                .append(",\"valLossBefore\":").append(fmt(valLossBefore))
                .append(",\"valLossAfter\":").append(fmt(valLossAfter))
                .append(",\"finalWeightL2\":").append(fmt(l2(finalWeights)))
                .append(",\"finalWeightHash\":\"").append(sha256Floats(finalWeights)).append("\"},\n");
        json.append("  \"gpuSamples\": {\"totalSamples\":").append(samples.size())
                .append(",\"samplerIntervalMs\":").append(samplerMs)
                .append(",\"warmupStartEpochMs\":").append(warmupStartMs)
                .append(",\"measuredStartEpochMs\":").append(measuredStartMs)
                .append(",\"measuredEndEpochMs\":").append(measuredEndMs)
                .append(",\"all\":{\"utilGpuAvg\":").append(fmt(gpuStats[0]))
                .append(",\"utilGpuMax\":").append(fmt(gpuStats[1]))
                .append(",\"memUsedAvgMiB\":").append(fmt(gpuStats[2]))
                .append(",\"memUsedMaxMiB\":").append(fmt(gpuStats[3]))
                .append(",\"powerAvgW\":").append(fmt(gpuStats[4]))
                .append(",\"powerMaxW\":").append(fmt(gpuStats[5]))
                .append(",\"smClockAvgMHz\":").append(fmt(gpuStats[6]))
                .append(",\"smClockMaxMHz\":").append(fmt(gpuStats[7])).append("}")
                .append(",\"measuredWindow\":{\"samples\":").append(measuredSamples.size())
                .append(",\"utilGpuAvg\":").append(fmt(measuredStats[0]))
                .append(",\"utilGpuMax\":").append(fmt(measuredStats[1]))
                .append(",\"memUsedAvgMiB\":").append(fmt(measuredStats[2]))
                .append(",\"memUsedMaxMiB\":").append(fmt(measuredStats[3]))
                .append(",\"powerAvgW\":").append(fmt(measuredStats[4]))
                .append(",\"powerMaxW\":").append(fmt(measuredStats[5]))
                .append(",\"smClockAvgMHz\":").append(fmt(measuredStats[6]))
                .append(",\"smClockMaxMHz\":").append(fmt(measuredStats[7])).append("}}\n");
        json.append("}\n");
        String prefixPath = outPrefix + ".json";
        Files.writeString(Path.of(prefixPath), json.toString());
        System.out.println("WROTE " + prefixPath);
        System.out.println("MODE=" + mode + " kernelSet=" + executedKernelSet + " kernel=" + executedKernel
                + " wallAvgMs=" + fmt(wallStats[1]) + " tokens/s=" + fmt((double) B * (T - 1) * 1000.0 / wallStats[1])
                + " gpuUtilAvg=" + fmt(measuredStats[0]) + " gpuUtilMax=" + fmt(measuredStats[1])
                + " memPeakUsedMiB=" + fmt(measuredStats[3])
                + " lossFirst=" + fmt(stepLoss.isEmpty() ? Double.NaN : stepLoss.get(0))
                + " lossLast=" + fmt(stepLoss.isEmpty() ? Double.NaN : stepLoss.get(stepLoss.size() - 1))
                + " valLossBefore=" + fmt(valLossBefore) + " valLossAfter=" + fmt(valLossAfter));
    }

    /** Returns [optimizerWallNanos, meanLoss]. */
    static double[] runStep(GpuTrainingEngine.Session session, List<int[]> toks, List<int[]> labs,
                            List<float[]> masks, int T, GpuTrainingEngine.Session.Timings tm) {
        int B = toks.size();
        int validPerSeq = Math.max(1, T - 1);
        float normFactor = (float) (validPerSeq * B);
        double lossSum = 0.0;
        long fwdSum = 0L;
        long bwdSum = 0L;
        for (int b = 0; b < B; b++) {
            GpuTrainingEngine.Session.Timings per = new GpuTrainingEngine.Session.Timings();
            lossSum += session.accumulate(toks.get(b), labs.get(b), masks.get(b), T, normFactor, per);
            fwdSum += per.forwardNanos;
            bwdSum += per.backwardNanos;
        }
        tm.forwardNanos = fwdSum;
        tm.backwardNanos = bwdSum;
        long o0 = System.nanoTime();
        session.optimizerStep();
        long o1 = System.nanoTime();
        return new double[]{o1 - o0, lossSum / normFactor};
    }

    static double meanForwardLoss(GpuTrainingEngine.Session session, List<int[]> toks, List<int[]> labs,
                                  List<float[]> masks, int T) {
        int B = toks.size();
        double sum = 0.0;
        for (int b = 0; b < B; b++) {
            sum += session.forwardLoss(toks.get(b), labs.get(b), masks.get(b), T);
        }
        return sum / ((double) B * Math.max(1, T - 1));
    }

    static double[] stats(List<Double> values) {
        if (values.isEmpty()) return new double[]{Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        double[] arr = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        double sum = 0;
        for (double v : arr) sum += v;
        int p90 = Math.min(arr.length - 1, (int) Math.ceil(arr.length * 0.90) - 1);
        return new double[]{arr[0], sum / arr.length, arr[arr.length / 2], arr[p90], arr[arr.length - 1]};
    }

    /** Returns [utilAvg, utilMax, memAvg, memMax, powerAvg, powerMax, clockAvg, clockMax]. */
    static double[] sampleStats(List<Sample> list, boolean unused) {
        if (list.isEmpty()) {
            double nan = Double.NaN;
            return new double[]{nan, nan, nan, nan, nan, nan, nan, nan};
        }
        double utilSum = 0, utilMax = 0, memSum = 0, memMax = 0, pSum = 0, pMax = 0, cSum = 0, cMax = 0;
        int n = list.size();
        for (Sample s : list) {
            utilSum += s.utilGpu;
            utilMax = Math.max(utilMax, s.utilGpu);
            memSum += s.memUsedMiB;
            memMax = Math.max(memMax, s.memUsedMiB);
            pSum += s.powerW;
            pMax = Math.max(pMax, s.powerW);
            cSum += s.smClockMHz;
            cMax = Math.max(cMax, s.smClockMHz);
        }
        return new double[]{utilSum / n, utilMax, memSum / n, memMax, pSum / n, pMax, cSum / n, cMax};
    }

    static long maxLong(List<Long> vals) {
        long m = -1L;
        for (long v : vals) m = Math.max(m, v);
        return m;
    }

    static double l2(float[] w) {
        double s = 0;
        for (float f : w) s += (double) f * f;
        return Math.sqrt(s);
    }

    static String sha256Floats(float[] w) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(4 * 1024);
            byte[] arr = new byte[4];
            int count = 0;
            for (float f : w) {
                int bits = Float.floatToIntBits(f);
                arr[0] = (byte) (bits >>> 24);
                arr[1] = (byte) (bits >>> 16);
                arr[2] = (byte) (bits >>> 8);
                arr[3] = (byte) bits;
                bb.put(arr);
                if (++count == 1024) { md.update(bb.array()); bb.clear(); count = 0; }
            }
            if (count > 0) md.update(bb.array(), 0, count * 4);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "error";
        }
    }

    static String jsonMap(Map<String, String> m) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : m.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(esc(e.getKey())).append("\":\"").append(esc(e.getValue())).append("\"");
        }
        return sb.append("}").toString();
    }

    static String fmt(double v) {
        if (Double.isNaN(v)) return "NaN";
        if (Double.isInfinite(v)) return v > 0 ? "Infinity" : "-Infinity";
        return String.format(java.util.Locale.ROOT, "%.4f", v);
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }
}
