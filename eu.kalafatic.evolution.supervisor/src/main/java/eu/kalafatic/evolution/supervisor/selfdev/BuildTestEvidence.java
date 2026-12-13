package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Evidence of one build/test execution (baseline or acceptance).
 *
 * <p>A result is only treated as test evidence when the process completed and
 * the test reports were actually produced. A timed-out, crashed or skipped run
 * is explicit {@link Status#TIMED_OUT} / {@link Status#LAUNCH_FAILED} and can
 * never be reported as success.</p>
 */
public final class BuildTestEvidence {

    public enum Status {
        COMPLETED,
        TIMED_OUT,
        LAUNCH_FAILED
    }

    private final File workspace;
    private final File logFile;
    private final String command;
    private final Status status;
    private final int exitCode;
    private final long durationMs;
    private final int testsRun;
    private final int failures;
    private final int errors;
    private final int skipped;
    private final Set<String> failingTests;
    private final int reportFiles;

    private BuildTestEvidence(File workspace, File logFile, String command, Status status,
                              int exitCode, long durationMs, int testsRun, int failures,
                              int errors, int skipped, Set<String> failingTests, int reportFiles) {
        this.workspace = workspace;
        this.logFile = logFile;
        this.command = command;
        this.status = status;
        this.exitCode = exitCode;
        this.durationMs = durationMs;
        this.testsRun = testsRun;
        this.failures = failures;
        this.errors = errors;
        this.skipped = skipped;
        this.failingTests = Collections.unmodifiableSet(new TreeSet<>(failingTests));
        this.reportFiles = reportFiles;
    }

    /**
     * Captures evidence for a completed/timed-out/failed process execution and
     * parses the Surefire/Tycho reports produced inside the workspace.
     */
    public static BuildTestEvidence capture(File workspace, File logFile, String command, Status status,
                                            int exitCode, long durationMs) {
        Set<String> failing = new TreeSet<>();
        int tests = 0;
        int fail = 0;
        int err = 0;
        int skip = 0;
        int files = 0;
        List<File> reports = findSurefireReports(workspace);
        for (File report : reports) {
            ReportTotals totals = parseReport(report);
            if (totals == null) {
                continue;
            }
            files++;
            tests += totals.tests;
            fail += totals.failures;
            err += totals.errors;
            skip += totals.skipped;
            failing.addAll(totals.failingTests);
        }
        return new BuildTestEvidence(workspace, logFile, command, status, exitCode, durationMs,
                tests, fail, err, skip, failing, files);
    }

    public File getWorkspace() {
        return workspace;
    }

    public File getLogFile() {
        return logFile;
    }

    public String getCommand() {
        return command;
    }

    public Status getStatus() {
        return status;
    }

    public int getExitCode() {
        return exitCode;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public int getTestsRun() {
        return testsRun;
    }

    public int getFailures() {
        return failures;
    }

    public int getErrors() {
        return errors;
    }

    public int getSkipped() {
        return skipped;
    }

    public Set<String> getFailingTests() {
        return failingTests;
    }

    public int getReportFiles() {
        return reportFiles;
    }

    /** True only when the process completed with exit code 0. */
    public boolean isBuildSuccess() {
        return status == Status.COMPLETED && exitCode == 0;
    }

    /** True only when the completed run actually produced test results. */
    public boolean areTestsExecuted() {
        return status == Status.COMPLETED && testsRun > 0;
    }

    /** True when the build/test outcome is unknown (not a completed run). */
    public boolean isUnknown() {
        return status != Status.COMPLETED;
    }

    /** Failing tests present here but not in the baseline. */
    public Set<String> newFailuresComparedTo(BuildTestEvidence baseline) {
        Set<String> result = new TreeSet<>(failingTests);
        if (baseline != null) {
            result.removeAll(baseline.failingTests);
        }
        return result;
    }

    /** Baseline failing tests that now pass. */
    public Set<String> resolvedFailuresComparedTo(BuildTestEvidence baseline) {
        Set<String> result = new TreeSet<>();
        if (baseline != null) {
            result.addAll(baseline.failingTests);
            result.removeAll(failingTests);
        }
        return result;
    }

    public String summary() {
        return "[status=" + status + ", exit=" + exitCode + ", buildSuccess=" + isBuildSuccess()
                + ", testsRun=" + testsRun + ", failures=" + failures + ", errors=" + errors
                + ", skipped=" + skipped + ", reports=" + reportFiles
                + ", durationMs=" + durationMs + "]";
    }

    public void writeTo(Path target) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("status=").append(status).append('\n');
        sb.append("exitCode=").append(exitCode).append('\n');
        sb.append("command=").append(command).append('\n');
        sb.append("durationMs=").append(durationMs).append('\n');
        sb.append("testsRun=").append(testsRun).append('\n');
        sb.append("failures=").append(failures).append('\n');
        sb.append("errors=").append(errors).append('\n');
        sb.append("skipped=").append(skipped).append('\n');
        sb.append("reportFiles=").append(reportFiles).append('\n');
        for (String test : failingTests) {
            sb.append("failingTest=").append(test).append('\n');
        }
        if (logFile != null) {
            sb.append("logFile=").append(logFile.getAbsolutePath()).append('\n');
        }
        Files.writeString(target, sb.toString());
    }

    // ------------------------------------------------------------------
    // Surefire / Tycho report parsing
    // ------------------------------------------------------------------

    private static List<File> findSurefireReports(File workspace) {
        List<File> reports = new ArrayList<>();
        if (workspace == null || !workspace.isDirectory()) {
            return reports;
        }
        try (Stream<Path> stream = Files.walk(workspace.toPath())) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        Path parent = p.getParent();
                        return parent != null && "surefire-reports".equals(parent.getFileName().toString());
                    })
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("TEST-") && name.endsWith(".xml");
                    })
                    .sorted()
                    .forEach(p -> reports.add(p.toFile()));
        } catch (IOException ignored) {
        }
        return reports;
    }

    private static final class ReportTotals {
        int tests;
        int failures;
        int errors;
        int skipped;
        final Set<String> failingTests = new TreeSet<>();
    }

    private static ReportTotals parseReport(File report) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document document = builder.parse(report);
            Element root = document.getDocumentElement();
            if (root == null || !"testsuite".equals(root.getTagName())) {
                return null;
            }
            ReportTotals totals = new ReportTotals();
            totals.tests = intAttribute(root, "tests");
            totals.failures = intAttribute(root, "failures");
            totals.errors = intAttribute(root, "errors");
            totals.skipped = intAttribute(root, "skipped");

            NodeList cases = root.getElementsByTagName("testcase");
            for (int i = 0; i < cases.getLength(); i++) {
                Node node = cases.item(i);
                if (!(node instanceof Element testCase)) {
                    continue;
                }
                if (!hasFailureChild(testCase)) {
                    continue;
                }
                String className = testCase.getAttribute("classname");
                String name = testCase.getAttribute("name");
                String id = (className == null || className.isBlank())
                        ? name
                        : className + "#" + name;
                if (id != null && !id.isBlank()) {
                    totals.failingTests.add(id);
                }
            }
            return totals;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean hasFailureChild(Element testCase) {
        NodeList children = testCase.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element element) {
                String tag = element.getTagName();
                if ("failure".equals(tag) || "error".equals(tag)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int intAttribute(Element element, String name) {
        String value = element.getAttribute(name);
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
