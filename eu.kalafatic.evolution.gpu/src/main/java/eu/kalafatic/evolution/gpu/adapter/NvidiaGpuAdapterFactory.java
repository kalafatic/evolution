package eu.kalafatic.evolution.gpu.adapter;

import java.util.Optional;

/** Factory/registry provider for the verified NVIDIA CUDA hardware adapter. */
public final class NvidiaGpuAdapterFactory implements GpuAdapterFactory {

    private final HardwareCapabilityDetector detector = new HardwareCapabilityDetector();
    private volatile String lastFailureReason = "";

    @Override
    public String id() {
        return "nvidia-cuda";
    }

    @Override
    public GpuVendor vendor() {
        return GpuVendor.NVIDIA;
    }

    @Override
    public Optional<GpuHardwareAdapter> tryCreate() {
        try {
            HardwareCapabilityDetector.Detection detection = detector.detectNvidia();
            if (!detection.supported()) {
                lastFailureReason = detection.failureReason() == null
                        ? "NVIDIA CUDA hardware/runtime not supported" : detection.failureReason();
                return Optional.empty();
            }
            lastFailureReason = "";
            return Optional.of(new NvidiaGpuHardwareAdapter(detection));
        } catch (Throwable t) {
            lastFailureReason = "NVIDIA CUDA adapter initialization failed: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage();
            return Optional.empty();
        }
    }

    @Override
    public String lastFailureReason() {
        return lastFailureReason;
    }
}
