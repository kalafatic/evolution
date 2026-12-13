package eu.kalafatic.evolution.supervisor.selfdev;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * Configurable runtime limits for a SELF-DEV session.
 *
 * <p>A value of {@code -1} means unlimited. {@code 0} is rejected: an unlimited
 * setting must never be silently interpreted as "zero iterations".</p>
 */
public final class SessionLimits {

    public static final int UNLIMITED = -1;

    private int maxIterations = UNLIMITED;
    private long maxSessionDurationSeconds = UNLIMITED;
    private long maxIterationDurationSeconds = 1800L;
    private int maxConsecutiveFailures = 3;
    private int maxRecoveryAttempts = 1;

    public SessionLimits() {
    }

    public static SessionLimits fromMap(Map<String, Object> map) {
        SessionLimits limits = new SessionLimits();
        if (map == null) {
            return limits;
        }
        limits.maxIterations = intValue(map.get("maxIterations"), limits.maxIterations);
        limits.maxSessionDurationSeconds = longValue(map.get("maxSessionDurationSeconds"),
                limits.maxSessionDurationSeconds);
        limits.maxIterationDurationSeconds = longValue(map.get("maxIterationDurationSeconds"),
                limits.maxIterationDurationSeconds);
        limits.maxConsecutiveFailures = intValue(map.get("maxConsecutiveFailures"),
                limits.maxConsecutiveFailures);
        limits.maxRecoveryAttempts = intValue(map.get("maxRecoveryAttempts"),
                limits.maxRecoveryAttempts);
        limits.validate();
        return limits;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("maxIterations", maxIterations);
        map.put("maxSessionDurationSeconds", maxSessionDurationSeconds);
        map.put("maxIterationDurationSeconds", maxIterationDurationSeconds);
        map.put("maxConsecutiveFailures", maxConsecutiveFailures);
        map.put("maxRecoveryAttempts", maxRecoveryAttempts);
        return map;
    }

    /** Applies a partial update and validates the result before mutating. */
    public void update(Map<String, Object> patch) {
        if (patch == null) {
            return;
        }
        SessionLimits copy = fromMap(toMap());
        if (patch.containsKey("maxIterations")) {
            copy.maxIterations = intValue(patch.get("maxIterations"), copy.maxIterations);
        }
        if (patch.containsKey("maxSessionDurationSeconds")) {
            copy.maxSessionDurationSeconds = longValue(patch.get("maxSessionDurationSeconds"),
                    copy.maxSessionDurationSeconds);
        }
        if (patch.containsKey("maxIterationDurationSeconds")) {
            copy.maxIterationDurationSeconds = longValue(patch.get("maxIterationDurationSeconds"),
                    copy.maxIterationDurationSeconds);
        }
        if (patch.containsKey("maxConsecutiveFailures")) {
            copy.maxConsecutiveFailures = intValue(patch.get("maxConsecutiveFailures"),
                    copy.maxConsecutiveFailures);
        }
        if (patch.containsKey("maxRecoveryAttempts")) {
            copy.maxRecoveryAttempts = intValue(patch.get("maxRecoveryAttempts"),
                    copy.maxRecoveryAttempts);
        }
        copy.validate();
        this.maxIterations = copy.maxIterations;
        this.maxSessionDurationSeconds = copy.maxSessionDurationSeconds;
        this.maxIterationDurationSeconds = copy.maxIterationDurationSeconds;
        this.maxConsecutiveFailures = copy.maxConsecutiveFailures;
        this.maxRecoveryAttempts = copy.maxRecoveryAttempts;
    }

    public void validate() {
        requireLimit("maxIterations", maxIterations);
        requireLimit("maxSessionDurationSeconds", maxSessionDurationSeconds);
        requireLimit("maxIterationDurationSeconds", maxIterationDurationSeconds);
        requireLimit("maxConsecutiveFailures", maxConsecutiveFailures);
        requireLimit("maxRecoveryAttempts", maxRecoveryAttempts);
    }

    private static void requireLimit(String name, long value) {
        if (value == 0) {
            throw new IllegalArgumentException(name + " must be greater than 0 or -1 for unlimited;"
                    + " 0 is ambiguous and is not accepted");
        }
        if (value < -1) {
            throw new IllegalArgumentException(name + " must be greater than 0 or -1 for unlimited");
        }
    }

    private static int intValue(Object value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer limit: " + value);
        }
    }

    private static long longValue(Object value, long fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid duration limit: " + value);
        }
    }

    public int getMaxIterations() {
        return maxIterations;
    }

    public void setMaxIterations(int maxIterations) {
        requireLimit("maxIterations", maxIterations);
        this.maxIterations = maxIterations;
    }

    public long getMaxSessionDurationSeconds() {
        return maxSessionDurationSeconds;
    }

    public void setMaxSessionDurationSeconds(long value) {
        requireLimit("maxSessionDurationSeconds", value);
        this.maxSessionDurationSeconds = value;
    }

    public long getMaxIterationDurationSeconds() {
        return maxIterationDurationSeconds;
    }

    public void setMaxIterationDurationSeconds(long value) {
        requireLimit("maxIterationDurationSeconds", value);
        this.maxIterationDurationSeconds = value;
    }

    public int getMaxConsecutiveFailures() {
        return maxConsecutiveFailures;
    }

    public void setMaxConsecutiveFailures(int value) {
        requireLimit("maxConsecutiveFailures", value);
        this.maxConsecutiveFailures = value;
    }

    public int getMaxRecoveryAttempts() {
        return maxRecoveryAttempts;
    }

    public void setMaxRecoveryAttempts(int value) {
        requireLimit("maxRecoveryAttempts", value);
        this.maxRecoveryAttempts = value;
    }

    @JsonIgnore
    public boolean isIterationsUnlimited() {
        return maxIterations == UNLIMITED;
    }

    @JsonIgnore
    public boolean isDurationUnlimited() {
        return maxSessionDurationSeconds == UNLIMITED;
    }
}
