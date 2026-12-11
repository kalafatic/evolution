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

    private static final String ALGORITHM_VERSION = "auto-sizing-v1";

    /**
     * Reference tokens-per-parameter for the DEFAULT (pre-experiment) selection. It is a
     * documented, configurable heuristic — a data-sufficient starting point larger than the
     * Chinchilla ~20 ratio (which produced the collapsed 3M-param model) but bounded. The
     * authoritative selection is the quality-driven bounded search (not yet wired), not this
     * formula.
     */
    private static final double TARGET_TOKENS_PER_PARAM = 8.0;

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
        int budget = maxCandidates > 0 ? maxCandidates : 6;
        long sizingTokens = Math.max(1024L, profile.effectiveTokens);

        int vocab = ForgeAutoConfigurator.suggestVocabularySize(sizingTokens);
        vocab = Math.max(1024, vocab);

        // Genuinely different architectures: vary width (dModel) and depth (blocks).
        int[] dModels = { 128, 256, 512, 1024 };
        int[] blocksPerD = { 2, 4, 6, 8 };

        List<TrainingConfiguration> candidates = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (int dModel : dModels) {
            for (int blocks : blocksPerD) {
                if (candidates.size() >= budget * 2) break;
                int heads = Math.max(1, dModel / 64);
                int dff = 4 * dModel;
                int seqLen = Math.min(4096, Math.max(128, dModel * 4));
                long params = ForgeAutoConfigurator.countParameters(vocab, dModel, heads, blocks, dff);

                // Data efficiency band: reject wildly over- or under-parameterized designs.
                double tokensPerParam = (double) sizingTokens / Math.max(1, params);
                if (tokensPerParam < 0.5 || tokensPerParam > 500.0) {
                    continue;
                }

                long deviceBytes = estimateDeviceBytes(params, seqLen, 32);
                long heapBytes = eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService
                        .estimateTrainingWorkingSetBytes(params, seqLen, 32, blocks, dModel, dff);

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
                        .learningRate(lr).batchSize(32).accumulationSteps(4)
                        .weightDecay(0.01f).clipFactor(1.0f).epochs(epochs)
                        .estimatedVramBytes(deviceBytes).estimatedRamBytes(heapBytes)
                        .estimatedWorkloadTokens(workload)
                        .estimatedThroughputTokensPerSec(throughput)
                        .estimatedDurationSeconds(duration)
                        .datasetProfileId(profile.profileId)
                        .hardwareProfileId(hw.toString())
                        .algorithmVersion(ALGORITHM_VERSION)
                        .rationale(String.format("effectiveTokens=%d params=%d tokens/param=%.1f",
                                sizingTokens, params, tokensPerParam))
                        .seed(42)
                        .build());
            }
        }

        // Rank: prefer the candidate whose tokens-per-parameter is closest to the documented
        // reference target (a data-sufficient middle ground — neither the largest model nor the
        // collapsed-tiny one). The quality-driven bounded search is the authoritative selector.
        candidates.sort((a, b) -> {
            double ta = (double) a.estimatedWorkloadTokens / Math.max(1, a.paramCount);
            double tb = (double) b.estimatedWorkloadTokens / Math.max(1, b.paramCount);
            return Double.compare(Math.abs(ta - TARGET_TOKENS_PER_PARAM), Math.abs(tb - TARGET_TOKENS_PER_PARAM));
        });

        if (candidates.size() > budget) {
            candidates = new ArrayList<>(candidates.subList(0, budget));
        }
        return candidates;
    }

    /** Selects the top-ranked feasible candidate, or {@code null} when none is feasible. */
    public static TrainingConfiguration selectBest(DatasetProfile profile, HardwareProfile hw) {
        List<TrainingConfiguration> candidates = generateCandidates(profile, hw, 6);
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
