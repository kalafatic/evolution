package eu.kalafatic.evolution.controller.teip.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.EnumSet;
import java.util.Set;

import javax.crypto.SecretKey;

import org.json.JSONObject;

/**
 * Automatic TEIP identity management (TEIP-SEC 1.0 §4 and §5).
 *
 * <p>Every component gets its own ML-DSA-65 signing key and X25519 exchange key. Keys are
 * generated on first use, persisted, reloaded after restart and rotated automatically when
 * they expire. Private keys never leave this store except as decrypted {@link KeyPair}
 * objects used in memory for an operation.</p>
 *
 * <p>At-rest protection is a software fallback: private keys are encrypted with AES-256-GCM
 * under a per-installation random secret stored in a 0600 file inside a 0700 directory.
 * This is the documented fallback required when no TPM/PKCS#11 device is available; it is
 * not claimed to be hardware-backed. A hardware-backed provider can replace this store
 * without changing the protocol.</p>
 */
public final class TeipIdentityStore {

    private static final String SECRET_FILE = "secret.key";
    private static final String METADATA_FILE = "identity.json";
    private static final String SIGNING_FILE = "signing.key";
    private static final String EXCHANGE_FILE = "exchange.key";

    private final Path home;
    private final TeipCryptoProvider crypto;
    private byte[] installationSecret;

    /** Loaded identity material: public identity plus the in-memory private keys. */
    public record Material(TeipIdentity identity, KeyPair signing, KeyPair exchange) {
    }

    public TeipIdentityStore(Path home, TeipCryptoProvider crypto) {
        this.home = home.toAbsolutePath().normalize();
        this.crypto = crypto;
        try {
            Files.createDirectories(this.home);
            restrict(this.home, true);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create the TEIP identity home "
                    + this.home + ": " + e.getMessage(), e);
        }
    }

    public Path home() {
        return home;
    }

    public TeipCryptoProvider crypto() {
        return crypto;
    }

    /**
     * Loads the component identity, creating it on first use and rotating it when it has
     * expired. Concurrent callers are serialized so a race never creates two identities.
     */
    public synchronized Material loadOrCreate(String component)
            throws TeipSecurityException {
        return loadOrCreate(component, true);
    }

    /**
     * Loads the component identity without automatic rotation. The installation root uses
     * this: root rotation must be authorized by the previous root key, which requires the
     * caller to still hold the previous key material.
     */
    public synchronized Material loadOrCreateNoRotate(String component)
            throws TeipSecurityException {
        return loadOrCreate(component, false);
    }

    private Material loadOrCreate(String component, boolean autoRotate)
            throws TeipSecurityException {
        requireComponent(component);
        Path directory = componentDirectory(component);
        try {
            Files.createDirectories(directory);
            restrict(directory, true);
        } catch (IOException e) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "Cannot create the identity directory for " + component + ": "
                            + e.getMessage(), e);
        }
        Path metadata = directory.resolve(METADATA_FILE);
        if (!Files.isRegularFile(metadata)) {
            return create(component, directory, 1L, null);
        }
        try {
            JSONObject json = new JSONObject(Files.readString(metadata,
                    StandardCharsets.UTF_8));
            long notAfter = json.optLong("notAfter", 0L);
            if (autoRotate && notAfter > 0
                    && System.currentTimeMillis() >= notAfter) {
                long serial = json.optLong("serial", 1L) + 1L;
                return create(component, directory, serial,
                        json.optString("id", null));
            }
            return load(component, directory, json);
        } catch (IOException | RuntimeException e) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "Cannot load the identity for " + component + ": "
                            + e.getMessage(), e);
        }
    }

    /**
     * Loads an existing component identity without creating one. Used to discover the
     * installation root and to bootstrap local trust.
     */
    public synchronized java.util.Optional<Material> loadExisting(String component)
            throws TeipSecurityException {
        requireComponent(component);
        Path directory = componentDirectory(component);
        Path metadata = directory.resolve(METADATA_FILE);
        if (!Files.isRegularFile(metadata)) {
            return java.util.Optional.empty();
        }
        try {
            JSONObject json = new JSONObject(Files.readString(metadata,
                    StandardCharsets.UTF_8));
            return java.util.Optional.of(load(component, directory, json));
        } catch (IOException | RuntimeException e) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "Cannot read the identity for " + component + ": "
                            + e.getMessage(), e);
        }
    }

    /** Explicit rotation (used by the automatic rotation policy and by administrators). */
    public synchronized Material rotate(String component) throws TeipSecurityException {
        Path directory = componentDirectory(component);
        long serial = 1L;
        String existingId = null;
        Path metadata = directory.resolve(METADATA_FILE);
        if (Files.isRegularFile(metadata)) {
            try {
                JSONObject json = new JSONObject(Files.readString(metadata,
                        StandardCharsets.UTF_8));
                serial = json.optLong("serial", 1L) + 1L;
                existingId = json.optString("id", null);
            } catch (IOException | RuntimeException ignored) {
                serial = 2L;
            }
        }
        return create(component, directory, serial, existingId);
    }

    private Material create(String component, Path directory, long serial, String existingId)
            throws TeipSecurityException {
        TeipCryptoProvider.IdentityKeyMaterial keys = crypto.generateIdentityKeys();
        long now = System.currentTimeMillis();
        TeipIdentity identity = new TeipIdentity(
                existingId == null || existingId.isBlank()
                        ? component + "-" + TeipWire.opaqueId(12) : existingId,
                component,
                TeipWire.b64(keys.signing().getPublic().getEncoded()),
                TeipWire.b64(keys.exchange().getPublic().getEncoded()),
                serial,
                now,
                now,
                now + TeipWire.IDENTITY_LIFETIME_MILLIS,
                "teip-node",
                "",
                "");
        try {
            writeEncrypted(directory, SIGNING_FILE, component + "|signing",
                    keys.signing().getPrivate().getEncoded());
            writeEncrypted(directory, EXCHANGE_FILE, component + "|exchange",
                    keys.exchange().getPrivate().getEncoded());
            JSONObject metadata = new JSONObject();
            metadata.put("id", identity.id());
            metadata.put("component", identity.component());
            metadata.put("signingPublicKey", identity.signingPublicKey());
            metadata.put("exchangePublicKey", identity.exchangePublicKey());
            metadata.put("serial", identity.serial());
            metadata.put("createdAt", identity.createdAt());
            metadata.put("notBefore", identity.notBefore());
            metadata.put("notAfter", identity.notAfter());
            metadata.put("roles", identity.roles());
            Files.writeString(directory.resolve(METADATA_FILE), metadata.toString(2),
                    StandardCharsets.UTF_8);
            restrict(directory.resolve(METADATA_FILE), false);
        } catch (IOException e) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "Cannot persist the identity for " + component + ": "
                            + e.getMessage(), e);
        }
        return new Material(identity, keys.signing(), keys.exchange());
    }

    private Material load(String component, Path directory, JSONObject metadata)
            throws TeipSecurityException {
        try {
            TeipIdentity identity = new TeipIdentity(
                    metadata.getString("id"),
                    component,
                    metadata.getString("signingPublicKey"),
                    metadata.getString("exchangePublicKey"),
                    metadata.optLong("serial", 1L),
                    metadata.optLong("createdAt", 0L),
                    metadata.optLong("notBefore", 0L),
                    metadata.optLong("notAfter", Long.MAX_VALUE),
                    metadata.optString("roles", "teip-node"),
                    "",
                    "");
            PrivateKey signing = crypto.decodeSigningPrivateKey(
                    readEncrypted(directory, SIGNING_FILE, component + "|signing"));
            PrivateKey exchange = crypto.decodeExchangePrivateKey(
                    readEncrypted(directory, EXCHANGE_FILE, component + "|exchange"));
            PublicKey signingPublic = crypto.decodeSigningPublicKey(
                    TeipWire.unb64(identity.signingPublicKey()));
            PublicKey exchangePublic = crypto.decodeExchangePublicKey(
                    TeipWire.unb64(identity.exchangePublicKey()));
            return new Material(identity,
                    new KeyPair(signingPublic, signing),
                    new KeyPair(exchangePublic, exchange));
        } catch (IOException | RuntimeException e) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "Cannot read the identity for " + component + ": "
                            + e.getMessage(), e);
        }
    }

    private void writeEncrypted(Path directory, String fileName, String aad,
            byte[] privateKeyEncoding) throws IOException {
        byte[] nonce = TeipWire.randomBytes(crypto.aeadNonceLength());
        byte[] ciphertext = crypto.encrypt(storageKey(), nonce, TeipWire.utf8(aad),
                privateKeyEncoding);
        JSONObject envelope = new JSONObject();
        envelope.put("v", "1");
        envelope.put("iv", TeipWire.b64(nonce));
        envelope.put("ct", TeipWire.b64(ciphertext));
        Path file = directory.resolve(fileName);
        Files.writeString(file, envelope.toString(), StandardCharsets.UTF_8);
        restrict(file, false);
    }

    private byte[] readEncrypted(Path directory, String fileName, String aad)
            throws IOException {
        Path file = directory.resolve(fileName);
        JSONObject envelope = new JSONObject(Files.readString(file,
                StandardCharsets.UTF_8));
        return crypto.decrypt(storageKey(), TeipWire.unb64(envelope.getString("iv")),
                TeipWire.utf8(aad), TeipWire.unb64(envelope.getString("ct")));
    }

    private synchronized SecretKey storageKey() throws IOException {
        if (installationSecret == null) {
            Path secretFile = home.resolve(SECRET_FILE);
            if (Files.isRegularFile(secretFile)) {
                installationSecret = TeipWire.unb64(Files.readString(secretFile,
                        StandardCharsets.UTF_8).trim());
            } else {
                installationSecret = TeipWire.randomBytes(32);
                Files.writeString(secretFile, TeipWire.b64(installationSecret),
                        StandardCharsets.UTF_8);
                restrict(secretFile, false);
            }
            if (installationSecret.length != 32) {
                throw new IOException("TEIP storage secret has an invalid length");
            }
        }
        byte[] derived = crypto.hkdf(installationSecret,
                TeipWire.sha384(TeipWire.utf8("TEIP-SEC/1.0 at-rest salt")),
                "TEIP-SEC/1.0 identity at-rest key", 32);
        return crypto.aesKey(derived);
    }

    private Path componentDirectory(String component) {
        return home.resolve("identity").resolve(component);
    }

    private static void requireComponent(String component) throws TeipSecurityException {
        if (!TeipWire.validId(component)) {
            throw new TeipSecurityException(TeipSecurityException.SECURITY_IDENTITY_ERROR,
                    "Invalid identity component name: " + component);
        }
    }

    private static void restrict(Path path, boolean directory) {
        try {
            Set<PosixFilePermission> permissions = directory
                    ? EnumSet.of(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE)
                    : EnumSet.of(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(path, permissions);
        } catch (UnsupportedOperationException | IOException e) {
            // Non-POSIX filesystem: fall back to the JDK owner-only flags.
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

    /** Test/diagnostic accessor: the POSIX permissions used for a private file. */
    static Set<PosixFilePermission> expectedFilePermissions() {
        return Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    }

    /** Test/diagnostic accessor: the POSIX permissions used for a private directory. */
    static FileAttribute<Set<PosixFilePermission>> directoryAttribute() {
        return PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------"));
    }
}
