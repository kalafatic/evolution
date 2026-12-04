package eu.kalafatic.evolution.forge.trainer.api;

/**
 * Explicit result of the validation phase of a training run.
 *
 * <p>A training computation must never be confused with a validated model. A
 * missing or failed validation must be distinguishable from a genuine measured
 * loss, and must never be reported as {@code 0.0}.</p>
 */
public enum ValidationStatus {
    /** Validation executed and produced a finite, positive mean loss. */
    PASS,
    /** Validation executed but the model did not satisfy the validation criteria. */
    FAILED,
    /** No validation was performed (e.g. validation split disabled or empty set). */
    NOT_VALIDATED,
    /** Validation result was structurally invalid (e.g. empty token set). */
    INVALID,
    /** Validation execution threw or produced a non-finite result. */
    ERROR
}
