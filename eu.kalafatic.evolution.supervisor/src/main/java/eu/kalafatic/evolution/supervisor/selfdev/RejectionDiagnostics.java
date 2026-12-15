package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Formats the real rejection evidence of a rejected iteration for planning.
 *
 * <p>Used both by the EVO analysis request ({@link TeipEvoPlanner}) and by the
 * execution instruction delivered to the coding agent. All reads are bounded;
 * missing files are reported instead of failing the planning round-trip.</p>
 */
public final class RejectionDiagnostics {

    private static final int MAX_DIFF = 12_000;
    private static final int MAX_BUILD_TAIL = 4_000;
    private static final int MAX_EVENT_CHARS = 3_000;
    private static final int MAX_LIST_ITEMS = 80;
    private static final int MAX_PER_TEST = 200;

    private RejectionDiagnostics() {
    }

    public static boolean isCorrection(DevelopmentTask task) {
        if (task == null) {
            return false;
        }
        Map<String, Object> spec = task.getAcceptanceSpec();
        if (spec != null && ("CORRECTION".equalsIgnoreCase(String.valueOf(spec.get("kind")))
                || (spec.get("rejectionIterationId") != null
                && !String.valueOf(spec.get("rejectionIterationId")).isBlank()))) {
            return true;
        }
        return task.getMetadata() != null
                && Boolean.TRUE.equals(task.getMetadata().get("correction"));
    }

    public static List<String> correctionComponents(DevelopmentTask task) {
        List<String> paths = new ArrayList<>();
        if (task == null) {
            return paths;
        }
        Map<String, Object> spec = task.getAcceptanceSpec();
        if (spec != null) {
            paths.addAll(stringList(spec.get("rejectionChangedPaths")));
            Object locs = spec.get("rejectionSourceLocations");
            if (locs instanceof Map<?, ?> map) {
                for (Object value : map.values()) {
                    if (value != null && !String.valueOf(value).isBlank()) {
                        paths.add(String.valueOf(value));
                    }
                }
            } else {
                paths.addAll(stringList(locs));
            }
        }
        paths.addAll(stringList(task.getComponents()));
        return paths;
    }

    /** Complete bounded rejection diagnostics section, or empty when not a correction task. */
    public static String format(DevelopmentTask task) {
        if (!isCorrection(task)) {
            return "";
        }
        Map<String, Object> spec = task.getAcceptanceSpec() == null
                ? Map.of() : task.getAcceptanceSpec();
        String iterationId = string(spec.get("rejectionIterationId"));
        String reason = string(spec.get("rejectionReason"));
        List<String> regressions = stringList(spec.get("rejectionRegressions"));
        List<String> newFailures = stringList(spec.get("rejectionNewFailures"));
        List<String> newErrors = stringList(spec.get("rejectionNewErrors"));
        List<String> notExecuted = stringList(spec.get("rejectionNotExecuted"));
        List<String> resolved = stringList(spec.get("rejectionResolved"));

        StringBuilder sb = new StringBuilder();
        sb.append("REJECTION DIAGNOSTICS (CORRECTIVE TASK)\n");
        sb.append("This task is a CORRECTION of a rejected iteration. Diagnose the root cause of the\n");
        sb.append("rejection from the evidence below and propose a concrete correction that fixes the\n");
        sb.append("actual failures. Reference the failing test identities in your solution,\n");
        sb.append("implementation steps, regression test plan and acceptance criteria. Do NOT propose\n");
        sb.append("an unrelated task. DO NOT modify files during this analysis.\n\n");
        sb.append("- rejectedIteration: ").append(value(iterationId)).append('\n');
        sb.append("- originalObjective: ").append(value(spec.get("rejectionOriginalObjective")))
                .append('\n');
        sb.append("- rejectionReason: ").append(value(reason)).append('\n');
        sb.append("- baseCommit: ").append(value(spec.get("rejectionBaseCommit"))).append('\n');
        sb.append("- changedPaths: ").append(join(stringList(spec.get("rejectionChangedPaths"))))
                .append('\n');
        sb.append("- regressionTests (previously passing, now failing/skipped): ")
                .append(join(regressions)).append('\n');
        sb.append("- newFailures (new tests failing): ").append(join(newFailures)).append('\n');
        sb.append("- newErrors (new tests erroring): ").append(join(newErrors)).append('\n');
        sb.append("- notExecuted: ").append(join(notExecuted)).append('\n');
        sb.append("- resolvedFailures: ").append(join(resolved)).append('\n');
        sb.append("- deployment/runtime: ").append(value(spec.get("rejectionDeployment")))
                .append('\n');
        sb.append("- rollback/restore: ").append(value(spec.get("rejectionRestore")))
                .append('\n');
        sb.append("- buildLog: ").append(value(spec.get("rejectionBuildLogPath"))).append('\n');
        sb.append('\n');

        appendEvidenceSummary(sb, "BASELINE EVIDENCE SUMMARY",
                file(spec.get("rejectionBaselineEvidencePath")), 18);
        appendEvidenceSummary(sb, "CANDIDATE BUILD/TEST EVIDENCE SUMMARY",
                file(spec.get("rejectionAcceptanceEvidencePath")), 18);

        File baselineEvidence = file(spec.get("rejectionBaselineEvidencePath"));
        File candidateEvidence = file(spec.get("rejectionAcceptanceEvidencePath"));
        List<String> focus = new ArrayList<>();
        focus.addAll(regressions);
        focus.addAll(newFailures);
        focus.addAll(newErrors);
        if (!focus.isEmpty()) {
            sb.append("PER-TEST OUTCOME COMPARISON (baseline -> candidate)\n");
            int emitted = 0;
            for (String id : focus) {
                if (emitted++ >= MAX_LIST_ITEMS) {
                    sb.append("- ... additional failing tests omitted\n");
                    break;
                }
                sb.append("- ").append(truncate(id, MAX_PER_TEST))
                        .append(": baseline=").append(outcomeFor(baselineEvidence, id))
                        .append(", candidate=").append(outcomeFor(candidateEvidence, id))
                        .append('\n');
            }
            sb.append('\n');
        }

        File buildLog = file(spec.get("rejectionBuildLogPath"));
        if (buildLog != null) {
            String tail = readTail(buildLog, MAX_BUILD_TAIL);
            if (!tail.isBlank()) {
                sb.append("MAVEN/TYCHO BUILD OUTPUT (tail, bounded)\n");
                sb.append(tail).append('\n');
            }
        }

        File events = file(spec.get("rejectionEventsPath"));
        String eventExcerpt = extractEvents(events, iterationId);
        if (!eventExcerpt.isBlank()) {
            sb.append("SUPERVISOR LIFECYCLE EVENTS (rollback / restore, bounded)\n");
            sb.append(eventExcerpt).append('\n');
        }

        List<String> locations = stringList(spec.get("rejectionSourceLocations"));
        if (!locations.isEmpty()) {
            sb.append("RELEVANT SOURCE LOCATIONS\n");
            for (String location : locations) {
                sb.append("- ").append(location).append('\n');
            }
            sb.append('\n');
        }

        File diff = file(spec.get("rejectionDiffPath"));
        if (diff != null) {
            String diffText = readHead(diff, MAX_DIFF);
            if (!diffText.isBlank()) {
                sb.append("REJECTED IMPLEMENTATION DIFF (bounded)\n```diff\n")
                        .append(diffText);
                if (!diffText.endsWith("\n")) {
                    sb.append('\n');
                }
                sb.append("```\n\n");
            }
        }
        sb.append("CORRECTION CONTRACT\n");
        sb.append("- Root-cause diagnosis grounded in the evidence above.\n");
        sb.append("- A concrete correction that makes the listed regressions pass without\n");
        sb.append("  introducing new failures or regressing previously passing tests.\n");
        sb.append("- Components must touch the rejected change or the regression test locations.\n");
        sb.append("- Include a regression test plan and machine-verifiable acceptance criteria.\n");
        return sb.toString();
    }

    private static void appendEvidenceSummary(StringBuilder sb, String title, File file,
                                              int lines) {
        if (file == null) {
            return;
        }
        String head = readHeadLines(file, lines);
        if (head.isBlank()) {
            return;
        }
        sb.append(title).append('\n');
        sb.append(head);
        if (!head.endsWith("\n")) {
            sb.append('\n');
        }
        sb.append('\n');
    }

    private static String outcomeFor(File evidence, String testId) {
        if (evidence == null || testId == null || testId.isBlank()) {
            return "UNKNOWN";
        }
        String outcomePrefix = "testOutcome=" + testId + "=";
        String failureLine = "failingTest=" + testId;
        try (BufferedReader reader = Files.newBufferedReader(evidence.toPath(),
                StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(outcomePrefix)) {
                    return line.substring(outcomePrefix.length()).trim();
                }
                if (line.equals(failureLine)) {
                    return "FAILURE";
                }
            }
        } catch (IOException ignored) {
        }
        return "NOT_PRESENT";
    }

    private static String extractEvents(File events, String iterationId) {
        if (events == null || !events.isFile()) {
            return "";
        }
        List<String> kept = new ArrayList<>();
        int budget = MAX_EVENT_CHARS;
        try (BufferedReader reader = Files.newBufferedReader(events.toPath(),
                StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null && kept.size() < 12 && budget > 0) {
                if (iterationId != null && !iterationId.isBlank()
                        && !line.contains(iterationId)) {
                    if (!line.contains("Last accepted EVO")
                            && !line.contains("SESSION_RECOVERED")
                            && !line.contains("ITERATION_REJECTED")
                            && !line.contains("ROLLBACK")) {
                        continue;
                    }
                }
                String trimmed = line.length() > 600 ? line.substring(0, 600) + "..." : line;
                kept.add(trimmed);
                budget -= trimmed.length();
            }
        } catch (IOException ignored) {
        }
        return String.join("\n", kept);
    }

    private static String readHead(File file, int maxChars) {
        if (file == null || !file.isFile() || maxChars <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(),
                StandardCharsets.UTF_8)) {
            int read;
            char[] buffer = new char[2048];
            while (sb.length() < maxChars && (read = reader.read(buffer)) >= 0) {
                int allowed = Math.min(read, maxChars - sb.length());
                sb.append(buffer, 0, allowed);
            }
        } catch (IOException ignored) {
        }
        return sb.toString();
    }

    private static String readHeadLines(File file, int maxLines) {
        if (file == null || !file.isFile()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(),
                StandardCharsets.UTF_8)) {
            String line;
            int count = 0;
            while ((line = reader.readLine()) != null && count++ < maxLines) {
                if (line.startsWith("testOutcome=")) {
                    break;
                }
                sb.append(line).append('\n');
            }
        } catch (IOException ignored) {
        }
        return sb.toString();
    }

    private static String readTail(File file, int maxChars) {
        if (file == null || !file.isFile() || maxChars <= 0) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long start = Math.max(0L, length - maxChars);
            byte[] bytes = new byte[(int) Math.min(length, maxChars)];
            raf.seek(start);
            raf.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static File file(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        File file = new File(text);
        return file.isFile() ? file : null;
    }

    private static String string(Object value) {
        return value == null ? "null" : String.valueOf(value);
    }

    private static String value(Object value) {
        return value == null || String.valueOf(value).isBlank() ? "NOT_AVAILABLE"
                : String.valueOf(value);
    }

    private static String join(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "none";
        }
        if (values.size() > MAX_LIST_ITEMS) {
            return String.join(", ", values.subList(0, MAX_LIST_ITEMS))
                    + ", ... (" + (values.size() - MAX_LIST_ITEMS) + " more)";
        }
        return String.join(", ", values);
    }

    static List<String> stringList(Object value) {
        List<String> list = new ArrayList<>();
        if (value == null) {
            return list;
        }
        if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    list.add(String.valueOf(item));
                }
            }
        } else if (value instanceof String text) {
            for (String part : text.split("[,\\n]")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    list.add(trimmed);
                }
            }
        } else {
            list.add(String.valueOf(value));
        }
        return list;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
