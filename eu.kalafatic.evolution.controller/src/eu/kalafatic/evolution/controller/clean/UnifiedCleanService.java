package eu.kalafatic.evolution.controller.clean;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import org.json.JSONArray;
import org.json.JSONObject;

import eu.kalafatic.evolution.controller.harness.ConnectedApplicationDescriptor;
import eu.kalafatic.evolution.controller.log.Log;
import eu.kalafatic.evolution.controller.harness.ConnectedApplicationRegistry;
import eu.kalafatic.evolution.controller.harness.DCodeCodingHarnessAdapter;
import eu.kalafatic.evolution.controller.harness.DStudioCodingHarnessAdapter;
import eu.kalafatic.evolution.controller.resource.PortRegistry;
import eu.kalafatic.evolution.controller.resource.ResourceManager;

/**
 * Single Evolution CLEAN orchestration service.
 *
 * <p>This is the only Evolution coordinator for the unified CLEAN workflow:
 * {@code DISCOVER → PREVIEW → CONFIRM → EXECUTE → VERIFY → REPORT}. Local
 * Evolution-owned data is cleaned by {@link EvolutionCleanupService}; EVO-Code,
 * EVO-Studio and ENR are coordinated strictly through their existing CLEAN HTTP
 * APIs via {@link CleanupApplicationAdapter}. No remote cleanup logic or model
 * deletion is duplicated here.</p>
 *
 * <p>Previews are consolidated and persisted with a plan hash. Execution checks
 * explicit confirmation, the consolidated plan hash, and a fresh re-preview of
 * every participating application; stale or modified plans are blocked and never
 * executed. Partial results, retries and unavailable applications are reported
 * individually; distributed atomicity is never claimed.</p>
 */
public final class UnifiedCleanService {

    public static final String APPLICATION = "EVOLUTION";
    public static final String STATUS_PREVIEW_READY = "READY";

    private static volatile UnifiedCleanService instance;

    private final EvolutionCleanupService localService;
    private final List<CleanupApplicationAdapter> adapters;
    private final Path manifestsDir;

    private static final class AppPreview {
        String application;
        String status;
        String operationId = "";
        String planHash = "";
        String manifestPath = "";
        String error = "";
        JSONObject preview;

        JSONObject toJson() {
            JSONObject node = new JSONObject();
            node.put("application", application);
            node.put("status", status);
            node.put("operationId", operationId);
            node.put("planHash", planHash);
            node.put("manifestPath", manifestPath);
            node.put("error", error);
            node.put("settingsRetention", CleanJson.SETTINGS_RETENTION);
            JSONArray categories = preview == null ? new JSONArray()
                    : preview.optJSONArray("categories");
            node.put("categories", categories == null ? new JSONArray() : categories);
            return node;
        }

        static AppPreview fromJson(JSONObject node, String fallbackApplication) {
            AppPreview preview = new AppPreview();
            preview.application = node.optString("application", fallbackApplication);
            preview.status = node.optString("status", "UNAVAILABLE");
            preview.operationId = node.optString("operationId", "");
            preview.planHash = node.optString("planHash", "");
            preview.manifestPath = node.optString("manifestPath", "");
            preview.error = node.optString("error", "");
            JSONObject mock = new JSONObject();
            mock.put("application", preview.application);
            mock.put("operationId", preview.operationId);
            mock.put("scope", node.optString("scope", "GLOBAL"));
            mock.put("planHash", preview.planHash);
            mock.put("categories", node.optJSONArray("categories") == null
                    ? new JSONArray() : node.optJSONArray("categories"));
            preview.preview = mock;
            return preview;
        }
    }

    private static final class AppResult {
        String application;
        String status = "FAILED";
        String operationId = "";
        String planHash = "";
        String manifestPath = "";
        String executedAt = "";
        String error = "";
        JSONArray items = new JSONArray();
        JSONArray categories = new JSONArray();

        JSONObject toJson() {
            JSONObject node = new JSONObject();
            node.put("application", application);
            node.put("status", status);
            node.put("operationId", operationId);
            node.put("planHash", planHash);
            node.put("manifestPath", manifestPath);
            node.put("executedAt", executedAt);
            node.put("error", error);
            node.put("items", items == null ? new JSONArray() : items);
            node.put("categories", categories == null ? new JSONArray() : categories);
            return node;
        }

        static AppResult fromJson(JSONObject node) {
            AppResult result = new AppResult();
            result.application = node.optString("application", "");
            result.status = node.optString("status", "FAILED");
            result.operationId = node.optString("operationId", "");
            result.planHash = node.optString("planHash", "");
            result.manifestPath = node.optString("manifestPath", "");
            result.executedAt = node.optString("executedAt", "");
            result.error = node.optString("error", "");
            result.items = node.optJSONArray("items") == null
                    ? new JSONArray() : node.optJSONArray("items");
            result.categories = node.optJSONArray("categories") == null
                    ? new JSONArray() : node.optJSONArray("categories");
            return result;
        }
    }

    public UnifiedCleanService(EvolutionCleanupService localService,
            List<CleanupApplicationAdapter> adapters, Path manifestsDir) {
        this.localService = localService;
        List<CleanupApplicationAdapter> safe = adapters == null ? List.of() : adapters;
        this.adapters = List.copyOf(safe);
        Path dir = manifestsDir;
        if (dir == null && localService != null) {
            dir = localService.getPaths().manifestsDir().resolve("consolidated");
        }
        if (dir == null) {
            dir = java.nio.file.Paths.get(System.getProperty("user.home", "."), ".evo",
                    "evolution-clean", "manifests", "consolidated");
        }
        this.manifestsDir = dir.toAbsolutePath().normalize();
    }

    public static UnifiedCleanService getInstance() {
        UnifiedCleanService current = instance;
        if (current == null) {
            synchronized (UnifiedCleanService.class) {
                current = instance;
                if (current == null) {
                    current = createDefault();
                    instance = current;
                }
            }
        }
        return current;
    }

    /** Test seam: replaces the process-wide singleton. Pass null to reset. */
    public static synchronized void setInstanceForTesting(UnifiedCleanService service) {
        instance = service;
    }

    private static UnifiedCleanService createDefault() {
        EvolutionCleanupPaths paths = EvolutionCleanupPaths.defaults();
        EvolutionCleanupService local = new EvolutionCleanupService(paths);
        List<CleanupApplicationAdapter> adapters = new ArrayList<>();
        adapters.add(resolveAdapter("DCODE", DCodeCodingHarnessAdapter.APPLICATION_ID,
                "evo.clean.dcode", "http://localhost:48080", "/api/v1/clean"));
        adapters.add(resolveAdapter("DSTUDIO", DStudioCodingHarnessAdapter.APPLICATION_ID,
                "evo.clean.dstudio", "http://localhost:48080", "/api/clean"));
        adapters.add(resolveEnrAdapter());
        return new UnifiedCleanService(local, adapters,
                paths.manifestsDir().resolve("consolidated"));
    }

    private static CleanupApplicationAdapter resolveAdapter(String application,
            String descriptorId, String propertyPrefix, String defaultUrl, String cleanPath) {
        String endpoint = System.getProperty(propertyPrefix + ".url", defaultUrl);
        String token = System.getProperty(propertyPrefix + ".token", "");
        int timeoutSeconds = 20;
        try {
            ConnectedApplicationRegistry registry = ConnectedApplicationRegistry
                    .getInstance();
            Optional<ConnectedApplicationDescriptor> descriptor =
                    registry.findApplication(descriptorId);
            if (descriptor.isPresent()) {
                Map<String, String> config = descriptor.get().getConnectionConfiguration();
                String configuredEndpoint = config.get("endpoint");
                if (configuredEndpoint != null && !configuredEndpoint.isBlank()) {
                    endpoint = configuredEndpoint.trim();
                }
                String configuredToken = config.get("authToken");
                if (configuredToken != null && !configuredToken.isBlank()
                        && token.isBlank()) {
                    token = configuredToken.trim();
                }
                String configuredTimeout = config.get("timeoutSeconds");
                if (configuredTimeout != null && !configuredTimeout.isBlank()) {
                    try {
                        timeoutSeconds = Math.max(1,
                                Integer.parseInt(configuredTimeout.trim()));
                    } catch (NumberFormatException ignored) {
                        // keep default
                    }
                }
            }
        } catch (Throwable ignored) {
            // registry unavailable: use configured defaults
        }
        String timeoutProperty = System.getProperty(propertyPrefix + ".timeoutSeconds");
        if (timeoutProperty != null && !timeoutProperty.isBlank()) {
            try {
                timeoutSeconds = Math.max(1, Integer.parseInt(timeoutProperty.trim()));
            } catch (NumberFormatException ignored) {
                // keep resolved timeout
            }
        }
        return new RemoteCleanupAdapter(application, endpoint, cleanPath, token,
                Duration.ofSeconds(timeoutSeconds));
    }

    private static CleanupApplicationAdapter resolveEnrAdapter() {
        int port = PortRegistry.EVO_ENR.getDefaultPort();
        try {
            java.util.OptionalInt resolved = ResourceManager.getInstance().getPort("ENR");
            if (resolved.isPresent()) {
                port = resolved.getAsInt();
            }
        } catch (Throwable ignored) {
            // convention default
        }
        String endpoint = System.getProperty("evo.clean.enr.url",
                "http://127.0.0.1:" + port);
        String token = System.getProperty("evo.clean.enr.token",
                System.getProperty("evo.enr.auth.token", ""));
        int timeoutSeconds = 20;
        String timeoutProperty = System.getProperty("evo.clean.enr.timeoutSeconds");
        if (timeoutProperty != null && !timeoutProperty.isBlank()) {
            try {
                timeoutSeconds = Math.max(1, Integer.parseInt(timeoutProperty.trim()));
            } catch (NumberFormatException ignored) {
                // keep default
            }
        }
        return new RemoteCleanupAdapter("ENR", endpoint, "/api/v1/clean", token,
                Duration.ofSeconds(timeoutSeconds));
    }

    public EvolutionCleanupService getLocalService() {
        return localService;
    }

    public List<CleanupApplicationAdapter> getAdapters() {
        return adapters;
    }

    public Path getManifestsDir() {
        return manifestsDir;
    }

    // ------------------------------------------------------------ preview

    public JSONObject preview(CleanScope scope) {
        return preview(scope, CleanProgressListener.NOOP);
    }

    public JSONObject preview(CleanScope scope, CleanProgressListener progress) {
        if (scope == null) {
            throw new IllegalArgumentException("scope is required");
        }
        CleanProgressListener listener = progress == null
                ? CleanProgressListener.NOOP : progress;
        long startedMs = System.currentTimeMillis();
        int totalSteps = adapters.size() + 3;
        int step = 0;
        emit(listener, step, totalSteps, "PLAN", "CLEAN preview started scope=" + scope.name()
                + " applications=" + applicationNames());
        String operationId = CleanJson.newOperationId();
        String generatedAt = Instant.now().toString();
        List<AppPreview> previews = new ArrayList<>();
        step = 1;
        long localStart = System.currentTimeMillis();
        final int localStep = step;
        final int finalTotal = totalSteps;
        emit(listener, step, totalSteps, EvolutionCleanupService.APPLICATION,
                "local Evolution CLEAN preview starting (database="
                        + (localService == null ? "unavailable" : localService.getPaths().databaseFile())
                        + ", workspace="
                        + (localService == null ? "unavailable" : localService.getPaths().workspaceRoot())
                        + ")");
        AppPreview local = previewLocal(scope, (s, t, stage, detail) ->
                emit(listener, localStep, finalTotal, EvolutionCleanupService.APPLICATION, detail));
        previews.add(local);
        emit(listener, step, totalSteps, EvolutionCleanupService.APPLICATION,
                "local Evolution preview " + local.status + " in "
                        + (System.currentTimeMillis() - localStart) + " ms"
                        + (local.error.isBlank() ? "" : " error=" + local.error));
        for (CleanupApplicationAdapter adapter : adapters) {
            step++;
            String app = adapter.application().toUpperCase(Locale.ROOT);
            String target = describeAdapter(adapter);
            long t0 = System.currentTimeMillis();
            emit(listener, step, totalSteps, app, "contacting CLEAN endpoint " + target);
            AppPreview remote = previewRemote(adapter, scope, false);
            previews.add(remote);
            emit(listener, step, totalSteps, app, "preview " + remote.status + " in "
                    + (System.currentTimeMillis() - t0) + " ms"
                    + (remote.error.isBlank() ? "" : " error=" + remote.error));
        }
        step = totalSteps - 1;
        emit(listener, step, totalSteps, "PLAN", "computing consolidated plan hash over "
                + previews.size() + " application preview(s)");
        String planHash = computeConsolidatedPlanHash(scope, previews);
        JSONObject preview = buildConsolidatedPreview(operationId, generatedAt, scope,
                planHash, previews);
        JSONObject manifest = baseManifest(operationId, scope, generatedAt, "PREVIEW");
        manifest.put("planHash", planHash);
        JSONArray apps = new JSONArray();
        for (AppPreview app : previews) {
            apps.put(app.toJson());
        }
        manifest.put("applications", apps);
        manifest.put("categories", preview.getJSONArray("categories"));
        emit(listener, totalSteps, totalSteps, "MANIFEST", "writing preview manifest "
                + manifestPath(operationId));
        writeManifest(operationId, manifest);
        emit(listener, totalSteps, totalSteps, "PLAN", "CLEAN preview complete status="
                + overallPreviewStatus(previews) + " in "
                + (System.currentTimeMillis() - startedMs) + " ms");
        return preview;
    }

    private String applicationNames() {
        StringBuilder names = new StringBuilder(EvolutionCleanupService.APPLICATION);
        for (CleanupApplicationAdapter adapter : adapters) {
            names.append(',').append(adapter.application().toUpperCase(Locale.ROOT));
        }
        return names.toString();
    }

    private static String describeAdapter(CleanupApplicationAdapter adapter) {
        if (adapter instanceof RemoteCleanupAdapter remote) {
            return remote.describeTarget();
        }
        return adapter.getClass().getSimpleName();
    }

    private static void emit(CleanProgressListener listener, int step, int total,
            String stage, String detail) {
        String line = String.format(Locale.ROOT, "[CLEAN] %s (%d/%d): %s",
                stage, step, Math.max(total, 0), detail);
        Log.log(line);
        if (listener != null) {
            try {
                listener.onProgress(step, total, stage, detail);
            } catch (RuntimeException ignored) {
                // progress listener failure must never abort CLEAN planning
            }
        }
    }

    private AppPreview previewLocal(CleanScope scope) {
        return previewLocal(scope, CleanProgressListener.NOOP);
    }

    private AppPreview previewLocal(CleanScope scope, CleanProgressListener progress) {
        AppPreview app = new AppPreview();
        app.application = EvolutionCleanupService.APPLICATION;
        if (localService == null) {
            app.status = "UNAVAILABLE";
            app.error = "Evolution-owned CLEAN service is unavailable";
            return app;
        }
        try {
            JSONObject raw = localService.preview(scope, progress);
            JSONObject normalized = CleanJson.normalizePreview(raw,
                    EvolutionCleanupService.APPLICATION);
            app.status = STATUS_PREVIEW_READY;
            app.operationId = normalized.optString("operationId", "");
            app.planHash = normalized.optString("planHash", "");
            app.manifestPath = localService.manifestPath(app.operationId).toString();
            app.preview = normalized;
        } catch (RuntimeException e) {
            app.status = classifyLocalFailure(e);
            app.error = safeMessage(e);
        }
        return app;
    }

    private AppPreview previewRemote(CleanupApplicationAdapter adapter, CleanScope scope,
            boolean recheck) {
        AppPreview app = new AppPreview();
        app.application = adapter.application().toUpperCase(Locale.ROOT);
        try {
            JSONObject raw = adapter.preview(scope);
            JSONObject normalized = CleanJson.normalizePreview(raw, app.application);
            app.status = STATUS_PREVIEW_READY;
            app.operationId = normalized.optString("operationId", "");
            app.planHash = normalized.optString("planHash", "");
            app.preview = normalized;
        } catch (CleanupAdapterException e) {
            app.status = e.status();
            app.error = safeMessage(e);
        } catch (RuntimeException e) {
            app.status = "FAILED";
            app.error = safeMessage(e);
        }
        return app;
    }

    private static String classifyLocalFailure(RuntimeException e) {
        String message = safeMessage(e).toLowerCase(Locale.ROOT);
        if (message.contains("unavailable") || message.contains("database")) {
            return "UNAVAILABLE";
        }
        return "FAILED";
    }

    private JSONObject buildConsolidatedPreview(String operationId, String generatedAt,
            CleanScope scope, String planHash, List<AppPreview> previews) {
        JSONObject root = new JSONObject();
        root.put("application", APPLICATION);
        root.put("operationId", operationId);
        root.put("generatedAt", generatedAt);
        root.put("scope", scope.name());
        root.put("settingsRetention", CleanJson.SETTINGS_RETENTION);
        root.put("planHash", planHash);
        root.put("status", overallPreviewStatus(previews));
        root.put("distributedAtomicity", false);
        JSONArray apps = new JSONArray();
        for (AppPreview app : previews) {
            apps.put(app.toJson());
        }
        root.put("applications", apps);
        root.put("categories", flattenCategories(previews, null, scope));
        return root;
    }

    private static String overallPreviewStatus(List<AppPreview> previews) {
        boolean allReady = !previews.isEmpty();
        boolean anyReady = false;
        boolean allUnavailable = !previews.isEmpty();
        boolean allBlocked = !previews.isEmpty();
        for (AppPreview app : previews) {
            boolean ready = STATUS_PREVIEW_READY.equals(app.status);
            allReady &= ready;
            anyReady |= ready;
            allUnavailable &= "UNAVAILABLE".equals(app.status);
            allBlocked &= "BLOCKED".equals(app.status);
        }
        if (allReady) {
            return "READY";
        }
        if (anyReady) {
            return "PARTIAL";
        }
        if (allUnavailable) {
            return "UNAVAILABLE";
        }
        if (allBlocked) {
            return "BLOCKED";
        }
        return "FAILED";
    }

    private static String computeConsolidatedPlanHash(CleanScope scope,
            List<AppPreview> previews) {
        List<String> lines = new ArrayList<>();
        for (AppPreview app : previews) {
            String line = app.application + "|" + app.status + "|"
                    + (STATUS_PREVIEW_READY.equals(app.status) ? app.planHash : "");
            lines.add(line);
        }
        lines.sort(String::compareTo);
        String payload = scope.name() + "\n" + String.join("\n", lines);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            return Integer.toHexString(payload.hashCode());
        }
    }

    // ------------------------------------------------------------ execute

    public JSONObject execute(String operationId, CleanScope scope, boolean confirm,
            String expectedPlanHash) {
        return execute(operationId, scope, confirm, expectedPlanHash,
                CleanProgressListener.NOOP);
    }

    public JSONObject execute(String operationId, CleanScope scope, boolean confirm,
            String expectedPlanHash, CleanProgressListener progress) {
        CleanProgressListener listener = progress == null
                ? CleanProgressListener.NOOP : progress;
        CleanJson.validateOperationId(operationId);
        if (scope == null) {
            throw new IllegalArgumentException("scope is required");
        }
        if (!confirm) {
            throw new IllegalArgumentException(
                    "CLEAN execution requires explicit confirmation (confirm=true)");
        }
        Path manifestFile = manifestPath(operationId);
        if (!Files.isRegularFile(manifestFile)) {
            throw new IllegalStateException("Unknown CLEAN preview/manifest: "
                    + operationId);
        }
        JSONObject existing = readManifestObject(manifestFile);
        if (!APPLICATION.equals(existing.optString("application", ""))) {
            throw new IllegalStateException("CLEAN manifest application mismatch: "
                    + operationId);
        }
        String storedScope = existing.optString("scope", "");
        if (!scope.name().equals(storedScope)) {
            throw new IllegalStateException("CLEAN manifest scope mismatch: expected "
                    + storedScope + " but request was " + scope.name());
        }
        String storedPlanHash = existing.optString("planHash", "");
        if (expectedPlanHash != null && !expectedPlanHash.isBlank()
                && !expectedPlanHash.equals(storedPlanHash)) {
            throw new IllegalStateException("CLEAN plan hash mismatch: the supplied "
                    + "plan does not match the persisted preview; stale plans are "
                    + "never executed");
        }
        String storedStatus = existing.optString("status", "");
        JSONObject priorFinal = existing.optJSONObject("result");
        if ("SUCCESS".equals(storedStatus) && priorFinal != null) {
            return new JSONObject(priorFinal.toString());
        }

        Map<String, AppPreview> storedPreviews = new LinkedHashMap<>();
        JSONArray storedApps = existing.optJSONArray("applications");
        if (storedApps != null) {
            for (int i = 0; i < storedApps.length(); i++) {
                JSONObject node = storedApps.optJSONObject(i);
                if (node == null) {
                    continue;
                }
                AppPreview preview = AppPreview.fromJson(node,
                        node.optString("application", ""));
                if (!preview.application.isBlank()) {
                    storedPreviews.put(preview.application.toUpperCase(Locale.ROOT),
                            preview);
                }
            }
        }
        Map<String, AppResult> priorResults = new LinkedHashMap<>();
        JSONArray storedResults = existing.optJSONArray("results");
        if (storedResults != null) {
            for (int i = 0; i < storedResults.length(); i++) {
                JSONObject node = storedResults.optJSONObject(i);
                if (node == null) {
                    continue;
                }
                AppResult result = AppResult.fromJson(node);
                if (!result.application.isBlank()) {
                    priorResults.put(result.application.toUpperCase(Locale.ROOT), result);
                }
            }
        }
        boolean retry = !priorResults.isEmpty();

        String startedAt = Instant.now().toString();
        JSONObject running = baseManifest(operationId, scope, startedAt, "RUNNING");
        running.put("planHash", storedPlanHash);
        running.put("applications", storedApps == null ? new JSONArray() : storedApps);
        if (storedResults != null) {
            running.put("results", storedResults);
        }
        writeManifest(operationId, running);

        List<String> appOrder = new ArrayList<>();
        appOrder.add(EvolutionCleanupService.APPLICATION);
        for (CleanupApplicationAdapter adapter : adapters) {
            String name = adapter.application().toUpperCase(Locale.ROOT);
            if (!appOrder.contains(name)) {
                appOrder.add(name);
            }
        }
        for (String storedName : storedPreviews.keySet()) {
            if (!appOrder.contains(storedName)) {
                appOrder.add(storedName);
            }
        }

        Map<String, AppResult> byApp = new LinkedHashMap<>();
        Map<String, PreparedApp> prepared = new LinkedHashMap<>();
        boolean staleFound = false;
        String staleApp = "";
        long executeStartMs = System.currentTimeMillis();
        int totalSteps = 2 + appOrder.size() * 2;
        int step = 1;
        emit(listener, 0, totalSteps, "EXECUTE", "CLEAN execute started operation="
                + operationId + " scope=" + scope.name() + " applications=" + appOrder);
        for (String appName : appOrder) {
            final int currentStep = step;
            final int finalTotal = totalSteps;
            AppPreview storedPreview = storedPreviews.get(appName);
            AppResult prior = priorResults.get(appName);
            if (prior != null && "SUCCESS".equals(prior.status)) {
                emit(listener, step, totalSteps, appName,
                        "already completed in this operation — reusing prior result");
                byApp.put(appName, prior);
                continue;
            }
            if (storedPreview == null) {
                AppResult missing = baseResult(appName, null, null);
                missing.status = "UNAVAILABLE";
                missing.error = appName
                        + " was not part of the previewed CLEAN operation";
                byApp.put(appName, missing);
                continue;
            }
            if (!STATUS_PREVIEW_READY.equals(storedPreview.status)) {
                AppResult blocked = baseResult(appName, storedPreview, null);
                blocked.status = storedPreview.status;
                blocked.error = storedPreview.error.isBlank()
                        ? appName + " was not available during CLEAN preview; "
                                + "run a new CLEAN preview before cleaning it"
                        : storedPreview.error;
                byApp.put(appName, blocked);
                continue;
            }
            CleanupApplicationAdapter adapter = findAdapter(appName);
            boolean local = EvolutionCleanupService.APPLICATION.equals(appName);
            long liveStart = System.currentTimeMillis();
            emit(listener, step, totalSteps, appName, local
                    ? "live re-preview of local EVOLUTION state before deletion"
                    : "live re-preview via " + describeAdapter(adapter));
            AppPreview live = local ? previewLocal(scope, (s, t, stage, detail) ->
                    emit(listener, currentStep, finalTotal, appName, detail))
                    : previewRemote(adapter, scope, true);
            emit(listener, step, totalSteps, appName, "live re-preview " + live.status
                    + " in " + (System.currentTimeMillis() - liveStart) + " ms"
                    + (live.error.isBlank() ? "" : " error=" + live.error));
            step++;
            if (!STATUS_PREVIEW_READY.equals(live.status)) {
                AppResult unavailable = baseResult(appName, storedPreview, live);
                unavailable.status = live.status;
                unavailable.error = "Live re-preview unavailable: " + live.error;
                byApp.put(appName, unavailable);
                continue;
            }
            String targetOperationId;
            boolean stale;
            if (!retry) {
                stale = !live.planHash.equals(storedPreview.planHash);
                targetOperationId = storedPreview.operationId;
            } else {
                Set<String> previewedDeletes = deleteKeys(storedPreview.preview);
                Set<String> liveDeletes = deleteKeys(live.preview);
                stale = !previewedDeletes.containsAll(liveDeletes);
                targetOperationId = live.operationId;
            }
            if (stale) {
                AppResult blocked = baseResult(appName, storedPreview, live);
                blocked.status = "BLOCKED";
                blocked.error = "Stale CLEAN preview: live plan changed or contains "
                        + "deletions not present in the previewed plan; execution "
                        + "blocked. Run a new CLEAN preview.";
                byApp.put(appName, blocked);
                staleFound = true;
                staleApp = appName;
                continue;
            }
            prepared.put(appName, new PreparedApp(appName, scope, storedPreview,
                    live, targetOperationId, adapter, local));
        }
        if (staleFound) {
            for (PreparedApp app : prepared.values()) {
                AppResult blocked = baseResult(app.appName, app.storedPreview,
                        app.live);
                blocked.status = "BLOCKED";
                blocked.error = "CLEAN operation blocked: stale preview for "
                        + staleApp + "; no deletions were executed. Run a new "
                        + "CLEAN preview.";
                byApp.put(app.appName, blocked);
            }
            prepared.clear();
        } else {
            for (PreparedApp app : prepared.values()) {
                final int currentStep = step;
                final int finalTotal = totalSteps;
                long appStart = System.currentTimeMillis();
                emit(listener, step, totalSteps, app.appName,
                        "executing CLEAN operation=" + app.targetOperationId);
                AppResult appResult = executePrepared(app, (s, t, stage, detail) ->
                        emit(listener, currentStep, finalTotal, app.appName, detail));
                byApp.put(app.appName, appResult);
                emit(listener, step, totalSteps, app.appName, "execution status="
                        + appResult.status + " in "
                        + (System.currentTimeMillis() - appStart) + " ms"
                        + (appResult.error.isBlank() ? "" : " error=" + appResult.error));
                step++;
            }
        }
        List<AppResult> results = new ArrayList<>();
        for (String appName : appOrder) {
            AppResult result = byApp.get(appName);
            if (result != null) {
                results.add(result);
            }
        }

        String overall = overallExecutionStatus(results);
        String executedAt = Instant.now().toString();
        JSONObject response = new JSONObject();
        response.put("application", APPLICATION);
        response.put("operationId", operationId);
        response.put("scope", scope.name());
        response.put("executedAt", executedAt);
        response.put("status", overall);
        response.put("settingsRetention", CleanJson.SETTINGS_RETENTION);
        response.put("planHash", storedPlanHash);
        response.put("manifestPath", manifestFile.toAbsolutePath().normalize().toString());
        response.put("distributedAtomicity", false);
        JSONArray appResults = new JSONArray();
        for (AppResult result : results) {
            appResults.put(result.toJson());
        }
        response.put("applications", appResults);
        response.put("categories", flattenResultCategories(results, storedPreviews,
                scope));

        JSONObject finalManifest = baseManifest(operationId, scope, executedAt, overall);
        finalManifest.put("planHash", storedPlanHash);
        finalManifest.put("applications", storedApps == null ? new JSONArray()
                : storedApps);
        finalManifest.put("results", appResults);
        finalManifest.put("categories", response.getJSONArray("categories"));
        finalManifest.put("result", response);
        finalManifest.put("distributedAtomicity", false);
        emit(listener, totalSteps, totalSteps, "MANIFEST",
                "writing final CLEAN manifest " + manifestFile);
        writeManifest(operationId, finalManifest);
        emit(listener, totalSteps, totalSteps, "EXECUTE", "CLEAN execute complete status="
                + overall + " in " + (System.currentTimeMillis() - executeStartMs) + " ms");
        return response;
    }

    private static final class PreparedApp {
        final String appName;
        final CleanScope scope;
        final AppPreview storedPreview;
        final AppPreview live;
        final String targetOperationId;
        final CleanupApplicationAdapter adapter;
        final boolean local;

        PreparedApp(String appName, CleanScope scope, AppPreview storedPreview,
                AppPreview live, String targetOperationId,
                CleanupApplicationAdapter adapter, boolean local) {
            this.appName = appName;
            this.scope = scope;
            this.storedPreview = storedPreview;
            this.live = live;
            this.targetOperationId = targetOperationId;
            this.adapter = adapter;
            this.local = local;
        }
    }

    private AppResult baseResult(String appName, AppPreview storedPreview,
            AppPreview live) {
        AppResult result = new AppResult();
        result.application = appName;
        result.operationId = storedPreview == null ? "" : storedPreview.operationId;
        result.planHash = storedPreview == null ? "" : storedPreview.planHash;
        result.manifestPath = storedPreview == null ? "" : storedPreview.manifestPath;
        result.executedAt = Instant.now().toString();
        AppPreview source = live != null ? live : storedPreview;
        if (source != null && source.preview != null) {
            result.categories = source.preview.optJSONArray("categories");
            if (result.categories == null) {
                result.categories = new JSONArray();
            }
        }
        return result;
    }

    private AppResult executePrepared(PreparedApp prepared) {
        return executePrepared(prepared, CleanProgressListener.NOOP);
    }

    private AppResult executePrepared(PreparedApp prepared,
            CleanProgressListener progress) {
        CleanProgressListener listener = progress == null
                ? CleanProgressListener.NOOP : progress;
        AppResult result = baseResult(prepared.appName, prepared.storedPreview,
                prepared.live);
        result.planHash = prepared.live.planHash;
        result.operationId = prepared.targetOperationId;
        result.manifestPath = "";
        result.executedAt = Instant.now().toString();
        try {
            JSONObject raw;
            if (prepared.local) {
                raw = localService.execute(prepared.targetOperationId, prepared.scope,
                        true, listener);
            } else {
                if (prepared.adapter == null) {
                    result.status = "UNAVAILABLE";
                    result.error = prepared.appName
                            + " CLEAN adapter is not available";
                    return result;
                }
                raw = prepared.adapter.execute(prepared.targetOperationId,
                        prepared.scope, true);
            }
            JSONObject normalized = CleanJson.normalizeExecutionResult(raw,
                    prepared.appName, prepared.targetOperationId);
            result.status = normalized.optString("status", "FAILED");
            result.operationId = normalized.optString("operationId",
                    prepared.targetOperationId);
            result.manifestPath = normalized.optString("manifestPath", "");
            result.executedAt = normalized.optString("executedAt", result.executedAt);
            result.items = normalized.optJSONArray("items") == null
                    ? new JSONArray() : normalized.optJSONArray("items");
        } catch (CleanupAdapterException e) {
            result.status = e.status();
            result.error = safeMessage(e);
        } catch (IllegalArgumentException e) {
            result.status = "BLOCKED";
            result.error = safeMessage(e);
        } catch (IllegalStateException e) {
            String message = safeMessage(e);
            result.status = message.toLowerCase(Locale.ROOT).contains("stale")
                    || message.toLowerCase(Locale.ROOT).contains("mismatch")
                    ? "BLOCKED" : "FAILED";
            result.error = message;
        } catch (RuntimeException e) {
            result.status = "FAILED";
            result.error = safeMessage(e);
        }
        return result;
    }

    private CleanupApplicationAdapter findAdapter(String appName) {
        for (CleanupApplicationAdapter adapter : adapters) {
            if (adapter.application().equalsIgnoreCase(appName)) {
                return adapter;
            }
        }
        return null;
    }

    private static Set<String> deleteKeys(JSONObject preview) {
        Set<String> keys = new LinkedHashSet<>();
        if (preview == null) {
            return keys;
        }
        JSONArray categories = preview.optJSONArray("categories");
        if (categories == null) {
            return keys;
        }
        for (int c = 0; c < categories.length(); c++) {
            JSONObject category = categories.optJSONObject(c);
            if (category == null) {
                continue;
            }
            JSONArray items = category.optJSONArray("items");
            if (items == null) {
                continue;
            }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                if (!"DELETE".equalsIgnoreCase(item.optString("action", ""))) {
                    continue;
                }
                keys.add(category.optString("category", "") + "|"
                        + item.optString("subCategory", "") + "|"
                        + item.optString("id", item.optString("objectId", "")) + "|"
                        + item.optString("location", ""));
            }
        }
        return keys;
    }

    private static String overallExecutionStatus(List<AppResult> results) {
        if (results.isEmpty()) {
            return "FAILED";
        }
        boolean allSuccess = true;
        boolean allUnavailable = true;
        boolean allBlocked = true;
        boolean anySuccess = false;
        boolean anyFailed = false;
        boolean anyUnavailable = false;
        for (AppResult result : results) {
            String status = result.status == null ? "FAILED" : result.status;
            allSuccess &= "SUCCESS".equals(status);
            allUnavailable &= "UNAVAILABLE".equals(status);
            allBlocked &= "BLOCKED".equals(status);
            anySuccess |= "SUCCESS".equals(status);
            anyFailed |= "FAILED".equals(status);
            anyUnavailable |= "UNAVAILABLE".equals(status);
        }
        if (allSuccess) {
            return "SUCCESS";
        }
        if (anySuccess) {
            return "PARTIAL_SUCCESS";
        }
        if (allUnavailable) {
            return "UNAVAILABLE";
        }
        if (allBlocked) {
            return "BLOCKED";
        }
        if (anyFailed) {
            return "FAILED";
        }
        if (anyUnavailable) {
            return "UNAVAILABLE";
        }
        return "BLOCKED";
    }

    // ------------------------------------------------------------ manifests

    public JSONObject listManifests() {
        JSONArray arr = new JSONArray();
        if (Files.isDirectory(manifestsDir)) {
            List<JSONObject> summaries = new ArrayList<>();
            try (Stream<Path> stream = Files.list(manifestsDir)) {
                for (Path file : stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".json"))
                        .toList()) {
                    try {
                        JSONObject manifest = new JSONObject(Files.readString(file,
                                StandardCharsets.UTF_8));
                        JSONObject summary = new JSONObject();
                        String operationId = manifest.optString("operationId",
                                file.getFileName().toString().replaceFirst("\\.json$", ""));
                        summary.put("operationId", operationId);
                        summary.put("application", manifest.optString("application",
                                APPLICATION));
                        summary.put("timestamp", manifest.optString("timestamp",
                                manifest.optString("generatedAt", "")));
                        summary.put("scope", manifest.optString("scope", ""));
                        summary.put("status", manifest.optString("status", ""));
                        summary.put("manifestPath",
                                file.toAbsolutePath().normalize().toString());
                        summary.put("planHash", manifest.optString("planHash", ""));
                        JSONArray results = manifest.optJSONArray("results");
                        int toDelete = 0;
                        int failed = 0;
                        if (results != null) {
                            for (int i = 0; i < results.length(); i++) {
                                JSONObject app = results.optJSONObject(i);
                                if (app == null) {
                                    continue;
                                }
                                JSONArray items = app.optJSONArray("items");
                                if (items == null) {
                                    continue;
                                }
                                for (int j = 0; j < items.length(); j++) {
                                    JSONObject item = items.optJSONObject(j);
                                    if (item == null) {
                                        continue;
                                    }
                                    if ("DELETE".equalsIgnoreCase(
                                            item.optString("action", ""))) {
                                        toDelete++;
                                    }
                                    if ("FAILED".equalsIgnoreCase(
                                            item.optString("result", ""))) {
                                        failed++;
                                    }
                                }
                            }
                        }
                        summary.put("toDelete", toDelete);
                        summary.put("failed", failed);
                        JSONArray applications = new JSONArray();
                        JSONArray storedApps = manifest.optJSONArray("applications");
                        if (storedApps != null) {
                            for (int i = 0; i < storedApps.length(); i++) {
                                JSONObject app = storedApps.optJSONObject(i);
                                if (app != null) {
                                    JSONObject appSummary = new JSONObject();
                                    appSummary.put("application",
                                            app.optString("application", ""));
                                    appSummary.put("status", app.optString("status", ""));
                                    appSummary.put("operationId",
                                            app.optString("operationId", ""));
                                    applications.put(appSummary);
                                }
                            }
                        }
                        summary.put("applications", applications);
                        summaries.add(summary);
                    } catch (Exception ignored) {
                        // ignore unreadable manifest in listing
                    }
                }
            } catch (IOException ignored) {
                // listing returns whatever is readable
            }
            summaries.sort(Comparator
                    .comparing((JSONObject o) -> o.optString("timestamp", ""))
                    .thenComparing(o -> o.optString("operationId", "")).reversed());
            for (JSONObject summary : summaries) {
                arr.put(summary);
            }
        }
        JSONObject out = new JSONObject();
        out.put("application", APPLICATION);
        out.put("manifests", arr);
        return out;
    }

    public Optional<JSONObject> findManifest(String operationId) {
        try {
            CleanJson.validateOperationId(operationId);
            Path file = manifestPath(operationId);
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            return Optional.of(readManifestObject(file));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Reads the individual manifest for one participating application of a
     * consolidated operation (Evolution-local manifest or remote app manifest).
     */
    public JSONObject readApplicationManifest(String operationId, String application) {
        CleanJson.validateOperationId(operationId);
        if (application == null || application.isBlank()) {
            throw new IllegalArgumentException("application is required");
        }
        JSONObject manifest = findManifest(operationId)
                .orElseThrow(() -> new IllegalStateException(
                        "Unknown CLEAN manifest: " + operationId));
        String appName = application.trim().toUpperCase(Locale.ROOT);
        String appOperationId = "";
        JSONArray results = manifest.optJSONArray("results");
        if (results != null) {
            for (int i = 0; i < results.length(); i++) {
                JSONObject app = results.optJSONObject(i);
                if (app != null && appName.equalsIgnoreCase(
                        app.optString("application", ""))) {
                    appOperationId = app.optString("operationId", "");
                    if (!appOperationId.isBlank()) {
                        break;
                    }
                }
            }
        }
        if (appOperationId.isBlank()) {
            JSONArray apps = manifest.optJSONArray("applications");
            if (apps != null) {
                for (int i = 0; i < apps.length(); i++) {
                    JSONObject app = apps.optJSONObject(i);
                    if (app != null && appName.equalsIgnoreCase(
                            app.optString("application", ""))) {
                        appOperationId = app.optString("operationId", "");
                        if (!appOperationId.isBlank()) {
                            break;
                        }
                    }
                }
            }
        }
        if (appOperationId.isBlank()) {
            throw new IllegalStateException("No manifest recorded for application "
                    + appName + " in operation " + operationId);
        }
        if (EvolutionCleanupService.APPLICATION.equals(appName)) {
            Optional<JSONObject> local = localService == null ? Optional.empty()
                    : localService.findManifestObject(appOperationId);
            if (local.isEmpty()) {
                throw new IllegalStateException("Evolution CLEAN manifest not found: "
                        + appOperationId);
            }
            return local.get();
        }
        CleanupApplicationAdapter adapter = findAdapter(appName);
        if (adapter == null) {
            throw new IllegalStateException("No CLEAN adapter for application "
                    + appName);
        }
        try {
            return adapter.readManifest(appOperationId);
        } catch (CleanupAdapterException e) {
            throw new IllegalStateException(appName + " manifest unavailable ("
                    + e.status() + "): " + e.getMessage(), e);
        }
    }

    public Path manifestPath(String operationId) {
        CleanJson.validateOperationId(operationId);
        return manifestsDir.resolve(operationId + ".json");
    }

    // ------------------------------------------------------------ helpers

    private JSONObject baseManifest(String operationId, CleanScope scope, String timestamp,
            String status) {
        JSONObject root = new JSONObject();
        root.put("schemaVersion", CleanJson.SCHEMA_VERSION);
        root.put("application", APPLICATION);
        root.put("operationId", operationId);
        root.put("timestamp", timestamp);
        root.put("generatedAt", timestamp);
        root.put("scope", scope.name());
        root.put("status", status);
        root.put("settingsRetention", CleanJson.SETTINGS_RETENTION);
        root.put("distributedAtomicity", false);
        return root;
    }

    private JSONObject readManifestObject(Path file) {
        try {
            return new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Invalid CLEAN manifest " + file + ": "
                    + e.getMessage(), e);
        }
    }

    private void writeManifest(String operationId, JSONObject manifest) {
        Path target = manifestsDir.resolve(operationId + ".json");
        Path tmp = manifestsDir.resolve(operationId + ".json.tmp");
        try {
            Files.createDirectories(manifestsDir);
            Files.writeString(tmp, manifest.toString(2), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to persist CLEAN manifest: "
                    + e.getMessage(), e);
        }
    }

    private static JSONArray flattenCategories(List<AppPreview> previews,
            Map<String, AppResult> resultStatus, CleanScope scope) {
        JSONArray rows = new JSONArray();
        for (AppPreview app : previews) {
            Map<String, JSONObject> byCategory = new LinkedHashMap<>();
            if (STATUS_PREVIEW_READY.equals(app.status) && app.preview != null) {
                JSONArray categories = app.preview.optJSONArray("categories");
                if (categories != null) {
                    for (int i = 0; i < categories.length(); i++) {
                        JSONObject category = categories.optJSONObject(i);
                        if (category != null) {
                            byCategory.put(category.optString("category", ""), category);
                        }
                    }
                }
            }
            String status = app.status;
            String error = app.error;
            if (resultStatus != null && resultStatus.containsKey(app.application)) {
                status = resultStatus.get(app.application).status;
                error = resultStatus.get(app.application).error;
            }
            for (CleanCategory category : CleanCategory.values()) {
                if (!scope.includes(category)) {
                    continue;
                }
                JSONObject source = byCategory.get(category.name());
                JSONObject row = source == null ? CleanJson.emptyCategory(category.name())
                        : new JSONObject(source.toString());
                row.put("application", app.application);
                row.put("status", status);
                row.put("error", error == null ? "" : error);
                rows.put(row);
            }
        }
        return rows;
    }

    private static JSONArray flattenResultCategories(List<AppResult> results,
            Map<String, AppPreview> storedPreviews, CleanScope scope) {
        JSONArray rows = new JSONArray();
        for (AppResult result : results) {
            Map<String, JSONObject> byCategory = new LinkedHashMap<>();
            JSONArray categories = result.categories;
            if (categories == null || categories.length() == 0) {
                AppPreview stored = storedPreviews.get(result.application);
                if (stored != null && stored.preview != null) {
                    categories = stored.preview.optJSONArray("categories");
                }
            }
            if (categories != null) {
                for (int i = 0; i < categories.length(); i++) {
                    JSONObject category = categories.optJSONObject(i);
                    if (category != null) {
                        byCategory.put(category.optString("category", ""), category);
                    }
                }
            }
            for (CleanCategory category : CleanCategory.values()) {
                if (!scope.includes(category)) {
                    continue;
                }
                JSONObject source = byCategory.get(category.name());
                JSONObject row = source == null ? CleanJson.emptyCategory(category.name())
                        : new JSONObject(source.toString());
                row.put("application", result.application);
                row.put("status", result.status);
                row.put("error", result.error == null ? "" : result.error);
                rows.put(row);
            }
        }
        return rows;
    }

    private static String safeMessage(Throwable error) {
        if (error == null) {
            return "";
        }
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return message;
    }
}
