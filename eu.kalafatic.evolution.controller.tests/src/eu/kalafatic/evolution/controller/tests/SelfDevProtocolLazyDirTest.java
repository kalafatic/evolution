package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;

/**
 * Creating an execution context must not write into the project/workspace before
 * any state is produced (a disposable clone must not be polluted on creation).
 */
public class SelfDevProtocolLazyDirTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void contextConstructionDoesNotCreateSelfDevRunDirectory() throws Exception {
        File projectRoot = tempFolder.newFolder("project");
        TaskContext context = new TaskContext(
                OrchestrationFactory.eINSTANCE.createOrchestrator(), projectRoot);

        assertFalse("TaskContext must not create self-dev-run eagerly",
                new File(projectRoot, "self-dev-run").exists());

        context.getProtocol().writeCommand("NONE", 0);
        assertTrue("state directory is created on first write",
                new File(projectRoot, "self-dev-run/command.json").exists());
    }
}
