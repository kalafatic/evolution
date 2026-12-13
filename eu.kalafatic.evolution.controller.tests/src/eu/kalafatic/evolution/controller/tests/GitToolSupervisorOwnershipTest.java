package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.selfdev.SelfDevWorkspaceGuard;
import eu.kalafatic.evolution.controller.tools.GitTool;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;

/**
 * EVO cannot commit or push in a Supervisor-owned SELF-DEV workspace, and cannot
 * retarget Git outside that workspace. Read-only inspection remains available.
 */
public class GitToolSupervisorOwnershipTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void commitIsRefusedInSupervisorOwnedWorkspace() throws Exception {
        File workspace = gitFixture();
        TaskContext context = context(workspace);

        SecurityException error = assertThrows(SecurityException.class,
                () -> new GitTool().execute("commit -m \"evo self approval\"", workspace, context));
        assertTrue(error.getMessage(), error.getMessage().contains("owned by the Supervisor"));
    }

    @Test
    public void pushIsRefusedInSupervisorOwnedWorkspace() throws Exception {
        File workspace = gitFixture();
        TaskContext context = context(workspace);

        SecurityException error = assertThrows(SecurityException.class,
                () -> new GitTool().execute("push origin master", workspace, context));
        assertTrue(error.getMessage(), error.getMessage().contains("owned by the Supervisor"));
    }

    @Test
    public void readOnlyInspectionIsAllowedInsideTheWorkspace() throws Exception {
        File workspace = gitFixture();
        TaskContext context = context(workspace);

        String status = new GitTool().execute("status --porcelain", workspace, context);
        assertNotNull(status);
        assertTrue(status.trim().isEmpty());
    }

    @Test
    public void gitAccessOutsideTheWorkspaceIsRefused() throws Exception {
        File workspace = gitFixture();
        File other = gitFixture();
        TaskContext context = context(workspace);

        SecurityException error = assertThrows(SecurityException.class,
                () -> new GitTool().execute("status --porcelain", other, context));
        assertTrue(error.getMessage(), error.getMessage().contains("outside the assigned workspace"));
    }

    @Test
    public void nonSupervisorOwnedExecutionIsUnchanged() throws Exception {
        File workspace = gitFixture();
        TaskContext context = new TaskContext(
                OrchestrationFactory.eINSTANCE.createOrchestrator(), workspace);

        // No supervisor-owned metadata: the guard is inert and read-only commands run.
        String status = new GitTool().execute("status --porcelain", workspace, context);
        assertEquals("", status.trim());
        assertFalse(SelfDevWorkspaceGuard.isSupervisorOwned(context));
    }

    private TaskContext context(File workspace) throws Exception {
        TaskContext context = new TaskContext(
                OrchestrationFactory.eINSTANCE.createOrchestrator(), workspace);
        context.getMetadata().put(SelfDevWorkspaceGuard.WORKSPACE_KEY,
                workspace.getCanonicalPath());
        context.getMetadata().put(SelfDevWorkspaceGuard.SUPERVISOR_OWNED_GIT_KEY, Boolean.TRUE);
        return context;
    }

    private File gitFixture() throws Exception {
        File repo = tempFolder.newFolder("git-" + System.nanoTime());
        run(repo, "git", "init", "-q");
        run(repo, "git", "config", "user.email", "fixture@example.invalid");
        run(repo, "git", "config", "user.name", "Fixture");
        run(repo, "git", "config", "commit.gpgsign", "false");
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
        assertEquals(output, 0, exit);
    }
}
