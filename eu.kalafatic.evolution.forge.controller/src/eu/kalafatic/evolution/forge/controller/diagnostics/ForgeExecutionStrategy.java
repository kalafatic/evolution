package eu.kalafatic.evolution.forge.controller.diagnostics;

/**
 * The execution strategy selected by the resource-aware preflight decision.
 */
public enum ForgeExecutionStrategy {

    /** Train on the GPU as configured. */
    GPU,
    /** Train on the GPU with a reduced microbatch (gradient accumulation preserves the effective batch). */
    GPU_REDUCED_MICROBATCH,
    /** Train on the CPU using system RAM. */
    CPU,
    /** No safe strategy exists; stop with an actionable diagnostic. */
    STOP
}
