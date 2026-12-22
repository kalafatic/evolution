package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.controller.service.sizing.*;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

/** F5 regression: small corpora can be sized when the actual compact vocab is supplied. */
public class AutoSizingSmallCorpusFixedVocabRegressionTest {
    private static DatasetProfile profile(long tokens, int vocab) {
        int records = 100;
        int len = (int) (tokens / records);
        List<int[]> seqs = new ArrayList<>();
        for (int i = 0; i < records; i++) {
            int[] s = new int[len];
            for (int j = 0; j < len; j++) s[j] = (int) ((i * 131L + j * 17L) % vocab);
            seqs.add(s);
        }
        return DatasetProfiler.profile(tokens * 4, records, tokens * 4, seqs, 1000);
    }

    @Test
    public void fixedActualVocabSizesSmallWorkloadsAndFallbackIsExplicit() {
        HardwareProfile gpu = new HardwareProfile(true, 16L * 1024 * 1024 * 1024, 16L * 1024 * 1024 * 1024, 3000.0, 0);
        HardwareProfile cpu = HardwareProfile.cpuOnly(16L * 1024 * 1024 * 1024);
        HardwareProfile tooSmall = new HardwareProfile(true, 1L * 1024 * 1024, 1L * 1024 * 1024, 3000.0, 0);
        long[] tokens = {5_000, 20_000, 100_000, 500_000};
        int[] vocabs = {128, 192, 288, 512};
        for (int i = 0; i < tokens.length; i++) {
            DatasetProfile p = profile(tokens[i], vocabs[i]);
            List<TrainingConfiguration> gpuCands = AutoSizingService.generateCandidates(p, gpu, 6, vocabs[i]);
            assertFalse("fixed actual vocab must allow small workload " + tokens[i], gpuCands.isEmpty());
            TrainingConfiguration gpuSel = AutoSizingService.selectBest(p, gpu, vocabs[i]);
            TrainingConfiguration cpuSel = AutoSizingService.selectBest(p, cpu, vocabs[i]);
            assertNotNull("GPU selection must exist", gpuSel);
            assertNotNull("CPU selection must exist", cpuSel);
            assertEquals("fixed vocabulary must be preserved", vocabs[i], gpuSel.vocabSize);
            double tpp = (double) p.effectiveTokens / gpuSel.paramCount;
            assertTrue("candidate must stay in feasible tokens/param band: " + tpp, tpp >= 0.5 && tpp <= 500.0);
            assertEquals("canonical parameter formula", ForgeAutoConfigurator.countParameters(
                    gpuSel.vocabSize, gpuSel.dModel, gpuSel.numHeads, gpuSel.numBlocks, gpuSel.dff), gpuSel.paramCount);
            EvoLlmModel model = new EvoLlmModel(gpuSel.vocabSize, gpuSel.dModel, gpuSel.numHeads,
                    gpuSel.numBlocks, gpuSel.dff, gpuSel.maxSeqLen, "rope");
            assertEquals("constructed trainer model must match persisted parameter count",
                    gpuSel.paramCount, model.parameters().stream().mapToLong(t -> t.getData().length).sum());
            assertTrue("estimated VRAM must fit", gpuSel.estimatedVramBytes <= gpu.vramBytes);
            assertTrue("estimated RAM must fit", gpuSel.estimatedRamBytes <= gpu.ramBytes);
            // Deterministic candidate generation.
            assertEquals(gpuCands.get(0).configurationId(), AutoSizingService.generateCandidates(p, gpu, 6, vocabs[i]).get(0).configurationId());
            // Infeasible tiny memory must reject all candidates, never select infeasible.
            assertTrue("1MB VRAM must reject all candidates",
                    AutoSizingService.generateCandidates(p, tooSmall, 6, vocabs[i]).isEmpty());
            assertNull(AutoSizingService.selectBest(p, tooSmall, vocabs[i]));
        }
        // Legacy no-vocab path still has explicit fallback for tiny corpus, and candidate for 500k.
        DatasetProfile small = profile(5_000, 128);
        assertNull("no-fixed-vocab path on 5k tokens must yield no candidate (fallback path)",
                AutoSizingService.selectBest(small, gpu));
        ForgeAutoConfigurator.Config fb = ForgeAutoConfigurator.suggest(small.effectiveTokens, gpu.vramBytes);
        assertTrue(fb.paramCount > 0);
        ForgeAutoConfigurator.Config over = fb.withEpochOverride(7, "explicit");
        assertTrue(over.epochOverrideApplied);
        assertEquals(7, over.epochs);
        assertNotNull("500k tokens must yield a candidate even without fixed vocab",
                AutoSizingService.selectBest(profile(500_000, 512), gpu));
    }
}
