package eu.kalafatic.evolution.gpu.trainer;

/**
 * Estimates peak GPU memory for a training configuration and performs a preflight check
 * against the currently available VRAM.
 *
 * <p>The estimate accounts for the persistent device buffers (weights, gradients, AdamW
 * first/second moments, weight-decay mask, RoPE tables) plus the peak per-sequence
 * forward/backward activation scratch, matching the actual allocation pattern of
 * {@link GpuTrainingEngine.Session}. It is a conservative upper bound, not an exact
 * measurement; the native calibration benchmark supplies the measured peak when run.</p>
 */
public final class GpuMemoryEstimator {

    /** Fraction of free VRAM reserved as a safety margin (never consume 100%). */
    public static final double SAFETY_MARGIN_FRACTION = 0.10;

    public static final class MemoryEstimate {
        public final long paramBytes;
        public final long gradBytes;
        public final long momentBytes;      // AdamW m + v
        public final long activationBytes;  // peak per-sequence forward/backward scratch
        public final long totalBytes;
        public final long availableBytes;
        public final long usableBytes;      // available - safety margin
        public final boolean fits;
        public final long marginBytes;

        MemoryEstimate(long paramBytes, long gradBytes, long momentBytes, long activationBytes,
                       long totalBytes, long availableBytes, long usableBytes, boolean fits, long marginBytes) {
            this.paramBytes = paramBytes;
            this.gradBytes = gradBytes;
            this.momentBytes = momentBytes;
            this.activationBytes = activationBytes;
            this.totalBytes = totalBytes;
            this.availableBytes = availableBytes;
            this.usableBytes = usableBytes;
            this.fits = fits;
            this.marginBytes = marginBytes;
        }

        @Override
        public String toString() {
            return String.format("MemoryEstimate[params=%d MiB, grad=%d MiB, moments=%d MiB, activations=%d MiB, "
                            + "total=%d MiB, available=%d MiB, fits=%b, margin=%d MiB]",
                    paramBytes / (1024 * 1024), gradBytes / (1024 * 1024), momentBytes / (1024 * 1024),
                    activationBytes / (1024 * 1024), totalBytes / (1024 * 1024), availableBytes / (1024 * 1024),
                    fits, marginBytes / (1024 * 1024));
        }
    }

    private GpuMemoryEstimator() {}

    /**
     * Computes the peak memory estimate for a configuration at a given sequence length.
     * {@code totalParams} is the model parameter count (e.g. {@code engine.getTotalParams()}).
     */
    public static MemoryEstimate estimate(int totalParams, int vocabSize, int dModel, int numHeads,
                                          int numBlocks, int dff, int sequenceLength, long availableBytes) {
        long paramBytes = (long) totalParams * 4L;
        long gradBytes = (long) totalParams * 4L;
        long momentBytes = 2L * (long) totalParams * 4L;
        long decayMaskBytes = (long) totalParams * 4L;

        int T = Math.max(1, sequenceLength);
        int D = dModel;
        int F = dff;
        int H = numHeads;
        int V = vocabSize;

        // Peak per-sequence forward/backward scratch (see GpuTrainingEngine.Session).
        long perBlockFloats = 22L * (long) T * D + 7L * (long) T * F + (long) H * T * T;
        long scratchFloats = (long) numBlocks * perBlockFloats + 2L * (long) T * V + 3L * (long) T * D;
        long activationBytes = scratchFloats * 4L;

        long totalBytes = paramBytes + gradBytes + momentBytes + decayMaskBytes + activationBytes;
        long usableBytes = (long) (availableBytes * (1.0 - SAFETY_MARGIN_FRACTION));
        boolean fits = totalBytes <= usableBytes;
        long marginBytes = usableBytes - totalBytes;

        return new MemoryEstimate(paramBytes, gradBytes, momentBytes, activationBytes,
                totalBytes, availableBytes, usableBytes, fits, marginBytes);
    }

    /**
     * Convenience overload that builds the estimate from a {@link GpuTrainingEngine.Config}
     * and a pre-computed parameter count.
     */
    public static MemoryEstimate estimate(GpuTrainingEngine.Config cfg, int totalParams,
                                          int sequenceLength, long availableBytes) {
        return estimate(totalParams, cfg.vocabSize, cfg.dModel, cfg.numHeads, cfg.numBlocks,
                cfg.dff, sequenceLength, availableBytes);
    }
}
