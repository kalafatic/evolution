package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Assume;
import org.junit.Test;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

/**
 * Diagnostic: does the trained model actually condition on its context?
 * If the next-token distribution is (nearly) identical for unrelated prompts, the model
 * has collapsed to context-free/unigram statistics regardless of its reported loss.
 */
public class ForgeContextSensitivityDiagnosticTest {

    private static final String NAME = "evo-aaa-v4736-e512-l3-h8-11122026-194252";
    private static final Path DIR = Path.of("/home/petr/workspace/forge-output/checkpoint/" + NAME);

    private static final String[] PROMPTS = {
            "The cat sat on the",
            "Quantum physics describes the",
            "A river ecosystem depends on",
            "def main(args):",
    };

    private SimpleBPETokenizer tokenizer(EvoModelArtifact a) {
        SimpleBPETokenizer t = new SimpleBPETokenizer();
        Map<String, Integer> v = a.getTokenizerVocab();
        if (v != null && !v.isEmpty()) t.setVocabulary(v);
        return t;
    }

    private float[] lastLogits(EvoLlmModel model, int[] ids) {
        Tensor logits = model.forward(ids);
        int seq = ids.length;
        int vocab = model.getVocabSize();
        float[] all = logits.getData();
        float[] last = new float[vocab];
        System.arraycopy(all, (seq - 1) * vocab, last, 0, vocab);
        return last;
    }

    private static int argmax(float[] v) {
        int b = 0;
        for (int i = 1; i < v.length; i++) if (v[i] > v[b]) b = i;
        return b;
    }

    private static float[] softmax(float[] logits) {
        float max = Float.NEGATIVE_INFINITY;
        for (float x : logits) max = Math.max(max, x);
        double sum = 0;
        float[] p = new float[logits.length];
        for (int i = 0; i < logits.length; i++) { p[i] = (float) Math.exp(logits[i] - max); sum += p[i]; }
        for (int i = 0; i < p.length; i++) p[i] /= sum;
        return p;
    }

    private static double kl(float[] p, float[] q) {
        double d = 0;
        for (int i = 0; i < p.length; i++) {
            if (p[i] > 1e-12 && q[i] > 1e-12) d += p[i] * Math.log(p[i] / q[i]);
        }
        return d;
    }

    @Test
    public void testContextSensitivity() throws Exception {
        Assume.assumeTrue(Files.isDirectory(DIR));
        EvoModelArtifact a = EvoModelArtifact.load(DIR);
        EvoLlmModel model = a.createModel();
        SimpleBPETokenizer tok = tokenizer(a);

        List<float[]> probs = new ArrayList<>();
        for (String p : PROMPTS) {
            List<Integer> enc = tok.encode(p);
            int[] ids = enc.stream().mapToInt(Integer::intValue).toArray();
            float[] logits = lastLogits(model, ids);
            float[] pv = softmax(logits);
            probs.add(pv);
            int best = argmax(logits);
            String bestToken;
            try { bestToken = tok.decode(List.of(best)); } catch (Exception e) { bestToken = "?"; }
            System.out.println("[CTX] prompt='" + p + "' -> next argmax=" + best
                    + " '" + bestToken + "' p=" + String.format("%.4f", pv[best]));
        }

        for (int i = 0; i < probs.size(); i++) {
            for (int j = i + 1; j < probs.size(); j++) {
                double kl = kl(probs.get(i), probs.get(j));
                double sym = 0.5 * (kl + kl(probs.get(j), probs.get(i)));
                System.out.printf("[CTX] KL(%d||%d)=%.6f symmetric=%.6f%n", i, j, kl, sym);
            }
        }
        // Diagnostic only: evidence is printed. A context-blind model would show ~0 KL.
        assertNotNull(probs);
    }
}
