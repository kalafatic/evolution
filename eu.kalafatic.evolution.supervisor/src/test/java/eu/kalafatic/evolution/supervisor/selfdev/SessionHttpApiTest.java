package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.fasterxml.jackson.databind.ObjectMapper;

import eu.kalafatic.evolution.supervisor.SelfDevSupervisor;
import eu.kalafatic.evolution.supervisor.SupervisorMain;
import fi.iki.elonen.NanoHTTPD;

/**
 * End-to-end HTTP command/notification surface for persistent sessions.
 */
public class SessionHttpApiTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void commandApiDrivesASessionAndServesEvents() throws Exception {
        File source = TestGit.initRepo(tempFolder.newFolder("source-http"));
        File base = tempFolder.newFolder("base-http");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-http"), 2, List.of());

        SessionTestHarness.MutableBuild build = new SessionTestHarness.MutableBuild();
        build.reset(passing);
        SessionTestHarness.MutableDelivery delivery = new SessionTestHarness.MutableDelivery();
        delivery.onSubmit((iteration, workspace) ->
                SessionTestHarness.write(workspace, "http.txt", "iteration " + iteration + "\n"));

        SelfDevSessionManager manager = new SelfDevSessionManager(base, source, build, delivery);
        manager.recoverOnStartup();
        SelfDevSupervisor supervisor = new SelfDevSupervisor(base, null, manager);

        int port = freePort();
        SupervisorMain.EVOSupervisorServer server =
                new SupervisorMain.EVOSupervisorServer(port, base, supervisor);
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        try {
            HttpResult start = post("/selfdev/session/command",
                    "{\"type\":\"START\",\"payload\":{\"limits\":{\"maxIterations\":5}}}", port);
            assertEquals(start.body, 200, start.code);
            Map<String, Object> startJson = json(start.body);
            String sessionId = String.valueOf(startJson.get("sessionId"));
            assertNotNull(sessionId);

            waitFor(manager, sessionId, status -> "READY".equals(status.get("state")), 20000);

            HttpResult submit = post("/selfdev/session/command",
                    "{\"type\":\"SUBMIT_TASK\",\"sessionId\":\"" + sessionId
                            + "\",\"payload\":{\"objective\":\"HTTP task\"}}", port);
            assertEquals(submit.body, 200, submit.code);
            waitFor(manager, sessionId, status -> number(status.get("acceptedIterations")) >= 1,
                    20000);

            HttpResult status = get("/selfdev/session/status?sessionId=" + sessionId, port);
            assertEquals(200, status.code);
            Map<String, Object> statusJson = json(status.body);
            assertEquals(sessionId, statusJson.get("sessionId"));
            assertTrue(number(statusJson.get("acceptedIterations")) >= 1);

            HttpResult events = get("/selfdev/session/events?sessionId=" + sessionId
                    + "&afterSequence=0&limit=100", port);
            assertEquals(200, events.code);
            Map<String, Object> eventsJson = json(events.body);
            assertTrue(eventsJson.get("events") instanceof List<?>);
            assertTrue(((List<?>) eventsJson.get("events")).size() > 0);

            HttpResult pause = post("/selfdev/session/command",
                    "{\"type\":\"PAUSE\",\"sessionId\":\"" + sessionId + "\"}", port);
            assertEquals(pause.body, 200, pause.code);
            waitFor(manager, sessionId, s -> "PAUSED".equals(s.get("state")), 10000);

            HttpResult resume = post("/selfdev/session/command",
                    "{\"type\":\"RESUME\",\"sessionId\":\"" + sessionId + "\"}", port);
            assertEquals(resume.body, 200, resume.code);
            waitFor(manager, sessionId, s -> "READY".equals(s.get("state")), 10000);

            HttpResult stop = post("/selfdev/session/command",
                    "{\"type\":\"STOP\",\"sessionId\":\"" + sessionId + "\"}", port);
            assertEquals(stop.body, 200, stop.code);
            waitFor(manager, sessionId, s -> "STOPPED".equals(s.get("state")), 10000);

            HttpResult sessions = get("/selfdev/sessions", port);
            assertEquals(200, sessions.code);
            assertTrue(sessions.body.contains(sessionId));

            HttpResult invalid = post("/selfdev/session/command",
                    "{\"type\":\"NOT_A_COMMAND\"}", port);
            assertEquals(400, invalid.code);

            HttpResult unknown = get("/selfdev/session/status?sessionId=missing", port);
            assertEquals(404, unknown.code);

            HttpResult traversalSession = post("/selfdev/session/command",
                    "{\"type\":\"START\",\"sessionId\":\"../escape\"}", port);
            assertEquals(400, traversalSession.code);

            HttpResult traversalCommand = post("/selfdev/session/command",
                    "{\"type\":\"STATUS\",\"sessionId\":\"" + sessionId
                            + "\",\"commandId\":\"../escape\"}", port);
            assertEquals(400, traversalCommand.code);
        } finally {
            server.stop();
            manager.stopAll();
        }
    }

    @Test
    public void selfDevTaskEndpointStartsPersistentAutonomousSessionWithExplicitSource() throws Exception {
        File defaultSource = TestGit.initRepo(tempFolder.newFolder("source-handoff-default"));
        File requestedSource = TestGit.initRepo(tempFolder.newFolder("source-handoff-requested"));
        String requestedHead = TestGit.head(requestedSource);
        File base = tempFolder.newFolder("base-handoff");
        BuildTestEvidence passing = SessionTestHarness.evidence(
                tempFolder.newFolder("p-handoff"), 2, List.of());

        SessionTestHarness.MutableBuild build = new SessionTestHarness.MutableBuild();
        build.reset(passing);
        SessionTestHarness.MutableDelivery delivery = new SessionTestHarness.MutableDelivery();
        delivery.onSubmit((iteration, workspace) ->
                SessionTestHarness.write(workspace, "handoff.txt", "handoff\n"));

        SelfDevSessionManager manager = new SelfDevSessionManager(base, defaultSource, build, delivery);
        manager.recoverOnStartup();
        SelfDevSupervisor supervisor = new SelfDevSupervisor(base, null, manager);

        int port = freePort();
        SupervisorMain.EVOSupervisorServer server =
                new SupervisorMain.EVOSupervisorServer(port, base, supervisor);
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        try {
            String body = "{\"objective\":\"Handoff task\",\"sourceRepository\":\""
                    + requestedSource.getAbsolutePath().replace("\\", "/") + "\"}";
            HttpResult submit = post("/selfdev/task", body, port);
            assertEquals(submit.body, 202, submit.code);
            Map<String, Object> submitJson = json(submit.body);
            String sessionId = String.valueOf(submitJson.get("sessionId"));
            assertTrue("sessionId must be returned: " + submit.body,
                    sessionId != null && !"null".equals(sessionId));
            assertEquals(Boolean.TRUE, submitJson.get("autonomy"));

            waitFor(manager, sessionId, status ->
                    number(status.get("acceptedIterations")) >= 1, 20000);

            Map<String, Object> status = manager.engine(sessionId).status();
            assertEquals(requestedSource.getCanonicalPath(),
                    new File(String.valueOf(status.get("sourceRepository"))).getCanonicalPath());
            assertEquals(requestedHead, status.get("baselineCommit"));
            assertEquals("a queued handoff task must be committed",
                    "1", TestGit.run(new File(String.valueOf(status.get("workspace"))),
                            "git", "rev-list", "--count",
                            requestedHead + "..HEAD").trim());

            HttpResult current = get("/selfdev/current", port);
            assertEquals(200, current.code);
            @SuppressWarnings("unchecked")
            Map<String, Object> currentTask = (Map<String, Object>)
                    json(current.body).get("currentTask");
            assertNotNull(currentTask);
            assertEquals(sessionId, currentTask.get("sessionId"));
            assertEquals(requestedHead, currentTask.get("baselineCommit"));

            assertEquals("the source repository must remain unchanged",
                    requestedHead, TestGit.head(requestedSource));
            assertTrue(TestGit.status(requestedSource).isEmpty());
        } finally {
            server.stop();
            manager.stopAll();
        }
    }

    private void waitFor(SelfDevSessionManager manager, String sessionId,
                         java.util.function.Predicate<Map<String, Object>> condition,
                         long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            SelfDevSessionEngine engine = manager.engine(sessionId);
            assertNotNull(engine);
            Map<String, Object> status = engine.status();
            if (condition.test(status)) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("HTTP session condition not met; state="
                + manager.engine(sessionId).status());
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(String body) throws Exception {
        return new ObjectMapper().readValue(body, Map.class);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static final class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static HttpResult post(String path, String body, int port) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("POST");
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(5000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json");
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        connection.setFixedLengthStreamingMode(payload.length);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(payload);
        }
        return read(connection);
    }

    private static HttpResult get(String path, int port) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(5000);
        return read(connection);
    }

    private static HttpResult read(HttpURLConnection connection) throws Exception {
        int code = connection.getResponseCode();
        InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
        StringBuilder body = new StringBuilder();
        if (stream != null) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    body.append(line).append('\n');
                }
            }
        }
        connection.disconnect();
        return new HttpResult(code, body.toString());
    }
}
