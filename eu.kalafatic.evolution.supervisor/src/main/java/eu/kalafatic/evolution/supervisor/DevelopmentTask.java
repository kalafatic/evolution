package eu.kalafatic.evolution.supervisor;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import eu.kalafatic.evolution.supervisor.selfdev.DevelopmentCategory;
import eu.kalafatic.evolution.supervisor.selfdev.DevelopmentProposal;

/**
 * One Supervisor development task.
 *
 * <p>The legacy in-memory queue uses the original fields ({@code id},
 * {@code objective}, {@code scope}, {@code acceptanceCriteria}, {@code status},
 * {@code attempts}, {@code parentTaskId}, {@code failureReason},
 * {@code metadata}). The persistent evidence-driven backlog adds the evidence,
 * prioritisation, relationship and planning fields. One model is shared on
 * purpose: the platform must not grow a second, competing task model.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DevelopmentTask {
    // --- legacy queue fields ---
    private String id;
    private String objective;
    private List<String> scope = new ArrayList<>();
    private List<String> acceptanceCriteria = new ArrayList<>();
    private TaskStatus status = TaskStatus.CREATED;
    private int attempts = 0;
    private String parentTaskId;
    private String failureReason;
    private Map<String, Object> metadata = new HashMap<>();

    // --- evidence-driven backlog fields ---
    private String description;
    private DevelopmentCategory category;
    private List<String> evidenceIds = new ArrayList<>();
    private List<String> components = new ArrayList<>();
    private String severity;
    private double priority;
    private String benefit;
    private List<String> dependencies = new ArrayList<>();
    private List<String> risks = new ArrayList<>();
    private String verificationStrategy;
    private String fingerprint;
    private String evidenceSignature;
    private String createdAt;
    private String updatedAt;
    private int failureCount;
    private int planningAttempts;
    private String lastAttemptOutcome;
    private String lastAttemptIterationId;
    private String lastAttemptEvidenceHash;
    private String blockedReason;
    private String source;
    private List<String> supersedes = new ArrayList<>();
    private List<String> related = new ArrayList<>();
    private String duplicateOf;
    private Map<String, Object> acceptanceSpec = new HashMap<>();
    private DevelopmentProposal proposal;

    public DevelopmentTask() {}

    public DevelopmentTask(String id, String objective) {
        this.id = id;
        this.objective = objective;
        this.description = objective;
        this.createdAt = Instant.now().toString();
        this.updatedAt = this.createdAt;
    }

    // ------------------------------------------------------------------
    // Legacy accessors
    // ------------------------------------------------------------------

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getObjective() { return objective; }
    public void setObjective(String objective) { this.objective = objective; }

    public List<String> getScope() { return scope; }
    public void setScope(List<String> scope) { this.scope = scope == null ? new ArrayList<>() : scope; }

    public List<String> getAcceptanceCriteria() { return acceptanceCriteria; }
    public void setAcceptanceCriteria(List<String> acceptanceCriteria) {
        this.acceptanceCriteria = acceptanceCriteria == null ? new ArrayList<>() : acceptanceCriteria;
    }

    public TaskStatus getStatus() { return status; }
    public void setStatus(TaskStatus status) { this.status = status; }

    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }

    public String getParentTaskId() { return parentTaskId; }
    public void setParentTaskId(String parentTaskId) { this.parentTaskId = parentTaskId; }

    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }

    public Map<String, Object> getMetadata() { return metadata; }
    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata == null ? new HashMap<>() : metadata;
    }

    // ------------------------------------------------------------------
    // Evidence-driven backlog accessors
    // ------------------------------------------------------------------

    /** Human-readable task description; falls back to the legacy objective. */
    public String getDescription() {
        return description == null || description.isBlank() ? objective : description;
    }

    public void setDescription(String description) { this.description = description; }

    public DevelopmentCategory getCategory() { return category; }
    public void setCategory(DevelopmentCategory category) { this.category = category; }

    @JsonIgnore
    public DevelopmentCategory categoryOrFallback() {
        return category == null ? DevelopmentCategory.IMPROVEMENT : category;
    }

    public List<String> getEvidenceIds() { return evidenceIds; }
    public void setEvidenceIds(List<String> evidenceIds) {
        this.evidenceIds = evidenceIds == null ? new ArrayList<>() : evidenceIds;
    }

    public List<String> getComponents() { return components; }
    public void setComponents(List<String> components) {
        this.components = components == null ? new ArrayList<>() : components;
    }

    public String getSeverity() { return severity; }
    public void setSeverity(String severity) { this.severity = severity; }

    public double getPriority() { return priority; }
    public void setPriority(double priority) { this.priority = priority; }

    public String getBenefit() { return benefit; }
    public void setBenefit(String benefit) { this.benefit = benefit; }

    public List<String> getDependencies() { return dependencies; }
    public void setDependencies(List<String> dependencies) {
        this.dependencies = dependencies == null ? new ArrayList<>() : dependencies;
    }

    public List<String> getRisks() { return risks; }
    public void setRisks(List<String> risks) {
        this.risks = risks == null ? new ArrayList<>() : risks;
    }

    public String getVerificationStrategy() { return verificationStrategy; }
    public void setVerificationStrategy(String verificationStrategy) {
        this.verificationStrategy = verificationStrategy;
    }

    public String getFingerprint() { return fingerprint; }
    public void setFingerprint(String fingerprint) { this.fingerprint = fingerprint; }

    public String getEvidenceSignature() { return evidenceSignature; }
    public void setEvidenceSignature(String evidenceSignature) {
        this.evidenceSignature = evidenceSignature;
    }

    public String getCreatedAt() { return createdAt; }
    public void setCreatedAt(String createdAt) { this.createdAt = createdAt; }

    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }

    public int getFailureCount() { return failureCount; }
    public void setFailureCount(int failureCount) { this.failureCount = failureCount; }

    public int getPlanningAttempts() { return planningAttempts; }
    public void setPlanningAttempts(int planningAttempts) { this.planningAttempts = planningAttempts; }

    public String getLastAttemptOutcome() { return lastAttemptOutcome; }
    public void setLastAttemptOutcome(String lastAttemptOutcome) {
        this.lastAttemptOutcome = lastAttemptOutcome;
    }

    public String getLastAttemptIterationId() { return lastAttemptIterationId; }
    public void setLastAttemptIterationId(String lastAttemptIterationId) {
        this.lastAttemptIterationId = lastAttemptIterationId;
    }

    public String getLastAttemptEvidenceHash() { return lastAttemptEvidenceHash; }
    public void setLastAttemptEvidenceHash(String lastAttemptEvidenceHash) {
        this.lastAttemptEvidenceHash = lastAttemptEvidenceHash;
    }

    public String getBlockedReason() { return blockedReason; }
    public void setBlockedReason(String blockedReason) { this.blockedReason = blockedReason; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public List<String> getSupersedes() { return supersedes; }
    public void setSupersedes(List<String> supersedes) {
        this.supersedes = supersedes == null ? new ArrayList<>() : supersedes;
    }

    public List<String> getRelated() { return related; }
    public void setRelated(List<String> related) {
        this.related = related == null ? new ArrayList<>() : related;
    }

    public String getDuplicateOf() { return duplicateOf; }
    public void setDuplicateOf(String duplicateOf) { this.duplicateOf = duplicateOf; }

    public Map<String, Object> getAcceptanceSpec() { return acceptanceSpec; }
    public void setAcceptanceSpec(Map<String, Object> acceptanceSpec) {
        this.acceptanceSpec = acceptanceSpec == null ? new HashMap<>() : acceptanceSpec;
    }

    public DevelopmentProposal getProposal() { return proposal; }
    public void setProposal(DevelopmentProposal proposal) { this.proposal = proposal; }

    // ------------------------------------------------------------------
    // Derived helpers
    // ------------------------------------------------------------------

    @JsonIgnore
    public boolean isOpen() {
        return status != null && switch (status) {
            case PROPOSED, APPROVED, SELECTED, IN_PROGRESS, BLOCKED, DEFERRED, READY, CREATED -> true;
            default -> false;
        };
    }

    @JsonIgnore
    public boolean isTerminal() {
        return status == TaskStatus.COMPLETED || status == TaskStatus.CANCELLED
                || status == TaskStatus.SUPERSEDED || status == TaskStatus.DUPLICATE;
    }

    @JsonIgnore
    public String effectiveEvidenceHash() {
        if (evidenceSignature != null && !evidenceSignature.isBlank()) {
            return evidenceSignature;
        }
        if (lastAttemptEvidenceHash != null && !lastAttemptEvidenceHash.isBlank()) {
            return lastAttemptEvidenceHash;
        }
        return fingerprint == null ? "" : fingerprint;
    }

    @JsonIgnore
    public String effectiveDescription() {
        String value = getDescription();
        return value == null || value.isBlank() ? "(no description)" : value;
    }

    public void touch() {
        this.updatedAt = Instant.now().toString();
        if (this.createdAt == null) {
            this.createdAt = this.updatedAt;
        }
    }
}
