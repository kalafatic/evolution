package eu.kalafatic.evolution.controller.harness;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Normalized, harness-neutral execution event (Phase 3 supervision contract, §5.3).
 *
 * <p>Every external coding harness adapter translates its native output into these events so
 * that EVO's Developer Mode supervision layer can present a uniform execution stream
 * (planning, progress, file changes, build/test results, approval requests, completion)
 * regardless of the underlying harness protocol. Native harness metadata is preserved in
 * {@link #metadata()} so no diagnostic or audit information is discarded.</p>
 */
public final class HarnessEvent {

    /** Normalized event taxonomy shared by all coding-harness adapters. */
    public enum Type {
        TASK_ACCEPTED,
        SESSION_STARTED,
        PLANNING_STARTED,
        PLANNING_COMPLETED,
        EXECUTION_STARTED,
        PROGRESS_UPDATED,
        FILE_MODIFIED,
        COMMAND_EXECUTED,
        BUILD_COMPLETED,
        TESTS_COMPLETED,
        APPROVAL_REQUIRED,
        ERROR_OCCURRED,
        REWORK_STARTED,
        TASK_COMPLETED,
        TASK_CANCELLED
    }

    private final Type type;
    private final String message;
    private final Map<String, String> metadata;
    private final Instant timestamp;

    public HarnessEvent(Type type, String message, Map<String, String> metadata, Instant timestamp) {
        this.type = Objects.requireNonNull(type, "type must not be null");
        this.message = message != null ? message : "";
        this.metadata = metadata != null ? new LinkedHashMap<>(metadata) : new LinkedHashMap<>();
        this.timestamp = timestamp != null ? timestamp : Instant.now();
    }

    public static HarnessEvent of(Type type, String message) {
        return new HarnessEvent(type, message, Map.of(), Instant.now());
    }

    public static HarnessEvent of(Type type, String message, Map<String, String> metadata) {
        return new HarnessEvent(type, message, metadata, Instant.now());
    }

    public Type type() { return type; }
    public String message() { return message; }
    public Map<String, String> metadata() { return metadata; }
    public Instant timestamp() { return timestamp; }

    /** Metadata helper: attaches a native-harness detail without mutating the event. */
    public HarnessEvent withMetadata(String key, String value) {
        Map<String, String> merged = new LinkedHashMap<>(metadata);
        merged.put(key, value);
        return new HarnessEvent(type, message, merged, timestamp);
    }

    @Override
    public String toString() {
        return "HarnessEvent{" + type + "}: " + message + (metadata.isEmpty() ? "" : " " + metadata);
    }
}
