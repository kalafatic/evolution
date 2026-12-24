package eu.kalafatic.evolution.controller.tests.clean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import eu.kalafatic.evolution.controller.clean.CleanAction;
import eu.kalafatic.evolution.controller.clean.CleanCategory;
import eu.kalafatic.evolution.controller.clean.CleanJson;
import eu.kalafatic.evolution.controller.clean.CleanProgressListener;
import eu.kalafatic.evolution.controller.clean.CleanScope;
import eu.kalafatic.evolution.controller.clean.CleanupAdapterException;
import eu.kalafatic.evolution.controller.clean.CleanupApplicationAdapter;
import eu.kalafatic.evolution.controller.clean.EvolutionCleanupService;
import eu.kalafatic.evolution.controller.clean.UnifiedCleanService;
import eu.kalafatic.evolution.controller.orchestration.EvolutionServer;

/**
 * Unified CLEAN orchestration tests: all-service preview, confirmation, stale
 * plan-hash blocking, partial failure/retry/idempotence, unavailable services,
 * ENR model ownership delegation, scope isolation and shared HTTP/Web surface.
 */
public class UnifiedCleanServiceTest {

    private CleanTestFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = CleanTestFixture.create("evo-unified-clean-test-");
    }

    @After
    public void tearDown() {
        if (fixture != null) {
            fixture.close();
        }
    }

    private static final class StubAdapter implements CleanupApplicationAdapter {
        final String application;
        int previewCalls;
        int executeCalls;
        int manifestCalls;
        int planVersion;
        CleanupAdapterException previewError;
        CleanupAdapterException executeError;
        String executeStatus = "COMPLETED";
        int previewCounter;

        StubAdapter(String application) {
            this.application = application;
        }

        @Override
        public String application() {
            return application;
        }

        @Override
        public JSONObject preview(CleanScope scope) throws CleanupAdapterException {
            previewCalls++;
            if (previewError != null) {
                throw previewError;
            }
            String operationId = application.toLowerCase() + "-preview-"
                    + (++previewCounter);
            JSONObject root = new JSONObject();
            root.put("application", application);
            root.put("operationId", operationId);
            root.put("generatedAt", "2026-01-01T00:00:00Z");
            root.put("scope", scope.name());
            root.put("settingsRetention", 10);
            root.put("planHash", "stub-plan-" + application + "-" + planVersion + "-"
                    + scope.name());
            JSONArray categories = new JSONArray();
            for (CleanCategory category : CleanCategory.values()) {
                if (!scope.includes(category)) {
                    continue;
                }
                JSONArray items = new JSONArray();
                switch (category) {
                    case SETTINGS -> items.put(item(category, "stub-settings",
                            application + "-settings", CleanAction.RETAIN));
                    case SESSIONS -> {
                        items.put(item(category, "stub-sessions", application + "-session",
                                CleanAction.DELETE));
                        if (planVersion > 0) {
                            items.put(item(category, "stub-sessions",
                                    application + "-new-delete", CleanAction.DELETE));
                        }
                    }
                    case CHATS -> items.put(item(category, "stub-chats",
                            application + "-chat", CleanAction.RETAIN));
                    case PROJECTS -> items.put(item(category, "stub-projects",
                            application + "-project", CleanAction.DELETE));
                    case REPOSITORY_REGISTRATIONS -> items.put(item(category,
                            "stub-repos", application + "-repo-reg", CleanAction.DELETE));
                    case EVO_MODEL_REGISTRATIONS -> items.put(item(category,
                            "registrations", application + "-owned-model-reg",
                            CleanAction.DELETE));
                    case EVO_MODEL_ARTIFACTS -> {
                        items.put(item(category, "artifacts",
                                application + "-owned-model", CleanAction.DELETE));
                        items.put(item(category, "artifacts",
                                application + "-non-owned-model", CleanAction.EXCLUDE));
                    }
                    case CACHES -> items.put(item(category, "stub-caches",
                            application + "-cache", CleanAction.DELETE));
                    default -> {
                    }
                }
                JSONObject cat = CleanJson.categorySummary(category.name(), items);
                categories.put(cat);
            }
            root.put("categories", categories);
            return root;
        }

        private static JSONObject item(CleanCategory category, String subCategory,
                String id, CleanAction action) {
            return CleanJson.itemJson(category.name(), subCategory, id,
                    "stub://" + id, 0L, 0L, action, "stub " + action.name());
        }

        @Override
        public JSONObject execute(String operationId, CleanScope scope, boolean confirm)
                throws CleanupAdapterException {
            executeCalls++;
            if (executeError != null) {
                throw executeError;
            }
            if (!confirm) {
                throw new IllegalArgumentException("stub requires confirmation");
            }
            JSONObject root = new JSONObject();
            root.put("application", application);
            root.put("operationId", operationId);
            root.put("executedAt", "2026-01-01T00:00:01Z");
            root.put("status", executeStatus);
            root.put("manifestPath", "stub://" + application + "/" + operationId);
            JSONArray items = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("category", "SESSIONS");
            item.put("subCategory", "stub-sessions");
            item.put("id", application + "-session");
            item.put("location", "stub://" + application + "/session");
            item.put("action", "DELETE");
            item.put("result", "FAILED".equals(executeStatus) ? "FAILED" : "DELETED");
            item.put("failureReason", "FAILED".equals(executeStatus)
                    ? "stub injected failure" : "");
            items.put(item);
            root.put("items", items);
            return root;
        }

        @Override
        public JSONObject listManifests() {
            manifestCalls++;
            JSONObject root = new JSONObject();
            root.put("application", application);
            root.put("manifests", new JSONArray());
            return root;
        }

        @Override
        public JSONObject readManifest(String operationId) {
            JSONObject root = new JSONObject();
            root.put("application", application);
            root.put("operationId", operationId);
            root.put("status", "PREVIEW");
            return root;
        }
    }

    private List<StubAdapter> defaultAdapters() {
        List<StubAdapter> adapters = new ArrayList<>();
        adapters.add(new StubAdapter("DCODE"));
        adapters.add(new StubAdapter("DSTUDIO"));
        adapters.add(new StubAdapter("ENR"));
        return adapters;
    }

    private UnifiedCleanService newService(List<StubAdapter> adapters) {
        EvolutionCleanupService local = fixture.service();
        return new UnifiedCleanService(local, new ArrayList<>(adapters),
                fixture.manifests.resolve("consolidated"));
    }

    @Test
    public void previewAndExecuteEmitDetailedProgressEvents() throws Exception {
        List<StubAdapter> adapters = defaultAdapters();
        UnifiedCleanService service = newService(adapters);
        List<String> events = new ArrayList<>();
        CleanProgressListener listener = (step, total, stage, detail) ->
                events.add(step + "/" + total + "|" + stage + "|" + detail);

        JSONObject preview = service.preview(CleanScope.GLOBAL, listener);
        assertFalse("preview must emit progress events", events.isEmpty());
        String joined = String.join("\n", events);
        assertTrue("progress must announce local Evolution preview starting: " + joined,
                joined.contains("|EVOLUTION|") && joined.contains("local Evolution CLEAN preview starting"));
        assertTrue("progress must include local database/workspace detail: " + joined,
                joined.contains("database=") && joined.contains("workspace="));
        assertTrue("progress must announce DCODE contact: " + joined,
                joined.contains("|DCODE|") && joined.contains("contacting CLEAN endpoint"));
        assertTrue("progress must announce DSTUDIO contact: " + joined,
                joined.contains("|DSTUDIO|"));
        assertTrue("progress must announce ENR contact: " + joined,
                joined.contains("|ENR|"));
        assertTrue("progress must report per-application completion timing: " + joined,
                joined.contains("preview READY in ") && joined.contains(" ms"));
        assertTrue("progress must report consolidated plan hash and manifest write: " + joined,
                joined.contains("|PLAN|") && joined.contains("computing consolidated plan hash"));
        assertTrue("progress must report manifest write: " + joined,
                joined.contains("|MANIFEST|") && joined.contains("writing preview manifest"));
        String first = events.get(0);
        assertTrue("first event must carry deterministic total progress: " + first,
                first.startsWith("0/") && !first.startsWith("0/0"));

        events.clear();
        JSONObject result = service.execute(preview.getString("operationId"),
                CleanScope.GLOBAL, true, preview.getString("planHash"), listener);
        assertEquals("SUCCESS", result.optString("status"));
        String execJoined = String.join("\n", events);
        assertTrue("execute must announce start: " + execJoined,
                execJoined.contains("|EXECUTE|") && execJoined.contains("CLEAN execute started"));
        assertTrue("execute must report live re-preview timing: " + execJoined,
                execJoined.contains("live re-preview ") && execJoined.contains(" ms"));
        assertTrue("execute must report per-app execution: " + execJoined,
                execJoined.contains("executing CLEAN operation="));
        assertTrue("execute must report final manifest write and completion: " + execJoined,
                execJoined.contains("writing final CLEAN manifest")
                        && execJoined.contains("CLEAN execute complete status="));
    }

    @Test
    public void globalPreviewCallsEveryApplicationAndConsolidatesRows() throws Exception {
        List<StubAdapter> adapters = defaultAdapters();
        UnifiedCleanService service = newService(adapters);
        JSONObject preview = service.preview(CleanScope.GLOBAL);
        assertEquals("EVOLUTION", preview.optString("application"));
        assertEquals("GLOBAL", preview.optString("scope"));
        assertEquals("READY", preview.optString("status"));
        assertEquals(false, preview.optBoolean("distributedAtomicity", true));
        JSONArray apps = preview.optJSONArray("applications");
        assertEquals(4, apps.length());
        List<String> names = new ArrayList<>();
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.optJSONObject(i);
            names.add(app.optString("application"));
            assertEquals("READY", app.optString("status"));
            assertFalse(app.optString("operationId").isBlank());
            assertFalse(app.optString("planHash").isBlank());
        }
        assertTrue(names.contains("EVOLUTION"));
        assertTrue(names.contains("DCODE"));
        assertTrue(names.contains("DSTUDIO"));
        assertTrue(names.contains("ENR"));
        for (StubAdapter adapter : adapters) {
            assertEquals("Each application preview must be called once",
                    1, adapter.previewCalls);
        }
        JSONArray categories = preview.optJSONArray("categories");
        assertEquals("4 applications x 8 GLOBAL categories", 32, categories.length());
        boolean foundDcodeSessionsRow = false;
        for (int i = 0; i < categories.length(); i++) {
            JSONObject row = categories.optJSONObject(i);
            if ("DCODE".equals(row.optString("application"))
                    && "SESSIONS".equals(row.optString("category"))) {
                foundDcodeSessionsRow = true;
                assertEquals("READY", row.optString("status"));
                assertTrue(row.optInt("toDelete") > 0);
            }
        }
        assertTrue(foundDcodeSessionsRow);
    }

    @Test
    public void confirmationAndPlanHashMismatchAreEnforced() throws Exception {
        List<StubAdapter> adapters = defaultAdapters();
        UnifiedCleanService service = newService(adapters);
        JSONObject preview = service.preview(CleanScope.SESSIONS_CHATS);
        String opId = preview.optString("operationId");
        String planHash = preview.optString("planHash");
        assertThrows(IllegalArgumentException.class,
                () -> service.execute(opId, CleanScope.SESSIONS_CHATS, false, planHash));
        assertThrows(IllegalStateException.class,
                () -> service.execute(opId, CleanScope.SESSIONS_CHATS, true, "wrong-plan"));
        assertThrows(IllegalStateException.class,
                () -> service.execute("clean-missing", CleanScope.SESSIONS_CHATS, true,
                        planHash));
        for (StubAdapter adapter : adapters) {
            assertEquals("No execute may be called before confirmation/plan validation",
                    0, adapter.executeCalls);
        }
    }

    @Test
    public void contextPreviewOnlyIncludesScopeCategories() throws Exception {
        List<StubAdapter> adapters = defaultAdapters();
        UnifiedCleanService service = newService(adapters);
        JSONObject preview = service.preview(CleanScope.EVO_MODELS);
        JSONArray categories = preview.optJSONArray("categories");
        assertEquals("4 applications x 2 EVO_MODELS categories", 8,
                categories.length());
        for (int i = 0; i < categories.length(); i++) {
            String category = categories.optJSONObject(i).optString("category");
            assertTrue("Only EVO model categories allowed, got " + category,
                    "EVO_MODEL_REGISTRATIONS".equals(category)
                            || "EVO_MODEL_ARTIFACTS".equals(category));
        }
        for (StubAdapter adapter : adapters) {
            assertEquals("Scoped preview must pass EVO_MODELS",
                    1, adapter.previewCalls);
        }
        JSONObject projects = service.preview(CleanScope.PROJECTS);
        JSONArray projectCategories = projects.optJSONArray("categories");
        assertEquals(4, projectCategories.length());
        for (int i = 0; i < projectCategories.length(); i++) {
            assertEquals("PROJECTS",
                    projectCategories.optJSONObject(i).optString("category"));
        }
    }

    @Test
    public void stalePreviewBlocksAllExecutionBeforeAnyDeletion() throws Exception {
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-stale',1,'2026-01-01T00:00:00','2026-01-01T00:00:00','TERMINATED')");
        List<StubAdapter> adapters = defaultAdapters();
        StubAdapter dcode = adapters.get(0);
        UnifiedCleanService service = newService(adapters);
        JSONObject preview = service.preview(CleanScope.SESSIONS_CHATS);
        // Simulate remote live state changing after preview.
        dcode.planVersion = 1;
        JSONObject result = service.execute(preview.optString("operationId"),
                CleanScope.SESSIONS_CHATS, true, preview.optString("planHash"));
        assertEquals("BLOCKED", result.optString("status"));
        assertEquals("No application may execute when a preview is stale",
                0, dcode.executeCalls);
        for (StubAdapter adapter : adapters) {
            assertEquals("Stale CLEAN operation must not execute any remote app",
                    0, adapter.executeCalls);
        }
        assertEquals("Local deletion must not run when stale plan is detected",
                1, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-stale'"));
        JSONArray apps = result.optJSONArray("applications");
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.optJSONObject(i);
            assertEquals("All applications should be blocked in a stale operation",
                    "BLOCKED", app.optString("status"));
        }
    }

    @Test
    public void partialFailureRetryAndRepeatedExecutionAreHandled() throws Exception {
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-retry',1,'2026-01-01T00:00:00','2026-01-01T00:00:00','TERMINATED')");
        List<StubAdapter> adapters = defaultAdapters();
        StubAdapter dcode = adapters.get(0);
        StubAdapter dstudio = adapters.get(1);
        StubAdapter enr = adapters.get(2);
        dcode.executeStatus = "FAILED";
        enr.executeError = new CleanupAdapterException(
                CleanupAdapterException.STATUS_UNAVAILABLE, "ENR service unavailable");
        UnifiedCleanService service = newService(adapters);
        JSONObject preview = service.preview(CleanScope.SESSIONS_CHATS);
        JSONObject first = service.execute(preview.optString("operationId"),
                CleanScope.SESSIONS_CHATS, true, preview.optString("planHash"));
        assertEquals("PARTIAL_SUCCESS", first.optString("status"));
        assertEquals(0, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-retry'"));
        assertEquals(1, dcode.executeCalls);
        assertEquals(1, dstudio.executeCalls);
        assertEquals(1, enr.executeCalls);
        JSONObject firstApps = appsByName(first.optJSONArray("applications"));
        assertEquals("SUCCESS", firstApps.getJSONObject("EVOLUTION").optString("status"));
        assertEquals("FAILED", firstApps.getJSONObject("DCODE").optString("status"));
        assertEquals("SUCCESS", firstApps.getJSONObject("DSTUDIO").optString("status"));
        assertEquals("UNAVAILABLE", firstApps.getJSONObject("ENR").optString("status"));

        // Retry the same operation after the transient failures are resolved.
        dcode.executeStatus = "COMPLETED";
        enr.executeError = null;
        JSONObject retry = service.execute(preview.optString("operationId"),
                CleanScope.SESSIONS_CHATS, true, preview.optString("planHash"));
        assertEquals("SUCCESS", retry.optString("status"));
        JSONObject retryApps = appsByName(retry.optJSONArray("applications"));
        assertEquals("SUCCESS", retryApps.getJSONObject("EVOLUTION").optString("status"));
        assertEquals("SUCCESS", retryApps.getJSONObject("DCODE").optString("status"));
        assertEquals("SUCCESS", retryApps.getJSONObject("DSTUDIO").optString("status"));
        assertEquals("SUCCESS", retryApps.getJSONObject("ENR").optString("status"));
        assertEquals("Successful DSTUDIO must not be re-executed on retry",
                1, dstudio.executeCalls);
        assertEquals(2, dcode.executeCalls);
        assertEquals(2, enr.executeCalls);

        // Repeated execution of a completed operation is idempotent.
        JSONObject repeat = service.execute(preview.optString("operationId"),
                CleanScope.SESSIONS_CHATS, true, preview.optString("planHash"));
        assertEquals("SUCCESS", repeat.optString("status"));
        assertEquals(2, dcode.executeCalls);
        assertEquals(2, enr.executeCalls);
        int totalManifests = service.listManifests().optJSONArray("manifests").length();
        assertTrue(totalManifests >= 1);
    }

    @Test
    public void unavailableServiceAtPreviewIsReportedAndNeverExecuted() throws Exception {
        List<StubAdapter> adapters = defaultAdapters();
        StubAdapter enr = adapters.get(2);
        enr.previewError = new CleanupAdapterException(
                CleanupAdapterException.STATUS_UNAVAILABLE, "ENR unreachable");
        UnifiedCleanService service = newService(adapters);
        JSONObject preview = service.preview(CleanScope.SESSIONS_CHATS);
        JSONObject apps = appsByName(preview.optJSONArray("applications"));
        assertEquals("UNAVAILABLE", apps.getJSONObject("ENR").optString("status"));
        assertEquals("READY", apps.getJSONObject("DCODE").optString("status"));
        JSONObject result = service.execute(preview.optString("operationId"),
                CleanScope.SESSIONS_CHATS, true, preview.optString("planHash"));
        assertEquals("PARTIAL_SUCCESS", result.optString("status"));
        assertEquals("ENR must not be executed when unavailable during preview",
                0, enr.executeCalls);
        JSONObject resultApps = appsByName(result.optJSONArray("applications"));
        assertEquals("UNAVAILABLE", resultApps.getJSONObject("ENR").optString("status"));
    }

    @Test
    public void evoModelCleanupIsDelegatedToEnrAndLocalNonEvoFilesArePreserved()
            throws Exception {
        Files.createDirectories(fixture.models.resolve("ollama-shared"));
        Files.writeString(fixture.models.resolve("ollama-shared").resolve("model.gguf"),
                "OLLAMA");
        Files.createDirectories(fixture.models.resolve("evo-local"));
        Files.writeString(fixture.models.resolve("evo-local").resolve("model.evo"), "EVO");
        List<StubAdapter> adapters = defaultAdapters();
        StubAdapter enr = adapters.get(2);
        UnifiedCleanService service = newService(adapters);
        JSONObject preview = service.preview(CleanScope.EVO_MODELS);
        JSONObject apps = appsByName(preview.optJSONArray("applications"));
        assertEquals("READY", apps.getJSONObject("ENR").optString("status"));
        JSONArray categories = preview.optJSONArray("categories");
        boolean foundOwnedDelete = false;
        boolean foundNonOwnedExclude = false;
        boolean foundEvolutionModelBoundary = false;
        for (int i = 0; i < categories.length(); i++) {
            JSONObject row = categories.optJSONObject(i);
            if (!"ENR".equals(row.optString("application"))) {
                if ("EVOLUTION".equals(row.optString("application"))
                        && "EVO_MODEL_ARTIFACTS".equals(row.optString("category"))) {
                    foundEvolutionModelBoundary = true;
                }
                continue;
            }
            JSONArray items = row.optJSONArray("items");
            if (items == null) {
                continue;
            }
            for (int j = 0; j < items.length(); j++) {
                JSONObject item = items.optJSONObject(j);
                if ("ENR-owned-model".equals(item.optString("id"))
                        && "DELETE".equals(item.optString("action"))) {
                    foundOwnedDelete = true;
                }
                if ("ENR-non-owned-model".equals(item.optString("id"))
                        && "EXCLUDE".equals(item.optString("action"))) {
                    foundNonOwnedExclude = true;
                }
            }
        }
        assertTrue(foundOwnedDelete);
        assertTrue(foundNonOwnedExclude);
        assertTrue(foundEvolutionModelBoundary);
        JSONObject result = service.execute(preview.optString("operationId"),
                CleanScope.EVO_MODELS, true, preview.optString("planHash"));
        assertTrue("SUCCESS".equals(result.optString("status"))
                || "PARTIAL_SUCCESS".equals(result.optString("status")));
        assertEquals("ENR owns model deletion; Evolution delegates exactly once",
                1, enr.executeCalls);
        assertTrue(Files.exists(fixture.models.resolve("ollama-shared")
                .resolve("model.gguf")));
        assertTrue(Files.exists(fixture.models.resolve("evo-local")
                .resolve("model.evo")));
    }

    @Test
    public void httpApiAndWebCleanPageUseSharedUnifiedService() throws Exception {
        List<StubAdapter> adapters = defaultAdapters();
        UnifiedCleanService service = newService(adapters);
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        EvolutionServer server = new EvolutionServer(port);
        server.setUnifiedCleanService(service);
        server.startServer();
        try {
            Response page = request(port, "GET", "/clean?runtime=SWT", null);
            assertEquals(200, page.code);
            assertTrue(page.body.contains("Application"));
            assertTrue(page.body.contains("To delete"));
            assertTrue(page.body.contains("Excluded"));
            assertTrue(page.body.contains("Status"));
            assertTrue(page.body.contains("CLEAN"));
            Response js = request(port, "GET", "/clean.js?runtime=SWT", null);
            assertEquals(200, js.code);
            assertTrue(js.body.contains("/api/v1/clean/preview"));
            assertTrue(js.body.contains("/api/v1/clean/execute"));

            Response preview = request(port, "POST",
                    "/api/v1/clean/preview?runtime=SWT", "{\"scope\":\"EVO_MODELS\"}");
            assertEquals(200, preview.code);
            JSONObject previewJson = new JSONObject(preview.body);
            assertEquals("EVOLUTION", previewJson.optString("application"));
            assertEquals(4, previewJson.optJSONArray("applications").length());
            for (StubAdapter adapter : adapters) {
                assertTrue("HTTP preview must call " + adapter.application(),
                        adapter.previewCalls >= 1);
            }
            String opId = previewJson.optString("operationId");
            String planHash = previewJson.optString("planHash");

            Response noConfirm = request(port, "POST",
                    "/api/v1/clean/execute?runtime=SWT",
                    "{\"operationId\":\"" + opId + "\",\"scope\":\"EVO_MODELS\"}");
            assertEquals(400, noConfirm.code);
            Response wrongHash = request(port, "POST",
                    "/api/v1/clean/execute?runtime=SWT",
                    "{\"operationId\":\"" + opId + "\",\"scope\":\"EVO_MODELS\","
                            + "\"planHash\":\"wrong\",\"confirm\":true}");
            assertEquals(409, wrongHash.code);
            Response aliasPreview = request(port, "GET",
                    "/api/clean/preview?scope=EVO_MODELS&runtime=SWT", null);
            assertEquals(200, aliasPreview.code);
            Response manifests = request(port, "GET",
                    "/api/v1/clean/manifests?runtime=SWT", null);
            assertEquals(200, manifests.code);
            assertTrue(manifests.body.contains(opId));
            Response manifest = request(port, "GET",
                    "/api/v1/clean/manifests/" + opId + "?runtime=SWT", null);
            assertEquals(200, manifest.code);
            assertEquals("PREVIEW", new JSONObject(manifest.body).optString("status"));
            Response appManifest = request(port, "GET",
                    "/api/v1/clean/manifests/" + opId
                            + "/applications/DCODE?runtime=SWT", null);
            assertEquals(200, appManifest.code);
            assertEquals("DCODE", new JSONObject(appManifest.body)
                    .optString("application"));
        } finally {
            server.stopServer();
        }
    }

    private static final class Response {
        final int code;
        final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static Response request(int port, String method, String path, String body)
            throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        connection.setRequestMethod(method);
        connection.setRequestProperty("x-evo-runtime", "SWT");
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = connection.getResponseCode();
        InputStream stream = code >= 400 ? connection.getErrorStream()
                : connection.getInputStream();
        String responseBody = "";
        if (stream != null) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                StringBuilder builder = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    builder.append(line).append('\n');
                }
                responseBody = builder.toString();
            }
        }
        return new Response(code, responseBody);
    }

    private static JSONObject appsByName(JSONArray apps) {
        JSONObject byName = new JSONObject();
        for (int i = 0; i < apps.length(); i++) {
            JSONObject app = apps.optJSONObject(i);
            if (app != null) {
                byName.put(app.optString("application"), app);
            }
        }
        return byName;
    }

    private int count(String sql) throws Exception {
        try (Connection conn = fixture.open();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }
}
