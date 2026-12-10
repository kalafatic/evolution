> **SUPERSEDED by `TEIP-SEC-1.1.md`.** This document describes the 1.0
> implementation and is retained for historical context only.

# TEIP-SEC 1.0 — Automatic Post-Quantum Security for TEIP

Status: **IMPLEMENTED** (EVO responder + EVO client + TRYST client). See the final
implementation report for the verification matrix.

## 1. Purpose and scope

TEIP 1.1 is an HTTP protocol. Before TEIP-SEC it relied on a bearer token only; payloads
were readable by any network intermediary. TEIP-SEC adds an application-layer security
envelope so that **every TEIP endpoint is protected automatically**, with no certificate,
key or trust file ever managed by an operator.

TEIP-SEC is carried by two additional TEIP endpoints:

| Endpoint | Purpose |
|---|---|
| `POST /teip/v1/secure/handshake` | Hybrid post-quantum handshake, identity authentication, session establishment |
| `POST /teip/v1/secure/request` | Authenticated, encrypted envelope for any TEIP operation |
| `GET /teip/v1/security` | Security status (secure mode: only inside an envelope) |

The envelope is applied at the TEIP endpoints themselves. A proxy, tunnel or load balancer
between the peers sees only ciphertext, so this is **end-to-end between the two TEIP
peers**, not transport-only protection. An intermediary that terminates a TEIP endpoint is
a peer by definition and can read the payload; nothing here claims otherwise.

## 2. Algorithms

| Function | Algorithm | Standard |
|---|---|---|
| KEM | ML-KEM-768 | NIST FIPS 203 |
| Classical key agreement | X25519 | RFC 7748 |
| Signatures | ML-DSA-65 | NIST FIPS 204 |
| AEAD | AES-256-GCM | NIST SP 800-38D |
| KDF | HKDF-SHA-384 (HmacSHA384) | RFC 5869 |

All primitives come from the standard JDK 25 JCA providers (SUN, SunEC, SunJCE). No
cryptographic mathematics is implemented in this repository and no new dependency was
added. HKDF is the RFC construction over the standard HMAC provider.

The hybrid secret is `ML-KEM shared secret || X25519 shared secret`, mixed with both
nonces through HKDF-SHA-384 into independent client→server and server→client AES-256-GCM
keys. There is no classical-only fallback: if ML-KEM or X25519 is unavailable the
handshake fails.

## 3. Security modes

Configured by `evo.teip.security.mode` (EVO) / `tryst.teip.security.mode` (TRYST), or the
`TEIP_SECURITY_MODE` environment variable.

| Mode | Secure envelope | Plaintext | Session lifetime | Bearer token |
|---|---|---|---|---|
| `development` | optional | allowed **only** with a token or explicit loopback dev opt-out | 15 min | if configured |
| `standard` (default) | **mandatory** | refused with `SECURITY_REQUIRED` (403) | 5 min | if configured |
| `high-security` | **mandatory** | refused | 60 s, 100 messages/rekey | **mandatory** |

Nothing ever downgrades a mode. An invalid mode value fails closed at startup. A plaintext
request in `standard`/`high-security` is refused, recorded as a `DOWNGRADE_REJECTED` audit
event, and the response explains that the peer must be updated or the migration mode
enabled explicitly.

`development` is the only migration mode and must be set explicitly; it still requires the
bearer token (or the existing explicit loopback dev opt-out), so it never means "open".

## 4. Identities

- Every component gets its own ML-DSA-65 signing key and X25519 exchange key.
- The installation root is created automatically on first server start and signs each
  component identity document (id, keys, serial, validity window, role, issuer).
- Private keys are stored encrypted at rest with AES-256-GCM. The storage key is derived
  with HKDF-SHA-384 from a random 32-byte installation secret kept in a `0600` file inside
  a `0700` directory.
- This is the documented **software fallback**. It is not TPM- or PKCS#11-backed; the
  provider boundary allows such a backend to replace the store without changing the
  protocol.
- Identity validity is 365 days; `loadOrCreate` rotates automatically before expiration,
  preserving the identity id and incrementing the serial.

Default location: `~/.evo/teip` (shared by local EVO and TRYST components), overridable with
`evo.teip.identity.home` / `TEIP_IDENTITY_HOME`.

## 5. Trust and zero-touch enrollment

Two explicit enrollment authorities exist:

1. **Local installation token** — `trust/local-enrollment.token`, created automatically
   with `0600` permissions. It is readable only by the OS account that owns the identity
   home, which is the documented local trust boundary. It lets local EVO and TRYST
   components connect with zero manual steps.
2. **Operator-configured remote token** — `evo.teip.enrollment.token` /
   `TEIP_ENROLLMENT_TOKEN`. Required for a node on another host that cannot read the
   installation home.

An unknown peer is never trusted automatically. It must prove possession of its private
key (handshake signature) **and** present one of the tokens above. A node id already
enrolled with a different key is refused until it is revoked; a revoked node cannot
re-enroll. Each enrollment and rejection is recorded in the audit log.

The client verifies the responder against the pinned installation root
(`trust/installation-root.json`). For a remote installation that root file must be
provisioned out of band; this is the only provisioning step and it is a public identity,
not a private key or a certificate.

## 6. Replay, downgrade and tamper protection

- Every request envelope carries a fresh 12-byte GCM nonce and a timestamp.
- The GCM AAD binds the session id, the nonce and the timestamp; the response AAD binds the
  request nonce and the response nonce.
- The responder remembers request nonces until session expiry; a duplicate is rejected with
  `SECURITY_REPLAY`.
- Timestamps outside the mode's clock-skew window are rejected with `SECURITY_CLOCK_SKEW`.
- Any modification of the envelope, session id, nonce or timestamp fails AEAD
  authentication with `SECURITY_DECRYPTION_FAILED`.
- Sessions are rekeyed by lifetime and message count; the client re-handshakes
  automatically when the responder reports `SECURITY_SESSION_EXPIRED`.

## 7. Revocation and recovery

- `TeipSecureServer.revoke(nodeId, reason)` records a permanent revocation, persists it,
  and drops the node's active sessions.
- High-security mode re-reads persisted revocation state on every request; the other modes
  re-read it on unknown peers and on revocation operations.
- `POST /teip/v1/security/revoke` (inside a secure envelope, locally trusted peer only)
  exposes the same operation to administration tooling.
- Restart recovery: identities and trust are file-backed and reloaded; sessions are
  intentionally ephemeral and the client rekeys on the first request after a restart.

## 8. Configuration

| Property | Environment | Default |
|---|---|---|
| `evo.teip.security.mode` | `TEIP_SECURITY_MODE` | `standard` |
| `evo.teip.identity.home` | `TEIP_IDENTITY_HOME` | `~/.evo/teip` |
| `evo.teip.enrollment.token` | `TEIP_ENROLLMENT_TOKEN` | none (local token only) |
| `evo.teip.auth.token` | `TEIP_AUTH_TOKEN` | none (required in `high-security`) |
| `evo.teip.devMode` | — | false (explicit loopback plaintext opt-out, `development` only) |
| `tryst.teip.security.mode` | `TEIP_SECURITY_MODE` | `standard` |
| `tryst.teip.identity.home` | `TEIP_IDENTITY_HOME` | `~/.evo/teip` |
| `tryst.teip.enrollment.token` | `TEIP_ENROLLMENT_TOKEN` | none (local token only) |

No certificate, PEM file or manual key is used anywhere.

## 9. Migration

1. Update all TEIP peers to a TEIP-SEC capable build (EVO and TRYST in this change).
2. Local peers on the same installation connect automatically (shared identity home and
   local token).
3. Remote peers need the public installation root pinned once.
4. If an un-updated peer must be supported temporarily, set the migration mode explicitly:
   `-Devo.teip.security.mode=development` (or `TEIP_SECURITY_MODE=development`). The bearer
   token remains enforced. This is recorded and visible in the security status.

There is no automatic weakening. A peer that does not support TEIP-SEC receives a clear
`SECURITY_REQUIRED` error naming the property to set for an intentional migration.

## 10. Administration

The TEIP administration page (`teip.html` / Teip Protocol page) shows a **TEIP Security**
card: mode, protection state, component identity, algorithms, trusted node count, active
sessions, revoked identities, incident count, recent security events and the identity store
location. `GET /teip/v1/security` returns the same data as JSON (inside the secure envelope
in secure modes).

## 11. Diagnostics

Audit log: `<identity-home>/security-audit.jsonl` (append-only, no secrets). Event types
include `IDENTITY_READY`, `HANDSHAKE_OK`, `HANDSHAKE_REJECTED`, `NODE_ENROLLED`,
`ENROLLMENT_REJECTED`, `DOWNGRADE_REJECTED`, `REPLAY_DETECTED`, `CLOCK_SKEW_REJECTED`,
`DECRYPTION_REJECTED`, `SESSION_EXPIRED`, `NODE_REVOKED`, `SESSIONS_DROPPED`,
`TRUST_PERSISTENCE_FAILED`.

## 12. Known limitations

- At-rest key protection is software-based (OS file permissions + AES-256-GCM). TPM/HSM
  support is a provider extension, not implemented.
- The MCP transport between EVO and TRYST (`/tryst/api/mcp`) is a separate protocol and is
  **not** covered by this TEIP-SEC envelope in this change. It must be secured by the same
  envelope or by TLS in a follow-up; it is never claimed as protected here.
- The handshake is an application-layer 1-RTT exchange, not TLS. It provides the same
  confidentiality/authentication goals for TEIP peers but it is not a TLS replacement for
  other network traffic.
- TRYST's client implementation is an independent protocol implementation; interoperability
  is verified by a cross-product probe (see the implementation report), not by a shared
  library.
