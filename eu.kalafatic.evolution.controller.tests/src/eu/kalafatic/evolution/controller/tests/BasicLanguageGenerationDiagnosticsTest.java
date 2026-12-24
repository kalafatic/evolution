package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.quality.BasicLanguageGenerationDiagnostics;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Deterministic contract test for the basic language-generation diagnostic suite. */
public class BasicLanguageGenerationDiagnosticsTest {

    @Test
    public void suiteContainsTheSixFixedPromptsAndProducesDeterministicMetrics() {
        List<BasicLanguageGenerationDiagnostics.Prompt> prompts =
                BasicLanguageGenerationDiagnostics.defaultPrompts();
        assertEquals(6, prompts.size());
        assertEquals("Hi!", prompts.get(0).prompt);
        assertEquals("How are you?", prompts.get(1).prompt);
        assertEquals("Today is a beautiful day.", prompts.get(2).prompt);
        assertEquals("The capital of France is", prompts.get(3).prompt);
        assertEquals("Tell me something about computers.", prompts.get(4).prompt);
        assertEquals("A dog is an animal. A cat is an animal. What is a dog?", prompts.get(5).prompt);

        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train("Hi! How are you? Today is a beautiful day. The capital of France is Paris. "
                + "Tell me something about computers. A dog is an animal. A cat is an animal. What is a dog? "
                + "Dogs are animals and cats are animals. Computers use hardware and software.", 256);
        tokenizer.compactToRealVocabulary();
        EvoLlmModel model = new EvoLlmModel(tokenizer.getVocabSize(), 16, 1, 1, 32, 128, "rope");
        BasicLanguageGenerationDiagnostics.Settings settings =
                BasicLanguageGenerationDiagnostics.Settings.greedy(8);

        BasicLanguageGenerationDiagnostics.Report a =
                BasicLanguageGenerationDiagnostics.run(model, tokenizer, settings);
        BasicLanguageGenerationDiagnostics.Report b =
                BasicLanguageGenerationDiagnostics.run(model, tokenizer, settings);

        assertNotNull(a);
        assertEquals(6, a.cases.size());
        assertEquals(6, a.toJsonArray().length());
        for (int i = 0; i < a.cases.size(); i++) {
            BasicLanguageGenerationDiagnostics.CaseResult ca = a.cases.get(i);
            BasicLanguageGenerationDiagnostics.CaseResult cb = b.cases.get(i);
            assertEquals("prompt id", prompts.get(i).id, ca.id);
            assertEquals("same prompt", prompts.get(i).prompt, ca.prompt);
            assertEquals("greedy repeatability", ca.generatedText, cb.generatedText);
            assertEquals("greedy token repeatability", ca.tokenCount, cb.tokenCount);
            assertTrue("duration must be non-negative", ca.durationMs >= 0);
            assertTrue("tokens/sec must be finite and non-negative",
                    Double.isFinite(ca.tokensPerSecond) && ca.tokensPerSecond >= 0.0);
            assertTrue("repetition metrics in [0,1]",
                    ca.repeatedTokenFraction >= 0 && ca.repeatedTokenFraction <= 1
                            && ca.bigramRepetitionRatio >= 0 && ca.bigramRepetitionRatio <= 1
                            && ca.trigramRepetitionRatio >= 0 && ca.trigramRepetitionRatio <= 1
                            && ca.maxRepeatedTokenRunFraction >= 0 && ca.maxRepeatedTokenRunFraction <= 1);
            assertNotNull(ca.termination);
            assertNotNull(ca.semanticAssessment);
            assertNotNull(ca.toJson());
        }
    }
}
