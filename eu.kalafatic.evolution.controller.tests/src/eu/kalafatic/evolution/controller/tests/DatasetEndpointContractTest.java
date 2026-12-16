package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import eu.kalafatic.evolution.controller.orchestration.EvolutionServer;

/**
 * Regression tests for the EVO Dataset Editor HTTP API contract:
 * <ul>
 *   <li>{@code POST /forge/dataset/prepare}</li>
 *   <li>{@code POST /forge/dataset/hf/preview}</li>
 *   <li>{@code GET  /forge/dataset/artifacts}</li>
 * </ul>
 * Verifies method dispatch (valid methods reach the correct handlers), that
 * unsupported methods return HTTP 405 with a meaningful error and an {@code Allow}
 * header, that request payloads are parsed, and that the backend emits the
 * {@code X-EVO-Application: evolution} identity header the RCP client relies on.
 */
public class DatasetEndpointContractTest {

    private static EvolutionServer server;
    private static final int PORT = 8899;
    private static final String BASE = "http://127.0.0.1:" + PORT;

    @BeforeClass
    public static void setUpBeforeClass() throws Exception {
        server = new EvolutionServer(PORT);
        server.startServer();
    }

    @AfterClass
    public static void tearDownAfterClass() throws Exception {
        if (server != null) {
            server.stopServer();
        }
    }

    // ------------------------------------------------------------------
    // Valid methods reach the correct handlers
    // ------------------------------------------------------------------

    @Test
    public void testPrepareEndpoint_ReachesHandlerAndParsesPayload() throws Exception {
        String body = "{\"sourceType\":\"HUGGING_FACE\",\"repository\":\"wikitext\",\"split\":\"train\","
                + "\"maxSamples\":2,\"maxBytes\":1024,\"targetUsableBytes\":1024,"
                + "\"outputDir\":\"/tmp/evo-ds-test\",\"downloadOnly\":true}";
        Response r = send("POST", "/forge/dataset/prepare", body);

        assertEquals("POST /forge/dataset/prepare must reach the prepare handler",
                202, r.code);
        assertNotNull(r.body);
        JSONObject json = new JSONObject(r.body);
        assertEquals("QUEUED", json.optString("status"));
        assertEquals("wikitext", json.optString("repository"));
        assertEquals("train", json.optString("split"));
        assertEquals("HUGGING_FACE", json.optString("sourceType"));
        assertEquals(1024, json.optLong("requestedUsableBytes"));
        assertTrue("operationId must be present", json.has("operationId"));
        assertTrue("sessionId must be present", json.has("sessionId"));
    }

    @Test
    public void testAdaptationDatasetPrepareAcceptsPreparationControls() throws Exception {
        java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("evo-adapt-prep-");
        try {
            java.io.File source = tempDir.resolve("source.txt").toFile();
            java.nio.file.Files.writeString(source.toPath(),
                    "Adaptation preparation control endpoint test document with sufficient words for a valid record.",
                    StandardCharsets.UTF_8);
            java.io.File outDir = tempDir.resolve("out").toFile();
            outDir.mkdirs();
            JSONObject req = new JSONObject();
            req.put("sourcePath", source.getAbsolutePath());
            req.put("outputDir", outDir.getAbsolutePath());
            req.put("datasetType", "TEXT");
            req.put("objective", "CPT");
            req.put("validationSplit", 0.1);
            req.put("minQuality", 0.0);
            req.put("language", "en");
            req.put("targetUsableBytes", 0);
            Response r = send("POST", "/adaptation/datasets/prepare", req.toString());
            assertEquals("adaptation prepare endpoint must succeed: " + r.body, 200, r.code);
            JSONObject o = new JSONObject(r.body);
            assertEquals("SUCCESS", o.optString("status"));
            assertTrue(o.optLong("recordsAccepted") >= 1);
            assertTrue(new java.io.File(o.optString("outputPath")).isFile());
        } finally {
            try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(tempDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    public void testArtifactsEndpoint_ReturnsJsonArray() throws Exception {
        Response r = send("GET", "/forge/dataset/artifacts", null);

        assertEquals("GET /forge/dataset/artifacts must reach the artifacts handler",
                200, r.code);
        // A well-formed JSON array (possibly empty) proves the handler was reached and
        // the response is meaningful.
        JSONArray array = new JSONArray(r.body);
        assertNotNull(array);
    }

    @Test
    public void testHfPreviewEndpoint_ReachesHandler() throws Exception {
        String body = "{\"repository\":\"wikitext\",\"split\":\"train\",\"count\":1}";
        Response r = send("POST", "/forge/dataset/hf/preview", body);

        // The handler performs a live Hugging Face preview. When HF is reachable it
        // returns 200 with a JSON array; when the network/registry is unavailable it
        // returns 500 with an error. Either way the request must reach the handler
        // (never 404/405), proving the route is registered for POST.
        assertTrue("POST /forge/dataset/hf/preview must reach the preview handler (got "
                + r.code + ")", r.code == 200 || r.code == 500);
        if (r.code == 200) {
            JSONArray array = new JSONArray(r.body);
            assertNotNull(array);
            if (array.length() > 0) {
                JSONObject first = array.getJSONObject(0);
                assertTrue("preview item must expose content", first.has("raw") || first.has("cleaned") || first.has("content"));
            }
        } else {
            JSONObject err = new JSONObject(r.body);
            assertTrue("error response must be meaningful", err.has("error"));
        }
    }

    // ------------------------------------------------------------------
    // Backend identity header (RCP client relies on this to detect a
    // foreign process occupying the EVO port)
    // ------------------------------------------------------------------

    @Test
    public void testBackendEmitsEvoIdentityHeader() throws Exception {
        Response r = send("GET", "/forge/dataset/artifacts", null);
        assertEquals("evolution", r.identity);
    }

    // ------------------------------------------------------------------
    // Unsupported methods return HTTP 405
    // ------------------------------------------------------------------

    @Test
    public void testUnsupportedMethodsReturn405() throws Exception {
        // GET on a POST-only route
        assertMethodNotAllowed("GET", "/forge/dataset/prepare");
        assertMethodNotAllowed("GET", "/forge/dataset/hf/preview");
        assertMethodNotAllowed("DELETE", "/forge/dataset/prepare");

        // POST on a GET-only route
        assertMethodNotAllowed("POST", "/forge/dataset/artifacts");
    }

    @Test
    public void testUnknownRouteStillReturns404() throws Exception {
        Response r = send("POST", "/forge/dataset/does-not-exist", "{}");
        assertEquals("Unknown route must remain 404 (not 405)", 404, r.code);
    }

    private void assertMethodNotAllowed(String method, String path) throws Exception {
        Response r = send(method, path, method.equals("POST") || method.equals("DELETE") ? "{}" : null);
        assertEquals(method + " " + path + " must return 405 (got " + r.code + ", body=" + r.body
                + ", identity=" + r.identity + ", allow=" + r.allowHeader + ")", 405, r.code);
        assertNotNull("405 body must be JSON", r.body);
        JSONObject err = new JSONObject(r.body);
        assertTrue("405 body must carry an error field", err.has("error"));
        assertNotNull("405 response must carry an Allow header", r.allowHeader);
        assertFalse("Allow header must not be empty", r.allowHeader.trim().isEmpty());
    }

    // ------------------------------------------------------------------
    // HTTP helper (mirrors the RCP client wire format)
    // ------------------------------------------------------------------

    private static Response send(String method, String path, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(BASE + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        // Force a fresh connection per request: NanoHTTPD reads the request body
        // lazily (only when a handler calls parseBody), so a request whose body is
        // never consumed (e.g. POST to an unknown/405 route) would otherwise leave
        // its bytes in the keep-alive socket buffer and corrupt the next request.
        conn.setRequestProperty("Connection", "close");
        // Match the RCP client contract: application/json body + SWT runtime marker.
        conn.setRequestProperty("x-evo-runtime", "SWT");
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }

        int code = conn.getResponseCode();
        String identity = conn.getHeaderField("X-EVO-Application");
        String allow = conn.getHeaderField("Allow");

        InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String responseBody = "";
        if (stream != null) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append("\n");
                }
                responseBody = sb.toString();
            }
        }
        return new Response(code, responseBody, identity, allow);
    }

    private static final class Response {
        final int code;
        final String body;
        final String identity;
        final String allowHeader;

        Response(int code, String body, String identity, String allowHeader) {
            this.code = code;
            this.body = body;
            this.identity = identity;
            this.allowHeader = allowHeader;
        }
    }
}
