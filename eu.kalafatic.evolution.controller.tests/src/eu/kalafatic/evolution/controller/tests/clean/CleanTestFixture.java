package eu.kalafatic.evolution.controller.tests.clean;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import java.util.stream.Stream;

import eu.kalafatic.evolution.controller.clean.EvolutionCleanupPaths;
import eu.kalafatic.evolution.controller.clean.EvolutionCleanupService;

/** Hermetic temp-dir SQLite/workspace fixture for Evolution CLEAN tests. */
final class CleanTestFixture {

    final Path root;
    final Path db;
    final Path workspace;
    final Path shared;
    final Path forgeState;
    final Path evoHome;
    final Path repository;
    final Path models;
    final Path manifests;
    final EvolutionCleanupPaths paths;

    private CleanTestFixture(Path root) throws Exception {
        this.root = root;
        this.db = root.resolve("data").resolve("evolution.db");
        this.workspace = root.resolve("workspace");
        this.shared = workspace.resolve("shared");
        this.forgeState = workspace.resolve("forge-state");
        this.evoHome = root.resolve("evo-home");
        this.repository = root.resolve("repo");
        this.models = workspace.resolve("models");
        this.manifests = shared.resolve("evolution-clean").resolve("manifests");
        Files.createDirectories(db.getParent());
        Files.createDirectories(shared.resolve("sessions"));
        Files.createDirectories(shared.resolve("conversations"));
        Files.createDirectories(forgeState);
        Files.createDirectories(evoHome);
        Files.createDirectories(repository.resolve("data"));
        Files.createDirectories(models);
        this.paths = new EvolutionCleanupPaths(db, workspace, forgeState, evoHome,
                repository, models, manifests);
        createSchema();
    }

    static CleanTestFixture create(String prefix) throws Exception {
        return new CleanTestFixture(Files.createTempDirectory(prefix));
    }

    EvolutionCleanupService service() {
        return new EvolutionCleanupService(paths);
    }

    Connection open() throws Exception {
        Class.forName("org.sqlite.JDBC");
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA busy_timeout = 30000;");
        }
        return conn;
    }

    void exec(String sql) throws Exception {
        try (Connection conn = open(); Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
        }
    }

    private void createSchema() throws Exception {
        exec("CREATE TABLE IF NOT EXISTS user_preferences ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL,"
                + "scope TEXT NOT NULL DEFAULT 'USER', project_ref TEXT, key TEXT NOT NULL,"
                + "value_json TEXT NOT NULL, source TEXT NOT NULL DEFAULT 'EXPLICIT',"
                + "confidence REAL NOT NULL DEFAULT 1.0, status TEXT NOT NULL DEFAULT 'ACTIVE',"
                + "expires_at TEXT, updated_at TEXT NOT NULL)");
        exec("CREATE TABLE IF NOT EXISTS user_profiles ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL,"
                + "display_name TEXT, locale TEXT, timezone TEXT, hints_json TEXT, updated_at TEXT)");
        exec("CREATE TABLE IF NOT EXISTS sessions ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT UNIQUE NOT NULL,"
                + "user_id INTEGER NOT NULL, created_at TEXT NOT NULL, last_access TEXT NOT NULL,"
                + "client_ip TEXT, workflow_type TEXT, metadata TEXT,"
                + "status TEXT DEFAULT 'ACTIVE', session_type TEXT DEFAULT 'SYSTEM', ended_at TEXT)");
        exec("CREATE TABLE IF NOT EXISTS cognitive_sessions ("
                + "id TEXT PRIMARY KEY, legacy_alias TEXT, kind TEXT NOT NULL DEFAULT 'CONVERSATION',"
                + "owner_user_id TEXT, application_id TEXT, project_ref TEXT,"
                + "status TEXT NOT NULL DEFAULT 'ACTIVE', started_at INTEGER NOT NULL,"
                + "last_activity_at INTEGER, ended_at INTEGER, parent_session_id TEXT, metadata TEXT)");
        exec("CREATE TABLE IF NOT EXISTS session_relationships ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, from_session_id TEXT NOT NULL,"
                + "to_session_id TEXT NOT NULL, kind TEXT NOT NULL, created_at INTEGER NOT NULL)");
        exec("CREATE TABLE IF NOT EXISTS session_snapshots ("
                + "id TEXT PRIMARY KEY, session_id TEXT NOT NULL, kind TEXT NOT NULL,"
                + "schema_version TEXT, ref TEXT, created_at INTEGER NOT NULL, created_by TEXT)");
        exec("CREATE TABLE IF NOT EXISTS conversations ("
                + "id TEXT PRIMARY KEY, session_id TEXT, title TEXT, created_at INTEGER NOT NULL,"
                + "file_ref TEXT)");
        exec("CREATE TABLE IF NOT EXISTS conversation_messages ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, conversation_id TEXT NOT NULL,"
                + "sequence INTEGER NOT NULL, role TEXT NOT NULL, agent_type TEXT, tool_name TEXT,"
                + "content TEXT NOT NULL, tokens INTEGER, timestamp INTEGER NOT NULL, metadata TEXT)");
        exec("CREATE TABLE IF NOT EXISTS project_knowledge ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, project_key TEXT UNIQUE NOT NULL,"
                + "project_name TEXT, root_path TEXT, last_scanned_at INTEGER)");
        exec("CREATE TABLE IF NOT EXISTS project_components ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, project_knowledge_id INTEGER NOT NULL,"
                + "component_path TEXT, component_type TEXT, summary TEXT, tags_json TEXT,"
                + "criticality TEXT)");
        exec("CREATE TABLE IF NOT EXISTS architectural_decisions ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, project_knowledge_id INTEGER NOT NULL,"
                + "decision_id TEXT, title TEXT, context TEXT, decision TEXT, rationale TEXT,"
                + "status TEXT NOT NULL DEFAULT 'ACCEPTED', superseded_by TEXT,"
                + "created_at INTEGER, decided_at INTEGER)");
        exec("CREATE TABLE IF NOT EXISTS known_issues ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, project_knowledge_id INTEGER NOT NULL,"
                + "title TEXT, description TEXT, severity TEXT, status TEXT NOT NULL DEFAULT 'OPEN',"
                + "workaround TEXT)");
        exec("CREATE TABLE IF NOT EXISTS implementation_history ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, project_knowledge_id INTEGER NOT NULL,"
                + "summary TEXT, change_summary TEXT, commit_ref TEXT, session_id TEXT, timestamp INTEGER)");
        exec("CREATE TABLE IF NOT EXISTS build_results ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, project_knowledge_id INTEGER NOT NULL,"
                + "command TEXT, success BOOLEAN NOT NULL DEFAULT 0, duration_ms INTEGER,"
                + "summary TEXT, session_id TEXT, timestamp INTEGER)");
        exec("CREATE TABLE IF NOT EXISTS test_results ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, project_knowledge_id INTEGER NOT NULL,"
                + "suite TEXT, run INTEGER, failures INTEGER, errors INTEGER, skipped INTEGER,"
                + "pass_rate REAL, failing_tests_json TEXT, build_result_id INTEGER, timestamp INTEGER)");
        exec("CREATE TABLE IF NOT EXISTS repository_snapshots ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, project_knowledge_id INTEGER NOT NULL,"
                + "snapshot_ref TEXT, root_path TEXT, file_count INTEGER, created_at INTEGER)");
    }

    void close() {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort temp cleanup
                }
            });
        } catch (IOException ignored) {
            // best effort temp cleanup
        }
    }
}
