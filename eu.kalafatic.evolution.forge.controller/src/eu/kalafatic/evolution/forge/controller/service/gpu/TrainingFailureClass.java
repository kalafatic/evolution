package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * Authoritative classification for one Forge stage/candidate/training outcome.
 *
 * <p>Admission failures are never reported as numerical divergence. A candidate that
 * could not start because of insufficient VRAM or an unavailable resource is explicitly
 * {@link #INSUFFICIENT_VRAM} or {@link #RESOURCE_UNAVAILABLE}; callers can therefore
 * stop cleanly instead of repeating an identical resource-blocked request.</p>
 */
public enum TrainingFailureClass {

    /** The GPU admission/estimator rejected the workload for insufficient free VRAM. */
    INSUFFICIENT_VRAM(true),
    /** A required resource (GPU/adapter/inspector/memory budget) is unavailable. */
    RESOURCE_UNAVAILABLE(true),
    /** Training/validation loss became non-finite or the divergence controller fired. */
    NUMERICAL_DIVERGENCE(false),
    /** Training failed for a non-resource, non-numerical reason. */
    TRAINING_FAILED(false),
    /** Validation/evaluation failed after training. */
    VALIDATION_FAILED(false),
    /** An execution time budget or timeout expired. */
    TIMEOUT(false),
    /** The run/candidate was explicitly cancelled. */
    CANCELLED(false),
    /** The stage/candidate completed successfully. */
    SUCCESS(false);

    private final boolean resourceBlocked;

    TrainingFailureClass(boolean resourceBlocked) {
        this.resourceBlocked = resourceBlocked;
    }

    /** True when the failure is caused by an unavailable/insufficient resource. */
    public boolean isResourceBlocked() {
        return resourceBlocked;
    }

    /** True for every outcome other than {@link #SUCCESS}. */
    public boolean isFailure() {
        return this != SUCCESS;
    }
}
