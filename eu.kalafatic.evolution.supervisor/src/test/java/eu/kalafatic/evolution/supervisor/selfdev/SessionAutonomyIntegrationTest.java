package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
 * End-to-end autonomous loop on the existing persistent session engine:
 * evidence → EVO proposal → Supervisor decision → iteration → commit → wait.
 * No real EVO server, no real build and no push are used.
 */
public class SessionAutonomyIntegrationTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void autonomousLoopResolvesObservedEvidenceThenWaitsExplicitly() throws Exception {
        File source = fixtureWithTodo("source-auto-1");
        String sourceHead = TestGit.head(source);
        File base = temp.newFolder("base-auto-1");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-1"), 3, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "src/Config.java",
                            "public class Config { String marker = \"AUTONOMY_APPLIED\"; }\n"));

            String sessionId = harness.startSession(autonomy(true));
            harness.awaitAccepted(sessionId, 1, 30000);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 30000);

            Map<String, Object> status = harness.engine(sessionId).status();
            assertEquals(1, ((Number) status.get("acceptedIterations")).intValue());
            assertEquals(0, ((Number) status.get("rejectedIterations")).intValue());
            assertEquals(1, harness.planner.calls());
            assertEquals(1, harness.delivery.submissions());

            @SuppressWarnings("unchecked")
            Map<String, Object> autonomy = (Map<String, Object>) status.get("autonomy");
            assertNotNull(autonomy);
            assertEquals(Boolean.TRUE, autonomy.get("enabled"));
            assertTrue(String.valueOf(autonomy.get("waitingReason")).contains("No eligible"));

            @SuppressWarnings("unchecked")
            Map<String, Object> counts = (Map<String, Object>) autonomy.get("backlogCounts");
            assertEquals(1, ((Number) counts.get("COMPLETED")).intValue());

            File workspace = new File(String.valueOf(status.get("workspace")));
            assertTrue(TestGit.status(workspace).isEmpty());
            assertEquals(sourceHead, TestGit.head(source));
            assertFalse("autonomy must never push automatically",
                    SessionState.PUSHED.name().equals(status.get("state")));

            List<Map<String, Object>> history = harness.engine(sessionId).history();
            assertEquals(1, history.size());
            assertEquals("ACCEPTED", history.get(0).get("decision"));
            assertNotNull(history.get(0).get("backlogTaskId"));

            List<String> eventTypes = harness.engine(sessionId).events(0, 2000).stream()
                    .map(event -> String.valueOf(event.get("type"))).toList();
            for (String expected : List.of("DISCOVERY_STARTED", "PROPOSAL_ACCEPTED",
                    "TASK_SELECTED", "TASK_COMPLETED", "NO_ELIGIBLE_TASKS")) {
                assertTrue("missing event " + expected + " in " + eventTypes,
                        eventTypes.contains(expected));
            }

            // Preserve PAUSE / RESUME / STOP / FINALIZE with autonomy enabled.
            assertEquals("COMPLETED",
                    harness.command(sessionId, Type.PAUSE, new LinkedHashMap<>(), null)
                            .get("status"));
            harness.awaitState(sessionId, SessionState.PAUSED, 10000);
            assertEquals("COMPLETED",
                    harness.command(sessionId, Type.RESUME, new LinkedHashMap<>(), null)
                            .get("status"));
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 20000);
            assertEquals("COMPLETED",
                    harness.command(sessionId, Type.STOP, new LinkedHashMap<>(), null)
                            .get("status"));
            harness.awaitState(sessionId, SessionState.STOPPED, 10000);
            Map<String, Object> finalize = harness.command(sessionId, Type.FINALIZE,
                    new LinkedHashMap<>(), null);
            assertEquals(finalize.toString(), "COMPLETED", finalize.get("status"));
            harness.awaitState(sessionId, SessionState.COMPLETED, 10000);
            Map<String, Object> summary = harness.engine(sessionId).finalSummary();
            assertNotNull(summary.get("autonomy"));
            assertNotNull(summary.get("backlog"));
        }
    }

    @Test
    public void rejectedAutonomousTaskIsNotRetriedWithoutNewEvidence() throws Exception {
        File source = fixtureWithTodo("source-auto-2");
        File base = temp.newFolder("base-auto-2");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-2"), 3, List.of());
        BuildTestEvidence failing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-2-fail"), 3, List.of("t2"));

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            harness.build.enqueue(failing);
            harness.planner.failAfter(1);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "src/Config.java",
                            "public class Config { String marker = \"AUTONOMY_APPLIED\"; }\n"));

            String sessionId = harness.startSession(autonomy(true));
            harness.awaitRejected(sessionId, 1, 30000);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 30000);

            Map<String, Object> status = harness.engine(sessionId).status();
            assertEquals(0, ((Number) status.get("acceptedIterations")).intValue());
            assertEquals(1, ((Number) status.get("rejectedIterations")).intValue());
            List<String> planned = harness.planner.plannedTaskIds();
            assertEquals("the original rejected task may be planned exactly once; "
                    + "a corrective task for the rejected iteration is planned separately: "
                    + planned, 1, java.util.Collections.frequency(planned, planned.get(0)));
            assertTrue("a corrective task must be planned after the rejection: " + planned,
                    planned.size() >= 2);
            assertEquals(1, harness.delivery.submissions());
            @SuppressWarnings("unchecked")
            Map<String, Object> autonomy = (Map<String, Object>) status.get("autonomy");
            @SuppressWarnings("unchecked")
            Map<String, Object> counts = (Map<String, Object>) autonomy.get("backlogCounts");
            assertEquals(1, ((Number) counts.get("REJECTED")).intValue());

            harness.awaitNoAcceptedFor(sessionId, 1500);
            assertEquals(1, harness.delivery.submissions());
        }
    }

    @Test
    public void autonomousModeInventsNoWorkWhenNoEvidenceIsObserved() throws Exception {
        File source = TestGit.initRepo(temp.newFolder("source-auto-3"));
        File base = temp.newFolder("base-auto-3");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-3"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            String sessionId = harness.startSession(autonomy(true));
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 20000);

            Map<String, Object> status = harness.engine(sessionId).status();
            @SuppressWarnings("unchecked")
            Map<String, Object> autonomy = (Map<String, Object>) status.get("autonomy");
            assertTrue(String.valueOf(autonomy.get("waitingReason")).contains("No project problem"));
            assertEquals(0, harness.planner.calls());
            assertEquals(0, harness.delivery.submissions());
            assertEquals(0, ((Number) status.get("acceptedIterations")).intValue());
        }
    }

    @Test
    public void discoverBacklogProblemsPlanApproveAndStrategyCommandsWork() throws Exception {
        File source = fixtureWithTodo("source-auto-4");
        File base = temp.newFolder("base-auto-4");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-4"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "src/Config.java",
                            "public class Config { String marker = \"AUTONOMY_APPLIED\"; }\n"));

            String sessionId = harness.startSession();
            harness.awaitState(sessionId, SessionState.READY, 20000);

            Map<String, Object> discover = harness.command(sessionId, Type.DISCOVER,
                    new LinkedHashMap<>(), null);
            assertEquals(discover.toString(), "COMPLETED", discover.get("status"));
            @SuppressWarnings("unchecked")
            Map<String, Object> discoverResult = (Map<String, Object>) discover.get("result");
            assertNotNull(discoverResult.get("discovery"));

            Map<String, Object> backlog = harness.command(sessionId, Type.BACKLOG,
                    new LinkedHashMap<>(), null);
            @SuppressWarnings("unchecked")
            Map<String, Object> backlogResult = (Map<String, Object>) backlog.get("result");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> tasks = (List<Map<String, Object>>) backlogResult.get("tasks");
            assertEquals(1, tasks.size());
            assertEquals("PROPOSED", tasks.get(0).get("status"));
            String taskId = String.valueOf(tasks.get(0).get("taskId"));

            Map<String, Object> problems = harness.command(sessionId, Type.PROBLEMS,
                    new LinkedHashMap<>(), null);
            @SuppressWarnings("unchecked")
            Map<String, Object> problemsResult = (Map<String, Object>) problems.get("result");
            assertFalse(((List<?>) problemsResult.get("evidence")).isEmpty());

            Map<String, Object> plan = harness.command(sessionId, Type.PLAN,
                    new LinkedHashMap<>(), null);
            assertEquals(plan.toString(), "COMPLETED", plan.get("status"));
            assertEquals(1, harness.planner.calls());

            Map<String, Object> approvePayload = new LinkedHashMap<>();
            approvePayload.put("taskId", taskId);
            approvePayload.put("reason", "reviewed by the user");
            Map<String, Object> approve = harness.command(sessionId, Type.APPROVE_TASK,
                    approvePayload, null);
            assertEquals(approve.toString(), "COMPLETED", approve.get("status"));
            @SuppressWarnings("unchecked")
            Map<String, Object> approveResult = (Map<String, Object>) approve.get("result");
            assertEquals("USER", approveResult.get("decisionSource"));

            Map<String, Object> strategyBefore = harness.command(sessionId, Type.STRATEGY,
                    new LinkedHashMap<>(), null);
            @SuppressWarnings("unchecked")
            Map<String, Object> strategyMap = (Map<String, Object>) strategyBefore.get("result");
            assertEquals(Boolean.FALSE, strategyMap.get("enabled"));

            Map<String, Object> enable = new LinkedHashMap<>();
            enable.put("enabled", true);
            assertEquals("COMPLETED",
                    harness.command(sessionId, Type.SET_STRATEGY, enable, null).get("status"));

            harness.awaitAccepted(sessionId, 1, 30000);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 30000);
            assertEquals(1, ((Number) harness.engine(sessionId).status()
                    .get("acceptedIterations")).intValue());
        }
    }

    @Test
    public void executesMultipleEligibleTasksOneIterationEach() throws Exception {
        File source = TestGit.initRepo(temp.newFolder("source-auto-5"));
        Files.writeString(new File(source, "src/A.java").toPath(),
                "public class A {\n  // TODO: validate alpha\n}\n", StandardCharsets.UTF_8);
        Files.writeString(new File(source, "src/B.java").toPath(),
                "public class B {\n  // TODO: validate beta\n}\n", StandardCharsets.UTF_8);
        TestGit.run(source, "git", "add", ".");
        TestGit.run(source, "git", "commit", "-qm", "two TODOs");
        File base = temp.newFolder("base-auto-5");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-5"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            harness.delivery.onSubmit((iteration, workspace) -> {
                try {
                    File a = new File(workspace, "src/A.java");
                    String text = Files.readString(a.toPath(), StandardCharsets.UTF_8);
                    if (text.contains("TODO")) {
                        SessionTestHarness.write(workspace, "src/A.java",
                                "public class A { String marker = \"AUTONOMY_APPLIED\"; }\n");
                    } else {
                        SessionTestHarness.write(workspace, "src/B.java",
                                "public class B { String marker = \"AUTONOMY_APPLIED\"; }\n");
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            String sessionId = harness.startSession(autonomy(true));
            harness.awaitAccepted(sessionId, 2, 40000);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 30000);

            Map<String, Object> status = harness.engine(sessionId).status();
            assertEquals(2, ((Number) status.get("acceptedIterations")).intValue());
            assertEquals(0, ((Number) status.get("rejectedIterations")).intValue());
            assertEquals(2, harness.delivery.submissions());
            assertEquals(2, harness.planner.calls());

            File workspace = new File(String.valueOf(status.get("workspace")));
            assertTrue(TestGit.status(workspace).isEmpty());
            assertFalse(Files.readString(new File(workspace, "src/A.java").toPath())
                    .contains("TODO"));
            assertFalse(Files.readString(new File(workspace, "src/B.java").toPath())
                    .contains("TODO"));
        }
    }

    @Test
    public void unresolvedEvidenceIsRejectedEvenWhenBuildAndCriteriaPass() throws Exception {
        File source = fixtureWithTodo("source-auto-6");
        File base = temp.newFolder("base-auto-6");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-6"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            harness.planner.failAfter(1);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "src/Other.java",
                            "public class Other { String marker = \"AUTONOMY_APPLIED\"; }\n"));

            String sessionId = harness.startSession(autonomy(true));
            harness.awaitRejected(sessionId, 1, 30000);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 30000);

            Map<String, Object> status = harness.engine(sessionId).status();
            assertEquals(0, ((Number) status.get("acceptedIterations")).intValue());
            assertEquals(1, ((Number) status.get("rejectedIterations")).intValue());
            assertEquals(1, harness.delivery.submissions());

            File workspace = new File(String.valueOf(status.get("workspace")));
            assertTrue("the failed change must be rolled back",
                    TestGit.status(workspace).isEmpty());
            assertFalse(new File(workspace, "src/Other.java").exists());
            assertTrue(Files.readString(new File(workspace, "src/Config.java").toPath())
                    .contains("TODO"));

            @SuppressWarnings("unchecked")
            Map<String, Object> autonomy = (Map<String, Object>) status.get("autonomy");
            @SuppressWarnings("unchecked")
            Map<String, Object> counts = (Map<String, Object>) autonomy.get("backlogCounts");
            assertEquals(1, ((Number) counts.get("REJECTED")).intValue());
        }
    }

    @Test
    public void autonomousTaskCanRequireExplicitManualAcceptance() throws Exception {
        File source = fixtureWithPerformanceRegression("source-auto-7");
        File base = temp.newFolder("base-auto-7");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-7"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            harness.planner.manualOnly(true);
            harness.delivery.onSubmit((iteration, workspace) ->
                    SessionTestHarness.write(workspace, "docs/performance.md",
                            "p99 latency regression exceeds 500ms\nbefore=500 after=200 AUTONOMY_APPLIED\n"));

            String sessionId = harness.startSession(autonomy(true));
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 30000);

            Map<String, Object> status = harness.engine(sessionId).status();
            assertEquals(Boolean.TRUE, status.get("pendingManualAcceptance"));
            assertEquals(0, ((Number) status.get("acceptedIterations")).intValue());

            Map<String, Object> accept = harness.command(sessionId, Type.ACCEPT_ITERATION,
                    new LinkedHashMap<>(), null);
            assertEquals(accept.toString(), "COMPLETED", accept.get("status"));
            harness.awaitAccepted(sessionId, 1, 20000);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 20000);

            status = harness.engine(sessionId).status();
            assertEquals(1, ((Number) status.get("acceptedIterations")).intValue());
            File workspace = new File(String.valueOf(status.get("workspace")));
            assertTrue(TestGit.status(workspace).isEmpty());
            assertTrue(Files.readString(new File(workspace, "docs/performance.md").toPath())
                    .contains("AUTONOMY_APPLIED"));
            @SuppressWarnings("unchecked")
            Map<String, Object> autonomy = (Map<String, Object>) status.get("autonomy");
            @SuppressWarnings("unchecked")
            Map<String, Object> counts = (Map<String, Object>) autonomy.get("backlogCounts");
            assertEquals(1, ((Number) counts.get("COMPLETED")).intValue());
        }
    }

    @Test
    public void outOfScopeChangeIsRejectedEvenWhenBuildAndEvidencePass() throws Exception {
        File source = fixtureWithTodo("source-auto-8");
        File base = temp.newFolder("base-auto-8");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                temp.newFolder("evidence-auto-8"), 2, List.of());

        try (SessionTestHarness harness = new SessionTestHarness(base, source)) {
            harness.build.reset(passing);
            harness.planner.failAfter(1);
            harness.delivery.onSubmit((iteration, workspace) -> {
                SessionTestHarness.write(workspace, "src/Config.java",
                        "public class Config { String marker = \"AUTONOMY_APPLIED\"; }\n");
                SessionTestHarness.write(workspace, "README.md", "unapproved documentation\n");
            });

            String sessionId = harness.startSession(autonomy(true));
            harness.awaitRejected(sessionId, 1, 30000);
            harness.awaitState(sessionId, SessionState.AWAITING_USER_DECISION, 30000);

            Map<String, Object> status = harness.engine(sessionId).status();
            assertEquals(0, ((Number) status.get("acceptedIterations")).intValue());
            File workspace = new File(String.valueOf(status.get("workspace")));
            assertTrue(TestGit.status(workspace).isEmpty());
            assertFalse("the unapproved documentation change must be rolled back",
                    Files.readString(new File(workspace, "README.md").toPath())
                            .contains("unapproved documentation"));
            assertTrue("the source TODO must remain after rollback",
                    Files.readString(new File(workspace, "src/Config.java").toPath())
                            .contains("TODO"));

            List<String> events = harness.engine(sessionId).events(0, 2000).stream()
                    .map(event -> String.valueOf(event.get("message"))).toList();
            assertTrue(events.stream().anyMatch(message ->
                    message.contains("outside the approved task scope")));
        }
    }

    private Map<String, Object> autonomy(boolean enabled) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("autonomy", Map.of("enabled", enabled, "autoPlan", true));
        return payload;
    }

    private File fixtureWithTodo(String name) throws Exception {
        File source = TestGit.initRepo(temp.newFolder(name));
        Files.writeString(new File(source, "src/Config.java").toPath(),
                "public class Config {\n  // TODO: remove the hardcoded port\n  int port = 8080;\n}\n",
                StandardCharsets.UTF_8);
        TestGit.run(source, "git", "add", ".");
        TestGit.run(source, "git", "commit", "-qm", "add TODO evidence");
        return source;
    }

    private File fixtureWithPerformanceRegression(String name) throws Exception {
        File source = TestGit.initRepo(temp.newFolder(name));
        File docs = new File(source, "docs");
        Files.createDirectories(docs.toPath());
        Files.writeString(new File(docs, "performance.md").toPath(),
                "p99 latency regression exceeds 500ms under load\n",
                StandardCharsets.UTF_8);
        TestGit.run(source, "git", "add", ".");
        TestGit.run(source, "git", "commit", "-qm", "add performance regression evidence");
        return source;
    }
}
