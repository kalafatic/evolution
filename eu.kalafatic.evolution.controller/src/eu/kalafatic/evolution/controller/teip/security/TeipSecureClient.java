package eu.kalafatic.evolution.controller.teip.security;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import javax.crypto.SecretKey;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * TEIP-SEC 1.0 initiator. It performs the hybrid PQC handshake automatically, verifies the
 * responder identity against the pinned installation root, encrypts every request and
 * decrypts every response, rekeys automatically and fails closed when protection cannot be
 * established.
 *
 * <p>The client owns its own component identity (separate signing and exchange keys). No
 * certificate, key file or trust file is ever edited by an operator; the only optional
 * input is the remote enrollment token.</p>
 */
public final class TeipSecureClient implements AutoCloseable {

    private final String endpoint;
    private final TeipSecurityConfig config;
    private final TeipCryptoProvider crypto;
    private final TeipIdentityStore identityStore;
    private final TeipTrustStore trustStore;
    private final TeipSecurityAudit audit;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final String component;
    private final String service;

    private volatile TeipIdentityStore.Material identity;
    private volatile Session session;

    /** A decoded response returned by the secure transport. */
    public record SecureResponse(int status, String body) {
    }

    private static final class Session {
        final String sessionId;
        final String service;
        final SecretKey clientToServer;
        final SecretKey serverToClient;
        final long expiresAt;

        Session(String sessionId, String service, SecretKey clientToServer,
                SecretKey serverToClient, long expiresAt) {
            this.sessionId = sessionId;
            this.service = service;
            this.clientToServer = clientToServer;
            this.serverToClient = serverToClient;
            this.expiresAt = expiresAt;
        }

        boolean isExpired(long now) {
            return now >= expiresAt;
        }
    }

    public TeipSecureClient(String endpoint, TeipSecurityConfig config) {
        this(endpoint, config, config.componentName(), TeipWire.SERVICE_TEIP);
    }

    public TeipSecureClient(String endpoint, TeipSecurityConfig config, String component) {
        this(endpoint, config, component, TeipWire.SERVICE_TEIP);
    }

    /**
     * @param service the single protected service/context this client uses. A session is
     *                bound to it, so an MCP session cannot be reused for TEIP operations.
     */
    public TeipSecureClient(String endpoint, TeipSecurityConfig config, String component,
            String service) {
        this.endpoint = endpoint.endsWith("/")
                ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.config = config;
        this.crypto = new JdkPqcCryptoProvider();
        this.identityStore = new TeipIdentityStore(config.identityHome(), crypto);
        this.audit = TeipSecurityAudit.at(config.identityHome());
        this.trustStore = new TeipTrustStore(config.identityHome(), crypto, config, audit);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build();
        this.requestTimeout = Duration.ofSeconds(60);
        this.component = component == null || component.isBlank()
                ? "evo-client" : component;
        this.service = service == null || service.isBlank()
                ? TeipWire.SERVICE_TEIP : service;
    }

    /** The protected service this client is bound to. */
    public String service() {
        return service;
    }

    /** True when the installation root is pinned, i.e. a responder can be verified. */
    public boolean canVerifyResponders() {
        return trustStore.rootIdentity() != null;
    }

    /** This client's TEIP identity id (diagnostics / administration). */
    public String clientId() throws TeipSecurityException {
        return identity().identity().id();
    }

    private TeipIdentityStore.Material identity() throws TeipSecurityException {
        TeipIdentityStore.Material current = identity;
        if (current == null) {
            synchronized (this) {
                current = identity;
                if (current == null) {
                    current = identityStore.loadOrCreate(component);
                    identity = current;
                }
            }
        }
        return current;
    }

    /** Resolves the effective enrollment token: explicit configuration, else local. */
    private String enrollmentToken() {
        String configured = config.enrollmentToken();
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        return trustStore.existingLocalEnrollmentToken();
    }

    /**
     * Sends one TEIP operation through the secure envelope, establishing or refreshing the
     * session automatically.
     */
    public SecureResponse send(String method, String path, String body, String bearerToken,
            String contentType) throws IOException, InterruptedException,
            TeipSecurityException {
        return sendWithContext(method, path, body, bearerToken, contentType, null);
    }

    /**
     * Sends one TEIP operation with additional authenticated context fields (for example
     * the MCP execution correlation). The fields travel inside the encrypted inner request
     * and are therefore bound to the session and the service.
     */
    public SecureResponse sendWithContext(String method, String path, String body,
            String bearerToken, String contentType, JSONObject context)
            throws IOException, InterruptedException, TeipSecurityException {
        try {
            return sendOnce(method, path, body, bearerToken, context);
        } catch (SessionExpiredException e) {
            synchronized (this) {
                session = null;
            }
            return sendOnce(method, path, body, bearerToken, context);
        }
    }

    private SecureResponse sendOnce(String method, String path, String body,
            String bearerToken, JSONObject context) throws IOException,
            InterruptedException, TeipSecurityException {
        Session active = ensureSession(bearerToken);
        long timestamp = System.currentTimeMillis();
        JSONObject inner = new JSONObject();
        inner.put("service", active.service);
        inner.put("method", method);
        inner.put("path", path);
        inner.put("body", body == null ? "" : body);
        inner.put("nonce", TeipWire.opaqueId(16));
        inner.put("timestamp", timestamp);
        if (context != null) {
            java.util.Iterator<String> keys = context.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                inner.put(key, context.get(key));
            }
        }
        // The request AAD binds the session id, the outer nonce and the timestamp.
        byte[] nonce = TeipWire.randomBytes(crypto.aeadNonceLength());
        String nonceB64 = TeipWire.b64(nonce);
        byte[] ciphertext = crypto.encrypt(active.clientToServer, nonce,
                TeipWire.utf8(TeipWire.requestAad(active.service, active.sessionId,
                        nonceB64, timestamp)),
                inner.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] envelope = TeipWire.concat(nonce, ciphertext);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint + TeipWire.REQUEST_PATH))
                .timeout(requestTimeout)
                .header("Content-Type", "text/plain")
                .header(TeipWire.SECURE_HEADER, "1")
                .header(TeipWire.SESSION_HEADER, active.sessionId)
                .header(TeipWire.TIMESTAMP_HEADER, Long.toString(timestamp))
                .POST(HttpRequest.BodyPublishers.ofString(TeipWire.b64(envelope)));
        if (bearerToken != null && !bearerToken.isBlank()) {
            builder.header("Authorization", "Bearer " + bearerToken.trim());
        }
        HttpResponse<String> response = httpClient.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            TeipSecurityException failure = errorFrom(response);
            if (failure != null
                    && (TeipSecurityException.SECURITY_SESSION_EXPIRED.equals(failure.code())
                            || TeipSecurityException.SECURITY_UNKNOWN_SESSION
                                    .equals(failure.code()))) {
                throw new SessionExpiredException();
            }
            throw failure != null ? failure
                    : new TeipSecurityException(
                            TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                            "TEIP secure transport rejected the request: HTTP "
                                    + response.statusCode() + " " + response.body());
        }
        byte[] sealed;
        try {
            sealed = TeipWire.unb64(response.body());
        } catch (IllegalArgumentException e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DECRYPTION_FAILED,
                    "The TEIP secure response is not valid base64url");
        }
        String responseNonce = TeipWire.b64(TeipWire.envelopeNonce(crypto, sealed));
        byte[] plaintext;
        try {
            plaintext = TeipWire.open(crypto, active.serverToClient,
                    TeipWire.utf8(TeipWire.responseAad(active.service, active.sessionId,
                            nonceB64, responseNonce)), sealed);
        } catch (RuntimeException e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DECRYPTION_FAILED,
                    "The TEIP secure response failed authentication");
        }
        JSONObject outer = new JSONObject(
                new String(plaintext, java.nio.charset.StandardCharsets.UTF_8));
        return new SecureResponse(outer.optInt("status", 500),
                outer.optString("body", ""));
    }

    private Session ensureSession(String bearerToken) throws IOException,
            InterruptedException, TeipSecurityException {
        Session active = session;
        if (active != null && !active.isExpired(System.currentTimeMillis())) {
            return active;
        }
        synchronized (this) {
            active = session;
            if (active != null && !active.isExpired(System.currentTimeMillis())) {
                return active;
            }
            session = handshake(bearerToken);
            return session;
        }
    }

    public synchronized void invalidateSession() {
        session = null;
    }

    private Session handshake(String bearerToken) throws IOException, InterruptedException,
            TeipSecurityException {
        TeipIdentityStore.Material material;
        try {
            material = identity();
        } catch (TeipSecurityException e) {
            audit.event("HANDSHAKE_FAILED", component, "client identity unavailable");
            throw e;
        }
        var kem = crypto.generateKemKeyPair();
        var dh = crypto.generateKeyAgreementKeyPair();
        byte[] clientNonceBytes = TeipWire.randomBytes(32);
        String clientNonce = TeipWire.b64(clientNonceBytes);
        long timestamp = System.currentTimeMillis();
        String signingPublicKey = material.identity().signingPublicKey();
        String exchangePublicKey = material.identity().exchangePublicKey();
        String kemPublic = TeipWire.b64(kem.getPublic().getEncoded());
        String dhPublic = TeipWire.b64(dh.getPublic().getEncoded());
        byte[] transcript = TeipWire.utf8(TeipWire.handshakeRequestTranscript(
                service, material.identity().id(), material.identity().component(),
                signingPublicKey, exchangePublicKey, kemPublic, dhPublic, clientNonce,
                timestamp));
        String signature = TeipWire.b64(crypto.sign(material.signing().getPrivate(),
                transcript));

        JSONObject request = new JSONObject();
        request.put("protocol", TeipWire.PROTOCOL);
        request.put("version", TeipWire.VERSION);
        request.put("clientId", material.identity().id());
        request.put("component", material.identity().component());
        request.put("service", service);
        request.put("signingPublicKey", signingPublicKey);
        request.put("exchangePublicKey", exchangePublicKey);
        request.put("kemPublic", kemPublic);
        request.put("dhPublic", dhPublic);
        request.put("nonce", clientNonce);
        request.put("timestamp", timestamp);
        request.put("signature", signature);
        String token = enrollmentToken();
        if (token != null) {
            request.put("enrollmentToken", token);
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint + TeipWire.HANDSHAKE_PATH))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.toString()));
        if (bearerToken != null && !bearerToken.isBlank()) {
            builder.header("Authorization", "Bearer " + bearerToken.trim());
        }
        HttpResponse<String> response = httpClient.send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            TeipSecurityException failure = errorFrom(response);
            audit.event("HANDSHAKE_REJECTED", material.identity().id(),
                    "server rejected the handshake (HTTP " + response.statusCode() + ")");
            throw failure != null ? failure
                    : new TeipSecurityException(
                            TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                            "TEIP handshake failed: HTTP " + response.statusCode()
                                    + " " + response.body());
        }
        JSONObject answer;
        try {
            answer = new JSONObject(response.body());
        } catch (JSONException e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                    "The TEIP handshake response is not valid JSON");
        }
        if (!TeipWire.PROTOCOL.equals(answer.optString("protocol"))
                || !TeipWire.VERSION.equals(answer.optString("version"))) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The responder did not negotiate TEIP-SEC " + TeipWire.VERSION);
        }
        if (!service.equals(answer.optString("service", ""))) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The responder did not confirm the requested service context");
        }
        String negotiatedMode = answer.optString("mode", "");
        try {
            TeipSecurityMode serverMode = TeipSecurityMode.parse(negotiatedMode);
            if (serverMode.rank() < config.mode().rank()) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                        "The responder security mode " + serverMode.name()
                                + " is weaker than the required mode "
                                + config.mode().name());
            }
        } catch (IllegalArgumentException e) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The responder reported an unknown security mode");
        }
        TeipIdentity serverIdentity = TeipTrustStore.fromJson(
                answer.getJSONObject("serverIdentity"));
        if (!trustStore.hasRoot()) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "No installation root is pinned; provision the root public identity"
                            + " in " + config.identityHome() + "/trust");
        }
        TeipIdentity presentedRoot = answer.has("rootIdentity")
                ? TeipTrustStore.fromJson(answer.getJSONObject("rootIdentity")) : null;
        TeipIdentity presentedPrevious = answer.has("previousRoot")
                ? TeipTrustStore.fromJson(answer.getJSONObject("previousRoot")) : null;
        if (!trustStore.verifyResponder(serverIdentity, presentedRoot,
                presentedPrevious)) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "The responder identity is not issued by the pinned installation root"
                            + " (or by an authorized root rollover chain)");
        }
        if (!JdkPqcCryptoProvider.constantTimeEquals(serverIdentity.id(),
                answer.optString("serverId"))) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "The responder identity does not match the signed server id");
        }
        String sessionId = answer.optString("sessionId", "");
        String serverKemCiphertext = answer.optString("kemCiphertext", "");
        String serverDhPublic = answer.optString("dhPublic", "");
        String serverNonce = answer.optString("nonce", "");
        long expiresAt = answer.optLong("expiresAt", 0L);
        if (sessionId.isBlank() || serverKemCiphertext.isBlank()
                || serverDhPublic.isBlank() || serverNonce.isBlank()
                || expiresAt <= System.currentTimeMillis()) {
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                    "The TEIP handshake response is incomplete or already expired");
        }
        byte[] responseTranscript = TeipWire.utf8(
                TeipWire.handshakeResponseTranscript(service, material.identity().id(),
                        serverIdentity.id(), sessionId, clientNonce, kemPublic, dhPublic,
                        serverKemCiphertext, serverDhPublic, serverNonce, expiresAt));
        boolean verified = crypto.verify(
                crypto.decodeSigningPublicKey(
                        TeipWire.unb64(serverIdentity.signingPublicKey())),
                responseTranscript, TeipWire.unb64(answer.optString("signature", "")));
        if (!verified) {
            audit.event("HANDSHAKE_REJECTED", material.identity().id(),
                    "responder signature verification failed");
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_UNTRUSTED_SERVER,
                    "The TEIP responder signature is invalid");
        }
        byte[] kemSecret = crypto.decapsulate(kem.getPrivate(),
                TeipWire.unb64(serverKemCiphertext));
        byte[] dhSecret = crypto.agree(dh.getPrivate(),
                crypto.decodeExchangePublicKey(TeipWire.unb64(serverDhPublic)));
        byte[] salt = TeipWire.sessionSalt(service, clientNonceBytes,
                TeipWire.unb64(serverNonce), sessionId);
        byte[] inputKeyMaterial = TeipWire.concat(kemSecret, dhSecret);
        SecretKey c2s = crypto.aesKey(crypto.hkdf(inputKeyMaterial, salt,
                TeipWire.keyLabel(service, "c2s"), crypto.aeadKeyLength()));
        SecretKey s2c = crypto.aesKey(crypto.hkdf(inputKeyMaterial, salt,
                TeipWire.keyLabel(service, "s2c"), crypto.aeadKeyLength()));
        audit.event("HANDSHAKE_OK", material.identity().id(),
                "secure session established with " + serverIdentity.component());
        return new Session(sessionId, service, c2s, s2c, expiresAt);
    }

    /**
     * Parses a TEIP or TEIP-SEC error body into a typed exception. Returns null when the
     * body is not a recognised error envelope.
     */
    public static TeipSecurityException errorFrom(HttpResponse<String> response) {
        String body = response.body();
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JSONObject json = new JSONObject(body);
            String code = json.optString("code", "");
            String message = json.optString("message", "");
            if (code.isBlank()) {
                return null;
            }
            return new TeipSecurityException(code,
                    message.isBlank() ? code : message);
        } catch (JSONException e) {
            return null;
        }
    }

    @Override
    public void close() {
        session = null;
    }

    /** Internal signal to retry once with a fresh handshake. */
    private static final class SessionExpiredException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
