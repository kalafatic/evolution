package eu.kalafatic.evolution.controller.orchestration.selfdev;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import eu.kalafatic.evolution.controller.resource.EvoService;
import eu.kalafatic.evolution.controller.resource.ResourceManager;

public class SupervisorClient {
    private final String baseUrl;

    public SupervisorClient() {
        this(resolveSupervisorUrl(null));
    }

    public SupervisorClient(SelfDevContext context) {
        this(resolveSupervisorUrl(context));
    }

    public SupervisorClient(int port) {
        this("http://127.0.0.1:" + port);
    }

    public SupervisorClient(String baseUrl) {
        this.baseUrl = baseUrl != null && !baseUrl.isEmpty() ? baseUrl : resolveSupervisorUrl(null);
    }

    private static String resolveSupervisorUrl(SelfDevContext context) {
        if (context != null) {
            return "http://127.0.0.1:" + context.getEffectiveSupervisorPort();
        }
        EvoService service = ResourceManager.getInstance().getService("SUPERVISOR");
        if (service != null && service.getUrl() != null) {
            return service.getUrl();
        }
        // WP7 (D-28): centralized default port instead of a hardcoded literal.
        int defaultPort = eu.kalafatic.evolution.controller.resource.PortRegistry.EVO_SUPERVISOR_API.getDefaultPort();
        return "http://127.0.0.1:" + defaultPort;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public boolean ping() {
        try {
            URL url = new URL(baseUrl + "/ping");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            int code = conn.getResponseCode();
            return code == 200;
        } catch (Exception e) {
            return false;
        }
    }

    public TaskResult sendCommand(String endpoint, String param) {
        long startTime = System.currentTimeMillis();
        try {
            String path = endpoint.startsWith("/") ? endpoint : "/" + endpoint;
            if ("ping".equalsIgnoreCase(endpoint)) path = "/ping";

            String spec = baseUrl + path;
            if (param != null && !param.isEmpty()) {
                spec += "?path=" + URLEncoder.encode(param, StandardCharsets.UTF_8.name());
            }

            URL url = new URL(spec);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);

            int responseCode = conn.getResponseCode();
            StringBuilder responseBuffer = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    responseCode >= 200 && responseCode < 300 ? conn.getInputStream() : conn.getErrorStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    responseBuffer.append(line).append("\n");
                }
            }

            long duration = System.currentTimeMillis() - startTime;
            if (responseCode == 200) {
                return new TaskResult.Builder("supervisor_command")
                        .status(TaskStatus.SUCCESS)
                        .message("Endpoint '" + endpoint + "' executed successfully: " + responseBuffer.toString().trim())
                        .duration(duration)
                        .exitCode(200)
                        .diagnostic("response", responseBuffer.toString())
                        .build();
            } else {
                return new TaskResult.Builder("supervisor_command")
                        .status(TaskStatus.FAILED)
                        .message("Supervisor HTTP error " + responseCode + ": " + responseBuffer.toString().trim())
                        .duration(duration)
                        .exitCode(responseCode)
                        .diagnostic("response", responseBuffer.toString())
                        .build();
            }

        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            return TaskResult.failure("supervisor_command", "HTTP request exception: " + e.getMessage(), e);
        }
    }

    /**
     * Transfers lifecycle control for a SELF-DEV objective to the Supervisor.
     *
     * <p>EVO starts the Supervisor and then submits the objective here. The
     * Supervisor owns cloning, baseline verification, TEIP delivery, acceptance,
     * commit and rollback. EVO never receives the acceptance decision.</p>
     *
     * @param objective        development objective / prompt
     * @param sourceRepository explicit source repository, or {@code null} to use
     *                         the Supervisor's configured default
     */
    public TaskResult submitSelfDevTask(String objective, String sourceRepository) {
        long startTime = System.currentTimeMillis();
        if (objective == null || objective.trim().isEmpty()) {
            return TaskResult.failure("submit_selfdev_task",
                    "SELF-DEV objective is empty; nothing to transfer to the Supervisor", null);
        }
        try {
            org.json.JSONObject body = new org.json.JSONObject();
            body.put("objective", objective.trim());
            if (sourceRepository != null && !sourceRepository.trim().isEmpty()) {
                body.put("sourceRepository", sourceRepository.trim());
            }
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

            URL url = new URL(baseUrl + "/selfdev/task");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(false);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(payload.length);
            try (java.io.OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }

            int responseCode = conn.getResponseCode();
            StringBuilder responseBuffer = new StringBuilder();
            java.io.InputStream stream = responseCode >= 200 && responseCode < 300
                    ? conn.getInputStream()
                    : conn.getErrorStream();
            if (stream != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        responseBuffer.append(line).append("\n");
                    }
                }
            }

            long duration = System.currentTimeMillis() - startTime;
            String response = responseBuffer.toString().trim();
            if (responseCode == 200 || responseCode == 202) {
                String taskId = null;
                try {
                    taskId = new org.json.JSONObject(response).optString("taskId", null);
                } catch (Exception ignored) {
                }
                return new TaskResult.Builder("submit_selfdev_task")
                        .status(TaskStatus.SUCCESS)
                        .message("SELF-DEV objective transferred to the Supervisor"
                                + (taskId != null ? " (taskId=" + taskId + ")" : ""))
                        .duration(duration)
                        .exitCode(responseCode)
                        .diagnostic("response", response)
                        .diagnostic("taskId", taskId)
                        .build();
            }
            return new TaskResult.Builder("submit_selfdev_task")
                    .status(TaskStatus.FAILED)
                    .message("Supervisor rejected the SELF-DEV objective (HTTP " + responseCode + "): " + response)
                    .duration(duration)
                    .exitCode(responseCode)
                    .diagnostic("response", response)
                    .build();
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            return TaskResult.failure("submit_selfdev_task",
                    "Could not transfer the SELF-DEV objective to the Supervisor: " + e.getMessage(), e);
        }
    }

    /**
     * Starts a persistent, autonomous SELF-DEV session on the Supervisor.
     *
     * <p>This is the authoritative EVO → Supervisor handoff: the Supervisor owns
     * the persistent sandbox, evidence discovery, backlog, planning, iteration,
     * acceptance, commit and rollback. The legacy {@code /selfdev/task}
     * endpoint remains available for compatibility, but EVO uses the session API.</p>
     *
     * @param objective        optional initial objective; blank starts pure
     *                         autonomous discovery from evidence
     * @param sourceRepository optional explicit source repository
     */
    public TaskResult startSelfDevSession(String objective, String sourceRepository) {
        return startSelfDevSession(objective, sourceRepository, null);
    }

    /**
     * Starts the persistent session and transfers the EVO process identity.
     *
     * <p>The Supervisor must be able to stop the EVO under development before it
     * builds, deploys and restarts it. Until the Supervisor has deployed its own
     * EVO, the only authoritative handle is this process; the identity is
     * verified by the Supervisor before it is terminated.</p>
     */
    public TaskResult startSelfDevSession(String objective, String sourceRepository,
                                          SelfDevContext context) {
        org.json.JSONObject payload = new org.json.JSONObject();
        if (sourceRepository != null && !sourceRepository.trim().isEmpty()) {
            payload.put("sourceRepository", sourceRepository.trim());
        }
        if (objective != null && !objective.trim().isEmpty()) {
            payload.put("objective", objective.trim());
        }
        ProcessHandle self = ProcessHandle.current();
        payload.put("evoPid", self.pid());
        payload.put("evoPort", context != null ? context.getEffectiveServerPort()
                : eu.kalafatic.evolution.controller.resource.PortRegistry.EVO_HTTP_PRIMARY.getDefaultPort());
        self.info().commandLine().ifPresent(command -> payload.put("evoCommandLine", command));
        org.json.JSONObject autonomy = new org.json.JSONObject();
        autonomy.put("enabled", true);
        autonomy.put("autoPlan", true);
        payload.put("autonomy", autonomy);
        return sendSessionCommand(null, "START", payload);
    }

    /**
     * Sends one durable command to a persistent SELF-DEV session.
     * Returns the parsed command response as diagnostics.
     */
    public TaskResult sendSessionCommand(String sessionId, String type,
                                         org.json.JSONObject payload) {
        long startTime = System.currentTimeMillis();
        if (type == null || type.isBlank()) {
            return TaskResult.failure("selfdev_session_command",
                    "SELF-DEV session command type is empty", null);
        }
        try {
            org.json.JSONObject body = new org.json.JSONObject();
            body.put("type", type.trim().toUpperCase());
            if (sessionId != null && !sessionId.isBlank()) {
                body.put("sessionId", sessionId.trim());
            }
            body.put("payload", payload == null ? new org.json.JSONObject() : payload);
            body.put("idempotencyKey", "evo-" + type.trim().toLowerCase()
                    + "-" + System.nanoTime());

            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            URL url = new URL(baseUrl + "/selfdev/session/command");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (java.io.OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }

            int responseCode = conn.getResponseCode();
            StringBuilder responseBuffer = new StringBuilder();
            java.io.InputStream stream = responseCode >= 200 && responseCode < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            if (stream != null) {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        responseBuffer.append(line).append("\n");
                    }
                }
            }
            long duration = System.currentTimeMillis() - startTime;
            String response = responseBuffer.toString().trim();
            if (responseCode != 200 && responseCode != 202) {
                return new TaskResult.Builder("selfdev_session_command")
                        .status(TaskStatus.FAILED)
                        .message("Supervisor session command failed (HTTP " + responseCode + "): "
                                + response)
                        .duration(duration)
                        .exitCode(responseCode)
                        .diagnostic("response", response)
                        .build();
            }

            org.json.JSONObject json;
            try {
                json = new org.json.JSONObject(response);
            } catch (Exception e) {
                return new TaskResult.Builder("selfdev_session_command")
                        .status(TaskStatus.FAILED)
                        .message("Supervisor returned a non-JSON session response: " + response)
                        .duration(duration)
                        .exitCode(responseCode)
                        .diagnostic("response", response)
                        .build();
            }
            String commandStatus = json.optString("status", "");
            boolean success = !("ERROR".equalsIgnoreCase(commandStatus)
                    || "REJECTED".equalsIgnoreCase(commandStatus)
                    || "FAILED".equalsIgnoreCase(commandStatus));
            String returnedSessionId = json.optString("sessionId", sessionId);
            String message = json.optString("message",
                    success ? "SELF-DEV session command accepted" : "SELF-DEV session command rejected");
            TaskResult.Builder builder = new TaskResult.Builder("selfdev_session_command")
                    .status(success ? TaskStatus.SUCCESS : TaskStatus.FAILED)
                    .message(message)
                    .duration(duration)
                    .exitCode(responseCode)
                    .diagnostic("response", response)
                    .diagnostic("sessionId", returnedSessionId)
                    .diagnostic("commandStatus", commandStatus);
            if (json.has("sessionStatus")) {
                builder.diagnostic("sessionStatus", json.get("sessionStatus"));
            }
            return builder.build();
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            return TaskResult.failure("selfdev_session_command",
                    "Could not reach the Supervisor session API: " + e.getMessage(), e);
        }
    }
}
