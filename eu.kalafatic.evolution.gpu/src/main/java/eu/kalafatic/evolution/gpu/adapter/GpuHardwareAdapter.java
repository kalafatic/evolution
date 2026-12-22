package eu.kalafatic.evolution.gpu.adapter;

import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

/**
 * Reusable GPU hardware adapter contract between Forge training operations and
 * vendor/backend implementations. Training algorithms depend only on this
 * abstraction and never branch on GPU vendor or compute capability.
 */
public interface GpuHardwareAdapter extends AutoCloseable {

    String adapterId();

    String backendName();

    GpuVendor vendor();

    GpuDeviceInfo detectDevice();

    GpuCapabilities getCapabilities();

    GpuMemoryInfo getMemoryInfo();

    GpuExecutionPlan createExecutionPlan(TrainingRequirements requirements);

    GpuMemoryAllocation allocate(GpuMemoryRequirements requirements);

    GpuExecutionResult execute(GpuOperation operation);

    void synchronize();

    void release();

    GpuPerformanceMetrics getPerformanceMetrics();

    /** Opens a training session through the adapter's backend; session owns its buffers. */
    GpuTrainingEngine.Session openTrainingSession(GpuTrainingEngine.Config config);

    @Override
    default void close() {
        release();
    }
}
