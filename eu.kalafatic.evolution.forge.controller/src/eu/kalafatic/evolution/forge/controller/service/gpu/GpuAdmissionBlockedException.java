package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * Typed admission failure raised before training starts. Preserves the existing
 * {@link IllegalStateException} contract of the admission gate while carrying the
 * authoritative admission state/result so callers can classify the failure without
 * pattern-matching human-readable messages.
 */
public final class GpuAdmissionBlockedException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    private final GpuAdmissionState admissionState;
    private final GpuAdmissionResult admissionResult;
    private final TrainingFailureClass failureClass;

    public GpuAdmissionBlockedException(String message, GpuAdmissionState admissionState,
                                        GpuAdmissionResult admissionResult) {
        super(message);
        this.admissionState = admissionState == null ? GpuAdmissionState.ADMISSION_FAILED : admissionState;
        this.admissionResult = admissionResult;
        this.failureClass = admissionResult != null
                ? TrainingFailureClassifier.forAdmissionResult(admissionResult)
                : TrainingFailureClassifier.forAdmissionState(this.admissionState);
    }

    public GpuAdmissionState admissionState() {
        return admissionState;
    }

    public GpuAdmissionResult admissionResult() {
        return admissionResult;
    }

    public TrainingFailureClass failureClass() {
        return failureClass;
    }
}
