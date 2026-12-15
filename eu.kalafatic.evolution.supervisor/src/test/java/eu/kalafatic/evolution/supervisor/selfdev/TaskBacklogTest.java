package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;
import java.util.Set;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;
import eu.kalafatic.evolution.supervisor.TaskStatus;

/**
 * Backlog deduplication, durable persistence, relationships and eligibility.
 */
public class TaskBacklogTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void repeatedEvidenceMergesInsteadOfDuplicatingAndPersists() throws Exception {
        File dir = temp.newFolder("session");
        TaskBacklog backlog = TaskBacklog.load(dir);
        DevelopmentTask first = candidate("TODO|src/A.java|abc", DevelopmentCategory.IMPROVEMENT);
        TaskBacklog.MergeResult created = backlog.merge(first);
        assertEquals(TaskBacklog.MergeOutcome.CREATED, created.outcome());
        assertNotNull(created.task().getId());

        DevelopmentTask second = candidate("TODO|src/A.java|abc", DevelopmentCategory.IMPROVEMENT);
        second.setEvidenceIds(List.of("evd-2"));
        TaskBacklog.MergeResult merged = backlog.merge(second);
        assertEquals(TaskBacklog.MergeOutcome.MERGED, merged.outcome());
        assertEquals(1, backlog.size());
        assertEquals(2, merged.task().getEvidenceIds().size());

        backlog.save();
        TaskBacklog reloaded = TaskBacklog.load(dir);
        assertEquals(1, reloaded.size());
        DevelopmentTask restored = reloaded.find(created.task().getId());
        assertNotNull(restored);
        assertEquals(created.task().getId(), restored.getId());
        assertEquals(TaskStatus.PROPOSED, restored.getStatus());
        assertEquals(DevelopmentCategory.IMPROVEMENT, restored.getCategory());
    }

    @Test
    public void completedEvidenceIsSuppressedUntilItDisappearsAndReappears() throws Exception {
        TaskBacklog backlog = TaskBacklog.load(temp.newFolder("session-2"));
        DevelopmentTask task = candidate("TEST|C#t0", DevelopmentCategory.CORRECTNESS);
        TaskBacklog.MergeResult created = backlog.merge(task);
        backlog.markStatus(created.task().getId(), TaskStatus.APPROVED, null);
        backlog.markAccepted(created.task().getId(), "it-1");

        assertEquals(TaskBacklog.MergeOutcome.SUPPRESSED_COMPLETED,
                backlog.merge(candidate("TEST|C#t0", DevelopmentCategory.CORRECTNESS)).outcome());

        backlog.applyObservation(Set.of());
        assertTrue(Boolean.TRUE.equals(created.task().getMetadata().get("absenceConfirmed")));

        TaskBacklog.MergeResult reopened = backlog.merge(
                candidate("TEST|C#t0", DevelopmentCategory.CORRECTNESS));
        assertEquals(TaskBacklog.MergeOutcome.REOPENED, reopened.outcome());
        assertEquals(TaskStatus.PROPOSED, reopened.task().getStatus());
    }

    @Test
    public void rejectedTaskIsNotRetriedWithoutNewEvidence() throws Exception {
        TaskBacklog backlog = TaskBacklog.load(temp.newFolder("session-3"));
        DevelopmentTask task = candidate("TODO|src/B.java|def", DevelopmentCategory.IMPROVEMENT);
        TaskBacklog.MergeResult created = backlog.merge(task);
        backlog.markStatus(created.task().getId(), TaskStatus.APPROVED, null);
        String hash = TaskBacklog.signatureOf(created.task());
        backlog.markRejected(created.task().getId(), "it-1", "build broke", hash);

        assertEquals(TaskStatus.REJECTED, created.task().getStatus());
        assertEquals(1, created.task().getFailureCount());
        assertEquals(TaskBacklog.MergeOutcome.SUPPRESSED_REJECTED,
                backlog.merge(candidate("TODO|src/B.java|def", DevelopmentCategory.IMPROVEMENT))
                        .outcome());
        assertTrue(backlog.eligible(Set.of(), new AutonomyStrategy()).isEmpty());
    }

    @Test
    public void dependenciesGateSelectionAndBlocksIsTheInverseEdge() throws Exception {
        TaskBacklog backlog = TaskBacklog.load(temp.newFolder("session-4"));
        DevelopmentTask dependent = candidate("TEST|C#t1", DevelopmentCategory.CORRECTNESS);
        DevelopmentTask prerequisite = candidate("BUILD|x", DevelopmentCategory.STABILIZATION);
        TaskBacklog.MergeResult prerequisiteResult = backlog.merge(prerequisite);
        TaskBacklog.MergeResult dependentResult = backlog.merge(dependent);
        dependentResult.task().setDependencies(List.of(prerequisiteResult.task().getId()));
        backlog.markStatus(dependentResult.task().getId(), TaskStatus.APPROVED, null);
        backlog.markStatus(prerequisiteResult.task().getId(), TaskStatus.APPROVED, null);

        List<DevelopmentTask> eligible = backlog.eligible(Set.of(), new AutonomyStrategy());
        assertEquals(1, eligible.size());
        assertEquals(prerequisiteResult.task().getId(), eligible.get(0).getId());
        assertEquals(1, backlog.blockedBy(prerequisiteResult.task().getId()).size());

        backlog.markAccepted(prerequisiteResult.task().getId(), "it-1");
        List<DevelopmentTask> after = backlog.eligible(
                Set.of(prerequisiteResult.task().getId()), new AutonomyStrategy());
        assertEquals(1, after.size());
        assertEquals(dependentResult.task().getId(), after.get(0).getId());
    }

    @Test
    public void optimizationRequiresMeasurementEvidence() throws Exception {
        TaskBacklog backlog = TaskBacklog.load(temp.newFolder("session-5"));
        DevelopmentTask optimization = candidate("PERF|docs/perf.md", DevelopmentCategory.OPTIMIZATION);
        TaskBacklog.MergeResult result = backlog.merge(optimization);
        backlog.markStatus(result.task().getId(), TaskStatus.APPROVED, null);

        assertTrue("unmeasured optimisation must not be selectable",
                backlog.eligible(Set.of(), new AutonomyStrategy()).isEmpty());

        result.task().getMetadata().put("measured", true);
        assertEquals(1, backlog.eligible(Set.of(), new AutonomyStrategy()).size());

        AutonomyStrategy noOptimization = new AutonomyStrategy();
        noOptimization.setAllowOptimization(false);
        assertTrue(backlog.eligible(Set.of(), noOptimization).isEmpty());
    }

    @Test
    public void relationshipsAndStatusCountsSurvivePersistence() throws Exception {
        File dir = temp.newFolder("session-6");
        TaskBacklog backlog = TaskBacklog.load(dir);
        DevelopmentTask task = candidate("DEFECT|x", DevelopmentCategory.CORRECTNESS);
        task.setSupersedes(List.of("task-old"));
        task.setRelated(List.of("task-related"));
        task.setDuplicateOf("task-dup");
        TaskBacklog.MergeResult created = backlog.merge(task);
        backlog.markStatus(created.task().getId(), TaskStatus.DEFERRED, "waiting for evidence");
        backlog.save();

        TaskBacklog reloaded = TaskBacklog.load(dir);
        DevelopmentTask restored = reloaded.find(created.task().getId());
        assertEquals(List.of("task-old"), restored.getSupersedes());
        assertEquals(List.of("task-related"), restored.getRelated());
        assertEquals("task-dup", restored.getDuplicateOf());
        assertEquals(TaskStatus.DEFERRED, restored.getStatus());
        assertFalse(restored.getBlockedReason().isBlank());
        assertEquals(1, reloaded.countsByStatus().get("DEFERRED").intValue());
    }

    private static DevelopmentTask candidate(String fingerprint, DevelopmentCategory category) {
        DevelopmentTask task = new DevelopmentTask();
        task.setFingerprint(fingerprint);
        task.setCategory(category);
        task.setDescription("Candidate for " + fingerprint);
        task.setObjective(task.getDescription());
        task.setSeverity("HIGH");
        task.setEvidenceIds(List.of("evd-" + Math.abs(fingerprint.hashCode())));
        task.getMetadata().put("reobservable", true);
        TaskPrioritizer.apply(task);
        return task;
    }
}
