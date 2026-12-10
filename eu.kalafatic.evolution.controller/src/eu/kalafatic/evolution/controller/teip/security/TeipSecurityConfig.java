package eu.kalafatic.evolution.controller.teip.security;

import java.nio.file.Path;
import java.util.Map;

/**
 * Effective TEIP security configuration (TEIP-SEC 1.0).
 *
 * <p>Everything is automatic: no certificate, key or trust file is ever configured by hand.
 * The only operator-controlled inputs are the security mode (with the production default)
 * and, for remote nodes, an enrollment token. Both are optional; absence of an enrollment
 * token only disables remote zero-touch enrollment, it never disables protection.</p>
 *
 * <p>Configuration sources are read from system properties first and environment
 * variables second, so the same build can be used by the RCP application, the headless
 * server and the tests.</p>
 */
public final class TeipSecurityConfig {

    public static final String MODE_PROPERTY = "evo.teip.security.mode";
    public static final String MODE_ENV = "TEIP_SECURITY_MODE";
    public static final String IDENTITY_HOME_PROPERTY = "evo.teip.identity.home";
    public static final String IDENTITY_HOME_ENV = "TEIP_IDENTITY_HOME";
    public static final String ENROLLMENT_TOKEN_PROPERTY = "evo.teip.enrollment.token";
    public static final String ENROLLMENT_TOKEN_ENV = "TEIP_ENROLLMENT_TOKEN";
    public static final String BEARER_TOKEN_PROPERTY = "evo.teip.auth.token";
    public static final String BEARER_TOKEN_ENV = "TEIP_AUTH_TOKEN";
    public static final String COMPONENT_PROPERTY = "evo.teip.component";
    public static final String COMPONENT_ENV = "TEIP_COMPONENT";

    private final TeipSecurityMode mode;
    private final Path identityHome;
    private final String enrollmentToken;
    private final String bearerToken;
    private final String componentName;
    private final int sessionTtlSeconds;
    private final int rekeyAfterMessages;
    private final int maxClockSkewSeconds;
    private final long maxEnvelopeBytes;

    public TeipSecurityConfig(TeipSecurityMode mode, Path identityHome,
            String enrollmentToken, String bearerToken, String componentName) {
        this(mode, identityHome, enrollmentToken, bearerToken, componentName,
                mode.sessionTtlSeconds(), mode.rekeyAfterMessages(),
                mode.maxClockSkewSeconds(), 8L * 1024 * 1024);
    }

    public TeipSecurityConfig(TeipSecurityMode mode, Path identityHome,
            String enrollmentToken, String bearerToken, String componentName,
            int sessionTtlSeconds, int rekeyAfterMessages, int maxClockSkewSeconds,
            long maxEnvelopeBytes) {
        this.mode = mode == null ? TeipSecurityMode.STANDARD : mode;
        this.identityHome = identityHome != null ? identityHome
                : Path.of(System.getProperty("user.home"), ".evo", "teip");
        this.enrollmentToken = blankToNull(enrollmentToken);
        this.bearerToken = blankToNull(bearerToken);
        this.componentName = componentName == null || componentName.isBlank()
                ? "evo-server" : componentName.trim();
        this.sessionTtlSeconds = sessionTtlSeconds > 0 ? sessionTtlSeconds
                : this.mode.sessionTtlSeconds();
        this.rekeyAfterMessages = rekeyAfterMessages > 0 ? rekeyAfterMessages
                : this.mode.rekeyAfterMessages();
        this.maxClockSkewSeconds = maxClockSkewSeconds > 0 ? maxClockSkewSeconds
                : this.mode.maxClockSkewSeconds();
        this.maxEnvelopeBytes = maxEnvelopeBytes;
    }

    /** Reads the effective configuration from the documented properties/environment. */
    public static TeipSecurityConfig fromEnvironment() {
        Map<String, String> env = System.getenv();
        String modeRaw = firstNonBlank(System.getProperty(MODE_PROPERTY), env.get(MODE_ENV));
        TeipSecurityMode mode;
        try {
            mode = TeipSecurityMode.parse(modeRaw);
        } catch (IllegalArgumentException e) {
            // An invalid mode must never silently fall back to a weaker one.
            throw new IllegalStateException(e.getMessage(), e);
        }
        String homeRaw = firstNonBlank(System.getProperty(IDENTITY_HOME_PROPERTY),
                env.get(IDENTITY_HOME_ENV));
        Path home = homeRaw != null ? Path.of(homeRaw)
                : Path.of(System.getProperty("user.home"), ".evo", "teip");
        String enrollmentToken = firstNonBlank(
                System.getProperty(ENROLLMENT_TOKEN_PROPERTY),
                env.get(ENROLLMENT_TOKEN_ENV));
        String bearerToken = firstNonBlank(System.getProperty(BEARER_TOKEN_PROPERTY),
                env.get(BEARER_TOKEN_ENV));
        String component = firstNonBlank(System.getProperty(COMPONENT_PROPERTY),
                env.get(COMPONENT_ENV));
        return new TeipSecurityConfig(mode, home, enrollmentToken, bearerToken,
                component == null ? "evo-server" : component);
    }

    public TeipSecurityMode mode() {
        return mode;
    }

    public Path identityHome() {
        return identityHome;
    }

    public String enrollmentToken() {
        return enrollmentToken;
    }

    public String bearerToken() {
        return bearerToken;
    }

    public String componentName() {
        return componentName;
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

    public long maxEnvelopeBytes() {
        return maxEnvelopeBytes;
    }

    /** True when the configured mode forbids plaintext TEIP requests. */
    public boolean requiresSecureTransport() {
        return mode.requiresSecureTransport();
    }

    /** True when a bearer token is required in addition to the secure envelope. */
    public boolean bearerTokenRequired() {
        return mode.bearerTokenMandatory()
                || (bearerToken != null && !bearerToken.isBlank());
    }

    /** True when remote enrollment is possible in this installation. */
    public boolean remoteEnrollmentEnabled() {
        return enrollmentToken != null && !enrollmentToken.isBlank();
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
