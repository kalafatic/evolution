package eu.kalafatic.evolution.forge.controller.service.memory;

import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.util.List;
import java.util.Locale;

/**
 * Central memory admission authority (single source of truth) for expensive Forge
 * operations. It observes four independent memory domains — JVM heap, native/process
 * memory (RSS), system RAM, and GPU VRAM — and returns one explicit decision per
 * admission request. No other component may independently decide whether a phase fits in
 * memory; all expensive phases (ingestion, normalization, deduplication, tokenizer
 * preparation, AUTO sizing, screening, refinement, CPU/CUDA training, validation,
 * checkpointing, export, registration) must consult this authority.
 *
 * <p>Decision contract:</p>
 * <ul>
 *   <li>{@link Decision#ADMIT} — requested workspace fits with the configured safety margin;</li>
 *   <li>{@link Decision#ADMIT_WITH_REDUCED_WORKSPACE} — fits only with a reduced (but data
 *       coverage / quality preserving) workspace; the caller must honor the reduction;</li>
 *   <li>{@link Decision#DEFER} — currently insufficient but not permanently (e.g. transient
 *       pressure); the caller may retry later;</li>
 *   <li>{@link Decision#REJECT_WITH_REASON} — cannot run under the observed memory.</li>
 * </ul>
 *
 * <p>Heap, native/RSS and system RAM are read from the JVM {@code ManagementFactory} beans;
 * VRAM is read via an injected {@link GpuVramInspector} (reusing the existing GPU
 * infrastructure — no second VRAM accounting).</p>
 */
public final class MemoryAdmissionService {

    public enum Decision {
        ADMIT,
        ADMIT_WITH_REDUCED_WORKSPACE,
        DEFER,
        REJECT_WITH_REASON
    }

    public enum Domain {
        JVM_HEAP,
        NATIVE,
        SYSTEM_RAM,
        VRAM
    }

    /** Immutable result of one admission evaluation. */
    public static final class Admission {
        public final String operation;
        public final Domain domain;
        public final Decision decision;
        public final long estimatedDemandBytes;
        public final long observedAvailabilityBytes;
        public final long safetyMarginBytes;
        /** The reduced-workspace demand to use when {@link Decision#ADMIT_WITH_REDUCED_WORKSPACE}. */
        public final long reducedDemandBytes;
        public final String explanation;

        Admission(String operation, Domain domain, Decision decision, long estimatedDemandBytes,
                  long observedAvailabilityBytes, long safetyMarginBytes, long reducedDemandBytes,
                  String explanation) {
            this.operation = operation;
            this.domain = domain;
            this.decision = decision;
            this.estimatedDemandBytes = estimatedDemandBytes;
            this.observedAvailabilityBytes = observedAvailabilityBytes;
            this.safetyMarginBytes = safetyMarginBytes;
            this.reducedDemandBytes = reducedDemandBytes;
            this.explanation = explanation;
        }

        public boolean admitted() {
            return decision == Decision.ADMIT || decision == Decision.ADMIT_WITH_REDUCED_WORKSPACE;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT,
                    "Admission{op=%s domain=%s decision=%s demand=%d avail=%d margin=%d reduced=%d (%s)}",
                    operation, domain, decision, estimatedDemandBytes, observedAvailabilityBytes,
                    safetyMarginBytes, reducedDemandBytes, explanation);
        }
    }

    /** A point-in-time observation of all four memory domains. */
    public static final class Snapshot {
        public final long heapUsed;
        public final long heapCommitted;
        public final long heapMax;
        public final long processRss;
        public final long systemRamTotal;
        public final long systemRamFree;
        public final long directBufferUsed;
        public final long gcCount;
        public final long gcTimeMs;
        public final long vramTotal;
        public final long vramUsed;
        public final long vramFree;
        public final boolean vramAvailable;
        public final long timestampMs;

        Snapshot(long heapUsed, long heapCommitted, long heapMax, long processRss,
                 long systemRamTotal, long systemRamFree, long directBufferUsed,
                 long gcCount, long gcTimeMs, long vramTotal, long vramUsed, long vramFree,
                 boolean vramAvailable, long timestampMs) {
            this.heapUsed = heapUsed;
            this.heapCommitted = heapCommitted;
            this.heapMax = heapMax;
            this.processRss = processRss;
            this.systemRamTotal = systemRamTotal;
            this.systemRamFree = systemRamFree;
            this.directBufferUsed = directBufferUsed;
            this.gcCount = gcCount;
            this.gcTimeMs = gcTimeMs;
            this.vramTotal = vramTotal;
            this.vramUsed = vramUsed;
            this.vramFree = vramFree;
            this.vramAvailable = vramAvailable;
            this.timestampMs = timestampMs;
        }

        public long heapHeadroom() {
            return heapMax > 0 ? Math.max(0, heapMax - heapUsed) : 0;
        }
    }

    private final double safetyMarginRatio;
    private final double workspaceReductionRatio;
    private final GpuVramInspector vramInspector;

    public MemoryAdmissionService(GpuVramInspector vramInspector) {
        this(vramInspector, 0.2, 0.5);
    }

    public MemoryAdmissionService(GpuVramInspector vramInspector, double safetyMarginRatio,
                                  double workspaceReductionRatio) {
        this.vramInspector = vramInspector;
        this.safetyMarginRatio = Math.max(0.0, safetyMarginRatio);
        this.workspaceReductionRatio = Math.max(0.0, Math.min(1.0, workspaceReductionRatio));
    }

    /** Captures the current memory-domain observation. */
    public Snapshot snapshot() {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        long heapUsed = heap.getUsed();
        long heapCommitted = heap.getCommitted();
        long heapMax = heap.getMax() > 0 ? heap.getMax() : heapCommitted;

        long rss = -1;
        long ramTotal = -1;
        long ramFree = -1;
        long directUsed = -1;
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        if (os instanceof com.sun.management.OperatingSystemMXBean c) {
            rss = c.getCommittedVirtualMemorySize();
            ramTotal = c.getTotalMemorySize();
            ramFree = c.getFreeMemorySize();
        }
        try {
            java.lang.reflect.Field f = java.nio.ByteBuffer.class.getDeclaredField("DIRECT_MEMORY_COUNTER");
            f.setAccessible(true);
            java.util.concurrent.atomic.AtomicLong counter =
                    (java.util.concurrent.atomic.AtomicLong) f.get(null);
            directUsed = counter.get();
        } catch (Throwable ignored) {
            directUsed = -1;
        }

        long gcCount = 0;
        long gcTime = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            gcCount += gc.getCollectionCount();
            gcTime += gc.getCollectionTime();
        }

        long vramTotal = -1, vramUsed = -1, vramFree = -1;
        boolean vramAvailable = false;
        if (vramInspector != null) {
            try {
                GpuVramSnapshot snap = vramInspector.inspect();
                if (snap != null) {
                    vramTotal = snap.totalBytes;
                    vramUsed = snap.usedBytes;
                    vramFree = snap.freeBytes;
                    vramAvailable = snap.freeBytes >= 0;
                }
            } catch (Throwable ignored) {
                // VRAM observation is best-effort
            }
        }

        return new Snapshot(heapUsed, heapCommitted, heapMax, rss, ramTotal, ramFree,
                directUsed, gcCount, gcTime, vramTotal, vramUsed, vramFree, vramAvailable,
                System.currentTimeMillis());
    }

    /**
     * Admits (or rejects) an operation requiring {@code estimatedDemandBytes} in the given
     * domain. Returns the explicit decision with observed availability and safety margin.
     */
    public Admission admit(String operation, Domain domain, long estimatedDemandBytes) {
        Snapshot s = snapshot();
        long availability = availabilityFor(s, domain);
        long margin = Math.round(estimatedDemandBytes * safetyMarginRatio);
        long required = estimatedDemandBytes + margin;

        if (availability < 0) {
            return new Admission(operation, domain, Decision.DEFER, estimatedDemandBytes,
                    availability, margin, estimatedDemandBytes,
                    "availability for " + domain + " is unobservable; deferring rather than guessing");
        }

        if (availability >= required) {
            return new Admission(operation, domain, Decision.ADMIT, estimatedDemandBytes,
                    availability, margin, estimatedDemandBytes,
                    availability + " available >= " + required + " required (incl. margin)");
        }

        long reduced = Math.round(estimatedDemandBytes * workspaceReductionRatio);
        long reducedRequired = reduced + Math.round(reduced * safetyMarginRatio);
        if (availability >= reducedRequired) {
            return new Admission(operation, domain, Decision.ADMIT_WITH_REDUCED_WORKSPACE,
                    estimatedDemandBytes, availability, margin, reduced,
                    availability + " available < " + required + " but >= reduced " + reducedRequired);
        }

        return new Admission(operation, domain, Decision.REJECT_WITH_REASON, estimatedDemandBytes,
                availability, margin, estimatedDemandBytes,
                "insufficient " + domain + ": " + availability + " available < " + required + " required");
    }

    /**
     * Admits a training phase across BOTH JVM heap and (when GPU is requested) VRAM. The
     * phase is admitted only if both domains admit it; a reject or defer on either required
     * domain blocks the phase (the more restrictive decision wins).
     */
    public Admission admitTraining(String operation, long heapDemandBytes, long vramDemandBytes,
                                   boolean requiresGpu) {
        Admission heap = admit(operation, Domain.JVM_HEAP, heapDemandBytes);
        if (heap.decision == Decision.REJECT_WITH_REASON || heap.decision == Decision.DEFER) {
            return heap;
        }
        if (!requiresGpu) {
            return heap;
        }
        Admission vram = admit(operation, Domain.VRAM, vramDemandBytes);
        if (vram.decision == Decision.REJECT_WITH_REASON || vram.decision == Decision.DEFER) {
            return vram;
        }
        // More restrictive of the two non-blocking decisions.
        if (heap.decision == Decision.ADMIT_WITH_REDUCED_WORKSPACE
                || vram.decision == Decision.ADMIT_WITH_REDUCED_WORKSPACE) {
            return new Admission(operation, Domain.VRAM, Decision.ADMIT_WITH_REDUCED_WORKSPACE,
                    vramDemandBytes, vram.observedAvailabilityBytes, vram.safetyMarginBytes,
                    Math.min(heap.reducedDemandBytes, vram.reducedDemandBytes),
                    "training admitted with reduced workspace across heap+VRAM");
        }
        return heap;
    }

    private long availabilityFor(Snapshot s, Domain domain) {
        switch (domain) {
            case JVM_HEAP:
                return s.heapHeadroom();
            case NATIVE:
                return s.processRss >= 0 && s.heapCommitted >= 0
                        ? Math.max(0, s.processRss - s.heapCommitted) : -1;
            case SYSTEM_RAM:
                return s.systemRamFree;
            case VRAM:
                return s.vramAvailable ? s.vramFree : -1;
            default:
                return -1;
        }
    }

    /** Human-readable single-line summary for structured telemetry (bounded). */
    public String summarize(Snapshot s) {
        return String.format(Locale.ROOT,
                "heapUsed=%d heapCommitted=%d heapMax=%d rss=%d ramFree=%d vramFree=%d gcCount=%d gcTimeMs=%d",
                s.heapUsed, s.heapCommitted, s.heapMax, s.processRss, s.systemRamFree,
                s.vramFree, s.gcCount, s.gcTimeMs);
    }

    /** Accessor for callers that only need the observation list (e.g. tests). */
    public List<Snapshot> lastSnapshots() {
        return List.of(snapshot());
    }
}
