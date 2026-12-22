package eu.kalafatic.evolution.gpu.adapter;

/**
 * Hardware-independent description of a Forge training request.
 *
 * <p>The adapter uses these values for memory planning, kernel eligibility and
 * capability checks. It never mutates model size, sequence length or data
 * semantics implicitly.</p>
 */
public final class TrainingRequirements {

    private final int vocabSize;
    private final int dModel;
    private final int numHeads;
    private final int numBlocks;
    private final int dff;
    private final int maxSeqLen;
    private final int microBatchSize;
    private final int gradientAccumulationSteps;
    private final int epochs;
    private final boolean useRoPE;
    private final boolean activationCheckpointing;
    private final boolean memoryEfficientAttention;
    private final String precisionPolicy;
    private final long additionalReservationBytes;
    private final long enrReserveBytesOverride;
    private final boolean allowDynamicMicroBatch;
    private final long runtimeOverheadBytes;

    private TrainingRequirements(Builder b) {
        this.vocabSize = b.vocabSize;
        this.dModel = b.dModel;
        this.numHeads = b.numHeads;
        this.numBlocks = b.numBlocks;
        this.dff = b.dff;
        this.maxSeqLen = b.maxSeqLen;
        this.microBatchSize = b.microBatchSize;
        this.gradientAccumulationSteps = b.gradientAccumulationSteps;
        this.epochs = b.epochs;
        this.useRoPE = b.useRoPE;
        this.activationCheckpointing = b.activationCheckpointing;
        this.memoryEfficientAttention = b.memoryEfficientAttention;
        this.precisionPolicy = b.precisionPolicy;
        this.additionalReservationBytes = b.additionalReservationBytes;
        this.enrReserveBytesOverride = b.enrReserveBytesOverride;
        this.allowDynamicMicroBatch = b.allowDynamicMicroBatch;
        this.runtimeOverheadBytes = b.runtimeOverheadBytes;
        validate();
    }

    private void validate() {
        if (vocabSize <= 0 || dModel <= 0 || numHeads <= 0 || numBlocks <= 0 || dff <= 0 || maxSeqLen <= 0) {
            throw new IllegalArgumentException("model and sequence dimensions must be positive");
        }
        if (dModel % numHeads != 0 || (dModel / numHeads) % 2 != 0) {
            throw new IllegalArgumentException("dModel/numHeads must be an even head dimension");
        }
        if (microBatchSize <= 0 || gradientAccumulationSteps <= 0 || epochs <= 0) {
            throw new IllegalArgumentException("microBatch, accumulation and epochs must be positive");
        }
        if (runtimeOverheadBytes < 0 || additionalReservationBytes < 0) {
            throw new IllegalArgumentException("memory reservations must be non-negative");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Parameter count formula matching the existing Forge EvoLlmModel/GpuTrainingEngine layout. */
    public long parameterCount() {
        long emb = (long) vocabSize * dModel;
        long qkv = (long) dModel * dModel;
        long w1 = (long) dModel * dff;
        long w2 = (long) dff * dModel;
        long norm = dModel;
        long head = (long) dModel * vocabSize;
        return emb + (long) numBlocks * (norm + 4L * qkv + norm + 2L * w1 + w2)
                + norm + head;
    }

    public int vocabSize() { return vocabSize; }
    public int dModel() { return dModel; }
    public int numHeads() { return numHeads; }
    public int numBlocks() { return numBlocks; }
    public int dff() { return dff; }
    public int maxSeqLen() { return maxSeqLen; }
    public int microBatchSize() { return microBatchSize; }
    public int gradientAccumulationSteps() { return gradientAccumulationSteps; }
    public int epochs() { return epochs; }
    public boolean useRoPE() { return useRoPE; }
    public boolean activationCheckpointing() { return activationCheckpointing; }
    public boolean memoryEfficientAttention() { return memoryEfficientAttention; }
    public String precisionPolicy() { return precisionPolicy; }
    public long additionalReservationBytes() { return additionalReservationBytes; }
    public long enrReserveBytesOverride() { return enrReserveBytesOverride; }
    public boolean allowDynamicMicroBatch() { return allowDynamicMicroBatch; }
    public long runtimeOverheadBytes() { return runtimeOverheadBytes; }

    public TrainingRequirements withMaxSeqLen(int newMaxSeqLen) {
        return toBuilder().maxSeqLen(newMaxSeqLen).build();
    }

    public TrainingRequirements withMicroBatchSize(int newMicroBatch, int newAccumulation) {
        return toBuilder().microBatchSize(newMicroBatch)
                .gradientAccumulationSteps(newAccumulation).build();
    }

    private Builder toBuilder() {
        Builder b = new Builder();
        b.vocabSize = vocabSize;
        b.dModel = dModel;
        b.numHeads = numHeads;
        b.numBlocks = numBlocks;
        b.dff = dff;
        b.maxSeqLen = maxSeqLen;
        b.microBatchSize = microBatchSize;
        b.gradientAccumulationSteps = gradientAccumulationSteps;
        b.epochs = epochs;
        b.useRoPE = useRoPE;
        b.activationCheckpointing = activationCheckpointing;
        b.memoryEfficientAttention = memoryEfficientAttention;
        b.precisionPolicy = precisionPolicy;
        b.additionalReservationBytes = additionalReservationBytes;
        b.enrReserveBytesOverride = enrReserveBytesOverride;
        b.allowDynamicMicroBatch = allowDynamicMicroBatch;
        b.runtimeOverheadBytes = runtimeOverheadBytes;
        return b;
    }

    public static final class Builder {
        private int vocabSize = 256;
        private int dModel = 64;
        private int numHeads = 4;
        private int numBlocks = 2;
        private int dff = 128;
        private int maxSeqLen = 64;
        private int microBatchSize = 4;
        private int gradientAccumulationSteps = 1;
        private int epochs = 1;
        private boolean useRoPE = true;
        private boolean activationCheckpointing = false;
        private boolean memoryEfficientAttention = false;
        private String precisionPolicy = "auto";
        private long additionalReservationBytes = 0L;
        private long enrReserveBytesOverride = -1L;
        private boolean allowDynamicMicroBatch = false;
        private long runtimeOverheadBytes = 64L * 1024L * 1024L;

        public Builder vocabSize(int v) { this.vocabSize = v; return this; }
        public Builder dModel(int v) { this.dModel = v; return this; }
        public Builder numHeads(int v) { this.numHeads = v; return this; }
        public Builder numBlocks(int v) { this.numBlocks = v; return this; }
        public Builder dff(int v) { this.dff = v; return this; }
        public Builder maxSeqLen(int v) { this.maxSeqLen = v; return this; }
        public Builder microBatchSize(int v) { this.microBatchSize = v; return this; }
        public Builder gradientAccumulationSteps(int v) { this.gradientAccumulationSteps = v; return this; }
        public Builder epochs(int v) { this.epochs = v; return this; }
        public Builder useRoPE(boolean v) { this.useRoPE = v; return this; }
        public Builder activationCheckpointing(boolean v) { this.activationCheckpointing = v; return this; }
        public Builder memoryEfficientAttention(boolean v) { this.memoryEfficientAttention = v; return this; }
        public Builder precisionPolicy(String v) { this.precisionPolicy = v == null ? "auto" : v; return this; }
        public Builder additionalReservationBytes(long v) { this.additionalReservationBytes = v; return this; }
        public Builder enrReserveBytesOverride(long v) { this.enrReserveBytesOverride = v; return this; }
        public Builder allowDynamicMicroBatch(boolean v) { this.allowDynamicMicroBatch = v; return this; }
        public Builder runtimeOverheadBytes(long v) { this.runtimeOverheadBytes = v; return this; }

        public TrainingRequirements build() {
            return new TrainingRequirements(this);
        }
    }
}
