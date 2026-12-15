package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Properties;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.sun.net.httpserver.HttpServer;

import eu.kalafatic.evolution.supervisor.ProcessRunner;

/**
 * Runtime verification must use the established EVO contracts: TEIP health
 * ({@code ready=true} on the task-execution port) and the server status document
 * on the same port. The OSGi check remains best-effort because headless EVO
 * reports {@code BundleContext not available}.
 */
public class SupervisorDeploymentTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void teipHealthIsReadyAndUsesTheBearerToken() throws Exception {
        runningServer = server(true, true, "{\"bundles\":[]}");
        try {
            SupervisorDeployment deployment = deployment("probe-token");
            assertTrue(deployment.teipReady(runningServer.getAddress().getPort()));
            assertEquals("Bearer probe-token", authorization);
        } finally {
            stopServer();
        }
    }

    @Test
    public void teipHealthRejectsANotReadyRuntime() throws Exception {
        runningServer = server(false, true, "{\"bundles\":[]}");
        try {
            assertFalse(deployment(null).teipReady(runningServer.getAddress().getPort()));
        } finally {
            stopServer();
        }
    }

    @Test
    public void serverStatusMustReportTheContractPort() throws Exception {
        runningServer = server(true, true, "{\"bundles\":[]}");
        try {
            SupervisorDeployment deployment = deployment(null);
            assertTrue(deployment.serverResponding(runningServer.getAddress().getPort()));
        } finally {
            stopServer();
        }
    }

    @Test
    public void osgiStateRejectsUnresolvedEvoBundles() throws Exception {
        runningServer = server(true, true, "{\"bundles\":["
                + "{\"symbolicName\":\"eu.kalafatic.evolution.controller\",\"resolved\":true,\"state\":\"ACTIVE\"},"
                + "{\"symbolicName\":\"eu.kalafatic.evolution.view\",\"resolved\":false,\"state\":\"INSTALLED\"}]}");
        try {
            String state = deployment(null).osgiState(runningServer.getAddress().getPort());
            assertTrue(state, state.startsWith("UNRESOLVED"));
            assertTrue(state, state.contains("eu.kalafatic.evolution.view"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void osgiStateAcceptsResolvedEvoBundles() throws Exception {
        runningServer = server(true, true, "{\"bundles\":["
                + "{\"symbolicName\":\"eu.kalafatic.evolution.controller\",\"resolved\":true,\"state\":\"ACTIVE\"}]}");
        try {
            assertEquals("OK", deployment(null).osgiState(runningServer.getAddress().getPort()));
        } finally {
            stopServer();
        }
    }

    @Test
    public void osgiStateTreatsHeadlessBundleContextFailureAsUnavailable() throws Exception {
        runningServer = server(true, true, "{\"error\":\"BundleContext not available\"}", 500);
        try {
            String state = deployment(null).osgiState(runningServer.getAddress().getPort());
            assertTrue(state, state.startsWith("UNAVAILABLE"));
        } finally {
            stopServer();
        }
    }

    @Test
    public void stopEvoRefusesToStopTheSupervisorsOwnProcess() throws Exception {
        DeploymentLifecycle.EvoProcessHint hint = new DeploymentLifecycle.EvoProcessHint(
                ProcessHandle.current().pid(), 28080, null);
        try {
            deployment(null).stopEvo(hint);
            org.junit.Assert.fail("the Supervisor must never stop its own process");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("own process"));
        }
    }

    @Test
    public void recordingAnAcceptedDeploymentKeepsOnlyTheAcceptedProduct() throws Exception {
        File session = tempFolder.newFolder("session");
        File deployments = new File(session, "deployments");
        File oldProduct = new File(deployments, "it-1/product");
        File newProduct = new File(deployments, "it-2/product");
        Files.createDirectories(oldProduct.toPath());
        Files.createDirectories(newProduct.toPath());
        Files.writeString(new File(oldProduct, "marker.txt").toPath(), "old");
        Files.writeString(new File(newProduct, "marker.txt").toPath(), "new");

        SupervisorDeployment deployment = deployment(null);
        DeploymentLifecycle.Deployment accepted = new DeploymentLifecycle.Deployment(
                "it-2", newProduct, 28080, "abc123", null);
        deployment.recordAccepted(accepted, "abc123");

        assertFalse("superseded deployment must be pruned",
                new File(deployments, "it-1").exists());
        assertTrue("accepted deployment must remain",
                new File(newProduct, "marker.txt").isFile());
        Properties properties = new Properties();
        File record = new File(deployments, "it-2/deployment.properties");
        try (java.io.InputStream in = Files.newInputStream(record.toPath())) {
            properties.load(in);
        }
        assertEquals("true", properties.getProperty("accepted"));
        assertEquals("abc123", properties.getProperty("acceptedCommit"));
        assertEquals("28080", properties.getProperty("port"));
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private HttpServer runningServer;
    private volatile String authorization;

    private HttpServer server(boolean ready, boolean matchingPort, String osgiBody)
            throws Exception {
        return server(ready, matchingPort, osgiBody, 200);
    }

    private HttpServer server(boolean ready, boolean matchingPort, String osgiBody,
                              int osgiStatus) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            String path = exchange.getRequestURI().getPath();
            int status = 200;
            String body;
            if ("/teip/v1/health".equals(path)) {
                body = "{\"protocol\":\"TEIP\",\"ready\":" + ready + "}";
            } else if ("/server/status".equals(path)) {
                body = "{\"port\":" + (matchingPort ? port : port + 1)
                        + ",\"sessions\":[]}";
            } else if ("/server/osgi".equals(path)) {
                body = osgiBody;
                status = osgiStatus;
            } else {
                body = "{}";
                status = 404;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private void stopServer() {
        if (runningServer != null) {
            runningServer.stop(0);
            runningServer = null;
        }
    }

    private SupervisorDeployment deployment(String token) throws Exception {
        return new SupervisorDeployment(tempFolder.newFolder(), new ProcessRunner(),
                (workspace, taskId, timeoutSeconds) -> null, token);
    }
}
