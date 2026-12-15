package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Session-local Git excludes must keep known generated artifacts out of the
 * implementation diff without hiding legitimate source changes.
 */
public class WorkspaceHygieneTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void generatedTychoAndSmokeArtifactsAreExcludedFromChangedPaths() throws Exception {
        File repo = TestGit.initRepo(tempFolder.newFolder("hygiene-repo"));
        SupervisorGit git = new SupervisorGit(repo);
        git.ensureSessionExcludes(repo);

        Files.writeString(new File(repo, ".tycho-consumer-pom.xml").toPath(),
                "<project/>", StandardCharsets.UTF_8);
        Files.createDirectories(new File(repo, "module").toPath());
        Files.writeString(new File(repo, "module/.tycho-consumer-pom.xml").toPath(),
                "<project/>", StandardCharsets.UTF_8);
        Files.writeString(new File(repo, "smoke-output.txt").toPath(),
                "smoke", StandardCharsets.UTF_8);
        Files.writeString(new File(repo, "src/App.java").toPath(),
                "public class App { /* real change */ }\n", StandardCharsets.UTF_8);

        List<String> changed = git.changedPaths(repo);
        assertFalse("Tycho consumer POM must not appear as a change: " + changed,
                changed.stream().anyMatch(p -> p.endsWith(".tycho-consumer-pom.xml")));
        assertFalse("agent smoke output must not appear as a change: " + changed,
                changed.stream().anyMatch(p -> p.endsWith("smoke-output.txt")));
        assertTrue("legitimate source change must remain visible: " + changed,
                changed.contains("src/App.java"));
    }

    @Test
    public void cleanIgnoredRemovesGeneratedStateButPreservesSource() throws Exception {
        File repo = TestGit.initRepo(tempFolder.newFolder("clean-state-repo"));
        Files.writeString(new File(repo, ".gitignore").toPath(),
                "evo_ready.txt\nevolution.db\n/target/\n**/target/\n", StandardCharsets.UTF_8);
        TestGit.run(repo, "git", "add", ".gitignore");
        TestGit.run(repo, "git", "commit", "-qm", "ignore generated state");
        SupervisorGit git = new SupervisorGit(repo);

        File ready = new File(repo, "module/self-dev-run/evo_ready.txt");
        Files.createDirectories(ready.getParentFile().toPath());
        Files.writeString(ready.toPath(), "ready", StandardCharsets.UTF_8);
        File db = new File(repo, "module/data/evolution.db");
        Files.createDirectories(db.getParentFile().toPath());
        Files.writeString(db.toPath(), "db", StandardCharsets.UTF_8);
        File target = new File(repo, "module/target/output.bin");
        Files.createDirectories(target.getParentFile().toPath());
        Files.writeString(target.toPath(), "out", StandardCharsets.UTF_8);
        File newSource = new File(repo, "src/NewFeature.java");
        Files.writeString(newSource.toPath(), "public class NewFeature {}\n", StandardCharsets.UTF_8);

        assertTrue(git.cleanIgnored(repo).isSuccess());
        assertFalse("readiness marker must be cleaned", ready.exists());
        assertFalse("test database must be cleaned", db.exists());
        assertFalse("previous build output must be cleaned", target.exists());
        assertTrue("tracked source must be preserved", new File(repo, "src/App.java").isFile());
        assertTrue("untracked non-ignored source must be preserved", newSource.isFile());
    }
}
