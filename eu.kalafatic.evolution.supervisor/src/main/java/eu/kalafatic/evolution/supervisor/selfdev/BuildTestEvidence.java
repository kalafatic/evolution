package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * <p>The evidence separates build completion, test execution and test success:
 * a Maven reactor can finish packaging successfully while tests fail, and a
 * test run can terminate early with a partial set of reports. Only a completed
 * reactor with complete, coherent reports is valid evidence; pre-existing test
 * failures are recorded as known failures and are not regressions.</p>
 */
public final class BuildTestEvidence {

    public enum Status {
        COMPLETED,
        TIMED_OUT,
        LAUNCH_FAILED
    }

    /** Per-test outcome parsed from the Surefire/Failsafe/Tycho reports. */
    public enum TestOutcome {
        PASS,
        FAILURE,
        ERROR,
        SKIPPED
    }

    private static final Pattern REACTOR_MODULE = Pattern.compile(
            "^\\[INFO\\]\\s+(.+?)\\s+\\.{2,}\\s+(SUCCESS|FAILURE|SKIPPED)(?:\\s+\\[.*\\])?\\s*$");
    private static final Pattern REACTOR_HEADER = Pattern.compile(
            "^\\[INFO\\]\\s+Reactor Summary for .*");
    private static final Pattern BUILD_RESULT = Pattern.compile(
            "^\\[(?:INFO|ERROR)\\]\\s+BUILD (SUCCESS|FAILURE)\\s*$");
    private static final Pattern TYCHO_TEST_HEADER = Pattern.compile(
            "^\\[INFO\\] --- tycho-surefire:[^@]*@ (.+?) ---$");
    private static final Pattern MAVEN_TEST_HEADER = Pattern.compile(
            "^\\[INFO\\] --- surefire:[^@]*@ (.+?) ---$");
    private static final Pattern UNPREFIXED_TEST_SUMMARY = Pattern.compile(
            "^Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+)\\s*$");
    private static final Pattern PREFIXED_TEST_SUMMARY = Pattern.compile(
            "^\\[(?:INFO|ERROR)\\] Tests run: (\\d+), Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+)\\s*$");
    private static final Pattern NO_TESTS_FOUND = Pattern.compile(
            "^\\[WARNING\\] No tests found\\s*$");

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
    private final Map<String, TestOutcome> outcomes;
    private final int reportFiles;
    private final Map<String, String> reactorModules;
    private final boolean reactorSummaryPresent;
    private final boolean buildSuccessMarker;
    private final int rootModuleCount;
    private final Set<String> expectedTestModules;
    private final Set<String> emptyTestModules;
    private final Set<String> unexecutedTestModules;
    private final Set<String> testModulesWithReports;
    private final Set<String> missingTestModules;
    private final List<String> reportProblems;

    private BuildTestEvidence(File workspace, File logFile, String command, Status status,
                              int exitCode, long durationMs, int testsRun, int failures,
                              int errors, int skipped, Set<String> failingTests,
                              Map<String, TestOutcome> outcomes, int reportFiles,
                              Map<String, String> reactorModules, boolean reactorSummaryPresent,
                              boolean buildSuccessMarker, int rootModuleCount,
                              Set<String> expectedTestModules, Set<String> emptyTestModules,
                              Set<String> unexecutedTestModules, Set<String> testModulesWithReports,
                              Set<String> missingTestModules, List<String> reportProblems) {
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
        this.outcomes = Collections.unmodifiableMap(new TreeMap<>(outcomes));
        this.reportFiles = reportFiles;
        this.reactorModules = Collections.unmodifiableMap(new LinkedHashMap<>(reactorModules));
        this.reactorSummaryPresent = reactorSummaryPresent;
        this.buildSuccessMarker = buildSuccessMarker;
        this.rootModuleCount = rootModuleCount;
        this.expectedTestModules = Collections.unmodifiableSet(new TreeSet<>(expectedTestModules));
        this.emptyTestModules = Collections.unmodifiableSet(new TreeSet<>(emptyTestModules));
        this.unexecutedTestModules = Collections.unmodifiableSet(
                new TreeSet<>(unexecutedTestModules));
        this.testModulesWithReports = Collections.unmodifiableSet(
                new TreeSet<>(testModulesWithReports));
        this.missingTestModules = Collections.unmodifiableSet(new TreeSet<>(missingTestModules));
        this.reportProblems = Collections.unmodifiableList(new ArrayList<>(reportProblems));
    }

    /**
     * Captures evidence for a completed/timed-out/failed process execution and
     * parses the reactor log and Surefire/Tycho reports produced inside the workspace.
     */
    public static BuildTestEvidence capture(File workspace, File logFile, String command, Status status,
                                            int exitCode, long durationMs) {
        Set<String> failing = new TreeSet<>();
        Map<String, TestOutcome> outcomes = new TreeMap<>();
        int tests = 0;
        int fail = 0;
        int err = 0;
        int skip = 0;
        int files = 0;
        List<String> problems = new ArrayList<>();
        Set<String> modulesWithReports = new TreeSet<>();
        Map<String, Integer> moduleReportTests = new TreeMap<>();
        List<File> reports = findReports(workspace);
        Path workspaceRoot = canonicalPath(workspace);
        for (File report : reports) {
            ReportData data = parseReport(report);
            if (data == null) {
                problems.add("malformed report: " + relative(workspaceRoot, report));
                continue;
            }
            if (!data.problems.isEmpty()) {
                for (String problem : data.problems) {
                    problems.add(relative(workspaceRoot, report) + ": " + problem);
                }
            }
            files++;
            tests += data.tests;
            fail += data.failures;
            err += data.errors;
            skip += data.skipped;
            for (Map.Entry<String, TestOutcome> entry : data.outcomes.entrySet()) {
                outcomes.merge(entry.getKey(), entry.getValue(), BuildTestEvidence::worse);
            }
            String module = moduleWithReports(workspaceRoot, report);
            if (module != null) {
                modulesWithReports.add(module);
                moduleReportTests.merge(module, data.tests, Integer::sum);
            }
        }
        for (Map.Entry<String, TestOutcome> entry : outcomes.entrySet()) {
            if (entry.getValue() == TestOutcome.FAILURE
                    || entry.getValue() == TestOutcome.ERROR) {
                failing.add(entry.getKey());
            }
        }
        ReactorInfo reactor = parseReactorLog(logFile);
        int rootModules = rootModuleCount(workspace);
        Set<String> candidates = candidateTestModules(workspace);
        Set<String> expected = new TreeSet<>();
        Set<String> empty = new TreeSet<>();
        Set<String> unexecuted = new TreeSet<>();
        for (String module : candidates) {
            Integer count = reactor.testExecutionCounts.get(module);
            if (count != null && count > 0) {
                expected.add(module);
            } else if (count != null || reactor.noTestsFoundModules.contains(module)) {
                // An explicitly executed-but-empty test suite (e.g. a configured
                // testClass that resolves to no tests, or failIfNoTests=false) is
                // recorded, not treated as a missing report.
                empty.add(module);
            } else {
                unexecuted.add(module);
            }
        }
        Set<String> missing = new TreeSet<>(expected);
        missing.removeAll(modulesWithReports);
        for (String module : expected) {
            Integer logged = reactor.testExecutionCounts.get(module);
            int reported = moduleReportTests.getOrDefault(module, 0);
            if (logged != null && logged > 0 && reported != logged) {
                problems.add("module " + module + " test count mismatch: reactor log reports "
                        + logged + " tests, Surefire reports contain " + reported);
            }
        }
        return new BuildTestEvidence(workspace, logFile, command, status, exitCode, durationMs,
                tests, fail, err, skip, failing, outcomes, files,
                reactor.modules, reactor.summaryPresent, reactor.buildSuccess,
                rootModules, expected, empty, unexecuted, modulesWithReports, missing, problems);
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

    /** Test ids whose outcome is FAILURE or ERROR. */
    public Set<String> getFailingTests() {
        return failingTests;
    }

    /** Complete per-test outcome map (test id -> PASS/FAILURE/ERROR/SKIPPED). */
    public Map<String, TestOutcome> getOutcomes() {
        return outcomes;
    }

    public int getReportFiles() {
        return reportFiles;
    }

    public Map<String, String> getReactorModules() {
        return reactorModules;
    }

    public boolean isReactorSummaryPresent() {
        return reactorSummaryPresent;
    }

    public boolean hasBuildSuccessMarker() {
        return buildSuccessMarker;
    }

    public int getRootModuleCount() {
        return rootModuleCount;
    }

    public Set<String> getExpectedTestModules() {
        return expectedTestModules;
    }

    /** Test-bearing modules that executed but found no tests (explicitly empty). */
    public Set<String> getEmptyTestModules() {
        return emptyTestModules;
    }

    /** Test-bearing modules for which no test execution appeared in the log. */
    public Set<String> getUnexecutedTestModules() {
        return unexecutedTestModules;
    }

    public Set<String> getTestModulesWithReports() {
        return testModulesWithReports;
    }

    public Set<String> getMissingTestModules() {
        return missingTestModules;
    }

    public List<String> getReportProblems() {
        return reportProblems;
    }

    /** True only when the process completed with exit code 0. */
    public boolean isBuildSuccess() {
        return status == Status.COMPLETED && exitCode == 0;
    }

    /**
     * True only when the Maven reactor completed in full: process completed with
     * exit 0, the final BUILD SUCCESS marker is present, the reactor summary is
     * present, no reactor module failed or was skipped, and the reactor module
     * inventory matches the root pom's module list.
     */
    public boolean isReactorComplete() {
        if (status != Status.COMPLETED || exitCode != 0 || !buildSuccessMarker
                || !reactorSummaryPresent || reactorModules.isEmpty()) {
            return false;
        }
        for (String result : reactorModules.values()) {
            if (!"SUCCESS".equalsIgnoreCase(result)) {
                return false;
            }
        }
        if (rootModuleCount >= 0 && reactorModules.size() != rootModuleCount + 1) {
            return false;
        }
        return true;
    }

    /** True only when the completed run actually produced test results. */
    public boolean areTestsExecuted() {
        return status == Status.COMPLETED && testsRun > 0;
    }

    /** True when the build/test outcome is unknown (not a completed run). */
    public boolean isUnknown() {
        return status != Status.COMPLETED;
    }

    /**
     * Reasons why this evidence is not a complete, coherent build/test record.
     * Pre-existing test failures are NOT listed here: they are recorded as known
     * failures and evaluated by {@link AcceptanceEvaluator}.
     */
    public List<String> validationProblems() {
        List<String> problems = new ArrayList<>();
        if (status != Status.COMPLETED) {
            problems.add("build process did not complete (status " + status + ")");
        }
        if (exitCode != 0) {
            problems.add("Maven reactor exited with code " + exitCode);
        }
        if (!buildSuccessMarker) {
            problems.add("Maven log has no final BUILD SUCCESS marker");
        }
        if (!reactorSummaryPresent) {
            problems.add("Maven reactor summary is missing");
        }
        if (reactorModules.isEmpty()) {
            problems.add("Maven reactor module inventory is empty");
        }
        for (Map.Entry<String, String> module : reactorModules.entrySet()) {
            if (!"SUCCESS".equalsIgnoreCase(module.getValue())) {
                problems.add("reactor module " + module.getKey() + " ended " + module.getValue());
            }
        }
        if (rootModuleCount >= 0 && !reactorModules.isEmpty()
                && reactorModules.size() != rootModuleCount + 1) {
            problems.add("reactor module inventory mismatch: root pom declares " + rootModuleCount
                    + " modules, reactor summary reports " + (reactorModules.size() - 1));
        }
        if (testsRun <= 0) {
            problems.add("tests were not executed: no test results were produced");
        }
        if (!unexecutedTestModules.isEmpty()) {
            problems.add("test modules with test sources did not execute tests: "
                    + unexecutedTestModules);
        }
        if (!missingTestModules.isEmpty()) {
            problems.add("missing test reports for expected modules: " + missingTestModules);
        }
        if (!reportProblems.isEmpty()) {
            problems.add("malformed or inconsistent test reports: " + reportProblems);
        }
        return problems;
    }

    /** True when this is a complete, coherent evidence record (failures allowed). */
    public boolean isValidEvidence() {
        return validationProblems().isEmpty();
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
                + ", reactorComplete=" + isReactorComplete()
                + ", testsRun=" + testsRun + ", failures=" + failures + ", errors=" + errors
                + ", skipped=" + skipped + ", reports=" + reportFiles
                + ", expectedTestModules=" + expectedTestModules
                + ", emptyTestModules=" + emptyTestModules
                + ", unexecutedTestModules=" + unexecutedTestModules
                + ", missingTestModules=" + missingTestModules
                + ", reportProblems=" + reportProblems.size()
                + ", durationMs=" + durationMs + "]";
    }

    public void writeTo(Path target) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("status=").append(status).append('\n');
        sb.append("exitCode=").append(exitCode).append('\n');
        sb.append("command=").append(command).append('\n');
        sb.append("durationMs=").append(durationMs).append('\n');
        sb.append("reactorComplete=").append(isReactorComplete()).append('\n');
        sb.append("reactorSummaryPresent=").append(reactorSummaryPresent).append('\n');
        sb.append("buildSuccessMarker=").append(buildSuccessMarker).append('\n');
        sb.append("rootModuleCount=").append(rootModuleCount).append('\n');
        sb.append("testsRun=").append(testsRun).append('\n');
        sb.append("failures=").append(failures).append('\n');
        sb.append("errors=").append(errors).append('\n');
        sb.append("skipped=").append(skipped).append('\n');
        sb.append("reportFiles=").append(reportFiles).append('\n');
        for (Map.Entry<String, String> module : reactorModules.entrySet()) {
            sb.append("reactorModule=").append(module.getKey()).append('=')
                    .append(module.getValue()).append('\n');
        }
        for (String module : expectedTestModules) {
            sb.append("expectedTestModule=").append(module).append('\n');
        }
        for (String module : emptyTestModules) {
            sb.append("emptyTestModule=").append(module).append('\n');
        }
        for (String module : unexecutedTestModules) {
            sb.append("unexecutedTestModule=").append(module).append('\n');
        }
        for (String module : missingTestModules) {
            sb.append("missingTestModule=").append(module).append('\n');
        }
        for (String problem : reportProblems) {
            sb.append("reportProblem=").append(problem).append('\n');
        }
        for (String test : failingTests) {
            sb.append("failingTest=").append(test).append('\n');
        }
        for (Map.Entry<String, TestOutcome> entry : outcomes.entrySet()) {
            sb.append("testOutcome=").append(entry.getKey()).append('=')
                    .append(entry.getValue()).append('\n');
        }
        if (logFile != null) {
            sb.append("logFile=").append(logFile.getAbsolutePath()).append('\n');
        }
        Files.writeString(target, sb.toString());
    }

    // ------------------------------------------------------------------
    // Surefire / Failsafe / Tycho report parsing
    // ------------------------------------------------------------------

    private static List<File> findReports(File workspace) {
        List<File> reports = new ArrayList<>();
        if (workspace == null || !workspace.isDirectory()) {
            return reports;
        }
        try (Stream<Path> stream = Files.walk(workspace.toPath())) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        Path parent = p.getParent();
                        if (parent == null) {
                            return false;
                        }
                        String dir = parent.getFileName().toString();
                        return "surefire-reports".equals(dir) || "failsafe-reports".equals(dir);
                    })
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.endsWith(".xml")
                                && (name.startsWith("TEST-") || name.startsWith("TEST"));
                    })
                    .sorted()
                    .forEach(p -> reports.add(p.toFile()));
        } catch (IOException ignored) {
        }
        return reports;
    }

    private static String moduleWithReports(Path workspaceRoot, File report) {
        Path path = report.toPath().toAbsolutePath().normalize();
        Path parent = path.getParent();
        while (parent != null) {
            if ("target".equals(parent.getFileName().toString())) {
                Path module = parent.getParent();
                if (module != null && workspaceRoot != null) {
                    Path rel = workspaceRoot.relativize(module);
                    String value = rel.toString().replace('\\', '/');
                    return value.isBlank() ? "." : value;
                }
                return "."; 
            }
            parent = parent.getParent();
        }
        return null;
    }

    private static final class ReportData {
        int tests;
        int failures;
        int errors;
        int skipped;
        final Map<String, TestOutcome> outcomes = new TreeMap<>();
        final List<String> problems = new ArrayList<>();
    }

    private static ReportData parseReport(File report) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
                @Override
                public void error(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
                    throw e;
                }

                @Override
                public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
                    throw e;
                }
            });
            Document document = builder.parse(report);
            Element root = document.getDocumentElement();
            if (root == null || !"testsuite".equals(root.getTagName())) {
                return null;
            }
            ReportData data = new ReportData();
            data.tests = intAttribute(root, "tests", data.problems, "tests");
            data.failures = intAttribute(root, "failures", data.problems, "failures");
            data.errors = intAttribute(root, "errors", data.problems, "errors");
            data.skipped = intAttribute(root, "skipped", data.problems, "skipped");

            NodeList cases = root.getElementsByTagName("testcase");
            int caseCount = 0;
            for (int i = 0; i < cases.getLength(); i++) {
                Node node = cases.item(i);
                if (!(node instanceof Element testCase)) {
                    continue;
                }
                caseCount++;
                String className = testCase.getAttribute("classname");
                String name = testCase.getAttribute("name");
                String id = (className == null || className.isBlank())
                        ? name
                        : className + "#" + name;
                if (id == null || id.isBlank()) {
                    data.problems.add("testcase without classname/name at index " + i);
                    continue;
                }
                TestOutcome outcome = TestOutcome.PASS;
                NodeList children = testCase.getChildNodes();
                for (int c = 0; c < children.getLength(); c++) {
                    Node child = children.item(c);
                    if (!(child instanceof Element element)) {
                        continue;
                    }
                    String tag = element.getTagName();
                    if ("error".equals(tag)) {
                        outcome = TestOutcome.ERROR;
                    } else if ("failure".equals(tag)) {
                        if (outcome != TestOutcome.ERROR) {
                            outcome = TestOutcome.FAILURE;
                        }
                    } else if ("skipped".equals(tag)) {
                        if (outcome == TestOutcome.PASS) {
                            outcome = TestOutcome.SKIPPED;
                        }
                    }
                }
                data.outcomes.merge(id, outcome, BuildTestEvidence::worse);
            }
            // Surefire reruns may emit duplicate <testcase> entries for the same test
            // method. Consistency is defined over unique test ids with merged outcomes.
            int uniqueTests = data.outcomes.size();
            int uniqueFailures = 0;
            int uniqueErrors = 0;
            int uniqueSkipped = 0;
            for (TestOutcome outcome : data.outcomes.values()) {
                switch (outcome) {
                    case FAILURE -> uniqueFailures++;
                    case ERROR -> uniqueErrors++;
                    case SKIPPED -> uniqueSkipped++;
                    default -> { }
                }
            }
            if (data.tests != uniqueTests) {
                data.problems.add("tests attribute " + data.tests
                        + " does not match unique testcase count " + uniqueTests
                        + " (report contains " + caseCount + " testcase entries)");
            }
            if (data.failures != uniqueFailures) {
                data.problems.add("failures attribute " + data.failures
                        + " does not match unique failing tests " + uniqueFailures);
            }
            if (data.errors != uniqueErrors) {
                data.problems.add("errors attribute " + data.errors
                        + " does not match unique error tests " + uniqueErrors);
            }
            if (data.skipped != uniqueSkipped) {
                data.problems.add("skipped attribute " + data.skipped
                        + " does not match unique skipped tests " + uniqueSkipped);
            }
            if (data.outcomes.isEmpty() && data.tests > 0) {
                data.problems.add("test report declares " + data.tests
                        + " tests but contains no testcase entries");
            }
            return data;
        } catch (Exception e) {
            return null;
        }
    }

    private static TestOutcome worse(TestOutcome a, TestOutcome b) {
        return rank(a) >= rank(b) ? a : b;
    }

    private static int rank(TestOutcome outcome) {
        return switch (outcome) {
            case PASS -> 0;
            case SKIPPED -> 1;
            case FAILURE -> 2;
            case ERROR -> 3;
        };
    }

    private static int intAttribute(Element element, String name, List<String> problems,
                                    String label) {
        String value = element.getAttribute(name);
        if (value == null || value.isBlank()) {
            problems.add("missing " + label + " attribute");
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            problems.add("invalid " + label + " attribute: " + value);
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // Maven reactor log parsing
    // ------------------------------------------------------------------

    private static final class ReactorInfo {
        final Map<String, String> modules = new LinkedHashMap<>();
        final Map<String, Integer> testExecutionCounts = new LinkedHashMap<>();
        final Set<String> noTestsFoundModules = new TreeSet<>();
        boolean summaryPresent;
        boolean buildSuccess;
    }

    private static ReactorInfo parseReactorLog(File logFile) {
        ReactorInfo info = new ReactorInfo();
        if (logFile == null || !logFile.isFile()) {
            return info;
        }
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(logFile.toPath(),
                StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        } catch (IOException e) {
            return info;
        }

        // 1. Test-execution sections: outer Tycho/plain-Maven test plugin headers and
        // their module summary line. Nested test builds (e.g. maven-surefire-plugin
        // launched by a test) are deliberately ignored.
        String currentTycho = null;
        String currentMaven = null;
        for (String line : lines) {
            Matcher tycho = TYCHO_TEST_HEADER.matcher(line);
            if (tycho.matches()) {
                currentTycho = tycho.group(1).trim();
                continue;
            }
            Matcher maven = MAVEN_TEST_HEADER.matcher(line);
            if (maven.matches()) {
                currentMaven = maven.group(1).trim();
                continue;
            }
            if (NO_TESTS_FOUND.matcher(line).matches()) {
                if (currentTycho != null) {
                    info.noTestsFoundModules.add(currentTycho);
                }
                continue;
            }
            Matcher raw = UNPREFIXED_TEST_SUMMARY.matcher(line);
            if (raw.matches()) {
                if (currentTycho != null) {
                    info.testExecutionCounts.put(currentTycho, Integer.parseInt(raw.group(1)));
                }
                continue;
            }
            Matcher prefixed = PREFIXED_TEST_SUMMARY.matcher(line);
            if (prefixed.matches()) {
                if (currentMaven != null) {
                    info.testExecutionCounts.put(currentMaven, Integer.parseInt(prefixed.group(1)));
                }
            }
        }

        // 2. Reactor summary: use the last summary in the log so nested reactors
        // cannot shadow the outer one.
        int lastSummary = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (REACTOR_HEADER.matcher(lines.get(i)).matches()) {
                lastSummary = i;
            }
        }
        if (lastSummary < 0) {
            for (String line : lines) {
                Matcher marker = BUILD_RESULT.matcher(line);
                if (marker.matches()) {
                    info.buildSuccess = "SUCCESS".equals(marker.group(1));
                }
            }
            return info;
        }
        info.summaryPresent = true;
        for (int i = lastSummary + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            Matcher marker = BUILD_RESULT.matcher(line);
            if (marker.matches()) {
                info.buildSuccess = "SUCCESS".equals(marker.group(1));
                break;
            }
            Matcher module = REACTOR_MODULE.matcher(line);
            if (module.matches()) {
                info.modules.put(module.group(1).trim(), module.group(2));
            }
        }
        return info;
    }

    // ------------------------------------------------------------------
    // Workspace / module discovery
    // ------------------------------------------------------------------

    private static Path canonicalPath(File file) {
        if (file == null) {
            return null;
        }
        try {
            return file.getCanonicalFile().toPath().toAbsolutePath().normalize();
        } catch (IOException e) {
            return file.getAbsoluteFile().toPath().toAbsolutePath().normalize();
        }
    }

    private static String relative(Path root, File file) {
        if (root == null || file == null) {
            return String.valueOf(file);
        }
        try {
            return root.relativize(file.toPath().toAbsolutePath().normalize())
                    .toString().replace('\\', '/');
        } catch (Exception e) {
            return file.getName();
        }
    }

    private static int rootModuleCount(File workspace) {
        File pom = workspace == null ? null : new File(workspace, "pom.xml");
        if (pom == null || !pom.isFile()) {
            return -1;
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            Document document = factory.newDocumentBuilder().parse(pom);
            NodeList modules = document.getElementsByTagName("module");
            return modules.getLength();
        } catch (Exception e) {
            return -1;
        }
    }

    private static Set<String> candidateTestModules(File workspace) {
        Set<String> expected = new TreeSet<>();
        if (workspace == null || !workspace.isDirectory()) {
            return expected;
        }
        File rootPom = new File(workspace, "pom.xml");
        if (!rootPom.isFile()) {
            return expected;
        }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            Document document = factory.newDocumentBuilder().parse(rootPom);
            NodeList modules = document.getElementsByTagName("module");
            for (int i = 0; i < modules.getLength(); i++) {
                String path = modules.item(i).getTextContent();
                if (path == null || path.isBlank()) {
                    continue;
                }
                path = path.trim().replace('\\', '/');
                while (path.startsWith("./")) {
                    path = path.substring(2);
                }
                while (path.endsWith("/")) {
                    path = path.substring(0, path.length() - 1);
                }
                File moduleDir = new File(workspace, path);
                if (!moduleDir.isDirectory()) {
                    continue;
                }
                if (isTestBearingModule(moduleDir)) {
                    expected.add(path);
                }
            }
        } catch (Exception ignored) {
        }
        return expected;
    }

    private static boolean isTestBearingModule(File moduleDir) {
        File pom = new File(moduleDir, "pom.xml");
        if (pom.isFile()) {
            try {
                String content = Files.readString(pom.toPath(), StandardCharsets.UTF_8);
                if (content.contains("<packaging>eclipse-test-plugin</packaging>")) {
                    return true;
                }
                if (content.contains("<skipTests>true</skipTests>")
                        || content.contains("<maven.test.skip>true</maven.test.skip>")) {
                    return false;
                }
            } catch (IOException ignored) {
            }
        }
        File standardTest = new File(moduleDir, "src/test/java");
        if (standardTest.isDirectory()) {
            try (Stream<Path> stream = Files.walk(standardTest.toPath())) {
                return stream.anyMatch(p -> Files.isRegularFile(p)
                        && p.getFileName().toString().endsWith(".java"));
            } catch (IOException ignored) {
            }
        }
        return false;
    }
}
