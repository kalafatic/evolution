package eu.kalafatic.evolution.gpu.adapter;

/**
 * Dynamically detected properties of one GPU device. Values come from the
 * vendor/CUDA runtime at detection time; no model-specific value is hardcoded.
 */
public record GpuDeviceInfo(
        GpuVendor vendor,
        String deviceModel,
        int computeCapabilityMajor,
        int computeCapabilityMinor,
        String architectureGeneration,
        long vramTotalBytes,
        long vramAvailableBytes,
        long memoryBandwidthBytesPerSecond,
        String driverVersion,
        String backendVersion,
        String health,
        int utilizationPercent,
        int deviceIndex,
        String backendName) {

    public GpuDeviceInfo {
        vendor = vendor == null ? GpuVendor.UNKNOWN : vendor;
        deviceModel = deviceModel == null ? "Unknown" : deviceModel;
        architectureGeneration = architectureGeneration == null ? "unknown" : architectureGeneration;
        driverVersion = driverVersion == null ? "unknown" : driverVersion;
        backendVersion = backendVersion == null ? "unknown" : backendVersion;
        health = health == null ? "unknown" : health;
        backendName = backendName == null ? "unknown" : backendName;
    }

    public String computeCapability() {
        return computeCapabilityMajor + "." + computeCapabilityMinor;
    }

    public boolean available() {
        return vendor != GpuVendor.UNKNOWN && deviceModel != null
                && !deviceModel.isBlank() && !"Unknown".equalsIgnoreCase(deviceModel)
                && computeCapabilityMajor > 0;
    }
}
