package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * GPU admission controller: orchestrates GPU discovery → VRAM inspection → memory estimation
 * → admission decision. The inspector is injected so unit tests run without hardware; the
 * production wiring uses {@link NvidiaSmiGpuVramInspector} (with a
 * {@link CudaDeviceGpuVramInspector} fallback). Never fabricates values and never silently
 * falls back to CPU: an {@code INSUFFICIENT_VRAM} / {@code GPU_UNAVAILABLE} result is returned
 * to the caller for explicit user decision.
 */
public final class GpuAdmissionService {

    private final GpuVramInspector inspector;
    private final TrainingMemoryEstimator estimator;
    private final double safetyMarginRatio;

    public GpuAdmissionService(GpuVramInspector inspector) {
        this(inspector, new TrainingMemoryEstimator(), 0.2);
    }

    public GpuAdmissionService(GpuVramInspector inspector, TrainingMemoryEstimator estimator,
                               double safetyMarginRatio) {
        this.inspector = inspector;
        this.estimator = estimator;
        this.safetyMarginRatio = Math.max(0.0, safetyMarginRatio);
    }

    /** Performs a full admission evaluation: inspect VRAM, estimate, decide. */
    public GpuAdmissionResult preflight(TrainingMemoryRequest request) {
        GpuVramSnapshot snapshot = inspector.inspect();

        if (snapshot.status == GpuInspectionStatus.GPU_UNAVAILABLE) {
            return new GpuAdmissionResult(GpuAdmissionState.GPU_UNAVAILABLE, snapshot, null, 0, 0, 0,
                    "No usable GPU detected. Select CPU mode explicitly to proceed.");
        }
        if (snapshot.status == GpuInspectionStatus.INSPECTION_FAILED) {
            return new GpuAdmissionResult(GpuAdmissionState.INSPECTION_FAILED, snapshot, null, 0, 0, 0,
                    "GPU inspection failed: " + snapshot.diagnosticMessage);
        }

        TrainingMemoryEstimate estimate = estimator.estimate(request);
        if (estimate == null || !estimate.complete) {
            return new GpuAdmissionResult(GpuAdmissionState.MEMORY_ESTIMATION_FAILED, snapshot, estimate, 0, 0, 0,
                    estimate == null ? "Memory estimation failed" : estimate.note);
        }
        if (snapshot.freeBytes < 0) {
            return new GpuAdmissionResult(GpuAdmissionState.INSPECTION_FAILED, snapshot, estimate, 0, 0, 0,
                    "Free VRAM is unknown; cannot admit training.");
        }

        long margin = Math.round(estimate.requiredBytes * safetyMarginRatio);
        long requiredWithMargin = estimate.requiredBytes + margin;
        long free = snapshot.freeBytes;
        if (free >= requiredWithMargin) {
            return new GpuAdmissionResult(GpuAdmissionState.READY_GPU, snapshot, estimate, margin, 0,
                    free - requiredWithMargin,
                    "GPU admitted: " + free + " free bytes >= " + requiredWithMargin + " required (incl. safety margin).");
        }
        long deficit = requiredWithMargin - free;
        return new GpuAdmissionResult(GpuAdmissionState.INSUFFICIENT_VRAM, snapshot, estimate, margin, deficit, 0,
                "Insufficient VRAM: " + free + " free bytes < " + requiredWithMargin + " required (deficit " + deficit + ").");
    }

    /**
     * Fresh re-inspection + re-evaluation after a user action (VRAM release, config change,
     * resume, retry). A new snapshot is always taken; previously persisted free values are
     * never reused.
     */
    public GpuAdmissionResult recheck(TrainingMemoryRequest request) {
        return preflight(request);
    }
}
