package eu.kalafatic.evolution.forge.controller.service.gpu;

import java.io.InterruptedIOException;
import java.util.Locale;
import java.util.concurrent.TimeoutException;

/**
 * Deterministic mapping from admission states, exceptions and stop reasons to the
 * authoritative {@link TrainingFailureClass}. Pure utility (no hardware access) so the
 * classification is reproducible in tests and observability records.
 */
public final class TrainingFailureClassifier {

    private TrainingFailureClassifier() {
    }

    /** Maps an explicit admission state to its failure classification. */
    public static TrainingFailureClass forAdmissionState(GpuAdmissionState state) {
        if (state == null) {
            return TrainingFailureClass.RESOURCE_UNAVAILABLE;
        }
        return switch (state) {
            case READY_GPU, READY_CPU -> TrainingFailureClass.SUCCESS;
            case INSUFFICIENT_VRAM -> TrainingFailureClass.INSUFFICIENT_VRAM;
            case USER_CANCELLED -> TrainingFailureClass.CANCELLED;
            case GPU_UNAVAILABLE, INSPECTION_FAILED, MEMORY_ESTIMATION_FAILED,
                 CUDA_INITIALIZATION_FAILED, WAITING_FOR_USER, RELEASE_IN_PROGRESS,
                 VRAM_RECHECK_REQUIRED, ADMISSION_FAILED ->
                    TrainingFailureClass.RESOURCE_UNAVAILABLE;
        };
    }

    /** Maps an admission result to its failure classification. */
    public static TrainingFailureClass forAdmissionResult(GpuAdmissionResult result) {
        if (result == null) {
            return TrainingFailureClass.RESOURCE_UNAVAILABLE;
        }
        return forAdmissionState(result.state);
    }

    /** Classifies an exception thrown during a stage/candidate. */
    public static TrainingFailureClass forThrowable(Throwable t, boolean duringValidation) {
        if (t == null) {
            return TrainingFailureClass.TRAINING_FAILED;
        }
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof GpuAdmissionBlockedException blocked) {
                return blocked.failureClass();
            }
            if (c instanceof TimeoutException || c instanceof InterruptedIOException) {
                return TrainingFailureClass.TIMEOUT;
            }
            if (c instanceof OutOfMemoryError) {
                String m = lower(c.getMessage());
                return (m.contains("cuda") || m.contains("vram") || m.contains("gpu")
                        || m.contains("device")) ? TrainingFailureClass.INSUFFICIENT_VRAM
                        : TrainingFailureClass.RESOURCE_UNAVAILABLE;
            }
            String m = lower(c.getMessage());
            if (m.isEmpty()) {
                continue;
            }
            if (m.contains("timeout") || m.contains("timed out") || m.contains("time budget exceeded")) {
                return TrainingFailureClass.TIMEOUT;
            }
            if (m.contains("cancelled") || m.contains("canceled") || m.contains("cancelled by")) {
                return TrainingFailureClass.CANCELLED;
            }
            if (m.contains("non-finite validation") || m.contains("validation loss")) {
                return TrainingFailureClass.VALIDATION_FAILED;
            }
            if (m.contains("non-finite")) {
                return TrainingFailureClass.NUMERICAL_DIVERGENCE;
            }
            if (m.contains("insufficient vram") || m.contains("deficit=")
                    || m.contains("out of memory") || m.contains("cuda_error_out_of_memory")
                    || m.contains("cuda oom") || m.contains("not enough vram")
                    || m.contains("gpu memory plan rejected")
                    || (m.contains("memory") && m.contains("allocation failed"))) {
                return TrainingFailureClass.INSUFFICIENT_VRAM;
            }
            if (m.contains("gpu admission blocked") || m.contains("no supported gpu hardware adapter")
                    || m.contains("gpu unavailable") || m.contains("inspection failed")
                    || m.contains("memory estimation failed") || m.contains("admission lease")
                    || m.contains("lease held") || m.contains("resource unavailable")
                    || m.contains("no feasible") || m.contains("adapter unavailable")
                    || m.contains("cuda unavailable")) {
                return TrainingFailureClass.RESOURCE_UNAVAILABLE;
            }
        }
        return duringValidation ? TrainingFailureClass.VALIDATION_FAILED
                : TrainingFailureClass.TRAINING_FAILED;
    }

    /**
     * Classifies a candidate stop reason / metrics tuple.
     *
     * @param reason             free-form stop reason (may be null/blank for success)
     * @param diverged           explicit divergence flag
     * @param started            whether training actually started
     * @param validationStage    true when the failure occurred in validation/evaluation
     */
    public static TrainingFailureClass forStopReason(String reason, boolean diverged,
                                                     boolean started, boolean validationStage) {
        String m = lower(reason);
        if (diverged || m.contains("non-finite training loss") || m.contains("numerical divergence")
                || m.contains("diverged")) {
            return TrainingFailureClass.NUMERICAL_DIVERGENCE;
        }
        if (m.contains("non-finite validation") || m.contains("validation loss")
                || (validationStage && !m.isEmpty())) {
            return TrainingFailureClass.VALIDATION_FAILED;
        }
        if (!m.isEmpty()) {
            if (m.contains("timeout") || m.contains("timed out")
                    || m.contains("time budget exceeded")) {
                return TrainingFailureClass.TIMEOUT;
            }
            if (m.contains("cancel")) {
                return TrainingFailureClass.CANCELLED;
            }
            if (m.contains("insufficient vram") || m.contains("deficit=")
                    || m.contains("out of memory") || m.contains("cuda oom")
                    || m.contains("gpu memory plan rejected")
                    || m.contains("not enough vram")) {
                return TrainingFailureClass.INSUFFICIENT_VRAM;
            }
            if (m.contains("gpu admission blocked") || m.contains("no supported gpu")
                    || m.contains("gpu unavailable") || m.contains("inspection failed")
                    || m.contains("no feasible") || m.contains("lease")
                    || m.contains("resource unavailable") || m.contains("adapter unavailable")) {
                return TrainingFailureClass.RESOURCE_UNAVAILABLE;
            }
            return validationStage ? TrainingFailureClass.VALIDATION_FAILED
                    : TrainingFailureClass.TRAINING_FAILED;
        }
        if (!started) {
            return TrainingFailureClass.RESOURCE_UNAVAILABLE;
        }
        return TrainingFailureClass.SUCCESS;
    }

    public static boolean isResourceText(String value) {
        String m = lower(value);
        return m.contains("insufficient vram") || m.contains("deficit=")
                || m.contains("out of memory") || m.contains("cuda oom")
                || m.contains("gpu memory plan rejected")
                || m.contains("gpu admission blocked") || m.contains("no supported gpu")
                || m.contains("gpu unavailable") || m.contains("inspection failed")
                || m.contains("no feasible") || m.contains("resource unavailable");
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
