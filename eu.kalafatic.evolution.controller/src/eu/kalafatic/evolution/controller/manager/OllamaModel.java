package eu.kalafatic.evolution.controller.manager;

/**
 * Represents a model available in Ollama.
 */
public class OllamaModel {
    private String name;
    private long size;
    private String modifiedAt;

    public OllamaModel(String name, long size) {
        this(name, size, "");
    }

    public OllamaModel(String name, long size, String modifiedAt) {
        this.name = name;
        this.size = size;
        this.modifiedAt = modifiedAt;
    }

    public String getName() {
        return name;
    }

    public long getSize() {
        return size;
    }

    public String getModifiedAt() {
        return modifiedAt;
    }

    /**
     * Parses the Ollama {@code modified_at} timestamp into epoch millis; returns
     * {@code 0} when the value is missing or unparseable.
     */
    public long getModifiedAtMillis() {
        if (modifiedAt == null || modifiedAt.isBlank()) {
            return 0L;
        }
        String value = modifiedAt.trim();
        try {
            return java.time.OffsetDateTime.parse(value).toInstant().toEpochMilli();
        } catch (Exception ignored) {
            // Try the remaining supported forms below.
        }
        try {
            return java.time.Instant.parse(value).toEpochMilli();
        } catch (Exception ignored) {
            // Fall through to the lenient local date-time parser.
        }
        try {
            String cleaned = value;
            if (cleaned.contains(".")) {
                cleaned = cleaned.substring(0, cleaned.indexOf('.'));
            }
            if (cleaned.endsWith("Z")) {
                cleaned = cleaned.substring(0, cleaned.length() - 1);
            }
            return java.time.LocalDateTime.parse(cleaned.replace(' ', 'T'))
                    .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception ignored) {
            return 0L;
        }
    }
}
