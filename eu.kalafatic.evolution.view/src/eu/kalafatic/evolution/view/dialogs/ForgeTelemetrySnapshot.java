package eu.kalafatic.evolution.view.dialogs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.json.JSONObject;

import eu.kalafatic.evolution.controller.manager.ModelSizePreset;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.MetricSample;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.TrainingTelemetry;
import eu.kalafatic.evolution.forge.controller.service.impl.agents.ForgeTrainingEstimationAgent;
import eu.kalafatic.evolution.forge.controller.service.impl.agents.TrainingEtaEstimator;
import eu.kalafatic.evolution.forge.controller.service.impl.agents.TrainingEtaEstimator.EtaEstimate;
import eu.kalafatic.evolution.forge.controller.service.impl.agents.TrainingEtaEstimator.Sample;

/**
 * Immutable, thread-safe view of the authoritative FORGE training state for a
 * single session, plus honest derived calculations (progress, ETA, budget
 * consumption, estimation quality).
 *
 * Data policy:
 * - Every metric originates from ForgeSessionManager.TrainingTelemetry (the
 *   single authoritative telemetry source) or from the session uiState
 *   configuration. Nothing is fabricated.
 * - Unavailable metrics are represented explicitly (N/A) and never invented.
 * - ETA prefers real measured throughput (live EMA or persisted measurement
 *   history) and only falls back to a clearly-labeled ANALYTICAL PRELIMINARY
 *   estimate when no measurement exists.
 */
public final class ForgeTelemetrySnapshot {

    public enum BudgetState {
        ON_TRACK, AT_RISK, EXCEEDS_BUDGET, COMPLETED, UNKNOWN
    }

    public enum ThroughputBasis {
        MEASURED_LIVE, MEASURED_HISTORY, ANALYTICAL_PRELIMINARY, UNAVAILABLE
    }

    public static final class HistoryPoint {
        public final long timestamp;
        public final int epoch;
        public final int step;
        public final double loss;
        public final double valLoss;
        public final double tokensPerSec;
        public final double stepsPerSec;
        public final double ramMb;
        public final double cpuPct;
        public final double learningRate;

        public HistoryPoint(long timestamp, int epoch, int step, double loss, double valLoss,
                            double tokensPerSec, double stepsPerSec, double ramMb, double cpuPct, double learningRate) {
            this.timestamp = timestamp;
            this.epoch = epoch;
            this.step = step;
            this.loss = loss;
            this.valLoss = valLoss;
            this.tokensPerSec = tokensPerSec;
            this.stepsPerSec = stepsPerSec;
            this.ramMb = ramMb;
            this.cpuPct = cpuPct;
            this.learningRate = learningRate;
        }
    }

    // --- Session identity ---
    public final String sessionId;
    public final String sessionName;

    // --- Authoritative status (telemetry) ---
    public final String status;
    public final String workflowStatus;

    // --- Timing ---
    public final long startTimeMs;
    public final long durationMs;
    public final long capturedAtMs;

    // --- Epoch / step / token counters ---
    public final int currentEpoch;
    public final int totalEpochs;
    public final int currentStep;
    public final int totalSteps;
    public final int currentSample;
    public final int totalSamples;
    public final long processedTokens;
    public final long totalTokens;

    // --- Actual model architecture being trained (published by the engine; -1 = unknown) ---
    public final long modelParamCount;
    public final int modelVocabSize;
    public final int modelDModel;
    public final int modelLayers;
    public final int modelHeads;
    public final int modelMaxSeqLen;
    public final int modelEffectiveBatch;

    // --- Losses ---
    public final double currentLoss;
    public final double valLoss;
    public final double bestValLoss;
    public final double initialLoss;
    public final double learningRate;

    // --- Throughput ---
    public final double tokensPerSec;
    public final double stepsPerSec;
    public final double trainerEstimatedRemainingSeconds;

    // --- Hardware ---
    public final double ramUsedMb;
    public final double ramTotalMb;
    public final double cpuPercent;
    public final String gpuStatus;

    // --- Diagnostic ---
    public final String lastEventMessage;
    public final List<String> logTail;

    // --- Timestamped history (copied; never shared with live telemetry) ---
    public final List<HistoryPoint> history;

    // --- Configured values (session uiState) ---
    public final String configuredModelSize;
    public final int configuredEpochs;
    public final double configuredDesiredLoss;
    public final double configuredTimeBudgetHours;
    public final boolean configuredEarlyStopping;

    // --- Historical (persisted config) loss series, only used when no
    // telemetry history exists yet; labeled as such in the UI ---
    public final double[] legacyLossHistory;

    // --- Total checked dataset bytes used for the preliminary estimate. Kept
    // on the snapshot so a live configuration overlay can recompute the
    // preliminary estimate without re-scanning the dataset paths. ---
    public final long totalDatasetBytes;

    // --- Derived (honest) values ---
    public final double overallProgress;      // 0..1, or -1 when unavailable
    public final double epochProgress;        // 0..1 within current epoch (step-based), or -1
    public final double elapsedSeconds;
    public final double effectiveTokensPerSec; // resolved throughput, or -1
    public final ThroughputBasis throughputBasis;
    public final double estimatedRemainingSeconds; // resolved ETA, or -1 (always -1 for terminal)
    public final double etaConfidence;          // 0..1
    public final String etaBasis;               // human-readable ETA basis
    public final double initialEstimateSeconds; // preliminary total estimate, or -1
    public final double estimatedTotalSeconds;  // terminal-aware total: elapsed for terminal, else elapsed+remaining
    public final double budgetConsumption;      // estTotal/budget, or -1
    public final BudgetState budgetState;
    public final boolean isTrainingActive;

    private ForgeTelemetrySnapshot(Builder b) {
        this.sessionId = b.sessionId;
        this.sessionName = b.sessionName;
        this.status = b.status;
        this.workflowStatus = b.workflowStatus;
        this.startTimeMs = b.startTimeMs;
        this.durationMs = b.durationMs;
        this.capturedAtMs = b.capturedAtMs;
        this.currentEpoch = b.currentEpoch;
        this.totalEpochs = b.totalEpochs;
        this.currentStep = b.currentStep;
        this.totalSteps = b.totalSteps;
        this.currentSample = b.currentSample;
        this.totalSamples = b.totalSamples;
        this.processedTokens = b.processedTokens;
        this.totalTokens = b.totalTokens;
        this.modelParamCount = b.modelParamCount;
        this.modelVocabSize = b.modelVocabSize;
        this.modelDModel = b.modelDModel;
        this.modelLayers = b.modelLayers;
        this.modelHeads = b.modelHeads;
        this.modelMaxSeqLen = b.modelMaxSeqLen;
        this.modelEffectiveBatch = b.modelEffectiveBatch;
        this.currentLoss = b.currentLoss;
        this.valLoss = b.valLoss;
        this.bestValLoss = b.bestValLoss;
        this.initialLoss = b.initialLoss;
        this.learningRate = b.learningRate;
        this.tokensPerSec = b.tokensPerSec;
        this.stepsPerSec = b.stepsPerSec;
        this.trainerEstimatedRemainingSeconds = b.trainerEstimatedRemainingSeconds;
        this.ramUsedMb = b.ramUsedMb;
        this.ramTotalMb = b.ramTotalMb;
        this.cpuPercent = b.cpuPercent;
        this.gpuStatus = b.gpuStatus;
        this.lastEventMessage = b.lastEventMessage;
        this.logTail = b.logTail;
        this.history = b.history;
        this.configuredModelSize = b.configuredModelSize;
        this.configuredEpochs = b.configuredEpochs;
        this.configuredDesiredLoss = b.configuredDesiredLoss;
        this.configuredTimeBudgetHours = b.configuredTimeBudgetHours;
        this.configuredEarlyStopping = b.configuredEarlyStopping;
        this.legacyLossHistory = b.legacyLossHistory;
        this.totalDatasetBytes = b.totalDatasetBytes;

        // --- Derived values ---
        this.elapsedSeconds = computeElapsedSeconds(b);

        double overall = -1.0;
        if (b.totalSteps > 0) {
            overall = Math.min(1.0, Math.max(0.0, (double) b.currentStep / (double) b.totalSteps));
        } else if (b.totalTokens > 0) {
            overall = Math.min(1.0, Math.max(0.0, (double) b.processedTokens / (double) b.totalTokens));
        } else if (isTerminal(b.status)) {
            overall = 1.0;
        }
        this.overallProgress = overall;

        double epProgress = -1.0;
        if (b.totalEpochs > 0 && b.totalSteps > 0) {
            int stepsPerEpoch = Math.max(1, b.totalSteps / Math.max(1, b.totalEpochs));
            int stepInEpoch = b.currentStep % stepsPerEpoch;
            epProgress = Math.min(1.0, Math.max(0.0, (double) stepInEpoch / stepsPerEpoch));
        } else if (b.totalEpochs > 0 && b.currentEpoch >= b.totalEpochs) {
            epProgress = 1.0;
        }
        this.epochProgress = epProgress;

        this.isTrainingActive = "RUNNING".equals(b.status) || "TRAINING".equals(b.status);

        // --- ETA resolution: measured from timestamped history ---
        EtaEstimate measuredEta = computeMeasuredEta(b);

        // --- Throughput resolution: live > measured history samples > recorded history > analytical ---
        double effTps;
        ThroughputBasis basis;
        double historyTps = lastHistoryTokensPerSec(b.history);
        if (isTrainingActive && b.tokensPerSec > 0.0 && Double.isFinite(b.tokensPerSec)) {
            effTps = b.tokensPerSec;
            basis = ThroughputBasis.MEASURED_LIVE;
        } else if (isTrainingActive && measuredEta != null && measuredEta.effectiveTokensPerSec > 0.0) {
            effTps = measuredEta.effectiveTokensPerSec;
            basis = ThroughputBasis.MEASURED_LIVE;
        } else if (historyTps > 0.0) {
            effTps = historyTps;
            basis = isTrainingActive ? ThroughputBasis.MEASURED_LIVE : ThroughputBasis.MEASURED_HISTORY;
        } else {
            double measured = ForgeTrainingEstimationAgent.getInstance().getMeasuredTokensPerSecond(b.configuredModelSize);
            if (measured > 0.0) {
                effTps = measured;
                basis = ThroughputBasis.MEASURED_HISTORY;
            } else {
                effTps = analyticalTokensPerSec(b.configuredModelSize);
                basis = effTps > 0.0 ? ThroughputBasis.ANALYTICAL_PRELIMINARY : ThroughputBasis.UNAVAILABLE;
            }
        }
        this.effectiveTokensPerSec = effTps;
        this.throughputBasis = basis;

        double resolvedEta;
        double confidence;
        String etaBasis;
        if (measuredEta != null && measuredEta.isAvailable()) {
            resolvedEta = measuredEta.remainingSeconds;
            confidence = measuredEta.confidence;
            etaBasis = measuredEta.basis;
        } else if (basis == ThroughputBasis.MEASURED_HISTORY || basis == ThroughputBasis.MEASURED_LIVE) {
            long remainingTokens = Math.max(0, b.totalTokens - b.processedTokens);
            if (b.totalTokens > 0 && remainingTokens > 0 && effTps > 0.0) {
                resolvedEta = remainingTokens / effTps;
                etaBasis = "measured-throughput";
            } else if (b.totalTokens > 0 && remainingTokens == 0) {
                resolvedEta = 0.0;
                etaBasis = "no-remaining-work";
            } else {
                resolvedEta = -1.0;
                etaBasis = "no-progress-yet";
            }
            confidence = ForgeTrainingEstimationAgent.getInstance().getThroughputConfidence(b.configuredModelSize);
        } else {
            resolvedEta = -1.0;
            confidence = 0.0;
            etaBasis = "no-measurements";
        }
        this.estimatedRemainingSeconds = isTerminal(b.status) ? -1.0 : resolvedEta;
        this.etaConfidence = confidence;
        this.etaBasis = etaBasis;

        // --- Initial (preliminary) total estimate ---
        this.initialEstimateSeconds = computeInitialEstimateSeconds(b, effTps);

        // --- Terminal-aware total duration: a completed/cancelled/failed run has no
        // remaining time and its total is its actual elapsed duration, never a stale
        // projected estimate. ---
        this.estimatedTotalSeconds = estimateTotalSeconds(this.elapsedSeconds, this.estimatedRemainingSeconds,
                this.initialEstimateSeconds, b.status);

        // --- Budget consumption ---
        double consumption = -1.0;
        BudgetState budgetState = BudgetState.UNKNOWN;
        double budgetSec = b.configuredTimeBudgetHours > 0 ? b.configuredTimeBudgetHours * 3600.0 : -1.0;
        double estTotal = this.estimatedTotalSeconds;
        if (budgetSec > 0.0 && estTotal > 0.0) {
            consumption = estTotal / budgetSec;
            if (isTerminal(b.status)) {
                budgetState = BudgetState.COMPLETED;
            } else if (consumption <= 1.0) {
                budgetState = BudgetState.ON_TRACK;
            } else if (consumption <= 1.15) {
                budgetState = BudgetState.AT_RISK;
            } else {
                budgetState = BudgetState.EXCEEDS_BUDGET;
            }
        } else if (isTerminal(b.status)) {
            budgetState = BudgetState.COMPLETED;
        }
        this.budgetConsumption = consumption;
        this.budgetState = budgetState;
    }

    private static double estimateTotalSeconds(double elapsed, double remaining, double initialEstimate, String status) {
        if (isTerminal(status)) return elapsed;
        if (remaining >= 0.0) return elapsed + remaining;
        if (initialEstimate > 0.0) return Math.max(elapsed, initialEstimate);
        return -1.0;
    }

    private static double computeElapsedSeconds(Builder b) {
        if (b.startTimeMs > 0) {
            long end = b.durationMs > 0 ? b.startTimeMs + b.durationMs : b.capturedAtMs;
            return Math.max(0.0, (end - b.startTimeMs) / 1000.0);
        }
        return 0.0;
    }

    private static boolean isTerminal(String status) {
        if (status == null) return false;
        String s = status.toUpperCase();
        return "COMPLETED".equals(s) || "STOPPED".equals(s) || "FAILED".equals(s)
                || "ABORTED".equals(s) || "CANCELLED".equals(s) || "INTERRUPTED".equals(s);
    }

    private static EtaEstimate computeMeasuredEta(Builder b) {
        if (b.history == null || b.history.isEmpty()) return null;
        // Token counts per sample are not stored in history; derive monotonic
        // token positions from step progress for the token-based ETA path.
        List<Sample> samples = new ArrayList<>();
        long prevTokens = 0;
        for (HistoryPoint p : b.history) {
            long tokens;
            if (b.totalTokens > 0 && b.totalSteps > 0) {
                tokens = (long) ((double) p.step / b.totalSteps * b.totalTokens);
            } else {
                tokens = prevTokens;
            }
            tokens = Math.max(tokens, prevTokens);
            prevTokens = tokens;
            samples.add(new Sample(p.timestamp, tokens, p.step, b.totalTokens, b.totalSteps));
        }
        return TrainingEtaEstimator.compute(samples, b.processedTokens, b.currentStep, b.totalTokens, b.totalSteps, b.capturedAtMs);
    }

    private static double lastHistoryTokensPerSec(List<HistoryPoint> history) {
        if (history == null) return -1.0;
        for (int i = history.size() - 1; i >= 0; i--) {
            HistoryPoint p = history.get(i);
            if (p != null && p.tokensPerSec > 0.0 && Double.isFinite(p.tokensPerSec)) {
                return p.tokensPerSec;
            }
        }
        return -1.0;
    }

    private static double analyticalTokensPerSec(String modelSize) {
        return ForgeTrainingEstimationAgent.getInstance().getBaselineTokensPerSecond(resolveParamCount(modelSize));
    }

    /** Authoritative parameter count: ModelSizePreset (architecture-derived, exact). */
    public static double resolveParamCount(String modelSize) {
        if (modelSize != null && !modelSize.trim().isEmpty()) {
            for (ModelSizePreset.Size size : ModelSizePreset.Size.values()) {
                if (size == ModelSizePreset.Size.CUSTOM) continue;
                if (size.name().equalsIgnoreCase(modelSize) || size.getDisplayName().equalsIgnoreCase(modelSize)) {
                    // Use the exact architecture parameter count (the preset's getParameterCount()
                    // returns whole millions for display, truncating e.g. 48.923M -> 48M).
                    return size.toArchitecture().getParameterCount();
                }
            }
        }
        return ForgeTrainingEstimationAgent.getInstance().getModelParameterCount(modelSize);
    }

    private static double computeInitialEstimateSeconds(Builder b, double effectiveTokensPerSec) {
        if (b.configuredEpochs <= 0 || !(effectiveTokensPerSec > 0.0) || !Double.isFinite(effectiveTokensPerSec)) {
            return -1.0;
        }
        long plannedTokens;
        if (b.totalTokens > 0) {
            plannedTokens = b.totalTokens;
        } else if (b.totalDatasetBytes > 0) {
            long datasetTokens = Math.max(1L, b.totalDatasetBytes / 4L);
            plannedTokens = datasetTokens * (long) Math.max(1, b.configuredEpochs);
        } else {
            return -1.0;
        }
        double seconds = plannedTokens / effectiveTokensPerSec;
        return (Double.isFinite(seconds) && seconds > 0.0) ? seconds : -1.0;
    }

    /** Total checked dataset bytes used for the preliminary estimate. */
    public static final class Builder {
        public String sessionId = "";
        public String sessionName = "";
        public String status = "UNKNOWN";
        public String workflowStatus = "";
        public long startTimeMs = 0;
        public long durationMs = 0;
        public long capturedAtMs = System.currentTimeMillis();
        public int currentEpoch = 0;
        public int totalEpochs = 0;
        public int currentStep = 0;
        public int totalSteps = 0;
        public int currentSample = 0;
        public int totalSamples = 0;
        public long processedTokens = 0;
        public long totalTokens = 0;
        public long modelParamCount = -1L;
        public int modelVocabSize = -1;
        public int modelDModel = -1;
        public int modelLayers = -1;
        public int modelHeads = -1;
        public int modelMaxSeqLen = -1;
        public int modelEffectiveBatch = -1;
        public double currentLoss = 0.0;
        public double valLoss = 0.0;
        public double bestValLoss = Double.MAX_VALUE;
        public double initialLoss = -1.0;
        public double learningRate = -1.0;
        public double tokensPerSec = 0.0;
        public double stepsPerSec = 0.0;
        public double trainerEstimatedRemainingSeconds = 0.0;
        public double ramUsedMb = 0.0;
        public double ramTotalMb = 0.0;
        public double cpuPercent = 0.0;
        public String gpuStatus = "N/A (CPU Mode)";
        public String lastEventMessage = "";
        public List<String> logTail = Collections.emptyList();
        public List<HistoryPoint> history = new ArrayList<>();
        public String configuredModelSize = "SMALL";
        public int configuredEpochs = 4;
        public double configuredDesiredLoss = 1.0;
        public double configuredTimeBudgetHours = -1.0;
        public boolean configuredEarlyStopping = false;
        public double[] legacyLossHistory = null;
        public long totalDatasetBytes = 0;

        public Builder() {
        }

        /**
         * Copies every field from an existing snapshot so callers can rebuild a
         * snapshot with one or more values overridden (e.g. the live dialog
         * configuration). Derived values (progress, ETA, budget) are recomputed
         * by {@link #build()} from the copied inputs, never blindly retained.
         */
        public Builder(ForgeTelemetrySnapshot s) {
            this.sessionId = s.sessionId;
            this.sessionName = s.sessionName;
            this.status = s.status;
            this.workflowStatus = s.workflowStatus;
            this.startTimeMs = s.startTimeMs;
            this.durationMs = s.durationMs;
            this.capturedAtMs = s.capturedAtMs;
            this.currentEpoch = s.currentEpoch;
            this.totalEpochs = s.totalEpochs;
            this.currentStep = s.currentStep;
            this.totalSteps = s.totalSteps;
            this.currentSample = s.currentSample;
            this.totalSamples = s.totalSamples;
            this.processedTokens = s.processedTokens;
            this.totalTokens = s.totalTokens;
            this.modelParamCount = s.modelParamCount;
            this.modelVocabSize = s.modelVocabSize;
            this.modelDModel = s.modelDModel;
            this.modelLayers = s.modelLayers;
            this.modelHeads = s.modelHeads;
            this.modelMaxSeqLen = s.modelMaxSeqLen;
            this.modelEffectiveBatch = s.modelEffectiveBatch;
            this.currentLoss = s.currentLoss;
            this.valLoss = s.valLoss;
            this.bestValLoss = s.bestValLoss;
            this.initialLoss = s.initialLoss;
            this.learningRate = s.learningRate;
            this.tokensPerSec = s.tokensPerSec;
            this.stepsPerSec = s.stepsPerSec;
            this.trainerEstimatedRemainingSeconds = s.trainerEstimatedRemainingSeconds;
            this.ramUsedMb = s.ramUsedMb;
            this.ramTotalMb = s.ramTotalMb;
            this.cpuPercent = s.cpuPercent;
            this.gpuStatus = s.gpuStatus;
            this.lastEventMessage = s.lastEventMessage;
            this.logTail = s.logTail != null ? new ArrayList<>(s.logTail) : Collections.emptyList();
            this.history = s.history != null ? new ArrayList<>(s.history) : new ArrayList<>();
            this.configuredModelSize = s.configuredModelSize;
            this.configuredEpochs = s.configuredEpochs;
            this.configuredDesiredLoss = s.configuredDesiredLoss;
            this.configuredTimeBudgetHours = s.configuredTimeBudgetHours;
            this.configuredEarlyStopping = s.configuredEarlyStopping;
            this.legacyLossHistory = s.legacyLossHistory;
            this.totalDatasetBytes = s.totalDatasetBytes;
        }

        public ForgeTelemetrySnapshot build() {
            if (bestValLoss == Double.MAX_VALUE) bestValLoss = 0.0;
            if (initialLoss < 0.0 && !history.isEmpty()) {
                initialLoss = history.get(0).loss;
            }
            return new ForgeTelemetrySnapshot(this);
        }
    }

    /**
     * Captures the authoritative state for the given session from
     * ForgeSessionManager. Never throws; unavailable state degrades to an
     * honest UNKNOWN snapshot.
     */
    public static ForgeTelemetrySnapshot capture(ForgeSessionManager mgr, String sessionId,
                                                 double[] legacyLossHistory, long totalDatasetBytes) {
        Builder b = new Builder();
        b.legacyLossHistory = legacyLossHistory;
        b.totalDatasetBytes = totalDatasetBytes;
        if (mgr == null) return b.build();

        try {
            String resolvedId = sessionId;
            if (resolvedId == null || resolvedId.trim().isEmpty()) {
                resolvedId = mgr.getActiveTrainingSessionId();
            }
            b.sessionId = resolvedId != null ? resolvedId : "";

            JSONObject uiState = (resolvedId != null && !resolvedId.isEmpty()) ? mgr.getUiState(resolvedId) : new JSONObject();
            b.configuredModelSize = uiState.optString("modelSize", "SMALL");
            b.configuredEpochs = uiState.optInt("epochs", 4);
            b.configuredDesiredLoss = uiState.optDouble("desiredLossThreshold", 1.0);
            b.configuredTimeBudgetHours = uiState.optDouble("timeBudgetHours", -1.0);
            b.configuredEarlyStopping = uiState.optBoolean("earlyStoppingEnabled", false);
            b.workflowStatus = uiState.optString("forge.workflow.status", "");

            if (resolvedId != null && !resolvedId.isEmpty()) {
                TrainingTelemetry t = mgr.getTelemetry(resolvedId);
                if (t != null) {
                    b.status = t.status != null ? t.status : "UNKNOWN";
                    b.startTimeMs = t.startTimeMs;
                    b.durationMs = t.durationMs;
                    b.currentEpoch = t.currentEpoch;
                    b.totalEpochs = t.totalEpochs;
                    b.currentStep = t.currentStep;
                    b.totalSteps = t.totalSteps;
                    b.currentSample = t.currentSample;
                    b.totalSamples = t.totalSamples;
                    b.processedTokens = t.processedTokens;
                    b.totalTokens = t.totalTokens;
                    b.currentLoss = t.currentLoss;
                    b.valLoss = t.valLoss;
                    b.bestValLoss = t.bestValLoss == Double.MAX_VALUE ? 0.0 : t.bestValLoss;
                    b.learningRate = t.learningRate;
                    b.tokensPerSec = t.tokensPerSec;
                    b.stepsPerSec = t.stepsPerSec;
                    b.modelParamCount = t.modelParamCount;
                    b.modelVocabSize = t.modelVocabSize;
                    b.modelDModel = t.modelDModel;
                    b.modelLayers = t.modelLayers;
                    b.modelHeads = t.modelHeads;
                    b.modelMaxSeqLen = t.modelMaxSeqLen;
                    b.modelEffectiveBatch = t.modelEffectiveBatch;
                    b.trainerEstimatedRemainingSeconds = t.estimatedRemainingSeconds;
                    b.ramUsedMb = t.ramUsedMb;
                    b.ramTotalMb = t.ramTotalMb;
                    b.cpuPercent = t.cpuPercent;
                    b.gpuStatus = t.gpuStatus != null ? t.gpuStatus : "N/A (CPU Mode)";
                    b.lastEventMessage = t.lastEventMessage != null ? t.lastEventMessage : "";

                    List<HistoryPoint> hist = new ArrayList<>();
                    synchronized (t.history) {
                        for (MetricSample s : t.history) {
                            hist.add(new HistoryPoint(s.timestamp, s.epoch, s.step, s.loss, s.valLoss,
                                    s.tokensPerSec, s.stepsPerSec, s.ramMb, s.cpuPct, s.learningRate));
                        }
                    }
                    b.history = hist;

                    List<String> logs = new ArrayList<>();
                    synchronized (t.logStream) {
                        int start = Math.max(0, t.logStream.size() - 12);
                        for (int i = start; i < t.logStream.size(); i++) {
                            logs.add(t.logStream.get(i).level + " " + t.logStream.get(i).message);
                        }
                    }
                    b.logTail = logs;

                    eu.kalafatic.evolution.model.orchestration.ForgeSession s = mgr.findSessionById(resolvedId);
                    if (s == null) s = mgr.findSession(resolvedId);
                    if (s != null) b.sessionName = s.getName() != null ? s.getName() : "";
                }
            }
        } catch (Exception ignored) {
            // Telemetry unavailable: keep the honest UNKNOWN snapshot.
        }
        return b.build();
    }

    /**
     * Captures the authoritative telemetry state for the given session and then
     * overlays the live working-copy configuration (model size, epochs, desired
     * loss, time budget, early stopping). This is the single entry point used by
     * the Forge Settings dialog so its diagrams always reflect the values the
     * user is currently editing — before they are committed to the session on OK.
     *
     * The telemetry (status, counters, history) still comes exclusively from
     * ForgeSessionManager; only the configured values are overlaid, and all
     * derived values (preliminary estimate, budget, throughput basis) are
     * recomputed from the overlaid configuration.
     */
    public static ForgeTelemetrySnapshot capture(ForgeSessionManager mgr, String sessionId,
                                                 double[] legacyLossHistory, long totalDatasetBytes,
                                                 String configuredModelSize, int configuredEpochs,
                                                 double configuredDesiredLoss,
                                                 double configuredTimeBudgetHours,
                                                 boolean configuredEarlyStopping) {
        ForgeTelemetrySnapshot base = capture(mgr, sessionId, legacyLossHistory, totalDatasetBytes);
        Builder b = new Builder(base);
        if (configuredModelSize != null && !configuredModelSize.trim().isEmpty()) {
            b.configuredModelSize = configuredModelSize;
        }
        if (configuredEpochs > 0) {
            b.configuredEpochs = configuredEpochs;
        }
        if (configuredDesiredLoss > 0.0) {
            b.configuredDesiredLoss = configuredDesiredLoss;
        }
        if (configuredTimeBudgetHours > 0.0) {
            b.configuredTimeBudgetHours = configuredTimeBudgetHours;
        }
        b.configuredEarlyStopping = configuredEarlyStopping;
        return b.build();
    }

    /** Captures using the dialog's configured values (config-only mode). */
    public static ForgeTelemetrySnapshot configOnly(String modelSize, int epochs, double desiredLoss,
                                                    double timeBudgetHours, boolean earlyStopping,
                                                    double[] legacyLossHistory, long totalDatasetBytes) {
        Builder b = new Builder();
        b.status = "IDLE";
        b.configuredModelSize = modelSize != null ? modelSize : "SMALL";
        b.configuredEpochs = Math.max(1, epochs);
        b.configuredDesiredLoss = desiredLoss > 0 ? desiredLoss : 1.0;
        b.configuredTimeBudgetHours = timeBudgetHours;
        b.configuredEarlyStopping = earlyStopping;
        b.legacyLossHistory = legacyLossHistory;
        b.totalDatasetBytes = totalDatasetBytes;
        return b.build();
    }

    /** Stable fingerprint used to avoid re-rendering unchanged state. */
    public String fingerprint() {
        int histSize = history.size();
        long lastTs = history.isEmpty() ? 0 : history.get(history.size() - 1).timestamp;
        return status + "|" + workflowStatus + "|" + currentEpoch + "|" + totalEpochs + "|" + currentStep + "|"
                + totalSteps + "|" + processedTokens + "|" + totalTokens + "|" + String.format("%.4f", currentLoss)
                + "|" + String.format("%.4f", valLoss) + "|" + String.format("%.2f", learningRate)
                + "|" + histSize + "|" + lastTs + "|" + String.format("%.1f", cpuPercent)
                + "|" + String.format("%.0f", ramUsedMb) + "|" + configuredModelSize + "|" + configuredEpochs
                + "|" + String.format("%.3f", configuredDesiredLoss) + "|" + String.format("%.1f", configuredTimeBudgetHours)
                + "|" + modelParamCount + "|" + modelEffectiveBatch + "|" + modelDModel + "|" + modelLayers
                + "|" + String.format("%.1f", effectiveTokensPerSec);
    }
}
