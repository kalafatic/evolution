package eu.kalafatic.evolution.forge.data.api.service;

import org.json.JSONObject;

import java.util.List;

/**
 * Local embedding capability used by the optional semantic similarity stage. The default
 * production implementation reuses the existing ENR HTTP embedding route.
 */
public interface SemanticEmbeddingProvider {

    /** Stable method identifier recorded as provenance. */
    String method();

    /** Model identifier recorded as provenance. */
    String modelId();

    /**
     * Embeds a batch of texts. Returns one vector per input in the same order. Implementations
     * must fail explicitly when the capability is unavailable; they must never fabricate
     * embeddings.
     */
    List<float[]> embed(List<String> texts) throws Exception;

    /**
     * Machine-readable provenance/statistics for the provider (endpoint, model, dimension,
     * request/failure/retry counts). Implementations should not expose credentials.
     */
    default JSONObject provenance() {
        JSONObject o = new JSONObject();
        o.put("method", method());
        o.put("model", modelId());
        return o;
    }
}
