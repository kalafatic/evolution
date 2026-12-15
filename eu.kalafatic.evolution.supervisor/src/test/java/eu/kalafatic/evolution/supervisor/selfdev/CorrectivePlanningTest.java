package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;
import eu.kalafatic.evolution.supervisor.TaskStatus;

/**
 * Corrective planning loop: rejection evidence reaches the planner, malformed
 * output is classified and preserved, the Supervisor validator enforces that a
 * correction addresses the actual regressions, and an unresolved correction
 * blocks unrelated work.
 */
public class CorrectivePlanningTest {

    private static final String TEST_CLASS =
            "eu.kalafatic.evolution.controller.tests.BoundedEnglishLanguageLearningTest";
    private static final String TEST_NAME =
            "boundedEnglishMicroLanguageIsLearnedAndGeneratedCoherently";
    private static final String TEST_ID = TEST_CLASS + "#" + TEST_NAME;
    private static final String OTHER_ID =
            "eu.kalafatic.evolution.controller.tests.AdminAuthorizationAndDatabaseTest"
                    + "#testAuthorizationExplicitDenyOverride";
    private static final String PASS_ID =
            "eu.kalafatic.evolution.controller.tests.PassingTest#passes";
    private static final String ADAPTER_PATH =
            "eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/harness/"
                    + "OpenCodeCodingHarnessAdapter.java";
    private static final String TEST_SOURCE_PATH =
            "eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/"
                    + "tests/BoundedEnglishLanguageLearningTest.java";

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    // ------------------------------------------------------------------
    // 1. Real rejection evidence reaches the planner; valid correction approved
    // ------------------------------------------------------------------

    @Test
    public void correctivePlanReceivesRealRejectionEvidenceAndIsAcceptedAndSelected()
            throws Exception {
        Fixture fixture = fixture("happy");
        FakeDelivery delivery = new FakeDelivery();
        delivery.response = validCorrectiveProposal();
        AutonomyCoordinator coordinator = new AutonomyCoordinator(
                fixture.session, fixture.journal, new TeipEvoPlanner(delivery));

        String taskId = coordinator.recordIterationRejection(
                "it-1-abc", fixture.iterationDir, "base-123",
                "acceptance rejected: regressions: [" + TEST_ID + "]", List.of(ADAPTER_PATH),
                fixture.candidate, null, "Make OpenCode harness compatible v2.4.0",
                fixture.workspace, null);
        assertNotNull(taskId);
        DevelopmentTask corrective = coordinator.task(taskId);
        assertEquals(TaskStatus.PROPOSED, corrective.getStatus());
        assertEquals("CORRECTION", corrective.getAcceptanceSpec().get("kind"));
        assertTrue(corrective.getComponents().contains(ADAPTER_PATH));
        assertTrue(corrective.getComponents().contains(TEST_SOURCE_PATH));

        Map<String, Object> outcome = coordinator.planTask(fixture.workspace, taskId);
        assertEquals(outcome.toString(), Boolean.TRUE, outcome.get("approved"));

        String instruction = delivery.lastInstruction;
        assertNotNull(instruction);
        assertTrue(instruction.contains("REJECTION DIAGNOSTICS (CORRECTIVE TASK)"));
        assertTrue(instruction.contains("rejectedIteration: it-1-abc"));
        assertTrue(instruction.contains(TEST_ID));
        assertTrue(instruction.contains(ADAPTER_PATH));
        assertTrue("diff must reach the planner",
                instruction.contains("removed-dir-flag-marker"));
        assertTrue("per-test baseline/candidate outcomes must be included",
                instruction.contains("baseline=PASS") && instruction.contains("candidate=FAILURE"));
        assertTrue("Maven/Tycho build tail must be included",
                instruction.contains("BUILD SUCCESS"));
        assertTrue("restore evidence must be included",
                instruction.contains("Last accepted EVO rebuilt"));
        assertTrue(instruction.contains(TEST_SOURCE_PATH));

        DevelopmentTask approved = coordinator.task(taskId);
        assertEquals(TaskStatus.APPROVED, approved.getStatus());
        assertEquals("CORRECTION", approved.getAcceptanceSpec().get("kind"));
        assertNotNull(approved.getProposal());
        assertTrue(approved.getProposal().getSolution().contains("BoundedEnglishLanguageLearningTest"));
        assertFalse(approved.getAcceptanceSpec().containsKey("manualAcceptance"));

        DevelopmentTask selected = coordinator.selectNext();
        assertNotNull("approved corrective task must be selected", selected);
        assertEquals(taskId, selected.getId());
    }

    // ------------------------------------------------------------------
    // 2. Malformed model output is classified, preserved and never accepted
    // ------------------------------------------------------------------

    @Test
    public void malformedModelResponseIsClassifiedPreservedAndNotAccepted() throws Exception {
        Fixture fixture = fixture("malformed");
        FakeDelivery delivery = new FakeDelivery();
        delivery.response = "I analysed the failure but I will explain it in prose only.";
        AutonomyCoordinator coordinator = new AutonomyCoordinator(
                fixture.session, fixture.journal, new TeipEvoPlanner(delivery));
        String taskId = coordinator.recordIterationRejection(
                "it-1-abc", fixture.iterationDir, "base-123",
                "acceptance rejected: regressions", List.of(ADAPTER_PATH),
                fixture.candidate, null, "objective", fixture.workspace, null);

        Map<String, Object> outcome = coordinator.planTask(fixture.workspace, taskId);
        assertEquals(Boolean.FALSE, outcome.get("approved"));
        assertEquals("NO_JSON", outcome.get("failureCategory"));
        assertEquals(TaskStatus.BLOCKED, coordinator.task(taskId).getStatus());
        assertNull(coordinator.task(taskId).getProposal());

        File planning = new File(fixture.sessionDir, "planning");
        File request = new File(planning, taskId + "-attempt1-request.txt");
        File response = new File(planning, taskId + "-attempt1-response.txt");
        File failure = new File(planning, taskId + "-attempt1-failure.json");
        assertTrue("planning request must be preserved", request.isFile());
        assertTrue("raw model response must be preserved", response.isFile());
        assertTrue("failure classification must be preserved", failure.isFile());
        String failureJson = Files.readString(failure.toPath(), StandardCharsets.UTF_8);
        assertTrue(failureJson, failureJson.contains("\"category\" : \"NO_JSON\""));
        assertTrue(Files.readString(response.toPath(), StandardCharsets.UTF_8)
                .contains("prose only"));
        assertTrue(Files.readString(request.toPath(), StandardCharsets.UTF_8)
                .contains("REJECTION DIAGNOSTICS"));
    }

    @Test
    public void fencedAndArrayResponsesAreAccepted() throws Exception {
        Fixture fixture = fixture("fenced");
        FakeDelivery delivery = new FakeDelivery();
        delivery.response = "Analysis follows.\n```json\n" + validCorrectiveProposal()
                + "\n```\nEnd of response.";
        AutonomyCoordinator coordinator = new AutonomyCoordinator(
                fixture.session, fixture.journal, new TeipEvoPlanner(delivery));
        String taskId = coordinator.recordIterationRejection(
                "it-1-abc", fixture.iterationDir, "base-123",
                "acceptance rejected: regressions", List.of(ADAPTER_PATH),
                fixture.candidate, null, "objective", fixture.workspace, null);
        Map<String, Object> outcome = coordinator.planTask(fixture.workspace, taskId);
        assertEquals(outcome.toString(), Boolean.TRUE, outcome.get("approved"));
    }

    @Test
    public void parseDetailedHandlesFencesProseArraysAndClassifiesFailures() throws Exception {
        DevelopmentProposal fenced = DevelopmentProposal.parseDetailed(
                "Plan:\n```json\n{\"solution\":\"fix it\",\"taskId\":\"t1\"}\n```\nthanks");
        assertEquals("fix it", fenced.getSolution());
        DevelopmentProposal array = DevelopmentProposal.parseDetailed(
                "[{\"solution\":\"array fix\",\"taskId\":\"t2\"}]");
        assertEquals("array fix", array.getSolution());
        DevelopmentProposal prose = DevelopmentProposal.parseDetailed(
                "Here is my proposal: {\"solution\":\"prose fix\"} -- end");
        assertEquals("prose fix", prose.getSolution());

        assertFailureCategory("", PlanningFailureException.Category.EMPTY_RESPONSE);
        assertFailureCategory("no json whatsoever",
                PlanningFailureException.Category.NO_JSON);
        assertFailureCategory("{\"solution\":\"truncated\"",
                PlanningFailureException.Category.MALFORMED_JSON);
        assertFailureCategory("[1,2,3]", PlanningFailureException.Category.UNSUPPORTED_SHAPE);
    }

    // ------------------------------------------------------------------
    // 3. Failed corrective plan must not fall through to unrelated work
    // ------------------------------------------------------------------

    @Test
    public void failedCorrectivePlanBlocksSelectionOfUnrelatedApprovedTask() throws Exception {
        Fixture fixture = fixture("no-fallthrough");
        addUnrelatedApprovedTask(fixture.sessionDir);
        FakeDelivery delivery = new FakeDelivery();
        delivery.response = "not a json proposal";
        AutonomyCoordinator coordinator = new AutonomyCoordinator(
                fixture.session, fixture.journal, new TeipEvoPlanner(delivery));
        String taskId = coordinator.recordIterationRejection(
                "it-1-abc", fixture.iterationDir, "base-123",
                "acceptance rejected: regressions", List.of(ADAPTER_PATH),
                fixture.candidate, null, "objective", fixture.workspace, null);
        Map<String, Object> outcome = coordinator.planTask(fixture.workspace, taskId);
        assertEquals(Boolean.FALSE, outcome.get("approved"));

        assertNull("unrelated approved work must not be selected while correction is unresolved",
                coordinator.selectNext());
        assertNotNull(coordinator.waitingReason());
        assertTrue(coordinator.waitingReason(),
                coordinator.waitingReason().contains("Corrective task " + taskId));
    }

    // ------------------------------------------------------------------
    // 4. Unavailable planning model: classified non-retryable, no silent fallback
    // ------------------------------------------------------------------

    @Test
    public void unavailablePlanningModelIsNonRetryableAndWaitsExplicitly() throws Exception {
        Fixture fixture = fixture("model-unavailable");
        FakeDelivery delivery = new FakeDelivery();
        delivery.failed = true;
        delivery.failureMessage = "Planning model 'deepseek/deepseek-flash' requires an API token"
                + " for provider 'deepseek'";
        AutonomyCoordinator coordinator = new AutonomyCoordinator(
                fixture.session, fixture.journal, new TeipEvoPlanner(delivery));
        String taskId = coordinator.recordIterationRejection(
                "it-1-abc", fixture.iterationDir, "base-123",
                "acceptance rejected: regressions", List.of(ADAPTER_PATH),
                fixture.candidate, null, "objective", fixture.workspace, null);
        Map<String, Object> outcome = coordinator.planTask(fixture.workspace, taskId);
        assertEquals(Boolean.FALSE, outcome.get("approved"));
        assertEquals("MODEL_UNAVAILABLE", outcome.get("failureCategory"));
        assertEquals(Boolean.FALSE, outcome.get("retryable"));
        DevelopmentTask task = coordinator.task(taskId);
        assertTrue(task.getBlockedReason().contains("MODEL_UNAVAILABLE"));
        assertNull(coordinator.selectNext());
        assertTrue(coordinator.waitingReason(),
                coordinator.waitingReason().contains("Corrective task"));
        // Non-retryable: planningPending must not schedule it again.
        int before = task.getPlanningAttempts();
        coordinator.planPending(fixture.workspace);
        assertEquals(before, coordinator.task(taskId).getPlanningAttempts());
    }

    // ------------------------------------------------------------------
    // 5. Validator rejects a correction that ignores the rejected regressions
    // ------------------------------------------------------------------

    @Test
    public void validatorRejectsCorrectionThatIgnoresRejectedRegressions() throws Exception {
        Fixture fixture = fixture("validator");
        FakeDelivery delivery = new FakeDelivery();
        delivery.response = "{\n"
                + "  \"solution\": \"Clean up an unrelated logging configuration\",\n"
                + "  \"expectedImprovement\": \"Cleaner logs\",\n"
                + "  \"verificationStrategy\": \"Run the full build\",\n"
                + "  \"implementationSteps\": [\"Adjust logging config\"],\n"
                + "  \"acceptanceCriteria\": [\"Logging looks cleaner\"],\n"
                + "  \"components\": [\"" + ADAPTER_PATH + "\"],\n"
                + "  \"regressionTestPlan\": \"Run the test suite\"\n"
                + "}";
        AutonomyCoordinator coordinator = new AutonomyCoordinator(
                fixture.session, fixture.journal, new TeipEvoPlanner(delivery));
        String taskId = coordinator.recordIterationRejection(
                "it-1-abc", fixture.iterationDir, "base-123",
                "acceptance rejected: regressions", List.of(ADAPTER_PATH),
                fixture.candidate, null, "objective", fixture.workspace, null);
        Map<String, Object> outcome = coordinator.planTask(fixture.workspace, taskId);
        assertEquals(Boolean.FALSE, outcome.get("approved"));
        DevelopmentTask task = coordinator.task(taskId);
        assertEquals(TaskStatus.BLOCKED, task.getStatus());
        assertTrue(task.getBlockedReason(),
                task.getBlockedReason().contains("does not reference any rejected failing test"));
    }

    // ------------------------------------------------------------------
    // 6. Bounded retry policy
    // ------------------------------------------------------------------

    @Test
    public void planningRetriesAreBoundedByStrategy() throws Exception {
        Fixture fixture = fixture("bounded");
        FakeDelivery delivery = new FakeDelivery();
        delivery.response = "still not json";
        AutonomyCoordinator coordinator = new AutonomyCoordinator(
                fixture.session, fixture.journal, new TeipEvoPlanner(delivery));
        String taskId = coordinator.recordIterationRejection(
                "it-1-abc", fixture.iterationDir, "base-123",
                "acceptance rejected: regressions", List.of(ADAPTER_PATH),
                fixture.candidate, null, "objective", fixture.workspace, null);
        for (int i = 0; i < 6; i++) {
            coordinator.planPending(fixture.workspace);
        }
        DevelopmentTask task = coordinator.task(taskId);
        int max = coordinator.strategy().getMaxPlanningAttempts();
        assertEquals("planning attempts must be bounded by the strategy", max,
                task.getPlanningAttempts());
        File planning = new File(fixture.sessionDir, "planning");
        for (int attempt = 1; attempt <= max; attempt++) {
            assertTrue(new File(planning, taskId + "-attempt" + attempt + "-request.txt").isFile());
            assertTrue(new File(planning, taskId + "-attempt" + attempt + "-response.txt").isFile());
            assertTrue(new File(planning, taskId + "-attempt" + attempt + "-failure.json").isFile());
        }
        assertFalse(new File(planning, taskId + "-attempt" + (max + 1) + "-request.txt").isFile());
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static void assertFailureCategory(String response,
                                              PlanningFailureException.Category expected) {
        try {
            DevelopmentProposal.parseDetailed(response);
            throw new AssertionError("Expected planning failure for: " + response);
        } catch (PlanningFailureException e) {
            assertEquals(response, expected, e.getCategory());
        }
    }

    private static final class Fixture {
        File sessionDir;
        File workspace;
        File iterationDir;
        SelfDevSession session;
        EventJournal journal;
        BuildTestEvidence candidate;
    }

    private Fixture fixture(String name) throws Exception {
        Fixture fixture = new Fixture();
        fixture.sessionDir = tempFolder.newFolder("session-" + name);
        fixture.workspace = tempFolder.newFolder("workspace-" + name);
        File adapter = new File(fixture.workspace, ADAPTER_PATH);
        Files.createDirectories(adapter.getParentFile().toPath());
        Files.writeString(adapter.toPath(), "// adapter\n", StandardCharsets.UTF_8);
        File testSource = new File(fixture.workspace, TEST_SOURCE_PATH);
        Files.createDirectories(testSource.getParentFile().toPath());
        Files.writeString(testSource.toPath(), "// test\n", StandardCharsets.UTF_8);

        fixture.iterationDir = new File(fixture.sessionDir, "iterations/it-1-abc");
        Files.createDirectories(fixture.iterationDir.toPath());
        Files.writeString(new File(fixture.iterationDir, "record.json").toPath(),
                "{\n"
                        + "  \"iterationId\": \"it-1-abc\",\n"
                        + "  \"objective\": \"Make OpenCode harness compatible v2.4.0\",\n"
                        + "  \"baseCommit\": \"base-123\",\n"
                        + "  \"decision\": \"REJECTED\",\n"
                        + "  \"changedPaths\": [\"" + ADAPTER_PATH + "\"],\n"
                        + "  \"reason\": \"acceptance rejected: regressions: [" + TEST_ID + "]\",\n"
                        + "  \"newFailures\": [\"" + TEST_ID + "\"],\n"
                        + "  \"testsRun\": 1953, \"failures\": 84, \"errors\": 62\n"
                        + "}",
                StandardCharsets.UTF_8);
        Files.writeString(new File(fixture.iterationDir, "review.diff").toPath(),
                "diff --git a/" + ADAPTER_PATH + " b/" + ADAPTER_PATH + "\n"
                        + "--- a/" + ADAPTER_PATH + "\n"
                        + "+++ b/" + ADAPTER_PATH + "\n"
                        + "@@ -1,2 +1,2 @@\n"
                        + "-// removed-dir-flag-marker\n"
                        + "+// fixed\n",
                StandardCharsets.UTF_8);
        Files.writeString(new File(fixture.iterationDir, "acceptance-evidence.txt").toPath(),
                "status=COMPLETED\nexitCode=0\nreactorComplete=true\ntestsRun=1953\n"
                        + "failures=84\nerrors=62\n"
                        + "testOutcome=" + TEST_ID + "=FAILURE\n"
                        + "testOutcome=" + OTHER_ID + "=FAILURE\n"
                        + "testOutcome=" + PASS_ID + "=PASS\n",
                StandardCharsets.UTF_8);
        Files.writeString(new File(fixture.iterationDir, "decision.txt").toPath(),
                "REJECTED regressions=[" + TEST_ID + "]\n", StandardCharsets.UTF_8);
        File evidence = new File(fixture.sessionDir, "evidence");
        Files.createDirectories(evidence.toPath());
        Files.writeString(new File(evidence, "baseline-evidence.txt").toPath(),
                "status=COMPLETED\nexitCode=0\nreactorComplete=true\ntestOutcome=" + TEST_ID
                        + "=PASS\ntestOutcome=" + OTHER_ID + "=FAILURE\n"
                        + "testOutcome=" + PASS_ID + "=PASS\n",
                StandardCharsets.UTF_8);
        File logs = new File(fixture.sessionDir, "logs");
        Files.createDirectories(logs.toPath());
        Files.writeString(new File(logs, "task_execution_it-1-abc.log").toPath(),
                "[INFO] Tests run: 1953, Failures: 84, Errors: 62, Skipped: 3\n"
                        + "[INFO] ------------------------------------------------------------------------\n"
                        + "[INFO] BUILD SUCCESS\n"
                        + "[INFO] Total time:  01:26 h\n",
                StandardCharsets.UTF_8);
        Files.writeString(new File(fixture.sessionDir, "events.jsonl").toPath(),
                "{\"message\":\"Iteration rejected: acceptance rejected\"}\n"
                        + "{\"message\":\"Iteration rolled back to the last accepted commit\"}\n"
                        + "{\"message\":\"Last accepted EVO rebuilt, deployed and restarted after rejection\"}\n",
                StandardCharsets.UTF_8);

        fixture.candidate = evidence(fixture.sessionDir, "candidate-evidence",
                Map.of(TEST_ID, "FAILURE", OTHER_ID, "FAILURE", PASS_ID, "PASS"));
        fixture.session = SelfDevSession.create(fixture.sessionDir, "/home/petr/git/evo");
        fixture.session.setWorkspacePath(fixture.workspace.getAbsolutePath());
        fixture.session.setBaselineCommit("base-123");
        fixture.session.setLastAcceptedCommit("base-123");
        fixture.session.setBranch("master");
        fixture.session.setState(SessionState.READY.name());
        Map<String, String> baseline = new LinkedHashMap<>();
        baseline.put(TEST_ID, "PASS");
        baseline.put(OTHER_ID, "FAILURE");
        baseline.put(PASS_ID, "PASS");
        fixture.session.setBaselineOutcomes(baseline);
        fixture.session.setLastAcceptedOutcomes(baseline);
        fixture.session.setBaselineFailures(List.of(OTHER_ID));
        fixture.session.setLastAcceptedFailures(List.of(OTHER_ID));
        fixture.session.save();
        fixture.journal = new EventJournal(fixture.sessionDir, fixture.session.getSessionId());
        return fixture;
    }

    private void addUnrelatedApprovedTask(File sessionDir) {
        TaskBacklog backlog = TaskBacklog.load(sessionDir);
        DevelopmentTask unrelated = new DevelopmentTask();
        unrelated.setDescription("Unrelated cosmetic improvement");
        unrelated.setObjective(unrelated.getDescription());
        unrelated.setCategory(DevelopmentCategory.IMPROVEMENT);
        unrelated.setSeverity("LOW");
        unrelated.setSource("DISCOVERY");
        unrelated.setStatus(TaskStatus.PROPOSED);
        unrelated.setFingerprint("TODO|unrelated");
        unrelated.setComponents(List.of("src/App.java"));
        unrelated.setVerificationStrategy("Run the build");
        unrelated.setAcceptanceCriteria(List.of("Build passes"));
        unrelated.setCreatedAt("2026-01-01T00:00:00Z");
        TaskPrioritizer.apply(unrelated);
        TaskBacklog.MergeResult merge = backlog.merge(unrelated);
        merge.task().setStatus(TaskStatus.APPROVED);
        backlog.saveQuietly();
    }

    private BuildTestEvidence evidence(File root, String name, Map<String, String> outcomes)
            throws Exception {
        File dir = new File(root, name);
        Files.createDirectories(dir.toPath());
        Files.writeString(new File(dir, "pom.xml").toPath(),
                "<project><modelVersion>4.0.0</modelVersion>"
                        + "<groupId>fixture</groupId><artifactId>fixture-aggregator</artifactId>"
                        + "<version>1</version><packaging>pom</packaging>"
                        + "<modules><module>module</module></modules></project>",
                StandardCharsets.UTF_8);
        File module = new File(dir, "module");
        Files.createDirectories(module.toPath());
        Files.writeString(new File(module, "pom.xml").toPath(),
                "<project><modelVersion>4.0.0</modelVersion>"
                        + "<groupId>fixture</groupId><artifactId>module</artifactId>"
                        + "<version>1</version><packaging>eclipse-test-plugin</packaging>"
                        + "</project>",
                StandardCharsets.UTF_8);
        Map<String, List<String[]>> byClass = new LinkedHashMap<>();
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        for (Map.Entry<String, String> entry : outcomes.entrySet()) {
            String id = entry.getKey();
            String className = id.contains("#") ? id.substring(0, id.indexOf('#')) : id;
            String method = id.contains("#") ? id.substring(id.indexOf('#') + 1) : id;
            byClass.computeIfAbsent(className, key -> new ArrayList<>())
                    .add(new String[]{method, entry.getValue()});
            switch (entry.getValue()) {
                case "FAILURE" -> failures++;
                case "ERROR" -> errors++;
                case "SKIPPED" -> skipped++;
                default -> { }
            }
        }
        StringBuilder xml = new StringBuilder();
        xml.append("<testsuite tests=\"").append(outcomes.size())
                .append("\" failures=\"").append(failures)
                .append("\" errors=\"").append(errors)
                .append("\" skipped=\"").append(skipped).append("\">");
        for (Map.Entry<String, List<String[]>> classEntry : byClass.entrySet()) {
            for (String[] test : classEntry.getValue()) {
                xml.append("<testcase classname=\"").append(classEntry.getKey())
                        .append("\" name=\"").append(test[0]).append("\">");
                switch (test[1]) {
                    case "FAILURE" -> xml.append("<failure message=\"boom\"/>");
                    case "ERROR" -> xml.append("<error message=\"boom\"/>");
                    case "SKIPPED" -> xml.append("<skipped/>");
                    default -> { }
                }
                xml.append("</testcase>");
            }
        }
        xml.append("</testsuite>");
        File reports = new File(module, "target/surefire-reports");
        Files.createDirectories(reports.toPath());
        Files.writeString(new File(reports, "TEST-multi.xml").toPath(), xml.toString(),
                StandardCharsets.UTF_8);
        File log = new File(dir, "build.log");
        Files.writeString(log.toPath(),
                "[INFO] --- tycho-surefire:5.0.4:test (default-test) @ module ---\n"
                        + "Tests run: " + outcomes.size() + ", Failures: " + failures
                        + ", Errors: " + errors + ", Skipped: " + skipped + "\n"
                        + "[INFO] Reactor Summary for fixture-aggregator 1:\n"
                        + "[INFO] fixture-aggregator ............................... SUCCESS [  0.1 s]\n"
                        + "[INFO] module ............................................ SUCCESS [  0.1 s]\n"
                        + "[INFO] ------------------------------------------------------------------------\n"
                        + "[INFO] BUILD SUCCESS\n",
                StandardCharsets.UTF_8);
        BuildTestEvidence evidence = BuildTestEvidence.capture(dir, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);
        assertTrue(evidence.validationProblems().toString(), evidence.isValidEvidence());
        return evidence;
    }

    private static String validCorrectiveProposal() {
        return "{\n"
                + "  \"solution\": \"Fix OpenCodeCodingHarnessAdapter for CLI v2.4.0 and make "
                + "BoundedEnglishLanguageLearningTest#boundedEnglishMicroLanguageIsLearnedAndGeneratedCoherently "
                + "deterministic with a fixed sampling seed.\",\n"
                + "  \"expectedImprovement\": \"Harness works with OpenCode v2.4.0 and the learning test is repeatable.\",\n"
                + "  \"verificationStrategy\": \"Run the full Maven/Tycho verification and runtime checks.\",\n"
                + "  \"implementationSteps\": [\n"
                + "    \"Update OpenCodeCodingHarnessAdapter to ignore the removed --dir flag\",\n"
                + "    \"Seed BoundedEnglishLanguageLearningTest sampling deterministically\"\n"
                + "  ],\n"
                + "  \"acceptanceCriteria\": [\n"
                + "    \"BoundedEnglishLanguageLearningTest#boundedEnglishMicroLanguageIsLearnedAndGeneratedCoherently passes repeatedly\"\n"
                + "  ],\n"
                + "  \"components\": [\n"
                + "    \"" + ADAPTER_PATH + "\",\n"
                + "    \"" + TEST_SOURCE_PATH + "\"\n"
                + "  ],\n"
                + "  \"regressionTestPlan\": \"Re-run "
                + "BoundedEnglishLanguageLearningTest#boundedEnglishMicroLanguageIsLearnedAndGeneratedCoherently "
                + "several times and the full verification reactor.\",\n"
                + "  \"machineAcceptance\": {\n"
                + "    \"requiredPaths\": [\"" + TEST_SOURCE_PATH + "\"],\n"
                + "    \"requiredText\": [\"" + TEST_NAME + "\"]\n"
                + "  },\n"
                + "  \"risks\": [],\n"
                + "  \"dependencies\": []\n"
                + "}";
    }

    private static final class FakeDelivery implements TeipDelivery {
        volatile String response = "";
        volatile boolean failed;
        volatile String failureMessage = "";
        volatile String lastInstruction;
        volatile int submissions;

        @Override
        public Submission submit(File workspace, File sourceRepository, String instruction,
                                 String correlationId) {
            throw new UnsupportedOperationException("not used in planning tests");
        }

        @Override
        public Submission submitAnalysis(File workspace, File sourceRepository, String instruction,
                                         String correlationId) {
            lastInstruction = instruction;
            submissions++;
            return new Submission("exec-" + submissions, correlationId);
        }

        @Override
        public State poll(String executionId) {
            if (failed) {
                return new State("FAILED", failureMessage, 0);
            }
            return new State("COMPLETED", "completed", 100);
        }

        @Override
        public String result(String executionId) {
            return response;
        }

        @Override
        public void cancel(String executionId, String reason) {
        }
    }
}
