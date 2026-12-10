package eu.kalafatic.evolution.controller.teip.security;

/**
 * A security failure with a stable wire code. Codes are part of the TEIP-SEC error model
 * and are surfaced unchanged to clients so that an operator can diagnose the exact cause
 * without weakening protection.
 */
public class TeipSecurityException extends Exception {

    private static final long serialVersionUID = 1L;

    public static final String SECURITY_REQUIRED = "SECURITY_REQUIRED";
    public static final String SECURITY_INVALID_HANDSHAKE = "SECURITY_INVALID_HANDSHAKE";
    public static final String SECURITY_UNTRUSTED_PEER = "SECURITY_UNTRUSTED_PEER";
    public static final String SECURITY_IDENTITY_REVOKED = "SECURITY_IDENTITY_REVOKED";
    public static final String SECURITY_UNKNOWN_SESSION = "SECURITY_UNKNOWN_SESSION";
    public static final String SECURITY_SESSION_EXPIRED = "SECURITY_SESSION_EXPIRED";
    public static final String SECURITY_REPLAY = "SECURITY_REPLAY";
    public static final String SECURITY_CLOCK_SKEW = "SECURITY_CLOCK_SKEW";
    public static final String SECURITY_DECRYPTION_FAILED = "SECURITY_DECRYPTION_FAILED";
    public static final String SECURITY_AUTHENTICATION_FAILED = "SECURITY_AUTHENTICATION_FAILED";
    public static final String SECURITY_ENROLLMENT_DENIED = "SECURITY_ENROLLMENT_DENIED";
    public static final String SECURITY_DOWNGRADE_DENIED = "SECURITY_DOWNGRADE_DENIED";
    public static final String SECURITY_UNTRUSTED_SERVER = "SECURITY_UNTRUSTED_SERVER";
    public static final String SECURITY_IDENTITY_ERROR = "SECURITY_IDENTITY_ERROR";

    private final String code;

    public TeipSecurityException(String code, String message) {
        super(message);
        this.code = code;
    }

    public TeipSecurityException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
