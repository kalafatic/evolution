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

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertTrue;

/**
 * Isolates RoPE position shift from context effects on the three-sentence overfit model.
 *
 * <p>RoPE is applied inside multi-head attention with absolute start position 0 for a fresh
 * sequence, but the rotary transform is mathematically <em>relative</em>: a dot product
 * {@code (R_i q) . (R_j k) = q . (R_{j-i} k)} depends only on the relative offset (j-i), not on
 * the absolute positions. Consequently a <em>uniform</em> shift of every position must leave the
 * attention (and therefore the logits) unchanged, while a <em>non-uniform</em> shift (moving only
 * the target relative to its preceding context) must change them.</p>
 *
 * <p>This test trains the concatenated single-stream model (the same deterministic overfit model
 * used by {@code FourLayerRootCauseTest}), freezes the weights, then runs four controlled forward
 * passes over the exact target sequence "Water freezes". Positions are the tokenizer's actual
 * subword positions (with a 64-token vocab, "Water freezes" is 9 subword tokens, not 2 words).</p>
 *
 * <ul>
 *   <li><b>A</b> — target at positions 0..k-1, no preceding context.</li>
 *   <li><b>B</b> — target at its natural positions (context-length offset), no context
 *       (masked padding places it there).</li>
 *   <li><b>C</b> — original context at natural positions, target at natural positions.</li>
 *   <li><b>D</b> — same context, target shifted by +1 via a masked spacer. The production API
 *       assigns positions implicitly as 0..seqLen-1, so a literal per-token "reset to 0,1" is not
 *       expressible; a +1 non-uniform shift exercises the same position dependency without a
 *       second inference implementation.</li>
 * </ul>
 */
public class RopeVsContextIsolationTest {

    private static final String CONTEXT = "The sun heats the earth.";
    private static final String TARGET = "Water freezes";
    private static final String CORPUS =
        "The sun heats the earth. Water freezes when it becomes cold. Plants need sunlight and water to grow.";

    /** Returns the logits of the LAST position as a vocab-sized float[]. */
    private static float[] nextTokenLogits(EvoLlmModel model, int[] ids, float[] mask, int vocab) {
        Tensor t = (mask == null) ? model.forwardLast(ids) : model.forward(ids, mask);
        float[] data = t.getData();
        int seqLen = (int) t.getShape()[0];
        float[] last = new float[vocab];
        System.arraycopy(data, (seqLen - 1) * vocab, last, 0, vocab);
        return last;
    }

    private static int argmax(float[] logits) {
        int best = 0;
        for (int i = 1; i < logits.length; i++) if (logits[i] > logits[best]) best = i;
        return best;
    }

    private static double maxAbsDiff(float[] a, float[] b) {
        double m = 0.0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) m = Math.max(m, Math.abs(a[i] - b[i]));
        return m;
    }

    /** Softmax-probability top-k token ids (descending). */
    private static int[] topK(float[] logits, int k) {
        int v = logits.length;
        float max = Float.NEGATIVE_INFINITY;
        for (float x : logits) max = Math.max(max, x);
        double sum = 0.0;
        double[] p = new double[v];
        for (int i = 0; i < v; i++) { p[i] = Math.exp(logits[i] - max); sum += p[i]; }
        for (int i = 0; i < v; i++) p[i] /= sum;
        Integer[] idx = new Integer[v];
        for (int i = 0; i < v; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> Double.compare(p[b], p[a]));
        int[] out = new int[k];
        for (int i = 0; i < k; i++) out[i] = idx[i];
        return out;
    }

    private static String tokenText(SimpleBPETokenizer tok, int id) {
        try { return tok.decode(List.of(id)); } catch (Exception e) { return "<id=" + id + ">"; }
    }

    private static int[] boxedToInt(List<Integer> l) {
        return l.stream().mapToInt(Integer::intValue).toArray();
    }

    @Test
    public void testRopeVsContextIsolation() {
        // ---- Tokenizer fitted on the corpus ----
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(CORPUS, 64);
        int vocab = tokenizer.compactToRealVocabulary();

        // ---- Encode the single concatenated stream (original continuous position IDs) ----
        List<Integer> all = tokenizer.encode(CORPUS);
        all.add(tokenizer.getEosTokenId());
        int n = all.size();
        int[] input = new int[n];
        int[] labels = new int[n];
        boolean[] mask = new boolean[n];
        float[] att = new float[n];
        for (int i = 0; i < n; i++) {
            input[i] = all.get(i);
            labels[i] = (i + 1 < n) ? all.get(i + 1) : 0;
            mask[i] = (i + 1 < n);
            att[i] = 1.0f;
        }

        // ---- Model + deterministic overfit training (identical weights to FourLayerRootCauseTest;
        //      maxSeqLen 128 only widens the generation window — RoPE table is max(128,·)=128 either
        //      way, so the trained weights are unchanged). ----
        EvoLlmModel model = new EvoLlmModel(vocab, 32, 2, 1, 128, 128, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setLearningRate(0.1f);
        trainer.setWarmupSteps(0);
        trainer.setEarlyStoppingEnabled(false);
        trainer.train(List.of(new TrainingSample(input, labels, mask, att)), 600);
        double trainLoss = trainer.getLossHistory().get(trainer.getLossHistory().size() - 1);

        int eos = tokenizer.getEosTokenId();
        int padTok = tokenizer.getUnkTokenId(); // inert, masked-out placeholder

        // Exact token streams. BPE prepends a leading space, so encode("Water freezes") carries a
        // leading-space token and the concatenation below reproduces the corpus prefix exactly.
        List<Integer> target = tokenizer.encode(TARGET);                  // "Water freezes"
        List<Integer> prefix = tokenizer.encode(CONTEXT + " " + TARGET);  // exact corpus prefix
        int tgtLen = target.size();
        int prefixLen = prefix.size();
        int ctxLen = prefixLen - tgtLen;                                  // context token count

        int[] prefixIds = boxedToInt(prefix);
        int[] targetIds = boxedToInt(target);
        int[] contextIds = Arrays.copyOfRange(prefixIds, 0, ctxLen);

        // ---- Test A: target at positions 0..tgtLen-1, no context ----
        float[] aLogits = nextTokenLogits(model, targetIds, null, vocab);

        // ---- Test B: target at natural positions (ctxLen..prefixLen-1), no context ----
        int[] bIds = new int[ctxLen + tgtLen];
        float[] bMask = new float[ctxLen + tgtLen];
        for (int i = 0; i < ctxLen; i++) { bIds[i] = padTok; bMask[i] = 0.0f; }
        for (int i = 0; i < tgtLen; i++) { bIds[ctxLen + i] = targetIds[i]; bMask[ctxLen + i] = 1.0f; }
        float[] bLogits = nextTokenLogits(model, bIds, bMask, vocab);

        // ---- Test C: original context at natural positions, target at natural positions ----
        float[] cLogits = nextTokenLogits(model, prefixIds, null, vocab);

        // ---- Test D: same context, target shifted +1 via masked spacer ----
        int[] dIds = new int[ctxLen + 1 + tgtLen];
        float[] dMask = new float[ctxLen + 1 + tgtLen];
        for (int i = 0; i < ctxLen; i++) { dIds[i] = contextIds[i]; dMask[i] = 1.0f; }
        dIds[ctxLen] = padTok; dMask[ctxLen] = 0.0f;
        for (int i = 0; i < tgtLen; i++) { dIds[ctxLen + 1 + i] = targetIds[i]; dMask[ctxLen + 1 + i] = 1.0f; }
        float[] dLogits = nextTokenLogits(model, dIds, dMask, vocab);

        // ---- Report ----
        System.out.println("===== ROPE-VS-CONTEXT ISOLATION =====");
        System.out.println("trainLoss=" + String.format("%.6f", trainLoss) + " vocab=" + vocab
                + " corpusTokens=" + n + " ctxLen=" + ctxLen + " tgtLen=" + tgtLen
                + " (target natural start pos=" + ctxLen + ")");
        System.out.println("target tokens='" + TARGET + "' = " + target);

        report("A", targetIds, null, aLogits, tokenizer, eos);
        report("B", bIds, bMask, bLogits, tokenizer, eos);
        report("C", prefixIds, null, cLogits, tokenizer, eos);
        report("D", dIds, dMask, dLogits, tokenizer, eos);

        // ---- Greedy continuations via production inference (exact token IDs) ----
        System.out.println("----- GREEDY CONTINUATIONS (production generate, greedy, max 12) -----");
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        System.out.println("A (target alone)      → '" + greedy(engine, model, tokenizer, targetIds) + "'");
        System.out.println("C (context + target)  → '" + greedy(engine, model, tokenizer, prefixIds) + "'");
        System.out.println("(B and D use position overrides not expressible through production generate(); "
                + "their decisive next-token logits are reported above.)");

        // ---- Numerical differences ----
        double ab = maxAbsDiff(aLogits, bLogits);
        double ac = maxAbsDiff(aLogits, cLogits);
        double bc = maxAbsDiff(bLogits, cLogits);
        double cd = maxAbsDiff(cLogits, dLogits);
        System.out.println("----- NUMERICAL DIFFERENCES (next-token logits, max abs) -----");
        System.out.println("|A-B|=" + String.format("%.6f", ab) + "  (uniform position shift, no context)");
        System.out.println("|A-C|=" + String.format("%.6f", ac) + "  (add context at natural positions)");
        System.out.println("|B-C|=" + String.format("%.6f", bc) + "  (context effect at fixed position)");
        System.out.println("|C-D|=" + String.format("%.6f", cd) + "  (non-uniform +1 target shift, context held)");

        // ---- Interpretation ----
        System.out.println("----- INTERPRETATION -----");
        if (ab < 1e-3 && bc > 1e-3) {
            System.out.println("CONCLUSION: CONTEXT dependence. A uniform RoPE shift (A vs B) is negligible, "
                    + "proving RoPE is relative (not an absolute-position defect); adding context (B vs C) changes "
                    + "the prediction, proving the model relies on the preceding context.");
        } else if (ab > 1e-3 && bc < 1e-3) {
            System.out.println("CONCLUSION: RoPE absolute-position sensitivity (uniform shift changes output).");
        } else if (ab > 1e-3 && bc > 1e-3) {
            System.out.println("CONCLUSION: interaction between position and context.");
        } else {
            System.out.println("CONCLUSION: NOT CONCLUSIVE.");
        }
        if (cd > 1e-3) {
            System.out.println("NOTE: C vs D differs as expected for relative RoPE — moving only the target "
                    + "relative to its context changes the relative offsets, which is correct behavior, not a defect.");
        }

        // ---- Regression locks ----
        assertTrue("training must execute", Double.isFinite(trainLoss));
        // RoPE is relative by construction: a uniform shift of the same tokens must not change the
        // next-token logits. This is a mathematical invariant, not an interpretation.
        assertTrue("uniform RoPE position shift must not change logits (|A-B|=" + ab + ")", ab < 1e-3);
    }

    private static void report(String label, int[] ids, float[] attentionMask, float[] logits,
                               SimpleBPETokenizer tok, int eos) {
        int next = argmax(logits);
        int[] top = topK(logits, 10);
        int[] pos = new int[ids.length];
        for (int i = 0; i < ids.length; i++) pos[i] = i;
        System.out.println("--- Test " + label + " ---");
        System.out.println("  inputIds   =" + Arrays.toString(ids));
        System.out.println("  positionIds=" + Arrays.toString(pos));
        System.out.println("  attnMask   =" + (attentionMask == null ? "all-1" : Arrays.toString(attentionMask)));
        System.out.println("  greedyNext id=" + next + " ('" + tokenText(tok, next) + "')  eosImmediate=" + (next == eos));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < top.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(tokenText(tok, top[i])).append('(').append(top[i]).append(')');
        }
        System.out.println("  top10=" + sb);
    }

    private static String greedy(ReferenceEvoInferenceEngine engine, EvoLlmModel model,
                                 SimpleBPETokenizer tok, int[] inputIds) {
        InferenceResult r = engine.generate(model, InferenceRequest.builder()
                .inputIds(inputIds).maxTokens(12).temperature(0.0f)
                .topP(1.0f).topK(0).repeatPenalty(1.0f).build(), tok);
        return r != null ? r.getGeneratedText().trim() : "";
    }
}
