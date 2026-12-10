package eu.kalafatic.evolution.controller.teip.controller;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.json.JSONObject;

import eu.kalafatic.evolution.controller.teip.dto.TeipCapabilityDescriptor;
import eu.kalafatic.evolution.controller.teip.dto.TeipError;
import eu.kalafatic.evolution.controller.teip.dto.TeipEventsResponse;
import eu.kalafatic.evolution.controller.teip.dto.TeipExecutionRequest;
import eu.kalafatic.evolution.controller.teip.dto.TeipExecutionResult;
import eu.kalafatic.evolution.controller.teip.dto.TeipExecutionStatusResponse;
import eu.kalafatic.evolution.controller.teip.dto.TeipHealthResponse;
import eu.kalafatic.evolution.controller.teip.dto.TeipJsonConverter;
import eu.kalafatic.evolution.controller.teip.dto.TeipVersionMismatchException;
import eu.kalafatic.evolution.controller.teip.security.TeipSecureServer;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityException;
import eu.kalafatic.evolution.controller.teip.security.TeipWire;
import eu.kalafatic.evolution.controller.teip.service.TeipExecutionManager;
import eu.kalafatic.evolution.controller.teip.store.TeipEventStore;
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import fi.iki.elonen.NanoHTTPD.ResponseException;

/**
 * Controller handling all TEIP 1.1 HTTP requests under /teip/v1.
 *
 * <p>Every request passes through the TEIP-SEC security authority. In a secure mode a
 * plaintext request is refused with {@code SECURITY_REQUIRED} and a {@code 426 Upgrade
 * Required} response; the only accepted transport is the already-established TEIP-SEC
 * session, whose envelope is authenticated and encrypted with a hybrid PQC derived key.
 * Nothing ever falls back to plaintext silently.</p>
 */
public class TeipApiController {

    private final TeipExecutionManager executionManager = TeipExecutionManager.getInstance();

    public Response handle(IHTTPSession session) {
        String uri = session.getUri();
        Method method = session.getMethod();

        try {
            TeipSecureServer security = TeipSecureServer.instance();
            if (Method.POST.equals(method) && TeipWire.HANDSHAKE_PATH.equals(uri)) {
                return jsonResponse(Response.Status.OK,
                        security.handleHandshake(readBody(session)));
            }
            if (Method.POST.equals(method) && TeipWire.REQUEST_PATH.equals(uri)) {
                return handleSecureRequest(security, session);
            }

            // Everything below this point is a plaintext TEIP request.
            if (security.config().requiresSecureTransport()) {
                security.audit().event("DOWNGRADE_REJECTED",
                        session.getRemoteIpAddress(),
                        "plaintext " + method + " " + uri + " refused by mode "
                                + security.config().mode().name());
                return jsonResponse(Response.Status.FORBIDDEN,
                        security.downgradeRejection(uri).toString());
            }

            Response authFailure = enforcePlaintextAuthorization(session);
            if (authFailure != null) {
                return authFailure;
            }
            InnerResponse result = dispatch(method.name(), uri, readBody(session),
                    session.getParms(), header(session, "idempotency-key"), null);
            return jsonResponse(Response.Status.lookup(result.status()), result.body());
        } catch (TeipSecurityException e) {
            return securityError(e);
        } catch (TeipVersionMismatchException e) {
            TeipError err = new TeipError("VERSION_MISMATCH", e.getMessage(), null, null, false);
            return jsonResponse(Response.Status.BAD_REQUEST, TeipJsonConverter.toJson(err));
        } catch (IllegalArgumentException e) {
            TeipError err = new TeipError("VALIDATION_FAILED", e.getMessage(), null, null, false);
            return jsonResponse(Response.Status.BAD_REQUEST, TeipJsonConverter.toJson(err));
        } catch (SecurityException e) {
            TeipError err = new TeipError("AUTHORIZATION_DENIED", e.getMessage(), null, null, false);
            return jsonResponse(Response.Status.FORBIDDEN, TeipJsonConverter.toJson(err));
        } catch (Throwable t) {
            TeipError err = new TeipError("INTERNAL_ERROR", t.getMessage(), null, null, false);
            return jsonResponse(Response.Status.INTERNAL_ERROR, TeipJsonConverter.toJson(err));
        }
    }

    // ------------------------------------------------------------------
    // TEIP-SEC transport
    // ------------------------------------------------------------------

    private Response handleSecureRequest(TeipSecureServer security, IHTTPSession session)
            throws TeipSecurityException, TeipVersionMismatchException, IOException,
            ResponseException {
        String body = readBody(session);
        String headerSession = header(session, TeipWire.SESSION_HEADER);
        String timestamp = header(session, TeipWire.TIMESTAMP_HEADER);
        String authorization = header(session, "authorization");

        TeipSecureServer.OpenedRequest opened = security.openRequest(headerSession,
                timestamp, body, authorization);
        JSONObject inner = opened.request();
        String method = inner.optString("method", "GET").toUpperCase();
        String pathWithQuery = inner.optString("path", "/teip/v1/health");
        Map<String, String> query = parseQuery(pathWithQuery);
        String path = stripQuery(pathWithQuery);
        String innerBody = inner.optString("body", "");
        String idempotencyKey = inner.optString("idempotencyKey", null);

        InnerResponse result;
        try {
            result = dispatch(method, path, innerBody, query, idempotencyKey,
                    opened.sessionId());
        } catch (RuntimeException e) {
            result = new InnerResponse(500, TeipJsonConverter.toJson(new TeipError(
                    "INTERNAL_ERROR", e.getMessage(), null, null, false)));
        }
        String sealed = security.sealResponse(opened.sessionId(), opened.nonce(),
                result.status(), result.body());
        Response response = NanoHTTPD.newFixedLengthResponse(Response.Status.OK,
                "text/plain", sealed);
        addCors(response);
        return response;
    }

    private Response securityError(TeipSecurityException e) {
        Response.Status status;
        switch (e.code()) {
            case TeipSecurityException.SECURITY_UNKNOWN_SESSION:
            case TeipSecurityException.SECURITY_SESSION_EXPIRED:
            case TeipSecurityException.SECURITY_IDENTITY_REVOKED:
            case TeipSecurityException.SECURITY_AUTHENTICATION_FAILED:
                status = Response.Status.UNAUTHORIZED;
                break;
            case TeipSecurityException.SECURITY_REPLAY:
            case TeipSecurityException.SECURITY_ENROLLMENT_DENIED:
                status = Response.Status.CONFLICT;
                break;
            default:
                status = Response.Status.BAD_REQUEST;
                break;
        }
        JSONObject error = new JSONObject();
        error.put("protocol", TeipWire.PROTOCOL);
        error.put("version", TeipWire.VERSION);
        error.put("code", e.code());
        error.put("message", e.getMessage());
        return jsonResponse(status, error.toString());
    }

    /**
     * Explicit development opt-out (TEIP 1.1 §6): only when evo.teip.devMode=true AND the
     * caller is on loopback may a request be admitted without a bearer token.
     */
    private Response enforcePlaintextAuthorization(IHTTPSession session) {
        String configuredToken = System.getProperty("evo.teip.auth.token");
        if (configuredToken != null && !configuredToken.trim().isEmpty()) {
            String authHeader = session.getHeaders().get("authorization");
            if (!constantTimeBearer(authHeader, configuredToken.trim())) {
                TeipError unauth = new TeipError("AUTHENTICATION_FAILED",
                        "Invalid or missing Bearer authorization token", null, null, false);
                return jsonResponse(Response.Status.UNAUTHORIZED,
                        TeipJsonConverter.toJson(unauth));
            }
            return null;
        }
        if (isExplicitDevModeAllowed(session)) {
            return null;
        }
        TeipError unauth = new TeipError("AUTHENTICATION_FAILED",
                "No TEIP bearer token configured (evo.teip.auth.token). Dev-mode opt-out"
                        + " requires evo.teip.devMode=true and a loopback connection.",
                null, null, false);
        return jsonResponse(Response.Status.UNAUTHORIZED, TeipJsonConverter.toJson(unauth));
    }

    private boolean isExplicitDevModeAllowed(IHTTPSession session) {
        String devMode = System.getProperty("evo.teip.devMode");
        if (devMode == null || !"true".equalsIgnoreCase(devMode.trim())) {
            return false;
        }
        try {
            String remoteIp = session.getRemoteIpAddress();
            if (remoteIp == null) {
                return false;
            }
            java.net.InetAddress addr = java.net.InetAddress.getByName(remoteIp);
            return addr.isLoopbackAddress();
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // TEIP 1.1 operations
    // ------------------------------------------------------------------

    /** Plaintext response (status + JSON body) shared by the plain and secure paths. */
    public record InnerResponse(int status, String body) {
    }

    private InnerResponse dispatch(String method, String uri, String body,
            Map<String, String> query, String idempotencyKey, String secureSessionId)
            throws TeipVersionMismatchException {
        if ("GET".equals(method) && "/teip/v1/health".equals(uri)) {
            TeipHealthResponse health = executionManager.checkHealth();
            return new InnerResponse(health.isReady() ? 200 : 503,
                    TeipJsonConverter.toJson(health));
        }
        if ("GET".equals(method) && "/teip/v1/capabilities".equals(uri)) {
            TeipCapabilityDescriptor capabilities = executionManager.getCapabilities();
            return new InnerResponse(200, TeipJsonConverter.toJson(capabilities));
        }
        if ("GET".equals(method) && TeipWire.SECURITY_PATH.equals(uri)) {
            try {
                return new InnerResponse(200, TeipSecureServer.instance().status().toString());
            } catch (TeipSecurityException e) {
                return new InnerResponse(500, statusError(e));
            }
        }
        if ("POST".equals(method) && "/teip/v1/security/revoke".equals(uri)) {
            return handleRevoke(body, secureSessionId);
        }
        if ("POST".equals(method) && "/teip/v1/security/enrollment-token".equals(uri)) {
            return handleIssueEnrollmentToken(body, secureSessionId);
        }
        if ("POST".equals(method) && "/teip/v1/executions".equals(uri)) {
            return handleCreateExecution(body, idempotencyKey);
        }
        if (uri.startsWith("/teip/v1/executions/")) {
            String sub = uri.substring("/teip/v1/executions/".length());
            if (sub.endsWith("/events")) {
                if (!"GET".equals(method)) {
                    return methodNotAllowed(method, "/events");
                }
                String executionId = sub.substring(0, sub.length() - "/events".length());
                return handleGetEvents(executionId, query);
            }
            if (sub.endsWith("/result")) {
                if (!"GET".equals(method)) {
                    return methodNotAllowed(method, "/result");
                }
                String executionId = sub.substring(0, sub.length() - "/result".length());
                return handleGetResult(executionId);
            }
            if (sub.endsWith("/cancel")) {
                if (!"POST".equals(method)) {
                    return methodNotAllowed(method, "/cancel");
                }
                String executionId = sub.substring(0, sub.length() - "/cancel".length());
                return handleCancelExecution(executionId, body);
            }
            if ("GET".equals(method)) {
                return handleGetStatus(sub);
            }
        }
        TeipError notFound = new TeipError("NOT_FOUND", "Endpoint not found: " + uri,
                null, null, false);
        return new InnerResponse(404, TeipJsonConverter.toJson(notFound));
    }

    private InnerResponse handleCreateExecution(String postData, String headerKey)
            throws TeipVersionMismatchException {
        TeipExecutionRequest req = TeipJsonConverter.parseExecutionRequest(postData);
        if ((req.getIdempotencyKey() == null || req.getIdempotencyKey().isBlank())
                && headerKey != null && !headerKey.isBlank()) {
            req.setIdempotencyKey(headerKey.trim());
        }
        TeipExecutionManager.CreateOutcome outcome = executionManager.createExecution(req);
        return new InnerResponse(outcome.duplicate() ? 200 : 202,
                TeipJsonConverter.toJson(outcome.response()));
    }

    private InnerResponse handleGetStatus(String executionId) {
        TeipExecutionStatusResponse status = executionManager.getStatus(executionId);
        if (status == null) {
            return notFound("Execution not found: " + executionId);
        }
        return new InnerResponse(200, TeipJsonConverter.toJson(status));
    }

    private InnerResponse handleGetResult(String executionId) {
        TeipExecutionResult result = executionManager.getResult(executionId);
        if (result == null) {
            TeipExecutionStatusResponse status = executionManager.getStatus(executionId);
            if (status == null) {
                return notFound("Execution not found: " + executionId);
            }
            TeipError err = new TeipError("CONFLICT",
                    "Execution is not yet completed. Current status: " + status.getStatus(),
                    null, null, false);
            err.getDetails().put("currentStatus", status.getStatus().name());
            return new InnerResponse(409, TeipJsonConverter.toJson(err));
        }
        return new InnerResponse(200, TeipJsonConverter.toJson(result));
    }

    private InnerResponse handleCancelExecution(String executionId, String postData) {
        String reason = "Cancelled by operator";
        if (postData != null && !postData.trim().isEmpty()) {
            try {
                JSONObject obj = new JSONObject(postData);
                if (obj.has("reason")) {
                    reason = obj.getString("reason");
                }
            } catch (Exception ignored) {
                // keep the default reason
            }
        }
        boolean cancelled = executionManager.cancelExecution(executionId, reason);
        if (!cancelled) {
            return notFound("Execution not found: " + executionId);
        }
        JSONObject response = new JSONObject();
        response.put("protocol", "TEIP");
        response.put("version", "1.1");
        response.put("executionId", executionId);
        response.put("status", "CANCELLED");
        response.put("message", "Execution cancellation accepted.");
        return new InnerResponse(200, response.toString(2));
    }

    private InnerResponse handleGetEvents(String executionId, Map<String, String> query) {
        long afterSequence = 0L;
        int limit = 50;
        String after = query.get("afterSequence");
        String limitValue = query.get("limit");
        if (after != null) {
            try {
                afterSequence = Long.parseLong(after);
            } catch (NumberFormatException ignored) {
                afterSequence = 0L;
            }
        }
        if (limitValue != null) {
            try {
                limit = Integer.parseInt(limitValue);
            } catch (NumberFormatException ignored) {
                limit = 50;
            }
        }
        TeipEventsResponse events = TeipEventStore.getInstance()
                .getEvents(executionId, afterSequence, limit);
        return new InnerResponse(200, TeipJsonConverter.toJson(events));
    }

    private InnerResponse handleIssueEnrollmentToken(String body, String secureSessionId) {
        if (secureSessionId == null) {
            return new InnerResponse(403, TeipJsonConverter.toJson(new TeipError(
                    "SECURITY_REQUIRED", "Enrollment token issuance requires a secure"
                            + " TEIP-SEC session", null, null, false)));
        }
        TeipSecureServer security = TeipSecureServer.instance();
        if (!security.isLocalPeer(secureSessionId)) {
            return new InnerResponse(403, TeipJsonConverter.toJson(new TeipError(
                    "AUTHORIZATION_DENIED", "Only a locally trusted peer may issue"
                            + " enrollment tokens", null, null, false)));
        }
        int ttlSeconds = 600;
        String scope = "*";
        try {
            JSONObject json = new JSONObject(body == null ? "{}" : body);
            ttlSeconds = json.optInt("ttlSeconds", 600);
            scope = json.optString("scope", "*");
        } catch (Exception ignored) {
            // keep defaults
        }
        if (ttlSeconds <= 0 || ttlSeconds > 3600) {
            return new InnerResponse(400, TeipJsonConverter.toJson(new TeipError(
                    "VALIDATION_FAILED", "ttlSeconds must be between 1 and 3600",
                    null, null, false)));
        }
        String token = security.issueEnrollmentToken(ttlSeconds, scope);
        JSONObject response = new JSONObject();
        response.put("token", token);
        response.put("ttlSeconds", ttlSeconds);
        response.put("scope", scope);
        response.put("singleUse", true);
        return new InnerResponse(200, response.toString());
    }

    private InnerResponse handleRevoke(String body, String secureSessionId) {
        if (secureSessionId == null) {
            TeipError error = new TeipError("SECURITY_REQUIRED",
                    "Identity revocation requires an established TEIP-SEC session",
                    null, null, false);
            return new InnerResponse(403, TeipJsonConverter.toJson(error));
        }
        TeipSecureServer security = TeipSecureServer.instance();
        if (!security.isLocalPeer(secureSessionId)) {
            TeipError error = new TeipError("AUTHORIZATION_DENIED",
                    "Only a locally trusted TEIP-SEC peer may revoke identities",
                    null, null, false);
            return new InnerResponse(403, TeipJsonConverter.toJson(error));
        }
        String nodeId = "";
        String reason = "";
        try {
            JSONObject json = new JSONObject(body == null ? "{}" : body);
            nodeId = json.optString("nodeId", "");
            reason = json.optString("reason", "");
        } catch (Exception e) {
            return new InnerResponse(400, TeipJsonConverter.toJson(new TeipError("VALIDATION_FAILED",
                    "The revocation request is not valid JSON", null, null, false)));
        }
        if (nodeId.isBlank()) {
            return new InnerResponse(400, TeipJsonConverter.toJson(new TeipError("VALIDATION_FAILED",
                    "Field 'nodeId' is required", null, null, false)));
        }
        boolean changed = security.revoke(nodeId, reason);
        JSONObject response = new JSONObject();
        response.put("nodeId", nodeId);
        response.put("revoked", changed);
        return new InnerResponse(changed ? 200 : 404, response.toString());
    }

    private InnerResponse methodNotAllowed(String method, String path) {
        TeipError error = new TeipError("METHOD_NOT_ALLOWED",
                "Method " + method + " not allowed on " + path, null, null, false);
        return new InnerResponse(405, TeipJsonConverter.toJson(error));
    }

    private InnerResponse notFound(String message) {
        TeipError error = new TeipError("NOT_FOUND", message, null, null, false);
        return new InnerResponse(404, TeipJsonConverter.toJson(error));
    }

    private static String statusError(TeipSecurityException e) {
        JSONObject error = new JSONObject();
        error.put("protocol", TeipWire.PROTOCOL);
        error.put("code", e.code());
        error.put("message", e.getMessage());
        return error.toString();
    }

    // ------------------------------------------------------------------
    // HTTP helpers
    // ------------------------------------------------------------------

    private String readBody(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        if (postData == null) {
            postData = session.getQueryParameterString();
        }
        return postData == null ? "" : postData;
    }

    private static String header(IHTTPSession session, String name) {
        return session.getHeaders().get(name);
    }

    /** Constant-time bearer check; the scheme is compared case-insensitively. */
    private static boolean constantTimeBearer(String header, String token) {
        if (header == null || token == null) {
            return false;
        }
        String prefix = "Bearer ";
        if (header.length() != prefix.length() + token.length()
                || !header.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                header.substring(prefix.length()).getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> parseQuery(String pathWithQuery) {
        Map<String, String> result = new LinkedHashMap<>();
        int question = pathWithQuery.indexOf('?');
        if (question < 0 || question == pathWithQuery.length() - 1) {
            return result;
        }
        String query = pathWithQuery.substring(question + 1);
        for (String pair : query.split("&")) {
            if (pair.isBlank()) {
                continue;
            }
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            String value = equals < 0 ? "" : pair.substring(equals + 1);
            result.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return result;
    }

    private static String stripQuery(String pathWithQuery) {
        int question = pathWithQuery.indexOf('?');
        return question < 0 ? pathWithQuery : pathWithQuery.substring(0, question);
    }

    private Response jsonResponse(Response.Status status, String json) {
        Response response = NanoHTTPD.newFixedLengthResponse(status, "application/json", json);
        addCors(response);
        return response;
    }

    /**
     * No wildcard CORS. TEIP peers are not browser origins; a browser UI is served
     * same-origin by the EVO server. Cross-origin access must be explicitly allow-listed
     * on the general HTTP layer (`evo.http.cors.origins`), never via `*`.
     */
    private void addCors(Response response) {
        response.addHeader("Vary", "Origin");
    }
}
