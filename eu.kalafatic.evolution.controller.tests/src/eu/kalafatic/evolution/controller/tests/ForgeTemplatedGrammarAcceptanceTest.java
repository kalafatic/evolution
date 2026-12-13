package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import org.junit.Test;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.UnigramBaseline;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

/**
 * Bounded controlled grammar-generalization acceptance. The corpus is a deterministic
 * template over disjoint subject/verb/object vocabularies; train/val/test sentences are
 * disjoint, so the test sentences are UNSEEN combinations. Success requires both numerical
 * generalization (val/test NLL below the unigram baseline) and grammatical continuations,
 * not memorization of the training sentences.
 */
public class ForgeTemplatedGrammarAcceptanceTest {

    private static final String[] SUBJ = {"cat", "dog", "bird", "fish", "child", "farmer"};
    private static final String[] VERB = {"sees", "likes", "finds", "helps", "follows", "watches"};
    private static final String[] OBJ = {"ball", "tree", "river", "house", "bread", "stone"};

    private static List<String> sentences() {
        List<String> out = new ArrayList<>();
        for (String s : SUBJ) for (String v : VERB) for (String o : OBJ) {
            out.add("The " + s + " " + v + " the " + o + ".");
        }
        return out;
    }

    private static List<TrainingSample> toSamples(SimpleBPETokenizer tok, List<String> docs) {
        List<TrainingSample> out = new ArrayList<>();
        for (String d : docs) {
            List<Integer> ids = tok.encode(d);
            ids.add(tok.getEosTokenId());
            int len = ids.size();
            int[] in = new int[len], lab = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                in[i] = ids.get(i);
                lab[i] = (i + 1 < len) ? ids.get(i + 1) : tok.getEosTokenId();
                mask[i] = true;
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(in, lab, mask, att));
        }
        return out;
    }

    private static double unigram(SimpleBPETokenizer tok, List<String> train, List<String> eval, int vocab) {
        int[][] seqs = new int[train.size()][];
        for (int i = 0; i < train.size(); i++) {
            List<Integer> ids = tok.encode(train.get(i));
            ids.add(tok.getEosTokenId());
            seqs[i] = ids.stream().mapToInt(Integer::intValue).toArray();
        }
        List<Integer> targets = new ArrayList<>();
        for (String d : eval) {
            List<Integer> ids = tok.encode(d);
            ids.add(tok.getEosTokenId());
            for (int i = 1; i < ids.size(); i++) targets.add(ids.get(i));
        }
        int[] t = targets.stream().mapToInt(Integer::intValue).toArray();
        return UnigramBaseline.evaluate(seqs, t, vocab);
    }

    private static boolean grammatical(String text) {
        String lower = text.toLowerCase();
        for (String o : OBJ) {
            if (lower.matches("(?s).*the\\s+" + o + "\\s*\\..*")) return true;
        }
        return false;
    }

    @Test
    public void testGrammarGeneralizationOnUnseenCombinations() {
        List<String> all = sentences();
        Collections.shuffle(all, new Random(42));
        int n = all.size();
        int trainN = (int) (n * 0.70), valN = (int) (n * 0.15);
        List<String> train = all.subList(0, trainN);
        List<String> val = all.subList(trainN, trainN + valN);
        List<String> test = all.subList(trainN + valN, n);

        StringBuilder trainText = new StringBuilder();
        for (String d : train) trainText.append(d).append('\n');

        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train(trainText.toString(), 128);
        int vocab = tok.compactToRealVocabulary();

        EvoLlmModel model = new EvoLlmModel(vocab, 64, 2, 2, 128, 32, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(8);
        trainer.setAccumulationSteps(1);
        trainer.setLearningRate(0.01f);
        trainer.setWarmupSteps(10);
        trainer.setEarlyStoppingEnabled(false);

        int epochs = 40;
        trainer.train(toSamples(tok, train), epochs);
        double trainLoss = trainer.getLossHistory().get(trainer.getLossHistory().size() - 1);
        double valLoss = trainer.evaluateValidation(toSamples(tok, val));
        double testLoss = trainer.evaluateValidation(toSamples(tok, test));
        double uniform = Math.log(Math.max(2, vocab));
        double uniVal = unigram(tok, train, val, vocab);
        double uniTest = unigram(tok, train, test, vocab);

        System.out.println("===== TEMPLATED GRAMMAR ACCEPTANCE =====");
        System.out.println("docs=" + n + " train=" + train.size() + " val=" + val.size() + " test=" + test.size()
                + " vocab=" + vocab);
        System.out.printf("trainLoss=%.4f valLoss=%.4f testLoss=%.4f uniform=%.4f uniVal=%.4f uniTest=%.4f%n",
                trainLoss, valLoss, testLoss, uniform, uniVal, uniTest);

        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        int grammarOk = 0, total = 0;
        System.out.println("----- greedy continuations (unseen test prompts) -----");
        for (int i = 0; i < Math.min(20, test.size()); i++) {
            String sentence = test.get(i);
            String[] parts = sentence.split(" ");
            // Prompt: "The <subj> <verb>" (prefix, unseen subject-verb-object combination)
            String prompt = parts[0] + " " + parts[1] + " " + parts[2];
            InferenceRequest req = InferenceRequest.builder().prompt(prompt).maxTokens(12)
                    .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
            InferenceResult r = engine.generate(model, req, tok);
            String out = r.getGeneratedText();
            boolean ok = grammatical(out);
            if (ok) grammarOk++;
            total++;
            System.out.println("prompt='" + prompt + "' expected-object='" + parts[4] + "' -> '" + out.trim()
                    + "' grammatical=" + ok);
        }
        double grammarRate = total > 0 ? grammarOk / (double) total : 0.0;
        System.out.printf("grammarRate=%.3f (%d/%d)%n", grammarRate, grammarOk, total);

        assertTrue("training must reduce loss", Double.isFinite(trainLoss) && trainLoss < uniform);
        assertTrue("validation loss must beat the unigram baseline (val=" + valLoss + " uni=" + uniVal + ")",
                Double.isFinite(valLoss) && valLoss < uniVal);
        assertTrue("test loss must beat the unigram baseline (test=" + testLoss + " uni=" + uniTest + ")",
                Double.isFinite(testLoss) && testLoss < uniTest);
        assertTrue("greedy continuations on unseen combinations must be grammatical at least half the time "
                + "(grammarRate=" + grammarRate + ")", grammarRate >= 0.5);
    }
}
