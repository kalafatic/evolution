package eu.kalafatic.evolution.controller.teip.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Canonical TEIP-SEC 1.0 wire definitions shared by the responder and the initiator.
 *
 * <p>The secure layer is a small application-layer protocol carried over the existing TEIP
 * HTTP endpoints. Because message contents are encrypted at the TEIP endpoints themselves,
 * any proxy between them (reverse proxy, tunnel, load balancer) sees only ciphertext; this
 * is genuine end-to-end protection between TEIP peers, not transport-only protection.
 * Intermediaries that terminate a TEIP endpoint are, by definition, recipients and are
 * documented separately.</p>
 */
public final class TeipWire {

    public static final String PROTOCOL = "TEIP-SEC";
    public static final String VERSION = "1.1";
    public static final String HANDSHAKE_PATH = "/teip/v1/secure/handshake";
    public static final String REQUEST_PATH = "/teip/v1/secure/request";
    public static final String SECURITY_PATH = "/teip/v1/security";

    /** Service/context binding: a session is valid for exactly one protected service. */
    public static final String SERVICE_TEIP = "teip";
    public static final String SERVICE_MCP = "mcp";

    /**
     * The fixed cryptographic suite is bound into every transcript and key
     * derivation. Changing any algorithm therefore changes both peers' keys and
     * invalidates the handshake instead of silently negotiating a weaker suite.
     */
    public static final String ALGORITHM_SUITE =
            "ML-KEM-768|X25519|ML-DSA-65|AES-256-GCM|HKDF-SHA-384";

    public static final String SESSION_HEADER = "teip-session";
    public static final String TIMESTAMP_HEADER = "teip-timestamp";
    public static final String SECURE_HEADER = "teip-secure";
    public static final String RESPONSE_NONCE_HEADER = "teip-response-nonce";

    /** Default lifetime of a signed identity (365 days); rotated automatically before expiry. */
    public static final long IDENTITY_LIFETIME_MILLIS = 365L * 24 * 60 * 60 * 1000;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER =
            Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    private TeipWire() {
    }

    public static String b64(byte[] value) {
        return value == null ? "" : URL_ENCODER.encodeToString(value);
    }

    public static byte[] unb64(String value) {
        if (value == null || value.isBlank()) {
            return new byte[0];
        }
        return URL_DECODER.decode(value.trim());
    }

    public static byte[] utf8(String value) {
        return value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
    }

    public static String opaqueId(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return b64(buffer);
    }

    public static byte[] randomBytes(int length) {
        byte[] buffer = new byte[length];
        RANDOM.nextBytes(buffer);
        return buffer;
    }

    public static byte[] sha384(byte[]... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-384");
            for (byte[] part : parts) {
                if (part != null) {
                    digest.update(part);
                }
            }
            return digest.digest();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-384 is unavailable: " + e.getMessage(), e);
        }
    }

    public static byte[] concat(byte[]... parts) {
        int total = 0;
        for (byte[] part : parts) {
            total += part == null ? 0 : part.length;
        }
        byte[] result = new byte[total];
        int offset = 0;
        for (byte[] part : parts) {
            if (part != null) {
                System.arraycopy(part, 0, result, offset, part.length);
                offset += part.length;
            }
        }
        return result;
    }

    /** Canonical, unambiguous transcript line. Newlines are forbidden inside values. */
    public static String canonical(String... lines) {
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            if (line != null && line.indexOf('\n') >= 0) {
                throw new IllegalArgumentException("Canonical value must not contain a newline");
            }
            builder.append(line == null ? "" : line).append('\n');
        }
        return builder.toString();
    }

    /** Validates a peer/component identifier accepted by the protocol. */
    public static boolean validId(String value) {
        return value != null && value.matches("[A-Za-z0-9._:-]{1,128}");
    }

    public static boolean validService(String service) {
        return service != null && service.matches("[a-z0-9:_-]{1,32}");
    }

    public static String requestAad(String service, String sessionId, String nonceB64,
            long timestamp) {
        return canonical("TEIP-SEC/1.1", "request", service, sessionId, nonceB64,
                Long.toString(timestamp));
    }

    public static String responseAad(String service, String sessionId,
            String requestNonceB64, String responseNonceB64) {
        return canonical("TEIP-SEC/1.1", "response", service, sessionId,
                requestNonceB64, responseNonceB64);
    }

    /** Canonical handshake request transcript (v1.1). */
    public static String handshakeRequestTranscript(String service, String clientId,
            String component, String signingPublicKey, String exchangePublicKey,
            String kemPublic, String dhPublic, String clientNonce, long timestamp) {
        return canonical("TEIP-SEC/1.1", "handshake-request", service, clientId,
                component, signingPublicKey, exchangePublicKey, kemPublic, dhPublic,
                clientNonce, Long.toString(timestamp), ALGORITHM_SUITE);
    }

    /** Canonical handshake response transcript (v1.1). */
    public static String handshakeResponseTranscript(String service, String clientId,
            String serverId, String sessionId, String clientNonce, String kemPublic,
            String dhPublic, String serverKemCiphertext, String serverDhPublic,
            String serverNonce, long expiresAt) {
        return canonical("TEIP-SEC/1.1", "handshake-response", service, clientId,
                serverId, sessionId, clientNonce, kemPublic, dhPublic,
                serverKemCiphertext, serverDhPublic, serverNonce,
                Long.toString(expiresAt), ALGORITHM_SUITE);
    }

    /** Directional session-key label bound to the version and the service. */
    public static String keyLabel(String service, String direction) {
        return "TEIP-SEC/1.1 " + service + " " + direction + " key";
    }

    /** Session salt binding both nonces, the session id, the service and the suite. */
    public static byte[] sessionSalt(String service, byte[] clientNonce,
            byte[] serverNonce, String sessionId) {
        return sha384(utf8("TEIP-SEC/1.1 salt"), utf8(service), clientNonce,
                serverNonce, utf8(sessionId), utf8(ALGORITHM_SUITE));
    }

    /** Envelope body: 12-byte GCM nonce followed by the authenticated ciphertext. */
    public static byte[] seal(TeipCryptoProvider crypto, javax.crypto.SecretKey key,
            byte[] aad, byte[] plaintext) {
        byte[] nonce = randomBytes(crypto.aeadNonceLength());
        byte[] ciphertext = crypto.encrypt(key, nonce, aad, plaintext);
        return concat(nonce, ciphertext);
    }

    public static byte[] open(TeipCryptoProvider crypto, javax.crypto.SecretKey key,
            byte[] aad, byte[] envelope) {
        int nonceLength = crypto.aeadNonceLength();
        if (envelope == null || envelope.length <= nonceLength) {
            throw new IllegalArgumentException("TEIP envelope is too short");
        }
        byte[] nonce = new byte[nonceLength];
        System.arraycopy(envelope, 0, nonce, 0, nonceLength);
        byte[] ciphertext = new byte[envelope.length - nonceLength];
        System.arraycopy(envelope, nonceLength, ciphertext, 0, ciphertext.length);
        return crypto.decrypt(key, nonce, aad, ciphertext);
    }

    /** Extracts the GCM nonce (first bytes) of an envelope, for the response AAD. */
    public static byte[] envelopeNonce(TeipCryptoProvider crypto, byte[] envelope) {
        int nonceLength = crypto.aeadNonceLength();
        if (envelope == null || envelope.length <= nonceLength) {
            throw new IllegalArgumentException("TEIP envelope is too short");
        }
        byte[] nonce = new byte[nonceLength];
        System.arraycopy(envelope, 0, nonce, 0, nonceLength);
        return nonce;
    }
}
