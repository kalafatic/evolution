package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.DatasetProfile;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the data-driven dataset profile. The profile must reflect information
 * content (diversity and redundancy), not raw file size.
 */
public class DatasetProfileTest {

    @Test
    public void testDiverseDatasetReportsHighUniqueRatio() {
        List<NormalizedSample> samples = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            samples.add(NormalizedSample.createTextSample("Unique statement number " + i + " with words.", "src"));
        }
        DatasetProfile p = DatasetProfile.compute(samples);
        assertEquals(100, p.totalRecords);
        // 100 distinct samples -> unique sample ratio ~1.0 (no near-duplicates).
        assertTrue("diverse dataset uniqueSampleRatio should be high, got " + p.uniqueSampleRatio,
                p.uniqueSampleRatio > 0.9);
        assertTrue("duplicate samples should be zero", p.duplicateSamples == 0);
    }

    @Test
    public void testRedundantDatasetReportsDuplicatesAndLowUniqueRatio() {
        List<NormalizedSample> samples = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            // Same content repeated 50 times (only case/punctuation variants).
            samples.add(NormalizedSample.createTextSample("repeated training content block", "src"));
        }
        DatasetProfile p = DatasetProfile.compute(samples);
        assertEquals(50, p.totalRecords);
        assertTrue("redundant dataset uniqueSampleRatio should be low, got " + p.uniqueSampleRatio,
                p.uniqueSampleRatio < 0.5);
        assertTrue("duplicates should be detected", p.duplicateSamples > 0);
    }

    @Test
    public void testSequenceLengthDistribution() {
        List<NormalizedSample> samples = new ArrayList<>();
        samples.add(NormalizedSample.createTextSample("short", "src"));
        samples.add(NormalizedSample.createTextSample("a much longer sample with many more words to measure", "src"));
        DatasetProfile p = DatasetProfile.compute(samples);
        assertTrue("min length must be <= max length", p.minChars <= p.maxChars);
        assertTrue("mean length must be within [min, max]", p.meanChars >= p.minChars && p.meanChars <= p.maxChars);
        assertTrue("median length must be within [min, max]", p.medianChars >= p.minChars && p.medianChars <= p.maxChars);
    }

    @Test
    public void testConversationCounting() {
        List<NormalizedSample> samples = new ArrayList<>();
        for (int t = 0; t < 3; t++) {
            List<eu.kalafatic.evolution.forge.data.api.NormalizedMessage> msgs = new ArrayList<>();
            msgs.add(new eu.kalafatic.evolution.forge.data.api.NormalizedMessage("prompter", "q?", "t" + t + "_0", null));
            msgs.add(new eu.kalafatic.evolution.forge.data.api.NormalizedMessage("assistant", "a.", "t" + t + "_1", "t" + t + "_0"));
            samples.add(NormalizedSample.createConversationSample("tree-" + t, msgs, "src"));
        }
        samples.add(NormalizedSample.createTextSample("a plain document", "src"));
        DatasetProfile p = DatasetProfile.compute(samples);
        assertEquals(3, p.conversationCount);
        assertEquals(1, p.documentCount);
    }

    @Test
    public void testEmptyInputIsSafe() {
        DatasetProfile p = DatasetProfile.compute(null);
        assertEquals(0, p.totalRecords);
        assertEquals(0, p.totalChars);
        assertEquals(0.0, p.uniqueCharRatio, 1e-9);
    }
}
