package eu.kalafatic.evolution.supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;

import java.io.File;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The Supervisor verification build must execute tests and continue the reactor
 * to product packaging when tests fail. Build/package success and test success
 * are separate conditions; acceptance rejects new failures from the reports.
 */
public class ProcessRunnerCommandTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void supervisorVerificationRunsTestsAndContinuesPastKnownFailures() throws Exception {
        assumeFalse(PlatformInfo.isWindows());
        File workspace = tempFolder.newFolder("verify-workspace");
        List<String> command = ProcessRunner.buildMavenCommand(workspace, false, true);

        assertTrue(command.toString(), command.contains("clean"));
        assertTrue(command.toString(), command.contains("verify"));
        assertTrue(command.toString(), command.contains("-Dmaven.test.failure.ignore=true"));
        assertTrue(command.toString(), command.contains("-Dsurefire.timeout=7200"));
        assertFalse(command.toString(), command.contains("-DskipTests"));
        assertTrue(command.toString(), command.contains("-Plinux"));
    }

    @Test
    public void verificationBuildIsolatesUserHomeAndPreservesSharedMavenRepo() throws Exception {
        File session = tempFolder.newFolder("isolated-session");
        File workspace = new File(session, "workspace");
        assertTrue(workspace.mkdirs() || workspace.isDirectory());
        File mavenHome = tempFolder.newFolder("shared-home", ".m2");
        File repository = new File(mavenHome, "repository");
        assertTrue(repository.mkdirs() || repository.isDirectory());
        System.setProperty("evo.harness.opencode.model", "deepseek/deepseek-flash");
        try {
            ProcessBuilder pb = new ProcessBuilder("true");
            ProcessRunner.configureIsolatedBuildEnvironment(pb, workspace, "it-1", mavenHome);
            assertEquals(mavenHome.getAbsolutePath(),
                    pb.environment().get("MAVEN_USER_HOME"));
            String options = pb.environment().get("JAVA_TOOL_OPTIONS");
            assertTrue(options, options.contains("-Duser.home="));
            assertTrue(options, options.contains(
                    new File(session, "build-homes").getAbsolutePath()));
            assertTrue(options, options.contains(
                    "-Devo.harness.opencode.model=deepseek/deepseek-flash"));
            File[] homes = new File(session, "build-homes").listFiles(File::isDirectory);
            assertTrue("isolated build home must be created under the session, not the clone",
                    homes != null && homes.length == 1);
            assertFalse("isolated build home must not be inside the workspace clone",
                    homes[0].getAbsolutePath().startsWith(workspace.getAbsolutePath() + File.separator));
        } finally {
            System.clearProperty("evo.harness.opencode.model");
        }
    }

    @Test
    public void smokeBuildSkipsTestsWithoutFailureIgnore() throws Exception {
        assumeFalse(PlatformInfo.isWindows());
        File workspace = tempFolder.newFolder("smoke-workspace");
        List<String> command = ProcessRunner.buildMavenCommand(workspace, true, false);

        assertTrue(command.toString(), command.contains("-DskipTests"));
        assertFalse(command.toString(), command.contains("-Dmaven.test.failure.ignore=true"));
    }
}
