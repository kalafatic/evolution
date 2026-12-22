package eu.kalafatic.evolution.gpu.adapter;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Snapshot of backend execution and memory instrumentation. Values are taken
 * from the real CUDA runtime/ENR lifecycle counters, never synthesized.
 */
public record GpuPerformanceMetrics(
        String backendName,
        long kernelLaunchCount,
        long memcpyCount,
        long allocCount,
        long freeCount,
        long activeAllocationBytes,
        long peakAllocationBytes,
        long allocatedVramBytes,
        long trackedAllocationCount,
        long allocationFailureCount,
        long cleanupFailureCount,
        long freeMemoryBytes,
        long totalMemoryBytes,
        long enrTrackedBytes,
        double utilizationPercent,
        long timestampMillis,
        Map<String, String> selectedKernels,
        Map<String, Long> operationWallNanos,
        Map<String, Long> operationGpuNanos) {

    public GpuPerformanceMetrics {
        backendName = backendName == null ? "unknown" : backendName;
        selectedKernels = selectedKernels == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(selectedKernels));
        operationWallNanos = operationWallNanos == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(operationWallNanos));
        operationGpuNanos = operationGpuNanos == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(operationGpuNanos));
    }
}
