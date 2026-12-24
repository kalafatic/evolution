package eu.kalafatic.evolution.controller.tests.clean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Calendar;
import java.util.GregorianCalendar;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import eu.kalafatic.evolution.controller.clean.CleanScope;
import eu.kalafatic.evolution.controller.clean.EvolutionCleanupService;

/**
 * Isolated Evolution-owned CLEAN tests: settings retention, timestamp fallback,
 * sessions/chats/project/repository/cache cleanup, active-resource blocking,
 * Git/working-tree preservation, model ownership boundary and stale-preview
 * protection. No production data or Git commands are used.
 */
public class EvolutionCleanupServiceTest {

    private CleanTestFixture fixture;

    @Before
    public void setUp() throws Exception {
        fixture = CleanTestFixture.create("evo-clean-test-");
    }

    @After
    public void tearDown() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    public void settingsRetentionKeepsTenNewestWithTimestampFallback() throws Exception {
        try (Connection conn = fixture.open();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO user_preferences (user_id, scope, project_ref, key, "
                             + "value_json, updated_at) VALUES (1, 'USER', NULL, ?, '{}', ?)")) {
            ps.setString(1, "pref-00");
            ps.setString(2, "not-a-timestamp");
            ps.addBatch();
            for (int i = 1; i <= 11; i++) {
                ps.setString(1, "pref-" + String.format("%02d", i));
                ps.setString(2, "2026-01-" + String.format("%02d", i) + "T00:00:00Z");
                ps.addBatch();
            }
            ps.executeBatch();
        }
        EvolutionCleanupService service = fixture.service();
        JSONObject preview = service.preview(CleanScope.SETTINGS);
        assertEquals("EVOLUTION", preview.optString("application"));
        assertEquals("SETTINGS", preview.optString("scope"));
        assertEquals(10, preview.optInt("settingsRetention"));
        JSONArray categories = preview.optJSONArray("categories");
        assertEquals("SETTINGS scope must only include SETTINGS category",
                1, categories.length());
        JSONObject settings = categories.optJSONObject(0);
        assertEquals("SETTINGS", settings.optString("category"));
        assertEquals(10, settings.optInt("retained"));
        assertEquals(2, settings.optInt("toDelete"));
        assertEquals(12, settings.optInt("found"));

        String operationId = preview.optString("operationId");
        assertThrows(IllegalArgumentException.class,
                () -> service.execute(operationId, CleanScope.SETTINGS, false));
        JSONObject result = service.execute(operationId, CleanScope.SETTINGS, true);
        assertEquals("COMPLETED", result.optString("status"));

        assertEquals(10, count("SELECT COUNT(*) FROM user_preferences"));
        assertTrue(existsPreference("pref-11"));
        assertTrue(existsPreference("pref-10"));
        assertTrue(existsPreference("pref-02"));
        assertFalse(existsPreference("pref-01"));
        assertFalse(existsPreference("pref-00"));

        JSONObject manifests = service.listManifests();
        JSONArray list = manifests.optJSONArray("manifests");
        assertNotNull(list);
        boolean foundManifest = false;
        for (int i = 0; i < list.length(); i++) {
            JSONObject entry = list.optJSONObject(i);
            if (entry != null && operationId.equals(entry.optString("operationId"))) {
                foundManifest = true;
                assertEquals("COMPLETED", entry.optString("status"));
            }
        }
        assertTrue(foundManifest);
        assertTrue(service.readManifest(operationId).orElse("").contains(operationId));

        JSONObject repeated = service.execute(operationId, CleanScope.SETTINGS, true);
        assertEquals("COMPLETED", repeated.optString("status"));
        assertEquals(10, count("SELECT COUNT(*) FROM user_preferences"));
    }

    @Test
    public void settingsRetentionTieBreakKeepsStableKeysAndFewerThanTen() throws Exception {
        try (Connection conn = fixture.open();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO user_preferences (user_id, scope, project_ref, key, "
                             + "value_json, updated_at) VALUES (1, 'USER', NULL, ?, '{}', "
                             + "'2026-02-01T00:00:00Z')")) {
            for (int i = 0; i < 11; i++) {
                ps.setString(1, "tie-" + String.format("%02d", i));
                ps.addBatch();
            }
            ps.executeBatch();
        }
        EvolutionCleanupService service = fixture.service();
        JSONObject preview = service.preview(CleanScope.SETTINGS);
        JSONObject settings = preview.optJSONArray("categories").optJSONObject(0);
        assertEquals(10, settings.optInt("retained"));
        assertEquals(1, settings.optInt("toDelete"));
        JSONObject result = service.execute(preview.optString("operationId"),
                CleanScope.SETTINGS, true);
        assertEquals("COMPLETED", result.optString("status"));
        assertTrue(existsPreference("tie-00"));
        assertTrue(existsPreference("tie-09"));
        assertFalse(existsPreference("tie-10"));
    }

    @Test
    public void globalCleanupPreservesGitTreesAndNonEvoModelsAndBlocksActiveData()
            throws Exception {
        Path activeRoot = fixture.root.resolve("active-project");
        Path obsoleteRoot = fixture.root.resolve("obsolete-project");
        writeProjectTree(activeRoot, "ACTIVE-SOURCE");
        writeProjectTree(obsoleteRoot, "OBSOLETE-SOURCE");
        Files.createDirectories(fixture.models.resolve("ollama-model"));
        Files.writeString(fixture.models.resolve("ollama-model").resolve("model.gguf"),
                "OLLAMA-BYTE");
        Files.createDirectories(fixture.models.resolve("evo-test"));
        Files.writeString(fixture.models.resolve("evo-test").resolve("model.evo"),
                "EVO-BYTE");
        Files.writeString(fixture.models.resolve("model-state.properties"),
                "version=2\n");

        Files.createDirectories(fixture.shared.resolve("sessions").resolve("c-active"));
        Files.writeString(fixture.shared.resolve("sessions").resolve("c-active")
                .resolve("snapshot.txt"), "active");
        Files.createDirectories(fixture.shared.resolve("sessions").resolve("c-done"));
        Files.writeString(fixture.shared.resolve("sessions").resolve("c-done")
                .resolve("snapshot.txt"), "done");
        Files.createDirectories(fixture.shared.resolve("sessions").resolve("orphan-session"));
        Files.writeString(fixture.shared.resolve("sessions").resolve("orphan-session")
                .resolve("snapshot.txt"), "orphan");
        Files.writeString(fixture.shared.resolve("conversations").resolve("c-active.jsonl"),
                "{}\n");
        Files.writeString(fixture.shared.resolve("conversations").resolve("c-done.jsonl"),
                "{}\n");
        Files.writeString(fixture.shared.resolve("conversations").resolve("orphan-chat.jsonl"),
                "{}\n");
        Files.writeString(fixture.forgeState.resolve("active-forge.json"),
                "{\"sessionId\":\"active-forge\",\"status\":\"RUNNING\"}");
        Files.writeString(fixture.forgeState.resolve("done-forge.json"),
                "{\"sessionId\":\"done-forge\",\"status\":\"COMPLETED\"}");

        Path staleTmp = fixture.evoHome.resolve("ports.properties.tmp");
        Files.writeString(staleTmp, "old");
        long old = System.currentTimeMillis() - 120_000L;
        Files.setLastModifiedTime(staleTmp, FileTime.fromMillis(old));
        Path recentTmp = fixture.evoHome.resolve("recent.tmp");
        Files.writeString(recentTmp, "recent");

        String nowIso = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-auth-active',1,'" + nowIso + "','" + nowIso + "','ACTIVE')");
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-auth-ended',1,'2026-01-01T00:00:00','2026-01-01T00:00:00','TERMINATED')");
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-auth-stale',1,'2025-01-01T00:00:00','2025-01-01T00:00:00','ACTIVE')");
        fixture.exec("INSERT INTO cognitive_sessions (id,kind,status,started_at,"
                + "last_activity_at,project_ref) VALUES ('c-active','CONVERSATION','ACTIVE',"
                + "1767225600000,1767225600000,'" + activeRoot.toString() + "')");
        fixture.exec("INSERT INTO cognitive_sessions (id,kind,status,started_at,"
                + "last_activity_at,project_ref) VALUES ('c-done','CONVERSATION','COMPLETED',"
                + "1767225600000,1767225600000,'" + obsoleteRoot.toString() + "')");
        fixture.exec("INSERT INTO session_relationships (from_session_id,to_session_id,kind,created_at) "
                + "VALUES ('c-active','c-done','CONTINUES',1)");
        fixture.exec("INSERT INTO session_relationships (from_session_id,to_session_id,kind,created_at) "
                + "VALUES ('c-done','missing-session','CONTINUES',1)");
        fixture.exec("INSERT INTO session_snapshots (id,session_id,kind,created_at) "
                + "VALUES ('snap-active','c-active','FULL',1)");
        fixture.exec("INSERT INTO session_snapshots (id,session_id,kind,created_at) "
                + "VALUES ('snap-done','c-done','FULL',1)");
        fixture.exec("INSERT INTO conversations (id,session_id,title,created_at) "
                + "VALUES ('cv-active','c-active','Active',1)");
        fixture.exec("INSERT INTO conversations (id,session_id,title,created_at) "
                + "VALUES ('cv-done','c-done','Done',1)");
        fixture.exec("INSERT INTO conversations (id,session_id,title,created_at) "
                + "VALUES ('cv-orphan','missing','Orphan',1)");
        fixture.exec("INSERT INTO conversation_messages (conversation_id,sequence,role,content,timestamp) "
                + "VALUES ('cv-active',1,'user','SECRET-ACTIVE',1)");
        fixture.exec("INSERT INTO conversation_messages (conversation_id,sequence,role,content,timestamp) "
                + "VALUES ('cv-done',1,'user','SECRET-DONE',1)");
        fixture.exec("INSERT INTO conversation_messages (conversation_id,sequence,role,content,timestamp) "
                + "VALUES ('cv-orphan',1,'user','SECRET-ORPHAN',1)");
        fixture.exec("INSERT INTO project_knowledge (project_key,project_name,root_path,last_scanned_at) "
                + "VALUES ('pk-active','Active','" + activeRoot + "',1767225600000)");
        fixture.exec("INSERT INTO project_knowledge (project_key,project_name,root_path,last_scanned_at) "
                + "VALUES ('pk-done','Done','" + obsoleteRoot + "',1767225600000)");
        fixture.exec("INSERT INTO project_components (project_knowledge_id,component_path) "
                + "VALUES (2,'src/Obsolete.java')");
        fixture.exec("INSERT INTO architectural_decisions (project_knowledge_id,decision_id,title) "
                + "VALUES (2,'ADR-2','obsolete')");
        fixture.exec("INSERT INTO known_issues (project_knowledge_id,title) "
                + "VALUES (2,'obsolete issue')");
        fixture.exec("INSERT INTO implementation_history (project_knowledge_id,summary) "
                + "VALUES (2,'obsolete implementation')");
        fixture.exec("INSERT INTO build_results (project_knowledge_id,command) "
                + "VALUES (2,'mvn verify')");
        fixture.exec("INSERT INTO test_results (project_knowledge_id,suite) "
                + "VALUES (2,'obsolete-suite')");
        fixture.exec("INSERT INTO repository_snapshots (project_knowledge_id,snapshot_ref,root_path,created_at) "
                + "VALUES (1,'ref-active','" + activeRoot + "',1767225600000)");
        fixture.exec("INSERT INTO repository_snapshots (project_knowledge_id,snapshot_ref,root_path,created_at) "
                + "VALUES (2,'ref-done','" + obsoleteRoot + "',1767225600000)");

        EvolutionCleanupService service = fixture.service();
        JSONObject preview = service.preview(CleanScope.GLOBAL);
        JSONArray categories = preview.optJSONArray("categories");
        assertEquals(8, categories.length());
        assertEquals("DELETE", itemAction(categories, "SESSIONS", "sessions",
                "s-auth-ended"));
        assertEquals("BLOCK", itemAction(categories, "SESSIONS", "sessions",
                "s-auth-active"));
        assertEquals("DELETE", itemAction(categories, "SESSIONS", "sessions",
                "s-auth-stale"));
        assertEquals("BLOCK", itemAction(categories, "SESSIONS", "session_relationships",
                "1"));
        assertEquals("DELETE", itemAction(categories, "SESSIONS", "session_relationships",
                "2"));
        assertEquals("DELETE", itemAction(categories, "SESSIONS", "session_directories",
                "c-done"));
        assertEquals("BLOCK", itemAction(categories, "SESSIONS", "session_directories",
                "c-active"));
        assertEquals("DELETE", itemAction(categories, "SESSIONS", "session_directories",
                "orphan-session"));
        assertEquals("DELETE", itemAction(categories, "CHATS", "conversations",
                "cv-done"));
        assertEquals("BLOCK", itemAction(categories, "CHATS", "conversations",
                "cv-active"));
        assertEquals("DELETE", itemAction(categories, "CHATS", "transcripts",
                "orphan-chat"));
        assertEquals("BLOCK", itemAction(categories, "PROJECTS", "project_knowledge",
                "1"));
        assertEquals("DELETE", itemAction(categories, "PROJECTS", "project_knowledge",
                "2"));
        assertEquals("DELETE", itemAction(categories, "PROJECTS", "project_components",
                "1"));
        assertEquals("BLOCK", itemAction(categories, "REPOSITORY_REGISTRATIONS",
                "repository_snapshots", "1"));
        assertEquals("DELETE", itemAction(categories, "REPOSITORY_REGISTRATIONS",
                "repository_snapshots", "2"));
        assertEquals("EXCLUDE", itemAction(categories, "EVO_MODEL_ARTIFACTS",
                "model-artifacts", "ollama-model"));
        assertEquals("RETAIN", itemAction(categories, "EVO_MODEL_ARTIFACTS",
                "model-artifacts", "evo-test"));
        assertEquals("DELETE", itemAction(categories, "CACHES", "evo-home-temp",
                "ports.properties.tmp"));
        assertEquals("BLOCK", itemAction(categories, "CACHES", "evo-home-temp",
                "recent.tmp"));
        String previewRaw = preview.toString();
        assertFalse("Preview must not contain conversation content",
                previewRaw.contains("SECRET-"));

        JSONObject result = service.execute(preview.optString("operationId"),
                CleanScope.GLOBAL, true);
        assertEquals("COMPLETED", result.optString("status"));
        assertEquals(1, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-auth-active'"));
        assertEquals(0, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-auth-ended'"));
        assertEquals(0, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-auth-stale'"));
        assertEquals(1, count("SELECT COUNT(*) FROM cognitive_sessions WHERE id='c-active'"));
        assertEquals(0, count("SELECT COUNT(*) FROM cognitive_sessions WHERE id='c-done'"));
        assertEquals(1, count("SELECT COUNT(*) FROM session_relationships WHERE id=1"));
        assertEquals(0, count("SELECT COUNT(*) FROM session_relationships WHERE id=2"));
        assertEquals(1, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-auth-active'"));
        assertEquals(0, count("SELECT COUNT(*) FROM conversations WHERE id='cv-done'"));
        assertEquals(1, count("SELECT COUNT(*) FROM conversations WHERE id='cv-active'"));
        assertEquals(1, count("SELECT COUNT(*) FROM conversation_messages "
                + "WHERE conversation_id='cv-active'"));
        assertEquals(0, count("SELECT COUNT(*) FROM conversation_messages "
                + "WHERE conversation_id='cv-done'"));
        assertEquals(0, count("SELECT COUNT(*) FROM conversation_messages "
                + "WHERE conversation_id='cv-orphan'"));
        assertEquals(1, count("SELECT COUNT(*) FROM project_knowledge WHERE id=1"));
        assertEquals(0, count("SELECT COUNT(*) FROM project_knowledge WHERE id=2"));
        assertEquals(0, count("SELECT COUNT(*) FROM project_components"));
        assertEquals(0, count("SELECT COUNT(*) FROM architectural_decisions"));
        assertEquals(0, count("SELECT COUNT(*) FROM repository_snapshots WHERE id=2"));
        assertEquals(1, count("SELECT COUNT(*) FROM repository_snapshots WHERE id=1"));

        assertTrue(Files.isDirectory(fixture.shared.resolve("sessions").resolve("c-active")));
        assertFalse(Files.exists(fixture.shared.resolve("sessions").resolve("c-done")));
        assertFalse(Files.exists(fixture.shared.resolve("sessions")
                .resolve("orphan-session")));
        assertTrue(Files.exists(fixture.shared.resolve("conversations")
                .resolve("c-active.jsonl")));
        assertFalse(Files.exists(fixture.shared.resolve("conversations")
                .resolve("c-done.jsonl")));
        assertFalse(Files.exists(fixture.shared.resolve("conversations")
                .resolve("orphan-chat.jsonl")));
        assertTrue(Files.exists(fixture.forgeState.resolve("active-forge.json")));
        assertFalse(Files.exists(fixture.forgeState.resolve("done-forge.json")));
        assertTrue(Files.exists(activeRoot.resolve(".git").resolve("config")));
        assertTrue(Files.exists(activeRoot.resolve("README.md")));
        assertTrue(Files.exists(obsoleteRoot.resolve(".git").resolve("config")));
        assertTrue(Files.exists(obsoleteRoot.resolve("README.md")));
        assertTrue(Files.exists(fixture.models.resolve("ollama-model")
                .resolve("model.gguf")));
        assertTrue(Files.exists(fixture.models.resolve("evo-test")
                .resolve("model.evo")));
        assertTrue(Files.exists(fixture.models.resolve("model-state.properties")));
        assertFalse(Files.exists(staleTmp));
        assertTrue(Files.exists(recentTmp));
    }

    @Test
    public void modelScopeNeverDeletesModelFilesAndReportsOwnershipBoundary()
            throws Exception {
        Files.createDirectories(fixture.models.resolve("ollama-third-party"));
        Files.writeString(fixture.models.resolve("ollama-third-party").resolve("weights.gguf"),
                "MODEL");
        Files.writeString(fixture.models.resolve("external-model.bin"), "EXTERNAL");
        Files.createDirectories(fixture.models.resolve("evo-owned"));
        Files.writeString(fixture.models.resolve("evo-owned").resolve("model.evo"), "EVO");
        Files.writeString(fixture.models.resolve("model-state.properties"), "version=2\n");
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-keep',1,'2026-01-01T00:00:00','2026-01-01T00:00:00','TERMINATED')");

        EvolutionCleanupService service = fixture.service();
        JSONObject preview = service.preview(CleanScope.EVO_MODELS);
        JSONArray categories = preview.optJSONArray("categories");
        assertEquals(2, categories.length());
        assertEquals("EVO_MODEL_REGISTRATIONS",
                categories.optJSONObject(0).optString("category"));
        assertEquals("EVO_MODEL_ARTIFACTS",
                categories.optJSONObject(1).optString("category"));
        assertEquals("EXCLUDE", itemAction(categories, "EVO_MODEL_ARTIFACTS",
                "model-artifacts", "ollama-third-party"));
        assertEquals("EXCLUDE", itemAction(categories, "EVO_MODEL_ARTIFACTS",
                "model-artifacts", "external-model.bin"));
        assertEquals("RETAIN", itemAction(categories, "EVO_MODEL_ARTIFACTS",
                "model-artifacts", "evo-owned"));

        JSONObject result = service.execute(preview.optString("operationId"),
                CleanScope.EVO_MODELS, true);
        assertEquals("COMPLETED", result.optString("status"));
        assertTrue(Files.exists(fixture.models.resolve("ollama-third-party")
                .resolve("weights.gguf")));
        assertTrue(Files.exists(fixture.models.resolve("external-model.bin")));
        assertTrue(Files.exists(fixture.models.resolve("evo-owned").resolve("model.evo")));
        assertEquals(1, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-keep'"));
    }

    @Test
    public void contextScopesDoNotDeleteUnrelatedCategories() throws Exception {
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-scope',1,'2026-01-01T00:00:00','2026-01-01T00:00:00','TERMINATED')");
        fixture.exec("INSERT INTO project_knowledge (project_key,project_name,root_path,last_scanned_at) "
                + "VALUES ('pk-scope','Scope','/tmp/scope-project',1767225600000)");
        EvolutionCleanupService service = fixture.service();
        JSONObject preview = service.preview(CleanScope.PROJECTS);
        JSONArray categories = preview.optJSONArray("categories");
        assertEquals(1, categories.length());
        assertEquals("PROJECTS", categories.optJSONObject(0).optString("category"));
        JSONObject result = service.execute(preview.optString("operationId"),
                CleanScope.PROJECTS, true);
        assertEquals("COMPLETED", result.optString("status"));
        assertEquals(0, count("SELECT COUNT(*) FROM project_knowledge"));
        assertEquals(1, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-scope'"));
    }

    @Test
    public void stalePreviewPlanHashMismatchIsRejectedBeforeAnyDeletion()
            throws Exception {
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-stale-1',1,'2026-01-01T00:00:00','2026-01-01T00:00:00','TERMINATED')");
        EvolutionCleanupService service = fixture.service();
        JSONObject preview = service.preview(CleanScope.SESSIONS_CHATS);
        fixture.exec("INSERT INTO sessions (session_id,user_id,created_at,last_access,status) "
                + "VALUES ('s-stale-2',1,'2026-01-01T00:00:00','2026-01-01T00:00:00','TERMINATED')");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.execute(preview.optString("operationId"),
                        CleanScope.SESSIONS_CHATS, true));
        assertTrue(error.getMessage().toLowerCase().contains("stale"));
        assertEquals("Existing planned session must not be deleted when stale",
                1, count("SELECT COUNT(*) FROM sessions WHERE session_id='s-stale-1'"));
    }

    private void writeProjectTree(Path root, String content) throws Exception {
        Files.createDirectories(root.resolve(".git"));
        Files.writeString(root.resolve(".git").resolve("config"), "[core]\n");
        Files.writeString(root.resolve("README.md"), content);
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src").resolve("Main.java"), content);
    }

    private int count(String sql) throws Exception {
        try (Connection conn = fixture.open();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private boolean existsPreference(String key) throws Exception {
        try (Connection conn = fixture.open();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM user_preferences WHERE key=?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static JSONObject findCategory(JSONArray categories, String category) {
        for (int i = 0; i < categories.length(); i++) {
            JSONObject node = categories.optJSONObject(i);
            if (node != null && category.equals(node.optString("category"))) {
                return node;
            }
        }
        return null;
    }

    private static String itemAction(JSONArray categories, String category,
            String subCategory, String id) {
        JSONObject node = findCategory(categories, category);
        assertNotNull("Missing category " + category, node);
        JSONArray items = node.optJSONArray("items");
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && subCategory.equals(item.optString("subCategory"))
                    && id.equals(item.optString("id"))) {
                return item.optString("action");
            }
        }
        assertTrue("Missing item " + category + "/" + subCategory + "/" + id,
                false);
        return "";
    }
}
