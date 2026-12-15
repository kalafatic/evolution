package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

/**
 * One disposable SELF-DEV workspace owned by the Supervisor.
 *
 * <p>The workspace is a full, independent clone of the configured source
 * repository created under {@code <supervisorBase>/self-dev-run/workspaces}.
 * The source repository is only read. Each workspace has its own run directory,
 * clone, Git index and baseline commit, so concurrent runs cannot interfere.</p>
 */
public final class SelfDevWorkspace {

    public static final String WORKSPACES_DIRECTORY = "self-dev-run/workspaces";
    public static final String WORKSPACE_DIRECTORY = "workspace";
    public static final String METADATA_FILE = "workspace.properties";

    private static final DateTimeFormatter ID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String id;
    private final File runDir;
    private final File cloneDir;
    private final File sourceRepository;
    private final String baselineCommit;
    private final SupervisorGit git;

    private SelfDevWorkspace(String id, File runDir, File cloneDir, File sourceRepository,
                             String baselineCommit) {
        this.id = id;
        this.runDir = runDir;
        this.cloneDir = cloneDir;
        this.sourceRepository = sourceRepository;
        this.baselineCommit = baselineCommit;
        this.git = new SupervisorGit(runDir);
    }

    /**
     * Creates a new disposable workspace by cloning {@code sourceRepository}.
     * Fails explicitly when the source is invalid, protected, or not clonable.
     */
    public static SelfDevWorkspace create(File supervisorBaseDir, File sourceRepository)
            throws IOException {
        if (supervisorBaseDir == null) {
            throw new IOException("Supervisor base directory is required to create a SELF-DEV workspace");
        }
        File workspacesRoot = new File(supervisorBaseDir.getCanonicalFile(), WORKSPACES_DIRECTORY);
        Files.createDirectories(workspacesRoot.toPath());
        for (int attempt = 0; attempt < 20; attempt++) {
            String id = "workspace-" + LocalDateTime.now().format(ID_TIME) + "-" + randomSuffix();
            File runDir = new File(workspacesRoot, id);
            try {
                Files.createDirectory(runDir.toPath());
            } catch (FileAlreadyExistsException collision) {
                continue;
            }
            return createIn(runDir, sourceRepository);
        }
        throw new IOException("Could not allocate a unique disposable workspace directory under "
                + workspacesRoot.getAbsolutePath());
    }

    /**
     * Creates the single persistent workspace for a SELF-DEV session at an explicit
     * session directory ({@code runDir/workspace}). The directory must already exist
     * and must be exclusively owned by that session.
     */
    public static SelfDevWorkspace createIn(File runDir, File sourceRepository) throws IOException {
        if (runDir == null || !runDir.isDirectory()) {
            throw new IOException("Session workspace directory must be an existing directory: " + runDir);
        }
        if (RepositoryIdentity.isProtected(runDir)) {
            throw new IOException("Refusing to create a SELF-DEV workspace inside a protected production"
                    + " repository: " + runDir.getAbsolutePath());
        }
        RepositoryIdentity.Validation validation = RepositoryIdentity.validate(sourceRepository);
        if (!validation.isValid()) {
            throw new IOException("Invalid SELF-DEV source repository: " + validation.getReason());
        }
        File source = validation.getSource();
        File cloneDir = new File(runDir, WORKSPACE_DIRECTORY);
        if (cloneDir.exists()) {
            throw new IOException("Refusing to reuse an existing session workspace: "
                    + cloneDir.getAbsolutePath());
        }
        SupervisorGit git = new SupervisorGit(runDir);
        SupervisorGit.GitResult clone = git.cloneRepository(source, cloneDir,
                SupervisorGit.DEFAULT_TIMEOUT_SECONDS);
        if (!clone.isSuccess()) {
            throw new IOException("Failed to clone SELF-DEV source repository " + source.getAbsolutePath()
                    + " into persistent session workspace: " + clone.describe()
                    + (clone.getOutput().isEmpty() ? "" : " | " + clone.getOutput().trim()));
        }
        git.ensureSessionExcludes(cloneDir);
        String baseline = git.headCommit(cloneDir);
        if (baseline == null || baseline.isBlank()) {
            throw new IOException("Cloned session workspace has no baseline commit (source repository may be empty): "
                    + source.getAbsolutePath());
        }
        String id = runDir.getName();
        SelfDevWorkspace workspace = new SelfDevWorkspace(id, runDir, cloneDir, source, baseline);
        workspace.writeMetadata();
        return workspace;
    }

    /** Re-attaches to an existing persistent session workspace (restart/recovery). */
    public static SelfDevWorkspace attach(File runDir, File sourceRepository, String baselineCommit)
            throws IOException {
        if (runDir == null || !runDir.isDirectory()) {
            throw new IOException("Session workspace directory is missing: " + runDir);
        }
        File cloneDir = new File(runDir, WORKSPACE_DIRECTORY);
        if (!cloneDir.isDirectory() || !new File(cloneDir, ".git").exists()) {
            throw new IOException("Persistent session workspace is not a Git clone: "
                    + cloneDir.getAbsolutePath());
        }
        if (baselineCommit == null || baselineCommit.isBlank()) {
            throw new IOException("Session baseline commit is missing");
        }
        new SupervisorGit(runDir).ensureSessionExcludes(cloneDir);
        return new SelfDevWorkspace(runDir.getName(), runDir, cloneDir,
                sourceRepository == null ? null : sourceRepository.getAbsoluteFile(), baselineCommit);
    }

    public String getId() {
        return id;
    }

    public File getRunDir() {
        return runDir;
    }

    public File getCloneDir() {
        return cloneDir;
    }

    public File getSourceRepository() {
        return sourceRepository;
    }

    public String getBaselineCommit() {
        return baselineCommit;
    }

    public SupervisorGit getGit() {
        return git;
    }

    /** Restores the disposable clone to its recorded baseline commit. */
    public boolean rollback() {
        return rollbackTo(baselineCommit);
    }

    /** Restores the disposable clone to an explicit accepted commit. */
    public boolean rollbackTo(String commit) {
        if (commit == null || commit.isBlank()) {
            return false;
        }
        SupervisorGit.GitResult reset = git.resetHard(cloneDir, commit);
        SupervisorGit.GitResult clean = git.cleanUntracked(cloneDir);
        return reset.isSuccess() && clean.isSuccess();
    }

    public boolean commitExists(String commit) {
        return commit != null && git.commitExists(cloneDir, commit);
    }

    public String headCommit() {
        return git.headCommit(cloneDir);
    }

    public boolean isAtBaseline() {
        return baselineCommit.equals(headCommit());
    }

    /** True when the path is inside this workspace's run directory. */
    public boolean contains(File path) {
        if (path == null) {
            return false;
        }
        try {
            Path canonical = path.getCanonicalFile().toPath();
            Path root = runDir.getCanonicalFile().toPath();
            return canonical.equals(root) || canonical.startsWith(root);
        } catch (IOException e) {
            return false;
        }
    }

    public void writeMetadata() {
        Properties properties = new Properties();
        properties.setProperty("workspaceId", id);
        properties.setProperty("sourceRepository", sourceRepository.getAbsolutePath());
        properties.setProperty("cloneDirectory", cloneDir.getAbsolutePath());
        properties.setProperty("baselineCommit", baselineCommit);
        properties.setProperty("createdAt", LocalDateTime.now().toString());
        Path file = new File(runDir, METADATA_FILE).toPath();
        try {
            Files.writeString(file, toPropertiesText(properties), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[SELF-DEV][WORKSPACE] Failed to write workspace metadata: " + e.getMessage());
        }
    }

    private static String toPropertiesText(Properties properties) {
        StringBuilder sb = new StringBuilder();
        for (String name : properties.stringPropertyNames()) {
            sb.append(name).append('=').append(properties.getProperty(name)).append('\n');
        }
        return sb.toString();
    }

    private static String randomSuffix() {
        byte[] bytes = new byte[3];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static void deleteQuietly(File directory) {
        if (directory == null || !directory.exists()) {
            return;
        }
        try {
            Files.walk(directory.toPath())
                    .sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
    }
}
