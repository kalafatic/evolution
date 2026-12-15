package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * The read-only observer must collect evidence from genuine project sources,
 * record origin/scope/integrity, and never modify the observed workspace.
 */
public class EvidenceCollectorTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void collectsEvidenceFromAllSupportedSourcesWithoutWriting() throws Exception {
        File workspace = temp.newFolder("workspace");
        write(workspace, "module/target/surefire-reports/TEST-C.xml",
                "<testsuite tests=\"2\" failures=\"1\" errors=\"0\" skipped=\"0\">"
                        + "<testcase classname=\"C\" name=\"t0\"><failure message=\"boom\"/>"
                        + "</testcase><testcase classname=\"C\" name=\"t1\"/></testsuite>");
        write(workspace, "src/Config.java",
                "package demo;\npublic class Config {\n"
                        + "  // TODO: remove the hardcoded port\n  int port = 8080;\n}\n");
        write(workspace, "logs/app.log",
                "2026-01-01 10:00:00 ERROR parser failed\n2026-01-01 10:00:01 INFO ok\n");
        write(workspace, "docs/known-defects.md",
                "# Known defects\n\n| ID | Status | Description |\n"
                        + "| D1 | OPEN | Null pointer in parser |\n");
        write(workspace, "docs/performance.md",
                "p99 latency regression exceeds 500ms under load\n");

        File sessionDir = temp.newFolder("session");
        write(sessionDir, "evidence/baseline-evidence.txt",
                "status=FAILED\nexitCode=1\ntestsRun=2\nfailures=1\nerrors=0\n");

        Map<String, String> before = snapshot(workspace);

        EvidenceCollector collector = new EvidenceCollector();
        EvidenceReport report = collector.collect(workspace, sessionDir, "abc123");

        assertEquals("abc123", report.getSourceHead());
        assertNotNull(report.getReportId());
        assertNotNull(report.getGeneratedAt());
        assertTrue(report.getCountsByType().toString(), report.getItems().size() >= 6);
        assertTrue(report.getCountsByType().containsKey(EvidenceType.SUREFIRE_FAILURE.name()));
        assertTrue(report.getCountsByType().containsKey(EvidenceType.TODO_MARKER.name()));
        assertTrue(report.getCountsByType().containsKey(EvidenceType.LOG_ERROR.name()));
        assertTrue(report.getCountsByType().containsKey(EvidenceType.DEFECT_REGISTER.name()));
        assertTrue(report.getCountsByType().containsKey(EvidenceType.PERFORMANCE_MEASUREMENT.name()));
        assertTrue(report.getCountsByType().containsKey(EvidenceType.BUILD_FAILURE.name()));

        for (EvidenceItem item : report.getItems()) {
            assertNotNull(item.getEvidenceId());
            assertNotNull(item.getType());
            assertNotNull(item.getSeverity());
            assertNotNull(item.getSource());
            assertNotNull(item.getTimestamp());
            assertNotNull(item.getFingerprint());
            assertFalse("evidence must not be invented", item.getFingerprint().isBlank());
        }

        Map<String, String> after = snapshot(workspace);
        assertEquals("evidence collection must be read-only", before, after);
        assertTrue(report.getMissingSources().stream()
                .anyMatch(message -> message.toLowerCase().contains("rejected iteration")));
    }

    @Test
    public void repeatedCollectionProducesStableFingerprints() throws Exception {
        File workspace = temp.newFolder("workspace-2");
        write(workspace, "src/A.java", "// FIXME: duplicate logic\nclass A {}\n");
        File sessionDir = temp.newFolder("session-2");

        EvidenceCollector collector = new EvidenceCollector();
        EvidenceReport first = collector.collect(workspace, sessionDir, "head");
        EvidenceReport second = collector.collect(workspace, sessionDir, "head");

        Map<String, String> firstFingerprints = fingerprints(first);
        Map<String, String> secondFingerprints = fingerprints(second);
        assertEquals(firstFingerprints, secondFingerprints);
        assertEquals("FIXME", first.getItems().get(0).getAttributes().get("marker"));
    }

    @Test
    public void missingSourcesAreReportedExplicitlyAndNoWorkIsInvented() throws Exception {
        File workspace = temp.newFolder("empty-workspace");
        File sessionDir = temp.newFolder("empty-session");

        EvidenceReport report = new EvidenceCollector().collect(workspace, sessionDir, null);

        assertTrue(report.getItems().isEmpty());
        assertFalse(report.getMissingSources().isEmpty());
        assertEquals(0, report.getScannedFiles());
    }

    private static Map<String, String> fingerprints(EvidenceReport report) {
        Map<String, String> result = new LinkedHashMap<>();
        for (EvidenceItem item : report.getItems()) {
            result.put(item.getType() + "@" + item.getLocation(),
                    item.getFingerprint());
        }
        return result;
    }

    private static Map<String, String> snapshot(File root) throws Exception {
        Map<String, String> snapshot = new LinkedHashMap<>();
        Files.walk(root.toPath()).filter(Files::isRegularFile).sorted().forEach(path -> {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                byte[] hash = digest.digest(Files.readAllBytes(path));
                snapshot.put(root.toPath().relativize(path).toString(),
                        hex(hash) + "|" + Files.getLastModifiedTime(path).toMillis());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        return snapshot;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static void write(File root, String relative, String content) throws Exception {
        File file = new File(root, relative);
        Files.createDirectories(file.getParentFile().toPath());
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
    }
}
