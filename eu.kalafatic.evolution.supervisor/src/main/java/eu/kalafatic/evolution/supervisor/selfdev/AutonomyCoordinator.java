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
            if (task.isTerminal()) {
                return Map.of("status", "REJECTED", "message",
                        "Task " + taskId + " is already " + task.getStatus());
            }
            return planOne(workspace, task);
        }
    }

    private List<DevelopmentTask> planningTargets() {
        List<DevelopmentTask> pending = new ArrayList<>();
        List<DevelopmentTask> corrections = new ArrayList<>();
        for (DevelopmentTask task : backlog.tasks()) {
            if (!planningPending(task)) {
                continue;
            }
            pending.add(task);
            if (isCorrectionTask(task)) {
                corrections.add(task);
            }
        }
        // A corrective task for a rejected iteration must be planned before any
        // unrelated work; it is never silently skipped.
        List<DevelopmentTask> targets = corrections.isEmpty() ? pending : corrections;
        targets.sort(TaskPrioritizer.ORDER);
        int limit = strategy.getMaxPlanningAttemptsPerCycle();
        return targets.size() > limit ? new ArrayList<>(targets.subList(0, limit)) : targets;
    }

    private static boolean isCorrectionTask(DevelopmentTask task) {
        return task != null && RejectionDiagnostics.isCorrection(task);
    }

    private static boolean isTerminalTask(DevelopmentTask task) {
        if (task == null || task.getStatus() == null) {
            return false;
        }
        return switch (task.getStatus()) {
            case COMPLETED, REJECTED, CANCELLED, SUPERSEDED, DUPLICATE -> true;
            default -> false;
        };
    }

    private boolean planningPending(DevelopmentTask task) {
        if (Boolean.TRUE.equals(task.getMetadata().get("requiresEvidence"))
                && !"USER".equals(String.valueOf(task.getMetadata().get("decisionSource")))) {
            return false;
        }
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
                        "attempt", task.getPlanningAttempts(),
                        "planningModel", System.getProperty("evo.teip.planning.model", "")));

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
        } catch (PlanningFailureException failure) {
            return recordPlanningFailure(task, failure);
        } catch (Exception e) {
            PlanningFailureException failure = new PlanningFailureException(
                    PlanningFailureException.Category.EXECUTION_FAILED,
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                    e, null, null, true);
            return recordPlanningFailure(task, failure);
        }
    }

    /**
     * Records a classified planning failure, preserves the complete request and
     * response as artifacts and applies the bounded retry policy. Malformed
     * output is never passed to the validator or accepted.
     */
    private Map<String, Object> recordPlanningFailure(DevelopmentTask task,
                                                      PlanningFailureException failure) {
        String safe = task.getId() == null || task.getId().isBlank() ? "task" : task.getId();
        String attemptLabel = "attempt" + task.getPlanningAttempts();
        File dir = new File(session.getSessionDir(), "planning");
        File requestFile = new File(dir, safe + "-" + attemptLabel + "-request.txt");
        File responseFile = new File(dir, safe + "-" + attemptLabel + "-response.txt");
        File failureFile = new File(dir, safe + "-" + attemptLabel + "-failure.json");
        boolean hasRequest = failure.getInstruction() != null;
        boolean hasResponse = failure.getRawResponse() != null;
        try {
            Files.createDirectories(dir.toPath());
            if (hasRequest) {
                Files.writeString(requestFile.toPath(), failure.getInstruction(),
                        StandardCharsets.UTF_8);
            }
            if (hasResponse) {
                Files.writeString(responseFile.toPath(), failure.getRawResponse(),
                        StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            System.err.println("[SELF-DEV][AUTONOMY] Could not preserve planning artifacts: "
                    + e.getMessage());
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("taskId", task.getId());
        if (task.getAcceptanceSpec() != null) {
            details.put("rejectionIterationId", task.getAcceptanceSpec().get("rejectionIterationId"));
        }
        details.put("attempt", task.getPlanningAttempts());
        details.put("category", failure.getCategory().name());
        details.put("retryable", failure.isRetryable());
        details.put("message", String.valueOf(failure.getMessage()));
        details.put("requestFile", hasRequest ? requestFile.getAbsolutePath() : "");
        details.put("responseFile", hasResponse ? responseFile.getAbsolutePath() : "");
        details.put("failureFile", failureFile.getAbsolutePath());
        details.put("at", Instant.now().toString());
        writeJson(failureFile, details);

        task.setStatus(TaskStatus.BLOCKED);
        task.setBlockedReason("planning failed [" + failure.getCategory().name() + "]: "
                + failure.getMessage());
        if (!failure.isRetryable()) {
            // Non-retryable failures (e.g. unavailable model/token) are not retried;
            // the session waits with the explicit reason instead of guessing.
            task.setPlanningAttempts(strategy.getMaxPlanningAttempts());
        }
        task.touch();
        task.getMetadata().put("lastPlanningFailure", new LinkedHashMap<>(details));
        task.getMetadata().put("planningFailureCategory", failure.getCategory().name());
        backlog.saveQuietly();
        journal.append(SessionEventType.PLANNING_FAILED, "WARNING",
                "EVO planning failed [" + failure.getCategory().name() + "]: "
                        + failure.getMessage(), null, null, task.getId(),
                EventJournal.details("taskId", task.getId(),
                        "attempt", task.getPlanningAttempts(),
                        "category", failure.getCategory().name(),
                        "retryable", failure.isRetryable(),
                        "requestFile", details.get("requestFile"),
                        "responseFile", details.get("responseFile"),
                        "failureFile", failureFile.getAbsolutePath()));
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("approved", false);
        outcome.put("taskId", task.getId());
        outcome.put("failureCategory", failure.getCategory().name());
        outcome.put("retryable", failure.isRetryable());
        outcome.put("reasons", List.of("planning failed [" + failure.getCategory().name()
                + "]: " + failure.getMessage()));
        outcome.put("requestFile", details.get("requestFile"));
        outcome.put("responseFile", details.get("responseFile"));
        outcome.put("failureFile", failureFile.getAbsolutePath());
        return outcome;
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
        // Preserve correction diagnostics (kind, rejected iteration, regressions,
        // evidence paths) while applying the Supervisor's machine acceptance.
        Map<String, Object> acceptanceSpec = new LinkedHashMap<>();
        if (task.getAcceptanceSpec() != null) {
            acceptanceSpec.putAll(task.getAcceptanceSpec());
        }
        acceptanceSpec.putAll(decision.getMachineAcceptance());
        task.setAcceptanceSpec(acceptanceSpec);
        task.setStatus(TaskStatus.APPROVED);
        task.setBlockedReason(null);
        task.getMetadata().put("approvedBy", "SUPERVISOR");
        task.getMetadata().put("approvedAt", Instant.now().toString());
        task.getMetadata().put("decisionSource", "SUPERVISOR");
        TaskPrioritizer.apply(task);
        task.touch();
    }

    private void importAdditionalProblems(DevelopmentTask parent, DevelopmentProposal proposal) {
        List<DevelopmentTask> existing = backlog.tasks();
        for (DevelopmentProposal.AdditionalProblem problem : proposal.getAdditionalProblems()) {
            if (problem.getDescription() == null || problem.getDescription().isBlank()) {
                continue;
            }
            DevelopmentCategory category = problem.categoryEnum();
            String description = problem.getDescription().trim();
            DevelopmentTask duplicate = findLikelyDuplicate(description, problem.getComponents(),
                    existing);
            if (duplicate != null) {
                journal.append(SessionEventType.ADDITIONAL_PROBLEM, "INFO",
                        "EVO additional problem already covered by backlog task "
                                + duplicate.getId(),
                        null, null, duplicate.getId(),
                        EventJournal.details("taskId", duplicate.getId(),
                                "parentTask", parent.getId(),
                                "description", description,
                                "duplicateOf", duplicate.getId()));
                continue;
            }
            DevelopmentTask candidate = new DevelopmentTask();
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
                acceptanceSpec.put("manualReason", "EVO-discovered "
                        + category.name().toLowerCase(Locale.ROOT) + " work requires review");
            }
            candidate.setAcceptanceSpec(acceptanceSpec);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("reobservable", false);
            metadata.put("origin", "EVO_PROPOSAL");
            // A proposal-only problem is recorded, but it is not automatically
            // executable: without project evidence it would be invented work. It
            // becomes eligible only after new evidence appears or a user approves it.
            metadata.put("requiresEvidence", true);
            metadata.put("discoveredDuringTask", parent.getId());
            if (problem.getEvidenceSummary() != null) {
                metadata.put("evidenceSummary", problem.getEvidenceSummary());
            }
            candidate.setMetadata(metadata);
            TaskPrioritizer.apply(candidate);
            TaskBacklog.MergeResult merge = backlog.merge(candidate);
            existing.add(merge.task());
            if (merge.outcome() == TaskBacklog.MergeOutcome.CREATED) {
                journal.append(SessionEventType.ADDITIONAL_PROBLEM, "INFO",
                        "EVO reported an additional problem: " + description,
                        null, null, merge.task().getId(),
                        EventJournal.details("taskId", merge.task().getId(),
                                "parentTask", parent.getId(),
                                "category", category.name(),
                                "requiresEvidence", true));
            }
        }
    }

    private static DevelopmentTask findLikelyDuplicate(String description, List<String> components,
                                                       List<DevelopmentTask> tasks) {
        Set<String> words = significantWords(description);
        if (words.size() < 2) {
            return null;
        }
        for (DevelopmentTask task : tasks) {
            if (task.getStatus() == TaskStatus.COMPLETED
                    || task.getStatus() == TaskStatus.SUPERSEDED
                    || task.getStatus() == TaskStatus.DUPLICATE) {
                continue;
            }
            Set<String> other = significantWords(task.effectiveDescription());
            int overlap = 0;
            for (String word : words) {
                if (other.contains(word)) {
                    overlap++;
                }
            }
            boolean componentsOverlap = components == null || components.isEmpty()
                    || task.getComponents() == null || task.getComponents().isEmpty()
                    || components.stream().anyMatch(task.getComponents()::contains);
            if (overlap >= 2 && componentsOverlap) {
                return task;
            }
        }
        return null;
    }

    private static Set<String> significantWords(String text) {
        Set<String> words = new LinkedHashSet<>();
        if (text == null) {
            return words;
        }
        for (String word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (word.length() > 4 && !Set.of("should", "would", "could", "improve",
                    "instead", "application", "configurable", "hardcoded", "configuration",
                    "remove", "make", "made", "also", "this", "that", "with", "from",
                    "there", "their", "which", "about", "into", "using").contains(word)) {
                words.add(word);
            }
        }
        return words;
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

    /**
     * Builds the instruction delivered to EVO. The objective alone is not
     * sufficient for autonomous work: the plan, components, verification
     * contract and evidence fingerprint must reach the executor so that the
     * change is attributable and verifiable.
     */
    private static String executionInstruction(DevelopmentTask task) {
        StringBuilder sb = new StringBuilder();
        sb.append("Supervisor-assigned SELF-DEV task.\n");
        sb.append("Objective: ").append(task.effectiveDescription()).append('\n');
        sb.append("Category: ").append(task.categoryOrFallback().name()).append('\n');
        if (task.getFingerprint() != null) {
            sb.append("Evidence fingerprint: ").append(task.getFingerprint()).append('\n');
        }
        if (!task.getComponents().isEmpty()) {
            sb.append("Components: ").append(task.getComponents()).append('\n');
        }
        if (task.getVerificationStrategy() != null) {
            sb.append("Verification strategy: ").append(task.getVerificationStrategy()).append('\n');
        }
        DevelopmentProposal proposal = task.getProposal();
        if (proposal != null) {
            if (proposal.getSolution() != null) {
                sb.append("Proposed solution: ").append(proposal.getSolution()).append('\n');
            }
            if (!proposal.getImplementationSteps().isEmpty()) {
                sb.append("Implementation steps: ").append(proposal.getImplementationSteps()).append('\n');
            }
            if (!proposal.getAcceptanceCriteria().isEmpty()) {
                sb.append("Acceptance criteria: ").append(proposal.getAcceptanceCriteria()).append('\n');
            }
            if (!proposal.getRisks().isEmpty()) {
                sb.append("Risks: ").append(proposal.getRisks()).append('\n');
            }
        }
        sb.append("Constraints:\n");
        sb.append("- Work only inside the assigned workspace.\n");
        sb.append("- Do not create, amend or move Git commits; the Supervisor owns Git.\n");
        sb.append("- The change must be minimal and must not weaken or delete existing tests.\n");
        if (task.getFingerprint() != null
                && (task.getFingerprint().startsWith("TODO|")
                || task.getFingerprint().startsWith("TEST|"))) {
            sb.append("- The observed evidence must be resolved: the TODO/FIXME marker"
                    + " must be removed, or the failing test must pass.\n");
        }
        String rejection = RejectionDiagnostics.format(task);
        if (!rejection.isBlank()) {
            sb.append('\n').append(rejection);
        }
        return sb.toString();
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
        payload.put("components", task.getComponents());
        payload.put("source", "AUTONOMY");
        payload.put("submittedAt", Instant.now().toString());
        payload.put("instruction", executionInstruction(task));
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
        List<DevelopmentTask> openCorrections = new ArrayList<>();
        for (DevelopmentTask task : backlog.tasks()) {
            if (isCorrectionTask(task) && !isTerminalTask(task)) {
                openCorrections.add(task);
            }
        }
        if (!openCorrections.isEmpty()) {
            // Never silently skip an unresolved corrective task and select
            // unrelated work instead.
            eligible.removeIf(task -> !isCorrectionTask(task));
            if (eligible.isEmpty()) {
                DevelopmentTask latest = openCorrections.get(openCorrections.size() - 1);
                String failure = latest.getBlockedReason();
                Object iteration = latest.getAcceptanceSpec() == null ? null
                        : latest.getAcceptanceSpec().get("rejectionIterationId");
                waitingReason = "Corrective task " + latest.getId() + " for rejected iteration "
                        + String.valueOf(iteration) + " is "
                        + String.valueOf(latest.getStatus()).toLowerCase(Locale.ROOT)
                        + (failure == null || failure.isBlank() ? "" : " (" + failure + ")")
                        + "; unrelated tasks are not selected while the correction is unresolved";
                return null;
            }
        }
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
     * Creates a corrective backlog task from a rejected iteration and its real
     * diagnostics (record, diff, baseline/candidate outcomes, build log, events).
     * The task is prioritized and planned before unrelated work; it is never
     * silently skipped.
     */
    public String recordIterationRejection(String iterationId, File iterationDir,
                                           String baseCommit, String reason,
                                           List<String> changedPaths,
                                           BuildTestEvidence acceptance,
                                           String backlogTaskId, String originalObjective,
                                           File workspace,
                                           DeploymentLifecycle.Deployment deployment) {
        synchronized (lock) {
            if (iterationId == null || iterationId.isBlank()) {
                return null;
            }
            String fingerprint = "REJECTION|" + iterationId;
            List<String> regressions = new ArrayList<>();
            List<String> newFailures = new ArrayList<>();
            List<String> newErrors = new ArrayList<>();
            List<String> notExecuted = new ArrayList<>();
            List<String> resolved = new ArrayList<>();
            if (acceptance != null) {
                Map<String, String> reference = session.getLastAcceptedOutcomes();
                if (reference == null || reference.isEmpty()) {
                    reference = session.getBaselineOutcomes();
                }
                if (reference != null && !reference.isEmpty()) {
                    AcceptanceEvaluator.Comparison comparison =
                            AcceptanceEvaluator.compareOutcomes(reference, acceptance);
                    regressions.addAll(comparison.getRegressions());
                    newFailures.addAll(comparison.getNewFailures());
                    newErrors.addAll(comparison.getNewErrors());
                    notExecuted.addAll(comparison.getNotExecuted());
                    resolved.addAll(comparison.getResolved());
                } else {
                    newFailures.addAll(acceptance.getFailingTests());
                }
            }
            List<String> components = new ArrayList<>();
            if (changedPaths != null) {
                for (String path : changedPaths) {
                    if (path != null && !path.isBlank() && !components.contains(path)) {
                        components.add(path);
                    }
                }
            }
            Map<String, String> sourceLocations = new LinkedHashMap<>();
            List<String> failingIds = new ArrayList<>();
            failingIds.addAll(regressions);
            failingIds.addAll(newFailures);
            failingIds.addAll(newErrors);
            for (String id : failingIds) {
                String location = findTestSource(workspace, id);
                if (location != null) {
                    sourceLocations.put(id, location);
                    if (!components.contains(location)) {
                        components.add(location);
                    }
                }
            }
            File sessionDir = session.getSessionDir();
            Map<String, Object> spec = new LinkedHashMap<>();
            spec.put("kind", "CORRECTION");
            spec.put("rejectionIterationId", iterationId);
            spec.put("rejectionIterationDir",
                    iterationDir == null ? null : iterationDir.getAbsolutePath());
            spec.put("rejectionBaseCommit", baseCommit);
            spec.put("rejectionReason", reason);
            spec.put("rejectionOriginalObjective", originalObjective);
            spec.put("rejectionChangedPaths",
                    changedPaths == null ? new ArrayList<>() : new ArrayList<>(changedPaths));
            spec.put("rejectionRegressions", regressions);
            spec.put("rejectionNewFailures", newFailures);
            spec.put("rejectionNewErrors", newErrors);
            spec.put("rejectionNotExecuted", notExecuted);
            spec.put("rejectionResolved", resolved);
            spec.put("rejectionSourceLocations", sourceLocations);
            spec.put("rejectionRecordPath",
                    iterationDir == null ? null
                            : new File(iterationDir, "record.json").getAbsolutePath());
            spec.put("rejectionDiffPath",
                    iterationDir == null ? null
                            : new File(iterationDir, "review.diff").getAbsolutePath());
            spec.put("rejectionAcceptanceEvidencePath",
                    iterationDir == null ? null
                            : new File(iterationDir, "acceptance-evidence.txt").getAbsolutePath());
            spec.put("rejectionDecisionPath",
                    iterationDir == null ? null
                            : new File(iterationDir, "decision.txt").getAbsolutePath());
            spec.put("rejectionBaselineEvidencePath",
                    new File(sessionDir, "evidence/baseline-evidence.txt").getAbsolutePath());
            spec.put("rejectionEventsPath",
                    new File(sessionDir, "events.jsonl").getAbsolutePath());
            spec.put("rejectionBuildLogPath",
                    new File(sessionDir, "logs/task_execution_" + iterationId + ".log")
                            .getAbsolutePath());
            if (deployment == null) {
                spec.put("rejectionDeployment", "not_deployed");
            } else {
                Map<String, Object> deployed = new LinkedHashMap<>();
                deployed.put("deploymentId", deployment.deploymentId());
                deployed.put("port", deployment.port());
                deployed.put("product", deployment.productDir() == null ? ""
                        : deployment.productDir().getAbsolutePath());
                spec.put("rejectionDeployment", deployed);
            }
            spec.put("rejectionRestore",
                    "last accepted version rebuilt/restored and runtime-verified; see events");

            String shortReason = reason == null ? "" : reason;
            if (shortReason.length() > 200) {
                shortReason = shortReason.substring(0, 200) + "...";
            }
            DevelopmentTask correction = new DevelopmentTask();
            correction.setDescription("Correct rejected iteration " + iterationId + ": "
                    + shortReason);
            correction.setObjective(correction.getDescription());
            correction.setCategory(DevelopmentCategory.STABILIZATION);
            correction.setSeverity("HIGH");
            correction.setSource("REJECTION");
            correction.setStatus(TaskStatus.PROPOSED);
            correction.setFingerprint(fingerprint);
            correction.setComponents(components);
            correction.setEvidenceIds(List.of("REJECTION|" + iterationId));
            correction.setVerificationStrategy(TaskBacklog.defaultVerification(
                    DevelopmentCategory.STABILIZATION)
                    + "; every listed regression must pass and no baseline-passing test may fail");
            correction.setAcceptanceCriteria(new ArrayList<>(List.of(
                    "All regression tests in the rejection diagnostics pass/fail no longer;"
                            + " no new failures, errors or regressions; complete reactor evidence;"
                            + " deployment and runtime verification succeed")));
            correction.setAcceptanceSpec(spec);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("correction", true);
            metadata.put("rejectionIterationId", iterationId);
            metadata.put("rejectionRegressions", regressions);
            metadata.put("decisionSource", "SUPERVISOR");
            correction.setMetadata(metadata);
            correction.setCreatedAt(Instant.now().toString());
            correction.touch();
            TaskPrioritizer.apply(correction);
            TaskBacklog.MergeResult merge = backlog.merge(correction);
            backlog.saveQuietly();
            String id = merge.task().getId();
            journal.append(SessionEventType.TASK_PROPOSED, "INFO",
                    "Corrective task created for rejected iteration " + iterationId,
                    iterationId, null, id,
                    EventJournal.details("taskId", id, "rejectionIterationId", iterationId,
                            "regressions", regressions.size(), "newFailures", newFailures.size(),
                            "newErrors", newErrors.size(), "notExecuted", notExecuted.size(),
                            "rejectedTaskId", backlogTaskId == null ? "" : backlogTaskId));
            return id;
        }
    }

    private static String findTestSource(File workspace, String testId) {
        if (workspace == null || !workspace.isDirectory() || testId == null || testId.isBlank()) {
            return null;
        }
        String className = testId.contains("#") ? testId.substring(0, testId.indexOf('#')) : testId;
        int dot = className.lastIndexOf('.');
        String simple = dot >= 0 ? className.substring(dot + 1) : className;
        if (!simple.endsWith(".java")) {
            simple = simple + ".java";
        }
        String wanted = simple;
        try (java.util.stream.Stream<java.nio.file.Path> stream =
                     Files.walk(workspace.toPath(), 12)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().equals(wanted))
                    .filter(path -> {
                        String normalized = path.toString().replace('\\', '/');
                        return !normalized.contains("/target/")
                                && !normalized.contains("/.git/");
                    })
                    .map(path -> workspace.toPath().relativize(path).toString().replace('\\', '/'))
                    .findFirst().orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Verifies that a completed change actually resolved the task's evidence.
     * Called by the engine before committing.
     */
    public TaskEvidenceVerifier.Outcome verifyEvidenceResolved(String taskId, File workspace,
                                                               BuildTestEvidence acceptance) {
        if (taskId == null || taskId.isBlank()) {
            return TaskEvidenceVerifier.Outcome.NOT_APPLICABLE;
        }
        DevelopmentTask task;
        synchronized (lock) {
            task = backlog.find(taskId);
        }
        return evidenceVerifier.verify(task, workspace, session.getSessionDir(),
                session.getSourceHeadAtStart(), acceptance);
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
            task.getMetadata().put("requiresEvidence", false);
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
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("strategy", strategy.toMap());
        map.put("countsByStatus", backlog.countsByStatus());
        map.put("size", backlog.size());
        map.put("waitingReason", waitingReason);
        map.put("tasks", taskMaps());
        return map;
    }

    public Map<String, Object> problems() {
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

    public Map<String, Object> status() {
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
        for (DevelopmentTask task : backlog.tasks()) {
            if (isCorrectionTask(task) && !isTerminalTask(task)) {
                Object iteration = task.getAcceptanceSpec() == null ? null
                        : task.getAcceptanceSpec().get("rejectionIterationId");
                String failure = task.getBlockedReason();
                return "Corrective task " + task.getId() + " for rejected iteration "
                        + String.valueOf(iteration) + " is " + task.getStatus()
                        + (failure == null || failure.isBlank() ? "" : ": " + failure);
            }
        }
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
