package eu.kalafatic.evolution.gpu.adapter;

import java.util.Optional;

/**
 * Extension point for future hardware adapter families. Only real verified
 * factories are registered; no placeholder AMD/Intel adapters are installed.
 */
public interface GpuAdapterFactory {

    String id();

    GpuVendor vendor();

    /** Creates an adapter when the real hardware/backend is detected and supported. */
    Optional<GpuHardwareAdapter> tryCreate();

    /** Human-readable reason why tryCreate() returned empty. */
    String lastFailureReason();
}
