package eu.kalafatic.evolution.gpu.adapter;

/**
 * Result of a GPU operation submitted through the hardware adapter.
 * Failures are preserved and reported; the adapter never silently falls back
 * to CPU.
 */
public record GpuExecutionResult(
        String operationId,
        GpuOperationKind kind,
        boolean success,
        Object value,
        Throwable error,
        String message,
        long wallNanos,
        long gpuNanos,
        GpuPerformanceMetrics metrics) {

    public static GpuExecutionResult success(String operationId, GpuOperationKind kind,
                                             Object value, long wallNanos, long gpuNanos,
                                             GpuPerformanceMetrics metrics) {
        return new GpuExecutionResult(operationId, kind, true, value, null, "", wallNanos,
                gpuNanos, metrics);
    }

    public static GpuExecutionResult failure(String operationId, GpuOperationKind kind,
                                             Throwable error, long wallNanos,
                                             GpuPerformanceMetrics metrics) {
        return new GpuExecutionResult(operationId, kind, false, null, error,
                error == null ? "operation failed" : error.getMessage(),
                wallNanos, 0L, metrics);
    }
}
