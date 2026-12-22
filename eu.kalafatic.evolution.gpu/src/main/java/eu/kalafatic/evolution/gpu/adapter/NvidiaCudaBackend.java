package eu.kalafatic.evolution.gpu.adapter;

import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import eu.kalafatic.evolution.gpu.diag.NvidiaGpuDetector;
import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * NVIDIA CUDA backend implementation. It reuses the existing Forge NVRTC
 * training kernels/engine while binding the process-wide CUDA context and
 * allocation lifecycle to the shared ENR CUDA runtime bridge. No second CUDA
 * context or allocator is created when ENR is available.
 */
public final class NvidiaCudaBackend implements GpuBackend {

    private final String deviceLabel;
    private final Map<String, Long> operationWallNanos = new ConcurrentHashMap<>();
    private final Map<String, Long> operationGpuNanos = new ConcurrentHashMap<>();
    private final AtomicLong operationGpuCounter = new AtomicLong();
    private volatile GpuDeviceInfo lastDeviceInfo;

    public NvidiaCudaBackend(String deviceLabel) {
        this.deviceLabel = deviceLabel == null ? "NVIDIA CUDA" : deviceLabel;
    }

    public void updateDeviceInfo(GpuDeviceInfo info) {
        this.lastDeviceInfo = info;
    }

    @Override
    public String id() {
        return "nvidia-cuda";
    }

    @Override
    public String displayName() {
        CudaDevice dev = CudaDevice.tryCreate();
        String devName = dev != null ? dev.getDeviceName() : deviceLabel;
        return "EVO-CUDA on " + devName
                + (dev != null && dev.usesSharedEnrRuntime() ? " (ENR shared CUDA runtime)" : "");
    }

    @Override
    public boolean available() {
        return CudaDevice.tryCreate() != null;
    }

    @Override
    public GpuTrainingEngine.Session openTrainingSession(GpuTrainingEngine.Config config) {
        if (config == null) {
            throw new IllegalArgumentException("training config is required");
        }
        if (CudaDevice.tryCreate() == null) {
            throw new IllegalStateException("NVIDIA CUDA backend is unavailable");
        }
        return new GpuTrainingEngine(config).openSession(config);
    }

    @Override
    public void synchronize() {
        CudaDevice dev = CudaDevice.tryCreate();
        if (dev != null) {
            dev.synchronize();
        }
    }

    public void recordOperationTiming(String operationId, long wallNanos, long gpuNanos) {
        if (operationId == null || operationId.isBlank()) {
            return;
        }
        operationWallNanos.merge(operationId, wallNanos, Long::sum);
        if (gpuNanos > 0L) {
            operationGpuNanos.merge(operationId, gpuNanos, Long::sum);
        }
    }

    @Override
    public GpuPerformanceMetrics metrics(String adapterId, Map<String, String> selectedKernels,
                                         Map<String, Long> extraWallNanos,
                                         Map<String, Long> extraGpuNanos) {
        CudaDevice dev = CudaDevice.tryCreate();
        EnrCudaRuntimeBridge bridge = EnrCudaRuntimeBridge.tryGet();
        long kernelCount = dev == null ? 0L : dev.getKernelLaunchCount();
        long memcpyCount = dev == null ? 0L : dev.getMemcpyCount();
        long allocCount = dev == null ? 0L : dev.getMemAllocCount();
        long freeCount = dev == null ? 0L : dev.getMemFreeCount();
        long activeBytes = dev == null ? 0L : dev.getActiveAllocationBytes();
        long totalBytes = dev == null ? 0L : dev.getTotalMemBytes();
        long freeBytes = 0L;
        if (dev != null) {
            try {
                freeBytes = dev.memGetInfo()[0];
            } catch (Throwable ignored) {
            }
        }
        long enrBytes = bridge != null && bridge.available() ? bridge.allocatedBytes() : 0L;
        long peak = bridge != null && bridge.available() ? bridge.peakAllocatedBytes() : activeBytes;
        long tracked = bridge != null && bridge.available()
                ? bridge.activeAllocationCount() : (dev == null ? 0L : allocCount - freeCount);
        long allocFailures = bridge != null && bridge.available() ? bridge.allocationFailureCount() : 0L;
        long cleanupFailures = bridge != null && bridge.available() ? bridge.cleanupFailureCount() : 0L;
        double util = 0.0;
        try {
            NvidiaGpuDetector.GpuDeviceInfo smi = new NvidiaGpuDetector().detectGpu();
            if (smi != null && smi.isAvailable()) {
                util = smi.getGpuUtilizationPercent();
            }
        } catch (Throwable ignored) {
        }
        Map<String, Long> wall = new java.util.LinkedHashMap<>(operationWallNanos);
        if (extraWallNanos != null) {
            extraWallNanos.forEach((k, v) -> wall.merge(k, v, Long::sum));
        }
        Map<String, Long> gpu = new java.util.LinkedHashMap<>(operationGpuNanos);
        if (extraGpuNanos != null) {
            extraGpuNanos.forEach((k, v) -> gpu.merge(k, v, Long::sum));
        }
        return new GpuPerformanceMetrics(
                displayName(), kernelCount, memcpyCount, allocCount, freeCount,
                activeBytes, peak, enrBytes, tracked, allocFailures, cleanupFailures,
                freeBytes, totalBytes, enrBytes, util,
                System.currentTimeMillis(), selectedKernels, wall, gpu);
    }

    @Override
    public void close() {
        // The shared ENR CUDA context is process-owned and must survive model/session
        // unload; sessions release their own buffers. Do not destroy shared state here.
        operationWallNanos.clear();
        operationGpuNanos.clear();
    }
}
