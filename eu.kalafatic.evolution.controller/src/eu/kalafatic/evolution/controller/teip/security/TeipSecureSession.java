package eu.kalafatic.evolution.controller.teip.security;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.crypto.SecretKey;

/**
 * An established TEIP-SEC session. Two directional AEAD keys are derived during the
 * handshake, so request and response confidentiality are independent.
 *
 * <p>Replay protection is per session: every request envelope carries a fresh nonce which
 * is remembered until the session expires. Message counters enforce automatic rekeying.</p>
 */
public final class TeipSecureSession {

    private final String sessionId;
    private final String peerId;
    private final String service;
    private final TeipSecurityMode mode;
    private final SecretKey clientToServerKey;
    private final SecretKey serverToClientKey;
    private final long createdAt;
    private final long expiresAt;
    private final AtomicLong messages = new AtomicLong();
    private final Map<String, Long> seenNonces = new ConcurrentHashMap<>();

    public TeipSecureSession(String sessionId, String peerId, String service,
            TeipSecurityMode mode, SecretKey clientToServerKey,
            SecretKey serverToClientKey, long createdAt, long expiresAt) {
        this.sessionId = sessionId;
        this.peerId = peerId;
        this.service = service;
        this.mode = mode;
        this.clientToServerKey = clientToServerKey;
        this.serverToClientKey = serverToClientKey;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
    }

    public String sessionId() {
        return sessionId;
    }

    public String peerId() {
        return peerId;
    }

    /** The single protected service this session is bound to (teip, mcp, …). */
    public String service() {
        return service;
    }

    public TeipSecurityMode mode() {
        return mode;
    }

    public SecretKey clientToServerKey() {
        return clientToServerKey;
    }

    public SecretKey serverToClientKey() {
        return serverToClientKey;
    }

    public long createdAt() {
        return createdAt;
    }

    public long expiresAt() {
        return expiresAt;
    }

    public long messageCount() {
        return messages.get();
    }

    public boolean isExpired(long now) {
        return now >= expiresAt;
    }

    public boolean needsRekey(long now, int maxMessages) {
        return isExpired(now) || messages.get() >= maxMessages;
    }

    public void touch() {
        messages.incrementAndGet();
    }

    /**
     * Records a request nonce. Returns false when the nonce was already seen (a replayed
     * or duplicated envelope).
     */
    public boolean rememberNonce(String nonce, long ttlMillis) {
        long now = System.currentTimeMillis();
        evictExpiredNonces(now);
        Long previous = seenNonces.putIfAbsent(nonce, now + ttlMillis);
        return previous == null;
    }

    public void clearNonces() {
        seenNonces.clear();
    }

    private void evictExpiredNonces(long now) {
        seenNonces.entrySet().removeIf(entry -> entry.getValue() < now);
    }
}
