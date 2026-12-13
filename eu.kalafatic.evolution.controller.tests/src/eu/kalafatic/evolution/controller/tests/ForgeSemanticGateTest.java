package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;

/**
 * Positive/negative examples for the semantic generation gate. The gate must reject the
 * exact phrase-cycle observed in the failed 19-hour run, and accept ordinary coherent prose.
 */
public class ForgeSemanticGateTest {

    private static final String REAL_FAILING_OUTPUT =
            "This than you have a special number, you can be to find the same set of the same set "
            + "of the same set of the same set of the same set of the same set of the same set "
            + "of the same set of the same set of the same set of the same set";

    private static final String COHERENT_PROSE =
            "A river ecosystem depends on several interacting factors. Clean water supports fish, "
            + "insects and water plants. Healthy soil and sunlight help vegetation grow, and the "
            + "vegetation provides food and shelter for many animals.";

    @Test
    public void testRealWordSaladLoopIsRejected() {
        assertFalse("the observed phrase-cycle must fail the semantic gate",
                LLMDarwinEngine.isGenerationAcceptable(REAL_FAILING_OUTPUT));
    }

    @Test
    public void testCoherentProseIsAccepted() {
        assertTrue("ordinary coherent prose must pass the structural gate",
                LLMDarwinEngine.isGenerationAcceptable(COHERENT_PROSE));
    }

    @Test
    public void testEmptyAndControlAndRepeatedCharRejected() {
        assertFalse(LLMDarwinEngine.isGenerationAcceptable(""));
        assertFalse(LLMDarwinEngine.isGenerationAcceptable("   "));
        assertFalse(LLMDarwinEngine.isGenerationAcceptable("aaaaaaaaaaaaaaaa"));
        assertFalse(LLMDarwinEngine.isGenerationAcceptable("hello\u0006world this is text"));
    }
}
