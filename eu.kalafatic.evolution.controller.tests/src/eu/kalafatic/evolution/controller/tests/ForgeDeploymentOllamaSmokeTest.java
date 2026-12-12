package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.controller.adaptation.registry.DeploymentRegistry;
import eu.kalafatic.evolution.controller.adaptation.registry.DeploymentService;
import eu.kalafatic.evolution.controller.adaptation.registry.OllamaSmokeTester;
import eu.kalafatic.evolution.controller.manager.OllamaManager;

/**
 * Live integration test for the health-gated activation path. It uses the same
 * {@link OllamaSmokeTester} as production and the already-registered adapted GGUF, so
 * activation and rollback are proven with real inference rather than a fake.
 */
public class ForgeDeploymentOllamaSmokeTest {

    private static final String MODEL = "deepseek-coder-6.7b-base-adapted:latest";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /**
     * The smoke test loads a 13 GB model into Ollama. It must be unloaded afterwards so a
     * later GPU test in the same JVM does not offload its weights to CPU and produce NaN.
     */
    @After
    public void unloadAfterTest() {
        try {
            OllamaManager.getInstance().getService(OllamaSmokeTester.DEFAULT_URL)
                    .unloadModelEx(MODEL);
        } catch (Exception ignored) {
            // Best effort; the test already reports the real smoke-test outcome.
        }
    }

    @Test
    public void testLiveSmokeActivationAndRollback() throws Exception {
        OllamaSmokeTester tester = new OllamaSmokeTester();
        JSONObject smoke = tester.test(MODEL);
        // If Ollama is down or the adapted model was removed, the live path cannot run.
        // This is reported as a skip, never as a pass.
        Assume.assumeTrue("Live activation skipped: adapted model is not registered in Ollama. smoke=" + smoke,
                smoke.optBoolean("present"));
        assertTrue("Live inference smoke test must pass: " + smoke, smoke.optBoolean("passed"));

        Path baseDir = tmp.getRoot().toPath().resolve("base-model");
        Files.createDirectories(baseDir);
        JSONObject baseRef = new JSONObject()
                .put("kind", "BASE")
                .put("modelName", "deepseek-coder-6.7b-base")
                .put("modelPath", baseDir.toString());
        JSONObject candidate = new JSONObject()
                .put("kind", "OLLAMA")
                .put("modelName", MODEL)
                .put("jobId", "live-smoke-test");

        DeploymentService service = new DeploymentService(
                new DeploymentRegistry(tmp.newFolder("deployments").toPath()), tester);
        JSONObject activated = service.activate(candidate, baseRef);
        assertTrue("Live activation must succeed: " + activated, activated.getBoolean("activated"));
        assertEquals(MODEL, service.status().getJSONObject("current").getString("modelName"));

        JSONObject rolled = service.rollback("integration-test", "live rollback verification");
        assertTrue("Live rollback must succeed: " + rolled, rolled.getBoolean("rolledBack"));
        assertEquals("BASE", rolled.getJSONObject("deployment").getJSONObject("current").getString("kind"));
    }
}
