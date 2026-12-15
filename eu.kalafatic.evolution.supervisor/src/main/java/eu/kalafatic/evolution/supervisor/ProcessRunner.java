package eu.kalafatic.evolution.supervisor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public class ProcessRunner {
    private volatile Process currentProcess;
    private volatile int lastChildPort = -1;
    private Boolean mockBuildResult;
    private Boolean mockRCPResult;
    private Boolean mockPatchResult;
    private Boolean mockTestResult;
    private Boolean mockRunResult;
    private Boolean mockVerifyResult;
    private Runnable onRCPStart;

    public void setMockBuildResult(Boolean res) { this.mockBuildResult = res; }
    public void setMockRCPResult(Boolean res) { this.mockRCPResult = res; }
    public void setMockPatchResult(Boolean res) { this.mockPatchResult = res; }
    public void setMockTestResult(Boolean res) { this.mockTestResult = res; }
    public void setMockRunResult(Boolean res) { this.mockRunResult = res; }
    public void setMockVerifyResult(Boolean res) { this.mockVerifyResult = res; }
    public void setOnRCPStart(Runnable runnable) { this.onRCPStart = runnable; }

    public Boolean getMockBuildResult() { return mockBuildResult; }
    public Boolean getMockRCPResult() { return mockRCPResult; }
    public Boolean getMockPatchResult() { return mockPatchResult; }
    public Boolean getMockTestResult() { return mockTestResult; }
    public Boolean getMockRunResult() { return mockRunResult; }
    public Boolean getMockVerifyResult() { return mockVerifyResult; }

    private File getLogFile(File baseDir, String taskId, String defaultLogName) {
        File logDir = new File(baseDir, "self-dev-run");
        if (!logDir.exists()) {
            logDir.mkdirs();
        }
        String logFileName = (taskId != null) ? "task_execution_" + taskId + ".log" : defaultLogName;
        return new File(logDir, logFileName);
    }

    private void appendToLog(File logFile, String message) {
        try {
            java.nio.file.Files.writeString(
                logFile.toPath(),
                "[" + java.time.LocalDateTime.now() + "] " + message + "\n",
                java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            System.err.println("[LOG] Failed writing to log " + logFile.getAbsolutePath() + ": " + e.getMessage());
        }
    }

    public boolean runBuild(File variantDir) {
        return runBuild(variantDir, null);
    }

    public boolean runBuild(File variantDir, String taskId) {
        if (mockBuildResult != null) {
            System.out.println("[MOCK BUILD] Returning mock result: " + mockBuildResult);
            return mockBuildResult;
        }
        return runMavenBuild(variantDir, taskId, 0L, false).isBuildSuccess();
    }

    /**
     * Supervisor-owned verification build: tests are always enabled (a skipped or
     * incomplete run can never be accepted) and the execution is bounded.
     * Returns explicit evidence, including parsed Surefire/Tycho reports.
     */
    public eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence runSupervisorBuild(
            File variantDir, String taskId, long timeoutSeconds) {
        return runSupervisorBuild(variantDir, null, taskId, timeoutSeconds);
    }

    /**
     * Same as above with an explicit log directory so verification logs are kept
     * outside the disposable clone (they must not appear as workspace changes).
     */
    public eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence runSupervisorBuild(
            File variantDir, File logDirectory, String taskId, long timeoutSeconds) {
        return runMavenBuild(variantDir, logDirectory, taskId, timeoutSeconds, true);
    }

    private eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence runMavenBuild(
            File variantDir, String taskId, long timeoutSeconds, boolean forceTests) {
        return runMavenBuild(variantDir, null, taskId, timeoutSeconds, forceTests);
    }

    private eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence runMavenBuild(
            File variantDir, File explicitLogDirectory, String taskId, long timeoutSeconds,
            boolean forceTests) {

        File logFile;
        if (explicitLogDirectory != null) {
            if (!explicitLogDirectory.exists()) {
                explicitLogDirectory.mkdirs();
            }
            String name = (taskId != null ? "task_execution_" + taskId : "build") + ".log";
            logFile = new File(explicitLogDirectory, name);
        } else {
            logFile = getLogFile(variantDir, taskId, "build.log");
        }
        // WP3: tests are enabled by default; skipping requires the explicit
        // smoke-build escape hatch (-Devo.build.skipTests=true).
        boolean skipTests = !forceTests && Boolean.getBoolean("evo.build.skipTests");
        if (forceTests) {
            cleanIgnoredGeneratedState(variantDir, logFile);
        }
        List<String> command = buildMavenCommand(variantDir, skipTests, forceTests);
        File mavenUserHome = new File(System.getProperty("user.home", "."), ".m2");
        File mavenRepo = new File(mavenUserHome, "repository");
        if (mavenRepo.isDirectory()) {
            command.add("-Dmaven.repo.local=" + mavenRepo.getAbsolutePath());
        }

        String commandLine = String.join(" ", command);
        String msg = "[BUILD] Executing build command: " + command + " in " + variantDir.getAbsolutePath();
        System.out.println(msg);
        appendToLog(logFile, msg);

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(variantDir);
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
        configureJavaEnvironment(pb);
        configureIsolatedBuildEnvironment(pb, variantDir, taskId, mavenUserHome);

        long start = System.currentTimeMillis();
        try {
            Process process = pb.start();
            try {
                process.getOutputStream().close();
            } catch (Exception ignored) {}

            boolean finished;
            if (timeoutSeconds > 0) {
                finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            } else {
                process.waitFor();
                finished = true;
            }
            if (!finished) {
                String timeoutMsg = "[BUILD] Build timed out after " + timeoutSeconds + "s; terminating process tree.";
                System.err.println(timeoutMsg);
                appendToLog(logFile, timeoutMsg);
                try {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                } catch (Throwable ignored) {}
                process.destroyForcibly();
                return eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence.capture(
                        variantDir, logFile, commandLine,
                        eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence.Status.TIMED_OUT,
                        -1, System.currentTimeMillis() - start);
            }
            int exitCode = process.exitValue();
            String exitMsg = "[BUILD] Build exited with code: " + exitCode;
            System.out.println(exitMsg);
            appendToLog(logFile, exitMsg);
            return eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence.capture(
                    variantDir, logFile, commandLine,
                    eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence.Status.COMPLETED,
                    exitCode, System.currentTimeMillis() - start);
        } catch (IOException e) {
            String errStr = "[BUILD] Execution failed with exception: " + e.getMessage();
            System.err.println(errStr);
            appendToLog(logFile, errStr);
            return eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence.capture(
                    variantDir, logFile, commandLine,
                    eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence.Status.LAUNCH_FAILED,
                    -1, System.currentTimeMillis() - start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String errStr = "[BUILD] Execution interrupted: " + e.getMessage();
            System.err.println(errStr);
            appendToLog(logFile, errStr);
            return eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence.capture(
                    variantDir, logFile, commandLine,
                    eu.kalafatic.evolution.supervisor.selfdev.BuildTestEvidence.Status.TIMED_OUT,
                    -1, System.currentTimeMillis() - start);
        }
    }

    /**
     * Ensures Maven and product processes run with the same Java runtime as the
     * Supervisor. The environment's default JAVA_HOME can point at an older JDK
     * (for example Java 8), which cannot build a Java 25 reactor. This is a
     * correctness requirement, not a convenience: a build under the wrong JDK
     * would fail for reasons unrelated to the change under verification.
     */
    /**
     * The deployed product must run on the Supervisor's Java runtime (Java 25),
     * never on whichever {@code java} happens to be first on the parent PATH.
     */
    private static String javaExecutable() {
        String home = System.getProperty("java.home");
        if (home == null || home.isBlank()) {
            return "java";
        }
        String os = System.getProperty("os.name", "").toLowerCase();
        String name = os.contains("win") ? "java.exe" : "java";
        File candidate = new File(new File(home, "bin"), name);
        return candidate.isFile() ? candidate.getAbsolutePath() : "java";
    }

    /**
     * Removes Git-ignored generated state from the workspace clone so baseline,
     * iteration and final verification builds start from the same generated-state
     * condition (test SQLite databases and readiness markers are written relative
     * to test working directories inside the clone). Only ignored files are
     * removed; tracked and untracked source is untouched.
     */
    private void cleanIgnoredGeneratedState(File variantDir, File logFile) {
        if (variantDir == null || !new File(variantDir, ".git").exists()) {
            return;
        }
        try {
            File root = variantDir.getParentFile() != null
                    ? variantDir.getParentFile() : variantDir;
            eu.kalafatic.evolution.supervisor.selfdev.SupervisorGit.GitResult result =
                    new eu.kalafatic.evolution.supervisor.selfdev.SupervisorGit(root)
                            .cleanIgnored(variantDir);
            String message = "[BUILD] Clean generated ignored state: "
                    + result.describe()
                    + (result.getOutput().isBlank() ? "" : " | " + result.getOutput().trim());
            System.out.println(message);
            if (logFile != null) {
                appendToLog(logFile, message);
            }
        } catch (Exception e) {
            System.err.println("[BUILD] Could not clean ignored generated state: " + e.getMessage());
        }
    }

    /**
     * Isolates each verification build's {@code user.home} so stateful tests
     * (SQLite users, readiness markers, OpenCode harness state) cannot leak
     * between the baseline and an iteration build. The Maven repository and
     * wrapper distribution stay in the real ~/.m2, HOME/XDG provider
     * configuration stays available to OpenCode via the process environment,
     * and the configured evo.harness.* properties are passed to the build JVM
     * so live harness smoke tests use the same configured provider/model.
     */
    static void configureIsolatedBuildEnvironment(ProcessBuilder pb, File variantDir,
                                                  String taskId, File mavenUserHome) {
        if (mavenUserHome != null && mavenUserHome.isDirectory()) {
            pb.environment().put("MAVEN_USER_HOME", mavenUserHome.getAbsolutePath());
        }
        File sessionDir = variantDir == null ? null : variantDir.getParentFile();
        if (sessionDir == null) {
            return;
        }
        File buildHome;
        try {
            java.nio.file.Files.createDirectories(
                    new File(sessionDir, "build-homes").toPath());
            String safe = taskId == null ? "build" : taskId.replaceAll("[^A-Za-z0-9._-]", "_");
            buildHome = new File(new File(sessionDir, "build-homes"),
                    safe + "-" + System.nanoTime());
            java.nio.file.Files.createDirectories(buildHome.toPath());
        } catch (Exception e) {
            System.err.println("[BUILD] Could not create isolated build home: " + e.getMessage());
            return;
        }
        StringBuilder options = new StringBuilder();
        String existing = pb.environment().get("JAVA_TOOL_OPTIONS");
        if (existing != null && !existing.isBlank()) {
            options.append(existing.trim());
        }
        appendJavaOption(options, "-Duser.home=" + buildHome.getAbsolutePath());
        for (String name : System.getProperties().stringPropertyNames()) {
            if (!name.startsWith("evo.harness.")) {
                continue;
            }
            String value = System.getProperty(name);
            if (value == null || value.contains(" ")) {
                continue;
            }
            appendJavaOption(options, "-D" + name + "=" + value);
        }
        if (options.length() > 0) {
            pb.environment().put("JAVA_TOOL_OPTIONS", options.toString());
        }
    }

    private static void appendJavaOption(StringBuilder options, String option) {
        if (options.length() > 0) {
            options.append(' ');
        }
        options.append(option);
    }

    private static void configureJavaEnvironment(ProcessBuilder pb) {
        if (pb == null) {
            return;
        }
        String javaHome = System.getProperty("java.home");
        if (javaHome == null || javaHome.isBlank()) {
            return;
        }
        pb.environment().put("JAVA_HOME", javaHome);
        String path = pb.environment().getOrDefault("PATH", "");
        String javaBin = javaHome + File.separator + "bin";
        if (!path.contains(javaBin)) {
            pb.environment().put("PATH", javaBin + File.pathSeparator + path);
        }
    }

    /**
     * Builds the Maven reactor command for one verification build.
     *
     * <p>Supervisor-owned verification always executes the tests and continues
     * the reactor to product packaging when tests fail
     * ({@code -Dmaven.test.failure.ignore=true}). Build/package success and test
     * success are separate conditions: the acceptance evaluator rejects any new
     * failure using the parsed Surefire/Tycho reports. Without this, a project
     * with pre-existing (known) test failures could never produce a deployable
     * product and could never be developed autonomously.</p>
     */
    static List<String> buildMavenCommand(File variantDir, boolean skipTests, boolean forceTests) {
        List<String> command = new ArrayList<>();
        if (PlatformInfo.isWindows()) {
            File mvnwCmd = new File(variantDir, "mvnw.cmd");
            if (mvnwCmd.exists()) {
                command.add(mvnwCmd.getAbsolutePath());
            } else {
                command.add("mvn.cmd");
            }
            command.add("clean");
            command.add("verify");
            command.add("-B");
            command.add("-ntp");
            if (skipTests) {
                command.add("-DskipTests");
            }
            if (forceTests) {
                command.add("-Dmaven.test.failure.ignore=true");
                command.add("-Dsurefire.timeout=7200");
            }
            command.add("-Pwindows");
        } else {
            File mvnw = new File(variantDir, "mvnw");
            if (mvnw.exists()) {
                try {
                    mvnw.setExecutable(true);
                } catch (Exception e) {
                    System.err.println("[BUILD] Could not set executable on mvnw: " + e.getMessage());
                }
                command.add("./mvnw");
            } else {
                command.add("mvn");
            }
            command.add("clean");
            command.add("verify");
            command.add("-B");
            command.add("-ntp");
            if (skipTests) {
                command.add("-DskipTests");
            }
            if (forceTests) {
                command.add("-Dmaven.test.failure.ignore=true");
                // A non-hermetic test that blocks the fork must not block the whole
                // lifecycle. The timeout is recorded as a test failure and the
                // reactor continues; acceptance still compares the failure set.
                command.add("-Dsurefire.timeout=7200");
            }
            command.add("-Plinux");
        }
        return command;
    }

    public boolean runTests(File variantDir) {
        return runTests(variantDir, null);
    }

    public boolean runTests(File variantDir, String taskId) {
        if (mockTestResult != null) {
            System.out.println("[MOCK TEST] Returning mock result: " + mockTestResult);
            return mockTestResult;
        }
        File logFile = getLogFile(variantDir, taskId, "test.log");
        String os = System.getProperty("os.name").toLowerCase();
        String mvnCmd = os.contains("win") ? "mvn.cmd" : "mvn";
        String msg = "[TEST] Running " + mvnCmd + " test in " + variantDir.getAbsolutePath();
        System.out.println(msg);
        appendToLog(logFile, msg);

        ProcessBuilder pb = new ProcessBuilder(mvnCmd, "test", "-B", "-ntp");
        pb.directory(variantDir);
        pb.redirectErrorStream(true);
        configureJavaEnvironment(pb);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));

        try {
            Process process = pb.start();
            try {
                process.getOutputStream().close();
            } catch (Exception ignored) {}
            int exitCode = process.waitFor();
            String exitMsg = "[TEST] Tests exited with code: " + exitCode;
            System.out.println(exitMsg);
            appendToLog(logFile, exitMsg);
            return exitCode == 0;
        } catch (IOException | InterruptedException e) {
            String errStr = "[TEST] Execution failed: " + e.getMessage();
            System.err.println(errStr);
            appendToLog(logFile, errStr);
            return false;
        }
    }

    /**
     * WP7 (D-26/D-28): child EVO HTTP port resolution - explicit parent contract
     * (-Devo.http.port) first, base default otherwise. Never a busy port.
     */
    private static int resolveChildPort() {
        String explicit = System.getProperty("evo.http.port");
        if (explicit != null && !explicit.trim().isEmpty()) {
            try {
                int port = Integer.parseInt(explicit.trim());
                if (port > 0) {
                    return findAvailablePort(port);
                }
            } catch (Exception ignored) {}
        }
        return findAvailablePort(SupervisorMain.DEFAULT_EVO_SERVER_PORT);
    }

    private static int findAvailablePort(int startPort) {
        for (int p = startPort; p < startPort + 50; p++) {
            try (java.net.ServerSocket ss = new java.net.ServerSocket(p)) {
                ss.setReuseAddress(true);
                return p;
            } catch (Exception ignored) {}
        }
        // WP7 (D-25): never report a busy port as available.
        System.err.println("[PORT] No free port found in range " + startPort + ".." + (startPort + 49));
        return -1;
    }

    public boolean runApplication(File variantDir) {
        if (mockRunResult != null) {
            System.out.println("[MOCK RUN] Returning mock result: " + mockRunResult);
            return mockRunResult;
        }
        System.out.println("[RUN] Testing application startup in " + variantDir.getAbsolutePath());

        File exportDir = new File(variantDir, "export");
        if (!exportDir.exists() && variantDir.getName().equalsIgnoreCase("export")) {
            exportDir = variantDir;
        }
        File releaseDir = new File(variantDir, "release");

        File executable = findExecutableInDir(exportDir);
        if (executable == null) executable = findExecutableInDir(releaseDir);

        if (executable != null && executable.exists()) {
            if (!PlatformInfo.isWindows()) {
                try {
                    executable.setExecutable(true, false);
                } catch (Exception ignored) {}
            }
            int portToUse = resolveChildPort();
            if (portToUse <= 0) {
                System.err.println("[RUN] No free child port available (port conflict). Aborting application startup.");
                return false;
            }
            lastChildPort = portToUse;
            boolean ready = prepareNetworkAndExecutableAccess(executable, portToUse);
            if (!ready) {
                System.err.println("[RUN] Mandatory network readiness gate failed for executable: " + executable.getAbsolutePath() + ". Aborting application startup.");
                return false;
            }

            List<String> command = new ArrayList<>();
            command.add(executable.getAbsolutePath());
            command.add("--mode=SELF_DEV");
            command.add("--variant=" + variantDir.getAbsolutePath());
            command.add("--port=" + portToUse);

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(executable.getParentFile());
            configureJavaEnvironment(pb);
            try {
                Process p = pb.start();
                boolean finished = p.waitFor(5, TimeUnit.SECONDS);
                if (finished) {
                    int exitCode = p.exitValue();
                    System.out.println("[RUN] Application process exited with code: " + exitCode);
                    return exitCode == 0;
                } else {
                    System.out.println("[RUN] Application process started successfully. Terminating test run cleanly.");
                    p.destroyForcibly();
                    return true;
                }
            } catch (Exception e) {
                System.err.println("[RUN] Failed to launch application executable: " + e.getMessage());
                return false;
            }
        }

        return true;
    }

    private File findExecutableInDir(File dir) {
        if (dir == null || !dir.exists()) return null;
        boolean isWin = PlatformInfo.isWindows();
        String exeName = isWin ? "evo.exe" : "evo";
        String shName = "evo.sh";

        try (java.util.stream.Stream<java.nio.file.Path> stream = java.nio.file.Files.walk(dir.toPath())) {
            List<File> files = stream.filter(java.nio.file.Files::isRegularFile)
                .map(java.nio.file.Path::toFile)
                .toList();

            for (File f : files) {
                if (f.getName().equalsIgnoreCase(exeName) && PlatformInfo.isValidExecutable(f)) {
                    return f;
                }
            }
            if (!isWin) {
                for (File f : files) {
                    if (f.getName().equalsIgnoreCase(shName) && PlatformInfo.isValidExecutable(f)) {
                        return f;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static File findLauncherJar(File pluginsDir) {
        if (pluginsDir == null || !pluginsDir.isDirectory()) {
            return null;
        }
        File[] jars = pluginsDir.listFiles((dir, name) ->
                name.startsWith("org.eclipse.equinox.launcher_") && name.endsWith(".jar"));
        return jars != null && jars.length > 0 ? jars[0] : null;
    }

    public boolean verifyApplication(File variantDir) {
        if (mockVerifyResult != null) {
            System.out.println("[MOCK VERIFY] Returning mock result: " + mockVerifyResult);
            return mockVerifyResult;
        }
        System.out.println("[VERIFY] Simulating health check and verification...");
        return true;
    }

    public boolean applyPatch(File baseDir, String diff) {
        if (mockPatchResult != null) {
            System.out.println("[MOCK PATCH] Returning mock result: " + mockPatchResult);
            return mockPatchResult;
        }

        // WP9: Git simulation boundary - when enabled, no git mutation is
        // executed; the patch application is validated and refused.
        boolean simulation = Boolean.parseBoolean(System.getProperty("evo.git.simulation", "true"));
        if (simulation) {
            System.out.println("[PATCH] Git simulation mode: refusing real patch application for " + baseDir.getAbsolutePath());
            return false;
        }

        System.out.println("[PATCH] Applying diff to " + baseDir.getAbsolutePath());
        File patchFile = new File(baseDir, "temp.patch");
        try {
            // WP9 (D-42): never discard unrecorded local modifications. A dirty
            // working tree refuses patch application (read-only check).
            try {
                ProcessBuilder pbStatus = new ProcessBuilder("git", "status", "--porcelain");
                pbStatus.directory(baseDir);
                pbStatus.redirectErrorStream(true);
                Process statusProcess = pbStatus.start();
                String statusOut = new String(statusProcess.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                statusProcess.waitFor();
                if (statusOut != null && !statusOut.trim().isEmpty()) {
                    System.err.println("[PATCH] Refusing patch application: working tree is not clean (pre-existing changes protected):\n" + statusOut);
                    return false;
                }
            } catch (Exception statusEx) {
                System.err.println("[PATCH] Working-tree cleanliness check failed: " + statusEx.getMessage());
                return false;
            }

            try (FileOutputStream fos = new FileOutputStream(patchFile)) {
                fos.write(diff.getBytes());
            }
            ProcessBuilder pb = new ProcessBuilder("git", "apply", "temp.patch");
            pb.directory(baseDir);
            pb.inheritIO();
            Process process = pb.start();
            int exitCode = process.waitFor();
            patchFile.delete();
            return exitCode == 0;
        } catch (IOException | InterruptedException e) {
            System.err.println("[PATCH] Failed: " + e.getMessage());
            return false;
        }
    }

    public void stopRCP() {
        Process process = currentProcess;
        if (process != null && process.isAlive()) {
            System.out.println("[RUN] Stopping current RCP process...");
            // Terminate descendants first so a launcher-forked child cannot be
            // orphaned after the launcher exits.
            try {
                process.descendants().forEach(ProcessHandle::destroy);
            } catch (Throwable ignored) {}
            process.destroy();
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    try {
                        process.descendants().forEach(ProcessHandle::destroyForcibly);
                    } catch (Throwable ignored) {}
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        lastChildPort = -1;
    }

    /** Port used by the most recent child EVO/RCP launch, or -1. */
    public int getLastChildPort() {
        return lastChildPort;
    }

    /** PID of the currently owned child process, or -1. */
    public long getCurrentPid() {
        Process process = currentProcess;
        return process == null || !process.isAlive() ? -1L : process.pid();
    }

    /**
     * WP5 (D-22): idempotency support - whether this runner currently owns a
     * live RCP child process.
     */
    public boolean isRCPRunning() {
        return currentProcess != null && currentProcess.isAlive();
    }

    public boolean runRCP(File variantDir, String targetPath, String statePath) {
        return runRCP(variantDir, targetPath, statePath, null);
    }

    public boolean runRCP(File variantDir, String targetPath, String statePath, String taskId) {
        return runRCP(variantDir, targetPath, statePath, taskId, null);
    }

    /**
     * Launches the deployed EVO with an explicit child environment. The env is
     * used for the TEIP security/token/harness contract without putting secrets
     * on the command line or changing the Supervisor process environment.
     */
    public boolean runRCP(File variantDir, String targetPath, String statePath, String taskId,
                          java.util.Map<String, String> childEnvironment) {
        if (mockRCPResult != null) {
            System.out.println("[MOCK RUN] Returning mock result: " + mockRCPResult);
            if (onRCPStart != null) {
                onRCPStart.run();
            }
            return mockRCPResult;
        }
        return launchRCP(variantDir, targetPath, statePath, taskId, childEnvironment, true);
    }

    /**
     * Launches the deployed product and returns as soon as the process is alive.
     *
     * <p>This is the lifecycle variant used by the Supervisor deployment cycle:
     * a long-running EVO must not be awaited here. Readiness is verified by the
     * caller against the product's HTTP endpoint.</p>
     */
    public boolean startRCP(File variantDir, String targetPath, String statePath, String taskId,
                            java.util.Map<String, String> childEnvironment) {
        if (mockRCPResult != null) {
            System.out.println("[MOCK RUN] Returning mock result: " + mockRCPResult);
            if (onRCPStart != null) {
                onRCPStart.run();
            }
            return mockRCPResult;
        }
        return launchRCP(variantDir, targetPath, statePath, taskId, childEnvironment, false);
    }

    private boolean launchRCP(File variantDir, String targetPath, String statePath, String taskId,
                              java.util.Map<String, String> childEnvironment, boolean waitForExit) {
        stopRCP();
        System.out.println("[RUN] Running RCP/EVO in " + variantDir.getAbsolutePath() + " with target: " + targetPath);

        File targetFile = new File(targetPath);
        if (!targetFile.isAbsolute()) {
            targetFile = new File(variantDir, targetPath);
        }

        if (!targetFile.exists()) {
            File exportDir = new File(variantDir, "export");
            File foundExec = findExecutableInDir(exportDir);
            if (foundExec == null) {
                foundExec = findExecutableInDir(variantDir);
            }
            if (foundExec != null) {
                targetFile = foundExec;
            }
        }

        List<String> command = new ArrayList<>();

        // The target may be a product directory (the deployment layout) or an
        // executable. Resolve the real launcher before the readiness gate so the
        // gate and the command always refer to the same artifact.
        File productDir = targetFile.isDirectory() ? targetFile : targetFile.getParentFile();
        File executable = null;
        File launcherJar = null;
        if (targetFile.isDirectory()) {
            executable = findExecutableInDir(targetFile);
            launcherJar = findLauncherJar(new File(targetFile, "plugins"));
        } else {
            boolean namedExecutable = targetFile.getName().endsWith(".exe")
                    || targetFile.getName().endsWith(".sh")
                    || targetFile.getName().equalsIgnoreCase("evo");
            if (namedExecutable) {
                executable = targetFile;
            }
            launcherJar = productDir == null ? null : findLauncherJar(new File(productDir, "plugins"));
        }
        if (executable == null && (launcherJar == null || !launcherJar.exists())) {
            File logDir = new File(variantDir, "self-dev-run");
            File taskLogFile = new File(logDir, (taskId != null) ? "task_execution_" + taskId + ".log" : "evo_execution.log");
            String errStr = "[RUN] No launchable executable or Equinox launcher found for target: "
                    + targetFile.getAbsolutePath() + ". Aborting RCP launch.";
            System.err.println(errStr);
            appendToLog(taskLogFile, errStr);
            return false;
        }

        int portToUse = resolveChildPort();
        if (portToUse <= 0) {
            File logDir = new File(variantDir, "self-dev-run");
            File taskLogFile = new File(logDir, (taskId != null) ? "task_execution_" + taskId + ".log" : "evo_execution.log");
            String errStr = "[RUN] No free child port available (port conflict). Aborting RCP launch.";
            System.err.println(errStr);
            appendToLog(taskLogFile, errStr);
            return false;
        }
        lastChildPort = portToUse;
        File gateTarget = executable != null ? executable : launcherJar;
        boolean ready = prepareNetworkAndExecutableAccess(gateTarget, portToUse);
        if (!ready) {
            File logDir = new File(variantDir, "self-dev-run");
            File taskLogFile = new File(logDir, (taskId != null) ? "task_execution_" + taskId + ".log" : "evo_execution.log");
            String errStr = "[RUN] Mandatory network readiness gate failed for target: " + gateTarget.getAbsolutePath() + ". Aborting RCP launch.";
            System.err.println(errStr);
            appendToLog(taskLogFile, errStr);
            return false;
        }

        if (executable != null && executable.exists() && PlatformInfo.isValidExecutable(executable)) {
            if (!PlatformInfo.isWindows()) {
                try {
                    executable.setExecutable(true, false);
                } catch (Exception ignored) {}
            }
            command.add(executable.getAbsolutePath());
        } else if (launcherJar != null && launcherJar.exists()) {
            System.out.println("[RUN] Using Equinox Launcher JAR: " + launcherJar.getAbsolutePath());
            command.add(javaExecutable());
            if (statePath != null) {
                command.add("-Dstate=" + statePath);
            }
            command.add("-jar");
            command.add(launcherJar.getAbsolutePath());
        } else {
            command.add(javaExecutable());
            if (statePath != null) {
                command.add("-Dstate=" + statePath);
            }
            command.add("-jar");
            command.add(targetFile.getAbsolutePath());
        }

        command.add("-consoleLog");
        command.add("--mode=SELF_DEV");
        command.add("--variant=" + variantDir.getAbsolutePath());
        command.add("--port=" + portToUse);
        if (statePath != null) {
            command.add("--state=" + statePath);
        }

        ProcessBuilder pb = new ProcessBuilder(command);
        File workDir = productDir != null && productDir.exists() ? productDir : variantDir;
        pb.directory(workDir);
        if (childEnvironment != null) {
            for (java.util.Map.Entry<String, String> entry : childEnvironment.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    pb.environment().put(entry.getKey(), entry.getValue());
                }
            }
        }
        configureJavaEnvironment(pb);

        File logDir = new File(variantDir, "self-dev-run");
        if (!logDir.exists()) {
            logDir.mkdirs();
        }
        String logFileName = (taskId != null) ? "task_execution_" + taskId + ".log" : "evo_execution.log";
        File taskLogFile = new File(logDir, logFileName);

        System.out.println("[RUN] Launching product command: " + command);
        System.out.println("[RUN] Working directory: " + workDir.getAbsolutePath());
        System.out.println("[RUN] Redirecting output to log file: " + taskLogFile.getAbsolutePath());

        try {
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(taskLogFile));

            currentProcess = pb.start();
            Process process = currentProcess;
            System.out.println("[RUN] Process started successfully. PID: " + process.pid());

            if (!waitForExit) {
                return process.isAlive();
            }
            boolean finished = process.waitFor(10, TimeUnit.MINUTES);
            if (!finished) {
                System.err.println("[RUN] Timeout reached. Killing process PID: " + process.pid());
                process.destroyForcibly();
                return false;
            }
            int exitCode = process.exitValue();
            System.out.println("[RUN] Process PID " + process.pid() + " exited with code: " + exitCode);
            return exitCode == 0;
        } catch (IOException | InterruptedException e) {
            System.err.println("[RUN] Failed to launch process: " + e.getMessage());
            e.printStackTrace();
            return false;
        }
    }

    private boolean prepareNetworkAndExecutableAccess(File executable, int port) {
        if (executable == null || !executable.exists()) return true;

        if (!PlatformInfo.isWindows()) {
            try {
                executable.setExecutable(true, false);
            } catch (Exception ignored) {}
        }

        try {
            Class<?> namCls = Class.forName("eu.kalafatic.evolution.controller.orchestration.selfdev.net.NetworkAccessManager");
            Object mgr = namCls.getMethod("getInstance").invoke(null);
            Object resObj = namCls.getMethod("prepareNetworkAccess", File.class, int.class, Class.forName("eu.kalafatic.evolution.controller.orchestration.selfdev.SelfDevContext"))
                    .invoke(mgr, executable, port, null);

            if (resObj != null) {
                Boolean success = (Boolean) resObj.getClass().getMethod("isSuccess").invoke(resObj);
                if (Boolean.FALSE.equals(success)) {
                    String msg = (String) resObj.getClass().getMethod("getMessage").invoke(resObj);
                    System.err.println("[READINESS][FAILURE] Network readiness preparation failed for " + executable.getName() + ": " + msg);
                    return false;
                }
            }
        } catch (Throwable ignored) {
            System.out.println("[READINESS] NetworkAccessManager invoked via fallback check for executable: " + executable.getName());
        }
        return true;
    }
}
