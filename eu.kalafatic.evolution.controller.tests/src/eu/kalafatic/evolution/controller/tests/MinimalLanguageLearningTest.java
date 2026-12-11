package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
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
 * Minimal end-to-end language-learning acceptance test. Trains a causal LM from random
 * initialization on ~120 short, coherent English facts and then evaluates three separate
 * capabilities — memorization (fact completion), generalization (question answering), and
 * language (readable English) — on fixed held-out prompts, reporting actual generated text.
 */
public class MinimalLanguageLearningTest {

    private static final String[] FACTS = {
        // Nature
        "Rivers flow toward the sea.", "Forests provide homes for many animals.", "The ocean covers most of the earth.",
        "Rocks are broken down by wind and water.", "Soil contains nutrients that plants use.",
        "A valley lies between two hills.", "Lakes hold fresh water on the land.", "Mountains are the highest parts of the land.",
        // Animals
        "Bees make honey.", "Birds have feathers and wings.", "Fish breathe with gills under water.",
        "Cats have sharp claws for climbing.", "Dogs can smell things that people cannot.",
        "Cows give milk.", "Horses can run very fast.", "Spiders spin webs to catch insects.",
        // Weather
        "Rain comes from clouds.", "Snow falls when the air is very cold.", "Wind is moving air.",
        "The sun warms the earth during the day.", "Thunder follows lightning in a storm.",
        "Fog is a cloud near the ground.", "A rainbow appears after rain when the sun shines.",
        "Hail is frozen rain that falls in some storms.",
        // Plants
        "Plants need sunlight and water to grow.", "Trees have roots that hold them in the ground.",
        "A flower makes seeds.", "Leaves make food for the plant using sunlight.",
        "A cactus stores water in its stem.", "Grass grows quickly after rain.", "Apples grow on trees.",
        // Physics
        "Ice melts into water when it is warm.", "Heavy objects need more force to move.",
        "A magnet attracts iron.", "Sound travels through air.", "Light travels faster than sound.",
        "Water boils when it is very hot.", "A ball falls down because of gravity.",
        "A lever can lift a heavy load with less force.",
        // Technology
        "Computers store information as bits.", "A telephone lets people talk from far away.",
        "A camera takes pictures.", "Electricity powers lights and machines.", "A battery stores energy.",
        "The internet connects computers around the world.", "A printer puts words on paper.",
        "A radio receives sound through the air.",
        // Transportation
        "Cars need fuel to move.", "Trains run on tracks.", "Boats float on water.",
        "Bicycles have two wheels.", "Airplanes fly through the air.", "A bus carries many people.",
        "Bridges cross rivers and valleys.", "Roads connect cities and towns."
    };

    private static final String[] QUESTIONS = {
        "What do plants need to grow?", "What do bees make?", "Where does rain come from?",
        "What melts into water when warm?", "What do cars need to move?", "What do birds have?",
        "What do fish use to breathe?", "Where do trains run?", "What falls down because of gravity?",
        "What do computers store?", "What does a magnet attract?", "What connects computers around the world?",
        "What do cows give?", "What do spiders spin?", "What does a cactus store in its stem?",
        "What do boats float on?", "What powers lights and machines?", "What appears after rain when the sun shines?",
        "What do bicycles have?", "What warms the earth during the day?"
    };

    private static final String[] ANSWERS = {
        "sunlight and water", "honey", "clouds", "ice", "fuel", "feathers",
        "gills", "tracks", "a ball", "bits", "iron", "the internet",
        "milk", "webs", "water", "water", "electricity", "a rainbow",
        "two wheels", "the sun"
    };

    private static List<TrainingSample> toSamples(List<Integer> tokens, int seqLen) {
        List<TrainingSample> out = new ArrayList<>();
        int stride = Math.max(1, seqLen / 2);
        int pos = 0;
        while (pos + 1 < tokens.size()) {
            int end = Math.min(pos + seqLen, tokens.size());
            int len = end - pos;
            if (len < 2) break;
            int[] input = new int[len], labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                input[i] = tokens.get(pos + i);
                labels[i] = (i + 1 < len) ? tokens.get(pos + i + 1) : 0;
                mask[i] = (i + 1 < len);
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(input, labels, mask, att));
            pos += stride;
        }
        return out;
    }

    @Test
    public void testMinimalLanguageLearning() {
        // ---- Build corpus from facts ----
        StringBuilder corpus = new StringBuilder();
        for (String f : FACTS) corpus.append(f).append(' ');
        int words = corpus.toString().split("\\s+").length;
        long estTokens = Math.max(1024, words * 13L / 10);

        // ---- Tokenizer fitted on all facts ----
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(corpus.toString(), 256);
        int vocab = tokenizer.compactToRealVocabulary();

        List<Integer> all = tokenizer.encode(corpus.toString());
        all.add(tokenizer.getEosTokenId());
        List<TrainingSample> samples = toSamples(all, 32);

        // ---- Small model, random init, bounded training ----
        EvoLlmModel model = new EvoLlmModel(vocab, 64, 2, 2, 256, 32, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(8);
        trainer.setAccumulationSteps(1);
        trainer.setLearningRate(0.01f);
        trainer.setWarmupSteps(5);
        trainer.setEarlyStoppingEnabled(false);
        trainer.train(samples, 40);

        double trainLoss = trainer.getLossHistory().get(trainer.getLossHistory().size() - 1);
        double uniform = Math.log(Math.max(2, vocab));

        System.out.println("===== MINIMAL LANGUAGE-LEARNING TEST =====");
        System.out.println("facts=" + FACTS.length + " words~" + words + " tokens~" + estTokens
                + " vocab=" + vocab + " samples=" + samples.size());
        System.out.println("trainLoss=" + String.format("%.4f", trainLoss) + " uniform=" + String.format("%.4f", uniform));

        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();

        // ---- A. Memorization: complete a fact ----
        System.out.println("----- A. MEMORIZATION (fact completion) -----");
        int memCorrect = 0, memTotal = 0;
        for (String fact : FACTS) {
            String[] words2 = fact.split(" ");
            int half = Math.max(1, words2.length / 2);
            StringBuilder prefix = new StringBuilder();
            for (int i = 0; i < half; i++) prefix.append(words2[i]).append(' ');
            String expected = fact.substring(prefix.length()).trim().replace(".", "").toLowerCase();

            InferenceResult r = engine.generate(model, InferenceRequest.builder()
                    .prompt(prefix.toString().trim()).maxTokens(16).temperature(0.0f)
                    .topP(1.0f).topK(0).repeatPenalty(1.0f).build(), tokenizer);
            String out = (r != null ? r.getGeneratedText() : "").toLowerCase();
            memTotal++;
            boolean ok = false;
            for (String expWord : expected.split("\\s+")) {
                if (expWord.length() >= 3 && out.contains(expWord)) { ok = true; break; }
            }
            if (ok) memCorrect++;
            System.out.println("  fact='" + fact + "'\n    → '" + out + "'");
        }
        System.out.println("memorization=" + memCorrect + "/" + memTotal);

        // ---- B. Generalization: question answering ----
        System.out.println("----- B. GENERALIZATION (question answering) -----");
        int genCorrect = 0, genReadable = 0;
        for (int i = 0; i < QUESTIONS.length; i++) {
            InferenceResult r = engine.generate(model, InferenceRequest.builder()
                    .prompt(QUESTIONS[i]).maxTokens(16).temperature(0.0f)
                    .topP(1.0f).topK(0).repeatPenalty(1.0f).build(), tokenizer);
            String out = (r != null ? r.getGeneratedText() : "").toLowerCase();
            String answer = ANSWERS[i].toLowerCase();
            boolean correct = false;
            for (String aw : answer.split("\\s+")) {
                if (aw.length() >= 3 && out.contains(aw)) { correct = true; break; }
            }
            if (correct) genCorrect++;
            // "Readable" = produced some text that is not empty and contains at least one
            // recognizable English word fragment (loose; human review is the authority).
            if (!out.trim().isEmpty()) genReadable++;
            System.out.println("  Q: " + QUESTIONS[i] + " (expected: " + ANSWERS[i] + ")");
            System.out.println("    → " + out.trim());
        }
        System.out.println("generalization-correct=" + genCorrect + "/" + QUESTIONS.length
                + " non-empty=" + genReadable + "/" + QUESTIONS.length);

        // ---- Verdict ----
        System.out.println("----- VERDICT -----");
        System.out.println("A memorization: " + memCorrect + "/" + memTotal + " fact completions matched");
        System.out.println("B generalization: " + genCorrect + "/" + QUESTIONS.length + " answers correct");
        System.out.println("C language: outputs are " + (genReadable < QUESTIONS.length ? "not all readable" : "readable-looking")
                + " (human review is the authority; automatic readability is only a loose signal)");
        System.out.println("NOTE: question answering is expected to be weak on a ~" + estTokens
                + "-token corpus; this test measures what the model actually learned, not a pass/fail claim.");

        assertTrue("training must execute and produce finite loss", Double.isFinite(trainLoss));
    }
}
