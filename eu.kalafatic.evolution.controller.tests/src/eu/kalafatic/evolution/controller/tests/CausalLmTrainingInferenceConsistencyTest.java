package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.inference.KVCache;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Training-versus-inference forward consistency: the native inference path uses a
 * KV-cached incremental forward ({@link EvoLlmModel#forwardWithCache}) while training uses
 * the full-sequence {@link EvoLlmModel#forward}. Both must produce identical logits for the
 * same token sequence, otherwise a model would be trained with one computation and decoded
 * with another — a divergence that would manifest as incoherent native output.
 */
public class CausalLmTrainingInferenceConsistencyTest {

    @Test
    public void testFullForwardMatchesKvCachedIncrementalForward() {
        EvoLlmModel model = new EvoLlmModel(16, 16, 2, 2, 64, 8);
        int[] sequence = { 1, 3, 5, 7, 2, 4, 6 };

        // Training path: full-sequence forward, all positions in one call.
        Tensor full = model.forward(sequence);
        assertEquals(sequence.length, full.getShape()[0]);
        assertEquals(model.getVocabSize(), full.getShape()[1]);

        // Inference path: incremental KV-cached forward, one token at a time.
        KVCache cache = new KVCache(2);
        Tensor last = null;
        for (int i = 0; i < sequence.length; i++) {
            last = model.forwardWithCache(new int[]{ sequence[i] }, cache);
        }

        // The final incremental logits must equal the last row of the full-sequence logits.
        float[] fullData = full.getData();
        float[] lastData = last.getData();
        int vocab = model.getVocabSize();
        assertEquals("incremental logits shape", vocab, lastData.length);

        int rowStart = (sequence.length - 1) * vocab;
        double maxAbsDiff = 0.0;
        for (int v = 0; v < vocab; v++) {
            double diff = Math.abs(fullData[rowStart + v] - lastData[v]);
            maxAbsDiff = Math.max(maxAbsDiff, diff);
        }
        assertTrue("training and inference logits must match (maxAbsDiff=" + maxAbsDiff + ")",
                maxAbsDiff < 1e-4);
    }

    @Test
    public void testForwardLastMatchesFullForwardLastRow() {
        EvoLlmModel model = new EvoLlmModel(16, 16, 2, 2, 64, 8);
        int[] sequence = { 2, 8, 4, 1, 9 };

        Tensor full = model.forward(sequence);
        Tensor last = model.forwardLast(sequence);

        float[] fullData = full.getData();
        float[] lastData = last.getData();
        int vocab = model.getVocabSize();
        int rowStart = (sequence.length - 1) * vocab;
        for (int v = 0; v < vocab; v++) {
            assertEquals("forwardLast must equal the last row of forward at v=" + v,
                    fullData[rowStart + v], lastData[v], 1e-5);
        }
    }
}
