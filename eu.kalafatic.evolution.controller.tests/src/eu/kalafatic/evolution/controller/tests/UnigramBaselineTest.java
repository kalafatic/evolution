package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.model.llm.UnigramBaseline;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the empirical unigram baseline. A model that merely predicts the token
 * frequency distribution must score the unigram cross-entropy, which is strictly below
 * the uniform baseline {@code ln(vocab)} for any skewed (realistic) distribution — so a
 * candidate must beat <em>this</em> baseline, not just the uniform one.
 */
public class UnigramBaselineTest {

    @Test
    public void testSkewedDistributionIsBelowUniformBaseline() {
        final int V = 16;
        // A heavily skewed corpus: token 0 dominates, token 1 rare, the rest unseen.
        int[][] train = new int[][] {
                {0, 0, 0, 0, 0, 0, 0, 0, 0, 0},
                {0, 0, 0, 0, 0, 0, 0, 0, 0, 0},
                {0, 0, 0, 0, 0, 0, 0, 0, 1, 0},
        };
        int[] valTargets = {0, 0, 0, 0, 1, 0, 0, 0};

        double unigramCE = UnigramBaseline.evaluate(train, valTargets, V);
        double uniformCE = Math.log(V);

        assertTrue("unigram cross-entropy must be finite", Double.isFinite(unigramCE));
        // For a distribution where token 0 is ~97% likely, unigram CE ≈ -ln(0.97) ≈ 0.03,
        // far below ln(16) ≈ 2.77.
        assertTrue("unigram CE (" + unigramCE + ") must be well below uniform CE (" + uniformCE + ")",
                unigramCE < uniformCE - 1.0);
    }

    @Test
    public void testUnseenValidationTokenIsFiniteViaSmoothing() {
        final int V = 8;
        int[][] train = new int[][] {{0, 0, 0, 0, 0}};
        // Token 7 is completely unseen in training; smoothing must keep -ln(p) finite.
        int[] valTargets = {7};

        double ce = UnigramBaseline.evaluate(train, valTargets, V);
        assertTrue("smoothed unigram CE for an unseen token must be finite, got " + ce,
                Double.isFinite(ce));
    }

    @Test
    public void testSmoothingProducesValidDistribution() {
        long[] counts = new long[] {0, 0, 0, 0};
        double[] probs = UnigramBaseline.smooth(counts, 1.0);
        double sum = 0;
        for (double p : probs) {
            assertTrue("probability must be positive", p > 0);
            sum += p;
        }
        assertEquals("smoothed distribution must sum to 1", 1.0, sum, 1e-9);
        // With zero counts and add-1 over 4 tokens, every token has probability 1/4.
        assertEquals(0.25, probs[0], 1e-9);
    }

    @Test
    public void testUniformTrainingIsEqualToUniformBaseline() {
        final int V = 4;
        // A perfectly uniform training distribution yields a uniform model, so its CE
        // should equal ln(V) (up to the Laplace smoothing on a large count).
        int[][] train = new int[1000][];
        for (int i = 0; i < 1000; i++) train[i] = new int[] {i % V};
        int[] valTargets = {0, 1, 2, 3};

        double ce = UnigramBaseline.evaluate(train, valTargets, V);
        assertEquals("uniform distribution CE ≈ ln(V)", Math.log(V), ce, 0.01);
    }
}
