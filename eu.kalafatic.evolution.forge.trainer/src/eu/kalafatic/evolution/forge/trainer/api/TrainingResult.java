package eu.kalafatic.evolution.forge.trainer.api;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class TrainingResult {

    private TrainingTerminationStatus terminationStatus = TrainingTerminationStatus.TRAINING_COMPLETED;
    private TerminationReason terminationReason = TerminationReason.PLANNED_COMPLETION;
    private int plannedEpochs;
    private int completedEpochs;
    private int plannedSteps;
    private int completedSteps;
    private long trainingDurationMs;
    private double lastLoss;
    private double valLoss;
    private ValidationStatus validationStatus = ValidationStatus.NOT_VALIDATED;
    private int validationSampleCount;
    private long validationTokenCount;
    private boolean modelValid = true;
    private String failureDetails = "";
    private final Map<String, Object> metadata = new HashMap<>();
    private final List<EpochMetrics> epochMetrics = new ArrayList<>();

    public TrainingResult() {}

    public TrainingResult(TrainingTerminationStatus terminationStatus, TerminationReason terminationReason) {
        this.terminationStatus = terminationStatus;
        this.terminationReason = terminationReason;
    }

    public TrainingTerminationStatus getTerminationStatus() { return terminationStatus; }
    public void setTerminationStatus(TrainingTerminationStatus terminationStatus) { this.terminationStatus = terminationStatus; }

    public TerminationReason getTerminationReason() { return terminationReason; }
    public void setTerminationReason(TerminationReason terminationReason) { this.terminationReason = terminationReason; }

    public int getPlannedEpochs() { return plannedEpochs; }
    public void setPlannedEpochs(int plannedEpochs) { this.plannedEpochs = plannedEpochs; }

    public int getCompletedEpochs() { return completedEpochs; }
    public void setCompletedEpochs(int completedEpochs) { this.completedEpochs = completedEpochs; }

    public int getPlannedSteps() { return plannedSteps; }
    public void setPlannedSteps(int plannedSteps) { this.plannedSteps = plannedSteps; }

    public int getCompletedSteps() { return completedSteps; }
    public void setCompletedSteps(int completedSteps) { this.completedSteps = completedSteps; }

    public long getTrainingDurationMs() { return trainingDurationMs; }
    public void setTrainingDurationMs(long trainingDurationMs) { this.trainingDurationMs = trainingDurationMs; }

    public double getLastLoss() { return lastLoss; }
    public void setLastLoss(double lastLoss) { this.lastLoss = lastLoss; }

    public double getValLoss() { return valLoss; }
    public void setValLoss(double valLoss) { this.valLoss = valLoss; }

    public ValidationStatus getValidationStatus() { return validationStatus; }
    public void setValidationStatus(ValidationStatus validationStatus) { this.validationStatus = validationStatus; }

    public int getValidationSampleCount() { return validationSampleCount; }
    public void setValidationSampleCount(int validationSampleCount) { this.validationSampleCount = validationSampleCount; }

    public long getValidationTokenCount() { return validationTokenCount; }
    public void setValidationTokenCount(long validationTokenCount) { this.validationTokenCount = validationTokenCount; }

    /** True when validation actually ran and produced a measurable result (status PASS). */
    public boolean isValidationMeasured() { return validationStatus == ValidationStatus.PASS; }

    /** Per-epoch telemetry recorded by the trainer (loss, LR, gradient norm, clipping, steps, tokens). */
    public List<EpochMetrics> getEpochMetrics() { return epochMetrics; }

    public void addEpochMetrics(EpochMetrics metrics) { epochMetrics.add(metrics); }

    /**
     * Immutable per-epoch training telemetry. Persisted so that a diverged, resumed or
     * exported run can be inspected after the fact (LR, gradient norm and clipping are the
     * primary divergence signals).
     */
    public static class EpochMetrics {
        public final int epoch;
        public final double trainLoss;
        public final double valLoss;      // negative sentinel when validation was not measured
        public final float learningRate;
        public final float gradNorm;
        public final int clippedSteps;
        public final int optimizerSteps;
        public final long processedTokens;
        public final int processedSamples;
        public final long durationMs;

        public EpochMetrics(int epoch, double trainLoss, double valLoss, float learningRate, float gradNorm,
                            int clippedSteps, int optimizerSteps, long processedTokens, int processedSamples,
                            long durationMs) {
            this.epoch = epoch;
            this.trainLoss = trainLoss;
            this.valLoss = valLoss;
            this.learningRate = learningRate;
            this.gradNorm = gradNorm;
            this.clippedSteps = clippedSteps;
            this.optimizerSteps = optimizerSteps;
            this.processedTokens = processedTokens;
            this.processedSamples = processedSamples;
            this.durationMs = durationMs;
        }
    }

    public boolean isModelValid() { return modelValid; }
    public void setModelValid(boolean modelValid) { this.modelValid = modelValid; }

    public String getFailureDetails() { return failureDetails; }
    public void setFailureDetails(String failureDetails) { this.failureDetails = failureDetails; }

    public Map<String, Object> getMetadata() { return metadata; }

    public boolean isCompletedNormally() {
        return terminationStatus == TrainingTerminationStatus.TRAINING_COMPLETED;
    }

    public boolean isStoppedEarly() {
        return terminationStatus == TrainingTerminationStatus.TRAINING_STOPPED
            || terminationStatus == TrainingTerminationStatus.TRAINING_CANCELLED;
    }

    public boolean isFailed() {
        return terminationStatus == TrainingTerminationStatus.TRAINING_FAILED
            || terminationStatus == TrainingTerminationStatus.TRAINING_ABORTED;
    }

    @Override
    public String toString() {
        return String.format("TrainingResult{status=%s, reason=%s, epochs=%d/%d, steps=%d/%d, loss=%.4f, valid=%b}",
                terminationStatus, terminationReason, completedEpochs, plannedEpochs, completedSteps, plannedSteps, lastLoss, modelValid);
    }
}
