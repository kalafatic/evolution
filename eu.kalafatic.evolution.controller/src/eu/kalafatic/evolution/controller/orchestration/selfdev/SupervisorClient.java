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
}
