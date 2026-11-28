package eu.kalafatic.evolution.forge.trainer.api;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;

import java.util.ArrayList;
import java.util.List;

/**
 * Computes the authoritative {@link TrainingWorkloadPlan} for a training phase from the
 * actual training samples and batching configuration.
 *
 * <p>This is the single source of truth for batch/step accounting. Both the orchestrator
 * (workload report) and the trainers (executed step count) must use the same formula so
 * planned and executed counts agree. The trainer additionally reports any optimizer steps
 * it explicitly skips (windows with no valid loss positions) so every planned step is
 * accounted for as executed, skipped, cancelled, or failed.</p>
 */
public final class TrainingWorkloadPlanner {

    private TrainingWorkloadPlanner() {}

    /**
     * Counts the valid (unmasked) loss positions of a sample.
     */
    public static int validTokenCount(TrainingSample sample) {
        if (sample == null || sample.lossMask == null) return 0;
        int n = 0;
        for (boolean m : sample.lossMask) {
            if (m) n++;
        }
        return n;
    }

    /**
     * Builds the plan for one phase. {@code trainingSamples} and {@code validationSamples}
     * must already be separate (the orchestrator is responsible for the split; this planner
     * never performs a secondary split).
     */
    public static TrainingWorkloadPlan plan(List<TrainingSample> trainingSamples,
                                            List<TrainingSample> validationSamples,
                                            int microBatchSize, int accumulationSteps, int epochs) {
        int mb = Math.max(1, microBatchSize);
        int acc = Math.max(1, accumulationSteps);
        int ep = Math.max(0, epochs);

        int total = trainingSamples == null ? 0 : trainingSamples.size();
        int valCount = validationSamples == null ? 0 : validationSamples.size();

        int accepted = 0;
        int rejected = 0;
        long validTokens = 0;
        long tokenPositions = 0;
        int maxSeqLen = 0;
        List<Integer> lengths = new ArrayList<>(total);

        if (trainingSamples != null) {
            for (TrainingSample s : trainingSamples) {
                if (s == null || s.inputIds == null || s.inputIds.length == 0) {
                    rejected++;
                    continue;
                }
                int v = validTokenCount(s);
                if (v <= 0) {
                    rejected++;
                    continue;
                }
                accepted++;
                validTokens += v;
                tokenPositions += s.inputIds.length;
                maxSeqLen = Math.max(maxSeqLen, s.inputIds.length);
                lengths.add(s.inputIds.length);
            }
        }

        int effectiveBatch = mb * acc;
        int batchesPerEpoch = total > 0 ? (total + mb - 1) / mb : 0;
        int stepsPerEpoch = accepted > 0 ? (accepted + effectiveBatch - 1) / effectiveBatch : 0;
        int totalSteps = stepsPerEpoch * ep;

        // Exact padded-token-position accounting: replicate intra-batch length alignment.
        long paddedPositions = 0;
        if (!lengths.isEmpty()) {
            // Sort lengths and group into micro-batches of size mb; padding = maxLen - sum.
            List<Integer> sorted = new ArrayList<>(lengths);
            java.util.Collections.sort(sorted);
            for (int i = 0; i < sorted.size(); i += mb) {
                int end = Math.min(i + mb, sorted.size());
                int batchMax = sorted.get(end - 1);
                int batchSum = 0;
                for (int j = i; j < end; j++) batchSum += sorted.get(j);
                paddedPositions += (long) batchMax * (end - i) - batchSum;
            }
        }

        long totalValidTokens = validTokens * (long) ep;

        return new TrainingWorkloadPlan(total, accepted, rejected, valCount, mb, acc, ep,
                batchesPerEpoch, stepsPerEpoch, totalSteps, validTokens, totalValidTokens,
                tokenPositions, paddedPositions, maxSeqLen);
    }

    /**
     * Convenience overload without a separate validation split (validation handled externally).
     */
    public static TrainingWorkloadPlan plan(List<TrainingSample> trainingSamples,
                                            int microBatchSize, int accumulationSteps, int epochs) {
        return plan(trainingSamples, java.util.Collections.emptyList(), microBatchSize, accumulationSteps, epochs);
    }
}
