package eu.kalafatic.evolution.controller.teip.security;

import java.util.Locale;

/**
 * TEIP security modes (TEIP-SEC 1.0 §9).
 *
 * <p>Modes are ordered by strength. Nothing ever downgrades a mode silently: a mode is
 * only taken from explicit configuration, and a request that does not satisfy the active
 * mode is rejected.</p>
 */
public enum TeipSecurityMode {

    /**
     * Automatic encryption and automatic identity management remain available, but an
     * authenticated plaintext request carrying the bearer token is still accepted. This
     * exists only for migration and local development and is never enabled silently.
     */
    DEVELOPMENT(1, 900, 2000, 300, false),

    /** Default production mode: hybrid PQC handshake and authenticated encryption are mandatory. */
    STANDARD(2, 300, 1000, 120, false),

    /** Stricter lifetimes, stricter enrollment, mandatory bearer token and extended auditing. */
    HIGH_SECURITY(3, 60, 100, 30, true);

    private final int rank;
    private final int sessionTtlSeconds;
    private final int rekeyAfterMessages;
    private final int maxClockSkewSeconds;
    private final boolean bearerTokenMandatory;

    TeipSecurityMode(int rank, int sessionTtlSeconds, int rekeyAfterMessages,
            int maxClockSkewSeconds, boolean bearerTokenMandatory) {
        this.rank = rank;
        this.sessionTtlSeconds = sessionTtlSeconds;
        this.rekeyAfterMessages = rekeyAfterMessages;
        this.maxClockSkewSeconds = maxClockSkewSeconds;
        this.bearerTokenMandatory = bearerTokenMandatory;
    }

    public int rank() {
        return rank;
    }

    public int sessionTtlSeconds() {
        return sessionTtlSeconds;
    }

    public int rekeyAfterMessages() {
        return rekeyAfterMessages;
    }

    public int maxClockSkewSeconds() {
        return maxClockSkewSeconds;
    }

    public boolean bearerTokenMandatory() {
        return bearerTokenMandatory;
    }

    /** True when every request must use the TEIP-SEC envelope. */
    public boolean requiresSecureTransport() {
        return this != DEVELOPMENT;
    }

    /** True when an authenticated plaintext request is still accepted (explicit opt-out). */
    public boolean allowsAuthenticatedPlaintext() {
        return this == DEVELOPMENT;
    }

    public static TeipSecurityMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return STANDARD;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        switch (normalized) {
            case "DEV":
            case "DEVELOPMENT":
                return DEVELOPMENT;
            case "STANDARD":
            case "PRODUCTION":
                return STANDARD;
            case "HIGH":
            case "HIGH_SECURITY":
            case "HIGHSECURITY":
                return HIGH_SECURITY;
            default:
                throw new IllegalArgumentException(
                        "Unknown TEIP security mode '" + raw
                                + "' (expected development, standard or high-security)");
        }
    }
}
