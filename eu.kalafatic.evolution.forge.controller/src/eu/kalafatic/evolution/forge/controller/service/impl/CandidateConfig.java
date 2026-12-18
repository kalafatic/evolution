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
     * Generates a bounded set of genuinely different architecture candidates around the
     * AUTO-derived base configuration: it varies embedding dimension (dModel), transformer
     * block count, and learning rate. Candidates are de-duplicated; the first candidate is
     * the base architecture so the search always retains a baseline. Vocabulary, sequence
     * length and epoch count are shared (vocabulary is a shared search dimension; sequence
     * length and epochs are fixed by the AUTO base). Feasibility filtering is performed by
     * the search/admission layer, not here.
     *
     * @param base          the authoritative AUTO configuration
     * @param maxCandidates upper bound on the number of generated candidates
     */
    public static List<CandidateConfig> generate(ForgeAutoConfigurator.Config base, int maxCandidates) {
        // Architecture variants: width (dModel) and depth (blocks). dff = 4*dModel and
        // heads = dModel/64 (head dim 64) keep every candidate mathematically valid.
        int[] dModelVariants = { base.dModel, roundUp(base.dModel * 2, 64) };
        int[] blockVariants = { base.numBlocks, Math.max(1, base.numBlocks - 1), base.numBlocks + 1 };
        float[] lrMultipliers = { 1.0f, 0.5f };

        Set<String> seen = new LinkedHashSet<>();
        List<CandidateConfig> out = new ArrayList<>();

        // First: the base architecture (baseline), preserving the authoritative AUTO
        // learning rate, batch budget and accumulation decision.
        int baseBatch = base.batchSize > 0 ? base.batchSize
                : ForgeAutoConfigurator.suggestBatchSize(base.maxSeqLen, Long.MAX_VALUE);
        int baseAcc = base.accumulationSteps > 0 ? base.accumulationSteps : Math.min(4, Math.max(1, baseBatch));
        float baseLr = base.learningRate > 0f ? base.learningRate
                : ForgeAutoConfigurator.suggestLearningRate(base.paramCount);
        CandidateConfig baseline = new CandidateConfig(
                base.vocabSize, base.dModel, base.numHeads, base.numBlocks, base.dff,
                base.maxSeqLen, base.epochs, baseLr, baseBatch, baseAcc,
                0.01f, 4.0f, "baseline " + base.dModel + "/" + base.numBlocks);
        seen.add(baseline.signature());
        out.add(baseline);

        for (int dModel : dModelVariants) {
            int heads = Math.max(1, dModel / 64);
            int dff = 4 * dModel;
            for (int blocks : blockVariants) {
                for (float lm : lrMultipliers) {
                    if (out.size() >= maxCandidates) break;
                    long params = ForgeAutoConfigurator.countParameters(base.vocabSize, dModel, heads, blocks, dff);
                    float lr = baseLr * lm;
                    CandidateConfig c = new CandidateConfig(
                            base.vocabSize, dModel, heads, blocks, dff,
                            base.maxSeqLen, base.epochs, lr, baseBatch, baseAcc,
                            0.01f, 4.0f,
                            String.format("dModel=%d blocks=%d lr=%.1e", dModel, blocks, lr));
                    if (seen.add(c.signature())) {
                        out.add(c);
                    }
                }
            }
        }
        if (out.size() > maxCandidates) {
            out = new ArrayList<>(out.subList(0, maxCandidates));
        }
        return out;
    }

    private static int roundUp(int v, int multiple) {
        if (multiple <= 0) return v;
        int rem = v % multiple;
        return rem == 0 ? v : v + (multiple - rem);
    }
}
