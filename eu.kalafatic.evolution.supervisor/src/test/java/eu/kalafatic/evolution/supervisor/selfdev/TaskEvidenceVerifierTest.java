package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Evidence-resolution checks are limited to signals where absence is a real
 * resolution: failing tests and TODO/FIXME markers.
 */
public class TaskEvidenceVerifierTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private final TaskEvidenceVerifier verifier = new TaskEvidenceVerifier();

    @Test
    public void failingTestMustStopFailing() throws Exception {
        File workspace = temp.newFolder("workspace-test");
        write(workspace, "module/target/surefire-reports/TEST-C.xml", failingReport());
        File sessionDir = temp.newFolder("session-test");
        EvidenceReport report = new EvidenceCollector().collect(workspace, sessionDir, "head");
        EvidenceItem item = first(report, EvidenceType.SUREFIRE_FAILURE);
        DevelopmentTask task = task(item, DevelopmentCategory.CORRECTNESS);

        assertEquals(TaskEvidenceVerifier.Outcome.STILL_PRESENT,
                verifier.verify(task, workspace, sessionDir, "head"));

        write(workspace, "module/target/surefire-reports/TEST-C.xml", passingReport());
        assertEquals(TaskEvidenceVerifier.Outcome.RESOLVED,
                verifier.verify(task, workspace, sessionDir, "head"));
    }

    @Test
    public void todoMarkerMustBeResolved() throws Exception {
        File workspace = temp.newFolder("workspace-todo");
        write(workspace, "src/A.java", "// TODO: remove the port\nclass A {}\n");
        File sessionDir = temp.newFolder("session-todo");
        EvidenceReport report = new EvidenceCollector().collect(workspace, sessionDir, "head");
        EvidenceItem item = first(report, EvidenceType.TODO_MARKER);
        DevelopmentTask task = task(item, DevelopmentCategory.IMPROVEMENT);

        assertEquals(TaskEvidenceVerifier.Outcome.STILL_PRESENT,
                verifier.verify(task, workspace, sessionDir, "head"));

        write(workspace, "src/A.java", "class A { int port = 0; }\n");
        assertEquals(TaskEvidenceVerifier.Outcome.RESOLVED,
                verifier.verify(task, workspace, sessionDir, "head"));
    }

    @Test
    public void defectRegisterAndPerformanceDocumentsAreNotResolutionSignals() throws Exception {
        File workspace = temp.newFolder("workspace-docs");
        write(workspace, "docs/defects.md", "|D1|OPEN|Null pointer|\n");
        write(workspace, "docs/performance.md", "p99 latency regression exceeds 500ms\n");
        File sessionDir = temp.newFolder("session-docs");
        EvidenceReport report = new EvidenceCollector().collect(workspace, sessionDir, "head");

        DevelopmentTask defect = task(first(report, EvidenceType.DEFECT_REGISTER),
                DevelopmentCategory.CORRECTNESS);
        DevelopmentTask performance = task(first(report, EvidenceType.PERFORMANCE_MEASUREMENT),
                DevelopmentCategory.OPTIMIZATION);

        assertEquals(TaskEvidenceVerifier.Outcome.NOT_APPLICABLE,
                verifier.verify(defect, workspace, sessionDir, "head"));
        assertEquals(TaskEvidenceVerifier.Outcome.NOT_APPLICABLE,
                verifier.verify(performance, workspace, sessionDir, "head"));
    }

    @Test
    public void buildAndLogEvidenceAreNotVerifiable() throws Exception {
        DevelopmentTask build = new DevelopmentTask("task-build", "build failure");
        build.setFingerprint("BUILD|baseline-evidence.txt|FAILED|1");
        build.setCategory(DevelopmentCategory.STABILIZATION);
        DevelopmentTask log = new DevelopmentTask("task-log", "log error");
        log.setFingerprint("LOG|error parser failed");
        log.setCategory(DevelopmentCategory.STABILIZATION);

        File workspace = temp.newFolder("workspace-misc");
        File sessionDir = temp.newFolder("session-misc");
        assertEquals(TaskEvidenceVerifier.Outcome.NOT_APPLICABLE,
                verifier.verify(build, workspace, sessionDir, "head"));
        assertEquals(TaskEvidenceVerifier.Outcome.NOT_APPLICABLE,
                verifier.verify(log, workspace, sessionDir, "head"));
    }

    @Test
    public void acceptanceEvidenceIsAuthoritativeForTestFingerprints() throws Exception {
        File workspace = temp.newFolder("workspace-accept");
        File sessionDir = temp.newFolder("session-accept");
        DevelopmentTask task = new DevelopmentTask("task-test", "failing test");
        task.setFingerprint("TEST|C#t0");
        task.setCategory(DevelopmentCategory.CORRECTNESS);

        File failingDir = temp.newFolder("evidence-failing");
        TestGit.surefire(failingDir, 1, List.of("t0"));
        BuildTestEvidence failing = TestGit.evidence(failingDir);
        assertEquals(TaskEvidenceVerifier.Outcome.STILL_PRESENT,
                verifier.verify(task, workspace, sessionDir, "head", failing));

        File passingDir = temp.newFolder("evidence-passing");
        TestGit.surefire(passingDir, 1, List.of());
        BuildTestEvidence passing = TestGit.evidence(passingDir);
        assertEquals(TaskEvidenceVerifier.Outcome.RESOLVED,
                verifier.verify(task, workspace, sessionDir, "head", passing));
    }

    private static DevelopmentTask task(EvidenceItem item, DevelopmentCategory category) {
        DevelopmentTask task = new DevelopmentTask("task-" + category.name(), item.getSummary());
        task.setFingerprint(item.getFingerprint());
        task.setCategory(category);
        return task;
    }

    private static EvidenceItem first(EvidenceReport report, EvidenceType type) {
        for (EvidenceItem item : report.getItems()) {
            if (item.typeEnum() == type) {
                return item;
            }
        }
        throw new AssertionError("Missing evidence type " + type + " in "
                + report.getCountsByType());
    }

    private static String failingReport() {
        return "<testsuite tests=\"1\" failures=\"1\" errors=\"0\" skipped=\"0\">"
                + "<testcase classname=\"C\" name=\"t0\"><failure message=\"boom\"/>"
                + "</testcase></testsuite>";
    }

    private static String passingReport() {
        return "<testsuite tests=\"1\" failures=\"0\" errors=\"0\" skipped=\"0\">"
                + "<testcase classname=\"C\" name=\"t0\"/></testsuite>";
    }

    private static void write(File root, String relative, String content) throws Exception {
        File file = new File(root, relative);
        Files.createDirectories(file.getParentFile().toPath());
        Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
    }
}
