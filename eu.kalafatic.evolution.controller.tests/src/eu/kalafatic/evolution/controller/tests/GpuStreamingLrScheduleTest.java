package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Regression test for defect D1: the EVO-CUDA streaming path
 * ({@link GpuTrainingAdapter#train(Iterable, Iterable, int)} → {@code processGpuChunk})
 * computed its learning rate as {@code computeScheduledLr(step, max(1, step), 1)}.
 * With {@code totalSteps == step} the schedule's progress term collapsed to
 * {@code (step-1)/(step-1) = 1.0} for every optimizer step after warmup, so the
 * cosine decay returned {@code minLr} (5e-5) immediately and the configured
 * initial LR (e.g. 5e-4) never executed. Production run {@code 20261211-1856_task}
 * trained its entire 17-hour refinement at 10x-below-configured LR because of this.
 *
 * <p>The CPU streaming path ({@code EvoLlmTrainer.processStreamWindow}) was repaired
 * earlier via a calibrated {@code streamingTotalSteps} horizon; this test proves the
 * GPU path now implements the same semantics:</p>
 *
 * <ol>
 *   <li>every optimizer step of the first executed epoch runs at the configured
 *       initial LR (not {@code minLr});</li>
 *   <li>after the first epoch the horizon is calibrated
 *       (stepsPerEpoch * remainingEpochs) and later epochs decay above the floor
 *       for at least part of their execution;</li>
 *   <li>the reported totalSteps equals the calibrated horizon;</li>
 *   <li>the trajectory is non-increasing and ends at the schedule floor.</li>
 * </ol>
 *
 * <p>Skipped (via {@link Assume}) when no CUDA device is present.</p>
 */
public class GpuStreamingLrScheduleTest {

    /** Profile constants of {@code GpuTrainingAdapter}: minLr = 5e-5, default initialLr overridden here. */
    private static final float INITIAL_LR = 1.0e-3f;
    private static final float MIN_LR = 5.0e-5f;

    private static final class StepObservation {
        final int epoch;
        final int step;
        final int totalSteps;
        final double lr;

        StepObservation(int epoch, int step, int totalSteps, double lr) {
            this.epoch = epoch;
            this.step = step;
            this.totalSteps = totalSteps;
            this.lr = lr;
        }
    }

    @Test
    public void testStreamingGpuPathExecutesConfiguredInitialLrAndCalibratedCosineHorizon() {
        Assume.assumeTrue("No CUDA device available", CudaDevice.isAvailable());

        final int vocab = 16;
        final int seqLen = 32;
        final int epochs = 3;
        final int samplesPerEpoch = 8;   // microBatch 2 x acc 1 -> effective batch 2 -> 4 optimizer steps/epoch

        EvoLlmModel model = new EvoLlmModel(vocab, 32, 2, 2, 64, seqLen, "rope");
        GpuTrainingAdapter adapter = new GpuTrainingAdapter(model);
        adapter.setInitialLearningRate(INITIAL_LR);
        adapter.setMicroBatchSize(2);
        adapter.setAccumulationSteps(1);
        adapter.setValidationSplitRatio(0.0f);
        // Isolate the schedule itself from adaptive controller behavior: this test is
        // about which LR the scheduler SELECTS, not about controller multipliers.
        adapter.setAdaptiveLrEnabled(false);
        adapter.setEarlyStoppingEnabled(false);

        final List<StepObservation> observed = new ArrayList<>();
        adapter.addProgressListener(new EvoLlmTrainer.ProgressListener() {
            @Override
            public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount,
                                   double currentLoss) {
                // not used
            }

            @Override
            public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                          long processedTokens, long totalTokens,
                                          double tokensPerSec, double stepsPerSec,
                                          double estimatedRemainingSeconds, double currentLoss,
                                          double learningRate) {
                observed.add(new StepObservation(epoch, currentStep, totalSteps, learningRate));
            }
        });

        // Deterministic synthetic samples: label[t] = (input[t] + 1) % vocab.
        List<TrainingSample> train = new ArrayList<>(samplesPerEpoch);
        Random rnd = new Random(42);
        for (int i = 0; i < samplesPerEpoch; i++) {
            int[] ids = new int[seqLen];
            int[] labels = new int[seqLen];
            boolean[] lossMask = new boolean[seqLen];
            float[] attentionMask = new float[seqLen];
            for (int t = 0; t < seqLen; t++) {
                ids[t] = rnd.nextInt(vocab);
                labels[t] = (ids[t] + 1) % vocab;
                lossMask[t] = true;
                attentionMask[t] = 1.0f;
            }
            train.add(new TrainingSample(ids, labels, lossMask, attentionMask));
        }

        // 3-arg call with an Iterable source selects the STREAMING overload
        // (train(Iterable, Iterable, int)) — the exact production refinement path
        // used by LLMDarwinEngine with StreamingTrainingData.
        adapter.train(train, (Iterable<TrainingSample>) null, epochs);

        assertTrue("streaming GPU training must emit per-step LR telemetry", !observed.isEmpty());

        // ---- Steps of epoch 1 (before horizon calibration): must all be initialLr ----
        List<StepObservation> epoch1 = new ArrayList<>();
        List<StepObservation> later = new ArrayList<>();
        for (StepObservation o : observed) {
            if (o.epoch == 0) {
                epoch1.add(o);
            } else {
                later.add(o);
            }
        }
        assertTrue("must observe optimizer steps in the first epoch", !epoch1.isEmpty());
        for (StepObservation o : epoch1) {
            assertEquals("epoch 1 step " + o.step + " must execute the configured initialLr "
                            + "(the old computeScheduledLr(step, step, 1) form pinned it to minLr)",
                    INITIAL_LR, o.lr, 1.0e-9);
        }

        // ---- Horizon calibration: reported totalSteps == stepsPerEpoch * epochs ----
        int stepsPerEpoch = epoch1.size();
        long calibratedHorizon = (long) stepsPerEpoch * epochs;
        assertTrue("must observe optimizer steps after epoch 1", !later.isEmpty());
        for (StepObservation o : later) {
            assertEquals("after epoch 1 the streaming horizon must be calibrated to "
                            + "stepsPerEpoch * remainingEpochs = " + calibratedHorizon,
                    calibratedHorizon, o.totalSteps);
        }

        // ---- Decay above the floor: the calibrated schedule must leave minLr ----
        boolean sawAboveFloorAfterCalibration = false;
        for (StepObservation o : later) {
            if (o.lr > MIN_LR + 1.0e-9) {
                sawAboveFloorAfterCalibration = true;
                break;
            }
        }
        assertTrue("calibrated epochs must execute LR above minLr for at least part of their "
                + "execution (old defect: every post-warmup step == minLr)",
                sawAboveFloorAfterCalibration);

        // ---- Whole trajectory is non-increasing and ends at the schedule floor ----
        for (int i = 1; i < observed.size(); i++) {
            double prev = observed.get(i - 1).lr;
            double curr = observed.get(i).lr;
            assertTrue("LR trajectory must be non-increasing (step " + observed.get(i).step
                    + " of epoch " + observed.get(i).epoch + ": " + curr + " > " + prev + ")",
                    curr <= prev + 1.0e-9);
        }
        double finalLr = observed.get(observed.size() - 1).lr;
        assertTrue("final step must land on the schedule floor minLr=" + MIN_LR,
                Math.abs(finalLr - MIN_LR) < 1.0e-9);
        assertTrue("final step must be below the configured initialLr (decay actually ran)",
                finalLr < INITIAL_LR);

        // ---- Honest telemetry: the first reported totalSteps must not be the current step ----
        // (the old code reported totalSteps=0 forever; reporting optStep as the total
        // would fake a 100% progress bar).
        for (StepObservation o : epoch1) {
            assertTrue("pre-calibration totalSteps must be 0 (streaming measures, does not precompute), got "
                    + o.totalSteps, o.totalSteps == 0);
        }

        // ---- The calibrated full horizon and actual step/token accounting are exposed ----
        assertEquals("adapter must retain the calibrated absolute streaming horizon",
                calibratedHorizon, adapter.getPlannedStreamingSteps());
        assertEquals("executed optimizer steps must match observed telemetry",
                observed.size(), adapter.getOptimizerStepsExecuted());
        assertEquals("processed valid-loss tokens must equal steps × effective batch × seqLen",
                (long) observed.size() * 2L * seqLen, adapter.getProcessedTokens());

        System.out.println("[D1-REGRESSION] GPU streaming LR schedule: epoch1 steps=" + stepsPerEpoch
                + " all at initialLr=" + INITIAL_LR + "; calibrated horizon=" + calibratedHorizon
                + "; final lr=" + finalLr + " (minLr=" + MIN_LR + "); total observed steps="
                + observed.size());
    }
}
