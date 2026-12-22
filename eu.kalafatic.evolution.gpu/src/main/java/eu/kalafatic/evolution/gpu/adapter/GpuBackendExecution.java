package eu.kalafatic.evolution.gpu.adapter;

/**
 * Optional backend execution gateway for operations submitted through the
 * hardware adapter. Backends that support explicit operation timing implement
 * this; the adapter itself owns synchronization and failure propagation.
 */
public interface GpuBackendExecution {
    void executeOperation(GpuOperation operation);
}
