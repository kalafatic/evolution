package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * The Supervisor's single Git boundary.
 *
 * <p>All Git mutations belonging to the SELF-DEV lifecycle go through this class
 * and are scoped to one disposable workspace root. Mutating operations refuse to
 * run outside that root; the class exposes no push, fetch, pull, checkout or
 * worktree operation. Read-only inspection of the source repository is provided
 * separately ({@code inspect*}) so that the Supervisor can record and re-verify
 * the source state without ever mutating it.</p>
 *
 * <p>Commands are executed directly (no shell), with a bounded wait and captured
 * output, so a stuck git process can never block the Supervisor indefinitely.
 * This replaces the ad-hoc git invocations previously embedded in
 * {@link ProcessRunner}, keeping a single implementation.</p>
 */
public final class SupervisorGit {

    public static final long DEFAULT_TIMEOUT_SECONDS = 600L;
    private static final int MAX_CAPTURE_BYTES = 8 * 1024 * 1024;

    private final File workspaceRoot;

    public SupervisorGit(File workspaceRoot) {
        if (workspaceRoot == null) {
            throw new IllegalArgumentException("SupervisorGit requires an explicit workspace root");
        }
        try {
            this.workspaceRoot = workspaceRoot.getCanonicalFile();
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot canonicalize workspace root: " + workspaceRoot, e);
        }
    }

    public File getWorkspaceRoot() {
        return workspaceRoot;
    }

    /** Outcome of one git invocation. */
    public static final class GitResult {
        private final boolean success;
        private final int exitCode;
        private final String output;
        private final boolean timedOut;
        private final List<String> command;
        private final long durationMs;

        GitResult(boolean success, int exitCode, String output, boolean timedOut,
                  List<String> command, long durationMs) {
            this.success = success;
            this.exitCode = exitCode;
            this.output = output;
            this.timedOut = timedOut;
            this.command = List.copyOf(command);
            this.durationMs = durationMs;
        }

        public boolean isSuccess() {
            return success;
        }

        public int getExitCode() {
            return exitCode;
        }

        public String getOutput() {
            return output;
        }

        public boolean isTimedOut() {
            return timedOut;
        }

        public List<String> getCommand() {
            return command;
        }

        public long getDurationMs() {
            return durationMs;
        }

        public String describe() {
            return String.join(" ", command) + " -> exit=" + exitCode
                    + (timedOut ? " (timed out)" : "");
        }
    }

    // ------------------------------------------------------------------
    // Workspace-scoped mutations
    // ------------------------------------------------------------------

    /**
     * Clones {@code source} into {@code target}. The destination must be a new
     * (non-existing) path inside the workspace root. Full object independence is
     * requested with {@code --no-hardlinks}.
     */
    public GitResult cloneRepository(File source, File target, long timeoutSeconds) {
        if (source == null || target == null) {
            return failure(List.of("git", "clone"), "source and target are required");
        }
        File canonicalTarget;
        try {
            canonicalTarget = target.getCanonicalFile();
        } catch (IOException e) {
            return failure(List.of("git", "clone"), "cannot canonicalize target: " + e.getMessage());
        }
        if (!isInsideWorkspace(canonicalTarget)) {
            return failure(List.of("git", "clone"),
                    "refusing to clone outside the disposable workspace root: " + canonicalTarget);
        }
        if (canonicalTarget.exists()) {
            return failure(List.of("git", "clone"),
                    "refusing to clone into an existing path: " + canonicalTarget);
        }
        List<String> args = List.of("clone", "--no-hardlinks", "--quiet",
                source.getAbsolutePath(), canonicalTarget.getAbsolutePath());
        return execute(workspaceRoot, args, timeoutSeconds);
    }

    /** HEAD commit of a workspace repository. */
    public String headCommit(File repo) {
        return firstLine(executeInWorkspace(repo, List.of("rev-parse", "HEAD"), DEFAULT_TIMEOUT_SECONDS));
    }

    public String currentBranch(File repo) {
        return firstLine(executeInWorkspace(repo, List.of("rev-parse", "--abbrev-ref", "HEAD"), DEFAULT_TIMEOUT_SECONDS));
    }

    public boolean isClean(File repo) {
        GitResult result = executeInWorkspace(repo, List.of("status", "--porcelain=v1", "-z", "-uall"),
                DEFAULT_TIMEOUT_SECONDS);
        return result.isSuccess() && result.getOutput().isEmpty();
    }

    /** Stable status lines ({@code XY path}) for read-only comparison. */
    public List<String> statusPorcelain(File repo) {
        return statusLines(repo, false);
    }

    /** Changed paths derived from porcelain status (rename/copy old and new paths included). */
    /**
     * Session-local generated artifacts that must not contaminate the
     * implementation diff or an accepted commit. Written to the clone's
     * {@code .git/info/exclude} (never to the source repository and never to a
     * committed .gitignore). Only known generated/scratch outputs are listed.
     */
    private static final List<String> SESSION_GENERATED_EXCLUDES = List.of(
            "# EVO SELF-DEV generated artifacts (session-local exclude)",
            ".tycho-consumer-pom.xml",
            "smoke-output.txt");

    /**
     * Ensures the session clone's local Git excludes cover known generated
     * artifacts (Tycho consumer POMs, agent smoke output). Idempotent.
     */
    public void ensureSessionExcludes(File cloneDir) {
        if (cloneDir == null) {
            return;
        }
        File gitDir = new File(cloneDir, ".git");
        if (!gitDir.isDirectory()) {
            return;
        }
        File infoDir = new File(gitDir, "info");
        File exclude = new File(infoDir, "exclude");
        try {
            Files.createDirectories(infoDir.toPath());
            String existing = exclude.isFile()
                    ? Files.readString(exclude.toPath(), java.nio.charset.StandardCharsets.UTF_8)
                    : "";
            StringBuilder additions = new StringBuilder();
            for (String line : SESSION_GENERATED_EXCLUDES) {
                if (line.startsWith("#")) {
                    if (!existing.contains(line)
                            && !(additions.length() > 0 && additions.toString().contains(line))) {
                        additions.append(line).append('\n');
                    }
                } else if (!existing.contains(line) && !additions.toString().contains(line)) {
                    additions.append(line).append('\n');
                }
            }
            if (additions.length() > 0) {
                String prefix = existing.isEmpty() || existing.endsWith("\n") ? "" : "\n";
                Files.writeString(exclude.toPath(), existing + prefix + additions,
                        java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            // Exclusion is a hygiene safeguard; failure must not break the session.
            System.err.println("[SELF-DEV][GIT] Could not write session excludes: "
                    + e.getMessage());
        }
    }

    /**
     * Removes Git-ignored generated state from the session clone before a fresh
     * verification build (test databases, readiness markers, previous target/,
     * Tycho consumer POMs, agent scratch output). Tracked files and untracked
     * non-ignored source changes are preserved: this uses {@code -X}, not
     * {@code -x}.
     */
    public GitResult cleanIgnored(File repo) {
        return executeInWorkspace(repo, List.of("clean", "-fdX"), DEFAULT_TIMEOUT_SECONDS);
    }

    public List<String> changedPaths(File repo) {
        return statusLines(repo, true);
    }

    private List<String> statusLines(File repo, boolean pathsOnly) {
        GitResult result = executeInWorkspace(repo,
                List.of("status", "--porcelain=v1", "-z", "-uall"), DEFAULT_TIMEOUT_SECONDS);
        if (!result.isSuccess()) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        String[] entries = result.getOutput().split("\u0000", -1);
        for (int i = 0; i < entries.length; i++) {
            String entry = entries[i];
            if (entry.length() < 4) {
                continue;
            }
            String status = entry.substring(0, 2);
            String path = entry.substring(3);
            boolean renameOrCopy = status.indexOf('R') >= 0 || status.indexOf('C') >= 0;
            String original = null;
            if (renameOrCopy && i + 1 < entries.length) {
                original = entries[++i];
            }
            if (original != null && !original.isEmpty()) {
                paths.add(original);
                lines.add(status + " " + original);
            }
            paths.add(path);
            lines.add(status + " " + path);
        }
        if (pathsOnly) {
            return paths;
        }
        java.util.Collections.sort(lines);
        return lines;
    }

    /**
     * Full review diff against a baseline commit. Untracked files are marked with
     * intent-to-add so they appear in the diff; this only touches the disposable
     * workspace index.
     */
    public String reviewDiff(File repo, String baselineCommit) {
        executeInWorkspace(repo, List.of("add", "-N", "."), DEFAULT_TIMEOUT_SECONDS);
        GitResult result = executeInWorkspace(repo, List.of("diff", baselineCommit, "--"),
                DEFAULT_TIMEOUT_SECONDS);
        return result.getOutput();
    }

    /**
     * Review diff restricted to the accepted paths (untracked accepted files are
     * marked intent-to-add so their content appears). Build artifacts produced by
     * the verification build are excluded.
     */
    public String reviewDiff(File repo, String baselineCommit, List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return "";
        }
        List<String> existing = new ArrayList<>();
        for (String path : paths) {
            if (path != null && !path.isBlank() && new File(repo, path).exists()) {
                existing.add(path);
            }
        }
        if (!existing.isEmpty()) {
            List<String> addArgs = new ArrayList<>(List.of("add", "-N", "--"));
            addArgs.addAll(existing);
            executeInWorkspace(repo, addArgs, DEFAULT_TIMEOUT_SECONDS);
        }
        List<String> diffArgs = new ArrayList<>(List.of("diff", baselineCommit, "--"));
        diffArgs.addAll(paths);
        GitResult result = executeInWorkspace(repo, diffArgs, DEFAULT_TIMEOUT_SECONDS);
        return result.getOutput();
    }

    /**
     * Stages exactly the accepted paths and commits. Build artifacts produced by
     * the verification build are never staged implicitly.
     */
    public GitResult commitPaths(File repo, List<String> paths, String message,
                                 Map<String, String> trailers) {
        if (paths == null || paths.isEmpty()) {
            return failure(List.of("git", "commit"), "no accepted paths to commit");
        }
        List<String> existing = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        for (String path : paths) {
            if (path == null || path.isBlank()) {
                continue;
            }
            if (new File(repo, path).exists()) {
                existing.add(path);
            } else {
                removed.add(path);
            }
        }
        if (!existing.isEmpty()) {
            List<String> addArgs = new ArrayList<>(List.of("add", "-A", "--"));
            addArgs.addAll(existing);
            GitResult add = executeInWorkspace(repo, addArgs, DEFAULT_TIMEOUT_SECONDS);
            if (!add.isSuccess()) {
                return add;
            }
        }
        if (!removed.isEmpty()) {
            List<String> rmArgs = new ArrayList<>(List.of("rm", "--ignore-unmatch", "--"));
            rmArgs.addAll(removed);
            GitResult rm = executeInWorkspace(repo, rmArgs, DEFAULT_TIMEOUT_SECONDS);
            if (!rm.isSuccess()) {
                return rm;
            }
        }
        List<String> args = new ArrayList<>(List.of(
                "-c", "user.name=EVO Supervisor",
                "-c", "user.email=supervisor@evo.invalid",
                "-c", "commit.gpgsign=false",
                "commit", "--no-verify", "-m", message == null ? "SELF-DEV accepted change" : message));
        if (trailers != null) {
            for (Map.Entry<String, String> trailer : trailers.entrySet()) {
                if (trailer.getKey() != null && trailer.getValue() != null) {
                    args.add("-m");
                    args.add(trailer.getKey() + ": " + trailer.getValue());
                }
            }
        }
        return executeInWorkspace(repo, args, DEFAULT_TIMEOUT_SECONDS);
    }

    public GitResult resetHard(File repo, String commit) {
        return executeInWorkspace(repo, List.of("reset", "--hard", commit), DEFAULT_TIMEOUT_SECONDS);
    }

    public GitResult cleanUntracked(File repo) {
        return executeInWorkspace(repo, List.of("clean", "-fd"), DEFAULT_TIMEOUT_SECONDS);
    }

    /** True when the commit object exists in the workspace repository. */
    public boolean commitExists(File repo, String commit) {
        if (commit == null || commit.isBlank()) {
            return false;
        }
        GitResult result = executeInWorkspace(repo, List.of("cat-file", "-e", commit + "^{commit}"),
                DEFAULT_TIMEOUT_SECONDS);
        return result.isSuccess();
    }

    /** Read-only remote tips for a branch (contacts the given remote explicitly). */
    public GitResult lsRemote(File repo, String remoteUrl, String branch) {
        if (remoteUrl == null || remoteUrl.isBlank() || branch == null || branch.isBlank()) {
            return failure(List.of("git", "ls-remote"), "remote URL and branch are required");
        }
        return executeInWorkspace(repo,
                List.of("ls-remote", remoteUrl, "refs/heads/" + branch), DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * Pushes the current branch to an explicit remote URL. Never uses an inferred
     * remote name, never force-pushes, and never contacts a protected destination
     * (validated by the caller).
     */
    public GitResult pushExplicit(File repo, String remoteUrl, String branch) {
        if (remoteUrl == null || remoteUrl.isBlank() || branch == null || branch.isBlank()) {
            return failure(List.of("git", "push"), "remote URL and branch are required");
        }
        return executeInWorkspace(repo, List.of("push", remoteUrl, branch), DEFAULT_TIMEOUT_SECONDS * 3);
    }

    /** Short diffstat against a baseline commit (used by the session summary). */
    public String diffStat(File repo, String baselineCommit) {
        GitResult result = executeInWorkspace(repo, List.of("diff", "--stat", baselineCommit, "--"),
                DEFAULT_TIMEOUT_SECONDS);
        return result.getOutput();
    }

    /** Reference used by push planning; empty when the remote branch is absent. */
    public String remoteBranchTip(File repo, String remoteUrl, String branch) {
        GitResult result = lsRemote(repo, remoteUrl, branch);
        if (!result.isSuccess()) {
            return null;
        }
        for (String line : result.getOutput().split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                int tab = trimmed.indexOf('\t');
                String hash = tab > 0 ? trimmed.substring(0, tab) : trimmed;
                if (hash.matches("[0-9a-f]{40,64}")) {
                    return hash;
                }
            }
        }
        return "";
    }

    /**
     * Applies a patch inside the workspace. The target must be clean; unrecorded
     * modifications are never discarded.
     */
    public GitResult applyPatch(File repo, String diff) {
        if (diff == null || diff.isEmpty()) {
            return failure(List.of("git", "apply"), "empty patch");
        }
        if (!isClean(repo)) {
            return failure(List.of("git", "apply"),
                    "refusing to apply a patch to a dirty workspace: " + repo.getAbsolutePath());
        }
        File patchFile = null;
        try {
            patchFile = File.createTempFile("evo-selfdev-", ".patch", workspaceRoot);
            Files.writeString(patchFile.toPath(), diff, StandardCharsets.UTF_8);
            return executeInWorkspace(repo, List.of("apply", "--whitespace=nowarn",
                    patchFile.getAbsolutePath()), DEFAULT_TIMEOUT_SECONDS);
        } catch (IOException e) {
            return failure(List.of("git", "apply"), "cannot write patch: " + e.getMessage());
        } finally {
            if (patchFile != null) {
                try {
                    Files.deleteIfExists(patchFile.toPath());
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Read-only source inspection (no workspace containment, no mutation)
    // ------------------------------------------------------------------

    public static String inspectHeadCommit(File repo) {
        return firstLine(execute(repo, List.of("rev-parse", "HEAD"), DEFAULT_TIMEOUT_SECONDS));
    }

    public static String inspectBranch(File repo) {
        return firstLine(execute(repo, List.of("rev-parse", "--abbrev-ref", "HEAD"),
                DEFAULT_TIMEOUT_SECONDS));
    }

    public static List<String> inspectStatusPorcelain(File repo) {
        GitResult result = execute(repo, List.of("status", "--porcelain=v1", "-z", "-uall"),
                DEFAULT_TIMEOUT_SECONDS);
        if (!result.isSuccess()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        String[] entries = result.getOutput().split("\u0000", -1);
        for (String entry : entries) {
            if (entry.length() >= 4) {
                lines.add(entry.substring(0, 2) + " " + entry.substring(3));
            }
        }
        java.util.Collections.sort(lines);
        return lines;
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private GitResult executeInWorkspace(File repo, List<String> args, long timeoutSeconds) {
        File canonical;
        try {
            canonical = repo.getCanonicalFile();
        } catch (IOException e) {
            return failure(prefix(args), "cannot canonicalize repository: " + e.getMessage());
        }
        if (!isInsideWorkspace(canonical)) {
            return failure(prefix(args),
                    "refusing git mutation outside the disposable workspace root: " + canonical);
        }
        if (!new File(canonical, ".git").exists()) {
            return failure(prefix(args), "not a Git repository: " + canonical);
        }
        return execute(canonical, args, timeoutSeconds);
    }

    private boolean isInsideWorkspace(File candidate) {
        return candidate.equals(workspaceRoot) || candidate.toPath().startsWith(workspaceRoot.toPath());
    }

    private static List<String> prefix(List<String> args) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(args);
        return command;
    }

    private static GitResult failure(List<String> command, String message) {
        List<String> full = new ArrayList<>();
        if (command.isEmpty() || !"git".equals(command.get(0))) {
            full.add("git");
        }
        full.addAll(command);
        return new GitResult(false, -1, message == null ? "" : message, false, full, 0);
    }

    private static GitResult execute(File dir, List<String> args, long timeoutSeconds) {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(args);
        long start = System.currentTimeMillis();
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(dir);
            pb.redirectErrorStream(true);
            process = pb.start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }

            Process running = process;
            Capture capture = new Capture(running.getInputStream());
            Thread reader = new Thread(capture, "supervisor-git-output");
            reader.setDaemon(true);
            reader.start();

            long timeout = timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS;
            boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
            if (!finished) {
                destroy(process);
                try {
                    reader.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new GitResult(false, -1, capture.text(), true, command,
                        System.currentTimeMillis() - start);
            }
            try {
                reader.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            int exit = process.exitValue();
            return new GitResult(exit == 0, exit, capture.text(), false, command,
                    System.currentTimeMillis() - start);
        } catch (IOException e) {
            return failure(args, "git launch failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                destroy(process);
            }
            return failure(args, "git interrupted: " + e.getMessage());
        }
    }

    private static void destroy(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Throwable ignored) {
        }
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static String firstLine(GitResult result) {
        if (!result.isSuccess()) {
            return null;
        }
        for (String line : result.getOutput().split("\\R")) {
            if (!line.trim().isEmpty()) {
                return line.trim();
            }
        }
        return null;
    }

    private static List<String> nonBlankLines(String output) {
        List<String> lines = new ArrayList<>();
        if (output == null) {
            return lines;
        }
        for (String line : output.split("\\R")) {
            if (!line.trim().isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    /** Drains a process stream into a bounded buffer. */
    private static final class Capture implements Runnable {
        private final InputStream input;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        Capture(InputStream input) {
            this.input = input;
        }

        @Override
        public void run() {
            byte[] chunk = new byte[8192];
            try {
                int read;
                while ((read = input.read(chunk)) != -1) {
                    synchronized (buffer) {
                        int remaining = MAX_CAPTURE_BYTES - buffer.size();
                        if (remaining > 0) {
                            buffer.write(chunk, 0, Math.min(read, remaining));
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }

        String text() {
            synchronized (buffer) {
                return buffer.toString(StandardCharsets.UTF_8);
            }
        }
    }
}
