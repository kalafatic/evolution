package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.controller.resource.ResourceManager;
import eu.kalafatic.evolution.controller.teip.dto.TeipExecutionRequest;
import eu.kalafatic.evolution.controller.teip.service.TeipExecutionManager;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;

/**
 * TEIP binds the Supervisor-assigned workspace explicitly: EVO must never be
 * implicitly pointed at its own configured repository, and supervisor-owned
 * executions must carry an explicit workspace.
 */
public class TeipExecutionManagerWorkspaceTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private String previousUserHome;
    private File isolatedHome;

    @Before
    public void isolateUserHome() throws Exception {
        previousUserHome = System.getProperty("user.home");
        isolatedHome = tempFolder.newFolder("home");
        Files.createDirectories(new File(isolatedHome, "git").toPath());
        Files.createDirectories(new File(isolatedHome, "workspace").toPath());
        System.setProperty("user.home", isolatedHome.getAbsolutePath());
    }

    @After
    public void restoreUserHome() {
        if (previousUserHome != null) {
            System.setProperty("user.home", previousUserHome);
        }
    }

    @Test
    public void assignedWorkspaceIsResolvedExplicitly() throws Exception {
        File configured = gitFixture("configured");
        File workspace = gitFixture("assigned");
        withConfiguredRepository(configured, () -> {
            TeipExecutionRequest request = request(workspace, true);
            assertEquals(workspace.getCanonicalFile(),
                    TeipExecutionManager.resolveAssignedWorkspace(request));
            assertTrue(TeipExecutionManager.isSupervisorOwned(request));
        });
    }

    @Test
    public void configuredRepositoryIsRejectedAsWorkspace() throws Exception {
        File configured = gitFixture("configured2");
        withConfiguredRepository(configured, () -> {
            TeipExecutionRequest request = request(configured, true);
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> TeipExecutionManager.resolveAssignedWorkspace(request));
            assertTrue(error.getMessage(), error.getMessage().contains("configured repository"));
        });
    }

    @Test
    public void workspaceInsideTheConfiguredRepositoryIsRejected() throws Exception {
        File configured = gitFixture("configured3");
        File inside = new File(configured, "nested-workspace");
        Files.createDirectories(inside.toPath());
        Files.createDirectories(new File(inside, ".git").toPath());
        withConfiguredRepository(configured, () -> {
            TeipExecutionRequest request = request(inside, true);
            assertThrows(IllegalArgumentException.class,
                    () -> TeipExecutionManager.resolveAssignedWorkspace(request));
        });
    }

    @Test
    public void nonGitWorkspaceIsRejected() throws Exception {
        File configured = gitFixture("configured4");
        File plain = tempFolder.newFolder("plain-workspace");
        withConfiguredRepository(configured, () -> {
            TeipExecutionRequest request = request(plain, true);
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> TeipExecutionManager.resolveAssignedWorkspace(request));
            assertTrue(error.getMessage(), error.getMessage().contains("not a Git workspace"));
        });
    }

    @Test
    public void supervisorOwnedIsRecognisedFromParametersAndCaller() {
        TeipExecutionRequest byParameter = new TeipExecutionRequest();
        byParameter.getParameters().put("supervisorOwnedGit", true);
        assertTrue(TeipExecutionManager.isSupervisorOwned(byParameter));

        TeipExecutionRequest byCaller = new TeipExecutionRequest();
        byCaller.getCaller().put("system", "EVO-SUPERVISOR");
        assertTrue(TeipExecutionManager.isSupervisorOwned(byCaller));

        assertTrue(!TeipExecutionManager.isSupervisorOwned(new TeipExecutionRequest()));
    }

    @Test
    public void requestWithoutWorkspaceResolvesToNull() {
        TeipExecutionRequest request = new TeipExecutionRequest();
        assertNull(TeipExecutionManager.resolveAssignedWorkspace(request));
    }

    private TeipExecutionRequest request(File workspace, boolean supervisorOwned) throws Exception {
        TeipExecutionRequest request = new TeipExecutionRequest();
        request.setInstruction("Implement the change");
        request.setCapability("CODE_IMPLEMENTATION");
        request.getParameters().put("workspace", workspace.getCanonicalPath());
        request.getParameters().put("supervisorOwnedGit", supervisorOwned);
        return request;
    }

    private void withConfiguredRepository(File configured, CheckedRunnable body) throws Exception {
        ResourceManager manager = ResourceManager.getInstance();
        Orchestrator previous = null;
        try {
            previous = manager.getOrchestrator();
        } catch (Throwable ignored) {
        }
        Orchestrator orchestrator = OrchestrationFactory.eINSTANCE.createOrchestrator();
        orchestrator.setGit(OrchestrationFactory.eINSTANCE.createGit());
        orchestrator.getGit().setLocalPath(configured.getAbsolutePath());
        manager.setOrchestrator(orchestrator);
        try {
            body.run();
        } finally {
            manager.setOrchestrator(previous);
        }
    }

    private File gitFixture(String name) throws Exception {
        File repo = new File(new File(isolatedHome, "git"), name);
        Files.createDirectories(repo.toPath());
        run(repo, "git", "init", "-q");
        run(repo, "git", "config", "user.email", "fixture@example.invalid");
        run(repo, "git", "config", "user.name", "Fixture");
        Files.writeString(new File(repo, "README.md").toPath(), "seed\n", StandardCharsets.UTF_8);
        run(repo, "git", "add", ".");
        run(repo, "git", "commit", "-qm", "seed");
        return repo;
    }

    private static void run(File dir, String... command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(dir);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("Command failed: " + String.join(" ", command) + "\n" + output);
        }
    }

    private interface CheckedRunnable {
        void run() throws Exception;
    }
}
