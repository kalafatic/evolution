package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The SELF-DEV source repository is explicitly configured and never discovered.
 */
public class RepositoryIdentityTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void defaultSourceIsTheEvoSelfDevelopmentRepository() {
        String previous = System.getProperty(RepositoryIdentity.SOURCE_REPOSITORY_PROPERTY);
        System.clearProperty(RepositoryIdentity.SOURCE_REPOSITORY_PROPERTY);
        try {
            assertEquals(new File(RepositoryIdentity.DEFAULT_SOURCE_REPOSITORY),
                    RepositoryIdentity.configuredSourceRepository());
            assertEquals("/home/petr/git/evo",
                    RepositoryIdentity.configuredSourceRepository().getPath());
        } finally {
            restore(previous);
        }
    }

    @Test
    public void configuredPropertyOverridesTheDefaultExplicitly() {
        String previous = System.getProperty(RepositoryIdentity.SOURCE_REPOSITORY_PROPERTY);
        System.setProperty(RepositoryIdentity.SOURCE_REPOSITORY_PROPERTY, "/opt/evo-fixture");
        try {
            assertEquals(new File("/opt/evo-fixture"), RepositoryIdentity.configuredSourceRepository());
        } finally {
            restore(previous);
        }
    }

    @Test
    public void productionEvolutionRepositoriesAreRejected() {
        for (String protectedRepo : RepositoryIdentity.protectedRepositories()) {
            RepositoryIdentity.Validation validation =
                    RepositoryIdentity.validate(new File(protectedRepo));
            assertFalse("Must reject protected repository " + protectedRepo, validation.isValid());
            assertTrue("Must report protected repository " + protectedRepo,
                    validation.isProtectedRepository());
        }
    }

    @Test
    public void repositoryInsideAProtectedCheckoutIsRejected() {
        RepositoryIdentity.Validation validation = RepositoryIdentity.validate(
                new File("/home/petr/git/evolution/subproject"));
        assertFalse(validation.isValid());
        assertTrue(validation.isProtectedRepository());
    }

    @Test
    public void nonGitDirectoryIsRejectedWithoutSubstitution() throws Exception {
        File plain = tempFolder.newFolder("plain");
        Files.writeString(new File(plain, "README.md").toPath(), "not a repo");
        RepositoryIdentity.Validation validation = RepositoryIdentity.validate(plain);
        assertFalse(validation.isValid());
        assertFalse(validation.isProtectedRepository());
        assertTrue(validation.getReason().contains("not a Git repository"));
    }

    @Test
    public void missingDirectoryIsRejected() {
        File missing = new File(tempFolder.getRoot(), "does-not-exist");
        RepositoryIdentity.Validation validation = RepositoryIdentity.validate(missing);
        assertFalse(validation.isValid());
        assertTrue(validation.getReason().contains("does not exist"));
    }

    @Test
    public void protectedPushDestinationsAreRejected() {
        assertTrue(RepositoryIdentity.isProtectedRemote(
                "https://github.com/kalafatic/evolution"));
        assertTrue(RepositoryIdentity.isProtectedRemote(
                "https://github.com/kalafatic/evolution.git"));
        assertTrue(RepositoryIdentity.isProtectedRemote(
                "git@github.com:kalafatic/evolution.git"));
        assertTrue(RepositoryIdentity.isProtectedRemote(
                "file:///home/petr/git/evolution"));
        assertFalse(RepositoryIdentity.isProtectedRemote(
                "https://github.com/kalafatic/evo.git"));
        assertFalse(RepositoryIdentity.isProtectedRemote(
                "file:///home/petr/workspace/some-remote.git"));
    }

    @Test
    public void validGitFixtureIsAccepted() throws Exception {
        File repo = TestGit.initRepo(tempFolder.newFolder("valid-repo"));
        RepositoryIdentity.Validation validation = RepositoryIdentity.validate(repo);
        assertTrue(validation.getReason(), validation.isValid());
        assertEquals(repo.getCanonicalFile(), validation.getSource());
    }

    private static void restore(String previous) {
        if (previous == null) {
            System.clearProperty(RepositoryIdentity.SOURCE_REPOSITORY_PROPERTY);
        } else {
            System.setProperty(RepositoryIdentity.SOURCE_REPOSITORY_PROPERTY, previous);
        }
    }
}
