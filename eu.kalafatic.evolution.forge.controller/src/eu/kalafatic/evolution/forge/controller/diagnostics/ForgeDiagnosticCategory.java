package eu.kalafatic.evolution.forge.controller.diagnostics;

/**
 * Categorization of a Forge training/resource diagnostic. Each category maps to a
 * recoverability policy and the set of recovery actions that can be meaningfully offered.
 */
public enum ForgeDiagnosticCategory {

    INSUFFICIENT_VRAM(true),
    INSUFFICIENT_SYSTEM_RAM(true),
    GPU_UNAVAILABLE(true),
    CUDA_ALLOCATION_FAILED(true),
    CPU_BACKEND_UNAVAILABLE(false),
    INSUFFICIENT_DISK_SPACE(true),
    UNSUPPORTED_MODEL_CONFIGURATION(true),
    CHECKPOINT_RESTORE_FAILED(true),
    DATASET_PREPARATION_FAILED(true),
    NUMERICAL_FAILURE(true),
    UNKNOWN_EXECUTION_FAILURE(true);

    private final boolean recoverable;

    ForgeDiagnosticCategory(boolean recoverable) {
        this.recoverable = recoverable;
    }

    /** Whether this category can generally be recovered from by a different execution strategy. */
    public boolean isRecoverable() {
        return recoverable;
    }
}
