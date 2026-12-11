package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfiler;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Verifies dataset intelligence: a large-but-repetitive corpus must be distinguished from a
 * large-and-diverse one, so AUTO sizing does not treat them as equivalent information.
 */
public class DatasetProfilerTest {

    private static int[] sequence(int seed, int length) {
        int[] s = new int[length];
        for (int i = 0; i < length; i++) s[i] = seed + i;
        return s;
    }

    private static List<int[]> distinctSequences(int count, int length) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) out.add(sequence(i * 1000, length));
        return out;
    }

    private static List<int[]> duplicatedSequences(int count, int length) {
        int[] one = sequence(1, length);
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < count; i++) out.add(one.clone());
        return out;
    }

    @Test
    public void testRepetitiveAndDiverseDatasetsAreDistinguished() {
        int count = 2000, length = 64;

        DatasetProfile diverse = DatasetProfiler.profile(
                1_000_000, count, 100_000, distinctSequences(count, length), 1000);
        DatasetProfile repetitive = DatasetProfiler.profile(
                1_000_000, count, 100_000, duplicatedSequences(count, length), 1000);

        // Same raw token count.
        assertEquals(diverse.rawTokens, repetitive.rawTokens);

        // Content-level duplication: the diverse corpus has unique sequences, the repetitive
        // corpus has one sequence repeated. Effective tokens must reflect this.
        assertTrue("diverse effective tokens must exceed repetitive (got "
                        + diverse.effectiveTokens + " vs " + repetitive.effectiveTokens + ")",
                diverse.effectiveTokens > repetitive.effectiveTokens * 10);

        // Type-level diversity: the diverse corpus spans many token types.
        assertTrue("diverse unique token count must exceed repetitive",
                diverse.uniqueTokens > repetitive.uniqueTokens);
    }

    @Test
    public void testProfileIsDeterministic() {
        List<int[]> seqs = distinctSequences(500, 32);
        DatasetProfile a = DatasetProfiler.profile(100, 500, 1000, seqs, 100);
        DatasetProfile b = DatasetProfiler.profile(100, 500, 1000, seqs, 100);
        assertEquals(a.profileId, b.profileId);
        assertEquals(a.effectiveTokens, b.effectiveTokens);
        assertEquals(a.tokenEntropy, b.tokenEntropy, 1e-9);
    }

    @Test
    public void testEntropyHigherForDiverseTokens() {
        int[] uniform = { 0, 1, 2, 3, 4, 5, 6, 7, 0, 1, 2, 3, 4, 5, 6, 7 };
        int[] degenerate = { 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1 };
        DatasetProfile u = DatasetProfiler.profile(16, 1, 16, uniform, 1000);
        DatasetProfile d = DatasetProfiler.profile(16, 1, 16, degenerate, 1000);
        assertTrue("uniform distribution must have higher entropy than a degenerate one",
                u.tokenEntropy > d.tokenEntropy);
        assertEquals("degenerate single-token stream must have zero entropy", 0.0, d.tokenEntropy, 1e-9);
    }
}
