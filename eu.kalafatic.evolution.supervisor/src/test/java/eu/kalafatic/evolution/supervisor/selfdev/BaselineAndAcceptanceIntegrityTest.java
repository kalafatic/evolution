package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Baseline integrity and identity-based regression comparison.
 *
 * <p>Covers reactor completion, expected test-module reports, report coherence,
 * existing failures, resolved failures, regressions, new tests, incomplete
 * candidate runs and malformed reports.</p>
 */
public class BaselineAndAcceptanceIntegrityTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    // 1. Aborted baseline build — rejected.
    @Test
    public void abortedBaselineBuildIsRejected() throws Exception {
        File ws = workspaceWithModule("aborted", "mod");
        writeReport(ws, "mod", "C", new String[][]{{"t0", "PASS"}});
        File log = writeLog(ws, "FAILURE", true, 1,
                "[INFO] fixture-aggregator ............................... FAILURE [  0.1 s]",
                "[INFO] mod .............................................. SKIPPED");
        BuildTestEvidence evidence = BuildTestEvidence.capture(ws, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 1, 1L);

        assertFalse(evidence.isBuildSuccess());
        assertFalse(evidence.isReactorComplete());
        assertFalse(evidence.isValidEvidence());
        assertFalse(evidence.validationProblems().isEmpty());
    }

    // 2. Baseline with missing test reports — rejected.
    @Test
    public void baselineWithMissingTestReportsIsRejected() throws Exception {
        File ws = workspaceWithModule("missing-reports", "mod");
        File log = writeLog(ws, "SUCCESS", true, 1,
                "[INFO] fixture-aggregator ............................... SUCCESS [  0.1 s]",
                "[INFO] mod .............................................. SUCCESS [  0.1 s]");
        BuildTestEvidence evidence = BuildTestEvidence.capture(ws, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);

        assertFalse(evidence.isValidEvidence());
        assertTrue(evidence.getMissingTestModules().contains("mod"));
        assertTrue(evidence.validationProblems().toString().contains("missing test reports"));
    }

    // 3. Baseline with incomplete module execution — rejected.
    @Test
    public void baselineWithIncompleteModuleExecutionIsRejected() throws Exception {
        File ws = workspaceWithModules("incomplete-reactor", "mod", "mod2");
        writeReport(ws, "mod", "C", new String[][]{{"t0", "PASS"}});
        File log = writeLog(ws, "SUCCESS", true, 1,
                "[INFO] fixture-aggregator ............................... SUCCESS [  0.1 s]",
                "[INFO] mod .............................................. SUCCESS [  0.1 s]");
        BuildTestEvidence evidence = BuildTestEvidence.capture(ws, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);

        assertFalse("reactor must include every root module", evidence.isReactorComplete());
        assertTrue(evidence.validationProblems().toString().contains("inventory mismatch"));
        assertTrue(evidence.getUnexecutedTestModules().contains("mod2"));
        assertTrue(evidence.validationProblems().toString().contains("did not execute tests"));
    }

    // 4. Completed baseline with existing failures — valid baseline, failures recorded.
    @Test
    public void completedBaselineWithExistingFailuresIsValidAndRecorded() throws Exception {
        File ws = workspaceWithModule("baseline-failures", "mod");
        writeReport(ws, "mod", "C", new String[][]{
                {"t0", "PASS"}, {"t1", "FAILURE"}, {"t2", "ERROR"}, {"t3", "SKIPPED"}});
        File log = writeLog(ws, "SUCCESS", true, 4,
                "[INFO] fixture-aggregator ............................... SUCCESS [  0.1 s]",
                "[INFO] mod .............................................. SUCCESS [  0.1 s]");
        BuildTestEvidence evidence = BuildTestEvidence.capture(ws, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);

        assertTrue(evidence.validationProblems().toString(), evidence.isValidEvidence());
        assertTrue(evidence.isReactorComplete());
        assertEquals(4, evidence.getTestsRun());
        assertEquals(1, evidence.getFailures());
        assertEquals(1, evidence.getErrors());
        assertEquals(1, evidence.getSkipped());
        assertEquals(BuildTestEvidence.TestOutcome.PASS, evidence.getOutcomes().get("C#t0"));
        assertEquals(BuildTestEvidence.TestOutcome.FAILURE, evidence.getOutcomes().get("C#t1"));
        assertEquals(BuildTestEvidence.TestOutcome.ERROR, evidence.getOutcomes().get("C#t2"));
        assertEquals(BuildTestEvidence.TestOutcome.SKIPPED, evidence.getOutcomes().get("C#t3"));
    }

    // 5. Existing failure remains a failure — not a new regression.
    @Test
    public void existingFailureRemainsFailureIsNotARegression() throws Exception {
        Map<String, String> reference = outcomes("C#t0=PASS", "C#t1=FAILURE", "C#t2=ERROR");
        BuildTestEvidence candidate = validCandidate("existing-failure", new String[][]{
                {"t0", "PASS"}, {"t1", "FAILURE"}, {"t2", "ERROR"}});

        AcceptanceEvaluator.Comparison comparison =
                AcceptanceEvaluator.compareOutcomes(reference, candidate);
        assertTrue(comparison.describe(), comparison.isAccepted());
        assertTrue(comparison.getNewFailures().isEmpty());
        assertTrue(comparison.getNewErrors().isEmpty());
        assertTrue(comparison.getRegressions().isEmpty());
        assertTrue(comparison.getExistingFailures().contains("C#t1"));
        assertTrue(comparison.getExistingErrors().contains("C#t2"));
    }

    // 6. Existing failure becomes a pass — improvement.
    @Test
    public void existingFailureBecomesPassIsResolved() throws Exception {
        Map<String, String> reference = outcomes("C#t0=PASS", "C#t1=FAILURE");
        BuildTestEvidence candidate = validCandidate("resolved",
                new String[][]{{"t0", "PASS"}, {"t1", "PASS"}});

        AcceptanceEvaluator.Comparison comparison =
                AcceptanceEvaluator.compareOutcomes(reference, candidate);
        assertTrue(comparison.describe(), comparison.isAccepted());
        assertTrue(comparison.getResolved().contains("C#t1"));
    }

    // 7. Previously passing test becomes a failure — regression.
    @Test
    public void previouslyPassingTestBecomesFailureIsARegression() throws Exception {
        Map<String, String> reference = outcomes("C#t0=PASS", "C#t1=PASS");
        BuildTestEvidence candidate = validCandidate("regression",
                new String[][]{{"t0", "PASS"}, {"t1", "FAILURE"}});

        AcceptanceEvaluator.Comparison comparison =
                AcceptanceEvaluator.compareOutcomes(reference, candidate);
        assertFalse(comparison.isAccepted());
        assertTrue(comparison.getRegressions().contains("C#t1"));
        assertTrue(comparison.getNewFailures().isEmpty());
        assertTrue(comparison.getReasons().toString().contains("regressions"));
    }

    // 8. New test fails — new failure; a new passing test is allowed.
    @Test
    public void newTestFailureIsANewFailureAndANewPassingTestIsAllowed() throws Exception {
        Map<String, String> reference = outcomes("C#t0=PASS");
        BuildTestEvidence failing = validCandidate("new-test-fail", new String[][]{
                {"t0", "PASS"}, {"tNew", "FAILURE"}, {"tPass", "PASS"}});
        AcceptanceEvaluator.Comparison rejected =
                AcceptanceEvaluator.compareOutcomes(reference, failing);
        assertFalse(rejected.isAccepted());
        assertTrue(rejected.getNewTests().contains("C#tNew"));
        assertTrue(rejected.getNewFailures().contains("C#tNew"));
        assertTrue(rejected.getRegressions().isEmpty());

        BuildTestEvidence passing = validCandidate("new-test-pass", new String[][]{
                {"t0", "PASS"}, {"tPass", "PASS"}});
        AcceptanceEvaluator.Comparison accepted =
                AcceptanceEvaluator.compareOutcomes(reference, passing);
        assertTrue(accepted.describe(), accepted.isAccepted());
        assertTrue(accepted.getNewTests().contains("C#tPass"));
    }

    // 9. Candidate test execution is incomplete — acceptance blocked.
    @Test
    public void incompleteCandidateTestRunIsBlocked() throws Exception {
        // Candidate missing a module report.
        File ws = workspaceWithModule("candidate-missing", "mod");
        writeReport(ws, "mod", "C", new String[][]{{"t0", "PASS"}});
        File log = writeLog(ws, "SUCCESS", true, 1,
                "[INFO] fixture-aggregator ............................... SUCCESS [  0.1 s]",
                "[INFO] mod .............................................. SUCCESS [  0.1 s]");
        BuildTestEvidence missingReport = BuildTestEvidence.capture(ws, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);
        // Force the missing module by removing its report and re-capturing.
        Files.delete(new File(ws, "mod/target/surefire-reports/TEST-C.xml").toPath());
        missingReport = BuildTestEvidence.capture(ws, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);
        AcceptanceEvaluator.Comparison comparison = AcceptanceEvaluator.compareOutcomes(
                outcomes("C#t0=PASS"), missingReport);
        assertFalse(comparison.isAccepted());
        assertTrue(comparison.getReasons().toString().contains("incomplete"));

        // Candidate omitted a reference test (not executed).
        Map<String, String> reference = outcomes("C#t0=PASS", "C#t1=PASS");
        BuildTestEvidence omitted = validCandidate("candidate-omitted",
                new String[][]{{"t0", "PASS"}});
        AcceptanceEvaluator.Comparison omittedCmp =
                AcceptanceEvaluator.compareOutcomes(reference, omitted);
        assertFalse(omittedCmp.isAccepted());
        assertTrue(omittedCmp.getNotExecuted().contains("C#t1"));
        assertTrue(omittedCmp.getReasons().toString().contains("not executed"));
    }

    // 10. Malformed / inconsistent test reports — acceptance blocked.
    @Test
    public void malformedOrInconsistentReportsBlockAcceptance() throws Exception {
        File ws = workspaceWithModule("inconsistent", "mod");
        File reports = new File(ws, "mod/target/surefire-reports");
        Files.createDirectories(reports.toPath());
        Files.writeString(new File(reports, "TEST-C.xml").toPath(),
                "<testsuite tests=\"2\" failures=\"0\" errors=\"0\" skipped=\"0\">"
                        + "<testcase classname=\"C\" name=\"t0\"/></testsuite>",
                StandardCharsets.UTF_8);
        File log = writeLog(ws, "SUCCESS", true, 2,
                "[INFO] fixture-aggregator ............................... SUCCESS [  0.1 s]",
                "[INFO] mod .............................................. SUCCESS [  0.1 s]");
        BuildTestEvidence inconsistent = BuildTestEvidence.capture(ws, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);
        assertFalse(inconsistent.getReportProblems().isEmpty());
        assertFalse(inconsistent.isValidEvidence());
        AcceptanceEvaluator.Comparison cmp = AcceptanceEvaluator.compareOutcomes(
                outcomes("C#t0=PASS"), inconsistent);
        assertFalse(cmp.isAccepted());
        assertTrue(cmp.getReasons().toString().contains("inconsistent test reports"));

        File malformedWs = workspaceWithModule("malformed", "mod");
        File malformedReports = new File(malformedWs, "mod/target/surefire-reports");
        Files.createDirectories(malformedReports.toPath());
        Files.writeString(new File(malformedReports, "TEST-C.xml").toPath(),
                "<testsuite tests=\"1\"", StandardCharsets.UTF_8);
        BuildTestEvidence malformed = BuildTestEvidence.capture(malformedWs, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);
        assertFalse(malformed.getReportProblems().isEmpty());
        assertTrue(malformed.getReportProblems().toString().contains("malformed"));
        AcceptanceEvaluator.Comparison malformedCmp = AcceptanceEvaluator.compareOutcomes(
                outcomes("C#t0=PASS"), malformed);
        assertFalse(malformedCmp.isAccepted());
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private File workspaceWithModule(String name, String module) throws Exception {
        return workspaceWithModules(name, module);
    }

    private File workspaceWithModules(String name, String... modules) throws Exception {
        File ws = tempFolder.newFolder(name);
        Files.writeString(new File(ws, "pom.xml").toPath(),
                "<project><modelVersion>4.0.0</modelVersion>"
                        + "<groupId>fixture</groupId><artifactId>fixture-aggregator</artifactId>"
                        + "<version>1</version><packaging>pom</packaging><modules>"
                        + String.join("", java.util.Arrays.stream(modules)
                        .map(m -> "<module>" + m + "</module>").toList())
                        + "</modules></project>",
                StandardCharsets.UTF_8);
        for (String module : modules) {
            File dir = new File(ws, module);
            Files.createDirectories(dir.toPath());
            Files.writeString(new File(dir, "pom.xml").toPath(),
                    "<project><modelVersion>4.0.0</modelVersion>"
                            + "<groupId>fixture</groupId><artifactId>" + module
                            + "</artifactId><version>1</version>"
                            + "<packaging>eclipse-test-plugin</packaging></project>",
                    StandardCharsets.UTF_8);
        }
        return ws;
    }

    private BuildTestEvidence validCandidate(String name, String[][] tests) throws Exception {
        File ws = workspaceWithModule(name, "mod");
        writeReport(ws, "mod", "C", tests);
        int modTests = tests.length;
        File log = writeLog(ws, "SUCCESS", true, modTests,
                "[INFO] fixture-aggregator ............................... SUCCESS [  0.1 s]",
                "[INFO] mod .............................................. SUCCESS [  0.1 s]");
        BuildTestEvidence evidence = BuildTestEvidence.capture(ws, log, "mvn clean verify",
                BuildTestEvidence.Status.COMPLETED, 0, 1L);
        assertTrue(evidence.validationProblems().toString(), evidence.isValidEvidence());
        return evidence;
    }

    private static void writeReport(File ws, String module, String className,
                                    String[][] tests) throws Exception {
        File reports = new File(ws, module + "/target/surefire-reports");
        Files.createDirectories(reports.toPath());
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        StringBuilder xml = new StringBuilder();
        for (String[] test : tests) {
            switch (test[1]) {
                case "FAILURE" -> failures++;
                case "ERROR" -> errors++;
                case "SKIPPED" -> skipped++;
                default -> { }
            }
        }
        xml.append("<testsuite tests=\"").append(tests.length)
                .append("\" failures=\"").append(failures)
                .append("\" errors=\"").append(errors)
                .append("\" skipped=\"").append(skipped).append("\">");
        for (String[] test : tests) {
            xml.append("<testcase classname=\"").append(className)
                    .append("\" name=\"").append(test[0]).append("\">");
            switch (test[1]) {
                case "FAILURE" -> xml.append("<failure message=\"boom\"/>");
                case "ERROR" -> xml.append("<error message=\"boom\"/>");
                case "SKIPPED" -> xml.append("<skipped message=\"skipped\"/>");
                default -> { }
            }
            xml.append("</testcase>");
        }
        xml.append("</testsuite>");
        Files.writeString(new File(reports, "TEST-" + className + ".xml").toPath(),
                xml.toString(), StandardCharsets.UTF_8);
    }

    private static File writeLog(File ws, String marker, boolean summary, int modTestCount,
                                 String... moduleLines) throws Exception {
        File log = new File(ws, "build.log");
        StringBuilder sb = new StringBuilder();
        sb.append("[INFO] --- tycho-surefire:5.0.4:test (default-test) @ mod ---\n");
        sb.append("Tests run: ").append(modTestCount)
                .append(", Failures: 0, Errors: 0, Skipped: 0\n");
        if (summary) {
            sb.append("[INFO] Reactor Summary for fixture-aggregator 1:\n");
            sb.append("[INFO] \n");
            for (String line : moduleLines) {
                sb.append(line).append('\n');
            }
            sb.append("[INFO] ------------------------------------------------------------------------\n");
        }
        sb.append("[INFO] BUILD ").append(marker).append('\n');
        sb.append("[INFO] ------------------------------------------------------------------------\n");
        sb.append("[INFO] Total time:  0.1 s\n");
        Files.writeString(log.toPath(), sb.toString(), StandardCharsets.UTF_8);
        return log;
    }

    private static Map<String, String> outcomes(String... entries) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String entry : entries) {
            int idx = entry.indexOf('=');
            map.put(entry.substring(0, idx), entry.substring(idx + 1));
        }
        return map;
    }
}
