package eu.kalafatic.evolution.gpu.adapter;

import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

/**
 * Hardware backend contract underneath a {@link GpuHardwareAdapter}. Future
 * AMD/Intel/CPU adapters implement this interface without changing Forge
 * training algorithms or the hardware adapter API.
 */
public interface GpuBackend extends AutoCloseable {

    /** Backend implementation identifier, e.g. {@code nvidia-cuda}. */
    String id();

    /** Human-readable backend/device label used in diagnostics. */
    String displayName();

    boolean available();

    /** Opens a training session on the backend; the session owns its device buffers. */
    GpuTrainingEngine.Session openTrainingSession(GpuTrainingEngine.Config config);

    /** Synchronizes all backend work on the calling thread. */
    void synchronize();

    /** Backend-specific memory instrumentation snapshot. */
    GpuPerformanceMetrics metrics(String adapterId,
                                  java.util.Map<String, String> selectedKernels,
                                  java.util.Map<String, Long> operationWallNanos,
                                  java.util.Map<String, Long> operationGpuNanos);

    @Override
    void close();
}
