package eu.kalafatic.evolution.controller.teip.security;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.SecretKey;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * TEIP-SEC 1.0 responder: automatic identities, hybrid PQC handshake, authenticated
 * encryption, replay protection, revocation and security status.
 *
 * <p>The responder is the single security authority for the TEIP endpoints; transport
 * handlers delegate every security decision to it. The protocol is an application-layer
 * envelope, so a proxy between peers cannot read or modify message contents.</p>
 */
public final class TeipSecureServer {

    private static volatile TeipSecureServer instance;
    private static volatile TeipSecurityConfig overriddenConfig;

    private final TeipSecurityConfig config;
    private final TeipCryptoProvider crypto;
    private final TeipIdentityStore identityStore;
    private final TeipTrustStore trustStore;
    private final TeipSecurityAudit audit;
    private final Map<String, TeipSecureSession> sessions = new ConcurrentHashMap<>();

    private volatile TeipIdentityStore.Material rootMaterial;
    private volatile TeipIdentityStore.Material serverMaterial;
    private volatile TeipIdentity serverDocument;
    private volatile boolean initialized;

    /** A verified, decrypted inner request. */
    public record OpenedRequest(String sessionId, String nonce, JSONObject request) {
    }

    /** A plaintext TEIP response ready to be sealed for the peer. */
    public record InnerResponse(int status, String body) {
    }

    private TeipSecureServer(TeipSecurityConfig config) {
        this.config = config;
        this.crypto = new JdkPqcCryptoProvider();
        this.identityStore = new TeipIdentityStore(config.identityHome(), crypto);
        this.audit = TeipSecurityAudit.at(config.identityHome());
        this.trustStore = new TeipTrustStore(config.identityHome(), crypto, config, audit);
    }

    /** Shared instance configured from the environment (production path). */
    public static TeipSecureServer instance() {
        TeipSecureServer current = instance;
        if (current == null) {
            synchronized (TeipSecureServer.class) {
                current = instance;
                if (current == null) {
                    current = new TeipSecureServer(overriddenConfig != null
                            ? overriddenConfig : TeipSecurityConfig.fromEnvironment());
                    instance = current;
                }
            }
        }
        return current;
    }

    /**
     * Creates an independent responder for a distinct component identity (for example the
     * MCP listener) without changing the shared instance.
     */
    public static TeipSecureServer create(TeipSecurityConfig config) {
        return new TeipSecureServer(config);
    }

    /**
     * Replaces the shared instance. Intended for tests and for an explicit application
     * restart; production code uses {@link #instance()}.
     */
    public static synchronized TeipSecureServer configure(TeipSecurityConfig config) {
        overriddenConfig = config;
        instance = null;
        return instance();
    }

    public TeipSecurityConfig config() {
        return config;
    }

    public TeipCryptoProvider crypto() {
        return crypto;
    }

    public TeipTrustStore trustStore() {
        return trustStore;
    }

    public TeipSecurityAudit audit() {
        return audit;
    }

    private void ensureInitialized() throws TeipSecurityException {
        if (initialized) {
            return;
        }
        synchronized (this) {
            if (initialized) {
                return;
            }
            TeipIdentityStore.Material root = identityStore.loadOrCreateNoRotate(
                    TeipTrustStore.ROOT_ID);
            if (root.identity().isExpired(System.currentTimeMillis())) {
                // Root expiry rotation must be authorized by the previous root key, so the
                // old material is kept in memory while the new root is generated.
                TeipIdentityStore.Material expiredRoot = root;
                TeipIdentityStore.Material freshRoot = identityStore.rotate(
                        TeipTrustStore.ROOT_ID);
                trustStore.ensureInstallationRoot(expiredRoot);
                trustStore.rotateRoot(freshRoot, expiredRoot,
                        "automatic expiry rotation");
                root = freshRoot;
                audit.event("ROOT_ROTATED", freshRoot.identity().id(),
                        "automatic expiry rotation");
            } else {
                trustStore.ensureInstallationRoot(root);
            }
            // Establish the local zero-touch enrollment authority (0600) on first use.
            trustStore.localEnrollmentToken();
            TeipIdentityStore.Material server = identityStore.loadOrCreate(
                    config.componentName());
            TeipIdentity document = trustStore.ensureLocalTrusted(server, root);
            this.rootMaterial = root;
            this.serverMaterial = server;
            this.serverDocument = document;
            this.initialized = true;
            audit.event("IDENTITY_READY", document.id(),
                    "component '" + document.component() + "' ready (serial "
                            + document.serial() + ")");
        }
    }

    public String serverId() throws TeipSecurityException {
        ensureInitialized();
        return serverDocument.id();
    }

    // ------------------------------------------------------------------
    // Handshake
    // ------------------------------------------------------------------

    public String handleHandshake(String body) throws TeipSecurityException {
        ensureInitialized();
        pruneExpiredSessions();
        JSONObject request;
        try {
            request = new JSONObject(body == null ? "{}" : body);
        } catch (JSONException e) {
            throw invalid("The handshake body is not valid JSON");
        }
        if (!TeipWire.PROTOCOL.equals(request.optString("protocol"))
                || !TeipWire.VERSION.equals(request.optString("version"))) {
            throw invalid("Unsupported handshake protocol/version");
        }
        String clientId = request.optString("clientId", "");
        String component = request.optString("component", "");
        String service = request.optString("service", TeipWire.SERVICE_TEIP);
        if (!TeipWire.validId(clientId) || !TeipWire.validId(component)) {
            throw invalid("Invalid client identity in the handshake");
        }
        if (!TeipWire.validService(service)) {
            throw invalid("Invalid service/context binding in the handshake");
        }
        String signingPublicKey = required(request, "signingPublicKey");
        String exchangePublicKey = required(request, "exchangePublicKey");
        String kemPublicKey = required(request, "kemPublic");
        String dhPublicKey = required(request, "dhPublic");
        String clientNonce = required(request, "nonce");
        long timestamp = request.optLong("timestamp", 0L);
        String signature = required(request, "signature");

        long now = System.currentTimeMillis();
        enforceClockSkew(timestamp, now, "handshake");

        TeipIdentity candidate = new TeipIdentity(clientId, component,
                signingPublicKey, exchangePublicKey, 0L, now, 0L, Long.MAX_VALUE,
                "teip-node", "", "");
        TeipTrustStore.TrustedNode trusted = trustStore.find(clientId);
        if (trusted == null) {
            // The peer may have just been enrolled by another component of the same
            // installation (local trust bootstrap); re-read the persisted state once
            // before deciding that the peer is unknown.
            trustStore.reload();
            trusted = trustStore.find(clientId);
        }
        if (trusted == null) {
            // Remote enrollment: token-gated, never automatic for unknown peers.
            audit.event("HANDSHAKE_ENROLLMENT", clientId,
                    "peer is not trusted; evaluating enrollment");
            trustStore.enroll(candidate, request.optString("enrollmentToken", ""),
                    rootMaterial);
            trusted = trustStore.find(clientId);
            if (trusted == null) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_UNTRUSTED_PEER,
                        "Peer '" + clientId + "' is not trusted");
            }
        }
        TeipIdentity peerIdentity = trusted.identity();
        if (trustStore.isRevoked(clientId)) {
            audit.event("HANDSHAKE_REJECTED", clientId, "revoked identity");
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_IDENTITY_REVOKED,
                    "Peer '" + clientId + "' has been revoked");
        }
        if (!peerIdentity.isValidAt(now)) {
            audit.event("HANDSHAKE_REJECTED", clientId, "expired identity");
            throw new TeipSecurityException(TeipSecurityException.SECURITY_UNTRUSTED_PEER,
                    "Peer identity '" + clientId + "' is expired or not yet valid");
        }
        if (!JdkPqcCryptoProvider.constantTimeEquals(peerIdentity.signingPublicKey(),
                signingPublicKey)
                || !JdkPqcCryptoProvider.constantTimeEquals(
                        peerIdentity.exchangePublicKey(), exchangePublicKey)) {
            audit.event("HANDSHAKE_REJECTED", clientId,
                    "presented key differs from the enrolled key");
            throw new TeipSecurityException(TeipSecurityException.SECURITY_UNTRUSTED_PEER,
                    "Peer '" + clientId + "' presented a key that is not the enrolled key");
        }
        byte[] requestTranscript = TeipWire.utf8(
                TeipWire.handshakeRequestTranscript(service, clientId, component,
                        signingPublicKey, exchangePublicKey, kemPublicKey, dhPublicKey,
                        clientNonce, timestamp));
        boolean signatureValid;
        try {
            PublicKey signingKey = crypto.decodeSigningPublicKey(
                    TeipWire.unb64(signingPublicKey));
            signatureValid = crypto.verify(signingKey, requestTranscript,
                    TeipWire.unb64(signature));
        } catch (RuntimeException e) {
            throw invalid("The handshake identity keys are malformed");
        }
        if (!signatureValid) {
            audit.event("HANDSHAKE_REJECTED", clientId, "signature verification failed");
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_INVALID_HANDSHAKE,
                    "The handshake signature is invalid");
        }

        // Hybrid key exchange: ML-KEM-768 (encapsulation to the client's ephemeral key)
        // and X25519. Both contribute to the session key.
        java.security.KeyPair serverDh;
        TeipCryptoProvider.Encapsulation encapsulated;
        byte[] dhSecret;
        byte[] serverNonceBytes = TeipWire.randomBytes(32);
        String serverNonce = TeipWire.b64(serverNonceBytes);
        String sessionId = TeipWire.opaqueId(24);
        long expiresAt = now + config.sessionTtlSeconds() * 1000L;
        SecretKey c2s;
        SecretKey s2c;
        try {
            serverDh = crypto.generateKeyAgreementKeyPair();
            encapsulated = crypto.encapsulate(crypto.decodeKemPublicKey(
                    TeipWire.unb64(kemPublicKey)));
            dhSecret = crypto.agree(serverDh.getPrivate(),
                    crypto.decodeExchangePublicKey(TeipWire.unb64(dhPublicKey)));
            byte[] salt = TeipWire.sessionSalt(service,
                    TeipWire.unb64(clientNonce), serverNonceBytes, sessionId);
            byte[] inputKeyMaterial = TeipWire.concat(encapsulated.secret(), dhSecret);
            c2s = crypto.aesKey(crypto.hkdf(inputKeyMaterial, salt,
                    TeipWire.keyLabel(service, "c2s"), crypto.aeadKeyLength()));
            s2c = crypto.aesKey(crypto.hkdf(inputKeyMaterial, salt,
                    TeipWire.keyLabel(service, "s2c"), crypto.aeadKeyLength()));
        } catch (RuntimeException e) {
            audit.event("HANDSHAKE_REJECTED", clientId,
                    "key exchange material is malformed");
            throw invalid("The handshake key exchange material is malformed");
        }

        String serverKemCiphertext = TeipWire.b64(encapsulated.ciphertext());
        String serverDhPublic = TeipWire.b64(serverDh.getPublic().getEncoded());
        byte[] responseTranscript = TeipWire.utf8(
                TeipWire.handshakeResponseTranscript(service, clientId,
                        serverDocument.id(), sessionId, clientNonce, kemPublicKey,
                        dhPublicKey, serverKemCiphertext, serverDhPublic, serverNonce,
                        expiresAt));
        byte[] responseSignature = crypto.sign(serverMaterial.signing().getPrivate(),
                responseTranscript);

        JSONObject response = new JSONObject();
        response.put("protocol", TeipWire.PROTOCOL);
        response.put("version", TeipWire.VERSION);
        response.put("service", service);
        response.put("sessionId", sessionId);
        response.put("serverId", serverDocument.id());
        response.put("serverComponent", serverDocument.component());
        response.put("kemCiphertext", serverKemCiphertext);
        response.put("dhPublic", serverDhPublic);
        response.put("nonce", serverNonce);
        response.put("timestamp", now);
        response.put("expiresAt", expiresAt);
        response.put("signature", TeipWire.b64(responseSignature));
        response.put("serverIdentity", TeipTrustStore.toJson(serverDocument));
        response.put("clientIdentity", TeipTrustStore.toJson(peerIdentity));
        if (trustStore.rootIdentity() != null) {
            response.put("rootIdentity", TeipTrustStore.toJson(
                    trustStore.rootIdentity()));
        }
        if (trustStore.previousRootIdentity() != null) {
            response.put("previousRoot", TeipTrustStore.toJson(
                    trustStore.previousRootIdentity()));
        }
        JSONObject algorithms = new JSONObject();
        algorithms.put("kem", crypto.kemAlgorithm());
        algorithms.put("keyAgreement", crypto.keyAgreementAlgorithm());
        algorithms.put("signature", crypto.signatureAlgorithm());
        algorithms.put("aead", crypto.aeadAlgorithm());
        algorithms.put("kdf", crypto.kdfAlgorithm());
        response.put("algorithms", algorithms);
        response.put("mode", config.mode().name());

        sessions.put(sessionId, new TeipSecureSession(sessionId, clientId, service,
                config.mode(), c2s, s2c, now, expiresAt));
        audit.event("HANDSHAKE_OK", clientId,
                "service=" + service + " session established with "
                        + crypto.kemAlgorithm() + " + "
                        + crypto.keyAgreementAlgorithm());
        return response.toString();
    }

    // ------------------------------------------------------------------
    // Secure request / response
    // ------------------------------------------------------------------

    public OpenedRequest openRequest(String sessionId, String timestampHeader, String body,
            String authorization) throws TeipSecurityException {
        ensureInitialized();
        if (sessionId == null || sessionId.isBlank()) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_UNKNOWN_SESSION,
                    "Missing TEIP secure session header");
        }
        TeipSecureSession session = sessions.get(sessionId);
        long now = System.currentTimeMillis();
        if (session == null) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_UNKNOWN_SESSION,
                    "Unknown TEIP secure session; establish a new handshake");
        }
        if (config.mode() == TeipSecurityMode.HIGH_SECURITY) {
            // High-security mode re-reads revocation state on every request.
            trustStore.reload();
        }
        if (session.isExpired(now)) {
            sessions.remove(sessionId);
            audit.event("SESSION_EXPIRED", session.peerId(), "session expired");
            throw new TeipSecurityException(TeipSecurityException.SECURITY_SESSION_EXPIRED,
                    "The TEIP secure session has expired; establish a new handshake");
        }
        if (session.messageCount() >= config.rekeyAfterMessages()) {
            sessions.remove(sessionId);
            audit.event("SESSION_EXPIRED", session.peerId(),
                    "session reached its rekey threshold");
            throw new TeipSecurityException(TeipSecurityException.SECURITY_SESSION_EXPIRED,
                    "The TEIP secure session requires rekeying; establish a new handshake");
        }
        if (trustStore.isRevoked(session.peerId())) {
            sessions.remove(sessionId);
            audit.event("SESSION_REVOKED", session.peerId(),
                    "session rejected because the peer was revoked");
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_IDENTITY_REVOKED,
                    "The peer identity has been revoked");
        }
        if (config.bearerTokenRequired()) {
            if (config.bearerToken() == null) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_AUTHENTICATION_FAILED,
                        "High-security mode requires a configured TEIP bearer token");
            }
            String expected = "Bearer " + config.bearerToken();
            if (authorization == null
                    || !JdkPqcCryptoProvider.constantTimeEquals(authorization, expected)) {
                audit.event("AUTHENTICATION_REJECTED", session.peerId(),
                        "missing or invalid bearer token on a secure request");
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_AUTHENTICATION_FAILED,
                        "Invalid or missing Bearer authorization token");
            }
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader == null ? "" : timestampHeader.trim());
        } catch (NumberFormatException e) {
            throw invalid("Missing or invalid TEIP request timestamp");
        }
        enforceClockSkew(timestamp, now, "request");

        byte[] envelope;
        try {
            envelope = TeipWire.unb64(body);
        } catch (IllegalArgumentException e) {
            throw invalid("The TEIP secure envelope is not valid base64url");
        }
        if (envelope.length == 0 || envelope.length > config.maxEnvelopeBytes()) {
            throw invalid("The TEIP secure envelope has an invalid size");
        }
        String nonce = TeipWire.b64(TeipWire.envelopeNonce(crypto, envelope));
        byte[] plaintext;
        try {
            plaintext = TeipWire.open(crypto, session.clientToServerKey(),
                    TeipWire.utf8(TeipWire.requestAad(session.service(), sessionId,
                            nonce, timestamp)), envelope);
        } catch (RuntimeException e) {
            audit.event("DECRYPTION_REJECTED", session.peerId(),
                    "request envelope failed authentication");
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DECRYPTION_FAILED,
                    "The TEIP secure request could not be authenticated");
        }
        if (!session.rememberNonce(nonce, config.sessionTtlSeconds() * 1000L)) {
            audit.event("REPLAY_DETECTED", session.peerId(),
                    "duplicate request nonce rejected");
            throw new TeipSecurityException(TeipSecurityException.SECURITY_REPLAY,
                    "The TEIP secure request was already processed (replay)");
        }
        session.touch();
        JSONObject inner;
        try {
            inner = new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw invalid("The decrypted TEIP request is not valid JSON");
        }
        String innerService = inner.optString("service", session.service());
        if (!session.service().equals(innerService)) {
            audit.event("SERVICE_BINDING_REJECTED", session.peerId(),
                    "request service '" + innerService + "' does not match session '"
                            + session.service() + "'");
            throw new TeipSecurityException(
                    TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                    "The request service/context does not match the established session");
        }
        long innerTimestamp = inner.optLong("timestamp", timestamp);
        enforceClockSkew(innerTimestamp, now, "inner request");
        return new OpenedRequest(sessionId, nonce, inner);
    }

    public String sealResponse(String sessionId, String requestNonce, int status, String body)
            throws TeipSecurityException {
        TeipSecureSession session = sessions.get(sessionId);
        if (session == null) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_UNKNOWN_SESSION,
                    "The TEIP secure session is no longer available");
        }
        JSONObject envelopeJson = new JSONObject();
        envelopeJson.put("status", status);
        envelopeJson.put("body", body == null ? "" : body);
        byte[] nonce = TeipWire.randomBytes(crypto.aeadNonceLength());
        String nonceB64 = TeipWire.b64(nonce);
        byte[] ciphertext = crypto.encrypt(session.serverToClientKey(), nonce,
                TeipWire.utf8(TeipWire.responseAad(session.service(), sessionId,
                        requestNonce, nonceB64)),
                envelopeJson.toString().getBytes(StandardCharsets.UTF_8));
        return TeipWire.b64(TeipWire.concat(nonce, ciphertext));
    }

    // ------------------------------------------------------------------
    // Administration / status
    // ------------------------------------------------------------------

    /** Issues a short-lived, scoped, single-use enrollment token (never logged). */
    public String issueEnrollmentToken(int ttlSeconds, String scope) {
        return trustStore.issueEnrollmentToken(ttlSeconds, scope);
    }

    public boolean revoke(String nodeId, String reason) {
        boolean changed = trustStore.revoke(nodeId, reason);
        if (changed) {
            List<String> removed = new ArrayList<>();
            for (TeipSecureSession session : sessions.values()) {
                if (nodeId != null && nodeId.equals(session.peerId())) {
                    sessions.remove(session.sessionId());
                    removed.add(session.sessionId());
                }
            }
            audit.event("SESSIONS_DROPPED", nodeId,
                    removed.size() + " active session(s) dropped after revocation");
        }
        return changed;
    }

    public int activeSessionCount() {
        pruneExpiredSessions();
        return sessions.size();
    }

    /** True when the session belongs to a locally trusted component (same installation). */
    public boolean isLocalPeer(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        TeipSecureSession session = sessions.get(sessionId);
        if (session == null) {
            return false;
        }
        TeipTrustStore.TrustedNode node = trustStore.find(session.peerId());
        return node != null && TeipTrustStore.TRUST_LOCAL.equals(node.trustLevel());
    }

    public JSONObject status() throws TeipSecurityException {
        ensureInitialized();
        pruneExpiredSessions();
        JSONObject status = new JSONObject();
        status.put("protocol", TeipWire.PROTOCOL);
        status.put("version", TeipWire.VERSION);
        status.put("mode", config.mode().name());
        status.put("secureTransportRequired", config.requiresSecureTransport());
        status.put("protocolVersion", TeipWire.VERSION);
        status.put("algorithmSuite", TeipWire.ALGORITHM_SUITE);
        status.put("protection", "ACTIVE");
        JSONObject identity = new JSONObject();
        identity.put("id", serverDocument.id());
        identity.put("component", serverDocument.component());
        identity.put("fingerprint", serverDocument.fingerprint());
        identity.put("serial", serverDocument.serial());
        identity.put("notAfter", serverDocument.notAfter());
        identity.put("rootFingerprint", trustStore.rootIdentity() == null ? ""
                : trustStore.rootIdentity().fingerprint());
        identity.put("previousRootFingerprint",
                trustStore.previousRootIdentity() == null ? ""
                        : trustStore.previousRootIdentity().fingerprint());
        status.put("identity", identity);
        JSONObject algorithms = new JSONObject();
        algorithms.put("kem", crypto.kemAlgorithm());
        algorithms.put("keyAgreement", crypto.keyAgreementAlgorithm());
        algorithms.put("signature", crypto.signatureAlgorithm());
        algorithms.put("aead", crypto.aeadAlgorithm());
        algorithms.put("kdf", crypto.kdfAlgorithm());
        algorithms.put("provider", crypto.name());
        status.put("algorithms", algorithms);
        status.put("trustedNodes", trustStore.trustedNodeCount());
        JSONArray peers = new JSONArray();
        for (TeipTrustStore.TrustedNode node : trustStore.trustedNodes()) {
            JSONObject peer = new JSONObject();
            peer.put("id", node.identity().id());
            peer.put("component", node.identity().component());
            peer.put("trust", node.trustLevel());
            peer.put("notAfter", node.identity().notAfter());
            peers.put(peer);
        }
        status.put("peers", peers);
        status.put("activeSessions", sessions.size());
        JSONArray sessionArray = new JSONArray();
        for (TeipSecureSession session : sessions.values()) {
            JSONObject item = new JSONObject();
            item.put("id", session.sessionId());
            item.put("peerId", session.peerId());
            item.put("service", session.service());
            item.put("createdAt", session.createdAt());
            item.put("expiresAt", session.expiresAt());
            item.put("messages", session.messageCount());
            sessionArray.put(item);
        }
        status.put("sessions", sessionArray);
        status.put("enrollment", config.remoteEnrollmentEnabled() ? "ENABLED" : "DISABLED");
        status.put("enrollmentTokens", trustStore.activeEnrollmentTokenCount());
        status.put("incidents", audit.incidentCount());
        JSONArray revoked = new JSONArray();
        for (TeipTrustStore.Revocation entry : trustStore.revocations()) {
            JSONObject item = new JSONObject();
            item.put("nodeId", entry.nodeId());
            item.put("reason", entry.reason());
            item.put("at", entry.at());
            revoked.put(item);
        }
        status.put("revoked", revoked);
        JSONArray events = new JSONArray();
        for (JSONObject event : audit.recentEvents(10)) {
            events.put(event);
        }
        status.put("recentEvents", events);
        status.put("identityHome", config.identityHome().toString());
        return status;
    }

    /** Builds the canonical rejection envelope for a plaintext request in a secure mode. */
    public JSONObject downgradeRejection(String detail) {
        JSONObject error = new JSONObject();
        error.put("protocol", TeipWire.PROTOCOL);
        error.put("code", TeipSecurityException.SECURITY_REQUIRED);
        error.put("message", "TEIP security mode " + config.mode().name()
                + " requires the TEIP-SEC secure envelope. Plaintext requests are refused."
                + " Update the peer to a TEIP-SEC capable client or, only for migration,"
                + " set " + TeipSecurityConfig.MODE_PROPERTY + "=development explicitly.");
        if (detail != null && !detail.isBlank()) {
            error.put("detail", detail);
        }
        return error;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void pruneExpiredSessions() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(entry -> entry.getValue().isExpired(now));
    }

    private void enforceClockSkew(long timestamp, long now, String context)
            throws TeipSecurityException {
        long skew = Math.abs(now - timestamp);
        if (timestamp <= 0 || skew > config.maxClockSkewSeconds() * 1000L) {
            audit.event("CLOCK_SKEW_REJECTED", context,
                    "timestamp outside the allowed " + config.maxClockSkewSeconds() + "s window");
            throw new TeipSecurityException(TeipSecurityException.SECURITY_CLOCK_SKEW,
                    "The " + context + " timestamp is outside the allowed clock skew window");
        }
    }

    private static String required(JSONObject json, String field)
            throws TeipSecurityException {
        String value = json.optString(field, "");
        if (value.isBlank()) {
            throw invalid("Missing handshake field '" + field + "'");
        }
        return value;
    }

    private static TeipSecurityException invalid(String message) {
        return new TeipSecurityException(
                TeipSecurityException.SECURITY_INVALID_HANDSHAKE, message);
    }
}
