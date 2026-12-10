package eu.kalafatic.evolution.controller.teip.mcp;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import org.json.JSONObject;

import eu.kalafatic.evolution.controller.teip.security.TeipSecureServer;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityConfig;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityException;
import eu.kalafatic.evolution.controller.teip.security.TeipWire;
import eu.kalafatic.evolution.servers.mcp.demo.DemoDocumentController;
import eu.kalafatic.evolution.servers.mcp.model.McpExecutionContext;
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import fi.iki.elonen.NanoHTTPD.ResponseException;

/**
 * TEIP-SEC 1.1 endpoint for the EVO MCP server (port 28280).
 *
 * <p>It reuses the EVO responder (same handshake, key schedule, envelope and identity
 * home) with a dedicated {@code evo-mcp-server} component identity and the {@code mcp}
 * service binding. MCP JSON-RPC semantics are unchanged: the decrypted body is dispatched
 * through the existing {@link DemoDocumentController}. Plaintext MCP requests are refused
 * while the configured mode requires TEIP-SEC.</p>
 */
public final class TeipSecureMcpHandler implements
        eu.kalafatic.evolution.servers.mcp.demo.DemoDocumentationProvider.SecureHandler {

    private static final String HANDSHAKE = TeipWire.HANDSHAKE_PATH;
    private static final String REQUEST = TeipWire.REQUEST_PATH;
    private static final String SECURITY = TeipWire.SECURITY_PATH;

    private final DemoDocumentController controller;
    private final TeipSecureServer security;

    public TeipSecureMcpHandler(DemoDocumentController controller,
            TeipSecurityConfig baseConfig) {
        this.controller = controller;
        TeipSecurityConfig config = new TeipSecurityConfig(
                baseConfig.mode(), baseConfig.identityHome(),
                baseConfig.enrollmentToken(), baseConfig.bearerToken(),
                "evo-mcp-server", baseConfig.sessionTtlSeconds(),
                baseConfig.rekeyAfterMessages(), baseConfig.maxClockSkewSeconds(),
                baseConfig.maxEnvelopeBytes());
        this.security = TeipSecureServer.create(config);
    }

    public TeipSecureServer security() {
        return security;
    }

    @Override
    public Response handle(IHTTPSession session) {
        String uri = session.getUri();
        Method method = session.getMethod();
        try {
            if (Method.POST.equals(method) && HANDSHAKE.equals(uri)) {
                return json(Response.Status.OK, security.handleHandshake(readBody(session)));
            }
            if (Method.POST.equals(method) && REQUEST.equals(uri)) {
                return handleSecureRequest(session);
            }
            if (Method.GET.equals(method) && SECURITY.equals(uri)) {
                if (security.config().requiresSecureTransport()) {
                    return json(Response.Status.FORBIDDEN,
                            security.downgradeRejection(uri).toString());
                }
                return json(Response.Status.OK, security.status().toString());
            }
            if ("/mcp".equals(uri) || "/mcp/".equals(uri)) {
                if (security.config().requiresSecureTransport()
                        && Method.POST.equals(method)) {
                    JSONObject error = new JSONObject();
                    error.put("jsonrpc", "2.0");
                    JSONObject body = new JSONObject();
                    body.put("code", -32000);
                    body.put("message", "SECURITY_REQUIRED: the EVO MCP surface requires"
                            + " the TEIP-SEC secure transport (mode "
                            + security.config().mode().name() + "). Set "
                            + TeipSecurityConfig.MODE_PROPERTY
                            + "=development explicitly only for an audited migration.");
                    error.put("error", body);
                    return json(Response.Status.FORBIDDEN, error.toString());
                }
                return null;
            }
            return null;
        } catch (TeipSecurityException e) {
            return securityError(e);
        } catch (Throwable t) {
            JSONObject error = new JSONObject();
            error.put("code", "INTERNAL_ERROR");
            error.put("message", t.getMessage());
            return json(Response.Status.INTERNAL_ERROR, error.toString());
        }
    }

    private Response handleSecureRequest(IHTTPSession session)
            throws TeipSecurityException, IOException, ResponseException {
        String body = readBody(session);
        String sessionId = session.getHeaders().get(TeipWire.SESSION_HEADER);
        String timestamp = session.getHeaders().get(TeipWire.TIMESTAMP_HEADER);
        String authorization = session.getHeaders().get("authorization");
        TeipSecureServer.OpenedRequest opened = security.openRequest(sessionId,
                timestamp, body, authorization);
        JSONObject inner = opened.request();
        String service = inner.optString("service", "");
        if (!TeipWire.SERVICE_MCP.equals(service)) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The EVO MCP listener only accepts the 'mcp' service context");
        }
        String innerPath = inner.optString("path", "");
        String innerMethod = inner.optString("method", "POST");
        int status;
        String responseBody;
        if ("POST".equalsIgnoreCase(innerMethod)
                && ("/mcp".equals(innerPath) || "/mcp/".equals(innerPath))) {
            String executionId = inner.optString("executionId",
                    inner.optString("X-Execution-Id", ""));
            String principal = inner.optString("principal", "evo-mcp-client");
            String sid = inner.optString("sessionId", "mcp-" + opened.sessionId());
            McpExecutionContext context = new McpExecutionContext(sid, principal);
            String bearer = inner.optString("authorization", authorization);
            if (bearer != null && bearer.regionMatches(true, 0, "Bearer ", 0, 7)) {
                context.setBearerToken(bearer.substring(7).trim());
            }
            try {
                responseBody = controller.handleJsonRpc(inner.optString("body", ""),
                        context);
                status = 200;
            } catch (Exception e) {
                status = 500;
                responseBody = "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32603,"
                        + "\"message\":\"MCP dispatch failed: "
                        + org.json.JSONObject.quote(e.getMessage()) + "\"}}";
            }
        } else {
            status = 404;
            responseBody = "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32600,"
                    + "\"message\":\"Unsupported secure MCP path\"}}";
        }
        String sealed = security.sealResponse(opened.sessionId(), opened.nonce(),
                status, responseBody);
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "text/plain",
                sealed);
    }

    private String readBody(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        return postData == null ? "" : postData;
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
        return json(status, error.toString());
    }

    private static Response json(Response.Status status, String body) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json", body);
    }
}
