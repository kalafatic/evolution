package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Supervisor-owned persistent SELF-DEV session engine.
 *
 * <p>ONE SESSION → ONE SANDBOX → MANY ITERATIONS → LOCAL ACCEPTED COMMITS →
 * USER DECISION → OPTIONAL PUSH.</p>
 *
 * <p>The engine owns the persistent clone, the durable state transitions, the
 * iteration lifecycle, baseline/acceptance verification, local commits,
 * iteration-scoped rollback, command handling and event publication. EVO only
 * develops inside the assigned workspace.</p>
 */
public final class SelfDevSessionEngine {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long POLL_INTERVAL_MS = 1000L;

    /** Build/test runner seam (production implementation delegates to ProcessRunner). */
    public interface BuildRunner {
        BuildTestEvidence run(File workspace, String taskId, long timeoutSeconds) throws Exception;
    }

    private final SelfDevSession session;
    private final EventJournal journal;
    private final CommandStore commands;
    private final BuildRunner buildRunner;
    private final TeipDelivery delivery;
    private final AutonomyCoordinator autonomy;
    private final DeploymentLifecycle deployment;
    private final Object lock = new Object();

    private volatile SelfDevWorkspace workspace;
    private volatile Thread loopThread;
    private volatile boolean stopRequested;
    private volatile boolean pauseRequested;
    private volatile boolean cancelRequested;
    private volatile String activeExecutionId;
    private volatile String activeIterationId;
    private volatile String activeBacklogTaskId;
    private volatile String activeObjective;
    private volatile long sessionStartedAt;
    private volatile long iterationStartedAt;
    private volatile Map<String, Object> pendingIteration;
    private volatile BuildTestEvidence lastAcceptanceEvidence;
    private volatile DeploymentLifecycle.Deployment activeDeployment;
    private volatile SessionLock sessionLock;
    private volatile boolean ownershipDenied;
    /**
     * Set once the iteration has stopped/replaced the running EVO. Rejection then
     * restores the last accepted deployment; rejections that happen before the
     * stop (scope, integrity, delivery) must not restart an unchanged EVO.
     */
    private volatile boolean deploymentReplacedThisIteration;

    public SelfDevSessionEngine(SelfDevSession session, EventJournal journal,
                                CommandStore commands, BuildRunner buildRunner,
                                TeipDelivery delivery) {
        this(session, journal, commands, buildRunner, delivery, null, null);
    }

    public SelfDevSessionEngine(SelfDevSession session, EventJournal journal,
                                CommandStore commands, BuildRunner buildRunner,
                                TeipDelivery delivery, EvoPlanner planner) {
        this(session, journal, commands, buildRunner, delivery, planner, null);
    }

    public SelfDevSessionEngine(SelfDevSession session, EventJournal journal,
                                CommandStore commands, BuildRunner buildRunner,
                                TeipDelivery delivery, EvoPlanner planner,
                                DeploymentLifecycle deployment) {
        this.session = session;
        this.journal = journal;
        this.commands = commands;
        this.buildRunner = buildRunner;
        this.delivery = delivery;
        this.deployment = deployment;
        this.autonomy = new AutonomyCoordinator(session, journal, planner);
        this.sessionStartedAt = parseCreatedAt(session.getCreatedAt());
        this.pendingIteration = loadPendingIteration();
        if (session.getWorkspacePath() != null) {
            try {
                this.workspace = SelfDevWorkspace.attach(session.getSessionDir(),
                        session.getSourceRepository() == null ? null
                                : new File(session.getSourceRepository()),
                        session.getBaselineCommit());
            } catch (Exception e) {
                System.err.println("[SELF-DEV][SESSION] Could not attach workspace: " + e.getMessage());
            }
        }
    }

    public SelfDevSession getSession() {
        return session;
    }

    public EventJournal getJournal() {
        return journal;
    }

    public File getSessionDir() {
        return session.getSessionDir();
    }

    public boolean isAlive() {
        Thread thread = loopThread;
        return thread != null && thread.isAlive();
    }

    /** Starts the engine thread. Recovery never calls this automatically. */
    public synchronized void start() {
        if (isAlive()) {
            return;
        }
        if (session.stateEnum().isTerminal()) {
            return;
        }
        if (sessionLock == null) {
            try {
                sessionLock = SessionLock.tryAcquire(session.getSessionDir());
            } catch (Exception e) {
                ownershipDenied = true;
                journal.append(SessionEventType.SESSION_FAILED, "ERROR",
                        "Could not acquire the session lock: " + e.getMessage(),
                        null, null, null, null);
                return;
            }
            if (sessionLock == null) {
                ownershipDenied = true;
                journal.append(SessionEventType.ILLEGAL_TRANSITION, "WARNING",
                        "Session is owned by another Supervisor process; not starting",
                        null, null, null, null);
                return;
            }
        }
        ownershipDenied = false;
        stopRequested = false;
        pauseRequested = false;
        cancelRequested = false;
        loopThread = new Thread(this::initializeAndLoop, "selfdev-session-" + session.getSessionId());
        loopThread.setDaemon(true);
        loopThread.start();
    }

    /** Starts a thread if the session is in a state that may schedule work. */
    public synchronized void ensureRunning() {
        if (isAlive()) {
            return;
        }
        SessionState state = session.stateEnum();
        if (state == SessionState.READY || state == SessionState.PAUSED) {
            start();
        }
    }

    /**
     * Requests a cooperative shutdown of this engine. The engine stops at the
     * next safe checkpoint; an in-flight iteration is rolled back. The caller
     * may then wait with {@link #awaitTermination(long)}.
     */
    public void requestStop() {
        stopRequested = true;
        autonomy.cancel();
        wake();
    }

    /** Waits for the engine thread to finish, bounded by the timeout. */
    public void awaitTermination(long timeoutMillis) {
        Thread thread = loopThread;
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(Math.max(0L, timeoutMillis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // Initialization and loop
    // ------------------------------------------------------------------

    private void initializeAndLoop() {
        try {
            if (workspace != null && session.getBaselineCommit() != null
                    && !session.getBaselineCommit().isBlank()) {
                // Restarted/resumed session: reuse the persistent workspace, never re-init.
                runLoop();
                return;
            }
            initialize();
            runLoop();
        } catch (Throwable t) {
            failSession("Session engine failed: " + t.getMessage(), t);
        } finally {
            releaseSessionLock();
        }
    }

    private synchronized void releaseSessionLock() {
        SessionLock held = sessionLock;
        sessionLock = null;
        if (held != null) {
            held.close();
        }
    }

    private void initialize() throws Exception {
        transition(SessionState.INITIALIZING, "session start");
        RepositoryIdentity.Validation validation =
                RepositoryIdentity.validate(new File(session.getSourceRepository()));
        if (!validation.isValid()) {
            failSession("Source repository validation failed: " + validation.getReason(), null);
            return;
        }
        session.setSourceRepository(validation.getSource().getAbsolutePath());
        session.setSourceHeadAtStart(SupervisorGit.inspectHeadCommit(validation.getSource()));
        session.save();

        transition(SessionState.CLONING, "cloning source repository");
        SelfDevWorkspace created = SelfDevWorkspace.createIn(session.getSessionDir(), validation.getSource());
        this.workspace = created;
        session.setWorkspacePath(created.getCloneDir().getAbsolutePath());
        session.setBaselineCommit(created.getBaselineCommit());
        session.setLastAcceptedCommit(created.getBaselineCommit());
        session.setBranch(created.getGit().currentBranch(created.getCloneDir()));
        session.save();
        journal.append(SessionEventType.WORKSPACE_CREATED, "INFO",
                "Persistent session workspace created", null, null, null,
                EventJournal.details("workspace", created.getCloneDir().getAbsolutePath(),
                        "baseline", created.getBaselineCommit(),
                        "source", validation.getSource().getAbsolutePath()));

        transition(SessionState.BASELINE_BUILD, "baseline verification");
        journal.append(SessionEventType.BASELINE_STARTED, "INFO",
                "Baseline build started", null, null, null, null);
        BuildTestEvidence baseline = buildRunner.run(created.getCloneDir(),
                session.getSessionId() + "-baseline", session.getLimits().getMaxIterationDurationSeconds());
        writeEvidence(new File(session.getSessionDir(), "evidence"), "baseline-evidence.txt", baseline);
        transition(SessionState.BASELINE_TEST, "baseline tests");
        if (baseline == null || baseline.isUnknown() || !baseline.areTestsExecuted()) {
            failSession("Baseline verification did not produce build and test evidence", null);
            return;
        }
        if (!baseline.isBuildSuccess()) {
            // A killed/aborted reactor (e.g. a per-module test timeout) can finish the
            // process and emit reports for only the modules it reached. Such a baseline
            // omits later modules' pre-existing failures, which would then be
            // misclassified as new failures on every later build. A valid baseline must
            // have completed the reactor successfully (pre-existing test failures are
            // tolerated by the test-failure-ignore flag and recorded as known failures).
            failSession("Baseline verification build did not complete successfully: "
                    + baseline.summary(), null);
            return;
        }
        List<String> baselineProblems = baseline.validationProblems();
        if (!baselineProblems.isEmpty()) {
            failSession("Baseline verification evidence is incomplete: "
                    + String.join("; ", baselineProblems), null);
            return;
        }
        session.setBaselineFailures(new ArrayList<>(baseline.getFailingTests()));
        session.setLastAcceptedFailures(new ArrayList<>(baseline.getFailingTests()));
        session.setBaselineOutcomes(outcomeStrings(baseline));
        session.setLastAcceptedOutcomes(outcomeStrings(baseline));
        session.save();
        journal.append(SessionEventType.BASELINE_COMPLETED, "INFO",
                "Baseline verified: " + baseline.summary(), null, null, null,
                EventJournal.details("testsRun", baseline.getTestsRun(),
                        "failures", baseline.getFailures(), "errors", baseline.getErrors(),
                        "failingTests", new ArrayList<>(baseline.getFailingTests())));

        // The EVO that handed control over remains the executor until the first
        // completed iteration. The required lifecycle order is task → implementation
        // → completion → stop EVO → build → deploy → start → verify, so the
        // handover process is not stopped here.
        transition(SessionState.READY, "baseline complete");
        journal.append(SessionEventType.LOOP_STARTED, "INFO",
                "Development loop started", null, null, null, null);
    }

    private void runLoop() throws Exception {
        while (true) {
            SessionState state = session.stateEnum();
            if (stopRequested) {
                stopSession("stop requested");
                return;
            }
            if (state == SessionState.PAUSED) {
                pausedWait();
                continue;
            }
            if (state == SessionState.AWAITING_USER_DECISION
                    || state == SessionState.RECOVERY_REQUIRED
                    || state == SessionState.STOPPED
                    || state == SessionState.FAILED
                    || state == SessionState.COMPLETED) {
                return;
            }
            if (state == SessionState.ITERATION_ACCEPTED || state == SessionState.ITERATION_REJECTED) {
                try {
                    transition(SessionState.READY, "iteration complete");
                } catch (IllegalStateException e) {
                    // A concurrent PAUSE/STOP command may have reached a checkpoint
                    // first; honor it instead of failing the session.
                    SessionState now = session.stateEnum();
                    if (now == SessionState.STOPPING || now == SessionState.STOPPED) {
                        stopSession("stop requested");
                        return;
                    }
                    if (now == SessionState.PAUSED || now == SessionState.PAUSING) {
                        pauseAtCheckpoint();
                        return;
                    }
                    throw e;
                }
                continue;
            }
            if (state != SessionState.READY) {
                return;
            }
            String termination = evaluateLimits();
            if (termination != null) {
                terminateForLimit(termination);
                return;
            }
            Map<String, Object> task;
            synchronized (lock) {
                task = nextTask();
            }
            Map<String, Object> autonomyTask = null;
            if (task == null && autonomy.isEnabled()) {
                DevelopmentTask selected = autonomy.cycle(
                        workspace == null ? null : workspace.getCloneDir());
                if (stopRequested) {
                    stopSession("stop requested");
                    return;
                }
                if (pauseRequested) {
                    pauseAtCheckpoint();
                    continue;
                }
                if (selected != null) {
                    autonomyTask = autonomy.toTaskPayload(selected);
                }
                // A user-submitted task always takes precedence over autonomous work.
                synchronized (lock) {
                    Map<String, Object> queued = nextTask();
                    if (queued != null) {
                        task = queued;
                    }
                }
                if (task == null) {
                    task = autonomyTask;
                }
            }
            if (task == null) {
                if (autonomy.isEnabled()) {
                    enterAutonomousWaiting();
                    return;
                }
                synchronized (lock) {
                    lock.wait(2000);
                }
                continue;
            }
            runIteration(task);
            if (pauseRequested) {
                pauseAtCheckpoint();
            }
            if (stopRequested) {
                stopSession("stop requested");
                return;
            }
            state = session.stateEnum();
            if (state == SessionState.AWAITING_USER_DECISION) {
                return;
            }
        }
    }

    private Map<String, Object> nextTask() {
        if (session.getTaskQueue().isEmpty()) {
            return null;
        }
        Map<String, Object> task = session.getTaskQueue().remove(0);
        try {
            session.save();
        } catch (IOException e) {
            journal.append(SessionEventType.COMMAND_FAILED, "WARNING",
                    "Failed to persist task queue: " + e.getMessage(), null, null, null, null);
        }
        return task;
    }

    private String evaluateLimits() {
        SessionLimits limits = session.getLimits();
        if (!limits.isIterationsUnlimited()
                && session.getIterationCounter() >= limits.getMaxIterations()) {
            return "Maximum iterations reached (" + limits.getMaxIterations() + ")";
        }
        if (!limits.isDurationUnlimited()
                && (System.currentTimeMillis() - sessionStartedAt) / 1000L
                >= limits.getMaxSessionDurationSeconds()) {
            return "Maximum session duration reached ("
                    + limits.getMaxSessionDurationSeconds() + "s)";
        }
        if (session.getConsecutiveFailures() >= limits.getMaxConsecutiveFailures()) {
            return "Maximum consecutive failures reached ("
                    + limits.getMaxConsecutiveFailures() + ")";
        }
        return null;
    }

    private void terminateForLimit(String reason) {
        session.setTerminationReason(reason);
        journal.append(SessionEventType.LIMIT_REACHED, "WARNING", reason, null, null, null, null);
        transition(SessionState.AWAITING_USER_DECISION, reason);
        journal.append(SessionEventType.USER_DECISION_REQUIRED, "INFO",
                "Session stopped scheduling iterations: " + reason, null, null, null, null);
        session.saveQuietly();
    }

    private void pauseAtCheckpoint() {
        pauseRequested = false;
        if (session.stateEnum() == SessionState.PAUSED) {
            return;
        }
        try {
            transition(SessionState.PAUSING, "pause requested");
            transition(SessionState.PAUSED, "paused at safe checkpoint");
            journal.append(SessionEventType.SESSION_PAUSED, "INFO",
                    "Session paused; accepted commits preserved", null, null, null, null);
        } catch (Exception e) {
            journal.append(SessionEventType.COMMAND_FAILED, "WARNING",
                    "Pause failed: " + e.getMessage(), null, null, null, null);
        }
    }

    private void pausedWait() {
        synchronized (lock) {
            try {
                lock.wait(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Autonomous mode has no eligible task. The session enters an explicit
     * waiting state; it never fabricates work and never pushes.
     */
    private void enterAutonomousWaiting() {
        String reason = autonomy.waitingReason();
        if (reason == null || reason.isBlank()) {
            reason = "No eligible development task is available";
        }
        try {
            transition(SessionState.AWAITING_USER_DECISION, reason);
            journal.append(SessionEventType.USER_DECISION_REQUIRED, "INFO",
                    "Autonomous development is waiting for new evidence or a user task: "
                            + reason, null, null, null,
                    EventJournal.details("waitingReason", reason,
                            "backlog", autonomy.status().get("backlogCounts")));
            session.saveQuietly();
        } catch (IllegalStateException e) {
            SessionState now = session.stateEnum();
            if (now == SessionState.STOPPING || now == SessionState.STOPPED) {
                stopSession("stop requested");
            } else if (now == SessionState.PAUSED || now == SessionState.PAUSING) {
                pauseAtCheckpoint();
            } else {
                journal.append(SessionEventType.ILLEGAL_TRANSITION, "WARNING",
                        "Could not enter autonomous waiting state: " + e.getMessage(),
                        null, null, null, null);
            }
        }
    }

    // ------------------------------------------------------------------
    // Iteration lifecycle
    // ------------------------------------------------------------------

    private void runIteration(Map<String, Object> task) {
        String iterationId = "it-" + (session.getIterationCounter() + 1) + "-"
                + UUID.randomUUID().toString().substring(0, 8);
        activeIterationId = iterationId;
        activeDeployment = null;
        deploymentReplacedThisIteration = false;
        iterationStartedAt = System.currentTimeMillis();
        session.incrementIterationCounter();
        session.setLastIterationId(iterationId);
        session.saveQuietly();
        File iterationDir = new File(session.getSessionDir(), "iterations/" + iterationId);
        iterationDir.mkdirs();

        String objective = stringValue(task.get("objective"));
        String baseCommit = session.getLastAcceptedCommit();
        activeObjective = objective;
        String backlogTaskId = stringValue(task.get("backlogTaskId"));
        activeBacklogTaskId = backlogTaskId;
        if (backlogTaskId != null) {
            autonomy.markInProgress(backlogTaskId, iterationId);
        }
        try {
            transition(SessionState.TASK_PREPARATION, "prepare iteration " + iterationId);
            journal.append(SessionEventType.ITERATION_STARTED, "INFO",
                    "Iteration started", iterationId, null, null,
                    EventJournal.details("objective", objective, "baseCommit", baseCommit));
            writeJson(new File(iterationDir, "task.json"), task);

            if (!ensureCleanAt(baseCommit)) {
                rejectIteration(iterationId, iterationDir, "workspace was not at the last accepted commit",
                        null, List.of(), null, Set.of());
                return;
            }
            List<String> preDeliveryStatus = workspace.getGit().changedPaths(workspace.getCloneDir());
            journal.append(SessionEventType.TASK_PREPARED, "INFO",
                    "Task prepared and delivered to the executor", iterationId, null, null,
                    EventJournal.details("objective", objective));

            transition(SessionState.TASK_DELIVERY, "deliver iteration " + iterationId);
            String correlationId = session.getSessionId() + "-" + iterationId + "-" + UUID.randomUUID();
            String deliveryInstruction = stringValue(task.get("instruction"));
            if (deliveryInstruction == null || deliveryInstruction.isBlank()) {
                deliveryInstruction = objective;
            }
            TeipDelivery.Submission submission;
            try {
                submission = delivery.submit(workspace.getCloneDir(),
                        new File(session.getSourceRepository()), deliveryInstruction, correlationId);
            } catch (Exception e) {
                rejectIteration(iterationId, iterationDir, "TEIP delivery failed: " + e.getMessage(),
                        null, List.of(), null, Set.of());
                return;
            }
            activeExecutionId = submission.executionId();
            journal.append(SessionEventType.TASK_DELIVERED, "INFO",
                    "Task delivered to EVO", iterationId, null, submission.executionId(),
                    EventJournal.details("executionId", submission.executionId(),
                            "correlationId", submission.correlationId()));
            writeJson(new File(iterationDir, "delivery.json"), Map.of(
                    "executionId", submission.executionId(),
                    "correlationId", submission.correlationId()));

            transition(SessionState.WAITING_FOR_EVO, "waiting for EVO");
            PollOutcome poll = pollExecution(iterationId);
            if (!poll.completed) {
                cancelQuietly(activeExecutionId, poll.reason);
                rejectIteration(iterationId, iterationDir, poll.reason, null, List.of(), null, Set.of());
                return;
            }
            journal.append(SessionEventType.EVO_COMPLETED, "INFO",
                    "EVO reported completion", iterationId, null, activeExecutionId, null);

            transition(SessionState.VERIFYING, "verifying iteration " + iterationId);
            journal.append(SessionEventType.VERIFICATION_STARTED, "INFO",
                    "Supervisor verification started", iterationId, null, null, null);

            String head = workspace.headCommit();
            if (head == null || !head.equals(baseCommit)) {
                rejectIteration(iterationId, iterationDir,
                        "workspace integrity violation: EVO created or moved a Git commit",
                        null, List.of(), null, Set.of());
                return;
            }
            if (!sourceUnchanged()) {
                rejectIteration(iterationId, iterationDir,
                        "source repository integrity violation: the source checkout changed",
                        null, List.of(), null, Set.of());
                return;
            }

            List<String> changedPaths = effectiveChanges(
                    workspace.getGit().changedPaths(workspace.getCloneDir()), preDeliveryStatus);
            String reviewedDiff = workspace.getGit().reviewDiff(workspace.getCloneDir(),
                    baseCommit, changedPaths);
            writeText(new File(iterationDir, "review.diff"), reviewedDiff == null ? "" : reviewedDiff);
            writeText(new File(session.getSessionDir(), "reviews/" + iterationId + ".diff"),
                    reviewedDiff == null ? "" : reviewedDiff);

            DevelopmentTask scopedTask = backlogTaskId == null ? null
                    : autonomy.task(backlogTaskId);
            TaskScopeValidator.Result scope = TaskScopeValidator.validate(scopedTask, changedPaths);
            if (!scope.allowed()) {
                rejectIteration(iterationId, iterationDir,
                        "changed paths outside the approved task scope: "
                                + scope.violations(),
                        null, changedPaths, reviewedDiff, Set.of());
                return;
            }

            BuildTestEvidence acceptance;
            DeploymentLifecycle.Deployment runningDeployment = null;
            if (deployment != null && deployment.isEnabled()) {
                try {
                    // The process lifecycle is Supervisor-owned from this point on.
                    deploymentReplacedThisIteration = true;
                    deployment.stopEvo(session.evoHint());
                    if (session.evoHint() != null) {
                        session.clearEvoHandover();
                        session.saveQuietly();
                    }
                    journal.append(SessionEventType.BUILD_COMPLETED, "INFO",
                            "EVO stopped; Supervisor build/deploy/start in progress",
                            iterationId, null, null, null);
                    DeploymentLifecycle.Deployment prepared = deployment.buildAndDeploy(
                            workspace.getCloneDir(), iterationId,
                            session.getLimits().getMaxIterationDurationSeconds());
                    runningDeployment = deployment.startAndVerify(prepared, 120L);
                    activeDeployment = runningDeployment;
                    acceptance = runningDeployment.evidence();
                    journal.append(SessionEventType.BUILD_COMPLETED, "INFO",
                            "Supervisor stop/build/deploy/start/verify completed",
                            iterationId, null, null,
                            EventJournal.details("deploymentId",
                                    runningDeployment.deploymentId(),
                                    "product", runningDeployment.productDir().getAbsolutePath(),
                                    "port", runningDeployment.port()));
                } catch (Exception e) {
                    rejectIteration(iterationId, iterationDir,
                            "Supervisor stop/build/deploy/start/verify failed: "
                                    + e.getMessage(),
                            null, changedPaths, reviewedDiff, Set.of());
                    return;
                }
            } else {
                try {
                    acceptance = buildRunner.run(workspace.getCloneDir(),
                            session.getSessionId() + "-" + iterationId + "-acceptance",
                            session.getLimits().getMaxIterationDurationSeconds());
                } catch (Exception e) {
                    acceptance = null;
                }
            }
            writeEvidence(iterationDir, "acceptance-evidence.txt", acceptance);
            journal.append(SessionEventType.BUILD_COMPLETED, "INFO",
                    "Acceptance build completed: "
                            + (acceptance == null ? "MISSING" : acceptance.summary()),
                    iterationId, null, null, null);
            if (acceptance != null && acceptance.areTestsExecuted()) {
                journal.append(SessionEventType.TESTS_COMPLETED, "INFO",
                        "Acceptance tests: run=" + acceptance.getTestsRun()
                                + ", failures=" + acceptance.getFailures()
                                + ", errors=" + acceptance.getErrors(),
                        iterationId, null, null, null);
            }

            Map<String, String> referenceOutcomes = referenceOutcomes();
            AcceptanceEvaluator.Decision decision = referenceOutcomes.isEmpty()
                    ? AcceptanceEvaluator.evaluateWithKnownFailures(
                            knownFailures(), acceptance, changedPaths)
                    : AcceptanceEvaluator.evaluateOutcomes(
                            referenceOutcomes, acceptance, changedPaths);
            AcceptanceCriteria criteria = AcceptanceCriteria.fromMap(task);
            AcceptanceCriteria.Evaluation criteriaEval = criteria.evaluate(
                    workspace.getCloneDir(), changedPaths, reviewedDiff);
            writeText(new File(iterationDir, "decision.txt"), decision.describe()
                    + "\ncriteria=" + criteriaEval.getReasons() + "\n");

            if (!decision.isAccepted() || (!criteriaEval.isPassed() && !criteriaEval.isManualRequired())) {
                List<String> reasons = new ArrayList<>(decision.getReasons());
                reasons.addAll(criteriaEval.getReasons());
                rejectIteration(iterationId, iterationDir,
                        "acceptance rejected: " + String.join("; ", reasons),
                        acceptance, changedPaths, reviewedDiff, decision.getNewFailures());
                return;
            }
            if (backlogTaskId != null && autonomy.isEnabled()) {
                TaskEvidenceVerifier.Outcome evidenceOutcome =
                        autonomy.verifyEvidenceResolved(backlogTaskId, workspace.getCloneDir(),
                                acceptance);
                if (evidenceOutcome == TaskEvidenceVerifier.Outcome.STILL_PRESENT) {
                    rejectIteration(iterationId, iterationDir,
                            "task evidence is still present after the change;"
                                    + " the reported problem was not resolved",
                            acceptance, changedPaths, reviewedDiff, decision.getNewFailures());
                    return;
                }
            }
            if (criteriaEval.isManualRequired()) {
                pendingIteration = new LinkedHashMap<>();
                pendingIteration.put("iterationId", iterationId);
                pendingIteration.put("baseCommit", baseCommit);
                pendingIteration.put("changedPaths", changedPaths);
                pendingIteration.put("objective", objective);
                pendingIteration.put("backlogTaskId", backlogTaskId);
                pendingIteration.put("reasons", criteriaEval.getReasons());
                pendingIteration.put("acceptance", acceptance == null ? null : acceptance.summary());
                pendingIteration.put("newFailures", new ArrayList<>(decision.getNewFailures()));
                pendingIteration.put("executionId", activeExecutionId);
                writeJson(new File(iterationDir, "pending.json"), pendingIteration);
                transition(SessionState.AWAITING_USER_DECISION,
                        "manual acceptance required for " + iterationId);
                journal.append(SessionEventType.USER_DECISION_REQUIRED, "INFO",
                        "Manual acceptance required: " + criteriaEval.getReasons(),
                        iterationId, null, null, null);
                return;
            }

            transition(SessionState.ACCEPTING, "accepting iteration " + iterationId);
            transition(SessionState.COMMITTING, "committing iteration " + iterationId);
            Map<String, String> trailers = new LinkedHashMap<>();
            trailers.put("EVO-SelfDev-Session", session.getSessionId());
            trailers.put("EVO-SelfDev-Iteration", iterationId);
            trailers.put("EVO-SelfDev-Source", session.getSourceRepository());
            trailers.put("EVO-SelfDev-Baseline", session.getBaselineCommit());
            SupervisorGit.GitResult commit = workspace.getGit().commitPaths(
                    workspace.getCloneDir(), changedPaths,
                    "SELF-DEV: " + truncate(objective, 120), trailers);
            if (!commit.isSuccess()) {
                rejectIteration(iterationId, iterationDir,
                        "accepted change could not be committed: " + commit.describe()
                                + " " + commit.getOutput(),
                        acceptance, changedPaths, reviewedDiff, decision.getNewFailures());
                return;
            }
            String commitHash = workspace.headCommit();
            session.setLastAcceptedCommit(commitHash);
            session.setLastAcceptedFailures(acceptance == null
                    ? new ArrayList<>()
                    : new ArrayList<>(acceptance.getFailingTests()));
            session.setLastAcceptedOutcomes(acceptance == null
                    ? new LinkedHashMap<>() : outcomeStrings(acceptance));
            session.incrementAcceptedIterations();
            session.setConsecutiveFailures(0);
            session.saveQuietly();
            lastAcceptanceEvidence = acceptance;
            if (backlogTaskId != null) {
                autonomy.recordAccepted(backlogTaskId, iterationId);
            }
            if (runningDeployment != null) {
                try {
                    deployment.recordAccepted(runningDeployment, commitHash);
                } catch (Exception e) {
                    journal.append(SessionEventType.RECOVERY_FAILED, "WARNING",
                            "Accepted deployment record could not be written: "
                                    + e.getMessage(), iterationId, null, null, null);
                }
            }

            Map<String, Object> record = iterationRecord(iterationId, objective, baseCommit,
                    commitHash, "ACCEPTED", changedPaths, decision, criteria, acceptance);
            record.put("executionId", activeExecutionId);
            record.put("backlogTaskId", backlogTaskId);
            if (runningDeployment != null) {
                record.put("deploymentId", runningDeployment.deploymentId());
                record.put("deploymentPort", runningDeployment.port());
                record.put("deploymentProduct",
                        runningDeployment.productDir().getAbsolutePath());
            }
            writeJson(new File(iterationDir, "record.json"), record);
            journal.append(SessionEventType.ITERATION_ACCEPTED, "INFO",
                    "Iteration accepted", iterationId, null, null,
                    EventJournal.details("commit", commitHash, "changedPaths", changedPaths));
            journal.append(SessionEventType.COMMIT_CREATED, "INFO",
                    "Local commit created in the session workspace", iterationId, null, null,
                    EventJournal.details("commit", commitHash));

            transition(SessionState.ITERATION_ACCEPTED, "iteration accepted");
            if (evaluateLimits() != null) {
                terminateForLimit(evaluateLimits());
            }
        } catch (Throwable t) {
            if (backlogTaskId != null) {
                autonomy.recordRejected(backlogTaskId, iterationId,
                        "iteration failed: " + t.getMessage());
            }
            failSession("Iteration " + iterationId + " failed: " + t.getMessage(), t);
        } finally {
            activeIterationId = null;
            activeExecutionId = null;
            activeBacklogTaskId = null;
            activeObjective = null;
        }
    }

    private void rejectIteration(String iterationId, File iterationDir, String reason,
                                 BuildTestEvidence acceptance, List<String> changedPaths,
                                 String reviewedDiff, Set<String> newFailures) {
        try {
            transition(SessionState.ROLLING_BACK, "rollback iteration " + iterationId);
            String baseCommit = session.getLastAcceptedCommit();
            boolean rolledBack = workspace.rollbackTo(baseCommit);
            String head = workspace.headCommit();
            boolean atBase = baseCommit != null && baseCommit.equals(head);
            boolean clean = workspace.getGit().isClean(workspace.getCloneDir());
            if (!rolledBack || !atBase || !clean) {
                journal.append(SessionEventType.RECOVERY_FAILED, "ERROR",
                        "Rollback failed or could not be verified for iteration " + iterationId,
                        iterationId, null, null,
                        EventJournal.details("baseCommit", baseCommit, "head", head,
                                "clean", clean, "reason", reason));
                failSession("Rollback failed; further development is prohibited until recovery", null);
                return;
            }
            session.incrementRollbackCount();
            session.incrementRejectedIterations();
            session.setConsecutiveFailures(session.getConsecutiveFailures() + 1);
            session.saveQuietly();
            String backlogTaskId = activeBacklogTaskId;
            if (backlogTaskId == null && pendingIteration != null) {
                backlogTaskId = stringValue(pendingIteration.get("backlogTaskId"));
            }
            if (backlogTaskId != null) {
                autonomy.recordRejected(backlogTaskId, iterationId, reason);
            }

            Map<String, Object> record = iterationRecord(iterationId,
                    objectiveForRecord(), baseCommit, null, "REJECTED", changedPaths,
                    null, null, acceptance);
            record.put("reason", reason);
            record.put("newFailures", new ArrayList<>(newFailures));
            record.put("executionId", activeExecutionId);
            record.put("backlogTaskId", backlogTaskId);
            if (acceptance != null) {
                record.put("acceptanceEvidence", acceptance.summary());
                record.put("testsRun", acceptance.getTestsRun());
                record.put("failures", acceptance.getFailures());
                record.put("errors", acceptance.getErrors());
            }
            if (activeDeployment != null) {
                record.put("deploymentId", activeDeployment.deploymentId());
                record.put("deploymentPort", activeDeployment.port());
                if (activeDeployment.productDir() != null) {
                    record.put("deploymentProduct",
                            activeDeployment.productDir().getAbsolutePath());
                }
            }
            writeJson(new File(iterationDir, "record.json"), record);
            journal.append(SessionEventType.ROLLBACK_COMPLETED, "WARNING",
                    "Iteration rolled back to the last accepted commit", iterationId, null, null,
                    EventJournal.details("commit", baseCommit));
            journal.append(SessionEventType.ITERATION_REJECTED, "WARNING",
                    "Iteration rejected: " + reason, iterationId, null, null, null);
            transition(SessionState.ITERATION_REJECTED, reason);
            pendingIteration = null;
            File pendingFile = new File(iterationDir, "pending.json");
            if (pendingFile.exists()) {
                pendingFile.delete();
            }
            if (deploymentReplacedThisIteration && deployment != null && deployment.isEnabled()) {
                try {
                    deployment.restoreAndStart(workspace.getCloneDir(), baseCommit,
                            iterationId + "-restore",
                            session.getLimits().getMaxIterationDurationSeconds());
                    journal.append(SessionEventType.SESSION_RECOVERED, "INFO",
                            "Last accepted EVO rebuilt, deployed and restarted after rejection",
                            iterationId, null, null,
                            EventJournal.details("commit", baseCommit));
                } catch (Exception e) {
                    journal.append(SessionEventType.RECOVERY_FAILED, "ERROR",
                            "Last accepted EVO could not be restored: " + e.getMessage(),
                            iterationId, null, null, null);
                    failSession("Last accepted EVO could not be restored: "
                            + e.getMessage(), e);
                    return;
                }
            }
            try {
                String correctiveTaskId = autonomy.recordIterationRejection(
                        iterationId, iterationDir, baseCommit, reason, changedPaths,
                        acceptance, backlogTaskId, objectiveForRecord(),
                        workspace == null ? null : workspace.getCloneDir(),
                        activeDeployment);
                if (correctiveTaskId != null) {
                    journal.append(SessionEventType.TASK_PREPARED, "INFO",
                            "Corrective backlog task prepared for rejected iteration "
                                    + iterationId, iterationId, null, correctiveTaskId,
                            EventJournal.details("taskId", correctiveTaskId,
                                    "rejectionIterationId", iterationId));
                }
            } catch (Exception e) {
                journal.append(SessionEventType.RECOVERY_FAILED, "WARNING",
                        "Could not create corrective task for rejected iteration "
                                + iterationId + ": " + e.getMessage(),
                        iterationId, null, null, null);
            }
            String limit = evaluateLimits();
            if (limit != null) {
                terminateForLimit(limit);
            }
        } catch (Throwable t) {
            failSession("Rollback for iteration " + iterationId + " failed: " + t.getMessage(), t);
        }
    }

    private static final class PollOutcome {
        final boolean completed;
        final String reason;

        PollOutcome(boolean completed, String reason) {
            this.completed = completed;
            this.reason = reason;
        }
    }

    private PollOutcome pollExecution(String iterationId) {
        long timeoutSeconds = session.getLimits().getMaxIterationDurationSeconds();
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        while (true) {
            if (stopRequested) {
                return new PollOutcome(false, "stop requested during iteration");
            }
            if (cancelRequested) {
                cancelRequested = false;
                return new PollOutcome(false, "iteration cancelled by user");
            }
            if (System.currentTimeMillis() >= deadline) {
                return new PollOutcome(false,
                        "iteration timed out after " + timeoutSeconds + "s");
            }
            TeipDelivery.State state;
            try {
                state = delivery.poll(activeExecutionId);
            } catch (Exception e) {
                return new PollOutcome(false, "TEIP polling failed: " + e.getMessage());
            }
            if (state != null && state.isTerminal()) {
                if (state.isCompleted()) {
                    return new PollOutcome(true, "completed");
                }
                return new PollOutcome(false,
                        "EVO reported " + state.status()
                                + (state.message() == null || state.message().isBlank()
                                ? "" : ": " + state.message()));
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new PollOutcome(false, "engine interrupted");
            }
        }
    }

    // ------------------------------------------------------------------
    // Manual acceptance
    // ------------------------------------------------------------------

    private void acceptPendingIteration() throws Exception {
        Map<String, Object> pending = pendingIteration;
        if (pending == null) {
            throw new IllegalStateException("No pending iteration requires manual acceptance");
        }
        String iterationId = stringValue(pending.get("iterationId"));
        String baseCommit = stringValue(pending.get("baseCommit"));
        @SuppressWarnings("unchecked")
        List<String> changedPaths = pending.get("changedPaths") instanceof List<?> list
                ? (List<String>) list : List.of();
        String head = workspace.headCommit();
        if (head == null || !head.equals(baseCommit)) {
            throw new IllegalStateException("Workspace moved since the pending iteration;"
                    + " reject the iteration and retry");
        }
        transition(SessionState.ACCEPTING, "user accepted iteration " + iterationId);
        transition(SessionState.COMMITTING, "committing manually accepted iteration " + iterationId);
        Map<String, String> trailers = new LinkedHashMap<>();
        trailers.put("EVO-SelfDev-Session", session.getSessionId());
        trailers.put("EVO-SelfDev-Iteration", iterationId);
        trailers.put("EVO-SelfDev-Source", session.getSourceRepository());
        trailers.put("EVO-SelfDev-Baseline", session.getBaselineCommit());
        trailers.put("EVO-SelfDev-Acceptance", "USER");
        SupervisorGit.GitResult commit = workspace.getGit().commitPaths(workspace.getCloneDir(),
                changedPaths, "SELF-DEV (user accepted): "
                        + truncate(stringValue(pending.get("objective")), 100), trailers);
        if (!commit.isSuccess()) {
            throw new IllegalStateException("Commit failed: " + commit.describe());
        }
        String commitHash = workspace.headCommit();
        session.setLastAcceptedCommit(commitHash);
        session.incrementAcceptedIterations();
        session.setConsecutiveFailures(0);
        String backlogTaskId = stringValue(pending.get("backlogTaskId"));
        if (backlogTaskId != null) {
            autonomy.recordAccepted(backlogTaskId, iterationId);
        }
        pendingIteration = null;
        File iterationDir = new File(session.getSessionDir(),
                "iterations/" + iterationId);
        writeJson(new File(iterationDir, "user-decision.json"), Map.of(
                "decision", "ACCEPTED", "commit", commitHash,
                "at", Instant.now().toString()));
        Map<String, Object> record = iterationRecord(iterationId,
                stringValue(pending.get("objective")), baseCommit, commitHash,
                "ACCEPTED", changedPaths, null, null, null);
        record.put("decisionSource", "USER");
        record.put("executionId", pending.get("executionId"));
        record.put("backlogTaskId", backlogTaskId);
        writeJson(new File(iterationDir, "record.json"), record);
        session.saveQuietly();
        journal.append(SessionEventType.ITERATION_ACCEPTED, "INFO",
                "Iteration accepted by explicit user decision", iterationId, null, null,
                EventJournal.details("commit", commitHash, "decision", "USER"));
        transition(SessionState.ITERATION_ACCEPTED, "user accepted");
        synchronized (lock) {
            transition(SessionState.READY, "ready for next iteration");
            lock.notifyAll();
        }
        ensureRunning();
    }

    private void rejectPendingIteration() throws Exception {
        Map<String, Object> pending = pendingIteration;
        if (pending == null) {
            throw new IllegalStateException("No pending iteration requires manual acceptance");
        }
        String iterationId = stringValue(pending.get("iterationId"));
        String backlogTaskId = stringValue(pending.get("backlogTaskId"));
        String reason = "rejected by explicit user decision";
        pendingIteration = null;
        activeBacklogTaskId = backlogTaskId;
        try {
            rejectIteration(iterationId,
                    new File(session.getSessionDir(), "iterations/" + iterationId),
                    reason, null, List.of(), null, Set.of());
        } finally {
            activeBacklogTaskId = null;
        }
        synchronized (lock) {
            if (session.stateEnum() == SessionState.ITERATION_REJECTED) {
                transition(SessionState.READY, "ready for next iteration");
            }
            lock.notifyAll();
        }
        ensureRunning();
    }

    // ------------------------------------------------------------------
    // Command handling
    // ------------------------------------------------------------------

    /** Executes an already persisted command. Returns {status, message, result}. */
    public Map<String, Object> handle(SelfDevCommand command) {
        SessionState state = session.stateEnum();
        switch (command.getType()) {
            case SUBMIT_TASK:
                return submitTask(command);
            case CONTINUE:
                return continueSession();
            case PAUSE:
                return pause(state);
            case RESUME:
                return resume(state);
            case STOP:
                return stop(state);
            case CANCEL_ITERATION:
                return cancelIteration(state);
            case STATUS:
                return response(SelfDevCommand.Status.COMPLETED, "status", status());
            case HISTORY:
                return response(SelfDevCommand.Status.COMPLETED, "history", history());
            case DIFF:
                return response(SelfDevCommand.Status.COMPLETED, "diff", diff());
            case LOGS:
                return response(SelfDevCommand.Status.COMPLETED, "logs", logs(command));
            case LIMITS:
                return limits(command);
            case FINALIZE:
                return finalizeSession();
            case PUSH:
                return push(command);
            case ACCEPT_ITERATION:
                return acceptIteration();
            case REJECT_ITERATION:
                return rejectIterationCommand();
            case DISCOVER:
                return discoverCommand();
            case BACKLOG:
                return response(SelfDevCommand.Status.COMPLETED, "Development backlog",
                        autonomy.backlogSummary());
            case PROBLEMS:
                return response(SelfDevCommand.Status.COMPLETED, "Observed project evidence",
                        autonomy.problems());
            case PLAN:
                return planCommand(command);
            case APPROVE_TASK:
                return approveTaskCommand(command);
            case STRATEGY:
                return response(SelfDevCommand.Status.COMPLETED, "Autonomous development strategy",
                        autonomy.strategy().toMap());
            case SET_STRATEGY:
                return setStrategyCommand(command);
            default:
                return response(SelfDevCommand.Status.REJECTED,
                        "Unsupported command type: " + command.getType(), null);
        }
    }

    private Map<String, Object> submitTask(SelfDevCommand command) {
        SessionState state = session.stateEnum();
        if (state == SessionState.COMPLETED || state == SessionState.FAILED
                || state == SessionState.STOPPING || state == SessionState.STOPPED) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Cannot submit a task in state " + state, null);
        }
        String objective = stringValue(command.getPayload().get("objective"));
        if (objective == null || objective.isBlank()) {
            return response(SelfDevCommand.Status.REJECTED, "Field 'objective' is required", null);
        }
        Map<String, Object> task = new LinkedHashMap<>(command.getPayload());
        task.put("objective", objective);
        task.put("submittedAt", Instant.now().toString());
        synchronized (lock) {
            session.getTaskQueue().add(task);
            session.saveQuietly();
            lock.notifyAll();
        }
        journal.append(SessionEventType.TASK_PREPARED, "INFO",
                "Task queued: " + truncate(objective, 120), null,
                command.getCommandId(), null,
                EventJournal.details("queueSize", session.getTaskQueue().size()));
        // A recovered READY session has no loop thread until something starts it.
        ensureRunning();
        return response(SelfDevCommand.Status.COMPLETED, "Task queued",
                Map.of("queueSize", session.getTaskQueue().size(), "objective", objective));
    }

    private Map<String, Object> continueSession() {
        SessionState state = session.stateEnum();
        if (pendingIteration != null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "A pending iteration requires ACCEPT_ITERATION or REJECT_ITERATION", null);
        }
        if (state == SessionState.PAUSED) {
            try {
                transition(SessionState.READY, "continued by user");
            } catch (Exception e) {
                return response(SelfDevCommand.Status.REJECTED, e.getMessage(), null);
            }
            journal.append(SessionEventType.SESSION_RESUMED, "INFO",
                    "Session resumed", null, null, null, null);
            wake();
            ensureRunning();
            return response(SelfDevCommand.Status.COMPLETED, "Session continued", status());
        }
        if (state == SessionState.AWAITING_USER_DECISION) {
            try {
                transition(SessionState.READY, "continued by user");
            } catch (Exception e) {
                return response(SelfDevCommand.Status.REJECTED, e.getMessage(), null);
            }
            journal.append(SessionEventType.SESSION_RESUMED, "INFO",
                    "Session continued", null, null, null, null);
            wake();
            ensureRunning();
            return response(SelfDevCommand.Status.COMPLETED, "Session continued", status());
        }
        if (state == SessionState.READY) {
            wake();
            // After a Supervisor restart the session is recovered in READY without a
            // loop thread; CONTINUE must actually resume scheduling work.
            ensureRunning();
            return response(SelfDevCommand.Status.COMPLETED, "Session already running", status());
        }
        if (state == SessionState.RECOVERY_REQUIRED) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Recovery is required; send RESUME to acknowledge recovery first", null);
        }
        return response(SelfDevCommand.Status.REJECTED,
                "Cannot continue in state " + state, null);
    }

    private Map<String, Object> pause(SessionState state) {
        if (state == SessionState.PAUSED) {
            return response(SelfDevCommand.Status.COMPLETED, "Session already paused", status());
        }
        if (state == SessionState.COMPLETED || state == SessionState.FAILED
                || state == SessionState.STOPPED) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Cannot pause in state " + state, null);
        }
        pauseRequested = true;
        journal.append(SessionEventType.SESSION_PAUSING, "INFO",
                "Pause requested", null, null, null, null);
        if (!state.isIterationInProgress()) {
            try {
                transition(SessionState.PAUSING, "pause requested");
                transition(SessionState.PAUSED, "paused");
                journal.append(SessionEventType.SESSION_PAUSED, "INFO",
                        "Session paused; accepted commits preserved", null, null, null, null);
            } catch (Exception e) {
                return response(SelfDevCommand.Status.REJECTED, e.getMessage(), null);
            }
        }
        return response(state.isIterationInProgress()
                        ? SelfDevCommand.Status.ACCEPTED : SelfDevCommand.Status.COMPLETED,
                state.isIterationInProgress()
                        ? "Pause requested; it takes effect at the next safe checkpoint"
                        : "Session paused", status());
    }

    private Map<String, Object> resume(SessionState state) {
        if (state == SessionState.RECOVERY_REQUIRED) {
            try {
                transition(SessionState.AWAITING_USER_DECISION,
                        "recovery acknowledged by user");
            } catch (Exception e) {
                return response(SelfDevCommand.Status.REJECTED, e.getMessage(), null);
            }
            journal.append(SessionEventType.SESSION_RECOVERED, "WARNING",
                    "Recovery acknowledged; send CONTINUE to resume development",
                    null, null, null, null);
            return response(SelfDevCommand.Status.COMPLETED,
                    "Recovery acknowledged; send CONTINUE to resume", status());
        }
        if (state != SessionState.PAUSED) {
            return response(SelfDevCommand.Status.REJECTED,
                    "RESUME is only valid for a paused session (state " + state + ")", null);
        }
        try {
            transition(SessionState.READY, "resumed by user");
        } catch (Exception e) {
            return response(SelfDevCommand.Status.REJECTED, e.getMessage(), null);
        }
        pauseRequested = false;
        journal.append(SessionEventType.SESSION_RESUMED, "INFO",
                "Session resumed", null, null, null, null);
        wake();
        ensureRunning();
        return response(SelfDevCommand.Status.COMPLETED, "Session resumed", status());
    }

    private Map<String, Object> stop(SessionState state) {
        stopRequested = true;
        autonomy.cancel();
        journal.append(SessionEventType.SESSION_STOPPING, "INFO",
                "Stop requested", null, null, null, null);
        if (state.isIterationInProgress()) {
            cancelRequested = true;
            cancelQuietly(activeExecutionId, "session stop requested");
            wake();
            return response(SelfDevCommand.Status.ACCEPTED,
                    "Stop requested; the active iteration will be rolled back before stopping",
                    status());
        }
        // The engine may already have reached STOPPING/STOPPED concurrently with this
        // command. Re-read the state and treat an already-stopped session as complete.
        SessionState current = session.stateEnum();
        if (current == SessionState.STOPPING || current == SessionState.STOPPED
                || current == SessionState.COMPLETED || current == SessionState.FAILED) {
            wake();
            return response(SelfDevCommand.Status.COMPLETED,
                    "Session stopped", status());
        }
        try {
            transition(SessionState.STOPPING, "stop requested");
            if (session.stateEnum() == SessionState.STOPPING) {
                transition(SessionState.STOPPED, "stopped");
                journal.append(SessionEventType.SESSION_STOPPED, "INFO",
                        "Session stopped; accepted commits preserved", null, null, null, null);
            }
        } catch (IllegalStateException e) {
            SessionState after = session.stateEnum();
            if (after == SessionState.STOPPING || after == SessionState.STOPPED
                    || after == SessionState.COMPLETED) {
                wake();
                return response(SelfDevCommand.Status.COMPLETED,
                        "Session stopped", status());
            }
            return response(SelfDevCommand.Status.REJECTED, e.getMessage(), null);
        }
        wake();
        return response(SelfDevCommand.Status.COMPLETED, "Session stopped", status());
    }

    private Map<String, Object> cancelIteration(SessionState state) {
        if (!state.isIterationInProgress()) {
            return response(SelfDevCommand.Status.REJECTED,
                    "No iteration is in progress (state " + state + ")", null);
        }
        cancelRequested = true;
        cancelQuietly(activeExecutionId, "iteration cancelled by user");
        journal.append(SessionEventType.COMMAND_ACCEPTED, "INFO",
                "Iteration cancellation requested", activeIterationId, null, null, null);
        wake();
        return response(SelfDevCommand.Status.ACCEPTED,
                "Iteration cancellation requested; it will be rolled back", status());
    }

    private Map<String, Object> limits(SelfDevCommand command) {
        try {
            session.getLimits().update(command.getPayload());
            session.saveQuietly();
        } catch (IllegalArgumentException e) {
            return response(SelfDevCommand.Status.REJECTED, e.getMessage(), null);
        }
        journal.append(SessionEventType.COMMAND_COMPLETED, "INFO",
                "Session limits updated", null, command.getCommandId(), null,
                EventJournal.details("limits", session.getLimits().toMap()));
        return response(SelfDevCommand.Status.COMPLETED, "Limits updated",
                Map.of("limits", session.getLimits().toMap()));
    }

    private Map<String, Object> finalizeSession() {
        if (pendingIteration != null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Resolve the pending iteration before finalizing", null);
        }
        SessionState state = session.stateEnum();
        if (state.isIterationInProgress()) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Cannot finalize while an iteration is in progress", null);
        }
        if (!session.getTaskQueue().isEmpty()) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Cannot finalize with queued tasks (" + session.getTaskQueue().size() + ")", null);
        }
        if (state == SessionState.COMPLETED) {
            return response(SelfDevCommand.Status.COMPLETED, "Session already finalized",
                    finalSummary());
        }
        try {
            File finalDir = new File(session.getSessionDir(), "final");
            finalDir.mkdirs();

            // Final BUILD and TEST are mandatory: a summary without a completed
            // verification is not a finalized session. The evidence is recorded even
            // when verification fails so the failure is inspectable.
            BuildTestEvidence finalEvidence = null;
            String finalFailure = null;
            if (workspace == null) {
                finalFailure = "session workspace is not initialized";
            } else {
                try {
                    finalEvidence = buildRunner.run(workspace.getCloneDir(),
                            session.getSessionId() + "-final",
                            session.getLimits().getMaxIterationDurationSeconds());
                } catch (Exception e) {
                    finalFailure = "final verification could not be executed: " + e.getMessage();
                }
                if (finalEvidence == null) {
                    finalFailure = finalFailure == null
                            ? "final verification produced no evidence" : finalFailure;
                } else if (finalEvidence.isUnknown()) {
                    finalFailure = "final verification did not complete (status "
                            + finalEvidence.getStatus() + ")";
                } else if (!finalEvidence.isBuildSuccess()) {
                    finalFailure = "final build failed (exit " + finalEvidence.getExitCode() + ")";
                } else if (!finalEvidence.areTestsExecuted()) {
                    finalFailure = "final tests were not executed (no Surefire/Tycho reports)";
                } else {
                    List<String> finalProblems = finalEvidence.validationProblems();
                    Map<String, String> referenceOutcomes = referenceOutcomes();
                    if (!finalProblems.isEmpty()) {
                        finalFailure = "final verification evidence is incomplete: "
                                + String.join("; ", finalProblems);
                    } else if (!referenceOutcomes.isEmpty()) {
                        AcceptanceEvaluator.Comparison comparison =
                                AcceptanceEvaluator.compareOutcomes(referenceOutcomes, finalEvidence);
                        if (!comparison.isAccepted()) {
                            finalFailure = "final tests are not accepted: "
                                    + String.join("; ", comparison.getReasons());
                        }
                    } else {
                        Set<String> newFailures = new java.util.TreeSet<>(
                                finalEvidence.getFailingTests());
                        newFailures.removeAll(knownFailures());
                        if (!newFailures.isEmpty()) {
                            finalFailure = "final tests introduced new failures: " + newFailures;
                        }
                    }
                }
            }
            writeEvidence(finalDir, "final-evidence.txt", finalEvidence);

            DeploymentLifecycle.Deployment finalDeployment = null;
            if (finalFailure == null && deployment != null && deployment.isEnabled()) {
                try {
                    deployment.stopEvo(session.evoHint());
                    if (session.evoHint() != null) {
                        session.clearEvoHandover();
                        session.saveQuietly();
                    }
                    finalDeployment = deployment.deployExisting(workspace.getCloneDir(),
                            "final", session.getLastAcceptedCommit(), finalEvidence);
                    finalDeployment = deployment.startAndVerify(finalDeployment, 120L);
                    deployment.recordAccepted(finalDeployment, session.getLastAcceptedCommit());
                } catch (Exception e) {
                    finalFailure = "final deployment/start/verification failed: "
                            + e.getMessage();
                }
            }

            Map<String, Object> summary = buildFinalSummary();
            summary.put("finalVerification",
                    finalEvidence == null ? null : finalEvidence.summary());
            summary.put("finalDeployment", finalDeployment == null ? null
                    : Map.of("deploymentId", finalDeployment.deploymentId(),
                    "product", finalDeployment.productDir().getAbsolutePath(),
                    "port", finalDeployment.port(),
                    "commit", String.valueOf(session.getLastAcceptedCommit())));
            boolean finalVerified = finalFailure == null;
            summary.put("finalVerified", finalVerified);
            if (!finalVerified) {
                summary.put("finalVerificationFailure", finalFailure);
            }
            writeJson(new File(finalDir, "summary.json"), summary);
            writeText(new File(finalDir, "summary.md"), finalSummaryMarkdown(summary));
            session.setFinalSummaryPath(new File(finalDir, "summary.json").getAbsolutePath());

            if (!finalVerified) {
                session.setTerminationReason("Final verification failed: " + finalFailure);
                session.saveQuietly();
                journal.append(SessionEventType.SESSION_FAILED, "ERROR",
                        "Final verification failed: " + finalFailure, null, null, null,
                        EventJournal.details("finalVerification",
                                finalEvidence == null ? null : finalEvidence.summary(),
                                "finalVerified", false));
                wake();
                return response(SelfDevCommand.Status.FAILED,
                        "Final verification failed; session was not finalized: " + finalFailure,
                        summary);
            }

            session.setFinalized(true);
            session.setTerminationReason("Finalized by user without push");
            session.saveQuietly();
            if (state == SessionState.PAUSED || state == SessionState.AWAITING_USER_DECISION
                    || state == SessionState.STOPPED || state == SessionState.READY
                    || state == SessionState.PUSHED || state == SessionState.FAILED) {
                transition(SessionState.COMPLETED, "finalized by user without push");
            }
            // The summary was built before the transition; persist the final state so
            // the stored report cannot disagree with the authoritative session state.
            summary.put("state", session.getState());
            summary.put("finalized", session.isFinalized());
            writeJson(new File(finalDir, "summary.json"), summary);
            writeText(new File(finalDir, "summary.md"), finalSummaryMarkdown(summary));
            journal.append(SessionEventType.SESSION_COMPLETED, "INFO",
                    "Session finalized without push; final build/tests verified;"
                            + " workspace and accepted commits preserved",
                    null, null, null, EventJournal.details("summary",
                            new File(finalDir, "summary.json").getAbsolutePath(),
                            "finalVerification", finalEvidence.summary()));
            wake();
            return response(SelfDevCommand.Status.COMPLETED,
                    "Session finalized without push", summary);
        } catch (Exception e) {
            return response(SelfDevCommand.Status.FAILED, e.getMessage(), null);
        }
    }

    private Map<String, Object> acceptIteration() {
        SessionState current = session.stateEnum();
        boolean decisionState = current == SessionState.AWAITING_USER_DECISION
                || current == SessionState.PAUSED || current == SessionState.STOPPED;
        if (!decisionState || pendingIteration == null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "No pending iteration is awaiting acceptance", null);
        }
        try {
            acceptPendingIteration();
            return response(SelfDevCommand.Status.COMPLETED,
                    "Iteration accepted and committed locally", status());
        } catch (Exception e) {
            return response(SelfDevCommand.Status.FAILED, e.getMessage(), null);
        }
    }

    private Map<String, Object> rejectIterationCommand() {
        SessionState current = session.stateEnum();
        boolean decisionState = current == SessionState.AWAITING_USER_DECISION
                || current == SessionState.PAUSED || current == SessionState.STOPPED;
        if (!decisionState || pendingIteration == null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "No pending iteration is awaiting acceptance", null);
        }
        try {
            rejectPendingIteration();
            return response(SelfDevCommand.Status.COMPLETED,
                    "Iteration rejected and rolled back", status());
        } catch (Exception e) {
            return response(SelfDevCommand.Status.FAILED, e.getMessage(), null);
        }
    }

    // ------------------------------------------------------------------
    // Autonomous discovery / planning / backlog commands
    // ------------------------------------------------------------------

    private Map<String, Object> discoverCommand() {
        SessionState state = session.stateEnum();
        if (state.isIterationInProgress() || pendingIteration != null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Cannot discover evidence while an iteration is in progress", null);
        }
        if (workspace == null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Session workspace is not initialized", null);
        }
        EvidenceReport report = autonomy.discover(workspace.getCloneDir());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("discovery", report == null ? null : report.summary());
        result.put("strategy", autonomy.strategy().toMap());
        result.put("backlog", autonomy.status().get("backlogCounts"));
        result.put("waitingReason", autonomy.waitingReason());
        resumeAutonomyIfPossible();
        return response(SelfDevCommand.Status.COMPLETED,
                "Read-only evidence discovery completed", result);
    }

    private Map<String, Object> planCommand(SelfDevCommand command) {
        SessionState state = session.stateEnum();
        if (state.isIterationInProgress() || pendingIteration != null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Cannot plan while an iteration is in progress", null);
        }
        if (workspace == null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Session workspace is not initialized", null);
        }
        String taskId = stringValue(command.getPayload().get("taskId"));
        Map<String, Object> result = new LinkedHashMap<>();
        if (taskId != null && !taskId.isBlank()) {
            result.put("task", autonomy.planTask(workspace.getCloneDir(), taskId));
        } else {
            result.put("approvedThisCycle",
                    autonomy.planPending(workspace.getCloneDir()));
        }
        result.put("strategy", autonomy.strategy().toMap());
        result.put("backlog", autonomy.status().get("backlogCounts"));
        resumeAutonomyIfPossible();
        return response(SelfDevCommand.Status.COMPLETED, "Planning completed", result);
    }

    private Map<String, Object> approveTaskCommand(SelfDevCommand command) {
        String taskId = stringValue(command.getPayload().get("taskId"));
        if (taskId == null || taskId.isBlank()) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Field 'taskId' is required", null);
        }
        String reason = stringValue(command.getPayload().get("reason"));
        Map<String, Object> result = autonomy.approveTask(taskId, reason);
        if (Boolean.TRUE.equals(result.get("approved"))) {
            resumeAutonomyIfPossible();
            return response(SelfDevCommand.Status.COMPLETED,
                    "Backlog task approved by explicit Supervisor decision", result);
        }
        return response(SelfDevCommand.Status.REJECTED,
                String.valueOf(result.getOrDefault("reason", "Task could not be approved")),
                result);
    }

    private Map<String, Object> setStrategyCommand(SelfDevCommand command) {
        Map<String, Object> patch = strategyPatch(command.getPayload());
        if (patch.isEmpty()) {
            return response(SelfDevCommand.Status.REJECTED,
                    "No strategy settings were provided", null);
        }
        try {
            autonomy.updateStrategy(patch);
        } catch (IllegalArgumentException e) {
            return response(SelfDevCommand.Status.REJECTED, e.getMessage(), null);
        }
        resumeAutonomyIfPossible();
        return response(SelfDevCommand.Status.COMPLETED, "Strategy updated",
                autonomy.strategy().toMap());
    }

    private static Map<String, Object> strategyPatch(Map<String, Object> payload) {
        return AutonomyStrategy.patchFromPayload(payload);
    }

    /**
     * Starts or wakes the loop after an explicit command made a task eligible.
     * A paused session is never resumed implicitly.
     */
    private void resumeAutonomyIfPossible() {
        wake();
        if (!autonomy.isEnabled()) {
            return;
        }
        SessionState state = session.stateEnum();
        if (state == SessionState.READY) {
            ensureRunning();
            return;
        }
        if (state == SessionState.AWAITING_USER_DECISION && pendingIteration == null
                && autonomy.hasEligibleTask()) {
            try {
                transition(SessionState.READY, "eligible development task available");
                autonomy.clearWaitingReason();
                ensureRunning();
            } catch (Exception e) {
                journal.append(SessionEventType.ILLEGAL_TRANSITION, "WARNING",
                        "Could not resume autonomous development: " + e.getMessage(),
                        null, null, null, null);
            }
        }
    }

    // ------------------------------------------------------------------
    // Push (explicit user authorization only)
    // ------------------------------------------------------------------

    private Map<String, Object> push(SelfDevCommand command) {
        SessionState state = session.stateEnum();
        if (state != SessionState.AWAITING_USER_DECISION && state != SessionState.PAUSED
                && state != SessionState.STOPPED) {
            return response(SelfDevCommand.Status.REJECTED,
                    "PUSH is only valid after the session reaches a user decision point"
                            + " (state " + state + ")", null);
        }
        if (pendingIteration != null) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Resolve the pending iteration before pushing", null);
        }
        String remoteUrl = stringValue(command.getPayload().get("remoteUrl"));
        String branch = stringValue(command.getPayload().get("branch"));
        String token = stringValue(command.getPayload().get("confirmationToken"));
        if (remoteUrl == null || remoteUrl.isBlank() || branch == null || branch.isBlank()) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Fields 'remoteUrl' and 'branch' are required", null);
        }
        if (!isSafePushDestination(remoteUrl)) {
            return response(SelfDevCommand.Status.REJECTED,
                    "Push destination is protected or unsafe: " + remoteUrl, null);
        }
        try {
            Map<String, Object> plan = buildPushPlan(remoteUrl, branch);
            if (token == null || token.isBlank()) {
                journal.append(SessionEventType.PUSH_AUTHORIZATION_REQUESTED, "INFO",
                        "Push authorization requested; confirmation required",
                        null, command.getCommandId(), null,
                        EventJournal.details("remoteUrl", remoteUrl, "branch", branch));
                journal.append(SessionEventType.PUSH_PLAN_READY, "INFO",
                        "Push plan prepared", null, command.getCommandId(), null, plan);
                return response(SelfDevCommand.Status.ACCEPTED,
                        "Push plan prepared; repeat PUSH with the confirmation token", plan);
            }
            if (!token.equals(plan.get("confirmationToken"))) {
                journal.append(SessionEventType.PUSH_REJECTED, "WARNING",
                        "Push confirmation token mismatch", null, command.getCommandId(), null,
                        null);
                return response(SelfDevCommand.Status.REJECTED,
                        "Push confirmation token does not match the current plan", plan);
            }
            transition(SessionState.PUSHING, "authorized push");
            SupervisorGit.GitResult result = workspace.getGit().pushExplicit(
                    workspace.getCloneDir(), remoteUrl, branch);
            if (!result.isSuccess()) {
                transition(SessionState.AWAITING_USER_DECISION, "push failed");
                journal.append(SessionEventType.PUSH_FAILED, "ERROR",
                        "Push failed; local session workspace and commits preserved",
                        null, command.getCommandId(), null,
                        EventJournal.details("output", truncate(result.getOutput(), 2000)));
                return response(SelfDevCommand.Status.FAILED,
                        "Push failed: " + result.getOutput(), plan);
            }
            transition(SessionState.PUSHED, "push completed");
            journal.append(SessionEventType.PUSH_COMPLETED, "INFO",
                    "Push completed", null, command.getCommandId(), null,
                    EventJournal.details("remoteUrl", remoteUrl, "branch", branch,
                            "commit", session.getLastAcceptedCommit()));
            return response(SelfDevCommand.Status.COMPLETED, "Push completed", plan);
        } catch (Exception e) {
            return response(SelfDevCommand.Status.FAILED, e.getMessage(), null);
        }
    }

    private Map<String, Object> buildPushPlan(String remoteUrl, String branch) throws Exception {
        if (workspace == null) {
            throw new IllegalStateException("Session workspace is not initialized");
        }
        String head = workspace.headCommit();
        if (head == null || !head.equals(session.getLastAcceptedCommit())) {
            throw new IllegalStateException("Workspace HEAD is not the last accepted commit");
        }
        if (!workspace.getGit().isClean(workspace.getCloneDir())) {
            throw new IllegalStateException("Workspace has unaccepted changes; refusing to push");
        }
        String remoteTip = workspace.getGit().remoteBranchTip(workspace.getCloneDir(),
                remoteUrl, branch);
        if (remoteTip == null) {
            throw new IllegalStateException("Could not read the remote branch tip;"
                    + " push is refused without verification");
        }
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("remoteUrl", remoteUrl);
        plan.put("branch", branch);
        plan.put("sourceRepository", session.getSourceRepository());
        plan.put("baselineCommit", session.getBaselineCommit());
        plan.put("lastAcceptedCommit", session.getLastAcceptedCommit());
        plan.put("remoteTip", remoteTip);
        plan.put("commitRange", session.getBaselineCommit() + ".." + session.getLastAcceptedCommit());
        plan.put("acceptedIterations", session.getAcceptedIterations());
        plan.put("confirmationToken", pushToken(remoteUrl, branch, remoteTip));
        return plan;
    }

    private String pushToken(String remoteUrl, String branch, String remoteTip) throws Exception {
        String canonical = session.getSessionId() + "|" + remoteUrl + "|" + branch + "|"
                + session.getLastAcceptedCommit() + "|" + remoteTip;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : hash) {
            sb.append(String.format("%02x", b));
        }
        return sb.substring(0, 32);
    }

    private boolean isSafePushDestination(String remoteUrl) {
        if (RepositoryIdentity.isProtectedRemote(remoteUrl)) {
            return false;
        }
        String trimmed = remoteUrl.trim();
        if (trimmed.startsWith("-") || trimmed.contains("\n") || trimmed.contains("\r")
                || trimmed.contains(" ")) {
            return false;
        }
        // Never push back into the source working repository or the session workspace.
        try {
            File candidate = new File(trimmed);
            if (candidate.isAbsolute()) {
                File canonical = candidate.getCanonicalFile();
                if (canonical.equals(new File(session.getSourceRepository()).getCanonicalFile())) {
                    return false;
                }
                if (session.getWorkspacePath() != null
                        && canonical.toPath().startsWith(
                        new File(session.getWorkspacePath()).getCanonicalFile().toPath())) {
                    return false;
                }
            }
        } catch (Exception ignored) {
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("ssh://")
                || lower.startsWith("git@") || lower.startsWith("git://")
                || lower.startsWith("file://");
    }

    // ------------------------------------------------------------------
    // Status, history, diff, logs, events, final summary
    // ------------------------------------------------------------------

    public Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("sessionId", session.getSessionId());
        status.put("state", session.getState());
        status.put("stateSince", session.getStateSince());
        status.put("stateReason", session.getStateReason());
        status.put("sourceRepository", session.getSourceRepository());
        status.put("workspace", session.getWorkspacePath());
        status.put("baselineCommit", session.getBaselineCommit());
        status.put("lastAcceptedCommit", session.getLastAcceptedCommit());
        status.put("branch", session.getBranch());
        status.put("iterationCounter", session.getIterationCounter());
        status.put("acceptedIterations", session.getAcceptedIterations());
        status.put("rejectedIterations", session.getRejectedIterations());
        status.put("rollbackCount", session.getRollbackCount());
        status.put("consecutiveFailures", session.getConsecutiveFailures());
        status.put("queuedTasks", session.getTaskQueue().size());
        status.put("activeIterationId", activeIterationId);
        status.put("lastIterationId", session.getLastIterationId());
        status.put("activeExecutionId", activeExecutionId);
        status.put("pendingManualAcceptance", pendingIteration != null);
        status.put("finalized", session.isFinalized());
        status.put("terminationReason", session.getTerminationReason());
        status.put("limits", session.getLimits().toMap());
        status.put("eventSequence", journal.getLastSequence());
        status.put("lockHeld", sessionLock != null);
        status.put("ownershipDenied", ownershipDenied);
        status.put("autonomy", autonomy.status());
        return status;
    }

    public List<Map<String, Object>> history() {
        List<Map<String, Object>> records = new ArrayList<>();
        File iterations = new File(session.getSessionDir(), "iterations");
        File[] dirs = iterations.listFiles(File::isDirectory);
        if (dirs == null) {
            return records;
        }
        java.util.Arrays.sort(dirs, java.util.Comparator.comparing(File::getName));
        for (File dir : dirs) {
            File record = new File(dir, "record.json");
            if (record.exists()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = MAPPER.readValue(record, Map.class);
                    records.add(map);
                } catch (Exception ignored) {
                }
            }
        }
        return records;
    }

    public Map<String, Object> diff() {
        Map<String, Object> result = new LinkedHashMap<>();
        if (workspace == null || session.getLastAcceptedCommit() == null) {
            result.put("changedPaths", List.of());
            result.put("diff", "");
            return result;
        }
        List<String> changed = workspace.getGit().changedPaths(workspace.getCloneDir());
        String reviewed = workspace.getGit().reviewDiff(workspace.getCloneDir(),
                session.getLastAcceptedCommit(), changed);
        result.put("baseCommit", session.getLastAcceptedCommit());
        result.put("changedPaths", changed);
        result.put("diff", reviewed == null ? "" : reviewed);
        return result;
    }

    public Map<String, Object> logs(SelfDevCommand command) {
        return logs(stringValue(command.getPayload().get("name")));
    }

    public Map<String, Object> logs(String name) {
        File logsDir = new File(session.getSessionDir(), "logs");
        Map<String, Object> result = new LinkedHashMap<>();
        if (name == null || name.isBlank()) {
            List<String> names = new ArrayList<>();
            File[] files = logsDir.listFiles(File::isFile);
            if (files != null) {
                for (File file : files) {
                    names.add(file.getName());
                }
            }
            java.util.Collections.sort(names);
            result.put("files", names);
            return result;
        }
        File file = new File(logsDir, name);
        if (!file.exists() || !file.getParentFile().equals(logsDir)) {
            result.put("error", "Log file not found: " + name);
            return result;
        }
        try {
            String content = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            if (content.length() > 200_000) {
                content = content.substring(content.length() - 200_000);
            }
            result.put("name", name);
            result.put("content", content);
        } catch (IOException e) {
            result.put("error", e.getMessage());
        }
        return result;
    }

    public List<Map<String, Object>> events(long afterSequence, int limit) {
        return journal.read(afterSequence, limit);
    }

    public Map<String, Object> finalSummary() {
        if (session.getFinalSummaryPath() != null) {
            File file = new File(session.getFinalSummaryPath());
            if (file.exists()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = MAPPER.readValue(file, Map.class);
                    return map;
                } catch (Exception ignored) {
                }
            }
        }
        return buildFinalSummary();
    }

    private Map<String, Object> buildFinalSummary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("sessionId", session.getSessionId());
        summary.put("sourceRepository", session.getSourceRepository());
        summary.put("workspace", session.getWorkspacePath());
        summary.put("baselineCommit", session.getBaselineCommit());
        summary.put("lastAcceptedCommit", session.getLastAcceptedCommit());
        summary.put("branch", session.getBranch());
        summary.put("iterationCounter", session.getIterationCounter());
        summary.put("acceptedIterations", session.getAcceptedIterations());
        summary.put("rejectedIterations", session.getRejectedIterations());
        summary.put("rollbackCount", session.getRollbackCount());
        summary.put("state", session.getState());
        summary.put("terminationReason", session.getTerminationReason());
        summary.put("baselineFailures", session.getBaselineFailures());
        summary.put("acceptedFailures", session.getLastAcceptedFailures());
        summary.put("history", history());
        summary.put("finalDiff", diff());
        summary.put("autonomy", autonomy.status());
        summary.put("backlog", autonomy.backlogSummary());
        summary.put("unresolvedRisks", List.of(
                "Task-specific semantic correctness is only automated for declared"
                        + " required/forbidden paths and required text; manual acceptance is used otherwise.",
                "OS-level confinement of external coding harnesses is not implemented"
                        + " in this environment (see the Phase 2 report)."));
        return summary;
    }

    private String finalSummaryMarkdown(Map<String, Object> summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("# SELF-DEV Session Summary\n\n");
        for (String key : List.of("sessionId", "sourceRepository", "workspace", "baselineCommit",
                "lastAcceptedCommit", "branch", "iterationCounter", "acceptedIterations",
                "rejectedIterations", "rollbackCount", "state", "terminationReason")) {
            sb.append("- **").append(key).append("**: ").append(summary.get(key)).append('\n');
        }
        sb.append("\n## Iteration history\n");
        Object history = summary.get("history");
        if (history instanceof List<?> list) {
            for (Object item : list) {
                sb.append("- ").append(item).append('\n');
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void transition(SessionState target, String reason) {
        synchronized (lock) {
            SessionState current = session.stateEnum();
            if (current == target) {
                return;
            }
            if (!current.canTransitionTo(target)) {
                journal.append(SessionEventType.ILLEGAL_TRANSITION, "WARNING",
                        "Illegal session transition " + current + " -> " + target + " (" + reason + ")",
                        activeIterationId, null, null,
                        EventJournal.details("from", current.name(), "to", target.name()));
                throw new IllegalStateException("Illegal session transition " + current
                        + " -> " + target + " (" + reason + ")");
            }
            session.setState(target.name());
            session.setStateSince(Instant.now().toString());
            session.setStateReason(reason);
            session.saveQuietly();
            journal.append(SessionEventType.STATE_TRANSITION, "INFO",
                    "Session state " + current + " -> " + target,
                    activeIterationId, null, null,
                    EventJournal.details("from", current.name(), "to", target.name(),
                            "reason", reason));
            lock.notifyAll();
        }
    }

    private void failSession(String reason, Throwable error) {
        try {
            journal.append(SessionEventType.SESSION_FAILED, "ERROR", reason, activeIterationId,
                    null, null, error == null ? null
                            : EventJournal.details("error", String.valueOf(error)));
            SessionState current = session.stateEnum();
            if (!current.isTerminal() && current != SessionState.FAILED) {
                session.setState(SessionState.FAILED.name());
                session.setStateSince(Instant.now().toString());
                session.setStateReason(reason);
                session.setTerminationReason(reason);
                session.saveQuietly();
            }
            synchronized (lock) {
                lock.notifyAll();
            }
            if (deployment != null) {
                deployment.close();
            }
        } catch (Exception e) {
            System.err.println("[SELF-DEV][SESSION] Failed to record session failure: " + e.getMessage());
        }
    }

    private void stopSession(String reason) {
        stopRequested = false;
        try {
            SessionState current = session.stateEnum();
            if (current != SessionState.STOPPING && current.canTransitionTo(SessionState.STOPPING)) {
                transition(SessionState.STOPPING, reason);
            }
            if (session.stateEnum() == SessionState.STOPPING) {
                transition(SessionState.STOPPED, reason);
                journal.append(SessionEventType.SESSION_STOPPED, "INFO",
                        "Session stopped; accepted commits preserved", null, null, null, null);
            }
            wake();
            if (deployment != null) {
                deployment.close();
            }
        } catch (Exception e) {
            journal.append(SessionEventType.COMMAND_FAILED, "ERROR",
                    "Stop failed: " + e.getMessage(), null, null, null, null);
        }
    }

    /** Stops the Supervisor-owned EVO process, if this engine owns one. */
    public void closeDeployment() {
        if (deployment != null) {
            deployment.close();
        }
    }

    private boolean ensureCleanAt(String baseCommit) {
        if (workspace == null || baseCommit == null) {
            return false;
        }
        String head = workspace.headCommit();
        if (baseCommit.equals(head) && workspace.getGit().isClean(workspace.getCloneDir())) {
            return true;
        }
        boolean rolled = workspace.rollbackTo(baseCommit);
        return rolled && baseCommit.equals(workspace.headCommit())
                && workspace.getGit().isClean(workspace.getCloneDir());
    }

    private boolean sourceUnchanged() {
        try {
            String expected = session.getSourceHeadAtStart();
            if (expected == null || expected.isBlank()) {
                return true;
            }
            String head = SupervisorGit.inspectHeadCommit(new File(session.getSourceRepository()));
            return expected.equals(head);
        } catch (Exception e) {
            return false;
        }
    }

    private static long parseCreatedAt(String createdAt) {
        try {
            return Instant.parse(createdAt).toEpochMilli();
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }

    private Set<String> knownFailures() {
        Set<String> known = new LinkedHashSet<>(session.getBaselineFailures());
        known.addAll(session.getLastAcceptedFailures());
        return known;
    }

    private Map<String, String> referenceOutcomes() {
        Map<String, String> last = session.getLastAcceptedOutcomes();
        if (last != null && !last.isEmpty()) {
            return last;
        }
        Map<String, String> baseline = session.getBaselineOutcomes();
        return baseline == null ? new LinkedHashMap<>() : baseline;
    }

    private static Map<String, String> outcomeStrings(BuildTestEvidence evidence) {
        Map<String, String> outcomes = new LinkedHashMap<>();
        if (evidence != null) {
            for (Map.Entry<String, BuildTestEvidence.TestOutcome> entry
                    : evidence.getOutcomes().entrySet()) {
                outcomes.put(entry.getKey(), entry.getValue().name());
            }
        }
        return outcomes;
    }

    private static List<String> effectiveChanges(List<String> after, List<String> before) {
        Set<String> known = new java.util.HashSet<>(before == null ? List.of() : before);
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String path : after == null ? List.<String>of() : after) {
            if (path != null && !path.isBlank() && !known.contains(path)) {
                result.add(path);
            }
        }
        return new ArrayList<>(result);
    }

    private Map<String, Object> iterationRecord(String iterationId, String objective,
                                                String baseCommit, String resultCommit,
                                                String decision, List<String> changedPaths,
                                                AcceptanceEvaluator.Decision acceptanceDecision,
                                                AcceptanceCriteria criteria,
                                                BuildTestEvidence acceptance) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("iterationId", iterationId);
        record.put("objective", objective);
        record.put("baseCommit", baseCommit);
        record.put("resultCommit", resultCommit);
        record.put("decision", decision);
        record.put("changedPaths", changedPaths);
        record.put("timestamp", Instant.now().toString());
        if (acceptance != null) {
            record.put("acceptanceEvidence", acceptance.summary());
            record.put("testsRun", acceptance.getTestsRun());
            record.put("failures", acceptance.getFailures());
            record.put("errors", acceptance.getErrors());
        }
        if (acceptanceDecision != null) {
            record.put("newFailures", new ArrayList<>(acceptanceDecision.getNewFailures()));
            record.put("acceptanceReasons", acceptanceDecision.getReasons());
        }
        if (criteria != null) {
            record.put("criteria", criteria.toMap());
        }
        return record;
    }

    private Map<String, Object> response(SelfDevCommand.Status status, String message,
                                         Object result) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", status.name());
        response.put("message", message);
        response.put("result", result);
        return response;
    }

    private void wake() {
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    private static void writeJson(File file, Map<String, Object> map) {
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Files.writeString(file.toPath(),
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(map),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[SELF-DEV][SESSION] Failed to write " + file + ": " + e.getMessage());
        }
    }

    private static void writeText(File file, String content) {
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            Files.writeString(file.toPath(), content == null ? "" : content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[SELF-DEV][SESSION] Failed to write " + file + ": " + e.getMessage());
        }
    }

    private static void writeEvidence(File dir, String name, BuildTestEvidence evidence) {
        try {
            Files.createDirectories(dir.toPath());
            Path target = new File(dir, name).toPath();
            if (evidence == null) {
                Files.writeString(target, "status=MISSING\n");
            } else {
                evidence.writeTo(target);
            }
        } catch (IOException e) {
            System.err.println("[SELF-DEV][SESSION] Failed to write evidence: " + e.getMessage());
        }
    }

    private Map<String, Object> loadPendingIteration() {
        File pending = new File(session.getSessionDir(), "iterations");
        File[] dirs = pending.listFiles(File::isDirectory);
        if (dirs == null) {
            return null;
        }
        for (File dir : dirs) {
            File file = new File(dir, "pending.json");
            if (file.exists()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> map = MAPPER.readValue(file, Map.class);
                    return map;
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private void cancelQuietly(String executionId, String reason) {
        if (executionId == null) {
            return;
        }
        try {
            delivery.cancel(executionId, reason);
        } catch (Exception ignored) {
        }
    }

    private String objectiveForRecord() {
        if (pendingIteration != null) {
            String pendingObjective = stringValue(pendingIteration.get("objective"));
            if (pendingObjective != null) {
                return pendingObjective;
            }
        }
        return activeObjective;
    }

    private static String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String single = value.replace('\n', ' ').replace('\r', ' ').trim();
        return single.length() <= max ? single : single.substring(0, max);
    }
}
