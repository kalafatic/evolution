package eu.kalafatic.evolution.forge.controller.service.gpu;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Conservative GPU VRAM estimator for a transformer LM training step (AdamW, fp32).
 * Components: weights, gradients, optimizer moments (m+v), activations, and a CUDA workspace
 * / fragmentation allowance. This is an estimate with an explicit confidence, never a
 * guarantee. An incomplete configuration yields {@code complete=false}.
 */
public final class TrainingMemoryEstimator {

    private final long workspaceAllowanceBytes;

    public TrainingMemoryEstimator() {
        this(256L * 1024 * 1024);
    }

    public TrainingMemoryEstimator(long workspaceAllowanceBytes) {
        this.workspaceAllowanceBytes = workspaceAllowanceBytes;
    }

    public TrainingMemoryEstimate estimate(TrainingMemoryRequest r) {
        if (r == null || r.vocabSize <= 0 || r.hiddenSize <= 0 || r.layers <= 0
                || r.heads <= 0 || r.maxSeqLen <= 0 || r.batchSize <= 0) {
            return TrainingMemoryEstimate.failed("incomplete training configuration (vocab/hidden/layers/heads/seqlen/batch)");
        }

        long params = (long) r.vocabSize * r.hiddenSize
                + (long) r.layers * (4L * r.hiddenSize * r.hiddenSize + 2L * r.hiddenSize * r.dff)
                + (long) r.hiddenSize * r.vocabSize;
        if (params <= 0) {
            return TrainingMemoryEstimate.failed("non-positive parameter count");
        }

        long weights = params * 4L;               // fp32 master weights
        long gradients = params * 4L;             // fp32 gradients
        long optimizer = params * 8L;             // AdamW m + v (fp32)
        long activations = (long) r.batchSize * r.maxSeqLen * r.hiddenSize * r.layers * 2L * 4L;
        long workspace = workspaceAllowanceBytes;

        Map<String, Long> components = new LinkedHashMap<>();
        components.put("weights", weights);
        components.put("gradients", gradients);
        components.put("optimizer", optimizer);
        components.put("activations", activations);
        components.put("workspace", workspace);

        long required = weights + gradients + optimizer + activations + workspace;
        double confidence = (r.dff > 0) ? 0.8 : 0.6; // dff present -> more complete architecture

        return new TrainingMemoryEstimate(required, components, confidence, true,
                "conservative fp32 AdamW estimate; activation term is approximate");
    }
}
