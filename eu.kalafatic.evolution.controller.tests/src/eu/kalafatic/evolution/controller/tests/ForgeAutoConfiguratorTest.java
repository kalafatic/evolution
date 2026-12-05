package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the autonomous data-driven configurator. The config must be a
 * deterministic, monotonic, internally-consistent function of the dataset size, and it
 * must never produce an architecture that is orders of magnitude too large for the data.
 */
public class ForgeAutoConfiguratorTest {

    private static final long VRAM = 16L * 1024 * 1024 * 1024;

    @Test
    public void testOasstScaleProducesSmallDataEfficientModel() {
        ForgeAutoConfigurator.Config c = ForgeAutoConfigurator.suggest(7_200_000L, VRAM);
        // The OASST1 corpus (~7.2M tokens) must produce a small model, not 48.9M.
        assertTrue("auto-config must be far smaller than the 48.9M SMALL preset, got " + c.paramCount,
                c.paramCount < 5_000_000L);
        // Data efficiency: at least 1 token per parameter (ideally ~10+).
        assertTrue("tokens/param must be >= 1, got " + (7_200_000.0 / c.paramCount),
                c.paramCount <= 7_200_000L);
        assertTrue("vocab must be well below 15000 for a small corpus, got " + c.vocabSize,
                c.vocabSize < 8000);
    }

    @Test
    public void testMonotonicScaling() {
        long[] sizes = {50_000L, 500_000L, 2_000_000L, 7_200_000L, 50_000_000L, 200_000_000L};
        long prevParams = 0;
        int prevVocab = 0;
        for (long t : sizes) {
            ForgeAutoConfigurator.Config c = ForgeAutoConfigurator.suggest(t, VRAM);
            assertTrue("param count must not decrease with more tokens", c.paramCount >= prevParams);
            assertTrue("vocab must not decrease with more tokens", c.vocabSize >= prevVocab);
            prevParams = c.paramCount;
            prevVocab = c.vocabSize;
        }
    }

    @Test
    public void testArchitectureConsistency() {
        long[] sizes = {50_000L, 7_200_000L, 50_000_000L, 200_000_000L, 1_000_000_000L};
        for (long t : sizes) {
            ForgeAutoConfigurator.Config c = ForgeAutoConfigurator.suggest(t, VRAM);
            assertTrue("dModel must be divisible by a head dimension (" + c.dModel + ")", c.dModel % 64 == 0);
            assertTrue("dff must be 4*dModel", c.dff == 4 * c.dModel);
            assertEquals("param count must match the formula",
                    ForgeAutoConfigurator.countParameters(c.vocabSize, c.dModel, c.numHeads, c.numBlocks, c.dff),
                    c.paramCount);
        }
    }

    @Test
    public void testDeterminism() {
        ForgeAutoConfigurator.Config a = ForgeAutoConfigurator.suggest(7_200_000L, VRAM);
        ForgeAutoConfigurator.Config b = ForgeAutoConfigurator.suggest(7_200_000L, VRAM);
        assertEquals(a.toString(), b.toString());
    }

    @Test
    public void testLargeCorpusApproachesChinchillaRatio() {
        ForgeAutoConfigurator.Config c = ForgeAutoConfigurator.suggest(200_000_000L, VRAM);
        double tokensPerParam = 200_000_000.0 / c.paramCount;
        // For a large corpus the configurator should be roughly data-efficient.
        assertTrue("large corpus tokens/param should be >= 10, got " + tokensPerParam, tokensPerParam >= 10.0);
    }

    @Test
    public void testVocabularySublinearGrowth() {
        int vSmall = ForgeAutoConfigurator.suggestVocabularySize(7_200_000L);
        int vLarge = ForgeAutoConfigurator.suggestVocabularySize(200_000_000L);
        // ~28x more tokens must not produce ~28x more vocab — growth is sublinear.
        assertTrue("vocab growth must be sublinear", vLarge < vSmall * 10);
    }
}
