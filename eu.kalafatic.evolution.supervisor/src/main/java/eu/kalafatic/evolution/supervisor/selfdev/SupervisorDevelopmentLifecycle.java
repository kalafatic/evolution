package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Supervisor-owned SELF-DEV development lifecycle.
 *
 * <p>One execution performs the complete loop:</p>
 * <ol>
 *   <li>validate the explicitly configured source repository;</li>
 *   <li>create a disposable clone (the execution workspace);</li>
 *   <li>run and record the baseline build/tests;</li>
 *   <li>deliver the objective to EVO through TEIP, bound to the workspace;</li>
 *   <li>detect completion, failure, cancellation or timeout;</li>
 *   <li>independently verify the modified workspace and compare with the baseline;</li>
 *   <li>commit in the disposable clone only after acceptance, otherwise roll back.</li>
 * </ol>
 *
 * <p>EVO never receives Git authority: any commit found in the clone before the
 * Supervisor's own commit is an integrity violation and causes rejection.</p>
 */
public final class SupervisorDevelopmentLifecycle {

    public static final String TASK_TIMEOUT_PROPERTY = "evo.selfdev.taskTimeoutSeconds";
    public static final String BUILD_TIMEOUT_PROPERTY = "evo.selfdev.buildTimeoutSeconds";
    public static final String POLL_INTERVAL_PROPERTY = "evo.selfdev.pollIntervalMs";

    /** Build/test runner seam (production implementation delegates to ProcessRunner). */
    public interface BuildRunner {
        BuildTestEvidence run(File workspace, String taskId, long timeoutSeconds) throws Exception;
    }

    /** Immutable lifecycle outcome. */
    public static final class Outcome {
        private final String taskId;
        private final boolean accepted;
        private final String reason;
        private final String sourceRepository;
        private final String workspaceId;
        private final String workspacePath;
        private final String baselineCommit;
        private final String acceptanceCommit;
        private final List<String> changedPaths;
        private final String baselineSummary;
        private final String acceptanceSummary;
        private final Set<String> newFailures;
        private final boolean rollbackPerformed;
        private final boolean sourceIntegrityOk;
        private final String executionId;

        Outcome(String taskId, boolean accepted, String reason, String sourceRepository,
                String workspaceId, String workspacePath, String baselineCommit,
                String acceptanceCommit, List<String> changedPaths, String baselineSummary,
                String acceptanceSummary, Set<String> newFailures, boolean rollbackPerformed,
                boolean sourceIntegrityOk, String executionId) {
            this.taskId = taskId;
            this.accepted = accepted;
            this.reason = reason;
            this.sourceRepository = sourceRepository;
            this.workspaceId = workspaceId;
            this.workspacePath = workspacePath;
            this.baselineCommit = baselineCommit;
            this.acceptanceCommit = acceptanceCommit;
            this.changedPaths = List.copyOf(changedPaths);
            this.baselineSummary = baselineSummary;
            this.acceptanceSummary = acceptanceSummary;
            this.newFailures = Set.copyOf(newFailures);
            this.rollbackPerformed = rollbackPerformed;
            this.sourceIntegrityOk = sourceIntegrityOk;
            this.executionId = executionId;
        }

        public String getTaskId() {
            return taskId;
        }

        public boolean isAccepted() {
            return accepted;
        }

        public String getReason() {
            return reason;
        }

        public String getSourceRepository() {
            return sourceRepository;
        }

        public String getWorkspaceId() {
            return workspaceId;
        }

        public String getWorkspacePath() {
            return workspacePath;
        }

        public String getBaselineCommit() {
            return baselineCommit;
        }

        public String getAcceptanceCommit() {
            return acceptanceCommit;
        }

        public List<String> getChangedPaths() {
            return changedPaths;
        }

        public boolean isRollbackPerformed() {
            return rollbackPerformed;
        }

        public boolean isSourceIntegrityOk() {
            return sourceIntegrityOk;
        }

        public String getExecutionId() {
            return executionId;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("taskId", taskId);
            map.put("accepted", accepted);
            map.put("reason", reason);
            map.put("sourceRepository", sourceRepository);
            map.put("workspaceId", workspaceId);
            map.put("workspacePath", workspacePath);
            map.put("baselineCommit", baselineCommit);
            map.put("acceptanceCommit", acceptanceCommit);
            map.put("changedPaths", changedPaths);
            map.put("baselineEvidence", baselineSummary);
            map.put("acceptanceEvidence", acceptanceSummary);
            map.put("newFailures", new ArrayList<>(newFailures));
            map.put("rollbackPerformed", rollbackPerformed);
            map.put("sourceIntegrityOk", sourceIntegrityOk);
            map.put("executionId", executionId);
            return map;
        }

        @Override
        public String toString() {
            return "Outcome{accepted=" + accepted + ", reason='" + reason + "', baseline="
                    + baselineCommit + ", acceptance=" + acceptanceCommit
                    + ", changed=" + changedPaths.size() + ", rollback=" + rollbackPerformed + "}";
        }
    }

    private final File baseDir;
    private final BuildRunner buildRunner;
    private final TeipDelivery delivery;
    private final long taskTimeoutSeconds;
    private final long buildTimeoutSeconds;
    private final long pollIntervalMs;

    public SupervisorDevelopmentLifecycle(File baseDir, BuildRunner buildRunner) {
        this(baseDir, buildRunner, new TeipTaskClient(),
                longProperty(TASK_TIMEOUT_PROPERTY, 1800L),
                longProperty(BUILD_TIMEOUT_PROPERTY, 2700L),
                longProperty(POLL_INTERVAL_PROPERTY, 1000L));
    }

    public SupervisorDevelopmentLifecycle(File baseDir, BuildRunner buildRunner,
                                          TeipDelivery delivery, long taskTimeoutSeconds,
                                          long buildTimeoutSeconds, long pollIntervalMs) {
        this.baseDir = baseDir;
        this.buildRunner = buildRunner;
        this.delivery = delivery;
        this.taskTimeoutSeconds = taskTimeoutSeconds > 0 ? taskTimeoutSeconds : 1800L;
        this.buildTimeoutSeconds = buildTimeoutSeconds > 0 ? buildTimeoutSeconds : 2700L;
        this.pollIntervalMs = pollIntervalMs > 0 ? pollIntervalMs : 1000L;
    }

    public Outcome execute(String taskId, String objective, Map<String, Object> metadata) {
        String runTaskId = taskId == null || taskId.isBlank()
                ? "sd-" + System.currentTimeMillis()
                : taskId;
        String instruction = objective == null ? "" : objective.trim();
        if (instruction.isEmpty()) {
            return reject(runTaskId, "empty task objective", null, null, List.of(), null,
                    null, Set.of(), false, true, null);
        }
        if (buildRunner == null) {
            return reject(runTaskId, "no build runner configured", null, null, List.of(), null,
                    null, Set.of(), false, true, null);
        }

        File sourceCandidate = resolveSourceRepository(metadata);
        long effectiveTaskTimeout = resolveTaskTimeout(metadata);
        RepositoryIdentity.Validation validation = RepositoryIdentity.validate(sourceCandidate);
        if (!validation.isValid()) {
            log("REJECTED task=" + runTaskId + " repository validation: " + validation.getReason());
            return reject(runTaskId, "repository validation failed: " + validation.getReason(),
                    sourceCandidate == null ? null : sourceCandidate.getAbsolutePath(),
                    null, List.of(), null, null, Set.of(), false, true, null);
        }
        File sourceRepository = validation.getSource();

        String sourceHeadBefore = SupervisorGit.inspectHeadCommit(sourceRepository);
        List<String> sourceStatusBefore = SupervisorGit.inspectStatusPorcelain(sourceRepository);
        if (sourceHeadBefore == null) {
            return reject(runTaskId, "source repository has no HEAD commit: "
                            + sourceRepository.getAbsolutePath(), sourceRepository.getAbsolutePath(),
                    null, List.of(), null, null, Set.of(), false, true, null);
        }
        log("START task=" + runTaskId + " source=" + sourceRepository.getAbsolutePath()
                + " baselineSourceHead=" + sourceHeadBefore);

        SelfDevWorkspace workspace;
        try {
            workspace = SelfDevWorkspace.create(baseDir, sourceRepository);
        } catch (IOException e) {
            log("REJECTED task=" + runTaskId + " workspace creation: " + e.getMessage());
            return reject(runTaskId, "workspace creation failed: " + e.getMessage(),
                    sourceRepository.getAbsolutePath(), null, List.of(), null, null, Set.of(),
                    false, true, null);
        }
        log("WORKSPACE task=" + runTaskId + " id=" + workspace.getId()
                + " clone=" + workspace.getCloneDir().getAbsolutePath()
                + " baseline=" + workspace.getBaselineCommit());
        if (!workspace.getGit().isClean(workspace.getCloneDir())) {
            return finishRejected(runTaskId, "fresh disposable clone is not clean",
                    sourceRepository, workspace, null, null, List.of(), Set.of(), true,
                    null, sourceHeadBefore, sourceStatusBefore);
        }

        // ------------------------------------------------------------------
        // Baseline verification (fresh disposable clone, before delivery)
        // ------------------------------------------------------------------
        BuildTestEvidence baseline;
        try {
            baseline = buildRunner.run(workspace.getCloneDir(), runTaskId + "-baseline", buildTimeoutSeconds);
        } catch (Exception e) {
            baseline = null;
            log("BASELINE task=" + runTaskId + " failed to execute: " + e.getMessage());
        }
        writeEvidence(workspace, "baseline-evidence.txt", baseline);
        log("BASELINE task=" + runTaskId + " " + (baseline == null ? "MISSING" : baseline.summary()));

        if (baseline == null) {
            return finishRejected(runTaskId, "baseline verification could not be executed",
                    sourceRepository, workspace, baseline, null, List.of(), Set.of(), true,
                    null, sourceHeadBefore, sourceStatusBefore);
        }
        if (baseline.isUnknown()) {
            return finishRejected(runTaskId, "baseline verification did not complete",
                    sourceRepository, workspace, baseline, null, List.of(), Set.of(), true,
                    null, sourceHeadBefore, sourceStatusBefore);
        }
        if (!baseline.areTestsExecuted()) {
            return finishRejected(runTaskId, "baseline tests were not executed (unknown baseline)",
                    sourceRepository, workspace, baseline, null, List.of(), Set.of(), true,
                    null, sourceHeadBefore, sourceStatusBefore);
        }
        List<String> pathsAfterBaseline = workspace.getGit().changedPaths(workspace.getCloneDir());
        log("BASELINE task=" + runTaskId + " pre-existing workspace paths=" + pathsAfterBaseline.size());

        // ------------------------------------------------------------------
        // Deliver the task to EVO through TEIP, bound to the workspace
        // ------------------------------------------------------------------
        String correlationId = runTaskId + "-" + UUID.randomUUID();
        String executionId = null;
        try {
            TeipDelivery.Submission submission = delivery.submit(workspace.getCloneDir(),
                    sourceRepository, instruction, correlationId);
            executionId = submission.executionId();
            writeText(workspace, "delivery.properties",
                    "executionId=" + executionId + "\ncorrelationId=" + submission.correlationId() + "\n");
            log("DELIVERED task=" + runTaskId + " executionId=" + executionId);
        } catch (Exception e) {
            log("DELIVERY_FAILED task=" + runTaskId + ": " + e.getMessage());
            return finishRejected(runTaskId, "TEIP delivery failed: " + e.getMessage(),
                    sourceRepository, workspace, baseline, null, List.of(), Set.of(), true,
                    null, sourceHeadBefore, sourceStatusBefore);
        }

        // ------------------------------------------------------------------
        // Completion / failure / timeout detection
        // ------------------------------------------------------------------
        long deadline = System.currentTimeMillis() + effectiveTaskTimeout * 1000L;
        TeipDelivery.State state = null;
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                cancelQuietly(executionId, "Supervisor interrupted");
                return finishRejected(runTaskId, "supervisor execution interrupted",
                        sourceRepository, workspace, baseline, null, List.of(), Set.of(), true, executionId, sourceHeadBefore, sourceStatusBefore);
            }
            try {
                state = delivery.poll(executionId);
            } catch (Exception e) {
                log("POLL_FAILED task=" + runTaskId + " executionId=" + executionId + ": " + e.getMessage());
                cancelQuietly(executionId, "TEIP polling failed");
                return finishRejected(runTaskId, "TEIP status polling failed: " + e.getMessage(),
                        sourceRepository, workspace, baseline, null, List.of(), Set.of(), true, executionId, sourceHeadBefore, sourceStatusBefore);
            }
            if (state != null && state.isTerminal()) {
                break;
            }
            if (System.currentTimeMillis() >= deadline) {
                cancelQuietly(executionId, "SELF-DEV task timed out");
                return finishRejected(runTaskId,
                        "EVO did not report completion within " + effectiveTaskTimeout + "s",
                        sourceRepository, workspace, baseline, null, List.of(), Set.of(), true, executionId, sourceHeadBefore, sourceStatusBefore);
            }
            try {
                Thread.sleep(pollIntervalMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelQuietly(executionId, "Supervisor interrupted");
                return finishRejected(runTaskId, "supervisor execution interrupted",
                        sourceRepository, workspace, baseline, null, List.of(), Set.of(), true, executionId, sourceHeadBefore, sourceStatusBefore);
            }
        }

        if (state == null || !state.isCompleted()) {
            String status = state == null ? "UNKNOWN" : state.status();
            return finishRejected(runTaskId, "EVO reported " + status
                            + (state != null && !state.message().isBlank() ? ": " + state.message() : ""),
                    sourceRepository, workspace, baseline, null, List.of(), Set.of(), true, executionId, sourceHeadBefore, sourceStatusBefore);
        }
        String completionSummary = "";
        try {
            completionSummary = delivery.result(executionId);
        } catch (Exception ignored) {
        }
        log("COMPLETED task=" + runTaskId + " executionId=" + executionId
                + (completionSummary == null || completionSummary.isBlank()
                ? "" : " summary=" + completionSummary));

        // ------------------------------------------------------------------
        // Integrity: EVO must not have committed or escaped the workspace
        // ------------------------------------------------------------------
        boolean sourceIntegrityOk = sourceIntegrityUnchanged(sourceRepository,
                sourceHeadBefore, sourceStatusBefore);
        String cloneHead = workspace.headCommit();
        if (cloneHead == null || !cloneHead.equals(workspace.getBaselineCommit())) {
            return finishRejected(runTaskId,
                    "workspace integrity violation: EVO created or moved a Git commit (expected "
                            + workspace.getBaselineCommit() + ", found " + cloneHead + ")",
                    sourceRepository, workspace, baseline, null, List.of(), Set.of(), true, executionId, sourceHeadBefore, sourceStatusBefore);
        }
        if (!sourceIntegrityOk) {
            return finishRejected(runTaskId,
                    "source repository integrity violation: the source checkout changed during the run",
                    sourceRepository, workspace, baseline, null, List.of(), Set.of(), true, executionId, sourceHeadBefore, sourceStatusBefore);
        }

        List<String> changedPaths = effectiveChanges(
                workspace.getGit().changedPaths(workspace.getCloneDir()), pathsAfterBaseline);
        String reviewDiff = workspace.getGit().reviewDiff(workspace.getCloneDir(),
                workspace.getBaselineCommit(), changedPaths);
        writeText(workspace, "review.diff", reviewDiff == null ? "" : reviewDiff);
        writeText(workspace, "changed-paths.txt", String.join("\n", changedPaths));

        // ------------------------------------------------------------------
        // Independent acceptance verification
        // ------------------------------------------------------------------
        BuildTestEvidence acceptance;
        try {
            acceptance = buildRunner.run(workspace.getCloneDir(), runTaskId + "-acceptance", buildTimeoutSeconds);
        } catch (Exception e) {
            acceptance = null;
            log("ACCEPTANCE task=" + runTaskId + " failed to execute: " + e.getMessage());
        }
        writeEvidence(workspace, "acceptance-evidence.txt", acceptance);
        log("ACCEPTANCE task=" + runTaskId + " " + (acceptance == null ? "MISSING" : acceptance.summary()));

        AcceptanceEvaluator.Decision decision = AcceptanceEvaluator.evaluate(baseline, acceptance, changedPaths);
        writeText(workspace, "acceptance-decision.txt", decision.describe() + "\n");

        if (!decision.isAccepted()) {
            return finishRejected(runTaskId, "acceptance rejected: " + String.join("; ", decision.getReasons()),
                    sourceRepository, workspace, baseline, acceptance, changedPaths,
                    decision.getNewFailures(), true, executionId, sourceHeadBefore, sourceStatusBefore);
        }

        // ------------------------------------------------------------------
        // Commit only after acceptance, inside the disposable clone
        // ------------------------------------------------------------------
        Map<String, String> trailers = new LinkedHashMap<>();
        trailers.put("EVO-SelfDev-Task", runTaskId);
        trailers.put("EVO-SelfDev-Source", sourceRepository.getAbsolutePath());
        trailers.put("EVO-SelfDev-Baseline", workspace.getBaselineCommit());
        trailers.put("EVO-SelfDev-Execution", executionId == null ? "unknown" : executionId);
        SupervisorGit.GitResult commit = workspace.getGit().commitPaths(workspace.getCloneDir(),
                changedPaths, "SELF-DEV: " + truncate(instruction, 120), trailers);
        if (!commit.isSuccess()) {
            return finishRejected(runTaskId, "accepted change could not be committed: "
                            + commit.describe() + " " + commit.getOutput(),
                    sourceRepository, workspace, baseline, acceptance, changedPaths,
                    decision.getNewFailures(), true, executionId, sourceHeadBefore, sourceStatusBefore);
        }
        String acceptanceCommit = workspace.headCommit();
        log("COMMITTED task=" + runTaskId + " commit=" + acceptanceCommit);

        Outcome outcome = new Outcome(runTaskId, true, "accepted and committed",
                sourceRepository.getAbsolutePath(), workspace.getId(),
                workspace.getCloneDir().getAbsolutePath(), workspace.getBaselineCommit(),
                acceptanceCommit, changedPaths, baseline.summary(),
                acceptance == null ? "" : acceptance.summary(), decision.getNewFailures(),
                false, sourceIntegrityOk, executionId);
        writeOutcome(workspace, outcome);
        return outcome;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private File resolveSourceRepository(Map<String, Object> metadata) {
        if (metadata != null) {
            Object configured = metadata.get("sourceRepository");
            if (configured instanceof String text && !text.isBlank()) {
                return new File(text.trim());
            }
        }
        return RepositoryIdentity.configuredSourceRepository();
    }

    private long resolveTaskTimeout(Map<String, Object> metadata) {
        if (metadata != null) {
            Object configured = metadata.get("timeoutSeconds");
            if (configured instanceof Number number && number.longValue() > 0) {
                return number.longValue();
            }
            if (configured instanceof String text) {
                try {
                    long parsed = Long.parseLong(text.trim());
                    if (parsed > 0) {
                        return parsed;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return taskTimeoutSeconds;
    }

    private boolean sourceIntegrityUnchanged(File sourceRepository, String headBefore,
                                             List<String> statusBefore) {
        String headAfter = SupervisorGit.inspectHeadCommit(sourceRepository);
        List<String> statusAfter = SupervisorGit.inspectStatusPorcelain(sourceRepository);
        return headBefore != null && headBefore.equals(headAfter) && statusBefore.equals(statusAfter);
    }

    /**
     * Changes attributable to EVO: paths present after the task but not already
     * produced by the baseline verification build (e.g. ignored/untracked build
     * outputs).
     */
    static List<String> effectiveChanges(List<String> after, List<String> before) {
        java.util.Set<String> baseline = new java.util.HashSet<>(before == null ? List.of() : before);
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        for (String path : after == null ? List.<String>of() : after) {
            if (path != null && !path.isBlank() && !baseline.contains(path)) {
                result.add(path);
            }
        }
        return new ArrayList<>(result);
    }

    private Outcome finishRejected(String taskId, String reason, File sourceRepository,
                                   SelfDevWorkspace workspace, BuildTestEvidence baseline,
                                   BuildTestEvidence acceptance, List<String> changedPaths,
                                   Set<String> newFailures, boolean rollback,
                                   String executionId, String sourceHeadBefore,
                                   List<String> sourceStatusBefore) {
        boolean rolledBack = false;
        if (rollback && workspace != null) {
            rolledBack = workspace.rollback();
        }
        boolean sourceIntegrityOk = sourceHeadBefore == null
                || sourceIntegrityUnchanged(sourceRepository, sourceHeadBefore, sourceStatusBefore);
        log("REJECTED task=" + taskId + " reason=" + reason + " rollback=" + rolledBack
                + " sourceIntegrity=" + sourceIntegrityOk);
        Outcome outcome = reject(taskId, reason,
                sourceRepository == null ? null : sourceRepository.getAbsolutePath(),
                workspace, changedPaths, baseline, acceptance, newFailures, rolledBack,
                sourceIntegrityOk, executionId);
        if (workspace != null) {
            writeOutcome(workspace, outcome);
        }
        return outcome;
    }

    private static Outcome reject(String taskId, String reason, String sourceRepository,
                                  SelfDevWorkspace workspace, List<String> changedPaths,
                                  BuildTestEvidence baseline, BuildTestEvidence acceptance,
                                  Set<String> newFailures, boolean rollbackPerformed,
                                  boolean sourceIntegrityOk, String executionId) {
        return new Outcome(taskId, false, reason, sourceRepository,
                workspace == null ? null : workspace.getId(),
                workspace == null ? null : workspace.getCloneDir().getAbsolutePath(),
                workspace == null ? null : workspace.getBaselineCommit(),
                null, changedPaths,
                baseline == null ? null : baseline.summary(),
                acceptance == null ? null : acceptance.summary(),
                newFailures, rollbackPerformed, sourceIntegrityOk, executionId);
    }

    private void writeEvidence(SelfDevWorkspace workspace, String fileName, BuildTestEvidence evidence) {
        if (workspace == null) {
            return;
        }
        Path target = new File(workspace.getRunDir(), fileName).toPath();
        try {
            if (evidence == null) {
                Files.writeString(target, "status=MISSING\n");
            } else {
                evidence.writeTo(target);
            }
        } catch (IOException e) {
            log("EVIDENCE_WRITE_FAILED " + fileName + ": " + e.getMessage());
        }
    }

    private void writeOutcome(SelfDevWorkspace workspace, Outcome outcome) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> entry : outcome.toMap().entrySet()) {
            sb.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
        }
        writeText(workspace, "result.properties", sb.toString());
    }

    private void writeText(SelfDevWorkspace workspace, String fileName, String content) {
        if (workspace == null) {
            return;
        }
        try {
            Files.writeString(new File(workspace.getRunDir(), fileName).toPath(),
                    content == null ? "" : content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log("WRITE_FAILED " + fileName + ": " + e.getMessage());
        }
    }

    private void cancelQuietly(String executionId, String reason) {
        if (executionId == null || delivery == null) {
            return;
        }
        try {
            delivery.cancel(executionId, reason);
            log("CANCELLED execution=" + executionId + " reason=" + reason);
        } catch (Exception e) {
            log("CANCEL_FAILED execution=" + executionId + ": " + e.getMessage());
        }
    }

    private void log(String message) {
        String line = "[" + Instant.now() + "] " + message;
        System.out.println("[SELF-DEV][SUPERVISOR] " + message);
        if (baseDir == null) {
            return;
        }
        File runDir = new File(baseDir, "self-dev-run");
        try {
            Files.createDirectories(runDir.toPath());
            Files.writeString(new File(runDir, "lifecycle.log").toPath(), line + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }

    private static long longProperty(String name, long defaultValue) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String singleLine = value.replace('\n', ' ').replace('\r', ' ').trim();
        return singleLine.length() <= max ? singleLine : singleLine.substring(0, max);
    }
}
