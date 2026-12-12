package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.controller.adaptation.registry.DeploymentRegistry;
import eu.kalafatic.evolution.controller.adaptation.registry.DeploymentService;

/**
 * Deployment lifecycle tests: health-gated activation, explicit rollback, failed-activation
 * recovery, persistence across restart and missing-artifact handling. A fake smoke tester is
 * injected so the state machine is verified without depending on a 13 GB Ollama model.
 */
public class ForgeDeploymentLifecycleTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private JSONObject ollama(String name) {
        JSONObject o = new JSONObject();
        o.put("kind", "OLLAMA");
        o.put("modelName", name);
        o.put("jobId", "job-" + name);
        return o;
    }

    private JSONObject base() {
        JSONObject o = new JSONObject();
        o.put("kind", "BASE");
        o.put("modelName", "deepseek-coder-6.7b-base");
        o.put("modelPath", tmp.getRoot().toPath().resolve("base-model").toString());
        return o;
    }

    private void createBaseModelDir() throws Exception {
        Files.createDirectories(tmp.getRoot().toPath().resolve("base-model"));
    }

    private DeploymentService.SmokeTester passAll() {
        return name -> {
            JSONObject r = new JSONObject();
            r.put("passed", true);
            r.put("output", "OK");
            return r;
        };
    }

    private DeploymentService.SmokeTester failAll() {
        return name -> {
            JSONObject r = new JSONObject();
            r.put("passed", false);
            r.put("error", "simulated inference failure for " + name);
            return r;
        };
    }

    @Test
    public void testActivationSetsCurrentAndBaseAsPrevious() throws Exception {
        createBaseModelDir();
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep1").toPath());
        DeploymentService service = new DeploymentService(registry, passAll());

        JSONObject result = service.activate(ollama("model-a"), base());
        assertTrue("activation must succeed on a passed smoke test", result.getBoolean("activated"));

        JSONObject status = service.status();
        assertEquals("model-a", status.getJSONObject("current").getString("modelName"));
        assertEquals("BASE", status.getJSONObject("previous").getString("kind"));
        assertEquals(1, status.getJSONArray("history").length());
        assertEquals("ACTIVATED", status.getJSONArray("history").getJSONObject(0).getString("event"));
    }

    @Test
    public void testSecondActivationMakesFirstPrevious() throws Exception {
        createBaseModelDir();
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep2").toPath());
        DeploymentService service = new DeploymentService(registry, passAll());

        service.activate(ollama("model-a"), base());
        service.activate(ollama("model-b"), base());

        JSONObject status = service.status();
        assertEquals("model-b", status.getJSONObject("current").getString("modelName"));
        assertEquals("model-a", status.getJSONObject("previous").getString("modelName"));
    }

    @Test
    public void testRollbackRestoresPreviousAndIsReversible() throws Exception {
        createBaseModelDir();
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep3").toPath());
        DeploymentService service = new DeploymentService(registry, passAll());

        service.activate(ollama("model-a"), base());
        service.activate(ollama("model-b"), base());

        JSONObject rolled = service.rollback("tester", "regression");
        assertTrue("rollback must succeed when the target passes verification",
                rolled.getBoolean("rolledBack"));
        JSONObject status = rolled.getJSONObject("deployment");
        assertEquals("model-a", status.getJSONObject("current").getString("modelName"));
        assertEquals("model-b", status.getJSONObject("previous").getString("modelName"));
        assertEquals("ROLLED_BACK", status.getJSONArray("history")
                .getJSONObject(status.getJSONArray("history").length() - 1).getString("event"));

        // The rollback itself is reversible.
        JSONObject again = service.rollback("tester", "rollback was wrong");
        assertTrue(again.getBoolean("rolledBack"));
        assertEquals("model-b", again.getJSONObject("deployment")
                .getJSONObject("current").getString("modelName"));
    }

    @Test
    public void testFailedActivationDoesNotChangeActiveModel() throws Exception {
        createBaseModelDir();
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep4").toPath());
        DeploymentService pass = new DeploymentService(registry, passAll());
        pass.activate(ollama("model-a"), base());
        String before = pass.status().getJSONObject("current").getString("modelName");

        DeploymentService failing = new DeploymentService(registry, failAll());
        JSONObject result = failing.activate(ollama("broken-model"), base());
        assertFalse("failed smoke test must not activate", result.getBoolean("activated"));

        JSONObject status = failing.status();
        assertEquals("active model must be unchanged after failed activation",
                before, status.getJSONObject("current").getString("modelName"));
        JSONArray history = status.getJSONArray("history");
        assertEquals("ACTIVATION_FAILED", history.getJSONObject(history.length() - 1).getString("event"));
        assertEquals("broken-model", history.getJSONObject(history.length() - 1).getString("modelName"));
    }

    @Test
    public void testFailedRollbackKeepsActiveModel() throws Exception {
        createBaseModelDir();
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep5").toPath());
        DeploymentService pass = new DeploymentService(registry, passAll());
        pass.activate(ollama("model-a"), base());
        pass.activate(ollama("model-b"), base());

        DeploymentService failing = new DeploymentService(registry, failAll());
        JSONObject result = failing.rollback("tester", "target is broken");
        assertFalse("failed rollback target must not be activated", result.getBoolean("rolledBack"));
        assertEquals("active model must be unchanged after failed rollback",
                "model-b", failing.status().getJSONObject("current").getString("modelName"));
    }

    @Test
    public void testPersistenceAcrossRestart() throws Exception {
        createBaseModelDir();
        Path dir = tmp.newFolder("dep6").toPath();
        DeploymentService first = new DeploymentService(new DeploymentRegistry(dir), passAll());
        first.activate(ollama("model-a"), base());
        first.activate(ollama("model-b"), base());

        // Simulates an application restart: a brand-new registry reads the same directory.
        DeploymentRegistry reopened = new DeploymentRegistry(dir);
        JSONObject status = reopened.status();
        assertEquals("model-b", status.getJSONObject("current").getString("modelName"));
        assertEquals("model-a", status.getJSONObject("previous").getString("modelName"));
        assertEquals(2, status.getJSONArray("history").length());
        assertTrue("deployment history must be persisted", Files.isRegularFile(reopened.file()));
    }

    @Test
    public void testRollbackWithoutPreviousIsRejected() throws Exception {
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep7").toPath());
        DeploymentService service = new DeploymentService(registry, passAll());
        try {
            service.rollback("tester", "nothing to roll back to");
            fail("rollback without a previous deployment must throw");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().toLowerCase().contains("previous"));
        }
    }

    @Test
    public void testMissingBaseModelPathBlocksRollback() throws Exception {
        // No base-model directory is created for this test.
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep8").toPath());
        DeploymentService service = new DeploymentService(registry, passAll());
        service.activate(ollama("model-a"), base());

        JSONObject result = service.rollback("tester", "base is missing");
        assertFalse("missing base artifact must block rollback", result.getBoolean("rolledBack"));
        assertEquals("model-a", result.getJSONObject("deployment")
                .getJSONObject("current").getString("modelName"));
    }

    @Test
    public void testMissingBaseArtifactFailsActivationOfBaseCandidate() throws Exception {
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep9").toPath());
        DeploymentService service = new DeploymentService(registry, passAll());
        JSONObject missing = base();
        JSONObject result = service.activate(missing, null);
        assertFalse("a BASE candidate whose path is missing must not activate", result.getBoolean("activated"));
        assertNull("no active model may be fabricated", service.status().optJSONObject("current"));
    }

    @Test
    public void testHistoryIsBounded() throws Exception {
        createBaseModelDir();
        DeploymentRegistry registry = new DeploymentRegistry(tmp.newFolder("dep10").toPath());
        DeploymentService service = new DeploymentService(registry, passAll());
        for (int i = 0; i < 520; i++) {
            service.activate(ollama("model-" + i), base());
        }
        int size = service.status().getJSONArray("history").length();
        assertTrue("history must be bounded, was " + size, size <= 500);
    }
}
