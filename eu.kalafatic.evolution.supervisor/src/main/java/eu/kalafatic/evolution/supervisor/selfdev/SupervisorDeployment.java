package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import eu.kalafatic.evolution.supervisor.ProcessRunner;
import eu.kalafatic.evolution.supervisor.SupervisorMain;

/**
 * Supervisor-owned deployment lifecycle.
 *
 * <p>This is deliberately a thin adapter over the existing ProcessRunner and
 * product layout. It does not introduce a new deployment framework: it stops the
 * EVO under development, builds with the existing Maven runner, copies the built
 * product into a versioned deployment directory, starts it with the existing RCP
 * launcher on the TEIP port, and verifies its runtime health.</p>
 */
public final class SupervisorDeployment implements DeploymentLifecycle {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int DEFAULT_EVO_HTTP_PORT = SupervisorMain.DEFAULT_EVO_SERVER_PORT;

    private final File baseDir;
    private final ProcessRunner runner;
    private final SelfDevSessionEngine.BuildRunner buildRunner;
    private final String healthToken;
    private final boolean enabled;

    public SupervisorDeployment(File baseDir, ProcessRunner runner,
                                SelfDevSessionEngine.BuildRunner buildRunner,
                                String healthToken) {
        this.baseDir = baseDir;
        this.runner = runner;
        this.buildRunner = buildRunner;
        this.healthToken = healthToken == null ? "" : healthToken.trim();
        this.enabled = baseDir != null && runner != null && buildRunner != null;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    // ------------------------------------------------------------------
    // Process lifecycle
    // ------------------------------------------------------------------

    @Override
    public void stopEvo(EvoProcessHint hint) throws Exception {
        if (hint != null && hint.isPresent()) {
            stopHandoverProcess(hint);
        }
        // The /start-evo endpoint owns one child; the ProcessRunner owns the
        // deployment children. Stop both so exactly one EVO remains at most.
        try {
            SupervisorMain.EVOSupervisorServer.stopActiveEvo();
        } catch (Throwable ignored) {
        }
        if (runner != null) {
            runner.stopRCP();
        }
        long deadline = System.currentTimeMillis() + 10_000L;
        while (isEvoRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
        if (isEvoRunning()) {
            throw new IllegalStateException("EVO process did not terminate within 10s");
        }
    }

    private boolean isEvoRunning() {
        boolean runnerOwned = runner != null && runner.isRCPRunning();
        boolean endpointOwned = SupervisorMain.EVOSupervisorServer.isActiveEvoRunning();
        return runnerOwned || endpointOwned;
    }

    /**
     * Terminates the EVO process that handed control to the Supervisor. The PID
     * is identity-checked against the recorded command line so a recycled PID is
     * never killed.
     */
    private void stopHandoverProcess(EvoProcessHint hint) throws Exception {
        if (hint.pid() == ProcessHandle.current().pid()) {
            throw new IllegalStateException(
                    "Refusing to stop the Supervisor's own process during handover");
        }
        ProcessHandle handle = ProcessHandle.of(hint.pid()).orElse(null);
        if (handle == null || !handle.isAlive()) {
            return;
        }
        String recordedCommand = hint.commandLine();
        if (recordedCommand != null && !recordedCommand.isBlank()) {
            String actualCommand = handle.info().commandLine().orElse("");
            if (!actualCommand.isBlank() && !sameCommand(recordedCommand, actualCommand)) {
                throw new IllegalStateException("Handover PID " + hint.pid()
                        + " does not match the recorded EVO command line; refusing to stop it");
            }
        }
        long pid = hint.pid();
        System.out.println("[DEPLOY] Stopping handover EVO process PID " + pid
                + (hint.port() > 0 ? " on port " + hint.port() : ""));
        try {
            handle.descendants().forEach(ProcessHandle::destroy);
        } catch (Throwable ignored) {
        }
        handle.destroy();
        long deadline = System.currentTimeMillis() + 10_000L;
        while (handle.isAlive() && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
        if (handle.isAlive()) {
            try {
                handle.descendants().forEach(ProcessHandle::destroyForcibly);
            } catch (Throwable ignored) {
            }
            handle.destroyForcibly();
            deadline = System.currentTimeMillis() + 5_000L;
            while (handle.isAlive() && System.currentTimeMillis() < deadline) {
                Thread.sleep(200);
            }
        }
        if (handle.isAlive()) {
            throw new IllegalStateException("Handover EVO process PID " + pid
                    + " did not terminate");
        }
    }

    private static boolean sameCommand(String expected, String actual) {
        String e = expected.replace('\\', '/').trim();
        String a = actual.replace('\\', '/').trim();
        return e.equals(a) || a.endsWith(e) || e.endsWith(a);
    }

    // ------------------------------------------------------------------
    // Deployment
    // ------------------------------------------------------------------

    @Override
    public Deployment deployExisting(File workspace, String deploymentId, String commit,
                                     BuildTestEvidence evidence) throws Exception {
        requireUsableEvidence(evidence);
        File product = findProduct(workspace);
        if (product == null) {
            throw new IllegalStateException("No deployable EVO product was produced by the build"
                    + " under " + workspace.getAbsolutePath());
        }
        File sessionDir = workspace.getParentFile();
        if (sessionDir == null) {
            throw new IllegalStateException("Session directory is unavailable for deployment");
        }
        File deploymentRoot = new File(new File(sessionDir, "deployments"), safe(deploymentId));
        File deploymentProduct = new File(deploymentRoot, "product");
        if (deploymentProduct.exists()) {
            deploymentProduct = new File(deploymentRoot, "product-" + System.currentTimeMillis());
        }
        copyTree(product, deploymentProduct);
        writeDeploymentRecord(deploymentRoot, deploymentId, commit, workspace, product,
                deploymentProduct, evidence);
        return new Deployment(deploymentId, deploymentProduct, -1, commit, evidence);
    }

    @Override
    public Deployment buildAndDeploy(File workspace, String deploymentId, long timeoutSeconds)
            throws Exception {
        if (buildRunner == null) {
            throw new IllegalStateException("No build runner is configured");
        }
        BuildTestEvidence evidence = buildRunner.run(workspace, deploymentId, timeoutSeconds);
        requireUsableEvidence(evidence);
        return deployExisting(workspace, deploymentId, headOf(workspace), evidence);
    }

    @Override
    public Deployment startAndVerify(Deployment deployment, long timeoutSeconds) throws Exception {
        if (deployment == null || deployment.productDir() == null) {
            throw new IllegalStateException("Deployment is missing");
        }
        if (runner == null) {
            throw new IllegalStateException("No process runner is configured");
        }
        int expectedPort = expectedEvoPort();
        if (!awaitPortFree(expectedPort, 10_000L)) {
            throw new IllegalStateException("EVO HTTP port " + expectedPort
                    + " is still in use; refusing to start a deployment that TEIP"
                    + " delivery could not reach");
        }
        Map<String, String> environment = childEnvironment();
        boolean started = runner.startRCP(deployment.productDir(),
                deployment.productDir().getAbsolutePath(), null,
                deployment.deploymentId(), environment);
        if (!started || !runner.isRCPRunning()) {
            throw new IllegalStateException("Deployed EVO process did not start");
        }
        int port = runner.getLastChildPort();
        if (port <= 0) {
            stopEvo();
            throw new IllegalStateException("Deployed EVO did not expose a runtime port");
        }
        if (port != expectedPort) {
            stopEvo();
            throw new IllegalStateException("Deployed EVO started on port " + port
                    + " but TEIP delivery targets port " + expectedPort
                    + "; another EVO still holds the contract port");
        }
        Deployment running = deployment.withPort(port);
        String osgi = awaitRuntimeRunning(running, timeoutSeconds);
        if (osgi == null) {
            stopEvo();
            throw new IllegalStateException("Deployed EVO did not reach runtime readiness"
                    + " on port " + port);
        }
        if (osgi.startsWith("UNRESOLVED")) {
            stopEvo();
            throw new IllegalStateException("Deployed EVO has unresolved bundles: " + osgi);
        }
        writeRuntimeRecord(running, "RUNNING", osgi);
        return running;
    }

    @Override
    public void recordAccepted(Deployment deployment, String commit) throws Exception {
        if (deployment == null) {
            return;
        }
        File record = new File(deployment.productDir().getParentFile(), "deployment.properties");
        Properties properties = readProperties(record);
        properties.setProperty("accepted", "true");
        properties.setProperty("acceptedCommit", commit == null ? "" : commit);
        properties.setProperty("acceptedAt", Instant.now().toString());
        properties.setProperty("port", Integer.toString(deployment.port()));
        long pid = runner == null ? -1L : runner.getCurrentPid();
        properties.setProperty("pid", Long.toString(pid));
        writeProperties(record, properties);
        pruneSupersededDeployments(deployment);
    }

    @Override
    public void restoreAndStart(File workspace, String lastAcceptedCommit, String deploymentId,
                                long timeoutSeconds) throws Exception {
        stopEvo();
        Deployment restored = buildAndDeploy(workspace, deploymentId, timeoutSeconds);
        Deployment running = startAndVerify(restored, timeoutSeconds);
        recordAccepted(running, lastAcceptedCommit);
    }

    @Override
    public void close() {
        try {
            stopEvo();
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Product discovery / deployment
    // ------------------------------------------------------------------

    private File findProduct(File workspace) {
        if (workspace == null || !workspace.isDirectory()) {
            return null;
        }
        List<File> candidates = new ArrayList<>();
        try (java.util.stream.Stream<Path> stream = Files.walk(workspace.toPath(), 10)) {
            stream.filter(Files::isDirectory)
                    .map(Path::toFile)
                    .filter(this::isProductDirectory)
                    .forEach(candidates::add);
        } catch (IOException ignored) {
        }
        candidates.sort(Comparator
                .comparingInt((File file) -> productPreference(file))
                .thenComparing(File::getAbsolutePath));
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    private boolean isProductDirectory(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return false;
        }
        File plugins = new File(dir, "plugins");
        if (plugins.isDirectory()) {
            File[] launchers = plugins.listFiles((d, name) ->
                    name.startsWith("org.eclipse.equinox.launcher_") && name.endsWith(".jar"));
            if (launchers != null && launchers.length > 0) {
                return true;
            }
        }
        for (String name : List.of("evo", "evolution", "eclipse", "evo.sh", "evo.exe")) {
            File executable = new File(dir, name);
            if (executable.isFile()) {
                return true;
            }
        }
        return false;
    }

    private int productPreference(File dir) {
        String path = dir.getAbsolutePath().replace('\\', '/');
        if (path.contains("/target/products/") && path.endsWith("/headless")) {
            return 0;
        }
        if (path.contains("/target/products/") && path.endsWith("/evolution")) {
            return 1;
        }
        if (path.contains("/target/products/")) {
            return 2;
        }
        if (path.endsWith("/export") || path.endsWith("/release")) {
            return 3;
        }
        return 4;
    }

    private void copyTree(File source, File target) throws IOException {
        Path sourceRoot = source.getCanonicalFile().toPath();
        try (java.util.stream.Stream<Path> stream = Files.walk(sourceRoot)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                Path destination = target.toPath().resolve(sourceRoot.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else if (Files.isRegularFile(path)) {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.COPY_ATTRIBUTES);
                    if (Files.isExecutable(path)) {
                        destination.toFile().setExecutable(true, false);
                    }
                }
            }
        }
    }

    private void writeDeploymentRecord(File root, String deploymentId, String commit,
                                       File workspace, File sourceProduct, File deployedProduct,
                                       BuildTestEvidence evidence) throws IOException {
        Files.createDirectories(root.toPath());
        Properties properties = new Properties();
        properties.setProperty("deploymentId", deploymentId);
        properties.setProperty("commit", commit == null ? "" : commit);
        properties.setProperty("workspace", workspace.getAbsolutePath());
        properties.setProperty("sourceProduct", sourceProduct.getAbsolutePath());
        properties.setProperty("deployedProduct", deployedProduct.getAbsolutePath());
        properties.setProperty("createdAt", Instant.now().toString());
        properties.setProperty("evidence", evidence == null ? "" : evidence.summary());
        writeProperties(new File(root, "deployment.properties"), properties);
    }

    private void writeRuntimeRecord(Deployment deployment, String status, String osgi)
            throws IOException {
        if (deployment == null) {
            return;
        }
        File record = new File(deployment.productDir().getParentFile(), "runtime.properties");
        Properties properties = new Properties();
        properties.setProperty("deploymentId", deployment.deploymentId());
        properties.setProperty("commit", deployment.commit() == null ? "" : deployment.commit());
        properties.setProperty("pid", Long.toString(runner.getCurrentPid()));
        properties.setProperty("port", Integer.toString(deployment.port()));
        properties.setProperty("status", status);
        properties.setProperty("osgi", osgi == null ? "" : osgi);
        properties.setProperty("verifiedAt", Instant.now().toString());
        writeProperties(record, properties);
    }

    /**
     * Keeps exactly one deployment product: the accepted one. Older products are
     * superseded (their source commit remains recoverable through Git and the
     * accepted source is always rebuildable), so unbounded copies cannot fill the
     * disk during a long autonomous session.
     */
    private void pruneSupersededDeployments(Deployment accepted) {
        if (accepted == null || accepted.productDir() == null) {
            return;
        }
        File deploymentsDir = accepted.productDir().getParentFile().getParentFile();
        if (deploymentsDir == null || !deploymentsDir.isDirectory()) {
            return;
        }
        String keep = canonical(accepted.productDir());
        File[] roots = deploymentsDir.listFiles(File::isDirectory);
        if (roots == null) {
            return;
        }
        for (File root : roots) {
            String rootPath = canonical(root);
            if (keep.equals(rootPath) || keep.startsWith(rootPath + File.separator)) {
                continue;
            }
            try {
                deleteTree(root);
            } catch (IOException e) {
                System.err.println("[DEPLOY] Could not prune deployment "
                        + root.getAbsolutePath() + ": " + e.getMessage());
            }
        }
    }

    private static String canonical(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    private static void deleteTree(File root) throws IOException {
        if (!root.exists()) {
            return;
        }
        try (java.util.stream.Stream<Path> stream = Files.walk(root.toPath())) {
            List<Path> paths = new ArrayList<>();
            stream.forEach(paths::add);
            paths.sort(Comparator.reverseOrder());
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    // ------------------------------------------------------------------
    // Runtime verification
    // ------------------------------------------------------------------

    /**
     * Waits for the established runtime contract: the product process stays alive
     * and {@code GET /server/status} reports RUNNING. Returns the OSGi state
     * ("OK", "UNAVAILABLE: ..." or "UNRESOLVED: ..."), or null when the process
     * never became ready.
     */
    private String awaitRuntimeRunning(Deployment deployment, long timeoutSeconds) {
        long deadline = System.currentTimeMillis() + Math.max(5L, timeoutSeconds) * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (runner == null || !runner.isRCPRunning()) {
                return null;
            }
            // The TEIP health endpoint is the actual task-execution readiness
            // contract; /server/status corroborates that the HTTP server on the
            // contract port is the one that answered.
            if (teipReady(deployment.port()) && serverResponding(deployment.port())) {
                return osgiState(deployment.port());
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /** TEIP 1.1 health with the Supervisor's bearer contract. */
    boolean teipReady(int port) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + port + "/teip/v1/health").openConnection();
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(2000);
            connection.setRequestMethod("GET");
            if (!healthToken.isBlank()) {
                connection.setRequestProperty("Authorization", "Bearer " + healthToken);
            }
            if (connection.getResponseCode() != 200) {
                return false;
            }
            try (InputStream stream = connection.getInputStream()) {
                JsonNode root = MAPPER.readTree(stream.readAllBytes());
                return root.path("ready").asBoolean(false);
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /** The EVO HTTP server on the contract port answers a valid status document. */
    boolean serverResponding(int port) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + port + "/server/status").openConnection();
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(2000);
            connection.setRequestMethod("GET");
            if (connection.getResponseCode() != 200) {
                return false;
            }
            try (InputStream stream = connection.getInputStream()) {
                JsonNode root = MAPPER.readTree(stream.readAllBytes());
                return root.isObject() && root.path("port").asInt(-1) == port;
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    /**
     * Reuses the established OSGi runtime check: a deployed EVO with an
     * unresolved {@code eu.kalafatic.*} bundle is not a healthy runtime.
     */
    String osgiState(int port) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(
                    "http://127.0.0.1:" + port + "/server/osgi").openConnection();
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(2000);
            connection.setRequestMethod("GET");
            if (connection.getResponseCode() != 200) {
                return "UNAVAILABLE: HTTP " + connection.getResponseCode();
            }
            try (InputStream stream = connection.getInputStream()) {
                JsonNode root = MAPPER.readTree(stream.readAllBytes());
                JsonNode bundles = root.path("bundles");
                if (!bundles.isArray()) {
                    return "UNAVAILABLE: no bundles array";
                }
                List<String> unresolved = new ArrayList<>();
                for (JsonNode bundle : bundles) {
                    String symbolicName = bundle.path("symbolicName").asText("");
                    boolean resolved = bundle.path("resolved").asBoolean(true);
                    String state = bundle.path("state").asText("UNKNOWN");
                    if (symbolicName.startsWith("eu.kalafatic.")
                            && (!resolved || "INSTALLED".equals(state))) {
                        unresolved.add(symbolicName + "(" + state + ")");
                    }
                }
                return unresolved.isEmpty() ? "OK" : "UNRESOLVED: " + unresolved;
            }
        } catch (Exception e) {
            return "UNAVAILABLE: " + e.getMessage();
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private boolean awaitPortFree(int port, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + Math.max(1000L, timeoutMillis);
        while (System.currentTimeMillis() < deadline) {
            if (portFree(port)) {
                return true;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return portFree(port);
    }

    private static boolean portFree(int port) {
        try (ServerSocket socket = new ServerSocket(port)) {
            socket.setReuseAddress(true);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static void requireUsableEvidence(BuildTestEvidence evidence) {
        if (evidence == null) {
            throw new IllegalStateException("Deployment build produced no evidence");
        }
        if (evidence.isUnknown()) {
            throw new IllegalStateException("Deployment build did not complete (status "
                    + evidence.getStatus() + ")");
        }
        if (!evidence.isBuildSuccess()) {
            throw new IllegalStateException("Deployment build failed (exit "
                    + evidence.getExitCode() + ")");
        }
        if (!evidence.areTestsExecuted()) {
            throw new IllegalStateException("Deployment tests were not executed");
        }
        List<String> problems = evidence.validationProblems();
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Deployment evidence is incomplete: "
                    + String.join("; ", problems));
        }
    }

    /** TEIP delivery contract port: the same port the task client targets. */
    private static int expectedEvoPort() {
        String explicit = System.getProperty(TeipTaskClient.EVO_HTTP_PORT_PROPERTY);
        if (explicit != null && !explicit.trim().isEmpty()) {
            try {
                int port = Integer.parseInt(explicit.trim());
                if (port > 0) {
                    return port;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return DEFAULT_EVO_HTTP_PORT;
    }

    private Map<String, String> childEnvironment() {
        Map<String, String> environment = new LinkedHashMap<>();
        String token = System.getProperty(TeipTaskClient.TEIP_AUTH_TOKEN_PROPERTY);
        if (token == null || token.isBlank()) {
            token = System.getenv("EVO_TEIP_AUTH_TOKEN");
        }
        if (token != null && !token.isBlank()) {
            environment.put("EVO_TEIP_AUTH_TOKEN", token.trim());
        }
        String mode = System.getProperty("evo.teip.security.mode");
        if (mode == null || mode.isBlank()) {
            mode = System.getenv("TEIP_SECURITY_MODE");
        }
        if (mode != null && !mode.isBlank()) {
            environment.put("TEIP_SECURITY_MODE", mode.trim());
        }
        StringBuilder javaOptions = new StringBuilder();
        String evoHome = System.getProperty("evo.selfdev.evo.home");
        if (evoHome != null && !evoHome.isBlank() && !evoHome.contains(" ")) {
            javaOptions.append("-Duser.home=").append(evoHome.trim());
        }
        if (token != null && !token.isBlank()) {
            appendOption(javaOptions, "-D" + TeipTaskClient.TEIP_AUTH_TOKEN_PROPERTY
                    + "=" + token.trim());
        }
        if (mode != null && !mode.isBlank()) {
            appendOption(javaOptions, "-Devo.teip.security.mode=" + mode.trim());
        }
        for (String name : System.getProperties().stringPropertyNames()) {
            if (!name.startsWith("evo.")
                    || name.equals(TeipTaskClient.TEIP_AUTH_TOKEN_PROPERTY)
                    || name.equals("evo.teip.security.mode")
                    || name.startsWith("evo.selfdev")) {
                continue;
            }
            String value = System.getProperty(name);
            if (value == null || value.contains(" ")) {
                continue;
            }
            appendOption(javaOptions, "-D" + name + "=" + value);
        }
        String existing = System.getenv("JAVA_TOOL_OPTIONS");
        String combined = (existing == null ? "" : existing.trim());
        if (!javaOptions.isEmpty()) {
            combined = combined.isBlank() ? javaOptions.toString()
                    : combined + " " + javaOptions;
        }
        if (!combined.isBlank()) {
            environment.put("JAVA_TOOL_OPTIONS", combined);
        }
        return environment;
    }

    private static void appendOption(StringBuilder options, String option) {
        if (option == null || option.isBlank()) {
            return;
        }
        if (!options.isEmpty()) {
            options.append(' ');
        }
        options.append(option);
    }

    private static Properties readProperties(File file) {
        Properties properties = new Properties();
        if (file != null && file.isFile()) {
            try (InputStream in = Files.newInputStream(file.toPath())) {
                properties.load(in);
            } catch (IOException ignored) {
            }
        }
        return properties;
    }

    private static void writeProperties(File file, Properties properties) throws IOException {
        Files.createDirectories(file.getParentFile().toPath());
        try (java.io.OutputStream out = Files.newOutputStream(file.toPath())) {
            properties.store(out, "Supervisor deployment");
        }
    }

    private static String headOf(File workspace) {
        try {
            return new SupervisorGit(workspace).headCommit(workspace);
        } catch (Exception e) {
            return null;
        }
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "deployment";
        }
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
