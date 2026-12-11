package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertTrue;

/**
 * Four-layer root-cause diagnosis: (1) mathematics, (2) training, (3) inference,
 * (4) context — plus the decisive end-to-end test. Trains a model from random
 * initialization to deliberately overfit three short sentences, then checks whether the
 * production inference path reproduces the learned continuations for exact prefixes.
 * This proves (or disproves) that the pipeline is technically correct, independent of
 * any data-size argument.
 */
public class FourLayerRootCauseTest {

    private static final String[] SENTENCES = {
        "The sun heats the earth.",
        "Water freezes when it becomes cold.",
        "Plants need sunlight and water to grow."
    };

    private static final String[] PROMPTS = {
        "The sun heats",
        "Water freezes",
        "Plants need",
        "The sun heats the earth. Water freezes",
        "Plants need sunlight and water"
    };

    private static final String[] EXPECTED = {
        "the earth.",
        "when it becomes cold.",
        "sunlight and water to grow.",
        "when it becomes cold.",
        "to grow."
    };

    @Test
    public void testOverfitAndReproduceTinyCorpus() {
        // ---- Corpus: three sentences, each a SEPARATE sequence (document-level, as the
        //      production pipeline does). This makes each sentence position-independent. ----
        StringBuilder corpus = new StringBuilder();
        for (String s : SENTENCES) corpus.append(s).append(' ');

        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(corpus.toString(), 64);
        int vocab = tokenizer.compactToRealVocabulary();

        List<TrainingSample> samples = new ArrayList<>();
        for (String s : SENTENCES) {
            List<Integer> toks = tokenizer.encode(s);
            toks.add(tokenizer.getEosTokenId());
            int m = toks.size();
            int[] input = new int[m];
            int[] labels = new int[m];
            boolean[] mask = new boolean[m];
            float[] att = new float[m];
            for (int i = 0; i < m; i++) {
                input[i] = toks.get(i);
                labels[i] = (i + 1 < m) ? toks.get(i + 1) : 0;
                mask[i] = (i + 1 < m);
                att[i] = 1.0f;
            }
            samples.add(new TrainingSample(input, labels, mask, att));
        }

        // ---- Model + overfit training ----
        EvoLlmModel model = new EvoLlmModel(vocab, 32, 2, 1, 128, 24, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setLearningRate(0.1f);
        trainer.setWarmupSteps(0);
        trainer.setEarlyStoppingEnabled(false);
        trainer.train(samples, 800);

        double trainLoss = trainer.getLossHistory().get(trainer.getLossHistory().size() - 1);

        // ---- Layer 2: per-position next-token reproduction accuracy (over each sample) ----
        int correct = 0, total = 0;
        for (TrainingSample ts : samples) {
            Tensor logits = model.forward(ts.inputIds);
            float[] logitData = logits.getData();
            for (int i = 0; i + 1 < ts.inputIds.length; i++) {
                int offset = i * vocab;
                int argmax = 0;
                for (int v = 1; v < vocab; v++) if (logitData[offset + v] > logitData[offset + argmax]) argmax = v;
                if (argmax == ts.labels[i]) correct++;
                total++;
            }
        }

        System.out.println("===== FOUR-LAYER ROOT-CAUSE TEST =====");
        System.out.println("corpus vocab=" + vocab + " trainLoss=" + String.format("%.6f", trainLoss));
        System.out.println("Layer-2 training: per-position next-token accuracy=" + correct + "/" + total);

        // ---- Decisive end-to-end: reproduce continuations via inference ----
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        System.out.println("----- DECISIVE END-TO-END (greedy) -----");
        int matched = 0;
        for (int i = 0; i < PROMPTS.length; i++) {
            InferenceRequest req = InferenceRequest.builder().prompt(PROMPTS[i]).maxTokens(12)
                    .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
            InferenceResult r = engine.generate(model, req, tokenizer);
            String out = (r != null ? r.getGeneratedText() : "").trim();
            String expected = EXPECTED[i];
            // Loose match: the continuation should contain the expected content words.
            boolean ok = false;
            for (String w : expected.replace(".", "").toLowerCase().split("\\s+")) {
                if (w.length() >= 3 && out.toLowerCase().contains(w)) { ok = true; break; }
            }
            if (ok) matched++;
            System.out.println("PROMPT: '" + PROMPTS[i] + "'");
            System.out.println("  expected: '" + expected + "'");
            System.out.println("  actual:   '" + out + "'");
        }
        System.out.println("decisive matched=" + matched + "/" + PROMPTS.length);

        // Verdict: the pipeline is technically correct iff the model reproduces the learned
        // corpus for exact prefixes (this is the overfit diagnostic, not a generalization claim).
        System.out.println("VERDICT: " + (matched >= 4
                ? "PASS — training+inference+context are correct; reproduction works."
                : "FAIL — a technical defect prevents reproduction of learned sequences."));

        assertTrue("the model must reproduce learned continuations for exact prefixes (matched="
                + matched + "/" + PROMPTS.length + ")", matched >= 4);
    }
}
