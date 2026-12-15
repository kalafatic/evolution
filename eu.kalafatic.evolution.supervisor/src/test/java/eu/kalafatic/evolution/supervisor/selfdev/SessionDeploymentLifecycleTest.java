package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The Supervisor iteration must stop EVO before building, deploy and start the
 * new version, verify runtime health, and only then commit. Rejections after the
 * stop must restore the last accepted build/deployment.
 */
public class SessionDeploymentLifecycleTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void acceptedIterationRunsTheFullStopBuildDeployStartVerifyCommitCycle() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-deploy-ok"));
        File base = tempFolder.newFolder("base-deploy-ok");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-deploy-ok"), 2, List.of());
        SessionTestHarness.MutableDeployment deployment = new SessionTestHarness.MutableDeployment();
        deployment.iterationEvidence = passing;

        try (SessionTestHarness harness = new SessionTestHarness(base, source, deployment)) {
            harness.build.reset(passing);
            Map<String, Object> start = new LinkedHashMap<>();
            start.put("evoPid", ProcessHandle.current().pid());
            start.put("evoPort", 28080);
            start.put("evoCommandLine", "java -jar evo-launcher.jar");
            String sessionId = harness.startSession(start);
            harness.awaitState(sessionId, SessionState.READY, 20000);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "deployed.txt", "deployed\n"));
            harness.submit(sessionId, "Deployable task");
            harness.awaitAccepted(sessionId, 1, 20000);

            assertEquals("stop -> build -> deploy -> start -> verify -> commit",
                    List.of("stop", "build", "deploy", "start", "verify", "commit"),
                    deployment.calls);
            assertNotNull("the handover process must be passed to the stop",
                    deployment.stoppedHint);
            assertEquals(ProcessHandle.current().pid(), deployment.stoppedHint.pid());
            assertEquals(28080, deployment.stoppedHint.port());
            assertNull("the Supervisor owns EVO after the first stop",
                    harness.engine(sessionId).getSession().evoHint());
            assertTrue("accepted commit must be recorded: " + deployment.lastAcceptedCommit,
                    deployment.lastAcceptedCommit != null
                            && !deployment.lastAcceptedCommit.isBlank());
        }
    }

    @Test
    public void rejectedIterationRestoresTheLastAcceptedDeployment() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-deploy-fail"));
        File base = tempFolder.newFolder("base-deploy-fail");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-deploy-fail"), 2, List.of());
        BuildTestEvidence failing = SessionTestHarness.evidence(
                tempFolder.newFolder("f-deploy-fail"), 2, List.of("t1"));
        SessionTestHarness.MutableDeployment deployment = new SessionTestHarness.MutableDeployment();
        deployment.iterationEvidence = failing;
        deployment.restoreEvidence = passing;

        try (SessionTestHarness harness = new SessionTestHarness(base, source, deployment)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "rejected.txt", "rejected\n"));
            harness.submit(sessionId, "Rejected deployable task");
            harness.awaitRejected(sessionId, 1, 20000);
            awaitTrue(() -> deployment.calls.size() >= 10, 20000);

            assertEquals("stop -> build -> deploy -> start -> verify -> restore",
                    List.of("stop", "build", "deploy", "start", "verify",
                            "restore", "build", "deploy", "start", "verify"),
                    deployment.calls);
        }
    }

    @Test
    public void failedStartIsRejectedAndTheAcceptedDeploymentIsRestored() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-deploy-start"));
        File base = tempFolder.newFolder("base-deploy-start");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-deploy-start"), 2, List.of());
        SessionTestHarness.MutableDeployment deployment = new SessionTestHarness.MutableDeployment();
        deployment.iterationEvidence = passing;
        deployment.restoreEvidence = passing;

        try (SessionTestHarness harness = new SessionTestHarness(base, source, deployment)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            // The iteration start (#1) fails; the restore start (#2) must succeed.
            deployment.failStartAt = 1;

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "start-fail.txt", "x\n"));
            harness.submit(sessionId, "Start failure task");
            harness.awaitRejected(sessionId, 1, 20000);
            awaitTrue(() -> deployment.calls.contains("restore") && deployment.starts >= 2, 20000);

            assertEquals(0, ((Number) harness.engine(sessionId).status()
                    .get("acceptedIterations")).intValue());
            assertTrue("restore must be attempted: " + deployment.calls,
                    deployment.calls.contains("restore"));
            assertEquals("failed iteration start + restored start: " + deployment.calls,
                    2, deployment.starts);
        }
    }

    private static void awaitTrue(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertTrue("timed out waiting for deployment lifecycle", condition.getAsBoolean());
    }
}
