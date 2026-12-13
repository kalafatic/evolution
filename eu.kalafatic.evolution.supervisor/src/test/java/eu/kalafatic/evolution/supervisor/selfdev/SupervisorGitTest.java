package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The Supervisor's single Git boundary: workspace-scoped mutations, read-only
 * source inspection, no push.
 */
public class SupervisorGitTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void cloneIsIndependentAndPreservesTheBaselineCommit() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source"));
        String sourceHead = TestGit.head(source);

        File root = tempFolder.newFolder("workspace-root");
        SupervisorGit git = new SupervisorGit(root);
        File clone = new File(root, "clone");

        SupervisorGit.GitResult result = git.cloneRepository(source, clone, 120);
        assertTrue(result.describe() + " " + result.getOutput(), result.isSuccess());
        assertTrue(new File(clone, ".git").exists());
        assertEquals(sourceHead, git.headCommit(clone));

        // Source untouched by the clone.
        assertEquals(sourceHead, TestGit.head(source));
        assertTrue(TestGit.status(source).isEmpty());
        assertNotEquals(clone.getCanonicalPath(), source.getCanonicalPath());
    }

    @Test
    public void commitIsScopedToTheWorkspaceAndNeverTouchesTheSource() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source2"));
        String sourceHead = TestGit.head(source);
        File sourceStatusBefore = new File(source, "src/App.java");

        File root = tempFolder.newFolder("workspace-root2");
        SupervisorGit git = new SupervisorGit(root);
        File clone = new File(root, "clone");
        assertTrue(git.cloneRepository(source, clone, 120).isSuccess());
        String baseline = git.headCommit(clone);

        Files.writeString(new File(clone, "src/App.java").toPath(),
                "public class App { /* changed */ }\n", StandardCharsets.UTF_8);
        List<String> changed = git.changedPaths(clone);
        assertTrue("changed paths must report the modification: " + changed,
                changed.contains("src/App.java"));

        SupervisorGit.GitResult commit = git.commitPaths(clone, changed, "accepted change", null);
        assertTrue(commit.describe() + " " + commit.getOutput(), commit.isSuccess());
        assertNotEquals(baseline, git.headCommit(clone));

        assertEquals("source HEAD must not move", sourceHead, TestGit.head(source));
        assertTrue("source working tree must stay clean", TestGit.status(source).isEmpty());
        assertEquals("source file must be untouched",
                "public class App { public static void main(String[] a) {} }\n",
                Files.readString(sourceStatusBefore.toPath()));
    }

    @Test
    public void mutationsOutsideTheWorkspaceRootAreRefused() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source3"));
        File root = tempFolder.newFolder("workspace-root3");
        SupervisorGit git = new SupervisorGit(root);

        SupervisorGit.GitResult reset = git.resetHard(source, "HEAD");
        assertFalse("reset on the source repository must be refused", reset.isSuccess());
        assertTrue(reset.getOutput().contains("outside the disposable workspace"));

        SupervisorGit.GitResult commit = git.commitPaths(source, List.of("README.md"), "x", null);
        assertFalse("commit on the source repository must be refused", commit.isSuccess());
    }

    @Test
    public void dirtyWorkspaceRefusesPatchApplication() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source4"));
        File root = tempFolder.newFolder("workspace-root4");
        SupervisorGit git = new SupervisorGit(root);
        File clone = new File(root, "clone");
        assertTrue(git.cloneRepository(source, clone, 120).isSuccess());

        Files.writeString(new File(clone, "dirty.txt").toPath(), "dirty", StandardCharsets.UTF_8);
        SupervisorGit.GitResult patch = git.applyPatch(clone,
                "diff --git a/README.md b/README.md\n");
        assertFalse("unrecorded modifications must not be discarded", patch.isSuccess());
        assertTrue(patch.getOutput().contains("dirty"));
    }

    @Test
    public void renamesReportBothPathsAndCommitCleanly() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source6"));
        File root = tempFolder.newFolder("workspace-root6");
        SupervisorGit git = new SupervisorGit(root);
        File clone = new File(root, "clone");
        assertTrue(git.cloneRepository(source, clone, 120).isSuccess());

        TestGit.run(clone, "git", "mv", "src/App.java", "src/Renamed.java");
        List<String> changed = git.changedPaths(clone);
        assertTrue("rename must report the old path: " + changed, changed.contains("src/App.java"));
        assertTrue("rename must report the new path: " + changed, changed.contains("src/Renamed.java"));

        SupervisorGit.GitResult commit = git.commitPaths(clone, changed, "rename", null);
        assertTrue(commit.describe() + " " + commit.getOutput(), commit.isSuccess());
        assertTrue("workspace must be clean after committing the rename", git.isClean(clone));
        assertTrue(new File(clone, "src/Renamed.java").exists());
        assertFalse(new File(clone, "src/App.java").exists());
    }

    @Test
    public void reviewDiffIncludesUntrackedFiles() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source7"));
        File root = tempFolder.newFolder("workspace-root7");
        SupervisorGit git = new SupervisorGit(root);
        File clone = new File(root, "clone");
        assertTrue(git.cloneRepository(source, clone, 120).isSuccess());
        String baseline = git.headCommit(clone);

        Files.writeString(new File(clone, "NewFile.java").toPath(), "class NewFile {}\n",
                StandardCharsets.UTF_8);
        String diff = git.reviewDiff(clone, baseline);
        assertTrue("review diff must include untracked content: " + diff, diff.contains("NewFile.java"));
    }

    @Test
    public void rollbackRestoresTheBaselineAndRemovesUntrackedChanges() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source5"));
        File root = tempFolder.newFolder("workspace-root5");
        SupervisorGit git = new SupervisorGit(root);
        File clone = new File(root, "clone");
        assertTrue(git.cloneRepository(source, clone, 120).isSuccess());
        String baseline = git.headCommit(clone);

        Files.writeString(new File(clone, "README.md").toPath(), "modified", StandardCharsets.UTF_8);
        Files.writeString(new File(clone, "untracked.txt").toPath(), "new", StandardCharsets.UTF_8);

        assertTrue(git.resetHard(clone, baseline).isSuccess());
        assertTrue(git.cleanUntracked(clone).isSuccess());
        assertEquals(baseline, git.headCommit(clone));
        assertTrue("workspace must be clean after rollback", git.isClean(clone));
        assertFalse(new File(clone, "untracked.txt").exists());
        assertEquals("seed\n", Files.readString(new File(clone, "README.md").toPath()));
    }
}
