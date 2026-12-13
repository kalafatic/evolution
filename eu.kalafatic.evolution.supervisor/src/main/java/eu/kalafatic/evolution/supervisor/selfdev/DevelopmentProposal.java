package eu.kalafatic.evolution.supervisor.selfdev;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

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
     */
    public static DevelopmentProposal parse(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("EVO proposal is empty");
        }
        String json = extractObject(text);
        try {
            DevelopmentProposal proposal = MAPPER.readValue(json, DevelopmentProposal.class);
            proposal.raw = text;
            return proposal;
        } catch (Exception e) {
            throw new IllegalArgumentException("EVO proposal is not valid JSON: " + e.getMessage(), e);
        }
    }

    private static String extractObject(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("EVO proposal contains no JSON object");
        }
        return text.substring(start, end + 1);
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
