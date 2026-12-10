package eu.kalafatic.evolution.controller.tests.teip.security;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import eu.kalafatic.evolution.controller.teip.security.JdkPqcCryptoProvider;
import eu.kalafatic.evolution.controller.teip.security.TeipIdentityStore;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityAudit;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityConfig;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityException;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityMode;
import eu.kalafatic.evolution.controller.teip.security.TeipTrustStore;
import eu.kalafatic.evolution.controller.teip.security.TeipWire;

/**
 * Identity, storage and trust primitives. No network is involved.
 */
public class TeipSecurityPrimitivesTest {

    private Path home;
    private final JdkPqcCryptoProvider crypto = new JdkPqcCryptoProvider();
    private TeipIdentityStore store;

    @Before
    public void setUp() throws Exception {
        home = Files.createTempDirectory("teip-primitives");
        store = new TeipIdentityStore(home, crypto);
    }

    @After
    public void tearDown() {
        deleteRecursively(home);
    }

    @Test
    public void identityIsGeneratedOnceAndPersisted() throws Exception {
        TeipIdentityStore.Material first = store.loadOrCreate("node-a");
        TeipIdentityStore.Material second = store.loadOrCreate("node-a");
        assertEquals(first.identity().id(), second.identity().id());
        assertEquals(first.identity().signingPublicKey(), second.identity().signingPublicKey());
        assertEquals(first.identity().exchangePublicKey(), second.identity().exchangePublicKey());
        assertTrue(Files.isRegularFile(home.resolve("identity/node-a/identity.json")));
        assertTrue(Files.isRegularFile(home.resolve("identity/node-a/signing.key")));
        // A new store instance (simulated restart) loads the same identity.
        TeipIdentityStore restarted = new TeipIdentityStore(home, crypto);
        assertEquals(first.identity().id(),
                restarted.loadOrCreate("node-a").identity().id());
    }

    @Test
    public void privateKeysAreEncryptedAtRestAndOwnerOnly() throws Exception {
        TeipIdentityStore.Material material = store.loadOrCreate("node-a");
        Path signingFile = home.resolve("identity/node-a/signing.key");
        String content = Files.readString(signingFile, StandardCharsets.UTF_8);
        JSONObject envelope = new JSONObject(content);
        assertTrue(envelope.has("iv"));
        String ciphertext = envelope.getString("ct");
        assertFalse("the private key must never be stored in plaintext",
                content.contains(TeipWire.b64(material.signing().getPrivate().getEncoded())));
        assertFalse(content.contains(TeipWire.b64(material.exchange().getPrivate().getEncoded())));

        if ("/".equals(java.io.File.separator)) {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(signingFile);
            assertEquals(Set.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE), permissions);
            assertTrue(Files.getPosixFilePermissions(home)
                    .containsAll(Set.of(PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE)));
        }

        // The encrypted private key round-trips: signing and verification still work.
        byte[] signature = crypto.sign(material.signing().getPrivate(),
                "payload".getBytes(StandardCharsets.UTF_8));
        assertTrue(crypto.verify(material.signing().getPublic(),
                "payload".getBytes(StandardCharsets.UTF_8), signature));
        assertFalse(ciphertext.isBlank());
    }

    @Test
    public void rotationChangesKeysAndSerial() throws Exception {
        TeipIdentityStore.Material before = store.loadOrCreate("node-a");
        TeipIdentityStore.Material after = store.rotate("node-a");
        assertEquals(before.identity().id(), after.identity().id());
        assertNotEquals(before.identity().signingPublicKey(),
                after.identity().signingPublicKey());
        assertTrue(after.identity().serial() > before.identity().serial());
        assertEquals(after.identity().signingPublicKey(),
                store.loadOrCreate("node-a").identity().signingPublicKey());
    }

    @Test
    public void expiredIdentityIsRotatedAutomatically() throws Exception {
        TeipIdentityStore.Material before = store.loadOrCreate("node-a");
        Path metadata = home.resolve("identity/node-a/identity.json");
        JSONObject json = new JSONObject(Files.readString(metadata,
                StandardCharsets.UTF_8));
        json.put("notAfter", System.currentTimeMillis() - 1000L);
        Files.writeString(metadata, json.toString(), StandardCharsets.UTF_8);

        TeipIdentityStore.Material after = store.loadOrCreate("node-a");
        assertTrue(after.identity().serial() > before.identity().serial());
        assertNotEquals(before.identity().signingPublicKey(),
                after.identity().signingPublicKey());
    }

    @Test
    public void installationRootSignsAndVerifiesNodeDocuments() throws Exception {
        TeipIdentityStore.Material root = store.loadOrCreate(TeipTrustStore.ROOT_ID);
        TeipIdentityStore.Material node = store.loadOrCreate("node-b");
        TeipSecurityConfig config = new TeipSecurityConfig(TeipSecurityMode.STANDARD,
                home, null, null, "node-b");
        TeipTrustStore trust = new TeipTrustStore(home, crypto, config,
                TeipSecurityAudit.disabled());
        trust.ensureInstallationRoot(root);
        var document = trust.ensureLocalTrusted(node, root);

        assertTrue(trust.isTrusted(document, System.currentTimeMillis()));
        assertTrue(trust.verifyIssuedByRoot(document));
        assertEquals(TeipTrustStore.TRUST_LOCAL,
                trust.find(document.id()).trustLevel());

        // A document whose public key was substituted must not verify.
        var tampered = new eu.kalafatic.evolution.controller.teip.security.TeipIdentity(
                document.id(), document.component(),
                TeipWire.b64(crypto.generateIdentityKeys().signing().getPublic().getEncoded()),
                document.exchangePublicKey(), document.serial(), document.createdAt(),
                document.notBefore(), document.notAfter(), document.roles(),
                document.issuer(), document.signature());
        assertFalse(trust.verifyIssuedByRoot(tampered));
        assertFalse(trust.verifyDocument(tampered));
    }

    @Test
    public void securityModesParseAndInvalidModeFailsClosed() {
        assertEquals(TeipSecurityMode.DEVELOPMENT, TeipSecurityMode.parse("development"));
        assertEquals(TeipSecurityMode.STANDARD, TeipSecurityMode.parse("STANDARD"));
        assertEquals(TeipSecurityMode.HIGH_SECURITY,
                TeipSecurityMode.parse("high-security"));
        assertTrue(TeipSecurityMode.STANDARD.requiresSecureTransport());
        assertTrue(TeipSecurityMode.DEVELOPMENT.allowsAuthenticatedPlaintext());
        assertFalse(TeipSecurityMode.HIGH_SECURITY.allowsAuthenticatedPlaintext());
        assertThrows(IllegalArgumentException.class,
                () -> TeipSecurityMode.parse("weak"));

        System.setProperty(TeipSecurityConfig.MODE_PROPERTY, "not-a-mode");
        try {
            assertThrows(IllegalStateException.class,
                    TeipSecurityConfig::fromEnvironment);
        } finally {
            System.clearProperty(TeipSecurityConfig.MODE_PROPERTY);
        }
    }

    @Test
    public void revocationIsPermanentForANodeId() throws Exception {
        TeipIdentityStore.Material root = store.loadOrCreate(TeipTrustStore.ROOT_ID);
        TeipIdentityStore.Material node = store.loadOrCreate("node-c");
        TeipSecurityConfig config = new TeipSecurityConfig(TeipSecurityMode.STANDARD,
                home, null, null, "node-c");
        TeipTrustStore trust = new TeipTrustStore(home, crypto, config,
                TeipSecurityAudit.disabled());
        trust.ensureInstallationRoot(root);
        var document = trust.ensureLocalTrusted(node, root);
        assertTrue(trust.revoke(document.id(), "compromised"));
        assertTrue(trust.isRevoked(document.id()));
        assertFalse(trust.isTrusted(document, System.currentTimeMillis()));
        // Reload from disk: the revocation survives a restart.
        TeipTrustStore reloaded = new TeipTrustStore(home, crypto, config,
                TeipSecurityAudit.disabled());
        assertTrue(reloaded.isRevoked(document.id()));
    }

    @Test
    public void envelopeRoundTripAndTamperDetection() throws Exception {
        var material = store.loadOrCreate("node-d");
        byte[] keyBytes = crypto.hkdf(crypto.generateIdentityKeys().signing()
                        .getPublic().getEncoded(), new byte[0], "test", 32);
        var key = crypto.aesKey(keyBytes);
        byte[] aad = TeipWire.utf8("aad");
        byte[] plaintext = "secret message".getBytes(StandardCharsets.UTF_8);
        byte[] envelope = TeipWire.seal(crypto, key, aad, plaintext);
        assertArrayEquals(plaintext, TeipWire.open(crypto, key, aad, envelope));

        byte[] tampered = envelope.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertThrows(RuntimeException.class,
                () -> TeipWire.open(crypto, key, aad, tampered));
        assertFalse(material.identity().id().isBlank());
    }

    private static void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (var stream = Files.walk(path)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // test cleanup only
                }
            });
        } catch (Exception ignored) {
            // test cleanup only
        }
    }
}
