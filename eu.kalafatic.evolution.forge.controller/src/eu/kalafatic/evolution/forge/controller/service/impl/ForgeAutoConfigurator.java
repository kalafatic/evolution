package eu.kalafatic.evolution.forge.controller.service.impl;

/**
 * ForgeAutoConfigurator — autonomous, data-driven training configuration.
 *
 * <p>Derives the tokenizer vocabulary size, model architecture and training
 * hyperparameters from the measured dataset size and available device memory. There are
 * no fixed model tiers, no mandatory dataset sizes and no manually selected training
 * configurations: the configuration is a pure, deterministic function of
 * {@code (usableTokens, vramBytes)} using documented, monotonic heuristics tuned for
 * small, fixed corpora.</p>
 *
 * <p>The single guiding principle is <em>data efficiency</em>: the model parameter count
 * is derived from the token count so that every parameter is trained on a meaningful
 * number of tokens (target ~20 tokens/parameter, Chinchilla-informed), instead of
 * assuming a fixed architecture that may be orders of magnitude too large for the data.
 * All dimensions are internally consistent (head dimension divides {@code dModel},
 * {@code dff = 4·dModel}).</p>
 */
public final class ForgeAutoConfigurator {

    /** Standard attention head width. */
    private static final int HEAD_DIM = 64;
    private static final int MIN_VOCAB = 1024;
    private static final int MAX_VOCAB = 8192;
    private static final long MIN_PARAMS = 600_000L;
    private static final long MAX_PARAMS = 200_000_000L;
    private static final int MIN_BLOCKS = 2;
    private static final int MAX_BLOCKS = 32;
    private static final int MIN_DMODEL = 128;
    private static final int MAX_DMODEL = 2048;
    private static final int MIN_SEQLEN = 128;
    private static final int MAX_SEQLEN = 4096;
    /** Target tokens per parameter — the data-efficiency anchor (Chinchilla-informed). */
    private static final long TOKENS_PER_PARAM = 20L;
    private static final int MIN_EPOCHS = 3;
    private static final int MAX_EPOCHS = 20;

    private ForgeAutoConfigurator() {}

    /** Immutable result of autonomous configuration. */
    public static final class Config {
        public final int vocabSize;
        public final int dModel;
        public final int numHeads;
        public final int numBlocks;
        public final int dff;
        public final int maxSeqLen;
        public final int epochs;
        /** AUTO-selected epoch count before an explicit user override, or -1 if not tracked. */
        public final int autoEpochs;
        public final boolean epochOverrideApplied;
        public final String epochOverrideSource;
        public final long paramCount;
        public final float learningRate;
        public final int batchSize;
        public final int accumulationSteps;
        public final String rationale;

        Config(int vocabSize, int dModel, int numHeads, int numBlocks, int dff,
               int maxSeqLen, int epochs, long paramCount, String rationale) {
            this(vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen, epochs,
                    epochs, false, "none", paramCount,
                    suggestLearningRate(paramCount), suggestBatchSize(maxSeqLen, Long.MAX_VALUE), 4, rationale);
        }

        Config(int vocabSize, int dModel, int numHeads, int numBlocks, int dff,
               int maxSeqLen, int epochs, int autoEpochs, boolean epochOverrideApplied,
               String epochOverrideSource, long paramCount, float learningRate,
               int batchSize, int accumulationSteps, String rationale) {
            this.vocabSize = vocabSize;
            this.dModel = dModel;
            this.numHeads = numHeads;
            this.numBlocks = numBlocks;
            this.dff = dff;
            this.maxSeqLen = maxSeqLen;
            this.epochs = epochs;
            this.autoEpochs = autoEpochs;
            this.epochOverrideApplied = epochOverrideApplied;
            this.epochOverrideSource = epochOverrideSource == null ? "none" : epochOverrideSource;
            this.paramCount = paramCount;
            this.learningRate = learningRate;
            this.batchSize = batchSize;
            this.accumulationSteps = accumulationSteps;
            this.rationale = rationale;
        }

        @Override
        public String toString() {
            return String.format("vocab=%d dModel=%d heads=%d blocks=%d dff=%d seqLen=%d epochs=%d params=%d",
                    vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen, epochs, paramCount);
        }

        /**
         * Converts a {@code TrainingConfiguration} (the AUTO sizing authority's output) into
         * this legacy {@link Config} shape so existing downstream consumers can receive the
         * AUTO-selected architecture without change. The configuration identity is preserved
         * in the rationale for provenance.
         */
        /**
         * Returns a copy of this configuration with a different epoch count (used when an
         * explicit user epoch override must be propagated into AUTO candidate generation and
         * final refinement, which otherwise keep the AUTO-derived epoch count).
         */
        public Config withEpochs(int newEpochs) {
            return withEpochOverride(newEpochs, "explicit-user-setting");
        }

        public Config withEpochOverride(int newEpochs, String source) {
            if (newEpochs == this.epochs) {
                return this;
            }
            int originalAuto = this.autoEpochs > 0 ? this.autoEpochs : this.epochs;
            return new Config(vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen, newEpochs,
                    originalAuto, true, source, paramCount, learningRate, batchSize,
                    accumulationSteps, rationale + " [autoEpochs=" + originalAuto
                            + ", userEpochOverride=" + newEpochs + ", source=" + source + "]");
        }

        public static Config fromTrainingConfiguration(
                eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration tc) {
            return new Config(tc.vocabSize, tc.dModel, tc.numHeads, tc.numBlocks, tc.dff,
                    tc.maxSeqLen, tc.epochs, tc.epochs, false, "none", tc.paramCount,
                    tc.learningRate, tc.batchSize, tc.accumulationSteps,
                    tc.rationale + " [cfg=" + tc.configurationId() + "]");
        }

        public org.json.JSONObject toJson() {
            org.json.JSONObject j = new org.json.JSONObject();
            j.put("vocabSize", vocabSize);
            j.put("dModel", dModel);
            j.put("numHeads", numHeads);
            j.put("numBlocks", numBlocks);
            j.put("dff", dff);
            j.put("maxSeqLen", maxSeqLen);
            j.put("epochs", epochs);
            j.put("autoEpochs", autoEpochs);
            j.put("epochOverrideApplied", epochOverrideApplied);
            j.put("epochOverrideSource", epochOverrideSource);
            j.put("paramCount", paramCount);
            j.put("learningRate", (double) learningRate);
            j.put("batchSize", batchSize);
            j.put("accumulationSteps", accumulationSteps);
            j.put("rationale", rationale);
            return j;
        }
    }

    /**
     * Autonomous configuration for the given dataset size and device memory. The result
     * is deterministic and reproducible for identical inputs.
     *
     * @param usableTokens measured/estimated token count of the prepared training corpus
     * @param vramBytes   available accelerator memory (informational; small-data models fit trivially)
     */
    public static Config suggest(long usableTokens, long vramBytes) {
        long tokens = Math.max(1024L, usableTokens);
        int vocab = suggestVocabularySize(tokens);

        // Data efficiency: target ~TOKENS_PER_PARAM tokens per parameter.
        long targetParams = clamp(tokens / TOKENS_PER_PARAM, MIN_PARAMS, MAX_PARAMS);

        // Choose dModel so the embedding+output head (2·V·D) is ≈ 1/3 of the total,
        // leaving ~2/3 for the transformer body. Solve 2·V·D ≈ targetParams / 3.
        int dModel = (int) Math.round(targetParams / (6.0 * vocab));
        dModel = roundUpToMultiple(dModel, HEAD_DIM);
        dModel = clamp(dModel, MIN_DMODEL, MAX_DMODEL);
        int heads = Math.max(1, dModel / HEAD_DIM);

        // Body budget after embedding+head, then derive block count.
        long embedHead = 2L * vocab * dModel;
        long bodyBudget = Math.max(0L, targetParams - embedHead);
        double perBlock = 16.0 * dModel * dModel + 2.0 * dModel;
        int blocks = (int) Math.round(bodyBudget / perBlock);
        blocks = clamp(blocks, MIN_BLOCKS, MAX_BLOCKS);

        int dff = 4 * dModel;
        int seqLen = suggestSeqLen(dModel, vramBytes);
        long params = countParameters(vocab, dModel, heads, blocks, dff);
        int epochs = suggestEpochs(tokens, params);

        float lr = suggestLearningRate(params);
        int batch = suggestBatchSize(seqLen, vramBytes);
        int acc = Math.min(4, Math.max(1, batch));
        String rationale = String.format(
                "tokens=%d vocab=%d targetParams=%d -> dModel=%d heads=%d blocks=%d dff=%d seqLen=%d epochs=%d lr=%.6f batch=%d acc=%d (%.1f tokens/param)",
                tokens, vocab, targetParams, dModel, heads, blocks, dff, seqLen, epochs, lr, batch, acc,
                (double) tokens / params);
        return new Config(vocab, dModel, heads, blocks, dff, seqLen, epochs, epochs,
                false, "none", params, lr, batch, acc, rationale);
    }

    /**
     * Vocabulary size grows sub-linearly with corpus size: {@code ≈ 2.8·√tokens}, rounded
     * up to a multiple of 64. Controlled fixed-token-budget Forge runs on the conversation
     * corpus showed monotonic held-out character/word cross-entropy improvement when
     * raising the vocabulary from 1024 -> 1664 -> 2048 -> 4096 -> 8192 (e.g. NLL/char
     * 2.092 -> 2.028 -> 1.988 -> 1.865 -> 1.785 on the root-disjoint test split). The
     * previous 0.6·√tokens factor left the tokenizer at ~1.6k tokens where half of words
     * were split into multiple tokens; 2.8·√tokens targets ~8k for a ~10M-token corpus
     * while remaining sub-linear and bounded for very large/small corpora.
     */
    public static int suggestVocabularySize(long usableTokens) {
        double sqrt = Math.sqrt(Math.max(1024L, usableTokens));
        int vocab = (int) Math.round(2.8 * sqrt);
        vocab = clamp(vocab, MIN_VOCAB, MAX_VOCAB);
        return roundUpToMultiple(vocab, 64);
    }

    /** Sequence length scales with model width, capped by the device memory budget. */
    private static int suggestSeqLen(int dModel, long vramBytes) {
        int seqLen = dModel * 4;
        seqLen = clamp(seqLen, MIN_SEQLEN, MAX_SEQLEN);
        // A very constrained memory budget forces a shorter sequence (activations scale
        // with seqLen² for attention). Small-data models rarely hit this.
        if (vramBytes > 0 && vramBytes < 1L << 30) { // < 1 GiB
            seqLen = Math.min(seqLen, 256);
        }
        return seqLen;
    }

    /** Epochs chosen so each token is observed enough times without needless memorization. */
    public static int suggestEpochs(long usableTokens, long paramCount) {
        // Aim for ~120M total token exposures. The earlier 30M target gave only 4 epochs
        // on the ~7M-token OASST1 corpus, and the refinement loss was still decreasing at
        // epoch 4 (a clear under-training signal). More exposures on tiny corpora, fewer
        // on large; a dynamic controller should eventually replace this fixed heuristic.
        long exposures = 120_000_000L;
        int epochs = (int) Math.round((double) exposures / Math.max(1024L, usableTokens));
        return clamp(epochs, MIN_EPOCHS, MAX_EPOCHS);
    }

    /**
     * Suggested initial learning rate. Small transformer models converge well at
     * {@code 1e-3}; larger models require a lower rate for stability. This is the starting
     * point of the cosine/warmup schedule and is further reduced adaptively by the dynamic
     * training controller.
     */
    public static float suggestLearningRate(long paramCount) {
        if (paramCount <= 10_000_000L) return 1e-3f;
        if (paramCount <= 100_000_000L) return 5e-4f;
        return 3e-4f;
    }

    /**
     * Suggested effective batch size (micro-batch × accumulation). Shorter sequences leave
     * more VRAM headroom, so the batch scales inversely with sequence length (attention
     * memory is O(seqLen²)). Returns a power-of-two-ish value in [8, 64].
     */
    public static int suggestBatchSize(int seqLen, long vramBytes) {
        int batch;
        if (seqLen <= 256) {
            batch = 64;
        } else if (seqLen <= 512) {
            batch = 32;
        } else if (seqLen <= 1024) {
            batch = 16;
        } else {
            batch = 8;
        }
        // Constrained VRAM (< 4 GiB) forces a smaller batch.
        if (vramBytes > 0 && vramBytes < 4L << 30) {
            batch = Math.min(batch, 8);
        }
        return batch;
    }

    /** Exact parameter count for the produced architecture (matches EvoLlmModel / GpuTrainingEngine). */
    public static long countParameters(int vocabSize, int dModel, int numHeads, int numBlocks, int dff) {
        long v = vocabSize, d = dModel, f = dff;
        long embed = v * d;
        long perBlock = 4L * d * d + 3L * d * f + 2L * d;
        long body = numBlocks * perBlock;
        long head = v * d;
        long norm = d;
        return embed + body + norm + head;
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
    private static long clamp(long v, long lo, long hi) { return Math.max(lo, Math.min(hi, v)); }

    private static int roundUpToMultiple(int v, int multiple) {
        if (multiple <= 0) return v;
        int rem = v % multiple;
        return rem == 0 ? v : v + (multiple - rem);
    }
}
