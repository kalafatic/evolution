package eu.kalafatic.evolution.forge.controller.service.gpu;

import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.gpu.trainer.GpuMemoryEstimator;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Workload-specific GPU VRAM estimator for a transformer LM training step (AdamW,
 * fp32). It reuses the authoritative shared GPU runtime formulas:
 * <ul>
 *   <li>canonical parameter count ({@link ForgeAutoConfigurator#countParameters});</li>
 *   <li>persistent weights (4 B), gradients (4 B), AdamW moments (8 B) and decay mask
 *       (4 B) per parameter;</li>
 *   <li>the actual per-sequence forward/backward activation scratch of
 *       {@link GpuMemoryEstimator} for THIS workload's {@code maxSeqLen};</li>
 *   <li>explicit runtime workspace/host-overhead allowance.</li>
 * </ul>
 * The estimate is conservative, includes an observable component breakdown, and is
 * deterministic for identical inputs. An incomplete configuration yields
 * {@code complete=false} and is never silently accepted.
 */
public final class TrainingMemoryEstimator {

    /** Default workspace/runtime allowance (preserved from the previous admission layer). */
    public static final long DEFAULT_WORKSPACE_ALLOWANCE_BYTES = 256L * 1024L * 1024L;

    private final long workspaceAllowanceBytes;

    public TrainingMemoryEstimator() {
        this(DEFAULT_WORKSPACE_ALLOWANCE_BYTES);
    }

    public TrainingMemoryEstimator(long workspaceAllowanceBytes) {
        this.workspaceAllowanceBytes = Math.max(0L, workspaceAllowanceBytes);
    }

    public TrainingMemoryEstimate estimate(TrainingMemoryRequest r) {
        if (r == null || r.vocabSize <= 0 || r.hiddenSize <= 0 || r.layers <= 0
                || r.heads <= 0 || r.dff <= 0 || r.maxSeqLen <= 0 || r.batchSize <= 0) {
            return TrainingMemoryEstimate.failed(
                    "incomplete training configuration (vocab/hidden/layers/heads/dff/seqlen/batch)");
        }

        long params = ForgeAutoConfigurator.countParameters(
                r.vocabSize, r.hiddenSize, r.heads, r.layers, r.dff);
        if (params <= 0) {
            return TrainingMemoryEstimate.failed("non-positive parameter count");
        }

        // Shared GPU runtime activation-scratch model (matching GpuTrainingEngine.Session
        // and GpuMemoryEstimator). It is per-sequence/maxSeqLen, not an ad-hoc batch formula.
        long activationBytes;
        try {
            int paramsForEstimate = (int) Math.min(Integer.MAX_VALUE, params);
            GpuMemoryEstimator.MemoryEstimate shared = GpuMemoryEstimator.estimate(
                    paramsForEstimate, r.vocabSize, r.hiddenSize, r.heads, r.layers, r.dff,
                    r.maxSeqLen, 0L);
            activationBytes = shared.activationBytes;
        } catch (Throwable t) {
            // The shared estimator is a pure-Java calculation; if the GPU bundle class is
            // absent at runtime, fail explicitly rather than fabricating a value.
            return TrainingMemoryEstimate.failed(
                    "shared GPU memory estimator unavailable: " + t.getClass().getSimpleName()
                            + ": " + t.getMessage());
        }

        long weights = params * 4L;          // fp32 weights
        long gradients = params * 4L;        // fp32 gradients
        long optimizer = params * 8L;        // AdamW m + v (fp32)
        long decayMask = params * 4L;        // per-parameter weight-decay mask
        long workspace = workspaceAllowanceBytes;

        Map<String, Long> components = new LinkedHashMap<>();
        components.put("weights", weights);
        components.put("gradients", gradients);
        components.put("optimizer", optimizer);
        components.put("decayMask", decayMask);
        components.put("activations", activationBytes);
        components.put("workspace", workspace);

        long required = weights + gradients + optimizer + decayMask + activationBytes + workspace;
        String note = "workload=" + r.workload
                + "; fp32 AdamW; canonical params=" + params
                + "; activation scratch seqLen=" + r.maxSeqLen
                + "; microBatch=" + r.batchSize + " accumulation=" + r.accumulationSteps
                + "; shared GpuMemoryEstimator activation formula; workspace=" + workspaceAllowanceBytes + "B";
        return new TrainingMemoryEstimate(required, components, 0.85, true, note);
    }
}
