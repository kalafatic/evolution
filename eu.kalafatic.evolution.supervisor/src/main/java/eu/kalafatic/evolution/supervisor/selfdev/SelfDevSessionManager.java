package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;


/**
 * Owns persistent SELF-DEV sessions and their command interface.
 *
 * <p>One session has one persistent workspace and one engine. The manager
 * recovers sessions on Supervisor restart without starting any iteration, and
 * keeps sessions isolated from each other.</p>
 */
public final class SelfDevSessionManager {

    private static final DateTimeFormatter ID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final File sessionsRoot;
    private final SelfDevSessionEngine.BuildRunner buildRunner;
    private final TeipDelivery delivery;
    private final EvoPlanner planner;
    private final DeploymentLifecycle deployment;
    private final Map<String, SelfDevSessionEngine> engines = new ConcurrentHashMap<>();
    private final File sourceRepository;

    public SelfDevSessionManager(File supervisorBaseDir,
                                 SelfDevSessionEngine.BuildRunner buildRunner,
                                 TeipDelivery delivery) {
        this(supervisorBaseDir, RepositoryIdentity.configuredSourceRepository(),
                buildRunner, delivery);
    }

    /** Explicit source repository seam (tests use a disposable fixture). */
    public SelfDevSessionManager(File supervisorBaseDir, File sourceRepository,
                                 SelfDevSessionEngine.BuildRunner buildRunner,
                                 TeipDelivery delivery) {
        this(supervisorBaseDir, sourceRepository, buildRunner, delivery,
                delivery == null ? null : new TeipEvoPlanner(delivery));
    }

    /** Explicit planner seam: tests inject a deterministic EVO planner. */
    public SelfDevSessionManager(File supervisorBaseDir, File sourceRepository,
                                 SelfDevSessionEngine.BuildRunner buildRunner,
                                 TeipDelivery delivery, EvoPlanner planner) {
        this(supervisorBaseDir, sourceRepository, buildRunner, delivery, planner, null);
    }

    /**
     * Explicit deployment seam. Production injects the Supervisor-owned
     * stop/build/deploy/start lifecycle; tests that only exercise the session
     * engine leave it null.
     */
    public SelfDevSessionManager(File supervisorBaseDir, File sourceRepository,
                                 SelfDevSessionEngine.BuildRunner buildRunner,
                                 TeipDelivery delivery, EvoPlanner planner,
                                 DeploymentLifecycle deployment) {
        this.sessionsRoot = new File(supervisorBaseDir, "self-dev-run/sessions");
        this.sourceRepository = sourceRepository == null
                ? RepositoryIdentity.configuredSourceRepository() : sourceRepository;
        this.buildRunner = buildRunner;
        this.delivery = delivery;
        this.planner = planner;
        this.deployment = deployment;
    }

    public File getSessionsRoot() {
        return sessionsRoot;
    }

    public SelfDevSessionEngine engine(String sessionId) {
        return sessionId == null ? null : engines.get(sessionId);
    }

    // ------------------------------------------------------------------
    // Startup recovery
    // ------------------------------------------------------------------

    /**
     * Discovers existing sessions without starting any iteration. Interrupted
     * sessions are marked RECOVERY_REQUIRED and their incomplete commands are
     * closed; nothing is silently discarded and nothing is auto-pushed.
     */
    public synchronized void recoverOnStartup() {
        if (!sessionsRoot.isDirectory()) {
            return;
        }
        File[] dirs = sessionsRoot.listFiles(File::isDirectory);
        if (dirs == null) {
            return;
        }
        for (File dir : dirs) {
            try {
                SelfDevSession session = SelfDevSession.load(dir);
                EventJournal journal = new EventJournal(dir, session.getSessionId());
                CommandStore commands = new CommandStore(dir);
                SelfDevSessionEngine engine = new SelfDevSessionEngine(session, journal, commands,
                        buildRunner, delivery, planner, deployment);
                engines.put(session.getSessionId(), engine);

                SessionState state = session.stateEnum();
                boolean interrupted = state == SessionState.CREATED
                        || state == SessionState.INITIALIZING
                        || state == SessionState.CLONING
                        || state == SessionState.BASELINE_BUILD
                        || state == SessionState.BASELINE_TEST
                        || state.isIterationInProgress();
                if (interrupted) {
                    session.setState(SessionState.RECOVERY_REQUIRED.name());
                    session.setStateSince(java.time.Instant.now().toString());
                    session.setStateReason("Supervisor restarted while the session was active");
                    session.incrementRecoveryAttempts();
                    int maxAttempts = session.getLimits().getMaxRecoveryAttempts();
                    if (maxAttempts > 0 && session.getRecoveryAttempts() > maxAttempts) {
                        session.setState(SessionState.FAILED.name());
                        session.setStateReason("Maximum recovery attempts exceeded ("
                                + maxAttempts + ")");
                        session.setTerminationReason(session.getStateReason());
                        session.saveQuietly();
                        journal.append(SessionEventType.RECOVERY_FAILED, "ERROR",
                                session.getStateReason(), session.getLastIterationId(),
                                null, null, null);
                    } else {
                        session.saveQuietly();
                        journal.append(SessionEventType.SESSION_RECOVERY_REQUIRED, "WARNING",
                            "Supervisor restarted during session activity;"
                                    + " no iteration was started automatically",
                            session.getLastIterationId(), null, null,
                            EventJournal.details("previousState", state.name()));
                    }
                }
                commands.recoverIncomplete(journal);

                String validation = validateWorkspace(session);
                if (validation != null) {
                    session.setState(SessionState.FAILED.name());
                    session.setStateSince(java.time.Instant.now().toString());
                    session.setStateReason(validation);
                    session.setTerminationReason(validation);
                    session.saveQuietly();
                    journal.append(SessionEventType.SESSION_FAILED, "ERROR",
                            "Session recovery failed: " + validation, null, null, null, null);
                } else if (!interrupted) {
                    journal.append(SessionEventType.SESSION_RECOVERED, "INFO",
                            "Session recovered in state " + state, null, null, null, null);
                }
            } catch (Exception e) {
                System.err.println("[SELF-DEV][SESSIONS] Failed to recover " + dir.getName()
                        + ": " + e.getMessage());
            }
        }
    }

    private String validateWorkspace(SelfDevSession session) {
        SessionState state = session.stateEnum();
        if (state == SessionState.CREATED || state == SessionState.INITIALIZING
                || state == SessionState.CLONING || state == SessionState.BASELINE_BUILD
                || state == SessionState.BASELINE_TEST) {
            // Workspace selection may not have happened yet; not an integrity failure.
            return null;
        }
        if (session.getWorkspacePath() == null) {
            return "Session has no persistent workspace path";
        }
        File workspace = new File(session.getWorkspacePath());
        if (!workspace.isDirectory() || !new File(workspace, ".git").exists()) {
            return "Persistent session workspace is missing or not a Git clone: "
                    + workspace.getAbsolutePath();
        }
        try {
            SupervisorGit git = new SupervisorGit(session.getSessionDir());
            if (session.getLastAcceptedCommit() != null
                    && !git.commitExists(workspace, session.getLastAcceptedCommit())) {
                return "Last accepted commit is missing from the session workspace: "
                        + session.getLastAcceptedCommit();
            }
        } catch (Exception e) {
            return "Workspace validation failed: " + e.getMessage();
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Command API
    // ------------------------------------------------------------------

    /**
     * Handles one command payload:
     * {@code {commandId?, idempotencyKey?, sessionId?, type, payload:{...}}}.
     */
    public synchronized Map<String, Object> handleCommand(Map<String, Object> request) {
        if (request == null) {
            return error("INVALID", "Command body is empty");
        }
        String typeText = string(request.get("type"));
        SelfDevCommand.Type type;
        try {
            type = SelfDevCommand.Type.valueOf(String.valueOf(typeText).trim().toUpperCase());
        } catch (Exception e) {
            return error("VALIDATION_FAILED", "Unknown command type: " + typeText);
        }
        String sessionId = string(request.get("sessionId"));
        String commandId = string(request.get("commandId"));
        String idempotencyKey = string(request.get("idempotencyKey"));
        if (commandId != null && !commandId.isBlank() && !validId(commandId)) {
            return error("VALIDATION_FAILED", "Invalid commandId; use only letters, digits, '-' and '_'");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = request.get("payload") instanceof Map<?, ?> map
                ? new LinkedHashMap<>((Map<String, Object>) map)
                : new LinkedHashMap<>();

        if (type == SelfDevCommand.Type.START) {
            return startSession(request, payload, idempotencyKey);
        }
        if (sessionId == null || sessionId.isBlank()) {
            return error("VALIDATION_FAILED", "Field 'sessionId' is required for " + type);
        }
        SelfDevSessionEngine engine = engines.get(sessionId);
        if (engine == null) {
            return error("NOT_FOUND", "Unknown session: " + sessionId);
        }
        CommandStore store = new CommandStore(engine.getSessionDir());
        if (commandId != null && !commandId.isBlank()) {
            SelfDevCommand existing = store.findById(commandId);
            if (existing != null) {
                return replay(existing);
            }
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            SelfDevCommand existing = store.findByIdempotencyKey(idempotencyKey);
            if (existing != null) {
                return replay(existing);
            }
        }
        SelfDevCommand command = SelfDevCommand.create(sessionId, type, payload, idempotencyKey);
        if (commandId != null && !commandId.isBlank()) {
            // Preserve a client-supplied stable ID for retry by commandId.
            command = SelfDevCommand.create(sessionId, type, payload, idempotencyKey);
            command = withCommandId(command, commandId);
        }
        EventJournal journal = engine.getJournal();
        try {
            command.setStatus(SelfDevCommand.Status.RECEIVED);
            store.save(command);
            journal.append(SessionEventType.COMMAND_RECEIVED, "INFO",
                    "Command received: " + type, engine.status().get("activeIterationId") == null
                            ? null : String.valueOf(engine.status().get("activeIterationId")),
                    command.getCommandId(), null,
                    EventJournal.details("type", type.name()));
        } catch (IOException e) {
            return error("IO_ERROR", "Could not record command: " + e.getMessage());
        }

        Map<String, Object> outcome;
        try {
            outcome = engine.handle(command);
        } catch (IllegalStateException | IllegalArgumentException e) {
            outcome = new LinkedHashMap<>();
            outcome.put("status", SelfDevCommand.Status.REJECTED.name());
            outcome.put("message", e.getMessage());
            outcome.put("result", null);
        } catch (Throwable t) {
            outcome = new LinkedHashMap<>();
            outcome.put("status", SelfDevCommand.Status.FAILED.name());
            outcome.put("message", t.getMessage());
            outcome.put("result", null);
        }

        SelfDevCommand.Status status = parseStatus(outcome.get("status"));
        command.setStatus(status);
        command.setMessage(string(outcome.get("message")));
        Object result = outcome.get("result");
        if (result instanceof Map<?, ?> resultMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = new LinkedHashMap<>((Map<String, Object>) resultMap);
            command.setResult(typed);
        }
        try {
            store.save(command);
            if (status == SelfDevCommand.Status.COMPLETED) {
                journal.append(SessionEventType.COMMAND_COMPLETED, "INFO",
                        "Command completed: " + type, activeIteration(engine),
                        command.getCommandId(), null, null);
            } else if (status == SelfDevCommand.Status.REJECTED) {
                journal.append(SessionEventType.COMMAND_REJECTED, "WARNING",
                        "Command rejected: " + type + " - " + command.getMessage(),
                        activeIteration(engine), command.getCommandId(), null, null);
            } else if (status == SelfDevCommand.Status.FAILED) {
                journal.append(SessionEventType.COMMAND_FAILED, "ERROR",
                        "Command failed: " + type + " - " + command.getMessage(),
                        activeIteration(engine), command.getCommandId(), null, null);
            }
        } catch (IOException e) {
            System.err.println("[SELF-DEV][SESSIONS] Failed to persist command result: "
                    + e.getMessage());
        }
        Map<String, Object> response = new LinkedHashMap<>(command.toMap());
        response.put("sessionStatus", engine.status());
        return response;
    }

    private Map<String, Object> startSession(Map<String, Object> request,
                                             Map<String, Object> payload,
                                             String idempotencyKey) {
        String requestedCommandId = string(request.get("commandId"));
        if (requestedCommandId != null && !requestedCommandId.isBlank()) {
            if (!requestedCommandId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) {
                return error("VALIDATION_FAILED", "Invalid commandId");
            }
            SelfDevCommand existing = findCommandById(requestedCommandId);
            if (existing != null) {
                return replay(existing);
            }
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            SelfDevCommand existing = findStartByIdempotencyKey(idempotencyKey);
            if (existing != null) {
                return replay(existing);
            }
        }
        File requestedSource = sourceRepository;
        String payloadSource = firstNonBlank(payload.get("sourceRepository"),
                payload.get("repository"));
        if (payloadSource != null) {
            requestedSource = new File(payloadSource);
        }
        RepositoryIdentity.Validation validation = RepositoryIdentity.validate(requestedSource);
        if (!validation.isValid()) {
            return error("REPOSITORY_INVALID", validation.getReason());
        }
        String requestedId = string(request.get("sessionId"));
        if (requestedId != null && !requestedId.isBlank() && !validId(requestedId)) {
            return error("VALIDATION_FAILED",
                    "Invalid sessionId; use only letters, digits, '-' and '_'");
        }
        File sessionDir;
        String sessionId;
        int attempts = 0;
        while (true) {
            sessionId = requestedId != null && !requestedId.isBlank() && attempts == 0
                    ? requestedId
                    : "selfdev-" + LocalDateTime.now().format(ID_TIME) + "-" + randomSuffix();
            sessionDir = new File(sessionsRoot, sessionId);
            try {
                java.nio.file.Files.createDirectories(sessionsRoot.toPath());
                java.nio.file.Files.createDirectory(sessionDir.toPath());
                break;
            } catch (java.nio.file.FileAlreadyExistsException collision) {
                if (requestedId != null && !requestedId.isBlank() && attempts == 0) {
                    return error("CONFLICT", "Session already exists: " + requestedId);
                }
                attempts++;
                if (attempts > 20) {
                    return error("IO_ERROR", "Could not allocate a unique session directory");
                }
            } catch (IOException e) {
                return error("IO_ERROR", "Could not create session directory: " + e.getMessage());
            }
        }
        try {
            SelfDevSession session = SelfDevSession.create(sessionDir,
                    validation.getSource().getAbsolutePath());
            Object limitsPayload = payload.get("limits");
            @SuppressWarnings("unchecked")
            Map<String, Object> limitsMap = limitsPayload instanceof Map<?, ?> map
                    ? (Map<String, Object>) map : payload;
            session.setLimits(SessionLimits.fromMap(limitsMap));
            // Handover identity: the EVO that started SELF-DEV is the executor
            // until the first supervised stop/build/deploy/start cycle.
            session.setEvoHandover(longValue(payload.get("evoPid")),
                    intValue(payload.get("evoPort")),
                    string(payload.get("evoCommandLine")));
            applyAutonomy(payload, sessionDir);
            session.save();
            EventJournal journal = new EventJournal(sessionDir, sessionId);
            CommandStore store = new CommandStore(sessionDir);
            journal.append(SessionEventType.SESSION_CREATED, "INFO",
                    "SELF-DEV session created", null, null, null,
                    EventJournal.details("sourceRepository",
                            validation.getSource().getAbsolutePath(),
                            "limits", session.getLimits().toMap()));
            SelfDevSessionEngine engine = new SelfDevSessionEngine(session, journal, store,
                    buildRunner, delivery, planner, deployment);
            engines.put(sessionId, engine);
            String initialObjective = firstNonBlank(payload.get("objective"),
                    payload.get("instruction"), payload.get("prompt"));
            if (initialObjective != null) {
                Map<String, Object> initialTask = new LinkedHashMap<>();
                initialTask.put("objective", initialObjective);
                initialTask.put("submittedAt", Instant.now().toString());
                initialTask.put("source", "EVO_START");
                synchronized (session) {
                    session.getTaskQueue().add(initialTask);
                    session.saveQuietly();
                }
                journal.append(SessionEventType.TASK_PREPARED, "INFO",
                        "Initial SELF-DEV objective queued by the user", null, null, null,
                        EventJournal.details("objective", initialObjective,
                                "queueSize", session.getTaskQueue().size()));
            }
            SelfDevCommand command = SelfDevCommand.create(sessionId,
                    SelfDevCommand.Type.START, payload, idempotencyKey);
            if (requestedCommandId != null && !requestedCommandId.isBlank()) {
                command = withCommandId(command, requestedCommandId);
            }
            command.setStatus(SelfDevCommand.Status.ACCEPTED);
            command.setMessage("Session created; initialization started");
            store.save(command);
            engine.start();
            Map<String, Object> response = new LinkedHashMap<>(command.toMap());
            response.put("sessionStatus", engine.status());
            return response;
        } catch (Exception e) {
            return error("START_FAILED", "Could not start session: " + e.getMessage());
        }
    }

    private static String activeIteration(SelfDevSessionEngine engine) {
        Object value = engine.status().get("activeIterationId");
        return value == null ? null : String.valueOf(value);
    }

    /**
     * Applies an optional autonomous-development strategy supplied with START.
     * Absent settings keep autonomy disabled, preserving Phase 2 behaviour.
     */
    private static void applyAutonomy(Map<String, Object> payload, File sessionDir) {
        Map<String, Object> patch = AutonomyStrategy.patchFromPayload(payload);
        if (patch.isEmpty()) {
            return;
        }
        AutonomyStrategy strategy = AutonomyStrategy.load(sessionDir);
        strategy.update(patch);
        strategy.saveQuietly(sessionDir);
    }

    private static SelfDevCommand withCommandId(SelfDevCommand command, String commandId) {
        Map<String, Object> map = command.toMap();
        map.put("commandId", commandId);
        return SelfDevCommand.fromMap(map);
    }

    private static Map<String, Object> replay(SelfDevCommand existing) {
        Map<String, Object> response = new LinkedHashMap<>(existing.toMap());
        response.put("replayed", true);
        return response;
    }

    private static SelfDevCommand.Status parseStatus(Object value) {
        try {
            return SelfDevCommand.Status.valueOf(String.valueOf(value));
        } catch (Exception e) {
            return SelfDevCommand.Status.FAILED;
        }
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("status", "ERROR");
        map.put("code", code);
        map.put("message", message);
        return map;
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        String text = string(value);
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        String text = string(value);
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String firstNonBlank(Object... values) {
        if (values == null) {
            return null;
        }
        for (Object value : values) {
            String text = string(value);
            if (text != null && !text.isBlank()) {
                return text.trim();
            }
        }
        return null;
    }

    private static boolean validId(String value) {
        return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    }

    private static String randomSuffix() {
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public List<Map<String, Object>> listSessions() {
        List<Map<String, Object>> sessions = new ArrayList<>();
        if (!sessionsRoot.isDirectory()) {
            return sessions;
        }
        File[] dirs = sessionsRoot.listFiles(File::isDirectory);
        if (dirs == null) {
            return sessions;
        }
        for (File dir : dirs) {
            try {
                SelfDevSession session = SelfDevSession.load(dir);
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("sessionId", session.getSessionId());
                map.put("state", session.getState());
                map.put("sourceRepository", session.getSourceRepository());
                map.put("workspace", session.getWorkspacePath());
                map.put("lastAcceptedCommit", session.getLastAcceptedCommit());
                map.put("acceptedIterations", session.getAcceptedIterations());
                map.put("rejectedIterations", session.getRejectedIterations());
                map.put("updatedAt", session.getUpdatedAt());
                sessions.add(map);
            } catch (Exception ignored) {
            }
        }
        return sessions;
    }

    /** Stops all engine threads; durable state and workspaces are preserved. */
    public void stopAll() {
        for (SelfDevSessionEngine engine : engines.values()) {
            try {
                engine.requestStop();
            } catch (Exception ignored) {
            }
        }
        for (SelfDevSessionEngine engine : engines.values()) {
            try {
                engine.awaitTermination(3000L);
                engine.closeDeployment();
            } catch (Exception ignored) {
            }
        }
        for (SelfDevSessionEngine engine : engines.values()) {
            try {
                SelfDevSession session = engine.getSession();
                SessionState state = session.stateEnum();
                if (state == SessionState.STOPPED || state == SessionState.COMPLETED
                        || state == SessionState.FAILED) {
                    continue;
                }
                session.setState(SessionState.STOPPING.name());
                session.saveQuietly();
                session.setState(SessionState.STOPPED.name());
                session.setStateReason("Supervisor shutting down");
                session.saveQuietly();
            } catch (Exception ignored) {
            }
        }
    }

    private SelfDevCommand findCommandById(String commandId) {
        if (!sessionsRoot.isDirectory()) {
            return null;
        }
        File[] dirs = sessionsRoot.listFiles(File::isDirectory);
        if (dirs == null) {
            return null;
        }
        for (File dir : dirs) {
            SelfDevCommand command = new CommandStore(dir).findById(commandId);
            if (command != null) {
                return command;
            }
        }
        return null;
    }

    private SelfDevCommand findStartByIdempotencyKey(String key) {
        if (!sessionsRoot.isDirectory()) {
            return null;
        }
        File[] dirs = sessionsRoot.listFiles(File::isDirectory);
        if (dirs == null) {
            return null;
        }
        for (File dir : dirs) {
            CommandStore store = new CommandStore(dir);
            SelfDevCommand command = store.findByIdempotencyKey(key);
            if (command != null && command.getType() == SelfDevCommand.Type.START) {
                return command;
            }
        }
        return null;
    }
}
