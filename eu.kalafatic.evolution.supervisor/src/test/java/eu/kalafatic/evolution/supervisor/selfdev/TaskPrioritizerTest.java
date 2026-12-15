package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Prioritisation must be deterministic and put correctness/stability ahead of
 * refactoring and cosmetic improvements.
 */
public class TaskPrioritizerTest {

    @Test
    public void correctnessAndStabilityOutrankImprovements() {
        DevelopmentTask stabilization = task("task-stab", DevelopmentCategory.STABILIZATION,
                "CRITICAL", 0);
        DevelopmentTask correctness = task("task-corr", DevelopmentCategory.CORRECTNESS,
                "HIGH", 0);
        DevelopmentTask optimization = task("task-opt", DevelopmentCategory.OPTIMIZATION,
                "MEDIUM", 0);
        DevelopmentTask refactoring = task("task-ref", DevelopmentCategory.REFACTORING,
                "MEDIUM", 0);
        DevelopmentTask improvement = task("task-imp", DevelopmentCategory.IMPROVEMENT,
                "LOW", 0);

        List<DevelopmentTask> sorted = TaskPrioritizer.sort(List.of(improvement, refactoring,
                optimization, correctness, stabilization));

        assertEquals(List.of("task-stab", "task-corr", "task-opt", "task-ref", "task-imp"),
                sorted.stream().map(DevelopmentTask::getId).toList());
    }

    @Test
    public void repeatedFailuresLowerPriorityAndTiesAreStable() {
        DevelopmentTask fresh = task("task-b", DevelopmentCategory.CORRECTNESS, "HIGH", 0);
        DevelopmentTask failed = task("task-a", DevelopmentCategory.CORRECTNESS, "HIGH", 3);
        assertTrue(TaskPrioritizer.score(fresh) > TaskPrioritizer.score(failed));

        DevelopmentTask first = task("task-a", DevelopmentCategory.CORRECTNESS, "HIGH", 0);
        DevelopmentTask second = task("task-b", DevelopmentCategory.CORRECTNESS, "HIGH", 0);
        first.setCreatedAt("2026-01-01T00:00:00Z");
        second.setCreatedAt("2026-01-01T00:00:00Z");
        List<DevelopmentTask> sorted = TaskPrioritizer.sort(List.of(second, first));
        assertEquals(List.of("task-a", "task-b"),
                sorted.stream().map(DevelopmentTask::getId).toList());
    }

    @Test
    public void metadataRaisesPriorityForBlockingAndUserRequestedWork() {
        DevelopmentTask plain = task("task-1", DevelopmentCategory.CORRECTNESS, "MEDIUM", 0);
        DevelopmentTask blocking = task("task-2", DevelopmentCategory.CORRECTNESS, "MEDIUM", 0);
        blocking.getMetadata().put("buildBlocking", true);
        DevelopmentTask user = task("task-3", DevelopmentCategory.CORRECTNESS, "MEDIUM", 0);
        user.getMetadata().put("userRequested", true);

        assertTrue(TaskPrioritizer.score(blocking) > TaskPrioritizer.score(plain));
        assertTrue(TaskPrioritizer.score(user) > TaskPrioritizer.score(blocking));
    }

    private static DevelopmentTask task(String id, DevelopmentCategory category,
                                        String severity, int failures) {
        DevelopmentTask task = new DevelopmentTask(id, "Description " + id);
        task.setCategory(category);
        task.setSeverity(severity);
        task.setFailureCount(failures);
        task.setEvidenceIds(List.of("evd-1"));
        task.setCreatedAt("2026-01-01T00:00:00Z");
        TaskPrioritizer.apply(task);
        return task;
    }
}
