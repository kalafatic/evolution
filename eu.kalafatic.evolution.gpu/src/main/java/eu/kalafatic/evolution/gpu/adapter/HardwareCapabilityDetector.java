package eu.kalafatic.evolution.gpu.adapter;

import ai.enr.compute.cuda.GpuCapabilities;
import ai.enr.compute.cuda.GpuDetector;
import eu.kalafatic.evolution.gpu.diag.NvidiaGpuDetector;

/**
 * Dynamic hardware/capability detection for the adapter registry.
 *
 * <p>CUDA hardware/toolkit discovery is delegated to ENR's verified
 * driver-only detector ({@link GpuDetector}); live driver version, memory and
 * utilization are obtained from the existing nvidia-smi detector. No value is
 * hardcoded for a particular GPU model or host.</p>
 */
public final class HardwareCapabilityDetector {

    public record Detection(GpuDeviceInfo device,
                            eu.kalafatic.evolution.gpu.adapter.GpuCapabilities capabilities,
                            String failureReason) {
        public boolean supported() {
            return failureReason == null && device != null && device.available()
                    && capabilities != null && capabilities.hardwareSupported()
                    && capabilities.toolkitSupported();
        }
    }

    public Detection detectNvidia() {
        GpuCapabilities enr = GpuDetector.detect(0);
        eu.kalafatic.evolution.gpu.adapter.GpuCapabilities caps =
                eu.kalafatic.evolution.gpu.adapter.GpuCapabilities.from(enr);
        if (!enr.available()) {
            return new Detection(null, caps, "CUDA hardware unavailable: " + enr.hardwareReason());
        }
        NvidiaGpuDetector detector = new NvidiaGpuDetector();
        NvidiaGpuDetector.GpuDeviceInfo smi = detector.detectGpu();
        String name = enr.deviceName();
        long total = enr.totalMemoryBytes();
        long free = 0L;
        int util = 0;
        String driver = smi != null && smi.isAvailable() ? smi.getDriverVersion() : "unknown";
        if (smi != null && smi.isAvailable() && smi.getDeviceName() != null
                && !smi.getDeviceName().isBlank()) {
            // Prefer driver-reported total when present; keep ENR total if nvidia-smi is absent.
            if (smi.getTotalVramMb() > 0) {
                total = smi.getTotalVramMb() * 1024L * 1024L;
            }
            free = Math.max(0L, smi.getFreeVramMb()) * 1024L * 1024L;
            util = smi.getGpuUtilizationPercent();
        }
        String health;
        String failure = null;
        if (!enr.toolkitSupported()) {
            health = "UNSUPPORTED_DRIVER_RUNTIME";
            failure = "Driver/runtime is not compatible with bundled CUDA kernels: "
                    + enr.toolkitReason();
        } else {
            health = "OK";
        }
        GpuDeviceInfo info = new GpuDeviceInfo(
                GpuVendor.NVIDIA,
                name,
                enr.computeCapabilityMajor(),
                enr.computeCapabilityMinor(),
                caps.architectureGeneration(),
                total,
                free,
                0L, // memory bandwidth is not exposed by the driver query; 0 means unavailable
                driver,
                "CUDA driver " + enr.driverVersionString(),
                health,
                util,
                enr.deviceIndex(),
                "NVIDIA CUDA (ENR shared runtime)");
        return new Detection(info, caps, failure);
    }
}
