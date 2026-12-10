package eu.kalafatic.evolution.controller.tests.teip.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.crypto.SecretKey;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import eu.kalafatic.evolution.controller.orchestration.EvolutionServer;
import eu.kalafatic.evolution.controller.teip.security.JdkPqcCryptoProvider;
import eu.kalafatic.evolution.controller.teip.security.TeipIdentityStore;
import eu.kalafatic.evolution.controller.teip.security.TeipSecureClient;
import eu.kalafatic.evolution.controller.teip.security.TeipSecureServer;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityAudit;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityConfig;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityException;
import eu.kalafatic.evolution.controller.teip.security.TeipSecurityMode;
import eu.kalafatic.evolution.controller.teip.security.TeipTrustStore;
import eu.kalafatic.evolution.controller.teip.security.TeipWire;
import eu.kalafatic.evolution.controller.teip.service.TeipExecutionManager;

/**
 * End-to-end TEIP-SEC tests: hybrid PQC handshake, authenticated encryption, tamper and
 * replay detection, downgrade refusal, enrollment, revocation, restart recovery,
 * concurrent sessions and a small benchmark.
 */
public class TeipSecureTransportTest {

    private static final String BEARER = "teip-bearer-secret";
    private static final String ENROLLMENT = "teip-enrollment-secret";

    private Path home;
    private Path remoteHome;
    private EvolutionServer server;
    private TeipSecurityConfig serverConfig;
    private String baseUrl;

    @Before
    public void setUp() throws Exception {
        home = Files.createTempDirectory("teip-sec-home");
        remoteHome = Files.createTempDirectory("teip-sec-remote");
        int port = freePort();
        baseUrl = "http://127.0.0.1:" + port;

        System.setProperty("evo.teip.security.mode", "standard");
        System.setProperty("evo.teip.identity.home", home.toString());
        System.setProperty("evo.teip.enrollment.token", ENROLLMENT);
        System.setProperty("evo.teip.auth.token", BEARER);
        System.clearProperty("evo.teip.devMode");

        TeipExecutionManager.getInstance().clearAll();
        TeipExecutionManager.getInstance().setTeipEnabled(true);

        serverConfig = TeipSecurityConfig.fromEnvironment();
        TeipSecureServer.configure(serverConfig);
        // Force identity/trust initialization before clients are created so the
        // installation root exists for local zero-touch trust bootstrap.
        TeipSecureServer.instance().status();
        server = new EvolutionServer(port);
        server.startServer();
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stopServer();
        }
        TeipExecutionManager.getInstance().clearAll();
        System.clearProperty("evo.teip.security.mode");
        System.clearProperty("evo.teip.identity.home");
        System.clearProperty("evo.teip.enrollment.token");
        System.clearProperty("evo.teip.auth.token");
        deleteRecursively(home);
        deleteRecursively(remoteHome);
    }

    // ------------------------------------------------------------------
    // Core transport
    // ------------------------------------------------------------------

    @Test(timeout = 120_000)
    public void plaintextRequestsAreRefusedInStandardMode() throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                baseUrl + "/teip/v1/health").openConnection();
        connection.setRequestMethod("GET");
        assertEquals(403, connection.getResponseCode());
        JSONObject error = new JSONObject(read(connection.getErrorStream()));
        assertEquals(TeipSecurityException.SECURITY_REQUIRED, error.getString("code"));
        assertTrue(error.getString("message").contains("TEIP-SEC"));
    }

    @Test(timeout = 120_000)
    public void secureHealthAndExecutionLifecycle() throws Exception {
        TeipSecureClient client = client(home, "tryst-client");
        TeipSecureClient.SecureResponse health = client.send("GET", "/teip/v1/health",
                null, BEARER, null);
        assertEquals(200, health.status());
        JSONObject healthJson = new JSONObject(health.body());
        assertEquals("TEIP", healthJson.getString("protocol"));

        String payload = """
                {
                  "protocol": "TEIP",
                  "version": "1.1",
                  "requestId": "req-secure-1",
                  "correlationId": "corr-secure-1",
                  "idempotencyKey": "idem-secure-1",
                  "capability": "CODE_IMPLEMENTATION",
                  "mode": "DARWIN_MODE",
                  "instruction": "Secure execution instruction"
                }
                """;
        TeipSecureClient.SecureResponse created = client.send("POST",
                "/teip/v1/executions", payload, BEARER, "application/json");
        assertEquals(202, created.status());
        String executionId = new JSONObject(created.body()).getString("executionId");

        TeipSecureClient.SecureResponse status = client.send("GET",
                "/teip/v1/executions/" + executionId, null, BEARER, null);
        assertEquals(200, status.status());
        assertEquals(executionId, new JSONObject(status.body()).getString("executionId"));

        TeipSecureClient.SecureResponse events = client.send("GET",
                "/teip/v1/executions/" + executionId + "/events?afterSequence=0&limit=10",
                null, BEARER, null);
        assertEquals(200, events.status());
        assertTrue(new JSONObject(events.body()).has("nextSequence"));
    }

    @Test(timeout = 120_000)
    public void insecureModeStillRequiresTheBearerToken() throws Exception {
        TeipSecureClient client = client(home, "tryst-client");
        TeipSecurityException failure = assertThrows(TeipSecurityException.class,
                () -> client.send("GET", "/teip/v1/health", null, null, null));
        assertEquals(TeipSecurityException.SECURITY_AUTHENTICATION_FAILED, failure.code());
    }

    // ------------------------------------------------------------------
    // Tamper / replay / downgrade
    // ------------------------------------------------------------------

    @Test(timeout = 120_000)
    public void tamperedEnvelopeIsRejected() throws Exception {
        Initiator initiator = new Initiator(baseUrl, home, serverConfig, "tamper-client");
        initiator.handshake();
        long timestamp = System.currentTimeMillis();
        String sealed = initiator.seal("GET", "/teip/v1/health", "", timestamp);
        byte[] raw = Base64.getUrlDecoder().decode(sealed);
        raw[raw.length - 1] ^= 0x01;
        String tampered = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw);
        HttpURLConnection connection = initiator.post(tampered, timestamp);
        assertEquals(400, connection.getResponseCode());
        JSONObject error = new JSONObject(read(connection.getErrorStream()));
        assertEquals(TeipSecurityException.SECURITY_DECRYPTION_FAILED,
                error.getString("code"));
    }

    @Test(timeout = 120_000)
    public void replayedEnvelopeIsRejected() throws Exception {
        Initiator initiator = new Initiator(baseUrl, home, serverConfig, "replay-client");
        initiator.handshake();
        long timestamp = System.currentTimeMillis();
        String sealed = initiator.seal("GET", "/teip/v1/health", "", timestamp);
        assertEquals(200, initiator.post(sealed, timestamp).getResponseCode());
        HttpURLConnection replay = initiator.post(sealed, timestamp);
        assertEquals(409, replay.getResponseCode());
        JSONObject error = new JSONObject(read(replay.getErrorStream()));
        assertEquals(TeipSecurityException.SECURITY_REPLAY, error.getString("code"));
    }

    @Test(timeout = 120_000)
    public void handshakeWithoutEnrollmentIsRejected() throws Exception {
        copyRoot(home, remoteHome);
        TeipSecurityConfig remoteConfig = new TeipSecurityConfig(
                TeipSecurityMode.STANDARD, remoteHome, null, BEARER, "remote-client");
        TeipSecureClient client = new TeipSecureClient(baseUrl, remoteConfig,
                "remote-client");
        TeipSecurityException failure = assertThrows(TeipSecurityException.class,
                () -> client.send("GET", "/teip/v1/health", null, BEARER, null));
        assertTrue(failure.code(),
                TeipSecurityException.SECURITY_ENROLLMENT_DENIED
                        .equals(failure.code())
                        || TeipSecurityException.SECURITY_UNTRUSTED_PEER
                                .equals(failure.code()));
    }

    @Test(timeout = 120_000)
    public void enrollmentTokenAllowsARemotePeer() throws Exception {
        copyRoot(home, remoteHome);
        TeipSecurityConfig remoteConfig = new TeipSecurityConfig(
                TeipSecurityMode.STANDARD, remoteHome, ENROLLMENT, BEARER,
                "remote-client");
        TeipSecureClient client = new TeipSecureClient(baseUrl, remoteConfig,
                "remote-client");
        TeipSecureClient.SecureResponse response = client.send("GET",
                "/teip/v1/health", null, BEARER, null);
        assertEquals(200, response.status());
        assertTrue(TeipSecureServer.instance().trustStore()
                .find(client.clientId()) != null);
        assertEquals(TeipTrustStore.TRUST_ENROLLED,
                TeipSecureServer.instance().trustStore().find(client.clientId())
                        .trustLevel());
    }

    // ------------------------------------------------------------------
    // Revocation / rotation / restart
    // ------------------------------------------------------------------

    @Test(timeout = 120_000)
    public void revokedPeerLosesItsSessionsAndCannotReconnect() throws Exception {
        TeipSecureClient client = client(home, "revoked-client");
        assertEquals(200, client.send("GET", "/teip/v1/health", null, BEARER, null)
                .status());
        String clientId = client.clientId();
        assertTrue(TeipSecureServer.instance().revoke(clientId, "test compromise"));

        TeipSecurityException failed = assertThrows(TeipSecurityException.class,
                () -> client.send("GET", "/teip/v1/health", null, BEARER, null));
        assertEquals(TeipSecurityException.SECURITY_IDENTITY_REVOKED, failed.code());

        client.invalidateSession();
        TeipSecurityException reconnect = assertThrows(TeipSecurityException.class,
                () -> client.send("GET", "/teip/v1/health", null, BEARER, null));
        assertEquals(TeipSecurityException.SECURITY_IDENTITY_REVOKED, reconnect.code());
    }

    @Test(timeout = 120_000)
    public void identityRotationChangesTheKeyAndKeepsWorking() throws Exception {
        TeipSecureServer security = TeipSecureServer.instance();
        security.status();
        TeipIdentityStore store = new TeipIdentityStore(home,
                security.crypto());
        TeipIdentityStore.Material before = store.loadOrCreate("evo-server");
        TeipIdentityStore.Material after = store.rotate("evo-server");
        assertEquals(before.identity().id(), after.identity().id());
        assertFalse(before.identity().signingPublicKey()
                .equals(after.identity().signingPublicKey()));
        assertTrue(after.identity().serial() > before.identity().serial());

        // A restarted server reissues the document from the rotated material and a client
        // handshake still succeeds.
        TeipSecureServer.configure(serverConfig);
        TeipSecureClient client = client(home, "post-rotation-client");
        assertEquals(200, client.send("GET", "/teip/v1/health", null, BEARER, null)
                .status());
    }

    @Test(timeout = 120_000)
    public void identityAndTrustSurviveARestart() throws Exception {
        TeipSecureServer security = TeipSecureServer.instance();
        String serverId = security.serverId();
        TeipSecureClient client = client(home, "restart-client");
        assertEquals(200, client.send("GET", "/teip/v1/health", null, BEARER, null)
                .status());

        TeipSecureServer.configure(serverConfig);
        assertEquals(serverId, TeipSecureServer.instance().serverId());
        // The old session is gone after the restart; the client rekeys automatically.
        assertEquals(200, client.send("GET", "/teip/v1/health", null, BEARER, null)
                .status());
    }

    // ------------------------------------------------------------------
    // Concurrency / benchmark
    // ------------------------------------------------------------------

    @Test(timeout = 180_000)
    public void concurrentRequestsAreIndependent() throws Exception {
        TeipSecureClient client = client(home, "concurrent-client");
        assertEquals(200, client.send("GET", "/teip/v1/health", null, BEARER, null)
                .status());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Integer>> work = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                work.add(() -> client.send("GET", "/teip/v1/health", null, BEARER,
                        null).status());
            }
            for (Future<Integer> result : pool.invokeAll(work)) {
                assertEquals(Integer.valueOf(200), result.get());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test(timeout = 120_000)
    public void serviceContextCannotBeSubstitutedInsideASession() throws Exception {
        Initiator initiator = new Initiator(baseUrl, home, serverConfig,
                "service-binding-client", TeipWire.SERVICE_MCP);
        initiator.handshake();
        long timestamp = System.currentTimeMillis();
        String sealed = initiator.seal("GET", "/teip/v1/health", "", timestamp,
                TeipWire.SERVICE_TEIP);
        HttpURLConnection connection = initiator.post(sealed, timestamp);
        assertEquals(400, connection.getResponseCode());
        JSONObject error = new JSONObject(read(connection.getErrorStream()));
        assertEquals(TeipSecurityException.SECURITY_DOWNGRADE_DENIED,
                error.getString("code"));
    }

    @Test(timeout = 120_000)
    public void enrollmentTokenIsSingleUseAndExpires() throws Exception {
        TeipSecureServer security = TeipSecureServer.instance();
        copyRoot(home, remoteHome);
        String oneTime = security.issueEnrollmentToken(60, "*");
        TeipSecurityConfig firstConfig = new TeipSecurityConfig(
                TeipSecurityMode.STANDARD, remoteHome, oneTime, BEARER,
                "remote-one");
        TeipSecureClient first = new TeipSecureClient(baseUrl, firstConfig,
                "remote-one");
        assertEquals(200, first.send("GET", "/teip/v1/health", null, BEARER, null)
                .status());

        Path secondHome = Files.createTempDirectory("teip-sec-remote2");
        try {
            copyRoot(home, secondHome);
            TeipSecurityConfig secondConfig = new TeipSecurityConfig(
                    TeipSecurityMode.STANDARD, secondHome, oneTime, BEARER,
                    "remote-two");
            TeipSecureClient second = new TeipSecureClient(baseUrl, secondConfig,
                    "remote-two");
            TeipSecurityException failure = assertThrows(TeipSecurityException.class,
                    () -> second.send("GET", "/teip/v1/health", null, BEARER, null));
            assertEquals(TeipSecurityException.SECURITY_ENROLLMENT_DENIED,
                    failure.code());
        } finally {
            deleteRecursively(secondHome);
        }
    }

    @Test(timeout = 240_000)
    public void handshakeAndRequestBenchmark() throws Exception {
        TeipSecureClient client = client(home, "benchmark-client");
        int iterations = 10;
        long handshakeTotal = 0L;
        for (int i = 0; i < iterations; i++) {
            client.invalidateSession();
            long start = System.nanoTime();
            assertEquals(200, client.send("GET", "/teip/v1/health", null, BEARER, null)
                    .status());
            handshakeTotal += System.nanoTime() - start;
        }
        long requestTotal = 0L;
        for (int i = 0; i < 50; i++) {
            long start = System.nanoTime();
            assertEquals(200, client.send("GET", "/teip/v1/health", null, BEARER, null)
                    .status());
            requestTotal += System.nanoTime() - start;
        }
        double handshakeMs = handshakeTotal / 1_000_000.0 / iterations;
        double requestMs = requestTotal / 1_000_000.0 / 50;
        System.out.printf("[TEIP-SEC benchmark] handshake+request avg=%.2f ms, "
                + "established-session request avg=%.2f ms%n", handshakeMs, requestMs);
        assertTrue("hybrid PQC handshake should stay well below 3 s, was "
                + handshakeMs + " ms", handshakeMs < 3000.0);
        assertTrue("encrypted request should stay well below 500 ms, was "
                + requestMs + " ms", requestMs < 500.0);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private TeipSecureClient client(Path identityHome, String component) {
        TeipSecurityConfig config = new TeipSecurityConfig(TeipSecurityMode.STANDARD,
                identityHome, ENROLLMENT, BEARER, component);
        return new TeipSecureClient(baseUrl, config, component);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void copyRoot(Path from, Path to) throws Exception {
        Path target = to.resolve("trust");
        Files.createDirectories(target);
        Files.copy(from.resolve("trust").resolve("installation-root.json"),
                target.resolve("installation-root.json"),
                StandardCopyOption.REPLACE_EXISTING);
    }

    private static String read(InputStream stream) throws Exception {
        if (stream == null) {
            return "";
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            return reader.lines().collect(java.util.stream.Collectors.joining("\n"));
        }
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

    /**
     * Test initiator that exposes the sealed envelope so tamper and replay can be tested.
     * It follows the same public TEIP-SEC wire steps as the production client.
     */
    private static final class Initiator {
        private final String base;
        private final TeipCryptoProviderHolder holder;
        private final TeipSecurityConfig config;
        private final String component;
        private final String service;
        private String sessionId;

        Initiator(String base, Path home, TeipSecurityConfig config, String component) {
            this(base, home, config, component,
                    eu.kalafatic.evolution.controller.teip.security.TeipWire
                            .SERVICE_TEIP);
        }

        Initiator(String base, Path home, TeipSecurityConfig config, String component,
                String service) {
            this.base = base;
            this.config = config;
            this.component = component;
            this.service = service;
            this.holder = new TeipCryptoProviderHolder(home);
        }

        void handshake() throws Exception {
            holder.bootstrap(component);
            var kem = holder.crypto.generateKemKeyPair();
            var dh = holder.crypto.generateKeyAgreementKeyPair();
            byte[] clientNonceBytes = TeipWire.randomBytes(32);
            String clientNonce = TeipWire.b64(clientNonceBytes);
            long timestamp = System.currentTimeMillis();
            var identity = holder.material.identity();
            String kemPublic = TeipWire.b64(kem.getPublic().getEncoded());
            String dhPublic = TeipWire.b64(dh.getPublic().getEncoded());
            byte[] transcript = TeipWire.utf8(TeipWire.handshakeRequestTranscript(
                    service, identity.id(), identity.component(),
                    identity.signingPublicKey(), identity.exchangePublicKey(),
                    kemPublic, dhPublic, clientNonce, timestamp));
            JSONObject request = new JSONObject();
            request.put("protocol", TeipWire.PROTOCOL);
            request.put("version", TeipWire.VERSION);
            request.put("clientId", identity.id());
            request.put("component", identity.component());
            request.put("service", service);
            request.put("signingPublicKey", identity.signingPublicKey());
            request.put("exchangePublicKey", identity.exchangePublicKey());
            request.put("kemPublic", kemPublic);
            request.put("dhPublic", dhPublic);
            request.put("nonce", clientNonce);
            request.put("timestamp", timestamp);
            request.put("signature", TeipWire.b64(holder.crypto.sign(
                    holder.material.signing().getPrivate(), transcript)));
            request.put("enrollmentToken", config.enrollmentToken());
            HttpURLConnection connection = (HttpURLConnection) new URL(
                    base + TeipWire.HANDSHAKE_PATH).openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            connection.getOutputStream().write(request.toString()
                    .getBytes(StandardCharsets.UTF_8));
            String body = read(connection.getInputStream());
            JSONObject answer = new JSONObject(body);
            sessionId = answer.getString("sessionId");
            String serverNonce = answer.getString("nonce");
            byte[] kemSecret = holder.crypto.decapsulate(kem.getPrivate(),
                    TeipWire.unb64(answer.getString("kemCiphertext")));
            byte[] dhSecret = holder.crypto.agree(dh.getPrivate(),
                    holder.crypto.decodeExchangePublicKey(
                            TeipWire.unb64(answer.getString("dhPublic"))));
            byte[] salt = TeipWire.sessionSalt(service,
                    clientNonceBytes, TeipWire.unb64(serverNonce), sessionId);
            byte[] ikm = TeipWire.concat(kemSecret, dhSecret);
            holder.c2s = holder.crypto.aesKey(holder.crypto.hkdf(ikm, salt,
                    TeipWire.keyLabel(service, "c2s"),
                    holder.crypto.aeadKeyLength()));
        }

        String seal(String method, String path, String body, long timestamp) {
            return seal(method, path, body, timestamp, service);
        }

        String seal(String method, String path, String body, long timestamp,
                String innerService) {
            JSONObject inner = new JSONObject();
            inner.put("service", innerService);
            inner.put("method", method);
            inner.put("path", path);
            inner.put("body", body);
            inner.put("nonce", TeipWire.opaqueId(16));
            inner.put("timestamp", timestamp);
            byte[] nonce = TeipWire.randomBytes(holder.crypto.aeadNonceLength());
            String nonceB64 = TeipWire.b64(nonce);
            byte[] ciphertext = holder.crypto.encrypt(holder.c2s, nonce,
                    TeipWire.utf8(TeipWire.requestAad(service,
                            sessionId, nonceB64, timestamp)),
                    inner.toString().getBytes(StandardCharsets.UTF_8));
            return TeipWire.b64(TeipWire.concat(nonce, ciphertext));
        }

        HttpURLConnection post(String sealed, long timestamp) throws Exception {
            HttpURLConnection connection = (HttpURLConnection) new URL(
                    base + TeipWire.REQUEST_PATH).openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "text/plain");
            connection.setRequestProperty(TeipWire.SESSION_HEADER, sessionId);
            connection.setRequestProperty(TeipWire.TIMESTAMP_HEADER,
                    Long.toString(timestamp));
            connection.setRequestProperty("Authorization", "Bearer " + BEARER);
            connection.setDoOutput(true);
            connection.getOutputStream().write(sealed.getBytes(StandardCharsets.UTF_8));
            return connection;
        }
    }

    private static final class TeipCryptoProviderHolder {
        private final Path home;
        private final JdkPqcCryptoProvider crypto = new JdkPqcCryptoProvider();
        private TeipIdentityStore.Material material;
        private SecretKey c2s;

        TeipCryptoProviderHolder(Path home) {
            this.home = home;
        }

        void bootstrap(String component) throws Exception {
            TeipIdentityStore store = new TeipIdentityStore(home, crypto);
            TeipIdentityStore.Material root = store.loadExisting(
                    TeipTrustStore.ROOT_ID).orElseThrow();
            material = store.loadOrCreate(component);
            TeipTrustStore trust = new TeipTrustStore(home, crypto,
                    new TeipSecurityConfig(TeipSecurityMode.STANDARD, home, null,
                            BEARER, component),
                    TeipSecurityAudit.disabled());
            trust.ensureLocalTrusted(material, root);
        }
    }
}
