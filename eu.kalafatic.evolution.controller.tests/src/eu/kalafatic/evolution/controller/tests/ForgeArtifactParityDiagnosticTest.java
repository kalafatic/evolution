package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Assume;
import org.junit.Test;

import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;

/**
 * Compares the SAME trained model loaded from three representations:
 *   1. forge-output .evo (what was exported/registered)
 *   2. checkpoint directory (raw weights.bin)
 *   3. checkpoint .evo
 *
 * If (2) is coherent and (1)/(3) are not, the artifact round-trip is corrupt.
 * If all three are incoherent, the trained model itself is incoherent.
 */
public class ForgeArtifactParityDiagnosticTest {

    private static final String NAME = "evo-aaa-v4736-e512-l3-h8-11122026-194252";
    private static final Path FORGE_EVO = Path.of("/home/petr/workspace/forge-output/" + NAME + ".evo");
    private static final Path CHECKPOINT_DIR = Path.of("/home/petr/workspace/forge-output/checkpoint/" + NAME);
    private static final Path CHECKPOINT_EVO = CHECKPOINT_DIR.resolve(NAME + ".evo");

    private static final String PROMPT =
            "A river ecosystem depends on several interacting factors. The quality of the water";

    private String generate(Path source, String label) throws Exception {
        if (!Files.exists(source)) return "<missing: " + source + ">";
        EvoModelArtifact artifact = EvoModelArtifact.load(source);
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        InferenceRequest req = InferenceRequest.builder()
                .prompt(PROMPT).maxTokens(40)
                .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
        InferenceResult r = engine.generateFromArtifact(artifact, req, null);
        String out = r.getGeneratedText();
        System.out.println("[PARITY] " + label + " -> " + out);
        return out;
    }

    @Test
    public void testArtifactRoundTripParity() throws Exception {
        Assume.assumeTrue("artifacts missing", Files.exists(FORGE_EVO) || Files.exists(CHECKPOINT_DIR));
        String forge = generate(FORGE_EVO, "forge-output .evo");
        String dir = generate(CHECKPOINT_DIR, "checkpoint dir (raw weights)");
        String ckEvo = generate(CHECKPOINT_EVO, "checkpoint .evo");
        System.out.println("[PARITY] forge==checkpointDir: " + forge.equals(dir));
        System.out.println("[PARITY] checkpointDir==checkpointEvo: " + dir.equals(ckEvo));
        // This diagnostic always "passes"; the printed comparison is the evidence.
        assertNotNull(forge);
        assertNotNull(dir);
        assertNotNull(ckEvo);
    }
}
