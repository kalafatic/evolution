package eu.kalafatic.evolution.forge.controller.service.sizing;

import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryEstimate;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryEstimator;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryRequest;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The single authoritative AUTO sizing service. It transforms a measured
 * {@link DatasetProfile} and a {@link HardwareProfile} into a bounded, ranked set of
 * {@link TrainingConfiguration} architecture candidates.
 *
 * <p>Sizing uses the measured {@link DatasetProfile#effectiveTokens} (raw tokens scaled by
 * measured content uniqueness), the measured content diversity and tokenizer fragmentation,
 * and the measured workload/memory derived by the shared admission estimators. Candidates
 * are explored over a wider architecture grid and ranked by closeness to a data-fit
 * parameter target instead of "largest model that still fits". Ranking purely by capacity
 * (minimum tokens/parameter) selected models with more parameters than training tokens on
 * medium corpora; the balanced target prefers a model whose capacity is proportionate to
 * the unique learnable content while still respecting the feasibility band
 * [MIN_TOKENS_PER_PARAM, MAX_TOKENS_PER_PARAM].</p>
 */
public final class AutoSizingService {

    public static final String ALGORITHM_VERSION = "auto-sizing-v4";

    /**
     * Hard feasibility band on effective tokens per parameter. It only rejects absurdly
     * over- or under-parameterized workloads; it is NOT used as the ranking preference.
     */
    private static final double MIN_TOKENS_PER_PARAM = 0.5;
    private static final double MAX_TOKENS_PER_PARAM = 500.0;

    /**
     * Balanced tokens-per-parameter target before diversity/fragmentation adjustment.
     * Calibrated from the controlled Forge runs: small-corpus models around 0.5–2
     * tokens/parameter learned coherent language while models with >1 token/parameter
     * further toward the data limit did not generalize better; at production corpus sizes
     * a 4:1 token/parameter ratio selects proportionate capacity rather than the largest
     * grid entry that barely fits the band.
     */
    private static final double TARGET_TOKENS_PER_PARAMETER = 4.0;

    /**
     * Reference token density of compact English subword encoding (roughly 4 characters per
     * token). Only used to normalize the measured fragmentation factor; the factor is
     * clamped so an inconsistent preliminary character estimate cannot dominate sizing.
     */
    private static final double REFERENCE_TOKEN_FRAGMENTATION = 0.25;

    private static final double MIN_FRAGMENTATION_SCALE = 0.75;
    private static final double MAX_FRAGMENTATION_SCALE = 1.5;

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

        boolean actualSmallVocab = fixedVocabSize > 0 && fixedVocabSize < 1024;
        int vocab = fixedVocabSize > 0
                ? fixedVocabSize
                : ForgeAutoConfigurator.suggestVocabularySize(sizingTokens);
        if (fixedVocabSize <= 0) vocab = Math.max(1024, vocab);

        // A wider, genuinely different architecture search space: vary width (dModel) and
        // depth (blocks) across a broad grid instead of a narrow 4x4 grid. When the caller
        // supplies the ACTUAL compacted tokenizer vocabulary and it is small (<1024), the
        // legacy 1024-vocabulary floor and >=787k minimum grid made every small corpus
        // infeasible, so include genuinely small architectures for that actual-vocabulary
        // case. Otherwise start at dModel=128; if no candidate is feasible (e.g. a small
        // corpus with a large fixed tokenizer vocabulary), a bounded fallback explores
        // dModel 64/32/16 rather than returning nothing.
        int[] dModels = actualSmallVocab
                ? new int[] { 16, 32, 64, 128, 256, 512 }
                : new int[] { 128, 256, 384, 512, 768, 1024 };
        int[] blocksPerD = actualSmallVocab
                ? new int[] { 1, 2, 4, 6 }
                : new int[] { 1, 2, 3, 4, 6, 8 };

        List<TrainingConfiguration> candidates = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        TrainingMemoryEstimator memoryEstimator = new TrainingMemoryEstimator();

        // A GPU-present profile with no positive available VRAM budget cannot admit any
        // workload: return no feasible candidate rather than selecting an unadmitted model.
        if (hw.gpuAvailable && hw.vramBytes <= 0) {
            return candidates;
        }

        // Measured data drivers for the balanced capacity target.
        double diversity = clamp(profile.contentDiversity > 0.0 ? profile.contentDiversity : 1.0,
                0.05, 1.0);
        double fragmentation = profile.tokenFragmentation > 0.0
                ? profile.tokenFragmentation : REFERENCE_TOKEN_FRAGMENTATION;
        double fragmentationScale = clamp(fragmentation / REFERENCE_TOKEN_FRAGMENTATION,
                MIN_FRAGMENTATION_SCALE, MAX_FRAGMENTATION_SCALE);
        // Lower diversity means fewer distinct learnable documents per raw token; target a
        // smaller model (higher tokens/parameter). Higher fragmentation means the same text
        // is split into more, shorter token units, so raw token counts overstate learnable
        // content; also target a smaller model. Both factors use measured profile values.
        double targetTokensPerParam = TARGET_TOKENS_PER_PARAMETER
                * (2.0 - diversity) * fragmentationScale;
        double targetParams = Math.max(1.0, sizingTokens / Math.max(0.25, targetTokensPerParam));
        double avgDocTokens = profile.totalDocuments > 0
                ? (double) profile.rawTokens / (double) profile.totalDocuments : 0.0;

        collectCandidates(profile, hw, sizingTokens, vocab, dModels, blocksPerD,
                targetParams, targetTokensPerParam, diversity, fragmentation, avgDocTokens,
                memoryEstimator, seen, candidates);

        if (candidates.isEmpty() && !actualSmallVocab) {
            // Explicit bounded fallback for small corpora with a large fixed tokenizer
            // vocabulary. Candidate ranking, feasibility and memory checks are unchanged.
            collectCandidates(profile, hw, sizingTokens, vocab, new int[] { 64, 32, 16 },
                    new int[] { 1, 2, 4 }, targetParams, targetTokensPerParam,
                    diversity, fragmentation, avgDocTokens, memoryEstimator, seen, candidates);
        }

        if (candidates.isEmpty()) {
            return candidates;
        }

        final double target = targetParams;
        candidates.sort((a, b) -> {
            int scoreCmp = Double.compare(capacityScore(a.paramCount, target),
                    capacityScore(b.paramCount, target));
            if (scoreCmp != 0) return scoreCmp;
            int paramsCmp = Long.compare(a.paramCount, b.paramCount);
            if (paramsCmp != 0) return paramsCmp;
            return a.configurationId().compareTo(b.configurationId());
        });

        if (candidates.size() > budget) {
            // Keep the best-scoring candidate first, then ensure genuine exploration across
            // widths before filling remaining slots with the next best candidates.
            List<TrainingConfiguration> selected = new ArrayList<>();
            Set<Integer> widths = new HashSet<>();
            for (TrainingConfiguration c : candidates) {
                if (selected.size() >= budget) break;
                if (widths.add(c.dModel)) {
                    selected.add(c);
                }
            }
            for (TrainingConfiguration c : candidates) {
                if (selected.size() >= budget) break;
                if (!selected.contains(c)) {
                    selected.add(c);
                }
            }
            selected.sort((a, b) -> {
                int scoreCmp = Double.compare(capacityScore(a.paramCount, target),
                        capacityScore(b.paramCount, target));
                if (scoreCmp != 0) return scoreCmp;
                int paramsCmp = Long.compare(a.paramCount, b.paramCount);
                if (paramsCmp != 0) return paramsCmp;
                return a.configurationId().compareTo(b.configurationId());
            });
            return selected;
        }
        return candidates;
    }

    private static void collectCandidates(DatasetProfile profile, HardwareProfile hw,
                                          long sizingTokens, int vocab, int[] dModels,
                                          int[] blocksPerD, double targetParams,
                                          double targetTokensPerParam, double diversity,
                                          double fragmentation, double avgDocTokens,
                                          TrainingMemoryEstimator memoryEstimator,
                                          Set<String> seen,
                                          List<TrainingConfiguration> candidates) {
        for (int dModel : dModels) {
            for (int blocks : blocksPerD) {
                int heads = Math.max(1, dModel / 64);
                int dff = 4 * dModel;
                int defaultSeqLen = Math.min(4096, Math.max(128, dModel * 4));
                long params = ForgeAutoConfigurator.countParameters(vocab, dModel, heads, blocks, dff);

                // Data efficiency band: reject wildly over- or under-parameterized designs.
                double tokensPerParam = (double) sizingTokens / Math.max(1, params);
                if (tokensPerParam < MIN_TOKENS_PER_PARAM || tokensPerParam > MAX_TOKENS_PER_PARAM) {
                    continue;
                }

                // Batch is derived from sequence length and the available accelerator budget;
                // accumulation splits the effective batch into memory-bounded micro-batches.
                long memoryForBatch = hw.gpuAvailable && hw.vramBytes > 0 ? hw.vramBytes : 0L;
                int seqLen = defaultSeqLen;
                int batchSize = ForgeAutoConfigurator.suggestBatchSize(seqLen, memoryForBatch);
                int accumulationSteps = Math.min(4, Math.max(1, batchSize));
                TrainingMemoryEstimate memEstimate = memoryEstimator.estimate(new TrainingMemoryRequest(
                        vocab, dModel, blocks, heads, dff, seqLen, batchSize, accumulationSteps,
                        "auto-candidate v" + vocab + "-d" + dModel + "-l" + blocks));
                if (memEstimate == null || !memEstimate.complete) {
                    continue;
                }
                long deviceBytesBase = memEstimate.requiredBytes;
                long deviceBytes = deviceBytesBase
                        + Math.round(deviceBytesBase * GpuAdmissionService.DEFAULT_SAFETY_MARGIN_RATIO);

                // Resource-aware adaptation: if the default sequence length for this width does
                // not fit, reduce maxSeqLen (keeping the dataset-derived architecture/capacity)
                // to the largest sequence length that fits the live budget. Never lower the
                // safety margin or admit an infeasible workload.
                if (hw.gpuAvailable && deviceBytes > hw.vramBytes) {
                    int feasibleSeq = maxFeasibleSeqLen(memoryEstimator, hw, vocab, dModel, heads,
                            blocks, dff, defaultSeqLen);
                    if (feasibleSeq <= 0) {
                        continue;
                    }
                    seqLen = feasibleSeq;
                    batchSize = ForgeAutoConfigurator.suggestBatchSize(seqLen, memoryForBatch);
                    accumulationSteps = Math.min(4, Math.max(1, batchSize));
                    memEstimate = memoryEstimator.estimate(new TrainingMemoryRequest(
                            vocab, dModel, blocks, heads, dff, seqLen, batchSize, accumulationSteps,
                            "auto-candidate v" + vocab + "-d" + dModel + "-l" + blocks +
                                    " seqLenReduced=" + seqLen + "/" + defaultSeqLen));
                    if (memEstimate == null || !memEstimate.complete) {
                        continue;
                    }
                    deviceBytesBase = memEstimate.requiredBytes;
                    deviceBytes = deviceBytesBase
                            + Math.round(deviceBytesBase * GpuAdmissionService.DEFAULT_SAFETY_MARGIN_RATIO);
                    if (deviceBytes > hw.vramBytes) {
                        continue;
                    }
                }
                long heapBytes = eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService
                        .estimateTrainingWorkingSetBytes(params, seqLen, batchSize, blocks, dModel, dff);
                if (hw.ramBytes > 0 && heapBytes > hw.ramBytes) {
                    continue;
                }

                int epochs = ForgeAutoConfigurator.suggestEpochs(sizingTokens, params);
                float lr = ForgeAutoConfigurator.suggestLearningRate(params);
                long workload = sizingTokens * epochs;
                // StreamingTrainingData uses a sliding window with stride seqLen/2, so long
                // documents produce up to ~2x the raw token positions. Use that measured
                // document-length/seqLen overlap for duration admission and rationale.
                double windowOverlap = windowOverlapFactor(avgDocTokens, seqLen);
                double streamingWorkload = workload * windowOverlap;
                double throughput = hw.throughputTokensPerSec > 0 ? hw.throughputTokensPerSec : 2000.0;
                double duration = streamingWorkload / throughput;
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
                        .rationale(String.format(java.util.Locale.ROOT,
                                "effectiveTokens=%d params=%d tokens/param=%.1f batch=%d acc=%d vramBase=%d vramRequiredWithMargin=%d"
                                        + " targetParams=%.0f targetTokensPerParam=%.2f diversity=%.3f fragmentation=%.3f windowOverlap=%.2f capacityScore=%.3f",
                                sizingTokens, params, tokensPerParam, batchSize, accumulationSteps,
                                deviceBytesBase, deviceBytes, targetParams, targetTokensPerParam,
                                diversity, fragmentation, windowOverlap,
                                capacityScore(params, targetParams)))
                        .seed(42)
                        .build());
            }
        }
    }

    /** Absolute log-distance of a candidate's parameter count from the measured target. */
    private static double capacityScore(long paramCount, double targetParams) {
        return Math.abs(Math.log(Math.max(1.0, paramCount) / Math.max(1.0, targetParams)));
    }

    /**
     * Estimated fraction of positions emitted by the production sliding window
     * (stride seqLen/2) for a document of average length {@code avgDocTokens}.
     */
    private static double windowOverlapFactor(double avgDocTokens, int seqLen) {
        if (avgDocTokens <= seqLen || avgDocTokens <= 0.0) {
            return 1.0;
        }
        return Math.min(2.0, 2.0 - (seqLen / (2.0 * avgDocTokens)));
    }

    /**
     * Largest sequence length in [128, defaultSeqLen] whose admission-equivalent memory
     * (base + safety margin) fits {@code hw.vramBytes}, or -1 when even 128 does not fit.
     */
    private static int maxFeasibleSeqLen(TrainingMemoryEstimator estimator, HardwareProfile hw,
                                         int vocab, int dModel, int heads, int blocks, int dff,
                                         int defaultSeqLen) {
        int lo = 128;
        int hi = Math.min(Math.max(128, defaultSeqLen), 4096);
        int best = -1;
        long memoryForBatch = hw.vramBytes;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int batch = ForgeAutoConfigurator.suggestBatchSize(mid, memoryForBatch);
            int acc = Math.min(4, Math.max(1, batch));
            TrainingMemoryEstimate est = estimator.estimate(new TrainingMemoryRequest(
                    vocab, dModel, blocks, heads, dff, mid, batch, acc,
                    "auto-candidate-feasibility v" + vocab + "-d" + dModel + "-l" + blocks));
            if (est == null || !est.complete) {
                hi = mid - 1;
                continue;
            }
            long required = est.requiredBytes
                    + Math.round(est.requiredBytes * GpuAdmissionService.DEFAULT_SAFETY_MARGIN_RATIO);
            if (required <= hw.vramBytes) {
                best = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best;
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
     * Legacy conservative device-memory helper retained for API compatibility. Candidate
     * generation uses the authoritative workload-specific {@link TrainingMemoryEstimator}
     * (which reuses the shared GPU runtime activation-scratch model) instead of this
     * simplified formula.
     */
    public static long estimateDeviceBytes(long paramCount, int seqLen, int batch) {
        long modelAndOptimizer = paramCount * 16L;
        long tokensInFlight = (long) Math.max(1, batch) * Math.max(1, seqLen);
        long activations = tokensInFlight * 256L * 4L * 2L; // conservative per-token × forward/backward
        return modelAndOptimizer + activations;
    }

    private static double clamp(double value, double lo, double hi) {
        return Math.max(lo, Math.min(hi, value));
    }
}
