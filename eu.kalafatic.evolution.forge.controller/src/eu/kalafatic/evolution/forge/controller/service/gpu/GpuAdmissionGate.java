package eu.kalafatic.evolution.forge.controller.service.gpu;

import eu.kalafatic.evolution.forge.trainer.device.ForgeDeviceSelector;
import eu.kalafatic.evolution.forge.trainer.device.TrainingDevice;

/**
 * Device admission gate: combines the {@link ForgeDeviceSelector.Policy} with the
 * {@link GpuAdmissionService} so that a training request is admitted to CUDA only on
 * {@link GpuAdmissionState#READY_GPU}, admitted to CPU only on an explicit CPU selection, and
 * otherwise BLOCKED (requires user action). There is no automatic CUDA→CPU fallback.
 */
public final class GpuAdmissionGate {

    public static final class GateResult {
        public final TrainingDevice admittedDevice; // CUDA / CPU, or null when blocked
        public final GpuAdmissionResult admission;  // null when explicit CPU
        public final boolean requiresUserAction;

        GateResult(TrainingDevice admittedDevice, GpuAdmissionResult admission, boolean requiresUserAction) {
            this.admittedDevice = admittedDevice;
            this.admission = admission;
            this.requiresUserAction = requiresUserAction;
        }

        public boolean admitted() {
            return admittedDevice != null;
        }
    }

    private final GpuAdmissionService service;
    private final ForgeDeviceSelector.Policy policy;

    public GpuAdmissionGate(GpuAdmissionService service, ForgeDeviceSelector.Policy policy) {
        this.service = service;
        this.policy = policy;
    }

    public GateResult gate(TrainingMemoryRequest request) {
        if (policy == ForgeDeviceSelector.Policy.CPU) {
            // Explicit CPU: user has already selected CPU mode; no GPU admission required.
            return new GateResult(TrainingDevice.CPU, null, false);
        }
        GpuAdmissionResult admission = service.preflight(request);
        if (admission.admittedForGpu()) {
            return new GateResult(TrainingDevice.CUDA, admission, false);
        }
        // Blocked (INSUFFICIENT_VRAM / GPU_UNAVAILABLE / INSPECTION_FAILED /
        // MEMORY_ESTIMATION_FAILED). Never fall back to CPU silently.
        return new GateResult(null, admission, true);
    }
}
