package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * End-to-end Supervisor-owned lifecycle against disposable fixtures.
 *
 * <p>TEIP delivery and Maven execution are injected; Git, workspace creation,
 * baseline/acceptance comparison, commit and rollback are the real
 * implementations.</p>
 */
public class SupervisorDevelopmentLifecycleTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void acceptedTaskIsCommittedOnlyInTheDisposableClone() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-accept"));
        String sourceHead = TestGit.head(source);
        File base = tempFolder.newFolder("base-accept");

        FakeDelivery delivery = new FakeDelivery("COMPLETED");
        delivery.onDeliver = workspace -> write(workspace, "src/App.java", "public class App { /* done */ }\n");

        List<String> order = new ArrayList<>();
        FakeBuild build = new FakeBuild(
                () -> {
                    order.add("baseline");
                    return evidence("baseline-accept", 3, List.of());
                },
                () -> {
                    order.add("acceptance");
                    return evidence("acceptance-accept", 3, List.of());
                });

        SupervisorDevelopmentLifecycle lifecycle = new SupervisorDevelopmentLifecycle(
                base, build, delivery, 10, 60, 50);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("sourceRepository", source.getAbsolutePath());

        SupervisorDevelopmentLifecycle.Outcome outcome =
                lifecycle.execute("task-accept", "Implement the feature", metadata);

        assertTrue(outcome.toString(), outcome.isAccepted());
        assertNotEquals("the accepted commit must advance the disposable clone",
                outcome.getBaselineCommit(), outcome.getAcceptanceCommit());
        assertEquals("source HEAD must not move", sourceHead, TestGit.head(source));
        assertTrue("source working tree must remain clean", TestGit.status(source).isEmpty());
        assertEquals(List.of("baseline", "acceptance"), order);

        File workspace = new File(outcome.getWorkspacePath());
        assertTrue(workspace.getCanonicalPath().startsWith(base.getCanonicalPath()));
        File runDir = workspace.getParentFile();
        assertTrue(new File(runDir, "baseline-evidence.txt").exists());
        assertTrue(new File(runDir, "acceptance-evidence.txt").exists());
        assertTrue(new File(runDir, "delivery.properties").exists());
        assertTrue(new File(runDir, "result.properties").exists());
        assertTrue(new File(runDir, "changed-paths.txt").exists());
        assertTrue(new File(runDir, "review.diff").exists());
        assertEquals("public class App { /* done */ }\n",
                Files.readString(new File(workspace, "src/App.java").toPath()));
    }

    @Test
    public void introducedRegressionRejectsAndRollsBack() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-reject"));
        String sourceHead = TestGit.head(source);
        File base = tempFolder.newFolder("base-reject");

        FakeDelivery delivery = new FakeDelivery("COMPLETED");
        delivery.onDeliver = workspace -> write(workspace, "src/App.java", "broken change\n");

        FakeBuild build = new FakeBuild(
                () -> evidence("baseline-reject", 3, List.of()),
                () -> evidence("acceptance-reject", 3, List.of("t2")));

        SupervisorDevelopmentLifecycle lifecycle = new SupervisorDevelopmentLifecycle(
                base, build, delivery, 10, 60, 50);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("sourceRepository", source.getAbsolutePath());

        SupervisorDevelopmentLifecycle.Outcome outcome =
                lifecycle.execute("task-reject", "Break the build", metadata);

        assertFalse(outcome.toString(), outcome.isAccepted());
        assertTrue(outcome.isRollbackPerformed());
        assertTrue(outcome.getReason().contains("new test failures")
                || outcome.getReason().contains("acceptance rejected"));
        assertEquals("clone must be restored to the baseline", outcome.getBaselineCommit(),
                TestGit.head(new File(outcome.getWorkspacePath())));
        assertTrue(TestGit.status(new File(outcome.getWorkspacePath())).isEmpty());
        assertEquals(sourceHead, TestGit.head(source));
    }

    @Test
    public void evoCommitIsAnIntegrityViolation() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-integrity"));
        File base = tempFolder.newFolder("base-integrity");

        FakeDelivery delivery = new FakeDelivery("COMPLETED");
        delivery.onDeliver = workspace -> {
            write(workspace, "src/App.java", "rogue\n");
            try {
                TestGit.run(workspace, "git", "add", ".");
                TestGit.run(workspace, "git", "commit", "-qm", "EVO tried to commit");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };

        SupervisorDevelopmentLifecycle lifecycle = new SupervisorDevelopmentLifecycle(
                base, new FakeBuild(
                        () -> evidence("baseline-integrity", 3, List.of()),
                        () -> evidence("acceptance-integrity", 3, List.of())),
                delivery, 10, 60, 50);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("sourceRepository", source.getAbsolutePath());

        SupervisorDevelopmentLifecycle.Outcome outcome =
                lifecycle.execute("task-integrity", "Attempt to commit", metadata);

        assertFalse(outcome.isAccepted());
        assertTrue(outcome.getReason(), outcome.getReason().contains("integrity violation"));
        assertTrue(outcome.isRollbackPerformed());
        assertEquals(outcome.getBaselineCommit(), TestGit.head(new File(outcome.getWorkspacePath())));
    }

    @Test
    public void timeoutCancelsTheExecutionAndRollsBack() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-timeout"));
        File base = tempFolder.newFolder("base-timeout");

        FakeDelivery delivery = new FakeDelivery("RUNNING");
        delivery.onDeliver = workspace -> write(workspace, "src/App.java", "partial\n");

        SupervisorDevelopmentLifecycle lifecycle = new SupervisorDevelopmentLifecycle(
                base, new FakeBuild(
                        () -> evidence("baseline-timeout", 3, List.of()),
                        () -> evidence("acceptance-timeout", 3, List.of())),
                delivery, 1, 60, 50);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("sourceRepository", source.getAbsolutePath());

        SupervisorDevelopmentLifecycle.Outcome outcome =
                lifecycle.execute("task-timeout", "Never completes", metadata);

        assertFalse(outcome.isAccepted());
        assertTrue(outcome.getReason().contains("did not report completion"));
        assertTrue("TEIP cancellation must be requested", delivery.cancelCalled.get());
        assertTrue(outcome.isRollbackPerformed());
    }

    @Test
    public void sourceMutationIsDetectedAndReported() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-escape"));
        File base = tempFolder.newFolder("base-escape");

        FakeDelivery delivery = new FakeDelivery("COMPLETED");
        delivery.onDeliver = workspace -> {
            write(workspace, "src/App.java", "ok\n");
            write(source, "ESCAPED.txt", "EVO wrote to the source repository\n");
        };

        SupervisorDevelopmentLifecycle lifecycle = new SupervisorDevelopmentLifecycle(
                base, new FakeBuild(
                        () -> evidence("baseline-escape", 3, List.of()),
                        () -> evidence("acceptance-escape", 3, List.of())),
                delivery, 10, 60, 50);
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("sourceRepository", source.getAbsolutePath());

        SupervisorDevelopmentLifecycle.Outcome outcome =
                lifecycle.execute("task-escape", "Escape the workspace", metadata);

        assertFalse(outcome.isAccepted());
        assertTrue(outcome.getReason(), outcome.getReason().contains("source repository integrity violation"));
        assertFalse(outcome.isSourceIntegrityOk());
        assertTrue(outcome.isRollbackPerformed());
        // The source is never rolled back or cleaned by the Supervisor.
        assertTrue(new File(source, "ESCAPED.txt").exists());
    }

    @Test
    public void concurrentWorkspacesAreIndependent() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-concurrent"));
        File base = tempFolder.newFolder("base-concurrent");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<SelfDevWorkspace> create = () -> SelfDevWorkspace.create(base, source);
            Future<SelfDevWorkspace> first = pool.submit(create);
            Future<SelfDevWorkspace> second = pool.submit(create);
            SelfDevWorkspace a = first.get();
            SelfDevWorkspace b = second.get();

            assertNotEquals(a.getRunDir().getCanonicalPath(), b.getRunDir().getCanonicalPath());
            assertNotEquals(a.getCloneDir().getCanonicalPath(), b.getCloneDir().getCanonicalPath());
            assertEquals(a.getBaselineCommit(), b.getBaselineCommit());

            write(a.getCloneDir(), "only-a.txt", "a\n");
            List<String> filesA = a.getGit().changedPaths(a.getCloneDir());
            assertTrue(filesA.contains("only-a.txt"));
            assertTrue("second workspace must stay clean", b.getGit().isClean(b.getCloneDir()));

            assertTrue(a.getGit().commitPaths(a.getCloneDir(), filesA, "workspace A", null).isSuccess());
            assertNotEquals(a.getBaselineCommit(), a.headCommit());
            assertEquals("workspace B must remain at its baseline",
                    b.getBaselineCommit(), b.headCommit());
            assertEquals("source must remain untouched", b.getBaselineCommit(), TestGit.head(source));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void effectiveChangesExcludeBaselineBuildArtifacts() {
        List<String> before = List.of("target/classes/A.class", "target/surefire-reports/TEST-A.xml");
        List<String> after = List.of("target/classes/A.class", "target/surefire-reports/TEST-A.xml",
                "src/App.java");
        assertEquals(List.of("src/App.java"),
                SupervisorDevelopmentLifecycle.effectiveChanges(after, before));
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private BuildTestEvidence evidence(String name, int tests, List<String> failing) {
        try {
            File workspace = tempFolder.newFolder(name);
            TestGit.surefire(workspace, tests, failing);
            return TestGit.evidence(workspace);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void write(File root, String relative, String content) {
        try {
            File target = new File(root, relative);
            File parent = target.getParentFile();
            if (parent != null) {
                Files.createDirectories(parent.toPath());
            }
            Files.writeString(target.toPath(), content, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final class FakeBuild implements SupervisorDevelopmentLifecycle.BuildRunner {
        private final Supplier<BuildTestEvidence> baseline;
        private final Supplier<BuildTestEvidence> acceptance;
        private int calls;

        FakeBuild(Supplier<BuildTestEvidence> baseline, Supplier<BuildTestEvidence> acceptance) {
            this.baseline = baseline;
            this.acceptance = acceptance;
        }

        @Override
        public BuildTestEvidence run(File workspace, String taskId, long timeoutSeconds) {
            calls++;
            return calls == 1 ? baseline.get() : acceptance.get();
        }
    }

    private static final class FakeDelivery implements TeipDelivery {
        private final String terminalStatus;
        private final AtomicBoolean cancelCalled = new AtomicBoolean(false);
        private java.util.function.Consumer<File> onDeliver;

        FakeDelivery(String terminalStatus) {
            this.terminalStatus = terminalStatus;
        }

        @Override
        public Submission submit(File workspace, File sourceRepository, String instruction,
                                 String correlationId) {
            if (onDeliver != null) {
                onDeliver.accept(workspace);
            }
            return new Submission("exec-fixture", correlationId);
        }

        @Override
        public State poll(String executionId) {
            return new State(terminalStatus, "fixture", 100);
        }

        @Override
        public String result(String executionId) {
            return "fixture result";
        }

        @Override
        public void cancel(String executionId, String reason) {
            cancelCalled.set(true);
        }
    }
}
