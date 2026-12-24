package eu.kalafatic.evolution.forge.model.llm;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

    /** Canonical {@code DDMMYYYY-HHmmss} embedded in current model artifact names. */
    private static final Pattern CANONICAL_NAME = Pattern.compile(
            "(?<!\\d)(\\d{2})(\\d{2})(\\d{4})-(\\d{2})(\\d{2})(\\d{2})(?!\\d)");

    /** Legacy European {@code DDMMYY_HHmmss} embedded in older artifact names. */
    private static final Pattern COMPACT_EUROPEAN_NAME = Pattern.compile(
            "(?<!\\d)(\\d{2})(\\d{2})(\\d{2})_(\\d{2})(\\d{2})(\\d{2})(?!\\d)");

    /** ISO-shaped {@code yyyyMMdd_HHmmss} embedded in some generated model names. */
    private static final Pattern COMPACT_ISO_NAME = Pattern.compile(
            "(?<!\\d)(\\d{4})(\\d{2})(\\d{2})_(\\d{2})(\\d{2})(\\d{2})(?!\\d)");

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

    /**
     * Extracts the timestamp embedded in a model name and returns it as epoch
     * millis (system zone), or {@code 0} when the name carries no valid timestamp.
     *
     * <p>Recognized forms, in order: {@code yyyyMMdd_HHmmss},
     * {@code DDMMYYYY-HHmmss} (canonical) and legacy {@code DDMMYY_HHmmss}
     * (European day-month-year). Invalid calendar values are ignored.</p>
     */
    public static long extractEpochMillis(String name) {
        if (name == null || name.isBlank()) {
            return 0L;
        }
        long value = extractFrom(name, COMPACT_ISO_NAME, true, false);
        if (value > 0L) {
            return value;
        }
        value = extractFrom(name, CANONICAL_NAME, false, false);
        if (value > 0L) {
            return value;
        }
        return extractFrom(name, COMPACT_EUROPEAN_NAME, false, true);
    }

    private static long extractFrom(String name, Pattern pattern,
            boolean yearFirst, boolean twoDigitYear) {
        Matcher matcher = pattern.matcher(name);
        while (matcher.find()) {
            try {
                int year;
                int month;
                int day;
                if (yearFirst) {
                    year = Integer.parseInt(matcher.group(1));
                    month = Integer.parseInt(matcher.group(2));
                    day = Integer.parseInt(matcher.group(3));
                } else {
                    day = Integer.parseInt(matcher.group(1));
                    month = Integer.parseInt(matcher.group(2));
                    int yearPart = Integer.parseInt(matcher.group(3));
                    year = twoDigitYear ? 2000 + yearPart : yearPart;
                }
                int hour = Integer.parseInt(matcher.group(4));
                int minute = Integer.parseInt(matcher.group(5));
                int second = Integer.parseInt(matcher.group(6));
                LocalDateTime dateTime = LocalDateTime.of(year, month, day, hour, minute, second);
                return dateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            } catch (RuntimeException ignored) {
                // Not a valid date/time; keep searching the name.
            }
        }
        return 0L;
    }
}
