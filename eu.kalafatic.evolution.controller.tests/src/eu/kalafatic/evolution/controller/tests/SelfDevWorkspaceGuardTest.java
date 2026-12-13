package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

import java.io.File;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.selfdev.SelfDevWorkspaceGuard;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;

/**
 * EVO is confined to the Supervisor-assigned disposable workspace.
 */
public class SelfDevWorkspaceGuardTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void assignedWorkspaceIsResolved() throws Exception {
        File workspace = tempFolder.newFolder("assigned");
        TaskContext context = context(workspace, true);

        assertEquals(workspace.getCanonicalFile(),
                SelfDevWorkspaceGuard.requireAssignedWorkspace(context, workspace));
        SelfDevWorkspaceGuard.enforceFileOperation(context, workspace, "src/App.java");
    }

    @Test
    public void gitAccessOutsideTheWorkspaceIsRefused() throws Exception {
        File workspace = tempFolder.newFolder("assigned2");
        File other = tempFolder.newFolder("other2");
        TaskContext context = context(workspace, true);

        SecurityException error = assertThrows(SecurityException.class,
                () -> SelfDevWorkspaceGuard.requireAssignedWorkspace(context, other));
        assertTrue(error.getMessage().contains("outside the assigned workspace"));
    }

    @Test
    public void fileOperationEscapingTheWorkspaceIsRefused() throws Exception {
        File workspace = tempFolder.newFolder("assigned3");
        TaskContext context = context(workspace, true);

        SecurityException error = assertThrows(SecurityException.class,
                () -> SelfDevWorkspaceGuard.enforceFileOperation(context, workspace, "../escape.txt"));
        assertTrue(error.getMessage().contains("escapes the assigned"));
    }

    @Test
    public void unassignedExecutionRemainsInert() throws Exception {
        File workspace = tempFolder.newFolder("assigned4");
        File other = tempFolder.newFolder("other4");
        TaskContext context = context(workspace, false);

        assertEquals(other, SelfDevWorkspaceGuard.requireAssignedWorkspace(context, other));
        SelfDevWorkspaceGuard.enforceFileOperation(context, other, "../anything.txt");
    }

    private TaskContext context(File projectRoot, boolean assigned) {
        TaskContext context = new TaskContext(
                OrchestrationFactory.eINSTANCE.createOrchestrator(), projectRoot);
        if (assigned) {
            try {
                context.getMetadata().put(SelfDevWorkspaceGuard.WORKSPACE_KEY,
                        projectRoot.getCanonicalPath());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            context.getMetadata().put(SelfDevWorkspaceGuard.SUPERVISOR_OWNED_GIT_KEY, Boolean.TRUE);
        }
        return context;
    }
}
