package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Assume;
import org.junit.Test;

import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;

/**
 * Loads the REAL latest failed-run .evo artifact and generates natively, without retraining.
 * Comparing this output with the same model's Ollama/GGUF output isolates a training/model
 * defect from an export/runtime defect.
 */
public class ForgeRealArtifactInferenceTest {

    private static final Path EVO = Path.of(
            "/home/petr/workspace/forge-output/evo-aaa-v4736-e512-l3-h8-11122026-194252.evo");

    private static final String[] PROMPTS = {
            "Explain evolution genome data management in exactly one sentence.",
            "What is a transformer model?",
            "The water cycle begins when",
            "A river ecosystem depends on several interacting factors. The quality of the water"
    };

    @Test
    public void testNativeInferenceOnRealArtifact() throws Exception {
        Assume.assumeTrue("latest .evo artifact not present", Files.isRegularFile(EVO));
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        for (String prompt : PROMPTS) {
            InferenceRequest req = InferenceRequest.builder()
                    .prompt(prompt)
                    .maxTokens(80)
                    .temperature(0.0f)
                    .topP(1.0f)
                    .topK(0)
                    .repeatPenalty(1.0f)
                    .build();
            InferenceResult r = engine.generateFromEvoFile(EVO, req);
            assertNotNull(r);
            String text = r.getGeneratedText();
            System.out.println("[NATIVE-REAL] prompt=" + prompt);
            System.out.println("[NATIVE-REAL] output=" + text);
            System.out.println("[NATIVE-REAL] tokens=" + r.getGeneratedTokenCount()
                    + " reason=" + r.getTerminationReason());
            assertTrue("generation must produce tokens", r.getGeneratedTokenCount() > 0);
            assertNotNull(text);
        }
    }
}
