package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * The harness may change only the approved component scope; an out-of-scope
 * change is rejected even when the build and tests pass.
 */
public class TaskScopeValidatorTest {

    @Test
    public void allowsComponentsTestsAndBuildMetadata() {
        DevelopmentTask task = task(List.of("src"));
        TaskScopeValidator.Result result = TaskScopeValidator.validate(task, List.of(
                "src/main/java/demo/Config.java",
                "src/test/java/demo/ConfigTest.java",
                "pom.xml",
                ".gitignore"));
        assertTrue(result.violations().toString(), result.allowed());
    }

    @Test
    public void rejectsUnrelatedDocumentation() {
        DevelopmentTask task = task(List.of("src"));
        TaskScopeValidator.Result result = TaskScopeValidator.validate(task, List.of(
                "src/main/java/demo/Config.java",
                "README.md"));
        assertFalse(result.allowed());
        assertTrue(result.violations().contains("README.md"));
    }

    @Test
    public void fileComponentAllowsOnlyThatFile() {
        DevelopmentTask task = task(List.of("src/main/java/demo/Config.java"));
        assertTrue(TaskScopeValidator.validate(task,
                List.of("src/main/java/demo/Config.java")).allowed());
        assertFalse(TaskScopeValidator.validate(task,
                List.of("src/main/java/demo/Other.java")).allowed());
    }

    @Test
    public void missingComponentsDoNotRestrict() {
        DevelopmentTask task = new DevelopmentTask("task", "no components");
        assertTrue(TaskScopeValidator.validate(task, List.of("anything.txt")).allowed());
    }

    private static DevelopmentTask task(List<String> components) {
        DevelopmentTask task = new DevelopmentTask("task", "scope test");
        task.setComponents(components);
        return task;
    }
}
