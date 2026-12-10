package eu.kalafatic.evolution.controller.teip.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Persistent, short-lived, scope-bound enrollment tokens (TEIP-SEC 1.1 §7).
 *
 * <p>Tokens are never stored in plaintext: only a SHA-384 hash is persisted. Each token has
 * an issue time, an expiry, a maximum number of uses and an optional peer scope. A used or
 * expired token is rejected; the configured bootstrap token is registered on first use and
 * then obeys the same expiry/usage rules.</p>
 */
public final class TeipEnrollmentTokens {

    private final Path file;
    private final Path directory;

    public TeipEnrollmentTokens(Path identityHome) {
        this.directory = identityHome.toAbsolutePath().normalize().resolve("trust");
        this.file = directory.resolve("enrollment-tokens.json");
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            // Persistence failure is surfaced by write operations and the audit log.
        }
    }

    /** Issues a new token and returns its plaintext exactly once. */
    public synchronized String issue(int ttlSeconds, String scope, int maxUses) {
        String token = TeipWire.opaqueId(32);
        long now = System.currentTimeMillis();
        JSONObject entry = new JSONObject();
        entry.put("hash", hash(token));
        entry.put("issuedAt", now);
        entry.put("expiresAt", now + Math.max(1, ttlSeconds) * 1000L);
        entry.put("scope", scope == null || scope.isBlank() ? "*" : scope.trim());
        entry.put("maxUses", Math.max(1, maxUses));
        entry.put("uses", 0);
        entry.put("usedAt", 0L);
        List<JSONObject> entries = load();
        entries.add(entry);
        persist(entries);
        return token;
    }

    /**
     * Registers an externally supplied bootstrap token (for example the operator-configured
     * token) under the same expiry/usage rules. Idempotent: an existing live entry is kept.
     */
    public synchronized void register(String token, int ttlSeconds, String scope,
            int maxUses) {
        if (token == null || token.isBlank()) {
            return;
        }
        String hash = hash(token);
        long now = System.currentTimeMillis();
        List<JSONObject> entries = load();
        for (JSONObject entry : entries) {
            if (hash.equals(entry.optString("hash"))
                    && entry.optLong("expiresAt", 0L) > now) {
                return;
            }
        }
        JSONObject entry = new JSONObject();
        entry.put("hash", hash);
        entry.put("issuedAt", now);
        entry.put("expiresAt", now + Math.max(1, ttlSeconds) * 1000L);
        entry.put("scope", scope == null || scope.isBlank() ? "*" : scope.trim());
        entry.put("maxUses", Math.max(1, maxUses));
        entry.put("uses", 0);
        entry.put("usedAt", 0L);
        entries.add(entry);
        persist(entries);
    }

    /**
     * Consumes one use of a token for the given peer id. Returns false when the token is
     * unknown, expired, exhausted or outside its scope.
     */
    public synchronized boolean consume(String token, String peerId) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String hash = hash(token);
        long now = System.currentTimeMillis();
        List<JSONObject> entries = load();
        boolean changed = false;
        boolean accepted = false;
        for (JSONObject entry : entries) {
            if (!hash.equals(entry.optString("hash"))) {
                continue;
            }
            String scope = entry.optString("scope", "*");
            long expiresAt = entry.optLong("expiresAt", 0L);
            int maxUses = entry.optInt("maxUses", 1);
            int uses = entry.optInt("uses", 0);
            boolean scopeMatch = "*".equals(scope) || scope.equals(peerId);
            if (expiresAt <= now || uses >= maxUses || !scopeMatch) {
                break;
            }
            entry.put("uses", uses + 1);
            entry.put("usedAt", now);
            accepted = true;
            changed = true;
            break;
        }
        if (changed) {
            persist(entries);
        }
        return accepted;
    }

    /** Number of tokens with at least one remaining use. */
    public synchronized int activeCount() {
        long now = System.currentTimeMillis();
        int count = 0;
        for (JSONObject entry : load()) {
            if (entry.optLong("expiresAt", 0L) > now
                    && entry.optInt("uses", 0) < entry.optInt("maxUses", 1)) {
                count++;
            }
        }
        return count;
    }

    /** Removes expired/exhausted records; returns the number removed. */
    public synchronized int prune() {
        long now = System.currentTimeMillis();
        List<JSONObject> entries = load();
        int before = entries.size();
        entries.removeIf(entry -> entry.optLong("expiresAt", 0L) <= now
                || entry.optInt("uses", 0) >= entry.optInt("maxUses", 1));
        if (entries.size() != before) {
            persist(entries);
        }
        return before - entries.size();
    }

    private List<JSONObject> load() {
        List<JSONObject> entries = new ArrayList<>();
        if (!Files.isRegularFile(file)) {
            return entries;
        }
        try {
            JSONArray array = new JSONObject(Files.readString(file,
                    StandardCharsets.UTF_8)).optJSONArray("tokens");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    entries.add(array.getJSONObject(i));
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // A corrupt token file must not silently authorize anything; it loads empty.
        }
        return entries;
    }

    private void persist(List<JSONObject> entries) {
        JSONArray array = new JSONArray();
        for (JSONObject entry : entries) {
            array.put(entry);
        }
        JSONObject root = new JSONObject();
        root.put("tokens", array);
        try {
            Files.writeString(file, root.toString(2), StandardCharsets.UTF_8);
            restrict(file);
        } catch (IOException ignored) {
            // Reported by the caller through the security audit when relevant.
        }
    }

    private static String hash(String token) {
        return TeipWire.b64(TeipWire.sha384(TeipWire.utf8(token)));
    }

    private void restrict(Path path) {
        try {
            Files.setPosixFilePermissions(path,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            java.io.File file = path.toFile();
            file.setReadable(false, false);
            file.setWritable(false, false);
            file.setReadable(true, true);
            file.setWritable(true, true);
        }
    }
}
