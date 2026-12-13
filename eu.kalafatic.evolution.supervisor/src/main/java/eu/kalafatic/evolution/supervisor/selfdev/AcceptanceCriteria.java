package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Task-specific acceptance contract.
 *
 * <p>Only machine-evaluable criteria are automated: required/forbidden changed
 * paths and required text in the reviewed diff. When a task declares acceptance
 * criteria that cannot be evaluated automatically, the iteration is not
 * committed; the session enters {@code AWAITING_USER_DECISION} and the user must
 * explicitly accept or reject it. The Supervisor never pretends that semantic
 * correctness was verified.</p>
 */
public final class AcceptanceCriteria {

    private final List<String> requiredPaths = new ArrayList<>();
    private final List<String> forbiddenPaths = new ArrayList<>();
    private final List<String> requiredText = new ArrayList<>();
    private boolean manualAcceptance;
    private String manualReason;

    public static AcceptanceCriteria fromMap(Map<String, Object> map) {
        AcceptanceCriteria criteria = new AcceptanceCriteria();
        if (map == null) {
            return criteria;
        }
        addAll(criteria.requiredPaths, map.get("requiredPaths"));
        addAll(criteria.forbiddenPaths, map.get("forbiddenPaths"));
        addAll(criteria.requiredText, map.get("requiredText"));
        Object manual = map.get("manualAcceptance");
        if (manual instanceof Boolean flag) {
            criteria.manualAcceptance = flag;
        } else if (manual != null) {
            criteria.manualAcceptance = Boolean.parseBoolean(String.valueOf(manual));
        }
        Object reason = map.get("manualReason");
        criteria.manualReason = reason == null ? null : String.valueOf(reason);
        Object freeText = map.get("acceptanceCriteria");
        if (freeText != null && !String.valueOf(freeText).isBlank()) {
            // Free-text acceptance criteria cannot be evaluated automatically.
            criteria.manualAcceptance = true;
            if (criteria.manualReason == null) {
                criteria.manualReason = String.valueOf(freeText);
            }
        }
        return criteria;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("requiredPaths", requiredPaths);
        map.put("forbiddenPaths", forbiddenPaths);
        map.put("requiredText", requiredText);
        map.put("manualAcceptance", manualAcceptance);
        map.put("manualReason", manualReason);
        return map;
    }

    private static void addAll(List<String> target, Object value) {
        if (value == null) {
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    target.add(String.valueOf(item).trim());
                }
            }
        } else if (!String.valueOf(value).isBlank()) {
            target.add(String.valueOf(value).trim());
        }
    }

    public boolean isManualAcceptance() {
        return manualAcceptance;
    }

    public String getManualReason() {
        return manualReason;
    }

    public boolean hasMachineCriteria() {
        return !requiredPaths.isEmpty() || !forbiddenPaths.isEmpty() || !requiredText.isEmpty();
    }

    /** Result of evaluating the machine-evaluable criteria. */
    public static final class Evaluation {
        private final boolean passed;
        private final boolean manualRequired;
        private final List<String> reasons;

        Evaluation(boolean passed, boolean manualRequired, List<String> reasons) {
            this.passed = passed;
            this.manualRequired = manualRequired;
            this.reasons = List.copyOf(reasons);
        }

        public boolean isPassed() {
            return passed;
        }

        public boolean isManualRequired() {
            return manualRequired;
        }

        public List<String> getReasons() {
            return reasons;
        }
    }

    public Evaluation evaluate(File workspace, List<String> changedPaths, String reviewedDiff) {
        List<String> reasons = new ArrayList<>();
        List<String> changed = changedPaths == null ? List.of() : changedPaths;

        for (String required : requiredPaths) {
            if (!matches(changed, required)) {
                reasons.add("required path was not changed: " + required);
            }
        }
        for (String forbidden : forbiddenPaths) {
            if (matches(changed, forbidden)) {
                reasons.add("forbidden path was modified: " + forbidden);
            }
        }
        String diff = reviewedDiff == null ? "" : reviewedDiff;
        for (String text : requiredText) {
            if (!diff.contains(text)) {
                reasons.add("required text was not found in the reviewed diff: " + text);
            }
        }
        boolean manual = manualAcceptance;
        if (manual && reasons.isEmpty()) {
            reasons.add("manual acceptance required"
                    + (manualReason == null || manualReason.isBlank() ? "" : ": " + manualReason));
        }
        return new Evaluation(!manual && reasons.isEmpty(), manual, reasons);
    }

    private static boolean matches(List<String> changedPaths, String expected) {
        String normalized = expected.replace('\\', '/');
        for (String path : changedPaths) {
            if (path == null) {
                continue;
            }
            String candidate = path.replace('\\', '/');
            if (candidate.equals(normalized) || candidate.startsWith(normalized + "/")) {
                return true;
            }
        }
        return false;
    }
}
