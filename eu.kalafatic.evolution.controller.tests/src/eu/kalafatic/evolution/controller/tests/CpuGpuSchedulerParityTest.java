package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * CPU/GPU learning-rate schedule parity for identical streaming training plans.
 *
 * <p>The CPU path ({@code EvoLlmTrainer.processStreamWindow}) and the CUDA path
 * ({@code GpuTrainingAdapter.processGpuChunk}) must select the same learning rate for the
 * same optimizer-step index, the same calibrated horizon and the same controller policy.
 * Before the D1 repair the CUDA path collapsed to {@code minLr} on step 2 while the CPU
 * path decayed normally, so this test would fail on the first epoch alone.</p>
 *
 * <p>Skipped (via {@link Assume}) when no CUDA device is present; the CPU-only schedule
 * mathematics are covered unconditionally by {@link GpuSchedulerMathTest}.</p>
 */
public class CpuGpuSchedulerParityTest {

    private static final int VOCAB = 16;
    private static final int SEQ_LEN = 32;
    private static final int EPOCHS = 3;
    private static final int MICRO_BATCH = 2;
    private static final int ACCUMULATION = 2;   // effective batch 4 -> 2 optimizer steps/epoch
    private static final int SAMPLES = 8;        // 2 optimizer steps per epoch, 6 total

    private static List<TrainingSample> samples() {
        Random rnd = new Random(42);
        List<TrainingSample> list = new ArrayList<>(SAMPLES);
        for (int i = 0; i < SAMPLES; i++) {
            int[] ids = new int[SEQ_LEN];
            int[] labels = new int[SEQ_LEN];
            boolean[] lossMask = new boolean[SEQ_LEN];
            float[] attMask = new float[SEQ_LEN];
            for (int t = 0; t < SEQ_LEN; t++) {
                ids[t] = rnd.nextInt(VOCAB);
                labels[t] = (ids[t] + 1) % VOCAB;
                lossMask[t] = true;
                attMask[t] = 1.0f;
            }
            list.add(new TrainingSample(ids, labels, lossMask, attMask));
        }
        return list;
    }

    private static EvoLlmModel model() {
        return new EvoLlmModel(VOCAB, 32, 2, 2, 64, SEQ_LEN, "rope");
    }

    private static final class LrRecorder implements EvoLlmTrainer.ProgressListener {
        final List<Double> lrs = new ArrayList<>();

        @Override
        public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount,
                               double currentLoss) {
            // unused
        }

        @Override
        public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                      long processedTokens, long totalTokens,
                                      double tokensPerSec, double stepsPerSec,
                                      double estimatedRemainingSeconds, double currentLoss,
                                      double learningRate) {
            lrs.add(learningRate);
        }
    }

    @Test
    public void cpuAndGpuStreamingPathsScheduleIdenticalLearningRates() {
        Assume.assumeTrue("No CUDA device available", CudaDevice.isAvailable());

        final float initialLr = 1.0e-3f;

        // ---- CPU path: same geometry, fixed controller (no adaptive LR / early stop) ----
        EvoLlmTrainer cpu = new EvoLlmTrainer(model());
        cpu.setLearningRate(initialLr);
        cpu.setMicroBatchSize(MICRO_BATCH);
        cpu.setAccumulationSteps(ACCUMULATION);
        cpu.setValidationSplitRatio(0.0f);
        cpu.setEarlyStoppingEnabled(false);
        cpu.setTrainingController(TrainingController.fixed());
        LrRecorder cpuLrs = new LrRecorder();
        cpu.addProgressListener(cpuLrs);
        eu.kalafatic.evolution.forge.trainer.api.TrainingResult cpuResult =
                cpu.train(samples(), (Iterable<TrainingSample>) null, EPOCHS);

        // ---- CUDA path: identical plan ----
        GpuTrainingAdapter gpu = new GpuTrainingAdapter(model());
        gpu.setInitialLearningRate(initialLr);
        gpu.setMicroBatchSize(MICRO_BATCH);
        gpu.setAccumulationSteps(ACCUMULATION);
        gpu.setValidationSplitRatio(0.0f);
        gpu.setAdaptiveLrEnabled(false);
        gpu.setEarlyStoppingEnabled(false);
        LrRecorder gpuLrs = new LrRecorder();
        gpu.addProgressListener(gpuLrs);
        gpu.train(samples(), (Iterable<TrainingSample>) null, EPOCHS);

        assertTrue("CPU path must report per-optimizer-step LR telemetry", !cpuLrs.lrs.isEmpty());
        assertTrue("CUDA path must report per-optimizer-step LR telemetry", !gpuLrs.lrs.isEmpty());
        assertEquals("CPU and CUDA paths must execute the same number of optimizer steps",
                cpuLrs.lrs.size(), gpuLrs.lrs.size());
        // Step accounting must agree across paths and with the calibrated horizon.
        int expectedSteps = (SAMPLES + MICRO_BATCH * ACCUMULATION - 1) / (MICRO_BATCH * ACCUMULATION) * EPOCHS;
        assertEquals("CPU executed steps", expectedSteps, cpuResult.getCompletedSteps());
        assertEquals("CUDA executed steps", expectedSteps, (int) gpu.getOptimizerStepsExecuted());
        assertEquals("CPU calibrated horizon", expectedSteps, cpuResult.getPlannedSteps());
        assertEquals("CUDA calibrated horizon", expectedSteps, gpu.getPlannedStreamingSteps());

        for (int i = 0; i < cpuLrs.lrs.size(); i++) {
            assertEquals("step " + (i + 1) + " LR must match between CPU and CUDA paths",
                    cpuLrs.lrs.get(i), gpuLrs.lrs.get(i), 1.0e-6);
        }

        // The trajectory must actually be a schedule, not a constant: the first step runs at
        // the configured initial LR and the last step at/near the floor.
        double first = gpuLrs.lrs.get(0);
        double last = gpuLrs.lrs.get(gpuLrs.lrs.size() - 1);
        assertEquals("first optimizer step must run at the configured initial LR",
                initialLr, first, 1.0e-9);
        assertTrue("the schedule must decay below the initial LR by the final step, got " + last,
                last < initialLr);

        System.out.println("[CPU/GPU-PARITY] lr trajectory (" + gpuLrs.lrs.size() + " steps): " + gpuLrs.lrs);
    }
}
