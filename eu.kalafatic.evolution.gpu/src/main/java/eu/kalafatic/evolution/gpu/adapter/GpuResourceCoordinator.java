package eu.kalafatic.evolution.gpu.adapter;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared resource coordination for Forge GPU training and concurrent ENR
 * inference. It is not a CUDA allocator: native allocations remain owned by
 * the ENR runtime/backend (see {@link EnrCudaRuntimeBridge}); this class
 * applies configurable safety/ENR reserves and tracks logical reservations so
 * concurrent callers cannot both pass admission against the same free VRAM.
 */
public final class GpuResourceCoordinator {

    public static final String PROP_RESERVE_FRACTION = "evo.forge.gpu.reserve.fraction";
    public static final String ENV_RESERVE_FRACTION = "EVO_FORGE_GPU_RESERVE_FRACTION";
    public static final String PROP_RESERVE_BYTES = "evo.forge.gpu.reserve.bytes";
    public static final String ENV_RESERVE_BYTES = "EVO_FORGE_GPU_RESERVE_BYTES";
    public static final String PROP_ENR_RESERVE_BYTES = "evo.forge.gpu.enr.reserve.bytes";
    public static final String ENV_ENR_RESERVE_BYTES = "EVO_FORGE_GPU_ENR_RESERVE_BYTES";
    public static final String PROP_ENR_RESERVE_FRACTION = "evo.forge.gpu.enr.reserve.fraction";
    public static final String ENV_ENR_RESERVE_FRACTION = "EVO_FORGE_GPU_ENR_RESERVE_FRACTION";
    public static final String PROP_ENR_COEXISTENCE = "evo.forge.gpu.enr.coexistence";
    public static final String ENV_ENR_COEXISTENCE = "EVO_FORGE_GPU_ENR_COEXISTENCE";

    /** Default 10% safety margin matches the existing Forge estimator. */
    public static final double DEFAULT_SAFETY_FRACTION = 0.10;
    /** Default headroom kept for possible concurrent ENR inference allocations. */
    public static final long DEFAULT_ENR_RESERVE_BYTES = 512L * 1024L * 1024L;

    private final AtomicLong activeId = new AtomicLong();
    private final Map<String, GpuMemoryAllocation> active = new LinkedHashMap<>();
    private final Map<String, Long> activeByDevice = new LinkedHashMap<>();
    private long peakReservedBytes;

    public synchronized ReservationPolicy policy(long totalBytes, long freeBytes) {
        double safetyFraction = parseDouble(
                System.getProperty(PROP_RESERVE_FRACTION),
                System.getenv(ENV_RESERVE_FRACTION), DEFAULT_SAFETY_FRACTION);
        long explicitSafety = parseLong(System.getProperty(PROP_RESERVE_BYTES),
                System.getenv(ENV_RESERVE_BYTES), -1L);
        long safetyReserve = explicitSafety >= 0 ? explicitSafety
                : Math.max(0L, (long) Math.floor(Math.max(0L, freeBytes) * clampFraction(safetyFraction)));
        boolean enrEnabled = parseBoolean(System.getProperty(PROP_ENR_COEXISTENCE),
                System.getenv(ENV_ENR_COEXISTENCE), true);
        double enrFraction = parseDouble(
                System.getProperty(PROP_ENR_RESERVE_FRACTION),
                System.getenv(ENV_ENR_RESERVE_FRACTION), 0.0);
        long enrBytes = parseLong(System.getProperty(PROP_ENR_RESERVE_BYTES),
                System.getenv(ENV_ENR_RESERVE_BYTES), DEFAULT_ENR_RESERVE_BYTES);
        if (!enrEnabled) {
            enrBytes = 0L;
        } else if (enrFraction > 0.0) {
            long fractional = (long) Math.floor(Math.max(0L, freeBytes) * clampFraction(enrFraction));
            enrBytes = Math.max(enrBytes, fractional);
        }
        if (totalBytes > 0 && safetyReserve > totalBytes) {
            safetyReserve = totalBytes;
        }
        if (totalBytes > 0 && enrBytes > totalBytes) {
            enrBytes = totalBytes;
        }
        return new ReservationPolicy(safetyFraction, safetyReserve, enrBytes,
                explicitSafety >= 0, enrEnabled);
    }

    public synchronized long activeReservedBytes() {
        return active.values().stream().mapToLong(GpuMemoryAllocation::bytes).sum();
    }

    public synchronized long activeReservedBytes(String deviceKey) {
        return activeByDevice.getOrDefault(deviceKey, 0L);
    }

    public synchronized int activeReservationCount() {
        return active.size();
    }

    public synchronized long peakReservedBytes() {
        return peakReservedBytes;
    }

    /**
     * Reserves {@code requiredBytes} against the live device free memory after
     * subtracting configured safety/ENR reserves and other active Forge
     * reservations. Throws {@link GpuAllocationException} with the exact
     * deficit when the request cannot be satisfied.
     */
    public synchronized GpuMemoryAllocation reserve(String deviceKey, long requiredBytes,
                                                    long totalBytes, long freeBytes,
                                                    long enrTrackedBytes, String source) {
        if (requiredBytes < 0) {
            throw new IllegalArgumentException("requiredBytes must be non-negative");
        }
        ReservationPolicy p = policy(totalBytes, freeBytes);
        long otherReserved = activeReservedBytes(deviceKey);
        long usable = Math.max(0L, freeBytes - p.safetyReserveBytes()
                - p.enrReserveBytes() - otherReserved);
        if (requiredBytes > usable) {
            long deficit = requiredBytes - usable;
            throw new GpuAllocationException(requiredBytes, freeBytes, usable, deficit,
                    otherReserved, p.safetyReserveBytes(), p.enrReserveBytes(),
                    "GPU memory reservation denied on " + deviceKey + ": required=" + requiredBytes
                            + " bytes, free=" + freeBytes + " bytes, usable=" + usable
                            + " bytes, deficit=" + deficit + " bytes, activeReservations="
                            + otherReserved + " bytes, safetyReserve=" + p.safetyReserveBytes()
                            + " bytes, enrReserve=" + p.enrReserveBytes()
                            + " bytes, source=" + source);
        }
        String id = "gpu-alloc-" + activeId.incrementAndGet();
        GpuMemoryAllocation allocation = new GpuMemoryAllocation(id, deviceKey, requiredBytes,
                () -> release(id));
        active.put(id, allocation);
        activeByDevice.merge(deviceKey, requiredBytes, Long::sum);
        peakReservedBytes = Math.max(peakReservedBytes, activeReservedBytes());
        return allocation;
    }

    public synchronized void release(String allocationId) {
        GpuMemoryAllocation removed = active.remove(allocationId);
        if (removed == null) {
            return;
        }
        long remaining = activeByDevice.getOrDefault(removed.deviceKey(), removed.bytes())
                - removed.bytes();
        if (remaining <= 0L) {
            activeByDevice.remove(removed.deviceKey());
        } else {
            activeByDevice.put(removed.deviceKey(), remaining);
        }
    }

    public synchronized Map<String, Long> snapshotReservations() {
        Map<String, Long> snapshot = new LinkedHashMap<>();
        active.forEach((k, v) -> snapshot.put(k, v.bytes()));
        return Collections.unmodifiableMap(snapshot);
    }

    private static double clampFraction(double value) {
        if (Double.isNaN(value) || value < 0.0) {
            return 0.0;
        }
        return Math.min(0.99, value);
    }

    private static double parseDouble(String prop, String env, double fallback) {
        String v = prop != null ? prop : env;
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLong(String prop, String env, long fallback) {
        String v = prop != null ? prop : env;
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean parseBoolean(String prop, String env, boolean fallback) {
        String v = prop != null ? prop : env;
        if (v == null || v.isBlank()) {
            return fallback;
        }
        return Boolean.parseBoolean(v.trim());
    }

    public record ReservationPolicy(
            double safetyFraction,
            long safetyReserveBytes,
            long enrReserveBytes,
            boolean explicitSafetyBytes,
            boolean enrCoexistenceEnabled) {
    }

    /** Typed denial carrying all admission numbers for diagnostics/alternatives. */
    public static final class GpuAllocationException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        private final long requestedBytes;
        private final long freeBytes;
        private final long usableBytes;
        private final long deficitBytes;
        private final long activeReservedBytes;
        private final long safetyReserveBytes;
        private final long enrReserveBytes;

        GpuAllocationException(long requestedBytes, long freeBytes, long usableBytes,
                               long deficitBytes, long activeReservedBytes,
                               long safetyReserveBytes, long enrReserveBytes, String message) {
            super(message);
            this.requestedBytes = requestedBytes;
            this.freeBytes = freeBytes;
            this.usableBytes = usableBytes;
            this.deficitBytes = deficitBytes;
            this.activeReservedBytes = activeReservedBytes;
            this.safetyReserveBytes = safetyReserveBytes;
            this.enrReserveBytes = enrReserveBytes;
        }

        public long requestedBytes() { return requestedBytes; }
        public long freeBytes() { return freeBytes; }
        public long usableBytes() { return usableBytes; }
        public long deficitBytes() { return deficitBytes; }
        public long activeReservedBytes() { return activeReservedBytes; }
        public long safetyReserveBytes() { return safetyReserveBytes; }
        public long enrReserveBytes() { return enrReserveBytes; }
    }
}
