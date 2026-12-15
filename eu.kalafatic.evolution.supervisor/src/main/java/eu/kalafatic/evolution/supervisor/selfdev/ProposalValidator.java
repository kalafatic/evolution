package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Supervisor-side validation of an EVO development proposal.
 *
 * <p>EVO proposes; the Supervisor decides. Any approval-looking field in the
 * proposal is ignored. The validator enforces the category-specific contract:
 * optimisation needs a measurement plan, refactoring needs a behaviour
 * preservation plan, correctness needs a regression test plan, and every
 * component path must stay inside the assigned workspace.</p>
 */
public final class ProposalValidator {

    private static final int MAX_TEXT = 4_000;
    private static final int MAX_REQUIRED_TEXT = 500;

    /** Result of validating one proposal. */
    public static final class Decision {
        private final boolean accepted;
        private final boolean manualAcceptance;
        private final boolean selfApprovalIgnored;
        private final List<String> reasons;
        private final Map<String, Object> machineAcceptance;

        Decision(boolean accepted, boolean manualAcceptance, boolean selfApprovalIgnored,
                 List<String> reasons, Map<String, Object> machineAcceptance) {
            this.accepted = accepted;
            this.manualAcceptance = manualAcceptance;
            this.selfApprovalIgnored = selfApprovalIgnored;
            this.reasons = List.copyOf(reasons);
            this.machineAcceptance = new LinkedHashMap<>(machineAcceptance);
        }

        public boolean isAccepted() { return accepted; }
        public boolean isManualAcceptance() { return manualAcceptance; }
        public boolean isSelfApprovalIgnored() { return selfApprovalIgnored; }
        public List<String> getReasons() { return reasons; }
        public Map<String, Object> getMachineAcceptance() { return machineAcceptance; }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("accepted", accepted);
            map.put("manualAcceptance", manualAcceptance);
            map.put("selfApprovalIgnored", selfApprovalIgnored);
            map.put("reasons", reasons);
            map.put("machineAcceptance", machineAcceptance);
            map.put("decisionSource", "SUPERVISOR");
            return map;
        }
    }

    public Decision validate(DevelopmentTask task, DevelopmentProposal proposal, File workspace) {
        List<String> reasons = new ArrayList<>();
        Map<String, Object> machine = new LinkedHashMap<>();
        boolean selfApprovalIgnored = false;
        boolean manual = false;

        if (task == null) {
            reasons.add("task is missing");
            return new Decision(false, true, false, reasons, machine);
        }
        if (proposal == null) {
            reasons.add("proposal is missing");
            return new Decision(false, true, false, reasons, machine);
        }

        if (proposal.getTaskId() != null && task.getId() != null
                && !proposal.getTaskId().equals(task.getId())) {
            reasons.add("proposal is for task " + proposal.getTaskId()
                    + " but the requested task is " + task.getId());
        }
        if (proposal.getFingerprint() != null && task.getFingerprint() != null
                && !proposal.getFingerprint().equals(task.getFingerprint())) {
            reasons.add("proposal fingerprint does not match the requested evidence");
        }

        require(proposal.getSolution(), "solution", reasons);
        require(proposal.getExpectedImprovement(), "expectedImprovement", reasons);
        require(proposal.getVerificationStrategy(), "verificationStrategy", reasons);
        if (proposal.getImplementationSteps() == null || proposal.getImplementationSteps().isEmpty()) {
            reasons.add("implementationSteps must not be empty");
        }
        if (proposal.getAcceptanceCriteria() == null || proposal.getAcceptanceCriteria().isEmpty()) {
            if (proposal.getMachineAcceptance() == null || proposal.getMachineAcceptance().isEmpty()) {
                reasons.add("acceptanceCriteria or machineAcceptance is required");
            }
        }

        if (proposal.getComponents() == null || proposal.getComponents().isEmpty()) {
            reasons.add("components must not be empty");
        } else {
            for (String component : proposal.getComponents()) {
                String problem = validatePath(component, workspace, "component");
                if (problem != null) {
                    reasons.add(problem);
                }
            }
        }
        if (proposal.getDependencies() != null) {
            for (String dependency : proposal.getDependencies()) {
                if (dependency != null && (dependency.equals(task.getId())
                        || dependency.equals(task.getFingerprint()))) {
                    reasons.add("a task cannot depend on itself: " + dependency);
                }
            }
        }

        DevelopmentCategory category = task.categoryOrFallback();
        if (category.requiresMeasurement()) {
            require(proposal.getMeasurementPlan(), "measurementPlan (optimisation)", reasons);
        }
        if (category.requiresBehaviourPreservation()) {
            require(proposal.getBehaviourPreservationPlan(),
                    "behaviourPreservationPlan (refactoring)", reasons);
        }
        if (category.requiresRegressionTest()) {
            require(proposal.getRegressionTestPlan(),
                    "regressionTestPlan (correctness/stabilization)", reasons);
        }

        Map<String, Object> rawMachine = proposal.getMachineAcceptance() == null
                ? Map.of() : proposal.getMachineAcceptance();
        List<String> requiredPaths = stringList(rawMachine.get("requiredPaths"));
        List<String> forbiddenPaths = stringList(rawMachine.get("forbiddenPaths"));
        List<String> requiredText = stringList(rawMachine.get("requiredText"));
        for (String path : requiredPaths) {
            String problem = validatePath(path, workspace, "requiredPaths");
            if (problem != null) {
                reasons.add(problem);
            }
        }
        for (String path : forbiddenPaths) {
            String problem = validatePath(path, workspace, "forbiddenPaths");
            if (problem != null) {
                reasons.add(problem);
            }
        }
        for (String text : requiredText) {
            if (text.length() > MAX_REQUIRED_TEXT) {
                reasons.add("requiredText entry exceeds " + MAX_REQUIRED_TEXT + " characters");
            }
        }
        if (!requiredPaths.isEmpty()) {
            machine.put("requiredPaths", requiredPaths);
        }
        if (!forbiddenPaths.isEmpty()) {
            machine.put("forbiddenPaths", forbiddenPaths);
        }
        if (!requiredText.isEmpty()) {
            machine.put("requiredText", requiredText);
        }

        boolean taskManual = task.getAcceptanceSpec() != null
                && Boolean.parseBoolean(String.valueOf(
                task.getAcceptanceSpec().getOrDefault("manualAcceptance", "false")));
        // Low-risk evidence-backed work (a TODO that must disappear, a failing test
        // that must pass) has an objective verification signal: the Supervisor
        // build/tests plus the evidence-resolution check. High-impact categories and
        // tasks without a re-observable evidence signal still require manual review.
        // A corrective task is objectively verified by the Supervisor's
        // identity-based baseline/candidate comparison (no new failures/
        // regressions and the listed regressions resolved), so it does not
        // require manual acceptance merely because the proposal omitted
        // machineAcceptance.
        boolean evidenceResolvable = TaskEvidenceVerifier.isVerifiable(task)
                || RejectionDiagnostics.isCorrection(task);
        if (taskManual || (machine.isEmpty() && !evidenceResolvable)) {
            manual = true;
        }
        if (manual) {
            machine.put("manualAcceptance", true);
            machine.put("manualReason", taskManual
                    ? String.valueOf(task.getAcceptanceSpec().getOrDefault("manualReason",
                    "manual acceptance required by the task category"))
                    : "no machine-evaluable acceptance criterion was proposed");
        }

        if (containsSelfApproval(proposal.getRaw())) {
            selfApprovalIgnored = true;
        }

        if (RejectionDiagnostics.isCorrection(task)) {
            validateCorrection(task, proposal, reasons);
        }

        boolean accepted = reasons.isEmpty();
        return new Decision(accepted, manual, selfApprovalIgnored, reasons, machine);
    }

    /**
     * A corrective proposal must address the actual rejection evidence, not an
     * unrelated task: it must reference the rejected regression test(s),
     * include a regression test plan and touch the rejected change or the
     * regression test locations.
     */
    private static void validateCorrection(DevelopmentTask task, DevelopmentProposal proposal,
                                           List<String> reasons) {
        Map<String, Object> spec = task.getAcceptanceSpec() == null
                ? Map.of() : task.getAcceptanceSpec();
        List<String> regressions = RejectionDiagnostics.stringList(
                spec.get("rejectionRegressions"));
        List<String> extraFailures = new ArrayList<>();
        extraFailures.addAll(RejectionDiagnostics.stringList(spec.get("rejectionNewFailures")));
        extraFailures.addAll(RejectionDiagnostics.stringList(spec.get("rejectionNewErrors")));
        List<String> targets = regressions.isEmpty() ? extraFailures : regressions;
        String rejectionId = String.valueOf(spec.get("rejectionIterationId"));

        String text = correctionText(proposal).toLowerCase(Locale.ROOT);
        if (text.isBlank()) {
            reasons.add("corrective proposal has no text describing the correction");
        } else if (!targets.isEmpty()) {
            boolean referenced = false;
            for (String id : targets) {
                if (referencesTest(text, id)) {
                    referenced = true;
                    break;
                }
            }
            if (!referenced) {
                reasons.add("corrective proposal does not reference any rejected failing test: "
                        + targets);
            }
        } else if (rejectionId != null && !rejectionId.isBlank()
                && !text.contains(rejectionId.toLowerCase(Locale.ROOT))) {
            List<String> changed = RejectionDiagnostics.stringList(
                    spec.get("rejectionChangedPaths"));
            boolean referenced = false;
            for (String path : changed) {
                String name = new java.io.File(path).getName().toLowerCase(Locale.ROOT);
                if (!name.isBlank() && text.contains(name)) {
                    referenced = true;
                    break;
                }
            }
            if (!referenced) {
                reasons.add("corrective proposal does not reference the rejected iteration "
                        + rejectionId + " or its changed files");
            }
        }

        if (proposal.getRegressionTestPlan() == null
                || proposal.getRegressionTestPlan().isBlank()) {
            reasons.add("corrective proposal must include a regressionTestPlan");
        }

        List<String> correctionComponents = RejectionDiagnostics.correctionComponents(task);
        List<String> proposalComponents = proposal.getComponents() == null
                ? List.of() : proposal.getComponents();
        if (!correctionComponents.isEmpty() && !proposalComponents.isEmpty()) {
            boolean related = false;
            for (String component : proposalComponents) {
                if (ComponentScope.related(component, correctionComponents)) {
                    related = true;
                    break;
                }
            }
            if (!related) {
                reasons.add("corrective proposal components do not touch the rejected change or"
                        + " regression test locations: " + proposalComponents);
            }
        }
    }

    private static String correctionText(DevelopmentProposal proposal) {
        StringBuilder sb = new StringBuilder();
        append(sb, proposal.getSolution());
        append(sb, proposal.getExpectedImprovement());
        append(sb, proposal.getVerificationStrategy());
        append(sb, proposal.getRegressionTestPlan());
        append(sb, proposal.getMeasurementPlan());
        append(sb, proposal.getBehaviourPreservationPlan());
        append(sb, join(proposal.getImplementationSteps()));
        append(sb, join(proposal.getAcceptanceCriteria()));
        append(sb, join(proposal.getComponents()));
        if (proposal.getMachineAcceptance() != null) {
            append(sb, proposal.getMachineAcceptance().toString());
        }
        return sb.toString();
    }

    private static void append(StringBuilder sb, String value) {
        if (value != null && !value.isBlank()) {
            sb.append(value).append('\n');
        }
    }

    private static String join(List<String> values) {
        return values == null ? "" : String.join("\n", values);
    }

    private static boolean referencesTest(String lowerText, String testId) {
        if (testId == null || testId.isBlank()) {
            return false;
        }
        String lowerId = testId.toLowerCase(Locale.ROOT);
        if (lowerText.contains(lowerId)) {
            return true;
        }
        String className = testId;
        String method = "";
        int hash = testId.indexOf('#');
        if (hash >= 0) {
            className = testId.substring(0, hash);
            method = testId.substring(hash + 1);
        }
        if (method.length() >= 4 && lowerText.contains(method.toLowerCase(Locale.ROOT))) {
            return true;
        }
        int dot = className.lastIndexOf('.');
        String simple = dot >= 0 ? className.substring(dot + 1) : className;
        return simple.length() >= 6
                && lowerText.contains(simple.toLowerCase(Locale.ROOT));
    }

    /** Relative-path scope comparison for corrective component overlap. */
    private static final class ComponentScope {
        static boolean related(String candidate, List<String> scopes) {
            String a = normalize(candidate);
            if (a.isEmpty()) {
                return false;
            }
            for (String scope : scopes) {
                String b = normalize(scope);
                if (b.isEmpty()) {
                    continue;
                }
                if (a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/")) {
                    return true;
                }
            }
            return false;
        }

        private static String normalize(String value) {
            if (value == null) {
                return "";
            }
            String normalized = value.trim().replace('\\', '/');
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            while (normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            return normalized;
        }
    }

    private static void require(String value, String field, List<String> reasons) {
        if (value == null || value.isBlank()) {
            reasons.add(field + " must not be empty");
        } else if (value.length() > MAX_TEXT) {
            reasons.add(field + " exceeds " + MAX_TEXT + " characters");
        }
    }

    private static List<String> stringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value == null) {
            return result;
        }
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item).trim());
                }
            }
        } else if (!String.valueOf(value).isBlank()) {
            result.add(String.valueOf(value).trim());
        }
        return result;
    }

    static String validatePath(String value, File workspace, String field) {
        if (value == null || value.isBlank()) {
            return field + " contains an empty path";
        }
        String normalized = value.trim().replace('\\', '/');
        if (normalized.startsWith("/") || normalized.startsWith("~")
                || normalized.matches("^[A-Za-z]:.*")) {
            return field + " must be relative to the assigned workspace: " + value;
        }
        if (normalized.contains("..")) {
            return field + " must not escape the assigned workspace: " + value;
        }
        if (normalized.equals(".git") || normalized.startsWith(".git/")) {
            return field + " must not target Git metadata: " + value;
        }
        if (workspace != null) {
            try {
                Path root = workspace.getCanonicalFile().toPath();
                Path target = root.resolve(normalized).normalize();
                if (!target.startsWith(root)) {
                    return field + " escapes the assigned workspace: " + value;
                }
            } catch (IOException e) {
                return field + " could not be validated: " + value;
            }
        }
        return null;
    }

    private static boolean containsSelfApproval(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String lower = raw.toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ");
        return lower.contains("\"approved\":true") || lower.contains("\"approved\": true")
                || lower.contains("\"accepted\":true") || lower.contains("\"accepted\": true")
                || lower.contains("\"selfapproved\":true")
                || lower.contains("\"self_approved\":true")
                || lower.contains("\"decision\":\"approved\"")
                || lower.contains("\"decision\": \"approved\"");
    }
}
