package eu.kalafatic.evolution.controller.clean;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.json.JSONException;
import org.json.JSONObject;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;

/**
 * HTTP surface for the Evolution unified CLEAN service. Mounted under both
 * {@code /api/v1/clean} and {@code /api/clean} on the primary Evolution server;
 * RCP and Web surfaces share the same underlying {@link UnifiedCleanService}.
 */
public final class EvolutionCleanApiController {

    private static final String BASE_V1 = "/api/v1/clean";
    private static final String BASE_SHORT = "/api/clean";

    private volatile Supplier<UnifiedCleanService> serviceSupplier;

    public EvolutionCleanApiController(Supplier<UnifiedCleanService> serviceSupplier) {
        this.serviceSupplier = serviceSupplier == null
                ? UnifiedCleanService::getInstance : serviceSupplier;
    }

    public void setServiceSupplier(Supplier<UnifiedCleanService> supplier) {
        this.serviceSupplier = supplier == null ? UnifiedCleanService::getInstance
                : supplier;
    }

    public Response handle(IHTTPSession session) {
        String uri = session.getUri();
        String base = uri.startsWith(BASE_V1) ? BASE_V1 : BASE_SHORT;
        String rest = uri.length() > base.length() ? uri.substring(base.length()) : "";
        while (rest.endsWith("/") && rest.length() > 1) {
            rest = rest.substring(0, rest.length() - 1);
        }
        String method = session.getMethod() == null ? "GET"
                : session.getMethod().name().toUpperCase(java.util.Locale.ROOT);
        try {
            UnifiedCleanService service = serviceSupplier.get();
            if (service == null) {
                return error(503, "UNAVAILABLE", "CLEAN service is not available");
            }
            if ("/health".equals(rest) && "GET".equals(method)) {
                JSONObject body = new JSONObject();
                body.put("application", UnifiedCleanService.APPLICATION);
                body.put("status", "UP");
                return json(200, body);
            }
            if ("/preview".equals(rest)) {
                if (!"GET".equals(method) && !"POST".equals(method)) {
                    return error(405, "METHOD_NOT_ALLOWED",
                            "Only GET or POST is supported for CLEAN preview");
                }
                String scopeValue = null;
                if ("POST".equals(method)) {
                    JSONObject body = readBody(session);
                    scopeValue = body.optString("scope", null);
                }
                if (scopeValue == null || scopeValue.isBlank()) {
                    scopeValue = queryParam(session, "scope");
                }
                CleanScope scope = CleanScope.parse(scopeValue);
                return json(200, service.preview(scope));
            }
            if ("/execute".equals(rest)) {
                if (!"POST".equals(method) && !"PUT".equals(method)) {
                    return error(405, "METHOD_NOT_ALLOWED",
                            "Only POST or PUT is supported for CLEAN execute");
                }
                JSONObject body = readBody(session);
                String operationId = body.optString("operationId", "");
                if (operationId.isBlank()) {
                    return error(400, "VALIDATION_FAILED",
                            "Field 'operationId' is required");
                }
                if (!body.has("scope") || body.isNull("scope")
                        || body.optString("scope", "").isBlank()) {
                    return error(400, "VALIDATION_FAILED", "Field 'scope' is required");
                }
                CleanScope scope = CleanScope.parse(body.optString("scope", ""));
                Object confirmNode = body.opt("confirm");
                boolean confirmed = Boolean.TRUE.equals(confirmNode)
                        || (body.has("confirmed") && Boolean.TRUE.equals(body.opt("confirmed")));
                if (!confirmed) {
                    return error(400, "CONFIRMATION_REQUIRED",
                            "CLEAN execution requires explicit confirm=true");
                }
                String expectedPlanHash = body.optString("planHash", "");
                return json(200, service.execute(operationId, scope, true,
                        expectedPlanHash));
            }
            if ("/manifests".equals(rest)) {
                if (!"GET".equals(method)) {
                    return error(405, "METHOD_NOT_ALLOWED",
                            "Only GET is supported for CLEAN manifests");
                }
                return json(200, service.listManifests());
            }
            if (rest.startsWith("/manifests/")) {
                if (!"GET".equals(method)) {
                    return error(405, "METHOD_NOT_ALLOWED",
                            "Only GET is supported for CLEAN manifests");
                }
                String tail = rest.substring("/manifests/".length());
                String[] parts = tail.split("/", 2);
                String operationId = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
                if (parts.length == 1) {
                    Optional<JSONObject> manifest = service.findManifest(operationId);
                    if (manifest.isEmpty()) {
                        return error(404, "NOT_FOUND",
                                "Unknown CLEAN manifest: " + operationId);
                    }
                    return json(200, manifest.get());
                }
                String applicationPart = parts[1];
                if (applicationPart.startsWith("applications/")) {
                    applicationPart = applicationPart.substring("applications/".length());
                }
                String application = URLDecoder.decode(applicationPart,
                        StandardCharsets.UTF_8);
                try {
                    return json(200, service.readApplicationManifest(operationId,
                            application));
                } catch (IllegalStateException e) {
                    String message = e.getMessage() == null ? "" : e.getMessage();
                    if (message.toLowerCase(java.util.Locale.ROOT).contains("unavailable")) {
                        return error(503, "UNAVAILABLE", message);
                    }
                    return error(404, "NOT_FOUND", message);
                }
            }
            return error(404, "NOT_FOUND", "Unknown CLEAN route: " + rest);
        } catch (IllegalArgumentException e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            String code = message.toLowerCase(java.util.Locale.ROOT).contains("confirm")
                    ? "CONFIRMATION_REQUIRED" : "VALIDATION_FAILED";
            return error(400, code, message);
        } catch (IllegalStateException e) {
            return error(409, "CONFLICT", e.getMessage() == null
                    ? "CLEAN conflict" : e.getMessage());
        } catch (Exception e) {
            return error(500, "INTERNAL_ERROR", e.getClass().getSimpleName() + ": "
                    + (e.getMessage() == null ? "" : e.getMessage()));
        }
    }

    private JSONObject readBody(IHTTPSession session) {
        try {
            Map<String, String> files = new HashMap<>();
            session.parseBody(files);
            String postData = files.get("postData");
            if (postData == null || postData.isBlank()) {
                postData = session.getQueryParameterString();
            }
            if (postData == null || postData.isBlank()) {
                return new JSONObject();
            }
            return new JSONObject(postData);
        } catch (JSONException e) {
            throw new IllegalArgumentException("Invalid JSON request body: "
                    + e.getMessage(), e);
        } catch (IOException | NanoHTTPD.ResponseException e) {
            throw new IllegalArgumentException("Unable to read request body: "
                    + e.getMessage(), e);
        }
    }

    private static String queryParam(IHTTPSession session, String name) {
        Map<String, java.util.List<String>> parameters = session.getParameters();
        if (parameters != null) {
            java.util.List<String> values = parameters.get(name);
            if (values != null && !values.isEmpty()) {
                return values.get(0);
            }
        }
        String query = session.getQueryParameterString();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(name)) {
                return URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static Response json(int status, JSONObject body) {
        return NanoHTTPD.newFixedLengthResponse(toStatus(status),
                "application/json; charset=utf-8", body.toString());
    }

    private static Response error(int status, String code, String message) {
        JSONObject body = new JSONObject();
        body.put("code", code);
        body.put("message", message == null ? "" : message);
        return json(status, body);
    }

    private static NanoHTTPD.Response.IStatus toStatus(int status) {
        return switch (status) {
            case 200 -> NanoHTTPD.Response.Status.OK;
            case 400 -> NanoHTTPD.Response.Status.BAD_REQUEST;
            case 404 -> NanoHTTPD.Response.Status.NOT_FOUND;
            case 405 -> NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED;
            case 409 -> NanoHTTPD.Response.Status.CONFLICT;
            case 503 -> NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE;
            default -> NanoHTTPD.Response.Status.INTERNAL_ERROR;
        };
    }
}
