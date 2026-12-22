package eu.kalafatic.evolution.gpu.adapter;

/**
 * Live device memory snapshot. {@code freeBytes} is queried from the active
 * CUDA runtime (or vendor tooling fallback); {@code usableBytes} is the amount
 * available to Forge after configured safety and ENR coexistence reserves.
 */
public record GpuMemoryInfo(
        long totalBytes,
        long freeBytes,
        long usedBytes,
        long usableBytes,
        long reservedBytes,
        long enrTrackedBytes,
        long timestampMillis,
        String source) {

    public GpuMemoryInfo {
        source = source == null ? "unknown" : source;
    }

    public long safetyReserveBytes() {
        return Math.max(0L, freeBytes - usableBytes);
    }
}
