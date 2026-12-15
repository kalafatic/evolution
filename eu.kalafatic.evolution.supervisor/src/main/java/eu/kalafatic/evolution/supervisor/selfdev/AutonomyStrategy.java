package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Explicit autonomous-discovery strategy for one SELF-DEV session.
 *
 * <p>Autonomy is opt-in. When disabled, the session behaves exactly like the
 * Phase 2 engine: it only executes tasks submitted by the user. When enabled,
 * the session observes evidence, plans with EVO and selects eligible tasks
 * automatically, but never invents work and never pushes.</p>
 *
 * <p>Persisted as {@code strategy.json} next to {@code session.json}.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class AutonomyStrategy {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FILE_NAME = "strategy.json";

    private boolean enabled;
    private boolean autoPlan = true;
    private boolean allowOptimization = true;
    private boolean allowRefactoring = true;
    private int maxDiscoveredTasksPerCycle = 8;
    private int maxPlanningAttemptsPerCycle = 3;
    private int maxPlanningAttempts = 3;
    private int maxTaskAttempts = 2;
    private double minimumPriority = 0.0;
    private long planningTimeoutSeconds = 600L;

    public static AutonomyStrategy load(File sessionDir) {
        if (sessionDir == null) {
            return new AutonomyStrategy();
        }
        File file = new File(sessionDir, FILE_NAME);
        if (!file.exists()) {
            return new AutonomyStrategy();
        }
        try {
            AutonomyStrategy strategy = MAPPER.readValue(file, AutonomyStrategy.class);
            strategy.validate();
            return strategy;
        } catch (Exception e) {
            System.err.println("[SELF-DEV][AUTONOMY] Failed to load strategy: " + e.getMessage());
            return new AutonomyStrategy();
        }
    }

    public synchronized void save(File sessionDir) throws IOException {
        if (sessionDir == null) {
            throw new IOException("Session directory is required to persist the strategy");
        }
        validate();
        Files.createDirectories(sessionDir.toPath());
        Path target = new File(sessionDir, FILE_NAME).toPath();
        Path temp = new File(sessionDir, FILE_NAME + ".tmp").toPath();
        Files.writeString(temp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(this),
                StandardCharsets.UTF_8);
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public synchronized void saveQuietly(File sessionDir) {
        try {
            save(sessionDir);
        } catch (IOException e) {
            System.err.println("[SELF-DEV][AUTONOMY] Failed to persist strategy: " + e.getMessage());
        }
    }

    /** Applies a partial update and validates the result before mutating. */
    public synchronized void update(Map<String, Object> patch) {
        if (patch == null) {
            return;
        }
        AutonomyStrategy copy = fromMap(toMap());
        if (patch.containsKey("enabled")) {
            copy.enabled = booleanValue(patch.get("enabled"), copy.enabled);
        }
        if (patch.containsKey("autoPlan")) {
            copy.autoPlan = booleanValue(patch.get("autoPlan"), copy.autoPlan);
        }
        if (patch.containsKey("allowOptimization")) {
            copy.allowOptimization = booleanValue(patch.get("allowOptimization"), copy.allowOptimization);
        }
        if (patch.containsKey("allowRefactoring")) {
            copy.allowRefactoring = booleanValue(patch.get("allowRefactoring"), copy.allowRefactoring);
        }
        if (patch.containsKey("maxDiscoveredTasksPerCycle")) {
            copy.maxDiscoveredTasksPerCycle = intValue(patch.get("maxDiscoveredTasksPerCycle"),
                    copy.maxDiscoveredTasksPerCycle);
        }
        if (patch.containsKey("maxPlanningAttemptsPerCycle")) {
            copy.maxPlanningAttemptsPerCycle = intValue(patch.get("maxPlanningAttemptsPerCycle"),
                    copy.maxPlanningAttemptsPerCycle);
        }
        if (patch.containsKey("maxPlanningAttempts")) {
            copy.maxPlanningAttempts = intValue(patch.get("maxPlanningAttempts"),
                    copy.maxPlanningAttempts);
        }
        if (patch.containsKey("maxTaskAttempts")) {
            copy.maxTaskAttempts = intValue(patch.get("maxTaskAttempts"), copy.maxTaskAttempts);
        }
        if (patch.containsKey("minimumPriority")) {
            copy.minimumPriority = doubleValue(patch.get("minimumPriority"), copy.minimumPriority);
        }
        if (patch.containsKey("planningTimeoutSeconds")) {
            copy.planningTimeoutSeconds = longValue(patch.get("planningTimeoutSeconds"),
                    copy.planningTimeoutSeconds);
        }
        copy.validate();
        this.enabled = copy.enabled;
        this.autoPlan = copy.autoPlan;
        this.allowOptimization = copy.allowOptimization;
        this.allowRefactoring = copy.allowRefactoring;
        this.maxDiscoveredTasksPerCycle = copy.maxDiscoveredTasksPerCycle;
        this.maxPlanningAttemptsPerCycle = copy.maxPlanningAttemptsPerCycle;
        this.maxPlanningAttempts = copy.maxPlanningAttempts;
        this.maxTaskAttempts = copy.maxTaskAttempts;
        this.minimumPriority = copy.minimumPriority;
        this.planningTimeoutSeconds = copy.planningTimeoutSeconds;
    }

    public void validate() {
        requirePositive("maxDiscoveredTasksPerCycle", maxDiscoveredTasksPerCycle, 1, 64);
        requirePositive("maxPlanningAttemptsPerCycle", maxPlanningAttemptsPerCycle, 1, 32);
        requirePositive("maxPlanningAttempts", maxPlanningAttempts, 1, 32);
        requirePositive("maxTaskAttempts", maxTaskAttempts, 1, 16);
        if (minimumPriority < 0.0) {
            throw new IllegalArgumentException("minimumPriority must not be negative");
        }
        if (planningTimeoutSeconds <= 0L || planningTimeoutSeconds > 86_400L) {
            throw new IllegalArgumentException(
                    "planningTimeoutSeconds must be between 1 and 86400 seconds");
        }
    }

    private static void requirePositive(String name, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", enabled);
        map.put("autoPlan", autoPlan);
        map.put("allowOptimization", allowOptimization);
        map.put("allowRefactoring", allowRefactoring);
        map.put("maxDiscoveredTasksPerCycle", maxDiscoveredTasksPerCycle);
        map.put("maxPlanningAttemptsPerCycle", maxPlanningAttemptsPerCycle);
        map.put("maxPlanningAttempts", maxPlanningAttempts);
        map.put("maxTaskAttempts", maxTaskAttempts);
        map.put("minimumPriority", minimumPriority);
        map.put("planningTimeoutSeconds", planningTimeoutSeconds);
        return map;
    }

    public static AutonomyStrategy fromMap(Map<String, Object> map) {
        AutonomyStrategy strategy = new AutonomyStrategy();
        if (map == null) {
            return strategy;
        }
        if (map.containsKey("enabled")) {
            strategy.enabled = booleanValue(map.get("enabled"), strategy.enabled);
        }
        if (map.containsKey("autoPlan")) {
            strategy.autoPlan = booleanValue(map.get("autoPlan"), strategy.autoPlan);
        }
        if (map.containsKey("allowOptimization")) {
            strategy.allowOptimization = booleanValue(map.get("allowOptimization"),
                    strategy.allowOptimization);
        }
        if (map.containsKey("allowRefactoring")) {
            strategy.allowRefactoring = booleanValue(map.get("allowRefactoring"),
                    strategy.allowRefactoring);
        }
        if (map.containsKey("maxDiscoveredTasksPerCycle")) {
            strategy.maxDiscoveredTasksPerCycle = intValue(map.get("maxDiscoveredTasksPerCycle"),
                    strategy.maxDiscoveredTasksPerCycle);
        }
        if (map.containsKey("maxPlanningAttemptsPerCycle")) {
            strategy.maxPlanningAttemptsPerCycle = intValue(
                    map.get("maxPlanningAttemptsPerCycle"),
                    strategy.maxPlanningAttemptsPerCycle);
        }
        if (map.containsKey("maxPlanningAttempts")) {
            strategy.maxPlanningAttempts = intValue(map.get("maxPlanningAttempts"),
                    strategy.maxPlanningAttempts);
        }
        if (map.containsKey("maxTaskAttempts")) {
            strategy.maxTaskAttempts = intValue(map.get("maxTaskAttempts"),
                    strategy.maxTaskAttempts);
        }
        if (map.containsKey("minimumPriority")) {
            strategy.minimumPriority = doubleValue(map.get("minimumPriority"),
                    strategy.minimumPriority);
        }
        if (map.containsKey("planningTimeoutSeconds")) {
            strategy.planningTimeoutSeconds = longValue(map.get("planningTimeoutSeconds"),
                    strategy.planningTimeoutSeconds);
        }
        strategy.validate();
        return strategy;
    }

    /**
     * Extracts strategy settings from a START/command payload. Both a nested
     * {@code strategy}/{@code autonomy} object and flat keys are accepted.
     */
    public static Map<String, Object> patchFromPayload(Map<String, Object> payload) {
        Map<String, Object> patch = new LinkedHashMap<>();
        if (payload == null) {
            return patch;
        }
        copyNested(patch, payload.get("strategy"));
        copyNested(patch, payload.get("autonomy"));
        if (payload.containsKey("autonomyEnabled")) {
            patch.put("enabled", payload.get("autonomyEnabled"));
        }
        for (String key : List.of("enabled", "autoPlan", "allowOptimization", "allowRefactoring",
                "maxDiscoveredTasksPerCycle", "maxPlanningAttemptsPerCycle", "maxPlanningAttempts",
                "maxTaskAttempts", "minimumPriority", "planningTimeoutSeconds")) {
            if (payload.containsKey(key)) {
                patch.put(key, payload.get(key));
            }
        }
        return patch;
    }

    private static void copyNested(Map<String, Object> target, Object value) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    target.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public boolean isAutoPlan() { return autoPlan; }
    public void setAutoPlan(boolean autoPlan) { this.autoPlan = autoPlan; }

    public boolean isAllowOptimization() { return allowOptimization; }
    public void setAllowOptimization(boolean allowOptimization) { this.allowOptimization = allowOptimization; }

    public boolean isAllowRefactoring() { return allowRefactoring; }
    public void setAllowRefactoring(boolean allowRefactoring) { this.allowRefactoring = allowRefactoring; }

    public int getMaxDiscoveredTasksPerCycle() { return maxDiscoveredTasksPerCycle; }
    public void setMaxDiscoveredTasksPerCycle(int value) { this.maxDiscoveredTasksPerCycle = value; }

    public int getMaxPlanningAttemptsPerCycle() { return maxPlanningAttemptsPerCycle; }
    public void setMaxPlanningAttemptsPerCycle(int value) { this.maxPlanningAttemptsPerCycle = value; }

    public int getMaxPlanningAttempts() { return maxPlanningAttempts; }
    public void setMaxPlanningAttempts(int value) { this.maxPlanningAttempts = value; }

    public int getMaxTaskAttempts() { return maxTaskAttempts; }
    public void setMaxTaskAttempts(int value) { this.maxTaskAttempts = value; }

    public double getMinimumPriority() { return minimumPriority; }
    public void setMinimumPriority(double value) { this.minimumPriority = value; }

    public long getPlanningTimeoutSeconds() { return planningTimeoutSeconds; }
    public void setPlanningTimeoutSeconds(long value) { this.planningTimeoutSeconds = value; }

    private static boolean booleanValue(Object value, boolean fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        return Boolean.parseBoolean(String.valueOf(value).trim());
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
            throw new IllegalArgumentException("Invalid integer strategy value: " + value);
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
            throw new IllegalArgumentException("Invalid duration strategy value: " + value);
        }
    }

    private static double doubleValue(Object value, double fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid numeric strategy value: " + value);
        }
    }
}
