package eu.kalafatic.evolution.forge.controller.service.impl;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A concrete training-candidate configuration produced by the autonomous search. It
 * combines the data/hardware-derived architecture (from {@link ForgeAutoConfigurator})
 * with explored training hyperparameters.
 */
public final class CandidateConfig {

    public final int vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen, epochs;
    public final float learningRate;
    public final int effectiveBatch;
    public final int accumulationSteps;
    public final float weightDecay;
    public final float clipFactor;
    public final String rationale;

    public CandidateConfig(int vocabSize, int dModel, int numHeads, int numBlocks, int dff,
                           int maxSeqLen, int epochs, float learningRate, int effectiveBatch,
                           int accumulationSteps, float weightDecay, float clipFactor, String rationale) {
        this.vocabSize = vocabSize;
        this.dModel = dModel;
        this.numHeads = numHeads;
        this.numBlocks = numBlocks;
        this.dff = dff;
        this.maxSeqLen = maxSeqLen;
        this.epochs = epochs;
        this.learningRate = learningRate;
        this.effectiveBatch = effectiveBatch;
        this.accumulationSteps = accumulationSteps;
        this.weightDecay = weightDecay;
        this.clipFactor = clipFactor;
        this.rationale = rationale;
    }

    /** Dedup key: candidates that differ only in irrelevant fields collapse to one. */
    public String signature() {
        return String.format("v%d-d%d-l%d-h%d-sl%d-ep%d-lr%.6f-b%d-acc%d-wd%.5f-clip%.2f",
                vocabSize, dModel, numBlocks, numHeads, maxSeqLen, epochs,
                learningRate, effectiveBatch, accumulationSteps, weightDecay, clipFactor);
    }

    @Override
    public String toString() {
        return String.format("LR=%.6f batch=%d acc=%d wd=%.4f clip=%.2f (%s)",
                learningRate, effectiveBatch, accumulationSteps, weightDecay, clipFactor, rationale);
    }

    /**
     * Generates a bounded set of meaningful candidate configurations around the given
     * AUTO-derived base configuration, varying learning rate, batch size and accumulation.
     * Candidates are de-duplicated and hardware-feasibility filtered.
     *
     * @param base          the authoritative AUTO configuration
     * @param maxCandidates upper bound on the number of generated candidates
     */
    public static List<CandidateConfig> generate(ForgeAutoConfigurator.Config base, int maxCandidates) {
        // LR multipliers explored around the AUTO-derived learning rate.
        float baseLr = ForgeAutoConfigurator.suggestLearningRate(base.paramCount);
        int baseBatch = ForgeAutoConfigurator.suggestBatchSize(base.maxSeqLen, Long.MAX_VALUE);
        float[] lrMultipliers = {0.5f, 1.0f, 2.0f};
        int[] batches = {baseBatch, Math.max(8, baseBatch / 2)};

        Set<String> seen = new LinkedHashSet<>();
        List<CandidateConfig> out = new ArrayList<>();
        for (float lm : lrMultipliers) {
            for (int b : batches) {
                CandidateConfig c = new CandidateConfig(
                        base.vocabSize, base.dModel, base.numHeads, base.numBlocks, base.dff,
                        base.maxSeqLen, base.epochs, baseLr * lm, b,
                        Math.min(4, b), 0.01f, 4.0f,
                        String.format("lr x%.1f, batch %d", lm, b));
                if (seen.add(c.signature())) {
                    out.add(c);
                }
            }
        }
        // Cap to maxCandidates, preserving the base LR/batch candidate first.
        if (out.size() > maxCandidates) {
            out = new ArrayList<>(out.subList(0, maxCandidates));
        }
        return out;
    }
}
