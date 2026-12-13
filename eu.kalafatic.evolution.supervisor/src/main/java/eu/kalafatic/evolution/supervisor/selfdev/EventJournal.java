package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Append-only durable event journal (`events.jsonl`) owned by one session.
 *
 * <p>Events survive Supervisor restarts and UI reconnects. The sequence is
 * reconstructed from the journal on construction so new events continue the
 * numbering even after a crash.</p>
 */
public final class EventJournal {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final File journalFile;
    private final String sessionId;
    private long lastSequence;
    private final Object lock = new Object();

    public EventJournal(File sessionDir, String sessionId) {
        this.journalFile = new File(sessionDir, "events.jsonl");
        this.sessionId = sessionId;
        this.lastSequence = scanLastSequence();
    }

    public File getJournalFile() {
        return journalFile;
    }

    public long getLastSequence() {
        synchronized (lock) {
            return lastSequence;
        }
    }

    public SessionEvent append(SessionEventType type, String severity, String message) {
        return append(type, severity, message, null, null, null, null);
    }

    public SessionEvent append(SessionEventType type, String severity, String message,
                               String iterationId, String commandId, String taskId,
                               Map<String, Object> details) {
        synchronized (lock) {
            long sequence = ++lastSequence;
            SessionEvent event = SessionEvent.of(sequence, sessionId, type, severity, message,
                    iterationId, commandId, taskId, details);
            try {
                File parent = journalFile.getParentFile();
                if (parent != null) {
                    Files.createDirectories(parent.toPath());
                }
                String line = MAPPER.writeValueAsString(event.toMap()) + "\n";
                Files.writeString(journalFile.toPath(), line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                System.err.println("[SELF-DEV][EVENTS] Failed to append event: " + e.getMessage());
            }
            return event;
        }
    }

    public List<Map<String, Object>> read(long afterSequence, int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (!journalFile.exists()) {
            return result;
        }
        int effectiveLimit = limit <= 0 ? 500 : Math.min(limit, 5000);
        try {
            List<String> lines = Files.readAllLines(journalFile.toPath(), StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = MAPPER.readValue(line, Map.class);
                    Object seq = map.get("sequence");
                    long sequence = seq instanceof Number number ? number.longValue() : 0L;
                    if (sequence > afterSequence) {
                        result.add(map);
                        if (result.size() >= effectiveLimit) {
                            break;
                        }
                    }
                } catch (Exception ignored) {
                    // Skip a corrupt line; the rest of the journal remains readable.
                }
            }
        } catch (IOException e) {
            System.err.println("[SELF-DEV][EVENTS] Failed to read journal: " + e.getMessage());
        }
        return result;
    }

    private long scanLastSequence() {
        if (!journalFile.exists()) {
            return 0L;
        }
        long last = 0L;
        try {
            List<String> lines = Files.readAllLines(journalFile.toPath(), StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = MAPPER.readValue(line, Map.class);
                    Object seq = map.get("sequence");
                    if (seq instanceof Number number) {
                        last = Math.max(last, number.longValue());
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return last;
    }

    public static Map<String, Object> details(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }
}
