package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.sizing.AutoSizingService;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfiler;
import eu.kalafatic.evolution.forge.controller.service.sizing.HardwareProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the single authoritative AUTO sizing service: it produces a bounded set of
 * genuinely different, resource-feasible architecture candidates deterministically, sizes
 * from measured effective tokens (not raw byte count), and rejects infeasible designs.
 */
public class AutoSizingServiceTest {

    private static final HardwareProfile BIG_GPU = new HardwareProfile(true,
            16L * 1024 * 1024 * 1024, 64L * 1024 * 1024 * 1024, 3000.0, 0);

    private static List<int[]> diverseSequences(long totalTokens) {
        // Fully distinct sequences (no token-value wrap), so content-level duplication is
        // zero and effective tokens equal raw tokens.
        int length = 128;
        long count = Math.max(1, totalTokens / length);
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int[] s = new int[length];
            for (int j = 0; j < length; j++) s[j] = (int) (i * length + j);
            out.add(s);
        }
        return out;
    }

    private static List<int[]> repetitiveSequences(long totalTokens) {
        int length = 128;
        long count = Math.max(1, totalTokens / length);
        int[] one = new int[length];
        for (int j = 0; j < length; j++) one[j] = j % 500;
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) out.add(one.clone());
        return out;
    }

    @Test
    public void testDiverseDatasetProducesCandidates() {
        DatasetProfile profile = DatasetProfiler.profile(
                10_000_000, 8000, 1_000_000, diverseSequences(1_000_000), 1000);
        List<TrainingConfiguration> candidates = AutoSizingService.generateCandidates(profile, BIG_GPU, 6);
        assertTrue("diverse dataset must produce at least one candidate", !candidates.isEmpty());
        // Candidates must be internally consistent (dff == 4*dModel, heads == dModel/64).
        for (TrainingConfiguration c : candidates) {
            assertEquals(c.dff, 4 * c.dModel);
            assertEquals(c.numHeads, Math.max(1, c.dModel / 64));
            assertTrue("candidate must be resource-feasible", c.estimatedVramBytes <= BIG_GPU.vramBytes);
        }
    }

    @Test
    public void testRepetitiveDatasetSizesSmallerOrNoneThanDiverse() {
        DatasetProfile diverse = DatasetProfiler.profile(
                10_000_000, 8000, 1_000_000, diverseSequences(1_000_000), 1000);
        DatasetProfile repetitive = DatasetProfiler.profile(
                10_000_000, 8000, 1_000_000, repetitiveSequences(1_000_000), 1000);

        List<TrainingConfiguration> diverseCandidates = AutoSizingService.generateCandidates(diverse, BIG_GPU, 6);
        List<TrainingConfiguration> repetitiveCandidates = AutoSizingService.generateCandidates(repetitive, BIG_GPU, 6);

        // The repetitive corpus has far less learnable information, so it must not yield a
        // larger selected model than the diverse corpus.
        long diverseParams = diverseCandidates.isEmpty() ? 0 : diverseCandidates.get(0).paramCount;
        long repetitiveParams = repetitiveCandidates.isEmpty() ? 0 : repetitiveCandidates.get(0).paramCount;
        assertTrue("repetitive dataset must not be sized larger than diverse (diverse=" + diverseParams
                + ", repetitive=" + repetitiveParams + ")", repetitiveParams <= diverseParams);
    }

    @Test
    public void testResourceFeasibilityRejectsInfeasible() {
        DatasetProfile profile = DatasetProfiler.profile(
                10_000_000, 8000, 1_000_000, diverseSequences(1_000_000), 1000);

        HardwareProfile tiny = new HardwareProfile(true, 16L * 1024 * 1024, 1L * 1024 * 1024 * 1024, 3000.0, 0);
        List<TrainingConfiguration> tinyCandidates = AutoSizingService.generateCandidates(profile, tiny, 6);
        assertTrue("a 16 MB VRAM budget (below the smallest feasible candidate) must reject the whole grid",
                tinyCandidates.isEmpty());
        assertNull("selectBest must be null when nothing is feasible",
                AutoSizingService.selectBest(profile, tiny));
    }

    @Test
    public void testGenerationIsDeterministic() {
        DatasetProfile profile = DatasetProfiler.profile(
                10_000_000, 8000, 1_000_000, diverseSequences(1_000_000), 1000);
        List<TrainingConfiguration> a = AutoSizingService.generateCandidates(profile, BIG_GPU, 6);
        List<TrainingConfiguration> b = AutoSizingService.generateCandidates(profile, BIG_GPU, 6);
        assertEquals(a.size(), b.size());
        for (int i = 0; i < a.size(); i++) {
            assertEquals(a.get(i).configurationId(), b.get(i).configurationId());
        }
    }

    @Test
    public void testCandidatesDifferInArchitecture() {
        DatasetProfile profile = DatasetProfiler.profile(
                100_000_000L, 80_000, 10_000_000, diverseSequences(10_000_000), 1000);
        List<TrainingConfiguration> candidates = AutoSizingService.generateCandidates(profile, BIG_GPU, 6);
        assertTrue("must produce multiple candidates", candidates.size() >= 2);
        int distinctDModel = (int) candidates.stream().mapToInt(c -> c.dModel).distinct().count();
        int distinctBlocks = (int) candidates.stream().mapToInt(c -> c.numBlocks).distinct().count();
        assertTrue("candidates must vary dModel (got " + distinctDModel + ")", distinctDModel >= 2
                || distinctBlocks >= 2);
    }

    private static List<int[]> patternedSequences(int count, int length, int modulo) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int[] s = new int[length];
            for (int j = 0; j < length; j++) {
                s[j] = (int) (((long) i * 131L + (long) j * 17L) % modulo);
            }
            out.add(s);
        }
        return out;
    }

    private static List<int[]> halfDuplicatedSequences(int count, int length, int modulo) {
        List<int[]> distinct = patternedSequences(count / 2, length, modulo);
        List<int[]> out = new ArrayList<>();
        for (int[] s : distinct) {
            out.add(s);
            out.add(s.clone());
        }
        return out;
    }

    @Test
    public void testMeasuredDiversityAndFragmentationDriveBalancedSizing() {
        // Same raw token count (4,000,000): distinct documents vs half-duplicated documents.
        int count = 31_250, length = 128, modulo = 50_021;
        List<int[]> distinct = patternedSequences(count, length, modulo);
        List<int[]> duplicated = halfDuplicatedSequences(count, length, modulo);
        DatasetProfile highDiversity = DatasetProfiler.profile(
                16_000_000, count, 16_000_000, distinct, 1000);
        DatasetProfile lowDiversity = DatasetProfiler.profile(
                16_000_000, count, 16_000_000, duplicated, 1000);

        assertEquals("raw token count must match", highDiversity.rawTokens, lowDiversity.rawTokens);
        assertEquals("fully distinct corpus has content diversity 1", 1.0, highDiversity.contentDiversity, 1e-9);
        assertEquals("half-duplicated corpus has content diversity 0.5", 0.5, lowDiversity.contentDiversity, 1e-9);
        assertTrue("effective tokens must fall with content duplication",
                lowDiversity.effectiveTokens < highDiversity.effectiveTokens);
        assertEquals(0.25, highDiversity.tokenFragmentation, 1e-9);

        TrainingConfiguration highDivSelected = AutoSizingService.selectBest(highDiversity, BIG_GPU);
        TrainingConfiguration lowDivSelected = AutoSizingService.selectBest(lowDiversity, BIG_GPU);
        assertNotNull(highDivSelected);
        assertNotNull(lowDivSelected);
        assertTrue("lower content diversity must not select a larger model: high="
                        + highDivSelected.paramCount + " low=" + lowDivSelected.paramCount,
                lowDivSelected.paramCount <= highDivSelected.paramCount);

        // Same raw tokens and distinct documents, but fragmented tokenizer (1 token/char vs
        // compact 0.25 token/char). Measured fragmentation must reduce the capacity target.
        DatasetProfile compact = DatasetProfiler.profile(
                16_000_000, count, 16_000_000, distinct, 1000);
        DatasetProfile fragmented = DatasetProfiler.profile(
                16_000_000, count, 16_000_000L / 4, distinct, 1000);
        assertEquals(0.25, compact.tokenFragmentation, 1e-9);
        assertEquals(1.0, fragmented.tokenFragmentation, 1e-9);
        TrainingConfiguration compactSelected = AutoSizingService.selectBest(compact, BIG_GPU);
        TrainingConfiguration fragmentedSelected = AutoSizingService.selectBest(fragmented, BIG_GPU);
        assertNotNull(compactSelected);
        assertNotNull(fragmentedSelected);
        assertTrue("higher tokenizer fragmentation must not select a larger model: compact="
                        + compactSelected.paramCount + " fragmented=" + fragmentedSelected.paramCount,
                fragmentedSelected.paramCount <= compactSelected.paramCount);
        assertTrue("measured fragmentation must appear in the rationale",
                fragmentedSelected.rationale.contains("fragmentation=1.000"));
    }

    @Test
    public void testConfigurationSerializationRoundTrips() {
        DatasetProfile profile = DatasetProfiler.profile(
                100_000_000L, 80_000, 10_000_000, diverseSequences(10_000_000), 1000);
        TrainingConfiguration best = AutoSizingService.selectBest(profile, BIG_GPU);
        assertNotNull(best);
        org.json.JSONObject json = best.toJson();
        assertEquals(best.vocabSize, json.getInt("vocabSize"));
        assertEquals(best.dModel, json.getInt("dModel"));
        assertEquals(best.paramCount, json.getLong("paramCount"));
        assertEquals(best.datasetProfileId, json.getString("datasetProfileId"));
    }
}
