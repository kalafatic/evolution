package eu.kalafatic.evolution.forge.controller.service.gpu;

import eu.kalafatic.evolution.forge.controller.api.ForgeJob;

/**
 * The concrete training configuration used to estimate GPU memory requirements. Pure data;
 * callers construct it from {@link ForgeJob.ModelConfig} and {@link ForgeJob.TrainingConfig}.
 */
public final class TrainingMemoryRequest {
    public final int vocabSize;
    public final int hiddenSize;
    public final int layers;
    public final int heads;
    public final int dff;
    public final int maxSeqLen;
    public final int batchSize;
    public final int accumulationSteps;

    public TrainingMemoryRequest(int vocabSize, int hiddenSize, int layers, int heads,
                                 int dff, int maxSeqLen, int batchSize, int accumulationSteps) {
        this.vocabSize = vocabSize;
        this.hiddenSize = hiddenSize;
        this.layers = layers;
        this.heads = heads;
        this.dff = dff;
        this.maxSeqLen = maxSeqLen;
        this.batchSize = batchSize;
        this.accumulationSteps = Math.max(1, accumulationSteps);
    }

    public static TrainingMemoryRequest from(ForgeJob.ModelConfig m, ForgeJob.TrainingConfig t) {
        return new TrainingMemoryRequest(
                m != null ? m.getVocabSize() : 0,
                m != null ? m.getHiddenSize() : 0,
                m != null ? m.getLayers() : 0,
                m != null ? m.getHeads() : 0,
                m != null ? m.getDff() : 0,
                m != null ? m.getMaxSeqLen() : 0,
                t != null ? Math.max(1, t.getBatchSize()) : 0,
                t != null ? 1 : 1);
    }
}
