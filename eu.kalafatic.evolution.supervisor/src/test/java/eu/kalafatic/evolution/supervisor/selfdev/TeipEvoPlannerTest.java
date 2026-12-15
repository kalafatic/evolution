package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * TEIP planning orchestration: read-only analysis submission → polling →
 * structured proposal parsing.
 */
public class TeipEvoPlannerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void submitsReadOnlyAnalysisAndParsesTheProposal() throws Exception {
        FakeDelivery delivery = new FakeDelivery();
        delivery.result = "Here is the proposal:\n```json\n"
                + proposalJson() + "\n```";
        TeipEvoPlanner planner = new TeipEvoPlanner(delivery);
        DevelopmentTask task = task();

        DevelopmentProposal proposal = planner.propose(temp.newFolder("workspace"),
                temp.newFolder("source"), task, report(), "corr-1", 5);

        assertTrue("planning must use the read-only analysis submission",
                delivery.analysisUsed);
        assertNotNull(delivery.instruction);
        assertTrue(delivery.instruction.contains(task.getId()));
        assertTrue(delivery.instruction.contains(task.getFingerprint()));
        assertTrue(delivery.instruction.contains("Analyse the evidence"));
        assertEquals("task-1", proposal.getTaskId());
        assertEquals("TODO|src/A.java|abc", proposal.getFingerprint());
        assertEquals(List.of("src/A.java"), proposal.getComponents());
        assertEquals("record before/after", proposal.getMeasurementPlan());
    }

    @Test
    public void failedAnalysisIsReportedAndCancelled() throws Exception {
        FakeDelivery delivery = new FakeDelivery();
        delivery.status = "FAILED";
        delivery.message = "model unavailable";
        TeipEvoPlanner planner = new TeipEvoPlanner(delivery);

        try {
            planner.propose(temp.newFolder("workspace-fail"), temp.newFolder("source-fail"),
                    task(), report(), "corr-fail", 5);
            fail("a failed analysis must not produce a proposal");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("FAILED"));
        }
    }

    @Test
    public void malformedProposalJsonIsRejectedExplicitly() throws Exception {
        FakeDelivery delivery = new FakeDelivery();
        delivery.result = "no json here";
        TeipEvoPlanner planner = new TeipEvoPlanner(delivery);

        try {
            planner.propose(temp.newFolder("workspace-bad"), temp.newFolder("source-bad"),
                    task(), report(), "corr-bad", 5);
            fail("malformed JSON must be rejected");
        } catch (PlanningFailureException expected) {
            assertEquals(PlanningFailureException.Category.NO_JSON, expected.getCategory());
            assertTrue(expected.getMessage().contains("JSON"));
        }
    }

    @Test
    public void proposalParserToleratesSurroundingText() {
        DevelopmentProposal proposal = DevelopmentProposal.parse(
                "prefix\n" + proposalJson() + "\nsuffix");
        assertEquals("sol", proposal.getSolution());
        assertEquals("expected", proposal.getExpectedImprovement());
    }

    @Test
    public void proposalParserNormalizesArrayAndStringShapes() {
        DevelopmentProposal proposal = DevelopmentProposal.parse(
                "{\"solution\":[\"first line\",\"second line\"],"
                        + "\"components\":\"src/A.java\","
                        + "\"implementationSteps\":\"single step\"}");
        assertEquals("first line\nsecond line", proposal.getSolution());
        assertEquals(List.of("src/A.java"), proposal.getComponents());
        assertEquals(List.of("single step"), proposal.getImplementationSteps());
    }

    private static String proposalJson() {
        return "{\"taskId\":\"task-1\",\"fingerprint\":\"TODO|src/A.java|abc\","
                + "\"solution\":\"sol\",\"components\":[\"src/A.java\"],"
                + "\"risks\":[\"risk\"],\"dependencies\":[\"ext\"],"
                + "\"implementationSteps\":[\"step\"],\"acceptanceCriteria\":[\"criterion\"],"
                + "\"machineAcceptance\":{\"requiredText\":[\"MARKER\"]},"
                + "\"expectedImprovement\":\"expected\","
                + "\"verificationStrategy\":\"build+tests\","
                + "\"measurementPlan\":\"record before/after\","
                + "\"behaviourPreservationPlan\":\"tests stay green\","
                + "\"regressionTestPlan\":\"add a test\","
                + "\"additionalProblems\":[]}";
    }

    private static DevelopmentTask task() {
        DevelopmentTask task = new DevelopmentTask("task-1", "fix it");
        task.setFingerprint("TODO|src/A.java|abc");
        task.setCategory(DevelopmentCategory.IMPROVEMENT);
        task.setSeverity("LOW");
        task.setComponents(List.of("src/A.java"));
        return task;
    }

    private static EvidenceReport report() {
        EvidenceReport report = EvidenceReport.empty("/workspace");
        report.add(EvidenceItem.of(EvidenceType.TODO_MARKER, "LOW", "src/A.java", "line 1",
                "TODO: fix it", "TODO: fix it", "TODO|src/A.java|abc", "hash", java.util.Map.of()));
        return report;
    }

    private static final class FakeDelivery implements TeipDelivery {
        String instruction;
        String result;
        String status = "COMPLETED";
        String message = "";
        boolean analysisUsed;

        @Override
        public Submission submit(File workspace, File sourceRepository, String instruction,
                                 String correlationId) {
            throw new AssertionError("planning must not use the code-implementation submission");
        }

        @Override
        public Submission submitAnalysis(File workspace, File sourceRepository, String instruction,
                                         String correlationId) {
            analysisUsed = true;
            this.instruction = instruction;
            return new Submission("exec-1", correlationId);
        }

        @Override
        public State poll(String executionId) {
            return new State(status, message, 100);
        }

        @Override
        public String result(String executionId) {
            return result;
        }

        @Override
        public void cancel(String executionId, String reason) {
        }
    }
}
