package eu.kalafatic.evolution.forge.controller.service.sizing;

import org.json.JSONObject;

/**
 * Immutable, serializable training configuration — the single source of truth for a
 * candidate's architecture, training hyperparameters, resource plan and provenance. It is
 * reproducible: given the same dataset profile id, hardware profile id, algorithm version
 * and seed, the same configuration is produced.
 */
public final class TrainingConfiguration {

    // --- Architecture ---
    public final int vocabSize;
    public final int dModel;
    public final int numHeads;
    public final int numBlocks;
    public final int dff;
    public final int maxSeqLen;
    public final long paramCount;
    public final String precision;

    // --- Training ---
    public final float learningRate;
    public final int batchSize;
    public final int accumulationSteps;
    public final float weightDecay;
    public final float clipFactor;
    public final int epochs;

    // --- Resource plan ---
    public final long estimatedVramBytes;
    public final long estimatedRamBytes;
    public final long estimatedWorkloadTokens;
    public final double estimatedThroughputTokensPerSec;
    public final double estimatedDurationSeconds;

    // --- Provenance ---
    public final String datasetProfileId;
    public final String hardwareProfileId;
    public final String algorithmVersion;
    public final String rationale;
    public final long seed;

    TrainingConfiguration(Builder b) {
        this.vocabSize = b.vocabSize;
        this.dModel = b.dModel;
        this.numHeads = b.numHeads;
        this.numBlocks = b.numBlocks;
        this.dff = b.dff;
        this.maxSeqLen = b.maxSeqLen;
        this.paramCount = b.paramCount;
        this.precision = b.precision;
        this.learningRate = b.learningRate;
        this.batchSize = b.batchSize;
        this.accumulationSteps = b.accumulationSteps;
        this.weightDecay = b.weightDecay;
        this.clipFactor = b.clipFactor;
        this.epochs = b.epochs;
        this.estimatedVramBytes = b.estimatedVramBytes;
        this.estimatedRamBytes = b.estimatedRamBytes;
        this.estimatedWorkloadTokens = b.estimatedWorkloadTokens;
        this.estimatedThroughputTokensPerSec = b.estimatedThroughputTokensPerSec;
        this.estimatedDurationSeconds = b.estimatedDurationSeconds;
        this.datasetProfileId = b.datasetProfileId;
        this.hardwareProfileId = b.hardwareProfileId;
        this.algorithmVersion = b.algorithmVersion;
        this.rationale = b.rationale;
        this.seed = b.seed;
    }

    /** Stable unique identity for a candidate (used for de-duplication and metadata). */
    public String configurationId() {
        return String.format("v%d-d%d-l%d-h%d-sl%d-p%d-seed%d",
                vocabSize, dModel, numBlocks, numHeads, maxSeqLen, paramCount, seed);
    }

    public JSONObject toJson() {
        JSONObject json = new JSONObject();
        json.put("vocabSize", vocabSize);
        json.put("dModel", dModel);
        json.put("numHeads", numHeads);
        json.put("numBlocks", numBlocks);
        json.put("dff", dff);
        json.put("maxSeqLen", maxSeqLen);
        json.put("paramCount", paramCount);
        json.put("precision", precision);
        json.put("learningRate", (double) learningRate);
        json.put("batchSize", batchSize);
        json.put("accumulationSteps", accumulationSteps);
        json.put("weightDecay", (double) weightDecay);
        json.put("clipFactor", (double) clipFactor);
        json.put("epochs", epochs);
        json.put("estimatedVramBytes", estimatedVramBytes);
        json.put("estimatedRamBytes", estimatedRamBytes);
        json.put("estimatedWorkloadTokens", estimatedWorkloadTokens);
        json.put("estimatedThroughputTokensPerSec", estimatedThroughputTokensPerSec);
        json.put("estimatedDurationSeconds", estimatedDurationSeconds);
        json.put("datasetProfileId", datasetProfileId);
        json.put("hardwareProfileId", hardwareProfileId);
        json.put("algorithmVersion", algorithmVersion);
        json.put("rationale", rationale);
        json.put("seed", seed);
        return json;
    }

    public String toJsonString() {
        return toJson().toString();
    }

    @Override
    public String toString() {
        return String.format("vocab=%d dModel=%d heads=%d blocks=%d dff=%d seqLen=%d params=%d lr=%.6f batch=%d acc=%d epochs=%d",
                vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen, paramCount,
                learningRate, batchSize, accumulationSteps, epochs);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        int vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen;
        long paramCount;
        String precision = "F32";
        float learningRate = 1e-3f;
        int batchSize = 32, accumulationSteps = 4;
        float weightDecay = 0.01f, clipFactor = 1.0f;
        int epochs = 3;
        long estimatedVramBytes, estimatedRamBytes, estimatedWorkloadTokens;
        double estimatedThroughputTokensPerSec, estimatedDurationSeconds;
        String datasetProfileId = "", hardwareProfileId = "", algorithmVersion = "v1", rationale = "";
        long seed = 42;

        public Builder vocabSize(int v) { this.vocabSize = v; return this; }
        public Builder dModel(int v) { this.dModel = v; return this; }
        public Builder numHeads(int v) { this.numHeads = v; return this; }
        public Builder numBlocks(int v) { this.numBlocks = v; return this; }
        public Builder dff(int v) { this.dff = v; return this; }
        public Builder maxSeqLen(int v) { this.maxSeqLen = v; return this; }
        public Builder paramCount(long v) { this.paramCount = v; return this; }
        public Builder precision(String v) { this.precision = v; return this; }
        public Builder learningRate(float v) { this.learningRate = v; return this; }
        public Builder batchSize(int v) { this.batchSize = v; return this; }
        public Builder accumulationSteps(int v) { this.accumulationSteps = v; return this; }
        public Builder weightDecay(float v) { this.weightDecay = v; return this; }
        public Builder clipFactor(float v) { this.clipFactor = v; return this; }
        public Builder epochs(int v) { this.epochs = v; return this; }
        public Builder estimatedVramBytes(long v) { this.estimatedVramBytes = v; return this; }
        public Builder estimatedRamBytes(long v) { this.estimatedRamBytes = v; return this; }
        public Builder estimatedWorkloadTokens(long v) { this.estimatedWorkloadTokens = v; return this; }
        public Builder estimatedThroughputTokensPerSec(double v) { this.estimatedThroughputTokensPerSec = v; return this; }
        public Builder estimatedDurationSeconds(double v) { this.estimatedDurationSeconds = v; return this; }
        public Builder datasetProfileId(String v) { this.datasetProfileId = v; return this; }
        public Builder hardwareProfileId(String v) { this.hardwareProfileId = v; return this; }
        public Builder algorithmVersion(String v) { this.algorithmVersion = v; return this; }
        public Builder rationale(String v) { this.rationale = v; return this; }
        public Builder seed(long v) { this.seed = v; return this; }
        public TrainingConfiguration build() { return new TrainingConfiguration(this); }
    }
}
