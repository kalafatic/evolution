package eu.kalafatic.evolution.controller.orchestration.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;

import eu.kalafatic.evolution.controller.orchestration.TaskContext;

/**
 * Central enforcement of the Supervisor-assigned SELF-DEV workspace.
 *
 * <p>When a TEIP execution carries {@code supervisorOwnedGit=true} and
 * {@code selfDevWorkspace=<path>}, EVO is a worker inside that disposable
 * checkout: Git mutations are reserved for the Supervisor and file operations
 * must not escape the assigned directory. Outside supervisor-owned executions
 * the guard is inert, so existing behaviour is unchanged.</p>
 */
public final class SelfDevWorkspaceGuard {

    public static final String SUPERVISOR_OWNED_GIT_KEY = "supervisorOwnedGit";
    public static final String WORKSPACE_KEY = "selfDevWorkspace";

    private SelfDevWorkspaceGuard() {
    }

    /** True when Git transactions belong to the Supervisor for this execution. */
    public static boolean isSupervisorOwned(TaskContext context) {
        return context != null
                && Boolean.TRUE.equals(context.getMetadata().get(SUPERVISOR_OWNED_GIT_KEY));
    }

    /** The assigned workspace, or {@code null} when none was assigned. */
    public static File assignedWorkspace(TaskContext context) {
        if (context == null) {
            return null;
        }
        Object raw = context.getMetadata().get(WORKSPACE_KEY);
        if (raw == null || String.valueOf(raw).isBlank()) {
            return null;
        }
        try {
            return new File(String.valueOf(raw)).getCanonicalFile();
        } catch (IOException e) {
            return new File(String.valueOf(raw)).getAbsoluteFile();
        }
    }

    /**
     * Resolves the directory Git may operate on. In supervisor-owned mode the
     * directory must be inside the assigned workspace; otherwise the operation is
     * refused.
     */
    public static File requireAssignedWorkspace(TaskContext context, File workingDir) {
        if (!isSupervisorOwned(context)) {
            return workingDir;
        }
        File workspace = assignedWorkspace(context);
        if (workspace == null) {
            throw new SecurityException(
                    "Supervisor-owned Git access requires an explicitly assigned workspace");
        }
        File directory;
        try {
            directory = workingDir == null ? workspace : workingDir.getCanonicalFile();
        } catch (IOException e) {
            throw new SecurityException("Cannot resolve Git workspace boundary: " + e.getMessage());
        }
        Path workspacePath = workspace.toPath();
        Path directoryPath = directory.toPath();
        if (!directoryPath.equals(workspacePath) && !directoryPath.startsWith(workspacePath)) {
            throw new SecurityException("Git access outside the assigned workspace is forbidden: "
                    + directory.getAbsolutePath());
        }
        return directory;
    }

    /**
     * Enforces file-operation containment inside the assigned workspace.
     *
     * @throws SecurityException when the directory or the resolved path escapes it
     */
    public static void enforceFileOperation(TaskContext context, File workingDir, String relativePath) {
        File workspace = assignedWorkspace(context);
        if (workspace == null) {
            return;
        }
        try {
            File directory = (workingDir == null ? workspace : workingDir.getCanonicalFile());
            File target = new File(directory, relativePath).getCanonicalFile();
            Path workspacePath = workspace.toPath();
            Path directoryPath = directory.toPath();
            Path targetPath = target.toPath();
            if (!directoryPath.equals(workspacePath) && !directoryPath.startsWith(workspacePath)) {
                throw new SecurityException("File operation outside the assigned SELF-DEV workspace is"
                        + " forbidden: " + directory.getAbsolutePath());
            }
            if (!targetPath.equals(workspacePath) && !targetPath.startsWith(workspacePath)) {
                throw new SecurityException("File operation escapes the assigned SELF-DEV workspace: "
                        + target.getAbsolutePath());
            }
        } catch (SecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new SecurityException("Cannot resolve the assigned SELF-DEV workspace boundary: "
                    + e.getMessage());
        }
    }
}
