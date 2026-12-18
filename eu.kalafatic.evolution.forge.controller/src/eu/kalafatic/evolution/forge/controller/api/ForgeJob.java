package eu.kalafatic.evolution.forge.controller.api;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ForgeJob {

    public enum JobState {
        CREATED,
        ANALYZING,
        PREPARING,
        READY_TO_TRAIN,
        TRAINING,
        EVALUATING,
        OPTIMIZING,
        FINALIZING,
        VALIDATING,
        COMPLETED,
        STOPPED,
        PAUSED,
        ABORTED,
        FAILED,
        CANCELLED
    }

    public enum ModelObjective {
        AUTO,
        GENERAL,
        CODING,
        REASONING,
        CHAT,
        KNOWLEDGE,
        DOMAIN_SPECIALIST,
        EVO_DEVELOPER_ASSISTANT
    }

    public static class SourceProfile {
        private String sourcePath;
        private String sourceType; // HF, LOCAL_DIR, FILE, EVODATA, EVO_MODEL
        private long sampleCount;
        private long estimatedTokens;
        private double qualityScore;
        private String language = "EN";
        private double knowledgeRatio;
        private double codeRatio;
        private double instructionRatio;
        private double chatRatio;

        public SourceProfile() {}

        public SourceProfile(String sourcePath, String sourceType) {
            this.sourcePath = sourcePath;
            this.sourceType = sourceType;
        }

        public String getSourcePath() { return sourcePath; }
        public void setSourcePath(String sourcePath) { this.sourcePath = sourcePath; }

        public String getSourceType() { return sourceType; }
        public void setSourceType(String sourceType) { this.sourceType = sourceType; }

        public long getSampleCount() { return sampleCount; }
        public void setSampleCount(long sampleCount) { this.sampleCount = sampleCount; }

        public long getEstimatedTokens() { return estimatedTokens; }
        public void setEstimatedTokens(long estimatedTokens) { this.estimatedTokens = estimatedTokens; }

        public double getQualityScore() { return qualityScore; }
        public void setQualityScore(double qualityScore) { this.qualityScore = qualityScore; }

        public String getLanguage() { return language; }
        public void setLanguage(String language) { this.language = language; }

        public double getKnowledgeRatio() { return knowledgeRatio; }
        public void setKnowledgeRatio(double knowledgeRatio) { this.knowledgeRatio = knowledgeRatio; }

        public double getCodeRatio() { return codeRatio; }
        public void setCodeRatio(double codeRatio) { this.codeRatio = codeRatio; }

        public double getInstructionRatio() { return instructionRatio; }
        public void setInstructionRatio(double instructionRatio) { this.instructionRatio = instructionRatio; }

        public double getChatRatio() { return chatRatio; }
        public void setChatRatio(double chatRatio) { this.chatRatio = chatRatio; }
    }

    public static class CompositionStrategy {
        private Map<String, Double> sourceWeights = new HashMap<>();
        private long tokenBudget = 500_000_000L; // Default target token budget
        private double qualityThreshold = 0.5;
        private double knowledgePercent = 0.40;
        private double codePercent = 0.25;
        private double instructionPercent = 0.20;
        private double chatPercent = 0.15;

        public Map<String, Double> getSourceWeights() { return sourceWeights; }
        public void setSourceWeights(Map<String, Double> sourceWeights) { this.sourceWeights = sourceWeights; }

        public long getTokenBudget() { return tokenBudget; }
        public void setTokenBudget(long tokenBudget) { this.tokenBudget = tokenBudget; }

        public double getQualityThreshold() { return qualityThreshold; }
        public void setQualityThreshold(double qualityThreshold) { this.qualityThreshold = qualityThreshold; }

        public double getKnowledgePercent() { return knowledgePercent; }
        public void setKnowledgePercent(double knowledgePercent) { this.knowledgePercent = knowledgePercent; }

        public double getCodePercent() { return codePercent; }
        public void setCodePercent(double codePercent) { this.codePercent = codePercent; }

        public double getInstructionPercent() { return instructionPercent; }
        public void setInstructionPercent(double instructionPercent) { this.instructionPercent = instructionPercent; }

        public double getChatPercent() { return chatPercent; }
        public void setChatPercent(double chatPercent) { this.chatPercent = chatPercent; }
    }

    public static class ModelConfig {
        private String modelSize = "SMALL";
        private int hiddenSize = 512;
        private int layers = 8;
        private int heads = 8;
        private int dff = 2048;
        private int maxSeqLen = 1024;
        private int vocabSize = 4096;

        public String getModelSize() { return modelSize; }
        public void setModelSize(String modelSize) { this.modelSize = modelSize; }

        public int getHiddenSize() { return hiddenSize; }
        public void setHiddenSize(int hiddenSize) { this.hiddenSize = hiddenSize; }

        public int getLayers() { return layers; }
        public void setLayers(int layers) { this.layers = layers; }

        public int getHeads() { return heads; }
        public void setHeads(int heads) { this.heads = heads; }

        public int getDff() { return dff; }
        public void setDff(int dff) { this.dff = dff; }

        public int getMaxSeqLen() { return maxSeqLen; }
        public void setMaxSeqLen(int maxSeqLen) { this.maxSeqLen = maxSeqLen; }

        public int getVocabSize() { return vocabSize; }
        public void setVocabSize(int vocabSize) { this.vocabSize = vocabSize; }
    }

    public static class TrainingConfig {
        private double learningRate = 0.01;
        private int epochs = 4;
        private int batchSize = 16;
        private int warmupSteps = 10;
        private String forgeMode = "NEW_MODEL";
        private double timeBudgetHours = 12.0;
        private int checkpointFrequencyEpochs = 5;
        private double validationRatio = 0.15;
        private boolean earlyStoppingEnabled = true;
        private double targetLossThreshold = 1.0;
        private boolean filterQuality = true;
        private boolean saveEpochCheckpoints = true;
        // Dataset limits: -1 disables the cap (only for compatibility; the
        // production defaults are the documented 5,000 samples / 100,000 tokens).
        private int maxSamples = 5_000;
        private int maxTokens = 100_000;

        public double getLearningRate() { return learningRate; }
        public void setLearningRate(double learningRate) { this.learningRate = learningRate; }

        public int getEpochs() { return epochs; }
        public void setEpochs(int epochs) { this.epochs = epochs; }

        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int batchSize) { this.batchSize = batchSize; }

        public int getWarmupSteps() { return warmupSteps; }
        public void setWarmupSteps(int warmupSteps) { this.warmupSteps = warmupSteps; }

        public String getForgeMode() { return forgeMode; }
        public void setForgeMode(String forgeMode) { this.forgeMode = forgeMode; }

        public double getTimeBudgetHours() { return timeBudgetHours; }
        public void setTimeBudgetHours(double timeBudgetHours) { this.timeBudgetHours = timeBudgetHours; }

        public int getCheckpointFrequencyEpochs() { return checkpointFrequencyEpochs; }
        public void setCheckpointFrequencyEpochs(int checkpointFrequencyEpochs) { this.checkpointFrequencyEpochs = checkpointFrequencyEpochs; }

        public double getValidationRatio() { return validationRatio; }
        public void setValidationRatio(double validationRatio) { this.validationRatio = validationRatio; }

        public boolean isEarlyStoppingEnabled() { return earlyStoppingEnabled; }
        public void setEarlyStoppingEnabled(boolean earlyStoppingEnabled) { this.earlyStoppingEnabled = earlyStoppingEnabled; }

        public double getTargetLossThreshold() { return targetLossThreshold; }
        public void setTargetLossThreshold(double targetLossThreshold) { this.targetLossThreshold = targetLossThreshold; }

        public boolean isFilterQuality() { return filterQuality; }
        public void setFilterQuality(boolean filterQuality) { this.filterQuality = filterQuality; }

        public boolean isSaveEpochCheckpoints() { return saveEpochCheckpoints; }
        public void setSaveEpochCheckpoints(boolean saveEpochCheckpoints) { this.saveEpochCheckpoints = saveEpochCheckpoints; }

        public int getMaxSamples() { return maxSamples; }
        public void setMaxSamples(int maxSamples) { this.maxSamples = maxSamples; }

        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
    }

    public static class EvolutionConfig {
        private int generations = 1;
        private int candidatesPerGeneration = 1;

        public int getGenerations() { return generations; }
        public void setGenerations(int generations) { this.generations = generations; }

        public int getCandidatesPerGeneration() { return candidatesPerGeneration; }
        public void setCandidatesPerGeneration(int candidatesPerGeneration) { this.candidatesPerGeneration = candidatesPerGeneration; }
    }

    public static class PreflightResult {
        private boolean passed = false;
        private final List<String> checks = new ArrayList<>();
        private final List<String> errors = new ArrayList<>();

        public boolean isPassed() { return passed; }
        public void setPassed(boolean passed) { this.passed = passed; }

        public List<String> getChecks() { return checks; }
        public List<String> getErrors() { return errors; }

        public void addCheck(String check) { checks.add(check); }
        public void addError(String error) { errors.add(error); }
    }

    public static class EvaluationResult {
        private double trainLoss;
        private double valLoss;
        private double qualityScore;
        private boolean overfittingDetected;
        private String summary = "";

        public double getTrainLoss() { return trainLoss; }
        public void setTrainLoss(double trainLoss) { this.trainLoss = trainLoss; }

        public double getValLoss() { return valLoss; }
        public void setValLoss(double valLoss) { this.valLoss = valLoss; }

        public double getQualityScore() { return qualityScore; }
        public void setQualityScore(double qualityScore) { this.qualityScore = qualityScore; }

        public boolean isOverfittingDetected() { return overfittingDetected; }
        public void setOverfittingDetected(boolean overfittingDetected) { this.overfittingDetected = overfittingDetected; }

        public String getSummary() { return summary; }
        public void setSummary(String summary) { this.summary = summary; }
    }

    public static class SmokeTestResult {
        private boolean passed;
        private String promptUsed;
        private String generatedText;
        private long latencyMs;
        private String error;

        public boolean isPassed() { return passed; }
        public void setPassed(boolean passed) { this.passed = passed; }

        public String getPromptUsed() { return promptUsed; }
        public void setPromptUsed(String promptUsed) { this.promptUsed = promptUsed; }

        public String getGeneratedText() { return generatedText; }
        public void setGeneratedText(String generatedText) { this.generatedText = generatedText; }

        public long getLatencyMs() { return latencyMs; }
        public void setLatencyMs(long latencyMs) { this.latencyMs = latencyMs; }

        public String getError() { return error; }
        public void setError(String error) { this.error = error; }
    }

    private final String jobId;
    // Job state is written by the executor thread executing executeJob() and
    // read by the stats poller threads (SelfEvoForgingServiceImpl) and HTTP
    // handlers, so the mutable cross-thread fields are volatile.
    private volatile JobState state = JobState.CREATED;
    private ModelObjective objective = ModelObjective.AUTO;
    private long requestedMinimumUsableBytes = 524_288_000L; // Default 500 MB
    private List<String> sourcePaths = new ArrayList<>();
    private final List<SourceProfile> sourceProfiles = new ArrayList<>();
    private CompositionStrategy compositionStrategy = new CompositionStrategy();
    private ModelConfig modelConfig = new ModelConfig();
    private TrainingConfig trainingConfig = new TrainingConfig();
    private EvolutionConfig evolutionConfig = new EvolutionConfig();
    private eu.kalafatic.evolution.forge.model.llm.QuantizationConfig quantizationConfig = new eu.kalafatic.evolution.forge.model.llm.QuantizationConfig();
    private PreflightResult preflightResult = new PreflightResult();
    private EvaluationResult evaluationResult = new EvaluationResult();
    private SmokeTestResult smokeTestResult = new SmokeTestResult();
    private volatile eu.kalafatic.evolution.forge.trainer.api.TrainingResult trainingResult;
    private Path runDirectory;
    private String outputModelName;
    private String jobResultSummary = "";
    private String failureReason;
    private volatile int progressPercent = 0;
    private volatile String currentStageDescription = "";
    /**
     * Explicit admission policy: admit datasets whose qualification verdict is
     * QUALIFIED_WITH_WARNINGS. Defaults to false; warnings are never auto-accepted.
     */
    private boolean allowQualifiedWithWarnings = false;
    /**
     * Optional comma-separated warning categories allowed by an explicit admission policy.
     * Blank means all advisory warning categories (legacy explicit opt-in semantics).
     */
    private String allowedQualifiedWarningCategories = "";

    public ForgeJob(String jobId) {
        this.jobId = jobId;
    }

    public String getJobId() { return jobId; }

    public JobState getState() { return state; }
    public void setState(JobState state) { this.state = state; }

    public ModelObjective getObjective() { return objective; }
    public void setObjective(ModelObjective objective) { this.objective = objective; }

    public long getRequestedMinimumUsableBytes() { return requestedMinimumUsableBytes; }
    public void setRequestedMinimumUsableBytes(long requestedMinimumUsableBytes) { this.requestedMinimumUsableBytes = requestedMinimumUsableBytes; }

    public static long toBytes(Object value, long defaultValue) {
        if (value == null) return defaultValue;
        if (value instanceof Number n) {
            long val = n.longValue();
            if (val <= 0) return defaultValue;
            if (val < 100_000) { // Small numbers treated as MB (e.g., 500 -> 500 MB)
                return val * 1024 * 1024;
            }
            return val;
        }
        String str = value.toString().trim().toUpperCase();
        if (str.isEmpty()) return defaultValue;

        try {
            if (str.endsWith("GB") || str.endsWith("G")) {
                String numStr = str.replaceAll("[^0-9.]", "").trim();
                return (long) (Double.parseDouble(numStr) * 1024 * 1024 * 1024);
            } else if (str.endsWith("MB") || str.endsWith("M")) {
                String numStr = str.replaceAll("[^0-9.]", "").trim();
                return (long) (Double.parseDouble(numStr) * 1024 * 1024);
            } else if (str.endsWith("KB") || str.endsWith("K")) {
                String numStr = str.replaceAll("[^0-9.]", "").trim();
                return (long) (Double.parseDouble(numStr) * 1024);
            } else if (str.endsWith("B")) {
                String numStr = str.replaceAll("[^0-9.]", "").trim();
                return (long) Double.parseDouble(numStr);
            } else {
                long val = (long) Double.parseDouble(str);
                if (val <= 0) return defaultValue;
                if (val < 100_000) {
                    return val * 1024 * 1024;
                }
                return val;
            }
        } catch (Exception e) {
            return defaultValue;
        }
    }

    public List<String> getSourcePaths() { return sourcePaths; }
    public void setSourcePaths(List<String> sourcePaths) { this.sourcePaths = sourcePaths; }

    public List<SourceProfile> getSourceProfiles() { return sourceProfiles; }

    public CompositionStrategy getCompositionStrategy() { return compositionStrategy; }
    public void setCompositionStrategy(CompositionStrategy compositionStrategy) { this.compositionStrategy = compositionStrategy; }

    public ModelConfig getModelConfig() { return modelConfig; }
    public void setModelConfig(ModelConfig modelConfig) { this.modelConfig = modelConfig; }

    public TrainingConfig getTrainingConfig() { return trainingConfig; }
    public void setTrainingConfig(TrainingConfig trainingConfig) { this.trainingConfig = trainingConfig; }

    public EvolutionConfig getEvolutionConfig() { return evolutionConfig; }
    public void setEvolutionConfig(EvolutionConfig evolutionConfig) { this.evolutionConfig = evolutionConfig; }

    public eu.kalafatic.evolution.forge.model.llm.QuantizationConfig getQuantizationConfig() { return quantizationConfig; }
    public void setQuantizationConfig(eu.kalafatic.evolution.forge.model.llm.QuantizationConfig quantizationConfig) { this.quantizationConfig = quantizationConfig; }

    public PreflightResult getPreflightResult() { return preflightResult; }
    public void setPreflightResult(PreflightResult preflightResult) { this.preflightResult = preflightResult; }

    public EvaluationResult getEvaluationResult() { return evaluationResult; }
    public void setEvaluationResult(EvaluationResult evaluationResult) { this.evaluationResult = evaluationResult; }

    public SmokeTestResult getSmokeTestResult() { return smokeTestResult; }
    public void setSmokeTestResult(SmokeTestResult smokeTestResult) { this.smokeTestResult = smokeTestResult; }

    public eu.kalafatic.evolution.forge.trainer.api.TrainingResult getTrainingResult() { return trainingResult; }
    public void setTrainingResult(eu.kalafatic.evolution.forge.trainer.api.TrainingResult trainingResult) { this.trainingResult = trainingResult; }

    public String getJobResultSummary() { return jobResultSummary; }
    public void setJobResultSummary(String jobResultSummary) { this.jobResultSummary = jobResultSummary; }

    public Path getRunDirectory() { return runDirectory; }
    public void setRunDirectory(Path runDirectory) { this.runDirectory = runDirectory; }

    public String getOutputModelName() { return outputModelName; }
    public void setOutputModelName(String outputModelName) { this.outputModelName = outputModelName; }

    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }

    public int getProgressPercent() { return progressPercent; }
    public void setProgressPercent(int progressPercent) { this.progressPercent = progressPercent; }

    public String getCurrentStageDescription() { return currentStageDescription; }
    public void setCurrentStageDescription(String currentStageDescription) { this.currentStageDescription = currentStageDescription; }

    public boolean isAllowQualifiedWithWarnings() { return allowQualifiedWithWarnings; }
    public void setAllowQualifiedWithWarnings(boolean allowQualifiedWithWarnings) { this.allowQualifiedWithWarnings = allowQualifiedWithWarnings; }
    public String getAllowedQualifiedWarningCategories() { return allowedQualifiedWarningCategories; }
    public eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.WarningPolicy admissionWarningPolicy() {
        return eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.WarningPolicy.fromForge(
                allowQualifiedWithWarnings, allowedQualifiedWarningCategories, "ForgeJob");
    }
    public void setAllowedQualifiedWarningCategories(String allowedQualifiedWarningCategories) {
        this.allowedQualifiedWarningCategories = allowedQualifiedWarningCategories == null ? "" : allowedQualifiedWarningCategories;
    }
}
