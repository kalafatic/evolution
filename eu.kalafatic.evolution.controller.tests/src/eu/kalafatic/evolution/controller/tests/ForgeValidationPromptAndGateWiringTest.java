package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for the Forge validation-prompt contract and gate evidence wiring:
 * generation validation must wrap raw prompts in the exact conversation template the
 * trainer uses, so an out-of-distribution bare prompt can no longer produce a misleading
 * "empty response" failure.
 */
public class ForgeValidationPromptAndGateWiringTest {

    @Test
    public void conversationPromptMatchesTrainingTemplate() {
        assertEquals("### user:\nWhat is a transformer model?\n\n### assistant:\n",
                LLMDarwinEngine.buildConversationPrompt("What is a transformer model?"));
        // A trailing newline must not be doubled.
        assertEquals("### user:\nHello\n\n### assistant:\n",
                LLMDarwinEngine.buildConversationPrompt("Hello\n"));
        assertEquals("### user:\n\n\n### assistant:\n",
                LLMDarwinEngine.buildConversationPrompt(""));
        assertEquals("### user:\n\n\n### assistant:\n",
                LLMDarwinEngine.buildConversationPrompt(null));
    }

    @Test
    public void wrappedPromptContainsRoleMarkersAndUserMessage() {
        String wrapped = LLMDarwinEngine.buildConversationPrompt("Explain evolution genome data management.");
        assertTrue(wrapped.startsWith("### user:\n"));
        assertTrue(wrapped.contains("Explain evolution genome data management."));
        assertTrue(wrapped.endsWith("### assistant:\n"));
    }
}
