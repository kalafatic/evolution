package eu.kalafatic.evolution.supervisor.selfdev;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;
import eu.kalafatic.evolution.supervisor.TaskStatus;

/**
 * Maps read-only evidence to backlog candidates.
 *
 * <p>Only evidence that represents a genuine project problem produces a task.
 * Missing evidence sources, healthy performance documents and previous
 * iteration rejections do not invent work. Rejections are already represented
 * by the rejected backlog task itself.</p>
 */
public final class EvidenceTaskMapper {

    private static final Set<String> REJECTED_NEVER = Set.of(
            EvidenceType.MISSING_SOURCE.name(),
            EvidenceType.ITERATION_REJECTION.name(),
            EvidenceType.EVO_ADDITIONAL_PROBLEM.name());

    public List<DevelopmentTask> map(EvidenceReport report, AutonomyStrategy strategy) {
        if (report == null) {
            return List.of();
        }
        int limit = strategy == null ? 8 : strategy.getMaxDiscoveredTasksPerCycle();
        List<DevelopmentTask> candidates = new ArrayList<>();
        for (Map.Entry<String, List<EvidenceItem>> entry : report.byFingerprint().entrySet()) {
            DevelopmentTask task = fromGroup(entry.getKey(), entry.getValue());
            if (task != null) {
                candidates.add(task);
            }
        }
        candidates.sort(Comparator.comparingDouble((DevelopmentTask task) -> task.getPriority())
                .reversed());
        if (candidates.size() > limit) {
            return new ArrayList<>(candidates.subList(0, limit));
        }
        return candidates;
    }

    private DevelopmentTask fromGroup(String fingerprint, List<EvidenceItem> items) {
        if (fingerprint == null || items == null || items.isEmpty()) {
            return null;
        }
        DevelopmentCategory category = null;
        String severity = "LOW";
        EvidenceItem primary = items.get(0);
        boolean measured = false;
        boolean buildBlocking = false;
        boolean justified = false;
        boolean reobservable = false;

        for (EvidenceItem item : items) {
            EvidenceType type = item.typeEnum();
            if (REJECTED_NEVER.contains(type.name())) {
                continue;
            }
            severity = higherSeverity(severity, item.getSeverity());
            if (item.getFingerprint() != null
                    && (item.getFingerprint().startsWith("TEST|")
                    || item.getFingerprint().startsWith("TODO|")
                    || item.getFingerprint().startsWith("DEFECT|")
                    || item.getFingerprint().startsWith("BUILD|")
                    || item.getFingerprint().startsWith("PERF|"))) {
                reobservable = true;
            }
            switch (type) {
                case BUILD_FAILURE -> {
                    if (!Boolean.TRUE.equals(item.getAttributes().get("historical"))) {
                        category = prefer(category, DevelopmentCategory.STABILIZATION);
                        buildBlocking = true;
                    }
                }
                case SUREFIRE_FAILURE -> category = prefer(category, DevelopmentCategory.CORRECTNESS);
                case DEFECT_REGISTER, AUDIT_FINDING ->
                        category = prefer(category, DevelopmentCategory.CORRECTNESS);
                case RUNTIME_EXCEPTION, LOG_ERROR ->
                        category = prefer(category, DevelopmentCategory.STABILIZATION);
                case TODO_MARKER -> {
                    boolean refactor = mentionsRefactoring(item.getDetail())
                            || mentionsRefactoring(item.getSummary());
                    category = prefer(category, refactor
                            ? DevelopmentCategory.REFACTORING : DevelopmentCategory.IMPROVEMENT);
                    justified |= refactor;
                }
                case PERFORMANCE_MEASUREMENT -> {
                    if (mentionsPerformanceRegression(item.getDetail())) {
                        category = prefer(category, DevelopmentCategory.OPTIMIZATION);
                        measured = true;
                    }
                }
                default -> {
                }
            }
            if (primary == null) {
                primary = item;
            }
        }
        if (category == null) {
            return null;
        }

        DevelopmentTask task = new DevelopmentTask();
        task.setFingerprint(fingerprint);
        task.setCategory(category);
        task.setSeverity(severity);
        task.setSource("DISCOVERY");
        task.setStatus(TaskStatus.PROPOSED);
        task.setCreatedAt(Instant.now().toString());
        task.setDescription(describe(category, primary));
        task.setObjective(task.getDescription());
        task.setBenefit(benefit(category));
        task.setVerificationStrategy(TaskBacklog.defaultVerification(category));
        task.setAcceptanceCriteria(new ArrayList<>(List.of(
                TaskBacklog.defaultVerification(category))));
        task.setEvidenceSignature(TaskBacklog.signatureOf(task));

        LinkedHashSet<String> evidenceIds = new LinkedHashSet<>();
        LinkedHashSet<String> components = new LinkedHashSet<>();
        LinkedHashSet<String> scope = new LinkedHashSet<>();
        LinkedHashSet<String> risks = new LinkedHashSet<>();
        for (EvidenceItem item : items) {
            if (item.getEvidenceId() != null) {
                evidenceIds.add(item.getEvidenceId());
            }
            String component = componentOf(item);
            if (component != null && !component.isBlank()) {
                components.add(component);
            }
            if (item.getLocation() != null && !item.getLocation().isBlank()) {
                scope.add(item.getLocation());
            }
        }
        task.setEvidenceIds(new ArrayList<>(evidenceIds));
        task.setComponents(new ArrayList<>(components));
        task.setScope(new ArrayList<>(scope));
        if (category == DevelopmentCategory.STABILIZATION || category == DevelopmentCategory.CORRECTNESS) {
            risks.add("A change may affect behaviour covered only by manual or integration testing.");
        }
        if (category == DevelopmentCategory.OPTIMIZATION) {
            risks.add("A performance change can trade correctness for speed.");
        }
        if (category == DevelopmentCategory.REFACTORING) {
            risks.add("Behaviour can change subtly during structural changes.");
        }
        task.setRisks(new ArrayList<>(risks));

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reobservable", reobservable);
        metadata.put("buildBlocking", buildBlocking);
        metadata.put("measured", measured);
        metadata.put("justified", justified);
        metadata.put("evidenceType", primary.getType());
        metadata.put("origin", primary.getSource());
        task.setMetadata(metadata);

        Map<String, Object> acceptanceSpec = new LinkedHashMap<>();
        if (category == DevelopmentCategory.OPTIMIZATION) {
            acceptanceSpec.put("manualAcceptance", true);
            acceptanceSpec.put("manualReason", "before/after measurement must be reviewed");
        } else if (category == DevelopmentCategory.REFACTORING) {
            acceptanceSpec.put("manualAcceptance", true);
            acceptanceSpec.put("manualReason", "behaviour preservation must be reviewed");
        }
        task.setAcceptanceSpec(acceptanceSpec);

        TaskPrioritizer.apply(task);
        return task;
    }

    private static DevelopmentCategory prefer(DevelopmentCategory current,
                                              DevelopmentCategory candidate) {
        if (current == null) {
            return candidate;
        }
        return candidate.ordinal() < current.ordinal() ? candidate : current;
    }

    private static String describe(DevelopmentCategory category, EvidenceItem item) {
        String summary = item.getSummary() == null || item.getSummary().isBlank()
                ? item.getLocation() : item.getSummary();
        if (summary == null) {
            summary = "observed project evidence";
        }
        String prefix = switch (category) {
            case STABILIZATION -> "Restore stability: ";
            case CORRECTNESS -> "Fix defect: ";
            case OPTIMIZATION -> "Improve measured performance: ";
            case REFACTORING -> "Refactor: ";
            case IMPROVEMENT -> "Improve: ";
        };
        String text = prefix + summary.trim();
        return text.length() > 500 ? text.substring(0, 500) : text;
    }

    private static String benefit(DevelopmentCategory category) {
        return switch (category) {
            case STABILIZATION -> "Restores a reliable build/test/runtime baseline.";
            case CORRECTNESS -> "Removes an observed incorrect behaviour.";
            case OPTIMIZATION -> "Improves a measured performance characteristic.";
            case REFACTORING -> "Reduces structural debt without changing behaviour.";
            case IMPROVEMENT -> "Closes an observed quality or capability gap.";
        };
    }

    private static String componentOf(EvidenceItem item) {
        Object module = item.getAttributes() == null ? null : item.getAttributes().get("module");
        if (module != null && !String.valueOf(module).isBlank()) {
            return String.valueOf(module);
        }
        Object path = item.getAttributes() == null ? null : item.getAttributes().get("path");
        if (path == null && item.getAttributes() != null) {
            path = item.getAttributes().get("document");
        }
        String location = path == null ? item.getLocation() : String.valueOf(path);
        if (location == null || location.isBlank()) {
            return item.getSource();
        }
        String normalized = location.replace('\\', '/');
        int slash = normalized.indexOf('/');
        return slash > 0 ? normalized.substring(0, slash) : normalized;
    }

    private static boolean mentionsRefactoring(String text) {
        if (text == null) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("refactor") || lower.contains("restructure")
                || lower.contains("technical debt") || lower.contains("cleanup")
                || lower.contains("duplication");
    }

    private static boolean mentionsPerformanceRegression(String text) {
        if (text == null) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("regression") || lower.contains("slow")
                || lower.contains("degrad") || lower.contains("timeout")
                || lower.contains("exceeds") || lower.contains("bottleneck")
                || lower.contains("outlier") || lower.contains("exceeded");
    }

    private static String higherSeverity(String left, String right) {
        return severityRank(right) > severityRank(left) ? right : left;
    }

    private static int severityRank(String severity) {
        if (severity == null) {
            return 0;
        }
        return switch (severity.trim().toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 5;
            case "HIGH" -> 4;
            case "MEDIUM" -> 3;
            case "LOW" -> 2;
            case "INFO" -> 1;
            default -> 0;
        };
    }
}
