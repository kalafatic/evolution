package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the degenerate-output detection used by Forge candidate screening and final
 * validation. A severely under-trained model collapses onto high-frequency function words
 * ("the the a be the ..."); the single-token-dominance heuristic alone does not catch this
 * because no one token exceeds 50% — the soup is spread across several function words. The
 * stopword-soup check closes that gap.
 */
public class DegenerateOutputValidationTest {

    @Test
    public void testStopwordSoupIsDetected() {
        // The exact December-9 production output that passed validation.
        assertTrue("pure function-word output must be flagged",
                LLMDarwinEngine.isDegenerateOutput("we a the be a the the a the a it this the a"));
        assertTrue(LLMDarwinEngine.isStopwordSoup("we a the be a the the a the a it this the a"));

        // The exact native-EVO sampled output recorded for the same model under
        // temperature 0.7 / repeat-penalty 1.35 (recorded by EvoTrainedModelNativeInferenceTest).
        assertTrue(LLMDarwinEngine.isDegenerateOutput(
                "the a the the we a this it the a the the the a a the the the the the a the the the the the a a a a the our a the a the the the the the a a the a the a the the a the the the the the the the the a the a the be a the"));
    }

    @Test
    public void testGreedyTokenCollapseIsDetected() {
        // Native greedy decoding (temperature 0) of the December-9 model collapsed onto a
        // single repeated token. This is caught by the single-token-dominance heuristic.
        String greedy = "the the the the the the the the the the the the the the the the "
                + "the the the the the the the the the the the the the the the the "
                + "the the the the the the the the the the the the the the the the "
                + "the the the the the the the the the the the the the the the the";
        assertTrue("greedy single-token collapse must be flagged",
                LLMDarwinEngine.isDegenerateOutput(greedy));
    }

    @Test
    public void testRepetitiveTokenSaladIsDetected() {
        assertTrue(LLMDarwinEngine.isDegenerateOutput("the the the and the the of the the the the"));
    }

    @Test
    public void testEmptyAndSingleCharAreDetected() {
        assertTrue(LLMDarwinEngine.isDegenerateOutput(""));
        assertTrue(LLMDarwinEngine.isDegenerateOutput("aaaa"));
    }

    @Test
    public void testNormalSentenceIsNotFlagged() {
        assertFalse("a normal sentence must not be flagged as degenerate",
                LLMDarwinEngine.isDegenerateOutput(
                        "A transformer model uses attention mechanisms to process sequences of tokens."));
        assertFalse(LLMDarwinEngine.isDegenerateOutput(
                "The optimizer updates the model weights using gradient descent."));
    }

    @Test
    public void testShortLegitimateAnswerIsNotFlagged() {
        // Below the 8-word minimum, so a terse but valid answer is never rejected.
        assertFalse(LLMDarwinEngine.isDegenerateOutput("It is a transformer."));
        assertFalse(LLMDarwinEngine.isDegenerateOutput("A transformer."));
    }

    @Test
    public void testMixedContentWithFunctionWordsIsNotFlagged() {
        // Function words can dominate a short clause without being degenerate; the
        // presence of several content words (number, set, original, special, first)
        // keeps this below the 75% threshold.
        assertFalse(LLMDarwinEngine.isDegenerateOutput(
                "=)$s, the Wewer to the number of a set. be the We the original and the special first the This"));
    }
}
