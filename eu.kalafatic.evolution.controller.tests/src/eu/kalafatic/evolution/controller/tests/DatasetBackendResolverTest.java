package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Test;

import com.sun.net.httpserver.HttpServer;

import eu.kalafatic.evolution.controller.orchestration.DatasetBackendResolver;
import eu.kalafatic.evolution.controller.orchestration.EvolutionServer;
import eu.kalafatic.evolution.controller.orchestration.ServerEntry;
import eu.kalafatic.evolution.controller.orchestration.ServerState;

/**
 * Regression tests for {@link DatasetBackendResolver}: the Dataset Editor backend
 * port resolution must prefer a running {@code HTTP_PRIMARY}, fall back to
 * {@code DEVELOP} only when it actually serves the EVO Dataset API, never treat a
 * port occupied by a foreign process as an EVO server, and never blindly trust the
 * configured port without identity verification.
 */
public class DatasetBackendResolverTest {

    private final List<AutoCloseable> started = new ArrayList<>();

    @After
    public void tearDown() {
        for (AutoCloseable c : started) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
        started.clear();
    }

    // ------------------------------------------------------------------
    // 1. Primary server available
    // ------------------------------------------------------------------
    @Test
    public void testPrimaryAvailableIsPreferred() throws Exception {
        int primary = freePort();
        startEvoServer(primary);

        ResolutionCheck r = resolve(primary, List.of(
                entry("HTTP_PRIMARY", primary, ServerState.RUNNING),
                entry("DEVELOP", freePort(), ServerState.STOPPED)));

        assertTrue("primary must be resolved", r.res.isResolved());
        assertEquals(primary, r.res.port);
        assertEquals("HTTP_PRIMARY", r.res.serviceId);
        assertTrue(r.res.identityVerified);
    }

    // ------------------------------------------------------------------
    // 2. Primary port occupied by a foreign service → fall back to DEVELOP
    // ------------------------------------------------------------------
    @Test
    public void testForeignServiceOnPrimaryFallsBackToDevelop() throws Exception {
        int primary = freePort();
        int develop = freePort();
        startForeign(primary, null);           // foreign process squats on primary
        startEvoServer(develop);               // real EVO server on develop port

        ResolutionCheck r = resolve(primary, List.of(
                entry("HTTP_PRIMARY", primary, ServerState.RUNNING),
                entry("DEVELOP", develop, ServerState.RUNNING)));

        assertTrue("develop fallback must be resolved", r.res.isResolved());
        assertEquals(develop, r.res.port);
        assertEquals("DEVELOP", r.res.serviceId);
    }

    // ------------------------------------------------------------------
    // 3. DEVELOP available (primary not running)
    // ------------------------------------------------------------------
    @Test
    public void testDevelopAvailableWhenPrimaryNotRunning() throws Exception {
        int primary = freePort();
        int develop = freePort();
        startEvoServer(develop);

        ResolutionCheck r = resolve(primary, List.of(
                entry("HTTP_PRIMARY", primary, ServerState.STOPPED),
                entry("DEVELOP", develop, ServerState.RUNNING)));

        assertTrue("develop must be resolved", r.res.isResolved());
        assertEquals(develop, r.res.port);
        assertEquals("DEVELOP", r.res.serviceId);
    }

    // ------------------------------------------------------------------
    // 4. Both servers unavailable
    // ------------------------------------------------------------------
    @Test
    public void testBothServersUnavailableYieldsNoBackend() throws Exception {
        int primary = freePort();
        int develop = freePort();

        ResolutionCheck r = resolve(primary, List.of(
                entry("HTTP_PRIMARY", primary, ServerState.FAILED),
                entry("DEVELOP", develop, ServerState.FAILED)));

        assertFalse("no backend must be resolved", r.res.isResolved());
        assertEquals(-1, r.res.port);
        assertNotNull("reason must be actionable", r.res.reason);
        assertTrue("reason must mention the configured port", r.res.reason.contains(String.valueOf(primary)));
    }

    // ------------------------------------------------------------------
    // 5. Incorrect backend identity header → not EVO
    // ------------------------------------------------------------------
    @Test
    public void testIncorrectIdentityHeaderIsRejected() throws Exception {
        int primary = freePort();
        startForeign(primary, "not-evolution");

        ResolutionCheck r = resolve(primary, List.of(
                entry("HTTP_PRIMARY", primary, ServerState.RUNNING)));

        assertFalse("wrong identity must be rejected", r.res.isResolved());
        assertEquals(-1, r.res.port);
    }

    // ------------------------------------------------------------------
    // 6. Backend identity endpoint unavailable → not EVO
    // ------------------------------------------------------------------
    @Test
    public void testUnreachableBackendIsRejected() throws Exception {
        int primary = freePort(); // nothing bound here

        ResolutionCheck r = resolve(primary, List.of(
                entry("HTTP_PRIMARY", primary, ServerState.RUNNING)));

        assertFalse("unreachable backend must be rejected", r.res.isResolved());
        assertEquals(-1, r.res.port);
    }

    // ------------------------------------------------------------------
    // 7. Primary server starts after fallback selection
    // ------------------------------------------------------------------
    @Test
    public void testPrimaryPreferredAfterItStarts() throws Exception {
        int primary = freePort();
        int develop = freePort();
        startEvoServer(develop);

        // Phase 1: primary not running → resolve falls back to develop.
        ResolutionCheck first = resolve(primary, List.of(
                entry("HTTP_PRIMARY", primary, ServerState.STOPPED),
                entry("DEVELOP", develop, ServerState.RUNNING)));
        assertTrue(first.res.isResolved());
        assertEquals(develop, first.res.port);

        // Phase 2: primary comes up → the next resolution prefers it.
        startEvoServer(primary);
        ResolutionCheck second = resolve(primary, List.of(
                entry("HTTP_PRIMARY", primary, ServerState.RUNNING),
                entry("DEVELOP", develop, ServerState.RUNNING)));
        assertTrue(second.res.isResolved());
        assertEquals(primary, second.res.port);
        assertEquals("HTTP_PRIMARY", second.res.serviceId);
    }

    // ------------------------------------------------------------------
    // 8. Configured port is identity-verified even without ServerManager entries
    // ------------------------------------------------------------------
    @Test
    public void testConfiguredPortIsVerifiedWhenNoEntries() throws Exception {
        int configured = freePort();
        startEvoServer(configured);

        ResolutionCheck r = resolve(configured, List.of());

        assertTrue("configured EVO port must be resolved and verified", r.res.isResolved());
        assertEquals(configured, r.res.port);
        assertEquals("CONFIGURED", r.res.serviceId);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static final class ResolutionCheck {
        final DatasetBackendResolver.Resolution res;

        ResolutionCheck(DatasetBackendResolver.Resolution res) {
            this.res = res;
        }
    }

    private ResolutionCheck resolve(int configuredPort, List<ServerEntry> entries) {
        return new ResolutionCheck(DatasetBackendResolver.resolve(configuredPort, entries));
    }

    private ServerEntry entry(String serviceId, int port, ServerState state) {
        return new ServerEntry(serviceId, "test-" + serviceId, "HTTP", port, "127.0.0.1",
                "http://127.0.0.1:" + port, state);
    }

    private EvolutionServer startEvoServer(int port) throws Exception {
        EvolutionServer server = new EvolutionServer(port);
        server.startServer();
        started.add(server::stopServer);
        return server;
    }

    private HttpServer startForeign(int port, String identityHeader) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext(DatasetBackendResolver.PROBE_PATH, exchange -> {
            byte[] body = "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (identityHeader != null) {
                exchange.getResponseHeaders().set("X-EVO-Application", identityHeader);
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        started.add(() -> server.stop(0));
        return server;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }
}
