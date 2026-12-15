package eu.kalafatic.evolution.supervisor.selfdev;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Structured development proposal produced by EVO for one backlog task.
 *
 * <p>EVO analyses the evidence and proposes a solution. It does not approve its
 * own work: any approval-looking field is ignored and the Supervisor's
 * {@link ProposalValidator} makes the decision.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class DevelopmentProposal {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private String taskId;
    private String fingerprint;
    private String solution;
    private List<String> components = new ArrayList<>();
    private List<String> risks = new ArrayList<>();
    private List<String> dependencies = new ArrayList<>();
    private List<String> implementationSteps = new ArrayList<>();
    private List<String> acceptanceCriteria = new ArrayList<>();
    private Map<String, Object> machineAcceptance = new LinkedHashMap<>();
    private String expectedImprovement;
    private String verificationStrategy;
    private String measurementPlan;
    private String behaviourPreservationPlan;
    private String regressionTestPlan;
    private List<AdditionalProblem> additionalProblems = new ArrayList<>();
    private String raw;

    public DevelopmentProposal() {
    }

    // ------------------------------------------------------------------
    // Parse
    // ------------------------------------------------------------------

    /**
     * Extracts and parses the first JSON object from a TEIP result summary.
     * Fenced output is tolerated; free text is not silently interpreted.
     *
     * <p>Model output is normalized before binding: a field requested as a
     * string may arrive as an array of lines, and a field requested as an array
     * may arrive as a single string. These are schema-equivalent, not errors.</p>
     */
    public static DevelopmentProposal parse(String text) {
        try {
            return parseDetailed(text);
        } catch (PlanningFailureException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * Robust structured parse with classified failures. Accepts a JSON object,
     * an array containing a proposal object, markdown code fences and surrounding
     * explanatory prose. Malformed or shape-incompatible output is never accepted.
     */
    public static DevelopmentProposal parseDetailed(String text) throws PlanningFailureException {
        if (text == null || text.isBlank()) {
            throw new PlanningFailureException(PlanningFailureException.Category.EMPTY_RESPONSE,
                    "EVO proposal is empty: the model returned no content", null, null, text, true);
        }
        boolean sawJsonStart = text.indexOf('{') >= 0 || text.indexOf('[') >= 0;
        Exception lastError = null;
        boolean sawUnsupportedShape = false;
        for (String candidate : jsonCandidates(text)) {
            String trimmed = candidate.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                JsonNode node = MAPPER.readTree(trimmed);
                JsonNode selected = selectProposalNode(node);
                if (!(selected instanceof ObjectNode object)) {
                    sawUnsupportedShape = true;
                    lastError = new IllegalArgumentException(
                            "JSON value contains no proposal object");
                    continue;
                }
                normalize(object);
                DevelopmentProposal proposal = MAPPER.treeToValue(object, DevelopmentProposal.class);
                proposal.raw = text;
                return proposal;
            } catch (Exception e) {
                lastError = e;
            }
        }
        PlanningFailureException.Category category;
        if (!sawJsonStart) {
            category = PlanningFailureException.Category.NO_JSON;
        } else if (sawUnsupportedShape || lastError == null) {
            category = PlanningFailureException.Category.UNSUPPORTED_SHAPE;
        } else {
            category = PlanningFailureException.Category.MALFORMED_JSON;
        }
        String detail = lastError == null ? "" : ": " + lastError.getMessage();
        String snippet = text.length() > 600 ? text.substring(0, 600) + "..." : text;
        throw new PlanningFailureException(category,
                "EVO proposal " + (category == PlanningFailureException.Category.NO_JSON
                        ? "contains no JSON object or array"
                        : category == PlanningFailureException.Category.UNSUPPORTED_SHAPE
                        ? "JSON has an unsupported proposal shape"
                        : "is not valid JSON") + detail
                        + " (response excerpt: " + snippet.replace('\n', ' ') + ")",
                lastError, null, text, true);
    }

    private static JsonNode selectProposalNode(JsonNode node) {
        if (node instanceof ObjectNode) {
            return node;
        }
        if (node instanceof ArrayNode array) {
            JsonNode firstObject = null;
            for (JsonNode element : array) {
                if (!(element instanceof ObjectNode object)) {
                    continue;
                }
                if (firstObject == null) {
                    firstObject = object;
                }
                if ((object.hasNonNull("solution") && !object.path("solution").asText().isBlank())
                        || object.hasNonNull("taskId")) {
                    return object;
                }
            }
            return firstObject;
        }
        return null;
    }

    /** Ordered unique JSON candidates from prose, code fences, arrays and objects. */
    private static List<String> jsonCandidates(String text) {
        Set<String> candidates = new LinkedHashSet<>();
        String trimmed = text.trim();
        candidates.add(trimmed);
        // Markdown fenced blocks (```json ... ``` or ``` ... ```)
        int index = 0;
        while (true) {
            int open = text.indexOf("```", index);
            if (open < 0) {
                break;
            }
            int close = text.indexOf("```", open + 3);
            if (close < 0) {
                break;
            }
            String block = text.substring(open + 3, close).trim();
            if (block.startsWith("json") || block.startsWith("JSON")) {
                block = block.substring(4).trim();
            }
            if (!block.isEmpty()) {
                candidates.add(block);
            }
            index = close + 3;
        }
        // First-to-last brace/bracket spans.
        int firstBrace = text.indexOf('{');
        int lastBrace = text.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            candidates.add(text.substring(firstBrace, lastBrace + 1));
        }
        int firstBracket = text.indexOf('[');
        int lastBracket = text.lastIndexOf(']');
        if (firstBracket >= 0 && lastBracket > firstBracket) {
            candidates.add(text.substring(firstBracket, lastBracket + 1));
        }
        // Balanced JSON values (objects/arrays) respecting strings and escapes.
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c != '{' && c != '[') {
                i++;
                continue;
            }
            int end = balancedEnd(text, i);
            if (end > i) {
                candidates.add(text.substring(i, end + 1));
                i = end + 1;
            } else {
                i++;
            }
        }
        return new ArrayList<>(candidates);
    }

    private static int balancedEnd(String text, int start) {
        char open = text.charAt(start);
        char close = open == '{' ? '}' : ']';
        int depth = 0;
        boolean inString = false;
        boolean escape = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escape) {
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static void normalize(com.fasterxml.jackson.databind.node.ObjectNode object) {
        for (String field : List.of("taskId", "fingerprint", "solution", "expectedImprovement",
                "verificationStrategy", "measurementPlan", "behaviourPreservationPlan",
                "regressionTestPlan")) {
            com.fasterxml.jackson.databind.JsonNode value = object.get(field);
            if (value != null && value.isArray()) {
                StringBuilder sb = new StringBuilder();
                for (com.fasterxml.jackson.databind.JsonNode item : value) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(item.isValueNode() ? item.asText() : item.toString());
                }
                object.put(field, sb.toString());
            } else if (value != null && !value.isValueNode() && !value.isNull()) {
                object.put(field, value.toString());
            }
        }
        for (String field : List.of("components", "risks", "dependencies",
                "implementationSteps", "acceptanceCriteria")) {
            com.fasterxml.jackson.databind.JsonNode value = object.get(field);
            if (value != null && value.isTextual()) {
                com.fasterxml.jackson.databind.node.ArrayNode array = MAPPER.createArrayNode();
                array.add(value.asText());
                object.set(field, array);
            }
        }
    }


    // ------------------------------------------------------------------
    // Accessors
    // ------------------------------------------------------------------

    public String getTaskId() { return taskId; }
    public void setTaskId(String taskId) { this.taskId = taskId; }

    public String getFingerprint() { return fingerprint; }
    public void setFingerprint(String fingerprint) { this.fingerprint = fingerprint; }

    public String getSolution() { return solution; }
    public void setSolution(String solution) { this.solution = solution; }

    public List<String> getComponents() { return components; }
    public void setComponents(List<String> components) {
        this.components = components == null ? new ArrayList<>() : components;
    }

    public List<String> getRisks() { return risks; }
    public void setRisks(List<String> risks) {
        this.risks = risks == null ? new ArrayList<>() : risks;
    }

    public List<String> getDependencies() { return dependencies; }
    public void setDependencies(List<String> dependencies) {
        this.dependencies = dependencies == null ? new ArrayList<>() : dependencies;
    }

    public List<String> getImplementationSteps() { return implementationSteps; }
    public void setImplementationSteps(List<String> implementationSteps) {
        this.implementationSteps = implementationSteps == null ? new ArrayList<>() : implementationSteps;
    }

    public List<String> getAcceptanceCriteria() { return acceptanceCriteria; }
    public void setAcceptanceCriteria(List<String> acceptanceCriteria) {
        this.acceptanceCriteria = acceptanceCriteria == null ? new ArrayList<>() : acceptanceCriteria;
    }

    public Map<String, Object> getMachineAcceptance() { return machineAcceptance; }
    public void setMachineAcceptance(Map<String, Object> machineAcceptance) {
        this.machineAcceptance = machineAcceptance == null ? new LinkedHashMap<>() : machineAcceptance;
    }

    public String getExpectedImprovement() { return expectedImprovement; }
    public void setExpectedImprovement(String expectedImprovement) {
        this.expectedImprovement = expectedImprovement;
    }

    public String getVerificationStrategy() { return verificationStrategy; }
    public void setVerificationStrategy(String verificationStrategy) {
        this.verificationStrategy = verificationStrategy;
    }

    public String getMeasurementPlan() { return measurementPlan; }
    public void setMeasurementPlan(String measurementPlan) { this.measurementPlan = measurementPlan; }

    public String getBehaviourPreservationPlan() { return behaviourPreservationPlan; }
    public void setBehaviourPreservationPlan(String behaviourPreservationPlan) {
        this.behaviourPreservationPlan = behaviourPreservationPlan;
    }

    public String getRegressionTestPlan() { return regressionTestPlan; }
    public void setRegressionTestPlan(String regressionTestPlan) {
        this.regressionTestPlan = regressionTestPlan;
    }

    public List<AdditionalProblem> getAdditionalProblems() { return additionalProblems; }
    public void setAdditionalProblems(List<AdditionalProblem> additionalProblems) {
        this.additionalProblems = additionalProblems == null ? new ArrayList<>() : additionalProblems;
    }

    public String getRaw() { return raw; }

    public void setRaw(String raw) { this.raw = raw; }

    // ------------------------------------------------------------------
    // Additional problem reported by EVO while planning
    // ------------------------------------------------------------------

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class AdditionalProblem {
        private String description;
        private String category;
        private String severity;
        private List<String> components = new ArrayList<>();
        private String evidenceSummary;

        public AdditionalProblem() {
        }

        public AdditionalProblem(String description, DevelopmentCategory category, String severity,
                                 List<String> components, String evidenceSummary) {
            this.description = description;
            this.category = category == null ? null : category.name();
            this.severity = severity;
            this.components = components == null ? new ArrayList<>() : new ArrayList<>(components);
            this.evidenceSummary = evidenceSummary;
        }

        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }

        public String getCategory() { return category; }
        public void setCategory(String category) { this.category = category; }

        public String getSeverity() { return severity; }
        public void setSeverity(String severity) { this.severity = severity; }

        public List<String> getComponents() { return components; }
        public void setComponents(List<String> components) {
            this.components = components == null ? new ArrayList<>() : components;
        }

        public String getEvidenceSummary() { return evidenceSummary; }
        public void setEvidenceSummary(String evidenceSummary) {
            this.evidenceSummary = evidenceSummary;
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        public DevelopmentCategory categoryEnum() {
            if (category == null || category.isBlank()) {
                return DevelopmentCategory.CORRECTNESS;
            }
            try {
                return DevelopmentCategory.valueOf(category.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return DevelopmentCategory.CORRECTNESS;
            }
        }
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskId", taskId);
        map.put("fingerprint", fingerprint);
        map.put("solution", solution);
        map.put("components", components);
        map.put("risks", risks);
        map.put("dependencies", dependencies);
        map.put("implementationSteps", implementationSteps);
        map.put("acceptanceCriteria", acceptanceCriteria);
        map.put("machineAcceptance", machineAcceptance);
        map.put("expectedImprovement", expectedImprovement);
        map.put("verificationStrategy", verificationStrategy);
        map.put("measurementPlan", measurementPlan);
        map.put("behaviourPreservationPlan", behaviourPreservationPlan);
        map.put("regressionTestPlan", regressionTestPlan);
        List<Map<String, Object>> problems = new ArrayList<>();
        for (AdditionalProblem problem : additionalProblems) {
            Map<String, Object> problemMap = new LinkedHashMap<>();
            problemMap.put("description", problem.getDescription());
            problemMap.put("category", problem.getCategory());
            problemMap.put("severity", problem.getSeverity());
            problemMap.put("components", problem.getComponents());
            problemMap.put("evidenceSummary", problem.getEvidenceSummary());
            problems.add(problemMap);
        }
        map.put("additionalProblems", problems);
        return map;
    }
}
