package eu.kalafatic.evolution.controller.tests.clean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import eu.kalafatic.evolution.controller.clean.CleanScope;
import eu.kalafatic.evolution.controller.clean.CleanupAdapterException;
import eu.kalafatic.evolution.controller.clean.RemoteCleanupAdapter;

/**
 * Wire-level tests for the remote CLEAN adapter used to integrate EVO-Code
 * (/api/v1/clean), EVO-Studio (/api/clean) and ENR (/api/v1/clean): request
 * bodies, bearer auth, manifest paths and BLOCKED/UNAVAILABLE/FAILED mapping.
 */
public class RemoteCleanupAdapterTest {

    private HttpServer server;
    private final AtomicBoolean authSeen = new AtomicBoolean();
    private final AtomicReference<String> executeBody = new AtomicReference<>();
    private String baseUrl;

    @Before
    public void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/clean/preview", exchange -> {
            authSeen.set("Bearer test-token".equals(
                    exchange.getRequestHeaders().getFirst("Authorization")));
            JSONObject body = parse(exchange);
            String scope = body.optString("scope", "GLOBAL");
            if ("SETTINGS".equals(scope)) {
                respond(exchange, 401, new JSONObject().put("code",
                        "AUTHENTICATION_FAILED").put("message", "unauthorized"));
                return;
            }
            if ("PROJECTS".equals(scope)) {
                respond(exchange, 503, new JSONObject().put("code", "UNAVAILABLE")
                        .put("message", "temporarily unavailable"));
                return;
            }
            if ("REPOSITORIES".equals(scope)) {
                respond(exchange, 409, new JSONObject().put("code", "CONFLICT")
                        .put("message", "stale"));
                return;
            }
            respond(exchange, 200, preview("DCODE", "dcode-op-1", scope));
        });
        server.createContext("/api/clean/preview", exchange -> {
            authSeen.set("Bearer test-token".equals(
                    exchange.getRequestHeaders().getFirst("Authorization")));
            JSONObject body = parse(exchange);
            respond(exchange, 200, preview("DSTUDIO", "dstudio-op-1",
                    body.optString("scope", "GLOBAL")));
        });
        server.createContext("/api/v1/clean/execute", exchange -> {
            executeBody.set(readBody(exchange));
            JSONObject result = new JSONObject();
            result.put("application", "DCODE");
            result.put("operationId", "dcode-op-1");
            result.put("executedAt", "2026-01-01T00:00:01Z");
            result.put("status", "COMPLETED");
            result.put("manifestPath", "/tmp/dcode/manifest.json");
            JSONArray items = new JSONArray();
            items.put(new JSONObject().put("category", "SESSIONS")
                    .put("subCategory", "sessions").put("id", "s1")
                    .put("location", "db:session/s1").put("action", "DELETE")
                    .put("result", "DELETED").put("failureReason", ""));
            result.put("items", items);
            respond(exchange, 200, result);
        });
        server.createContext("/api/v1/clean/manifests", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/dcode-op-1")) {
                respond(exchange, 200, new JSONObject().put("application", "DCODE")
                        .put("operationId", "dcode-op-1").put("status", "PREVIEW"));
            } else {
                respond(exchange, 200, new JSONObject().put("application", "DCODE")
                        .put("manifests", new JSONArray().put(new JSONObject()
                                .put("operationId", "dcode-op-1"))));
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void previewExecuteAndManifestsUseFamilyWireContract() throws Exception {
        RemoteCleanupAdapter dcode = new RemoteCleanupAdapter("DCODE", baseUrl,
                "/api/v1/clean", "test-token", Duration.ofSeconds(5));
        JSONObject preview = dcode.preview(CleanScope.GLOBAL);
        assertEquals("DCODE", preview.optString("application"));
        assertEquals("dcode-op-1", preview.optString("operationId"));
        assertFalse(preview.optString("planHash").isBlank());
        assertTrue(authSeen.get());

        RemoteCleanupAdapter dstudio = new RemoteCleanupAdapter("DSTUDIO", baseUrl,
                "/api/clean", "test-token", Duration.ofSeconds(5));
        JSONObject studioPreview = dstudio.preview(CleanScope.GLOBAL);
        assertEquals("DSTUDIO", studioPreview.optString("application"));
        assertEquals("dstudio-op-1", studioPreview.optString("operationId"));

        JSONObject executed = dcode.execute("dcode-op-1", CleanScope.GLOBAL, true);
        assertEquals("SUCCESS", executed.optString("status"));
        assertTrue(executeBody.get().contains("\"confirm\":true"));
        assertTrue(executeBody.get().contains("\"operationId\":\"dcode-op-1\""));
        assertTrue(executeBody.get().contains("\"scope\":\"GLOBAL\""));

        JSONObject manifests = dcode.listManifests();
        assertEquals("DCODE", manifests.optString("application"));
        JSONObject manifest = dcode.readManifest("dcode-op-1");
        assertEquals("PREVIEW", manifest.optString("status"));
    }

    @Test
    public void errorsAreClassifiedAsBlockedUnavailableOrFailed() throws Exception {
        RemoteCleanupAdapter adapter = new RemoteCleanupAdapter("DCODE", baseUrl,
                "/api/v1/clean", "wrong-token", Duration.ofSeconds(5));
        CleanupAdapterException unauthorized = assertThrows(
                CleanupAdapterException.class,
                () -> adapter.preview(CleanScope.SETTINGS));
        assertEquals(CleanupAdapterException.STATUS_BLOCKED, unauthorized.status());
        assertFalse("Auth header mismatch must be detected", authSeen.get());
        assertFalse(unauthorized.getMessage().contains("wrong-token"));

        CleanupAdapterException conflict = assertThrows(CleanupAdapterException.class,
                () -> adapter.preview(CleanScope.REPOSITORIES));
        assertEquals(CleanupAdapterException.STATUS_BLOCKED, conflict.status());

        CleanupAdapterException unavailable = assertThrows(CleanupAdapterException.class,
                () -> adapter.preview(CleanScope.PROJECTS));
        assertEquals(CleanupAdapterException.STATUS_UNAVAILABLE, unavailable.status());

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        RemoteCleanupAdapter dead = new RemoteCleanupAdapter("ENR",
                "http://127.0.0.1:" + closedPort, "/api/v1/clean", "",
                Duration.ofSeconds(2));
        CleanupAdapterException unreachable = assertThrows(CleanupAdapterException.class,
                () -> dead.preview(CleanScope.GLOBAL));
        assertEquals(CleanupAdapterException.STATUS_UNAVAILABLE, unreachable.status());
    }

    private static JSONObject preview(String application, String operationId,
            String scope) {
        JSONObject root = new JSONObject();
        root.put("application", application);
        root.put("operationId", operationId);
        root.put("generatedAt", "2026-01-01T00:00:00Z");
        root.put("scope", scope);
        root.put("settingsRetention", 10);
        root.put("planHash", "plan-" + application);
        JSONArray categories = new JSONArray();
        JSONArray items = new JSONArray();
        items.put(new JSONObject().put("category", "SESSIONS")
                .put("subCategory", "sessions").put("id", "s1")
                .put("location", "db:sessions/s1").put("sizeBytes", 0)
                .put("updatedAtMillis", 0).put("action", "DELETE")
                .put("reason", "obsolete"));
        JSONObject category = new JSONObject();
        category.put("category", "SESSIONS");
        category.put("found", 1);
        category.put("retained", 0);
        category.put("toDelete", 1);
        category.put("blocked", 0);
        category.put("excluded", 0);
        category.put("items", items);
        categories.put(category);
        root.put("categories", categories);
        return root;
    }

    private static JSONObject parse(HttpExchange exchange) throws IOException {
        String body = readBody(exchange);
        try {
            return body.isBlank() ? new JSONObject() : new JSONObject(body);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange exchange, int status, JSONObject body)
            throws IOException {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
