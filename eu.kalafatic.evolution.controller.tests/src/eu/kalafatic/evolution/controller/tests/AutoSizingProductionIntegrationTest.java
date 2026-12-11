package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.controller.service.sizing.AutoSizingService;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfiler;
import eu.kalafatic.evolution.forge.controller.service.sizing.HardwareProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Production-integration test: verifies that a {@link TrainingConfiguration} selected by
 * {@link AutoSizingService} maps, field-for-field, onto the legacy
 * {@link ForgeAutoConfigurator.Config} that the production training path consumes — so the
 * architecture reaching the trainer is identical to the architecture selected by the
 * sizing authority (no silent downstream re-calculation).
 */
public class AutoSizingProductionIntegrationTest {

    @Test
    public void testConfigFromTrainingConfigurationPreservesEveryDimension() {
        TrainingConfiguration tc = TrainingConfiguration.builder()
                .vocabSize(4736).dModel(256).numHeads(4).numBlocks(4).dff(1024)
                .maxSeqLen(512).paramCount(6_621_440L).epochs(3)
                .learningRate(1e-3f).batchSize(32).accumulationSteps(4)
                .rationale("test").seed(42).build();

        ForgeAutoConfigurator.Config c = ForgeAutoConfigurator.Config.fromTrainingConfiguration(tc);
        assertEquals("vocabSize must be preserved", tc.vocabSize, c.vocabSize);
        assertEquals("dModel must be preserved", tc.dModel, c.dModel);
        assertEquals("numBlocks must be preserved", tc.numBlocks, c.numBlocks);
        assertEquals("numHeads must be preserved", tc.numHeads, c.numHeads);
        assertEquals("dff must be preserved", tc.dff, c.dff);
        assertEquals("maxSeqLen must be preserved", tc.maxSeqLen, c.maxSeqLen);
        assertEquals("epochs must be preserved", tc.epochs, c.epochs);
        assertEquals("paramCount must be preserved", tc.paramCount, c.paramCount);
        assertTrue("rationale must carry the configuration id", c.rationale.contains(tc.configurationId()));
    }

    @Test
    public void testPreliminaryProfileIsDeterministicAndBounded() {
        String corpus = "the quick brown fox jumps over the lazy dog. ";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 1000; i++) sb.append(corpus).append(i).append(' ');
        DatasetProfile a = DatasetProfiler.profileCorpus(sb.toString(), 5_000_000L, 10, 5_000_000L, 200_000);
        DatasetProfile b = DatasetProfiler.profileCorpus(sb.toString(), 5_000_000L, 10, 5_000_000L, 200_000);
        assertEquals(a.profileId, b.profileId);
        assertEquals("preliminary profile has no content-level duplication yet, so effective == raw",
                5_000_000L, a.effectiveTokens);
        assertTrue("unique token estimate must be positive", a.uniqueTokens > 0);
        assertTrue("entropy must be finite and positive", a.tokenEntropy > 0);
    }

    @Test
    public void testEndToEndSelectionMapsCleanlyToLegacyConfig() {
        StringBuilder corpus = new StringBuilder();
        for (int i = 0; i < 20_000; i++) corpus.append("the evolution genome data management system ").append(i).append(' ');
        DatasetProfile profile = DatasetProfiler.profileCorpus(corpus.toString(), 5_000_000L, 100, 5_000_000L, 200_000);
        HardwareProfile hw = new HardwareProfile(true, 16L * 1024 * 1024 * 1024, 64L * 1024 * 1024 * 1024, 3000.0, 0);

        TrainingConfiguration selected = AutoSizingService.selectBest(profile, hw);
        assertNotNull("a diverse 5M-token corpus with a 16 GB GPU must yield a feasible candidate", selected);

        // The selected configuration, mapped to the legacy shape, must be internally
        // consistent with the sizing authority's own parameter formula.
        assertEquals("dff must be 4*dModel", selected.dff, 4 * selected.dModel);
        assertEquals("head dim must be 64", selected.numHeads, Math.max(1, selected.dModel / 64));
        ForgeAutoConfigurator.Config legacy = ForgeAutoConfigurator.Config.fromTrainingConfiguration(selected);
        assertEquals(selected.paramCount, legacy.paramCount);
    }
}
