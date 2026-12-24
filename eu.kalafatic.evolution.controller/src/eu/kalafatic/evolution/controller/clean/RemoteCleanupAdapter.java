package eu.kalafatic.evolution.controller.clean;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.json.JSONObject;

/**
 * Generic HTTP adapter for a family application's existing CLEAN endpoint. It only
 * translates the family JSON contract and classifies transport/auth/timeout failures
 * into BLOCKED / UNAVAILABLE / FAILED; all planning and deletion stays in the target
 * application.
 */
public class RemoteCleanupAdapter implements CleanupApplicationAdapter {

    private final String application;
    private final String baseUrl;
    private final String cleanPath;
    private final String authToken;
    private final Duration requestTimeout;
    private final HttpClient httpClient;

    public RemoteCleanupAdapter(String application, String baseUrl, String cleanPath,
            String authToken, Duration requestTimeout) {
        this.application = application == null ? "" : application.trim().toUpperCase();
        String url = baseUrl == null ? "" : baseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        this.baseUrl = url;
        String path = cleanPath == null || cleanPath.isBlank() ? "/api/v1/clean"
                : cleanPath.trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        while (path.endsWith("/") && path.length() > 1) {
            path = path.substring(0, path.length() - 1);
        }
        this.cleanPath = path;
        this.authToken = authToken == null ? "" : authToken.trim();
        this.requestTimeout = requestTimeout == null ? Duration.ofSeconds(20)
                : requestTimeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override
    public String application() {
        return application;
    }

    public String baseUrl() {
        return baseUrl;
    }

    /** Detailed target/timeout description for progress logs. */
    public String describeTarget() {
        return baseUrl + cleanPath + " (timeout=" + requestTimeout.toSeconds() + "s)";
    }

    @Override
    public JSONObject preview(CleanScope scope) throws CleanupAdapterException {
        JSONObject body = new JSONObject();
        body.put("scope", scope == null ? "GLOBAL" : scope.name());
        JSONObject raw = sendJson("POST", cleanPath + "/preview", body.toString());
        try {
            return CleanJson.normalizePreview(raw, application);
        } catch (RuntimeException e) {
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_FAILED,
                    "Invalid " + application + " CLEAN preview: " + e.getMessage(), e);
        }
    }

    @Override
    public JSONObject execute(String operationId, CleanScope scope, boolean confirm)
            throws CleanupAdapterException {
        JSONObject body = new JSONObject();
        body.put("operationId", operationId);
        body.put("scope", scope == null ? "GLOBAL" : scope.name());
        body.put("confirm", confirm);
        JSONObject raw = sendJson("POST", cleanPath + "/execute", body.toString());
        try {
            return CleanJson.normalizeExecutionResult(raw, application, operationId);
        } catch (RuntimeException e) {
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_FAILED,
                    "Invalid " + application + " CLEAN execute response: "
                            + e.getMessage(), e);
        }
    }

    @Override
    public JSONObject listManifests() throws CleanupAdapterException {
        return sendJson("GET", cleanPath + "/manifests", null);
    }

    @Override
    public JSONObject readManifest(String operationId) throws CleanupAdapterException {
        CleanJson.validateOperationId(operationId);
        String encoded = URLEncoder.encode(operationId, StandardCharsets.UTF_8);
        return sendJson("GET", cleanPath + "/manifests/" + encoded, null);
    }

    private JSONObject sendJson(String method, String path, String body)
            throws CleanupAdapterException {
        if (baseUrl.isBlank()) {
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_UNAVAILABLE,
                    application + " CLEAN endpoint is not configured");
        }
        HttpRequest.Builder builder;
        try {
            builder = HttpRequest.newBuilder().uri(URI.create(baseUrl + path))
                    .timeout(requestTimeout)
                    .header("Accept", "application/json");
        } catch (IllegalArgumentException e) {
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_UNAVAILABLE,
                    application + " CLEAN endpoint URL is invalid: " + e.getMessage(), e);
        }
        if (!authToken.isBlank()) {
            builder.header("Authorization", "Bearer " + authToken);
        }
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body,
                    StandardCharsets.UTF_8));
        }
        HttpResponse<String> response;
        try {
            response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_UNAVAILABLE,
                    application + " CLEAN request timed out after "
                            + requestTimeout.toSeconds() + "s", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_UNAVAILABLE,
                    application + " CLEAN request was interrupted", e);
        } catch (IOException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName()
                    : e.getMessage();
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_UNAVAILABLE,
                    application + " CLEAN service unavailable: " + message, e);
        }
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            String responseBody = response.body();
            if (responseBody == null || responseBody.isBlank()) {
                throw new CleanupAdapterException(CleanupAdapterException.STATUS_FAILED,
                        application + " CLEAN returned an empty response");
            }
            try {
                return new JSONObject(responseBody);
            } catch (Exception e) {
                throw new CleanupAdapterException(CleanupAdapterException.STATUS_FAILED,
                        application + " CLEAN returned invalid JSON: " + e.getMessage(), e);
            }
        }
        String detail = safeErrorDetail(response.body());
        String detailLower = detail.toLowerCase(java.util.Locale.ROOT);
        if (status == 400 || status == 409) {
            if (detailLower.contains("unavailable") || detailLower.contains("not available")
                    || detailLower.contains("not configured")) {
                throw new CleanupAdapterException(
                        CleanupAdapterException.STATUS_UNAVAILABLE,
                        application + " CLEAN service unavailable (HTTP " + status + ")"
                                + detail);
            }
        }
        if (status == 401 || status == 403) {
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_BLOCKED,
                    application + " CLEAN authorization failed (HTTP " + status + ")"
                            + detail);
        }
        if (status == 400 || status == 409) {
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_BLOCKED,
                    application + " CLEAN request blocked (HTTP " + status + ")" + detail);
        }
        if (status == 404 || status == 405 || status == 503) {
            throw new CleanupAdapterException(CleanupAdapterException.STATUS_UNAVAILABLE,
                    application + " CLEAN service unavailable (HTTP " + status + ")"
                            + detail);
        }
        throw new CleanupAdapterException(CleanupAdapterException.STATUS_FAILED,
                application + " CLEAN request failed (HTTP " + status + ")" + detail);
    }

    private static String safeErrorDetail(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String compact = body.replaceAll("\\s+", " ").trim();
        if (compact.length() > 300) {
            compact = compact.substring(0, 300) + "…";
        }
        return ": " + compact;
    }
}
