package eu.kalafatic.evolution.forge.trainer.api;

/**
 * Calibration result for ETA estimation, decoupled from the concrete CUDA backend so that
 * the orchestrator can consume it without a direct dependency on the GPU bundle's classes.
 * The {@code GpuTrainingAdapter} converts its native calibration result into this neutral
 * shape before returning it across the bundle boundary.
 */
public final class TrainingCalibrationResult {

    public final double tokensPerSecond;
    public final double forwardMs;
    public final double backwardMs;
    public final double optimizerMs;
    public final long peakVramBytes;
    public final String gpuName;
    public final int computeCapabilityMajor;
    public final int computeCapabilityMinor;
    public final String confidenceLabel;
    public final boolean finite;
    public final String error;

    public TrainingCalibrationResult(double tokensPerSecond, double forwardMs, double backwardMs,
                                     double optimizerMs, long peakVramBytes, String gpuName,
                                     int computeCapabilityMajor, int computeCapabilityMinor,
                                     String confidenceLabel, boolean finite, String error) {
        this.tokensPerSecond = tokensPerSecond;
        this.forwardMs = forwardMs;
        this.backwardMs = backwardMs;
        this.optimizerMs = optimizerMs;
        this.peakVramBytes = peakVramBytes;
        this.gpuName = gpuName;
        this.computeCapabilityMajor = computeCapabilityMajor;
        this.computeCapabilityMinor = computeCapabilityMinor;
        this.confidenceLabel = confidenceLabel;
        this.finite = finite;
        this.error = error;
    }
}
