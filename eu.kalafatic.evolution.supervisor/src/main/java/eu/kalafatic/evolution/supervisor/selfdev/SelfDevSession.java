package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Durable SELF-DEV session metadata and lifecycle state.
 *
 * <p>Persisted as {@code session.json} (stable metadata) and {@code state.json}
 * (frequently updated state). The workspace is owned by the session and is
 * never deleted by this class.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class SelfDevSession {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private String sessionId;
    private String sourceRepository;
    private String workspacePath;
    private String baselineCommit;
    private String branch;
    private String lastAcceptedCommit;
    private String createdAt;
    private String updatedAt;
    private String state = SessionState.CREATED.name();
    private String stateSince = Instant.now().toString();
    private String stateReason;
    private int iterationCounter;
    private int acceptedIterations;
    private int rejectedIterations;
    private int rollbackCount;
    private int consecutiveFailures;
    private int recoveryAttempts;
    private String lastIterationId;
    private String terminationReason;
    private boolean finalized;
    private String finalSummaryPath;
    private SessionLimits limits = new SessionLimits();
    private List<Map<String, Object>> taskQueue = new ArrayList<>();
    private List<String> baselineFailures = new ArrayList<>();
    private List<String> lastAcceptedFailures = new ArrayList<>();
    /**
     * Test-level outcomes (test id -> PASS/FAILURE/ERROR/SKIPPED) from the
     * baseline and from the last accepted iteration. Used for identity-based
     * regression comparison across Supervisor restarts.
     */
    private Map<String, String> baselineOutcomes = new LinkedHashMap<>();
    private Map<String, String> lastAcceptedOutcomes = new LinkedHashMap<>();
    private String sourceHeadAtStart;
    /**
     * Handover identity of the EVO process that started this session. The
     * Supervisor takes process ownership at the first stop and clears the hint.
     */
    private Long evoPid;
    private Integer evoHttpPort;
    private String evoCommandLine;

    @JsonIgnore
    private File sessionDir;

    public SelfDevSession() {
    }

    public static SelfDevSession create(File sessionDir, String sourceRepository) throws IOException {
        Files.createDirectories(sessionDir.toPath());
        SelfDevSession session = new SelfDevSession();
        session.sessionDir = sessionDir;
        session.sessionId = sessionDir.getName();
        session.sourceRepository = sourceRepository;
        session.createdAt = Instant.now().toString();
        session.updatedAt = session.createdAt;
        session.state = SessionState.CREATED.name();
        session.stateSince = session.createdAt;
        session.save();
        return session;
    }

    public static SelfDevSession load(File sessionDir) throws IOException {
        File sessionFile = new File(sessionDir, "session.json");
        if (!sessionFile.exists()) {
            throw new IOException("Missing session.json in " + sessionDir.getAbsolutePath());
        }
        SelfDevSession session = MAPPER.readValue(sessionFile, SelfDevSession.class);
        session.sessionDir = sessionDir;
        File stateFile = new File(sessionDir, "state.json");
        if (stateFile.exists()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> stateMap = MAPPER.readValue(stateFile, Map.class);
            session.state = stringOr(stateMap.get("state"), session.state);
            session.stateSince = stringOr(stateMap.get("stateSince"), session.stateSince);
            session.stateReason = stringOr(stateMap.get("stateReason"), session.stateReason);
            session.lastIterationId = stringOr(stateMap.get("lastIterationId"), session.lastIterationId);
        }
        if (session.limits == null) {
            session.limits = new SessionLimits();
        }
        if (session.taskQueue == null) {
            session.taskQueue = new ArrayList<>();
        }
        return session;
    }

    public synchronized void save() throws IOException {
        if (sessionDir == null) {
            throw new IOException("Session has no directory");
        }
        Files.createDirectories(sessionDir.toPath());
        updatedAt = Instant.now().toString();
        writeAtomic(new File(sessionDir, "session.json"), MAPPER.writerWithDefaultPrettyPrinter()
                .writeValueAsString(this));
        Map<String, Object> stateMap = new LinkedHashMap<>();
        stateMap.put("state", state);
        stateMap.put("stateSince", stateSince);
        stateMap.put("stateReason", stateReason);
        stateMap.put("lastIterationId", lastIterationId);
        writeAtomic(new File(sessionDir, "state.json"),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(stateMap));
    }

    private static void writeAtomic(File target, String content) throws IOException {
        Path temp = new File(target.getParentFile(), target.getName() + ".tmp").toPath();
        Files.writeString(temp, content, StandardCharsets.UTF_8);
        try {
            Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String stringOr(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    public SessionState stateEnum() {
        try {
            return SessionState.valueOf(state);
        } catch (Exception e) {
            return SessionState.FAILED;
        }
    }

    public File getSessionDir() {
        return sessionDir;
    }

    @JsonIgnore
    public File getWorkspaceDir() {
        return sessionDir == null ? null : new File(sessionDir, SelfDevWorkspace.WORKSPACE_DIRECTORY);
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getSourceRepository() {
        return sourceRepository;
    }

    public void setSourceRepository(String sourceRepository) {
        this.sourceRepository = sourceRepository;
    }

    public String getWorkspacePath() {
        return workspacePath;
    }

    public void setWorkspacePath(String workspacePath) {
        this.workspacePath = workspacePath;
    }

    public String getBaselineCommit() {
        return baselineCommit;
    }

    public void setBaselineCommit(String baselineCommit) {
        this.baselineCommit = baselineCommit;
    }

    public String getBranch() {
        return branch;
    }

    public void setBranch(String branch) {
        this.branch = branch;
    }

    public String getLastAcceptedCommit() {
        return lastAcceptedCommit;
    }

    public void setLastAcceptedCommit(String lastAcceptedCommit) {
        this.lastAcceptedCommit = lastAcceptedCommit;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public String getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getState() {
        return state;
    }

    public void setState(String state) {
        this.state = state;
    }

    public String getStateSince() {
        return stateSince;
    }

    public void setStateSince(String stateSince) {
        this.stateSince = stateSince;
    }

    public String getStateReason() {
        return stateReason;
    }

    public void setStateReason(String stateReason) {
        this.stateReason = stateReason;
    }

    public int getIterationCounter() {
        return iterationCounter;
    }

    public void setIterationCounter(int iterationCounter) {
        this.iterationCounter = iterationCounter;
    }

    public void incrementIterationCounter() {
        this.iterationCounter++;
    }

    public int getAcceptedIterations() {
        return acceptedIterations;
    }

    public void setAcceptedIterations(int acceptedIterations) {
        this.acceptedIterations = acceptedIterations;
    }

    public void incrementAcceptedIterations() {
        this.acceptedIterations++;
    }

    public int getRejectedIterations() {
        return rejectedIterations;
    }

    public void setRejectedIterations(int rejectedIterations) {
        this.rejectedIterations = rejectedIterations;
    }

    public void incrementRejectedIterations() {
        this.rejectedIterations++;
    }

    public int getRollbackCount() {
        return rollbackCount;
    }

    public void setRollbackCount(int rollbackCount) {
        this.rollbackCount = rollbackCount;
    }

    public void incrementRollbackCount() {
        this.rollbackCount++;
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures;
    }

    public void setConsecutiveFailures(int consecutiveFailures) {
        this.consecutiveFailures = consecutiveFailures;
    }

    public int getRecoveryAttempts() {
        return recoveryAttempts;
    }

    public void setRecoveryAttempts(int recoveryAttempts) {
        this.recoveryAttempts = recoveryAttempts;
    }

    public void incrementRecoveryAttempts() {
        this.recoveryAttempts++;
    }

    public String getLastIterationId() {
        return lastIterationId;
    }

    public void setLastIterationId(String lastIterationId) {
        this.lastIterationId = lastIterationId;
    }

    public String getTerminationReason() {
        return terminationReason;
    }

    public void setTerminationReason(String terminationReason) {
        this.terminationReason = terminationReason;
    }

    public boolean isFinalized() {
        return finalized;
    }

    public void setFinalized(boolean finalized) {
        this.finalized = finalized;
    }

    public String getFinalSummaryPath() {
        return finalSummaryPath;
    }

    public void setFinalSummaryPath(String finalSummaryPath) {
        this.finalSummaryPath = finalSummaryPath;
    }

    public SessionLimits getLimits() {
        return limits;
    }

    public void setLimits(SessionLimits limits) {
        this.limits = limits == null ? new SessionLimits() : limits;
    }

    public List<Map<String, Object>> getTaskQueue() {
        return taskQueue;
    }

    public void setTaskQueue(List<Map<String, Object>> taskQueue) {
        this.taskQueue = taskQueue == null ? new ArrayList<>() : taskQueue;
    }

    public List<String> getBaselineFailures() {
        return baselineFailures;
    }

    public void setBaselineFailures(List<String> baselineFailures) {
        this.baselineFailures = baselineFailures == null ? new ArrayList<>() : baselineFailures;
    }

    public List<String> getLastAcceptedFailures() {
        return lastAcceptedFailures;
    }

    public String getSourceHeadAtStart() {
        return sourceHeadAtStart;
    }

    public void setSourceHeadAtStart(String sourceHeadAtStart) {
        this.sourceHeadAtStart = sourceHeadAtStart;
    }

    /** Handover identity of the EVO process, or null when the Supervisor owns EVO. */
    public DeploymentLifecycle.EvoProcessHint evoHint() {
        if (evoPid == null || evoPid <= 0) {
            return null;
        }
        return new DeploymentLifecycle.EvoProcessHint(evoPid,
                evoHttpPort == null ? -1 : evoHttpPort,
                evoCommandLine);
    }

    // Public accessors are required for Jackson session.json persistence: without
    // them the handover identity is lost on a Supervisor restart and the handover
    // EVO cannot be stopped (verified by the A18 real-source run).
    public Long getEvoPid() {
        return evoPid;
    }

    public void setEvoPid(Long evoPid) {
        this.evoPid = evoPid;
    }

    public Integer getEvoHttpPort() {
        return evoHttpPort;
    }

    public void setEvoHttpPort(Integer evoHttpPort) {
        this.evoHttpPort = evoHttpPort;
    }

    public String getEvoCommandLine() {
        return evoCommandLine;
    }

    public void setEvoCommandLine(String evoCommandLine) {
        this.evoCommandLine = evoCommandLine;
    }

    public void setEvoHandover(Long pid, Integer httpPort, String commandLine) {
        this.evoPid = pid != null && pid > 0 ? pid : null;
        this.evoHttpPort = pid != null && pid > 0 ? httpPort : null;
        this.evoCommandLine = pid != null && pid > 0 ? commandLine : null;
    }

    /** Clears the handover identity once the Supervisor owns the EVO process. */
    public void clearEvoHandover() {
        setEvoHandover(null, null, null);
    }

    public synchronized void saveQuietly() {
        try {
            save();
        } catch (IOException e) {
            System.err.println("[SELF-DEV][SESSION] Failed to persist session: " + e.getMessage());
        }
    }

    public void setLastAcceptedFailures(List<String> lastAcceptedFailures) {
        this.lastAcceptedFailures = lastAcceptedFailures == null ? new ArrayList<>() : lastAcceptedFailures;
    }

    public Map<String, String> getBaselineOutcomes() {
        return baselineOutcomes == null ? new LinkedHashMap<>() : baselineOutcomes;
    }

    public void setBaselineOutcomes(Map<String, String> baselineOutcomes) {
        this.baselineOutcomes = baselineOutcomes == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(baselineOutcomes);
    }

    public Map<String, String> getLastAcceptedOutcomes() {
        return lastAcceptedOutcomes == null ? new LinkedHashMap<>() : lastAcceptedOutcomes;
    }

    public void setLastAcceptedOutcomes(Map<String, String> lastAcceptedOutcomes) {
        this.lastAcceptedOutcomes = lastAcceptedOutcomes == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(lastAcceptedOutcomes);
    }
}
