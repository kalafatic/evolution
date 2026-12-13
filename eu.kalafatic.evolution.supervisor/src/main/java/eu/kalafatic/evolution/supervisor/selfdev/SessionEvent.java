package eu.kalafatic.evolution.supervisor.selfdev;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** One durable SELF-DEV session event. */
public final class SessionEvent {

    private long sequence;
    private String eventId;
    private String sessionId;
    private String iterationId;
    private String timestamp;
    private String type;
    private String severity;
    private String message;
    private Map<String, Object> details = new LinkedHashMap<>();
    private String commandId;
    private String taskId;

    public SessionEvent() {
    }

    public static SessionEvent of(long sequence, String sessionId, SessionEventType type,
                                  String severity, String message, String iterationId,
                                  String commandId, String taskId, Map<String, Object> details) {
        SessionEvent event = new SessionEvent();
        event.sequence = sequence;
        event.eventId = "ev-" + UUID.randomUUID();
        event.sessionId = sessionId;
        event.iterationId = iterationId;
        event.timestamp = Instant.now().toString();
        event.type = type == null ? "UNKNOWN" : type.name();
        event.severity = severity == null || severity.isBlank()
                ? (type == null ? "INFO" : type.defaultSeverity())
                : severity;
        event.message = message;
        event.commandId = commandId;
        event.taskId = taskId;
        event.details = details == null ? new LinkedHashMap<>() : new LinkedHashMap<>(details);
        return event;
    }

    public long getSequence() {
        return sequence;
    }

    public String getEventId() {
        return eventId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public String getIterationId() {
        return iterationId;
    }

    public String getTimestamp() {
        return timestamp;
    }

    public String getType() {
        return type;
    }

    public String getSeverity() {
        return severity;
    }

    public String getMessage() {
        return message;
    }

    public Map<String, Object> getDetails() {
        return details;
    }

    public String getCommandId() {
        return commandId;
    }

    public String getTaskId() {
        return taskId;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("sequence", sequence);
        map.put("eventId", eventId);
        map.put("sessionId", sessionId);
        map.put("iterationId", iterationId);
        map.put("timestamp", timestamp);
        map.put("type", type);
        map.put("severity", severity);
        map.put("message", message);
        map.put("details", details);
        map.put("commandId", commandId);
        map.put("taskId", taskId);
        return map;
    }

    @SuppressWarnings("unchecked")
    public static SessionEvent fromMap(Map<String, Object> map) {
        SessionEvent event = new SessionEvent();
        event.sequence = longValue(map.get("sequence"));
        event.eventId = string(map.get("eventId"));
        event.sessionId = string(map.get("sessionId"));
        event.iterationId = string(map.get("iterationId"));
        event.timestamp = string(map.get("timestamp"));
        event.type = string(map.get("type"));
        event.severity = string(map.get("severity"));
        event.message = string(map.get("message"));
        Object details = map.get("details");
        if (details instanceof Map<?, ?> mapDetails) {
            event.details = new LinkedHashMap<>((Map<String, Object>) mapDetails);
        }
        event.commandId = string(map.get("commandId"));
        event.taskId = string(map.get("taskId"));
        return event;
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return value == null ? 0L : Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
