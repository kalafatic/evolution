package eu.kalafatic.evolution.controller.tests;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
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
 * Post-hoc evaluation of exported natural-language experiment artifacts.
 *
 * <p>Loads one or more saved artifacts (directories under
 * {@code /home/petr/.evo/experiments/nl}, or the colon-separated list in
 * {@code EVOLUTION_NL_EVAL_DIRS}) and re-applies the SAME evaluation suite used during
 * training: validation/test loss and perplexity, teacher-forced top-1/top-5 overall and by
 * sequence-position bucket, memorisation-versus-generalisation gap, and the contextual
 * fidelity / generation metrics on entity-bearing held-out prompts. This allows models to be
 * re-evaluated with corrected metrics without retraining, and gives every experiment an
 * identical evaluation procedure.</p>
 */
public class NaturalLanguageArtifactEvaluationTest {

    private static int intEnv(String name, int def) {
        String v = System.getenv(name);
        return v == null || v.isEmpty() ? def : Integer.parseInt(v.trim());
    }

    private static List<TrainingSample> windows(SimpleBPETokenizer tok,
                                                List<NaturalLanguageCorpus.Document> docs, int seqLen) {
        List<TrainingSample> out = new ArrayList<>();
        int stride = Math.max(1, seqLen / 2);
        for (NaturalLanguageCorpus.Document d : docs) {
            List<Integer> ids = new ArrayList<>(tok.encode(d.text));
            ids.add(tok.getEosTokenId());
            for (int pos = 0; pos + 1 < ids.size(); pos += stride) {
                int end = Math.min(pos + seqLen, ids.size());
                int len = end - pos;
                if (len < 8) break;
                int[] input = new int[len];
                int[] labels = new int[len];
                boolean[] mask = new boolean[len];
                float[] att = new float[len];
                for (int i = 0; i < len; i++) {
                    input[i] = ids.get(pos + i);
                    labels[i] = (pos + i + 1 < ids.size()) ? ids.get(pos + i + 1) : tok.getEosTokenId();
                    mask[i] = true;
                    att[i] = 1.0f;
                }
                out.add(new TrainingSample(input, labels, mask, att));
            }
        }
        return out;
    }

    private static String generate(EvoLlmModel model, SimpleBPETokenizer tok, String prompt,
                                   int maxTokens, float temperature, int topK, float repeatPenalty) {
        InferenceResult r = new ReferenceEvoInferenceEngine().generate(model,
                InferenceRequest.builder().prompt(prompt).maxTokens(maxTokens)
                        .temperature(temperature).topP(1.0f).topK(topK).repeatPenalty(repeatPenalty).build(),
                tok);
        return r == null || r.getGeneratedText() == null ? "" : r.getGeneratedText().trim();
    }

    /**
     * Accumulates teacher-forced accuracy by token POSITION bucket (0-31, 32-63, 64-127,
     * >=128), which is what "performance by sequence position" requires.
     */
    private static void accumulateByPosition(eu.kalafatic.evolution.forge.math.api.Tensor logits,
                                             TrainingSample s, int[] checked, int[] top1, int[] top5) {
        float[] data = logits.getData();
        int seqLen = s.inputIds.length;
        int vocab = (int) logits.getShape()[1];
        for (int t = 0; t < seqLen; t++) {
            if (!s.lossMask[t]) continue;
            int bucket = t < 32 ? 0 : t < 64 ? 1 : t < 128 ? 2 : 3;
            int target = s.labels[t];
            int row = t * vocab;
            int best = 0;
            for (int v = 1; v < vocab; v++) {
                if (data[row + v] > data[row + best]) best = v;
            }
            checked[bucket]++;
            if (best == target) top1[bucket]++;
            boolean inTop5 = false;
            float cutoff = Float.POSITIVE_INFINITY;
            for (int k = 0; k < 5 && !inTop5; k++) {
                float max = Float.NEGATIVE_INFINITY;
                int maxIdx = -1;
                for (int v = 0; v < vocab; v++) {
                    if (data[row + v] < cutoff && data[row + v] > max) {
                        max = data[row + v];
                        maxIdx = v;
                    }
                }
                if (maxIdx < 0) break;
                if (maxIdx == target) inTop5 = true;
                cutoff = max;
            }
            if (inTop5) top5[bucket]++;
        }
    }

    @Test
    public void evaluateExportedArtifacts() throws Exception {
        Assume.assumeTrue("corpus missing", NaturalLanguageCorpus.available());

        List<Path> dirs = new ArrayList<>();
        String list = System.getenv("EVOLUTION_NL_EVAL_DIRS");
        if (list != null && !list.isBlank()) {
            for (String part : list.split(":")) {
                if (!part.isBlank()) dirs.add(Paths.get(part.trim()));
            }
        } else {
            Path root = Paths.get(System.getProperty("user.home"), ".evo", "experiments", "nl");
            if (Files.isDirectory(root)) {
                try (java.util.stream.Stream<Path> stream = Files.list(root)) {
                    stream.filter(Files::isDirectory).sorted().forEach(dirs::add);
                }
            }
        }
        Assume.assumeTrue("no exported artifacts to evaluate under ~/.evo/experiments/nl", !dirs.isEmpty());

        final int trainDocs = intEnv("EVOLUTION_NL_TRAINDOCS", 6000);
        final int valDocs = intEnv("EVOLUTION_NL_VALDOCS", 200);
        final int testDocs = intEnv("EVOLUTION_NL_TESTDOCS", 200);
        final int seqLen = intEnv("EVOLUTION_NL_SEQLEN", 256);

        NaturalLanguageCorpus.Split split = NaturalLanguageCorpus.load(
                Math.max(trainDocs, Math.max(valDocs, testDocs)), 20260213L);
        List<NaturalLanguageCorpus.Document> train =
                split.train.subList(0, Math.min(trainDocs, split.train.size()));
        List<NaturalLanguageCorpus.Document> val =
                split.validation.subList(0, Math.min(valDocs, split.validation.size()));
        List<NaturalLanguageCorpus.Document> test =
                split.test.subList(0, Math.min(testDocs, split.test.size()));

        for (Path dir : dirs) {
            EvoModelArtifact artifact = EvoModelArtifact.load(dir);
            EvoLlmModel model = artifact.createModel();
            SimpleBPETokenizer tok = new SimpleBPETokenizer();
            tok.setVocabulary(artifact.getTokenizerVocab());
            long params = model.parameters().stream().mapToLong(t -> t.getSize()).sum();

            List<TrainingSample> valSamples = windows(tok, val, seqLen);
            List<TrainingSample> testSamples = windows(tok, test, seqLen);
            List<TrainingSample> trainSamples = windows(tok, train, seqLen);

            // Loss via the production evaluator (mean NLL per valid token).
            eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer evaluator =
                    new eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer(model);
            double valLoss = evaluator.evaluateValidation(valSamples);
            double testLoss = evaluator.evaluateValidation(testSamples);

            int[] bucketChecked = new int[4];
            int[] bucketTop1 = new int[4];
            int[] bucketTop5 = new int[4];
            for (TrainingSample s : valSamples) {
                accumulateByPosition(model.forward(s.inputIds, s.getAttentionMaskAsFloat()), s,
                        bucketChecked, bucketTop1, bucketTop5);
            }
            // memorisation check: accuracy on a bounded sample of TRAINING windows
            int[] memChecked = new int[5];
            int[] memTop1 = new int[5];
            int[] memTop5 = new int[5];
            int memWindows = 0;
            for (TrainingSample s : trainSamples) {
                if (memWindows++ >= 80) break;
                accumulateByPosition(model.forward(s.inputIds, s.getAttentionMaskAsFloat()), s,
                        memChecked, memTop1, memTop5);
            }
            int memCheckedTotal = 0;
            int memTop1Total = 0;
            for (int i = 0; i < 4; i++) {
                memCheckedTotal += memChecked[i];
                memTop1Total += memTop1[i];
            }

            // contextual fidelity + generation metrics on entity-bearing held-out prompts
            int probes = 0, entityGreedy = 0, entitySampled = 0, entityLong = 0;
            int foreignGreedy = 0, foreignSampled = 0;
            double overlap = 0, d3 = 0, coverage = 0;
            int max4 = 0, run = 0, loopOnset = 0;
            List<String> generated = new ArrayList<>();
            for (NaturalLanguageCorpus.Document doc : test) {
                if (probes >= 6) break;
                String prompt = NaturalLanguageExperimentTest.buildPromptWithEntity(doc.text);
                if (prompt == null) continue;
                probes++;
                String g = generate(model, tok, prompt, 120, 0.0f, 0, 1.0f);
                String sm = generate(model, tok, prompt, 120, 0.8f, 50, 1.1f);
                String lg = generate(model, tok, prompt, 200, 0.85f, 50, 1.15f);
                generated.add(g);
                if (NaturalLanguageQualityMetrics.retainsPromptEntity(prompt, g)) entityGreedy++;
                if (NaturalLanguageQualityMetrics.retainsPromptEntity(prompt, sm)) entitySampled++;
                if (NaturalLanguageQualityMetrics.retainsPromptEntity(prompt, lg)) entityLong++;
                if (NaturalLanguageQualityMetrics.introducesForeignName(prompt, g)) foreignGreedy++;
                if (NaturalLanguageQualityMetrics.introducesForeignName(prompt, sm)) foreignSampled++;
                overlap += NaturalLanguageQualityMetrics.promptTopicOverlap(prompt, sm);
                d3 += NaturalLanguageQualityMetrics.distinctN(g, 3);
                coverage += NaturalLanguageQualityMetrics.wordCoverage(tok, g);
                max4 += NaturalLanguageQualityMetrics.maxNgramRepeat(g, 4);
                run += NaturalLanguageQualityMetrics.coherentSentenceRun(g);
                loopOnset += NaturalLanguageQualityMetrics.wordsBeforeLoop(lg, 6);
                if (probes <= 2) {
                    System.out.println("[NL-ARTIFACT] " + dir.getFileName() + " prompt: " + prompt);
                    System.out.println("[NL-ARTIFACT]   greedy : " + g.replace('\n', ' '));
                    System.out.println("[NL-ARTIFACT]   sampled: " + sm.replace('\n', ' '));
                }
            }
            probes = Math.max(1, probes);
            System.out.printf(Locale.ROOT,
                    "[NL-ARTIFACT] %s | params=%d valLoss=%.4f testLoss=%.4f ppl=%.1f "
                            + "memorisationTop1=%.3f entityRet greedy=%d/%d sampled=%d/%d long=%d/%d "
                            + "foreignName=%d/%d,%d/%d promptOverlap=%.3f distinct3=%.3f "
                            + "max4gramRepeat=%.1f coherentRun=%.1f longLoopOnset=%.0f | buckets(top1): "
                            + "<=32=%.3f <=64=%.3f <=128=%.3f >128=%.3f%n",
                    dir.getFileName(), params, valLoss, testLoss, Math.exp(Math.min(50, valLoss)),
                    (double) memTop1Total / Math.max(1, memCheckedTotal),
                    entityGreedy, probes, entitySampled, probes, entityLong, probes,
                    foreignGreedy, probes, foreignSampled, probes,
                    overlap / probes, d3 / probes, (double) max4 / probes, (double) run / probes,
                    (double) loopOnset / probes,
                    (double) bucketTop1[0] / Math.max(1, bucketChecked[0]),
                    (double) bucketTop1[1] / Math.max(1, bucketChecked[1]),
                    (double) bucketTop1[2] / Math.max(1, bucketChecked[2]),
                    (double) bucketTop1[3] / Math.max(1, bucketChecked[3]));

            assertTrue("artifact must produce a finite validation loss", Double.isFinite(valLoss));
        }
    }
}
