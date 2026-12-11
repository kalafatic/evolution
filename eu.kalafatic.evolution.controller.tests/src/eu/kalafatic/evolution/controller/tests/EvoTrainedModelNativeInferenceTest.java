package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;

import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Loads an actual trained {@code .evo} artifact and runs the NATIVE EVO inference engine
 * (CPU, Java) deterministically — independent of Ollama / GGUF. This is the evidence that
 * establishes whether incoherent output originates in the trained weights themselves or is
 * introduced by export / Ollama decoding.
 *
 * <p>The artifact path is overridable via {@code -Devo.model.path=...}; the test is skipped
 * (not failed) when no artifact is present so it never breaks an artifact-less build.</p>
 */
public class EvoTrainedModelNativeInferenceTest {

    private static final String DEFAULT_MODEL_PATH =
            "/home/petr/workspace/forge-output/evo-aaa-v4736-e128-l7-h2-09122026-121334.evo";

    private static Path resolveModelPath() {
        String prop = System.getProperty("evo.model.path");
        if (prop != null && !prop.trim().isEmpty()) {
            return Paths.get(prop.trim());
        }
        return Paths.get(DEFAULT_MODEL_PATH);
    }

    @Test
    public void testNativeGreedyAndSampledGeneration() throws Exception {
        Path evoPath = resolveModelPath();
        Assume.assumeTrue("trained .evo artifact not present at " + evoPath, Files.exists(evoPath));

        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        String prompt = "What is a transformer model?";

        runAndPrint(engine, evoPath, prompt, "greedy", InferenceRequest.builder()
                .prompt(prompt).maxTokens(64).temperature(0.0f)
                .topP(1.0f).topK(0).repeatPenalty(1.0f).build());

        runAndPrint(engine, evoPath, prompt, "temp0.7", InferenceRequest.builder()
                .prompt(prompt).maxTokens(64).temperature(0.7f)
                .topP(1.0f).topK(0).repeatPenalty(1.0f).build());

        runAndPrint(engine, evoPath, prompt, "temp1.0", InferenceRequest.builder()
                .prompt(prompt).maxTokens(64).temperature(1.0f)
                .topP(1.0f).topK(0).repeatPenalty(1.0f).build());

        runAndPrint(engine, evoPath, prompt, "temp0.7-rep1.35", InferenceRequest.builder()
                .prompt(prompt).maxTokens(64).temperature(0.7f)
                .topP(0.5f).topK(20).repeatPenalty(1.35f).build());
    }

    private void runAndPrint(ReferenceEvoInferenceEngine engine, Path evoPath, String prompt,
                             String label, InferenceRequest request) throws Exception {
        InferenceResult result = engine.generateFromEvoFile(evoPath, request);
        assertNotNull("result must not be null for " + label, result);
        assertNotNull("generated text must not be null for " + label, result.getGeneratedText());
        System.out.println("[NATIVE-EVO][" + label + "] prompt='" + prompt + "'");
        System.out.println("[NATIVE-EVO][" + label + "] output='" + result.getGeneratedText() + "'");
        System.out.println("[NATIVE-EVO][" + label + "] tokens=" + result.getGeneratedTokenCount()
                + " termination=" + result.getTerminationReason());
    }

    @Test
    public void testNativeGenerationProducesTextAndLogitsAreFinite() throws Exception {
        Path evoPath = resolveModelPath();
        Assume.assumeTrue("trained .evo artifact not present at " + evoPath, Files.exists(evoPath));

        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        InferenceResult result = engine.generateFromEvoFile(evoPath, InferenceRequest.builder()
                .prompt("The capital of France is").maxTokens(32).temperature(0.0f)
                .topP(1.0f).topK(0).repeatPenalty(1.0f).build());

        assertNotNull(result);
        assertNotNull(result.getGeneratedText());
        assertFalse("greedy generation must produce some text", result.getGeneratedText().isEmpty());
        // A well-formed forward pass yields finite final logits (no NaN/Infinity divergence).
        if (result.getLastLogits() != null) {
            for (float v : result.getLastLogits().getData()) {
                assertTrue("logits must be finite", Float.isFinite(v));
            }
        }
        System.out.println("[NATIVE-EVO][finite-logits] output='" + result.getGeneratedText() + "'");
    }
}
