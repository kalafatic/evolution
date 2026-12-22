package eu.kalafatic.evolution.forge.controller.service.gpu;

import java.util.Collections;
import java.util.List;

/**
 * Immutable VRAM snapshot produced by a {@link GpuVramInspector}. A snapshot is always
 * timestamped and records its diagnostic source; unknown values are represented as -1
 * (never fabricated). free/used/total are in bytes.
 */
public final class GpuVramSnapshot {
    public final GpuInspectionStatus status;
    public final String deviceName;       // "" when unknown
    public final long deviceId;           // -1 when unknown
    public final long totalBytes;         // -1 when unknown
    public final long usedBytes;          // -1 when unknown
    public final long freeBytes;          // -1 when unknown
    public final int gpuUtilizationPct;   // -1 when unknown
    public final int memoryUtilizationPct;// -1 when unknown
    public final String driverVersion;    // "" when unknown
    public final boolean cudaCompatible;
    public final List<GpuProcessInfo> processes;
    public final String diagnosticSource; // e.g. "nvidia-smi", "cuda-device", "stub"
    public final String diagnosticMessage;// detail on INSPECTION_FAILED
    public final long timestampMs;

    public GpuVramSnapshot(GpuInspectionStatus status, String deviceName, long deviceId,
                           long totalBytes, long usedBytes, long freeBytes,
                           int gpuUtilizationPct, int memoryUtilizationPct, String driverVersion,
                           boolean cudaCompatible, List<GpuProcessInfo> processes,
                           String diagnosticSource, String diagnosticMessage, long timestampMs) {
        this.status = status;
        this.deviceName = deviceName == null ? "" : deviceName;
        this.deviceId = deviceId;
        this.totalBytes = totalBytes;
        this.usedBytes = usedBytes;
        this.freeBytes = freeBytes;
        this.gpuUtilizationPct = gpuUtilizationPct;
        this.memoryUtilizationPct = memoryUtilizationPct;
        this.driverVersion = driverVersion == null ? "" : driverVersion;
        this.cudaCompatible = cudaCompatible;
        this.processes = processes == null ? Collections.emptyList() : processes;
        this.diagnosticSource = diagnosticSource == null ? "" : diagnosticSource;
        this.diagnosticMessage = diagnosticMessage == null ? "" : diagnosticMessage;
        this.timestampMs = timestampMs;
    }

    public boolean isMeasured() {
        return status == GpuInspectionStatus.GPU_AVAILABLE && totalBytes > 0 && freeBytes >= 0;
    }

    /** Observable device/process occupancy summary (no values fabricated). */
    public String occupancySummary() {
        return GpuMemoryDiagnostics.occupancySummary(this);
    }
}
