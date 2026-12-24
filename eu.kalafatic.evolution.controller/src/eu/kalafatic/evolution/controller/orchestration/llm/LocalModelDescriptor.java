package eu.kalafatic.evolution.controller.orchestration.llm;

import java.util.Locale;

/**
 * A model discovered through a local LLM provider's own discovery mechanism.
 *
 * <p>This is the wire representation shared by provider discovery and the UI model
 * selection: {@link #id()} is the identifier that must be passed to inference (for
 * ENR it carries the provider prefix, e.g. {@code ollama:llama3.2:3b} or
 * {@code evo-native:my-model.evo}), {@link #name()} is the plain model name, and
 * {@link #origin()} records which underlying engine registered the model so the UI
 * can display the model origin without losing the real identifier.</p>
 *
 * <p>{@link #modifiedAt()} carries the model's last-modified epoch millis
 * (artifact mtime for file-backed models, Ollama {@code modified_at} for registry
 * models; {@code 0} when unknown) so presentation layers can order models by date
 * without re-discovering artifacts.</p>
 */
public record LocalModelDescriptor(String id, String name, String origin, String engine,
        boolean available, long modifiedAt) {

    /** Backward-compatible constructor for descriptors without a known date. */
    public LocalModelDescriptor(String id, String name, String origin, String engine,
            boolean available) {
        this(id, name, origin, engine, available, 0L);
    }

    public static final String ORIGIN_OLLAMA = "ollama";
    public static final String ORIGIN_EVO_NATIVE = "evo-native";
    public static final String ORIGIN_LLAMA_CPP = "llama-cpp";

    public static final String PREFIX_OLLAMA = "ollama:";
    public static final String PREFIX_EVO_NATIVE = "evo-native:";
    public static final String PREFIX_LLAMA_CPP = "llama-cpp:";

    /**
     * Returns the plain model name for an identifier, stripping any known provider
     * prefix. Unprefixed values are returned unchanged.
     */
    public static String plainName(String idOrName) {
        if (idOrName == null) {
            return "";
        }
        if (idOrName.startsWith(PREFIX_OLLAMA)) {
            return idOrName.substring(PREFIX_OLLAMA.length());
        }
        if (idOrName.startsWith(PREFIX_EVO_NATIVE)) {
            return idOrName.substring(PREFIX_EVO_NATIVE.length());
        }
        if (idOrName.startsWith(PREFIX_LLAMA_CPP)) {
            return idOrName.substring(PREFIX_LLAMA_CPP.length());
        }
        return idOrName;
    }

    /**
     * Stable persistence key for a model independent of whether it was discovered
     * through the ENR provider (provider-prefixed id) or directly (plain id).
     *
     * <p>The key is {@code origin|normalized-plain-name}. Only provider-format
     * artifacts are normalized ({@code .gguf} suffix for llama.cpp, {@code :latest}
     * for Ollama) so the same logical model always maps to the same persisted
     * usage record.</p>
     */
    public static String usageKey(String idOrName, String origin) {
        String normalizedOrigin = origin == null ? "" : origin.trim().toLowerCase(Locale.ROOT);
        if (normalizedOrigin.isEmpty()) {
            normalizedOrigin = inferOrigin(idOrName);
        }
        String plain = plainName(idOrName == null ? "" : idOrName.trim())
                .toLowerCase(Locale.ROOT);
        if (ORIGIN_LLAMA_CPP.equals(normalizedOrigin) && plain.endsWith(".gguf")) {
            plain = plain.substring(0, plain.length() - ".gguf".length());
        }
        if (ORIGIN_OLLAMA.equals(normalizedOrigin) && plain.endsWith(":latest")) {
            plain = plain.substring(0, plain.length() - ":latest".length());
        }
        return normalizedOrigin + "|" + plain;
    }

    private static String inferOrigin(String idOrName) {
        String id = idOrName == null ? "" : idOrName.trim();
        if (id.startsWith(PREFIX_EVO_NATIVE)) {
            return ORIGIN_EVO_NATIVE;
        }
        if (id.startsWith(PREFIX_OLLAMA)) {
            return ORIGIN_OLLAMA;
        }
        if (id.startsWith(PREFIX_LLAMA_CPP)) {
            return ORIGIN_LLAMA_CPP;
        }
        String lower = id.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".evo")) {
            return ORIGIN_EVO_NATIVE;
        }
        if (lower.endsWith(".gguf")) {
            return ORIGIN_LLAMA_CPP;
        }
        return ORIGIN_OLLAMA;
    }
}
