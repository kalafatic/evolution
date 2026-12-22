package eu.kalafatic.evolution.gpu.adapter;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import eu.kalafatic.evolution.gpu.diag.NvidiaGpuDetector;
import eu.kalafatic.evolution.gpu.trainer.GpuMemoryEstimator;
import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * First fully implemented hardware adapter: NVIDIA CUDA devices (validated on
 * NVIDIA GeForce RTX 5070 Ti, Blackwell SM 12.0, 16 GB). Device selection,
 * capabilities, memory planning and kernel selection are dynamic; no values
 * are hardcoded per GPU model.
 */
public final class NvidiaGpuHardwareAdapter implements GpuHardwareAdapter {

    private static final long EVENT_TIMEOUT_NANOS = 2_000_000_000L;

    private final String adapterId;
    private final HardwareCapabilityDetector detector = new HardwareCapabilityDetector();
    private final GpuResourceCoordinator coordinator;
    private final NvidiaCudaBackend backend;
    private final String deviceKey;
    private final AtomicLong operationSequence = new AtomicLong();

    private volatile GpuDeviceInfo deviceInfo;
    private volatile GpuCapabilities capabilities;
    private volatile Map<String, String> lastSelectedKernels = Map.of();
    private final Map<String, Long> operationWallNanos = new ConcurrentHashMap<>();
    private final Map<String, Long> operationGpuNanos = new ConcurrentHashMap<>();
    private final java.util.Set<String> ownedAllocationIds =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile boolean released;

    public NvidiaGpuHardwareAdapter(HardwareCapabilityDetector.Detection detection) {
        this(detection, new GpuResourceCoordinator());
    }

    public NvidiaGpuHardwareAdapter(HardwareCapabilityDetector.Detection detection,
                                    GpuResourceCoordinator coordinator) {
        if (detection == null || !detection.supported()) {
            throw new IllegalStateException("NVIDIA CUDA adapter requires supported hardware: "
                    + (detection == null ? "no detection" : detection.failureReason()));
        }
        this.detectorCapabilities = detection.capabilities();
        this.deviceInfo = detection.device();
        this.capabilities = detection.capabilities();
        this.coordinator = coordinator;
        this.adapterId = "nvidia-cuda:" + detection.device().deviceIndex();
        this.deviceKey = detection.device().deviceModel() + ":" + detection.device().deviceIndex();
        this.backend = new NvidiaCudaBackend(detection.device().deviceModel());
        this.backend.updateDeviceInfo(deviceInfo);
    }

    private final GpuCapabilities detectorCapabilities;

    @Override
    public String adapterId() { return adapterId; }

    @Override
    public String backendName() { return backend.displayName(); }

    @Override
    public GpuVendor vendor() { return GpuVendor.NVIDIA; }

    @Override
    public GpuDeviceInfo detectDevice() {
        HardwareCapabilityDetector.Detection d = detector.detectNvidia();
        if (d.supported()) {
            this.deviceInfo = d.device();
            this.capabilities = d.capabilities();
            backend.updateDeviceInfo(deviceInfo);
        }
        return deviceInfo;
    }

    @Override
    public GpuCapabilities getCapabilities() {
        return capabilities != null ? capabilities : detectorCapabilities;
    }

    @Override
    public GpuMemoryInfo getMemoryInfo() {
        long total = deviceInfo != null ? deviceInfo.vramTotalBytes() : 0L;
        long free = 0L;
        long used = 0L;
        String source = "unknown";
        CudaDevice dev = CudaDevice.tryCreate();
        if (dev != null) {
            try {
                long[] mem = dev.memGetInfo();
                free = mem[0];
                total = mem[1] > 0 ? mem[1] : dev.getTotalMemBytes();
                used = Math.max(0L, total - free);
                source = dev.usesSharedEnrRuntime()
                        ? "CUDA driver via ENR shared runtime" : "CUDA driver";
            } catch (Throwable ignored) {
            }
        }
        if ("unknown".equals(source)) {
            try {
                NvidiaGpuDetector.GpuDeviceInfo smi = new NvidiaGpuDetector().detectGpu();
                if (smi != null && smi.isAvailable()) {
                    total = smi.getTotalVramMb() * 1024L * 1024L;
                    free = Math.max(0L, smi.getFreeVramMb()) * 1024L * 1024L;
                    used = Math.max(0L, smi.getUsedVramMb()) * 1024L * 1024L;
                    source = "nvidia-smi";
                }
            } catch (Throwable ignored) {
            }
        }
        GpuResourceCoordinator.ReservationPolicy policy = coordinator.policy(total, free);
        long activeReserved = coordinator.activeReservedBytes(deviceKey);
        EnrCudaRuntimeBridge bridge = EnrCudaRuntimeBridge.tryGet();
        long enrTracked = bridge != null && bridge.available() ? bridge.allocatedBytes() : 0L;
        long usable = Math.max(0L, free - policy.safetyReserveBytes()
                - policy.enrReserveBytes() - activeReserved);
        return new GpuMemoryInfo(total, free, used, usable, activeReserved, enrTracked,
                System.currentTimeMillis(), source);
    }

    private GpuMemoryRequirements requirementsFor(TrainingRequirements req, GpuMemoryInfo mem,
                                                  GpuResourceCoordinator.ReservationPolicy policy) {
        int totalParams;
        try {
            totalParams = Math.toIntExact(req.parameterCount());
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Parameter count exceeds supported int range: "
                    + req.parameterCount());
        }
        GpuMemoryEstimator.MemoryEstimate est = GpuMemoryEstimator.estimate(
                totalParams, req.vocabSize(), req.dModel(), req.numHeads(),
                req.numBlocks(), req.dff(), req.maxSeqLen(), mem.freeBytes());
        long decayMask = (long) totalParams * 4L;
        long runtimeOverhead = req.runtimeOverheadBytes();
        long checkpoint = 0L; // checkpoint payloads are host-persisted by existing Forge pipeline
        long required = est.paramBytes + est.gradBytes + est.momentBytes + decayMask
                + est.activationBytes + runtimeOverhead + checkpoint;
        long enrReserve = req.enrReserveBytesOverride() >= 0
                ? req.enrReserveBytesOverride() : policy.enrReserveBytes();
        long safetyReserve = policy.safetyReserveBytes();
        long total = required + enrReserve + safetyReserve;
        return new GpuMemoryRequirements(est.paramBytes, est.gradBytes, est.momentBytes,
                decayMask, est.activationBytes, runtimeOverhead, checkpoint,
                enrReserve, safetyReserve, total);
    }

    @Override
    public GpuExecutionPlan createExecutionPlan(TrainingRequirements requirements) {
        if (requirements == null) {
            throw new IllegalArgumentException("requirements are required");
        }
        GpuMemoryInfo mem = getMemoryInfo();
        GpuResourceCoordinator.ReservationPolicy policy = coordinator.policy(mem.totalBytes(), mem.freeBytes());
        GpuMemoryRequirements req = requirementsFor(requirements, mem, policy);
        long activeReserved = coordinator.activeReservedBytes(deviceKey);
        long availableAfterReserves = Math.max(0L, mem.freeBytes()
                - activeReserved - req.safetyReserveBytes() - req.enrReserveBytes());
        boolean fits = req.requiredBytes() <= availableAfterReserves;

        List<String> warnings = new ArrayList<>();
        List<String> alternatives = new ArrayList<>();
        String requestedPrecision = requirements.precisionPolicy() == null
                ? "auto" : requirements.precisionPolicy().trim().toLowerCase();
        String precision;
        if (requestedPrecision.isEmpty() || "auto".equals(requestedPrecision)
                || "fp32".equals(requestedPrecision)) {
            precision = "FP32";
        } else if ("fp16".equals(requestedPrecision) || "bf16".equals(requestedPrecision)) {
            precision = "FP32";
            alternatives.add("requested precision " + requestedPrecision.toUpperCase()
                    + " is not implemented by the current training kernels; effective FP32 was kept "
                    + "and no silent mixed-precision change was applied");
        } else {
            precision = "FP32";
            warnings.add("unknown precision policy '" + requirements.precisionPolicy()
                    + "'; using explicit FP32 training kernels");
        }
        if (requirements.activationCheckpointing()) {
            warnings.add("activation checkpointing requested but current Forge training engine "
                    + "does not implement activation recomputation; memory estimate includes full activations");
        }
        if (requirements.memoryEfficientAttention()) {
            warnings.add("memory-efficient attention requested but current training engine uses "
                    + "causal/block-diagonal attention scratch; no memory saving applied");
        }
        if (!fits) {
            long deficit = req.requiredBytes() - availableAfterReserves;
            alternatives.add("free at least " + deficit + " bytes of GPU VRAM or reduce ENR/safety reserve "
                    + "configuration (currently safety=" + req.safetyReserveBytes()
                    + " enrReserve=" + req.enrReserveBytes() + " activeForgeReservations=" + activeReserved + ")");
            int maxSafeSeq = maxSafeSequenceLength(requirements, mem, policy);
            if (maxSafeSeq > 0 && maxSafeSeq < requirements.maxSeqLen()) {
                alternatives.add("reduce maxSeqLen from " + requirements.maxSeqLen() + " to "
                        + maxSafeSeq + " (suggested only; not applied silently)");
            } else if (maxSafeSeq <= 0) {
                alternatives.add("even seqLen=1 does not fit; reduce model dimensions or free VRAM");
            }
        }

        GpuCapabilities caps = getCapabilities();
        boolean runtimeReady = caps.driverRuntimeSupported() && backend.available();
        Map<GpuOperationKind, String> selected = GpuTrainingKernelPolicy.selectedKernels(caps, runtimeReady);
        if (!runtimeReady) {
            warnings.add("CUDA backend runtime not ready; kernel plan contains explicit fallback reasons");
        }
        Map<String, String> selectedStrings = new LinkedHashMap<>();
        selected.forEach((k, v) -> selectedStrings.put(k.name(), v));
        this.lastSelectedKernels = selectedStrings;

        return new GpuExecutionPlan(adapterId, backend.displayName(), deviceInfo, caps,
                requirements, mem, req, fits,
                requirements.microBatchSize(),
                requirements.gradientAccumulationSteps(),
                requirements.maxSeqLen(), precision, selected, warnings, alternatives);
    }

    private int maxSafeSequenceLength(TrainingRequirements req, GpuMemoryInfo mem,
                                      GpuResourceCoordinator.ReservationPolicy policy) {
        int lo = 1, hi = req.maxSeqLen(), best = 0;
        long activeReserved = coordinator.activeReservedBytes(deviceKey);
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            GpuMemoryRequirements r = requirementsFor(req.withMaxSeqLen(mid), mem, policy);
            long avail = Math.max(0L, mem.freeBytes() - activeReserved
                    - r.safetyReserveBytes() - r.enrReserveBytes());
            if (r.requiredBytes() <= avail) {
                best = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best;
    }

    @Override
    public GpuMemoryAllocation allocate(GpuMemoryRequirements requirements) {
        if (requirements == null) {
            throw new IllegalArgumentException("memory requirements are required");
        }
        GpuMemoryInfo mem = getMemoryInfo();
        GpuMemoryAllocation allocation = coordinator.reserve(deviceKey, requirements.requiredBytes(),
                mem.totalBytes(), mem.freeBytes(), mem.enrTrackedBytes(), mem.source());
        ownedAllocationIds.add(allocation.id());
        return allocation;
    }

    @Override
    public GpuExecutionResult execute(GpuOperation operation) {
        if (operation == null) {
            throw new IllegalArgumentException("operation is required");
        }
        if (released) {
            return GpuExecutionResult.failure(operation.id(), operation.kind(),
                    new IllegalStateException("adapter has been released"), 0L, getPerformanceMetrics());
        }
        CudaDevice dev = CudaDevice.tryCreate();
        long start = 0L, end = 0L;
        if (dev != null) {
            try {
                start = dev.createEvent();
                end = dev.createEvent();
                dev.recordEvent(start);
            } catch (Throwable ignored) {
                start = 0L;
                end = 0L;
            }
        }
        long wallStart = System.nanoTime();
        long wallNanos;
        long gpuNanos = 0L;
        Object value = null;
        Throwable failure = null;
        try {
            value = operation.execute();
            synchronize();
        } catch (Throwable t) {
            failure = t;
            try {
                synchronize();
            } catch (Throwable syncError) {
                t.addSuppressed(syncError);
            }
        } finally {
            wallNanos = System.nanoTime() - wallStart;
            if (dev != null && start != 0L && end != 0L) {
                try {
                    dev.recordEvent(end);
                    dev.synchronize();
                    gpuNanos = (long) (dev.eventElapsedMs(start, end) * 1_000_000.0);
                } catch (Throwable ignored) {
                } finally {
                    try { dev.destroyEvent(start); } catch (Throwable ignored) {}
                    try { dev.destroyEvent(end); } catch (Throwable ignored) {}
                }
            }
            operationWallNanos.merge(operation.id(), wallNanos, Long::sum);
            if (gpuNanos > 0L) {
                operationGpuNanos.merge(operation.id(), gpuNanos, Long::sum);
            }
            backend.recordOperationTiming(operation.id(), wallNanos, gpuNanos);
        }
        GpuPerformanceMetrics metrics = getPerformanceMetrics();
        if (failure != null) {
            return GpuExecutionResult.failure(operation.id(), operation.kind(), failure,
                    wallNanos, metrics);
        }
        return GpuExecutionResult.success(operation.id(), operation.kind(), value,
                wallNanos, gpuNanos, metrics);
    }

    @Override
    public void synchronize() {
        backend.synchronize();
    }

    @Override
    public void release() {
        if (released) {
            return;
        }
        released = true;
        try {
            synchronize();
        } catch (Throwable ignored) {
        }
        // Release logical reservations owned by this adapter only; shared ENR context
        // and overlapping ENR inference allocations are intentionally left alive.
        for (String id : new ArrayList<>(ownedAllocationIds)) {
            coordinator.release(id);
        }
        ownedAllocationIds.clear();
        backend.close();
    }

    @Override
    public GpuPerformanceMetrics getPerformanceMetrics() {
        return backend.metrics(adapterId, lastSelectedKernels, null, null);
    }

    @Override
    public GpuTrainingEngine.Session openTrainingSession(GpuTrainingEngine.Config config) {
        if (released) {
            throw new IllegalStateException("adapter has been released");
        }
        return backend.openTrainingSession(config);
    }

    public GpuResourceCoordinator coordinator() {
        return coordinator;
    }

    public NvidiaCudaBackend backend() {
        return backend;
    }
}
