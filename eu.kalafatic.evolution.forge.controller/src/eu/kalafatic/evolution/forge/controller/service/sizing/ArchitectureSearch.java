package eu.kalafatic.evolution.forge.controller.service.sizing;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.UnigramBaseline;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded, deterministic architecture search over {@link TrainingConfiguration} candidates
 * using the existing verified training engine. Each admitted candidate is trained for a
 * small budget, evaluated on a fixed validation partition, and run through the production
 * native inference path to produce real generated text, which is scored by
 * {@link ModelQualityEvaluator}. Selection follows explicit promotion rules: degenerate
 * output is always rejected, and the baseline is retained unless a candidate demonstrates a
 * reliable advantage.
 *
 * <p>This is the evidence layer above the heuristic size calculator: it does not assume a
 * larger or lower-loss model is better.</p>
 */
public final class ArchitectureSearch {

    private ArchitectureSearch() {}

    /** Immutable experiment budget. */
    public static final class Budget {
        public final int maxCandidates;
        public final int maxEpochs;
        public final int maxGenTokens;
        public final long seed;

        public Budget(int maxCandidates, int maxEpochs, int maxGenTokens, long seed) {
            this.maxCandidates = maxCandidates;
            this.maxEpochs = maxEpochs;
            this.maxGenTokens = maxGenTokens;
            this.seed = seed;
        }
    }

    /** Per-candidate measured outcome. */
    public static final class CandidateOutcome {
        public final String configId;
        public final TrainingConfiguration config;
        public final double trainLoss;
        public final double valLoss;
        public final ModelQualityEvaluator.GenerationMetrics generation;
        public final String generatedText;
        public final ModelQualityEvaluator.QualityVerdict numericalVerdict;
        public final ModelQualityEvaluator.QualityVerdict overallVerdict;
        public final long durationMs;
        public final boolean trained;

        CandidateOutcome(String configId, TrainingConfiguration config, double trainLoss, double valLoss,
                         ModelQualityEvaluator.GenerationMetrics generation, String generatedText,
                         ModelQualityEvaluator.QualityVerdict numericalVerdict,
                         ModelQualityEvaluator.QualityVerdict overallVerdict, long durationMs, boolean trained) {
            this.configId = configId;
            this.config = config;
            this.trainLoss = trainLoss;
            this.valLoss = valLoss;
            this.generation = generation;
            this.generatedText = generatedText;
            this.numericalVerdict = numericalVerdict;
            this.overallVerdict = overallVerdict;
            this.durationMs = durationMs;
            this.trained = trained;
        }
    }

    /** Search result with an explicit selection decision. */
    public static final class SearchResult {
        public final String searchId;
        public final String baselineConfigId;
        public final String selectedConfigId;
        public final boolean retainedBaseline;
        public final String rationale;
        public final List<CandidateOutcome> outcomes;
        public final double unigramBaseline;
        public final double uniformBaseline;

        SearchResult(String searchId, String baselineConfigId, String selectedConfigId,
                     boolean retainedBaseline, String rationale, List<CandidateOutcome> outcomes,
                     double unigramBaseline, double uniformBaseline) {
            this.searchId = searchId;
            this.baselineConfigId = baselineConfigId;
            this.selectedConfigId = selectedConfigId;
            this.retainedBaseline = retainedBaseline;
            this.rationale = rationale;
            this.outcomes = outcomes;
            this.unigramBaseline = unigramBaseline;
            this.uniformBaseline = uniformBaseline;
        }
    }

    private static int verdictRank(ModelQualityEvaluator.QualityVerdict v) {
        switch (v) {
            case GOOD: return 4;
            case ACCEPTABLE: return 3;
            case WEAK: return 2;
            case REJECTED: default: return 0;
        }
    }

    /**
     * Trains and evaluates the given candidates (bounded), then selects a winner.
     *
     * @param candidates  ranked candidates from {@link AutoSizingService}; the first is the baseline
     * @param tokenizer   the tokenizer shared by all candidates (vocabulary is a shared search dimension)
     * @param train       fixed training samples
     * @param val         fixed validation samples (identical for every candidate)
     * @param prompts     fixed generation prompts (identical for every candidate)
     */
    public static SearchResult search(List<TrainingConfiguration> candidates,
                                      SimpleBPETokenizer tokenizer,
                                      List<TrainingSample> train,
                                      List<TrainingSample> val,
                                      List<String> prompts,
                                      Budget budget) {
        int vocabSize = candidates.isEmpty() ? tokenizer.getVocabSize() : candidates.get(0).vocabSize;
        double uniformBaseline = Math.log(Math.max(2, vocabSize));
        double unigramBaseline = measureUnigramBaseline(train, val, vocabSize);

        List<CandidateOutcome> outcomes = new ArrayList<>();
        int limit = Math.min(candidates.size(), budget.maxCandidates);
        for (int i = 0; i < limit; i++) {
            TrainingConfiguration cfg = candidates.get(i);
            outcomes.add(trainAndEvaluate(cfg, tokenizer, train, val, prompts, budget, unigramBaseline, uniformBaseline));
        }

        if (outcomes.isEmpty()) {
            return new SearchResult(searchId(budget), "", "", true, "no candidates evaluated", outcomes,
                    unigramBaseline, uniformBaseline);
        }

        String baselineId = outcomes.get(0).configId;
        CandidateOutcome best = null;
        for (CandidateOutcome o : outcomes) {
            if (o.overallVerdict == ModelQualityEvaluator.QualityVerdict.REJECTED) continue;
            if (best == null) {
                best = o;
                continue;
            }
            int rBest = verdictRank(best.overallVerdict);
            int rO = verdictRank(o.overallVerdict);
            if (rO > rBest || (rO == rBest && o.valLoss < best.valLoss)) {
                best = o;
            }
        }

        if (best == null) {
            // Every candidate failed the quality gate; retain the baseline and report.
            return new SearchResult(searchId(budget), baselineId, baselineId, true,
                    "all candidates rejected (degenerate generation or failed validation)", outcomes,
                    unigramBaseline, uniformBaseline);
        }

        if (best.configId.equals(baselineId)) {
            return new SearchResult(searchId(budget), baselineId, baselineId, true,
                    "baseline retained (no candidate demonstrated an advantage)", outcomes,
                    unigramBaseline, uniformBaseline);
        }

        // A non-baseline candidate won; verify it is a reliable improvement over the baseline.
        CandidateOutcome base = outcomes.get(0);
        boolean betterQuality = verdictRank(best.overallVerdict) > verdictRank(base.overallVerdict);
        boolean lowerLoss = best.valLoss < base.valLoss - 0.05;
        if (betterQuality || lowerLoss) {
            return new SearchResult(searchId(budget), baselineId, best.configId, false,
                    "promoted " + best.configId + " over baseline " + baselineId
                            + " (quality=" + best.overallVerdict + " valLoss=" + String.format("%.4f", best.valLoss)
                            + " vs baseline quality=" + base.overallVerdict + " valLoss=" + String.format("%.4f", base.valLoss) + ")",
                    outcomes, unigramBaseline, uniformBaseline);
        }

        return new SearchResult(searchId(budget), baselineId, baselineId, true,
                "baseline retained (candidate advantage inconclusive)", outcomes, unigramBaseline, uniformBaseline);
    }

    private static CandidateOutcome trainAndEvaluate(TrainingConfiguration cfg, SimpleBPETokenizer tokenizer,
                                                     List<TrainingSample> train, List<TrainingSample> val,
                                                     List<String> prompts, Budget budget,
                                                     double unigramBaseline, double uniformBaseline) {
        long t0 = System.currentTimeMillis();
        EvoLlmModel model = new EvoLlmModel(cfg.vocabSize, cfg.dModel, cfg.numHeads, cfg.numBlocks,
                cfg.dff, cfg.maxSeqLen, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setLearningRate(0.05f);
        trainer.setWarmupSteps(0);
        trainer.setEarlyStoppingEnabled(false);

        double trainLoss = Double.NaN;
        double valLoss = Double.NaN;
        boolean trained = false;
        try {
            trainer.train(train, budget.maxEpochs);
            trained = true;
            List<Double> history = trainer.getLossHistory();
            if (history != null && !history.isEmpty()) trainLoss = history.get(history.size() - 1);
            valLoss = val.isEmpty() ? trainLoss : trainer.evaluateValidation(val);
        } catch (Exception e) {
            trained = false;
        }

        StringBuilder gen = new StringBuilder();
        if (trained) {
            ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
            for (String prompt : prompts) {
                try {
                    InferenceRequest req = InferenceRequest.builder().prompt(prompt)
                            .maxTokens(budget.maxGenTokens).temperature(0.0f)
                            .topP(1.0f).topK(0).repeatPenalty(1.0f).build();
                    InferenceResult r = engine.generate(model, req, tokenizer);
                    if (r != null && r.getGeneratedText() != null) gen.append(r.getGeneratedText()).append(' ');
                } catch (Exception ignored) {
                    // generation must not abort the search
                }
            }
        }

        ModelQualityEvaluator.GenerationMetrics gm = ModelQualityEvaluator.evaluateGeneration(gen.toString());
        ModelQualityEvaluator.QualityVerdict numerical =
                ModelQualityEvaluator.numericalVerdict(valLoss, trainLoss, unigramBaseline, uniformBaseline);
        ModelQualityEvaluator.QualityVerdict overall =
                ModelQualityEvaluator.overallVerdict(valLoss, trainLoss, unigramBaseline, uniformBaseline, gm);

        return new CandidateOutcome(cfg.configurationId(), cfg, trainLoss, valLoss, gm, gen.toString().trim(),
                numerical, overall, System.currentTimeMillis() - t0, trained);
    }

    private static double measureUnigramBaseline(List<TrainingSample> train, List<TrainingSample> val, int vocabSize) {
        try {
            int[][] trainSeqIds = new int[train.size()][];
            for (int i = 0; i < train.size(); i++) {
                TrainingSample s = train.get(i);
                trainSeqIds[i] = (s != null && s.inputIds != null) ? s.inputIds : new int[0];
            }
            List<Integer> targets = new ArrayList<>();
            for (TrainingSample s : val) {
                if (s == null || s.labels == null) continue;
                for (int i = 0; i < s.labels.length; i++) {
                    if (s.lossMask == null || i >= s.lossMask.length || s.lossMask[i]) targets.add(s.labels[i]);
                }
            }
            if (targets.isEmpty()) return Double.NaN;
            int[] t = new int[targets.size()];
            for (int i = 0; i < t.length; i++) t[i] = targets.get(i);
            return UnigramBaseline.evaluate(trainSeqIds, t, vocabSize);
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    private static String searchId(Budget budget) {
        return "search-" + Long.toHexString(budget.seed * 31 + budget.maxEpochs * 131 + budget.maxCandidates * 17);
    }
}
