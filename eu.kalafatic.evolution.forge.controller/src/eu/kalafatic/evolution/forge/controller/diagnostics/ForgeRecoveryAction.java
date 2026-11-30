package eu.kalafatic.evolution.forge.controller.diagnostics;

/**
 * A concrete, executable recovery action that can be offered for a diagnostic.
 *
 * <p>Each action carries the set of material consequences so the UI can present an
 * accurate explanation of what the action will do to the training configuration,
 * performance and resource consumption. Actions are never decorative: an action is only
 * offered when its preconditions can be validated by the existing execution path.</p>
 */
public enum ForgeRecoveryAction {

    /** Continue training on the CPU using system RAM (slower but no GPU VRAM needed). */
    CONTINUE_ON_CPU("Continue on CPU",
            "Run training on the CPU using system RAM. Substantially slower than GPU, but does not require GPU memory."),

    /** Retry GPU initialization after the user has freed GPU memory. */
    RETRY_GPU("Retry GPU",
            "Retry GPU initialization after GPU memory has been released by other workloads."),

    /** Reduce the GPU microbatch size and use gradient accumulation to preserve the effective batch. */
    REDUCE_MICROBATCH("Use smaller GPU microbatch",
            "Reduce the GPU microbatch size and add gradient accumulation to preserve the effective batch size and model semantics."),

    /** Inspect current GPU memory usage and the processes using it (no process is terminated). */
    INSPECT_GPU("Inspect GPU memory",
            "Show GPU memory consumption and the processes currently using the GPU. No process is terminated automatically."),

    /** Inspect current system RAM usage. */
    INSPECT_SYSTEM_RAM("Inspect system RAM",
            "Show system RAM usage and the largest consumers."),

    /** Resume training from the latest valid checkpoint. */
    RESUME_FROM_CHECKPOINT("Resume from checkpoint",
            "Resume training from the latest valid checkpoint, preserving model and optimizer state."),

    /** Cancel the operation without producing a misleading success result. */
    CANCEL("Cancel training",
            "Stop the current operation without creating a success result.");

    private final String label;
    private final String explanation;

    ForgeRecoveryAction(String label, String explanation) {
        this.label = label;
        this.explanation = explanation;
    }

    public String getLabel() {
        return label;
    }

    public String getExplanation() {
        return explanation;
    }
}
