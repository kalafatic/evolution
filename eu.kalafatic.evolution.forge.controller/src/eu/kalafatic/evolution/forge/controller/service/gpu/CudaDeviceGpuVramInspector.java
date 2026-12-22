package eu.kalafatic.evolution.forge.controller.service.gpu;

import java.util.Collections;

/**
 * In-JVM fallback inspector that reads the process-local CUDA context (via reflection on
 * {@code eu.kalafatic.evolution.gpu.cuda.CudaDevice}). It reports device name, total memory
 * and the context's free/total figures; it cannot see other processes, so its process list is
 * empty and {@code cudaCompatible} reflects whether the device initialised. Prefer
 * {@link NvidiaSmiGpuVramInspector} for cross-process inspection.
 */
public final class CudaDeviceGpuVramInspector implements GpuVramInspector {

    @Override
    public GpuVramSnapshot inspect() {
        long now = System.currentTimeMillis();
        try {
            Class<?> cls = Class.forName("eu.kalafatic.evolution.gpu.cuda.CudaDevice");
            Object avail = cls.getMethod("isAvailable").invoke(null);
            if (!(avail instanceof Boolean) || !(Boolean) avail) {
                return new GpuVramSnapshot(GpuInspectionStatus.GPU_UNAVAILABLE, "", -1, -1, -1, -1,
                        -1, -1, "", false, Collections.emptyList(), "cuda-device", "CUDA device not available", now);
            }
            Object dev = cls.getMethod("instance").invoke(null);
            if (dev == null) {
                return new GpuVramSnapshot(GpuInspectionStatus.INSPECTION_FAILED, "", -1, -1, -1, -1,
                        -1, -1, "", true, Collections.emptyList(), "cuda-device", "CUDA device instance is null", now);
            }
            String name = String.valueOf(cls.getMethod("getDeviceName").invoke(dev));
            long total = ((Number) cls.getMethod("getTotalMemBytes").invoke(dev)).longValue();
            long[] info = (long[]) cls.getMethod("memGetInfo").invoke(dev);
            long free = info != null && info.length > 0 ? info[0] : -1;
            long used = total > 0 && free >= 0 ? Math.max(0L, total - free) : -1L;
            return new GpuVramSnapshot(GpuInspectionStatus.GPU_AVAILABLE, name, -1, total, used, free,
                    -1, -1, "", true, Collections.emptyList(), "cuda-device",
                    "in-process CUDA context query; other processes are not enumerated", now);
        } catch (Throwable t) {
            return new GpuVramSnapshot(GpuInspectionStatus.INSPECTION_FAILED, "", -1, -1, -1, -1,
                    -1, -1, "", false, Collections.emptyList(), "cuda-device", t.getMessage(), now);
        }
    }
}
