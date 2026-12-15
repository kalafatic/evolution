package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.supervisor.selfdev.SelfDevCommand.Type;

/**
 * Persistent session lifecycle: one sandbox, many iterations, local commits,
 * iteration-scoped rollback, user commands, durability and explicit push.
 */
public class SelfDevSessionLifecycleTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void oneSessionOneWorkspaceAccumulatesAcceptedCommits() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-1"));
        String sourceHead = TestGit.head(source);
        File base = tempFolder.newFolder("base-1");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-1"), 3, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);

            Map<String, Object> status = harness.engine(sessionId).status();
            String workspacePath = String.valueOf(status.get("workspace"));
            String baseline = String.valueOf(status.get("baselineCommit"));
            assertNotNull(workspacePath);
            assertNotEquals("null", workspacePath);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "src/App.java",
                            "public class App { /* iteration " + iteration + " */ }\n"));
            harness.submit(sessionId, "Implement iteration one");
            harness.awaitAccepted(sessionId, 1, 20000);
            harness.submit(sessionId, "Implement iteration two");
            harness.awaitAccepted(sessionId, 2, 20000);

            Map<String, Object> stop = harness.command(sessionId, Type.STOP,
                    new LinkedHashMap<>(), null);
            assertEquals("COMPLETED", stop.get("status"));
            harness.awaitState(sessionId, SessionState.STOPPED, 10000);

            File workspace = new File(workspacePath);
            assertTrue(new File(workspace, ".git").exists());
            String head = TestGit.head(workspace);
            assertNotEquals(baseline, head);
            assertEquals("2",
                    TestGit.run(workspace, "git", "rev-list", "--count", baseline + "..HEAD").trim());
            assertTrue("workspace must be clean after accepted commits", TestGit.status(workspace).isEmpty());
            assertEquals("source repository must be untouched", sourceHead, TestGit.head(source));
            assertTrue(TestGit.status(source).isEmpty());

            // One persistent clone for the whole session.
            assertEquals(1, countWorkspaceClones(new File(base,
                    "self-dev-run/sessions/" + sessionId)));
            Map<String, Object> engineStatus = harness.engine(sessionId).status();
            assertEquals(2, ((Number) engineStatus.get("acceptedIterations")).intValue());
            assertEquals(0, ((Number) engineStatus.get("rejectedIterations")).intValue());
        }
    }

    @Test
    public void failedIterationRollsBackOnlyItselfAndNextStartsFromLastAccepted() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-2"));
        File base = tempFolder.newFolder("base-2");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-2"), 3, List.of());
        BuildTestEvidence failing = SessionTestHarness.evidence(tempFolder.newFolder("f-2"),
                3, List.of("t2"));

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "one.txt", "one\n"));
            harness.submit(sessionId, "Add one");
            harness.awaitAccepted(sessionId, 1, 20000);
            String commit1 = ((String) harness.engine(sessionId).status().get("lastAcceptedCommit"));

            harness.build.enqueue(failing);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "two.txt", "two\n"));
            harness.submit(sessionId, "Add two (will regress)");
            harness.awaitRejected(sessionId, 1, 20000);

            File workspaceDir = new File(String.valueOf(
                    harness.engine(sessionId).status().get("workspace")));
            assertEquals("failed iteration must roll back to the last accepted commit",
                    commit1, TestGit.head(workspaceDir));
            assertFalse(new File(workspaceDir, "two.txt").exists());
            assertTrue(new File(workspaceDir, "one.txt").exists());
            assertTrue(TestGit.status(workspaceDir).isEmpty());
            assertEquals(1, ((Number) harness.engine(sessionId).status()
                    .get("acceptedIterations")).intValue());

            harness.build.enqueue(passing);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "three.txt", "three\n"));
            harness.submit(sessionId, "Add three");
            harness.awaitAccepted(sessionId, 2, 20000);

            assertNotEquals(commit1, TestGit.head(workspaceDir));
            assertEquals("next accepted iteration must start from the last accepted commit",
                    "1", TestGit.run(workspaceDir, "git", "rev-list", "--count",
                            commit1 + "..HEAD").trim());
            assertTrue(new File(workspaceDir, "one.txt").exists());
            assertTrue(new File(workspaceDir, "three.txt").exists());
            assertFalse(new File(workspaceDir, "two.txt").exists());
        }
    }

    @Test
    public void pauseStopsSchedulingAndResumeReusesTheSameWorkspace() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-3"));
        File base = tempFolder.newFolder("base-3");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-3"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            String workspaceBefore = String.valueOf(
                    harness.engine(sessionId).status().get("workspace"));

            Map<String, Object> pause = harness.command(sessionId, Type.PAUSE,
                    new LinkedHashMap<>(), null);
            assertEquals(pause.toString(), "COMPLETED", pause.get("status"));
            harness.awaitState(sessionId, SessionState.PAUSED, 10000);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "paused.txt", "x\n"));
            harness.submit(sessionId, "Run only after resume");
            harness.awaitNoAcceptedFor(sessionId, 1200);

            Map<String, Object> resume = harness.command(sessionId, Type.RESUME,
                    new LinkedHashMap<>(), null);
            assertEquals("COMPLETED", resume.get("status"));
            harness.awaitAccepted(sessionId, 1, 20000);
            assertEquals("resume must reuse the same persistent workspace", workspaceBefore,
                    String.valueOf(harness.engine(sessionId).status().get("workspace")));
        }
    }

    @Test
    public void cancelIterationRollsBackWithoutLosingAcceptedCommits() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-4"));
        File base = tempFolder.newFolder("base-4");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-4"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "accepted.txt", "ok\n"));
            harness.submit(sessionId, "Accepted work");
            harness.awaitAccepted(sessionId, 1, 20000);
            String acceptedCommit = String.valueOf(
                    harness.engine(sessionId).status().get("lastAcceptedCommit"));

            harness.delivery.runningForever(true);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "cancelled.txt", "no\n"));
            harness.submit(sessionId, "Long running work");
            harness.await(sessionId, status -> "WAITING_FOR_EVO".equals(status.get("state")),
                    20000);

            Map<String, Object> cancel = harness.command(sessionId, Type.CANCEL_ITERATION,
                    new LinkedHashMap<>(), null);
            assertEquals("ACCEPTED", cancel.get("status"));
            harness.awaitRejected(sessionId, 1, 20000);
            harness.awaitState(sessionId, SessionState.READY, 10000);

            File workspace = new File(String.valueOf(
                    harness.engine(sessionId).status().get("workspace")));
            assertEquals(acceptedCommit, TestGit.head(workspace));
            assertFalse(new File(workspace, "cancelled.txt").exists());
            assertTrue(new File(workspace, "accepted.txt").exists());
            assertEquals(1, ((Number) harness.engine(sessionId).status()
                    .get("acceptedIterations")).intValue());
            assertTrue(harness.delivery.cancelled());
        }
    }

    @Test
    public void manualAcceptanceNeverCommitsWithoutAnExplicitDecision() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-5"));
        File base = tempFolder.newFolder("base-5");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-5"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            String baseline = String.valueOf(harness.engine(sessionId).status().get("baselineCommit"));

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "manual.txt", "manual\n"));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("objective", "Implement a semantically judged change");
            payload.put("manualAcceptance", true);
            payload.put("manualReason", "semantic review required");
            harness.command(sessionId, Type.SUBMIT_TASK, payload, null);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 20000);

            File workspace = new File(String.valueOf(
                    harness.engine(sessionId).status().get("workspace")));
            assertEquals("no commit before the user decision", baseline, TestGit.head(workspace));
            assertEquals(0, ((Number) harness.engine(sessionId).status()
                    .get("acceptedIterations")).intValue());

            Map<String, Object> accept = harness.command(sessionId, Type.ACCEPT_ITERATION,
                    new LinkedHashMap<>(), null);
            assertEquals("COMPLETED", accept.get("status"));
            harness.awaitAccepted(sessionId, 1, 20000);
            assertNotEquals(baseline, TestGit.head(workspace));

            String commit1 = TestGit.head(workspace);
            harness.delivery.onSubmit((iteration, workspace2) ->
                    SessionTestHarness.write(workspace2, "manual2.txt", "manual2\n"));
            harness.command(sessionId, Type.SUBMIT_TASK, payload, null);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 20000);
            Map<String, Object> reject = harness.command(sessionId, Type.REJECT_ITERATION,
                    new LinkedHashMap<>(), null);
            assertEquals("COMPLETED", reject.get("status"));
            harness.awaitRejected(sessionId, 1, 20000);
            harness.awaitState(sessionId, SessionState.READY, 10000);
            assertEquals(commit1, TestGit.head(workspace));
            assertFalse(new File(workspace, "manual2.txt").exists());
        }
    }

    @Test
    public void limitsTerminateSchedulingAndCanBeRaisedExplicitly() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-6"));
        File base = tempFolder.newFolder("base-6");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-6"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("limits", Map.of("maxIterations", 1));
            Map<String, Object> start = harness.command(null, Type.START, payload, null);
            String sessionId = String.valueOf(start.get("sessionId"));
            harness.awaitState(sessionId, SessionState.READY, 20000);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "limit-" + iteration + ".txt",
                            "iteration " + iteration + "\n"));
            harness.submit(sessionId, "First task");
            harness.submit(sessionId, "Second task");
            harness.awaitAccepted(sessionId, 1, 20000);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 20000);
            Map<String, Object> status = harness.engine(sessionId).status();
            assertTrue(String.valueOf(status.get("terminationReason")).contains("Maximum iterations"));
            assertEquals(1, ((Number) status.get("queuedTasks")).intValue());

            Map<String, Object> limits = new LinkedHashMap<>();
            limits.put("maxIterations", 2);
            assertEquals("COMPLETED", harness.command(sessionId, Type.LIMITS, limits, null)
                    .get("status"));
            assertEquals("COMPLETED", harness.command(sessionId, Type.CONTINUE,
                    new LinkedHashMap<>(), null).get("status"));
            harness.awaitAccepted(sessionId, 2, 20000);
        }
    }

    @Test
    public void commandsAreIdempotentAndSessionsSurviveRestart() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-7"));
        File base = tempFolder.newFolder("base-7");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-7"), 2, List.of());

        String sessionId;
        String firstCommandId;
        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            Map<String, Object> start = harness.commandWithId(null, Type.START,
                    new LinkedHashMap<>(), "start-cmd-1");
            sessionId = String.valueOf(start.get("sessionId"));
            Map<String, Object> startReplay = harness.commandWithId(null, Type.START,
                    new LinkedHashMap<>(), "start-cmd-1");
            assertEquals(sessionId, String.valueOf(startReplay.get("sessionId")));
            assertEquals(Boolean.TRUE, startReplay.get("replayed"));
            harness.awaitState(sessionId, SessionState.READY, 20000);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("objective", "Idempotent task");
            Map<String, Object> first = harness.command(sessionId, Type.SUBMIT_TASK, payload, "key-1");
            firstCommandId = String.valueOf(first.get("commandId"));
            Map<String, Object> replay = harness.command(sessionId, Type.SUBMIT_TASK, payload, "key-1");
            assertEquals(firstCommandId, String.valueOf(replay.get("commandId")));
            assertEquals(Boolean.TRUE, replay.get("replayed"));

            Map<String, Object> byId = harness.commandWithId(sessionId, Type.STATUS,
                    new LinkedHashMap<>(), firstCommandId);
            assertEquals(firstCommandId, String.valueOf(byId.get("commandId")));
            assertEquals(Boolean.TRUE, byId.get("replayed"));
        }

        // Simulate a Supervisor restart while the session was active.
        SelfDevSession session = SelfDevSession.load(new File(base,
                "self-dev-run/sessions/" + sessionId));
        session.setState(SessionState.WAITING_FOR_EVO.name());
        session.saveQuietly();

        SelfDevSessionManager restarted = new SelfDevSessionManager(base, source, new SessionTestHarness.MutableBuild(),
                new SessionTestHarness.MutableDelivery());
        restarted.recoverOnStartup();
        SelfDevSessionEngine engine = restarted.engine(sessionId);
        assertNotNull("session must be discovered after restart", engine);
        harnessAssert(engine, sessionId);
    }

    private void harnessAssert(SelfDevSessionEngine engine, String sessionId) {
        assertEquals(sessionId, engine.getSession().getSessionId());
        assertEquals(SessionState.RECOVERY_REQUIRED.name(), engine.status().get("state"));
        assertFalse("recovery must not start an iteration automatically", engine.isAlive());
        assertTrue(engine.events(0, 1000).size() > 0);
        assertNotNull(engine.status().get("lastAcceptedCommit"));
    }

    @Test
    public void concurrentSessionsRemainIsolated() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-8"));
        String sourceHead = TestGit.head(source);
        File base = tempFolder.newFolder("base-8");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-8"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String first = harness.startSession();
            String second = harness.startSession();
            harness.awaitState(first, SessionState.READY, 20000);
            harness.awaitState(second, SessionState.READY, 20000);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace,
                            "concurrent-" + workspace.getName() + ".txt", "x\n"));
            harness.submit(first, "First session task");
            harness.submit(second, "Second session task");
            harness.awaitAccepted(first, 1, 20000);
            harness.awaitAccepted(second, 1, 20000);

            File workspaceOne = new File(String.valueOf(
                    harness.engine(first).status().get("workspace")));
            File workspaceTwo = new File(String.valueOf(
                    harness.engine(second).status().get("workspace")));
            assertNotEquals(workspaceOne.getCanonicalPath(), workspaceTwo.getCanonicalPath());
            assertNotEquals(TestGit.head(workspaceOne), TestGit.head(workspaceTwo));
            assertTrue(TestGit.status(workspaceOne).isEmpty());
            assertTrue(TestGit.status(workspaceTwo).isEmpty());
            assertEquals(sourceHead, TestGit.head(source));
        }
    }

    @Test
    public void finishWithoutPushPreservesWorkspaceAndAcceptedCommits() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-10"));
        File base = tempFolder.newFolder("base-10");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-10"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "final.txt", "keep me\n"));
            harness.submit(sessionId, "Work to preserve");
            harness.awaitAccepted(sessionId, 1, 20000);
            String commit = String.valueOf(
                    harness.engine(sessionId).status().get("lastAcceptedCommit"));

            harness.command(sessionId, Type.STOP, new LinkedHashMap<>(), null);
            harness.awaitState(sessionId, SessionState.STOPPED, 10000);

            Map<String, Object> finalize = harness.command(sessionId, Type.FINALIZE,
                    new LinkedHashMap<>(), null);
            assertEquals(finalize.toString(), "COMPLETED", finalize.get("status"));
            harness.awaitState(sessionId, SessionState.COMPLETED, 10000);

            File sessionDir = new File(base, "self-dev-run/sessions/" + sessionId);
            File workspace = new File(sessionDir, "workspace");
            assertTrue("workspace must be preserved", workspace.isDirectory());
            assertEquals("accepted commit must be preserved", commit, TestGit.head(workspace));
            assertTrue(new File(sessionDir, "final/summary.json").exists());
            assertTrue(new File(sessionDir, "final/summary.md").exists());
            assertTrue(new File(sessionDir, "final/final-evidence.txt").exists());
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) finalize.get("result");
            assertEquals(Boolean.TRUE, summary.get("finalVerified"));
            assertEquals("COMPLETED", summary.get("state"));
            assertTrue(new File(workspace, "final.txt").exists());

            Map<String, Object> pushAfterFinalize = new LinkedHashMap<>();
            pushAfterFinalize.put("remoteUrl", "https://example.invalid/evo.git");
            pushAfterFinalize.put("branch", "master");
            assertEquals("REJECTED",
                    harness.command(sessionId, Type.PUSH, pushAfterFinalize, null).get("status"));
        }
    }

    @Test
    public void finalizationRequiresAPassingFinalBuildAndTests() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-11"));
        File base = tempFolder.newFolder("base-11");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-11"), 2, List.of());
        BuildTestEvidence failing = SessionTestHarness.evidence(
                tempFolder.newFolder("f-11"), 2, List.of("t1"));

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "accepted.txt", "accepted\n"));
            harness.submit(sessionId, "Accepted work");
            harness.awaitAccepted(sessionId, 1, 20000);

            harness.build.enqueue(failing);
            Map<String, Object> finalize = harness.command(sessionId, Type.FINALIZE,
                    new LinkedHashMap<>(), null);
            assertEquals(finalize.toString(), "FAILED", finalize.get("status"));
            @SuppressWarnings("unchecked")
            Map<String, Object> summary = (Map<String, Object>) finalize.get("result");
            assertEquals(Boolean.FALSE, summary.get("finalVerified"));
            assertTrue(String.valueOf(summary.get("finalVerificationFailure")),
                    String.valueOf(summary.get("finalVerificationFailure"))
                            .contains("regressions"));

            File sessionDir = new File(base, "self-dev-run/sessions/" + sessionId);
            assertTrue(new File(sessionDir, "final/final-evidence.txt").exists());
            assertFalse("a failed final verification must not finalize the session",
                    harness.engine(sessionId).getSession().isFinalized());
            assertFalse(SessionState.COMPLETED.name()
                    .equals(harness.engine(sessionId).status().get("state")));
        }
    }

    @Test
    public void pushRequiresExplicitConfirmationAndRejectsProtectedDestinations() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-9"));
        File base = tempFolder.newFolder("base-9");
        File remote = tempFolder.newFolder("remote-9");
        TestGit.run(remote, "git", "init", "--bare", "-q");
        BuildTestEvidence passing = SessionTestHarness.evidence(tempFolder.newFolder("p-9"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);

            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "push.txt", "push\n"));
            harness.submit(sessionId, "Pushable work");
            harness.awaitAccepted(sessionId, 1, 20000);
            harness.command(sessionId, Type.STOP, new LinkedHashMap<>(), null);
            harness.awaitState(sessionId, SessionState.STOPPED, 10000);

            Map<String, Object> protectedPush = new LinkedHashMap<>();
            protectedPush.put("remoteUrl", "https://github.com/kalafatic/evolution");
            protectedPush.put("branch", "master");
            Map<String, Object> rejected = harness.command(sessionId, Type.PUSH, protectedPush, null);
            assertEquals("REJECTED", rejected.get("status"));

            String remoteUrl = "file://" + remote.getAbsolutePath();
            Map<String, Object> planRequest = new LinkedHashMap<>();
            planRequest.put("remoteUrl", remoteUrl);
            planRequest.put("branch", "master");
            Map<String, Object> plan = harness.command(sessionId, Type.PUSH, planRequest, null);
            assertEquals(plan.toString(), "ACCEPTED", plan.get("status"));
            @SuppressWarnings("unchecked")
            Map<String, Object> planResult = (Map<String, Object>) plan.get("result");
            String token = String.valueOf(planResult.get("confirmationToken"));
            assertNotNull(token);
            assertEquals("no automatic push may occur before authorization", "",
                    TestGit.run(remote, "git", "for-each-ref", "--format=%(refname)").trim());

            Map<String, Object> wrong = new LinkedHashMap<>(planRequest);
            wrong.put("confirmationToken", "wrong-token");
            assertEquals("REJECTED", harness.command(sessionId, Type.PUSH, wrong, null).get("status"));

            Map<String, Object> authorized = new LinkedHashMap<>(planRequest);
            authorized.put("confirmationToken", token);
            Map<String, Object> pushed = harness.command(sessionId, Type.PUSH, authorized, null);
            assertEquals("COMPLETED", pushed.get("status"));
            String acceptedCommit = String.valueOf(
                    harness.engine(sessionId).status().get("lastAcceptedCommit"));
            assertEquals(acceptedCommit,
                    TestGit.run(remote, "git", "rev-parse", "refs/heads/master").trim());
        }
    }

    @Test
    public void abortedBaselineBuildFailsTheSessionInsteadOfRecordingPartialFailures() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-aborted-baseline"));
        File base = tempFolder.newFolder("base-aborted-baseline");
        File evidenceDir = tempFolder.newFolder("aborted-baseline-evidence");
        TestGit.surefire(evidenceDir, 2, List.of());
        BuildTestEvidence aborted = BuildTestEvidence.capture(evidenceDir, null,
                "mvn clean verify", BuildTestEvidence.Status.COMPLETED, 1, 1L);

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(aborted);
            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.FAILED, 20000);

            Map<String, Object> status = harness.engine(sessionId).status();
            assertEquals(SessionState.FAILED.name(), status.get("state"));
            String reason = String.valueOf(status.get("stateReason"));
            assertTrue(reason, reason.contains(
                    "Baseline verification build did not complete successfully"));
        }
    }

    private static int countWorkspaceClones(File sessionDir) {
        File[] children = sessionDir.listFiles(File::isDirectory);
        int count = 0;
        if (children != null) {
            for (File child : children) {
                if (child.getName().equals("workspace")) {
                    count++;
                }
            }
        }
        return count;
    }
}
