package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.forge.controller.service.impl.CandidateConfig;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.StreamingShuffle;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Assume;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for the natural-language learning root-cause remediation:
 * <ul>
 *   <li>the CPU streaming trainer records, preserves and restores the best-validation
 *       checkpoint (parity with the batch path and GPU adapter);</li>
 *   <li>bounded deterministic per-epoch shuffling of streaming sources avoids the
 *       root-group-ordered batches of the canonical {@code .evodata} archive while
 *       remaining reproducible and resume-safe.</li>
 * </ul>
 */
public class ForgeStreamingLearningRemediationTest {

    private static List<TrainingSample> samples(int count, int len, int vocab) {
        List<TrainingSample> out = new ArrayList<>();
        for (int s = 0; s < count; s++) {
            int[] ids = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                ids[i] = (s + i) % Math.max(2, vocab);
                labels[i] = (s + i + 1) % Math.max(2, vocab);
                mask[i] = true;
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(ids, labels, mask, att));
        }
        return out;
    }

    private static List<TrainingSample> uniqueSamples(int count, int len, int vocab) {
        List<TrainingSample> out = new ArrayList<>();
        for (int s = 0; s < count; s++) {
            int[] ids = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                ids[i] = i == 0 ? s : (s * 7 + i) % vocab;
                labels[i] = i + 1 < len ? (ids[i] + 1) % vocab : (s * 11 + 3) % vocab;
                mask[i] = true;
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(ids, labels, mask, att));
        }
        return out;
    }

    private static List<Integer> idsOf(Iterable<TrainingSample> source) {
        List<Integer> ids = new ArrayList<>();
        for (TrainingSample s : source) ids.add(s.inputIds[0]);
        return ids;
    }

    @Test
    public void streamingShuffleIsBoundedDeterministicPermutationAndResumeSafe() {
        List<TrainingSample> distinct = uniqueSamples(200, 2, 256);
        List<Integer> natural = idsOf(distinct);

        List<Integer> epoch0 = idsOf(StreamingShuffle.forEpoch(distinct, 42L, 0));
        List<Integer> epoch0Repeat = idsOf(StreamingShuffle.forEpoch(distinct, 42L, 0));
        List<Integer> epoch1 = idsOf(StreamingShuffle.forEpoch(distinct, 42L, 1));

        assertEquals("shuffle must emit every sample exactly once", natural.size(), epoch0.size());
        assertEquals("shuffle must be a permutation", new LinkedHashSet<>(natural), new LinkedHashSet<>(epoch0));
        assertEquals("same seed+epoch must reproduce the identical order", epoch0, epoch0Repeat);
        assertFalse("shuffle must change the root-grouped source order", natural.equals(epoch0));
        assertFalse("different epochs must use different deterministic orders", epoch0.equals(epoch1));

        // A small bounded buffer still produces a complete permutation.
        List<Integer> smallBuffer = idsOf(StreamingShuffle.forEpoch(distinct, 7L, 2, 8));
        assertEquals(new LinkedHashSet<>(natural), new LinkedHashSet<>(smallBuffer));

        // Resume alignment: skipping k emitted samples on a fresh iterator yields the
        // exact suffix of the same epoch's deterministic sequence.
        int skip = 37;
        Iterator<TrainingSample> it = StreamingShuffle.forEpoch(distinct, 42L, 0).iterator();
        int skipped = 0;
        while (skipped < skip && it.hasNext()) {
            it.next();
            skipped++;
        }
        List<Integer> resumedSuffix = new ArrayList<>();
        while (it.hasNext()) resumedSuffix.add(it.next().inputIds[0]);
        assertEquals("deterministic suffix after skip must match the full epoch order",
                epoch0.subList(skip, epoch0.size()), resumedSuffix);
    }

    @Test
    public void trainerStreamingShuffleIsOptInAndPerEpochDeterministic() {
        List<TrainingSample> source = uniqueSamples(48, 8, 128);
        EvoLlmModel probe = new EvoLlmModel(128, 16, 2, 1, 32, 8, "rope");
        EvoLlmTrainer probeTrainer = new EvoLlmTrainer(probe);
        assertFalse("streaming shuffle must be opt-in", probeTrainer.isStreamingShuffleEnabled());

        long baseSeed = 42L;
        List<TrainingSample> expectedEpoch0 = new ArrayList<>();
        for (TrainingSample s : StreamingShuffle.forEpoch(source, baseSeed, 0)) expectedEpoch0.add(s);
        List<TrainingSample> expectedEpoch1 = new ArrayList<>();
        for (TrainingSample s : StreamingShuffle.forEpoch(source, baseSeed, 1)) expectedEpoch1.add(s);
        List<Integer> sourceOrder = new ArrayList<>();
        for (TrainingSample s : source) sourceOrder.add(s.inputIds[0]);
        List<Integer> order0 = new ArrayList<>();
        for (TrainingSample s : expectedEpoch0) order0.add(s.inputIds[0]);
        List<Integer> order1 = new ArrayList<>();
        for (TrainingSample s : expectedEpoch1) order1.add(s.inputIds[0]);
        assertFalse("epoch 0 shuffle must differ from source order", sourceOrder.equals(order0));
        assertFalse("epoch 1 shuffle must differ from epoch 0", order0.equals(order1));

        // Run A: trainer uses its own per-epoch shuffle.
        EvoLlmModel modelA = new EvoLlmModel(128, 16, 2, 1, 32, 8, "rope");
        EvoLlmTrainer trainerA = new EvoLlmTrainer(modelA);
        configureShuffledTrainer(trainerA, true, baseSeed);
        TrainingResult rA = trainerA.train(source, (Iterable<TrainingSample>) null, 2);
        assertEquals(2, rA.getCompletedEpochs());

        // Run B: identical trainer without shuffle, fed the exact expected per-epoch orders.
        EvoLlmModel modelB = new EvoLlmModel(128, 16, 2, 1, 32, 8, "rope");
        EvoLlmTrainer trainerB = new EvoLlmTrainer(modelB);
        configureShuffledTrainer(trainerB, false, baseSeed);
        final int[] epochCursor = {0};
        Iterable<TrainingSample> preShuffled = () -> {
            List<TrainingSample> chosen = epochCursor[0]++ == 0 ? expectedEpoch0 : expectedEpoch1;
            return chosen.iterator();
        };
        TrainingResult rB = trainerB.train(preShuffled, (Iterable<TrainingSample>) null, 2);
        assertEquals(2, rB.getCompletedEpochs());
        assertEquals("trainer shuffle must produce the StreamingShuffle order and losses",
                trainerB.getLossHistory(), trainerA.getLossHistory());
        assertEquals("trainer shuffle must match per-epoch pre-shuffled training weights",
                0.0, maxAbsDiff(snapshot(modelA), snapshot(modelB)), 0.0);

        // Determinism: a repeated shuffled run reproduces the same losses and weights.
        EvoLlmModel modelC = new EvoLlmModel(128, 16, 2, 1, 32, 8, "rope");
        EvoLlmTrainer trainerC = new EvoLlmTrainer(modelC);
        configureShuffledTrainer(trainerC, true, baseSeed);
        TrainingResult rC = trainerC.train(source, (Iterable<TrainingSample>) null, 2);
        assertEquals(trainerA.getLossHistory(), trainerC.getLossHistory());
        assertEquals(0.0, maxAbsDiff(snapshot(modelA), snapshot(modelC)), 0.0);
    }

    private static void configureShuffledTrainer(EvoLlmTrainer trainer, boolean shuffle, long seed) {
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setBaseSeed(seed);
        trainer.setTrainingController(TrainingController.fixed());
        trainer.setEarlyStoppingEnabled(false);
        trainer.setStreamingShuffleEnabled(shuffle);
    }

    private static double maxAbsDiff(double[] a, double[] b) {
        double max = 0.0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            max = Math.max(max, Math.abs(a[i] - b[i]));
        }
        return max;
    }

    @Test
    public void gpuStreamingShuffleCompletesDeterministically() {
        int vocab = 64, dModel = 32, heads = 2, blocks = 1, dff = 64, seq = 16;
        List<TrainingSample> source = new ArrayList<>();
        for (int s = 0; s < 32; s++) {
            int[] ids = new int[seq];
            int[] labels = new int[seq];
            boolean[] mask = new boolean[seq];
            float[] att = new float[seq];
            for (int i = 0; i < seq; i++) {
                ids[i] = (s * 7 + i * 3) % vocab;
                labels[i] = i + 1 < seq ? ids[i + 1] : (ids[i] + 1) % vocab;
                mask[i] = true;
                att[i] = 1.0f;
            }
            source.add(new TrainingSample(ids, labels, mask, att));
        }
        float[][] results = new float[2][];
        List<Double>[] histories = new List[2];
        for (int run = 0; run < 2; run++) {
            EvoLlmModel model = new EvoLlmModel(vocab, dModel, heads, blocks, dff, seq, "rope");
            GpuTrainingAdapter gpu;
            try {
                gpu = new GpuTrainingAdapter(model);
            } catch (Throwable t) {
                Assume.assumeNoException("EVO-CUDA runtime unavailable in this JVM", t);
                return;
            }
            gpu.setMicroBatchSize(4);
            gpu.setAccumulationSteps(1);
            gpu.setValidationSplitRatio(0.0f);
            gpu.setInitialLearningRate(1e-3f);
            gpu.setEarlyStoppingEnabled(false);
            gpu.setAdaptiveLrEnabled(false);
            gpu.setStreamingShuffleEnabled(true);
            gpu.train(source, java.util.Collections.<TrainingSample>emptyList(), 2);
            assertTrue("GPU streaming training must execute optimizer steps", gpu.getOptimizerStepsExecuted() > 0);
            assertTrue("GPU streaming training must complete both epochs", gpu.getEpochsTrained() == 2);
            histories[run] = gpu.getLossHistory();
            results[run] = gpu.flattenWeights().clone();
            assertTrue("loss history must be finite", histories[run].size() == 2
                    && Double.isFinite(histories[run].get(0)) && Double.isFinite(histories[run].get(1)));
        }
        assertEquals(histories[0].size(), histories[1].size());
        for (int i = 0; i < histories[0].size(); i++) {
            assertEquals("deterministic GPU shuffle must reproduce the loss history (FP32 atomics permit tiny ordering noise)",
                    histories[0].get(i), histories[1].get(i), 1e-4);
        }
        double[] a = new double[results[0].length];
        double[] b = new double[results[1].length];
        for (int i = 0; i < a.length; i++) {
            a[i] = results[0][i];
            b[i] = results[1][i];
        }
        double weightDiff = maxAbsDiff(a, b);
        System.out.println("[STREAM-SHUFFLE-GPU] weightMaxAbsDiff=" + weightDiff);
        assertTrue("deterministic GPU shuffle must reproduce equivalent weights (FP32 atomics permit tiny ordering noise), diff="
                + weightDiff, weightDiff < 1e-2);
    }


    @Test
    public void candidateClipMetadataMatchesAppliedGradientNormAndCpuRefinementParityHelper() throws Exception {
        ForgeAutoConfigurator.Config base = ForgeAutoConfigurator.Config.fromTrainingConfiguration(
                eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration.builder()
                        .vocabSize(1664).dModel(128).numHeads(2).numBlocks(4).dff(512)
                        .maxSeqLen(256).paramCount(1_475_712L).epochs(3)
                        .learningRate(0.0005f).batchSize(8).accumulationSteps(2)
                        .estimatedVramBytes(1000L).estimatedRamBytes(1000L)
                        .datasetProfileId("p").hardwareProfileId("h").algorithmVersion("test")
                        .rationale("test").seed(42).build());
        List<CandidateConfig> cs = CandidateConfig.generate(base, 6);
        assertTrue(cs.size() >= 2);
        for (CandidateConfig c : cs) {
            assertEquals("candidate clip metadata must match the applied maxGradNorm=1.0 policy",
                    1.0f, c.clipFactor, 0.0f);
        }

        EvoLlmModel model = new EvoLlmModel(16, 8, 2, 1, 16, 8, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model);
        float defaultLr = getFloatField(trainer, "initialLr");
        LLMDarwinEngine.configureCpuRefinementTraining(trainer, base, 14_290_432L);
        assertTrue("CPU AUTO refinement must enable the shared early-stopping/adaptive controller",
                trainer.isEarlyStoppingEnabled());
        assertEquals("CPU AUTO refinement must use the AUTO model-size LR like the GPU path",
                ForgeAutoConfigurator.suggestLearningRate(14_290_432L),
                getFloatField(trainer, "initialLr"), 0.0f);
        assertFalse("AUTO LR must differ from the EVO_FAST profile default for a large model",
                getFloatField(trainer, "initialLr") == defaultLr);

        EvoLlmModel model2 = new EvoLlmModel(16, 8, 2, 1, 16, 8, "rope");
        EvoLlmTrainer trainer2 = new EvoLlmTrainer(model2);
        float lr2 = getFloatField(trainer2, "initialLr");
        LLMDarwinEngine.configureCpuRefinementTraining(trainer2, null, 14_290_432L);
        assertFalse("explicit presets keep fixed-epoch/fixed-LR CPU behavior",
                trainer2.isEarlyStoppingEnabled());
        assertEquals(lr2, getFloatField(trainer2, "initialLr"), 0.0f);
    }

    private static float getFloatField(Object o, String name) throws Exception {
        java.lang.reflect.Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.getFloat(o);
    }

    private static double[] snapshot(EvoLlmModel model) {
        int total = 0;
        for (eu.kalafatic.evolution.forge.math.api.Tensor t : model.parameters()) total += t.getData().length;
        double[] flat = new double[total];
        int pos = 0;
        for (eu.kalafatic.evolution.forge.math.api.Tensor t : model.parameters()) {
            float[] data = t.getData();
            for (int i = 0; i < data.length; i++) flat[pos++] = data[i];
        }
        return flat;
    }

    private static boolean sameWeights(double[] a, double[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    @Test
    public void streamingTrainerCapturesAndRestoresBestValidationCheckpoint() {
        List<TrainingSample> train = samples(32, 8, 16);
        // Validation epoch 1 sees the training distribution (easy); subsequent epochs see
        // deliberately inconsistent labels (hard), so the best epoch is clearly not final.
        List<TrainingSample> hardVal = new ArrayList<>();
        for (TrainingSample s : train) {
            int[] wrong = new int[s.labels.length];
            for (int i = 0; i < wrong.length; i++) wrong[i] = (s.labels[i] + 7) % 16;
            hardVal.add(new TrainingSample(s.inputIds.clone(), wrong, s.lossMask.clone(), s.attentionMask.clone()));
        }
        AtomicInteger valCalls = new AtomicInteger();
        Iterable<TrainingSample> valSource = () -> (valCalls.getAndIncrement() == 0 ? train : hardVal).iterator();

        EvoLlmModel model = new EvoLlmModel(16, 16, 2, 1, 32, 8, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model);
        trainer.setMicroBatchSize(4);
        trainer.setAccumulationSteps(1);
        trainer.setValidationSplitRatio(0.0f);
        trainer.setTrainingController(new TrainingController(0.0, Double.POSITIVE_INFINITY,
                Double.POSITIVE_INFINITY, 3, Integer.MAX_VALUE, 0.0625f, false, false));
        trainer.setEarlyStoppingEnabled(false);
        final List<double[]> epochWeights = new ArrayList<>();
        final List<Double> epochValLosses = new ArrayList<>();
        trainer.addProgressListener(new EvoLlmTrainer.ProgressListener() {
            @Override public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {}
            @Override public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
                epochWeights.add(snapshot(model));
                epochValLosses.add(valLoss);
            }
        });

        TrainingResult result = trainer.train(train, valSource, 4);
        assertEquals("all epochs must complete under the fixed controller", 4, result.getCompletedEpochs());
        assertTrue("streaming trainer must capture a best-validation checkpoint", trainer.hasBestCheckpoint());
        assertTrue("best epoch must be recorded", trainer.getBestEpoch() > 0);
        assertTrue("best validation loss must be finite", Double.isFinite(trainer.getBestValLoss()));

        int expectedBest = 1;
        for (int e = 1; e < epochValLosses.size(); e++) {
            if (epochValLosses.get(e) < epochValLosses.get(expectedBest - 1)) expectedBest = e + 1;
        }
        assertEquals("best epoch must match the lowest observed validation loss", expectedBest, trainer.getBestEpoch());
        assertEquals("best validation loss must match the recorded minimum",
                epochValLosses.get(expectedBest - 1), trainer.getBestValLoss(), 1e-9);
        double[] finalWeights = snapshot(model);
        assertTrue("restoring best checkpoint must succeed", trainer.restoreBestCheckpoint());
        assertTrue("restored weights must equal the best epoch snapshot",
                sameWeights(snapshot(model), epochWeights.get(expectedBest - 1)));
        if (expectedBest < epochValLosses.size()) {
            assertFalse("restored best weights must differ from the final epoch weights",
                    sameWeights(snapshot(model), finalWeights));
        }
    }
}
