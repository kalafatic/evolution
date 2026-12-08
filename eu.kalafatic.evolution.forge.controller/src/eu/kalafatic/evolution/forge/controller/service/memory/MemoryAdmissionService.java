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

    /**
     * Continuous memory-pressure state, ordered from least to most severe. It is the
     * runtime signal (not a preflight boolean) that training loops poll so that an
     * escalating pressure can trigger progressively stronger containment: log, reduce
     * workspace, throttle, and finally stop + release + preserve the last checkpoint.
     */
    public enum PressureState {
        NORMAL,
        ELEVATED,
        HIGH,
        CRITICAL,
        RECOVERY_REQUIRED;

        /** True when the pressure is high enough that a long-running phase should stop. */
        public boolean requiresStop() {
            return this == CRITICAL || this == RECOVERY_REQUIRED;
        }
    }

    /**
     * An outstanding, named memory commitment held against the shared budget. Reserving a
     * phase subtracts from the availability observed by subsequent {@link #admit} calls, so
     * two concurrently-running expensive phases can no longer both be admitted against the
     * same headroom. Reservations are released explicitly (and idempotently) by the phase's
     * {@code finally} block so a failed phase cannot permanently shrink the budget.
     */
    public static final class Reservation {
        public final String operation;
        public final Domain domain;
        public final long bytes;
        public final long timestampMs;

        Reservation(String operation, Domain domain, long bytes) {
            this.operation = operation;
            this.domain = domain;
            this.bytes = Math.max(0, bytes);
            this.timestampMs = System.currentTimeMillis();
        }

        @Override
        public String toString() {
            return "Reservation{op=" + operation + " domain=" + domain + " bytes=" + bytes + "}";
        }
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

        /** Public factory for deterministic admission fixtures (tests, diagnostics). */
        public static Admission of(String operation, Domain domain, Decision decision,
                                   long estimatedDemandBytes, long observedAvailabilityBytes,
                                   long safetyMarginBytes, long reducedDemandBytes, String explanation) {
            return new Admission(operation, domain, decision, estimatedDemandBytes,
                    observedAvailabilityBytes, safetyMarginBytes, reducedDemandBytes, explanation);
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
        /** Resident Set Size (VmRSS) of the process — actual resident memory, not address space. */
        public final long processRss;
        /** Virtual memory size (VmSize) of the process — reserved address space, can be far
         *  larger than RSS due to memory-mapped files, thread stacks and arenas. */
        public final long processVmSize;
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

        Snapshot(long heapUsed, long heapCommitted, long heapMax, long processRss, long processVmSize,
                 long systemRamTotal, long systemRamFree, long directBufferUsed,
                 long gcCount, long gcTimeMs, long vramTotal, long vramUsed, long vramFree,
                 boolean vramAvailable, long timestampMs) {
            this.heapUsed = heapUsed;
            this.heapCommitted = heapCommitted;
            this.heapMax = heapMax;
            this.processRss = processRss;
            this.processVmSize = processVmSize;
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

        /** Resident memory outside the committed JVM heap (native/direct/CUDA host). */
        public long nativeMemoryBytes() {
            if (processRss < 0 || heapCommitted < 0) {
                return -1;
            }
            return Math.max(0, processRss - heapCommitted);
        }

        /**
         * Constructs a heap-only snapshot for deterministic pressure classification and
         * admission tests (other domains are reported as unobservable). Production callers
         * use {@link MemoryAdmissionService#snapshot()} instead.
         */
        public static Snapshot heapSnapshot(long heapUsed, long heapMax) {
            long max = Math.max(0, heapMax);
            long used = Math.max(0, heapUsed);
            return new Snapshot(used, max, max, -1, -1, -1, -1, -1, 0, 0, -1, -1, -1, false,
                    System.currentTimeMillis());
        }
    }

    private final double safetyMarginRatio;
    private final double workspaceReductionRatio;
    private final GpuVramInspector vramInspector;

    /** Outstanding reservations keyed by operation name (a phase holds at most one). */
    private final java.util.concurrent.ConcurrentHashMap<String, Reservation> reservations =
            new java.util.concurrent.ConcurrentHashMap<>();

    // Heap-pressure thresholds (fraction of max heap actually in use). Heap is the primary
    // signal because the December-8 production failure was a JVM heap exhaustion; the other
    // domains are corroborating, never the sole trigger for a stop.
    private static final double PRESSURE_ELEVATED = 0.60;
    private static final double PRESSURE_HIGH = 0.75;
    private static final double PRESSURE_CRITICAL = 0.85;
    private static final double PRESSURE_RECOVERY = 0.95;

    // Hysteresis band (fraction of heap) applied when de-escalating: a state is only released
    // after utilization drops this far below its entry threshold, preventing oscillation when
    // utilization hovers around a threshold.
    private static final double HYSTERESIS_MARGIN = 0.03;

    /** Current pressure state (hysteresis-persistent across samples within a run). */
    private volatile PressureState currentPressure = PressureState.NORMAL;

    public MemoryAdmissionService(GpuVramInspector vramInspector) {
        this(vramInspector, 0.2, 0.5);
    }

    public MemoryAdmissionService(GpuVramInspector vramInspector, double safetyMarginRatio,
                                  double workspaceReductionRatio) {
        this.vramInspector = vramInspector;
        this.safetyMarginRatio = Math.max(0.0, safetyMarginRatio);
        this.workspaceReductionRatio = Math.max(0.0, Math.min(1.0, workspaceReductionRatio));
    }

    /**
     * Reserves {@code bytes} in {@code domain} under {@code operation}, replacing any
     * prior reservation for the same operation. A reservation is a runtime commitment that
     * reduces the availability observed by subsequent {@link #admit} calls; it does NOT
     * itself admit anything (callers must still {@link #admit} first). Reserved bytes must
     * be returned via {@link #release}.
     */
    public Reservation reserve(String operation, Domain domain, long bytes) {
        Reservation r = new Reservation(operation, domain, bytes);
        reservations.put(operation, r);
        return r;
    }

    /**
     * Reserves the amount actually granted by an admission decision: the reduced demand when
     * the decision was {@link Decision#ADMIT_WITH_REDUCED_WORKSPACE}, otherwise the requested
     * demand. This keeps the reservation in lockstep with the granted workspace instead of
     * over-reserving the full requested amount for a reduced admission.
     */
    public Reservation reserveAdmitted(String operation, Domain domain, Admission admission) {
        long bytes = 0;
        if (admission != null) {
            bytes = admission.decision == Decision.ADMIT_WITH_REDUCED_WORKSPACE
                    ? admission.reducedDemandBytes : admission.estimatedDemandBytes;
        }
        return reserve(operation, domain, bytes);
    }

    /** Releases (idempotently) the reservation held under {@code operation}. */
    public void release(String operation) {
        reservations.remove(operation);
    }

    /** Releases all outstanding reservations. */
    public void releaseAll() {
        reservations.clear();
    }

    /** Sum of outstanding reservations for {@code domain}. */
    public long reservedBytes(Domain domain) {
        long total = 0;
        for (Reservation r : reservations.values()) {
            if (r.domain == domain) {
                total += r.bytes;
            }
        }
        return total;
    }

    /** Snapshot of the current reservation set (defensive copy, for telemetry/tests). */
    public java.util.List<Reservation> activeReservations() {
        return java.util.List.copyOf(reservations.values());
    }

    /**
     * Classifies the current heap pressure into a continuous state. Heap utilization is the
     * primary signal; a near-exhausted heap escalates to {@link PressureState#RECOVERY_REQUIRED},
     * which is the state that commands a training loop to stop, release and preserve the last
     * checkpoint rather than continue into an {@link OutOfMemoryError}.
     *
     * <p>Escalation is immediate; de-escalation is gated by a hysteresis band so the state does
     * not oscillate around a threshold and trigger repeated stop/recover churn.</p>
     */
    public PressureState assessPressure(Snapshot s) {
        if (s == null || s.heapMax <= 0) {
            return PressureState.NORMAL;
        }
        double utilization = (double) s.heapUsed / (double) s.heapMax;
        PressureState target = classifyUtilization(utilization);

        if (target.ordinal() >= currentPressure.ordinal()) {
            // Rising or steady pressure: reflect it immediately.
            currentPressure = target;
        } else {
            // Falling pressure: release the current state only once utilization has dropped
            // clearly below the current state's entry threshold (hysteresis).
            double entry = entryThreshold(currentPressure);
            if (entry < 0 || utilization <= entry - HYSTERESIS_MARGIN) {
                currentPressure = target;
            }
            // else hold the current (higher) state to avoid oscillation.
        }
        return currentPressure;
    }

    /** Returns the currently held pressure state without taking a new sample. */
    public PressureState getCurrentPressure() {
        return currentPressure;
    }

    /** Resets the hysteresis state to {@link PressureState#NORMAL} (e.g. at the start of a run). */
    public void resetPressure() {
        currentPressure = PressureState.NORMAL;
    }

    private static PressureState classifyUtilization(double utilization) {
        if (utilization >= PRESSURE_RECOVERY) {
            return PressureState.RECOVERY_REQUIRED;
        }
        if (utilization >= PRESSURE_CRITICAL) {
            return PressureState.CRITICAL;
        }
        if (utilization >= PRESSURE_HIGH) {
            return PressureState.HIGH;
        }
        if (utilization >= PRESSURE_ELEVATED) {
            return PressureState.ELEVATED;
        }
        return PressureState.NORMAL;
    }

    /** The heap-utilization fraction at which {@code state} is entered, or {@code -1} for NORMAL. */
    private static double entryThreshold(PressureState state) {
        switch (state) {
            case ELEVATED:
                return PRESSURE_ELEVATED;
            case HIGH:
                return PRESSURE_HIGH;
            case CRITICAL:
                return PRESSURE_CRITICAL;
            case RECOVERY_REQUIRED:
                return PRESSURE_RECOVERY;
            case NORMAL:
            default:
                return -1;
        }
    }

    /**
     * Computes a defensible estimate of the JVM-heap working set for one training phase. The
     * previous estimator (weights + 2× moments + a fixed 64 MB) ignored the dominant term —
     * per-token activations retained for backpropagation — and therefore reported ~110 MB for
     * a 233M-token-position refinement that actually required gigabytes. This estimator
     * accounts for:
     * <ul>
     *   <li>weights ({@code paramCount × 4} bytes, float32);</li>
     *   <li>gradients ({@code paramCount × 4} bytes);</li>
     *   <li>optimizer moments (AdamW m+v, {@code 2 × paramCount × 4} bytes);</li>
     *   <li>activations: {@code batch × seqLen × numBlocks × (dModel + dff)} floats retained
     *       for the backward pass, with a matching activation-gradient term;</li>
     *   <li>a fixed streaming-buffer/checkpoint/GC-headroom allowance.</li>
     * </ul>
     */
    public static long estimateTrainingWorkingSetBytes(long paramCount, int seqLen, int batch,
                                                       int numBlocks, int dModel, int dff) {
        long paramBytes = paramCount * 4L;
        long gradBytes = paramBytes;
        long optimizerBytes = 2L * paramBytes;
        long tokensInFlight = (long) Math.max(1, batch) * Math.max(1, seqLen);
        long perTokenActivationFloats = (long) Math.max(1, numBlocks)
                * ((long) Math.max(1, dModel) + Math.max(1, dff));
        long forwardActivations = tokensInFlight * perTokenActivationFloats * 4L;
        long backwardActivations = forwardActivations;
        long activations = forwardActivations + backwardActivations;
        long overhead = 64L * 1024 * 1024;
        return paramBytes + gradBytes + optimizerBytes + activations + overhead;
    }

    /**
     * Captures a heap-only observation, skipping the (potentially expensive) VRAM inspection
     * and RSS/GC bean reads. Training loops call this at per-step frequency for pressure
     * gating, where a full {@link #snapshot()} (which invokes the GPU inspector) would be a
     * measurable per-step overhead.
     */
    public Snapshot snapshotHeapOnly() {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        long heapUsed = heap.getUsed();
        long heapCommitted = heap.getCommitted();
        long heapMax = heap.getMax() > 0 ? heap.getMax() : heapCommitted;
        return new Snapshot(heapUsed, heapCommitted, heapMax, -1, -1, -1, -1, -1, 0, 0, -1, -1, -1, false,
                System.currentTimeMillis());
    }

    /** Captures the current memory-domain observation. */
    public Snapshot snapshot() {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        long heapUsed = heap.getUsed();
        long heapCommitted = heap.getCommitted();
        long heapMax = heap.getMax() > 0 ? heap.getMax() : heapCommitted;

        long rss = -1;
        long vmSize = -1;
        long ramTotal = -1;
        long ramFree = -1;
        long directUsed = -1;

        // Linux resident/virtual memory from /proc/self/status — the authoritative source for
        // VmRSS (actual resident memory) vs VmSize (reserved address space). The JDK's
        // getCommittedVirtualMemorySize() reports VIRTUAL memory (VmSize), not RSS; conflating
        // the two is what made the historical "124 GB RSS" figure look like a resident-memory
        // explosion when it was most likely reserved address space.
        long[] proc = ProcessMemoryProbe.read();
        rss = proc[0];
        vmSize = proc[1];

        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        if (os instanceof com.sun.management.OperatingSystemMXBean c) {
            if (vmSize < 0) {
                vmSize = c.getCommittedVirtualMemorySize();
            }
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

        return new Snapshot(heapUsed, heapCommitted, heapMax, rss, vmSize, ramTotal, ramFree,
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
        // Subtract bytes already committed by other running phases so a new admission is
        // measured against the *remaining* budget, never the full headroom.
        long reserved = reservedBytes(domain);
        if (availability >= 0 && reserved > 0) {
            availability = Math.max(0, availability - reserved);
        }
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
                "heapUsed=%d heapCommitted=%d heapMax=%d rss=%d vmSize=%d native=%d ramFree=%d direct=%d vramFree=%d gcCount=%d gcTimeMs=%d",
                s.heapUsed, s.heapCommitted, s.heapMax, s.processRss, s.processVmSize,
                s.nativeMemoryBytes(), s.systemRamFree, s.directBufferUsed, s.vramFree,
                s.gcCount, s.gcTimeMs);
    }

    /** Accessor for callers that only need the observation list (e.g. tests). */
    public List<Snapshot> lastSnapshots() {
        return List.of(snapshot());
    }

    /**
     * Reads resident (VmRSS) and virtual (VmSize) process memory from {@code /proc/self/status}
     * (Linux). Returns {@code [rssBytes, vmSizeBytes]}, each {@code -1} when unreadable (e.g.
     * non-Linux platforms) so callers can distinguish "unavailable" from a fabricated zero.
     * This is the authoritative resident-memory source the JDK does not expose directly.
     */
    static final class ProcessMemoryProbe {
        private ProcessMemoryProbe() {}

        static long[] read() {
            long rss = -1;
            long vmSize = -1;
            try (java.io.BufferedReader reader = java.nio.file.Files.newBufferedReader(
                    java.nio.file.Path.of("/proc/self/status"))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("VmRSS:")) {
                        rss = parseKb(line);
                    } else if (line.startsWith("VmSize:")) {
                        vmSize = parseKb(line);
                    }
                    if (rss >= 0 && vmSize >= 0) {
                        break;
                    }
                }
            } catch (java.io.IOException | RuntimeException ignored) {
                // /proc/self/status is unavailable (non-Linux); both values stay -1.
            }
            return new long[] { rss, vmSize };
        }

        private static long parseKb(String line) {
            // Format: "VmRSS:   123456 kB" — value is in KiB, convert to bytes.
            String[] parts = line.trim().split("\\s+");
            if (parts.length >= 2) {
                try {
                    return Long.parseLong(parts[1]) * 1024L;
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
            return -1;
        }
    }
}
