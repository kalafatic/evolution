package eu.kalafatic.evolution.controller.tests;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * Phase F: Cosmopedia evaluation suite (>=200 independent held-out cases) for the existing
 * exported Cosmopedia artifact.
 *
 * <p>Cases are drawn deterministically from the real validation partition
 * ({@code val_data.jsonl}, never present in training or tokenizer fitting). Each case uses
 * the first 96 tokens of a held-out document as prompt and the immediately following 32
 * tokens as the reference continuation (exact alignment, no off-by-one). The corrected
 * evaluator judges relevance/structure with truncation-aware sentence-boundary handling;
 * contextual metrics (entity/term retention, prompt-topic overlap, repetition, distinct-3)
 * are reported per category with explicit denominators.</p>
 */
public class CosmopediaEvaluationSuiteTest {

    private static final String ARTIFACT =
            "/home/petr/workspace/forge-output/evo-aaa-v4736-e512-l3-h8-14122026-083431.evo";
    private static final String DATASET =
            "/home/petr/workspace/datasets/prepared_a53bcdd3bfcb7be0.evodata";

    private static final int PROMPT_TOKENS = 96;
    private static final int GEN_TOKENS = 32;
    private static final int TARGET_CASES = 200;
    private static final int DOC_STRIDE = 10;

    static final class EvalCase {
        final String category;
        final int[] promptIds;
        final String promptText;
        final String referenceText;

        EvalCase(String category, int[] promptIds, String promptText, String referenceText) {
            this.category = category;
            this.promptIds = promptIds;
            this.promptText = promptText;
            this.referenceText = referenceText;
        }
    }

    private static String categorize(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("$") || lower.contains("\\int") || lower.contains("\\frac")
                || lower.contains("equation") || lower.contains("\\sum") || lower.contains("matrix")
                || lower.contains("integral") || lower.contains("derivative") || lower.contains("polynomial")) {
            return "math";
        }
        if (lower.contains("```") || lower.contains("def ") || lower.contains("function ")
                || lower.contains("import ") || lower.contains("java") || lower.contains("python")
                || lower.contains("variable") || lower.contains("code")) {
            return "code";
        }
        if (lower.contains("step ") || lower.contains("example") || lower.contains("exercise")
                || lower.contains("let's") || lower.contains("today") || lower.contains("hello")
                || lower.contains("welcome")) {
            return "instructional";
        }
        return "general";
    }

    private static List<EvalCase> buildCases(SimpleBPETokenizer tokenizer) throws Exception {
        List<EvalCase> cases = new ArrayList<>();
        int index = 0;
        StreamingNormalizedData valData = new StreamingNormalizedData(new File(DATASET), "val_data.jsonl");
        for (NormalizedSample sample : valData) {
            if (sample == null || sample.getType() != TrainingSampleType.TEXT) {
                continue;
            }
            int docIndex = index++;
            if (docIndex % DOC_STRIDE != 0) {
                continue;
            }
            String text = sample.toFullText();
            if (text == null || text.isBlank()) {
                continue;
            }
            List<Integer> ids = tokenizer.encode(text);
            if (ids.size() < PROMPT_TOKENS + GEN_TOKENS + 8) {
                continue;
            }
            int[] promptIds = new int[PROMPT_TOKENS];
            for (int i = 0; i < PROMPT_TOKENS; i++) {
                promptIds[i] = ids.get(i);
            }
            List<Integer> refIds = new ArrayList<>();
            for (int i = PROMPT_TOKENS; i < PROMPT_TOKENS + GEN_TOKENS; i++) {
                refIds.add(ids.get(i));
            }
            String promptText = tokenizer.decode(java.util.Arrays.stream(promptIds).boxed().toList());
            String referenceText = tokenizer.decode(refIds);
            cases.add(new EvalCase(categorize(text), promptIds, promptText, referenceText));
        }
        return cases;
    }

    @Test
    public void evaluateCosmopediaArtifactOnTwoHundredHeldOutCases() throws Exception {
        File artifactFile = new File(ARTIFACT);
        File datasetFile = new File(DATASET);
        Assume.assumeTrue("artifact missing: " + ARTIFACT, artifactFile.isFile());
        Assume.assumeTrue("dataset missing: " + DATASET, datasetFile.isFile());

        EvoModelArtifact artifact = EvoModelArtifact.load(artifactFile.toPath());
        EvoLlmModel model = artifact.createModel();
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.setVocabulary(artifact.getTokenizerVocab());

        System.out.println("[COSMO-EVAL] artifact=" + artifactFile.getName()
                + " vocab=" + tokenizer.getVocabSize() + " maxSeqLen=" + model.getMaxSeqLen());
        List<EvalCase> allCases = buildCases(tokenizer);
        List<EvalCase> cases = new ArrayList<>(allCases.subList(0, Math.min(TARGET_CASES, allCases.size())));
        System.out.println("[COSMO-EVAL] eligible held-out cases available=" + allCases.size()
                + " evaluated=" + cases.size());
        assertTrue("at least 200 independent held-out cases must be evaluated; got " + cases.size(),
                cases.size() >= TARGET_CASES);

        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();

        // category -> [cases, verified, failed, notVerified, entityRetained, sumOverlap, sumRep]
        java.util.Map<String, double[]> perCat = new java.util.LinkedHashMap<>();
        int verified = 0, failed = 0, notVerified = 0;
        int entityRetained = 0;
        int truncCount = 0, eosCount = 0, otherTerm = 0;
        double sumTopicOverlap = 0.0, sumDistinct3 = 0.0, sumRep = 0.0;
        List<String> sampleVerified = new ArrayList<>();
        List<String> sampleFailed = new ArrayList<>();
        List<String> terminations = new ArrayList<>();

        for (EvalCase c : cases) {
            InferenceResult r = engine.generate(model,
                    InferenceRequest.builder().inputIds(c.promptIds).maxTokens(GEN_TOKENS)
                            .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(),
                    tokenizer);
            boolean eligible = r != null && r.isSemanticEvidenceEligible();
            if (!eligible) {
                otherTerm++;
                terminations.add(r == null ? "null" : r.getTerminationReason().name());
                continue;
            }
            if (r.isTruncation()) {
                truncCount++;
            } else if (r.getTerminationReason() == InferenceResult.TerminationReason.EOS_REACHED) {
                eosCount++;
            }
            terminations.add(r.getTerminationReason().name());
            String generated = r.getGeneratedText() == null ? "" : r.getGeneratedText().trim();
            boolean truncated = r.isTruncation();
            SemanticQualityEvaluator.Report rep =
                    SemanticQualityEvaluator.evaluate(generated, c.referenceText, truncated);
            boolean retainedEntity = NaturalLanguageQualityMetrics.retainsPromptEntity(c.promptText, generated);
            double promptOverlap = NaturalLanguageQualityMetrics.promptTopicOverlap(c.promptText, generated);
            double distinct3 = NaturalLanguageQualityMetrics.distinctN(generated, 3);
            if (retainedEntity) entityRetained++;
            sumTopicOverlap += promptOverlap;
            sumDistinct3 += distinct3;
            sumRep += rep.repetitionRatio;

            double[] cat = perCat.computeIfAbsent(c.category, k -> new double[8]);
            cat[0]++;
            if (rep.status == SemanticQualityEvaluator.Status.VERIFIED) {
                verified++;
                cat[1]++;
                if (sampleVerified.size() < 5) {
                    sampleVerified.add("[" + c.category + "] prompt=" + preview(c.promptText)
                            + " || generated=" + generated.replace('\n', ' '));
                }
            } else if (rep.status == SemanticQualityEvaluator.Status.FAILED) {
                failed++;
                cat[2]++;
                if (sampleFailed.size() < 6) {
                    sampleFailed.add("[" + c.category + "] prompt=" + preview(c.promptText)
                            + " || generated=" + generated.replace('\n', ' ')
                            + " || reference=" + c.referenceText.replace('\n', ' ')
                            + " || reasons=" + rep.reasons);
                }
            } else {
                notVerified++;
                cat[3]++;
            }
            if (retainedEntity) cat[4]++;
            cat[5] += promptOverlap;
            cat[6] += distinct3;
            cat[7] += rep.repetitionRatio;
        }

        int evaluated = verified + failed + notVerified;
        // Untrained baseline on a bounded subset of the same cases (comparison only).
        EvoLlmModel untrained = new EvoLlmModel(tokenizer.getVocabSize(), artifact.getEmbeddingSize(),
                artifact.getHeads(), artifact.getLayers(), artifact.getDff(), artifact.getMaxSeqLen(), "rope");
        int baselineN = Math.min(40, cases.size());
        int baseVerified = 0, baseFailed = 0, baseRetained = 0;
        for (int i = 0; i < baselineN; i++) {
            EvalCase c = cases.get(i);
            InferenceResult r = engine.generate(untrained,
                    InferenceRequest.builder().inputIds(c.promptIds).maxTokens(GEN_TOKENS)
                            .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(),
                    tokenizer);
            if (r == null || !r.isSemanticEvidenceEligible()) {
                continue;
            }
            SemanticQualityEvaluator.Report rep =
                    SemanticQualityEvaluator.evaluate(r.getGeneratedText().trim(), c.referenceText, r.isTruncation());
            if (rep.status == SemanticQualityEvaluator.Status.VERIFIED) baseVerified++;
            if (rep.status == SemanticQualityEvaluator.Status.FAILED) baseFailed++;
            if (NaturalLanguageQualityMetrics.retainsPromptEntity(c.promptText, r.getGeneratedText())) {
                baseRetained++;
            }
        }

        System.out.println("[COSMO-EVAL] totals: evaluated=" + evaluated + " verified=" + verified
                + " (" + pct(verified, evaluated) + ") failed=" + failed + " (" + pct(failed, evaluated)
                + ") notVerified=" + notVerified);
        System.out.printf(Locale.ROOT,
                "[COSMO-EVAL] context: entityRetained=%d/%d (%.1f%%) promptTopicOverlap=%.3f "
                        + "distinct3=%.3f meanRepetition=%.3f%n",
                entityRetained, evaluated, 100.0 * entityRetained / Math.max(1, evaluated),
                sumTopicOverlap / Math.max(1, evaluated), sumDistinct3 / Math.max(1, evaluated),
                sumRep / Math.max(1, evaluated));
        System.out.println("[COSMO-EVAL] terminations: truncated=" + truncCount + " eos=" + eosCount
                + " other/ineligible=" + otherTerm);
        for (java.util.Map.Entry<String, double[]> e : perCat.entrySet()) {
            double[] c = e.getValue();
            System.out.printf(Locale.ROOT,
                    "[COSMO-EVAL] category=%s cases=%.0f verified=%.0f/%.0f (%.1f%%) failed=%.0f "
                            + "notVerified=%.0f entityRetained=%.0f/%.0f (%.1f%%) promptOverlap=%.3f "
                            + "distinct3=%.3f repetition=%.3f%n",
                    e.getKey(), c[0], c[1], c[0], 100.0 * c[1] / Math.max(1, c[0]), c[2], c[3],
                    c[4], c[0], 100.0 * c[4] / Math.max(1, c[0]),
                    c[5] / Math.max(1, c[0]), c[6] / Math.max(1, c[0]), c[7] / Math.max(1, c[0]));
        }
        System.out.println("[COSMO-EVAL] untrained baseline (n=" + baselineN + "): verified="
                + baseVerified + " failed=" + baseFailed + " entityRetained=" + baseRetained);
        System.out.println("[COSMO-EVAL] sample VERIFIED cases:");
        for (String s : sampleVerified) {
            System.out.println("[COSMO-EVAL]   " + s);
        }
        System.out.println("[COSMO-EVAL] sample FAILED cases:");
        for (String s : sampleFailed) {
            System.out.println("[COSMO-EVAL]   " + s);
        }
    }

    private static String preview(String text) {
        String flat = text.replace('\n', ' ').trim();
        return flat.length() > 140 ? flat.substring(0, 140) + "..." : flat;
    }

    private static String pct(int a, int b) {
        return String.format(Locale.ROOT, "%.1f%%", 100.0 * a / Math.max(1, b));
    }
}
