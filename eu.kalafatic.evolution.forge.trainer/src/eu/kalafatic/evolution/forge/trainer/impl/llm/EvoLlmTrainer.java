package eu.kalafatic.evolution.forge.trainer.impl.llm;

import java.io.DataOutputStream;
import java.io.IOException;

import eu.kalafatic.evolution.forge.data.api.TrainingBatch;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.impl.DatasetBuilder;
import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.math.core.SimpleTensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.ModelParameters;
import eu.kalafatic.evolution.forge.trainer.api.LossReduction;
import eu.kalafatic.evolution.forge.trainer.api.TerminationReason;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.api.StreamingShuffle;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.api.TrainingTerminationStatus;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlanner;
import eu.kalafatic.evolution.forge.trainer.api.ValidationStatus;

import java.util.*;

/**
 * Production Canonical EVO LLM Trainer.
 * Provides deterministic training loop, multi-head backpropagation, AdamW optimization,
 * loss calculation, per-token reduction, full lifecycle management, and training resumption.
 */
public class EvoLlmTrainer {

    public interface ProgressListener {
        void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount, double currentLoss);

        default void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                       long processedTokens, long totalTokens,
                                       double tokensPerSec, double stepsPerSec,
                                       double estimatedRemainingSeconds, double currentLoss) {
            onProgress(epoch, totalEpochs, currentStep, totalSteps, currentLoss);
        }

        default void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                       long processedTokens, long totalTokens,
                                       double tokensPerSec, double stepsPerSec,
                                       double estimatedRemainingSeconds, double currentLoss,
                                       double learningRate) {
            onProgressMetrics(epoch, totalEpochs, currentStep, totalSteps, processedTokens, totalTokens,
                    tokensPerSec, stepsPerSec, estimatedRemainingSeconds, currentLoss);
        }

        /**
         * Extended progress callback carrying the actual sample position (per-epoch
         * sample index / total samples) so consumers can render the true position within
         * the current epoch, not only the optimization-step / token counters.
         */
        default void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                       long processedTokens, long totalTokens,
                                       double tokensPerSec, double stepsPerSec,
                                       double estimatedRemainingSeconds, double currentLoss,
                                       double learningRate, int sampleIndex, int totalSamplesCount) {
            onProgressMetrics(epoch, totalEpochs, currentStep, totalSteps, processedTokens, totalTokens,
                    tokensPerSec, stepsPerSec, estimatedRemainingSeconds, currentLoss, learningRate);
        }

        default void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss) {}

        default void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
            onEpochCompleted(epoch, totalEpochs, trainLoss, valLoss);
        }

        /**
         * Invoked when a gradient-accumulation window is skipped because it contained no
         * valid loss positions (all positions masked). {@code cumulativeSkipped} is the
         * running total for the current run; {@code reason} is a human-readable cause.
         * Default is a no-op so existing consumers are unaffected.
         */
        default void onSkippedBatch(long cumulativeSkipped, String reason) {}

        /**
         * Invoked when patience-based early stopping terminates the run before the
         * configured maximum epoch count. {@code epoch} is the 1-based epoch at which
         * training stopped, {@code bestEpoch} the epoch with the lowest validation/train
         * loss, {@code bestLoss} that loss, and {@code reason} a human-readable cause.
         * Default is a no-op so existing consumers are unaffected.
         */
        default void onEarlyStopping(int epoch, int bestEpoch, double bestLoss, String reason) {}
    }

    public enum TrainingProfile {
        EVO_FAST(1e-3f, 5e-5f, 0.01f),
        EVO_CODER(5e-4f, 1e-5f, 0.1f),
        EVO_FINETUNE(1e-4f, 1e-6f, 0.01f);

        public final float initialLr;
        public final float minLr;
        public final float weightDecay;

        TrainingProfile(float initialLr, float minLr, float weightDecay) {
            this.initialLr = initialLr;
            this.minLr = minLr;
            this.weightDecay = weightDecay;
        }
    }

    private EvoLlmModel model;
    private float initialLr;
    /** LR applied by the most recent streaming optimizer step (per-step telemetry). */
    private float lastStreamLr;
    private float minLr;
    private float weightDecay;
    private float beta1 = 0.9f;
    private float beta2 = 0.95f;
    private float eps = 1e-8f;
    private float maxGradNorm = 1.0f;
    // Divergence detection: a completed epoch whose loss exceeds the best-seen loss by the
    // threshold ratio (or the previous epoch by the spike ratio) for `patience` consecutive
    // epochs triggers a safe stop with the best checkpoint preserved.
    private float divergenceThreshold = 2.0f;
    private int divergencePatience = 3;
    private float suddenSpikeRatio = 5.0f;
    private float validationSplitRatio = 0.1f;
    private int microBatchSize = 4;
    private int accumulationSteps = 2;
    private long baseSeed = 42L;
    private boolean streamingShuffleEnabled = false;
    private int configuredWarmupSteps = -1;
    private int streamingHorizonHintSteps = 0;
    private long streamingHorizonHintTokens = 0L;
    private int streamingWarmupSteps = 0;

    // Shared training controller (identical decision engine to the GPU GpuTrainingAdapter).
    // When null, a default AUTO controller is created per run; callers may inject one for
    // explicit parity or fixed-epoch behavior.
    private TrainingController trainingController;

    // The controller actually used by the most recent train() run (the injected one, or
    // the fresh default created when none was injected). Used by captureCheckpoint() to
    // persist the controller's accumulated decision state.
    private TrainingController activeController;

    private LossReduction lossReduction = LossReduction.MEAN_PER_TOKEN;
    private final List<ProgressListener> progressListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<Double> lossHistory = new ArrayList<>();
    private static final int MAX_LOSS_HISTORY = 4096;
    private volatile long lastProcessedTokens = 0;
    // Streaming-path measured speed state (mirrors the batch path's EMA so the live
    // monitor reports a real tokens/sec instead of 0 / analytical preliminary).
    private long streamSpeedAnchorTimeMs;
    private long streamSpeedAnchorTokens;
    private int streamSpeedAnchorStep;
    private double streamMovingAvgTokPerSec;
    private double streamMovingAvgStepsPerSec;
    private volatile boolean stopRequested = false;
    private volatile boolean pauseRequested = false;
    private volatile boolean abortRequested = false;
    private TrainingResult lastResult;

    // ------------------------------------------------------------------
    // Device / backend diagnostics (truthful execution instrumentation).
    // This trainer is a pure-JVM implementation: parameters, activations,
    // gradients and optimizer state all live in Java float[] on the host CPU.
    // These fields make the actual execution device and per-phase cost
    // explicit so it is never mistaken for GPU acceleration.
    // ------------------------------------------------------------------
    private final String backendName = "JVM Java CPU (EvoLlmTrainer)";
    private final String actualDevice = "CPU";
    private final int hostCores = Runtime.getRuntime().availableProcessors();
    private long forwardNanosTotal = 0L;
    private long backwardNanosTotal = 0L;
    private long optimizerNanosTotal = 0L;
    private long optimizerStepsExecuted = 0L;
    private long skippedWindows = 0L;
    private final List<String> skippedWindowReasons = new ArrayList<>();

    // Resumption state
    private TrainingCheckpoint resumeCheckpoint = null;
    private EmbeddedAdamW activeOptimizer = null;
    private int lastCompletedEpochs = 0;
    private String expectedDatasetFingerprint;
    private java.util.Map<String, Integer> expectedTokenizerVocab;

    // Complete execution-state snapshots persisted by the checkpoint resume trailer.
    private int lastConfiguredTotalSteps = -1;
    private int lastConfiguredWarmupSteps = 0;
    private long lastPlannedTokens = -1L;
    private boolean partialEpochActive = false;
    private int partialEpochIndex = -1;
    private int partialNextBatchIndex = 0;
    private long partialSamplesConsumed = 0L;
    private double partialEpochLossSum = 0.0;
    private long partialEpochValidTokens = 0L;

    // Best-validation checkpoint tracking: retains a snapshot of the model weights
    // at the epoch with the lowest validation loss so the caller can select the
    // best-generalizing model instead of the final (potentially overfit) one.
    private double bestValLoss = Double.POSITIVE_INFINITY;
    private int bestEpoch = -1;
    private List<float[]> bestCheckpointWeights = null;

    public EvoLlmTrainer(EvoLlmModel model, TrainingProfile profile) {
        if (model == null) throw new IllegalArgumentException("EvoLlmModel cannot be null");
        this.model = model;
        applyProfile(profile != null ? profile : TrainingProfile.EVO_FAST);
    }

    public EvoLlmTrainer(EvoLlmModel model) {
        this(model, TrainingProfile.EVO_FAST);
    }

    public void applyProfile(TrainingProfile profile) {
        this.initialLr = profile.initialLr;
        this.minLr = profile.minLr;
        this.weightDecay = profile.weightDecay;
    }

    public void setLossReduction(LossReduction lossReduction) { this.lossReduction = lossReduction; }
    public void setMicroBatchSize(int microBatchSize) { this.microBatchSize = microBatchSize; }
    public void setAccumulationSteps(int steps) { this.accumulationSteps = Math.max(1, steps); }
    public void setBaseSeed(long seed) { this.baseSeed = seed; }
    /** Enables deterministic bounded per-epoch shuffle of a streaming training source. */
    public void setStreamingShuffleEnabled(boolean enabled) { this.streamingShuffleEnabled = enabled; }
    public boolean isStreamingShuffleEnabled() { return streamingShuffleEnabled; }

    /**
     * Optional up-front horizon for a streaming source so the streaming path can apply
     * the same 3% linear warmup + cosine schedule as list training from step 1.
     */
    public void setStreamingHorizonHint(int plannedTotalSteps, long plannedTotalTokens) {
        this.streamingHorizonHintSteps = Math.max(0, plannedTotalSteps);
        this.streamingHorizonHintTokens = Math.max(0L, plannedTotalTokens);
    }
    public void setValidationSplitRatio(float ratio) { this.validationSplitRatio = Math.max(0.0f, Math.min(0.5f, ratio)); }
    public void setLearningRate(float lr) { this.initialLr = lr; }
    public void setMaxGradNorm(float maxGradNorm) { this.maxGradNorm = maxGradNorm; }
    /** Loss ratio over the best-seen loss that counts as a divergent epoch (default 2.0). */
    public void setDivergenceThreshold(float threshold) { this.divergenceThreshold = Math.max(1.0f, threshold); }
    /** Number of consecutive divergent epochs required before a safe divergence stop (default 3). */
    public void setDivergencePatience(int patience) { this.divergencePatience = Math.max(1, patience); }
    /** Loss ratio over the previous epoch that counts as a sudden spike (default 5.0). */
    public void setSuddenSpikeRatio(float ratio) { this.suddenSpikeRatio = Math.max(2.0f, ratio); }

    public void setWarmupSteps(int warmupSteps) { this.configuredWarmupSteps = warmupSteps > 0 ? warmupSteps : -1; }
    public int getWarmupSteps() { return configuredWarmupSteps; }

    public void setResumeCheckpoint(TrainingCheckpoint checkpoint) {
        this.resumeCheckpoint = checkpoint;
    }

    /** Binds resume validation to a dataset fingerprint and tokenizer vocabulary. */
    public void setResumeIdentity(String datasetFingerprint, java.util.Map<String, Integer> tokenizerVocab) {
        this.expectedDatasetFingerprint = datasetFingerprint;
        this.expectedTokenizerVocab = tokenizerVocab != null ? new java.util.HashMap<>(tokenizerVocab) : null;
    }

    // Optional training termination criteria. Disabled by default so that plain
    // training runs behave exactly as before; enabled when the orchestrator
    // supplies an explicit configuration.
    private boolean earlyStoppingEnabled = false;
    private float targetLossThreshold = Float.POSITIVE_INFINITY;
    private float timeBudgetHours = Float.POSITIVE_INFINITY;

    public void setEarlyStoppingEnabled(boolean enabled) { this.earlyStoppingEnabled = enabled; }
    public boolean isEarlyStoppingEnabled() { return earlyStoppingEnabled; }

    /**
     * Injects the shared {@link TrainingController}. When {@code null} (default), a fresh
     * default-AUTO controller is created for each run. Passing {@link TrainingController#fixed()}
     * gives fixed-epoch behavior identical to the GPU adapter's explicit-preset path.
     */
    public void setTrainingController(TrainingController controller) { this.trainingController = controller; }
    public TrainingController getTrainingController() { return trainingController; }

    public void setTargetLossThreshold(float threshold) { this.targetLossThreshold = threshold; }
    public float getTargetLossThreshold() { return targetLossThreshold; }

    public void setTimeBudgetHours(float hours) { this.timeBudgetHours = hours; }
    public float getTimeBudgetHours() { return timeBudgetHours; }

    public TrainingCheckpoint getResumeCheckpoint() {
        return resumeCheckpoint;
    }

    public void setProgressListener(ProgressListener listener) {
        this.progressListeners.clear();
        if (listener != null) this.progressListeners.add(listener);
    }
    public void addProgressListener(ProgressListener listener) {
        if (listener != null && !this.progressListeners.contains(listener)) {
            this.progressListeners.add(listener);
        }
    }
    public void removeProgressListener(ProgressListener listener) {
        if (listener != null) {
            this.progressListeners.remove(listener);
        }
    }
    public int getProgressListenerCount() { return this.progressListeners.size(); }
    public List<Double> getLossHistory() { return lossHistory; }
    public long getLastProcessedTokens() { return lastProcessedTokens; }
    public void requestStop() { this.stopRequested = true; }
    public void finishTraining() { this.stopRequested = true; }
    public boolean isStopRequested() { return stopRequested; }

    public void requestPause() { this.pauseRequested = true; }
    public boolean isPauseRequested() { return pauseRequested; }

    public void requestAbort() { this.abortRequested = true; }
    public boolean isAbortRequested() { return abortRequested; }

    public TrainingResult getLastTrainingResult() { return lastResult; }
    public EvoLlmModel getModel() { return model; }

    // ------------------------------------------------------------------
    // Device / backend diagnostics accessors
    // ------------------------------------------------------------------
    /** Backend implementation name (always the JVM Java CPU trainer). */
    public String getBackendName() { return backendName; }

    /** Actual execution device for parameters/activations/gradients/optimizer. */
    public String getActualDevice() { return actualDevice; }

    /** Host CPU core count observed by the training JVM. */
    public int getHostCores() { return hostCores; }

    /** Cumulative forward-pass wall time in nanoseconds for the last train() run. */
    public long getForwardNanos() { return forwardNanosTotal; }

    /** Cumulative backward-pass wall time in nanoseconds for the last train() run. */
    public long getBackwardNanos() { return backwardNanosTotal; }

    /** Cumulative optimizer-step wall time in nanoseconds for the last train() run. */
    public long getOptimizerNanos() { return optimizerNanosTotal; }

    /** Number of optimizer steps executed in the last train() run. */
    public long getOptimizerStepsExecuted() { return optimizerStepsExecuted; }

    /**
     * Number of gradient-accumulation windows skipped in the last train() run because
     * they contained no valid loss positions. Such windows produce no gradient, so no
     * optimizer step is performed; they are recorded, never silently discarded.
     */
    public long getSkippedWindows() { return skippedWindows; }

    /** Human-readable reasons for windows skipped in the last train() run. */
    public List<String> getSkippedWindowReasons() { return new ArrayList<>(skippedWindowReasons); }

    /** Mean forward/backward/optimizer durations (ms) for the last train() run, or zeros. */
    public double[] getPhaseDurationsMs() {
        return new double[]{
                forwardNanosTotal / 1_000_000.0,
                backwardNanosTotal / 1_000_000.0,
                optimizerNanosTotal / 1_000_000.0
        };
    }

    /**
     * Epoch (1-based) with the lowest validation loss observed during the most recent
     * {@link #train} run, or {@code -1} when no validation split was configured.
     */
    public int getBestEpoch() { return bestEpoch; }

    /** Lowest validation loss observed during the most recent {@link #train} run. */
    public double getBestValLoss() { return bestValLoss; }

    /** True when a best-validation weight snapshot is available to restore. */
    public boolean hasBestCheckpoint() { return bestCheckpointWeights != null; }

    /**
     * Restores the model weights to the best-validation checkpoint captured during the
     * most recent {@link #train} run. A no-op returning {@code false} when no validation
     * split was configured (so no best checkpoint was recorded). This lets callers select
     * the best-generalizing model instead of the final, potentially overfit one.
     */
    public boolean restoreBestCheckpoint() {
        if (bestCheckpointWeights == null) {
            return false;
        }
        List<Tensor> params = model.parameters();
        if (params.size() != bestCheckpointWeights.size()) {
            return false;
        }
        for (int i = 0; i < params.size(); i++) {
            System.arraycopy(bestCheckpointWeights.get(i), 0, params.get(i).getData(), 0,
                    Math.min(bestCheckpointWeights.get(i).length, params.get(i).getData().length));
        }
        return true;
    }

    /** Captures the current model weights as the best checkpoint (used by the shared controller). */
    private void captureBestCheckpoint() {
        List<Tensor> params = model.parameters();
        if (bestCheckpointWeights == null) {
            bestCheckpointWeights = new ArrayList<>(params.size());
            for (Tensor p : params) {
                bestCheckpointWeights.add(p.getData().clone());
            }
        } else {
            for (int i = 0; i < params.size(); i++) {
                System.arraycopy(params.get(i).getData(), 0,
                        bestCheckpointWeights.get(i), 0, params.get(i).getData().length);
            }
        }
    }

    /** Approximate host-heap bytes still referenced by training-only payload arrays. */
    public long getRetainedPayloadBytes() {
        long total = 0L;
        if (model != null) {
            for (Tensor p : model.parameters()) total += (long) p.getData().length * 4L;
        }
        if (bestCheckpointWeights != null) {
            for (float[] w : bestCheckpointWeights) total += (long) w.length * 4L;
        }
        if (resumeCheckpoint != null) total += resumeCheckpoint.getRetainedPayloadBytes();
        return total;
    }

    public static String formatDuration(long ms) {
        if (ms < 0) return "0 ms";
        if (ms < 1000) return ms + " ms";
        long totalSec = ms / 1000;
        if (totalSec < 60) return String.format("%.2f s (%d ms)", ms / 1000.0, ms);
        long sec = totalSec % 60;
        long totalMin = totalSec / 60;
        if (totalMin < 60) return String.format("%d min %d sec (%d ms)", totalMin, sec, ms);
        long min = totalMin % 60;
        long totalHours = totalMin / 60;
        if (totalHours < 24) return String.format("%d hr %d min %d sec (%d ms)", totalHours, min, sec, ms);
        long hours = totalHours % 24;
        long days = totalHours / 24;
        return String.format("%d d %d hr %d min %d sec (%d ms)", days, hours, min, sec, ms);
    }

    public TrainingCheckpoint captureCheckpoint(String runId, String modelName, int completedEpochs, float lastTrainLoss, float lastValLoss, String datasetFingerprint, Map<String, Integer> vocab) {
        List<Tensor> paramList = model.parameters();
        int totalParams = 0;
        for (Tensor p : paramList) totalParams += p.getData().length;
        float[] flatM = new float[totalParams];
        float[] flatV = new float[totalParams];
        if (activeOptimizer != null) {
            activeOptimizer.copyMomentsFlat(paramList, flatM, flatV);
        }
        long stepCount = activeOptimizer != null ? activeOptimizer.getStepCounter() : model.getTrainingState().getStep();
        float curLr = activeOptimizer != null ? activeOptimizer.getLr() : initialLr;

        TrainingCheckpoint chk = TrainingCheckpoint.captureFlat(
                runId,
                modelName,
                model,
                completedEpochs,
                stepCount,
                lastTrainLoss,
                lastValLoss,
                curLr,
                baseSeed,
                datasetFingerprint,
                flatM,
                flatV,
                vocab,
                lastProcessedTokens
        );
        populateCheckpointResumeMetadata(chk, true);
        return chk;
    }

    private void populateCheckpointResumeMetadata(TrainingCheckpoint chk, boolean includeBestArray) {
        chk.setControllerState(activeController);
        if (lastConfiguredTotalSteps >= 0) {
            chk.setSchedulerState(lastConfiguredTotalSteps, lastConfiguredWarmupSteps, lastPlannedTokens);
        }
        chk.setLossHistory(lossHistory);
        if (bestCheckpointWeights != null) {
            if (includeBestArray) {
                int total = 0;
                for (float[] w : bestCheckpointWeights) total += w.length;
                float[] flatBest = new float[total];
                int pos = 0;
                for (float[] w : bestCheckpointWeights) {
                    System.arraycopy(w, 0, flatBest, pos, w.length);
                    pos += w.length;
                }
                chk.setBestValidationWeights(flatBest);
            } else {
                int total = 0;
                for (float[] w : bestCheckpointWeights) total += w.length;
                chk.setBestValidationWeightsLength(total);
            }
        }
        if (partialEpochActive && partialEpochIndex >= 0) {
            chk.setPartialEpochState(partialEpochIndex, partialSamplesConsumed, partialNextBatchIndex,
                    partialEpochValidTokens, partialEpochLossSum);
        } else {
            chk.clearPartialEpochState();
        }
    }

    /** Metadata-only checkpoint header for streaming persistence (no payload clones). */
    public TrainingCheckpoint captureCheckpointMetadata(String runId, String modelName, int completedEpochs,
                                                        float lastTrainLoss, float lastValLoss,
                                                        String datasetFingerprint, Map<String, Integer> vocab) {
        List<Tensor> paramList = model.parameters();
        long stepCount = activeOptimizer != null ? activeOptimizer.getStepCounter() : model.getTrainingState().getStep();
        float curLr = activeOptimizer != null ? activeOptimizer.getLr() : initialLr;
        TrainingCheckpoint chk = TrainingCheckpoint.captureMetadata(runId, modelName, model,
                completedEpochs, stepCount, lastTrainLoss, lastValLoss, curLr, baseSeed,
                datasetFingerprint, vocab, lastProcessedTokens);
        populateCheckpointResumeMetadata(chk, false);
        return chk;
    }

    /** Streaming payload source over live model parameters, optimizer moments and best snapshot. */
    public TrainingCheckpoint.PayloadSource capturePayloadSource() {
        final List<Tensor> paramList = model.parameters();
        final EmbeddedAdamW optimizer = activeOptimizer;
        final List<float[]> best = bestCheckpointWeights;
        return new TrainingCheckpoint.PayloadSource() {
            @Override
            public void writeWeights(DataOutputStream out) throws IOException {
                out.writeInt(paramList.size());
                for (Tensor p : paramList) {
                    TrainingCheckpoint.writeFloatSlice(out, p.getData(), 0, p.getData().length);
                }
            }

            @Override
            public void writeMoments(DataOutputStream out) throws IOException {
                out.writeInt(paramList.size());
                for (Tensor p : paramList) {
                    float[] arr = optimizer != null ? optimizer.getMomentArray(p) : null;
                    TrainingCheckpoint.writeFloatSlice(out, arr, 0, p.getData().length);
                }
            }

            @Override
            public void writeVariances(DataOutputStream out) throws IOException {
                out.writeInt(paramList.size());
                for (Tensor p : paramList) {
                    float[] arr = optimizer != null ? optimizer.getVarianceArray(p) : null;
                    TrainingCheckpoint.writeFloatSlice(out, arr, 0, p.getData().length);
                }
            }

            @Override
            public int bestValidationWeightsLength() {
                if (best == null) return 0;
                int total = 0;
                for (float[] w : best) total += w.length;
                return total;
            }

            @Override
            public void writeBestValidationWeights(DataOutputStream out) throws IOException {
                if (best == null) return;
                for (float[] w : best) {
                    TrainingCheckpoint.writeRawFloatSlice(out, w, 0, w.length);
                }
            }
        };
    }

    private List<String> canonicalParameterNames(List<Tensor> paramList) {
        ModelParameters registry = model.getModelParameters();
        List<String> names = new ArrayList<>(paramList.size());
        // Map by identity: registry names are in a different order than parameters();
        // match by data-array identity to obtain the canonical name per position.
        for (Tensor p : paramList) {
            String name = null;
            for (String candidate : registry.names()) {
                if (registry.get(candidate).getData() == p.getData()) {
                    name = candidate;
                    break;
                }
            }
            names.add(name);
        }
        return names;
    }

    private void restorePersistedBestWeights(TrainingCheckpoint chk) {
        if (chk == null || !chk.hasBestValidationWeights()) return;
        float[] flat = chk.getBestValidationWeights();
        List<Tensor> params = model.parameters();
        int total = 0;
        for (Tensor p : params) total += p.getData().length;
        if (flat == null || flat.length != total) return;
        List<float[]> restored = new ArrayList<>(params.size());
        int pos = 0;
        for (Tensor p : params) {
            int len = p.getData().length;
            float[] w = new float[len];
            System.arraycopy(flat, pos, w, 0, len);
            restored.add(w);
            pos += len;
        }
        this.bestCheckpointWeights = restored;
    }

    /**
     * Streaming training: consumes an {@link Iterable} of {@link TrainingSample} without
     * materializing the complete sequence collection. Each epoch opens a fresh iterator,
     * forms micro-batches incrementally, and groups them into gradient-accumulation
     * windows. Epoch completion is defined by actual iterator exhaustion; the final partial
     * micro-batch and partial accumulation window are processed, never dropped.
     *
     * <p>This is the production AUTO path for CPU. CPU and GPU consume the same logical
     * streaming source ({@code StreamingTrainingData}); only physical batch size may differ.</p>
     */
    /**
     * Binary-compatible overload (validation supplied as a {@link List}). Delegates to the
     * {@link Iterable} overload; {@code List} is more specific than {@code Iterable}, so
     * existing callers passing a list resolve here without ambiguity.
     */
    public TrainingResult train(Iterable<TrainingSample> source, List<TrainingSample> valSamples, int epochs) {
        return train(source, (Iterable<TrainingSample>) valSamples, epochs);
    }

    public TrainingResult train(Iterable<TrainingSample> source, Iterable<TrainingSample> valSource, int epochs) {
        long startTime = System.currentTimeMillis();
        TrainingResult result = new TrainingResult();
        result.setPlannedEpochs(epochs);
        if (source == null) {
            result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
            result.setTerminationReason(TerminationReason.NO_TRAINING_SAMPLES);
            result.setModelValid(false);
            result.setFailureDetails("No streaming training source provided.");
            this.lastResult = result;
            clearRequestFlags();
            return result;
        }

        ModelParameterGroups paramGroups = ModelParameterGroups.fromModel(model);
        EmbeddedAdamW optimizer = new EmbeddedAdamW(initialLr, beta1, beta2, eps, weightDecay);
        this.activeOptimizer = optimizer;

        int startEpoch = 0;
        int completedStepsPrior = 0;
        int resumePartialEpoch = -1;
        long resumePartialSamples = 0L;
        long resumePartialValidTokens = 0L;
        double resumePartialLoss = 0.0;
        lastConfiguredTotalSteps = -1;
        lastConfiguredWarmupSteps = 0;
        lastPlannedTokens = -1L;
        partialEpochActive = false;
        partialEpochIndex = -1;
        partialNextBatchIndex = 0;
        partialSamplesConsumed = 0L;
        partialEpochLossSum = 0.0;
        partialEpochValidTokens = 0L;
        final boolean wasResumed = resumeCheckpoint != null;
        if (resumeCheckpoint != null) {
            resumeCheckpoint.validateCompatibility(model, expectedDatasetFingerprint, expectedTokenizerVocab);
            Map<String, float[]> restoredM = new HashMap<>();
            Map<String, float[]> restoredV = new HashMap<>();
            resumeCheckpoint.restoreInto(model, restoredM, restoredV);
            optimizer.loadState(model.parameters(), canonicalParameterNames(model.parameters()),
                    restoredM, restoredV, (int) resumeCheckpoint.getTotalOptimizerSteps());
            startEpoch = resumeCheckpoint.getCompletedEpochs();
            completedStepsPrior = (int) resumeCheckpoint.getTotalOptimizerSteps();
            if (resumeCheckpoint.hasLossHistory()) {
                lossHistory.clear();
                lossHistory.addAll(resumeCheckpoint.getLossHistory());
            } else {
                if (resumeCheckpoint.getCompletedEpochs() > 0) lossHistory.add((double) resumeCheckpoint.getLastTrainLoss());
            }
            if (resumeCheckpoint.hasPartialEpochState()
                    && resumeCheckpoint.getPartialEpochIndex() >= startEpoch) {
                resumePartialEpoch = resumeCheckpoint.getPartialEpochIndex();
                resumePartialSamples = resumeCheckpoint.getPartialSamplesConsumed();
                resumePartialValidTokens = (long) resumeCheckpoint.getPartialEpochValidTokens();
                resumePartialLoss = resumeCheckpoint.getPartialEpochLossSum();
                startEpoch = resumePartialEpoch;
            }
            restorePersistedBestWeights(resumeCheckpoint);
        } else {
            lossHistory.clear();
        }
        // Streaming training tracks its own best-validation checkpoint exactly like the
        // batch path: reset per-run state on a fresh run and keep the persisted best snapshot
        // on resume. Previously these fields were never reset or updated in the streaming
        // loop, so getBestValLoss()/getBestEpoch()/hasBestCheckpoint() remained unset and the
        // CPU streaming refinement exported the final (possibly overfit) epoch.
        bestValLoss = Double.POSITIVE_INFINITY;
        bestEpoch = -1;
        if (resumeCheckpoint == null) {
            bestCheckpointWeights = null;
        } else {
            restorePersistedBestWeights(resumeCheckpoint);
        }
        optimizerStepsExecuted = completedStepsPrior;

        int effectiveStartEpoch = Math.max(startEpoch, lastCompletedEpochs);
        if (effectiveStartEpoch >= epochs) {
            result.setTerminationStatus(TrainingTerminationStatus.TRAINING_COMPLETED);
            result.setTerminationReason(TerminationReason.PLANNED_COMPLETION);
            result.setCompletedEpochs(effectiveStartEpoch);
            result.setCompletedSteps(completedStepsPrior);
            result.setPlannedSteps(completedStepsPrior);
            result.setLastLoss(resumeCheckpoint != null ? resumeCheckpoint.getLastTrainLoss()
                    : (lastResult != null ? lastResult.getLastLoss() : 0.0));
            result.setValLoss(resumeCheckpoint != null ? resumeCheckpoint.getLastValLoss()
                    : (lastResult != null ? lastResult.getValLoss() : 0.0));
            result.setTrainingDurationMs(0);
            this.lastResult = result;
            clearRequestFlags();
            return result;
        }
        startEpoch = effectiveStartEpoch;

        // Controller selection mirrors GpuTrainingAdapter: an injected controller wins;
        // otherwise the controller is derived from THIS trainer's configured policy. The
        // previous code always used the AUTO controller (early stopping + adaptive LR
        // enabled), so a caller that explicitly disabled early stopping still had a plain
        // fixed-epoch run silently terminated at the first stagnation plateau.
        final TrainingController controller = trainingController != null
                ? trainingController
                : (earlyStoppingEnabled ? TrainingController.defaultAuto() : TrainingController.fixed());
        this.activeController = controller;
        if (resumeCheckpoint != null) {
            resumeCheckpoint.restoreControllerState(controller);
            if (Double.isFinite(controller.getBestValLoss())) {
                bestValLoss = controller.getBestValLoss();
            }
            if (controller.getBestEpoch() > 0) {
                bestEpoch = controller.getBestEpoch();
            }
        }

        int optStep = completedStepsPrior;
        int completedEpochs = startEpoch;
        double lastLoss = resumeCheckpoint != null ? resumeCheckpoint.getLastTrainLoss() : 0.0;
        double lastValLoss = resumeCheckpoint != null ? resumeCheckpoint.getLastValLoss() : -1.0;
        long processedTokens = resumeCheckpoint != null ? resumeCheckpoint.getProcessedTokens() : 0L;
        lastProcessedTokens = processedTokens;
        boolean trained = false;
        // Streaming sources cannot report an up-front horizon. Calibrate the schedule after
        // the first epoch (steps/epoch * epochs) instead of using the degenerate
        // computeScheduledLr(step, step, 0) form, which pinned every optimizer step to
        // minLr and never used the configured initial learning rate. A resumed run restores
        // the exact horizon persisted in the checkpoint (never recalibrates it).
        int streamingTotalSteps = 0;
        long streamingTotalTokens = 0L;
        streamingWarmupSteps = 0;
        if (resumeCheckpoint != null && resumeCheckpoint.hasSchedulerState()) {
            int savedTotalSteps = Math.max(0, resumeCheckpoint.getSchedulerTotalSteps());
            long savedTotalTokens = Math.max(0L, resumeCheckpoint.getPlannedTotalTokens());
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
                    savedTotalSteps = recomputed;
                    if (savedTotalTokens > 0) {
                        long oldTotal = Math.max(1, resumeCheckpoint.getSchedulerTotalSteps());
                        savedTotalTokens = (long) Math.max(1.0,
                                (double) savedTotalTokens * recomputed / oldTotal);
                    }
                }
            }
            streamingTotalSteps = savedTotalSteps;
            streamingTotalTokens = savedTotalTokens;
            streamingWarmupSteps = Math.max(0, resumeCheckpoint.getSchedulerWarmupSteps());
            lastConfiguredTotalSteps = streamingTotalSteps;
            lastConfiguredWarmupSteps = streamingWarmupSteps;
            lastPlannedTokens = streamingTotalTokens;
        } else if (streamingHorizonHintSteps > 0) {
            streamingTotalSteps = streamingHorizonHintSteps;
            streamingTotalTokens = streamingHorizonHintTokens;
            streamingWarmupSteps = Math.max(1, (int) (streamingTotalSteps * 0.03f));
            lastConfiguredTotalSteps = streamingTotalSteps;
            lastConfiguredWarmupSteps = streamingWarmupSteps;
            lastPlannedTokens = streamingTotalTokens;
        }
        // Resume payload is fully restored into model/optimizer/best snapshot/controller;
        // drop the checkpoint reference so the training loop does not retain a duplicate
        // full-model checkpoint in heap (ordinary reachability/GC, no manual disposal).
        resumeCheckpoint = null;
        long epochStartTokens = lastProcessedTokens;
        streamSpeedAnchorTimeMs = System.currentTimeMillis();
        streamSpeedAnchorTokens = lastProcessedTokens;
        streamSpeedAnchorStep = optStep;
        streamMovingAvgTokPerSec = 0.0;
        streamMovingAvgStepsPerSec = 0.0;

        try {
            for (int epoch = startEpoch; epoch < epochs; epoch++) {
                int epochStartStep = optStep;
                if (Thread.currentThread().isInterrupted() || abortRequested || pauseRequested || stopRequested) {
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_STOPPED);
                    result.setTerminationReason(TerminationReason.USER_STOP_REQUEST);
                    break;
                }

                Iterator<TrainingSample> it = streamingShuffleEnabled
                        ? StreamingShuffle.iterator(source, baseSeed, epoch)
                        : source.iterator();
                double[] epochAcc = new double[]{0.0, 0.0}; // [0]=valid tokens, [1]=total loss
                List<TrainingSample> microBuffer = new ArrayList<>(microBatchSize);
                List<TrainingBatch> window = new ArrayList<>(accumulationSteps);
                boolean epochHadData = false;
                boolean epochStoppedEarly = false;
                long epochStartTime = System.currentTimeMillis();
                long samplesConsumedThisEpoch = 0L;
                partialEpochActive = true;
                partialEpochIndex = epoch;
                partialNextBatchIndex = 0;
                partialSamplesConsumed = 0L;
                partialEpochLossSum = 0.0;
                partialEpochValidTokens = 0L;

                if (epoch == resumePartialEpoch) {
                    long toSkip = Math.min(resumePartialSamples, Long.MAX_VALUE);
                    while (toSkip > 0 && it.hasNext()) { it.next(); toSkip--; }
                    epochAcc[0] = (double) resumePartialValidTokens;
                    epochAcc[1] = resumePartialLoss;
                    partialSamplesConsumed = resumePartialSamples;
                    partialEpochValidTokens = resumePartialValidTokens;
                    partialEpochLossSum = resumePartialLoss;
                    resumePartialEpoch = -1;
                }

                while (it.hasNext()) {
                    if (Thread.currentThread().isInterrupted() || abortRequested || pauseRequested || stopRequested) {
                        result.setTerminationStatus(TrainingTerminationStatus.TRAINING_STOPPED);
                        result.setTerminationReason(TerminationReason.USER_STOP_REQUEST);
                        epochStoppedEarly = true;
                        break;
                    }
                    TrainingSample s = it.next();
                    samplesConsumedThisEpoch++;
                    partialEpochValidTokens = (long) epochAcc[0];
                    partialEpochLossSum = epochAcc[1];
                    if (s == null || s.inputIds == null || s.inputIds.length == 0) {
                        continue;
                    }
                    epochHadData = true;
                    microBuffer.add(s);
                    if (microBuffer.size() == microBatchSize) {
                        window.add(buildBatches(new ArrayList<>(microBuffer), microBatchSize).get(0));
                        microBuffer.clear();
                        if (window.size() == accumulationSteps) {
                            optStep = processStreamWindow(window, optStep, controller, paramGroups,
                                    optimizer, epochAcc, streamingTotalSteps);
                            partialSamplesConsumed = samplesConsumedThisEpoch;
                            partialEpochValidTokens = (long) epochAcc[0];
                            partialEpochLossSum = epochAcc[1];
                            window.clear();
                            double streamRemainingSec = updateStreamingSpeed(optStep, streamingTotalSteps, streamingTotalTokens);
                            notifyStreamMetrics(epoch, epochs, optStep, epochAcc, streamingTotalSteps, streamingTotalTokens,
                                    streamMovingAvgTokPerSec, streamMovingAvgStepsPerSec, streamRemainingSec);
                        }
                    }
                }

                if (epochStoppedEarly) {
                    break;
                }
                // Final partial micro-batch.
                if (!microBuffer.isEmpty()) {
                    window.add(buildBatches(new ArrayList<>(microBuffer), microBatchSize).get(0));
                    microBuffer.clear();
                }
                // Final partial accumulation window (must never be dropped).
                if (!window.isEmpty()) {
                    optStep = processStreamWindow(window, optStep, controller, paramGroups,
                            optimizer, epochAcc, streamingTotalSteps);
                    partialSamplesConsumed = samplesConsumedThisEpoch;
                    partialEpochValidTokens = (long) epochAcc[0];
                    partialEpochLossSum = epochAcc[1];
                    window.clear();
                    double streamRemainingSec = updateStreamingSpeed(optStep, streamingTotalSteps, streamingTotalTokens);
                    notifyStreamMetrics(epoch, epochs, optStep, epochAcc, streamingTotalSteps, streamingTotalTokens,
                            streamMovingAvgTokPerSec, streamMovingAvgStepsPerSec, streamRemainingSec);
                }

                // Calibrate the step and token horizons from the first epoch so later
                // epochs follow a real cosine decay and the monitor can report honest
                // progress/ETA. Reporting optStep/lastProcessedTokens as the totals made
                // the UI show "Step 196/196" and "Tokens X/X" (a false 100%).
                // The horizon is ABSOLUTE: optStep already includes steps restored from a
                // checkpoint, so  horizon = steps so far + steps/epoch * epochs remaining.
                if (streamingTotalSteps <= 0 && optStep > epochStartStep) {
                    int stepsThisEpoch = optStep - epochStartStep;
                    int remainingEpochs = Math.max(0, epochs - epoch - 1);
                    streamingTotalSteps = eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan
                            .streamingAbsoluteHorizon(optStep, stepsThisEpoch, remainingEpochs);
                    long tokensThisEpoch = lastProcessedTokens - epochStartTokens;
                    if (tokensThisEpoch > 0) {
                        streamingTotalTokens = lastProcessedTokens + tokensThisEpoch * remainingEpochs;
                    }
                    lastConfiguredTotalSteps = streamingTotalSteps;
                    lastConfiguredWarmupSteps = streamingWarmupSteps;
                    lastPlannedTokens = streamingTotalTokens;
                    epochStartTokens = lastProcessedTokens;
                }
                long epochValidTokens = (long) epochAcc[0];
                double epochTotalLoss = epochAcc[1];

                if (epochStoppedEarly) {
                    break;
                }
                if (!epochHadData) {
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
                    result.setTerminationReason(TerminationReason.NO_TRAINING_SAMPLES);
                    result.setModelValid(false);
                    result.setFailureDetails("Streaming training source produced no samples.");
                    break;
                }

                double avgTrainLoss = epochValidTokens > 0 ? epochTotalLoss / epochValidTokens : 0.0;
                lossHistory.add(avgTrainLoss);
                model.getTrainingState().setEpoch(epoch + 1);
                model.getTrainingState().setStep(optStep);
                model.getTrainingState().setLastLoss((float) avgTrainLoss);
                lastLoss = avgTrainLoss;
                completedEpochs = epoch + 1;
                trained = true;
                partialEpochActive = false;
                partialEpochIndex = -1;
                partialSamplesConsumed = 0L;
                partialNextBatchIndex = 0;
                partialEpochLossSum = 0.0;
                partialEpochValidTokens = 0L;

                double avgValLoss = evaluateValidation(valSource);
                lastValLoss = avgValLoss;
                if (!Double.isFinite(avgTrainLoss)
                        || (!Double.isNaN(avgValLoss) && avgValLoss > 0.0 && !Double.isFinite(avgValLoss))) {
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
                    result.setTerminationReason(TerminationReason.NAN_OR_INF_LOSS);
                    result.setModelValid(false);
                    result.setFailureDetails("Non-finite loss after epoch " + (epoch + 1));
                    break;
                }
                // The -1.0 validation sentinel means "not measured". It must not be fed to
                // the controller as a real loss: a finite -1 becomes the best criterion and
                // makes every later epoch look like a divergence spike (-1 > -1*factor),
                // collapsing the LR multiplier to its floor on a run without a val split.
                double observedValLoss = avgValLoss < 0.0 ? Double.NaN : avgValLoss;
                TrainingController.Action action = controller.observe(epoch + 1, avgTrainLoss, observedValLoss);
                if (action == TrainingController.Action.IMPROVED && avgValLoss > 0.0) {
                    captureBestCheckpoint();
                } else if (action == TrainingController.Action.RECOVER_DIVERGED && avgValLoss > 0.0) {
                    restoreBestCheckpoint();
                }
                if (avgValLoss > 0.0 && avgValLoss < bestValLoss) {
                    bestValLoss = avgValLoss;
                    bestEpoch = epoch + 1;
                }
                long epochDuration = System.currentTimeMillis() - epochStartTime;
                for (ProgressListener listener : progressListeners) {
                    listener.onEpochCompleted(epoch + 1, epochs, avgTrainLoss, avgValLoss, epochDuration);
                }
                if (action == TrainingController.Action.STOP_OVERFIT
                        || action == TrainingController.Action.STOP_STAGNATED) {
                    if (controller.getBestEpoch() > 0) {
                        for (ProgressListener listener : progressListeners) {
                            listener.onEarlyStopping(epoch + 1, controller.getBestEpoch(),
                                    controller.getBestLoss(), controller.getLastReason());
                        }
                    }
                    break;
                }
            }
        } finally {
            // Iterator and archive resources are closed on exhaustion by the source; the
            // trainer holds no persistent reference to the stream.
            processedTokens = lastProcessedTokens;
        }

        result.setCompletedEpochs(completedEpochs);
        result.setCompletedSteps(optStep);
        // Planned steps are the calibrated horizon when it was established; the executed
        // count stays in completedSteps. Reporting optStep as BOTH made the run look
        // 100% planned and hid the 15,132-vs-45,822 mismatch.
        result.setPlannedSteps(streamingTotalSteps > 0 ? streamingTotalSteps : optStep);
        result.setLastLoss(lastLoss);
        result.setValLoss(lastValLoss);
        result.setTrainingDurationMs(System.currentTimeMillis() - startTime);
        if (trained && result.getTerminationStatus() == null) {
            result.setTerminationStatus(TrainingTerminationStatus.TRAINING_COMPLETED);
            result.setTerminationReason(TerminationReason.PLANNED_COMPLETION);
        }
        result.getMetadata().put("trainingMode", wasResumed ? "RESUMED" : "FROM_SCRATCH");
        result.getMetadata().put("streaming", true);
        result.getMetadata().put("processedTokens", processedTokens);
        this.lastResult = result;
        clearRequestFlags();
        return result;
    }

    /** Processes one gradient-accumulation window, updating the epoch accumulators in place. */
    private int processStreamWindow(List<TrainingBatch> window, int optStep, TrainingController controller,
                                    ModelParameterGroups paramGroups, EmbeddedAdamW optimizer,
                                    double[] epochAcc, int streamingTotalSteps) {
        long wTok = 0L;
        for (TrainingBatch wb : window) {
            for (float[] mr : wb.lossMask) {
                for (float m : mr) {
                    if (m > 0.0f) wTok++;
                }
            }
        }
        if (wTok == 0) {
            return optStep; // all-masked window: no gradient, skip
        }
        optStep++;
        // Before the horizon is calibrated (first epoch) use the configured initial LR;
        // afterwards decay over the calibrated horizon. The old form (step, step, 0)
        // always produced progress=1.0 and therefore pinned every step to minLr.
        float baseLr = streamingTotalSteps > 0
                ? computeScheduledLr(optStep, streamingTotalSteps, streamingWarmupSteps)
                : initialLr;
        float lr = baseLr * controller.getLrMultiplier();
        this.lastStreamLr = lr;
        optimizer.setLr(lr);
        paramGroups.zeroGradAll();
        double wLoss = 0.0;
        for (TrainingBatch wb : window) {
            wLoss += processMicroBatch(wb, wTok);
        }
        optimizer.step(paramGroups, maxGradNorm);
        optimizerStepsExecuted++;
        lastProcessedTokens += wTok;
        epochAcc[0] += wTok;   // valid tokens
        epochAcc[1] += wLoss;  // total loss
        return optStep;
    }

    /**
     * Updates the streaming-path measured throughput EMA from real token/step deltas over
     * wall-clock time and returns the remaining seconds for the current calibrated horizon.
     * Mirrors the batch path so the live monitor never reports a fabricated/zero speed.
     */
    private double updateStreamingSpeed(int optStep, int plannedTotalSteps, long plannedTotalTokens) {
        long now = System.currentTimeMillis();
        long elapsedMs = now - streamSpeedAnchorTimeMs;
        if (elapsedMs >= 500 || (streamMovingAvgTokPerSec <= 0.0 && elapsedMs > 0)) {
            long tokens = Math.max(0, lastProcessedTokens - streamSpeedAnchorTokens);
            int steps = Math.max(0, optStep - streamSpeedAnchorStep);
            double curTokPerSec = tokens * 1000.0 / elapsedMs;
            double curStepsPerSec = steps * 1000.0 / elapsedMs;
            if (streamMovingAvgTokPerSec <= 0.0) {
                streamMovingAvgTokPerSec = curTokPerSec;
                streamMovingAvgStepsPerSec = curStepsPerSec;
            } else {
                streamMovingAvgTokPerSec = 0.7 * streamMovingAvgTokPerSec + 0.3 * curTokPerSec;
                streamMovingAvgStepsPerSec = 0.7 * streamMovingAvgStepsPerSec + 0.3 * curStepsPerSec;
            }
            streamSpeedAnchorTimeMs = now;
            streamSpeedAnchorTokens = lastProcessedTokens;
            streamSpeedAnchorStep = optStep;
        }
        if (plannedTotalTokens > 0 && streamMovingAvgTokPerSec > 0.0) {
            return Math.max(0, plannedTotalTokens - lastProcessedTokens) / streamMovingAvgTokPerSec;
        }
        if (plannedTotalSteps > 0 && streamMovingAvgStepsPerSec > 0.0) {
            return Math.max(0, plannedTotalSteps - optStep) / streamMovingAvgStepsPerSec;
        }
        return 0.0;
    }

    /** Fires per-optimizer-step progress metrics for the streaming overload (bounded). */
    private void notifyStreamMetrics(int epoch, int epochs, int optStep, double[] epochAcc,
                                     int plannedTotalSteps, long plannedTotalTokens,
                                     double tokensPerSec, double stepsPerSec, double remainingSec) {
        if (progressListeners.isEmpty()) {
            return;
        }
        long validTokens = (long) epochAcc[0];
        double loss = validTokens > 0 ? epochAcc[1] / validTokens : 0.0;
        for (ProgressListener listener : progressListeners) {
            // Totals are 0 until the first epoch calibrates them; the UI treats 0 as
            // "unknown" instead of showing a false 100%. The LR is the value the last
            // optimizer step actually used (0.0f was previously reported, which made the
            // learning-rate trajectory unobservable and hid the D1 schedule collapse).
            listener.onProgressMetrics(epoch, epochs, optStep, plannedTotalSteps,
                    lastProcessedTokens, plannedTotalTokens, tokensPerSec, stepsPerSec, remainingSec,
                    loss, lastStreamLr);
        }
    }

    public TrainingResult train(List<?> rawSamples, int epochs) {
        long startTime = System.currentTimeMillis();
        // NOTE: stop/pause/abort flags are intentionally NOT reset here. A
        // control request may legitimately arrive between trainer registration
        // and the start of the training loop (e.g. a user clicking Stop right
        // at training start); resetting the flags at entry would lose it. The
        // flags are consumed by this run and cleared at every exit point.
        TrainingResult result = new TrainingResult();
        result.setPlannedEpochs(epochs);

        if (rawSamples == null || rawSamples.isEmpty()) {
            result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
            result.setTerminationReason(TerminationReason.NO_TRAINING_SAMPLES);
            result.setModelValid(false);
            result.setFailureDetails("No training samples provided to trainer.");
            this.lastResult = result;
            clearRequestFlags();
            return result;
        }

        List<TrainingSample> samples = new ArrayList<>();
        for (Object item : rawSamples) {
            if (item instanceof TrainingSample) {
                samples.add((TrainingSample) item);
            } else if (item instanceof DatasetBuilder.Sample) {
                DatasetBuilder.Sample s = (DatasetBuilder.Sample) item;
                int len = s.input.size();
                int[] inputIds = new int[len];
                int[] labels = new int[len];
                boolean[] lossMask = new boolean[len];
                float[] attMask = new float[len];
                for (int i = 0; i < len; i++) {
                    inputIds[i] = s.input.get(i);
                    if (i + 1 < len) {
                        labels[i] = s.input.get(i + 1);
                        lossMask[i] = true;
                    } else if (s.target != null) {
                        labels[i] = s.target;
                        lossMask[i] = true;
                    } else {
                        labels[i] = s.input.get(i);
                        lossMask[i] = false;
                    }
                    attMask[i] = 1.0f;
                }
                samples.add(new TrainingSample(inputIds, labels, lossMask, attMask));
            } else if (item instanceof int[]) {
                int[] inputIds = (int[]) item;
                int len = inputIds.length;
                int[] labels = new int[len];
                boolean[] lossMask = new boolean[len];
                float[] attMask = new float[len];
                for (int i = 0; i < len; i++) {
                    if (i + 1 < len) {
                        labels[i] = inputIds[i + 1];
                        lossMask[i] = true;
                    } else {
                        labels[i] = inputIds[i];
                        lossMask[i] = false;
                    }
                    attMask[i] = 1.0f;
                }
                samples.add(new TrainingSample(inputIds, labels, lossMask, attMask));
            }
        }

        if (samples.isEmpty()) {
            result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
            result.setTerminationReason(TerminationReason.NO_TRAINING_SAMPLES);
            result.setModelValid(false);
            result.setFailureDetails("Training samples list became empty after filtering.");
            this.lastResult = result;
            clearRequestFlags();
            return result;
        }

        List<TrainingSample> dataset = new ArrayList<>(samples);
        Collections.shuffle(dataset, new Random(baseSeed));

        int valCount = (int) (dataset.size() * validationSplitRatio);
        List<TrainingSample> trainSamples = new ArrayList<>(dataset.subList(0, Math.max(1, dataset.size() - valCount)));
        List<TrainingSample> valSamples = valCount > 0 ? new ArrayList<>(dataset.subList(dataset.size() - valCount, dataset.size())) : Collections.emptyList();

        // Canonical epoch ordering: every epoch permutation is applied to this
        // fixed order (not to the previous epoch's shuffled order) so that a
        // resumed run produces bit-identical batches for any epoch regardless of
        // which earlier epochs were executed elsewhere.
        final List<TrainingSample> canonicalEpochOrder = new ArrayList<>(trainSamples);

        ModelParameterGroups paramGroups = ModelParameterGroups.fromModel(model);
        EmbeddedAdamW optimizer = new EmbeddedAdamW(initialLr, beta1, beta2, eps, weightDecay);
        this.activeOptimizer = optimizer;

        int startEpoch = 0;
        int completedStepsPrior = 0;
        int resumePartialEpoch = -1;
        int resumePartialBatchIndex = 0;
        double resumePartialLoss = 0.0;
        long resumePartialValidTokens = 0L;
        lastConfiguredTotalSteps = -1;
        lastConfiguredWarmupSteps = 0;
        lastPlannedTokens = -1L;
        partialEpochActive = false;
        partialEpochIndex = -1;
        partialNextBatchIndex = 0;
        partialSamplesConsumed = 0L;
        partialEpochLossSum = 0.0;
        partialEpochValidTokens = 0L;

        // Check if resuming from checkpoint
        final boolean wasResumed = resumeCheckpoint != null;
        if (resumeCheckpoint != null) {
            resumeCheckpoint.validateCompatibility(model, expectedDatasetFingerprint, expectedTokenizerVocab);
            Map<String, float[]> restoredM = new HashMap<>();
            Map<String, float[]> restoredV = new HashMap<>();
            resumeCheckpoint.restoreInto(model, restoredM, restoredV);
            optimizer.loadState(model.parameters(), canonicalParameterNames(model.parameters()), restoredM, restoredV, (int) resumeCheckpoint.getTotalOptimizerSteps());
            startEpoch = resumeCheckpoint.getCompletedEpochs();
            completedStepsPrior = (int) resumeCheckpoint.getTotalOptimizerSteps();
            if (resumeCheckpoint.hasLossHistory()) {
                lossHistory.clear();
                lossHistory.addAll(resumeCheckpoint.getLossHistory());
            } else {
                if (resumeCheckpoint.getCompletedEpochs() > 0) lossHistory.add((double) resumeCheckpoint.getLastTrainLoss());
            }
            if (resumeCheckpoint.hasPartialEpochState()
                    && resumeCheckpoint.getPartialEpochIndex() >= startEpoch) {
                resumePartialEpoch = resumeCheckpoint.getPartialEpochIndex();
                resumePartialBatchIndex = resumeCheckpoint.getPartialBatchIndex();
                resumePartialLoss = resumeCheckpoint.getPartialEpochLossSum();
                resumePartialValidTokens = (long) resumeCheckpoint.getPartialEpochValidTokens();
                startEpoch = resumePartialEpoch;
            }
            if (resumeCheckpoint.hasSchedulerState()) {
                lastConfiguredTotalSteps = Math.max(0, resumeCheckpoint.getSchedulerTotalSteps());
                lastConfiguredWarmupSteps = Math.max(0, resumeCheckpoint.getSchedulerWarmupSteps());
                lastPlannedTokens = resumeCheckpoint.getPlannedTotalTokens();
            }
            System.out.printf("[EVO Trainer] Resuming from checkpoint: starting epoch %d/%d (completed prior: %d, steps: %d)%n",
                    startEpoch + 1, epochs, startEpoch, completedStepsPrior);
        } else {
            lossHistory.clear();
        }

        long paramCount = model.parameters().stream().mapToLong(Tensor::getSize).sum();
        result.getMetadata().put("trainingMode", wasResumed ? "RESUMED" : "FROM_SCRATCH");
        result.getMetadata().put("pretrainedWeights", wasResumed);
        result.getMetadata().put("parameterCount", paramCount);
        result.getMetadata().put("baseSeed", baseSeed);

        System.out.printf("[EVO Trainer] Mode: %s | Pretrained Weights: %b | Parameters: %d | Base Seed: %d%n",
                result.getMetadata().get("trainingMode"), wasResumed, paramCount, baseSeed);

        // Reset per-run phase timers and record the truthful execution device/backend.
        forwardNanosTotal = 0L;
        backwardNanosTotal = 0L;
        optimizerNanosTotal = 0L;
        optimizerStepsExecuted = wasResumed ? completedStepsPrior : 0L;
        skippedWindows = 0L;
        skippedWindowReasons.clear();
        result.getMetadata().put("executionDevice", actualDevice);
        result.getMetadata().put("backend", backendName);
        result.getMetadata().put("hostCores", hostCores);
        System.out.printf("[EVO Trainer] Device: selected=%s actual=%s backend=%s | Host CPU cores=%d%n",
                actualDevice, actualDevice, backendName, hostCores);

        // Check if requested epochs already satisfied. Considers both the resume
        // checkpoint AND epochs already completed by a previous train() invocation
        // on this trainer instance (a re-submission of <= completed epochs is a
        // clean no-op even when the stored checkpoint is stale).
        int effectiveStartEpoch = Math.max(startEpoch, lastCompletedEpochs);
        if (effectiveStartEpoch >= epochs) {
            System.out.printf("[EVO Trainer] Training already completed: requested %d epochs, %d completed epochs. No-op termination.%n",
                    epochs, effectiveStartEpoch);
            result.setTerminationStatus(TrainingTerminationStatus.TRAINING_COMPLETED);
            result.setTerminationReason(TerminationReason.PLANNED_COMPLETION);
            result.setCompletedEpochs(effectiveStartEpoch);
            result.setCompletedSteps(completedStepsPrior);
            result.setPlannedSteps(completedStepsPrior);
            result.setLastLoss(resumeCheckpoint != null ? resumeCheckpoint.getLastTrainLoss()
                    : (lastResult != null ? lastResult.getLastLoss() : 0.0));
            result.setValLoss(resumeCheckpoint != null ? resumeCheckpoint.getLastValLoss()
                    : (lastResult != null ? lastResult.getValLoss() : 0.0));
            result.setTrainingDurationMs(0);
            this.lastResult = result;
            clearRequestFlags();
            return result;
        }
        startEpoch = effectiveStartEpoch;

        List<TrainingBatch> initialBatches = buildBatches(trainSamples, microBatchSize);
        int stepsPerEpoch = Math.max(1, (initialBatches.size() + accumulationSteps - 1) / accumulationSteps);
        int totalOptimizationSteps = epochs * stepsPerEpoch;
        if (resumeCheckpoint != null && resumeCheckpoint.hasSchedulerState()
                && resumeCheckpoint.getSchedulerTotalSteps() > 0) {
            totalOptimizationSteps = resumeCheckpoint.getSchedulerTotalSteps();
        }
        result.setPlannedSteps(totalOptimizationSteps);

        long epochTokenCount = 0;
        for (TrainingSample sample : trainSamples) {
            // Count trainable target tokens, matching the processed-token counter. Using
            // input length would overstate the total for SFT (masked prompt) and progress
            // could never reach 100%.
            if (sample.lossMask == null || sample.lossMask.length == 0) {
                epochTokenCount += sample.inputIds.length;
            } else {
                for (boolean eligible : sample.lossMask) {
                    if (eligible) epochTokenCount++;
                }
            }
        }
        long totalTokensToTrain = epochTokenCount * (long) epochs;
        // On resume, prefer the exact processed-token counter persisted in the
        // checkpoint; older checkpoints without it fall back to the previous
        // approximation (completed epochs x tokens per epoch).
        long resumedTokens = (resumeCheckpoint != null && resumeCheckpoint.getProcessedTokens() > 0)
                ? resumeCheckpoint.getProcessedTokens()
                : (long) startEpoch * epochTokenCount;
        long totalProcessedTokens = resumedTokens;
        lastProcessedTokens = totalProcessedTokens;
        long lastMeasurementTime = System.currentTimeMillis();
        long windowStartTokens = totalProcessedTokens;
        int windowStartStep = completedStepsPrior;
        double movingAvgTokPerSec = 0.0;
        double movingAvgStepsPerSec = 0.0;

        int optStep = completedStepsPrior;

        // Warmup: explicit configuration wins; otherwise the documented
        // default schedule (3% of total optimization steps).
        int warmupSteps = configuredWarmupSteps > 0
                ? configuredWarmupSteps
                : Math.max(1, (int) (totalOptimizationSteps * 0.03f));
        if (resumeCheckpoint != null && resumeCheckpoint.hasSchedulerState()
                && resumeCheckpoint.getSchedulerTotalSteps() > 0) {
            warmupSteps = Math.max(0, resumeCheckpoint.getSchedulerWarmupSteps());
        }
        lastConfiguredTotalSteps = totalOptimizationSteps;
        lastConfiguredWarmupSteps = warmupSteps;
        lastPlannedTokens = totalTokensToTrain;

        // Each train() invocation tracks its own best-validation checkpoint. On resume,
        // restore the persisted best-validation weights instead of discarding them.
        bestValLoss = Double.POSITIVE_INFINITY;
        bestEpoch = -1;
        if (resumeCheckpoint == null) {
            bestCheckpointWeights = null;
        } else {
            restorePersistedBestWeights(resumeCheckpoint);
        }

        // Divergence detection state (best train-loss reference + sudden-spike reference).
        double bestTrainLoss = Double.POSITIVE_INFINITY;
        int consecutiveAboveBest = 0;
        double prevEpochLoss = Double.NaN;

        // Shared training controller (identical to the GPU adapter's). Create a fresh
        // default-AUTO controller when none was injected.
        // Same policy as the streaming overload: never silently enable adaptive LR or
        // early stopping on a trainer that was configured with early stopping disabled.
        final TrainingController controller = trainingController != null
                ? trainingController
                : (earlyStoppingEnabled ? TrainingController.defaultAuto() : TrainingController.fixed());
        this.activeController = controller;

        // Restore the controller's accumulated decision state from the resume checkpoint
        // (stagnation/overfit counters, LR multiplier, best criterion, recovery counts),
        // so a resumed run continues the candidate's control trajectory.
        if (resumeCheckpoint != null) {
            resumeCheckpoint.restoreControllerState(controller);
        }
        // Restored state is owned by model/optimizer/best snapshot/controller; drop the
        // checkpoint reference so the batch training loop does not retain a duplicate copy.
        resumeCheckpoint = null;

        try {
            for (int epoch = startEpoch; epoch < epochs; epoch++) {
                if (Thread.currentThread().isInterrupted()) {
                    System.out.printf("[EVO Trainer] Thread interrupted before epoch %d/%d.%n", epoch + 1, epochs);
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_INTERRUPTED);
                    result.setTerminationReason(TerminationReason.THREAD_INTERRUPTED);
                    break;
                }
                if (abortRequested) {
                    System.out.printf("[EVO Trainer] Abort requested before epoch %d/%d. Terminating immediately.%n", epoch + 1, epochs);
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_ABORTED);
                    result.setTerminationReason(TerminationReason.USER_ABORT_REQUEST);
                    result.setModelValid(false);
                    break;
                }
                if (pauseRequested) {
                    System.out.printf("[EVO Trainer] Pause requested before epoch %d/%d. Checkpointing session.%n", epoch + 1, epochs);
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_PAUSED);
                    result.setTerminationReason(TerminationReason.USER_PAUSE_REQUEST);
                    break;
                }
                if (stopRequested) {
                    System.out.printf("[EVO Trainer] Graceful stop requested before epoch %d/%d. Completing training state.%n", epoch + 1, epochs);
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_STOPPED);
                    result.setTerminationReason(TerminationReason.USER_STOP_REQUEST);
                    break;
                }
                // Shuffle a FRESH copy of the canonical order: an epoch's batches are
                // a pure function of (epoch, seed), independent of prior epochs, so
                // interrupted+resumed training matches uninterrupted training exactly.
                trainSamples = new ArrayList<>(canonicalEpochOrder);
                Collections.shuffle(trainSamples, new Random(baseSeed + epoch + 1));
                List<TrainingBatch> batches = buildBatches(trainSamples, microBatchSize);

                double epochTotalLoss = 0.0;
                long epochValidTokens = 0;
                int batchStartIndex = 0;
                partialEpochActive = true;
                partialEpochIndex = epoch;
                partialNextBatchIndex = 0;
                partialSamplesConsumed = 0L;
                partialEpochLossSum = 0.0;
                partialEpochValidTokens = 0L;
                if (epoch == resumePartialEpoch) {
                    batchStartIndex = Math.min(resumePartialBatchIndex, batches.size());
                    epochTotalLoss = resumePartialLoss;
                    epochValidTokens = resumePartialValidTokens;
                    partialNextBatchIndex = batchStartIndex;
                    partialEpochLossSum = epochTotalLoss;
                    partialEpochValidTokens = epochValidTokens;
                    resumePartialEpoch = -1;
                }
                long epochStartTime = System.currentTimeMillis();

                boolean epochStoppedEarly = false;

                for (int bIdx = batchStartIndex; bIdx < batches.size(); bIdx += accumulationSteps) {
                    partialNextBatchIndex = bIdx;
                    partialEpochLossSum = epochTotalLoss;
                    partialEpochValidTokens = epochValidTokens;
                    if (Thread.currentThread().isInterrupted()) {
                        System.out.printf("[EVO Trainer] Thread interrupted during epoch %d.%n", epoch + 1);
                        result.setTerminationStatus(TrainingTerminationStatus.TRAINING_INTERRUPTED);
                        result.setTerminationReason(TerminationReason.THREAD_INTERRUPTED);
                        epochStoppedEarly = true;
                        break;
                    }
                    if (abortRequested) {
                        System.out.printf("[EVO Trainer] Abort requested during epoch %d. Halting training.%n", epoch + 1);
                        result.setTerminationStatus(TrainingTerminationStatus.TRAINING_ABORTED);
                        result.setTerminationReason(TerminationReason.USER_ABORT_REQUEST);
                        result.setModelValid(false);
                        epochStoppedEarly = true;
                        break;
                    }
                    if (pauseRequested) {
                        System.out.printf("[EVO Trainer] Pause requested during epoch %d. Finalizing current batch and pausing.%n", epoch + 1);
                        result.setTerminationStatus(TrainingTerminationStatus.TRAINING_PAUSED);
                        result.setTerminationReason(TerminationReason.USER_PAUSE_REQUEST);
                        epochStoppedEarly = true;
                        break;
                    }
                    if (stopRequested) {
                        System.out.printf("[EVO Trainer] Stop requested during epoch %d. Finalizing batch and stopping cleanly.%n", epoch + 1);
                        result.setTerminationStatus(TrainingTerminationStatus.TRAINING_STOPPED);
                        result.setTerminationReason(TerminationReason.USER_STOP_REQUEST);
                        epochStoppedEarly = true;
                        break;
                    }
                    // Hard wall-clock budget is also evaluated at accumulation-window
                    // boundaries so a single very long epoch cannot overrun the budget.
                    if (timeBudgetHours < Float.POSITIVE_INFINITY) {
                        long elapsedMs = System.currentTimeMillis() - startTime;
                        if (elapsedMs >= (long) (timeBudgetHours * 3600_000L)) {
                            System.out.printf("[EVO Trainer] Time budget %.2f h exceeded during epoch %d (elapsed %s).%n",
                                    timeBudgetHours, epoch + 1, formatDuration(elapsedMs));
                            result.setTerminationStatus(TrainingTerminationStatus.TRAINING_STOPPED);
                            result.setTerminationReason(TerminationReason.TIME_BUDGET_REACHED);
                            epochStoppedEarly = true;
                            break;
                        }
                    }
                    long windowValidTokens = 0;
                    for (TrainingBatch batch : batches.subList(bIdx, Math.min(bIdx + accumulationSteps, batches.size()))) {
                        for (float[] maskRow : batch.lossMask) {
                            for (float m : maskRow) {
                                if (m > 0.0f) windowValidTokens++;
                            }
                        }
                    }

                    if (windowValidTokens == 0) {
                        skippedWindows++;
                        String reason = String.format(
                                "epoch=%d batches[%d..%d] have no valid loss positions (all positions masked)",
                                epoch + 1, bIdx, Math.min(bIdx + accumulationSteps, batches.size()));
                        if (skippedWindowReasons.size() < 256) {
                            skippedWindowReasons.add(reason);
                        }
                        for (ProgressListener listener : progressListeners) {
                            listener.onSkippedBatch(skippedWindows, reason);
                        }
                        partialNextBatchIndex = Math.min(bIdx + accumulationSteps, batches.size());
                        continue;
                    }

                    optStep++;
                    float currentLr = computeScheduledLr(optStep, totalOptimizationSteps, warmupSteps)
                            * controller.getLrMultiplier();
                    optimizer.setLr(currentLr);

                    paramGroups.zeroGradAll();

                    int windowEnd = Math.min(bIdx + accumulationSteps, batches.size());
                    List<TrainingBatch> accumulationWindow = batches.subList(bIdx, windowEnd);

                    double windowLoss = 0.0;
                    for (TrainingBatch batch : accumulationWindow) {
                        windowLoss += processMicroBatch(batch, windowValidTokens);
                    }

                    if (Double.isNaN(windowLoss) || Double.isInfinite(windowLoss)) {
                        System.err.printf("[EVO Trainer] NaN/Inf loss encountered during epoch %d opt step %d.%n", epoch + 1, optStep);
                        result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
                        result.setTerminationReason(TerminationReason.NAN_OR_INF_LOSS);
                        result.setModelValid(false);
                        result.setFailureDetails("NaN or Infinity loss value encountered during optimization step " + optStep);
                        epochStoppedEarly = true;
                        break;
                    }

                    epochTotalLoss += windowLoss;
                    epochValidTokens += windowValidTokens;

                    long optStart = System.nanoTime();
                    optimizer.step(paramGroups, maxGradNorm);
                    optimizerNanosTotal += (System.nanoTime() - optStart);
                    optimizerStepsExecuted++;

                    if (Float.isNaN(optimizer.getLastGradNorm()) || Float.isInfinite(optimizer.getLastGradNorm())) {
                        result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
                        result.setTerminationReason(TerminationReason.NAN_OR_INF_LOSS);
                        result.setModelValid(false);
                        result.setFailureDetails("Non-finite global gradient norm at optimizer step " + optStep);
                        epochStoppedEarly = true;
                        break;
                    }

                    totalProcessedTokens += windowValidTokens;
                    lastProcessedTokens = totalProcessedTokens;
                    partialNextBatchIndex = Math.min(bIdx + accumulationSteps, batches.size());
                    partialEpochLossSum = epochTotalLoss;
                    partialEpochValidTokens = epochValidTokens;

                    long now = System.currentTimeMillis();
                    long durationMs = now - lastMeasurementTime;
                    if (durationMs >= 500) {
                        long windowTokens = totalProcessedTokens - windowStartTokens;
                        int windowSteps = optStep - windowStartStep;
                        double curTokPerSec = (windowTokens * 1000.0) / Math.max(1, durationMs);
                        double curStepsPerSec = (windowSteps * 1000.0) / Math.max(1, durationMs);

                        if (movingAvgTokPerSec <= 0.0) {
                            movingAvgTokPerSec = curTokPerSec;
                            movingAvgStepsPerSec = curStepsPerSec;
                        } else {
                            movingAvgTokPerSec = 0.7 * movingAvgTokPerSec + 0.3 * curTokPerSec;
                            movingAvgStepsPerSec = 0.7 * movingAvgStepsPerSec + 0.3 * curStepsPerSec;
                        }

                        lastMeasurementTime = now;
                        windowStartTokens = totalProcessedTokens;
                        windowStartStep = optStep;
                    }

                    long remainingTokens = Math.max(0, totalTokensToTrain - totalProcessedTokens);
                    double remainingSec = movingAvgTokPerSec > 0.0 ? (remainingTokens / movingAvgTokPerSec) : 0.0;

                    if (!progressListeners.isEmpty()) {
                        double currentLoss = windowValidTokens > 0 ? windowLoss / windowValidTokens : 0.0;
                        int sampleIndex = Math.min(bIdx * microBatchSize, trainSamples.size());
                        for (ProgressListener listener : progressListeners) {
                            listener.onProgressMetrics(epoch, epochs, optStep, totalOptimizationSteps,
                                    totalProcessedTokens, totalTokensToTrain,
                                    movingAvgTokPerSec, movingAvgStepsPerSec,
                                    remainingSec, currentLoss, currentLr, sampleIndex, trainSamples.size());
                        }
                    } else if ((bIdx / accumulationSteps) % 5 == 0 || bIdx + accumulationSteps >= batches.size()) {
                        double currentLoss = windowValidTokens > 0 ? windowLoss / windowValidTokens : 0.0;
                        int sampleIndex = Math.min(bIdx * microBatchSize, trainSamples.size());
                        System.out.printf("[EVO Trainer] Epoch %d/%d | Step %d/%d | Samples %d/%d | Loss: %.4f | Speed: %.1f tok/s | ETA: %.1f s%n",
                                epoch + 1, epochs, optStep, totalOptimizationSteps, sampleIndex, trainSamples.size(), currentLoss, movingAvgTokPerSec, remainingSec);
                    }
                }

                if (epochStoppedEarly) {
                    // The epoch did not run to completion (user stop/pause/abort,
                    // interrupt, or NaN/Inf loss). Do NOT record it as completed:
                    // a partial epoch must not advance completedEpochs, otherwise
                    // pause/resume would skip the remaining portion of the epoch
                    // while the optimizer step counter sits mid-epoch.
                    break;
                }

                double avgTrainLoss = epochValidTokens > 0 ? epochTotalLoss / epochValidTokens : 0.0;
                double avgValLoss = evaluateValidation(valSamples);
                long epochDuration = System.currentTimeMillis() - epochStartTime;

                if (Double.isNaN(avgTrainLoss) || Double.isInfinite(avgTrainLoss)
                        || Double.isNaN(avgValLoss) || Double.isInfinite(avgValLoss)) {
                    System.err.printf("[EVO Trainer] NaN/Inf loss detected after epoch %d (train=%.4f, val=%.4f).%n",
                            epoch + 1, avgTrainLoss, avgValLoss);
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
                    result.setTerminationReason(TerminationReason.NAN_OR_INF_LOSS);
                    result.setModelValid(false);
                    result.setFailureDetails("NaN or Infinity loss after epoch " + (epoch + 1));
                    break;
                }

                // Parameter finiteness guard: a non-finite weight is unrecoverable and must
                // never be silently accepted.
                if (!allParametersFinite()) {
                    System.err.printf("[EVO Trainer] Non-finite parameter detected after epoch %d.%n", epoch + 1);
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
                    result.setTerminationReason(TerminationReason.PARAM_NOT_FINITE);
                    result.setModelValid(false);
                    result.setFailureDetails("Non-finite parameter detected after epoch " + (epoch + 1));
                    break;
                }

                // Shared training-controller decision (identical to the GPU adapter).
                // Best-checkpoint capture/restore is gated on a REAL validation signal: a
                // run with no validation split (avgValLoss == -1 sentinel) must not record a
                // "best-validation" checkpoint, since there is no validation criterion to
                // select a best epoch against.
                // See the streaming path: the -1.0 sentinel means "validation not measured"
                // and must be presented to the controller as NaN, not as a real loss.
                double observedValLoss = avgValLoss < 0.0 ? Double.NaN : avgValLoss;
                TrainingController.Action action = controller.observe(epoch + 1, avgTrainLoss, observedValLoss);
                if (action == TrainingController.Action.IMPROVED && avgValLoss > 0.0) {
                    captureBestCheckpoint();
                } else if (action == TrainingController.Action.RECOVER_DIVERGED && avgValLoss > 0.0) {
                    restoreBestCheckpoint();
                }

                // Per-epoch telemetry (LR, gradient norm, clipping, steps, tokens, samples).
                result.addEpochMetrics(new TrainingResult.EpochMetrics(epoch + 1, avgTrainLoss, avgValLoss,
                        optimizer.getLr(), optimizer.getLastGradNorm(), optimizer.getClippedSteps(), optStep,
                        totalProcessedTokens, trainSamples.size(), epochDuration));

                lossHistory.add(avgTrainLoss);
                if (lossHistory.size() > MAX_LOSS_HISTORY) {
                    lossHistory.remove(0);
                }
                partialEpochActive = false;
                partialEpochIndex = -1;
                partialNextBatchIndex = 0;
                partialSamplesConsumed = 0L;
                partialEpochLossSum = 0.0;
                partialEpochValidTokens = 0L;
                model.getTrainingState().setEpoch(epoch + 1);
                model.getTrainingState().setStep(optStep);
                model.getTrainingState().setLastLoss((float) avgTrainLoss);

                result.setCompletedEpochs(epoch + 1);
                result.setCompletedSteps(optStep);
                result.setLastLoss(avgTrainLoss);
                result.setValLoss(avgValLoss);
                applyValidationResult(result, valSamples, avgValLoss);

                // Explicit target-loss termination. This is intentionally evaluated
                // after a completed epoch so completedEpochs/step/checkpoint state is
                // consistent and a resumed run cannot double-count a partial epoch.
                if (earlyStoppingEnabled && avgTrainLoss <= targetLossThreshold) {
                    System.out.printf("[EVO Trainer] Target loss %.6f reached after epoch %d (train=%.6f). Stopping.%n",
                            targetLossThreshold, epoch + 1, avgTrainLoss);
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_STOPPED);
                    result.setTerminationReason(TerminationReason.EARLY_STOPPING_CRITERIA);
                    break;
                }

                // Track the best validation loss for reporting/restoration.
                if (avgValLoss > 0 && avgValLoss < bestValLoss) {
                    bestValLoss = avgValLoss;
                    bestEpoch = epoch + 1;
                }

                System.out.printf("[EVO Epoch %d/%d] Train Loss (NLL/token): %.4f | Val Loss (NLL/token): %s | Time: %s%n",
                        epoch + 1, epochs, avgTrainLoss, avgValLoss > 0 ? String.format("%.4f", avgValLoss) : "N/A", formatDuration(epochDuration));

                for (ProgressListener listener : progressListeners) {
                    listener.onEpochCompleted(epoch + 1, epochs, avgTrainLoss, avgValLoss, epochDuration);
                }

                // Controller-driven termination (overfitting / stagnation at the LR floor).
                if (action == TrainingController.Action.STOP_OVERFIT
                        || action == TrainingController.Action.STOP_STAGNATED) {
                    System.out.printf("[EVO Trainer] %s after epoch %d (best %.4f at epoch %d).%n",
                            controller.getLastReason(), epoch + 1, controller.getBestLoss(), controller.getBestEpoch());
                    result.setTerminationStatus(TrainingTerminationStatus.TRAINING_STOPPED);
                    result.setTerminationReason(TerminationReason.EARLY_STOPPING_CRITERIA);
                    break;
                }

                if (timeBudgetHours < Float.POSITIVE_INFINITY) {
                    long elapsedMs = System.currentTimeMillis() - startTime;
                    if (elapsedMs >= (long) (timeBudgetHours * 3600_000L)) {
                        System.out.printf("[EVO Trainer] Time budget %.2f h exceeded after epoch %d (elapsed %s).%n",
                                timeBudgetHours, epoch + 1, formatDuration(elapsedMs));
                        result.setTerminationStatus(TrainingTerminationStatus.TRAINING_STOPPED);
                        result.setTerminationReason(TerminationReason.TIME_BUDGET_REACHED);
                        break;
                    }
                }
            }
        } catch (Exception e) {
            System.err.printf("[EVO Trainer] Exception caught during training: %s%n", e.getMessage());
            result.setTerminationStatus(TrainingTerminationStatus.TRAINING_FAILED);
            result.setTerminationReason(TerminationReason.EXCEPTION_THROWN);
            result.setModelValid(false);
            result.setFailureDetails("Exception caught during training loop: " + e.getMessage());
        }

        result.setTrainingDurationMs(System.currentTimeMillis() - startTime);
        result.getMetadata().put("totalTokensTrained", totalProcessedTokens);
        result.getMetadata().put("tokensPerSecond", movingAvgTokPerSec);
        result.getMetadata().put("stepsPerSecond", movingAvgStepsPerSec);
        result.getMetadata().put("forwardMs", forwardNanosTotal / 1_000_000.0);
        result.getMetadata().put("backwardMs", backwardNanosTotal / 1_000_000.0);
        result.getMetadata().put("optimizerMs", optimizerNanosTotal / 1_000_000.0);
        result.getMetadata().put("optimizerSteps", optimizerStepsExecuted);
        result.getMetadata().put("skippedWindows", skippedWindows);
        System.out.printf("[EVO Trainer] Device=%s backend=%s | forward=%.1f ms backward=%.1f ms optimizer=%.1f ms (steps=%d) | %.1f tok/s%n",
                actualDevice, backendName,
                forwardNanosTotal / 1_000_000.0, backwardNanosTotal / 1_000_000.0,
                optimizerNanosTotal / 1_000_000.0, optimizerStepsExecuted, movingAvgTokPerSec);
        if (result.getTerminationStatus() == TrainingTerminationStatus.TRAINING_COMPLETED) {
            this.lastCompletedEpochs = Math.max(this.lastCompletedEpochs, result.getCompletedEpochs());
        }
        this.lastResult = result;
        // Consume the control flags of this run so a later train() invocation
        // on the same trainer instance is not immediately stopped/paused/aborted.
        clearRequestFlags();
        return result;
    }

    /**
     * Trains with controlled divergence recovery. On
     * {@link TerminationReason#DIVERGENCE_DETECTED} (and when a best-validation checkpoint
     * exists), restores the best checkpoint, halves the learning rate (never below
     * {@link #minLr}) and retries, up to {@code maxRecoveries} times. Each retry starts from
     * the restored weights with freshly initialised optimizer moments, so this is an
     * evidence-based recovery rather than an arbitrary hyperparameter change.
     */
    public TrainingResult trainWithRecovery(List<?> rawSamples, int epochs, int maxRecoveries) {
        TrainingResult result = train(rawSamples, epochs);
        int recoveries = 0;
        while (result.getTerminationReason() == TerminationReason.DIVERGENCE_DETECTED
                && recoveries < maxRecoveries
                && hasBestCheckpoint()) {
            recoveries++;
            float previousLr = this.initialLr;
            this.initialLr = Math.max(this.minLr, this.initialLr * 0.5f);
            restoreBestCheckpoint();
            System.err.printf("[EVO Trainer] Divergence recovery %d/%d: restored best checkpoint, LR %.6f -> %.6f.%n",
                    recoveries, maxRecoveries, previousLr, this.initialLr);
            result = train(rawSamples, epochs);
        }
        result.getMetadata().put("divergenceRecoveries", recoveries);
        return result;
    }

    private void clearRequestFlags() {
        this.stopRequested = false;
        this.pauseRequested = false;
        this.abortRequested = false;
    }

    /**
     * Computes the authoritative {@link TrainingWorkloadPlan} for a dataset using the EXACT
     * same validation split and batching semantics as {@link #train}. The returned plan is
     * the single source of truth for the optimizer-step count, so planned and executed steps
     * can never diverge (except for explicitly recorded skips / early termination).
     */
    public TrainingWorkloadPlan planWorkload(List<TrainingSample> samples, int epochs) {
        List<TrainingSample> dataset = new ArrayList<>(samples);
        Collections.shuffle(dataset, new Random(baseSeed));
        int valCount = (int) (dataset.size() * validationSplitRatio);
        List<TrainingSample> trainSamples = new ArrayList<>(dataset.subList(0, Math.max(1, dataset.size() - valCount)));
        List<TrainingSample> valSamples = valCount > 0
                ? new ArrayList<>(dataset.subList(dataset.size() - valCount, dataset.size()))
                : Collections.emptyList();
        return TrainingWorkloadPlanner.plan(trainSamples, valSamples, microBatchSize, accumulationSteps, epochs);
    }

    public double processMicroBatch(TrainingBatch batch, long accumulationWindowTokens) {
        double microBatchRawLoss = 0.0;

        for (int i = 0; i < batch.batchSize; i++) {
            int[] inputIds = batch.inputIds[i];
            int[] labels = batch.labels[i];
            float[] mask = batch.lossMask[i];
            float[] attMask = batch.attentionMask[i];
            int seqLen = inputIds.length;

            long fwdStart = System.nanoTime();
            Tensor logits = model.forward(inputIds, attMask);
            long fwdEnd = System.nanoTime();
            float[] logitsData = logits.getData();
            int vocabSize = (int) logits.getShape()[1];

            Tensor dLogits = SimpleTensor.dataOnly(seqLen, vocabSize);
            float[] dLogitsData = dLogits.getData();

            for (int t = 0; t < seqLen; t++) {
                if (mask[t] == 0.0f) continue;

                int offset = t * vocabSize;
                int target = labels[t];

                float maxLogit = Float.NEGATIVE_INFINITY;
                for (int v = 0; v < vocabSize; v++) maxLogit = Math.max(maxLogit, logitsData[offset + v]);

                float sumExp = 0.0f;
                for (int v = 0; v < vocabSize; v++) {
                    sumExp += (float) Math.exp(logitsData[offset + v] - maxLogit);
                }

                float logSumExp = maxLogit + (float) Math.log(sumExp);
                microBatchRawLoss += (logSumExp - logitsData[offset + target]);

                // MEAN_PER_TOKEN: each token gradient is divided by the total valid tokens
                // in the accumulation window so one optimizer step = mean-per-token gradient.
                // SUM: raw per-token gradients (loss is the plain sum over valid tokens),
                // no batch-size or window-size dependent normalization.
                float normFactor = (lossReduction == LossReduction.MEAN_PER_TOKEN)
                        ? accumulationWindowTokens
                        : 1.0f;

                for (int v = 0; v < vocabSize; v++) {
                    float prob = (float) Math.exp(logitsData[offset + v] - logSumExp);
                    float targetDist = (v == target) ? 1.0f : 0.0f;
                    dLogitsData[offset + v] = ((prob - targetDist) * mask[t]) / normFactor;
                }
            }

            long bwdStart = System.nanoTime();
            model.backward(dLogits);
            long bwdEnd = System.nanoTime();
            forwardNanosTotal += (fwdEnd - fwdStart);
            backwardNanosTotal += (bwdEnd - bwdStart);
        }
        return microBatchRawLoss;
    }

    public double evaluateValidation(List<TrainingSample> valSamples) {
        // Sentinel: a negative value means "validation was not performed / not measurable".
        // A genuine cross-entropy loss is always > 0, so -1 is unambiguous and must never
        // be confused with a measured 0.0 loss (see ValidationStatus / "Val Loss: N/A").
        if (valSamples == null || valSamples.isEmpty()) return -1.0;
        return evaluateValidation((Iterable<TrainingSample>) valSamples);
    }

    /**
     * Incremental validation (A5): evaluates the validation partition by streaming it in
     * bounded, per-sample batches and aggregating only the running loss and token count.
     * The source is re-iterated per call (each {@link Iterable#iterator()} re-opens the
     * archive), so a streaming validation source supports repeated validation passes with
     * bounded memory and without reducing coverage.
     */
    public double evaluateValidation(Iterable<TrainingSample> valSource) {
        if (valSource == null) return -1.0;
        double totalLoss = 0.0;
        long totalValidTokens = 0;
        for (TrainingSample sample : valSource) {
            if (sample == null || sample.inputIds == null || sample.inputIds.length == 0) continue;
            Tensor logits = model.forward(sample.inputIds, sample.getAttentionMaskAsFloat());
            float[] logitsData = logits.getData();
            int seqLen = sample.inputIds.length;
            int vocabSize = (int) logits.getShape()[1];

            for (int t = 0; t < seqLen; t++) {
                if (sample.lossMask == null || t >= sample.lossMask.length || !sample.lossMask[t]) continue;
                totalValidTokens++;

                int offset = t * vocabSize;
                int target = sample.labels[t];

                float maxLogit = Float.NEGATIVE_INFINITY;
                for (int v = 0; v < vocabSize; v++) maxLogit = Math.max(maxLogit, logitsData[offset + v]);

                float sumExp = 0.0f;
                for (int v = 0; v < vocabSize; v++) sumExp += (float) Math.exp(logitsData[offset + v] - maxLogit);

                float logSumExp = maxLogit + (float) Math.log(sumExp);
                totalLoss += (logSumExp - logitsData[offset + target]);
            }
        }
        return totalValidTokens > 0 ? (totalLoss / totalValidTokens) : -1.0;
    }

    /**
     * Derives the explicit {@link ValidationStatus} from a completed epoch's measured or
     * unmeasured validation loss. Never substitutes {@code 0.0} for missing validation: a
     * negative sentinel loss is mapped to INVALID and an empty split to NOT_VALIDATED.
     */
    private void applyValidationResult(TrainingResult result, List<TrainingSample> valSamples, double avgValLoss) {
        if (valSamples == null || valSamples.isEmpty()) {
            result.setValidationStatus(ValidationStatus.NOT_VALIDATED);
        } else if (Double.isNaN(avgValLoss) || Double.isInfinite(avgValLoss)) {
            result.setValidationStatus(ValidationStatus.ERROR);
        } else if (avgValLoss < 0.0) {
            result.setValidationStatus(ValidationStatus.INVALID);
        } else {
            result.setValidationStatus(ValidationStatus.PASS);
            result.setValidationSampleCount(valSamples.size());
            long tokens = 0;
            for (TrainingSample s : valSamples) {
                for (boolean m : s.lossMask) {
                    if (m) tokens++;
                }
            }
            result.setValidationTokenCount(tokens);
        }
        result.getMetadata().put("validationStatus", result.getValidationStatus().name());
        result.getMetadata().put("validationSamples", result.getValidationSampleCount());
        result.getMetadata().put("validationTokens", result.getValidationTokenCount());
    }

    /** True when every model parameter is finite (no NaN / ±Inf weights). */
    private boolean allParametersFinite() {
        for (Tensor p : model.parameters()) {
            for (float v : p.getData()) {
                if (Float.isNaN(v) || Float.isInfinite(v)) return false;
            }
        }
        return true;
    }

    private List<TrainingBatch> buildBatches(List<TrainingSample> samples, int batchSize) {
        List<TrainingBatch> batches = new ArrayList<>();
        for (int i = 0; i < samples.size(); i += batchSize) {
            int end = Math.min(i + batchSize, samples.size());
            List<TrainingSample> sub = samples.subList(i, end);
            int curBatchSize = sub.size();
            int maxLen = 0;
            for (TrainingSample s : sub) maxLen = Math.max(maxLen, s.inputIds.length);

            int[][] bInputs = new int[curBatchSize][maxLen];
            int[][] bLabels = new int[curBatchSize][maxLen];
            float[][] bMasks = new float[curBatchSize][maxLen];
            float[][] bAttMasks = new float[curBatchSize][maxLen];

            for (int r = 0; r < curBatchSize; r++) {
                TrainingSample s = sub.get(r);
                for (int c = 0; c < maxLen; c++) {
                    if (c < s.inputIds.length) {
                        bInputs[r][c] = s.inputIds[c];
                        bLabels[r][c] = s.labels[c];
                        bMasks[r][c] = s.lossMask[c] ? 1.0f : 0.0f;
                        bAttMasks[r][c] = 1.0f;
                    } else {
                        bInputs[r][c] = 0;
                        bLabels[r][c] = 0;
                        bMasks[r][c] = 0.0f;
                        bAttMasks[r][c] = 0.0f;
                    }
                }
            }
            batches.add(new TrainingBatch(bInputs, bLabels, bMasks, bAttMasks));
        }
        return batches;
    }

    private float computeScheduledLr(int step, int totalSteps, int warmupSteps) {
        if (step <= warmupSteps) return initialLr * ((float) step / warmupSteps);
        float progress = (float) (step - warmupSteps) / Math.max(1, totalSteps - warmupSteps);
        progress = Math.max(0.0f, Math.min(1.0f, progress));
        float cosineDecay = 0.5f * (1.0f + (float) Math.cos(Math.PI * progress));
        return minLr + (initialLr - minLr) * cosineDecay;
    }

    public static class ModelParameterGroups {
        public final List<Tensor> decayParameters = new ArrayList<>();
        public final List<Tensor> noDecayParameters = new ArrayList<>();

        public static ModelParameterGroups fromModel(EvoLlmModel model) {
            ModelParameterGroups groups = new ModelParameterGroups();
            for (Tensor p : model.parameters()) {
                if (p.getRank() == 1 || p.getShape().length == 1) {
                    groups.noDecayParameters.add(p);
                } else {
                    groups.decayParameters.add(p);
                }
            }
            return groups;
        }

        public void zeroGradAll() {
            decayParameters.forEach(Tensor::zeroGrad);
            noDecayParameters.forEach(Tensor::zeroGrad);
        }
    }

    public static class EmbeddedAdamW {
        private float lr;
        private final float beta1, beta2, eps, weightDecay;
        private int stepCounter = 0;
        private final Map<Tensor, float[]> m = new IdentityHashMap<>();
        private final Map<Tensor, float[]> v = new IdentityHashMap<>();
        private float lastGradNorm = 0.0f;
        private boolean lastClipped = false;
        private int clippedSteps = 0;

        public EmbeddedAdamW(float lr, float beta1, float beta2, float eps, float weightDecay) {
            this.lr = lr; this.beta1 = beta1; this.beta2 = beta2; this.eps = eps; this.weightDecay = weightDecay;
        }

        public void setLr(float lr) { this.lr = lr; }
        public float getLr() { return lr; }
        public int getStepCounter() { return stepCounter; }

        /** Live first-moment array for a parameter, or null when not initialized. */
        public float[] getMomentArray(Tensor p) { return m.get(p); }

        /** Live second-moment array for a parameter, or null when not initialized. */
        public float[] getVarianceArray(Tensor p) { return v.get(p); }

        /** Copies moments/variance arrays into flat buffers in model parameter order. */
        public void copyMomentsFlat(List<Tensor> paramList, float[] outM, float[] outV) {
            int offset = 0;
            for (Tensor p : paramList) {
                int len = p.getData().length;
                float[] mArr = m.get(p);
                float[] vArr = v.get(p);
                if (mArr != null && outM != null && offset + len <= outM.length) {
                    System.arraycopy(mArr, 0, outM, offset, len);
                }
                if (vArr != null && outV != null && offset + len <= outV.length) {
                    System.arraycopy(vArr, 0, outV, offset, len);
                }
                offset += len;
            }
        }

        public Map<String, float[]> getMVectorMap(List<Tensor> paramList, List<String> canonicalNames) {
            Map<String, float[]> res = new HashMap<>();
            for (int i = 0; i < paramList.size(); i++) {
                Tensor p = paramList.get(i);
                float[] mArr = m.get(p);
                if (mArr == null) continue;
                String canonical = canonicalNames != null && i < canonicalNames.size() ? canonicalNames.get(i) : null;
                if (canonical != null && !canonical.isEmpty()) {
                    res.put("n_" + canonical, mArr.clone());
                } else {
                    res.put("p_" + i, mArr.clone());
                }
            }
            return res;
        }

        public Map<String, float[]> getVVectorMap(List<Tensor> paramList, List<String> canonicalNames) {
            Map<String, float[]> res = new HashMap<>();
            for (int i = 0; i < paramList.size(); i++) {
                Tensor p = paramList.get(i);
                float[] vArr = v.get(p);
                if (vArr == null) continue;
                String canonical = canonicalNames != null && i < canonicalNames.size() ? canonicalNames.get(i) : null;
                if (canonical != null && !canonical.isEmpty()) {
                    res.put("n_" + canonical, vArr.clone());
                } else {
                    res.put("p_" + i, vArr.clone());
                }
            }
            return res;
        }

        public void loadState(List<Tensor> paramList, Map<String, float[]> mVectors, Map<String, float[]> vVectors, int stepCount) {
            loadState(paramList, Collections.emptyList(), mVectors, vVectors, stepCount);
        }

        public void loadState(List<Tensor> paramList, List<String> canonicalNames, Map<String, float[]> mVectors, Map<String, float[]> vVectors, int stepCount) {
            this.stepCounter = stepCount;
            this.m.clear();
            this.v.clear();
            for (int i = 0; i < paramList.size(); i++) {
                Tensor p = paramList.get(i);
                String canonical = canonicalNames != null && i < canonicalNames.size() ? canonicalNames.get(i) : null;
                String k = (canonical != null && !canonical.isEmpty()) ? "n_" + canonical : null;
                String legacyK = "p_" + i;
                String mKey = (k != null && mVectors != null && mVectors.containsKey(k)) ? k : legacyK;
                String vKey = (k != null && vVectors != null && vVectors.containsKey(k)) ? k : legacyK;
                if (mVectors != null && mVectors.containsKey(mKey)) {
                    this.m.put(p, mVectors.get(mKey).clone());
                }
                if (vVectors != null && vVectors.containsKey(vKey)) {
                    this.v.put(p, vVectors.get(vKey).clone());
                }
            }
        }

        public void step(ModelParameterGroups groups, float maxGradNorm) {
            stepCounter++;

            double sumSquareGrads = 0.0;
            sumSquareGrads += calculateGroupGradNorm(groups.decayParameters);
            sumSquareGrads += calculateGroupGradNorm(groups.noDecayParameters);

            float globalNorm = (float) Math.sqrt(sumSquareGrads);
            this.lastGradNorm = globalNorm;
            float clipScale = (maxGradNorm > 0.0f && globalNorm > maxGradNorm) ? (maxGradNorm / globalNorm) : 1.0f;
            this.lastClipped = clipScale < 1.0f;
            if (this.lastClipped) this.clippedSteps++;

            float biasCorrection1 = 1.0f - (float) Math.pow(beta1, stepCounter);
            float biasCorrection2 = 1.0f - (float) Math.pow(beta2, stepCounter);

            updateGroup(groups.decayParameters, clipScale, biasCorrection1, biasCorrection2, true);
            updateGroup(groups.noDecayParameters, clipScale, biasCorrection1, biasCorrection2, false);
        }

        /** Global gradient norm of the most recent step (pre-clipping). */
        public float getLastGradNorm() { return lastGradNorm; }

        /** True when the most recent step was clipped to maxGradNorm. */
        public boolean isLastClipped() { return lastClipped; }

        /** Cumulative number of clipped optimizer steps. */
        public int getClippedSteps() { return clippedSteps; }

        private double calculateGroupGradNorm(List<Tensor> params) {
            double sum = 0.0;
            for (Tensor p : params) {
                float[] grad = p.getGrad();
                if (grad != null) {
                    for (float g : grad) sum += g * g;
                }
            }
            return sum;
        }

        private void updateGroup(List<Tensor> params, float clipScale, float bc1, float bc2, boolean applyDecay) {
            for (Tensor p : params) {
                float[] data = p.getData();
                float[] grad = p.getGrad();
                if (data == null || grad == null) continue;

                int length = data.length;
                float[] mArr = m.computeIfAbsent(p, k -> new float[length]);
                float[] vArr = v.computeIfAbsent(p, k -> new float[length]);

                for (int i = 0; i < length; i++) {
                    float g = grad[i] * clipScale;

                    if (applyDecay && weightDecay > 0.0f) {
                        data[i] -= lr * weightDecay * data[i];
                    }

                    mArr[i] = beta1 * mArr[i] + (1.0f - beta1) * g;
                    vArr[i] = beta2 * vArr[i] + (1.0f - beta2) * g * g;

                    float mHat = mArr[i] / bc1;
                    float vHat = vArr[i] / bc2;

                    data[i] -= lr * mHat / ((float) Math.sqrt(vHat) + eps);
                }
            }
        }
    }
}
