package eu.kalafatic.evolution.controller.tests.teip.security;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import eu.kalafatic.evolution.controller.orchestration.EvolutionServer;
import eu.kalafatic.evolution.controller.teip.security.JdkPqcCryptoProvider;
import eu.kalafatic.evolution.controller.teip.security.TeipEnrollmentTokens;
import eu.kalafatic.evolution.controller.teip.security.TeipIdentity;
import eu.kalafatic.evolution.controller.teip.security.TeipIdentityStore;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityAudit;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityConfig;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityException;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityMode;
import eu.kalafatic.evolution.controller.teip.security.TeipTrustStore;

/**
 * TEIP-SEC 1.1 hardening tests: X25519 low-order rejection, HKDF domain separation,
 * enrollment-token lifecycle, root rollover chain and the no-wildcard CORS policy.
 */
public class TeipSecurityHardeningTest {

    private Path home;
    private final JdkPqcCryptoProvider crypto = new JdkPqcCryptoProvider();

    @Before
    public void setUp() throws Exception {
        home = Files.createTempDirectory("teip-hardening");
    }

    @After
    public void tearDown() throws Exception {
        System.clearProperty("evo.http.cors.origins");
        deleteRecursively(home);
    }

    @Test
    public void x25519AllZeroSharedSecretIsRejected() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("X25519");
        KeyPair keyPair = generator.generateKeyPair();
        // X25519 SubjectPublicKeyInfo with the all-zero u-coordinate (a low-order point).
        byte[] prefix = hex("302a300506032b656e032100");
        byte[] encoded = new byte[prefix.length + 32];
        System.arraycopy(prefix, 0, encoded, 0, prefix.length);
        KeyFactory factory = KeyFactory.getInstance("X25519");
        var zeroPublic = factory.generatePublic(new X509EncodedKeySpec(encoded));
        assertThrows(IllegalStateException.class,
                () -> crypto.agree(keyPair.getPrivate(), zeroPublic));
    }

    @Test
    public void hkdfSeparatesDomainsAndHonoursLength() {
        byte[] ikm = crypto.hkdf(new byte[]{1, 2, 3}, new byte[]{4, 5},
                "TEIP-SEC/1.1 mcp c2s key", 32);
        byte[] other = crypto.hkdf(new byte[]{1, 2, 3}, new byte[]{4, 5},
                "TEIP-SEC/1.1 mcp s2c key", 32);
        assertEquals(32, ikm.length);
        assertFalse(Arrays.equals(ikm, other));
        assertEquals(96, crypto.hkdf(new byte[]{1}, new byte[]{2}, "x", 96).length);
        assertArrayEquals(ikm, crypto.hkdf(new byte[]{1, 2, 3}, new byte[]{4, 5},
                "TEIP-SEC/1.1 mcp c2s key", 32));
    }

    @Test
    public void enrollmentTokensAreSingleUseScopedAndExpiring() throws Exception {
        TeipEnrollmentTokens tokens = new TeipEnrollmentTokens(home);
        String scoped = tokens.issue(60, "node-a", 1);
        assertFalse("a token scoped to node-a must not enroll node-b",
                tokens.consume(scoped, "node-b"));
        assertTrue(tokens.consume(scoped, "node-a"));
        assertFalse("a single-use token must not be reusable",
                tokens.consume(scoped, "node-a"));

        String shortLived = tokens.issue(1, "*", 2);
        Thread.sleep(1100);
        assertFalse("an expired token must be rejected",
                tokens.consume(shortLived, "node-c"));
        assertEquals(0, tokens.activeCount());
    }

    @Test
    public void rootRolloverChainVerifiesAndUnauthorizedReplacementFails() throws Exception {
        TeipSecurityConfig config = new TeipSecurityConfig(TeipSecurityMode.STANDARD,
                home, null, null, "evo-server");
        TeipIdentityStore store = new TeipIdentityStore(home, crypto);
        TeipTrustStore trust = new TeipTrustStore(home, crypto, config,
                TeipSecurityAudit.disabled());

        TeipIdentityStore.Material root1 = store.loadOrCreate(
                TeipTrustStore.ROOT_ID);
        trust.ensureInstallationRoot(root1);
        TeipIdentityStore.Material node = store.loadOrCreate("node-a");
        TeipIdentity serverDoc1 = trust.ensureLocalTrusted(node, root1);

        TeipIdentityStore.Material root2 = store.rotate(TeipTrustStore.ROOT_ID);
        trust.rotateRoot(root2, root1, "planned rollover");
        TeipIdentity serverDoc2 = trust.ensureLocalTrusted(node, root2);
        TeipIdentity root1Doc = trust.previousRootIdentity();
        TeipIdentity root2Doc = trust.rootIdentity();

        // A client that still pins the previous root accepts the authorized chain.
        Path clientHome = Files.createTempDirectory("teip-hardening-client");
        try {
            Path clientTrust = clientHome.resolve("trust");
            Files.createDirectories(clientTrust);
            Files.writeString(clientTrust.resolve("installation-root.json"),
                    TeipTrustStore.toJson(root1Doc).toString());
            TeipTrustStore client = new TeipTrustStore(clientHome, crypto,
                    config, TeipSecurityAudit.disabled());
            assertTrue(client.verifyResponder(serverDoc2, root2Doc, root1Doc));
            assertTrue(client.verifyResponder(serverDoc1, root1Doc, null));
            assertFalse("a new root without a chain must be rejected",
                    client.verifyResponder(serverDoc2, root2Doc, null));
            assertFalse("a self-signed replacement must be rejected",
                    client.verifyResponder(serverDoc2, selfSignedRoot("rogue"),
                            root1Doc));
        } finally {
            deleteRecursively(clientHome);
        }
    }

    @Test
    public void corsHasNoWildcardByDefault() {
        System.clearProperty("evo.http.cors.origins");
        assertFalse(EvolutionServer.isAllowedCorsOrigin("http://evil.example"));
        System.setProperty("evo.http.cors.origins", "http://allowed.example");
        assertTrue(EvolutionServer.isAllowedCorsOrigin("http://allowed.example"));
        assertFalse(EvolutionServer.isAllowedCorsOrigin("http://evil.example"));
    }

    private TeipIdentity selfSignedRoot(String component) throws Exception {
        TeipIdentityStore store = new TeipIdentityStore(
                Files.createTempDirectory("teip-rogue"), crypto);
        TeipIdentityStore.Material material = store.loadOrCreate(component);
        TeipIdentity unsigned = new TeipIdentity(component, component,
                material.identity().signingPublicKey(),
                material.identity().exchangePublicKey(), 1L,
                System.currentTimeMillis(), System.currentTimeMillis(),
                System.currentTimeMillis() + 60_000L, "teip-node",
                TeipTrustStore.ROOT_ID, "");
        byte[] signature = crypto.sign(material.signing().getPrivate(),
                unsigned.canonicalPayload());
        return unsigned.withSignature(
                eu.kalafatic.evolution.controller.teip.security.TeipWire
                        .b64(signature));
    }

    private static byte[] hex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    private static void deleteRecursively(Path path) throws Exception {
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
        }
    }
}
