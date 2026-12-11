package eu.kalafatic.evolution.forge.controller.service.sizing;

/**
 * Immutable hardware / resource budget consumed by AUTO sizing. Values are estimates that
 * the sizing layer must treat as constraints, not guarantees.
 */
public final class HardwareProfile {

    public final boolean gpuAvailable;
    public final long vramBytes;
    public final long ramBytes;
    /** Measured or conservatively estimated training throughput (tokens/sec, F32). */
    public final double throughputTokensPerSec;
    /** Optional time budget (seconds); <= 0 means unbounded. */
    public final long timeBudgetSeconds;

    public HardwareProfile(boolean gpuAvailable, long vramBytes, long ramBytes,
                           double throughputTokensPerSec, long timeBudgetSeconds) {
        this.gpuAvailable = gpuAvailable;
        this.vramBytes = vramBytes;
        this.ramBytes = ramBytes;
        this.throughputTokensPerSec = throughputTokensPerSec;
        this.timeBudgetSeconds = timeBudgetSeconds;
    }

    public static HardwareProfile cpuOnly(long ramBytes) {
        return new HardwareProfile(false, 0, ramBytes, 2_000.0, 0);
    }

    public static HardwareProfile of(boolean gpuAvailable, long vramBytes, long ramBytes) {
        return new HardwareProfile(gpuAvailable, vramBytes, ramBytes,
                gpuAvailable ? 3_000.0 : 2_000.0, 0);
    }

    @Override
    public String toString() {
        return String.format("HardwareProfile{gpu=%b vram=%dMB ram=%dMB tok/s=%.0f}",
                gpuAvailable, vramBytes / (1024 * 1024), ramBytes / (1024 * 1024), throughputTokensPerSec);
    }
}
