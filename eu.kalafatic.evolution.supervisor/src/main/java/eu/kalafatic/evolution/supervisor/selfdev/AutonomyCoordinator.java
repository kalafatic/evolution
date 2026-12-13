package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;
import eu.kalafatic.evolution.supervisor.TaskStatus;

/**
 * Evidence-driven autonomous discovery, planning and task selection.
 *
 * <p>Cycle: observe project evidence read-only → map it to backlog candidates →
 * ask EVO (via TEIP) for a proposal → validate the proposal as the Supervisor →
 * select the highest-priority eligible approved task. If nothing is eligible,
 * the coordinator returns {@code null} and records an explicit waiting reason;
 * it never invents work.</p>
 */
public final class AutonomyCoordinator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SelfDevSession session;
    private final EventJournal journal;
    private final EvoPlanner planner;
    private final EvidenceCollector collector = new EvidenceCollector();
    private final EvidenceTaskMapper mapper = new EvidenceTaskMapper();
    private final ProposalValidator validator = new ProposalValidator();
    private final TaskEvidenceVerifier evidenceVerifier = new TaskEvidenceVerifier();
    private final TaskBacklog backlog;
    private final AutonomyStrategy strategy;
    private final Object lock = new Object();

    private volatile EvidenceReport lastReport;
    private volatile Map<String, Object> lastProposal;
    private volatile String waitingReason;

    public AutonomyCoordinator(SelfDevSession session, EventJournal journal, EvoPlanner planner) {
        this.session = session;
        this.journal = journal;
        this.planner = planner;
        File sessionDir = session.getSessionDir();
        this.backlog = TaskBacklog.load(sessionDir);
        this.strategy = AutonomyStrategy.load(sessionDir);
    }

    // ------------------------------------------------------------------
    // Strategy
    // ------------------------------------------------------------------

    public boolean isEnabled() {
        return strategy.isEnabled();
    }

    public AutonomyStrategy strategy() {
        return strategy;
    }

    public Map<String, Object> updateStrategy(Map<String, Object> patch) {
        synchronized (lock) {
            strategy.update(patch);
            strategy.saveQuietly(session.getSessionDir());
            journal.append(SessionEventType.STRATEGY_UPDATED, "INFO",
                    "Autonomous development strategy updated", null, null, null,
                    EventJournal.details("strategy", strategy.toMap()));
            return strategy.toMap();
        }
    }

    // ------------------------------------------------------------------
    // Cycle
    // ------------------------------------------------------------------

    /**
     * Runs one full cycle and returns the next eligible task, or {@code null}
     * with an explicit waiting reason.
     */
    public DevelopmentTask cycle(File workspace) {
        synchronized (lock) {
            if (!strategy.isEnabled()) {
                return null;
            }
            EvidenceReport report = discoverLocked(workspace);
            if (report == null) {
                waitingReason = "No persistent workspace is available for evidence observation";
                return null;
            }
            if (strategy.isAutoPlan()) {
                planPendingLocked(workspace);
            }
            DevelopmentTask selected = selectNextLocked();
            if (selected == null) {
                waitingReason = buildWaitingReason();
                journal.append(SessionEventType.NO_ELIGIBLE_TASKS, "INFO", waitingReason,
                        null, null, null, EventJournal.details("backlog", backlog.countsByStatus(),
                                "evidence", report.summary()));
            }
            return selected;
        }
    }

    /** Runs discovery and planning without selecting a task. */
    public Map<String, Object> discoverAndPlan(File workspace) {
        synchronized (lock) {
            EvidenceReport report = discoverLocked(workspace);
            int approved = strategy.isAutoPlan() ? planPendingLocked(workspace) : 0;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("discovery", report == null ? null : report.summary());
            result.put("approvedThisCycle", approved);
            result.put("strategy", strategy.toMap());
            result.put("backlog", backlog.countsByStatus());
            result.put("waitingReason", waitingReason);
            return result;
        }
    }

    // ------------------------------------------------------------------
    // Discovery
    // ------------------------------------------------------------------

    public EvidenceReport discover(File workspace) {
        synchronized (lock) {
            return discoverLocked(workspace);
        }
    }

    private EvidenceReport discoverLocked(File workspace) {
        if (workspace == null || !workspace.isDirectory()) {
            journal.append(SessionEventType.DISCOVERY_FAILED, "WARNING",
                    "Evidence discovery skipped: no persistent workspace", null, null, null, null);
            return null;
        }
        journal.append(SessionEventType.DISCOVERY_STARTED, "INFO",
                "Read-only evidence discovery started", null, null, null, null);
        EvidenceReport report = collector.collect(workspace, session.getSessionDir(),
                session.getSourceHeadAtStart());
        writeObservation(report);
        List<DevelopmentTask> candidates = mapper.map(report, strategy);
        List<TaskBacklog.MergeResult> merges = backlog.mergeAll(candidates);

        Set<String> observed = new LinkedHashSet<>(report.byFingerprint().keySet());
        List<DevelopmentTask> changed = backlog.applyObservation(observed);
        backlog.saveQuietly();

        int created = 0;
        int merged = 0;
        int reopened = 0;
        int suppressed = 0;
        for (TaskBacklog.MergeResult merge : merges) {
            switch (merge.outcome()) {
                case CREATED -> {
                    created++;
                    journal.append(SessionEventType.TASK_PROPOSED, "INFO",
                            "Backlog task proposed from evidence: "
                                    + merge.task().effectiveDescription(),
                            null, null, merge.task().getId(), EventJournal.details(
                                    "taskId", merge.task().getId(),
                                    "category", merge.task().categoryOrFallback().name(),
                                    "fingerprint", merge.task().getFingerprint(),
                                    "priority", merge.task().getPriority()));
                }
                case MERGED -> merged++;
                case REOPENED -> {
                    reopened++;
                    journal.append(SessionEventType.TASK_PROPOSED, "INFO",
                            "Backlog task reopened with new evidence: "
                                    + merge.task().effectiveDescription(),
                            null, null, merge.task().getId(),
                            EventJournal.details("taskId", merge.task().getId()));
                }
                case SUPPRESSED_COMPLETED, SUPPRESSED_REJECTED -> suppressed++;
            }
        }
        lastReport = report;
        journal.append(SessionEventType.EVIDENCE_COLLECTED, "INFO",
                "Evidence collected: " + report.getItems().size() + " item(s)",
                null, null, null, EventJournal.details("countsByType", report.getCountsByType(),
                        "missingSources", report.getMissingSources(),
                        "truncated", report.isTruncated(),
                        "scannedFiles", report.getScannedFiles()));
        journal.append(SessionEventType.DISCOVERY_COMPLETED, "INFO",
                "Evidence discovery completed", null, null, null,
                EventJournal.details("created", created, "merged", merged,
                        "reopened", reopened, "suppressed", suppressed,
                        "observationChanged", changed.size(),
                        "backlog", backlog.countsByStatus()));
        return report;
    }

    // ------------------------------------------------------------------
    // Planning
    // ------------------------------------------------------------------

    public int planPending(File workspace) {
        synchronized (lock) {
            return planPendingLocked(workspace);
        }
    }

    private int planPendingLocked(File workspace) {
        List<DevelopmentTask> targets = planningTargets();
        int approved = 0;
        for (DevelopmentTask task : targets) {
            if (Boolean.TRUE.equals(planOne(workspace, task).get("approved"))) {
                approved++;
            }
        }
        return approved;
    }

    /** Plans one task explicitly (manual PLAN command). */
    public Map<String, Object> planTask(File workspace, String taskId) {
        synchronized (lock) {
            DevelopmentTask task = backlog.find(taskId);
            if (task == null) {
                return Map.of("status", "REJECTED", "message", "Unknown backlog task: " + taskId);
            }
            return planOne(workspace, task);
        }
    }

    private List<DevelopmentTask> planningTargets() {
        List<DevelopmentTask> targets = new ArrayList<>();
        for (DevelopmentTask task : backlog.tasks()) {
            if (planningPending(task)) {
                targets.add(task);
            }
        }
        targets.sort(TaskPrioritizer.ORDER);
        int limit = strategy.getMaxPlanningAttemptsPerCycle();
        return targets.size() > limit ? new ArrayList<>(targets.subList(0, limit)) : targets;
    }

    private boolean planningPending(DevelopmentTask task) {
        if (task.getPlanningAttempts() >= strategy.getMaxPlanningAttempts()) {
            return false;
        }
        if (task.getStatus() == TaskStatus.PROPOSED) {
            return true;
        }
        return task.getStatus() == TaskStatus.BLOCKED && task.getProposal() == null;
    }

    private Map<String, Object> planOne(File workspace, DevelopmentTask task) {
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("taskId", task.getId());
        outcome.put("attempt", task.getPlanningAttempts() + 1);
        task.setPlanningAttempts(task.getPlanningAttempts() + 1);
        task.touch();
        backlog.saveQuietly();
        journal.append(SessionEventType.PROPOSAL_REQUESTED, "INFO",
                "EVO proposal requested for " + task.effectiveDescription(),
                null, null, task.getId(), EventJournal.details("taskId", task.getId(),
                        "category", task.categoryOrFallback().name(),
                        "attempt", task.getPlanningAttempts()));

        if (planner == null) {
            task.setStatus(TaskStatus.BLOCKED);
            task.setBlockedReason("no TEIP planner is configured");
            task.touch();
            backlog.saveQuietly();
            journal.append(SessionEventType.PLANNING_FAILED, "WARNING",
                    "No TEIP planner is configured; no proposal was invented",
                    null, null, task.getId(), EventJournal.details("taskId", task.getId()));
            outcome.put("approved", false);
            outcome.put("reasons", List.of("no TEIP planner is configured"));
            return outcome;
        }

        String correlationId = session.getSessionId() + "-plan-" + task.getId() + "-"
                + UUID.randomUUID();
        try {
            DevelopmentProposal proposal = planner.propose(workspace, sourceFile(), task,
                    lastReport, correlationId, strategy.getPlanningTimeoutSeconds());
            journal.append(SessionEventType.PROPOSAL_RECEIVED, "INFO",
                    "EVO proposal received", null, null, task.getId(),
                    EventJournal.details("taskId", task.getId(),
                            "components", proposal.getComponents(),
                            "additionalProblems", proposal.getAdditionalProblems().size()));
            ProposalValidator.Decision decision = validator.validate(task, proposal, workspace);
            writeProposal(task, proposal, decision);
            if (decision.isAccepted()) {
                applyProposal(task, proposal, decision);
                backlog.saveQuietly();
                lastProposal = proposal.toMap();
                lastProposal.put("taskId", task.getId());
                lastProposal.put("decision", decision.toMap());
                journal.append(SessionEventType.PROPOSAL_ACCEPTED, "INFO",
                        "Supervisor accepted the EVO proposal", null, null, task.getId(),
                        EventJournal.details("taskId", task.getId(),
                                "manualAcceptance", decision.isManualAcceptance(),
                                "selfApprovalIgnored", decision.isSelfApprovalIgnored()));
                journal.append(SessionEventType.TASK_APPROVED, "INFO",
                        "Backlog task approved by the Supervisor", null, null, task.getId(),
                        EventJournal.details("taskId", task.getId(),
                                "category", task.categoryOrFallback().name()));
                importAdditionalProblems(task, proposal);
                outcome.put("approved", true);
                outcome.put("decisionSource", "SUPERVISOR");
                outcome.put("manualAcceptance", decision.isManualAcceptance());
                outcome.put("selfApprovalIgnored", decision.isSelfApprovalIgnored());
                outcome.put("proposal", proposal.toMap());
                return outcome;
            }
            task.setStatus(TaskStatus.BLOCKED);
            task.setBlockedReason("proposal rejected by the Supervisor: "
                    + String.join("; ", decision.getReasons()));
            task.touch();
            backlog.saveQuietly();
            lastProposal = proposal.toMap();
            lastProposal.put("taskId", task.getId());
            lastProposal.put("decision", decision.toMap());
            journal.append(SessionEventType.PROPOSAL_REJECTED, "WARNING",
                    "Supervisor rejected the EVO proposal",
                    null, null, task.getId(),
                    EventJournal.details("taskId", task.getId(),
                            "reasons", decision.getReasons(),
                            "selfApprovalIgnored", decision.isSelfApprovalIgnored()));
            outcome.put("approved", false);
            outcome.put("reasons", decision.getReasons());
            outcome.put("decisionSource", "SUPERVISOR");
            return outcome;
        } catch (Exception e) {
            task.setStatus(TaskStatus.BLOCKED);
            task.setBlockedReason("planning failed: " + e.getMessage());
            task.touch();
            backlog.saveQuietly();
            journal.append(SessionEventType.PLANNING_FAILED, "WARNING",
                    "EVO planning failed: " + e.getMessage(), null, null, task.getId(),
                    EventJournal.details("taskId", task.getId(),
                            "attempts", task.getPlanningAttempts()));
            outcome.put("approved", false);
            outcome.put("reasons", List.of("planning failed: " + e.getMessage()));
            return outcome;
        }
    }

    private void applyProposal(DevelopmentTask task, DevelopmentProposal proposal,
                               ProposalValidator.Decision decision) {
        task.setProposal(proposal);
        task.setVerificationStrategy(proposal.getVerificationStrategy());
        LinkedHashSet<String> components = new LinkedHashSet<>(task.getComponents());
        components.addAll(proposal.getComponents());
        task.setComponents(new ArrayList<>(components));
        LinkedHashSet<String> risks = new LinkedHashSet<>(task.getRisks());
        risks.addAll(proposal.getRisks());
        task.setRisks(new ArrayList<>(risks));
        LinkedHashSet<String> dependencies = new LinkedHashSet<>(task.getDependencies());
        dependencies.addAll(proposal.getDependencies());
        task.setDependencies(new ArrayList<>(dependencies));
        LinkedHashSet<String> criteria = new LinkedHashSet<>(task.getAcceptanceCriteria());
        criteria.addAll(proposal.getAcceptanceCriteria());
        task.setAcceptanceCriteria(new ArrayList<>(criteria));
        task.setAcceptanceSpec(new LinkedHashMap<>(decision.getMachineAcceptance()));
        task.setStatus(TaskStatus.APPROVED);
        task.setBlockedReason(null);
        task.getMetadata().put("approvedBy", "SUPERVISOR");
        task.getMetadata().put("approvedAt", Instant.now().toString());
        task.getMetadata().put("decisionSource", "SUPERVISOR");
        TaskPrioritizer.apply(task);
        task.touch();
    }

    private void importAdditionalProblems(DevelopmentTask parent, DevelopmentProposal proposal) {
        for (DevelopmentProposal.AdditionalProblem problem : proposal.getAdditionalProblems()) {
            if (problem.getDescription() == null || problem.getDescription().isBlank()) {
                continue;
            }
            DevelopmentCategory category = problem.categoryEnum();
            DevelopmentTask candidate = new DevelopmentTask();
            String description = problem.getDescription().trim();
            candidate.setDescription(description);
            candidate.setObjective(description);
            candidate.setCategory(category);
            candidate.setSeverity(normalizeSeverity(problem.getSeverity()));
            candidate.setSource("EVO_PROPOSAL");
            candidate.setStatus(TaskStatus.PROPOSED);
            candidate.setComponents(problem.getComponents());
            candidate.setRelated(List.of(parent.getId()));
            candidate.setEvidenceIds(List.of("EVO|" + parent.getId()));
            candidate.setFingerprint("EVO|" + category.name() + "|"
                    + TaskBacklog.digest(description.toLowerCase(Locale.ROOT)));
            candidate.setVerificationStrategy(TaskBacklog.defaultVerification(category));
            candidate.setAcceptanceCriteria(new ArrayList<>(
                    List.of(TaskBacklog.defaultVerification(category))));
            Map<String, Object> acceptanceSpec = new LinkedHashMap<>();
            if (category == DevelopmentCategory.OPTIMIZATION
                    || category == DevelopmentCategory.REFACTORING) {
                acceptanceSpec.put("manualAcceptance", true);
                acceptanceSpec.put("manualReason", "EVO-discovered " + category.name().toLowerCase(Locale.ROOT)
                        + " work requires review");
            }
            candidate.setAcceptanceSpec(acceptanceSpec);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("reobservable", false);
            metadata.put("origin", "EVO_PROPOSAL");
            metadata.put("discoveredDuringTask", parent.getId());
            if (problem.getEvidenceSummary() != null) {
                metadata.put("evidenceSummary", problem.getEvidenceSummary());
            }
            candidate.setMetadata(metadata);
            TaskPrioritizer.apply(candidate);
            TaskBacklog.MergeResult merge = backlog.merge(candidate);
            if (merge.outcome() == TaskBacklog.MergeOutcome.CREATED) {
                journal.append(SessionEventType.ADDITIONAL_PROBLEM, "INFO",
                        "EVO reported an additional problem: " + description,
                        null, null, merge.task().getId(),
                        EventJournal.details("taskId", merge.task().getId(),
                                "parentTask", parent.getId(),
                                "category", category.name()));
            }
        }
    }

    private static String normalizeSeverity(String severity) {
        if (severity == null || severity.isBlank()) {
            return "MEDIUM";
        }
        String upper = severity.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "CRITICAL", "HIGH", "MEDIUM", "LOW", "INFO" -> upper;
            default -> "MEDIUM";
        };
    }

    private void writeProposal(DevelopmentTask task, DevelopmentProposal proposal,
                               ProposalValidator.Decision decision) {
        File dir = new File(session.getSessionDir(), "backlog/proposals");
        File file = new File(dir, task.getId() + ".json");
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("taskId", task.getId());
        record.put("at", Instant.now().toString());
        record.put("proposal", proposal.toMap());
        record.put("decision", decision.toMap());
        writeJson(file, record);
    }

    private void writeObservation(EvidenceReport report) {
        File dir = new File(session.getSessionDir(), "evidence");
        File file = new File(dir, "observation-" + Instant.now().toEpochMilli() + ".json");
        Map<String, Object> record = new LinkedHashMap<>(report.summary());
        List<Map<String, Object>> items = new ArrayList<>();
        for (EvidenceItem item : report.getItems()) {
            items.add(item.toMap());
        }
        record.put("items", items);
        writeJson(file, record);
    }

    // ------------------------------------------------------------------
    // Selection / outcomes
    // ------------------------------------------------------------------

    public DevelopmentTask selectNext() {
        synchronized (lock) {
            return selectNextLocked();
        }
    }

    /** True when at least one approved task is currently eligible. */
    public boolean hasEligibleTask() {
        synchronized (lock) {
            return !backlog.eligible(backlog.completedTaskIds(), strategy).isEmpty();
        }
    }

    /**
     * Converts a backlog task into the payload understood by the existing
     * iteration lifecycle. Machine acceptance criteria are flattened so
     * {@link AcceptanceCriteria#fromMap(Map)} reads them unchanged.
     */
    public Map<String, Object> toTaskPayload(DevelopmentTask task) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (task == null) {
            return payload;
        }
        payload.put("objective", task.effectiveDescription());
        payload.put("backlogTaskId", task.getId());
        payload.put("category", task.categoryOrFallback().name());
        payload.put("taskFingerprint", task.getFingerprint());
        payload.put("verificationStrategy", task.getVerificationStrategy());
        payload.put("acceptanceCriteria", task.getAcceptanceCriteria());
        payload.put("components", task.getComponents());
        payload.put("source", "AUTONOMY");
        payload.put("submittedAt", Instant.now().toString());
        Map<String, Object> spec = task.getAcceptanceSpec();
        if (spec != null) {
            for (Map.Entry<String, Object> entry : spec.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                if ("objective".equals(entry.getKey()) || "backlogTaskId".equals(entry.getKey())
                        || "category".equals(entry.getKey())) {
                    continue;
                }
                payload.put(entry.getKey(), entry.getValue());
            }
        }
        return payload;
    }

    private DevelopmentTask selectNextLocked() {
        List<DevelopmentTask> eligible = backlog.eligible(backlog.completedTaskIds(), strategy);
        if (eligible.isEmpty()) {
            return null;
        }
        DevelopmentTask selected = eligible.get(0);
        waitingReason = null;
        journal.append(SessionEventType.TASK_SELECTED, "INFO",
                "Selected backlog task: " + selected.effectiveDescription(),
                null, null, selected.getId(),
                EventJournal.details("taskId", selected.getId(),
                        "category", selected.categoryOrFallback().name(),
                        "priority", selected.getPriority(),
                        "components", selected.getComponents()));
        return selected;
    }

    public void markInProgress(String taskId, String iterationId) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        synchronized (lock) {
            backlog.markSelected(taskId, iterationId);
            backlog.saveQuietly();
        }
    }

    public void recordAccepted(String taskId, String iterationId) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        synchronized (lock) {
            backlog.markAccepted(taskId, iterationId);
            backlog.saveQuietly();
            journal.append(SessionEventType.TASK_COMPLETED, "INFO",
                    "Backlog task completed", iterationId, null, taskId,
                    EventJournal.details("taskId", taskId, "iterationId", iterationId));
        }
    }

    public void recordRejected(String taskId, String iterationId, String reason) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        synchronized (lock) {
            DevelopmentTask task = backlog.find(taskId);
            String evidenceHash = task == null ? null : TaskBacklog.signatureOf(task);
            backlog.markRejected(taskId, iterationId, reason, evidenceHash);
            backlog.saveQuietly();
            journal.append(SessionEventType.TASK_REJECTED, "WARNING",
                    "Backlog task rejected and will not be retried without new evidence",
                    iterationId, null, taskId,
                    EventJournal.details("taskId", taskId, "reason", reason,
                            "evidenceHash", evidenceHash));
        }
    }

    /**
     * Verifies that a completed change actually resolved the task's evidence.
     * Called by the engine before committing.
     */
    public TaskEvidenceVerifier.Outcome verifyEvidenceResolved(String taskId, File workspace) {
        if (taskId == null || taskId.isBlank()) {
            return TaskEvidenceVerifier.Outcome.NOT_APPLICABLE;
        }
        DevelopmentTask task;
        synchronized (lock) {
            task = backlog.find(taskId);
        }
        return evidenceVerifier.verify(task, workspace, session.getSessionDir(),
                session.getSourceHeadAtStart());
    }

    // ------------------------------------------------------------------
    // Manual Supervisor decisions / queries
    // ------------------------------------------------------------------

    public Map<String, Object> approveTask(String taskId, String reason) {
        synchronized (lock) {
            DevelopmentTask task = backlog.find(taskId);
            if (task == null) {
                return Map.of("approved", false, "reason", "Unknown backlog task: " + taskId);
            }
            if (task.isTerminal()) {
                return Map.of("approved", false, "reason",
                        "Task " + taskId + " is already " + task.getStatus());
            }
            DevelopmentCategory category = task.categoryOrFallback();
            if (category.requiresMeasurement() && !TaskBacklog.isMeasured(task)) {
                return Map.of("approved", false, "reason",
                        "Optimisation tasks require measurement evidence or a measurement plan");
            }
            if (task.getVerificationStrategy() == null || task.getVerificationStrategy().isBlank()) {
                task.setVerificationStrategy(TaskBacklog.defaultVerification(category));
            }
            if (task.getAcceptanceCriteria() == null || task.getAcceptanceCriteria().isEmpty()) {
                task.setAcceptanceCriteria(new ArrayList<>(
                        List.of(TaskBacklog.defaultVerification(category))));
            }
            task.setStatus(TaskStatus.APPROVED);
            task.setBlockedReason(null);
            task.getMetadata().put("approvedBy", "USER");
            task.getMetadata().put("approvedAt", Instant.now().toString());
            task.getMetadata().put("decisionSource", "USER");
            if (reason != null && !reason.isBlank()) {
                task.getMetadata().put("approvalReason", reason);
            }
            task.touch();
            TaskPrioritizer.apply(task);
            backlog.saveQuietly();
            journal.append(SessionEventType.TASK_APPROVED, "INFO",
                    "Backlog task approved by explicit user decision", null, null, taskId,
                    EventJournal.details("taskId", taskId, "decisionSource", "USER",
                            "reason", reason));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("approved", true);
            result.put("decisionSource", "USER");
            result.put("task", toTaskMap(task));
            return result;
        }
    }

    public DevelopmentTask task(String taskId) {
        synchronized (lock) {
            return backlog.find(taskId);
        }
    }

    public List<DevelopmentTask> tasks() {
        synchronized (lock) {
            return backlog.tasks();
        }
    }

    public List<Map<String, Object>> taskMaps() {
        List<Map<String, Object>> maps = new ArrayList<>();
        for (DevelopmentTask task : tasks()) {
            maps.add(toTaskMap(task));
        }
        return maps;
    }

    public Map<String, Object> toTaskMap(DevelopmentTask task) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (task == null) {
            return map;
        }
        map.put("taskId", task.getId());
        map.put("description", task.effectiveDescription());
        map.put("objective", task.getObjective());
        map.put("category", task.categoryOrFallback().name());
        map.put("severity", task.getSeverity());
        map.put("priority", task.getPriority());
        map.put("status", task.getStatus() == null ? null : task.getStatus().name());
        map.put("components", task.getComponents());
        map.put("scope", task.getScope());
        map.put("evidenceIds", task.getEvidenceIds());
        map.put("fingerprint", task.getFingerprint());
        map.put("dependencies", task.getDependencies());
        map.put("risks", task.getRisks());
        map.put("benefit", task.getBenefit());
        map.put("verificationStrategy", task.getVerificationStrategy());
        map.put("acceptanceCriteria", task.getAcceptanceCriteria());
        map.put("acceptanceSpec", task.getAcceptanceSpec());
        map.put("source", task.getSource());
        map.put("createdAt", task.getCreatedAt());
        map.put("updatedAt", task.getUpdatedAt());
        map.put("failureCount", task.getFailureCount());
        map.put("planningAttempts", task.getPlanningAttempts());
        map.put("lastAttemptOutcome", task.getLastAttemptOutcome());
        map.put("lastAttemptIterationId", task.getLastAttemptIterationId());
        map.put("blockedReason", task.getBlockedReason());
        map.put("supersedes", task.getSupersedes());
        map.put("related", task.getRelated());
        map.put("duplicateOf", task.getDuplicateOf());
        map.put("proposal", task.getProposal() == null ? null : task.getProposal().toMap());
        return map;
    }

    public Map<String, Object> backlogSummary() {
        synchronized (lock) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("strategy", strategy.toMap());
            map.put("countsByStatus", backlog.countsByStatus());
            map.put("size", backlog.size());
            map.put("waitingReason", waitingReason);
            map.put("tasks", taskMaps());
            return map;
        }
    }

    public Map<String, Object> problems() {
        synchronized (lock) {
            EvidenceReport report = lastReport;
            Map<String, Object> map = new LinkedHashMap<>();
            if (report == null) {
                map.put("report", null);
                map.put("evidence", List.of());
                map.put("message", "No evidence has been collected yet; run DISCOVER");
                return map;
            }
            map.put("report", report.summary());
            List<Map<String, Object>> items = new ArrayList<>();
            int limit = Math.min(report.getItems().size(), 200);
            for (int i = 0; i < limit; i++) {
                items.add(report.getItems().get(i).toMap());
            }
            map.put("evidence", items);
            if (report.getItems().size() > limit) {
                map.put("omittedEvidence", report.getItems().size() - limit);
            }
            return map;
        }
    }

    public Map<String, Object> status() {
        synchronized (lock) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("enabled", strategy.isEnabled());
            map.put("strategy", strategy.toMap());
            map.put("waitingReason", waitingReason);
            map.put("backlogSize", backlog.size());
            map.put("backlogCounts", backlog.countsByStatus());
            map.put("lastDiscovery", lastReport == null ? null : lastReport.summary());
            map.put("lastProposal", lastProposal);
            map.put("planningPending", countPlanningPending());
            return map;
        }
    }

    private int countPlanningPending() {
        int count = 0;
        for (DevelopmentTask task : backlog.tasks()) {
            if (planningPending(task)) {
                count++;
            }
        }
        return count;
    }

    public String waitingReason() {
        return waitingReason;
    }

    public void clearWaitingReason() {
        waitingReason = null;
    }

    public void cancel() {
        if (planner != null) {
            planner.cancel();
        }
    }

    private File sourceFile() {
        String path = session.getSourceRepository();
        return path == null || path.isBlank() ? null : new File(path);
    }

    private String buildWaitingReason() {
        Map<String, Integer> counts = backlog.countsByStatus();
        int proposed = counts.getOrDefault("PROPOSED", 0);
        int approved = counts.getOrDefault("APPROVED", 0);
        int blocked = counts.getOrDefault("BLOCKED", 0);
        int rejected = counts.getOrDefault("REJECTED", 0);
        if (backlog.size() == 0) {
            return "No project problem was observed; no work was invented";
        }
        return "No eligible development task: " + approved + " approved, " + proposed
                + " proposed, " + blocked + " blocked, " + rejected + " rejected";
    }

    private static void writeJson(File file, Map<String, Object> map) {
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                Files.createDirectories(parent.toPath());
            }
            Files.writeString(file.toPath(),
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(map),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[SELF-DEV][AUTONOMY] Failed to write " + file + ": "
                    + e.getMessage());
        }
    }
}
