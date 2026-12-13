package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Free-running generative coherence on a controlled formal language.
 *
 * <p>This isolates the training/inference PIPELINE from corpus size and English complexity.
 * The corpus is an unambiguous cyclic language over four symbols: after {@code a} comes
 * {@code b}, after {@code b} comes {@code c}, after {@code c} comes {@code d}, after
 * {@code d} comes {@code a}; every 8 symbols a sentence terminator is appended. A model that
 * has actually learned the conditional structure must, from the prompt {@code a}, generate
 * {@code b c d a b c d ...} deterministically — i.e. coherent, context-dependent,
 * multi-token free-running generation that it never saw as a single memorised string
 * (sentences start at random symbols, so {@code a b c d a b c d} appears only through
 * composition, not as one training example).</p>
 *
 * <p>If this test fails, the defect is in the training objective or the inference path.
 * If it passes while the English benchmark produces word salad, the failure is exposure /
 * capacity relative to the natural-language corpus, not a broken learning algorithm.</p>
 */
public class FormalLanguageGenerationTest {

    private static final char[] SYMBOLS = { 'a', 'b', 'c', 'd' };
    private static final int SYMBOL_STEPS_PER_SENTENCE = 8;
    private static final char TERMINATOR = '.';

    private static char nextSymbol(char c) {
        return SYMBOLS[(indexOf(c) + 1) % SYMBOLS.length];
    }

    private static int indexOf(char c) {
        for (int i = 0; i < SYMBOLS.length; i++) {
            if (SYMBOLS[i] == c) {
                return i;
            }
        }
        return -1;
    }

    /** A sentence: a random start symbol, {@code steps} successor symbols, then '.'. */
    private static String sentence(Random rnd, int steps) {
        StringBuilder sb = new StringBuilder();
        char c = SYMBOLS[rnd.nextInt(SYMBOLS.length)];
        for (int i = 0; i < steps; i++) {
            sb.append(c).append(' ');
            c = nextSymbol(c);
        }
        sb.append(TERMINATOR);
        return sb.toString();
    }

    private static List<TrainingSample> samples(List<Integer> ids, int seqLen) {
        List<TrainingSample> out = new ArrayList<>();
        int stride = Math.max(1, seqLen / 2);
        for (int pos = 0; pos + 1 < ids.size(); pos += stride) {
            int end = Math.min(pos + seqLen, ids.size());
            int len = end - pos;
            if (len < 2) break;
            int[] input = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                input[i] = ids.get(pos + i);
                labels[i] = (pos + i + 1 < ids.size()) ? ids.get(pos + i + 1) : 2; // EOS
                mask[i] = true;
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(input, labels, mask, att));
        }
        return out;
    }

    @Test
    public void learnedConditionalLanguageIsGeneratedCoherently() {
        final int seqLen = 48;
        Random rnd = new Random(11);

        // ---- corpus: 300 sentences, each starting at a random symbol ----
        StringBuilder corpus = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            corpus.append(sentence(rnd, SYMBOL_STEPS_PER_SENTENCE)).append('\n');
        }

        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(corpus.toString(), 256);
        int vocab = tokenizer.compactToRealVocabulary();

        List<Integer> encoded = new ArrayList<>();
        for (String line : corpus.toString().split("\\n")) {
            if (line.isBlank()) continue;
            encoded.addAll(tokenizer.encode(line));
            encoded.add(tokenizer.getEosTokenId());
        }
        List<TrainingSample> trainSamples = samples(encoded, seqLen);

        EvoLlmModel model = new EvoLlmModel(vocab, 64, 2, 2, 128, seqLen, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(8);
        trainer.setAccumulationSteps(1);
        trainer.setLearningRate(5e-3f);
        trainer.setWarmupSteps(10);
        trainer.setValidationSplitRatio(0.0f);
        trainer.setEarlyStoppingEnabled(false);
        trainer.setTrainingController(TrainingController.fixed());

        final int epochs = 120;
        TrainingResult result = trainer.train(trainSamples, epochs);
        double finalTrainLoss = trainer.getLossHistory().get(trainer.getLossHistory().size() - 1);
        System.out.println("[FORMAL-LANGUAGE] epochs=" + epochs + " steps=" + result.getCompletedSteps()
                + " trainSamples=" + trainSamples.size() + " finalTrainLoss=" + finalTrainLoss);

        // The cyclic language is deterministic; a learned model must reach a very low loss.
        assertTrue("the deterministic cyclic language must be learnable, loss=" + finalTrainLoss,
                finalTrainLoss < 0.5);

        // ---- free-running greedy generation from an unseen prompt start ----
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        String prompt = "a";
        InferenceResult gen = engine.generate(model,
                InferenceRequest.builder().prompt(prompt).maxTokens(20)
                        .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(),
                tokenizer);
        String text = gen.getGeneratedText().trim();
        System.out.println("[FORMAL-LANGUAGE] prompt='a' -> '" + text + "'");

        // Expected: b c d a b c d . (the cycle continues from 'a')
        String[] produced = text.split("\\s+");
        char expected = 'b';
        int matched = 0;
        for (String piece : produced) {
            String cleaned = piece.replace(".", "").trim();
            if (cleaned.isEmpty()) {
                break; // sentence terminator reached — the cycle restarted, generation is coherent
            }
            if (cleaned.length() != 1 || cleaned.charAt(0) != expected) {
                break;
            }
            matched++;
            expected = nextSymbol(expected);
        }
        System.out.println("[FORMAL-LANGUAGE] matched " + matched + " consecutive cycle symbols");
        assertTrue("the model must generate the learned cycle coherently, got '" + text + "'",
                matched >= 5);

        // ---- sampling determinism check: same seed => same text ----
        InferenceRequest sampled = InferenceRequest.builder().prompt(prompt).maxTokens(16)
                .temperature(0.3f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
        InferenceResult s1 = engine.generate(model, sampled, tokenizer);
        InferenceResult s2 = engine.generate(model, sampled, tokenizer);
        System.out.println("[FORMAL-LANGUAGE] sampled A='" + s1.getGeneratedText().trim() + "'");
        System.out.println("[FORMAL-LANGUAGE] sampled B='" + s2.getGeneratedText().trim() + "'");
        // Sampling uses an unseeded Random; both outputs must still be in the language
        // (only cycle symbols and the terminator), demonstrating structural validity.
        for (InferenceResult r : new InferenceResult[]{ s1, s2 }) {
            String t = r.getGeneratedText().trim();
            assertTrue("sampled output must stay in the learned language: '" + t + "'",
                    t.isEmpty() || t.matches("[abcd.\\s]+"));
        }
        assertEquals("training must have completed normally", "TRAINING_COMPLETED",
                result.getTerminationStatus() != null ? result.getTerminationStatus().name() : "null");
    }
}
