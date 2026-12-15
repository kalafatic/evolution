package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * TEIP 1.1 client used by the Supervisor to deliver a development task to EVO.
 *
 * <p>Only the authenticated TEIP endpoint is used. No plaintext downgrade, no
 * retries, no redirects. A rejected or unreachable delivery is reported as a
 * failure and the Supervisor rejects the task.</p>
 */
public final class TeipTaskClient implements TeipDelivery {

    public static final String EVO_HTTP_PORT_PROPERTY = "evo.http.port";
    public static final String TEIP_AUTH_TOKEN_PROPERTY = "evo.teip.auth.token";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    private final String baseUrl;
    private final String bearerToken;

    public TeipTaskClient() {
        this(resolveBaseUrl(), resolveBearerToken());
    }

    private static String resolveBearerToken() {
        String property = System.getProperty(TEIP_AUTH_TOKEN_PROPERTY);
        if (property != null && !property.trim().isEmpty()) {
            return property.trim();
        }
        String environment = System.getenv("EVO_TEIP_AUTH_TOKEN");
        return environment == null || environment.trim().isEmpty() ? null : environment.trim();
    }

    public TeipTaskClient(String baseUrl, String bearerToken) {
        String normalized = baseUrl == null ? "" : baseUrl.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        this.baseUrl = normalized;
        this.bearerToken = bearerToken == null || bearerToken.isBlank() ? null : bearerToken.trim();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    private static String resolveBaseUrl() {
        int port = 28080;
        String configured = System.getProperty(EVO_HTTP_PORT_PROPERTY);
        if (configured != null && !configured.isBlank()) {
            try {
                int parsed = Integer.parseInt(configured.trim());
                if (parsed > 0) {
                    port = parsed;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return "http://127.0.0.1:" + port;
    }

    @Override
    public Submission submit(File workspace, File sourceRepository, String instruction,
                             String correlationId) throws Exception {
        if (workspace == null || !workspace.isDirectory()) {
            throw new IOException("TEIP submission requires an existing assigned workspace");
        }
        if (instruction == null || instruction.isBlank()) {
            throw new IOException("TEIP submission requires a non-empty instruction");
        }

        ObjectNode body = MAPPER.createObjectNode();
        body.put("protocol", "TEIP");
        body.put("version", "1.1");
        body.put("requestId", "supervisor-" + System.nanoTime());
        body.put("correlationId", correlationId);
        body.put("idempotencyKey", correlationId);
        body.put("timestamp", Instant.now().toString());
        ObjectNode caller = body.putObject("caller");
        caller.put("system", "EVO-SUPERVISOR");
        caller.put("operator", "supervisor");
        body.put("capability", "CODE_IMPLEMENTATION");
        body.put("mode", "DEVELOPER");
        body.put("instruction", instruction);

        ObjectNode parameters = body.putObject("parameters");
        parameters.put("workspace", workspace.getCanonicalPath());
        parameters.put("assignedWorkspace", workspace.getCanonicalPath());
        parameters.put("sourceRepository",
                sourceRepository == null ? "" : sourceRepository.getCanonicalPath());
        parameters.put("supervisorOwnedGit", true);
        parameters.put("autoApprove", true);

        body.remove("grantedToolScopes");
        var array = body.putArray("grantedToolScopes");
        array.add("read:workspace");
        array.add("write:workspace");
        array.add("execute:build");

        return post(body);
    }

    @Override
    public Submission submitAnalysis(File workspace, File sourceRepository, String instruction,
                                     String correlationId) throws Exception {
        if (instruction == null || instruction.isBlank()) {
            throw new IOException("TEIP analysis submission requires a non-empty instruction");
        }
        ObjectNode body = MAPPER.createObjectNode();
        body.put("protocol", "TEIP");
        body.put("version", "1.1");
        body.put("requestId", "supervisor-" + System.nanoTime());
        body.put("correlationId", correlationId);
        body.put("idempotencyKey", correlationId);
        body.put("timestamp", Instant.now().toString());
        ObjectNode caller = body.putObject("caller");
        caller.put("system", "EVO-SUPERVISOR");
        caller.put("operator", "supervisor");
        body.put("capability", "PROJECT_ANALYSIS");
        body.put("mode", "SELF_DEV_MODE");
        body.put("instruction", instruction);

        ObjectNode parameters = body.putObject("parameters");
        if (workspace != null) {
            parameters.put("workspace", workspace.getCanonicalPath());
            parameters.put("assignedWorkspace", workspace.getCanonicalPath());
        }
        parameters.put("sourceRepository",
                sourceRepository == null ? "" : sourceRepository.getCanonicalPath());
        parameters.put("supervisorOwnedGit", true);
        parameters.put("autoApprove", true);
        parameters.put("readOnly", true);
        parameters.put("analysisOnly", true);
        String planningModel = System.getProperty("evo.teip.planning.model");
        if (planningModel != null && !planningModel.isBlank()) {
            parameters.put("model", planningModel.trim());
        }

        body.remove("grantedToolScopes");
        var array = body.putArray("grantedToolScopes");
        array.add("read:workspace");

        return post(body);
    }

    private Submission post(ObjectNode body) throws Exception {
        HttpResult response = request("POST", "/teip/v1/executions", MAPPER.writeValueAsString(body));
        if (response.status != 200 && response.status != 202) {
            throw new IOException("TEIP delivery rejected: HTTP " + response.status + " " + response.body);
        }
        JsonNode json = MAPPER.readTree(response.body);
        String executionId = json.path("executionId").asText(null);
        if (executionId == null || executionId.isBlank()) {
            throw new IOException("TEIP delivery response has no executionId: " + response.body);
        }
        return new Submission(executionId, json.path("correlationId").asText(
                body.path("correlationId").asText(null)));
    }

    @Override
    public State poll(String executionId) throws Exception {
        HttpResult response = request("GET", "/teip/v1/executions/" + encode(executionId), null);
        if (response.status != 200) {
            throw new IOException("TEIP status request failed: HTTP " + response.status + " " + response.body);
        }
        JsonNode json = MAPPER.readTree(response.body);
        return new State(json.path("status").asText("UNKNOWN"),
                json.path("statusMessage").asText(""),
                json.path("progress").asInt(0));
    }

    @Override
    public String result(String executionId) throws Exception {
        HttpResult response = request("GET", "/teip/v1/executions/" + encode(executionId) + "/result", null);
        if (response.status != 200) {
            return null;
        }
        JsonNode json = MAPPER.readTree(response.body);
        return json.path("summary").asText("");
    }

    @Override
    public void cancel(String executionId, String reason) throws Exception {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("reason", reason == null ? "Supervisor cancelled the execution" : reason);
        HttpResult response = request("POST", "/teip/v1/executions/" + encode(executionId) + "/cancel",
                MAPPER.writeValueAsString(body));
        if (response.status != 200 && response.status != 404) {
            throw new IOException("TEIP cancel failed: HTTP " + response.status + " " + response.body);
        }
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private static final class HttpResult {
        final int status;
        final String body;

        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private HttpResult request(String method, String path, String body) throws IOException {
        if (baseUrl.isEmpty()) {
            throw new IOException("TEIP endpoint is not configured");
        }
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(baseUrl + path).toURL().openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/json");
            if (bearerToken != null) {
                connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }
            if (body != null) {
                byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(payload.length);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(payload);
                }
            }

            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String responseBody = readBody(stream);
            return new HttpResult(status, responseBody);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readBody(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int read;
            int total = 0;
            while ((read = in.read(chunk)) != -1) {
                if (total < 2 * 1024 * 1024) {
                    out.write(chunk, 0, read);
                    total += read;
                }
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    /** Diagnostic description without credentials. */
    public Map<String, Object> describe() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("baseUrl", baseUrl);
        map.put("authenticated", bearerToken != null);
        map.put("capabilities", List.of("CODE_IMPLEMENTATION"));
        return map;
    }
}
