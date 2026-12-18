package eu.kalafatic.evolution.forge.data.api.service;

import org.json.JSONObject;

/**
 * Configuration for the optional local semantic similarity stage.
 *
 * <p>The stage reuses the existing ENR embedding capability over its local HTTP route; it
 * never starts a second model runtime or contacts a cloud service. When enabled but the
 * embedding capability is unavailable, the stage reports {@code UNAVAILABLE} honestly and
 * leaves records untouched.</p>
 *
 * <p>Semantic candidates are diagnostic/grouping provenance only. Records are always
 * preserved unless an explicit independently verified policy exists; this implementation
 * is non-destructive.</p>
 */
public final class SemanticSimilarityConfig {

    private boolean enabled = false;
    /** Base URL of the existing local ENR HTTP API. */
    private String baseUrl = "http://127.0.0.1:28780";
    /** Embedding model identifier exposed by the ENR runtime. */
    private String modelId = "";
    /** Optional bearer token for the local ENR API (never logged). */
    private String authToken = "";
    private int timeoutMs = 15000;
    private int batchSize = 16;
    /** Transient failure retry policy (connection failures/502/503/504/server restart). */
    private int maxRetries = 2;
    private int retryDelayMs = 500;
    /** Deterministic excerpt length supplied to the embedding provider per record. */
    private int embeddingExcerptChars = 4096;
    private double duplicateThreshold = 0.95;
    private double relatedThreshold = 0.85;
    private double reviewThreshold = 0.70;
    /** Group all semantic candidates (including REVIEW) to prevent partition leakage. */
    private boolean groupReviewCandidates = true;
    /**
     * Optional exhaustive rescoring against all previous records (exact pair coverage; use
     * for small/labeled validation sets). Default false uses disk-backed multi-table sign-LSH
     * candidate generation with exact cosine rescoring.
     */
    private boolean exhaustiveComparison = false;
    /**
     * Explicit opt-in for removing semantic duplicates. This implementation never removes
     * records: no independently verified removal policy is available, so the value is
     * recorded for provenance but removal is refused.
     */
    private boolean removeDuplicates = false;

    public SemanticSimilarityConfig() {}

    /** Builds configuration from explicit system properties (defaults remain disabled). */
    public static SemanticSimilarityConfig fromSystemProperties() {
        SemanticSimilarityConfig c = new SemanticSimilarityConfig();
        c.enabled = Boolean.parseBoolean(System.getProperty("evolution.dataset.semantic.enabled", "false"));
        c.baseUrl = System.getProperty("evolution.dataset.semantic.url",
                System.getProperty("evo.enr.url", c.baseUrl));
        c.modelId = System.getProperty("evolution.dataset.semantic.model",
                System.getProperty("evo.enr.embedding.model", ""));
        c.authToken = System.getProperty("evo.enr.auth.token", "");
        c.timeoutMs = Integer.getInteger("evolution.dataset.semantic.timeoutMs", c.timeoutMs);
        c.batchSize = Math.max(1, Integer.getInteger("evolution.dataset.semantic.batchSize", c.batchSize));
        c.maxRetries = Math.max(0, Integer.getInteger("evolution.dataset.semantic.maxRetries", c.maxRetries));
        c.retryDelayMs = Math.max(0, Integer.getInteger("evolution.dataset.semantic.retryDelayMs", c.retryDelayMs));
        c.embeddingExcerptChars = Math.max(128, Integer.getInteger(
                "evolution.dataset.semantic.excerptChars", c.embeddingExcerptChars));
        c.duplicateThreshold = Double.parseDouble(System.getProperty(
                "evolution.dataset.semantic.duplicateThreshold", String.valueOf(c.duplicateThreshold)));
        c.relatedThreshold = Double.parseDouble(System.getProperty(
                "evolution.dataset.semantic.relatedThreshold", String.valueOf(c.relatedThreshold)));
        c.reviewThreshold = Double.parseDouble(System.getProperty(
                "evolution.dataset.semantic.reviewThreshold", String.valueOf(c.reviewThreshold)));
        c.groupReviewCandidates = Boolean.parseBoolean(System.getProperty(
                "evolution.dataset.semantic.groupReviewCandidates", "true"));
        c.exhaustiveComparison = Boolean.parseBoolean(System.getProperty(
                "evolution.dataset.semantic.exhaustiveComparison", "false"));
        c.removeDuplicates = Boolean.parseBoolean(System.getProperty(
                "evolution.dataset.semantic.removeDuplicates", "false"));
        return c;
    }

    public void validate() {
        if (duplicateThreshold < reviewThreshold || relatedThreshold < reviewThreshold
                || duplicateThreshold < relatedThreshold) {
            throw new IllegalArgumentException("Semantic thresholds must satisfy "
                    + "duplicate >= related >= review (got duplicate=" + duplicateThreshold
                    + ", related=" + relatedThreshold + ", review=" + reviewThreshold + ")");
        }
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("enabled", enabled);
        o.put("baseUrl", baseUrl);
        o.put("modelId", modelId);
        o.put("timeoutMs", timeoutMs);
        o.put("batchSize", batchSize);
        o.put("maxRetries", maxRetries);
        o.put("retryDelayMs", retryDelayMs);
        o.put("embeddingExcerptChars", embeddingExcerptChars);
        o.put("thresholds", new JSONObject()
                .put("duplicate", duplicateThreshold)
                .put("related", relatedThreshold)
                .put("review", reviewThreshold));
        o.put("groupReviewCandidates", groupReviewCandidates);
        o.put("exhaustiveComparison", exhaustiveComparison);
        o.put("removalPolicy", "PRESERVE_ALL_RECORDS");
        o.put("removeDuplicatesRequested", removeDuplicates);
        return o;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { if (baseUrl != null && !baseUrl.isBlank()) this.baseUrl = baseUrl.trim(); }
    public String getModelId() { return modelId; }
    public void setModelId(String modelId) { this.modelId = modelId == null ? "" : modelId.trim(); }
    public String getAuthToken() { return authToken; }
    public void setAuthToken(String authToken) { this.authToken = authToken == null ? "" : authToken; }
    public int getTimeoutMs() { return timeoutMs; }
    public void setTimeoutMs(int timeoutMs) { if (timeoutMs > 0) this.timeoutMs = timeoutMs; }
    public int getBatchSize() { return Math.max(1, batchSize); }
    public void setBatchSize(int batchSize) { if (batchSize > 0) this.batchSize = batchSize; }
    public int getMaxRetries() { return Math.max(0, maxRetries); }
    public void setMaxRetries(int maxRetries) { this.maxRetries = Math.max(0, maxRetries); }
    public int getRetryDelayMs() { return Math.max(0, retryDelayMs); }
    public void setRetryDelayMs(int retryDelayMs) { this.retryDelayMs = Math.max(0, retryDelayMs); }
    public int getEmbeddingExcerptChars() { return embeddingExcerptChars; }
    public void setEmbeddingExcerptChars(int c) { if (c > 0) this.embeddingExcerptChars = c; }
    public double getDuplicateThreshold() { return duplicateThreshold; }
    public void setDuplicateThreshold(double v) { this.duplicateThreshold = v; }
    public double getRelatedThreshold() { return relatedThreshold; }
    public void setRelatedThreshold(double v) { this.relatedThreshold = v; }
    public double getReviewThreshold() { return reviewThreshold; }
    public void setReviewThreshold(double v) { this.reviewThreshold = v; }
    public boolean isGroupReviewCandidates() { return groupReviewCandidates; }
    public void setGroupReviewCandidates(boolean v) { this.groupReviewCandidates = v; }
    public boolean isRemoveDuplicates() { return removeDuplicates; }
    public void setRemoveDuplicates(boolean v) { this.removeDuplicates = v; }
    public boolean isExhaustiveComparison() { return exhaustiveComparison; }
    public void setExhaustiveComparison(boolean v) { this.exhaustiveComparison = v; }
}
