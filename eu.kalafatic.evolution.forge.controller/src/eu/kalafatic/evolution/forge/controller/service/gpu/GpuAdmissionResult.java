package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * Result of a GPU admission decision: the state, the measured snapshot, the estimate, the
 * safety margin, and the deficit/surplus in bytes. {@code admittedForGpu} is true only when
 * {@link #state} is {@link GpuAdmissionState#READY_GPU}.
 */
public final class GpuAdmissionResult {
    public final GpuAdmissionState state;
    public final GpuVramSnapshot snapshot;
    public final TrainingMemoryEstimate estimate;
    public final long safetyMarginBytes;   // required * margin
    public final long safetyReserveBytes;  // GpuResourceCoordinator safety reserve (fraction of free)
    public final long enrReserveBytes;     // shared ENR coexistence reserve
    public final long admissibleBytes;     // free bytes available to Forge after reserves
    public final long deficitBytes;        // > 0 when INSUFFICIENT_VRAM, else 0
    public final long surplusBytes;        // > 0 when READY_GPU, else 0
    public final String message;

    /** Backward-compatible constructor: no separate reserve accounting. */
    public GpuAdmissionResult(GpuAdmissionState state, GpuVramSnapshot snapshot,
                              TrainingMemoryEstimate estimate, long safetyMarginBytes,
                              long deficitBytes, long surplusBytes, String message) {
        this(state, snapshot, estimate, safetyMarginBytes, 0L, 0L,
                snapshot != null ? snapshot.freeBytes : 0L, deficitBytes, surplusBytes, message);
    }

    public GpuAdmissionResult(GpuAdmissionState state, GpuVramSnapshot snapshot,
                              TrainingMemoryEstimate estimate, long safetyMarginBytes,
                              long safetyReserveBytes, long enrReserveBytes, long admissibleBytes,
                              long deficitBytes, long surplusBytes, String message) {
        this.state = state;
        this.snapshot = snapshot;
        this.estimate = estimate;
        this.safetyMarginBytes = safetyMarginBytes;
        this.safetyReserveBytes = safetyReserveBytes;
        this.enrReserveBytes = enrReserveBytes;
        this.admissibleBytes = admissibleBytes;
        this.deficitBytes = deficitBytes;
        this.surplusBytes = surplusBytes;
        this.message = message == null ? "" : message;
    }

    public boolean admittedForGpu() {
        return state == GpuAdmissionState.READY_GPU;
    }

    public TrainingFailureClass failureClass() {
        return TrainingFailureClassifier.forAdmissionResult(this);
    }

    /** Observable one-line diagnostic including component breakdown and occupancy. */
    public String diagnosticSummary() {
        return GpuMemoryDiagnostics.admissionSummary(this);
    }

    @Override
    public String toString() {
        return "GpuAdmissionResult{state=" + state + ", message='" + message + "'}";
    }
}
