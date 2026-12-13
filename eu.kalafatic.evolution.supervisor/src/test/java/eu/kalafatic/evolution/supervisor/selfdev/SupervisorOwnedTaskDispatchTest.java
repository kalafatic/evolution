package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.ObjectMapper;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;
import eu.kalafatic.evolution.supervisor.SelfDevSupervisor;
import eu.kalafatic.evolution.supervisor.TaskStatus;

/**
 * The monitoring loop dispatches Supervisor-owned SELF-DEV tasks through the
 * Supervisor-owned lifecycle (not the legacy product flow).
 */
public class SupervisorOwnedTaskDispatchTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void submittedTaskRunsThroughTheSupervisorOwnedLifecycle() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-dispatch"));
        String sourceHead = TestGit.head(source);
        File base = tempFolder.newFolder("base-dispatch");
        Files.createDirectories(new File(base, "self-dev-run").toPath());

        File baselineWorkspace = tempFolder.newFolder("baseline-dispatch");
        TestGit.surefire(baselineWorkspace, 2, List.of());
        BuildTestEvidence baseline = TestGit.evidence(baselineWorkspace);
        File acceptanceWorkspace = tempFolder.newFolder("acceptance-dispatch");
        TestGit.surefire(acceptanceWorkspace, 2, List.of());
        BuildTestEvidence acceptance = TestGit.evidence(acceptanceWorkspace);

        AtomicBoolean baselineCalls = new AtomicBoolean();
        SupervisorDevelopmentLifecycle.BuildRunner build = (workspace, taskId, timeout) -> {
            if (!baselineCalls.getAndSet(true)) {
                return baseline;
            }
            return acceptance;
        };
        TeipDelivery delivery = new TeipDelivery() {
            @Override
            public Submission submit(File workspace, File sourceRepository, String instruction,
                                     String correlationId) {
                try {
                    Files.writeString(new File(workspace, "src/App.java").toPath(),
                            "public class App { /* dispatched */ }\n", StandardCharsets.UTF_8);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return new Submission("exec-dispatch", correlationId);
            }

            @Override
            public State poll(String executionId) {
                return new State("COMPLETED", "done", 100);
            }

            @Override
            public String result(String executionId) {
                return "implemented";
            }

            @Override
            public void cancel(String executionId, String reason) {
            }
        };

        SupervisorDevelopmentLifecycle lifecycle = new SupervisorDevelopmentLifecycle(
                base, build, delivery, 10, 60, 50);
        SelfDevSupervisor supervisor = new SelfDevSupervisor(base, lifecycle);

        DevelopmentTask task = new DevelopmentTask("task-dispatch", "Implement the dispatched change");
        task.setStatus(TaskStatus.READY);
        task.getMetadata().put("workflow", SelfDevSupervisor.SUPERVISOR_OWNED_WORKFLOW);
        task.getMetadata().put("sourceRepository", source.getAbsolutePath());
        supervisor.submitTask(task);

        Thread loop = new Thread(supervisor::run, "supervisor-dispatch-test");
        loop.setDaemon(true);
        loop.start();
        try {
            long deadline = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < deadline && supervisor.getState().getTaskHistory().isEmpty()) {
                Thread.sleep(100);
            }
        } finally {
            writeStop(base);
            loop.join(5000);
        }

        assertTrue("task must reach history", supervisor.getState().getTaskHistory().size() >= 1);
        DevelopmentTask completed = supervisor.getState().getTaskHistory()
                .get(supervisor.getState().getTaskHistory().size() - 1);
        assertEquals(TaskStatus.COMPLETED, completed.getStatus());
        Map<?, ?> outcome = (Map<?, ?>) completed.getMetadata().get("selfDevOutcome");
        assertNotNull("lifecycle outcome must be recorded", outcome);
        assertEquals(Boolean.TRUE, outcome.get("accepted"));
        assertEquals("source must be untouched", sourceHead, TestGit.head(source));
        assertTrue(TestGit.status(source).isEmpty());
    }

    private static void writeStop(File base) {
        try {
            Map<String, Object> control = new HashMap<>();
            control.put("pause", false);
            control.put("forceAction", "STOP");
            new ObjectMapper().writeValue(new File(base, "self-dev-run/control.json"), control);
        } catch (Exception ignored) {
        }
    }
}
