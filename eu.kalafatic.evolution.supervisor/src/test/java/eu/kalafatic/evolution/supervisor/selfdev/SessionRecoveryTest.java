package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.supervisor.selfdev.SelfDevCommand.Type;

/**
 * Supervisor restart recovery: durable sessions are discovered, interrupted
 * iterations never restart automatically, accepted commits are preserved, and
 * uncertain workspaces fail closed.
 */
public class SessionRecoveryTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void interruptedIterationBecomesRecoveryRequiredWithoutAutoStart() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-r1"));
        File base = tempFolder.newFolder("base-r1");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-r1"), 2, List.of());

        String sessionId;
        String commit;
        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "accepted-r1.txt", "ok\n"));
            harness.submit(sessionId, "Accepted before crash");
            harness.awaitAccepted(sessionId, 1, 20000);
            commit = String.valueOf(harness.engine(sessionId).status().get("lastAcceptedCommit"));
        }
        SelfDevSession crashed = SelfDevSession.load(new File(base,
                "self-dev-run/sessions/" + sessionId));
        crashed.setState(SessionState.WAITING_FOR_EVO.name());
        crashed.setStateReason("simulated crash during iteration");
        crashed.saveQuietly();

        SelfDevSessionManager recovered = new SelfDevSessionManager(base, source,
                new SessionTestHarness.MutableBuild(),
                new SessionTestHarness.MutableDelivery());
        recovered.recoverOnStartup();
        SelfDevSessionEngine engine = recovered.engine(sessionId);
        assertNotNull(engine);
        assertEquals(SessionState.RECOVERY_REQUIRED.name(), engine.status().get("state"));
        assertFalse("recovery must not start the loop", engine.isAlive());
        assertEquals("accepted commit must survive recovery", commit,
                engine.status().get("lastAcceptedCommit"));
        File workspace = new File(String.valueOf(engine.status().get("workspace")));
        assertTrue(new File(workspace, "accepted-r1.txt").exists());

        // Explicit acknowledgement is required; CONTINUE before RESUME is rejected.
        assertEquals("REJECTED", recovered.handleCommand(command(sessionId, Type.CONTINUE))
                .get("status"));
        assertEquals("COMPLETED", recovered.handleCommand(command(sessionId, Type.RESUME))
                .get("status"));
        assertEquals(SessionState.AWAITING_USER_DECISION.name(),
                engine.status().get("state"));
        assertEquals("COMPLETED", recovered.handleCommand(command(sessionId, Type.CONTINUE))
                .get("status"));
        assertEquals(SessionState.READY.name(), engine.status().get("state"));
    }

    @Test
    public void pendingManualAcceptanceSurvivesRestart() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-r2"));
        File base = tempFolder.newFolder("base-r2");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-r2"), 2, List.of());

        String sessionId;
        String baseline;
        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            baseline = String.valueOf(harness.engine(sessionId).status().get("baselineCommit"));
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "manual-r2.txt", "manual\n"));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("objective", "Manual semantic change");
            payload.put("manualAcceptance", true);
            payload.put("manualReason", "semantic review");
            harness.command(sessionId, Type.SUBMIT_TASK, payload, null);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 20000);
        }
        SelfDevSession awaiting = SelfDevSession.load(new File(base,
                "self-dev-run/sessions/" + sessionId));
        awaiting.setState(SessionState.AWAITING_USER_DECISION.name());
        awaiting.setStateReason("awaiting the manual decision");
        awaiting.saveQuietly();

        SelfDevSessionManager recovered = new SelfDevSessionManager(base, source,
                new SessionTestHarness.MutableBuild(),
                new SessionTestHarness.MutableDelivery());
        recovered.recoverOnStartup();
        SelfDevSessionEngine engine = recovered.engine(sessionId);
        assertEquals(SessionState.AWAITING_USER_DECISION.name(), engine.status().get("state"));
        assertEquals(Boolean.TRUE, engine.status().get("pendingManualAcceptance"));
        File workspace = new File(String.valueOf(engine.status().get("workspace")));
        assertEquals("pending change must not be committed before the decision",
                baseline, TestGit.head(workspace));
        assertTrue(new File(workspace, "manual-r2.txt").exists());

        Map<String, Object> accept = recovered.handleCommand(command(sessionId,
                Type.ACCEPT_ITERATION));
        assertEquals(accept.toString(), "COMPLETED", accept.get("status"));
        assertEquals(1, ((Number) engine.status().get("acceptedIterations")).intValue());
        assertFalse(baseline.equals(TestGit.head(workspace)));
    }

    @Test
    public void missingWorkspaceFailsClosed() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-r3"));
        File base = tempFolder.newFolder("base-r3");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-r3"), 2, List.of());

        String sessionId;
        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            SelfDevSession session = harness.engine(sessionId).getSession();
            session.setWorkspacePath(new File(base, "does-not-exist/workspace").getAbsolutePath());
            session.saveQuietly();
        }

        SelfDevSessionManager recovered = new SelfDevSessionManager(base, source,
                new SessionTestHarness.MutableBuild(),
                new SessionTestHarness.MutableDelivery());
        recovered.recoverOnStartup();
        SelfDevSessionEngine engine = recovered.engine(sessionId);
        assertEquals(SessionState.FAILED.name(), engine.status().get("state"));
        assertTrue(String.valueOf(engine.status().get("stateReason")).contains("workspace"));
        assertFalse(engine.isAlive());
    }

    @Test
    public void missingLastAcceptedCommitFailsClosed() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-r4"));
        File base = tempFolder.newFolder("base-r4");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-r4"), 2, List.of());

        String sessionId;
        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            SelfDevSession session = harness.engine(sessionId).getSession();
            session.setLastAcceptedCommit("0000000000000000000000000000000000000000");
            session.saveQuietly();
        }

        SelfDevSessionManager recovered = new SelfDevSessionManager(base, source,
                new SessionTestHarness.MutableBuild(),
                new SessionTestHarness.MutableDelivery());
        recovered.recoverOnStartup();
        SelfDevSessionEngine engine = recovered.engine(sessionId);
        assertEquals(SessionState.FAILED.name(), engine.status().get("state"));
        assertTrue(String.valueOf(engine.status().get("stateReason"))
                .contains("Last accepted commit"));
    }

    private static Map<String, Object> command(String sessionId, Type type) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("type", type.name());
        request.put("sessionId", sessionId);
        request.put("payload", new LinkedHashMap<>());
        return request;
    }
}
