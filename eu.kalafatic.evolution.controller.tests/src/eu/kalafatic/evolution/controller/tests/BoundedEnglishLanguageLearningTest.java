package eu.kalafatic.evolution.controller.tests;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.model.llm.UnigramBaseline;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Bounded English language-learning acceptance.
 *
 * <p>Rationale for this benchmark: the earlier natural-prose experiment trained on only
 * ~24 KB of text (48 documents), which is far below what any model needs to learn English
 * syntax; it memorised fragments and produced word salad on unseen prompts. This benchmark
 * uses an explicit English micro-grammar with a closed vocabulary, large enough to learn word
 * order/agreement and factual associations, and structured so that evaluation measures
 * <b>linguistic structure</b> rather than similarity to one reference string:</p>
 *
 * <ul>
 *   <li><b>Fact completion</b>: 8 learned agent-verb→object associations (e.g. "the cat likes"
 *       → "milk"), prompted from the trained prefix.</li>
 *   <li><b>Held-out completion</b>: sentences never seen during training, truncated before
 *       their final two tokens; the generated continuation must produce a grammatical
 *       sentence (validated by {@link SyntheticEnglishGrammar}).</li>
 *   <li><b>Untrained baseline</b>: the identical prompts/checks with a randomly initialised
 *       model must be clearly worse.</li>
 *   <li><b>Export parity</b>: the saved-and-reloaded artifact must reproduce the greedy text.</li>
 * </ul>
 *
 * <p>Thresholds are fixed in advance (75 % fact completion, 70 % grammatical held-out
 * completion, a ≥0.30 absolute margin over the untrained model) and are not tuned to results.</p>
 */
public class BoundedEnglishLanguageLearningTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final int SEQ_LEN = 64;
    private static final int MICRO_BATCH = 32;
    private static final int EPOCHS = 8;
    private static final float LR = 3e-3f;
    private static final int VOCAB = 1200;

    private static final double MIN_FACT_COMPLETION_RATE = 0.75;
    private static final double MIN_GRAMMATICAL_RATE = 0.70;
    private static final double MIN_GRAMMATICAL_MARGIN = 0.30;

    private static List<TrainingSample> windows(List<Integer> ids) {
        List<TrainingSample> out = new ArrayList<>();
        int stride = SEQ_LEN / 2;
        for (int pos = 0; pos + 1 < ids.size(); pos += stride) {
            int end = Math.min(pos + SEQ_LEN, ids.size());
            int len = end - pos;
            if (len < 2) break;
            int[] input = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                input[i] = ids.get(pos + i);
                labels[i] = (pos + i + 1 < ids.size()) ? ids.get(pos + i + 1) : 2;
                mask[i] = true;
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(input, labels, mask, att));
        }
        return out;
    }

    private static List<TrainingSample> encodeSentences(SimpleBPETokenizer tok, List<SyntheticEnglishCorpus.Sentence> sentences) {
        List<TrainingSample> out = new ArrayList<>();
        for (SyntheticEnglishCorpus.Sentence s : sentences) {
            List<Integer> ids = new ArrayList<>(tok.encode(s.text));
            ids.add(tok.getEosTokenId());
            out.addAll(windows(ids));
        }
        return out;
    }

    private static String greedy(EvoLlmModel model, SimpleBPETokenizer tok, String prompt, int maxTokens) {
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        InferenceResult r = engine.generate(model,
                InferenceRequest.builder().prompt(prompt).maxTokens(maxTokens)
                        .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(),
                tok);
        return r == null ? "" : r.getGeneratedText();
    }

    /** Truncates a generated continuation at its first sentence terminator. */
    private static String upToTerminator(String text) {
        String[] parts = text.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            sb.append(p).append(' ');
            if (p.endsWith(".")) break;
        }
        return sb.toString().trim();
    }

    private static int factMatches(EvoLlmModel model, SimpleBPETokenizer tok, boolean verbose) {
        int matches = 0;
        for (Map.Entry<String, String[]> fact : SyntheticEnglishCorpus.FACTS.entrySet()) {
            String[] parts = fact.getKey().split("\\|");
            String prompt = "the " + parts[0] + " " + parts[1];
            String generated = greedy(model, tok, prompt, 4);
            String first = generated.trim().isEmpty() ? "" : generated.trim().split("\\s+")[0];
            boolean ok = first.equals(fact.getValue()[0]);
            if (ok) {
                matches++;
            }
            if (verbose) {
                System.out.println("[EN-ACCEPTANCE] fact '" + prompt + "' -> '" + generated.trim()
                        + "' (expected first word '" + fact.getValue()[0] + "'): " + (ok ? "OK" : "MISS"));
            }
        }
        return matches;
    }

    private static double grammaticalRate(EvoLlmModel model, SimpleBPETokenizer tok,
                                          List<SyntheticEnglishCorpus.Sentence> holdout, int cases, boolean verbose) {
        int grammatical = 0;
        int evaluated = 0;
        for (int i = 0; i < holdout.size() && evaluated < cases; i += 3, evaluated++) {
            String[] words = holdout.get(i).text.trim().split("\\s+");
            if (words.length < 5) {
                continue;
            }
            StringBuilder prefix = new StringBuilder();
            for (int w = 0; w < words.length - 2; w++) {
                prefix.append(words[w]).append(' ');
            }
            String generated = upToTerminator(greedy(model, tok, prefix.toString().trim(), 6));
            String combined = prefix.toString().trim() + " " + generated;
            boolean ok = SyntheticEnglishGrammar.isGrammatical(combined);
            if (ok) {
                grammatical++;
            }
            if (verbose && evaluated < 12) {
                System.out.println("[EN-ACCEPTANCE] held-out prefix '" + prefix.toString().trim()
                        + "' -> '" + generated + "' : " + (ok ? "GRAMMATICAL" : "not grammatical"));
            }
        }
        return evaluated == 0 ? 0.0 : (double) grammatical / (double) evaluated;
    }

    /**
     * Teacher-forced next-token accuracy on held-out windows. Compared with the free-running
     * grammatical rate this shows whether generation quality is limited by the learned
     * distribution (low teacher-forced accuracy) or by compounding decode errors.
     */
    private static double[] teacherForcedAccuracy(EvoLlmModel model, List<TrainingSample> samples, int maxWindows) {
        int checked = 0;
        int top1 = 0;
        int top5 = 0;
        int windows = 0;
        for (TrainingSample s : samples) {
            if (windows >= maxWindows) {
                break;
            }
            windows++;
            eu.kalafatic.evolution.forge.math.api.Tensor logits =
                    model.forward(s.inputIds, s.getAttentionMaskAsFloat());
            float[] data = logits.getData();
            int seqLen = s.inputIds.length;
            int vocabSize = (int) logits.getShape()[1];
            for (int t = 0; t < seqLen; t++) {
                if (s.lossMask == null || t >= s.lossMask.length || !s.lossMask[t]) {
                    continue;
                }
                int target = s.labels[t];
                int row = t * vocabSize;
                int best = 0;
                for (int v = 1; v < vocabSize; v++) {
                    if (data[row + v] > data[row + best]) {
                        best = v;
                    }
                }
                checked++;
                if (best == target) {
                    top1++;
                }
                // top-5 membership: pick the 5 highest logits by repeated argmax over the
                // remaining candidates.
                boolean inTop5 = false;
                float cutoff = Float.POSITIVE_INFINITY;
                for (int k = 0; k < 5 && !inTop5; k++) {
                    float max = Float.NEGATIVE_INFINITY;
                    int maxIdx = -1;
                    for (int v = 0; v < vocabSize; v++) {
                        if (data[row + v] < cutoff && data[row + v] > max) {
                            max = data[row + v];
                            maxIdx = v;
                        }
                    }
                    if (maxIdx < 0) {
                        break;
                    }
                    if (maxIdx == target) {
                        inTop5 = true;
                    }
                    cutoff = max;
                }
                if (inTop5) {
                    top5++;
                }
            }
        }
        return new double[]{ checked == 0 ? 0 : (double) top1 / checked,
                checked == 0 ? 0 : (double) top5 / checked, checked };
    }

    @Test
    public void boundedEnglishMicroLanguageIsLearnedAndGeneratedCoherently() throws Exception {
        // ---------- corpus ----------
        SyntheticEnglishCorpus.Corpus corpus =
                SyntheticEnglishCorpus.build(6000, 60, 20260212L);
        String trainingText = corpus.trainingText();

        // ---------- tokenizer (word-level vocabulary) ----------
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(trainingText, VOCAB);
        int vocab = tokenizer.compactToRealVocabulary();
        List<Integer> probeIds = tokenizer.encode("the cat likes milk .");
        System.out.println("[EN-ACCEPTANCE] corpus: train sentences=" + corpus.training.size()
                + " holdout sentences=" + corpus.holdout.size()
                + " fact sentences=" + corpus.facts.size()
                + " train words=" + corpus.trainingWords()
                + " vocab=" + vocab
                + " tokens for 'the cat likes milk .'=" + probeIds.size()
                + " sampledChars=" + tokenizer.getLastSampledChars()
                + " regions=" + tokenizer.getLastSampleSlices());
        assertTrue("word-level tokenization must be compact (no character-by-character spelling), got "
                        + probeIds.size() + " tokens",
                probeIds.size() <= 8);

        List<TrainingSample> trainSamples = encodeSentences(tokenizer, corpus.training);
        List<TrainingSample> holdoutSamples = encodeSentences(tokenizer, corpus.holdout);

        // ---------- model + training ----------
        EvoLlmModel model = new EvoLlmModel(vocab, 128, 4, 4, 512, SEQ_LEN, "rope");
        long paramCount = model.parameters().stream().mapToLong(t -> t.getSize()).sum();
        System.out.println("[EN-ACCEPTANCE] model params=" + paramCount + " samples=" + trainSamples.size());

        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(MICRO_BATCH);
        trainer.setAccumulationSteps(1);
        trainer.setLearningRate(LR);
        trainer.setWarmupSteps(15);
        trainer.setValidationSplitRatio(0.0f);
        trainer.setEarlyStoppingEnabled(false);
        trainer.setTrainingController(TrainingController.fixed());

        TrainingResult result = trainer.train(trainSamples, EPOCHS);
        List<Double> losses = trainer.getLossHistory();
        double trainLoss = losses.isEmpty() ? Double.NaN : losses.get(losses.size() - 1);
        double holdoutLoss = trainer.evaluateValidation(holdoutSamples);

        int[][] trainSeqs = new int[trainSamples.size()][];
        for (int i = 0; i < trainSamples.size(); i++) {
            trainSeqs[i] = trainSamples.get(i).inputIds;
        }
        List<Integer> targets = new ArrayList<>();
        for (TrainingSample s : holdoutSamples) {
            for (int i = 0; i < s.labels.length; i++) {
                if (s.lossMask[i]) targets.add(s.labels[i]);
            }
        }
        int[] targetArr = targets.stream().mapToInt(Integer::intValue).toArray();
        double unigram = UnigramBaseline.evaluate(trainSeqs, targetArr, vocab);

        System.out.printf("[EN-ACCEPTANCE] steps=%d epochs=%d trainLoss=%.4f holdoutLoss=%.4f unigram=%.4f%n",
                result.getCompletedSteps(), result.getCompletedEpochs(), trainLoss, holdoutLoss, unigram);

        // Teacher-forced vs free-running comparison: if teacher-forced accuracy is high but
        // free-running output is incoherent, the cause is decode-error compounding; if
        // teacher-forced accuracy is low, the learned distribution itself is the problem.
        double[] tf = teacherForcedAccuracy(model, holdoutSamples, 150);
        System.out.printf("[EN-ACCEPTANCE] teacher-forced holdout: top-1=%.3f top-5=%.3f over %d tokens%n",
                tf[0], tf[1], (int) tf[2]);

        // ---------- evaluation: trained model ----------
        int factHits = factMatches(model, tokenizer, true);
        double gramRate = grammaticalRate(model, tokenizer, corpus.holdout, 40, true);

        // ---------- evaluation: untrained baseline ----------
        EvoLlmModel untrained = new EvoLlmModel(vocab, 128, 4, 4, 512, SEQ_LEN, "rope");
        int untrainedFacts = factMatches(untrained, tokenizer, false);
        double untrainedGram = grammaticalRate(untrained, tokenizer, corpus.holdout, 40, false);

        System.out.printf("[EN-ACCEPTANCE] fact completion: trained %d/8, untrained %d/8%n",
                factHits, untrainedFacts);
        System.out.printf("[EN-ACCEPTANCE] held-out grammatical: trained %.2f, untrained %.2f%n",
                gramRate, untrainedGram);

        // ---------- export / reload parity ----------
        Path dir = tempFolder.newFolder("artifact").toPath();
        EvoModelArtifact artifact = new EvoModelArtifact();
        artifact.initializeFromModel("evo-bounded-english", model, tokenizer.getVocab());
        artifact.save(dir);
        EvoModelArtifact loaded = EvoModelArtifact.load(dir);
        SimpleBPETokenizer reloadedTok = new SimpleBPETokenizer();
        reloadedTok.setVocabulary(loaded.getTokenizerVocab());
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        String prompt = "the cat likes";
        InferenceResult inMemory = engine.generate(model,
                InferenceRequest.builder().prompt(prompt).maxTokens(6)
                        .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(), tokenizer);
        InferenceResult fromArtifact = engine.generateFromArtifact(loaded,
                InferenceRequest.builder().prompt(prompt).maxTokens(6)
                        .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(), null);
        System.out.println("[EN-ACCEPTANCE] in-memory continuation: '" + inMemory.getGeneratedText().trim() + "'");
        System.out.println("[EN-ACCEPTANCE] reloaded  continuation: '" + fromArtifact.getGeneratedText().trim() + "'");
        assertEquals("reloaded artifact must reproduce the trained model's greedy continuation",
                inMemory.getGeneratedText().trim(), fromArtifact.getGeneratedText().trim());

        // ---------- sampled (non-greedy) generation ----------
        InferenceResult sampled = engine.generate(model,
                InferenceRequest.builder().prompt("the dog likes").maxTokens(8)
                        .temperature(0.6f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(), tokenizer);
        String sampledText = upToTerminator(sampled.getGeneratedText());
        System.out.println("[EN-ACCEPTANCE] sampled continuation: '" + sampledText + "' (in vocabulary: "
                + SyntheticEnglishGrammar.isInVocabulary(sampledText) + ")");
        assertTrue("sampled generation must stay inside the learned vocabulary, got '" + sampledText + "'",
                sampledText.isEmpty() || SyntheticEnglishGrammar.isInVocabulary(sampledText));

        // ---------- acceptance assertions (thresholds fixed in advance) ----------
        assertTrue("holdout loss must beat the unigram baseline (numeric sanity only)",
                Double.isFinite(holdoutLoss) && holdoutLoss < unigram);
        double factRate = factHits / 8.0;
        assertTrue("learned factual associations must be completable; got " + factHits + "/8",
                factRate >= MIN_FACT_COMPLETION_RATE);
        assertTrue("held-out continuations must be grammatical; got " + gramRate,
                gramRate >= MIN_GRAMMATICAL_RATE);
        assertTrue("trained model must be clearly better than the untrained model at grammatical "
                        + "completion; trained=" + gramRate + " untrained=" + untrainedGram,
                gramRate - untrainedGram >= MIN_GRAMMATICAL_MARGIN);
        assertTrue("trained model must beat the untrained model at fact completion; trained=" + factHits
                        + " untrained=" + untrainedFacts,
                factHits >= untrainedFacts + 4);
        assertTrue("teacher-forced next-token accuracy on held-out text must be high (learned "
                + "distribution), got top-1=" + tf[0], tf[0] >= 0.60);
    }
}
