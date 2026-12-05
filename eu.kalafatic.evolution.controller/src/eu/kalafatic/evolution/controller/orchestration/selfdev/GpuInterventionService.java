package eu.kalafatic.evolution.controller.orchestration.selfdev;

import java.util.List;

import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionResult;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryRequest;

/**
 * Backend of the user-intervention workflow for insufficient VRAM. Composes the admission
 * service and the release coordinator so the UI / AI Commander can: (1) plan an intervention
 * (admission result + release candidates), and (2) execute a user-authorized release followed
 * by a fresh admission recheck. Never falls back to CPU silently and never claims release
 * without re-inspection.
 */
public final class GpuInterventionService {

    private final GpuAdmissionService admission;
    private final VramReleaseCoordinator release;

    public GpuInterventionService(GpuAdmissionService admission, VramReleaseCoordinator release) {
        this.admission = admission;
        this.release = release;
    }

    /** The intervention view: current admission decision, deficit, and release candidates. */
    public static final class Intervention {
        public final GpuAdmissionResult admission;
        public final List<String> ollamaModels;
        public final long deficitBytes;

        Intervention(GpuAdmissionResult admission, List<String> ollamaModels, long deficitBytes) {
            this.admission = admission;
            this.ollamaModels = ollamaModels;
            this.deficitBytes = deficitBytes;
        }

        public boolean requiresIntervention() {
            return admission != null && !admission.admittedForGpu();
        }
    }

    /** Plans an intervention for the given training request (fresh admission + candidates). */
    public Intervention plan(TrainingMemoryRequest request) {
        GpuAdmissionResult admission = this.admission.preflight(request);
        return new Intervention(admission, release.listOllamaModels(),
                admission != null ? admission.deficitBytes : 0L);
    }

    /**
     * Executes a user-authorized release of the given Ollama models and re-evaluates admission
     * from a fresh VRAM inspection. Returns the new admission decision.
     */
    public GpuAdmissionResult releaseAndRetry(TrainingMemoryRequest request, List<String> ollamaModels) {
        release.releaseOllamaModels(ollamaModels);
        return admission.recheck(request);
    }
}
