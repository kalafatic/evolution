package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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

import eu.kalafatic.evolution.supervisor.DevelopmentTask;
import eu.kalafatic.evolution.supervisor.TaskStatus;

/**
 * Discovery → EVO proposal → Supervisor validation → selection, including the
 * rules that prevent duplicate work, invented work and retrying rejected work
 * without new evidence.
 */
public class AutonomyCoordinatorTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void discoversPlansApprovesSelectsAndStopsWhenResolved() throws Exception {
        File workspace = temp.newFolder("workspace");
        write(workspace, "src/Parser.java",
                "public class Parser {\n  // TODO: reject empty input\n}\n");
        File sessionDir = temp.newFolder("session");
        SelfDevSession session = SelfDevSession.create(sessionDir, workspace.getAbsolutePath());
        EventJournal journal = new EventJournal(sessionDir, session.getSessionId());
        SessionTestHarness.MutablePlanner planner = new SessionTestHarness.MutablePlanner();
        AutonomyCoordinator coordinator = coordinator(session, journal, planner);

        DevelopmentTask selected = coordinator.cycle(workspace);

        assertNotNull("evidence must produce an eligible task", selected);
        assertEquals(TaskStatus.APPROVED, selected.getStatus());
        assertEquals(DevelopmentCategory.IMPROVEMENT, selected.getCategory());
        assertEquals(1, planner.calls());
        assertTrue(coordinator.status().get("backlogCounts").toString()
                .contains("APPROVED=1"));

        coordinator.markInProgress(selected.getId(), "it-1");
        coordinator.recordAccepted(selected.getId(), "it-1");
        assertEquals(TaskStatus.COMPLETED, coordinator.task(selected.getId()).getStatus());

        assertNull("resolved evidence must not create more work", coordinator.cycle(workspace));
        assertNotNull(coordinator.waitingReason());
        assertEquals(1, planner.calls());
    }

    @Test
    public void invalidProposalIsBlockedAndNeverSelected() throws Exception {
        File workspace = temp.newFolder("workspace-invalid");
        write(workspace, "src/A.java", "// FIXME: broken\nclass A {}\n");
        File sessionDir = temp.newFolder("session-invalid");
        SelfDevSession session = SelfDevSession.create(sessionDir, workspace.getAbsolutePath());
        EventJournal journal = new EventJournal(sessionDir, session.getSessionId());
        SessionTestHarness.MutablePlanner planner = new SessionTestHarness.MutablePlanner();
        AutonomyCoordinator coordinator = coordinator(session, journal, planner);

        DevelopmentProposal invalid = new DevelopmentProposal();
        invalid.setSolution("too thin");
        planner.enqueue(invalid);

        DevelopmentTask selected = coordinator.cycle(workspace);

        assertNull("an invalid proposal must not be selected", selected);
        assertTrue(coordinator.backlogSummary().get("countsByStatus").toString()
                .contains("BLOCKED=1"));
        assertEquals(1, planner.calls());
        assertTrue(journal.read(0, 1000).stream()
                .anyMatch(event -> "PROPOSAL_REJECTED".equals(event.get("type"))));
    }

    @Test
    public void additionalProblemsBecomeRelatedBacklogTasks() throws Exception {
        File workspace = temp.newFolder("workspace-additional");
        write(workspace, "src/B.java", "// TODO: remove duplication\nclass B {}\n");
        File sessionDir = temp.newFolder("session-additional");
        SelfDevSession session = SelfDevSession.create(sessionDir, workspace.getAbsolutePath());
        EventJournal journal = new EventJournal(sessionDir, session.getSessionId());
        SessionTestHarness.MutablePlanner planner = new SessionTestHarness.MutablePlanner();
        AutonomyCoordinator coordinator = coordinator(session, journal, planner);

        DevelopmentProposal proposal = SessionTestHarness.MutablePlanner.defaultProposal(
                new DevelopmentTask("task-x", "placeholder"));
        proposal.setTaskId(null);
        proposal.setFingerprint(null);
        proposal.setAdditionalProblems(List.of(new DevelopmentProposal.AdditionalProblem(
                "Null pointer in the discovery cache", DevelopmentCategory.CORRECTNESS,
                "HIGH", List.of("src"), "log evidence")));
        planner.enqueue(proposal);

        DevelopmentTask selected = coordinator.cycle(workspace);
        assertNotNull(selected);
        assertEquals(2, coordinator.tasks().size());
        DevelopmentTask additional = coordinator.tasks().stream()
                .filter(task -> "EVO_PROPOSAL".equals(task.getSource()))
                .findFirst().orElse(null);
        assertNotNull(additional);
        assertEquals(DevelopmentCategory.CORRECTNESS, additional.getCategory());
        assertTrue(additional.getRelated().contains(selected.getId()));
    }

    @Test
    public void rejectedTaskIsOnlyReopenedAfterItsEvidenceDisappearsAndReappears() throws Exception {
        File workspace = temp.newFolder("workspace-reopen");
        File evidenceFile = new File(workspace, "src/C.java");
        write(workspace, "src/C.java", "// TODO: add validation\nclass C {}\n");
        File sessionDir = temp.newFolder("session-reopen");
        SelfDevSession session = SelfDevSession.create(sessionDir, workspace.getAbsolutePath());
        EventJournal journal = new EventJournal(sessionDir, session.getSessionId());
        SessionTestHarness.MutablePlanner planner = new SessionTestHarness.MutablePlanner();
        AutonomyCoordinator coordinator = coordinator(session, journal, planner);

        DevelopmentTask first = coordinator.cycle(workspace);
        assertNotNull(first);
        coordinator.markInProgress(first.getId(), "it-1");
        coordinator.recordRejected(first.getId(), "it-1", "build failed");

        assertNull("a rejected task must not be retried with unchanged evidence",
                coordinator.cycle(workspace));
        assertEquals(TaskStatus.REJECTED, coordinator.task(first.getId()).getStatus());

        assertTrue(evidenceFile.delete());
        coordinator.discover(workspace);
        write(workspace, "src/C.java", "// TODO: add validation\nclass C {}\n");
        DevelopmentTask reopened = coordinator.cycle(workspace);

        assertNotNull("reappearing evidence must reopen the task", reopened);
        assertEquals(first.getId(), reopened.getId());
        assertEquals(TaskStatus.APPROVED, reopened.getStatus());
    }

    @Test
    public void healthyPerformanceEvidenceDoesNotCreateWorkButRegressionDoes() throws Exception {
        File healthy = temp.newFolder("workspace-healthy");
        write(healthy, "docs/performance.md", "p50 latency 12ms; stable\n");
        File healthySession = temp.newFolder("session-healthy");
        SelfDevSession healthyModel = SelfDevSession.create(healthySession, healthy.getAbsolutePath());
        AutonomyCoordinator healthyCoordinator = coordinator(healthyModel,
                new EventJournal(healthySession, healthyModel.getSessionId()),
                new SessionTestHarness.MutablePlanner());

        assertNull(healthyCoordinator.cycle(healthy));
        assertEquals(0, healthyCoordinator.tasks().size());

        File regressed = temp.newFolder("workspace-regressed");
        write(regressed, "docs/performance.md", "p99 latency regression exceeds 500ms\n");
        File regressedSession = temp.newFolder("session-regressed");
        SelfDevSession regressedModel = SelfDevSession.create(regressedSession,
                regressed.getAbsolutePath());
        AutonomyCoordinator regressedCoordinator = coordinator(regressedModel,
                new EventJournal(regressedSession, regressedModel.getSessionId()),
                new SessionTestHarness.MutablePlanner());

        DevelopmentTask task = regressedCoordinator.cycle(regressed);
        assertNotNull(task);
        assertEquals(DevelopmentCategory.OPTIMIZATION, task.getCategory());
        assertTrue(Boolean.TRUE.equals(task.getMetadata().get("measured")));
    }

    private static AutonomyCoordinator coordinator(SelfDevSession session, EventJournal journal,
                                                   EvoPlanner planner) throws Exception {
        AutonomyStrategy strategy = new AutonomyStrategy();
        strategy.setEnabled(true);
        strategy.setAutoPlan(true);
        strategy.save(session.getSessionDir());
        return new AutonomyCoordinator(session, journal, planner);
    }

    private static void write(File root, String relative, String content) throws Exception {
        File file = new File(root, relative);
        Files.createDirectories(file.getParentFile().toPath());
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
    }
}
