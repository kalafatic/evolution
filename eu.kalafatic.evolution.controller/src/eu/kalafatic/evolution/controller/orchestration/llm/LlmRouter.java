package eu.kalafatic.evolution.controller.orchestration.llm;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.osgi.framework.Bundle;

import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.model.orchestration.AiMode;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;

/**
 * Router that chooses between LLM providers based on dynamic policies.
 * Refactored to remove hardcoded mode-based branching.
 */
public class LlmRouter {
    /**
     * Authoritative enumeration of the supported local LLM provider identifiers
     * (normalized keys). Provider selection and cache lookup must use exactly these
     * keys, normalized through {@link #normalizeProviderKey(String)}.
     *
     * <p>Declared before the singleton so its value is available during singleton
     * construction (static initialization order).</p>
     */
    public static final List<String> PROVIDER_KEYS = List.of("ollama", "llama-cpp", "enr");

    private static final LlmRouter INSTANCE = new LlmRouter();

    public static LlmRouter getInstance() {
        return INSTANCE;
    }

    private ILlmProvider ollamaProvider = new OllamaProvider();
    private ILlmProvider nativeEvoProvider = new NativeEvoProvider();
    private volatile ILlmProvider enrProvider;

    /**
     * Engine advertised by the unified direct catalog for each model identifier
     * ({@code ollama} / {@code llama-cpp} / {@code evo native}). It is only consulted
     * when an ENR selection must degrade onto the direct providers because the ENR
     * bridge is unavailable, so the selected model is executed by the engine the
     * catalog entry actually represents.
     */
    private final Map<String, String> unifiedCatalogEngines = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Shared provider-model cache: initialized once per application, discovered once per
     * provider, and reused by every UI consumer. Only an explicit
     * {@link #refreshProviderModels(Orchestrator)} re-runs discovery.
     */
    private final ProviderModelCache providerModelCache = new ProviderModelCache(
            PROVIDER_KEYS, this::discoverModelsByKey, null,
            msg -> eu.kalafatic.utils.log.Log.log("[AI-CMD][CACHE] " + msg));

    public void setLocalProvider(ILlmProvider provider) {
        this.ollamaProvider = provider;
    }

    public ILlmProvider getLocalProvider() {
        return ollamaProvider;
    }

    public void setNativeEvoProvider(ILlmProvider provider) {
        this.nativeEvoProvider = provider;
    }

    public ILlmProvider getNativeEvoProvider() {
        return nativeEvoProvider;
    }

    /**
     * Optional ENR (Evolution Neural Runtime) provider bridge, registered by the ENR bundle
     * when present (Phase 6). When configured, ENR becomes the default local inference path;
     * the direct Ollama/native providers remain available as fallbacks.
     */
    public void setEnrProvider(ILlmProvider provider) {
        this.enrProvider = provider;
    }

    public ILlmProvider getEnrProvider() {
        return enrProvider;
    }

    public boolean isEnrAvailable() {
        return enrProvider != null;
    }

    private final ILlmProvider openAiProvider = new OpenAIProvider();
    private final ILlmProvider geminiProvider = new GeminiProvider();

    /**
     * Routes the request to the appropriate LLM provider and returns normalized LlmResponse.
     */
    public LlmResponse sendLlmRequest(Orchestrator orchestrator, String prompt, float temperature, String proxyUrl, TaskContext context) throws Exception {
        String activeModel = "unknown";
        if (orchestrator != null) {
            AiMode mode = orchestrator.getAiMode();
            if (mode == AiMode.REMOTE) {
                activeModel = orchestrator.getRemoteModel();
            } else if (mode == AiMode.HYBRID) {
                activeModel = orchestrator.getHybridModel();
                if (activeModel == null || activeModel.isEmpty()) {
                    activeModel = orchestrator.getLocalModel();
                }
                if (activeModel == null || activeModel.isEmpty()) {
                    activeModel = (orchestrator.getOllama() != null) ? orchestrator.getOllama().getModel() : "Hybrid";
                }
            } else {
                activeModel = orchestrator.getLocalModel();
                if (activeModel == null || activeModel.isEmpty()) {
                    activeModel = (orchestrator.getOllama() != null) ? orchestrator.getOllama().getModel() : "local";
                }
            }
        }

        if (context != null) {
            context.log("Stage: LLM\nProvider: dynamic\nModel: " + (activeModel != null ? activeModel : "unknown"));
            context.log("LlmRouter: Routing request via dynamic policies.");
        }

        String rawResponse = null;
        for (IRoutingPolicy policy : RoutingPolicyRegistry.getPolicies()) {
            if (policy.applies(orchestrator, context)) {
                rawResponse = policy.handle(this, orchestrator, prompt, temperature, proxyUrl, context);
                break;
            }
        }

        if (rawResponse == null) {
            // Default fallback to local
            return ollamaProvider.sendLlmRequest(orchestrator, prompt, temperature, proxyUrl, context);
        }

        // Record successful usage to improve rating
        if (rawResponse != null && !rawResponse.isEmpty() && orchestrator != null && activeModel != null && !"unknown".equals(activeModel)) {
            try {
                eu.kalafatic.evolution.controller.services.FeedbackService.getInstance().recordUsage(orchestrator, activeModel);
            } catch (Exception e) {
                // Ignore silent failure
            }
        }

        ReasoningProtocol protocol = ReasoningProtocolRegistry.resolve(orchestrator, context);
        LlmResponse normalized = protocol.parse(rawResponse);
        // Propagate the actual inference provenance recorded by the provider that
        // executed the request (Ollama / llama.cpp / native EVO / ENR) so downstream
        // consumers can display the actual provider and model that generated the
        // response — never the configured/requested provider.
        if (context != null && context.getMetadata() != null) {
            Object prov = context.getMetadata().get("currentInferenceProvenance");
            if (prov instanceof eu.kalafatic.evolution.forge.model.inference.InferenceProvenance inferenceProv) {
                normalized.setInferenceProvenance(inferenceProv);
            }
        }
        return normalized;
    }

    /**
     * Routes the request to the appropriate LLM provider and returns final user-facing content.
     */
    public String sendRequest(Orchestrator orchestrator, String prompt, float temperature, String proxyUrl, TaskContext context) throws Exception {
        LlmResponse response = sendLlmRequest(orchestrator, prompt, temperature, proxyUrl, context);
        return response.getContent();
    }

    public String sendNativeEvoRequest(Orchestrator orchestrator, String prompt, float temperature, String proxyUrl, TaskContext context) throws Exception {
        return nativeEvoProvider.sendRequest(orchestrator, prompt, temperature, proxyUrl, context);
    }

    /**
     * System property selecting the default local LLM provider (family convention,
     * consistent with {@code evo.enr.port}, {@code evo.ollama.url}, …). Supported
     * values: {@code ollama} (current default), {@code enr}, {@code native}, or
     * {@code auto}. ENR becomes the default only after explicit configuration and
     * functional validation; Ollama remains fully supported and selectable.
     */
    public static final String SYS_DEFAULT_LOCAL_PROVIDER = "evo.llm.defaultLocalProvider";

    /** Resolves the configured default local provider; {@code auto} when unset. */
    public static String resolveDefaultLocalProvider() {
        String value = System.getProperty(SYS_DEFAULT_LOCAL_PROVIDER);
        return value == null || value.isBlank() ? "auto" : value.trim().toLowerCase();
    }

    /**
     * Whether the given provider/engine selection value refers to the ENR provider.
     *
     * <p>Accepts the canonical {@code EVO Native ENR} label, the legacy
     * {@code ENR-EVO Native} value persisted by earlier AI Commander versions, and the
     * plain {@code ENR}/{@code enr} identifiers, so existing sessions restore onto the
     * unified ENR provider selection.</p>
     */
    public static boolean isEnrEngine(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim().toLowerCase();
        return v.equals("enr") || v.startsWith("enr") || v.endsWith("enr")
                || v.contains(" enr ");
    }

    /**
     * Normalizes a provider selection value onto the canonical local provider key:
     * {@code "ollama"}, {@code "llama-cpp"} or {@code "enr"}. Returns an empty string
     * for unrecognized values.
     */
    public static String normalizeProviderKey(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        if (isEnrEngine(value)) {
            return "enr";
        }
        String v = value.trim().toLowerCase();
        if (v.contains("llama-cpp") || v.contains("llama_cpp") || v.contains("llama.cpp")
                || v.equals("cpp")) {
            return "llama-cpp";
        }
        if (v.contains("ollama")) {
            return "ollama";
        }
        return "";
    }

    /**
     * Discovers the models available through the selected local provider using that
     * provider's own model-listing mechanism:
     * <ul>
     * <li>{@code ollama} — the Ollama registry ({@code /api/tags})</li>
     * <li>{@code llama-cpp} — the local GGUF artifacts resolvable by the llama.cpp
     * integration</li>
     * <li>{@code enr} — the ENR unified model catalog (all registered Ollama models
     * plus native {@code *.evo} and llama.cpp models, with origins retained). When the
     * ENR bridge is unavailable (bundle not installed/registered or its discovery
     * fails), the same catalog is produced by the direct local providers instead of
     * failing discovery.</li>
     * </ul>
     *
     * @param providerSelection The provider selection (display label or key).
     * @param orchestrator The orchestrator model (may be null); used to resolve the
     *        provider endpoint where applicable.
     * @return The discovered models, each carrying its inference identifier and origin.
     * @throws IllegalArgumentException For an unrecognized provider selection.
     * @throws Exception When the provider's discovery operation fails (Ollama or
     *         llama.cpp); ENR degrades to the unified direct catalog instead of failing.
     */
    public List<LocalModelDescriptor> discoverModels(String providerSelection,
            Orchestrator orchestrator) throws Exception {
        String key = normalizeProviderKey(providerSelection);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Unsupported local provider selection: "
                    + providerSelection);
        }
        List<LocalModelDescriptor> models;
        switch (key) {
            case "enr" -> {
                eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] ENR service lookup started (key=enr, provider="
                        + (enrProvider != null ? "registered" : "null") + ")");
                if (enrProvider == null) {
                    ensureEnrBundleStarted();
                }
                if (enrProvider != null) {
                    try {
                        eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] ENR service registered; "
                                + "delegating model discovery to ENR.");
                        models = enrProvider.discoverModels(orchestrator);
                        if (models == null || models.isEmpty()) {
                            // Never leave the combo empty when the direct sources actually
                            // hold models: complete the catalog through the fallback.
                            eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] ENR returned no "
                                    + "models; completing the catalog from the direct local sources.");
                            models = discoverAllLocalModels(orchestrator);
                        }
                    } catch (Throwable t) {
                        eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] ENR provider discovery failed ("
                                + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage())
                                + "); using the unified direct local catalog (Ollama + llama.cpp + native EVO).");
                        models = discoverAllLocalModels(orchestrator);
                    }
                } else {
                    // ENR is the intended single catalog owner, but the bundle may be absent
                    // from a product/launch. Discovery must still fill the combo with every
                    // LLM and EVO model instead of reporting "Provider discovery failed".
                    eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] ENR provider is not registered; "
                            + "using the unified direct local catalog (Ollama + llama.cpp + native EVO).");
                    models = discoverAllLocalModels(orchestrator);
                }
            }
            case "llama-cpp" -> models = eu.kalafatic.evolution.controller.manager.LlamaService
                    .discoverLlamaCppModels();
            default -> models = ollamaProvider.discoverModels(orchestrator);
        }
        if (models == null) {
            models = java.util.List.of();
        }
        eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] Provider discovery requested: "
                + providerSelection + " -> key=" + key + ", models=" + models.size());
        return models;
    }

    /**
     * Unified direct local catalog, used only when the ENR bridge is unavailable
     * (bundle not installed/registered) or its discovery fails. It produces the same
     * catalog ENR owns — every Ollama registry model, every llama.cpp GGUF artifact and
     * every native {@code .evo} artifact — by reusing the existing direct providers and
     * the same directory resolution the execution paths use. Each source failure is
     * isolated so one unavailable source never hides the models of another source.
     *
     * <p>This is not a second catalog authority: it is the deterministic degradation of
     * the same ENR catalog contract for launches where the ENR bundle is absent.</p>
     */
    private List<LocalModelDescriptor> discoverAllLocalModels(Orchestrator orchestrator) {
        Map<String, LocalModelDescriptor> merged = new LinkedHashMap<>();

        // 1. Ollama registry models.
        try {
            List<LocalModelDescriptor> ollama = ollamaProvider.discoverModels(orchestrator);
            if (ollama != null) {
                for (LocalModelDescriptor model : ollama) {
                    putIfAbsent(merged, model);
                }
            }
        } catch (Throwable t) {
            eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] Fallback Ollama discovery unavailable: "
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        }

        // 2. llama.cpp GGUF artifacts.
        try {
            List<LocalModelDescriptor> llamaCpp =
                    eu.kalafatic.evolution.controller.manager.LlamaService.discoverLlamaCppModels();
            if (llamaCpp != null) {
                for (LocalModelDescriptor model : llamaCpp) {
                    putIfAbsent(merged, model);
                }
            }
        } catch (Throwable t) {
            eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] Fallback llama.cpp discovery unavailable: "
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        }

        // 3. Native .evo artifacts.
        try {
            for (LocalModelDescriptor model : discoverNativeEvoModels()) {
                putIfAbsent(merged, model);
            }
        } catch (Throwable t) {
            eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] Fallback native EVO discovery unavailable: "
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        }

        List<LocalModelDescriptor> models = new ArrayList<>(merged.values());
        models.sort(Comparator.comparing(LocalModelDescriptor::id, String.CASE_INSENSITIVE_ORDER));
        eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] Unified direct local catalog: "
                + models.size() + " models (ollama="
                + models.stream().filter(m -> LocalModelDescriptor.ORIGIN_OLLAMA.equals(m.origin())).count()
                + ", evo-native="
                + models.stream().filter(m -> LocalModelDescriptor.ORIGIN_EVO_NATIVE.equals(m.origin())).count()
                + ", llama-cpp="
                + models.stream().filter(m -> LocalModelDescriptor.ORIGIN_LLAMA_CPP.equals(m.origin())).count()
                + ")");
        return models;
    }

    private void putIfAbsent(Map<String, LocalModelDescriptor> merged,
            LocalModelDescriptor model) {
        if (model != null && model.id() != null && !model.id().isBlank()) {
            merged.putIfAbsent(model.id(), model);
            if (model.engine() != null && !model.engine().isBlank()) {
                unifiedCatalogEngines.put(model.id(), model.engine());
            }
        }
    }

    /**
     * Discovers native {@code .evo} artifacts from the same directories the native
     * execution path resolves ({@link NativeEvoProvider#resolveEvoArtifactPath(String)}).
     * Only artifacts that the execution path can actually resolve are exposed, so
     * discovery and inference always agree.
     */
    private static List<LocalModelDescriptor> discoverNativeEvoModels() {
        Map<String, File> found = new LinkedHashMap<>();
        List<File> dirs = new ArrayList<>(
                eu.kalafatic.evolution.controller.manager.LlamaService.resolveAllTargetModelDirs());
        addModelDirs(dirs, eu.kalafatic.evolution.controller.manager.ProjectModelManager.getWorkspacePath());
        addModelDirs(dirs, eu.kalafatic.evolution.controller.manager.ProjectModelManager.getCodebasePath());
        addModelDirs(dirs, System.getProperty("user.dir", "."));

        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) {
                continue;
            }
            collectEvoFiles(dir, found);
            // Nested artifacts (dist/forge-output/<name>/<artifact>.evo) are also
            // collected; the resolver gate below keeps only those the execution path
            // can actually resolve.
            File[] children = dir.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (child.isDirectory()) {
                        collectEvoFiles(child, found);
                    }
                }
            }
        }

        List<LocalModelDescriptor> models = new ArrayList<>();
        for (File file : found.values()) {
            if (NativeEvoProvider.resolveEvoArtifactPath(file.getName()) == null) {
                continue;
            }
            models.add(new LocalModelDescriptor(file.getName(), file.getName(),
                    LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", true,
                    file.lastModified()));
        }
        return models;
    }

    private static void collectEvoFiles(File dir, Map<String, File> found) {
        File[] files = dir.listFiles((d, name) -> name.toLowerCase().endsWith(".evo"));
        if (files == null) {
            return;
        }
        for (File file : files) {
            if (file.isFile()) {
                found.putIfAbsent(file.getName(), file);
            }
        }
    }

    private static void addModelDirs(List<File> dirs, String base) {
        if (base == null || base.isBlank()) {
            return;
        }
        dirs.add(new File(base, "forge-output"));
        dirs.add(new File(base, "forge-models"));
        dirs.add(new File(base, "models"));
    }

    private List<LocalModelDescriptor> discoverModelsByKey(String providerKey,
            Orchestrator orchestrator) throws Exception {
        return discoverModels(providerKey, orchestrator);
    }

    /**
     * The authoritative normalized provider keys this router supports.
     */
    public List<String> getProviderKeys() {
        return PROVIDER_KEYS;
    }

    /**
     * Idempotently initializes the shared provider-model cache (one discovery per
     * provider, off the caller thread). Every subsequent call reuses the same
     * initialization and never triggers additional discovery.
     */
    public CompletableFuture<Void> ensureProviderModels(Orchestrator orchestrator) {
        return providerModelCache.ensureInitialized(orchestrator);
    }

    /**
     * Explicitly re-discovers every provider and updates the shared cache. A provider
     * failure preserves that provider's previous valid list. This is the only normal
     * operation that reloads provider models.
     */
    public CompletableFuture<Void> refreshProviderModels(Orchestrator orchestrator) {
        eu.kalafatic.utils.log.Log.log("[AI-CMD][CACHE] Provider-model cache refresh requested");
        return providerModelCache.refresh(orchestrator);
    }

    /**
     * Immutable snapshot of the cached model lists, keyed by normalized provider key.
     */
    public Map<String, List<LocalModelDescriptor>> getProviderModels() {
        return providerModelCache.snapshot();
    }

    /**
     * The cached model list for a normalized provider key (empty when unknown or not
     * yet loaded).
     */
    public List<LocalModelDescriptor> getProviderModels(String providerKey) {
        return providerModelCache.models(providerKey);
    }

    /**
     * Whether the most recent discovery for the given provider key failed.
     */
    public boolean isProviderFailed(String providerKey) {
        return providerModelCache.isFailed(providerKey);
    }

    /**
     * Whether the shared cache has completed its initial discovery run.
     */
    public boolean isProviderModelsReady() {
        return providerModelCache.isInitialized();
    }

    /**
     * Self-healing ENR wiring: when the ENR provider has not yet been wired into this
     * router (typically because the ENR bundle is RESOLVED but not ACTIVE — its
     * {@code EnrActivator} never ran), attempt to start the bundle on demand so the
     * activator registers the provider and the ENR lifecycle. This makes ENR model
     * discovery on the AI Commander page robust regardless of the product/launch
     * autoStart configuration, without introducing a second wiring path: the bundle's own
     * activator remains the single authority that calls {@link #setEnrProvider}.
     */
    private static void ensureEnrBundleStarted() {
        try {
            Bundle bundle = org.eclipse.core.runtime.Platform.getBundle("eu.kalafatic.evolution.enr");
            if (bundle == null) {
                return;
            }
            int state = bundle.getState();
            if (state == Bundle.RESOLVED || state == Bundle.INSTALLED) {
                eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] ENR bundle is "
                        + bundleStateName(state) + "; starting it to wire the ENR provider.");
                bundle.start();
                eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] ENR bundle started (state="
                        + bundleStateName(bundle.getState()) + ").");
            }
        } catch (Throwable t) {
            eu.kalafatic.utils.log.Log.log("[AI-CMD][DISCOVERY] Could not auto-start the ENR bundle: "
                    + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
        }
    }

    private static String bundleStateName(int state) {
        switch (state) {
            case Bundle.ACTIVE: return "ACTIVE";
            case Bundle.STARTING: return "STARTING";
            case Bundle.STOPPING: return "STOPPING";
            case Bundle.RESOLVED: return "RESOLVED (installed but NOT started)";
            case Bundle.INSTALLED: return "INSTALLED (not resolved)";
            default: return "state=" + state;
        }
    }

    /**
     * Describes the ENR bundle state for diagnostics when the ENR provider is not
     * registered. Replaces the misleading "ENR bundle not present" wording: the bundle
     * is typically present but simply not started (so its {@code EnrActivator} never
     * wired the provider into this router).
     */
    private static String describeEnrBundle() {
        try {
            Bundle bundle = org.eclipse.core.runtime.Platform.getBundle("eu.kalafatic.evolution.enr");
            if (bundle == null) {
                return "the ENR bundle (eu.kalafatic.evolution.enr) is not installed";
            }
            return "the ENR bundle (eu.kalafatic.evolution.enr) is " + bundleStateName(bundle.getState())
                    + "; its EnrActivator has not wired the provider into LlmRouter "
                    + "(verify autoStart=true in the product/launch configuration)";
        } catch (Throwable t) {
            return "the ENR bundle (eu.kalafatic.evolution.enr) could not be inspected: "
                    + t.getMessage();
        }
    }

    public String sendLocalRequest(Orchestrator orchestrator, String prompt, float temperature, String proxyUrl, TaskContext context) throws Exception {
        String configured = resolveDefaultLocalProvider();
        switch (configured) {
            case "enr" -> {
                if (enrProvider == null) {
                    ensureEnrBundleStarted();
                }
                if (enrProvider != null) {
                    return sendEnrRequest(orchestrator, prompt, temperature, proxyUrl, context);
                }
                eu.kalafatic.utils.log.Log.log("[AI-CMD][ROUTING] ENR is the configured local "
                        + "provider but is not registered; delegating to the direct local providers.");
                return sendDirectLocalRequest(orchestrator, prompt, temperature, proxyUrl, context);
            }
            case "native" -> {
                return sendNativeEvoRequest(orchestrator, prompt, temperature, proxyUrl, context);
            }
            case "ollama" -> {
                return ollamaProvider.sendRequest(orchestrator, prompt, temperature, proxyUrl, context);
            }
            default -> {
                // "auto" (default): infer from the request/model — ENR when explicitly
                // requested, native for .evo models, otherwise Ollama. An explicit
                // llama.cpp or Ollama provider selection takes precedence over
                // name-based native detection.
                if (isEnrRequested(orchestrator, context)) {
                    if (enrProvider == null) {
                        ensureEnrBundleStarted();
                    }
                    if (enrProvider != null) {
                        return sendEnrRequest(orchestrator, prompt, temperature, proxyUrl, context);
                    }
                    // ENR is selected by the user but the bridge is unavailable (bundle
                    // not installed/registered or its activator failed). Degrade onto the
                    // direct providers that back the unified catalog instead of failing
                    // the request.
                    eu.kalafatic.utils.log.Log.log("[AI-CMD][ROUTING] ENR selected but not "
                            + "registered; delegating to the direct local providers.");
                    return sendDirectLocalRequest(orchestrator, prompt, temperature, proxyUrl, context);
                }
                String overrideKey = "";
                if (context != null && context.getMetadata() != null) {
                    Object engineSelection = context.getMetadata().get("inferenceEngine");
                    if (engineSelection != null) {
                        overrideKey = normalizeProviderKey(String.valueOf(engineSelection));
                    }
                }
                String model = resolveModelName(orchestrator, context);
                if (isNativeEvoModel(model) && !"llama-cpp".equals(overrideKey)
                        && !"ollama".equals(overrideKey)) {
                    return sendNativeEvoRequest(orchestrator, prompt, temperature, proxyUrl, context);
                }
                return ollamaProvider.sendRequest(orchestrator, prompt, temperature, proxyUrl, context);
            }
        }
    }

    /**
     * Routes the request through the ENR inference runtime (Phase 6). ENR unifies the local
     * Ollama, llama.cpp and native EVO engines behind one stable inference contract.
     */
    public String sendEnrRequest(Orchestrator orchestrator, String prompt, float temperature, String proxyUrl, TaskContext context) throws Exception {
        if (enrProvider == null) {
            ensureEnrBundleStarted();
        }
        if (enrProvider == null) {
            throw new IllegalStateException("ENR provider is not registered (ENR bundle not present)");
        }
        return enrProvider.sendRequest(orchestrator, prompt, temperature, proxyUrl, context);
    }

    /**
     * Degrades an ENR selection onto the direct local providers when the ENR bridge is
     * unavailable. The engine is taken from the unified catalog entry of the selected
     * model, so a model discovered as native/llama.cpp/Ollama is executed by the
     * matching direct path. The ENR marker is cleared before delegation so the direct
     * providers never re-interpret the "EVO Native ENR" label as a native engine.
     */
    private String sendDirectLocalRequest(Orchestrator orchestrator, String prompt,
            float temperature, String proxyUrl, TaskContext context) throws Exception {
        String model = resolveModelName(orchestrator, context);
        String engine = resolveDirectEngine(model);
        if (context != null && context.getMetadata() != null) {
            context.getMetadata().put("inferenceEngine", engine);
            context.getMetadata().remove("provider");
        }
        eu.kalafatic.utils.log.Log.log("[AI-CMD][ROUTING] Direct local execution: model="
                + model + ", engine=" + engine);
        if ("evo native".equals(engine)) {
            return sendNativeEvoRequest(orchestrator, prompt, temperature, proxyUrl, context);
        }
        return ollamaProvider.sendRequest(orchestrator, prompt, temperature, proxyUrl, context);
    }

    /**
     * Resolves which direct engine owns a selected model: the engine recorded by the
     * unified catalog when known, otherwise inferred from the identifier/artifact so a
     * persisted selection or a model added after discovery still executes correctly.
     */
    private String resolveDirectEngine(String model) {
        if (model == null || model.isBlank()) {
            return "ollama";
        }
        String recorded = unifiedCatalogEngines.get(model);
        if (recorded != null && !recorded.isBlank()) {
            return recorded;
        }
        if (model.startsWith(LocalModelDescriptor.PREFIX_EVO_NATIVE)) {
            return "evo native";
        }
        if (model.startsWith(LocalModelDescriptor.PREFIX_LLAMA_CPP)) {
            return "llama-cpp";
        }
        String plain = LocalModelDescriptor.plainName(model);
        if (plain.toLowerCase().endsWith(".evo") || isNativeEvoModel(plain)) {
            return "evo native";
        }
        if (plain.toLowerCase().endsWith(".gguf")) {
            return "llama-cpp";
        }
        // A GGUF artifact resolvable on disk (and not an Ollama tag) is a llama.cpp model.
        if (!plain.contains(":")
                && eu.kalafatic.evolution.controller.manager.LlamaService
                        .resolveEvoModelPath(plain) != null) {
            return "llama-cpp";
        }
        return "ollama";
    }

    static boolean isEnrRequested(Orchestrator orchestrator, TaskContext context) {
        if (context != null && context.getMetadata() != null) {
            Object provider = context.getMetadata().get("provider");
            if (provider != null && isEnrEngine(String.valueOf(provider))) {
                return true;
            }
            Object engine = context.getMetadata().get("engine");
            if (engine != null && isEnrEngine(String.valueOf(engine))) {
                return true;
            }
            Object inferenceEngine = context.getMetadata().get("inferenceEngine");
            if (inferenceEngine != null && isEnrEngine(String.valueOf(inferenceEngine))) {
                return true;
            }
            String model = resolveModelName(orchestrator, context);
            if (model != null && model.toLowerCase().startsWith("enr:")) {
                return true;
            }
        }
        return false;
    }

    public static boolean isNativeEvoModel(String model) {
        if (model == null) return false;
        String m = model.toLowerCase().trim();
        return m.endsWith(".evo") || m.equals("evo") || m.startsWith("evo:") || m.contains("native") || m.contains("forge");
    }

    private static String resolveModelName(Orchestrator orchestrator, TaskContext context) {
        if (context != null && context.getMetadata() != null) {
            String m = (String) context.getMetadata().get("model");
            if (m != null && !m.trim().isEmpty()) {
                return m;
            }
        }
        if (orchestrator != null) {
            if (orchestrator.getLocalModel() != null && !orchestrator.getLocalModel().trim().isEmpty()) {
                return orchestrator.getLocalModel();
            }
            if (orchestrator.getOllama() != null && orchestrator.getOllama().getModel() != null && !orchestrator.getOllama().getModel().trim().isEmpty()) {
                return orchestrator.getOllama().getModel();
            }
        }
        return "local";
    }

    public String sendRemoteRequest(Orchestrator orchestrator, String prompt, float temperature, String proxyUrl, TaskContext context) throws Exception {
        try {
            String provider = orchestrator.getRemoteModel();
            if (provider != null && provider.toLowerCase().contains("gemini")) {
                return geminiProvider.sendRequest(orchestrator, prompt, temperature, proxyUrl, context);
            }
            return openAiProvider.sendRequest(orchestrator, prompt, temperature, proxyUrl, context);
        } catch (Exception e) {
            if (context != null) context.log("LlmRouter: Remote request failed (" + e.getMessage() + "). Falling back to LOCAL mode.");
            return sendLocalRequest(orchestrator, prompt, temperature, proxyUrl, context);
        }
    }

    public String buildContextLocally(Orchestrator orchestrator, String prompt, float temperature, String proxyUrl, TaskContext context) throws Exception {
        // Optimization phase using local LLM
        String optimizationPrompt = "Please optimize and enrich the following user request with technical context: " + prompt;
        return sendLocalRequest(orchestrator, optimizationPrompt, temperature, proxyUrl, context);
    }

    public String verifyResponseLocally(Orchestrator orchestrator, String response, float temperature, String proxyUrl, TaskContext context) throws Exception {
        // Semantic verification/simplification phase
        String prompt = "Please simplify and verify the following response from a large model: " + response;
        return sendLocalRequest(orchestrator, prompt, temperature, proxyUrl, context);
    }

    public String sendImageRequest(Orchestrator orchestrator, String prompt, String imagePath, TaskContext context) throws Exception {
        if (context != null) context.log("LlmRouter: Routing Multi-Modal Image request.");

        // Multi-modal is currently supported via Ollama or specialized OpenAI-compatible endpoints
        if (orchestrator.getAiMode() == AiMode.REMOTE) {
             return openAiProvider.sendImageRequest(orchestrator, prompt, imagePath, context);
        }
        return ollamaProvider.sendImageRequest(orchestrator, prompt, imagePath, context);
    }

    /**
     * Tests the connection to the LLM.
     */
    public String testConnection(Orchestrator orchestrator, float temperature, String proxyUrl, TaskContext context) throws Exception {
        return sendRequest(orchestrator, "Ping", temperature, proxyUrl, context);
    }
}
