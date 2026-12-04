package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * A process currently holding GPU memory, as reported by the driver/NVML layer.
 * {@code usedMemoryBytes} is the amount attributed to this process; negative means
 * "unknown" (the driver did not expose it). No values are fabricated.
 */
public final class GpuProcessInfo {
    public final long pid;               // -1 when unknown
    public final String name;            // process name, or "" when unknown
    public final long usedMemoryBytes;   // -1 when unknown
    public final boolean looksLikeOllama;
    public final boolean looksLikeEnr;

    public GpuProcessInfo(long pid, String name, long usedMemoryBytes,
                          boolean looksLikeOllama, boolean looksLikeEnr) {
        this.pid = pid;
        this.name = name == null ? "" : name;
        this.usedMemoryBytes = usedMemoryBytes;
        this.looksLikeOllama = looksLikeOllama;
        this.looksLikeEnr = looksLikeEnr;
    }
}
