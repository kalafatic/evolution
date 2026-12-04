package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * Inspects actual GPU VRAM state (total/used/free, utilization, driver, and per-process
 * usage where the driver exposes it). Implementations must never fabricate values and must
 * distinguish GPU-unavailable from inspection-failure. This is the seam used for
 * dependency-injected, hardware-independent unit tests.
 */
public interface GpuVramInspector {
    GpuVramSnapshot inspect();
}
