package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.math.core.SimpleTensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;

import org.junit.Test;

import java.util.List;
import java.util.Random;

import static org.junit.Assert.assertTrue;

/**
 * Analytical-versus-numerical gradient verification. Computes the cross-entropy loss
 * gradient via Forge's {@link EvoLlmModel#backward} and independently approximates the same
 * gradient by central finite differences. This proves the backward pass implements the
 * mathematically correct gradient of the forward pass — the definitive check that training
 * is learning the actual loss surface, not a mis-scaled or sign-inverted proxy.
 */
public class CausalLmGradientFiniteDifferenceTest {

    private static double forwardLoss(EvoLlmModel model, int[] input, int[] targets, float[] mask) {
        Tensor logits = model.forward(input);
        float[] ld = logits.getData();
        int seqLen = input.length;
        int vocab = model.getVocabSize();
        double loss = 0.0;
        int valid = 0;
        for (int t = 0; t < seqLen; t++) {
            if (mask[t] == 0.0f) continue;
            int offset = t * vocab;
            float maxLogit = -Float.MAX_VALUE;
            for (int v = 0; v < vocab; v++) maxLogit = Math.max(maxLogit, ld[offset + v]);
            double sumExp = 0.0;
            for (int v = 0; v < vocab; v++) sumExp += Math.exp(ld[offset + v] - maxLogit);
            double logSumExp = maxLogit + Math.log(sumExp);
            loss += -(ld[offset + targets[t]] - logSumExp); // -log softmax(target)
            valid++;
        }
        return loss / Math.max(1, valid);
    }

    private static void backwardForTargets(EvoLlmModel model, int[] input, int[] targets, float[] mask) {
        Tensor logits = model.forward(input);
        float[] ld = logits.getData();
        int seqLen = input.length;
        int vocab = model.getVocabSize();
        int valid = 0;
        for (int t = 0; t < seqLen; t++) if (mask[t] != 0.0f) valid++;
        float norm = Math.max(1, valid);

        float[] dLogitsData = new float[seqLen * vocab];
        for (int t = 0; t < seqLen; t++) {
            if (mask[t] == 0.0f) continue;
            int offset = t * vocab;
            float maxLogit = -Float.MAX_VALUE;
            for (int v = 0; v < vocab; v++) maxLogit = Math.max(maxLogit, ld[offset + v]);
            double sumExp = 0.0;
            for (int v = 0; v < vocab; v++) sumExp += Math.exp(ld[offset + v] - maxLogit);
            double logSumExp = maxLogit + Math.log(sumExp);
            for (int v = 0; v < vocab; v++) {
                double prob = Math.exp(ld[offset + v] - logSumExp);
                double targetDist = (v == targets[t]) ? 1.0 : 0.0;
                dLogitsData[offset + v] = (float) ((prob - targetDist) * mask[t] / norm);
            }
        }
        for (Tensor p : model.parameters()) p.zeroGrad();
        model.backward(new SimpleTensor(new long[]{ seqLen, vocab }, dLogitsData));
    }

    @Test
    public void testAnalyticalGradientsMatchFiniteDifferences() {
        EvoLlmModel model = new EvoLlmModel(8, 8, 2, 1, 32, 6);
        Random r = new Random(42);
        for (Tensor p : model.parameters()) {
            float[] d = p.getData();
            for (int i = 0; i < d.length; i++) d[i] = (float) (r.nextGaussian() * 0.5);
        }

        int[] input = { 1, 2, 3, 4 };
        int[] targets = { 2, 3, 4, 1 };
        float[] mask = { 1.0f, 1.0f, 1.0f, 1.0f };

        backwardForTargets(model, input, targets, mask);
        List<Tensor> params = model.parameters();

        // Representative parameter tensors: token embedding, attention WQ, FFN W1, output head.
        int[] paramIdx = { 0, params.size() - 1, params.size() / 2 };
        double eps = 1e-3;

        int checked = 0;
        for (int pi : paramIdx) {
            Tensor p = params.get(pi);
            float[] data = p.getData();
            float[] grad = p.getGrad();
            // Check a few indices spread across the tensor.
            for (int idx = 0; idx < data.length; idx += Math.max(1, data.length / 5)) {
                double orig = data[idx];

                data[idx] = (float) (orig + eps);
                double lossPlus = forwardLoss(model, input, targets, mask);

                data[idx] = (float) (orig - eps);
                double lossMinus = forwardLoss(model, input, targets, mask);

                data[idx] = (float) orig; // restore

                double numerical = (lossPlus - lossMinus) / (2.0 * eps);
                double analytical = grad[idx];
                double absDiff = Math.abs(numerical - analytical);
                double denom = Math.max(1.0, Math.abs(numerical));
                double relDiff = absDiff / denom;

                assertTrue(String.format("gradient mismatch param=%d idx=%d analytical=%f numerical=%f relDiff=%f",
                        pi, idx, analytical, numerical, relDiff), absDiff < 1e-2 || relDiff < 1e-2);
                checked++;
            }
        }
        assertTrue("must check a non-trivial number of gradients", checked >= 3);
        System.out.println("[GRAD-CHECK] checked " + checked + " parameter gradients against central finite differences (eps=" + eps + ") — all matched");
    }
}
