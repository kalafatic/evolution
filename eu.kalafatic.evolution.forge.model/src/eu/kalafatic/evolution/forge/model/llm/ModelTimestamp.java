package eu.kalafatic.evolution.forge.model.llm;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Authoritative timestamp formatter for EVO Forge model artifact names.
 *
 * <p>Canonical format is the European date order with a 4-digit year:
 * {@code DDMMYYYY-HHmmss}. Example: {@code 30112026-184500}.</p>
 *
 * <p>This is the single shared source of truth for model-name timestamps so that the
 * timestamp captured for a training run is identical across the {@code .evo} filename,
 * the manifest, the training-history record and the Ollama/ENR registration metadata.
 * It uses {@code java.time} (not legacy {@code Date}/{@code SimpleDateFormat}) and the
 * system's configured local timezone.</p>
 */
public final class ModelTimestamp {

    /** Canonical model artifact timestamp pattern. */
    public static final String PATTERN = "ddMMyyyy-HHmmss";

    /** Shared formatter (thread-safe, immutable). */
    public static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern(PATTERN);

    private ModelTimestamp() {
        // Utility class.
    }

    /** Formats the current system-local time in the canonical model timestamp format. */
    public static String now() {
        return FORMATTER.format(LocalDateTime.now());
    }

    /**
     * Formats the current time using the supplied {@link Clock}, allowing deterministic
     * timestamps in tests (fixed clock) and in publication pipelines.
     */
    public static String now(Clock clock) {
        return FORMATTER.format(LocalDateTime.now(clock));
    }

    /** Formats an arbitrary local date-time in the canonical model timestamp format. */
    public static String format(LocalDateTime dateTime) {
        return FORMATTER.format(dateTime);
    }

    /** Formats an epoch-millisecond instant (system zone) in the canonical model timestamp format. */
    public static String format(long epochMillis) {
        return FORMATTER.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault()));
    }
}
