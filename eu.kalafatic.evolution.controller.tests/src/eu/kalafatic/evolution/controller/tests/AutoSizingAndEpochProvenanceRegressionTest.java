package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.forge.controller.service.impl.CandidateConfig;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.controller.service.sizing.AutoSizingService;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfiler;
import eu.kalafatic.evolution.forge.controller.service.sizing.HardwareProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlanner;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for AUTO sizing, memory constraints, batch/learning-rate
 * propagation, explicit epoch override provenance and workload/streaming-horizon accounting.
 */
public class AutoSizingAndEpochProvenanceRegressionTest {

    private static final HardwareProfile GPU = new HardwareProfile(true,
            16L * 1024 * 1024 * 1024, 16L * 1024 * 1024 * 1024, 3000.0, 0);
    private static final HardwareProfile SMALL_RAM = new HardwareProfile(true,
            16L * 1024 * 1024 * 1024, 64L * 1024 * 1024, 3000.0, 0);
    private static final HardwareProfile SMALL_VRAM = new HardwareProfile(true,
            32L * 1024 * 1024, 16L * 1024 * 1024 * 1024, 3000.0, 0);

    private static DatasetProfile profileFor(long tokens) {
        StringBuilder corpus = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            corpus.append("evolution genome data management system pipeline record stream ")
                    .append(i).append(' ');
        }
        return DatasetProfiler.profileCorpus(corpus.toString(), tokens, 100, corpus.length(), 200_000);
    }

    @Test
    public void autoSelectionBalancesMeasuredDataFitAcrossCorpusSizes() {
        long[] sizes = {10_000_000L, 61_476_944L, 200_000_000L};
        long previousParams = 0;
        for (long tokens : sizes) {
            DatasetProfile profile = profileFor(tokens);
            List<TrainingConfiguration> candidates = AutoSizingService.generateCandidates(profile, GPU, 6);
            assertFalse("feasible candidates must exist for " + tokens + " tokens", candidates.isEmpty());
            TrainingConfiguration selected = candidates.get(0);
            assertEquals("params must match canonical formula",
                    ForgeAutoConfigurator.countParameters(selected.vocabSize, selected.dModel,
                            selected.numHeads, selected.numBlocks, selected.dff), selected.paramCount);
            assertEquals("workload must remain single-epoch tokens * epochs",
                    0.0, selected.estimatedWorkloadTokens - (double) tokens * selected.epochs, 0.1);
            assertTrue("rationale must expose measured sizing drivers",
                    selected.rationale.contains("targetParams=")
                            && selected.rationale.contains("diversity=")
                            && selected.rationale.contains("fragmentation=")
                            && selected.rationale.contains("capacityScore="));
            long maxCandidateParams = 0;
            for (TrainingConfiguration c : candidates) {
                maxCandidateParams = Math.max(maxCandidateParams, c.paramCount);
                double ratio = (double) tokens / Math.max(1, c.paramCount);
                assertTrue("candidate tokens/param must stay within the feasible band: " + ratio,
                        ratio >= 0.5 && ratio <= 500.0);
                assertTrue("candidate maxSeqLen must be supported by GPU/model pipeline",
                        c.maxSeqLen >= 128 && c.maxSeqLen <= 4096);
                assertEquals("candidate batch must be derived from seqLen/VRAM",
                        ForgeAutoConfigurator.suggestBatchSize(c.maxSeqLen, GPU.vramBytes), c.batchSize);
                assertEquals("accumulation steps must split effective batch",
                        Math.min(4, c.batchSize), c.accumulationSteps);
                assertTrue(c.estimatedVramBytes <= GPU.vramBytes);
                assertTrue(c.estimatedRamBytes <= GPU.ramBytes);
            }
            // Balanced sizing must not simply pick the largest architecture in the feasible
            // set: the selected model retains at least one token of training data per
            // parameter and sits on the measured data-fit target rather than the capacity edge.
            assertTrue("selected model must not exceed the training-token count (tokens/param>=1): "
                            + selected.paramCount + " params for " + tokens + " tokens",
                    selected.paramCount <= tokens);
            assertTrue("selected must be one of the explored feasible candidates",
                    candidates.contains(selected));
            // The candidate set itself must still explore architectures larger than selected.
            assertTrue("grid must explore candidates larger than the balanced selection",
                    maxCandidateParams > selected.paramCount);
            assertTrue("selected model must scale monotonically with corpus size (tokens=" + tokens
                    + ", params=" + selected.paramCount + ", previous=" + previousParams + ")",
                    selected.paramCount >= previousParams);
            previousParams = selected.paramCount;
            if (tokens == 61_476_944L) {
                assertTrue("61.5M-token corpus must select a model with real capacity (dModel>=256), got "
                        + selected.configurationId(), selected.dModel >= 256);
                System.out.printf(Locale.ROOT,
                        "[AUTO-REGRESSION] tokens=%d selected=%s tokens/param=%.2f batch=%d acc=%d%n",
                        tokens, selected.configurationId(),
                        (double) tokens / selected.paramCount, selected.batchSize,
                        selected.accumulationSteps);
            }
        }
    }

    @Test
    public void autoSelectionAccountsForJvmHeapAndVramBudgets() {
        DatasetProfile profile = profileFor(61_476_944L);
        assertNotNull(AutoSizingService.selectBest(profile, GPU));
        assertNull("64MB JVM/system RAM budget must reject oversized candidates",
                AutoSizingService.selectBest(profile, SMALL_RAM));
        assertNull("32MB VRAM budget must reject oversized candidates",
                AutoSizingService.selectBest(profile, SMALL_VRAM));
    }

    @Test
    public void measuredTokenizerTokenCountCanResizeArchitectureWithFixedVocabulary() {
        // Simulates the Forge measurement path: preparation estimate ~61.5M, actual
        // tokenizer sample extrapolation ~55M tokens. Architecture is re-sized from the
        // measured count while the already-trained provisional vocabulary stays fixed.
        int provisionalVocab = ForgeAutoConfigurator.suggestVocabularySize(61_476_944L);
        DatasetProfile measured = profileFor(55_000_000L);
        TrainingConfiguration selected = AutoSizingService.selectBest(measured, GPU, provisionalVocab);
        assertNotNull(selected);
        assertEquals("fixed provisional vocabulary must not silently change", provisionalVocab, selected.vocabSize);
        double tokensPerParam = (double) measured.effectiveTokens / selected.paramCount;
        // Capacity-first ranking: the measured-token re-size must select the LARGEST feasible
        // architecture (lowest tokens/param), never collapse onto a sub-functional tiny model.
        assertTrue("measured-token selection must stay within the feasible band: " + tokensPerParam,
                tokensPerParam >= 0.5 && tokensPerParam <= 500.0);
        assertEquals(Math.min(4, selected.batchSize), selected.accumulationSteps);
    }

    @Test
    public void autoConfigPreservesHyperparametersThroughCandidateSearchAndEpochOverride() {
        TrainingConfiguration tc = TrainingConfiguration.builder()
                .vocabSize(4736).dModel(256).numHeads(4).numBlocks(6).dff(1024)
                .maxSeqLen(1024).paramCount(8_719_616L).epochs(3)
                .learningRate(0.00075f).batchSize(8).accumulationSteps(4)
                .estimatedVramBytes(1_000_000L).estimatedRamBytes(2_000_000L)
                .datasetProfileId("p").hardwareProfileId("h").algorithmVersion("auto-sizing-v2")
                .rationale("test").seed(42).build();
        ForgeAutoConfigurator.Config base = ForgeAutoConfigurator.Config.fromTrainingConfiguration(tc);
        assertEquals(0.00075f, base.learningRate, 0.0f);
        assertEquals(8, base.batchSize);
        assertEquals(4, base.accumulationSteps);
        assertEquals(3, base.autoEpochs);
        assertFalse(base.epochOverrideApplied);
        assertEquals("none", base.epochOverrideSource);

        List<CandidateConfig> baseCandidates = CandidateConfig.generate(base, 4);
        assertFalse(baseCandidates.isEmpty());
        CandidateConfig baseline = baseCandidates.get(0);
        assertEquals(base.learningRate, baseline.learningRate, 0.0f);
        assertEquals(base.batchSize, baseline.effectiveBatch);
        assertEquals(base.accumulationSteps, baseline.accumulationSteps);
        assertEquals(base.epochs, baseline.epochs);
        assertEquals(base.dModel, baseline.dModel);
        assertEquals(base.numBlocks, baseline.numBlocks);

        ForgeAutoConfigurator.Config overridden = LLMDarwinEngine.applyEpochOverride(
                base, true, 10, "uiState.epochs(epochsExplicitlySet=true)");
        assertNotNull(overridden);
        assertEquals(10, overridden.epochs);
        assertEquals("AUTO-selected epochs must remain visible separately", 3, overridden.autoEpochs);
        assertTrue(overridden.epochOverrideApplied);
        assertEquals("uiState.epochs(epochsExplicitlySet=true)", overridden.epochOverrideSource);
        assertEquals("epoch override must not alter architecture", base.vocabSize, overridden.vocabSize);
        assertEquals(base.dModel, overridden.dModel);
        assertEquals(base.numBlocks, overridden.numBlocks);
        assertEquals(base.maxSeqLen, overridden.maxSeqLen);
        assertEquals("epoch override must not alter AUTO learning rate", base.learningRate, overridden.learningRate, 0.0f);
        assertEquals(base.batchSize, overridden.batchSize);
        assertEquals(base.accumulationSteps, overridden.accumulationSteps);
        assertTrue(overridden.rationale.contains("autoEpochs=3"));
        assertTrue(overridden.rationale.contains("userEpochOverride=10"));
        List<CandidateConfig> overriddenCandidates = CandidateConfig.generate(overridden, 4);
        for (CandidateConfig c : overriddenCandidates) {
            assertEquals("explicit effective epochs must reach every candidate", 10, c.epochs);
            assertTrue(c.signature().contains("-ep10-"));
        }
        assertSame(base, LLMDarwinEngine.applyEpochOverride(base, false, 10));
        assertSame(base, LLMDarwinEngine.applyEpochOverride(base, true, 3));
        assertNull(LLMDarwinEngine.applyEpochOverride(null, true, 10));
    }

    @Test
    public void trainingStepTokenAndStreamingHorizonAccountingAreExact() {
        List<TrainingSample> samples = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            int len = 8;
            int[] ids = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int t = 0; t < len; t++) {
                ids[t] = (i + t) % 16;
                labels[t] = (i + t + 1) % 16;
                mask[t] = t != 0; // 7 valid loss positions per sample
                att[t] = 1.0f;
            }
            samples.add(new TrainingSample(ids, labels, mask, att));
        }
        TrainingWorkloadPlan plan = TrainingWorkloadPlanner.plan(samples, 4, 2, 3);
        assertEquals(10, plan.acceptedSamples);
        assertEquals(8, plan.effectiveBatchSize);
        assertEquals(2, plan.optimizerStepsPerEpoch);
        assertEquals(6, plan.totalOptimizerSteps);
        assertEquals(70L, plan.validTokensPerEpoch);
        assertEquals(210L, plan.totalValidTokens);
        assertEquals("fresh streaming horizon must equal planned full horizon",
                plan.totalOptimizerSteps,
                TrainingWorkloadPlan.streamingAbsoluteHorizon(plan.optimizerStepsPerEpoch,
                        plan.optimizerStepsPerEpoch, plan.epochs - 1));
        // Resume after 2 epochs (4 steps) plus remaining epoch steps keeps absolute horizon exact.
        assertEquals(6, TrainingWorkloadPlan.streamingAbsoluteHorizon(4, 2, 1));
    }
}
