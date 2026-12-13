package eu.kalafatic.evolution.controller.tools;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.model.orchestration.Git;

/**
 * Tool for executing Git commands.
 */
public class GitTool implements ITool {

    private static List<File> cachedRepos = new ArrayList<>();
    private static boolean scanning = false;

    /**
     * Returns the cached list of local Git repositories.
     * Triggers a background scan if the cache is empty and not already scanning.
     */
    public static synchronized List<File> getCachedLocalRepositories() {
        if (cachedRepos.isEmpty() && !scanning) {
            triggerBackgroundScan();
        }
        return new ArrayList<>(cachedRepos);
    }

    /**
     * Triggers a background scan for Git repositories.
     */
    public static void triggerBackgroundScan() {
        synchronized (GitTool.class) {
            if (scanning) return;
            scanning = true;
        }

        Thread scanThread = new Thread(() -> {
            try {
                List<File> results = findAllLocalRepositories();
                synchronized (GitTool.class) {
                    cachedRepos = results;
                    scanning = false;
                }
            } catch (Exception e) {
                synchronized (GitTool.class) {
                    scanning = false;
                }
            }
        }, "GitRepoScanner");
        scanThread.setDaemon(true);
        scanThread.setPriority(Thread.MIN_PRIORITY);
        scanThread.start();
    }

    /**
     * Finds all local Git repositories in common locations.
     *
     * @return A list of directories containing a .git folder.
     */
    private static List<File> findAllLocalRepositories() {
        List<File> results = new ArrayList<>();
        String userHome = System.getProperty("user.home");

        // Priority 1: <user-home>/git
        File gitHomeDir = new File(userHome, "git");
        if (gitHomeDir.exists()) {
            findRepositories(gitHomeDir, 0, 3, results);
        }

        // Priority 2: <user-home>/workspace
        File wsHomeDir = new File(userHome, "workspace");
        if (wsHomeDir.exists()) {
            findRepositories(wsHomeDir, 0, 3, results);
        }

        // Priority 3: <user-home>/Projects
        File projectsHomeDir = new File(userHome, "Projects");
        if (projectsHomeDir.exists()) {
            findRepositories(projectsHomeDir, 0, 3, results);
        }

        // Priority 4: user.dir
        String userDir = System.getProperty("user.dir");
        if (userDir != null) {
            File current = new File(userDir);
            findRepositories(current, 0, 2, results);
            if (current.getParentFile() != null) {
                findRepositories(current.getParentFile(), 0, 2, results);
            }
        }

        // Priority 5: user home top-level
        findRepositories(new File(userHome), 0, 1, results);

        return results;
    }

    private static void findRepositories(File root, int depth, int maxDepth, List<File> results) {
        if (depth > maxDepth || root == null || !root.exists() || !root.isDirectory()) {
            return;
        }

        // Avoid duplicates
        if (results.contains(root)) return;

        File gitDir = new File(root, ".git");
        if (gitDir.exists() && gitDir.isDirectory()) {
            results.add(root);
            return;
        }

        File[] files = root.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isDirectory() && !file.getName().startsWith(".")) {
                    try {
                        findRepositories(file, depth + 1, maxDepth, results);
                    } catch (SecurityException e) {
                        // Skip inaccessible directories
                    }
                }
            }
        }
    }

    @Override
    public String getName() {
        return "GitTool";
    }

    @Override
    public String execute(String command, File workingDir, TaskContext context) throws Exception {
        if (context != null) context.log("Tool [GitTool]: Running " + command);
        File gitWorkingDir = workingDir;
        String branch = "master";

        boolean supervisorOwned = eu.kalafatic.evolution.controller.orchestration.selfdev.SelfDevWorkspaceGuard
                .isSupervisorOwned(context);
        if (supervisorOwned) {
            // The Supervisor owns Git transactions for this workspace. EVO may only
            // perform read-only inspection, confined to the assigned workspace.
            gitWorkingDir = eu.kalafatic.evolution.controller.orchestration.selfdev.SelfDevWorkspaceGuard
                    .requireAssignedWorkspace(context, workingDir);
            rejectMutatingCommand(command);
        } else if (context != null && context.getOrchestrator() != null) {
            Git gitSettings = context.getOrchestrator().getGit();
            if (gitSettings != null) {
                if (gitSettings.getLocalPath() != null && !gitSettings.getLocalPath().isEmpty()) {
                    File subDir = new File(workingDir, gitSettings.getLocalPath());
                    if (subDir.exists() && subDir.isDirectory()) {
                        // WP9: working-directory retargeting is never silent.
                        System.out.println("[GitTool] Retargeting git working directory: "
                                + workingDir.getAbsolutePath() + " -> " + subDir.getAbsolutePath());
                        gitWorkingDir = subDir;
                    }
                }
                if (gitSettings.getBranch() != null && !gitSettings.getBranch().isEmpty()) {
                    branch = gitSettings.getBranch();
                }
            }
        }

        ShellTool shell = new ShellTool();

        // SPECIALIZED LOGIC: Commit metadata injection
        if (command.startsWith("commit")) {
            executeWithRetry(shell, "git add .", gitWorkingDir, context);

            StringBuilder metadata = new StringBuilder();
            if (context != null && context.getOrchestrationState() != null) {
                String iterationId = context.getOrchestrationState().getCurrentIterationId();
                String taskId = context.getCurrentTaskId();
                metadata.append(String.format("[EVO-META] [Iteration: %s] [Task: %s]",
                    iterationId != null ? iterationId : "unknown",
                    taskId != null ? taskId : "none"));

                // Evolutionary Lineage Injection
                eu.kalafatic.evolution.controller.orchestration.selfdev.EvolutionTree tree = context.getKernelContext().getMemoryService().getEvolutionTree();
                if (tree != null && tree.getCurrentWinnerId() != null) {
                    eu.kalafatic.evolution.controller.orchestration.selfdev.EvolutionNode node = tree.getWinnerNode();
                    if (node != null) {
                        metadata.append(String.format("\n[EVO-LINEAGE] [Node: %s] [Parent: %s] [Mutation: %s] [Fitness: %.2f]",
                            node.getId(),
                            node.getParentId() != null ? node.getParentId() : "root",
                            node.getStrategy(),
                            node.getFitnessScore()));

                        // Inject affected dimensions if available
                        if (node.getMutationRecord() != null && !node.getMutationRecord().getEngineeringDimensions().isEmpty()) {
                            String dims = node.getMutationRecord().getEngineeringDimensions().entrySet().stream()
                                .map(e -> e.getKey() + "=" + e.getValue())
                                .collect(java.util.stream.Collectors.joining(", "));
                            metadata.append("\n[EVO-DIMENSIONS] ").append(dims);
                        }
                    }
                }
            }

            String commitMsg = command.contains("-m") ? "" : " -m \"Darwin evolution step\"";
            String metadataArg = metadata.length() > 0 ? " -m \"" + metadata.toString().replace("\"", "\\\"") + "\"" : "";
            String fullCommand = "git " + command + commitMsg + metadataArg;
            return executeWithRetry(shell, fullCommand, gitWorkingDir, context);
        }

        // SPECIALIZED LOGIC: Push handling
        if (command.startsWith("push")) {
            String fullCommand = "git push origin " + branch;
            return executeWithRetry(shell, fullCommand, gitWorkingDir, context);
        }

        // Generic pass-through for other commands (init, checkout, branch, etc.)
        String fullCommand = command.startsWith("git ") ? command : "git " + command;
        return executeWithRetry(shell, fullCommand, gitWorkingDir, context);
    }

    private String executeWithRetry(ShellTool shell, String command, File workingDir, TaskContext context) throws Exception {
        try {
            return shell.execute(command, workingDir, context);
        } catch (Exception e) {
            if (!eu.kalafatic.evolution.controller.orchestration.selfdev.SelfDevWorkspaceGuard
                    .isSupervisorOwned(context)
                    && e.getMessage() != null && e.getMessage().contains("index.lock")) {
                if (context != null) context.log("Git lock detected. Attempting to clear stale index.lock.");
                // Try to find .git/index.lock in workingDir or its parents
                File current = workingDir;
                while (current != null) {
                    File gitLock = new File(current, ".git/index.lock");
                    if (gitLock.exists()) {
                        if (gitLock.delete()) {
                            if (context != null) context.log("Stale index.lock removed from " + current.getAbsolutePath() + ". Retrying command.");
                            return shell.execute(command, workingDir, context);
                        }
                    }
                    current = current.getParentFile();
                }
            }
            throw e;
        }
    }

    public List<String> getBranches(File root) throws Exception {
        String output = execute("branch --format=%(refname:short)", root, null);
        List<String> branches = new ArrayList<>();
        if (output != null) {
            for (String line : output.split("\n")) {
                if (!line.trim().isEmpty()) {
                    branches.add(line.trim());
                }
            }
        }
        return branches;
    }

    // --- Supervisor ownership boundary -------------------------------------------------

    /**
     * Git verbs that mutate a repository. In a supervisor-owned SELF-DEV workspace
     * EVO is a worker only: it may inspect, never commit, push, checkout, reset,
     * clean, apply patches or reconfigure Git.
     */
    private static final java.util.Set<String> MUTATING_GIT_COMMANDS = java.util.Set.of(
            "add", "am", "apply", "branch", "checkout", "cherry-pick", "clean", "clone",
            "commit", "config", "fetch", "filter-branch", "gc", "init", "merge", "mv",
            "prune", "pull", "push", "rebase", "reset", "restore", "revert", "rm",
            "stash", "switch", "tag", "update-ref", "worktree");

    private static void rejectMutatingCommand(String command) {
        if (command == null) {
            return;
        }
        String trimmed = command.trim();
        String withoutGit = trimmed.startsWith("git ") ? trimmed.substring(4).trim() : trimmed;
        String verb = withoutGit.split("\\s+", 2)[0].toLowerCase(java.util.Locale.ROOT);
        if (MUTATING_GIT_COMMANDS.contains(verb)) {
            throw new SecurityException("Git mutation '" + verb + "' is owned by the Supervisor and is"
                    + " forbidden in the EVO worker process");
        }
    }

    // --- Specialized Programmatic Git Methods for Evolution Loops, Self-Dev, and LLM Forging ---

    public String commitWorkspace(File workingDir, String message, TaskContext context) throws Exception {
        if (context != null) context.log("GitTool: Committing workspace (Darwin evolution loop)...");
        return execute("commit -m \"" + message + "\"", workingDir, context);
    }

    public String commitSelfDev(File workingDir, String message, TaskContext context) throws Exception {
        if (context != null) context.log("GitTool: Committing self-development (Evo repo) changes...");
        return execute("commit -m \"" + message + "\"", workingDir, context);
    }

    public String commitLlmForging(File workingDir, String message, TaskContext context) throws Exception {
        if (context != null) context.log("GitTool: Committing LLM Forging (LLM repo) changes...");
        return execute("commit -m \"" + message + "\"", workingDir, context);
    }

    public String checkoutBranch(File workingDir, String branch, TaskContext context) throws Exception {
        return execute("checkout " + branch, workingDir, context);
    }

    public String createBranch(File workingDir, String branch, TaskContext context) throws Exception {
        return execute("checkout -b " + branch, workingDir, context);
    }

    public String pushToOrigin(File workingDir, String branch, TaskContext context) throws Exception {
        return execute("push", workingDir, context);
    }

    public String pullFromOrigin(File workingDir, String branch, TaskContext context) throws Exception {
        return execute("pull", workingDir, context);
    }

    public String rollback(File workingDir, TaskContext context) throws Exception {
        execute("reset --hard HEAD", workingDir, context);
        return execute("clean -fd", workingDir, context);
    }
}
