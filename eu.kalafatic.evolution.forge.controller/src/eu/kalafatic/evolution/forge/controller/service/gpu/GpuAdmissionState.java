package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * Explicit, persisted GPU admission states. A GPU training request may proceed only after
 * {@link #READY_GPU}; CPU training proceeds only after an explicit {@link #READY_CPU}
 * (user-selected). There is no automatic or silent CUDA-to-CPU fallback.
 */
public enum GpuAdmissionState {
    READY_GPU,
    INSUFFICIENT_VRAM,
    GPU_UNAVAILABLE,
    CUDA_INITIALIZATION_FAILED,
    MEMORY_ESTIMATION_FAILED,
    INSPECTION_FAILED,
    WAITING_FOR_USER,
    RELEASE_IN_PROGRESS,
    VRAM_RECHECK_REQUIRED,
    READY_CPU,
    USER_CANCELLED,
    ADMISSION_FAILED
}
