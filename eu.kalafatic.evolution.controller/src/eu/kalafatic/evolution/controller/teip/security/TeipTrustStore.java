package eu.kalafatic.evolution.controller.teip.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Automatic TEIP enrollment and trust management (TEIP-SEC 1.0 §4, §6).
 *
 * <p>The installation root is created automatically and signs every component identity.
 * Components of the same installation share the identity home and are trusted as
 * {@code LOCAL} (the operating-system account is the local trust boundary). A remote node
 * is never trusted automatically: it is enrolled only when it proves possession of its
 * private key and presents the installation enrollment token. Without a token, remote
 * enrollment is disabled and the peer is rejected with a clear error.</p>
 *
 * <p>Revocation is permanent for a node id; a rotated identity of a revoked node stays
 * revoked until it is explicitly re-enrolled by an administrator.</p>
 */
public final class TeipTrustStore {

    public static final String ROOT_ID = "installation-root";
    public static final String TRUST_LOCAL = "LOCAL";
    public static final String TRUST_ENROLLED = "ENROLLED";

    private final Path trustDirectory;
    private final TeipCryptoProvider crypto;
    private final TeipSecurityConfig config;
    private final TeipSecurityAudit audit;
    private final TeipEnrollmentTokens enrollmentTokens;

    private final Map<String, TrustedNode> nodes = new ConcurrentHashMap<>();
    private final Map<String, Revocation> revoked = new ConcurrentHashMap<>();
    private TeipIdentity root;
    private TeipIdentity previousRoot;

    public record TrustedNode(TeipIdentity identity, String trustLevel, long enrolledAt) {
    }

    public record Revocation(String nodeId, long serial, String reason, long at) {
    }

    public TeipTrustStore(Path identityHome, TeipCryptoProvider crypto,
            TeipSecurityConfig config, TeipSecurityAudit audit) {
        this.trustDirectory = identityHome.toAbsolutePath().normalize().resolve("trust");
        this.crypto = crypto;
        this.config = config;
        this.audit = audit == null ? TeipSecurityAudit.disabled() : audit;
        this.enrollmentTokens = new TeipEnrollmentTokens(identityHome);
        try {
            Files.createDirectories(trustDirectory);
            restrict(trustDirectory, true);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create the TEIP trust directory: "
                    + e.getMessage(), e);
        }
        load();
    }

    /** Creates or reloads the self-signed installation root document. */
    public synchronized TeipIdentity ensureInstallationRoot(
            TeipIdentityStore.Material rootMaterial) throws TeipSecurityException {
        if (!ROOT_ID.equals(rootMaterial.identity().component())) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "The installation root identity must use component '" + ROOT_ID + "'");
        }
        TeipIdentity expected = reissue(rootMaterial.identity(),
                rootMaterial.signing().getPrivate(), ROOT_ID);
        Path file = trustDirectory.resolve("installation-root.json");
        if (Files.isRegularFile(file)) {
            try {
                TeipIdentity existing = fromJson(new JSONObject(Files.readString(file,
                        StandardCharsets.UTF_8)));
                if (sameKey(existing, expected) && verifyDocument(existing, expected)) {
                    this.root = existing;
                    return existing;
                }
                if (!existing.isValidAt(System.currentTimeMillis())) {
                    // An expired root can no longer authorize anything. Reissuing from the
                    // current material is safe; a still-valid replacement is not.
                    writeJson(file, toJson(expected));
                    this.previousRoot = existing;
                    writeJson(trustDirectory.resolve("installation-root.previous.json"),
                            toJson(existing));
                    this.root = expected;
                    audit.event("ROOT_REISSUED_EXPIRED", expected.id(),
                            "expired installation root reissued");
                    return expected;
                }
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_IDENTITY_ERROR,
                        "The installation root identity changed without an authorized"
                                + " rotation; refusing to replace a valid root silently");
            } catch (TeipSecurityException e) {
                throw e;
            } catch (IOException | RuntimeException ignored) {
                // Corrupt document: fall through and reissue only if no valid root remains.
            }
        }
        writeJson(file, toJson(expected));
        this.root = expected;
        audit.event("IDENTITY_ROOT_READY", expected.id(),
                "installation root is active (serial " + expected.serial() + ")");
        return expected;
    }

    /**
     * Registers a local component identity as trusted. The identity document is signed by
     * the installation root; the private component keys stay in the identity store.
     */
    public synchronized TeipIdentity ensureLocalTrusted(
            TeipIdentityStore.Material material, TeipIdentityStore.Material rootMaterial)
            throws TeipSecurityException {
        if (root == null) {
            ensureInstallationRoot(rootMaterial);
        }
        TeipIdentity document = reissue(material.identity(),
                rootMaterial.signing().getPrivate(), ROOT_ID);
        TrustedNode existing = nodes.get(document.id());
        boolean current = existing != null && sameKey(existing.identity(), document)
                && root != null && verifyDocument(existing.identity(), root);
        if (!current) {
            nodes.put(document.id(), new TrustedNode(document,
                    existing == null ? TRUST_LOCAL : existing.trustLevel(),
                    existing == null ? System.currentTimeMillis() : existing.enrolledAt()));
            persistNodes();
            audit.event("IDENTITY_TRUSTED", document.id(),
                    "local component '" + document.component() + "' trusted"
                            + (existing == null ? "" : " (reissued)"));
        }
        return nodes.get(document.id()).identity();
    }

    /** Returns the trusted identity for a node id, or null when unknown. */
    public TrustedNode find(String nodeId) {
        return nodeId == null ? null : nodes.get(nodeId);
    }

    public boolean isRevoked(String nodeId) {
        return nodeId != null && revoked.containsKey(nodeId);
    }

    /** Verifies a trusted identity document, its issuer chain and its validity window. */
    public boolean isTrusted(TeipIdentity identity, long now) {
        if (identity == null || !identity.isValidAt(now) || isRevoked(identity.id())) {
            return false;
        }
        TrustedNode entry = nodes.get(identity.id());
        if (entry == null || !sameKey(entry.identity(), identity)) {
            return false;
        }
        return verifyIssuedByRoot(identity);
    }

    /** Verifies an arbitrary identity document against the installation root. */
    public boolean verifyDocument(TeipIdentity identity) {
        if (identity == null) {
            return false;
        }
        if (ROOT_ID.equals(identity.id()) && mergeRoot()) {
            return verifyDocument(identity, root);
        }
        TrustedNode entry = nodes.get(identity.id());
        return entry != null && sameKey(entry.identity(), identity)
                && verifyIssuedByRoot(identity);
    }

    /**
     * Verifies a document signed by the pinned installation root even when this store has
     * no local entry for the node (remote peers pin only the root). The root itself is
     * verified self-signed.
     */
    public boolean verifyIssuedByRoot(TeipIdentity identity) {
        if (identity == null || !identity.isValidAt(System.currentTimeMillis())) {
            return false;
        }
        TeipIdentity pinnedRoot = root;
        if (pinnedRoot == null) {
            return false;
        }
        if (ROOT_ID.equals(identity.id())) {
            return verifyDocument(identity, pinnedRoot);
        }
        return ROOT_ID.equals(identity.issuer())
                && verifyDocument(identity, pinnedRoot);
    }

    /** Revokes a node id and returns true when the revocation state changed. */
    public synchronized boolean revoke(String nodeId, String reason) {
        if (nodeId == null || nodeId.isBlank() || ROOT_ID.equals(nodeId)) {
            return false;
        }
        long now = System.currentTimeMillis();
        long serial = 0L;
        TrustedNode entry = nodes.remove(nodeId);
        if (entry != null) {
            serial = entry.identity().serial();
            persistNodes();
        }
        revoked.put(nodeId, new Revocation(nodeId, serial,
                reason == null ? "" : reason, now));
        persistRevoked();
        audit.event("NODE_REVOKED", nodeId, "reason: "
                + (reason == null || reason.isBlank() ? "(not specified)" : reason));
        return true;
    }

    public int trustedNodeCount() {
        return nodes.size();
    }

    /**
     * Re-reads the persisted trust state. Required when another component of the same
     * installation (or an administrator) changed enrollment or revocation, and in
     * high-security mode where revocation is checked aggressively.
     */
    public synchronized void reload() {
        load();
    }

    public Collection<TrustedNode> trustedNodes() {
        return List.copyOf(nodes.values());
    }

    public Collection<Revocation> revocations() {
        return List.copyOf(revoked.values());
    }

    public TeipIdentity rootIdentity() {
        return root;
    }

    public TeipIdentity previousRootIdentity() {
        return previousRoot;
    }

    /**
     * Authorized root rollover: the new root document is signed by the previous root key.
     * A root that is still valid can only be replaced this way; an unauthorized
     * replacement is refused by {@link #ensureInstallationRoot}.
     */
    public synchronized TeipIdentity rotateRoot(TeipIdentityStore.Material newRoot,
            TeipIdentityStore.Material oldRoot, String reason)
            throws TeipSecurityException {
        if (root == null) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "No installation root exists to rotate");
        }
        if (!JdkPqcCryptoProvider.constantTimeEquals(root.signingPublicKey(),
                oldRoot.identity().signingPublicKey())) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "The supplied previous root does not match the active root");
        }
        TeipIdentity newDocument = reissue(newRoot.identity(),
                oldRoot.signing().getPrivate(), ROOT_ID);
        if (!verifyDocument(newDocument, root)) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "The rotated root document failed previous-root verification");
        }
        writeJson(trustDirectory.resolve("installation-root.previous.json"),
                toJson(root));
        writeJson(trustDirectory.resolve("installation-root.json"), toJson(newDocument));
        this.previousRoot = this.root;
        this.root = newDocument;
        audit.event("ROOT_ROTATED", newDocument.id(),
                "authorized by previous root; reason: "
                        + (reason == null || reason.isBlank() ? "(not specified)" : reason));
        return newDocument;
    }

    /**
     * Verifies a responder identity against a presented root chain anchored at the pinned
     * root. Supports one authorized rollover level; an unknown root is rejected.
     */
    public boolean verifyResponder(TeipIdentity serverDocument,
            TeipIdentity presentedRoot, TeipIdentity presentedPrevious) {
        TeipIdentity pinned = root;
        if (pinned == null || serverDocument == null) {
            return false;
        }
        TeipIdentity effectiveRoot;
        if (presentedRoot == null) {
            effectiveRoot = pinned;
        } else if (sameSigningKey(presentedRoot, pinned)) {
            effectiveRoot = presentedRoot;
        } else if (presentedPrevious != null
                && sameSigningKey(presentedPrevious, pinned)
                && ROOT_ID.equals(presentedRoot.issuer())
                && presentedRoot.isValidAt(System.currentTimeMillis())
                && verifyDocument(presentedRoot, presentedPrevious)) {
            effectiveRoot = presentedRoot;
        } else {
            return false;
        }
        return serverDocument.isValidAt(System.currentTimeMillis())
                && verifyDocument(serverDocument, effectiveRoot);
    }

    private static boolean sameSigningKey(TeipIdentity first, TeipIdentity second) {
        return first != null && second != null
                && JdkPqcCryptoProvider.constantTimeEquals(first.signingPublicKey(),
                        second.signingPublicKey());
    }


    /** True when the installation root document is available (local peer provisioning). */
    public boolean hasRoot() {
        return root != null;
    }

    // ------------------------------------------------------------------
    // Signing / verification
    // ------------------------------------------------------------------

    TeipIdentity reissue(TeipIdentity unsigned, java.security.PrivateKey issuerKey,
            String issuer) {
        TeipIdentity withIssuer = unsigned.withIssuer(issuer, "");
        byte[] signature = crypto.sign(issuerKey, withIssuer.canonicalPayload());
        return withIssuer.withSignature(TeipWire.b64(signature));
    }

    private boolean verifyDocument(TeipIdentity identity, TeipIdentity expected) {
        try {
            PublicKey issuerKey = crypto.decodeSigningPublicKey(
                    TeipWire.unb64(expected.signingPublicKey()));
            return crypto.verify(issuerKey, identity.canonicalPayload(),
                    TeipWire.unb64(identity.signature()));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Enrolls a remote node using the installation root signing key held by the caller
     * (the server owns the root identity material).
     */
    public synchronized TeipIdentity enroll(TeipIdentity candidate, String enrollmentToken,
            TeipIdentityStore.Material rootMaterial) throws TeipSecurityException {
        if (candidate == null || !TeipWire.validId(candidate.id())) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_ENROLLMENT_DENIED,
                    "The enrolling node did not present a valid identity");
        }
        if (revoked.containsKey(candidate.id())) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_REVOKED,
                    "Node '" + candidate.id() + "' is revoked and cannot re-enroll");
        }
        TrustedNode existing = nodes.get(candidate.id());
        if (existing != null) {
            if (!sameKey(existing.identity(), candidate)) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_ENROLLMENT_DENIED,
                        "Node '" + candidate.id() + "' is already enrolled with a different"
                                + " key; revoke it first before re-enrolling it");
            }
            return existing.identity();
        }
        // Two explicit enrollment authorities: the operator-configured remote token and
        // the per-installation local token (0600, readable only by this OS account). The
        // local token is the documented local trust boundary; it is never used to trust
        // an arbitrary remote caller that cannot read the installation identity home.
        boolean localMatch = JdkPqcCryptoProvider.constantTimeEquals(enrollmentToken,
                localEnrollmentToken());
        boolean registryMatch = enrollmentTokens.consume(enrollmentToken,
                candidate.id());
        if (!localMatch && !registryMatch && config.remoteEnrollmentEnabled()
                && JdkPqcCryptoProvider.constantTimeEquals(enrollmentToken,
                        config.enrollmentToken())) {
            // The configured bootstrap token becomes a short-lived registry entry on first
            // use; it is never an unlimited credential.
            enrollmentTokens.register(config.enrollmentToken(), 600, "*", 100);
            registryMatch = enrollmentTokens.consume(enrollmentToken, candidate.id());
        }
        if (!localMatch && !registryMatch) {
            audit.event("ENROLLMENT_REJECTED", candidate.id(),
                    "invalid or missing enrollment token");
            if (!config.remoteEnrollmentEnabled()) {
                throw new TeipSecurityException(
                        TeipSecurityException.SECURITY_UNTRUSTED_PEER,
                        "Node '" + candidate.id() + "' is not trusted and remote enrollment"
                                + " is disabled (no TEIP enrollment token configured)");
            }
            throw new TeipSecurityException(TeipSecurityException.SECURITY_ENROLLMENT_DENIED,
                    "The enrollment token for node '" + candidate.id() + "' is invalid");
        }
        TeipIdentity document = reissue(candidate, rootMaterial.signing().getPrivate(),
                ROOT_ID);
        nodes.put(document.id(), new TrustedNode(document, TRUST_ENROLLED,
                System.currentTimeMillis()));
        persistNodes();
        audit.event("NODE_ENROLLED", document.id(),
                "node '" + document.component() + "' enrolled ("
                        + (localMatch ? "local token" : "enrollment token") + ")");
        return document;
    }

    /**
     * Returns the per-installation local enrollment token, creating it (0600) when this
     * component owns the installation identity home. This is what makes local EVO and
     * TRYST components connect with zero manual steps while remote installations still
     * require the operator-configured token.
     */
    public synchronized String localEnrollmentToken() {
        Path file = trustDirectory.resolve("local-enrollment.token");
        if (Files.isRegularFile(file)) {
            try {
                String existing = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (!existing.isBlank()) {
                    return existing;
                }
            } catch (IOException ignored) {
                // fall through and recreate
            }
        }
        String token = TeipWire.opaqueId(32);
        try {
            Files.writeString(file, token, StandardCharsets.UTF_8);
            restrict(file, false);
        } catch (IOException e) {
            audit.event("TRUST_PERSISTENCE_FAILED", "local-enrollment.token",
                    e.getMessage());
        }
        return token;
    }

    /** Issues a scoped, short-lived, single-use remote enrollment token. */
    public String issueEnrollmentToken(int ttlSeconds, String scope) {
        String token = enrollmentTokens.issue(ttlSeconds, scope, 1);
        audit.event("ENROLLMENT_TOKEN_ISSUED", scope == null ? "*" : scope,
                "ttl=" + ttlSeconds + "s single-use");
        return token;
    }

    public int activeEnrollmentTokenCount() {
        return enrollmentTokens.activeCount();
    }

    public int pruneEnrollmentTokens() {
        return enrollmentTokens.prune();
    }

    /** Returns the existing local enrollment token without creating one, or null. */
    public String existingLocalEnrollmentToken() {
        Path file = trustDirectory.resolve("local-enrollment.token");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            String token = Files.readString(file, StandardCharsets.UTF_8).trim();
            return token.isBlank() ? null : token;
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean sameKey(TeipIdentity first, TeipIdentity second) {
        return first != null && second != null
                && JdkPqcCryptoProvider.constantTimeEquals(
                        first.signingPublicKey(), second.signingPublicKey())
                && JdkPqcCryptoProvider.constantTimeEquals(
                        first.exchangePublicKey(), second.exchangePublicKey());
    }

    private boolean mergeRoot() {
        return root != null;
    }

    // ------------------------------------------------------------------
    // Persistence
    // ------------------------------------------------------------------

    private void load() {
        nodes.clear();
        revoked.clear();
        Path rootFile = trustDirectory.resolve("installation-root.json");
        previousRoot = null;
        if (Files.isRegularFile(rootFile)) {
            try {
                root = fromJson(new JSONObject(Files.readString(rootFile,
                        StandardCharsets.UTF_8)));
            } catch (IOException | RuntimeException ignored) {
                root = null;
            }
        }
        Path previousFile = trustDirectory.resolve("installation-root.previous.json");
        if (Files.isRegularFile(previousFile)) {
            try {
                previousRoot = fromJson(new JSONObject(Files.readString(previousFile,
                        StandardCharsets.UTF_8)));
            } catch (IOException | RuntimeException ignored) {
                previousRoot = null;
            }
        }
        Path nodesFile = trustDirectory.resolve("nodes.json");
        if (Files.isRegularFile(nodesFile)) {
            try {
                JSONArray array = new JSONObject(Files.readString(nodesFile,
                        StandardCharsets.UTF_8)).optJSONArray("nodes");
                if (array != null) {
                    for (int i = 0; i < array.length(); i++) {
                        JSONObject entry = array.getJSONObject(i);
                        TeipIdentity identity = fromJson(entry.getJSONObject("identity"));
                        nodes.put(identity.id(), new TrustedNode(identity,
                                entry.optString("trust", TRUST_LOCAL),
                                entry.optLong("enrolledAt", 0L)));
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // A corrupt trust file must not be silently trusted; the store reloads empty.
            }
        }
        Path revokedFile = trustDirectory.resolve("revoked.json");
        if (Files.isRegularFile(revokedFile)) {
            try {
                JSONArray array = new JSONObject(Files.readString(revokedFile,
                        StandardCharsets.UTF_8)).optJSONArray("revoked");
                if (array != null) {
                    for (int i = 0; i < array.length(); i++) {
                        JSONObject entry = array.getJSONObject(i);
                        String nodeId = entry.getString("nodeId");
                        revoked.put(nodeId, new Revocation(nodeId,
                                entry.optLong("serial", 0L),
                                entry.optString("reason", ""),
                                entry.optLong("at", 0L)));
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Ignore: persistence failure is reported by write operations.
            }
        }
    }

    private void persistNodes() {
        JSONArray array = new JSONArray();
        for (TrustedNode entry : nodes.values()) {
            JSONObject json = new JSONObject();
            json.put("identity", toJson(entry.identity()));
            json.put("trust", entry.trustLevel());
            json.put("enrolledAt", entry.enrolledAt());
            array.put(json);
        }
        JSONObject root = new JSONObject();
        root.put("nodes", array);
        writeJson(trustDirectory.resolve("nodes.json"), root);
        // Flat, dependency-free index used by independently implemented peers (TRYST)
        // so they can resolve a trusted peer key without parsing the JSON document.
        StringBuilder index = new StringBuilder();
        for (TrustedNode entry : nodes.values()) {
            TeipIdentity identity = entry.identity();
            index.append(identity.id()).append('\t')
                    .append(identity.signingPublicKey()).append('\t')
                    .append(identity.exchangePublicKey()).append('\t')
                    .append(identity.notAfter()).append('\t')
                    .append(identity.issuer()).append('\t')
                    .append(entry.trustLevel()).append(System.lineSeparator());
        }
        Path indexFile = trustDirectory.resolve("nodes.idx");
        try {
            Files.writeString(indexFile, index.toString(), StandardCharsets.UTF_8);
            restrict(indexFile, false);
        } catch (IOException e) {
            audit.event("TRUST_PERSISTENCE_FAILED", "nodes.idx", e.getMessage());
        }
    }

    private void persistRevoked() {
        JSONArray array = new JSONArray();
        for (Revocation entry : revoked.values()) {
            JSONObject json = new JSONObject();
            json.put("nodeId", entry.nodeId());
            json.put("serial", entry.serial());
            json.put("reason", entry.reason());
            json.put("at", entry.at());
            array.put(json);
        }
        JSONObject root = new JSONObject();
        root.put("revoked", array);
        writeJson(trustDirectory.resolve("revoked.json"), root);
    }

    private void writeJson(Path file, JSONObject json) {
        try {
            Files.writeString(file, json.toString(2), StandardCharsets.UTF_8);
            restrict(file, false);
        } catch (IOException e) {
            audit.event("TRUST_PERSISTENCE_FAILED", file.getFileName().toString(),
                    e.getMessage());
        }
    }

    public static JSONObject toJson(TeipIdentity identity) {
        JSONObject json = new JSONObject();
        json.put("id", identity.id());
        json.put("component", identity.component());
        json.put("signingPublicKey", identity.signingPublicKey());
        json.put("exchangePublicKey", identity.exchangePublicKey());
        json.put("serial", identity.serial());
        json.put("createdAt", identity.createdAt());
        json.put("notBefore", identity.notBefore());
        json.put("notAfter", identity.notAfter());
        json.put("roles", identity.roles());
        json.put("issuer", identity.issuer());
        json.put("signature", identity.signature());
        return json;
    }

    public static TeipIdentity fromJson(JSONObject json) {
        return new TeipIdentity(
                json.getString("id"),
                json.optString("component", ""),
                json.getString("signingPublicKey"),
                json.getString("exchangePublicKey"),
                json.optLong("serial", 1L),
                json.optLong("createdAt", 0L),
                json.optLong("notBefore", 0L),
                json.optLong("notAfter", Long.MAX_VALUE),
                json.optString("roles", "teip-node"),
                json.optString("issuer", ""),
                json.optString("signature", ""));
    }

    private static void restrict(Path path, boolean directory) {
        try {
            Files.setPosixFilePermissions(path, directory
                    ? java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
                    : java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            java.io.File file = path.toFile();
            file.setReadable(false, false);
            file.setWritable(false, false);
            file.setReadable(true, true);
            file.setWritable(true, true);
            if (directory) {
                file.setExecutable(false, false);
                file.setExecutable(true, true);
            }
        }
    }

    /** Test helper: lists trusted node ids. */
    public List<String> trustedNodeIds() {
        return new ArrayList<>(nodes.keySet());
    }
}
