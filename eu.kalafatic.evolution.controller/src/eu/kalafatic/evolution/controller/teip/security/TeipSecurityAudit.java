package eu.kalafatic.evolution.controller.teip.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONObject;

/**
 * Append-only TEIP security audit log (TEIP-SEC 1.0 §14).
 *
 * <p>Security-relevant decisions are recorded without secrets: identity creation and
 * rotation, handshake success/rejection, downgrade rejection, replay detection, session
 * expiry, enrollment and revocation. The most recent events are also kept in memory so the
 * administration UI can display incidents without reading the file.</p>
 */
public final class TeipSecurityAudit {

    private static final int MAX_RECENT = 200;

    private final Path file;
    private final Deque<JSONObject> recent = new ConcurrentLinkedDeque<>();
    private final AtomicLong incidents = new AtomicLong();

    private TeipSecurityAudit(Path file) {
        this.file = file;
        if (file != null) {
            try {
                Files.createDirectories(file.getParent());
            } catch (IOException ignored) {
                // Logging failure must never break the security path.
            }
        }
    }

    public static TeipSecurityAudit at(Path identityHome) {
        return new TeipSecurityAudit(identityHome.toAbsolutePath().normalize()
                .resolve("security-audit.jsonl"));
    }

    /** A no-op audit sink used by unit tests and by callers that only need validation. */
    public static TeipSecurityAudit disabled() {
        return new TeipSecurityAudit(null);
    }

    public void event(String type, String subject, String detail) {
        JSONObject entry = new JSONObject();
        entry.put("at", Instant.now().toString());
        entry.put("type", type == null ? "UNKNOWN" : type);
        entry.put("subject", subject == null ? "" : subject);
        entry.put("detail", sanitize(detail));
        if (isIncident(type)) {
            incidents.incrementAndGet();
        }
        recent.addFirst(entry);
        while (recent.size() > MAX_RECENT) {
            recent.removeLast();
        }
        if (file != null) {
            try {
                Files.writeString(file, entry.toString() + System.lineSeparator(),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException ignored) {
                // Auditing is best-effort; the security decision already happened.
            }
        }
    }

    /** Number of recorded security incidents (rejections, replay, revocation). */
    public long incidentCount() {
        return incidents.get();
    }

    /** Recent events, newest first. */
    public List<JSONObject> recentEvents(int limit) {
        List<JSONObject> result = new ArrayList<>();
        int count = 0;
        for (JSONObject entry : recent) {
            if (count++ >= limit) {
                break;
            }
            result.add(entry);
        }
        return result;
    }

    private static boolean isIncident(String type) {
        return type != null && (type.contains("REJECTED") || type.contains("DENIED")
                || type.contains("REPLAY") || type.contains("REVOKED")
                || type.contains("FAILED") || type.contains("EXPIRED")
                || type.contains("SKEW"));
    }

    /**
     * Removes anything that could carry key material or bearer tokens. Only short,
     * human-readable status details are expected here.
     */
    private static String sanitize(String detail) {
        if (detail == null) {
            return "";
        }
        String value = detail.length() > 500 ? detail.substring(0, 500) : detail;
        value = value.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+", "$1***");
        value = value.replaceAll("(?i)(token[=:\\s]+)[A-Za-z0-9._~+/=-]{8,}", "$1***");
        return value;
    }
}
