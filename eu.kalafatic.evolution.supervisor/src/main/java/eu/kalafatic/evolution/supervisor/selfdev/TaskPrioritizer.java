package eu.kalafatic.evolution.supervisor.selfdev;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Deterministic, evidence-based prioritisation.
 *
 * <p>Correctness and stability outrank optimisation, refactoring and cosmetic
 * improvements. Severity and the amount of corroborating evidence raise a
 * task. Repeated failed attempts lower it. Ties are broken by creation time and
 * then task ID so selection is reproducible.</p>
 */
public final class TaskPrioritizer {

    private TaskPrioritizer() {
    }

    /** Comparator: highest priority first. */
    public static final Comparator<DevelopmentTask> ORDER =
            Comparator.comparingDouble(TaskPrioritizer::score).reversed()
                    .thenComparing(task -> task.getCreatedAt() == null ? "" : task.getCreatedAt())
                    .thenComparing(task -> task.getId() == null ? "" : task.getId());

    public static double score(DevelopmentTask task) {
        if (task == null) {
            return 0.0;
        }
        DevelopmentCategory category = task.categoryOrFallback();
        double score = category.weight();
        score += severityWeight(task.getSeverity());
        int evidence = task.getEvidenceIds() == null ? 0 : task.getEvidenceIds().size();
        score += Math.min(evidence, 5) * 2.0;
        Map<String, Object> metadata = task.getMetadata();
        if (metadata != null) {
            if (Boolean.TRUE.equals(metadata.get("buildBlocking"))) {
                score += 40.0;
            }
            if (Boolean.TRUE.equals(metadata.get("measured"))) {
                score += 10.0;
            }
            if (Boolean.TRUE.equals(metadata.get("justified"))) {
                score += 5.0;
            }
            if (Boolean.TRUE.equals(metadata.get("userRequested"))) {
                score += 50.0;
            }
            if (Boolean.TRUE.equals(metadata.get("correction"))) {
                // A corrective task for a rejected iteration must be planned and
                // selected before unrelated work.
                score += 100.0;
            }
        }
        if (task.getAcceptanceSpec() != null
                && "CORRECTION".equalsIgnoreCase(
                        String.valueOf(task.getAcceptanceSpec().get("kind")))) {
            score += 100.0;
        }
        score -= Math.min(task.getFailureCount(), 5) * 5.0;
        return Math.max(0.0, score);
    }

    private static double severityWeight(String severity) {
        if (severity == null || severity.isBlank()) {
            return 5.0;
        }
        return switch (severity.trim().toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 40.0;
            case "HIGH" -> 30.0;
            case "MEDIUM" -> 20.0;
            case "LOW" -> 10.0;
            default -> 5.0;
        };
    }

    /** Sets the task priority from its evidence and category. */
    public static void apply(DevelopmentTask task) {
        if (task != null) {
            task.setPriority(score(task));
        }
    }

    /** Returns a new list sorted by the deterministic priority order. */
    public static List<DevelopmentTask> sort(List<DevelopmentTask> tasks) {
        if (tasks == null) {
            return List.of();
        }
        return tasks.stream().sorted(ORDER).toList();
    }
}
