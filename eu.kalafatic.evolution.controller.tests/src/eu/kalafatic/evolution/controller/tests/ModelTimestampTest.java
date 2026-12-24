package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.regex.Pattern;

import org.junit.Test;

import eu.kalafatic.evolution.forge.model.llm.ModelTimestamp;

/**
 * Verifies the canonical EVO Forge model timestamp format {@code DDMMYYYY-HHmmss}:
 * exact European formatting, deterministic output under a fixed clock, absence of
 * American ({@code MMddyyyy}) and ISO ({@code yyyyMMdd}) formats, distinct names for
 * distinct runs, and correct {@code .evo} artifact filename construction.
 */
public class ModelTimestampTest {

    private static final Pattern AMERICAN_MMDDYYYY = Pattern.compile("\\d{2}\\d{2}\\d{4}");      // MMddyyyy-shaped
    private static final Pattern ISO_YYYYMMDD = Pattern.compile("\\d{4}\\d{2}\\d{2}");            // yyyyMMdd-shaped

    @Test
    public void formatsEuropeanDateOrder() {
        String ts = ModelTimestamp.format(LocalDateTime.of(2026, 11, 30, 18, 45, 0));
        assertEquals("30112026-184500", ts);
    }

    @Test
    public void fixedClockProducesDeterministicTimestamp() {
        Clock clock = Clock.fixed(Instant.parse("2026-11-30T18:45:00Z"), ZoneOffset.UTC);
        assertEquals("30112026-184500", ModelTimestamp.now(clock));
        // Deterministic within a single publication operation.
        assertEquals(ModelTimestamp.now(clock), ModelTimestamp.now(clock));
    }

    @Test
    public void outputIsNeverAmericanOrIsoFormat() {
        String ts = ModelTimestamp.format(LocalDateTime.of(2026, 12, 3, 9, 5, 7));
        assertEquals("03122026-090507", ts); // DDMMYYYY-HHmmss, not MMddyyyy
        assertFalse("must not be MMddyyyy-shaped", AMERICAN_MMDDYYYY.matcher(ts).matches());
        assertFalse("must not be yyyyMMdd-shaped", ISO_YYYYMMDD.matcher(ts).matches());
        assertTrue("must contain the 4-digit year", ts.contains("2026"));
        assertEquals(15, ts.length()); // 8 + 1 + 6
    }

    @Test
    public void distinctRunsProduceDistinctNames() {
        String a = ModelTimestamp.now(Clock.fixed(Instant.parse("2026-11-30T18:45:00Z"), ZoneOffset.UTC));
        String b = ModelTimestamp.now(Clock.fixed(Instant.parse("2026-11-30T18:45:01Z"), ZoneOffset.UTC));
        assertNotEquals("distinct timestamps must produce distinct names", a, b);
    }

    @Test
    public void artifactFilenameUsesCanonicalPattern() {
        String ts = ModelTimestamp.format(LocalDateTime.of(2026, 11, 30, 18, 45, 0));
        String filename = "tiny-llm-" + ts + ".evo";
        assertEquals("tiny-llm-30112026-184500.evo", filename);
    }

    @Test
    public void extractsCanonicalLegacyAndIsoTimestampsFromNames() {
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        long canonical = LocalDateTime.of(2026, 12, 1, 19, 30, 32)
                .atZone(zone).toInstant().toEpochMilli();
        assertEquals(canonical, ModelTimestamp.extractEpochMillis(
                "evo-aaa-v15000-e512-l8-h8-01122026-193032.evo"));

        long legacy = LocalDateTime.of(2026, 9, 18, 7, 4, 42)
                .atZone(zone).toInstant().toEpochMilli();
        assertEquals(legacy, ModelTimestamp.extractEpochMillis(
                "evo-q-v328-e512-l8-h8-180926_070442.evo"));

        long iso = LocalDateTime.of(2026, 11, 22, 6, 30, 21)
                .atZone(zone).toInstant().toEpochMilli();
        assertEquals(iso, ModelTimestamp.extractEpochMillis(
                "evo-b0a65dd6-ecdb-47c3-ab79-9d1a7898dd3d-20261122_063021"));

        // No timestamp / invalid calendar values must not be misread as dates.
        assertEquals(0L, ModelTimestamp.extractEpochMillis("llama3.2:3b"));
        assertEquals(0L, ModelTimestamp.extractEpochMillis("evo-abc-999999_999999"));
        assertEquals(0L, ModelTimestamp.extractEpochMillis(null));
        assertEquals(0L, ModelTimestamp.extractEpochMillis(""));
    }
}
