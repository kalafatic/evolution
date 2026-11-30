package eu.kalafatic.evolution.forge.controller.diagnostics;

/**
 * Estimates the Java-heap memory required by the CPU trainer ({@code EvoLlmTrainer}) for a
 * model configuration. The CPU trainer stores parameters, per-parameter gradients and the
 * AdamW first/second moments as {@code float[]} arrays in the JVM heap, plus per-sequence
 * forward/backward activations.
 *
 * <p>The estimate is a conservative upper bound used for a preflight check against the JVM
 * maximum heap (with a safety margin reserved for the OS and other JVM objects). It never
 * silently shrinks model dimensions — if the model does not fit, that is reported, not
 * worked around by changing the architecture.</p>
 */
public final class CpuMemoryEstimator {

    /** Fraction of the JVM heap reserved as a safety margin (never consume 100%). */
    public static final double SAFETY_MARGIN_FRACTION = 0.20;

    public static final class MemoryEstimate {
        public final long paramBytes;
        public final long gradBytes;
        public final long momentBytes;
        public final long activationBytes;
        public final long totalBytes;
        public final long availableBytes;
        public final long usableBytes;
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
    }

    private CpuMemoryEstimator() {}

    /**
     * @param totalParams       model parameter count
     * @param dModel            embedding dimension
     * @param numHeads          attention heads
     * @param numBlocks         transformer blocks
     * @param dff               feed-forward dimension
     * @param sequenceLength    training sequence length
     * @param availableHeapBytes available JVM heap (e.g. {@code Runtime.maxMemory()})
     */
    public static MemoryEstimate estimate(int totalParams, int vocabSize, int dModel, int numHeads,
                                          int numBlocks, int dff, int sequenceLength,
                                          long availableHeapBytes) {
        long paramBytes = (long) totalParams * 4L;
        long gradBytes = (long) totalParams * 4L;
        long momentBytes = 2L * (long) totalParams * 4L;

        int T = Math.max(1, sequenceLength);
        int D = dModel;
        int F = dff;
        int H = numHeads;
        int V = vocabSize;
        // Per-sequence activation scratch: attention Q/K/V + per-head softmax (T*T) + FFN
        // buffers + logits (T*V). Conservative upper bound.
        long perBlockFloats = 4L * (long) T * D + (long) H * T * T + 4L * (long) T * F;
        long activationBytes = ((long) numBlocks * perBlockFloats + (long) T * V) * 4L;

        long totalBytes = paramBytes + gradBytes + momentBytes + activationBytes;
        long usableBytes = (long) (availableHeapBytes * (1.0 - SAFETY_MARGIN_FRACTION));
        boolean fits = totalBytes <= usableBytes;
        long marginBytes = usableBytes - totalBytes;

        return new MemoryEstimate(paramBytes, gradBytes, momentBytes, activationBytes,
                totalBytes, availableHeapBytes, usableBytes, fits, marginBytes);
    }
}
