package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import org.json.JSONObject;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.controller.orchestration.EvolutionServer;
import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;

/**
 * HTTP-level acceptance for the Adaptation Studio backend. It starts the real
 * {@link EvolutionServer} and verifies that the UI endpoints return live backend data
 * (not placeholders), including the deployment lifecycle introduced for activation.
 */
public class ForgeAdaptationHttpIntegrationTest {

    private static final String BASE = "/home/petr/workspace/forge-input/deepseek-coder-6.7b-base";
    private static EvolutionServer server;
    private static final int PORT = 8897;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass
    public static void start() throws Exception {
        server = new EvolutionServer(PORT);
        server.startServer();
    }

    @AfterClass
    public static void stop() {
        if (server != null) server.stopServer();
    }

    private static String read(HttpURLConnection c) throws Exception {
        InputStream in = c.getResponseCode() >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) return "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return r.lines().collect(Collectors.joining("\n"));
        }
    }

    private static String get(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://localhost:" + PORT + path).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(10000);
        c.setReadTimeout(60000);
        assertEquals("GET " + path + " status", 200, c.getResponseCode());
        return read(c);
    }

    private static String post(String path, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://localhost:" + PORT + path).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(10000);
        c.setReadTimeout(120000);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        assertEquals("POST " + path + " status", 200, c.getResponseCode());
        return read(c);
    }

    @Test
    public void testHealthEndpointReportsRealBackend() throws Exception {
        JSONObject o = new JSONObject(get("/adaptation/health"));
        assertTrue("health must report backend availability", o.has("backendAvailable"));
        assertTrue("health must report job count", o.has("jobs"));
    }

    @Test
    public void testDeploymentStatusEndpoint() throws Exception {
        JSONObject o = new JSONObject(get("/adaptation/deployment"));
        assertTrue("deployment status must expose history", o.has("history"));
        assertTrue("deployment status must expose current", o.has("current"));
        assertTrue("deployment status must expose previous", o.has("previous"));
    }

    @Test
    public void testStudioResourceIsServedWithActivationControls() throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://localhost:" + PORT + "/adaptation.html").openConnection();
        c.setRequestMethod("GET");
        assertEquals(200, c.getResponseCode());
        assertTrue(c.getContentType().startsWith("text/html"));
        String html = read(c);
        assertTrue(html.contains("Activation and rollback"));
        assertTrue(html.contains("activateJob"));
        assertTrue(html.contains("rollbackDeployment"));
    }

    @Test
    public void testJobsEndpointReturnsArray() throws Exception {
        JSONObject o = new JSONObject(get("/adaptation/jobs"));
        assertTrue("jobs endpoint must return a jobs array", o.has("jobs"));
        assertNotNull(o.getJSONArray("jobs"));
    }

    @Test
    public void testDatasetPreviewEndpointUsesRealArchive() throws Exception {
        Path evodata = tmp.newFile("http-preview.evodata").toPath();
        List<NormalizedMessage> msgs = List.of(
                new NormalizedMessage("user", "Explain OSGi.", "m1", null),
                new NormalizedMessage("assistant", "OSGi is a module system.", "m2", "m1"));
        NormalizedSample sample = NormalizedSample.createConversationSample("tree-http", msgs, "test");
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(evodata.toFile());
        artifact.save(List.of(sample), new DatasetSourceConfig("LOCAL", "test"), new DatasetSourceStats(), 0.0);

        JSONObject body = new JSONObject();
        body.put("datasetPath", evodata.toAbsolutePath().toString());
        body.put("max", 10);
        JSONObject o = new JSONObject(post("/adaptation/datasets/preview", body.toString()));
        assertTrue("preview must return a samples array", o.has("samples"));
        assertTrue("preview must return at least one sample", o.getJSONArray("samples").length() >= 1);
        JSONObject first = o.getJSONArray("samples").getJSONObject(0);
        assertEquals("conversation messages must be preserved over HTTP",
                2, first.getJSONArray("messages").length());
        assertEquals("user", first.getJSONArray("messages").getJSONObject(0).getString("role"));
        assertEquals("assistant", first.getJSONArray("messages").getJSONObject(1).getString("role"));
    }

    @Test
    public void testDetectEndpointRecognisesRealModel() throws Exception {
        Assume.assumeTrue("real DeepSeek checkpoint not present", new File(BASE).isDirectory());
        JSONObject body = new JSONObject();
        body.put("modelPath", BASE);
        body.put("datasetPath", "");
        JSONObject o = new JSONObject(post("/adaptation/detect", body.toString()));
        assertTrue("detect must resolve a mode", o.has("resolved") || o.has("mode"));
        String resolved = o.optString("resolved", o.optString("mode"));
        assertTrue("real checkpoint must resolve to pretrained adaptation, was " + resolved,
                resolved.toUpperCase().contains("PRETRAINED"));
    }
}
