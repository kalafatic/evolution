package eu.kalafatic.evolution.gpu.trainer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.util.ArrayList;
import java.util.List;

/**
 * Persistent result of a native GPU training calibration run.
 *
 * <p>Captures the actual measured execution of the real transformer training kernels
 * (forward + backward + AdamW) at the actual model dimensions, sequence length and batch
 * configuration. A hardware+workload fingerprint allows compatible cached results to be
 * reused and stale/incompatible results to be rejected (e.g. a change in sequence length,
 * batch size, model architecture, precision, optimizer or GPU invalidates the result).</p>
 */
public final class GpuCalibrationResult {

    public String calibrationId = java.util.UUID.randomUUID().toString();
    public long timestampMs = System.currentTimeMillis();

    // Hardware identity.
    public String gpuName = "";
    public int computeCapabilityMajor;
    public int computeCapabilityMinor;
    public String cudaBackend = "EVO-CUDA";

    // Workload configuration (fingerprint inputs).
    public int vocabSize;
    public int dModel;
    public int numHeads;
    public int numBlocks;
    public int dff;
    public int maxSeqLen;
    public int sequenceLength;
    public int configuredBatchSize;
    public int effectiveBatchSize;
    public int accumulationSteps;
    public String precision = "fp32";
    public String optimizer = "adamw";
    public boolean useRoPE = true;

    // Execution parameters.
    public int warmupSteps;
    public int measuredSteps;

    // Measured timing (milliseconds).
    public double averageStepMs;
    public double medianStepMs;
    public double p90StepMs;
    public double forwardMs;
    public double backwardMs;
    public double optimizerMs;

    // Throughput.
    public double tokensPerSecond;
    public double samplesPerSecond;

    // Memory.
    public long totalVramBytes;
    public long freeVramBeforeBytes;
    public long freeVramAfterBytes;
    public long peakVramBytes;

    // Quality.
    public double confidence;   // 0..1
    public String confidenceLabel = "LOW";
    public boolean finite = true;

    public final List<String> warnings = new ArrayList<>();
    public final List<String> errors = new ArrayList<>();

    /** Hardware + workload compatibility fingerprint. */
    public String fingerprint() {
        StringBuilder sb = new StringBuilder();
        sb.append(gpuName).append('|');
        sb.append(computeCapabilityMajor).append('.').append(computeCapabilityMinor).append('|');
        sb.append(cudaBackend).append('|');
        sb.append(vocabSize).append('|').append(dModel).append('|').append(numHeads).append('|')
          .append(numBlocks).append('|').append(dff).append('|').append(maxSeqLen).append('|');
        sb.append(sequenceLength).append('|').append(configuredBatchSize).append('|')
          .append(accumulationSteps).append('|').append(precision).append('|')
          .append(optimizer).append('|').append(useRoPE);
        return sb.toString();
    }

    /** True when this result is compatible with the given workload fingerprint. */
    public boolean isCompatibleWith(String otherFingerprint) {
        return fingerprint().equals(otherFingerprint);
    }

    public String toJsonString() {
        try {
            ObjectMapper mapper = new ObjectMapper();
            mapper.enable(SerializationFeature.INDENT_OUTPUT);
            return mapper.writeValueAsString(this);
        } catch (Exception e) {
            return "{}";
        }
    }

    public static GpuCalibrationResult fromJsonString(String json) {
        try {
            return new ObjectMapper().readValue(json, GpuCalibrationResult.class);
        } catch (Exception e) {
            return null;
        }
    }
}
