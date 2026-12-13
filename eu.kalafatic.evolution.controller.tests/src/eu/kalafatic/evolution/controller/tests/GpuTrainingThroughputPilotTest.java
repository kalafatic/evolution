package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * Resource pilot: measures EVO-CUDA training throughput for the natural-language experiment
 * configuration so the corpus size and epoch count can be chosen from measured numbers
 * instead of guesses. Uses synthetic random tokens — this is a PERFORMANCE probe only, not
 * language-learning evidence.
 */
public class GpuTrainingThroughputPilotTest {

    @Test
    public void measureThroughputForNaturalLanguageConfiguration() {
        Assume.assumeTrue("no CUDA device", CudaDevice.isAvailable());

        final int vocab = 4096;
        final int seqLen = 256;
        final int microBatch = 32;
        final int steps = 40;

        EvoLlmModel model = new EvoLlmModel(vocab, 256, 4, 4, 1024, seqLen, "rope");
        long params = model.parameters().stream().mapToLong(t -> t.getSize()).sum();
        System.out.println("[GPU-PILOT] params=" + params + " seqLen=" + seqLen
                + " microBatch=" + microBatch + " steps=" + steps);

        Random rnd = new Random(1);
        List<TrainingSample> samples = new ArrayList<>(microBatch * steps);
        for (int i = 0; i < microBatch * steps; i++) {
            int[] ids = new int[seqLen];
            int[] labels = new int[seqLen];
            boolean[] mask = new boolean[seqLen];
            float[] att = new float[seqLen];
            int len = 96 + rnd.nextInt(seqLen - 96);
            for (int t = 0; t < seqLen; t++) {
                ids[t] = rnd.nextInt(vocab);
                labels[t] = rnd.nextInt(vocab);
                mask[t] = t < len;
                att[t] = t < len ? 1.0f : 0.0f;
            }
            samples.add(new TrainingSample(ids, labels, mask, att));
        }

        GpuTrainingAdapter adapter = new GpuTrainingAdapter(model);
        adapter.setMicroBatchSize(microBatch);
        adapter.setAccumulationSteps(1);
        adapter.setInitialLearningRate(1e-3f);
        adapter.setValidationSplitRatio(0.0f);
        adapter.setEarlyStoppingEnabled(false);
        adapter.setAdaptiveLrEnabled(false);

        long start = System.nanoTime();
        adapter.train(samples, (Iterable<TrainingSample>) null, 1);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        long tokens = (long) samples.size() * seqLen;
        double tokPerSec = tokens * 1000.0 / Math.max(1, elapsedMs);
        System.out.printf("[GPU-PILOT] device=%s backend=%s executedSteps=%d tokens=%d elapsed=%d ms throughput=%.0f tok/s%n",
                adapter.getActualDevice(), adapter.getBackendName(),
                adapter.getOptimizerStepsExecuted(), tokens, elapsedMs, tokPerSec);
        System.out.printf("[GPU-PILOT] implied runtime for 5M token-positions: %.1f min%n",
                (5_000_000.0 / Math.max(1.0, tokPerSec)) / 60.0);

        assertTrue("pilot must actually execute on the GPU backend, got " + adapter.getBackendName(),
                adapter.getBackendName() != null && adapter.getBackendName().toUpperCase().contains("CUDA"));
        assertTrue("pilot must execute optimizer steps", adapter.getOptimizerStepsExecuted() > 0);
    }
}
