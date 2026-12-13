package eu.kalafatic.evolution.supervisor.selfdev;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** One durable, idempotent SELF-DEV session command. */
public final class SelfDevCommand {

    public enum Type {
        START,
        SUBMIT_TASK,
        CONTINUE,
        PAUSE,
        RESUME,
        STOP,
        CANCEL_ITERATION,
        STATUS,
        HISTORY,
        DIFF,
        LOGS,
        LIMITS,
        FINALIZE,
        PUSH,
        ACCEPT_ITERATION,
        REJECT_ITERATION,
        DISCOVER,
        BACKLOG,
        PROBLEMS,
        PLAN,
        APPROVE_TASK,
        STRATEGY,
        SET_STRATEGY
    }

    public enum Status {
        RECEIVED,
        ACCEPTED,
        COMPLETED,
        REJECTED,
        FAILED,
        UNKNOWN
    }

    private String commandId;
    private String sessionId;
    private Type type;
    private String idempotencyKey;
    private String createdAt;
    private String updatedAt;
    private Status status = Status.RECEIVED;
    private String message;
    private Map<String, Object> payload = new LinkedHashMap<>();
    private Map<String, Object> result = new LinkedHashMap<>();

    public static SelfDevCommand create(String sessionId, Type type, Map<String, Object> payload,
                                        String idempotencyKey) {
        SelfDevCommand command = new SelfDevCommand();
        command.commandId = "cmd-" + UUID.randomUUID();
        command.sessionId = sessionId;
        command.type = type;
        command.idempotencyKey = idempotencyKey;
        command.createdAt = Instant.now().toString();
        command.updatedAt = command.createdAt;
        command.payload = payload == null ? new LinkedHashMap<>() : new LinkedHashMap<>(payload);
        return command;
    }

    public String getCommandId() {
        return commandId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public Type getType() {
        return type;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
        this.updatedAt = Instant.now().toString();
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
        this.updatedAt = Instant.now().toString();
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public Map<String, Object> getResult() {
        return result;
    }

    public void setResult(Map<String, Object> result) {
        this.result = result == null ? new LinkedHashMap<>() : new LinkedHashMap<>(result);
        this.updatedAt = Instant.now().toString();
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("commandId", commandId);
        map.put("sessionId", sessionId);
        map.put("type", type == null ? null : type.name());
        map.put("idempotencyKey", idempotencyKey);
        map.put("createdAt", createdAt);
        map.put("updatedAt", updatedAt);
        map.put("status", status == null ? null : status.name());
        map.put("message", message);
        map.put("payload", payload);
        map.put("result", result);
        return map;
    }

    @SuppressWarnings("unchecked")
    public static SelfDevCommand fromMap(Map<String, Object> map) {
        SelfDevCommand command = new SelfDevCommand();
        command.commandId = string(map.get("commandId"));
        command.sessionId = string(map.get("sessionId"));
        command.type = enumValue(Type.class, string(map.get("type")));
        command.idempotencyKey = string(map.get("idempotencyKey"));
        command.createdAt = string(map.get("createdAt"));
        command.updatedAt = string(map.get("updatedAt"));
        command.status = enumValue(Status.class, string(map.get("status")));
        command.message = string(map.get("message"));
        Object payload = map.get("payload");
        if (payload instanceof Map<?, ?> payloadMap) {
            command.payload = new LinkedHashMap<>((Map<String, Object>) payloadMap);
        }
        Object result = map.get("result");
        if (result instanceof Map<?, ?> resultMap) {
            command.result = new LinkedHashMap<>((Map<String, Object>) resultMap);
        }
        return command;
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
