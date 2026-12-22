package eu.kalafatic.evolution.gpu.adapter;

/**
 * Hardware vendor identities understood by the Forge GPU hardware adapter layer.
 *
 * <p>Only vendors with a real detected hardware backend are selected. Future
 * adapters (AMD/ROCm, Intel compute, CPU) can be added to the registry without
 * modifying Forge training algorithms.</p>
 */
public enum GpuVendor {
    NVIDIA("NVIDIA"),
    AMD("AMD"),
    INTEL("Intel"),
    OTHER("Other"),
    UNKNOWN("Unknown");

    private final String displayName;

    GpuVendor(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }
}
