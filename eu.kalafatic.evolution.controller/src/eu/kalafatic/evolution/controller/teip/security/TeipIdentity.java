package eu.kalafatic.evolution.controller.teip.security;

/**
 * Public description of a TEIP cryptographic identity. It contains only public material;
 * private keys never leave {@link TeipIdentityStore}.
 *
 * <p>An identity is issued (signed) by the installation root. The root itself is
 * self-signed and pinned in the installation trust store. Revocation is expressed by
 * (id, serial) so that a rotated identity is not implicitly revived by a stale document.</p>
 */
public record TeipIdentity(
        String id,
        String component,
        String signingPublicKey,
        String exchangePublicKey,
        long serial,
        long createdAt,
        long notBefore,
        long notAfter,
        String roles,
        String issuer,
        String signature
) {

    public TeipIdentity withSignature(String newSignature) {
        return new TeipIdentity(id, component, signingPublicKey, exchangePublicKey,
                serial, createdAt, notBefore, notAfter, roles, issuer, newSignature);
    }

    public TeipIdentity withIssuer(String newIssuer, String newSignature) {
        return new TeipIdentity(id, component, signingPublicKey, exchangePublicKey,
                serial, createdAt, notBefore, notAfter, roles, newIssuer, newSignature);
    }

    public boolean isExpired(long now) {
        return now >= notAfter;
    }

    public boolean isValidAt(long now) {
        return now >= notBefore && now < notAfter;
    }

    /** Canonical bytes covered by the issuer signature. */
    public byte[] canonicalPayload() {
        return TeipWire.utf8(TeipWire.canonical("TEIP-SEC/1.0", "identity",
                id, component, signingPublicKey, exchangePublicKey,
                Long.toString(serial), Long.toString(createdAt),
                Long.toString(notBefore), Long.toString(notAfter), roles, issuer));
    }

    public String fingerprint() {
        return TeipWire.b64(TeipWire.sha384(TeipWire.unb64(signingPublicKey)));
    }
}
