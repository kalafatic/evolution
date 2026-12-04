package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * Outcome of a GPU/VRAM inspection operation. Never conflates "no GPU" with
 * "inspection failed" — each is reported distinctly so the admission layer can
 * reason about them independently.
 */
public enum GpuInspectionStatus {
    /** A GPU is present and its VRAM figures were measured. */
    GPU_AVAILABLE,
    /** No usable GPU is present (no driver, no device, or unsupported). */
    GPU_UNAVAILABLE,
    /** A GPU may be present but its state could not be inspected (command/API failure). */
    INSPECTION_FAILED
}
