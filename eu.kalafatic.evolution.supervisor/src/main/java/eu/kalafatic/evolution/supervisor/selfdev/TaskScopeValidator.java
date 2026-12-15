package eu.kalafatic.evolution.supervisor.selfdev;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Enforces the approved component scope of a backlog task.
 *
 * <p>The harness may modify only paths covered by the task's components, test
 * sources under a covered source root, or build metadata. An out-of-scope
 * change is rejected and rolled back by the Supervisor; it is never committed
 * merely because the build and tests happen to pass.</p>
 */
public final class TaskScopeValidator {

    public record Result(boolean allowed, List<String> violations) {
    }

    private static final Set<String> BUILD_METADATA = Set.of(
            "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
            "settings.gradle.kts", "mvnw", "mvnw.cmd", ".gitignore");

    private TaskScopeValidator() {
    }

    public static Result validate(DevelopmentTask task, List<String> changedPaths) {
        if (task == null || changedPaths == null || changedPaths.isEmpty()) {
            return new Result(true, List.of());
        }
        Set<String> components = normalize(task.getComponents());
        if (components.isEmpty()) {
            return new Result(true, List.of());
        }
        List<String> violations = new ArrayList<>();
        for (String changed : changedPaths) {
            if (changed == null || changed.isBlank()) {
                continue;
            }
            String path = changed.replace('\\', '/');
            if (matches(path, components) || isTestSource(path, components)
                    || isBuildMetadata(path)) {
                continue;
            }
            violations.add(path);
        }
        return new Result(violations.isEmpty(), List.copyOf(violations));
    }

    private static Set<String> normalize(List<String> components) {
        Set<String> result = new LinkedHashSet<>();
        if (components == null) {
            return result;
        }
        for (String component : components) {
            if (component == null) {
                continue;
            }
            String normalized = component.trim().replace('\\', '/');
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            while (normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            if (!normalized.isBlank()) {
                result.add(normalized);
            }
        }
        return result;
    }

    private static boolean matches(String path, Set<String> components) {
        for (String component : components) {
            if (component.equals(path)) {
                return true;
            }
            if (!isFileComponent(component) && path.startsWith(component + "/")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFileComponent(String component) {
        int slash = component.lastIndexOf('/');
        String name = slash >= 0 ? component.substring(slash + 1) : component;
        return name.contains(".");
    }

    private static boolean isTestSource(String path, Set<String> components) {
        if (!path.startsWith("src/test/")) {
            return false;
        }
        for (String component : components) {
            if (component.equals("src") || component.startsWith("src/")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBuildMetadata(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (BUILD_METADATA.contains(lower)) {
            return true;
        }
        return lower.startsWith(".mvn/") || lower.startsWith("gradle/");
    }
}
