package eu.kalafatic.evolution.forge.controller.service.gpu;

import eu.kalafatic.evolution.gpu.adapter.GpuResourceCoordinator;

/**
 * GPU admission controller: orchestrates GPU discovery → VRAM inspection → workload-
 * specific memory estimation → admission decision. The inspector is injected so unit
 * tests run without hardware; the production wiring uses {@link NvidiaSmiGpuVramInspector}
 * (with a {@link CudaDeviceGpuVramInspector} fallback). Never fabricates values and never
 * silently falls back to CPU: an {@code INSUFFICIENT_VRAM} / {@code GPU_UNAVAILABLE}
 * result is returned to the caller for explicit user decision.
 *
 * <p>Admission uses the same shared resource-reserve policy as the GPU hardware adapter
 * ({@link GpuResourceCoordinator}: safety reserve from free VRAM + ENR coexistence
 * reserve) in addition to the existing estimation safety margin. This makes the
 * pre-training admission decision consistent with the actual execution plan and prevents
 * a workload from passing admission only to fail in {@code ForgeTrainingRuntime.open}.</p>
 */
public final class GpuAdmissionService {

    /** Default estimation safety margin (never lowered to force success). */
    public static final double DEFAULT_SAFETY_MARGIN_RATIO = 0.2;

    private final GpuVramInspector inspector;
    private final TrainingMemoryEstimator estimator;
    private final double safetyMarginRatio;

    public GpuAdmissionService(GpuVramInspector inspector) {
        this(inspector, new TrainingMemoryEstimator(), DEFAULT_SAFETY_MARGIN_RATIO);
    }

    public GpuAdmissionService(GpuVramInspector inspector, TrainingMemoryEstimator estimator,
                               double safetyMarginRatio) {
        this.inspector = inspector;
        this.estimator = estimator;
        this.safetyMarginRatio = Math.max(0.0, safetyMarginRatio);
    }

    /**
     * Available VRAM budget for a workload after applying the shared safety and ENR
     * coexistence reserves. Returns {@code -1} when free VRAM is unknown.
     */
    public static long usableBudgetBytes(long totalBytes, long freeBytes) {
        if (freeBytes < 0) {
            return -1L;
        }
        GpuResourceCoordinator.ReservationPolicy policy =
                new GpuResourceCoordinator().policy(totalBytes, freeBytes);
        return Math.max(0L, freeBytes - policy.safetyReserveBytes() - policy.enrReserveBytes());
    }

    /** Performs a full admission evaluation: inspect VRAM, estimate, decide. */
    public GpuAdmissionResult preflight(TrainingMemoryRequest request) {
        GpuVramSnapshot snapshot = inspector.inspect();

        if (snapshot == null) {
            return new GpuAdmissionResult(GpuAdmissionState.INSPECTION_FAILED, null, null,
                    0, 0, 0, 0, 0, 0,
                    "GPU inspection returned no snapshot; cannot admit training.");
        }
        if (snapshot.status == GpuInspectionStatus.GPU_UNAVAILABLE) {
            return new GpuAdmissionResult(GpuAdmissionState.GPU_UNAVAILABLE, snapshot, null,
                    0, 0, 0, 0, 0, 0,
                    "No usable GPU detected. Select CPU mode explicitly to proceed.");
        }
        if (snapshot.status == GpuInspectionStatus.INSPECTION_FAILED) {
            return new GpuAdmissionResult(GpuAdmissionState.INSPECTION_FAILED, snapshot, null,
                    0, 0, 0, 0, 0, 0,
                    "GPU inspection failed: " + snapshot.diagnosticMessage);
        }

        TrainingMemoryEstimate estimate = estimator.estimate(request);
        if (estimate == null || !estimate.complete) {
            return new GpuAdmissionResult(GpuAdmissionState.MEMORY_ESTIMATION_FAILED, snapshot,
                    estimate, 0, 0, 0, 0, 0, 0,
                    estimate == null ? "Memory estimation failed" : estimate.note);
        }
        if (snapshot.freeBytes < 0) {
            return new GpuAdmissionResult(GpuAdmissionState.INSPECTION_FAILED, snapshot,
                    estimate, 0, 0, 0, 0, 0, 0,
                    "Free VRAM is unknown; cannot admit training.");
        }

        GpuResourceCoordinator.ReservationPolicy policy =
                new GpuResourceCoordinator().policy(snapshot.totalBytes, snapshot.freeBytes);
        long safetyReserve = policy.safetyReserveBytes();
        long enrReserve = policy.enrReserveBytes();
        long admissible = Math.max(0L, snapshot.freeBytes - safetyReserve - enrReserve);

        long margin = Math.round(estimate.requiredBytes * safetyMarginRatio);
        long requiredWithMargin = estimate.requiredBytes + margin;
        long free = snapshot.freeBytes;
        String workload = request == null ? "unspecified" : request.workload;
        String breakdown = estimate.breakdownString();
        String occupancy = GpuMemoryDiagnostics.occupancySummary(snapshot);

        if (admissible >= requiredWithMargin) {
            return new GpuAdmissionResult(GpuAdmissionState.READY_GPU, snapshot, estimate,
                    margin, safetyReserve, enrReserve, admissible, 0,
                    admissible - requiredWithMargin,
                    "GPU admitted: workload=" + workload
                            + "; free=" + free + " bytes; admissible=" + admissible
                            + " (safetyReserve=" + safetyReserve + ", enrReserve=" + enrReserve
                            + "); required=" + estimate.requiredBytes + " + margin=" + margin
                            + " = " + requiredWithMargin
                            + "; estimate={" + breakdown + "}; " + occupancy);
        }
        long deficit = requiredWithMargin - admissible;
        return new GpuAdmissionResult(GpuAdmissionState.INSUFFICIENT_VRAM, snapshot, estimate,
                margin, safetyReserve, enrReserve, admissible, deficit, 0,
                "Insufficient VRAM: free=" + free + " bytes, admissible=" + admissible
                        + " (safetyReserve=" + safetyReserve + ", enrReserve=" + enrReserve
                        + ") < required=" + requiredWithMargin + " (base=" + estimate.requiredBytes
                        + " + margin=" + margin + "), deficit=" + deficit + " bytes"
                        + "; workload=" + workload + "; estimate={" + breakdown + "}; " + occupancy);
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
