package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.controller.service.impl.agents.ForgeTrainingEstimationAgent;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that the legacy {@code calculateDynamicModelSizing} entry point is a faithful
 * delegate of the single authoritative {@link ForgeAutoConfigurator} (no independent,
 * conflicting sizing formulas), and that sizing scales continuously with dataset size.
 */
public class DynamicModelSizingTest {

    @Test
    public void testLegacySizingDelegatesToAuthoritativeConfigurator() {
        ForgeTrainingEstimationAgent agent = ForgeTrainingEstimationAgent.getInstance();
        long[] sizes = {20_000L, 200_000L, 1_000_000L, 7_200_000L, 50_000_000L, 200_000_000L};
        for (long t : sizes) {
            ForgeTrainingEstimationAgent.DynamicSizingResult legacy = agent.calculateDynamicModelSizing(t, 0, 0);
            ForgeAutoConfigurator.Config auto = ForgeAutoConfigurator.suggest(t, 0L);
            Assert.assertEquals("dModel must match authoritative configurator for tokens=" + t,
                    auto.dModel, legacy.dModel);
            Assert.assertEquals("blocks must match authoritative configurator for tokens=" + t,
                    auto.numBlocks, legacy.numBlocks);
            Assert.assertEquals("heads must match authoritative configurator for tokens=" + t,
                    auto.numHeads, legacy.numHeads);
            Assert.assertEquals("dff must match authoritative configurator for tokens=" + t,
                    auto.dff, legacy.dff);
            Assert.assertEquals("vocab must match authoritative configurator for tokens=" + t,
                    auto.vocabSize, legacy.vocabSize);
            Assert.assertEquals("maxSeqLen must match authoritative configurator for tokens=" + t,
                    auto.maxSeqLen, legacy.maxSeqLen);
            Assert.assertTrue("estimated parameters must be positive", legacy.estimatedParameters > 0);
            Assert.assertTrue("estimated memory must be positive", legacy.estimatedMemoryMb > 0);
        }
    }

    @Test
    public void testSizingScalesContinuouslyWithDatasetSize() {
        ForgeTrainingEstimationAgent agent = ForgeTrainingEstimationAgent.getInstance();
        long prevParams = 0;
        int prevVocab = 0;
        for (long t : new long[] {50_000L, 500_000L, 2_000_000L, 10_000_000L, 100_000_000L, 500_000_000L}) {
            ForgeTrainingEstimationAgent.DynamicSizingResult r = agent.calculateDynamicModelSizing(t, 0, 0);
            Assert.assertTrue("params must not decrease with more tokens", r.estimatedParameters >= prevParams);
            Assert.assertTrue("vocab must not decrease with more tokens", r.vocabSize >= prevVocab);
            prevParams = r.estimatedParameters;
            prevVocab = r.vocabSize;
        }
    }

    @Test
    public void testNoFixedMaximumArchitecture() {
        // A very large corpus must be allowed to select a much larger architecture than
        // the small OASST1 corpus — sizing must not be pinned to a single preset.
        ForgeTrainingEstimationAgent agent = ForgeTrainingEstimationAgent.getInstance();
        ForgeTrainingEstimationAgent.DynamicSizingResult small = agent.calculateDynamicModelSizing(7_200_000L, 0, 0);
        ForgeTrainingEstimationAgent.DynamicSizingResult big = agent.calculateDynamicModelSizing(500_000_000L, 0, 0);
        Assert.assertTrue("a large corpus must select a larger model than a small corpus",
                big.estimatedParameters > small.estimatedParameters);
    }
}
