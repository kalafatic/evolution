# TEIP-SEC 1.1 — Protocol, Identity, Trust and Operations

Status of this document: **authoritative description of the implemented protocol** (TEIP-SEC
1.1, EVO family release 2.6.12). It supersedes `TEIP-SEC-1.0.md`.

---

## 1. What changed from TEIP-SEC 1.0

TEIP-SEC 1.0 established the hybrid handshake and the encrypted envelope. TEIP-SEC 1.1
closes the gaps found in the 1.0 audit:

| Area | 1.0 | 1.1 |
|---|---|---|
| Service/context binding | none; one envelope for every path | every handshake and session is bound to exactly one service (`teip`, `mcp`); the service is in the signed transcripts, the HKDF salt, the AAD and the inner request; a mismatch is rejected |
| Algorithm binding | implicit provider constants | the full suite (`ML-KEM-768|X25519|ML-DSA-65|AES-256-GCM|HKDF-SHA-384`) is a signed transcript field and a HKDF salt component |
| Key schedule | nonces only | salt binds both nonces, the session id, the service and the suite; directional labels include version + service |
| X25519 | raw agreement | all-zero/low-order shared secret is rejected (RFC 7748 §5) |
| Root lifecycle | single self-signed root; no rotation | authorized rollover signed by the previous root; clients verify a one-level chain anchored at their pinned root; a valid root cannot be replaced silently; expired roots rotate with previous-key authorization |
| Enrollment tokens | static configured/local tokens | persistent token registry: SHA-384 hashes only, short TTL, usage limits, peer scope, single-use remote tokens; the local installation token remains the local trust boundary |
| MCP | plaintext HTTP | TEIP-SEC `mcp` service channel on both the EVO MCP server and the TRYST MCP server; plaintext refused in non-development modes |
| CORS | `Access-Control-Allow-Origin: *` | no wildcard; explicit origin allow-lists only |
| UI | mode/identity/events | adds root identity, previous root, trusted peers, active sessions, enrollment token count and live MCP protection |

---

## 2. Transport endpoints

| Endpoint | Purpose |
|---|---|
| `POST /teip/v1/secure/handshake` | Hybrid PQC handshake; request/response signatures |
| `POST /teip/v1/secure/request` | Authenticated, encrypted envelope for one operation |
| `GET /teip/v1/security` | Security status (secure modes: only inside an envelope for the main EVO listener) |
| `POST /teip/v1/security/revoke` | Revoke a peer identity (inside an envelope; locally trusted peer only) |
| `POST /teip/v1/security/enrollment-token` | Issue a short-lived, scoped, single-use token (inside an envelope; locally trusted peer only) |

The MCP servers expose the same handshake/request endpoints on their own listeners and
accept only the `mcp` service.

---

## 3. Handshake (wire contract)

### 3.1 Request

```json
{
  "protocol": "TEIP-SEC",
  "version": "1.1",
  "service": "mcp",
  "clientId": "<id>",
  "component": "<component>",
  "signingPublicKey": "<base64url X.509 ML-DSA-65>",
  "exchangePublicKey": "<base64url X.509 X25519>",
  "kemPublic": "<base64url X.509 ML-KEM-768 ephemeral>",
  "dhPublic": "<base64url X.509 X25519 ephemeral>",
  "nonce": "<base64url 32 bytes>",
  "timestamp": 1760000000000,
  "signature": "<base64url ML-DSA-65>",
  "enrollmentToken": "<optional>"
}
```

Signed transcript (newline separated, no field may contain a newline):

```
TEIP-SEC/1.1
handshake-request
<service>
<clientId>
<component>
<signingPublicKey>
<exchangePublicKey>
<kemPublic>
<dhPublic>
<nonce>
<timestamp>
<ALGORITHM_SUITE>
```

### 3.2 Response

```json
{
  "protocol": "TEIP-SEC",
  "version": "1.1",
  "service": "mcp",
  "sessionId": "<opaque>",
  "serverId": "<id>",
  "kemCiphertext": "<base64url>",
  "dhPublic": "<base64url>",
  "nonce": "<base64url 32 bytes>",
  "mode": "STANDARD",
  "timestamp": 1760000000000,
  "expiresAt": 1760000300000,
  "signature": "<base64url ML-DSA-65>",
  "serverIdentity": { "...": "signed identity document" },
  "rootIdentity": { "...": "current installation root document" },
  "previousRoot": { "...": "previous root (only after a rollover)" },
  "algorithmSuite": "ML-KEM-768|X25519|ML-DSA-65|AES-256-GCM|HKDF-SHA-384"
}
```

Signed transcript:

```
TEIP-SEC/1.1
handshake-response
<service>
<clientId>
<serverId>
<sessionId>
<clientNonce>
<kemPublic>
<dhPublic>
<serverKemCiphertext>
<serverDhPublic>
<serverNonce>
<expiresAt>
<ALGORITHM_SUITE>
```

The client verifies:

1. protocol/version and the echoed service;
2. the responder mode is not weaker than the client's required mode;
3. the server identity document against the pinned root, accepting exactly one
   authorized rollover (`presentedRoot` signed by `previousRoot`, which matches the pin);
4. the response signature with the server identity key;
5. `serverId` equals the signed document id.

### 3.3 Key schedule

```
ikm  = ML-KEM-768 shared secret || X25519 shared secret
salt = SHA-384("TEIP-SEC/1.1 salt" || service || clientNonce || serverNonce
               || sessionId || ALGORITHM_SUITE)
c2s  = HKDF-SHA-384(ikm, salt, "TEIP-SEC/1.1 <service> c2s key", 32)
s2c  = HKDF-SHA-384(ikm, salt, "TEIP-SEC/1.1 <service> s2c key", 32)
```

Both independent secrets contribute. A failure of either primitive aborts the handshake;
there is no classical-only fallback.

---

## 4. Envelope

Body: `base64url(12-byte GCM nonce || AES-256-GCM ciphertext)`.

Inner request (encrypted):

```json
{
  "service": "mcp",
  "method": "POST",
  "path": "/api/mcp",
  "body": "<JSON-RPC or TEIP body>",
  "nonce": "<unique>",
  "timestamp": 1760000000000,
  "executionId": "...", "correlationId": "...", "authorization": "..."
}
```

* Request AAD: `TEIP-SEC/1.1 / request / service / sessionId / nonce / timestamp`.
* Response AAD: `TEIP-SEC/1.1 / response / service / sessionId / requestNonce /
  responseNonce`.
* The responder rejects a duplicated request nonce (`SECURITY_REPLAY`), a timestamp outside
  the mode's skew window, a service mismatch (`SECURITY_DOWNGRADE_DENIED`) and any AEAD
  failure (`SECURITY_DECRYPTION_FAILED`).
* Sessions are rekeyed on expiry and on the per-mode message limit. The client re-handshakes
  automatically once.

---

## 5. Modes and policy

| Mode | Secure transport | Plaintext | Session TTL | Rekey limit | Bearer |
|---|---|---|---|---|---|
| `development` | optional | allowed only with token or explicit loopback dev opt-out | 900 s | 1000 | if configured |
| `standard` (default) | mandatory | refused | 300 s | 1000 | if configured |
| `high-security` | mandatory | refused | 60 s | 100 | mandatory |

Bearer tokens are an additional HTTP credential. They never substitute for peer
authentication: a secure session always requires a valid peer identity and signature.

---

## 6. Identity and storage

* Each component has independent ML-DSA-65 signing and X25519 exchange keys:
  `evo-server`, `evo-mcp-server`, `evo-mcp-client`, `tryst-client`, `tryst-mcp-server`,
  `tryst-evo-client`, `installation-root`, …
* Private keys are AES-256-GCM encrypted at rest under a per-installation random secret
  (`0600`) derived through HKDF-SHA-384. Directory and files are `0700`/`0600` on POSIX
  filesystems.
* **Threat model:** this is a software fallback. Malware running as the same OS user can
  read the secret and the encrypted keys. It is not TPM/HSM-backed; the provider boundary
  allows such a backend to replace the store.
* Identity lifetime is 365 days. Component identities rotate automatically; the installation
  root rotates through the authorized rollover path only.

---

## 7. Root rollover

1. Generate new root key material while retaining the previous material.
2. Issue the new root document signed by the previous root key.
3. Persist `installation-root.previous.json` and `installation-root.json`.
4. Persist subsequent component documents under the new root.
5. Clients pinned to the previous root verify the one-level chain; clients pinned to the new
   root verify directly.
6. A still-valid root presented without a valid chain is rejected; an expired root is
   reissued with previous-key authorization and audited.

Emergency replacement (lost root key) requires re-pinning the new public root on every
peer; there is no blind trust-on-first-use.

---

## 8. Enrollment tokens

* Remote token: cryptographically random, SHA-384 hash persisted, short TTL (default
  600 s), single use, optional peer scope, rate-limited enrollment.
* The operator-configured bootstrap token is registered on first use and then obeys the
  same expiry/usage rules.
* The local installation token (`trust/local-enrollment.token`, `0600`) is the local
  trust boundary for same-OS-account components. It is not exported and is not usable
  remotely.
* Tokens are never logged; audit records contain only the scope and outcome.

---

## 9. MCP protection

* EVO MCP listener (28280) and TRYST MCP listener (`/tryst/api/mcp`) expose the TEIP-SEC
  `mcp` endpoint.
* The decrypted JSON-RPC body is dispatched through the existing MCP implementation
  (`JsonRpcDispatcher` / `McpServer`), so `initialize`, `tools/list`, `tools/call`,
  resources, prompts and error envelopes are unchanged.
* Plaintext MCP requests are refused with `SECURITY_REQUIRED` while the mode is not
  `development`.
* Context fields (`executionId`, `correlationId`, bearer) travel inside the authenticated
  inner request.
* The MCP JSON-RPC channel is request/response. It does not use SSE; SSE endpoints used by
  product web UIs are outside this channel and remain bearer-protected (see limitations).

---

## 10. CORS

No wildcard is emitted. The browser UI is same-origin. Cross-origin access requires an
explicit allow-list:

* EVO HTTP: `evo.http.cors.origins`
* TRYST HTTP: `tryst.http.cors.origins`
* EVO-Studio HTTP: `dstudio.http.cors.origins`

Only an operator-configured literal `*` enables a wildcard; that is intentionally
conspicuous.

---

## 11. Operations and recovery

* Audit: `<identity-home>/security-audit.jsonl` (append-only, no secrets).
* Events: handshake ok/rejected, enrollment, enrollment token issued, revocation, root
  rotation, replay, downgrade, clock skew, decryption failure, session expiry, plaintext
  rejection.
* Restart: identities, trust and revocations reload from disk; sessions are ephemeral and
  the client rekeys.
* Revocation drops active sessions and blocks re-enrollment.
* Logs never contain private keys, shared secrets, session keys, enrollment tokens or
  bearer tokens.

---

## 12. Known limitations (implemented scope)

* Key storage is software-based (see §6).
* EVO-Studio (D-Studio) still uses its own plaintext TEIP server and MCP client; it is not
  covered by this build. Its TEIP server has independent code and would require a
  responder implementation or a shared TEIP-SEC library.
* Product web-UI SSE streams (for example EVO-Studio `/api/events`) remain bearer-protected
  HTTP streams; they are not wrapped in the TEIP-SEC envelope.
* TEIP-SEC is an application-layer protocol for TEIP peers; it is not a TLS replacement for
  arbitrary network traffic.
