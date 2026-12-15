package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
 * Read-only project observer.
 *
 * <p>Collects evidence from the persistent session workspace and session records:
 * Surefire failures, build evidence, runtime logs, TODO/FIXME markers, defect /
 * audit documents, performance measurements and previous rejected iterations.
 * It never writes to the workspace. Missing evidence categories are reported
 * explicitly and are never invented.</p>
 */
public final class EvidenceCollector {

    private static final int MAX_ITEMS = 600;
    private static final int MAX_FILES = 20000;
    private static final long MAX_FILE_BYTES = 512 * 1024;
    private static final int MAX_DETAIL = 2000;
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of(
            ".git", "node_modules", "dist", ".settings", "models", "backups");
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            "java", "kt", "kts", "xml", "properties", "json", "md", "txt", "yml", "yaml",
            "js", "ts", "tsx", "jsx", "py", "c", "h", "cpp", "hpp", "gradle", "sh", "log");
    private static final Pattern TODO_PATTERN = Pattern.compile("\\b(TODO|FIXME|XXX|HACK)\\b");
    private static final Pattern LOG_ERROR_PATTERN = Pattern.compile(
            "(?i)\\b(ERROR|FATAL|SEVERE)\\b|Exception|OutOfMemoryError|timed out|BUILD FAILURE");

    private int itemBudget = MAX_ITEMS;
    private int fileBudget = MAX_FILES;
    private boolean truncated;

    /** Collects one observation pass. */
    public EvidenceReport collect(File workspace, File sessionDir, String sourceHead) {
        itemBudget = MAX_ITEMS;
        fileBudget = MAX_FILES;
        truncated = false;
        EvidenceReport report = EvidenceReport.empty(workspace == null ? null : workspace.getAbsolutePath());
        report.setSourceHead(sourceHead);
        if (workspace == null || !workspace.isDirectory()) {
            report.addMissingSource("Persistent workspace is not available for observation");
            return report;
        }

        boolean surefire = collectSurefire(workspace, report);
        boolean build = collectBuildEvidence(sessionDir, report);
        boolean logs = collectLogs(workspace, sessionDir, report);
        boolean todos = collectTodos(workspace, report);
        boolean defects = collectDefectDocuments(workspace, report);
        boolean performance = collectPerformance(workspace, report);
        boolean rejections = collectRejections(sessionDir, report);

        if (!surefire) {
            report.addMissingSource("No Surefire/Tycho test reports found in the workspace");
        }
        if (!build) {
            report.addMissingSource("No build evidence found in the session records");
        }
        if (!logs) {
            report.addMissingSource("No application/runtime logs found");
        }
        if (!todos) {
            report.addMissingSource("No TODO/FIXME markers found");
        }
        if (!defects) {
            report.addMissingSource("No defect register or architecture audit document found");
        }
        if (!performance) {
            report.addMissingSource("No performance measurement evidence found");
        }
        if (!rejections) {
            report.addMissingSource("No previous rejected iteration recorded");
        }
        report.setScannedFiles(MAX_FILES - fileBudget);
        report.setTruncated(truncated);
        return report;
    }

    // ------------------------------------------------------------------
    // Surefire / Tycho test failures
    // ------------------------------------------------------------------

    private boolean collectSurefire(File workspace, EvidenceReport report) {
        List<File> reports = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(workspace.toPath(), 10)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> {
                        Path parent = path.getParent();
                        return parent != null && "surefire-reports".equals(parent.getFileName().toString());
                    })
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.startsWith("TEST-") && name.endsWith(".xml");
                    })
                    .sorted()
                    .limit(300)
                    .forEach(path -> reports.add(path.toFile()));
        } catch (Exception ignored) {
        }
        boolean found = false;
        for (File file : reports) {
            found = true;
            String integrity = sha256(file);
            String relative = relative(workspace, file);
            for (FailingTest failing : parseSurefire(file)) {
                if (itemBudget <= 0) {
                    truncated = true;
                    break;
                }
                itemBudget--;
                report.add(EvidenceItem.of(EvidenceType.SUREFIRE_FAILURE, "HIGH", relative,
                        failing.testId,
                        "Failing test: " + failing.testId,
                        truncate(failing.detail), "TEST|" + failing.testId, integrity,
                        Map.of("module", moduleOf(file), "testId", failing.testId)));
            }
        }
        return found;
    }

    private static final class FailingTest {
        String testId;
        String detail;
    }

    private List<FailingTest> parseSurefire(File report) {
        List<FailingTest> failing = new ArrayList<>();
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            Document document = builder.parse(report);
            NodeList cases = document.getElementsByTagName("testcase");
            for (int i = 0; i < cases.getLength(); i++) {
                Node node = cases.item(i);
                if (!(node instanceof Element testCase)) {
                    continue;
                }
                Element failure = firstFailureChild(testCase);
                if (failure == null) {
                    continue;
                }
                FailingTest item = new FailingTest();
                String className = testCase.getAttribute("classname");
                String name = testCase.getAttribute("name");
                item.testId = (className == null || className.isBlank()) ? name : className + "#" + name;
                String message = failure.getAttribute("message");
                String type = failure.getAttribute("type");
                item.detail = (type == null ? "" : type + ": ") + (message == null ? "" : message)
                        + (failure.getTextContent() == null ? "" : " " + failure.getTextContent());
                failing.add(item);
            }
        } catch (Exception ignored) {
        }
        return failing;
    }

    private static Element firstFailureChild(Element testCase) {
        NodeList children = testCase.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child instanceof Element element) {
                String tag = element.getTagName();
                if ("failure".equals(tag) || "error".equals(tag)) {
                    return element;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Build evidence
    // ------------------------------------------------------------------

    private boolean collectBuildEvidence(File sessionDir, EvidenceReport report) {
        if (sessionDir == null || !sessionDir.isDirectory()) {
            return false;
        }
        List<File> files = new ArrayList<>();
        addIfExists(files, new File(sessionDir, "evidence"));
        addIfExists(files, new File(sessionDir, "iterations"));
        boolean found = false;
        for (File dir : files) {
            found |= scanBuildEvidenceFiles(sessionDir, dir, report);
        }
        return found;
    }

    private void addIfExists(List<File> files, File file) {
        if (file != null && file.isDirectory()) {
            files.add(file);
        }
    }

    private boolean scanBuildEvidenceFiles(File sessionDir, File dir, EvidenceReport report) {
        File[] children = dir.listFiles();
        if (children == null) {
            return false;
        }
        boolean found = false;
        java.util.Arrays.sort(children, Comparator.comparing(File::getName));
        for (File child : children) {
            if (child.isDirectory() && "iterations".equals(dir.getName())) {
                found |= scanBuildEvidenceFiles(sessionDir, child, report);
                continue;
            }
            String name = child.getName();
            if (!child.isFile() || !name.endsWith(".txt")) {
                continue;
            }
            if (!(name.contains("evidence") || name.contains("build"))) {
                continue;
            }
            found = true;
            String text = readText(child, MAX_FILE_BYTES);
            if (text == null) {
                continue;
            }
            String status = property(text, "status");
            String exit = property(text, "exitCode");
            String failures = property(text, "failures");
            String errors = property(text, "errors");
            boolean failure = ("FAILED".equalsIgnoreCase(status) || !"0".equals(exit == null ? "0" : exit)
                    || nonZero(failures) || nonZero(errors));
            if (!failure) {
                continue;
            }
            if (itemBudget <= 0) {
                truncated = true;
                break;
            }
            itemBudget--;
            String relative = relative(sessionDir, child);
            String fingerprint = "BUILD|" + name + "|" + status + "|" + exit;
            boolean historical = !"evidence".equals(dir.getName());
            report.add(EvidenceItem.of(EvidenceType.BUILD_FAILURE, "CRITICAL", relative, name,
                    "Build/test evidence reports failure (" + name + ")", 
                    truncate(text), fingerprint, sha256(child),
                    Map.of("status", String.valueOf(status), "exitCode", String.valueOf(exit),
                            "failures", String.valueOf(failures), "errors", String.valueOf(errors),
                            "historical", historical)));
        }
        return found;
    }

    private static boolean nonZero(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            return Integer.parseInt(value.trim()) > 0;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private static String property(String text, String key) {
        Pattern pattern = Pattern.compile("(?m)^" + Pattern.quote(key) + "=(.*)$");
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    // ------------------------------------------------------------------
    // Logs
    // ------------------------------------------------------------------

    private boolean collectLogs(File workspace, File sessionDir, EvidenceReport report) {
        List<File> logs = new ArrayList<>();
        collectByExtension(workspace, logs, "log", 40);
        if (sessionDir != null) {
            File sessionLogs = new File(sessionDir, "logs");
            File[] files = sessionLogs.listFiles((dir, name) -> name.endsWith(".log"));
            if (files != null) {
                java.util.Arrays.sort(files, Comparator.comparing(File::getName));
                for (File file : files) {
                    if (logs.size() >= 50) {
                        break;
                    }
                    logs.add(file);
                }
            }
        }
        if (logs.isEmpty()) {
            return false;
        }
        boolean found = false;
        Map<String, Integer> perFingerprint = new LinkedHashMap<>();
        for (File log : logs) {
            String text = readText(log, MAX_FILE_BYTES);
            if (text == null) {
                continue;
            }
            found = true;
            String relative = log.getAbsolutePath().startsWith(workspace.getAbsolutePath())
                    ? relative(workspace, log) : relative(sessionDir, log);
            String[] lines = text.split("\\R");
            for (int i = 0; i < Math.min(lines.length, 4000); i++) {
                String line = lines[i];
                if (!LOG_ERROR_PATTERN.matcher(line).find()) {
                    continue;
                }
                String normalized = normalize(line);
                String fingerprint = "LOG|" + normalized;
                int count = perFingerprint.merge(fingerprint, 1, Integer::sum);
                if (count > 3) {
                    continue;
                }
                if (itemBudget <= 0) {
                    truncated = true;
                    break;
                }
                itemBudget--;
                report.add(EvidenceItem.of(EvidenceType.LOG_ERROR, "MEDIUM", relative,
                        "line " + (i + 1), truncate(line), truncate(line), fingerprint,
                        sha256(log), Map.of("line", i + 1, "logFile", relative)));
            }
        }
        return found;
    }

    // ------------------------------------------------------------------
    // TODO / FIXME markers
    // ------------------------------------------------------------------

    private boolean collectTodos(File workspace, EvidenceReport report) {
        List<File> files = new ArrayList<>();
        collectTextFiles(workspace, files, 4000);
        boolean found = false;
        for (File file : files) {
            String text = readText(file, MAX_FILE_BYTES);
            if (text == null) {
                continue;
            }
            String[] lines = text.split("\\R");
            for (int i = 0; i < lines.length; i++) {
                Matcher matcher = TODO_PATTERN.matcher(lines[i]);
                if (!matcher.find()) {
                    continue;
                }
                found = true;
                if (itemBudget <= 0) {
                    truncated = true;
                    break;
                }
                itemBudget--;
                String marker = matcher.group(1).toUpperCase(Locale.ROOT);
                String relative = relative(workspace, file);
                String fingerprint = "TODO|" + relative + "|" + sha256Text(normalize(lines[i]));
                report.add(EvidenceItem.of(EvidenceType.TODO_MARKER, "LOW", relative,
                        "line " + (i + 1), truncate(lines[i].trim()), truncate(lines[i].trim()),
                        fingerprint, sha256(file),
                        Map.of("marker", marker, "line", i + 1, "path", relative)));
            }
        }
        return found;
    }

    // ------------------------------------------------------------------
    // Defect registers / architecture audits
    // ------------------------------------------------------------------

    private boolean collectDefectDocuments(File workspace, EvidenceReport report) {
        List<File> docs = new ArrayList<>();
        collectTextFiles(workspace, docs, 4000);
        boolean found = false;
        int documents = 0;
        for (File file : docs) {
            String name = file.getName().toLowerCase(Locale.ROOT);
            if (!name.endsWith(".md") || !(name.contains("defect") || name.contains("audit")
                    || name.contains("register") || name.contains("risk"))) {
                continue;
            }
            if (documents++ >= 10) {
                break;
            }
            String text = readText(file, MAX_FILE_BYTES);
            if (text == null) {
                continue;
            }
            String relative = relative(workspace, file);
            String[] lines = text.split("\\R");
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (!line.startsWith("|") || line.length() < 12) {
                    continue;
                }
                String upper = line.toUpperCase(Locale.ROOT);
                String pipeNormalized = upper.replaceAll("\\s*\\|\\s*", "|");
                if (!(pipeNormalized.contains("|OPEN|") || pipeNormalized.contains("|CRITICAL|")
                        || pipeNormalized.contains("|HIGH|") || pipeNormalized.contains("|REOPENED|"))) {
                    continue;
                }
                found = true;
                if (itemBudget <= 0) {
                    truncated = true;
                    break;
                }
                itemBudget--;
                String title = line.replace('|', ' ').replaceAll("\\s+", " ").trim();
                report.add(EvidenceItem.of(EvidenceType.DEFECT_REGISTER, "HIGH", relative,
                        "line " + (i + 1), truncate(title), truncate(line),
                        "DEFECT|" + normalize(title), sha256(file),
                        Map.of("line", i + 1, "document", relative)));
            }
        }
        return found;
    }

    // ------------------------------------------------------------------
    // Performance measurements
    // ------------------------------------------------------------------

    private boolean collectPerformance(File workspace, EvidenceReport report) {
        List<File> files = new ArrayList<>();
        collectTextFiles(workspace, files, 4000);
        boolean found = false;
        int count = 0;
        for (File file : files) {
            String name = file.getName().toLowerCase(Locale.ROOT);
            if (!(name.contains("performance") || name.contains("benchmark") || name.contains("metrics"))) {
                continue;
            }
            if (!(name.endsWith(".json") || name.endsWith(".txt") || name.endsWith(".md")
                    || name.endsWith(".csv"))) {
                continue;
            }
            if (count++ >= 10) {
                break;
            }
            String text = readText(file, MAX_FILE_BYTES);
            if (text == null) {
                continue;
            }
            found = true;
            if (itemBudget <= 0) {
                truncated = true;
                break;
            }
            itemBudget--;
            String relative = relative(workspace, file);
            report.add(EvidenceItem.of(EvidenceType.PERFORMANCE_MEASUREMENT, "LOW", relative,
                    relative, "Performance measurement evidence: " + relative, truncate(text),
                    "PERF|" + relative, sha256(file), Map.of("document", relative)));
        }
        return found;
    }

    // ------------------------------------------------------------------
    // Previous rejected iterations
    // ------------------------------------------------------------------

    private boolean collectRejections(File sessionDir, EvidenceReport report) {
        if (sessionDir == null) {
            return false;
        }
        File iterations = new File(sessionDir, "iterations");
        File[] dirs = iterations.listFiles(File::isDirectory);
        if (dirs == null) {
            return false;
        }
        java.util.Arrays.sort(dirs, Comparator.comparing(File::getName));
        boolean found = false;
        for (File dir : dirs) {
            File record = new File(dir, "record.json");
            if (!record.exists()) {
                continue;
            }
            String text = readText(record, MAX_FILE_BYTES);
            if (text == null || !text.contains("\"REJECTED\"")) {
                continue;
            }
            found = true;
            if (itemBudget <= 0) {
                truncated = true;
                break;
            }
            itemBudget--;
            String reason = jsonString(text, "reason");
            String taskId = jsonString(text, "backlogTaskId");
            if (taskId == null) {
                taskId = dir.getName();
            }
            report.add(EvidenceItem.of(EvidenceType.ITERATION_REJECTION, "MEDIUM",
                    relative(sessionDir, record), dir.getName(),
                    "Rejected iteration: " + (reason == null ? dir.getName() : reason),
                    truncate(text), "REJECT|" + taskId + "|" + normalize(reason),
                    sha256(record), Map.of("iterationId", dir.getName(), "taskId", taskId,
                            "reason", String.valueOf(reason))));
        }
        return found;
    }

    private static String jsonString(String json, String key) {
        Matcher matcher = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"")
                .matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    // ------------------------------------------------------------------
    // File walking / text helpers
    // ------------------------------------------------------------------

    private void collectTextFiles(File root, List<File> result, int limit) {
        walk(root, result, limit);
    }

    private void collectByExtension(File root, List<File> result, String extension, int limit) {
        List<File> all = new ArrayList<>();
        walk(root, all, limit * 20);
        for (File file : all) {
            if (file.getName().endsWith("." + extension)) {
                result.add(file);
                if (result.size() >= limit) {
                    return;
                }
            }
        }
    }

    private void walk(File root, List<File> result, int limit) {
        if (root == null || !root.isDirectory() || result.size() >= limit || fileBudget <= 0) {
            return;
        }
        File[] children = root.listFiles();
        if (children == null) {
            return;
        }
        java.util.Arrays.sort(children, Comparator.comparing(File::getName));
        for (File child : children) {
            if (result.size() >= limit || fileBudget <= 0) {
                return;
            }
            if (child.isDirectory()) {
                if (SKIPPED_DIRECTORIES.contains(child.getName().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                // target is scanned only for surefire reports.
                if ("target".equals(child.getName())) {
                    continue;
                }
                walk(child, result, limit);
            } else if (child.isFile()) {
                fileBudget--;
                String name = child.getName().toLowerCase(Locale.ROOT);
                int dot = name.lastIndexOf('.');
                String extension = dot >= 0 ? name.substring(dot + 1) : "";
                if (TEXT_EXTENSIONS.contains(extension) && child.length() <= MAX_FILE_BYTES) {
                    result.add(child);
                }
            }
        }
    }

    private static String readText(File file, long maxBytes) {
        try {
            if (file == null || !file.isFile() || file.length() > maxBytes) {
                return null;
            }
            return Files.readString(file.toPath(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static String relative(File root, File file) {
        if (root == null || file == null) {
            return String.valueOf(file);
        }
        try {
            return root.getCanonicalFile().toPath().relativize(file.getCanonicalFile().toPath())
                    .toString().replace('\\', '/');
        } catch (Exception e) {
            return file.getAbsolutePath();
        }
    }

    private static String moduleOf(File file) {
        String path = file.getAbsolutePath().replace('\\', '/');
        int target = path.lastIndexOf("/target/");
        if (target > 0) {
            String prefix = path.substring(0, target);
            int slash = prefix.lastIndexOf('/');
            return slash >= 0 ? prefix.substring(slash + 1) : prefix;
        }
        return file.getName();
    }

    private static String normalize(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.toLowerCase(Locale.ROOT)
                .replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "#")
                .replaceAll("\\b\\d{4}-\\d{2}-\\d{2}[t ]\\d{2}:\\d{2}:\\d{2}[^ ]*", "#")
                .replaceAll("\\b\\d+\\b", "#")
                .replaceAll("\\s+", " ")
                .trim();
        return normalized.length() > 160 ? normalized.substring(0, 160) : normalized;
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        return trimmed.length() <= MAX_DETAIL ? trimmed : trimmed.substring(0, MAX_DETAIL);
    }

    private static String sha256(File file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = Files.readAllBytes(file.toPath());
            byte[] hash = digest.digest(bytes);
            return hex(hash);
        } catch (Exception e) {
            return null;
        }
    }

    private static String sha256Text(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return hex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return null;
        }
    }

    private static String hex(byte[] hash) {
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
