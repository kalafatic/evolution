package eu.kalafatic.evolution.forge.trainer.device;

import java.io.DataOutputStream;
import java.io.IOException;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.StreamingShuffle;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCalibrationResult;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlanner;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.gpu.adapter.ForgeTrainingRuntime;
import eu.kalafatic.evolution.gpu.adapter.GpuExecutionPlan;
import eu.kalafatic.evolution.gpu.adapter.GpuHardwareAdapter;
import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Adapter that connects the canonical {@link EvoLlmModel} to the existing EVO-CUDA
 * backend ({@link GpuTrainingEngine}), so the real Forge training loop can run on GPU
 * while keeping the model, tokenizer and dataset formats unchanged.
 *
 * <p>The adapter flattens the model's {@link Tensor} parameters into the GPU engine's
 * flat weight layout (the parameter <em>order</em> is identical: embedding, then per
 * block [attn_norm, WQ, WK, WV, WO, ffn_norm, W1, W3, W2], then output_norm, then the
 * un-tied output head), runs forward/backward/AdamW on device, and writes the updated
 * weights back into the same model. It does not re-implement the model architecture —
 * the kernels are the existing {@link GpuTrainingEngine}.</p>
 *
 * <p>Training-loop semantics (shuffle seed, 10% validation split, micro-batch x
 * gradient accumulation, MEAN_PER_TOKEN gradient normalisation, warmup + cosine LR
 * schedule, rank-1 parameters excluded from weight decay) mirror {@link EvoLlmTrainer}
 * so CPU and GPU runs are numerically comparable.</p>
 */
public class GpuTrainingAdapter {

    private EvoLlmModel model;
    private final GpuTrainingEngine.Config gpuCfg;
    private final List<Double> lossHistory = new ArrayList<>();
    private final long parameterCount;
    private float initialLr = 1e-3f;
    private final float minLr = 5e-5f;
    private final float weightDecay = 0.01f;

    private int microBatchSize = 4;
    private int accumulationSteps = 2;
    private long baseSeed = 42L;
    private boolean streamingShuffleEnabled = false;
    private float validationSplitRatio = 0.1f;
    private volatile boolean stopRequested = false;
    private final List<EvoLlmTrainer.ProgressListener> progressListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private String lastFailureReason;
    private long forwardNanos;
    private long backwardNanos;
    private long optimizerNanos;
    private long optimizerStepsExecuted;
    private long transferNanos;
    private int skippedWindows;
    private final List<String> skippedWindowReasons = new ArrayList<>();

    /**
     * Reusable per-sample loss-mask scratch buffer (grown to the largest sequence length
     * seen). The GPU training loop previously allocated a fresh {@code float[]} for every
     * sample, producing ~915 MB of transient garbage over a 3-epoch refinement. The buffer
     * is safe to reuse because {@code accumulate} and {@code forwardLoss} are synchronous
     * (they copy the mask to device and synchronize before returning) and now transfer only
     * {@code t} floats via the length-aware {@code memcpyHtoD}.
     */
    private float[] reusableLossMask = new float[0];
    private TrainingCheckpoint resumeCheckpoint;
    private float currentLr = initialLr;
    private String expectedDatasetFingerprint;
    private Map<String, Integer> expectedTokenizerVocab;

    // Complete execution-state snapshots (persisted by TrainingCheckpoint resume trailer).
    private long streamingPlannedTokens = 0L;
    private int streamingHorizonHintSteps = 0;
    private long streamingHorizonHintTokens = 0L;
    private int streamingWarmupSteps = 0;
    private int schedulerTotalStepsSnapshot = -1;
    private int schedulerWarmupStepsSnapshot = 0;
    private long plannedTotalTokensSnapshot = -1L;
    // Live mid-epoch state for interruptible, exact mid-epoch checkpoints.
    private boolean liveEpochActive = false;
    private int liveEpochIndex = -1;
    private long liveSamplesConsumedInEpoch = 0L;
    private double liveEpochValidTokens = 0.0;
    private double liveEpochLossSum = 0.0;

    // Dynamic-epoch (patience-based early stopping) state. Training continues while the
    // validation (or train, when no validation split is present) loss improves, and stops
    // when it stagnates for `earlyStoppingPatience` consecutive epochs, restoring the best
    // checkpoint seen so far. This replaces a fixed epoch count with a measured stopping
    // criterion.
    private int earlyStoppingPatience = 3;
    private double earlyStoppingMinDelta = 0.0005;
    private boolean earlyStoppingEnabled = true;
    private int bestEpoch = -1;
    private double bestEpochLoss = Double.POSITIVE_INFINITY;
    private float[] bestWeights;
    private String earlyStopReason;
    private int epochsTrained;

    // Shared TrainingController used by the most recent train() run (created fresh per
    // run from the adapter's policy settings). Stored as a field so captureCheckpoint()
    // can persist its accumulated decision state and a resume can restore it.
    private TrainingController trainingController;

    // Dynamic training controller: adaptive learning rate (halve on stagnation) and
    // divergence recovery (restore best checkpoint + halve LR on a loss spike).
    private float lrMultiplier = 1.0f;
    private double divergenceFactor = 2.0;
    private boolean adaptiveLrEnabled = true;
    private int reducedLrCount;
    private int recoveryCount;

    // Generalization-gap / overfitting tracking: a rising validation loss while training
    // loss still falls is the overfitting signature (distinct from stagnation/divergence).
    private double bestValLoss = Double.POSITIVE_INFINITY;
    private double lastValLoss = Double.NaN;
    private double bestTrainLoss = Double.POSITIVE_INFINITY;
    private double overfitRatio = 0.10;
    private int overfitPatience = 2;
    private double lastTrainValGap = Double.NaN;
    private boolean overfitDetected;

    public GpuTrainingAdapter(EvoLlmModel model) {
        if (model == null) {
            throw new IllegalArgumentException("EvoLlmModel cannot be null");
        }
        this.model = model;
        this.gpuCfg = buildConfig(model);
        this.parameterCount = model.parameters().stream().mapToLong(Tensor::getSize).sum();
    }

    private static GpuTrainingEngine.Config buildConfig(EvoLlmModel m) {
        GpuTrainingEngine.Config c = new GpuTrainingEngine.Config();
        c.vocabSize = m.getVocabSize();
        c.dModel = m.getDModel();
        c.numHeads = m.getNumHeads();
        c.numBlocks = m.getNumBlocks();
        c.dff = m.getDff();
        c.maxSeqLen = Math.max(1, m.getMaxSeqLen());
        c.useRoPE = m.getArchitecture().usesRoPE();
        // Match EvoLlmTrainer's fixed maxGradNorm clipping exactly. The GPU engine's
        // default adaptive clipFactor (4x EMA) leaves large gradient spikes unclipped,
        // which made GPU training diverge from CPU optimization on the same batches.
        c.clipFactor = 0.0f;
        c.maxGradNorm = 1.0f;
        return c;
    }

    // ------------------------------------------------------------------
    // Configuration (mirrors EvoLlmTrainer)
    // ------------------------------------------------------------------
    public void setMicroBatchSize(int microBatchSize) {
        this.microBatchSize = Math.max(1, microBatchSize);
    }

    public void setAccumulationSteps(int steps) {
        this.accumulationSteps = Math.max(1, steps);
    }

    public void setBaseSeed(long seed) {
        this.baseSeed = seed;
    }

    /** Enables deterministic bounded per-epoch shuffle of a streaming training source. */
    public void setStreamingShuffleEnabled(boolean enabled) { this.streamingShuffleEnabled = enabled; }
    public boolean isStreamingShuffleEnabled() { return streamingShuffleEnabled; }

    /**
     * Optional up-front horizon for a streaming source. Without it the first epoch runs
     * at constant initial LR and the cosine schedule can only be calibrated afterwards.
     * When the caller has an authoritative window/step estimate (e.g. Forge refinement),
     * providing it enables the same 3% linear warmup + cosine schedule as list training.
     */
    public void setStreamingHorizonHint(int plannedTotalSteps, long plannedTotalTokens) {
        this.streamingHorizonHintSteps = Math.max(0, plannedTotalSteps);
        this.streamingHorizonHintTokens = Math.max(0L, plannedTotalTokens);
    }

    /** Sets the initial learning rate (the cosine/warmup schedule starts from this). */
    public void setInitialLearningRate(float lr) {
        this.initialLr = lr > 0.0f ? lr : 1e-3f;
    }

    public float getInitialLearningRate() {
        return initialLr;
    }

    /**
     * Controls the internal train/validation split performed by this adapter. When the
     * caller has already split the dataset (e.g. candidate screening pre-splits 80/20 and
     * evaluates validation externally), set this to {@code 0.0f} so every provided sample
     * is used for training and no sample is silently re-held-out. Default {@code 0.1f}
     * preserves the standalone behaviour of {@link EvoLlmTrainer}.
     */
    public void setValidationSplitRatio(float ratio) {
        this.validationSplitRatio = Math.max(0.0f, Math.min(0.5f, ratio));
    }

    public float getValidationSplitRatio() {
        return validationSplitRatio;
    }

    /** Number of consecutive epochs with no improvement before training stops early. */
    public void setEarlyStoppingPatience(int patience) {
        this.earlyStoppingPatience = Math.max(1, patience);
    }

    /** Minimum validation-loss improvement (nats) that counts as "progress". */
    public void setEarlyStoppingMinDelta(double minDelta) {
        this.earlyStoppingMinDelta = Math.max(0.0, minDelta);
    }

    /** Enables/disables patience-based early stopping (default enabled). */
    public void setEarlyStoppingEnabled(boolean enabled) {
        this.earlyStoppingEnabled = enabled;
    }

    public boolean isEarlyStoppingEnabled() {
        return earlyStoppingEnabled;
    }

    /** Epoch (1-based) with the best validation/train loss, or {@code -1}. */
    public int getBestEpoch() {
        return bestEpoch;
    }

    /** Best validation/train loss observed during the last {@link #train} run. */
    public double getBestEpochLoss() {
        return bestEpochLoss;
    }

    /** Best held-out validation loss observed during the last {@link #train} run, or
     * {@link Double#POSITIVE_INFINITY} when no validation split was measured. */
    public double getBestValLoss() {
        return bestValLoss;
    }

    /** Validation loss observed at the most recent completed epoch (NaN when unavailable). */
    public double getLastValLoss() {
        return lastValLoss;
    }

    /** Human-readable reason for early stopping, or {@code null} when not triggered. */
    public String getEarlyStopReason() {
        return earlyStopReason;
    }

    /** Number of epochs actually executed in the last {@link #train} run. */
    public int getEpochsTrained() {
        return epochsTrained;
    }

    /** Enables adaptive learning-rate reduction on stagnation (default enabled). */
    public void setAdaptiveLrEnabled(boolean enabled) {
        this.adaptiveLrEnabled = enabled;
    }

    /** Loss ratio over the best-seen loss that counts as divergence (default 2.0). */
    public void setDivergenceFactor(double factor) {
        this.divergenceFactor = Math.max(1.0, factor);
    }

    /** Number of times the learning rate was halved in the last {@link #train} run. */
    public int getReducedLrCount() {
        return reducedLrCount;
    }

    /** Number of divergence recoveries performed in the last {@link #train} run. */
    public int getRecoveryCount() {
        return recoveryCount;
    }

    /** Validation-loss ratio above the best that counts as overfitting (default 0.10). */
    public void setOverfitRatio(double ratio) {
        this.overfitRatio = Math.max(0.0, ratio);
    }

    /** Consecutive overfitting epochs before stopping (default 2). */
    public void setOverfitPatience(int patience) {
        this.overfitPatience = Math.max(1, patience);
    }

    /** Whether the last {@link #train} run was stopped for overfitting. */
    public boolean isOverfitDetected() {
        return overfitDetected;
    }

    /** Last recorded train/validation generalization gap (val - train), or NaN. */
    public double getLastTrainValGap() {
        return lastTrainValGap;
    }

    /**
     * Computes the authoritative {@link TrainingWorkloadPlan} for a dataset using the EXACT
     * same validation split and batching semantics as {@link #train}, so the planned
     * optimizer-step count and the executed step count always agree.
     */
    public TrainingWorkloadPlan planWorkload(List<TrainingSample> samples, int epochs) {
        List<TrainingSample> dataset = new ArrayList<>(samples);
        Collections.shuffle(dataset, new Random(baseSeed));
        int valCount = (int) (dataset.size() * validationSplitRatio);
        List<TrainingSample> trainSamples = new ArrayList<>(
                dataset.subList(0, Math.max(1, dataset.size() - valCount)));
        List<TrainingSample> valSamples = valCount > 0
                ? new ArrayList<>(dataset.subList(dataset.size() - valCount, dataset.size()))
                : Collections.emptyList();
        return TrainingWorkloadPlanner.plan(trainSamples, valSamples, microBatchSize, accumulationSteps, epochs);
    }

    /**
     * Runs the native GPU calibration benchmark against the adapter's actual model
     * configuration and the requested sequence length / batch / accumulation, returning a
     * backend-neutral {@link TrainingCalibrationResult} (so callers do not need a direct
     * dependency on the GPU bundle). On any failure a non-finite result with an error is
     * returned rather than propagating an exception.
     */
    public TrainingCalibrationResult calibrate(
            int sequenceLength, int batchSize, int accumulationSteps, int warmupSteps, int measuredSteps) {
        try {
            eu.kalafatic.evolution.gpu.trainer.GpuCalibrationBenchmark.Config cfg =
                    new eu.kalafatic.evolution.gpu.trainer.GpuCalibrationBenchmark.Config();
            cfg.engine = gpuCfg;
            cfg.sequenceLength = sequenceLength;
            cfg.configuredBatchSize = batchSize;
            cfg.accumulationSteps = accumulationSteps;
            cfg.warmupSteps = warmupSteps;
            cfg.measuredSteps = measuredSteps;
            cfg.seed = baseSeed;
            eu.kalafatic.evolution.gpu.trainer.GpuCalibrationResult r =
                    new eu.kalafatic.evolution.gpu.trainer.GpuCalibrationBenchmark().calibrate(cfg);
            return new TrainingCalibrationResult(
                    r.tokensPerSecond, r.forwardMs, r.backwardMs, r.optimizerMs,
                    r.peakVramBytes, r.gpuName, r.computeCapabilityMajor, r.computeCapabilityMinor,
                    r.confidenceLabel, r.finite, r.errors.isEmpty() ? null : String.join("; ", r.errors));
        } catch (Throwable t) {
            return new TrainingCalibrationResult(0.0, 0.0, 0.0, 0.0, 0L, "", 0, 0, "LOW", false, t.toString());
        }
    }

    /**
     * Configures a checkpoint to resume from. When set, the next {@link #train} call
     * restores model weights, AdamW moments and the optimizer step counter from the
     * checkpoint before continuing (epoch-granularity, matching {@link EvoLlmTrainer}).
     */
    public void setResumeCheckpoint(TrainingCheckpoint checkpoint) {
        this.resumeCheckpoint = checkpoint;
    }

    public TrainingCheckpoint getResumeCheckpoint() {
        return resumeCheckpoint;
    }

    /** Binds resume validation to a dataset fingerprint and tokenizer vocabulary. */
    public void setResumeIdentity(String datasetFingerprint, Map<String, Integer> tokenizerVocab) {
        this.expectedDatasetFingerprint = datasetFingerprint;
        this.expectedTokenizerVocab = tokenizerVocab != null ? new HashMap<>(tokenizerVocab) : null;
    }

    /**
     * Captures the GPU training state into a {@link TrainingCheckpoint} using the existing
     * checkpoint infrastructure: model weights, AdamW first/second moments and the optimizer
     * step counter (when {@link #setCaptureCheckpointEnabled} was enabled before the last
     * {@link #train} run — otherwise only the model weights are captured, since the moments
     * are not downloaded to the host by default), learning rate, seed, dataset fingerprint
     * and tokenizer vocabulary.
     */
    public TrainingCheckpoint captureCheckpoint(String runId, String modelName, int completedEpochs,
                                                float lastTrainLoss, float lastValLoss,
                                                String datasetFingerprint, Map<String, Integer> vocab) {
        // A checkpoint captured mid-run must contain the CURRENT optimizer moments and step
        // counter. Previously these were only downloaded at the very end of train(), so
        // every mid-epoch/epoch checkpoint reported steps=0 and zero AdamW moments, which
        // made resume from those checkpoints lose optimizer state.
        refreshCheckpointState();
        List<Tensor> params = model.parameters();
        int total = 0;
        for (Tensor p : params) total += p.getData().length;
        float[] flatM = (lastMomentsM != null && lastMomentsM.length == total) ? lastMomentsM : null;
        float[] flatV = (lastMomentsV != null && lastMomentsV.length == total) ? lastMomentsV : null;
        TrainingCheckpoint chk = TrainingCheckpoint.captureFlat(runId, modelName, model, completedEpochs,
                stepCountSnapshot, lastTrainLoss, lastValLoss, currentLr, baseSeed,
                datasetFingerprint, flatM, flatV, vocab, lastProcessedTokens);
        populateCheckpointResumeMetadata(chk, true);
        return chk;
    }

    /** Shared controller/scheduler/partial-epoch metadata for captured checkpoints. */
    private void populateCheckpointResumeMetadata(TrainingCheckpoint chk, boolean includeBestArray) {
        chk.setControllerState(trainingController);
        int schedTotal = streamingPlannedSteps > 0 ? streamingPlannedSteps : schedulerTotalStepsSnapshot;
        int schedWarmup = schedulerWarmupStepsSnapshot;
        long plannedTokens = streamingPlannedSteps > 0 ? streamingPlannedTokens : plannedTotalTokensSnapshot;
        if (schedTotal >= 0) chk.setSchedulerState(schedTotal, schedWarmup, plannedTokens);
        chk.setLossHistory(lossHistory);
        if (bestWeights != null) {
            if (includeBestArray) chk.setBestValidationWeights(bestWeights);
            else chk.setBestValidationWeightsLength(bestWeights.length);
        }
        if (liveEpochActive && liveEpochIndex >= 0) {
            chk.setPartialEpochState(liveEpochIndex, liveSamplesConsumedInEpoch, 0,
                    liveEpochValidTokens, liveEpochLossSum);
        } else {
            chk.clearPartialEpochState();
        }
    }

    /**
     * Captures only checkpoint metadata/resume state. Pair with {@link #capturePayloadSource()}
     * and {@link TrainingCheckpoint#saveAtomic(java.nio.file.Path, TrainingCheckpoint.PayloadSource)}
     * to persist without cloning model/optimizer payload arrays into heap.
     */
    public TrainingCheckpoint captureCheckpointMetadata(String runId, String modelName, int completedEpochs,
                                                        float lastTrainLoss, float lastValLoss,
                                                        String datasetFingerprint, Map<String, Integer> vocab) {
        refreshCheckpointState();
        TrainingCheckpoint chk = TrainingCheckpoint.captureMetadata(runId, modelName, model,
                completedEpochs, stepCountSnapshot, lastTrainLoss, lastValLoss, currentLr, baseSeed,
                datasetFingerprint, vocab, lastProcessedTokens);
        populateCheckpointResumeMetadata(chk, false);
        return chk;
    }

    /**
     * Streaming payload source over the adapter's live host model weights and downloaded
     * flat optimizer moments/best-validation array. No payload array is cloned.
     */
    public TrainingCheckpoint.PayloadSource capturePayloadSource() {
        final List<Tensor> params = model.parameters();
        int total = 0;
        for (Tensor p : params) total += p.getData().length;
        final float[] flatM = (lastMomentsM != null && lastMomentsM.length == total) ? lastMomentsM : null;
        final float[] flatV = (lastMomentsV != null && lastMomentsV.length == total) ? lastMomentsV : null;
        final float[] best = bestWeights;
        return new TrainingCheckpoint.PayloadSource() {
            @Override
            public void writeWeights(DataOutputStream out) throws IOException {
                out.writeInt(params.size());
                for (Tensor p : params) {
                    TrainingCheckpoint.writeFloatSlice(out, p.getData(), 0, p.getData().length);
                }
            }

            @Override
            public void writeMoments(DataOutputStream out) throws IOException {
                out.writeInt(params.size());
                int offset = 0;
                for (Tensor p : params) {
                    int len = p.getData().length;
                    TrainingCheckpoint.writeFloatSlice(out, flatM, offset, len);
                    offset += len;
                }
            }

            @Override
            public void writeVariances(DataOutputStream out) throws IOException {
                out.writeInt(params.size());
                int offset = 0;
                for (Tensor p : params) {
                    int len = p.getData().length;
                    TrainingCheckpoint.writeFloatSlice(out, flatV, offset, len);
                    offset += len;
                }
            }

            @Override
            public int bestValidationWeightsLength() {
                return best != null ? best.length : 0;
            }

            @Override
            public void writeBestValidationWeights(DataOutputStream out) throws IOException {
                if (best != null) {
                    TrainingCheckpoint.writeRawFloatSlice(out, best, 0, best.length);
                }
            }
        };
    }

    private long lastProcessedTokens = 0;
    /** Calibrated absolute optimizer-step horizon of the last streaming run (0 = unknown). */
    private int streamingPlannedSteps = 0;
    // Streaming-path measured speed state (mirrors EvoLlmTrainer so live telemetry reports
    // a real tokens/sec and ETA instead of 0 / analytical preliminary).
    private long gpuStreamSpeedAnchorTimeMs;
    private long gpuStreamSpeedAnchorTokens;
    private int gpuStreamSpeedAnchorStep;
    private double gpuStreamMovingAvgTokPerSec;
    private double gpuStreamMovingAvgStepsPerSec;
    // Gradient telemetry from the most recent optimizer step (device-measured).
    private float lastGradNorm;
    private float lastClipThreshold;
    private long clippedStepCount;
    private int stepCountSnapshot = 0;
    private float[] lastMomentsM;
    private float[] lastMomentsV;
    private float[] checkpointWeightsScratch;
    private long processedTokensTotal = 0;
    // The session is alive only while train() runs. Checkpoint capture happens on the
    // training thread, so refreshing from it here is safe and yields current state.
    private GpuTrainingEngine.Session activeSession;
    // Hardware adapter layer state for the most recent execution (diagnostics).
    private volatile GpuHardwareAdapter hardwareAdapter;
    private volatile GpuExecutionPlan executionPlan;
    private volatile String effectiveExecutionConfiguration = "";

    private void refreshCheckpointState() {
        if (!captureCheckpointEnabled || activeSession == null) {
            return;
        }
        try {
            List<Tensor> params = model.parameters();
            int total = 0;
            for (Tensor p : params) total += p.getData().length;
            if (lastMomentsM == null || lastMomentsM.length != total) {
                lastMomentsM = new float[total];
                lastMomentsV = new float[total];
            }
            activeSession.downloadMoments(lastMomentsM, lastMomentsV);
            // Also mirror the live device weights into the host model so a mid-run
            // checkpoint captures the CURRENT weights, not the pre-training ones.
            if (checkpointWeightsScratch == null || checkpointWeightsScratch.length != total) {
                checkpointWeightsScratch = new float[total];
            }
            activeSession.downloadWeights(checkpointWeightsScratch);
            restoreWeights(checkpointWeightsScratch);
            stepCountSnapshot = activeSession.getStepCount();
            lastProcessedTokens = processedTokensTotal;
        } catch (Exception e) {
            // Keep the last valid snapshot rather than fabricating a step count.
        }
    }

    public void setProgressListener(EvoLlmTrainer.ProgressListener listener) {
        this.progressListeners.clear();
        if (listener != null) {
            this.progressListeners.add(listener);
        }
    }

    public void addProgressListener(EvoLlmTrainer.ProgressListener listener) {
        if (listener != null && !this.progressListeners.contains(listener)) {
            this.progressListeners.add(listener);
        }
    }

    public void removeProgressListener(EvoLlmTrainer.ProgressListener listener) {
        if (listener != null) {
            this.progressListeners.remove(listener);
        }
    }

    public int getProgressListenerCount() {
        return this.progressListeners.size();
    }

    public void requestStop() {
        this.stopRequested = true;
    }

    // ------------------------------------------------------------------
    // Introspection
    // ------------------------------------------------------------------
    public EvoLlmModel getModel() {
        return model;
    }

    public List<Double> getLossHistory() {
        return lossHistory;
    }

    public long getParameterCount() {
        return parameterCount;
    }

    public TrainingDevice getActualDevice() {
        return TrainingDevice.CUDA;
    }

    public String getBackendName() {
        GpuHardwareAdapter adapter = hardwareAdapter;
        if (adapter != null) {
            return TrainingDevice.CUDA.backendName() + " (" + adapter.backendName() + ")";
        }
        return TrainingDevice.CUDA.backendName();
    }

    /** Selected hardware adapter for the most recent training run, or {@code null} before first run. */
    public GpuHardwareAdapter getHardwareAdapter() {
        return hardwareAdapter;
    }

    /** Effective memory/kernel execution plan for the most recent training run. */
    public GpuExecutionPlan getExecutionPlan() {
        return executionPlan;
    }

    /** Human-readable effective execution configuration (device, kernels, memory, precision). */
    public String getEffectiveExecutionConfiguration() {
        return effectiveExecutionConfiguration;
    }

    /** Approximate host-heap bytes still referenced by training-only payload arrays. */
    public long getRetainedPayloadBytes() {
        long total = 0L;
        if (model != null) {
            for (Tensor p : model.parameters()) total += (long) p.getData().length * 4L;
        }
        if (lastMomentsM != null) total += (long) lastMomentsM.length * 4L;
        if (lastMomentsV != null) total += (long) lastMomentsV.length * 4L;
        if (bestWeights != null) total += (long) bestWeights.length * 4L;
        if (resumeCheckpoint != null) total += resumeCheckpoint.getRetainedPayloadBytes();
        return total;
    }

    public String getLastFailureReason() {
        return lastFailureReason;
    }

    public long getForwardNanos() {
        return forwardNanos;
    }

    public long getBackwardNanos() {
        return backwardNanos;
    }

    public long getOptimizerNanos() {
        return optimizerNanos;
    }

    public long getOptimizerStepsExecuted() {
        return optimizerStepsExecuted;
    }

    public long getTransferNanos() {
        return transferNanos;
    }

    /**
     * Calibrated absolute optimizer-step horizon of the last streaming run, or 0 when the
     * run never completed its first epoch (streaming measures the horizon, it does not
     * precompute it). Actual executed steps are {@link #getOptimizerStepsExecuted()}.
     */
    public int getPlannedStreamingSteps() {
        return streamingPlannedSteps;
    }

    /** Valid loss-mask positions processed by the last run (actual, not estimated). */
    public long getProcessedTokens() {
        return processedTokensTotal;
    }

    /** Global gradient norm of the most recent optimizer step (device-measured). */
    public float getLastGradNorm() {
        return lastGradNorm;
    }

    /** Clipping threshold applied by the most recent optimizer step (0 = unknown). */
    public float getLastClipThreshold() {
        return lastClipThreshold;
    }

    /** Number of optimizer steps whose gradient was clipped in the last run. */
    public long getClippedStepCount() {
        return clippedStepCount;
    }

    private void captureGradientTelemetry(GpuTrainingEngine.Session session) {
        if (session == null) {
            return;
        }
        try {
            lastGradNorm = session.getLastGradNorm();
            lastClipThreshold = session.getLastClipThreshold();
            if (lastClipThreshold > 0.0f && lastGradNorm > lastClipThreshold) {
                clippedStepCount++;
            }
        } catch (RuntimeException ignored) {
            // Telemetry must never fail a training step.
        }
    }

    /** Number of gradient-accumulation windows skipped because they contained no valid loss positions. */
    public int getSkippedWindows() {
        return skippedWindows;
    }

    /** Human-readable reasons for skipped windows (e.g. all positions masked). */
    public List<String> getSkippedWindowReasons() {
        return new ArrayList<>(skippedWindowReasons);
    }

    // ------------------------------------------------------------------
    // Weight transfer (EvoLlmModel <-> GPU flat layout)
    // ------------------------------------------------------------------
    public float[] flattenWeights() {
        List<Tensor> params = model.parameters();
        int n = 0;
        for (Tensor p : params) {
            n += p.getData().length;
        }
        float[] flat = new float[n];
        int off = 0;
        for (Tensor p : params) {
            float[] d = p.getData();
            System.arraycopy(d, 0, flat, off, d.length);
            off += d.length;
        }
        return flat;
    }

    public void restoreWeights(float[] flat) {
        List<Tensor> params = model.parameters();
        int off = 0;
        for (Tensor p : params) {
            float[] d = p.getData();
            System.arraycopy(flat, off, d, 0, d.length);
            off += d.length;
        }
    }

    /**
     * Fills the reusable loss-mask scratch buffer ({@link #reusableLossMask}) with the
     * float form of {@code lossMask[0..t-1]} and returns it. Callers pass {@code t} to the
     * synchronous GPU call, which copies only the used prefix, so reuse across samples is
     * safe and never leaks stale data into a later batch.
     */
    private float[] lossMaskScratch(int t, boolean[] lossMask) {
        if (reusableLossMask.length < t) {
            reusableLossMask = new float[t];
        }
        for (int i = 0; i < t; i++) {
            reusableLossMask[i] = lossMask[i] ? 1.0f : 0.0f;
        }
        return reusableLossMask;
    }

    // ------------------------------------------------------------------
    // Training (mirrors EvoLlmTrainer.train)
    // ------------------------------------------------------------------

    /**
     * Streaming training: consumes an {@link Iterable} of {@link TrainingSample} without
     * materializing the complete dataset. Each epoch opens a fresh iterator, forms effective
     * batches incrementally, and releases temporary buffers per chunk. Epoch completion is
     * defined by iterator exhaustion; the final partial batch is processed, never dropped.
     * CPU and CUDA consume the same logical stream; only physical batch size may differ.
     */
    /**
     * Binary-compatible overload (validation supplied as a {@link List}). Delegates to the
     * {@link Iterable} overload.
     */
    public void train(Iterable<TrainingSample> source, List<TrainingSample> valSamples, int epochs) {
        train(source, (Iterable<TrainingSample>) valSamples, epochs);
    }

    public void train(Iterable<TrainingSample> source, Iterable<TrainingSample> valSource, int epochs) {
        resetRunState();
        if (source == null) {
            return;
        }

        int effectiveBatch = microBatchSize * accumulationSteps;
        // Streaming sources cannot report an up-front horizon. Calibrate the schedule
        // after the first epoch (steps/epoch * remaining epochs), exactly as the CPU
        // EvoLlmTrainer streaming path does. The previous form
        // computeScheduledLr(step, step, 1) evaluated progress=(step-1)/(step-1)=1.0
        // for every optimizer step after warmup, so the whole run was pinned to minLr
        // and the configured initial LR / cosine decay never executed (defect D1).
        int streamingTotalSteps = 0;
        long streamingTotalTokens = 0L;

        ForgeTrainingRuntime trainingRuntime = ForgeTrainingRuntime.open(
                ForgeTrainingRuntime.requirementsFrom(gpuCfg, microBatchSize, accumulationSteps, epochs),
                "forge-training-stream");
        this.hardwareAdapter = trainingRuntime.adapter();
        this.executionPlan = trainingRuntime.plan();
        this.effectiveExecutionConfiguration = trainingRuntime.effectiveConfigurationSummary();
        try (ForgeTrainingRuntime runtimeResource = trainingRuntime;
             GpuTrainingEngine.Session session = trainingRuntime.openSession(gpuCfg)) {
            activeSession = session;
            long tTransfer = System.nanoTime();
            float[] flat = flattenWeights();

            int startEpoch = 0;
            int resumePartialEpoch = -1;
            long resumePartialSamples = 0L;
            double resumePartialValidTokens = 0.0;
            double resumePartialLoss = 0.0;
            if (resumeCheckpoint != null) {
                resumeCheckpoint.validateCompatibility(model, expectedDatasetFingerprint, expectedTokenizerVocab);
                Map<String, float[]> restoredM = new HashMap<>();
                Map<String, float[]> restoredV = new HashMap<>();
                resumeCheckpoint.restoreInto(model, restoredM, restoredV);
                flat = flattenWeights();
                float[] flatM = new float[flat.length];
                float[] flatV = new float[flat.length];
                int off = 0;
                List<Tensor> params = model.parameters();
                for (int i = 0; i < params.size(); i++) {
                    int len = params.get(i).getData().length;
                    float[] m = restoredM.get("p_" + i);
                    float[] v = restoredV.get("p_" + i);
                    if (m != null) System.arraycopy(m, 0, flatM, off, len);
                    if (v != null) System.arraycopy(v, 0, flatV, off, len);
                    off += len;
                }
                session.loadWeights(flat);
                session.loadMoments(flatM, flatV);
                session.setStepCount((int) resumeCheckpoint.getTotalOptimizerSteps());
                startEpoch = resumeCheckpoint.getCompletedEpochs();
                if (resumeCheckpoint.hasLossHistory()) {
                    lossHistory.clear();
                    lossHistory.addAll(resumeCheckpoint.getLossHistory());
                } else {
                    if (resumeCheckpoint.getCompletedEpochs() > 0) lossHistory.add((double) resumeCheckpoint.getLastTrainLoss());
                }
                processedTokensTotal = resumeCheckpoint.getProcessedTokens();
                lastProcessedTokens = processedTokensTotal;
                optimizerStepsExecuted = resumeCheckpoint.getTotalOptimizerSteps();
                currentLr = resumeCheckpoint.getCurrentLr();
                if (resumeCheckpoint.hasSchedulerState()) {
                    int savedTotalSteps = Math.max(0, resumeCheckpoint.getSchedulerTotalSteps());
                    long savedTotalTokens = Math.max(0L, resumeCheckpoint.getPlannedTotalTokens());
                    streamingTotalSteps = savedTotalSteps;
                    streamingTotalTokens = savedTotalTokens;
                    schedulerWarmupStepsSnapshot = Math.max(0, resumeCheckpoint.getSchedulerWarmupSteps());
                    // A resumed stage may extend the epoch horizon (e.g. candidate screening
                    // trained 1 epoch and its refinement resumes for 2 more). The saved
                    // scheduler horizon was calibrated for the OLD epoch count; keeping it
                    // made step > oldTotal immediately clamp cosine progress to 1.0 and
                    // pinned every refined candidate to minLr. Rescale from the completed
                    // epoch-boundary checkpoint when no partial epoch is in flight.
                    int completedEpochsSnap = resumeCheckpoint.getCompletedEpochs();
                    if (!resumeCheckpoint.hasPartialEpochState() && completedEpochsSnap > 0
                            && savedTotalSteps > 0) {
                        long priorSteps = resumeCheckpoint.getTotalOptimizerSteps();
                        int remainingEpochs = Math.max(0, epochs - completedEpochsSnap);
                        int stepsPerEpoch = (int) Math.max(1L,
                                priorSteps / Math.max(1L, completedEpochsSnap));
                        int recomputed = (int) Math.min(Integer.MAX_VALUE,
                                priorSteps + (long) stepsPerEpoch * remainingEpochs);
                        if (recomputed > 0) {
                            streamingTotalSteps = recomputed;
                            if (savedTotalTokens > 0) {
                                streamingTotalTokens = (long) Math.max(1.0,
                                        (double) savedTotalTokens * recomputed / savedTotalSteps);
                            }
                        }
                    }
                    streamingPlannedSteps = streamingTotalSteps;
                    streamingPlannedTokens = streamingTotalTokens;
                }
                if (resumeCheckpoint.hasBestValidationWeights()
                        && resumeCheckpoint.getBestValidationWeights().length == flat.length) {
                    bestWeights = resumeCheckpoint.getBestValidationWeights();
                }
                if (resumeCheckpoint.hasPartialEpochState()
                        && resumeCheckpoint.getPartialEpochIndex() >= startEpoch) {
                    resumePartialEpoch = resumeCheckpoint.getPartialEpochIndex();
                    resumePartialSamples = resumeCheckpoint.getPartialSamplesConsumed();
                    resumePartialValidTokens = resumeCheckpoint.getPartialEpochValidTokens();
                    resumePartialLoss = resumeCheckpoint.getPartialEpochLossSum();
                    startEpoch = resumePartialEpoch;
                }
            } else {
                session.loadWeights(flat);
            }
            // Restore the cumulative completed-epoch counter for resumed runs so telemetry
            // and subsequent checkpoint captures do not report a restarted epoch count.
            epochsTrained = startEpoch;
            transferNanos += (System.nanoTime() - tTransfer);

            GpuTrainingEngine.Session.Timings timings = new GpuTrainingEngine.Session.Timings();
            int optStep = resumeCheckpoint != null ? (int) resumeCheckpoint.getTotalOptimizerSteps() : 0;
            long epochStartTokens = processedTokensTotal;
            gpuStreamSpeedAnchorTimeMs = System.currentTimeMillis();
            gpuStreamSpeedAnchorTokens = processedTokensTotal;
            gpuStreamSpeedAnchorStep = optStep;
            gpuStreamMovingAvgTokPerSec = 0.0;
            gpuStreamMovingAvgStepsPerSec = 0.0;
            TrainingController controller = new TrainingController(
                    earlyStoppingMinDelta, divergenceFactor, overfitRatio,
                    earlyStoppingPatience, overfitPatience, 0.0625f,
                    adaptiveLrEnabled, earlyStoppingEnabled);
            this.trainingController = controller;
            if (resumeCheckpoint != null) {
                resumeCheckpoint.restoreControllerState(controller);
            }
            // Restored state is now owned by model/session/controller; detach the resume
            // reference so the adapter does not retain a duplicate checkpoint copy. The
            // caller retains ownership of the passed checkpoint object.
            resumeCheckpoint = null;
            this.lrMultiplier = controller.getLrMultiplier();

            if (streamingTotalSteps <= 0 && streamingHorizonHintSteps > 0) {
                streamingTotalSteps = streamingHorizonHintSteps;
                streamingTotalTokens = streamingHorizonHintTokens;
                streamingPlannedSteps = streamingTotalSteps;
                streamingPlannedTokens = streamingTotalTokens;
            }
            streamingWarmupSteps = streamingTotalSteps > 0
                    ? (schedulerWarmupStepsSnapshot > 0 ? schedulerWarmupStepsSnapshot
                            : Math.max(1, (int) (streamingTotalSteps * 0.03f)))
                    : 0;
            schedulerWarmupStepsSnapshot = streamingWarmupSteps;

            for (int epoch = startEpoch; epoch < epochs && !stopRequested; epoch++) {
                int epochStartStep = optStep;
                Iterator<TrainingSample> it = streamingShuffleEnabled
                        ? StreamingShuffle.iterator(source, baseSeed, epoch)
                        : source.iterator();
                double[] epochAcc = new double[]{0.0, 0.0}; // [0]=valid tokens, [1]=total loss
                List<TrainingSample> chunk = new ArrayList<>(effectiveBatch);
                long epochStart = System.nanoTime();
                liveEpochActive = true;
                liveEpochIndex = epoch;
                liveSamplesConsumedInEpoch = 0L;
                liveEpochValidTokens = 0.0;
                liveEpochLossSum = 0.0;

                if (epoch == resumePartialEpoch) {
                    long toSkip = resumePartialSamples;
                    while (toSkip > 0 && it.hasNext()) { it.next(); toSkip--; }
                    epochAcc[0] = resumePartialValidTokens;
                    epochAcc[1] = resumePartialLoss;
                    liveSamplesConsumedInEpoch = resumePartialSamples;
                    liveEpochValidTokens = resumePartialValidTokens;
                    liveEpochLossSum = resumePartialLoss;
                    resumePartialEpoch = -1;
                }

                while (it.hasNext() && !stopRequested) {
                    TrainingSample s = it.next();
                    liveSamplesConsumedInEpoch++;
                    if (s == null || s.inputIds == null || s.inputIds.length == 0) {
                        continue;
                    }
                    chunk.add(s);
                    if (chunk.size() == effectiveBatch) {
                        optStep = processGpuChunk(chunk, session, timings, optStep, streamingTotalSteps,
                                streamingTotalTokens, streamingWarmupSteps, controller, epoch, epochs, epochAcc);
                        liveEpochValidTokens = epochAcc[0];
                        liveEpochLossSum = epochAcc[1];
                        chunk.clear();
                    }
                }
                // A stop request can arrive while a partial chunk is still being accumulated;
                // those unprocessed samples are rewound so a resumed run consumes them normally.
                if (stopRequested && !chunk.isEmpty()) {
                    liveSamplesConsumedInEpoch = Math.max(0L, liveSamplesConsumedInEpoch - chunk.size());
                    chunk.clear();
                }
                // Final partial batch (must never be dropped) unless a stop was requested with
                // remaining source data (mid-epoch interruption).
                boolean epochStoppedEarly = stopRequested && (it.hasNext() || optStep == epochStartStep);
                if (!epochStoppedEarly && !chunk.isEmpty()) {
                    optStep = processGpuChunk(chunk, session, timings, optStep, streamingTotalSteps,
                            streamingTotalTokens, streamingWarmupSteps, controller, epoch, epochs, epochAcc);
                    liveEpochValidTokens = epochAcc[0];
                    liveEpochLossSum = epochAcc[1];
                    chunk.clear();
                }
                if (epochStoppedEarly) {
                    // Preserve partial-epoch accumulation state for an exact mid-epoch checkpoint.
                    break;
                }

                // Calibrate the ABSOLUTE step horizon after the first executed epoch.
                // optStep already contains any resumed steps, so the horizon must too:
                //   horizon = steps done so far + steps/epoch * epochs still to run
                // The earlier form (stepsPerEpoch * remainingEpochs) ignored resumed
                // steps and made the cosine progress term exceed 1 almost immediately
                // after a resume, decaying the LR ~2x too fast.
                if (streamingTotalSteps <= 0 && optStep > epochStartStep) {
                    streamingTotalSteps = eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan
                            .streamingAbsoluteHorizon(optStep, optStep - epochStartStep,
                                    Math.max(0, epochs - epoch - 1));
                    streamingPlannedSteps = streamingTotalSteps;
                    long tokensThisEpoch = processedTokensTotal - epochStartTokens;
                    if (tokensThisEpoch > 0) {
                        streamingTotalTokens = processedTokensTotal
                                + tokensThisEpoch * Math.max(0, epochs - epoch - 1);
                    }
                    streamingPlannedTokens = streamingTotalTokens;
                    epochStartTokens = processedTokensTotal;
                }

                double avgTrainLoss = epochAcc[0] > 0 ? epochAcc[1] / epochAcc[0] : 0.0;
                lossHistory.add(avgTrainLoss);
                model.getTrainingState().setEpoch(epoch + 1);
                model.getTrainingState().setStep(optStep);
                model.getTrainingState().setLastLoss((float) avgTrainLoss);
                epochsTrained = epoch + 1;
                liveEpochActive = false;
                liveEpochIndex = -1;
                liveSamplesConsumedInEpoch = 0L;
                liveEpochValidTokens = 0.0;
                liveEpochLossSum = 0.0;

                double valLoss = Double.NaN;
                if (valSource != null) {
                    valLoss = evaluateValidationOnDevice(session, valSource);
                }
                lastValLoss = valLoss;

                TrainingController.Action action = controller.observe(epoch + 1, avgTrainLoss, valLoss);
                if (Double.isFinite(valLoss)) {
                    lastTrainValGap = valLoss - avgTrainLoss;
                }
                switch (action) {
                    case IMPROVED:
                        if (bestWeights == null) bestWeights = new float[flat.length];
                        session.downloadWeights(bestWeights);
                        break;
                    case RECOVER_DIVERGED:
                        if (bestWeights != null) session.loadWeights(bestWeights);
                        break;
                    case STOP_OVERFIT:
                        overfitDetected = true;
                        earlyStopReason = "overfitting: validation loss rose above its best while training loss still falls";
                        break;
                    case STOP_STAGNATED:
                        earlyStopReason = "no validation/train loss improvement (LR at floor)";
                        break;
                    default:
                        break;
                }
                lrMultiplier = controller.getLrMultiplier();
                reducedLrCount = controller.getReducedLrCount();
                recoveryCount = controller.getRecoveryCount();
                bestEpoch = controller.getBestEpoch();
                bestEpochLoss = controller.getBestLoss();
                bestValLoss = controller.getBestValLoss();
                bestTrainLoss = controller.getBestTrainLoss();

                for (EvoLlmTrainer.ProgressListener listener : progressListeners) {
                    listener.onEpochCompleted(epoch + 1, epochs, avgTrainLoss, valLoss,
                            (System.nanoTime() - epochStart) / 1_000_000L);
                }
                if (action == TrainingController.Action.STOP_OVERFIT
                        || action == TrainingController.Action.STOP_STAGNATED) {
                    break;
                }
            }

            // Download the final/best weights to the host model. The streaming path
            // previously restored them only into the device session, so the host model
            // (and every exported artifact) silently kept the PRE-TRAINING candidate
            // weights. This is exactly how a 19-hour refinement was discarded at export.
            // Preserve CURRENT device weights when the run was interrupted by an explicit
            // stop request (so a checkpoint captured after stop can resume the exact
            // trajectory); restore the best validation snapshot only on normal completion
            // or controller-driven early stopping.
            boolean preserveCurrentForResume = stopRequested && earlyStopReason == null;
            if (bestWeights != null && !preserveCurrentForResume) {
                session.loadWeights(bestWeights);
                System.arraycopy(bestWeights, 0, flat, 0, flat.length);
            } else {
                session.downloadWeights(flat);
            }
            restoreWeights(flat);
            // Persist the final optimizer moments and step counter so a post-training
            // checkpoint capture is complete even though the session is about to close.
            if (captureCheckpointEnabled) {
                if (lastMomentsM == null || lastMomentsM.length != flat.length) {
                    lastMomentsM = new float[flat.length];
                    lastMomentsV = new float[flat.length];
                }
                session.downloadMoments(lastMomentsM, lastMomentsV);
                stepCountSnapshot = session.getStepCount();
            }
            lastProcessedTokens = processedTokensTotal;
            activeSession = null;
        } catch (RuntimeException e) {
            activeSession = null;
            lastFailureReason = e.getMessage();
            lastFailureWasOom = e.getMessage() != null && e.getMessage().toLowerCase().contains("memory");
            // The CUDA path must surface failure to the caller for CPU fallback; do not
            // silently swallow. The session is closed by try-with-resources.
            throw e;
        }
    }

    /** Processes one effective-batch chunk (streaming): forward/backward + optimizer step.
     * Sequences in the chunk are packed into a single window with block-diagonal attention:
     * each sequence attends only to itself. This eliminates padding waste for short sequences.
     */
    private int processGpuChunk(List<TrainingSample> chunk, GpuTrainingEngine.Session session,
                                GpuTrainingEngine.Session.Timings timings, int optStep, int streamingTotalSteps,
                                long streamingTotalTokens, int streamingWarmupSteps,
                                TrainingController controller, int epoch, int epochs, double[] epochAcc) {
        // Pack all samples in the chunk into one window with block-diagonal attention.
        // Each sequence is separated by the EOS token; positions in different blocks
        // cannot attend to each other. Loss is computed only for valid positions.
        int totalTokens = 0;
        for (TrainingSample s : chunk) {
            totalTokens += s.inputIds.length + 1; // +1 for EOS separator
        }
        // Cap at maxSeqLen - if the packed window exceeds maxSeqLen, fall back to per-sample
        // processing for safety (shouldn't happen with typical small sequences).
        int maxSeq = session.getMaxSeqLen();
        if (totalTokens > maxSeq) {
            return processGpuChunkUnpacked(chunk, session, timings, optStep, streamingTotalSteps,
                    streamingTotalTokens, streamingWarmupSteps, controller, epoch, epochs, epochAcc);
        }

        int[] packedTokens = new int[totalTokens];
        int[] packedLabels = new int[totalTokens];
        float[] packedMask = new float[totalTokens];
        int[] packedBlockIds = new int[totalTokens];

        int pos = 0;
        int blockId = 0;
        int validTokenCount = 0;
        for (TrainingSample s : chunk) {
            int[] ids = s.inputIds;
            int[] labels = s.labels;
            boolean[] mask = s.lossMask;
            int t = ids.length;

            // Copy tokens with their authoritative labels/mask (preserves EOS targets and
            // any instruction prompt-masking produced by StreamingTrainingData/DatasetBuilder).
            for (int i = 0; i < t; i++) {
                packedTokens[pos] = ids[i];
                packedLabels[pos] = (labels != null && i < labels.length) ? labels[i] : ids[i];
                packedMask[pos] = mask[i] ? 1.0f : 0.0f;
                packedBlockIds[pos] = blockId;
                pos++;
                validTokenCount += mask[i] ? 1 : 0;
            }
            // EOS separator (not a valid prediction target)
            packedTokens[pos] = s.inputIds[s.inputIds.length - 1]; // repeat last token as EOS proxy
            packedLabels[pos] = packedTokens[pos - 1]; // self-reference, masked out
            packedMask[pos] = 0.0f; // not a valid prediction target
            packedBlockIds[pos] = blockId;
            pos++;
            blockId++;
        }

        // Single packed forward+backward pass
        int windowTokens = validTokenCount;
        if (windowTokens == 0) {
            skippedWindows++;
            return optStep;
        }
        optStep++;
        float baseLr = streamingTotalSteps > 0
                ? computeScheduledLr(optStep, streamingTotalSteps, streamingWarmupSteps)
                : initialLr;
        float lr = baseLr * lrMultiplier;
        session.setLearningRate(lr);
        currentLr = lr;

        float raw = session.accumulate(packedTokens, packedLabels, packedMask, packedBlockIds,
                pos, (float) windowTokens, timings);
        forwardNanos += timings.forwardNanos;
        backwardNanos += timings.backwardNanos;
        double windowLoss = raw;

        long o0 = System.nanoTime();
        session.optimizerStep();
        optimizerNanos += (System.nanoTime() - o0);
        optimizerStepsExecuted++;
        captureGradientTelemetry(session);

        processedTokensTotal += windowTokens;
        lastProcessedTokens = processedTokensTotal;
        epochAcc[0] += windowTokens;
        epochAcc[1] += windowLoss;
        liveEpochValidTokens = epochAcc[0];
        liveEpochLossSum = epochAcc[1];

        // Measured streaming throughput EMA from real token/step deltas over wall-clock
        // time (the previous notification hard-coded 0.0, which made the UI fall back to
        // the analytical preliminary estimate during a perfectly healthy run).
        long nowMs = System.currentTimeMillis();
        long elapsedMs = nowMs - gpuStreamSpeedAnchorTimeMs;
        if (elapsedMs >= 500 || (gpuStreamMovingAvgTokPerSec <= 0.0 && elapsedMs > 0)) {
            long tokens = Math.max(0, processedTokensTotal - gpuStreamSpeedAnchorTokens);
            int steps = Math.max(0, optStep - gpuStreamSpeedAnchorStep);
            double curTokPerSec = tokens * 1000.0 / elapsedMs;
            double curStepsPerSec = steps * 1000.0 / elapsedMs;
            if (gpuStreamMovingAvgTokPerSec <= 0.0) {
                gpuStreamMovingAvgTokPerSec = curTokPerSec;
                gpuStreamMovingAvgStepsPerSec = curStepsPerSec;
            } else {
                gpuStreamMovingAvgTokPerSec = 0.7 * gpuStreamMovingAvgTokPerSec + 0.3 * curTokPerSec;
                gpuStreamMovingAvgStepsPerSec = 0.7 * gpuStreamMovingAvgStepsPerSec + 0.3 * curStepsPerSec;
            }
            gpuStreamSpeedAnchorTimeMs = nowMs;
            gpuStreamSpeedAnchorTokens = processedTokensTotal;
            gpuStreamSpeedAnchorStep = optStep;
        }
        double remainingSec = 0.0;
        if (streamingTotalTokens > 0 && gpuStreamMovingAvgTokPerSec > 0.0) {
            remainingSec = Math.max(0, streamingTotalTokens - processedTokensTotal) / gpuStreamMovingAvgTokPerSec;
        } else if (streamingTotalSteps > 0 && gpuStreamMovingAvgStepsPerSec > 0.0) {
            remainingSec = Math.max(0, streamingTotalSteps - optStep) / gpuStreamMovingAvgStepsPerSec;
        }

        // Per-step progress notification. The streaming path previously fired only
        // onEpochCompleted, which left the runtime heap-pressure gate (and per-step
        // telemetry / mid-epoch checkpointing) blind to mid-epoch heap growth — the
        // December-8 OOM root cause. totalSteps is the calibrated streaming horizon
        // (0 until the first epoch completes, which listeners tolerate).
        double avgWindowLoss = windowTokens > 0 ? windowLoss / windowTokens : 0.0;
        for (EvoLlmTrainer.ProgressListener listener : progressListeners) {
            listener.onProgressMetrics(epoch, epochs, optStep, streamingTotalSteps,
                    processedTokensTotal, streamingTotalTokens,
                    gpuStreamMovingAvgTokPerSec, gpuStreamMovingAvgStepsPerSec, remainingSec,
                    avgWindowLoss, lr);
        }
        return optStep;
    }

    /** Fallback: process each sample individually when the packed window exceeds maxSeqLen. */
    private int processGpuChunkUnpacked(List<TrainingSample> chunk, GpuTrainingEngine.Session session,
                                        GpuTrainingEngine.Session.Timings timings, int optStep,
                                        int streamingTotalSteps, long streamingTotalTokens,
                                        int streamingWarmupSteps,
                                        TrainingController controller, int epoch, int epochs,
                                        double[] epochAcc) {
        long windowTokens = 0;
        for (TrainingSample s : chunk) {
            for (boolean m : s.lossMask) {
                if (m) windowTokens++;
            }
        }
        if (windowTokens == 0) {
            skippedWindows++;
            return optStep;
        }
        optStep++;
        float baseLr = streamingTotalSteps > 0
                ? computeScheduledLr(optStep, streamingTotalSteps, streamingWarmupSteps)
                : initialLr;
        float lr = baseLr * lrMultiplier;
        session.setLearningRate(lr);
        currentLr = lr;

        double windowLoss = 0.0;
        for (TrainingSample s : chunk) {
            int t = s.inputIds.length;
            float[] mask = lossMaskScratch(t, s.lossMask);
            timings.forwardNanos = 0;
            timings.backwardNanos = 0;
            float raw = session.accumulate(s.inputIds, s.labels, mask, t, (float) windowTokens, timings);
            forwardNanos += timings.forwardNanos;
            backwardNanos += timings.backwardNanos;
            windowLoss += raw;
        }
        long o0 = System.nanoTime();
        session.optimizerStep();
        optimizerNanos += (System.nanoTime() - o0);
        optimizerStepsExecuted++;
        captureGradientTelemetry(session);

        processedTokensTotal += windowTokens;
        lastProcessedTokens = processedTokensTotal;
        epochAcc[0] += windowTokens;
        epochAcc[1] += windowLoss;
        liveEpochValidTokens = epochAcc[0];
        liveEpochLossSum = epochAcc[1];

        long nowMs = System.currentTimeMillis();
        long elapsedMs = nowMs - gpuStreamSpeedAnchorTimeMs;
        if (elapsedMs >= 500 || (gpuStreamMovingAvgTokPerSec <= 0.0 && elapsedMs > 0)) {
            long tokens = Math.max(0, processedTokensTotal - gpuStreamSpeedAnchorTokens);
            int steps = Math.max(0, optStep - gpuStreamSpeedAnchorStep);
            double curTokPerSec = tokens * 1000.0 / elapsedMs;
            double curStepsPerSec = steps * 1000.0 / elapsedMs;
            if (gpuStreamMovingAvgTokPerSec <= 0.0) {
                gpuStreamMovingAvgTokPerSec = curTokPerSec;
                gpuStreamMovingAvgStepsPerSec = curStepsPerSec;
            } else {
                gpuStreamMovingAvgTokPerSec = 0.7 * gpuStreamMovingAvgTokPerSec + 0.3 * curTokPerSec;
                gpuStreamMovingAvgStepsPerSec = 0.7 * gpuStreamMovingAvgStepsPerSec + 0.3 * curStepsPerSec;
            }
            gpuStreamSpeedAnchorTimeMs = nowMs;
            gpuStreamSpeedAnchorTokens = processedTokensTotal;
            gpuStreamSpeedAnchorStep = optStep;
        }
        double remainingSec = 0.0;
        if (streamingTotalTokens > 0 && gpuStreamMovingAvgTokPerSec > 0.0) {
            remainingSec = Math.max(0, streamingTotalTokens - processedTokensTotal) / gpuStreamMovingAvgTokPerSec;
        } else if (streamingTotalSteps > 0 && gpuStreamMovingAvgStepsPerSec > 0.0) {
            remainingSec = Math.max(0, streamingTotalSteps - optStep) / gpuStreamMovingAvgStepsPerSec;
        }

        double avgWindowLoss = windowTokens > 0 ? windowLoss / windowTokens : 0.0;
        for (EvoLlmTrainer.ProgressListener listener : progressListeners) {
            listener.onProgressMetrics(epoch, epochs, optStep, streamingTotalSteps,
                    processedTokensTotal, streamingTotalTokens,
                    gpuStreamMovingAvgTokPerSec, gpuStreamMovingAvgStepsPerSec, remainingSec,
                    avgWindowLoss, lr);
        }
        return optStep;
    }

    private void resetRunState() {
        streamingPlannedSteps = 0;
        streamingPlannedTokens = 0L;
        schedulerTotalStepsSnapshot = -1;
        schedulerWarmupStepsSnapshot = 0;
        plannedTotalTokensSnapshot = -1L;
        liveEpochActive = false;
        liveEpochIndex = -1;
        liveSamplesConsumedInEpoch = 0L;
        liveEpochValidTokens = 0.0;
        liveEpochLossSum = 0.0;
        gpuStreamSpeedAnchorTimeMs = 0;
        gpuStreamSpeedAnchorTokens = 0;
        gpuStreamSpeedAnchorStep = 0;
        gpuStreamMovingAvgTokPerSec = 0.0;
        gpuStreamMovingAvgStepsPerSec = 0.0;
        lastGradNorm = 0.0f;
        lastClipThreshold = 0.0f;
        clippedStepCount = 0L;
        lossHistory.clear();
        lastFailureReason = null;
        lastFailureWasOom = false;
        forwardNanos = backwardNanos = optimizerNanos = transferNanos = 0;
        optimizerStepsExecuted = 0;
        skippedWindows = 0;
        skippedWindowReasons.clear();
        processedTokensTotal = 0;
        bestEpoch = -1;
        bestEpochLoss = Double.POSITIVE_INFINITY;
        bestWeights = null;
        earlyStopReason = null;
        epochsTrained = 0;
        lrMultiplier = 1.0f;
        reducedLrCount = 0;
        recoveryCount = 0;
        bestValLoss = Double.POSITIVE_INFINITY;
        lastValLoss = Double.NaN;
        bestTrainLoss = Double.POSITIVE_INFINITY;
        lastTrainValGap = Double.NaN;
        overfitDetected = false;
    }

    public void train(List<TrainingSample> samples, int epochs) {
        resetRunState();

        if (samples == null || samples.isEmpty()) {
            return;
        }

        List<TrainingSample> dataset = new ArrayList<>(samples);
        Collections.shuffle(dataset, new Random(baseSeed));

        int valCount = (int) (dataset.size() * validationSplitRatio);
        List<TrainingSample> trainSamples = new ArrayList<>(
                dataset.subList(0, Math.max(1, dataset.size() - valCount)));
        List<TrainingSample> valSamples = valCount > 0
                ? new ArrayList<>(dataset.subList(dataset.size() - valCount, dataset.size()))
                : Collections.emptyList();

        List<TrainingSample> canonicalOrder = new ArrayList<>(trainSamples);
        int effectiveBatch = microBatchSize * accumulationSteps;
        int stepsPerEpoch = Math.max(1, (trainSamples.size() + effectiveBatch - 1) / effectiveBatch);
        int totalSteps = epochs * stepsPerEpoch;
        int warmupSteps = Math.max(1, (int) (totalSteps * 0.03f));
        if (resumeCheckpoint != null && resumeCheckpoint.hasSchedulerState()
                && resumeCheckpoint.getSchedulerTotalSteps() > 0) {
            totalSteps = resumeCheckpoint.getSchedulerTotalSteps();
            warmupSteps = Math.max(0, resumeCheckpoint.getSchedulerWarmupSteps());
        }
        schedulerTotalStepsSnapshot = totalSteps;
        schedulerWarmupStepsSnapshot = warmupSteps;
        long epochTokenCount = 0;
        for (TrainingSample s : trainSamples) {
            if (s.lossMask == null || s.lossMask.length == 0) {
                epochTokenCount += s.inputIds.length;
            } else {
                for (boolean eligible : s.lossMask) {
                    if (eligible) epochTokenCount++;
                }
            }
        }
        long totalTokensToTrain = epochTokenCount * (long) epochs;
        plannedTotalTokensSnapshot = totalTokensToTrain;

        ForgeTrainingRuntime trainingRuntime = ForgeTrainingRuntime.open(
                ForgeTrainingRuntime.requirementsFrom(gpuCfg, microBatchSize, accumulationSteps, epochs),
                "forge-training");
        this.hardwareAdapter = trainingRuntime.adapter();
        this.executionPlan = trainingRuntime.plan();
        this.effectiveExecutionConfiguration = trainingRuntime.effectiveConfigurationSummary();
        try (ForgeTrainingRuntime runtimeResource = trainingRuntime;
             GpuTrainingEngine.Session session = trainingRuntime.openSession(gpuCfg)) {
            activeSession = session;
            long tTransfer = System.nanoTime();
            float[] flat = flattenWeights();

            // Resume: restore weights + AdamW moments + step counter from the checkpoint
            // before continuing, so a resumed run does not silently restart from init.
            int startEpoch = 0;
            if (resumeCheckpoint != null) {
                resumeCheckpoint.validateCompatibility(model, expectedDatasetFingerprint, expectedTokenizerVocab);
                Map<String, float[]> restoredM = new HashMap<>();
                Map<String, float[]> restoredV = new HashMap<>();
                resumeCheckpoint.restoreInto(model, restoredM, restoredV);
                flat = flattenWeights(); // model now holds restored weights
                float[] flatM = new float[flat.length];
                float[] flatV = new float[flat.length];
                int off = 0;
                List<Tensor> params = model.parameters();
                for (int i = 0; i < params.size(); i++) {
                    int len = params.get(i).getData().length;
                    float[] m = restoredM.get("p_" + i);
                    float[] v = restoredV.get("p_" + i);
                    if (m != null) System.arraycopy(m, 0, flatM, off, len);
                    if (v != null) System.arraycopy(v, 0, flatV, off, len);
                    off += len;
                }
                session.loadWeights(flat);
                session.loadMoments(flatM, flatV);
                session.setStepCount((int) resumeCheckpoint.getTotalOptimizerSteps());
                startEpoch = resumeCheckpoint.getCompletedEpochs();
                if (resumeCheckpoint.hasLossHistory()) {
                    lossHistory.clear();
                    lossHistory.addAll(resumeCheckpoint.getLossHistory());
                } else {
                    if (resumeCheckpoint.getCompletedEpochs() > 0) lossHistory.add((double) resumeCheckpoint.getLastTrainLoss());
                }
                lastProcessedTokens = resumeCheckpoint.getProcessedTokens();
                optimizerStepsExecuted = resumeCheckpoint.getTotalOptimizerSteps();
                currentLr = resumeCheckpoint.getCurrentLr();
                if (resumeCheckpoint.hasBestValidationWeights()
                        && resumeCheckpoint.getBestValidationWeights().length == flat.length) {
                    bestWeights = resumeCheckpoint.getBestValidationWeights();
                }
            } else {
                session.loadWeights(flat);
            }
            epochsTrained = startEpoch;
            transferNanos += (System.nanoTime() - tTransfer);

            GpuTrainingEngine.Session.Timings timings = new GpuTrainingEngine.Session.Timings();

            int optStep = resumeCheckpoint != null ? (int) resumeCheckpoint.getTotalOptimizerSteps() : 0;
            // Resume-aware processed-token baseline + measured-speed anchors.
            processedTokensTotal = (resumeCheckpoint != null && resumeCheckpoint.getProcessedTokens() > 0)
                    ? resumeCheckpoint.getProcessedTokens()
                    : (long) startEpoch * epochTokenCount;
            lastProcessedTokens = processedTokensTotal;
            gpuStreamSpeedAnchorTimeMs = System.currentTimeMillis();
            gpuStreamSpeedAnchorTokens = processedTokensTotal;
            gpuStreamSpeedAnchorStep = optStep;
            gpuStreamMovingAvgTokPerSec = 0.0;
            gpuStreamMovingAvgStepsPerSec = 0.0;
            // Shared training controller (same decision logic as the CPU EvoLlmTrainer).
            TrainingController controller = new TrainingController(
                    earlyStoppingMinDelta, divergenceFactor, overfitRatio,
                    earlyStoppingPatience, overfitPatience, 0.0625f,
                    adaptiveLrEnabled, earlyStoppingEnabled);
            this.trainingController = controller;
            // Restore the controller's accumulated decision state from the resume
            // checkpoint so refinement continues the candidate's control trajectory.
            if (resumeCheckpoint != null) {
                resumeCheckpoint.restoreControllerState(controller);
            }
            // Synchronize the adapter's LR multiplier (used on the first refinement epoch
            // before the controller's first observe()) with the restored controller state.
            resumeCheckpoint = null;
            this.lrMultiplier = controller.getLrMultiplier();
            for (int epoch = startEpoch; epoch < epochs && !stopRequested; epoch++) {
                List<TrainingSample> epochSamples = new ArrayList<>(canonicalOrder);
                Collections.shuffle(epochSamples, new Random(baseSeed + epoch + 1));

                double epochTotalLoss = 0.0;
                long epochValidTokens = 0;
                long epochStart = System.nanoTime();

                for (int i = 0; i < epochSamples.size() && !stopRequested; i += effectiveBatch) {
                    int end = Math.min(i + effectiveBatch, epochSamples.size());

                    long windowTokens = 0;
                    for (int j = i; j < end; j++) {
                        for (boolean m : epochSamples.get(j).lossMask) {
                            if (m) {
                                windowTokens++;
                            }
                        }
                    }
                    if (windowTokens == 0) {
                        skippedWindows++;
                        String reason = String.format(
                                "epoch=%d samples[%d..%d] have no valid loss positions (all positions masked)",
                                epoch + 1, i, end);
                        skippedWindowReasons.add(reason);
                        for (EvoLlmTrainer.ProgressListener listener : progressListeners) {
                            listener.onSkippedBatch(skippedWindows, reason);
                        }
                        continue;
                    }

                    optStep++;
                    float lr = computeScheduledLr(optStep, totalSteps, warmupSteps) * lrMultiplier;
                    session.setLearningRate(lr);
                    currentLr = lr;

                    double windowLoss = 0.0;
                    for (int j = i; j < end; j++) {
                        TrainingSample s = epochSamples.get(j);
                        int t = s.inputIds.length;
                        float[] mask = lossMaskScratch(t, s.lossMask);
                        timings.forwardNanos = 0;
                        timings.backwardNanos = 0;
                        float raw = session.accumulate(s.inputIds, s.labels, mask, t, (float) windowTokens, timings);
                        forwardNanos += timings.forwardNanos;
                        backwardNanos += timings.backwardNanos;
                        windowLoss += raw;
                    }

                    long o0 = System.nanoTime();
                    session.optimizerStep();
                    optimizerNanos += (System.nanoTime() - o0);
                    optimizerStepsExecuted++;
                    captureGradientTelemetry(session);

                    epochTotalLoss += windowLoss;
                    epochValidTokens += windowTokens;
                    processedTokensTotal += windowTokens;
                    lastProcessedTokens = processedTokensTotal;

                    long nowMs = System.currentTimeMillis();
                    long elapsedMs = nowMs - gpuStreamSpeedAnchorTimeMs;
                    if (elapsedMs >= 500 || (gpuStreamMovingAvgTokPerSec <= 0.0 && elapsedMs > 0)) {
                        long tokens = Math.max(0, processedTokensTotal - gpuStreamSpeedAnchorTokens);
                        int steps = Math.max(0, optStep - gpuStreamSpeedAnchorStep);
                        double curTokPerSec = tokens * 1000.0 / elapsedMs;
                        double curStepsPerSec = steps * 1000.0 / elapsedMs;
                        if (gpuStreamMovingAvgTokPerSec <= 0.0) {
                            gpuStreamMovingAvgTokPerSec = curTokPerSec;
                            gpuStreamMovingAvgStepsPerSec = curStepsPerSec;
                        } else {
                            gpuStreamMovingAvgTokPerSec = 0.7 * gpuStreamMovingAvgTokPerSec + 0.3 * curTokPerSec;
                            gpuStreamMovingAvgStepsPerSec = 0.7 * gpuStreamMovingAvgStepsPerSec + 0.3 * curStepsPerSec;
                        }
                        gpuStreamSpeedAnchorTimeMs = nowMs;
                        gpuStreamSpeedAnchorTokens = processedTokensTotal;
                        gpuStreamSpeedAnchorStep = optStep;
                    }
                    double remainingSec = 0.0;
                    if (totalTokensToTrain > 0 && gpuStreamMovingAvgTokPerSec > 0.0) {
                        remainingSec = Math.max(0, totalTokensToTrain - processedTokensTotal) / gpuStreamMovingAvgTokPerSec;
                    } else if (totalSteps > 0 && gpuStreamMovingAvgStepsPerSec > 0.0) {
                        remainingSec = Math.max(0, totalSteps - optStep) / gpuStreamMovingAvgStepsPerSec;
                    }

                    double avgWindowLoss = windowValidLoss(windowLoss, windowTokens);
                    for (EvoLlmTrainer.ProgressListener listener : progressListeners) {
                        listener.onProgressMetrics(epoch, epochs, optStep, totalSteps,
                                processedTokensTotal, totalTokensToTrain,
                                gpuStreamMovingAvgTokPerSec, gpuStreamMovingAvgStepsPerSec, remainingSec,
                                avgWindowLoss, lr);
                    }
                }

                double avgTrainLoss = epochValidTokens > 0 ? epochTotalLoss / epochValidTokens : 0.0;
                lossHistory.add(avgTrainLoss);
                model.getTrainingState().setEpoch(epoch + 1);
                model.getTrainingState().setStep(optStep);
                model.getTrainingState().setLastLoss((float) avgTrainLoss);
                epochsTrained = epoch + 1;

                // Validation runs on the device (forward-only) using the current device
                // weights, so the validation loss reflects the trained state without
                // allocating the large CPU-side attention activations (which exhausted the
                // JVM heap at seqLen 1024).
                double valLoss = Double.NaN;
                if (!valSamples.isEmpty()) {
                    valLoss = evaluateValidationOnDevice(session, valSamples);
                }
                lastValLoss = valLoss;

                // Shared training-controller decision (identical to the CPU trainer).
                TrainingController.Action action = controller.observe(epoch + 1, avgTrainLoss, valLoss);
                if (Double.isFinite(valLoss)) {
                    lastTrainValGap = valLoss - avgTrainLoss;
                }

                String notifyReason = null;
                switch (action) {
                    case IMPROVED:
                        // Record the new best and capture its checkpoint.
                        if (bestWeights == null) {
                            bestWeights = new float[flat.length];
                        }
                        session.downloadWeights(bestWeights);
                        break;
                    case RECOVER_DIVERGED:
                        // Restore the best checkpoint (LR halving handled by the controller).
                        if (bestWeights != null) {
                            session.loadWeights(bestWeights);
                        }
                        notifyReason = "divergence recovery (restored best checkpoint, LR x"
                                + String.format("%.4f", controller.getLrMultiplier()) + ")";
                        break;
                    case REDUCE_LR:
                        notifyReason = "loss stagnated, reducing LR x"
                                + String.format("%.4f", controller.getLrMultiplier());
                        break;
                    case STOP_OVERFIT:
                        overfitDetected = true;
                        earlyStopReason = "overfitting: validation loss rose above its best while training loss still falls";
                        break;
                    case STOP_STAGNATED:
                        earlyStopReason = "no validation/train loss improvement (LR at floor)";
                        break;
                    default:
                        break;
                }

                // Reflect the controller's state into the adapter's reporting fields.
                lrMultiplier = controller.getLrMultiplier();
                reducedLrCount = controller.getReducedLrCount();
                recoveryCount = controller.getRecoveryCount();
                bestEpoch = controller.getBestEpoch();
                bestEpochLoss = controller.getBestLoss();
                bestValLoss = controller.getBestValLoss();
                bestTrainLoss = controller.getBestTrainLoss();

                for (EvoLlmTrainer.ProgressListener listener : progressListeners) {
                    listener.onEpochCompleted(epoch + 1, epochs, avgTrainLoss, valLoss,
                            (System.nanoTime() - epochStart) / 1_000_000L);
                }

                if (notifyReason != null) {
                    for (EvoLlmTrainer.ProgressListener listener : progressListeners) {
                        listener.onEarlyStopping(epoch + 1, bestEpoch, bestEpochLoss, notifyReason);
                    }
                }
                if (action == TrainingController.Action.STOP_OVERFIT
                        || action == TrainingController.Action.STOP_STAGNATED) {
                    for (EvoLlmTrainer.ProgressListener listener : progressListeners) {
                        listener.onEarlyStopping(epoch + 1, bestEpoch, bestEpochLoss, earlyStopReason);
                    }
                    break;
                }
            }

            long tDownload = System.nanoTime();
            boolean preserveCurrentForResume = stopRequested && earlyStopReason == null;
            if (bestWeights != null && !preserveCurrentForResume) {
                // Restore the best checkpoint captured during training (early stopping /
                // best-checkpoint selection), rather than the last epoch's weights which may
                // have regressed.
                System.arraycopy(bestWeights, 0, flat, 0, flat.length);
            } else {
                session.downloadWeights(flat);
            }
            restoreWeights(flat);
            // Persist the optimizer moments and step counter only when checkpoint capture
            // is actually requested. Downloading the 2x full-size moment vectors otherwise
            // wastes ~2*sizeof(weights) of JVM heap during GPU training (the current Darwin
            // path never captures GPU checkpoints), contributing to OutOfMemoryError.
            if (captureCheckpointEnabled) {
                if (lastMomentsM == null || lastMomentsM.length != flat.length) {
                    lastMomentsM = new float[flat.length];
                    lastMomentsV = new float[flat.length];
                }
                session.downloadMoments(lastMomentsM, lastMomentsV);
                stepCountSnapshot = session.getStepCount();
            }
            lastProcessedTokens = processedTokensTotal;
            transferNanos += (System.nanoTime() - tDownload);
            activeSession = null;
        } catch (Throwable t) {
            activeSession = null;
            lastFailureReason = t.toString();
            lastFailureWasOom = isOomError(t);
            throw new RuntimeException("EVO-CUDA training failed: " + t.getMessage(), t);
        }
    }

    private boolean captureCheckpointEnabled = false;

    /**
     * Enables persistence of the AdamW moment vectors at the end of {@link #train} so that
     * {@link #captureCheckpoint} can serialize the full optimizer state. Default is
     * {@code false} (the moments are not downloaded), which avoids a large JVM-heap
     * allocation for training runs that never capture GPU checkpoints.
     */
    public void setCaptureCheckpointEnabled(boolean enabled) {
        this.captureCheckpointEnabled = enabled;
    }

    private boolean lastFailureWasOom = false;

    /**
     * True when the most recent GPU training failure was a CUDA out-of-memory (or
     * allocation) failure. Callers use this to distinguish a recoverable memory failure
     * (which can be retried with a smaller workload or continued on CPU) from a
     * non-recoverable execution error.
     */
    public boolean isOomFailure() {
        return lastFailureWasOom;
    }

    /** Detects a CUDA OOM / allocation failure from an exception (including chained causes). */
    public static boolean isOomError(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof OutOfMemoryError) {
                return true;
            }
            String m = String.valueOf(c.getMessage());
            if (m != null && (m.contains("out of memory") || m.contains("OutOfMemory")
                    || m.contains("cuMemAlloc") || m.contains("allocation")
                    || m.contains("CUDA_ERROR_OUT_OF_MEMORY") || m.contains("heap space"))) {
                return true;
            }
        }
        return false;
    }

    private static double windowValidLoss(double windowLoss, long windowTokens) {
        return windowTokens > 0 ? windowLoss / windowTokens : 0.0;
    }

    private float computeScheduledLr(int step, int totalSteps, int warmupSteps) {
        if (step <= warmupSteps) {
            return initialLr * ((float) step / Math.max(1, warmupSteps));
        }
        float progress = (float) (step - warmupSteps) / Math.max(1, totalSteps - warmupSteps);
        progress = Math.max(0.0f, Math.min(1.0f, progress));
        float cosineDecay = 0.5f * (1.0f + (float) Math.cos(Math.PI * progress));
        return minLr + (initialLr - minLr) * cosineDecay;
    }

    /**
     * Validation NLL/token computed on the CPU model after training (the weights are
     * restored into {@link #model}), so this reuses the canonical forward pass rather
     * than duplicating a forward-only GPU kernel.
     */
    public double evaluateValidation(List<TrainingSample> valSamples) {
        if (valSamples == null || valSamples.isEmpty()) {
            return 0.0;
        }
        double totalLoss = 0.0;
        long totalValid = 0;
        for (TrainingSample s : valSamples) {
            Tensor logits = model.forward(s.inputIds, s.getAttentionMaskAsFloat());
            float[] logitsData = logits.getData();
            int vocabSize = (int) logits.getShape()[1];
            for (int t = 0; t < s.inputIds.length; t++) {
                if (!s.lossMask[t]) {
                    continue;
                }
                totalValid++;
                int off = t * vocabSize;
                int target = s.labels[t];
                float maxLogit = Float.NEGATIVE_INFINITY;
                for (int v = 0; v < vocabSize; v++) {
                    maxLogit = Math.max(maxLogit, logitsData[off + v]);
                }
                float sumExp = 0.0f;
                for (int v = 0; v < vocabSize; v++) {
                    sumExp += (float) Math.exp(logitsData[off + v] - maxLogit);
                }
                totalLoss += (maxLogit + (float) Math.log(sumExp) - logitsData[off + target]);
            }
        }
        return totalValid > 0 ? (totalLoss / totalValid) : 0.0;
    }

    /**
     * Device-side validation: computes the mean per-token NLL over the validation samples
     * using the session's forward-only loss kernel, so the model's current device weights
     * are evaluated without touching the CPU model. This is numerically equivalent to
     * {@link #evaluateValidation} but avoids the large CPU-side attention activations.
     */
    private double evaluateValidationOnDevice(GpuTrainingEngine.Session session, Iterable<TrainingSample> valSource) {
        if (valSource == null) {
            return Double.NaN;
        }
        double totalLoss = 0.0;
        long totalValid = 0;
        for (TrainingSample s : valSource) {
            if (s == null || s.inputIds == null || s.inputIds.length == 0) {
                continue;
            }
            int t = s.inputIds.length;
            float[] mask = lossMaskScratch(t, s.lossMask);
            long valid = 0;
            for (int i = 0; i < t; i++) {
                if (mask[i] > 0.0f) valid++;
            }
            if (valid == 0) {
                continue;
            }
            totalLoss += session.forwardLoss(s.inputIds, s.labels, mask, t);
            totalValid += valid;
        }
        return totalValid > 0 ? (totalLoss / totalValid) : Double.NaN;
    }
}
