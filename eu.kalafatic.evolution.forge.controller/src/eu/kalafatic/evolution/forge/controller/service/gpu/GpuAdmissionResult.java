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
    public final long deficitBytes;        // > 0 when INSUFFICIENT_VRAM, else 0
    public final long surplusBytes;        // > 0 when READY_GPU, else 0
    public final String message;

    public GpuAdmissionResult(GpuAdmissionState state, GpuVramSnapshot snapshot,
                              TrainingMemoryEstimate estimate, long safetyMarginBytes,
                              long deficitBytes, long surplusBytes, String message) {
        this.state = state;
        this.snapshot = snapshot;
        this.estimate = estimate;
        this.safetyMarginBytes = safetyMarginBytes;
        this.deficitBytes = deficitBytes;
        this.surplusBytes = surplusBytes;
        this.message = message == null ? "" : message;
    }

    public boolean admittedForGpu() {
        return state == GpuAdmissionState.READY_GPU;
    }

    @Override
    public String toString() {
        return "GpuAdmissionResult{state=" + state + ", message='" + message + "'}";
    }
}
