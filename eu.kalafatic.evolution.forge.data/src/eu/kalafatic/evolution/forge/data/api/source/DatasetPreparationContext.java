package eu.kalafatic.evolution.forge.data.api.source;

import java.io.File;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Context object providing configuration, logging, cancellation, and metrics during dataset preparation.
 */
public class DatasetPreparationContext {

    private long targetUsableBytes = 524_288_000L; // Default 500 MB
    private double validationSplitRatio = 0.02;
    private double minQualityScore = 0.0;
    private String language = "en";
    private BooleanSupplier cancellationSupplier = () -> false;
    private Consumer<String> logger = System.out::println;
    private DatasetSourceConfig sourceConfig;
    private DatasetSourceStats stats = new DatasetSourceStats();
    private File targetOutputFile;
    private org.json.JSONObject adaptationMetadata;
    private eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig semanticSimilarityConfig;
    private eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider semanticEmbeddingProvider;

    public DatasetPreparationContext() {}

    public DatasetPreparationContext(long targetUsableBytes, Consumer<String> logger) {
        if (targetUsableBytes >= 0) {
            this.targetUsableBytes = targetUsableBytes;
        }
        if (logger != null) {
            this.logger = logger;
        }
    }

    public boolean isCancelled() {
        return cancellationSupplier != null && cancellationSupplier.getAsBoolean();
    }

    public void log(String message) {
        if (logger != null && message != null) {
            logger.accept(message);
        }
    }

    public long getTargetUsableBytes() {
        return targetUsableBytes;
    }

    public void setTargetUsableBytes(long targetUsableBytes) {
        this.targetUsableBytes = targetUsableBytes;
    }

    public String getLanguage() {
        return language;
    }

    public void setLanguage(String language) {
        this.language = language;
    }

    public BooleanSupplier getCancellationSupplier() {
        return cancellationSupplier;
    }

    public void setCancellationSupplier(BooleanSupplier cancellationSupplier) {
        this.cancellationSupplier = cancellationSupplier;
    }

    public Consumer<String> getLogger() {
        return logger;
    }

    public void setLogger(Consumer<String> logger) {
        this.logger = logger;
    }

    public DatasetSourceConfig getSourceConfig() {
        return sourceConfig;
    }

    public void setSourceConfig(DatasetSourceConfig sourceConfig) {
        this.sourceConfig = sourceConfig;
    }

    public DatasetSourceStats getStats() {
        return stats;
    }

    public void setStats(DatasetSourceStats stats) {
        if (stats != null) {
            this.stats = stats;
        }
    }

    public org.json.JSONObject getAdaptationMetadata() {
        return adaptationMetadata;
    }

    public void setAdaptationMetadata(org.json.JSONObject adaptationMetadata) {
        this.adaptationMetadata = adaptationMetadata;
    }

    public File getTargetOutputFile() {
        return targetOutputFile;
    }

    public void setTargetOutputFile(File targetOutputFile) {
        this.targetOutputFile = targetOutputFile;
    }

    public double getValidationSplitRatio() {
        return validationSplitRatio;
    }

    public void setValidationSplitRatio(double validationSplitRatio) {
        this.validationSplitRatio = validationSplitRatio;
    }

    public double getMinQualityScore() {
        return minQualityScore;
    }

    public void setMinQualityScore(double minQualityScore) {
        this.minQualityScore = minQualityScore;
    }

    /**
     * Optional semantic similarity configuration. When not explicitly set, configuration
     * is derived from system properties (disabled by default).
     */
    public eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig getSemanticSimilarityConfig() {
        if (semanticSimilarityConfig == null) {
            semanticSimilarityConfig = eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig
                    .fromSystemProperties();
        }
        return semanticSimilarityConfig;
    }

    public void setSemanticSimilarityConfig(
            eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig config) {
        this.semanticSimilarityConfig = config;
    }

    /** Optional embedding provider override (default: existing ENR HTTP embedding route). */
    public eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider getSemanticEmbeddingProvider() {
        return semanticEmbeddingProvider;
    }

    public void setSemanticEmbeddingProvider(
            eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider provider) {
        this.semanticEmbeddingProvider = provider;
    }
}
