package eu.kalafatic.evolution.forge.controller.service.sizing;

import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The single authoritative AUTO sizing service. It transforms a measured
 * {@link DatasetProfile} and a {@link HardwareProfile} into a bounded, ranked set of
 * {@link TrainingConfiguration} architecture candidates.
 *
 * <p>It deliberately does NOT use {@code tokens/20} or raw byte count as the sole sizing
 * authority. Instead it sizes from {@link DatasetProfile#effectiveTokens} (raw tokens scaled
 * by measured type diversity) and explores several genuinely different architectures
 * (dModel / block count), rejecting any candidate that cannot fit the hardware budget.</p>
 */
public final class AutoSizingService {

    private static final String ALGORITHM_VERSION = "auto-sizing-v3";

    /**
     * Reference single-epoch tokens-per-parameter BAND for candidate ranking. A candidate
     * is only considered when it has at least {@link #MIN_TOKENS_PER_PARAM} tokens per
     * parameter (an absurdly over-parameterised model can never be trained) and at most
     * {@link #MAX_TOKENS_PER_PARAM} (an absurdly under-parameterised model cannot fit the
     * data). Within that band candidates are ranked to prefer MORE capacity (lower
     * tokens/param), so even a small corpus yields a model large enough to actually learn
     * and produce valid text, rather than collapsing onto a sub-functional tiny model.
     */
    private static final double MIN_TOKENS_PER_PARAM = 0.5;
    private static final double MAX_TOKENS_PER_PARAM = 500.0;

    private AutoSizingService() {}

    /**
     * Generates a bounded, deduplicated, resource-feasible, ranked candidate list.
     *
     * @param profile       measured dataset profile
     * @param hw            available hardware
     * @param maxCandidates upper bound (default 6 when &lt;= 0)
     */
    public static List<TrainingConfiguration> generateCandidates(DatasetProfile profile,
                                                                 HardwareProfile hw,
                                                                 int maxCandidates) {
        return generateCandidates(profile, hw, maxCandidates, -1);
    }

    /**
     * Candidate generation with an optional fixed vocabulary. Used when a tokenizer has
     * already been fitted for a provisional vocabulary and the architecture is re-sized
     * from actual tokenizer token counts without silently changing the tokenizer identity.
     */
    public static List<TrainingConfiguration> generateCandidates(DatasetProfile profile,
                                                                 HardwareProfile hw,
                                                                 int maxCandidates,
                                                                 int fixedVocabSize) {
        int budget = maxCandidates > 0 ? maxCandidates : 6;
        long sizingTokens = Math.max(1024L, profile.effectiveTokens);

        int vocab = fixedVocabSize > 0
                ? Math.max(1024, fixedVocabSize)
                : ForgeAutoConfigurator.suggestVocabularySize(sizingTokens);
        vocab = Math.max(1024, vocab);

        // Genuinely different architectures: vary width (dModel) and depth (blocks).
        int[] dModels = { 128, 256, 512, 1024 };
        int[] blocksPerD = { 2, 4, 6, 8 };

        List<TrainingConfiguration> candidates = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (int dModel : dModels) {
            for (int blocks : blocksPerD) {
                int heads = Math.max(1, dModel / 64);
                int dff = 4 * dModel;
                int seqLen = Math.min(4096, Math.max(128, dModel * 4));
                long params = ForgeAutoConfigurator.countParameters(vocab, dModel, heads, blocks, dff);

                // Data efficiency band: reject wildly over- or under-parameterized designs.
                double tokensPerParam = (double) sizingTokens / Math.max(1, params);
                if (tokensPerParam < MIN_TOKENS_PER_PARAM || tokensPerParam > MAX_TOKENS_PER_PARAM) {
                    continue;
                }

                // Batch is derived from sequence length and the available accelerator budget;
                // accumulation splits the effective batch into memory-bounded micro-batches.
                long memoryForBatch = hw.gpuAvailable && hw.vramBytes > 0 ? hw.vramBytes : 0L;
                int batchSize = ForgeAutoConfigurator.suggestBatchSize(seqLen, memoryForBatch);
                int accumulationSteps = Math.min(4, Math.max(1, batchSize));
                long deviceBytes = estimateDeviceBytes(params, seqLen, batchSize);
                long heapBytes = eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService
                        .estimateTrainingWorkingSetBytes(params, seqLen, batchSize, blocks, dModel, dff);

                // Resource feasibility: reject candidates that exceed the budget.
                if (hw.gpuAvailable && hw.vramBytes > 0 && deviceBytes > hw.vramBytes) {
                    continue;
                }
                if (hw.ramBytes > 0 && heapBytes > hw.ramBytes) {
                    continue;
                }

                int epochs = ForgeAutoConfigurator.suggestEpochs(sizingTokens, params);
                float lr = ForgeAutoConfigurator.suggestLearningRate(params);
                long workload = sizingTokens * epochs;
                double throughput = hw.throughputTokensPerSec > 0 ? hw.throughputTokensPerSec : 2000.0;
                double duration = workload / throughput;
                if (hw.timeBudgetSeconds > 0 && duration > hw.timeBudgetSeconds) {
                    continue; // exceeds the explicit time budget
                }

                String id = "v" + vocab + "-d" + dModel + "-l" + blocks;
                if (!seen.add(id)) continue;

                candidates.add(TrainingConfiguration.builder()
                        .vocabSize(vocab).dModel(dModel).numHeads(heads).numBlocks(blocks)
                        .dff(dff).maxSeqLen(seqLen).paramCount(params).precision("F32")
                        .learningRate(lr).batchSize(batchSize).accumulationSteps(accumulationSteps)
                        .weightDecay(0.01f).clipFactor(1.0f).epochs(epochs)
                        .estimatedVramBytes(deviceBytes).estimatedRamBytes(heapBytes)
                        .estimatedWorkloadTokens(workload)
                        .estimatedThroughputTokensPerSec(throughput)
                        .estimatedDurationSeconds(duration)
                        .datasetProfileId(profile.profileId)
                        .hardwareProfileId(hw.toString())
                        .algorithmVersion(ALGORITHM_VERSION)
                        .rationale(String.format("effectiveTokens=%d params=%d tokens/param=%.1f batch=%d acc=%d",
                                sizingTokens, params, tokensPerParam, batchSize, accumulationSteps))
                        .seed(42)
                        .build());
            }
        }

        // Rank by capacity, not by a fixed tokens/parameter anchor. Within the feasible
        // band the LARGER model (lower tokens/parameter) is ranked first, because it has
        // the capacity to actually fit/learn the corpus and produce valid text. The final
        // candidate search still validates quality by measured loss; sizing must not
        // pre-collapse a small corpus onto a sub-functional tiny architecture.
        candidates.sort((a, b) -> {
            double ta = (double) sizingTokens / Math.max(1, a.paramCount);
            double tb = (double) sizingTokens / Math.max(1, b.paramCount);
            int cmp = Double.compare(ta, tb);
            if (cmp != 0) return cmp;
            int byId = a.configurationId().compareTo(b.configurationId());
            return byId;
        });

        if (candidates.size() > budget) {
            candidates = new ArrayList<>(candidates.subList(0, budget));
        }
        return candidates;
    }

    /** Selects the top-ranked feasible candidate, or {@code null} when none is feasible. */
    public static TrainingConfiguration selectBest(DatasetProfile profile, HardwareProfile hw) {
        return selectBest(profile, hw, -1);
    }

    public static TrainingConfiguration selectBest(DatasetProfile profile, HardwareProfile hw,
                                                   int fixedVocabSize) {
        List<TrainingConfiguration> candidates = generateCandidates(profile, hw, 6, fixedVocabSize);
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    /**
     * Conservative device-memory estimate: weights (4 B) + gradients (4 B) + AdamW moments
     * (8 B) per parameter, plus forward+backward activations for the batch.
     */
    public static long estimateDeviceBytes(long paramCount, int seqLen, int batch) {
        long modelAndOptimizer = paramCount * 16L;
        long tokensInFlight = (long) Math.max(1, batch) * Math.max(1, seqLen);
        long activations = tokensInFlight * 256L * 4L * 2L; // conservative per-token × forward/backward
        return modelAndOptimizer + activations;
    }
}
