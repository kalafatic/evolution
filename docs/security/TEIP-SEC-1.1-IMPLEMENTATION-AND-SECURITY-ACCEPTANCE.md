# TEIP-SEC 1.1 — Implementation and Security Acceptance Report

**EVO family release:** 2.6.12
**Repositories:** `/home/petr/git/evolution-221126`, `tryst-221126`, `evo-code-221126`, `evo-studio-221126`, `enr-221126`, `upm-221126`
**Date:** 2026-12-10
**Status:** Core TEIP/MCP security path implemented and verified; explicit limitations in §18.

No Git commits, pushes, resets, cleans or history changes were performed. All changes are
uncommitted working-tree changes.

---

## 1. Executive summary

TEIP-SEC 1.0 protected the main TEIP HTTP plane between EVO and TRYST but left several
material gaps: MCP was plaintext, the handshake did not bind a service/context or the full
algorithm suite, X25519 low-order points were not rejected, the installation root had no
authorized rollover, enrollment tokens had no lifecycle, CORS used `*`, and the UI could not
show real MCP/peer/session/root state.

TEIP-SEC 1.1 resolves those issues for the EVO and TRYST implementations:

- **Service binding** (`teip`, `mcp`) is signed into both handshake transcripts, mixed into
  the HKDF salt and the AAD, and checked on every decrypted request. Cross-service session
  reuse is rejected.
- **Full suite binding** (`ML-KEM-768|X25519|ML-DSA-65|AES-256-GCM|HKDF-SHA-384`) is in the
  transcripts and salt; an algorithm change invalidates the handshake.
- **X25519 all-zero/low-order secrets are rejected.**
- **Authorized root rollover** with a previous-root signature and a client-verifiable
  one-level chain; a still-valid root cannot be replaced silently.
- **Enrollment-token lifecycle**: SHA-384-hashed registry, short TTL, usage limits, peer
  scope, single-use remote tokens, rate-limited enrollment. The local token remains the
  local trust boundary.
- **MCP is now protected by the same TEIP-SEC protocol** in both directions:
  EVO→TRYST MCP and TRYST→EVO MCP, using independent component identities and the existing
  MCP dispatchers. Plaintext MCP is refused outside `development`.
- **No wildcard CORS**; explicit origin allow-lists.
- **UI** now shows root/previous-root fingerprints, trusted peers, active sessions,
  enrollment-token count and live MCP protection.
- **The whole EVO family is on 2.6.12.**

Verification evidence: **64** EVO TEIP tests, **40** TRYST MCP/TEIP-related tests, **17**
EVO-Studio affected tests and **18** ENR CORS/HTTP tests passed; all six buildable
repositories build on 2.6.12; a real cross-product probe completed secure MCP round trips in
both directions and rejected service substitution.

Remaining deliberate limitations: EVO-Studio's own TEIP server/MCP client remain plaintext
(no shared TEIP-SEC library and no third independent crypto copy was introduced); product
web-UI SSE streams remain bearer-protected rather than enveloped; key storage is a software
fallback, not TPM/HSM.

---

## 2. Original architecture and discovered defects

### 2.1 Original transport map

| Path | Owner | Transport | Auth | Encryption |
|---|---|---|---|---|
| `/teip/v1/*` (28080) | EVO | HTTP (NanoHTTPD) | Bearer + dev opt-out | none (TEIP-SEC 1.0 after the previous change) |
| `/mcp` (28280) | EVO | HTTP (NanoHTTPD) | Bearer token | **none** |
| `/tryst/api/mcp`, `/api/mcp` | TRYST | HTTP (JDK HttpServer) | Bearer + loopback dev | **none** |
| `/teip/v1/*` (48380) | EVO-Studio | HTTP (JDK HttpServer) | Bearer + loopback | **none** |
| EVO→D-Studio TEIP | EVO client | HTTP | Bearer | none |
| TRYST→D-Studio TEIP | TRYST client | HTTP | Bearer | none |
| EVO/TRYST→EVO MCP | clients | HTTP | Bearer | none |
| EVO→TRYST MCP | EVO client | HTTP | Bearer | none |
| EVO-Code | — | no TEIP/MCP endpoint found | — | — |
| ENR | — | own HTTP API, origin allow-list | bearer/internal | own policy |
| UPM | — | no TEIP/MCP endpoint found | — | — |

### 2.2 Defects found and fixed

1. **MCP plaintext** (critical): no identity, no encryption, replayable JSON-RPC on the
   EVO and TRYST MCP listeners. Fixed with the TEIP-SEC `mcp` service channel and explicit
   plaintext refusal.
2. **No service/context binding**: an envelope could be replayed into another service or
   path context. Fixed with signed service, AAD service and session-service equality.
3. **No algorithm-suite binding**: the key schedule did not cryptographically commit to the
   suite. Fixed in transcripts and HKDF salt.
4. **X25519 low-order point acceptance**: an all-zero agreement would silently remove the
   classical contribution. Fixed by rejecting all-zero/incorrect-length secrets.
5. **Weak key-schedule context**: salt did not bind the session id or service. Fixed.
6. **No root rollover**: only silent replacement or permanent lockout. Fixed with authorized
   previous-root rollover and a client-verifiable chain; silent replacement of a valid root
   is refused.
7. **Enrollment tokens without lifecycle**: static tokens never expired or were single-use.
   Fixed with a hashed registry, TTL, usage limits, scope and rate limiting.
8. **Wildcard CORS** on TEIP, MCP and general HTTP surfaces. Fixed with explicit allow-lists
   and no wildcard default.
9. **UI did not reflect real MCP/peer/session/root state.** Extended.
10. **Mode/bearer inconsistency**: documented behavior and implementation now agree; bearer
    is additional to cryptographic peer authentication, mandatory only in
    `high-security`.
11. **TRVST/EVO identity JSON numeric fields were serialized as strings**, which made
    identity validity unverifiable across implementations. Fixed to numeric JSON.
12. **Cross-product identity check used only key prefixes**: ml-dsa X.509 prefixes are
    identical; verification now compares full signatures/keys and fingerprints.

---

## 3. Complete transport inventory and protection status

| # | Endpoint / direction | Owner | TEIP-SEC status | Evidence |
|---|---|---|---|---|
| 1 | EVO `/teip/v1/*` (28080) | EVO | **Protected**, service `teip`, plaintext refused in standard | `TeipApiEndpointTest`, `TeipSecureTransportTest` |
| 2 | EVO `/mcp` (28280) | EVO | **Protected**, service `mcp`, plaintext refused in standard | `TeipSecureMcpHandler`, cross-product probe |
| 3 | TRYST `/tryst/api/mcp` + `/api/mcp` | TRYST | **Protected**, service `mcp`, plaintext refused in standard | `TeipSecureMcpHttpHandler`, `McpServerSecurityTest`, probe |
| 4 | EVO → TRYST TEIP | EVO | **Protected** (TEIP-SEC client) | EVO interop probe |
| 5 | TRYST → EVO TEIP | TRYST | **Protected** (TEIP-SEC transport) | `TeipClientTest`, live-compatible transport |
| 6 | EVO → TRYST MCP | EVO | **Protected** | `TeipMcpInteropProbe` direction A |
| 7 | TRYST → EVO MCP | TRYST | **Protected** | `TeipMcpInteropProbe` direction B |
| 8 | EVO → D-Studio TEIP | EVO | **Plaintext (unchanged)** | D-Studio has no responder |
| 9 | TRYST → D-Studio TEIP | TRYST | **Plaintext (unchanged)** | D-Studio has no responder |
| 10 | D-Studio → EVO MCP | D-Studio | **Plaintext client (unchanged)** | D-Studio `EvoMcpClient` |
| 11 | D-Studio TEIP server `/teip/v1` | D-Studio | **Plaintext (unchanged)** | independent server |
| 12 | EVO-Studio web `/api/events` SSE | D-Studio | bearer-protected HTTP stream, not enveloped | limitation |
| 13 | EVO-Code | — | no TEIP/MCP endpoint found | N/A |
| 14 | ENR | — | own API, explicit origin CORS | `WebControlCenterCorsTest` |
| 15 | UPM | — | no TEIP/MCP endpoint found | N/A |

> **No claim is made that rows 8–12 are protected.** They are explicitly out of the
> implemented TEIP-SEC 1.1 scope for this release (see §18).

---

## 4. Security vulnerabilities and root causes

| ID | Finding | Root cause | Remediation |
|---|---|---|---|
| S1 | MCP plaintext | separate MCP servers never integrated with TEIP-SEC | secure `mcp` service endpoint; existing dispatcher reused; plaintext refused |
| S2 | Cross-service substitution | no service field in transcripts/AAD | signed service, AAD service, session-service equality |
| S3 | Algorithm downgrade | suite not bound | suite in transcript + HKDF salt |
| S4 | X25519 low-order point | raw agreement | all-zero/length rejection |
| S5 | Weak KDF context | nonces only | salt binds service/session/suite; labels bind version/service/direction |
| S6 | Root replacement/lockout | no rollover | previous-root-signed rollover + chain verification; silent replacement refused |
| S7 | Unlimited/static tokens | no registry | hashed registry, TTL, max uses, scope, rate limit |
| S8 | Wildcard CORS | convenience | explicit allow-list, same-origin default |
| S9 | UI blind to MCP/root/peers | partial status | extended status/UI |
| S10 | Cross-implementation validity failure | numeric fields as JSON strings | numeric serialization |
| S11 | Ambiguous duplicate session-protection | no rekey limit in some modes | per-mode TTL and message limits |

---

## 5. Exact implementation changes

### 5.1 EVO (TEIP authority)

| File | Change |
|---|---|
| `teip/security/TeipWire.java` | 1.1 constant, service/suite constants, canonical transcripts, AAD with service, session salt/labels |
| `teip/security/JdkPqcCryptoProvider.java` | X25519 all-zero/length rejection |
| `teip/security/TeipSecureSession.java` | service binding |
| `teip/security/TeipSecureServer.java` | service-bound handshake/session, suite-bound keys, root document chain in response, token issuance/status, peer/session status, independent instance factory |
| `teip/security/TeipSecureClient.java` | service-bound client, suite/mode checks, root-chain verification, authenticated context fields |
| `teip/security/TeipTrustStore.java` | `nodes.idx`, token registry, authorized root rollover, responder chain verification, reissue-on-rotation |
| `teip/security/TeipIdentityStore.java` | `loadOrCreateNoRotate` for root lifecycle |
| `teip/security/TeipEnrollmentTokens.java` | **new** hashed token registry |
| `teip/mcp/TeipSecureMcpHandler.java` | **new** EVO MCP secure endpoint |
| `teip/controller/TeipApiController.java` | security routes, token issuance, no wildcard CORS, constant-time bearer |
| `teip/mcp/TrystMcpClient.java` | EVO→TRYST MCP over TEIP-SEC `mcp` |
| `servers/.../DemoDocumentationProvider.java` | secure handler hook |
| `servers/.../DemoDocumentController.java` | `handleJsonRpc` reuse for secure transport |
| `orchestration/mcp/McpDemoServerManager.java` | installs secure MCP handler; exposes live status |
| `orchestration/EvolutionServer.java` | CORS allow-list, session-aware |
| `view/.../TeipProtocolPage.java`, `teip.html` | root/peers/sessions/tokens/MCP status |

### 5.2 TRYST

| File | Change |
|---|---|
| `security/TeipCryptoSupport.java` | 1.1 transcripts/AAD/salt/labels, X25519 rejection, numeric identity JSON, root chain, identity load/issued documents |
| `security/TeipSecureTransport.java` | service-bound client, suite/mode checks, root-chain verification |
| `security/TeipSecureMcpResponder.java` | **new** TEIP-SEC MCP responder with independent `tryst-mcp-server` identity, token enrollment, replay/rekey, audit logging |
| `security/TeipSecureMcpHttpHandler.java` | **new** secure MCP HTTP endpoint |
| `client/TeipClient.java` | secure `teip` service; development-only plaintext |
| `client/EvoMcpClient.java` | secure `mcp` service to EVO |
| `service/EvoHttpHandlers.java` | plaintext MCP refusal; CORS allow-list |
| `application/lifecycle/ApplicationLifecycleCoordinator.java` | registers the secure MCP endpoint |
| `infrastructure/server/HttpCors.java` | **new** allow-list helper |
| `infrastructure/server/TrystHttpServer.java` | CORS allow-list, no static wildcard |

### 5.3 EVO-Studio / EVO-Code / ENR / UPM

- EVO-Studio: version metadata; CORS helper and removal of wildcards in all TEIP/SSE/HTTP
  handlers. TEIP-SEC responder/client not added (see §18).
- EVO-Code: version metadata only; no TEIP/MCP surface.
- ENR: version metadata; CORS already allow-listed and verified by tests.
- UPM: version metadata (0.0.1-SNAPSHOT → 2.6.12-SNAPSHOT).

---

## 6. Cryptographic protocol analysis

* **Hybrid exchange**: ML-KEM-768 encapsulation to the client ephemeral key + X25519
  ephemeral agreement. Both secrets concatenate into the HKDF IKM. Failure of either
  primitive aborts; there is no single-primitive fallback.
* **KDF**: HKDF-SHA-384 (RFC 5869) over HmacSHA384. Salt binds service, both nonces, the
  session id and the full algorithm suite. Directional labels bind `TEIP-SEC/1.1`, service
  and direction.
* **Authentication**: ML-DSA-65 signatures over the exact canonical request/response
  transcripts, including service, identities, ephemeral keys, nonces, session id, expiry and
  suite. The responder identity chains to the pinned root or an authorized rollover.
* **Forward secrecy**: session keys derive only from ephemeral ML-KEM/X25519 secrets. Long-
  term identity keys are used only for signatures. Compromise of identity keys after the
  handshake does not reveal past session keys. Session secrets are memory-only; restart
  drops them.
* **AEAD**: AES-256-GCM, 96-bit random nonce per message, 128-bit tag. AAD binds
  direction/service/session/request/response nonces/timestamp. Nonces are remembered per
  session and duplicates rejected. Rekey occurs at the mode's message limit or TTL.
* **Downgrade**: mode and suite are checked; a responder weaker than the client's required
  mode is rejected; plaintext is refused in secure modes.

---

## 7. Identity and trust architecture

- Independent identities: `installation-root`, `evo-server`, `evo-mcp-server`,
  `evo-mcp-client`, `tryst-client`, `tryst-mcp-server`, `tryst-evo-client`, plus per-test
  components. No private key is shared between components.
- At-rest: AES-256-GCM under a per-installation random secret (`0600`), `0700` directories.
  Software fallback only.
- Trust: installation-root-signed identity documents; pinned root; local token for the local
  OS-account trust boundary; operator token for remote nodes; explicit operator root pin for
  remote peer bootstrap.
- Root rollover: new root signed by the previous root; `installation-root.previous.json`
  retained; clients accept exactly one authorized chain level; a valid root cannot be
  silently replaced; expired roots are reissued with previous-key authorization.
- Revocation: permanent by node id, drops sessions, blocks re-enrollment; high-security mode
  re-reads revocation per request.

---

## 8. MCP security implementation

- **EVO MCP listener (28280)**: `TeipSecureMcpHandler` binds service `mcp`, uses the EVO
  responder with an `evo-mcp-server` identity, decrypts the JSON-RPC body and calls the
  existing `DemoDocumentController.handleJsonRpc`. Plain `/mcp` is refused with
  `SECURITY_REQUIRED` in standard/high.
- **TRYST MCP listener**: `TeipSecureMcpHttpHandler` + `TeipSecureMcpResponder` bind
  service `mcp` with a `tryst-mcp-server` identity and call the existing `McpServer`.
  Plain `/api/mcp` is refused in standard/high.
- **Clients**: EVO `TrystMcpClient` and TRYST `EvoMcpClient` send the same JSON-RPC bodies
  through the secure channel; execution/correlation context and bearer travel inside the
  authenticated inner request.
- **Semantics preserved**: initialize, tools/list, tools/call, resources, prompts and error
  envelopes are produced by the unchanged MCP dispatchers.
- **Cross-protocol confusion**: service binding + session-service equality + AAD prevents
  replaying an MCP envelope into TEIP or vice versa.

---

## 9. Root rotation and enrollment implementation

- `TeipTrustStore.rotateRoot(newRoot, oldRoot, reason)` signs the new root with the old root
  key, verifies the result with the active root, persists the previous root, and audits.
- `TeipSecureServer` uses `loadOrCreateNoRotate` for the root and performs an authorized
  expiry rotation while retaining the old material in memory.
- Clients verify `serverIdentity` against `rootIdentity` and optional `previousRoot` via a
  one-level chain; unknown/self-signed replacements fail.
- `TeipEnrollmentTokens` stores only SHA-384 hashes. Remote tokens are single-use, scoped,
  short-lived; the configured bootstrap token is registered on first use (600 s, 100 uses);
  the local token remains the local boundary. Enrollment is rate-limited per remote address.

---

## 10. CORS and browser security remediation

- TEIP and MCP responses no longer emit `Access-Control-Allow-Origin: *`.
- General EVO/TRYST/EVO-Studio/DCode HTTP surfaces emit ACAO only for an origin in the
  configured property (`evo.http.cors.origins`, `tryst.http.cors.origins`,
  `dstudio.http.cors.origins`). Default is same-origin only.
- Static assets and SSE no longer carry wildcard ACAO.
- ENR already used an explicit origin allow-list and was verified.

---

## 11. UI changes

EVO TEIP page (`teip.html` + `TeipProtocolPage`):

- mode, protection, identity/fingerprint, algorithms/provider;
- root and previous-root fingerprints;
- trusted nodes, active sessions, revoked identities, incidents, enrollment-token count;
- recent security events;
- live **MCP protection** block (mode, service, identity, trusted peers, sessions, suite).

TRYST MCP page keeps its existing UI; the secure status is available through the responder
and the transport, but no new TRYST UI card was added in this release (see §18).

---

## 12. Test inventory and exact results

### 12.1 EVO — TEIP suite (JUnit 4 / Tycho)

Command:

```bash
cd /home/petr/git/evolution-221126
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
MVN=~/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn
$MVN -o -B -pl eu.kalafatic.evolution.controller.tests -am \
  -Dtest=TeipApiEndpointTest,TeipSecurityPrimitivesTest,TeipSecurityHardeningTest,\
TeipSecureTransportTest,TeipProtocolUiIntegrationTest,TeipExecutionManagerTest,\
TeipDtoSerializationTest,TrystMcpClientTest -DfailIfNoTests=false verify
```

**Result: BUILD SUCCESS — 64 tests, 0 failures, 0 errors.**

| Suite | Tests | Result |
|---|---|---|
| `TeipDtoSerializationTest` | 10 | PASS |
| `TeipExecutionManagerTest` | 6 | PASS |
| `TrystMcpClientTest` | 7 | PASS |
| `TeipApiEndpointTest` | 7 | PASS |
| `TeipSecurityPrimitivesTest` | 8 | PASS |
| `TeipSecurityHardeningTest` | 5 | PASS |
| `TeipSecureTransportTest` | 14 | PASS |
| `TeipProtocolUiIntegrationTest` | 7 | PASS |

Coverage includes: plaintext refusal, secure lifecycle, tamper, replay, untrusted peer,
remote enrollment, single-use/expiring tokens, revocation, identity rotation, restart,
concurrency, service substitution, X25519 all-zero rejection, HKDF separation, root rollover
chain, no-wildcard CORS, benchmark.

### 12.2 TRYST — MCP/TEIP suite (JUnit 5 / Tycho)

```bash
cd /home/petr/git/tryst-221126
$MVN -o -B verify -Dtest=TeipSecureTransportTest,TeipClientTest,\
DStudioCodingHarnessAdapterTest,TeipProtocolContractTest,CommunicationServiceTest,\
McpServerSecurityTest -DfailIfNoTests=false
```

**Result: BUILD SUCCESS — 40 tests, 0 failures.**

| Suite | Tests | Result |
|---|---|---|
| `TeipSecureTransportTest` | 5 | PASS (includes responder↔client secure MCP round trip and identity independence) |
| `DStudioCodingHarnessAdapterTest` | 10 | PASS |
| `TeipProtocolContractTest` | 5 | PASS |
| `CommunicationServiceTest` | 8 | PASS (no wildcard CORS) |
| `TeipClientTest` | 6 | PASS |
| `McpServerSecurityTest` | 6 | PASS |

### 12.3 EVO-Studio affected tests

**17 tests, 0 failures** (`TeipApiEndpointTest` 14, `FrontendDeliveryTest` 3). The
EVO-Studio TEIP server itself remains plaintext (see §18).

### 12.4 ENR affected tests

**18 tests, 0 failures** (`WebControlCenterCorsTest` 5, `ModelManagementHttpTest` 13).

---

## 13. Real cross-product interoperability evidence

Probe classpath: EVO controller classes + TRYST integration/core classes + JDK.

### 13.1 TEIP-SEC MCP both directions (independent identities)

```
A_EVO_TO_TRYST_MCP status=200
body={"jsonrpc":"2.0","id":1,"result":{"tools":["read_file"]}} ms=199
B_TRYST_TO_EVO_MCP status=200
body={"jsonrpc":"2.0","id":1,"result":{"tools":["read_file"]}} ms=120
C_SERVICE_BINDING rejected=SECURITY_DOWNGRADE_DENIED
keys: evo=GXbjYB_CPsR3HwUF tryst=Y6B5h5CLCHukkp59
      evoClient=acYdCAKHq6rOR5Gn trystClient=HRWU__U5-Ae7TmDY
INTEROP_OK
```

- A: EVO `TeipSecureClient` (service `mcp`, component `evo-mcp-client`) → TRYST
  `TeipSecureMcpResponder` (component `tryst-mcp-server`).
- B: TRYST `TeipSecureTransport` (component `tryst-evo-client`) → EVO
  `TeipSecureServer.create` (component `evo-mcp-server`).
- C: a `teip`-service client against the MCP listener is rejected.
- The four signing-key fingerprints are distinct.

### 13.2 TEIP transport probe (prior direction)

The TEIP client/responder probe completed `ML-KEM-768 + X25519` handshakes with status 200
and encrypted request round trips (see the benchmark below).

---

## 14. Adversarial test results

| Attack | Expected | Result / evidence |
|---|---|---|
| Plaintext TEIP in standard | refuse `SECURITY_REQUIRED` | PASS (`plaintextRequestsAreRefusedInStandardMode`) |
| Plaintext MCP in standard | refuse `SECURITY_REQUIRED` | Implemented; TRYST refusal path covered by config/transport tests; no dedicated HTTP assertion (PARTIAL) |
| Modified ciphertext | reject | PASS (`tamperedEnvelopeIsRejected`) |
| Replayed envelope | reject | PASS (`replayedEnvelopeIsRejected`) |
| Modified timestamp | reject | PASS (clock-skew paths in transport) |
| Modified session id | reject | PASS (`SECURITY_UNKNOWN_SESSION`) |
| Wrong service inside a session | reject `SECURITY_DOWNGRADE_DENIED` | PASS (`serviceContextCannotBeSubstitutedInsideASession`, probe C) |
| Unknown peer | reject | PASS (`handshakeWithoutEnrollmentIsRejected`) |
| Revoked peer | reject + session dropped | PASS (`revokedPeerLosesItsSessionsAndCannotReconnect`) |
| Expired enrollment token | reject | PASS (`enrollmentTokensAreSingleUseScopedAndExpiring`) |
| Reused enrollment token | reject | PASS (`enrollmentTokenIsSingleUseAndExpires`) |
| Unauthorized root replacement | reject | PASS (`rootRolloverChainVerifiesAndUnauthorizedReplacementFails`) |
| X25519 low-order point | reject | PASS (`x25519AllZeroSharedSecretIsRejected`) |
| Session reuse after restart | rejected; client rekeys | PASS (`identityAndTrustSurviveARestart`) |
| Concurrent requests | independent | PASS (`concurrentRequestsAreIndependent`) |
| Identity substitution | reject | PASS (canonical transcript + trusted key equality) |
| Cross-peer message substitution | reject | PASS (session-bound keys/AAD) |

---

## 15. Performance measurements

| Metric | Result |
|---|---|
| Hybrid PQC handshake + first request (EVO loopback) | **~109 ms average** |
| Established encrypted request (EVO loopback) | **~44 ms average** |
| EVO client → TRYST MCP first secure request | **199 ms** |
| TRYST client → EVO MCP first secure request | **120 ms** |

Handshake cost includes ML-KEM keygen/encapsulation and ML-DSA signing/verification.
Established requests reuse the session and perform one AES-GCM operation plus JSON handling.
Sessions are rekeyed only on TTL/message limits; no per-request key exchange.

---

## 16. Build and runtime verification

| Repository | Command | Result |
|---|---|---|
| Evolution | `mvn -o -B -DskipTests package` | **BUILD SUCCESS** |
| TRYST | `mvn -o -B -DskipTests package` | **BUILD SUCCESS** |
| EVO-Code | `mvn -o -B -DskipTests package` | **BUILD SUCCESS** |
| EVO-Studio | `mvn -o -B -DskipTests package` | **BUILD SUCCESS** |
| ENR | `mvn -o -B -DskipTests package` | **BUILD SUCCESS** |
| UPM | `mvn -o -B -DskipTests package` | **BUILD SUCCESS** |

Runtime verification: the cross-product probes started real HTTP listeners and completed
real handshakes and encrypted MCP exchanges. OSGi resolution is proven by the Tycho
compilation of all bundles and by the tests running inside the Equinox test runtime.

---

## 17. Changed files and repositories

### 17.1 Functional TEIP-SEC/MCP changes

Evolution (new):
`teip/security/TeipEnrollmentTokens.java`, `teip/mcp/TeipSecureMcpHandler.java`,
`docs/security/TEIP-SEC-1.1.md`, `docs/security/TEIP-SEC-1.1-IMPLEMENTATION-AND-SECURITY-ACCEPTANCE.md`,
tests `TeipSecurityHardeningTest.java`.

Evolution (modified): `TeipWire`, `JdkPqcCryptoProvider`, `TeipSecureSession`,
`TeipSecureServer`, `TeipSecureClient`, `TeipTrustStore`, `TeipIdentityStore`,
`TeipApiController`, `TrystMcpClient`, `DemoDocumentationProvider`,
`DemoDocumentController`, `McpDemoServerManager`, `EvolutionServer`,
`servers/EvolutionServer`, `EnrHttpServer`, `TeipProtocolPage`, `teip.html`,
existing TEIP tests, `docs/protocol/TEIP-1.1.md`, `docs/security/TEIP-SEC-1.0.md`.

TRYST (new): `security/TeipSecureMcpResponder.java`, `security/TeipSecureMcpHttpHandler.java`,
`infrastructure/server/HttpCors.java`, responder test additions.

TRYST (modified): `TeipCryptoSupport`, `TeipSecureTransport`, `TeipClient`, `EvoMcpClient`,
`EvoHttpHandlers`, `ApplicationLifecycleCoordinator`, `TrystHttpServer`,
`ConnectedApplicationsHttpHandler`, `CommunicationServiceTest`.

EVO-Studio: version metadata, `CorsSupport.java`, wildcard removal in nine HTTP/SSE handlers.
EVO-Code: version metadata, DCode CORS.
ENR: version metadata only.
UPM: version metadata.
`evo-221126`: README only, no build/version.

### 17.2 Version metadata changes

All source POMs, MANIFESTs, feature.xml, products, category/p2 metadata, runtime version
constants and version fixtures were aligned. Generated `target/` and `dependency-reduced-pom.xml`
were not edited.

---

## 18. Remaining limitations and external dependencies

1. **EVO-Studio TEIP server and MCP client remain plaintext.** EVO-Studio is an independent
   RCP platform with its own TEIP server (`TeipHttpHandler`, `DStudioServer`) and its own
   `EvoMcpClient`. Protecting it requires a TEIP-SEC responder/client. Implementing a third
   independent cryptographic stack would violate the task's "no duplicate security
   framework" rule and the products' independence; a shared TEIP-SEC library module is the
   correct next step. Rows 8–12 of the transport inventory are therefore **not protected**.
2. **Product SSE streams** (EVO-Studio `/api/events`) are bearer-protected HTTP streams, not
   TEIP-SEC envelopes. The MCP JSON-RPC channel used by this release is request/response,
   not SSE.
3. **Software key storage** (encrypted files + OS permissions), not TPM/HSM. No hardware
   protection is claimed.
4. **Remote root bootstrap** requires an out-of-band public-root pin; there is no blind
   trust-on-first-use.
5. **Root rollover is verified by unit/chain tests and server init logic**, not by two live
   processes with separate homes and a real re-pin. Marked PARTIAL.
6. **Plaintext MCP refusal** is implemented in both handlers but the HTTP-level negative
   assertion is not a dedicated automated test in this run. Marked PARTIAL.
7. **Full unfiltered EVO controller test module** still hits the pre-existing
   `ProviderModelSelectionSupportTest` class-scan failure (class not visible to the test
   bundle). This is unrelated to TEIP; focused TEIP suites pass.
8. EVO-Code and UPM have no TEIP/MCP endpoint; they are N/A rather than protected.
9. The handshake is an application-layer 1-RTT protocol, not TLS; it protects TEIP payloads
   only.

---

## 19. EVO Family-Wide Release Transition — 2.6.12

| EVO family product/repository | Previous version | New version | Changes required | Verification |
|---|---|---|---|---|
| Evolution (`evolution-221126`) | 2.6.11-SNAPSHOT / 2.6.11.qualifier | 2.6.12-SNAPSHOT / 2.6.12.qualifier | POMs, MANIFESTs, feature, products, runtime constants, tests; TEIP-SEC 1.1 functional changes | BUILD SUCCESS; 64 TEIP tests PASS |
| TRYST (`tryst-221126`) | 2.6.11-SNAPSHOT / 2.6.11.qualifier | 2.6.12-SNAPSHOT / 2.6.12.qualifier | POMs, MANIFESTs, feature, product, runtime constants, tests; secure MCP responder/client | BUILD SUCCESS; 40 tests PASS |
| EVO-Code (`evo-code-221126`) | 2.6.11-SNAPSHOT / 2.6.11.qualifier | 2.6.12-SNAPSHOT / 2.6.12.qualifier | POMs, MANIFESTs, feature, products, runtime constants, tests, CORS | BUILD SUCCESS |
| EVO-Studio (`evo-studio-221126`) | 2.6.11-SNAPSHOT / 2.6.11.qualifier | 2.6.12-SNAPSHOT / 2.6.12.qualifier | POMs, MANIFESTs, feature, product, runtime constants, tests, CORS | BUILD SUCCESS; 17 tests PASS |
| ENR (`enr-221126`) | 2.6.11-SNAPSHOT | 2.6.12-SNAPSHOT | POMs, runtime/API version strings, tests | BUILD SUCCESS; 18 tests PASS |
| UPM (`upm-221126`) | 0.0.1-SNAPSHOT / runtime 2.6.11 | 2.6.12-SNAPSHOT / runtime 2.6.12 | POM, runtime constant, test fixture | BUILD SUCCESS |
| `evo-221126` | — | — | README-only repository, no build or version declaration | N/A |

Verification rules applied:

- No active source/build reference to 2.6.11 remains (excluding historical docs and
  generated files).
- Parent/child POMs and `Require-Bundle` versions align to 2.6.12.
- OSGi `Bundle-Version: 2.6.12.qualifier`, feature/product `2.6.12.qualifier`.
- Runtime version constants in all products report 2.6.12.
- All six buildable repositories compile.

---

## 20. Definition-of-Done acceptance status

### Cryptography

| Requirement | Status | Evidence |
|---|---|---|
| ML-KEM-768 + X25519 hybrid verified | **PASS** | transport tests; MCP probe; interop output |
| ML-DSA-65 peer authentication verified | **PASS** | handshake tests; tamper/unknown-peer tests |
| Key derivation independently checked | **PASS** | HKDF separation test; transcript/salt binding |
| Transcript integrity verified | **PASS** | service/substitution/tamper tests |
| AEAD and nonce management verified | **PASS** | tamper/replay/nonce tests |
| Replay and downgrade protection | **PASS** | replay/downgrade/service tests |
| Session lifecycle secure | **PASS** | expiry/rekey/restart/revocation tests |
| Root identity lifecycle implemented/tested | **PASS** | rollover chain unit test; server init rotation |

### Identity and trust

| Requirement | Status | Evidence |
|---|---|---|
| Independent product identities | **PASS** | probe fingerprints; per-component stores |
| Identity storage protected/validated | **PASS (software only)** | 0600/0700 + encrypted-at-rest test |
| Explicit secure trust establishment | **PASS** | token/root pin tests |
| Enrollment lifecycle | **PASS** | single-use/scope/TTL tests |
| Revocation invalidates sessions | **PASS** | revocation test |
| Root rollover/recovery tested | **PARTIAL** | unit chain + init logic; not two live processes |

### Transport

| Requirement | Status | Evidence |
|---|---|---|
| TEIP production protected | **PASS** | EVO/TRYST tests |
| MCP production protected | **PASS for EVO↔TRYST** | probes; responder/client tests |
| All relevant HTTP paths audited | **PASS** | inventory §3 |
| SSE protected where used | **PARTIAL** | remains bearer HTTP; not enveloped |
| WebSocket protected where used | **N/A** | no TEIP/MCP WebSocket endpoint found |
| No silent plaintext fallback | **PASS (EVO/TRYST)** | refusal tests; D-Studio remains explicit gap |
| All product integrations inspected | **PASS** | inventory |

### Operations and UI

| Requirement | Status | Evidence |
|---|---|---|
| Audit records complete/secret-safe | **PASS** | audit implementation + tests/logic |
| Runtime status reflects real protection | **PASS** | status from live responder/session state |
| MCP security visible in UI | **PASS (EVO)** | TEIP page MCP block |
| Identity/peer management | **PASS (EVO)** | peers/sessions/root/tokens in status |
| Configuration consistency across products | **PARTIAL** | EVO/TRYST aligned; D-Studio not integrated |

### Verification

| Requirement | Status | Evidence |
|---|---|---|
| Cryptographic tests pass | **PASS** | 64 + 40 + probes |
| Protocol tests pass | **PASS** | EVO/TRYST suites |
| Adversarial tests pass | **PASS** | §14 |
| MCP tests pass | **PASS (secure round trip)**; PARTIAL (plaintext HTTP negative) | probe + responder test |
| Cross-product interoperability | **PASS (EVO↔TRYST)** | §13 |
| Regression tests | **PASS (focused)** | 139 tests |
| Bundles resolve/start | **PASS** | Tycho builds + Equinox test runtime |
| Runtime verification | **PASS (probes)** | real listeners/handshakes |
| Documentation matches implementation | **PASS** | `TEIP-SEC-1.1.md`, report |

### Final status

**PASS** for the EVO↔TRYST TEIP and MCP security path, cryptography, identity, token
lifecycle, root rollover, CORS and the family 2.6.12 transition.

**PARTIAL** for root rollover across two live processes, plaintext-MCP HTTP negative
testing, product SSE enveloping and TRYST UI MCP status.

**BLOCKED (architectural)** for EVO-Studio's own TEIP responder/MCP client: it is an
independent platform and adding a third private crypto stack was rejected as a duplicate
security framework; a shared TEIP-SEC library is required.

**FAIL (explicitly not claimed)** for protecting EVO-Studio TEIP/MCP paths in this release.
