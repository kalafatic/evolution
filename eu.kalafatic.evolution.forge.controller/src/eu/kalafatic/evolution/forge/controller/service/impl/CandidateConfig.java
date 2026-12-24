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
        int cap = Math.max(1, maxCandidates);
        Set<String> seen = new LinkedHashSet<>();
        List<CandidateConfig> out = new ArrayList<>();

        int baseBatch = base.batchSize > 0 ? base.batchSize
                : ForgeAutoConfigurator.suggestBatchSize(base.maxSeqLen, Long.MAX_VALUE);
        int baseAcc = base.accumulationSteps > 0 ? base.accumulationSteps : Math.min(4, Math.max(1, baseBatch));
        float baseLr = base.learningRate > 0f ? base.learningRate
                : ForgeAutoConfigurator.suggestLearningRate(base.paramCount);

        // First: the base architecture (baseline), preserving the authoritative AUTO
        // learning rate, batch budget and accumulation decision.
        addCandidate(out, seen, base, base.dModel, base.numBlocks, baseLr,
                baseBatch, baseAcc, "baseline " + base.dModel + "/" + base.numBlocks, cap);
        if (out.size() >= cap) return out;

        int wideModel = roundUp(base.dModel * 2, 64);
        // Controlled capacity experiment showed width+2 blocks (d256/l2) generalized
        // best; when AUTO's base config is shallow (e.g. d128/l1 with a large vocabulary)
        // the width axis must not drop back to a 1-block 2x-wide model, so keep at least
        // two blocks for the wider candidate.
        int wideBlocks = Math.max(2, base.numBlocks);
        int narrowModel = base.dModel > 64
                ? Math.max(16, roundDown(base.dModel / 2, 64))
                : Math.max(16, base.dModel / 2);
        int deeper = base.numBlocks + 1;
        int shallower = Math.max(1, base.numBlocks - 1);

        // Round-robin over meaningful axes (width, depth, learning rate) so a small
        // candidate budget still explores genuinely different architectures and schedules.
        // Previously the nested loops filled a 4-candidate cap entirely with base-width
        // variants and never reached the width variant.
        addCandidate(out, seen, base, wideModel, wideBlocks, baseLr,
                baseBatch, baseAcc, "wider dModel=" + wideModel + " blocks=" + wideBlocks, cap);
        addCandidate(out, seen, base, base.dModel, deeper, baseLr,
                baseBatch, baseAcc, "deeper blocks=" + deeper, cap);
        addCandidate(out, seen, base, base.dModel, base.numBlocks, baseLr * 0.5f,
                baseBatch, baseAcc, "lower-lr " + (baseLr * 0.5f), cap);
        addCandidate(out, seen, base, narrowModel, base.numBlocks, baseLr,
                baseBatch, baseAcc, "narrower dModel=" + narrowModel, cap);
        addCandidate(out, seen, base, base.dModel, shallower, baseLr,
                baseBatch, baseAcc, "shallower blocks=" + shallower, cap);
        if (out.size() >= cap) return out;

        // If a caller asks for more candidates, fill from the wider width/depth/LR grid.
        int[] dModels = { base.dModel, narrowModel, wideModel };
        int[] blockVariants = { base.numBlocks, shallower, deeper, base.numBlocks + 2 };
        float[] lrMultipliers = { 1.0f, 0.5f, 0.25f };
        for (int dModel : dModels) {
            int heads = Math.max(1, dModel / 64);
            int dff = 4 * dModel;
            for (int blocks : blockVariants) {
                for (float lm : lrMultipliers) {
                    if (out.size() >= cap) return out;
                    float lr = baseLr * lm;
                    addCandidate(out, seen, base, dModel, blocks, lr,
                            baseBatch, baseAcc,
                            String.format("dModel=%d blocks=%d lr=%.1e", dModel, blocks, lr), cap);
                }
            }
        }
        return out;
    }

    private static void addCandidate(List<CandidateConfig> out, Set<String> seen,
                                     ForgeAutoConfigurator.Config base, int dModel, int blocks,
                                     float lr, int batch, int acc, String rationale, int cap) {
        if (out.size() >= cap || dModel <= 0 || blocks <= 0) return;
        int heads = Math.max(1, dModel / 64);
        int dff = 4 * dModel;
        long params = ForgeAutoConfigurator.countParameters(base.vocabSize, dModel, heads, blocks, dff);
        int lrRounded = Math.round(lr * 1_000_000f);
        String key = base.vocabSize + "|" + dModel + "|" + heads + "|" + blocks + "|" + dff
                + "|" + base.maxSeqLen + "|" + base.epochs + "|" + lrRounded + "|" + batch + "|" + acc;
        if (!seen.add(key)) return;
        // Signature is generated by CandidateConfig itself; use the same fields so search
        // persistence/checkpoint identity remains stable.
        String probe = String.format("v%d-d%d-l%d-h%d-sl%d-ep%d-lr%.6f-b%d-acc%d-wd%.5f-clip%.2f",
                base.vocabSize, dModel, blocks, heads, base.maxSeqLen, base.epochs,
                lr, batch, acc, 0.01f, 1.0f);
        if (out.stream().anyMatch(c -> c.signature().equals(probe))) return;
        out.add(new CandidateConfig(base.vocabSize, dModel, heads, blocks, dff,
                base.maxSeqLen, base.epochs, lr, batch, acc, 0.01f, 1.0f, rationale));
    }

    private static int roundDown(int v, int multiple) {
        if (multiple <= 0) return v;
        int r = v % multiple;
        return Math.max(0, v - r);
    }

    private static int roundUp(int v, int multiple) {
        if (multiple <= 0) return v;
        int rem = v % multiple;
        return rem == 0 ? v : v + (multiple - rem);
    }
}
