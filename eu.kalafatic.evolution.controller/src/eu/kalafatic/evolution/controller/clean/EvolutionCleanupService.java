package eu.kalafatic.evolution.controller.clean;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Single authoritative CLEAN implementation for Evolution-owned persistent data.
 *
 * <p>It inspects the existing Evolution SQLite store ({@code data/evolution.db}), the
 * Evolution workspace shared directories and Evolution-owned metadata/config files. It
 * never deletes source repositories, Git working trees or user files, and it never
 * directly deletes model files: EVO model ownership is delegated to ENR and non-EVO
 * models are always preserved.</p>
 */
public final class EvolutionCleanupService {

    public static final String APPLICATION = "EVOLUTION";

    private static final long STALE_TEMP_MS = 60_000L;
    private static final long ACTIVE_SESSION_WINDOW_MS = 24L * 60L * 60L * 1000L;

    private static final Set<String> TERMINAL_SESSION_STATUSES = Set.of(
            "TERMINATED", "EXPIRED", "COMPLETED", "FAILED", "CANCELLED",
            "ABORTED", "ENDED", "LOGOUT");

    private static final List<String> PROJECT_CHILD_TABLES = List.of(
            "project_components", "architectural_decisions", "known_issues",
            "implementation_history", "build_results", "test_results");

    private static final class Item {
        final String category;
        final String subCategory;
        final String id;
        final String location;
        final String reason;
        final long sizeBytes;
        final long updatedAtMillis;
        final CleanAction action;
        boolean directory;
        String table;
        String keyColumn;
        Object keyValue;
        Path path;
        Path allowedRoot;
        String result = "";
        String failureReason = "";

        Item(String category, String subCategory, String id, String location,
                long sizeBytes, long updatedAtMillis, CleanAction action, String reason) {
            this.category = category == null ? "" : category;
            this.subCategory = subCategory == null ? "" : subCategory;
            this.id = id == null ? "" : id;
            this.location = location == null ? "" : location;
            this.sizeBytes = Math.max(0L, sizeBytes);
            this.updatedAtMillis = Math.max(0L, updatedAtMillis);
            this.action = action == null ? CleanAction.EXCLUDE : action;
            this.reason = reason == null ? "" : reason;
        }

        boolean isDelete() {
            return action == CleanAction.DELETE;
        }
    }

    private static final class Plan {
        final String scope;
        final List<Item> items = new ArrayList<>();
        final Set<String> locations = new HashSet<>();
        String planHash = "";

        Plan(String scope) {
            this.scope = scope;
        }
    }

    private static final class SessionData {
        final Map<String, String> authSessionStatus = new LinkedHashMap<>();
        final Map<String, String> authSessionDates = new LinkedHashMap<>();
        final Map<String, String> cognitiveStatus = new LinkedHashMap<>();
        final Map<String, Long> cognitiveUpdated = new LinkedHashMap<>();
        final Map<String, String> cognitiveProjectRef = new LinkedHashMap<>();
        final Set<String> activeSessionIds = new LinkedHashSet<>();
        final Set<String> staleAuthSessionIds = new LinkedHashSet<>();
        final Set<String> activeProjectRefs = new LinkedHashSet<>();
    }

    private static final class ProjectData {
        final Map<Long, CleanAction> actions = new HashMap<>();
        final Map<Long, String> names = new HashMap<>();
        final Map<Long, String> roots = new HashMap<>();
    }

    private EvolutionCleanupPaths paths;

    public EvolutionCleanupService(EvolutionCleanupPaths paths) {
        this.paths = paths == null ? EvolutionCleanupPaths.defaults() : paths;
    }

    public EvolutionCleanupPaths getPaths() {
        return paths;
    }

    // ------------------------------------------------------------ public API

    /** Read-only discovery and plan; persists an immutable PREVIEW manifest. */
    public JSONObject preview(CleanScope scope) {
        return preview(scope, CleanProgressListener.NOOP);
    }

    /** Detailed-progress overload used by the unified CLEAN coordinator. */
    public JSONObject preview(CleanScope scope, CleanProgressListener progress) {
        if (scope == null) {
            throw new IllegalArgumentException("scope is required");
        }
        CleanProgressListener listener = progress == null
                ? CleanProgressListener.NOOP : progress;
        String operationId = CleanJson.newOperationId();
        String generatedAt = Instant.now().toString();
        Plan plan = buildPlan(scope, listener);
        plan.planHash = computePlanHash(plan);
        JSONObject preview = buildPreviewJson(operationId, generatedAt, plan);
        JSONObject manifest = buildManifest(operationId, scope, generatedAt, "PREVIEW",
                plan, true, countDeletes(plan));
        manifest.put("generatedAt", generatedAt);
        manifest.put("planHash", plan.planHash);
        manifest.put("entries", manifestEntries(plan, false));
        writeManifest(operationId, manifest);
        return preview;
    }

    /**
     * Executes a previously previewed operation after {@code confirm == true}. Live
     * state is re-planned and compared with the persisted preview plan hash; a changed
     * plan is rejected as stale. Deletions are idempotent and verified afterwards.
     */
    public JSONObject execute(String operationId, CleanScope scope, boolean confirm) {
        return execute(operationId, scope, confirm, CleanProgressListener.NOOP);
    }

    public JSONObject execute(String operationId, CleanScope scope, boolean confirm,
            CleanProgressListener progress) {
        CleanProgressListener listener = progress == null
                ? CleanProgressListener.NOOP : progress;
        CleanJson.validateOperationId(operationId);
        if (scope == null) {
            throw new IllegalArgumentException("scope is required");
        }
        if (!confirm) {
            throw new IllegalArgumentException("CLEAN execution requires explicit confirm=true");
        }
        Path manifestFile = manifestPath(operationId);
        if (!Files.isRegularFile(manifestFile)) {
            throw new IllegalStateException("Unknown CLEAN preview/manifest: " + operationId);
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
        if ("COMPLETED".equals(existing.optString("status", ""))) {
            return completedResultFromManifest(operationId, manifestFile, existing);
        }
        Plan plan = buildPlan(scope, listener);
        plan.planHash = computePlanHash(plan);
        String previewHash = existing.optString("planHash", "");
        if (!previewHash.isBlank() && !previewHash.equals(plan.planHash)) {
            throw new IllegalStateException("Stale CLEAN preview: live plan changed "
                    + "(plan hash mismatch); execute blocked. Run a new CLEAN preview.");
        }
        String startedAt = Instant.now().toString();
        JSONObject running = buildManifest(operationId, scope, startedAt, "RUNNING",
                plan, false, countDeletes(plan));
        running.put("planHash", plan.planHash);
        running.put("entries", manifestEntries(plan, false));
        writeManifest(operationId, running);

        List<Item> deleteItems = new ArrayList<>();
        for (Item item : plan.items) {
            if (item.isDelete()) {
                deleteItems.add(item);
            }
        }
        List<Item> dbDeletes = new ArrayList<>();
        List<Item> fsDeletes = new ArrayList<>();
        for (Item item : deleteItems) {
            if (item.table != null) {
                dbDeletes.add(item);
            } else if (item.path != null) {
                fsDeletes.add(item);
            }
        }

        listener.onProgress(0, 0, "EVOLUTION",
                "executing local CLEAN: dbDeletes=" + dbDeletes.size()
                        + " filesystemDeletes=" + fsDeletes.size());
        Set<Item> dbDeleted = new HashSet<>();
        Set<Item> failed = new HashSet<>();
        Map<Item, String> failures = new HashMap<>();
        boolean dbOk = true;
        if (!dbDeletes.isEmpty()) {
            Path db = paths.databaseFile();
            if (db == null || !Files.isRegularFile(db)) {
                dbOk = false;
                for (Item item : dbDeletes) {
                    failed.add(item);
                    failures.put(item, "Evolution database is unavailable");
                }
            } else {
                try (Connection conn = openConnection()) {
                    conn.setAutoCommit(false);
                    try {
                        for (Item item : dbDeletes) {
                            deleteDbItem(conn, item);
                            dbDeleted.add(item);
                        }
                        conn.commit();
                    } catch (Exception e) {
                        try {
                            conn.rollback();
                        } catch (Exception ignored) {
                            // preserve original failure
                        }
                        dbOk = false;
                        dbDeleted.clear();
                        String message = e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage();
                        for (Item item : dbDeletes) {
                            failed.add(item);
                            failures.put(item,
                                    "Database transaction rolled back: " + message);
                        }
                    }
                } catch (Exception e) {
                    dbOk = false;
                    String message = e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage();
                    for (Item item : dbDeletes) {
                        failed.add(item);
                        failures.put(item, "Database unavailable: " + message);
                    }
                }
            }
        }
        if (!dbOk) {
            for (Item item : fsDeletes) {
                failed.add(item);
                failures.put(item,
                        "Database transaction rolled back; filesystem deletion skipped");
            }
        } else {
            for (Item item : fsDeletes) {
                String failure = deleteFilesystemItem(item);
                if (failure == null) {
                    item.result = "DELETED";
                } else {
                    failed.add(item);
                    failures.put(item, failure);
                    item.result = "FAILED";
                    item.failureReason = failure;
                }
            }
        }
        for (Item item : deleteItems) {
            if (failed.contains(item)) {
                item.result = "FAILED";
                item.failureReason = failures.getOrDefault(item, "");
            } else if (!"DELETED".equals(item.result)) {
                item.result = "DELETED";
            }
        }
        for (Item item : plan.items) {
            if (!item.isDelete()) {
                item.result = switch (item.action) {
                    case RETAIN -> "RETAINED";
                    case BLOCK -> "BLOCKED";
                    case EXCLUDE -> "EXCLUDED";
                    default -> "";
                };
            }
        }

        listener.onProgress(0, 0, "EVOLUTION",
                "verifying local CLEAN result: database integrity check + remaining delete re-plan");
        boolean integrityOk = checkIntegrity();
        int remainingDeletes = countRemainingDeletes(scope);
        boolean verificationPassed = integrityOk && remainingDeletes == 0
                && failed.isEmpty();
        int successfulDeletes = 0;
        int failedCount = 0;
        for (Item item : deleteItems) {
            if ("DELETED".equals(item.result)) {
                successfulDeletes++;
            } else if ("FAILED".equals(item.result)) {
                failedCount++;
            }
        }
        String status;
        if (failedCount == 0 && verificationPassed) {
            status = "COMPLETED";
        } else if (successfulDeletes > 0) {
            status = "PARTIAL";
        } else {
            status = "FAILED";
        }
        String executedAt = Instant.now().toString();
        JSONObject finalManifest = buildManifest(operationId, scope, executedAt, status,
                plan, verificationPassed, remainingDeletes);
        finalManifest.put("planHash", plan.planHash);
        finalManifest.put("entries", manifestEntries(plan, true));
        finalManifest.put("integrity", integrityOk ? "ok" : "failed");
        writeManifest(operationId, finalManifest);

        JSONObject response = new JSONObject();
        response.put("operationId", operationId);
        response.put("application", APPLICATION);
        response.put("executedAt", executedAt);
        response.put("status", status);
        response.put("manifestPath", manifestFile.toAbsolutePath().normalize().toString());
        JSONArray resultItems = new JSONArray();
        for (Item item : plan.items) {
            resultItems.put(CleanJson.resultItemJson(item.category, item.subCategory,
                    item.id, item.location, item.action.name(), item.result,
                    item.failureReason));
        }
        response.put("items", resultItems);
        return response;
    }

    /** Lists persisted Evolution CLEAN manifests, newest first. */
    public JSONObject listManifests() {
        JSONArray arr = new JSONArray();
        Path dir = manifestsDir();
        if (Files.isDirectory(dir)) {
            List<JSONObject> summaries = new ArrayList<>();
            try (Stream<Path> stream = Files.list(dir)) {
                for (Path file : stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".json"))
                        .toList()) {
                    try {
                        JSONObject manifest = new JSONObject(Files.readString(file,
                                StandardCharsets.UTF_8));
                        JSONObject summary = new JSONObject();
                        summary.put("operationId", manifest.optString("operationId",
                                file.getFileName().toString().replaceFirst("\\.json$", "")));
                        summary.put("application", manifest.optString("application",
                                APPLICATION));
                        summary.put("timestamp", manifest.optString("timestamp",
                                manifest.optString("generatedAt", "")));
                        summary.put("scope", manifest.optString("scope", ""));
                        summary.put("status", manifest.optString("status", ""));
                        summary.put("manifestPath",
                                file.toAbsolutePath().normalize().toString());
                        JSONArray entries = manifest.optJSONArray("entries");
                        int toDelete = 0;
                        int failed = 0;
                        if (entries != null) {
                            for (int i = 0; i < entries.length(); i++) {
                                JSONObject entry = entries.optJSONObject(i);
                                if (entry == null) {
                                    continue;
                                }
                                if ("DELETE".equalsIgnoreCase(
                                        entry.optString("action", ""))) {
                                    toDelete++;
                                }
                                if ("FAILED".equalsIgnoreCase(
                                        entry.optString("result", ""))) {
                                    failed++;
                                }
                            }
                        }
                        summary.put("toDelete", toDelete);
                        summary.put("failed", failed);
                        summary.put("entryCount", entries == null ? 0 : entries.length());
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

    public Optional<String> readManifest(String operationId) {
        try {
            CleanJson.validateOperationId(operationId);
            Path file = manifestPath(operationId);
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            return Optional.of(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public Optional<JSONObject> findManifestObject(String operationId) {
        Optional<String> raw = readManifest(operationId);
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new JSONObject(raw.get()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public Path manifestPath(String operationId) {
        CleanJson.validateOperationId(operationId);
        return manifestsDir().resolve(operationId + ".json");
    }

    public Path manifestsDir() {
        Path dir = paths.manifestsDir();
        if (dir != null) {
            return dir.toAbsolutePath().normalize();
        }
        Path workspace = paths.workspaceRoot();
        if (workspace != null) {
            return workspace.resolve("shared").resolve("evolution-clean")
                    .resolve("manifests").toAbsolutePath().normalize();
        }
        return java.nio.file.Paths.get(System.getProperty("user.home", "."), ".evo",
                "evolution-clean", "manifests").toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------ planning

    private Plan buildPlan(CleanScope scope, CleanProgressListener progress) {
        CleanProgressListener listener = progress == null
                ? CleanProgressListener.NOOP : progress;
        long planStart = System.currentTimeMillis();
        Plan plan = new Plan(scope.name());
        boolean includeSettings = scope.includes(CleanCategory.SETTINGS);
        boolean includeSessions = scope.includes(CleanCategory.SESSIONS);
        boolean includeChats = scope.includes(CleanCategory.CHATS);
        boolean includeProjects = scope.includes(CleanCategory.PROJECTS);
        boolean includeRepos = scope.includes(CleanCategory.REPOSITORY_REGISTRATIONS);
        boolean includeModels = scope.includes(CleanCategory.EVO_MODEL_REGISTRATIONS)
                || scope.includes(CleanCategory.EVO_MODEL_ARTIFACTS);
        boolean includeCaches = scope.includes(CleanCategory.CACHES);

        if (includeModels) {
            long t0 = System.currentTimeMillis();
            listener.onProgress(0, 0, "EVOLUTION", "scanning model metadata/artifacts at "
                    + paths.modelsRoot());
            addModelItems(plan);
            listener.onProgress(0, 0, "EVOLUTION", "model metadata scan complete in "
                    + (System.currentTimeMillis() - t0) + " ms");
        }
        if (includeCaches) {
            long t0 = System.currentTimeMillis();
            listener.onProgress(0, 0, "EVOLUTION", "scanning stale temp caches (evo-home, "
                    + "forge-state, database directory)");
            addCacheItems(plan);
            listener.onProgress(0, 0, "EVOLUTION", "cache scan complete in "
                    + (System.currentTimeMillis() - t0) + " ms");
        }

        Path dbFile = paths.databaseFile();
        Connection conn = null;
        try {
            if (dbFile != null && Files.isRegularFile(dbFile)) {
                long t0 = System.currentTimeMillis();
                listener.onProgress(0, 0, "EVOLUTION", "opening Evolution database " + dbFile);
                conn = openConnection();
                listener.onProgress(0, 0, "EVOLUTION",
                        "database opened in " + (System.currentTimeMillis() - t0) + " ms");
            } else {
                listener.onProgress(0, 0, "EVOLUTION",
                        "Evolution database absent or unavailable: " + dbFile);
            }
            SessionData sessions = null;
            boolean needsSessionData = includeSessions || includeChats
                    || includeProjects || includeRepos;
            if (conn != null && needsSessionData) {
                long t0 = System.currentTimeMillis();
                listener.onProgress(0, 0, "EVOLUTION", "loading session/chat state from database");
                sessions = loadSessions(conn);
                listener.onProgress(0, 0, "EVOLUTION", "session state loaded in "
                        + (System.currentTimeMillis() - t0) + " ms (sessions="
                        + (sessions == null ? 0 : sessions.authSessionStatus.size()
                        + sessions.cognitiveStatus.size()) + ")");
            }
            if (includeSettings) {
                long t0 = System.currentTimeMillis();
                listener.onProgress(0, 0, "EVOLUTION", "planning settings retention (user_preferences etc.)");
                addSettings(plan, conn);
                listener.onProgress(0, 0, "EVOLUTION", "settings planning complete in "
                        + (System.currentTimeMillis() - t0) + " ms");
            }
            if (conn != null && includeSessions) {
                long t0 = System.currentTimeMillis();
                listener.onProgress(0, 0, "EVOLUTION", "planning sessions and session metadata");
                addSessions(plan, conn, sessions);
                listener.onProgress(0, 0, "EVOLUTION", "session planning complete in "
                        + (System.currentTimeMillis() - t0) + " ms");
            }
            if (includeChats) {
                long t0 = System.currentTimeMillis();
                listener.onProgress(0, 0, "EVOLUTION", "planning chats/transcripts");
                addChats(plan, conn, sessions);
                listener.onProgress(0, 0, "EVOLUTION", "chat planning complete in "
                        + (System.currentTimeMillis() - t0) + " ms");
            }
            ProjectData projects = null;
            if (conn != null && (includeProjects || includeRepos)) {
                long t0 = System.currentTimeMillis();
                listener.onProgress(0, 0, "EVOLUTION", "planning projects/repository registrations");
                projects = addProjects(plan, conn, sessions, includeProjects);
                listener.onProgress(0, 0, "EVOLUTION", "project/repository planning complete in "
                        + (System.currentTimeMillis() - t0) + " ms");
            }
            if (conn != null && includeRepos) {
                addRepositories(plan, conn, projects);
            }
            if (includeSessions) {
                long t0 = System.currentTimeMillis();
                listener.onProgress(0, 0, "EVOLUTION", "scanning filesystem session directories/forge-state");
                addFilesystemSessions(plan, sessions);
                listener.onProgress(0, 0, "EVOLUTION", "filesystem session scan complete in "
                        + (System.currentTimeMillis() - t0) + " ms");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to build Evolution CLEAN plan: "
                    + e.getMessage(), e);
        } finally {
            if (conn != null) {
                try {
                    conn.close();
                } catch (SQLException ignored) {
                    // best effort
                }
            }
        }
        listener.onProgress(0, 0, "EVOLUTION", "local preview plan built: items="
                + plan.items.size() + " in " + (System.currentTimeMillis() - planStart) + " ms");
        plan.items.sort(Comparator
                .comparing((Item i) -> i.category)
                .thenComparing(i -> i.subCategory)
                .thenComparing(i -> i.id)
                .thenComparing(i -> i.action.name())
                .thenComparing(i -> i.location));
        return plan;
    }

    private void addSettings(Plan plan, Connection conn) {
        Path evoHome = paths.evoHome();
        if (evoHome != null) {
            addRetainedFile(plan, "configuration", "ports.properties",
                    evoHome.resolve("ports.properties"),
                    "global Evolution port configuration retained");
        }
        addRetainedFile(plan, "configuration", "connected-applications.json",
                paths.connectedApplicationsFile(),
                "global Evolution connected-application configuration retained");
        addRetainedFile(plan, "configuration", "orchestrator.xml",
                paths.orchestratorXmlFile(),
                "authoritative EMF orchestrator configuration retained");
        addRetainedFile(plan, "configuration", "model-state.properties",
                paths.modelStateFile(),
                "EVO model metadata/state configuration retained");
        if (conn == null) {
            return;
        }
        // user_preferences: keep exactly the 10 newest saved settings per
        // (user, scope, project_ref) category with deterministic timestamp fallback.
        if (tableExists(conn, "user_preferences")) {
            try {
                record PreferenceRow(String id, String userId, String scope,
                        String projectRef, String key, String updatedAt) {
                }
                List<PreferenceRow> rows = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id, user_id, scope, COALESCE(project_ref,''), key, updated_at "
                                + "FROM user_preferences ORDER BY id");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new PreferenceRow(String.valueOf(rs.getLong(1)),
                                String.valueOf(rs.getLong(2)), rs.getString(3),
                                rs.getString(4) == null ? "" : rs.getString(4),
                                rs.getString(5) == null ? "" : rs.getString(5),
                                rs.getString(6)));
                    }
                }
                Map<String, List<PreferenceRow>> groups = new LinkedHashMap<>();
                for (PreferenceRow row : rows) {
                    String groupKey = row.userId() + "|" + row.scope() + "|"
                            + row.projectRef();
                    groups.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(row);
                }
                for (Map.Entry<String, List<PreferenceRow>> entry : groups.entrySet()) {
                    List<PreferenceRow> group = entry.getValue();
                    group.sort(Comparator
                            .comparingLong((PreferenceRow r) ->
                                    CleanJson.parseTimestampMillis(r.updatedAt())).reversed()
                            .thenComparing(PreferenceRow::key)
                            .thenComparing(PreferenceRow::id));
                    int limit = Math.min(group.size(), CleanJson.SETTINGS_RETENTION);
                    for (int i = 0; i < group.size(); i++) {
                        PreferenceRow row = group.get(i);
                        boolean keep = i < limit;
                        String scopeLabel = row.scope()
                                + (row.projectRef().isBlank() ? ""
                                        : "/" + row.projectRef());
                        Item item = new Item(CleanCategory.SETTINGS.name(),
                                "user_preferences", row.id(),
                                "evolution.db#user_preferences/" + row.id(), 0L,
                                CleanJson.parseTimestampMillis(row.updatedAt()),
                                keep ? CleanAction.RETAIN : CleanAction.DELETE,
                                (keep
                                        ? "retained: within 10 newest saved settings for "
                                        : "delete: older than 10 newest saved settings for ")
                                        + scopeLabel + " (key=" + row.key() + ")");
                        if (!keep) {
                            item.table = "user_preferences";
                            item.keyColumn = "id";
                            item.keyValue = Long.parseLong(row.id());
                        }
                        addItem(plan, item);
                    }
                }
            } catch (Exception ignored) {
                // table exists with unexpected schema: skip this optional group
            }
        }
        // user_profiles: keep the 10 newest saved profiles per user.
        if (tableExists(conn, "user_profiles")) {
            try {
                record ProfileRow(String id, String userId, String updatedAt) {
                }
                List<ProfileRow> rows = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id, user_id, updated_at FROM user_profiles ORDER BY id");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new ProfileRow(String.valueOf(rs.getLong(1)),
                                String.valueOf(rs.getLong(2)), rs.getString(3)));
                    }
                }
                Map<String, List<ProfileRow>> groups = new LinkedHashMap<>();
                for (ProfileRow row : rows) {
                    groups.computeIfAbsent(row.userId(), k -> new ArrayList<>()).add(row);
                }
                for (List<ProfileRow> group : groups.values()) {
                    group.sort(Comparator
                            .comparingLong((ProfileRow r) ->
                                    CleanJson.parseTimestampMillis(r.updatedAt())).reversed()
                            .thenComparing(ProfileRow::id));
                    int limit = Math.min(group.size(), CleanJson.SETTINGS_RETENTION);
                    for (int i = 0; i < group.size(); i++) {
                        ProfileRow row = group.get(i);
                        boolean keep = i < limit;
                        Item item = new Item(CleanCategory.SETTINGS.name(),
                                "user_profiles", row.id(),
                                "evolution.db#user_profiles/" + row.id(), 0L,
                                CleanJson.parseTimestampMillis(row.updatedAt()),
                                keep ? CleanAction.RETAIN : CleanAction.DELETE,
                                keep ? "retained: within 10 newest saved profiles"
                                        : "delete: older than 10 newest saved profiles");
                        if (!keep) {
                            item.table = "user_profiles";
                            item.keyColumn = "id";
                            item.keyValue = Long.parseLong(row.id());
                        }
                        addItem(plan, item);
                    }
                }
            } catch (Exception ignored) {
                // table exists with unexpected schema: skip this optional group
            }
        }
    }

    private void addRetainedFile(Plan plan, String subCategory, String id, Path file,
            String reason) {
        if (file == null || !Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(file)) {
            addItem(plan, new Item(CleanCategory.SETTINGS.name(), subCategory, id,
                    file.toAbsolutePath().normalize().toString(), 0L, safeMtime(file),
                    CleanAction.EXCLUDE, "symbolic link preserved"));
            return;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        addItem(plan, new Item(CleanCategory.SETTINGS.name(), subCategory, id,
                file.toAbsolutePath().normalize().toString(), safeSize(file),
                safeMtime(file), CleanAction.RETAIN, reason));
    }

    private SessionData loadSessions(Connection conn) throws SQLException {
        SessionData data = new SessionData();
        if (tableExists(conn, "sessions")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT session_id, status, last_access, created_at FROM sessions "
                            + "ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    if (id == null || id.isBlank()) {
                        continue;
                    }
                    String status = rs.getString(2);
                    data.authSessionStatus.put(id, status == null ? "ACTIVE" : status);
                    long updated = CleanJson.parseTimestampMillis(rs.getString(3));
                    if (updated <= 0) {
                        updated = CleanJson.parseTimestampMillis(rs.getString(4));
                    }
                    data.authSessionDates.put(id, String.valueOf(updated));
                    boolean terminal = isTerminalStatus(status);
                    boolean recent = updated <= 0
                            || System.currentTimeMillis() - updated
                                    <= ACTIVE_SESSION_WINDOW_MS;
                    if (!terminal && recent) {
                        data.activeSessionIds.add(id);
                    } else if (!terminal) {
                        data.staleAuthSessionIds.add(id);
                    }
                }
            }
        }
        if (tableExists(conn, "cognitive_sessions")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, status, project_ref, started_at, last_activity_at "
                            + "FROM cognitive_sessions ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    if (id == null || id.isBlank()) {
                        continue;
                    }
                    String status = rs.getString(2);
                    data.cognitiveStatus.put(id, status == null ? "ACTIVE" : status);
                    String projectRef = rs.getString(3);
                    data.cognitiveProjectRef.put(id, projectRef == null ? "" : projectRef);
                    long updated = rs.getLong(5);
                    if (updated <= 0) {
                        updated = rs.getLong(4);
                    }
                    data.cognitiveUpdated.put(id, Math.max(0L, updated));
                    if (!isTerminalStatus(status)) {
                        data.activeSessionIds.add(id);
                        if (projectRef != null && !projectRef.isBlank()) {
                            data.activeProjectRefs.add(projectRef.trim());
                        }
                    }
                }
            }
        }
        return data;
    }

    private static boolean isTerminalStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        return TERMINAL_SESSION_STATUSES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    private void addSessions(Plan plan, Connection conn, SessionData data) {
        for (Map.Entry<String, String> entry : data.authSessionStatus.entrySet()) {
            String id = entry.getKey();
            String status = entry.getValue();
            boolean terminal = isTerminalStatus(status);
            boolean stale = data.staleAuthSessionIds.contains(id);
            boolean delete = terminal || stale;
            long updated = CleanJson.parseTimestampMillis(
                    data.authSessionDates.getOrDefault(id, "0"));
            Item item = new Item(CleanCategory.SESSIONS.name(), "sessions", id,
                    "evolution.db#sessions/" + id, 0L, updated,
                    delete ? CleanAction.DELETE : CleanAction.BLOCK,
                    terminal ? "obsolete saved session registration"
                            : (stale
                                    ? "stale active session registration (inactive beyond "
                                            + "24h)"
                                    : "active session (" + status + ") — not deleted"));
            if (delete) {
                configureDbDelete(item, "sessions", "session_id", id);
            }
            addItem(plan, item);
        }
        for (Map.Entry<String, String> entry : data.cognitiveStatus.entrySet()) {
            String id = entry.getKey();
            String status = entry.getValue();
            boolean terminal = isTerminalStatus(status);
            long updated = data.cognitiveUpdated.getOrDefault(id, 0L);
            Item item = new Item(CleanCategory.SESSIONS.name(), "cognitive_sessions", id,
                    "evolution.db#cognitive_sessions/" + id, 0L, updated,
                    terminal ? CleanAction.DELETE : CleanAction.BLOCK,
                    terminal ? "obsolete cognitive/chat session registration"
                            : "active session (" + status + ") — not deleted");
            if (terminal) {
                configureDbDelete(item, "cognitive_sessions", "id", id);
            }
            addItem(plan, item);
        }
        if (tableExists(conn, "session_relationships")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, from_session_id, to_session_id, created_at "
                            + "FROM session_relationships ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    String from = rs.getString(2);
                    String to = rs.getString(3);
                    boolean active = data.activeSessionIds.contains(from)
                            || data.activeSessionIds.contains(to);
                    Item item = new Item(CleanCategory.SESSIONS.name(),
                            "session_relationships", String.valueOf(id),
                            "evolution.db#session_relationships/" + id, 0L,
                            rs.getLong(4),
                            active ? CleanAction.BLOCK : CleanAction.DELETE,
                            active ? "relationship involving active session — not deleted"
                                    : "session relationship of obsolete/orphaned session");
                    if (!active) {
                        configureDbDelete(item, "session_relationships", "id", id);
                    }
                    addItem(plan, item);
                }
            } catch (Exception ignored) {
                // ignore optional metadata table errors
            }
        }
        if (tableExists(conn, "session_snapshots")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, session_id, kind, created_at FROM session_snapshots "
                            + "ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    String sessionId = rs.getString(2);
                    boolean active = sessionId != null
                            && data.activeSessionIds.contains(sessionId);
                    Item item = new Item(CleanCategory.SESSIONS.name(),
                            "session_snapshots", id,
                            "evolution.db#session_snapshots/" + id, 0L,
                            rs.getLong(4),
                            active ? CleanAction.BLOCK : CleanAction.DELETE,
                            active ? "snapshot of active session — not deleted"
                                    : "session snapshot metadata of obsolete/orphaned session");
                    if (!active) {
                        configureDbDelete(item, "session_snapshots", "id", id);
                    }
                    addItem(plan, item);
                }
            } catch (Exception ignored) {
                // ignore optional metadata table errors
            }
        }
    }

    private void addFilesystemSessions(Plan plan, SessionData data) {
        Set<String> active = data == null ? Set.of() : data.activeSessionIds;
        Path shared = paths.sharedRoot();
        if (shared != null) {
            Path sessionsDir = shared.resolve("sessions");
            if (Files.isDirectory(sessionsDir, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> stream = Files.list(sessionsDir)) {
                    List<Path> children = stream.sorted(
                            Comparator.comparing(p -> p.getFileName().toString()))
                            .toList();
                    for (Path child : children) {
                        String name = child.getFileName().toString();
                        Path normalized = child.toAbsolutePath().normalize();
                        if (Files.isSymbolicLink(child)) {
                            addItem(plan, new Item(CleanCategory.SESSIONS.name(),
                                    "session_directories", name, normalized.toString(),
                                    0L, safeMtime(child), CleanAction.EXCLUDE,
                                    "symbolic link preserved"));
                            continue;
                        }
                        if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        boolean isActive = active.contains(name);
                        Item item = new Item(CleanCategory.SESSIONS.name(),
                                "session_directories", name, normalized.toString(),
                                directorySize(child), safeMtime(child),
                                isActive ? CleanAction.BLOCK : CleanAction.DELETE,
                                isActive ? "session directory of active session — not deleted"
                                        : "obsolete/orphan session snapshot directory");
                        if (!isActive) {
                            configureDirectoryDelete(item, normalized, sessionsDir);
                        }
                        addItem(plan, item);
                    }
                } catch (IOException ignored) {
                    // list best effort
                }
            }
        }
        Path forgeState = paths.forgeStateDir();
        if (forgeState != null && Files.isDirectory(forgeState,
                LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> stream = Files.list(forgeState)) {
                List<Path> files = stream
                        .filter(p -> p.getFileName().toString().endsWith(".json"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .toList();
                for (Path file : files) {
                    Path normalized = file.toAbsolutePath().normalize();
                    String name = file.getFileName().toString();
                    if (Files.isSymbolicLink(file)) {
                        addItem(plan, new Item(CleanCategory.SESSIONS.name(),
                                "forge-state", name, normalized.toString(), 0L,
                                safeMtime(file), CleanAction.EXCLUDE,
                                "symbolic link preserved"));
                        continue;
                    }
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    String sessionId = name.substring(0, name.length() - 5);
                    String persistedStatus = "";
                    try {
                        JSONObject state = new JSONObject(
                                Files.readString(normalized, StandardCharsets.UTF_8));
                        sessionId = CleanJson.firstNonBlank(
                                state.optString("sessionId", ""), sessionId);
                        persistedStatus = state.optString("status", "");
                    } catch (Exception ignored) {
                        // use filename identity
                    }
                    boolean isActive = active.contains(sessionId)
                            || "RUNNING".equalsIgnoreCase(persistedStatus)
                            || "TRAINING".equalsIgnoreCase(persistedStatus)
                            || "PAUSED".equalsIgnoreCase(persistedStatus)
                            || "ACTIVE".equalsIgnoreCase(persistedStatus);
                    Item item = new Item(CleanCategory.SESSIONS.name(), "forge-state",
                            sessionId, normalized.toString(), safeSize(file),
                            safeMtime(file),
                            isActive ? CleanAction.BLOCK : CleanAction.DELETE,
                            isActive ? "persisted active forge session state — not deleted"
                                    : "obsolete persisted forge session state");
                    if (!isActive) {
                        configureFileDelete(item, normalized, forgeState);
                    }
                    addItem(plan, item);
                }
            } catch (IOException ignored) {
                // list best effort
            }
        }
    }

    private void addChats(Plan plan, Connection conn, SessionData sessionData) {
        Set<String> activeSessions = sessionData == null
                ? Set.of() : sessionData.activeSessionIds;
        Map<String, String> conversationSession = new LinkedHashMap<>();
        Map<String, Long> conversationCreated = new LinkedHashMap<>();
        Set<String> activeConversations = new LinkedHashSet<>();
        Set<String> existingConversations = new LinkedHashSet<>();
        if (tableExists(conn, "conversations")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, session_id, created_at FROM conversations ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String id = rs.getString(1);
                    if (id == null || id.isBlank()) {
                        continue;
                    }
                    String sessionId = rs.getString(2);
                    existingConversations.add(id);
                    conversationSession.put(id, sessionId == null ? "" : sessionId);
                    conversationCreated.put(id, rs.getLong(3));
                    if ((sessionId != null && activeSessions.contains(sessionId))
                            || activeSessions.contains(id)) {
                        activeConversations.add(id);
                    }
                }
            } catch (Exception ignored) {
                // optional table schema issue
            }
        }
        for (String id : existingConversations) {
            String sessionId = conversationSession.getOrDefault(id, "");
            boolean active = activeConversations.contains(id);
            long updated = conversationCreated.getOrDefault(id, 0L);
            Item item = new Item(CleanCategory.CHATS.name(), "conversations", id,
                    "evolution.db#conversations/" + id, 0L, updated,
                    active ? CleanAction.BLOCK : CleanAction.DELETE,
                    active ? "conversation of active session — not deleted"
                            : (sessionId.isBlank() || !sessionData.cognitiveStatus
                                    .containsKey(sessionId)
                                            ? "orphaned conversation metadata"
                                            : "conversation of obsolete session"));
            if (!active) {
                configureDbDelete(item, "conversations", "id", id);
            }
            addItem(plan, item);
        }
        if (tableExists(conn, "conversation_messages")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, conversation_id, sequence, timestamp "
                            + "FROM conversation_messages ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    String conversationId = rs.getString(2);
                    String effectiveId = conversationId == null ? "" : conversationId;
                    boolean active = activeConversations.contains(effectiveId)
                            || activeSessions.contains(effectiveId);
                    boolean parentExists = existingConversations.contains(effectiveId);
                    Item item = new Item(CleanCategory.CHATS.name(),
                            "conversation_messages", String.valueOf(id),
                            "evolution.db#conversation_messages/" + id, 0L,
                            rs.getLong(4),
                            active ? CleanAction.BLOCK : CleanAction.DELETE,
                            active ? "message of active conversation/session — not deleted"
                                    : (parentExists
                                            ? "message history of obsolete conversation"
                                            : "orphaned chat message (missing conversation)"));
                    if (!active) {
                        configureDbDelete(item, "conversation_messages", "id", id);
                    }
                    addItem(plan, item);
                }
            } catch (Exception ignored) {
                // optional table schema issue
            }
        }
        Path shared = paths.sharedRoot();
        if (shared != null) {
            Path conversationsDir = shared.resolve("conversations");
            if (Files.isDirectory(conversationsDir, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> stream = Files.list(conversationsDir)) {
                    List<Path> files = stream
                            .filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                            .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .toList();
                    for (Path file : files) {
                        String name = file.getFileName().toString();
                        String id = name.substring(0, name.length() - 6);
                        Path normalized = file.toAbsolutePath().normalize();
                        if (Files.isSymbolicLink(file)) {
                            addItem(plan, new Item(CleanCategory.CHATS.name(),
                                    "transcripts", id, normalized.toString(), 0L,
                                    safeMtime(file), CleanAction.EXCLUDE,
                                    "symbolic link preserved"));
                            continue;
                        }
                        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        boolean active = activeConversations.contains(id)
                                || activeSessions.contains(id);
                        boolean known = existingConversations.contains(id)
                                || (sessionData != null
                                        && (sessionData.cognitiveStatus.containsKey(id)
                                                || sessionData.authSessionStatus
                                                        .containsKey(id)));
                        Item item = new Item(CleanCategory.CHATS.name(), "transcripts", id,
                                normalized.toString(), safeSize(file), safeMtime(file),
                                active ? CleanAction.BLOCK : CleanAction.DELETE,
                                active ? "transcript of active conversation/session — not deleted"
                                        : (known
                                                ? "transcript of obsolete session"
                                                : "orphaned conversation transcript (no session metadata)"));
                        if (!active) {
                            configureFileDelete(item, normalized, conversationsDir);
                        }
                        addItem(plan, item);
                    }
                } catch (IOException ignored) {
                    // list best effort
                }
            }
        }
    }

    private ProjectData addProjects(Plan plan, Connection conn, SessionData sessionData,
            boolean includeProjects) {
        ProjectData data = new ProjectData();
        if (!tableExists(conn, "project_knowledge")) {
            return data;
        }
        try {
            record ProjectRow(long id, String key, String name, String rootPath,
                    long scannedAt) {
            }
            List<ProjectRow> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, project_key, project_name, root_path, last_scanned_at "
                            + "FROM project_knowledge ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new ProjectRow(rs.getLong(1), rs.getString(2),
                            rs.getString(3), rs.getString(4), rs.getLong(5)));
                }
            }
            Set<String> activeRefs = sessionData == null
                    ? Set.of() : sessionData.activeProjectRefs;
            for (ProjectRow row : rows) {
                boolean active = (!row.rootPath().isBlank()
                        && activeRefs.contains(row.rootPath().trim()))
                        || (!row.key().isBlank() && activeRefs.contains(row.key().trim()));
                CleanAction action = active ? CleanAction.BLOCK : CleanAction.DELETE;
                data.actions.put(row.id(), action);
                data.names.put(row.id(), row.name() == null ? "" : row.name());
                data.roots.put(row.id(), row.rootPath() == null ? "" : row.rootPath());
                if (includeProjects) {
                    Item item = new Item(CleanCategory.PROJECTS.name(),
                            "project_knowledge", String.valueOf(row.id()),
                            "evolution.db#project_knowledge/" + row.id(), 0L,
                            Math.max(0L, row.scannedAt()), action,
                            active ? "project referenced by active session — not deleted"
                                    : "obsolete project registration/history metadata; "
                                            + "working tree, source repository and Git "
                                            + "data are never deleted"
                                            + (row.rootPath().isBlank() ? ""
                                                    : " (root=" + row.rootPath() + ")"));
                    if (!active) {
                        configureDbDelete(item, "project_knowledge", "id", row.id());
                    }
                    addItem(plan, item);
                }
            }
            if (!includeProjects) {
                return data;
            }
            for (String table : PROJECT_CHILD_TABLES) {
                if (!tableExists(conn, table)) {
                    continue;
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT id, project_knowledge_id FROM " + table + " ORDER BY id");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long id = rs.getLong(1);
                        long projectId = rs.getLong(2);
                        CleanAction parent = data.actions.get(projectId);
                        CleanAction action;
                        String reason;
                        if (parent == CleanAction.BLOCK) {
                            action = CleanAction.BLOCK;
                            reason = "project history of active project — not deleted";
                        } else if (parent == CleanAction.DELETE) {
                            action = CleanAction.DELETE;
                            reason = "cascade: obsolete project registration deleted";
                        } else {
                            action = CleanAction.DELETE;
                            reason = "orphaned project history metadata (missing project)";
                        }
                        Item item = new Item(CleanCategory.PROJECTS.name(), table,
                                String.valueOf(id),
                                "evolution.db#" + table + "/" + id, 0L, 0L, action,
                                reason);
                        if (action == CleanAction.DELETE) {
                            configureDbDelete(item, table, "id", id);
                        }
                        addItem(plan, item);
                    }
                } catch (Exception ignored) {
                    // optional child table issue
                }
            }
        } catch (Exception ignored) {
            // project knowledge table unavailable or unexpected schema
        }
        return data;
    }

    private void addRepositories(Plan plan, Connection conn, ProjectData projects) {
        if (!tableExists(conn, "repository_snapshots")) {
            return;
        }
        Set<String> workingTreesSeen = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, project_knowledge_id, snapshot_ref, root_path, created_at "
                        + "FROM repository_snapshots ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                long id = rs.getLong(1);
                long projectId = rs.getLong(2);
                String rootPath = rs.getString(4) == null ? "" : rs.getString(4);
                CleanAction parent = projects == null ? null
                        : projects.actions.get(projectId);
                CleanAction action;
                String reason;
                if (parent == CleanAction.BLOCK) {
                    action = CleanAction.BLOCK;
                    reason = "repository history belongs to active project — not deleted";
                } else if (parent == CleanAction.DELETE) {
                    action = CleanAction.DELETE;
                    reason = "obsolete repository registration/history metadata; "
                            + "actual working tree, source repository and Git data "
                            + "are never deleted"
                            + (rootPath.isBlank() ? "" : " (root=" + rootPath + ")");
                } else {
                    action = CleanAction.DELETE;
                    reason = "orphaned repository registration/history metadata "
                            + "(missing project); actual working tree is never deleted"
                            + (rootPath.isBlank() ? "" : " (root=" + rootPath + ")");
                }
                Item item = new Item(CleanCategory.REPOSITORY_REGISTRATIONS.name(),
                        "repository_snapshots", String.valueOf(id),
                        "evolution.db#repository_snapshots/" + id, 0L,
                        rs.getLong(5), action, reason);
                if (action == CleanAction.DELETE) {
                    configureDbDelete(item, "repository_snapshots", "id", id);
                }
                addItem(plan, item);
                if (!rootPath.isBlank()) {
                    Path root = null;
                    try {
                        root = Path.of(rootPath).toAbsolutePath().normalize();
                    } catch (Exception ignored) {
                        // non-path/invalid string: metadata still only
                    }
                    if (root != null && workingTreesSeen.add(rootPath)
                            && Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                        addItem(plan, new Item(CleanCategory.REPOSITORY_REGISTRATIONS.name(),
                                "working-trees", "working-tree:" + rootPath,
                                root.toString(), 0L, safeMtime(root),
                                CleanAction.EXCLUDE,
                                "actual Git working tree/source repository preserved; "
                                        + "only registration metadata is planned"));
                    }
                }
            }
        } catch (Exception ignored) {
            // optional table issue
        }
    }

    private void addModelItems(Plan plan) {
        addItem(plan, new Item(CleanCategory.EVO_MODEL_REGISTRATIONS.name(),
                "enr-owned", "enr-model-registrations",
                "ENR Neural Runtime (authoritative)", 0L, 0L, CleanAction.EXCLUDE,
                "EVO model ownership belongs to ENR; Evolution delegates ENR-owned "
                        + "model cleanup to ENR and never deletes models directly"));
        addRetainedModelState(plan);
        addItem(plan, new Item(CleanCategory.EVO_MODEL_ARTIFACTS.name(),
                "enr-owned", "model-artifacts-owned-by-enr",
                "ENR model store (authoritative)", 0L, 0L, CleanAction.EXCLUDE,
                "EVO model artifacts are owned by ENR; Evolution never modifies or "
                        + "deletes Ollama, external, third-party, shared or unproven "
                        + "model files"));
        Path modelsRoot = paths.modelsRoot();
        if (modelsRoot == null || !Files.isDirectory(modelsRoot,
                LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> stream = Files.list(modelsRoot)) {
            List<Path> children = stream.sorted(
                    Comparator.comparing(p -> p.getFileName().toString())).toList();
            for (Path child : children) {
                String name = child.getFileName().toString();
                if ("model-state.properties".equals(name)) {
                    continue;
                }
                Path normalized = child.toAbsolutePath().normalize();
                if (Files.isSymbolicLink(child)) {
                    addItem(plan, new Item(CleanCategory.EVO_MODEL_ARTIFACTS.name(),
                            "model-artifacts", name, normalized.toString(), 0L,
                            safeMtime(child), CleanAction.EXCLUDE,
                            "symbolic link preserved"));
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                boolean evoOwnedName = lower.startsWith("evo-") || lower.endsWith(".evo");
                long size = Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                        ? directorySize(child) : safeSize(child);
                addItem(plan, new Item(CleanCategory.EVO_MODEL_ARTIFACTS.name(),
                        "model-artifacts", name, normalized.toString(), size,
                        safeMtime(child),
                        evoOwnedName ? CleanAction.RETAIN : CleanAction.EXCLUDE,
                        evoOwnedName
                                ? "EVO-named model artifact retained by Evolution local "
                                        + "policy; authoritative retention cleanup is "
                                        + "delegated to ENR"
                                : "non-EVO model artifact preserved (Ollama/external/"
                                        + "third-party/shared or ownership not proven)"));
            }
        } catch (IOException ignored) {
            // list best effort
        }
    }

    private void addRetainedModelState(Plan plan) {
        Path stateFile = paths.modelStateFile();
        if (stateFile != null && Files.isRegularFile(stateFile,
                LinkOption.NOFOLLOW_LINKS)) {
            addItem(plan, new Item(CleanCategory.EVO_MODEL_REGISTRATIONS.name(),
                    "model-state", "model-state-metadata",
                    stateFile.toAbsolutePath().normalize().toString(),
                    safeSize(stateFile), safeMtime(stateFile), CleanAction.RETAIN,
                    "EVO user model display/usage metadata retained; not an "
                            + "authoritative model registration or artifact"));
        }
    }

    private void addCacheItems(Plan plan) {
        scanStaleTempFiles(plan, paths.evoHome(), "evo-home-temp");
        scanStaleTempFiles(plan, paths.forgeStateDir(), "forge-state-temp");
        Path db = paths.databaseFile();
        if (db != null) {
            scanStaleTempFiles(plan, db.getParent(), "database-temp");
        }
    }

    private void scanStaleTempFiles(Plan plan, Path directory, String subCategory) {
        if (directory == null || !Files.isDirectory(directory,
                LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        long now = System.currentTimeMillis();
        try (Stream<Path> stream = Files.list(directory)) {
            List<Path> files = stream.sorted(
                    Comparator.comparing(p -> p.getFileName().toString())).toList();
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!name.contains(".tmp")) {
                    continue;
                }
                Path normalized = file.toAbsolutePath().normalize();
                if (Files.isSymbolicLink(file)) {
                    if (plan.locations.add(normalized.toString())) {
                        plan.items.add(new Item(CleanCategory.CACHES.name(), subCategory,
                                name, normalized.toString(), 0L, safeMtime(file),
                                CleanAction.EXCLUDE, "symbolic link preserved"));
                    }
                    continue;
                }
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                long mtime = safeMtime(file);
                boolean stale = now - mtime > STALE_TEMP_MS;
                Item item = new Item(CleanCategory.CACHES.name(), subCategory, name,
                        normalized.toString(), safeSize(file), mtime,
                        stale ? CleanAction.DELETE : CleanAction.BLOCK,
                        stale ? "stale temporary Evolution file"
                                : "recent temporary file — preserved until stale");
                if (stale) {
                    configureFileDelete(item, normalized, directory);
                }
                addItem(plan, item);
            }
        } catch (IOException ignored) {
            // list best effort
        }
    }

    private void addItem(Plan plan, Item item) {
        if (!plan.locations.add(item.category + "|" + item.subCategory + "|" + item.id
                + "|" + item.location)) {
            return;
        }
        plan.items.add(item);
    }

    private void configureDbDelete(Item item, String table, String keyColumn,
            Object keyValue) {
        item.table = table;
        item.keyColumn = keyColumn;
        item.keyValue = keyValue;
    }

    private void configureFileDelete(Item item, Path path, Path allowedRoot) {
        item.path = path;
        item.allowedRoot = allowedRoot;
        item.directory = false;
    }

    private void configureDirectoryDelete(Item item, Path path, Path allowedRoot) {
        item.path = path;
        item.allowedRoot = allowedRoot;
        item.directory = true;
    }

    // ------------------------------------------------------------ execution

    private void deleteDbItem(Connection conn, Item item) throws SQLException {
        String sql = "DELETE FROM " + item.table + " WHERE " + item.keyColumn + " = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, item.keyValue);
            ps.executeUpdate();
        }
    }

    private String deleteFilesystemItem(Item item) {
        Path path = item.path;
        Path root = item.allowedRoot;
        if (path == null) {
            return "Missing deletion target";
        }
        if (Files.isSymbolicLink(path)) {
            return "Symbolic link preserved";
        }
        if (!isWithin(root, path)) {
            return "Refusing deletion outside Evolution-owned root: " + path;
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return null; // idempotent repeat
        }
        if (item.directory) {
            return deleteContainedDirectory(root, path);
        }
        try {
            Files.deleteIfExists(path);
            return null;
        } catch (Exception e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    private String deleteContainedDirectory(Path root, Path directory) {
        List<Path> all = new ArrayList<>();
        try {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(dir)) {
                        return FileVisitResult.TERMINATE;
                    }
                    all.add(dir);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(file)) {
                        return FileVisitResult.TERMINATE;
                    }
                    all.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
        for (Path entry : all) {
            if (Files.isSymbolicLink(entry)) {
                return "Symbolic link inside cache directory preserved";
            }
            if (!isWithin(root, entry)) {
                return "Refusing deletion outside Evolution-owned root: " + entry;
            }
        }
        CollectionsSortReverse(all);
        try {
            for (Path entry : all) {
                Files.deleteIfExists(entry);
            }
            return null;
        } catch (Exception e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    private static void CollectionsSortReverse(List<Path> paths) {
        paths.sort((a, b) -> b.getNameCount() - a.getNameCount());
    }

    private boolean checkIntegrity() {
        Path db = paths.databaseFile();
        if (db == null || !Files.isRegularFile(db)) {
            return true;
        }
        try (Connection conn = openConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
            if (!rs.next()) {
                return false;
            }
            do {
                if (!"ok".equalsIgnoreCase(rs.getString(1))) {
                    return false;
                }
            } while (rs.next());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private int countRemainingDeletes(CleanScope scope) {
        try {
            Plan post = buildPlan(scope, CleanProgressListener.NOOP);
            return countDeletes(post);
        } catch (Exception e) {
            return Integer.MAX_VALUE;
        }
    }

    private static int countDeletes(Plan plan) {
        int count = 0;
        for (Item item : plan.items) {
            if (item.isDelete()) {
                count++;
            }
        }
        return count;
    }

    // ------------------------------------------------------------ manifest/report

    private String computePlanHash(Plan plan) {
        JSONArray categories = categoriesJson(plan);
        return CleanJson.planHash(plan.scope, categories);
    }

    private JSONArray categoriesJson(Plan plan) {
        JSONArray categories = new JSONArray();
        CleanScope scope = CleanScope.parse(plan.scope);
        for (CleanCategory category : CleanCategory.values()) {
            if (!scope.includes(category)) {
                continue;
            }
            JSONArray items = new JSONArray();
            for (Item item : plan.items) {
                if (category.name().equals(item.category)) {
                    items.put(CleanJson.itemJson(item.category, item.subCategory, item.id,
                            item.location, item.sizeBytes, item.updatedAtMillis,
                            item.action, item.reason));
                }
            }
            categories.put(CleanJson.categorySummary(category.name(), items));
        }
        return categories;
    }

    private JSONObject buildPreviewJson(String operationId, String generatedAt, Plan plan) {
        JSONObject root = new JSONObject();
        root.put("application", APPLICATION);
        root.put("operationId", operationId);
        root.put("generatedAt", generatedAt);
        root.put("scope", plan.scope);
        root.put("settingsRetention", CleanJson.SETTINGS_RETENTION);
        root.put("planHash", plan.planHash);
        root.put("categories", categoriesJson(plan));
        return root;
    }

    private JSONObject buildManifest(String operationId, CleanScope scope, String timestamp,
            String status, Plan plan, boolean verificationPassed, int remainingDeletes) {
        JSONObject root = new JSONObject();
        root.put("schemaVersion", CleanJson.SCHEMA_VERSION);
        root.put("application", APPLICATION);
        root.put("operationId", operationId);
        root.put("timestamp", timestamp);
        root.put("generatedAt", timestamp);
        root.put("scope", scope.name());
        root.put("status", status);
        root.put("settingsRetention", CleanJson.SETTINGS_RETENTION);
        root.put("planHash", plan.planHash);
        JSONObject verification = new JSONObject();
        verification.put("passed", verificationPassed);
        verification.put("remainingDeletes", remainingDeletes);
        root.put("verification", verification);
        root.put("distributedAtomicity", false);
        return root;
    }

    private JSONArray manifestEntries(Plan plan, boolean executed) {
        JSONArray entries = new JSONArray();
        for (Item item : plan.items) {
            JSONObject entry = new JSONObject();
            entry.put("category", item.category);
            entry.put("objectCategory", item.category);
            entry.put("subCategory", item.subCategory);
            entry.put("id", item.id);
            entry.put("objectId", item.id);
            entry.put("location", item.location);
            entry.put("originalStorageLocation", item.location);
            entry.put("sizeBytes", item.sizeBytes);
            entry.put("updatedAtMillis", item.updatedAtMillis);
            entry.put("action", item.action.name());
            entry.put("reason", item.reason);
            entry.put("result", executed ? item.result : "PENDING");
            entry.put("failureReason", item.failureReason == null ? "" : item.failureReason);
            entries.put(entry);
        }
        return entries;
    }

    private JSONObject completedResultFromManifest(String operationId, Path manifestFile,
            JSONObject manifest) {
        JSONObject response = new JSONObject();
        response.put("operationId", operationId);
        response.put("application", APPLICATION);
        response.put("executedAt", manifest.optString("timestamp",
                Instant.now().toString()));
        response.put("status", "COMPLETED");
        response.put("manifestPath", manifestFile.toAbsolutePath().normalize().toString());
        JSONArray items = new JSONArray();
        JSONArray entries = manifest.optJSONArray("entries");
        if (entries != null) {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) {
                    continue;
                }
                items.put(CleanJson.resultItemJson(entry.optString("category", ""),
                        entry.optString("subCategory", ""),
                        entry.optString("id", entry.optString("objectId", "")),
                        entry.optString("location", ""), entry.optString("action", ""),
                        entry.optString("result", "DELETED"),
                        entry.optString("failureReason", "")));
            }
        }
        response.put("items", items);
        return response;
    }

    private JSONObject readManifestObject(Path file) {
        try {
            return new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Invalid CLEAN manifest " + file
                    + ": " + e.getMessage(), e);
        }
    }

    private void writeManifest(String operationId, JSONObject manifest) {
        Path dir = manifestsDir();
        Path target = dir.resolve(operationId + ".json");
        Path tmp = dir.resolve(operationId + ".json.tmp");
        try {
            Files.createDirectories(dir);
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

    // ------------------------------------------------------------ helpers

    private Connection openConnection() throws SQLException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (Throwable ignored) {
            // DriverManager may still resolve the registered driver.
        }
        Path db = paths.databaseFile();
        if (db == null) {
            throw new SQLException("Evolution database path is unavailable");
        }
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA busy_timeout = 30000;");
        } catch (SQLException ignored) {
            // pragma best effort
        }
        return conn;
    }

    private static boolean tableExists(Connection conn, String table) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT name FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isWithin(Path root, Path candidate) {
        if (root == null || candidate == null) {
            return false;
        }
        Path rootAbs = root.toAbsolutePath().normalize();
        Path abs = candidate.toAbsolutePath().normalize();
        if (!abs.startsWith(rootAbs)) {
            return false;
        }
        Path probe = abs;
        while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
            probe = probe.getParent();
        }
        if (probe == null) {
            return false;
        }
        try {
            Path realRoot = Files.exists(rootAbs, LinkOption.NOFOLLOW_LINKS)
                    ? rootAbs.toRealPath() : rootAbs;
            Path realProbe = probe.toRealPath();
            return realProbe.startsWith(realRoot);
        } catch (IOException e) {
            return false;
        }
    }

    private static long safeMtime(Path path) {
        try {
            return Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }

    private static long safeSize(Path path) {
        try {
            return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    ? Files.size(path) : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static long directorySize(Path directory) {
        try (Stream<Path> stream = Files.walk(directory)) {
            long total = 0L;
            for (Path p : stream.filter(p -> Files.isRegularFile(p,
                    LinkOption.NOFOLLOW_LINKS)).toList()) {
                total += safeSize(p);
            }
            return total;
        } catch (Exception e) {
            return 0L;
        }
    }
}
