package eu.kalafatic.evolution.controller.orchestration;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.json.JSONObject;

import eu.kalafatic.evolution.controller.workflow.RuntimeEvent;
import eu.kalafatic.evolution.controller.workflow.RuntimeEventBus;
import eu.kalafatic.evolution.controller.workflow.RuntimeEventType;
import eu.kalafatic.evolution.forge.controller.diagnostics.ForgeDiagnostic;
import eu.kalafatic.evolution.forge.controller.diagnostics.ForgeDiagnosticSeverity;
import eu.kalafatic.evolution.model.orchestration.ForgeSession;
import eu.kalafatic.evolution.model.orchestration.ForgeStatus;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;
import eu.kalafatic.evolution.model.orchestration.SessionModelState;
import eu.kalafatic.evolution.model.orchestration.SessionSnapshot;

public class ForgeSessionManager {
    public static class MetricSample {
        public long timestamp;
        public int epoch;
        public int step;
        public double loss;
        public double valLoss;
        public double perplexity;
        public double tokensPerSec;
        public double stepsPerSec;
        public double ramMb;
        public double cpuPct;
        public double learningRate = -1.0;
        public long skippedBatches;

        public JSONObject toJsonObject() {
            JSONObject json = new JSONObject();
            json.put("timestamp", timestamp);
            json.put("epoch", epoch);
            json.put("step", step);
            // Non-finite metrics are omitted (never coerced to zero) so a failed run
            // cannot corrupt JSON serialization with NaN/Infinity.
            putFinite(json, "loss", loss);
            putFinite(json, "valLoss", valLoss);
            putFinite(json, "perplexity", perplexity);
            putFinite(json, "tokensPerSec", tokensPerSec);
            putFinite(json, "stepsPerSec", stepsPerSec);
            putFinite(json, "ramMb", ramMb);
            putFinite(json, "cpuPct", cpuPct);
            putFiniteOr(json, "learningRate", learningRate, -1.0);
            json.put("skippedBatches", skippedBatches);
            return json;
        }

        public static MetricSample fromJsonObject(JSONObject json) {
            MetricSample s = new MetricSample();
            s.timestamp = json.optLong("timestamp", 0);
            s.epoch = json.optInt("epoch", 0);
            s.step = json.optInt("step", 0);
            s.loss = json.optDouble("loss", 0.0);
            s.valLoss = json.optDouble("valLoss", 0.0);
            s.perplexity = json.optDouble("perplexity", 0.0);
            s.tokensPerSec = json.optDouble("tokensPerSec", 0.0);
            s.stepsPerSec = json.optDouble("stepsPerSec", 0.0);
            s.ramMb = json.optDouble("ramMb", 0.0);
            s.cpuPct = json.optDouble("cpuPct", 0.0);
            s.learningRate = json.optDouble("learningRate", -1.0);
            s.skippedBatches = json.optLong("skippedBatches", 0);
            return s;
        }
    }

    public static class DiagnosticEvent {
        public long timestamp;
        public String level;
        public String message;

        public DiagnosticEvent(long timestamp, String level, String message) {
            this.timestamp = timestamp;
            this.level = level;
            this.message = message;
        }

        public JSONObject toJsonObject() {
            JSONObject json = new JSONObject();
            json.put("timestamp", timestamp);
            json.put("level", level);
            json.put("message", message);
            return json;
        }
    }

    /**
     * Puts a finite, rounded value into a JSON object, omitting the key entirely when the
     * value is NaN or Infinity (never coercing it to zero). Uses {@link Double#isFinite}.
     */
    private static void putFinite(org.json.JSONObject json, String key, double v) {
        if (Double.isFinite(v)) {
            json.put(key, Math.round(v * 10000.0) / 10000.0);
        }
    }

    /** Puts {@code v} (or {@code fallback} when non-finite) into a JSON object. */
    private static void putFiniteOr(org.json.JSONObject json, String key, double v, double fallback) {
        // Keep the measured full-precision value. The previous 4-decimal rounding
        // truncated small learning rates (e.g. 0.00123 -> 0.0012) and made telemetry
        // history inconsistent with the live value.
        json.put(key, Double.isFinite(v) ? v : fallback);
    }

    public static class TrainingTelemetry {
        public final String sessionId;
        // Scalar metrics are written by the trainer thread and read by HTTP and
        // SWT threads: volatile for visibility, with updates applied atomically
        // through updateMetrics() so readers never observe half-updated state.
        public volatile String status = "IDLE";
        public volatile long startTimeMs = 0;
        public volatile long durationMs = 0;
        public volatile int currentEpoch = 0;
        public volatile int totalEpochs = 0;
        public volatile int currentStep = 0;
        public volatile int totalSteps = 0;
        public volatile int currentSample = 0;
        public volatile int totalSamples = 0;
        public volatile long processedTokens = 0;
        public volatile long totalTokens = 0;
        public volatile double currentLoss = 0.0;
        public volatile double valLoss = 0.0;
        public volatile double bestValLoss = Double.MAX_VALUE;
        public volatile double perplexity = 0.0;
        public volatile double valPerplexity = 0.0;
        public volatile long skippedBatches = 0;
        public volatile double tokensPerSec = 0.0;
        public volatile double stepsPerSec = 0.0;
        public volatile double estimatedRemainingSeconds = 0.0;
        public volatile double initialEtaSeconds = -1.0;
        public volatile String etaConfidence = "LOW";
        public volatile double ramUsedMb = 0.0;
        public volatile double ramTotalMb = 0.0;
        public volatile double cpuPercent = 0.0;
        public volatile String gpuStatus = "N/A (CPU Mode)";
        public volatile String lastEventMessage = "Ready";
        public volatile double learningRate = -1.0;
        // Architecture actually being trained in this session (set by the engine when the
        // final refinement starts). -1 = unknown; used by the UI instead of a preset default
        // so an AUTO run never displays a fabricated model size / parameter count.
        public volatile long modelParamCount = -1L;
        public volatile int modelVocabSize = -1;
        public volatile int modelDModel = -1;
        public volatile int modelLayers = -1;
        public volatile int modelHeads = -1;
        public volatile int modelMaxSeqLen = -1;
        public volatile int modelEffectiveBatch = -1;

        public final List<MetricSample> history = Collections.synchronizedList(new ArrayList<>());
        public final List<DiagnosticEvent> logStream = Collections.synchronizedList(new ArrayList<>());

        // Real process CPU measurement: delta of total thread CPU time over wall
        // time, normalized by available cores. Sampled at most once per second to
        // avoid ThreadMXBean enumeration cost on every optimizer step.
        private long lastCpuWallMs = 0;
        private long lastCpuThreadNs = -1;

        public TrainingTelemetry(String sessionId) {
            this.sessionId = sessionId;
            Runtime runtime = Runtime.getRuntime();
            this.ramTotalMb = runtime.totalMemory() / (1024.0 * 1024.0);
            this.ramUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0);
        }

        private void refreshCpuPercent() {
            long now = System.currentTimeMillis();
            if (now - lastCpuWallMs < 1000) return;
            try {
                java.lang.management.ThreadMXBean bean = java.lang.management.ManagementFactory.getThreadMXBean();
                if (bean == null || !bean.isThreadCpuTimeEnabled()) {
                    lastCpuWallMs = now;
                    return;
                }
                long totalNs = 0;
                long[] ids = bean.getAllThreadIds();
                for (long id : ids) {
                    long t = bean.getThreadCpuTime(id);
                    if (t > 0) totalNs += t;
                }
                if (lastCpuThreadNs >= 0 && totalNs >= lastCpuThreadNs) {
                    long wallNs = (now - lastCpuWallMs) * 1_000_000L;
                    if (wallNs > 0) {
                        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
                        double load = (double) (totalNs - lastCpuThreadNs) / (double) wallNs;
                        this.cpuPercent = Math.max(0.0, Math.min(100.0, load * 100.0 / cores));
                    }
                }
                lastCpuThreadNs = totalNs;
                lastCpuWallMs = now;
            } catch (Exception ignored) {
                lastCpuWallMs = now;
            }
        }

        public void addSample(MetricSample sample) {
            synchronized (history) {
                history.add(sample);
                if (history.size() > 1000) {
                    compactHistoryLocked();
                }
            }
        }

        /**
         * Keeps the telemetry history bounded at ~1000 samples while preserving the
         * complete training trajectory: the oldest sample and the newest 900 samples
         * are kept verbatim, and older samples are deterministically decimated. This
         * prevents long runs from losing their early loss curve (the previous
         * remove(0) behavior left the live graph showing only the last ~1000 steps).
         */
        private void compactHistoryLocked() {
            final int maxSamples = 1000;
            final int keepRecent = 900;
            while (history.size() > maxSamples) {
                int size = history.size();
                int split = Math.max(0, size - Math.min(keepRecent, size));
                if (split <= 1) {
                    history.remove(0);
                    continue;
                }
                List<MetricSample> compacted = new ArrayList<>(Math.min(maxSamples, size));
                compacted.add(history.get(0));
                for (int i = 2; i < split; i += 2) {
                    compacted.add(history.get(i));
                }
                compacted.addAll(history.subList(split, size));
                if (compacted.size() >= size) {
                    history.remove(0);
                } else {
                    history.clear();
                    history.addAll(compacted);
                }
            }
        }

        public void addLog(String level, String msg) {
            synchronized (logStream) {
                logStream.add(new DiagnosticEvent(System.currentTimeMillis(), level, msg));
                if (logStream.size() > 200) {
                    logStream.remove(0);
                }
                this.lastEventMessage = msg;
            }
        }

        public void setStatus(String newStatus, String logMessage) {
            synchronized (logStream) {
                this.status = newStatus;
                if (logMessage != null) {
                    this.lastEventMessage = logMessage;
                }
            }
        }

        public void updateMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                   long processedTokens, long totalTokens,
                                   double tokensPerSec, double stepsPerSec,
                                   double estimatedRemainingSeconds, double currentLoss,
                                   double valLoss, double learningRate) {
            // Single atomic publication point for all metrics: readers of any
            // scalar see either the previous or the next complete sample, never
            // a mix (volatile field writes are individually visible; the update
            // order here makes the epoch/step pair monotonic).
            this.currentEpoch = epoch;
            this.totalEpochs = totalEpochs;
            this.currentStep = currentStep;
            this.totalSteps = totalSteps;
            this.processedTokens = processedTokens;
            this.totalTokens = totalTokens;
            this.tokensPerSec = tokensPerSec;
            this.stepsPerSec = stepsPerSec;
            this.estimatedRemainingSeconds = estimatedRemainingSeconds;
            this.currentLoss = currentLoss;
            if (valLoss > 0.0) {
                this.valLoss = valLoss;
                if (valLoss < this.bestValLoss) {
                    this.bestValLoss = valLoss;
                }
            }
            // Perplexity is derived from the measured per-token negative log-likelihood:
            // PPL = exp(NLL). Reported only when a real loss exists (never a fabricated
            // 1-loss heuristic).
            this.perplexity = (currentLoss > 0.0 && Double.isFinite(currentLoss))
                    ? Math.exp(currentLoss) : 0.0;
            if (valLoss > 0.0 && Double.isFinite(valLoss)) {
                this.valPerplexity = Math.exp(valLoss);
            }
            if (learningRate > 0.0) {
                this.learningRate = learningRate;
            }

            Runtime runtime = Runtime.getRuntime();
            this.ramUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0);
            this.ramTotalMb = runtime.totalMemory() / (1024.0 * 1024.0);
            refreshCpuPercent();
        }

        public JSONObject toJsonObject() {
            JSONObject json = new JSONObject();
            json.put("sessionId", sessionId);
            json.put("status", status);
            json.put("startTimeMs", startTimeMs);
            long durationNow = durationMs > 0 ? durationMs : (startTimeMs > 0 ? System.currentTimeMillis() - startTimeMs : 0);
            json.put("durationMs", durationNow);
            json.put("elapsedMillis", durationNow);
            json.put("currentEpoch", currentEpoch);
            json.put("totalEpochs", totalEpochs);
            json.put("currentStep", currentStep);
            json.put("totalSteps", totalSteps);
            json.put("currentSample", currentSample);
            json.put("totalSamples", totalSamples);
            json.put("processedTokens", processedTokens);
            json.put("totalTokens", totalTokens);
            // Non-finite metrics are omitted (never coerced to zero) so NaN/Infinity can
            // never reach JSON serialization, even after a failed or diverged run.
            putFinite(json, "currentLoss", currentLoss);
            putFinite(json, "valLoss", valLoss);
            putFiniteOr(json, "bestValLoss", bestValLoss == Double.MAX_VALUE ? 0.0 : bestValLoss, 0.0);
            putFinite(json, "perplexity", perplexity);
            putFinite(json, "validationPerplexity", valPerplexity);
            json.put("skippedBatches", skippedBatches);
            putFinite(json, "tokensPerSec", tokensPerSec);
            putFinite(json, "stepsPerSec", stepsPerSec);
            putFiniteOr(json, "estimatedRemainingSeconds", estimatedRemainingSeconds, -1.0);
            putFiniteOr(json, "initialEtaSeconds", initialEtaSeconds, -1.0);
            json.put("etaConfidence", etaConfidence);
            putFinite(json, "ramUsedMb", ramUsedMb);
            putFinite(json, "ramTotalMb", ramTotalMb);
            putFinite(json, "cpuPercent", cpuPercent);
            json.put("gpuStatus", gpuStatus);
            json.put("lastEventMessage", lastEventMessage);

            // Derived progress percentage: real when step/token counters exist,
            // otherwise an explicit -1 (unavailable) so clients render an honest '—'.
            int progressPercent = -1;
            if (totalSteps > 0) {
                progressPercent = (int) Math.min(100, Math.max(0, (100.0 * currentStep / totalSteps)));
            } else if (totalTokens > 0) {
                progressPercent = (int) Math.min(100, Math.max(0, (100.0 * processedTokens / totalTokens)));
            }
            json.put("progressPercent", progressPercent);

            // UI-compatible aliases (renderer.js field names) derived from the same measured values.
            putFinite(json, "trainingLoss", currentLoss);
            putFinite(json, "validationLoss", valLoss);
            putFinite(json, "stepsPerSecond", stepsPerSec);
            putFiniteOr(json, "estimatedRemainingMillis", estimatedRemainingSeconds * 1000.0, -1.0);
            // learningRate is reported only when the optimizer has published it;
            // otherwise an honest -1 (unavailable) marker.
            putFiniteOr(json, "learningRate", learningRate, -1.0);

            org.json.JSONArray histArr = new org.json.JSONArray();
            synchronized (history) {
                for (MetricSample s : history) {
                    histArr.put(s.toJsonObject());
                }
            }
            json.put("history", histArr);

            org.json.JSONArray logArr = new org.json.JSONArray();
            synchronized (logStream) {
                for (DiagnosticEvent e : logStream) {
                    logArr.put(e.toJsonObject());
                }
            }
            json.put("logStream", logArr);

            return json;
        }
    }

    private static ForgeSessionManager instance;
    private Orchestrator orchestrator;
    private final java.util.Map<String, List<RuntimeEvent>> eventBuffer = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer> activeTrainers = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter> activeGpuTrainers = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, TrainingTelemetry> telemetryMap = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, java.util.List<eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener>> trainerListeners = new java.util.concurrent.ConcurrentHashMap<>();
    private final AutomaticArchitectureGenerator architectureGenerator = new AutomaticArchitectureGenerator();

    /**
     * Timestamps of the last session-resolution diagnostic per unknown session ID.
     * Unknown IDs can be requested repeatedly (page pollers, stale UI state, other
     * namespaces); logging every occurrence floods the console, so each ID is
     * reported at most once per window. Bounded to prevent unbounded growth under
     * ID churn. This is diagnostic only: a missed lookup is NEVER silently resolved
     * to a different session.
     */
    private static final long SESSION_LOG_DEDUP_WINDOW_MS = 60_000L;
    private final java.util.Map<String, Long> lastSessionLogAt = new java.util.LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;
        @Override
        protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> eldest) {
            return size() > 256;
        }
    };
    private volatile boolean recoveredFromRestart = false;

    private static volatile java.nio.file.Path forgeStateDirOverride = null;

    /**
     * Test seam: overrides the directory used for persisted forge session state.
     * Production code never calls this.
     */
    public static void setForgeStateDirectory(java.nio.file.Path dir) {
        forgeStateDirOverride = dir;
    }

    public static java.nio.file.Path getForgeStateDirectory() {
        if (forgeStateDirOverride != null) {
            return forgeStateDirOverride;
        }
        String codebase = eu.kalafatic.evolution.controller.manager.ProjectModelManager.getCodebasePath();
        if (codebase != null && !codebase.trim().isEmpty()) {
            return java.nio.file.Paths.get(codebase, "workspace", "forge-state");
        }
        return java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "evo-forge-state");
    }

    private ForgeSessionManager() {}

    public static synchronized ForgeSessionManager getInstance() {
        if (instance == null) {
            instance = new ForgeSessionManager();
        }
        return instance;
    }

    public String getActiveTrainingSessionId() {
        // An active trainer registration is authoritative even when the session is a
        // diagnostic/test id that has no persisted ForgeSession yet. Requiring the
        // ForgeSession lookup here made an actually-running trainer invisible and
        // allowed GPU verification to run concurrently with training.
        for (java.util.Map.Entry<String, eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer> entry : activeTrainers.entrySet()) {
            if (entry.getValue() != null) {
                return entry.getKey();
            }
        }
        // GPU (EVO-CUDA) trainers are tracked in a separate map; they are equally
        // authoritative for "is training active" resolution.
        for (java.util.Map.Entry<String, eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter> entry : activeGpuTrainers.entrySet()) {
            if (entry.getValue() != null) {
                return entry.getKey();
            }
        }
        for (java.util.Map.Entry<String, TrainingTelemetry> entry : telemetryMap.entrySet()) {
            if (entry.getValue() != null && ("RUNNING".equals(entry.getValue().status) || "TRAINING".equals(entry.getValue().status))
                    && findSessionById(entry.getKey()) != null) {
                return entry.getKey();
            }
        }
        for (ForgeSession s : getSessions()) {
            if (s != null && s.getStatus() == ForgeStatus.TRAINING) {
                return s.getSessionId();
            }
        }
        return null;
    }

    /**
     * Authoritative resolution of the currently selected Forge session, expressed as the
     * canonical {@link ForgeSession#getSessionId()} (UUID). This is the single source of
     * truth that the Forge Models page / Training Monitor must bind to — not the AI
     * Commander chat-thread id, which lives in a different namespace.
     *
     * <p>Resolution order (first non-empty wins):
     * <ol>
     *   <li>the actively training session ({@link #getActiveTrainingSessionId()});</li>
     *   <li>the first session whose telemetry is not IDLE/UNKNOWN (a completed/paused/failed
     *       run that still owns its historical graph);</li>
     *   <li>the default session ({@link #findDefaultSession()});</li>
     * </ol>
     * Returns {@code null} only when no Forge session exists at all.
     */
    /**
     * The global EVO session UUID currently selected in AI Commander. This is the single
     * cross-application identity: it is set by the AI Commander on every session selection
     * and consumed by Forge, the Training Monitor and the Darwin engine. It is a pointer to
     * the authoritative selection, NOT a second session manager.
     */
    private volatile String currentGlobalSessionId;

    /** Propagates the globally selected EVO session UUID from the AI Commander. */
    public void setCurrentGlobalSessionId(String globalSessionId) {
        this.currentGlobalSessionId = globalSessionId;
    }

    /**
     * The currently selected session identity. Prefers the global EVO session UUID
     * propagated from the AI Commander; falls back to the active-training/default Forge
     * session only when no global selection has been propagated (e.g. headless or legacy
     * callers that predate the global-session architecture).
     */
    public String getCurrentSessionId() {
        if (currentGlobalSessionId != null && !currentGlobalSessionId.trim().isEmpty()) {
            return currentGlobalSessionId;
        }
        String active = getActiveTrainingSessionId();
        if (active != null && !active.trim().isEmpty()) {
            return active;
        }
        for (ForgeSession s : getSessions()) {
            if (s == null || s.getSessionId() == null) {
                continue;
            }
            TrainingTelemetry t = getTelemetry(s.getSessionId());
            if (t != null && t.status != null && !"IDLE".equals(t.status) && !"UNKNOWN".equals(t.status)) {
                return s.getSessionId();
            }
        }
        ForgeSession def = findDefaultSession();
        if (def != null && def.getSessionId() != null) {
            return def.getSessionId();
        }
        return null;
    }

    public void initialize(Orchestrator orchestrator) {
        this.orchestrator = orchestrator;
        if (orchestrator != null && orchestrator.getForgeSessions().isEmpty()) {
            seedDefaultSessions();
        }
        recoverFromRestart();
    }

    /**
     * Persists the last known execution state of a forge session so that after
     * an application restart the UI can reconstruct the correct session state
     * from persisted information instead of assuming IDLE. Called on every
     * state transition (training start, terminal states, failure updates).
     */
    public void persistSessionState(String sessionId) {
        if (sessionId == null) return;
        ForgeSession s = findSessionById(sessionId);
        if (s == null) s = findSession(sessionId);
        String key = s != null ? s.getSessionId() : sessionId;

        JSONObject state = new JSONObject();
        state.put("sessionId", key);
        if (s != null) {
            state.put("sessionName", s.getName() != null ? s.getName() : "");
            state.put("modelType", s.getSelectedModelType() != null ? s.getSelectedModelType() : "");
            state.put("emfStatus", s.getStatus() != null ? s.getStatus().getName() : "IDLE");
            state.put("createdAt", s.getCreatedAt());
        }
        state.put("workflowStatus", getUiState(key).optString("forge.workflow.status", ""));

        TrainingTelemetry telemetry = telemetryMap.get(key);
        if (telemetry == null && !key.equals(sessionId)) {
            telemetry = telemetryMap.get(sessionId);
        }
        if (telemetry != null) {
            state.put("status", telemetry.status);
            state.put("startTimeMs", telemetry.startTimeMs);
            state.put("durationMs", telemetry.durationMs);
            state.put("currentEpoch", telemetry.currentEpoch);
            state.put("totalEpochs", telemetry.totalEpochs);
            state.put("currentStep", telemetry.currentStep);
            state.put("totalSteps", telemetry.totalSteps);
            state.put("processedTokens", telemetry.processedTokens);
            state.put("totalTokens", telemetry.totalTokens);
            state.put("currentLoss", telemetry.currentLoss);
            state.put("valLoss", telemetry.valLoss);
            state.put("learningRate", telemetry.learningRate);
            state.put("lastEventMessage", telemetry.lastEventMessage != null ? telemetry.lastEventMessage : "");

            // Persist a bounded portion of the timestamped metric history so
            // graphs can be reconstructed after an application restart.
            org.json.JSONArray histArr = new org.json.JSONArray();
            List<MetricSample> histCopy;
            synchronized (telemetry.history) {
                histCopy = new ArrayList<>(telemetry.history);
            }
            int start = Math.max(0, histCopy.size() - 500);
            for (int i = start; i < histCopy.size(); i++) {
                histArr.put(histCopy.get(i).toJsonObject());
            }
            state.put("history", histArr);
        } else {
            state.put("status", "UNKNOWN");
        }
        state.put("persistedAt", System.currentTimeMillis());

        java.nio.file.Path dir = getForgeStateDirectory();
        try {
            Files.createDirectories(dir);
            java.nio.file.Path target = dir.resolve(key + ".json");
            java.nio.file.Path tmp = dir.resolve(key + ".json.tmp");
            Files.writeString(tmp, state.toString());
            try {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            System.err.println("[FORGE][STATE][WARN] Could not persist forge session state for '" + key + "': " + e.getMessage());
        }
    }

    /**
     * Restores persisted session state after an application restart. A session
     * whose persisted state was active (RUNNING/TRAINING/PAUSED) when the
     * application terminated is honestly marked INTERRUPTED: the trainer no
     * longer exists, but checkpoints survive in the stable run folder and a new
     * training run resumes from them.
     */
    public void recoverFromRestart() {
        if (recoveredFromRestart) return;
        recoveredFromRestart = true;

        java.nio.file.Path dir = getForgeStateDirectory();
        if (!Files.isDirectory(dir)) return;

        try (java.util.stream.Stream<java.nio.file.Path> stream = Files.list(dir)) {
            for (java.nio.file.Path f : stream.filter(p -> p.getFileName().toString().endsWith(".json")).collect(java.util.stream.Collectors.toList())) {
                try {
                    JSONObject state = new JSONObject(Files.readString(f));
                    String sessionId = state.optString("sessionId", "");
                    String persistedStatus = state.optString("status", "UNKNOWN");
                    if (sessionId.isEmpty()) continue;

                    if ("RUNNING".equals(persistedStatus) || "TRAINING".equals(persistedStatus) || "PAUSED".equals(persistedStatus)) {
                        ForgeSession s = findSessionById(sessionId);
                        if (s != null) {
                            s.setStatus(ForgeStatus.IDLE);
                            TrainingTelemetry telemetry = getTelemetry(sessionId);
                            telemetry.setStatus("INTERRUPTED", "Training interrupted by application restart; resume by starting the forge session again (checkpoints are preserved).");
                            telemetry.currentEpoch = state.optInt("currentEpoch", 0);
                            telemetry.totalEpochs = state.optInt("totalEpochs", 0);
                            telemetry.currentStep = state.optInt("currentStep", 0);
                            telemetry.totalSteps = state.optInt("totalSteps", 0);
                            telemetry.currentLoss = state.optDouble("currentLoss", 0.0);
                            telemetry.valLoss = state.optDouble("valLoss", 0.0);
                            telemetry.learningRate = state.optDouble("learningRate", -1.0);
                            restorePersistedHistory(telemetry, state);
                            updateWorkflowStatus(sessionId, "RECOVERED_INTERRUPTED");
                            publishEvent(s, RuntimeEventType.FORGE_TRAINING_FAILED, "RECOVERED_INTERRUPTED");
                            System.out.println("[FORGE][STATE] Recovered session '" + sessionId + "' from persisted state: " + persistedStatus + " -> INTERRUPTED");
                        }
                    } else if (!"UNKNOWN".equals(persistedStatus) && !"IDLE".equals(persistedStatus)) {
                        // Terminal states survive the restart as-is (e.g. COMPLETED/FAILED
                        // history remains visible in telemetry without re-running).
                        TrainingTelemetry telemetry = getTelemetry(sessionId);
                        if ("IDLE".equals(telemetry.status)) {
                            telemetry.setStatus(persistedStatus, "Recovered from persisted session state.");
                            telemetry.currentEpoch = state.optInt("currentEpoch", 0);
                            telemetry.totalEpochs = state.optInt("totalEpochs", 0);
                            telemetry.currentLoss = state.optDouble("currentLoss", 0.0);
                            telemetry.valLoss = state.optDouble("valLoss", 0.0);
                            telemetry.learningRate = state.optDouble("learningRate", -1.0);
                            restorePersistedHistory(telemetry, state);
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[FORGE][STATE][WARN] Could not restore forge session state from '" + f.getFileName() + "': " + e.getMessage());
                }
            }
        } catch (IOException e) {
            System.err.println("[FORGE][STATE][WARN] Could not scan forge state directory: " + e.getMessage());
        }
    }

    private void restorePersistedHistory(TrainingTelemetry telemetry, JSONObject state) {
        org.json.JSONArray histArr = state.optJSONArray("history");
        if (histArr == null || telemetry == null) return;
        synchronized (telemetry.history) {
            telemetry.history.clear();
            int start = Math.max(0, histArr.length() - 1000);
            for (int i = start; i < histArr.length(); i++) {
                try {
                    JSONObject obj = histArr.optJSONObject(i);
                    if (obj != null) {
                        telemetry.history.add(MetricSample.fromJsonObject(obj));
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    private Orchestrator getOrchestratorModel() {
        if (orchestrator != null) return orchestrator;
        Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
        if (orch == null) {
            // Headless products have no Eclipse workspace project that binds the
            // EMF Orchestrator model into OrchestratorServiceImpl. Fall back to the
            // authoritative ResourceManager, which lazily loads or creates the model
            // through ProjectModelManager (documented headless-safe path).
            try {
                orch = eu.kalafatic.evolution.controller.resource.ResourceManager
                        .getInstance().getOrchestrator();
            } catch (Exception e) {
                System.err.println("[ForgeSessionManager] Could not load orchestrator model via ResourceManager: " + e.getMessage());
                return null;
            }
        }
        return orch;
    }

    private void seedDefaultSessions() {
        // 0. Self-Evo Forging
        ForgeSession s0 = createSession("Self-Evo Forging", "SELF_EVO");
        s0.getModelState().setModelGraph("{\"nodes\":[{\"id\":\"se1\",\"name\":\"Scanner\",\"type\":\"CUSTOM\",\"x\":100,\"y\":150},{\"id\":\"se2\",\"name\":\"Data Enhancer\",\"type\":\"ATTENTION\",\"x\":250,\"y\":150},{\"id\":\"se3\",\"name\":\"Trainer\",\"type\":\"TRANSFORMER\",\"x\":400,\"y\":150},{\"id\":\"se4\",\"name\":\"GGUF Export\",\"type\":\"LAYER\",\"x\":550,\"y\":150}],\"links\":[{\"source\":\"se1\",\"target\":\"se2\"},{\"source\":\"se2\",\"target\":\"se3\"},{\"source\":\"se3\",\"target\":\"se4\"}]}");

        // 1. Simple Neuron
        ForgeSession s1 = createSession("Simple Neuron", "NEURON");
        s1.getModelState().setModelGraph("{\"nodes\":[{\"id\":\"n1\",\"name\":\"input_1\",\"type\":\"NEURON\",\"x\":100,\"y\":100},{\"id\":\"n2\",\"name\":\"bias\",\"type\":\"NEURON\",\"x\":100,\"y\":200},{\"id\":\"n3\",\"name\":\"output\",\"type\":\"NEURON\",\"x\":300,\"y\":150}],\"links\":[{\"source\":\"n1\",\"target\":\"n3\"},{\"source\":\"n2\",\"target\":\"n3\"}]}");

        // 2. Transformer Experiment
        ForgeSession s2 = createSession("Transformer Experiment", "TRANSFORMER");
        s2.getModelState().setModelGraph("{\"nodes\":[{\"id\":\"t1\",\"name\":\"embedding\",\"type\":\"LAYER\",\"x\":50,\"y\":200},{\"id\":\"t2\",\"name\":\"attn_block_1\",\"type\":\"ATTENTION\",\"x\":200,\"y\":200},{\"id\":\"t3\",\"name\":\"ffn_1\",\"type\":\"LAYER\",\"x\":350,\"y\":200},{\"id\":\"t4\",\"name\":\"head\",\"type\":\"LAYER\",\"x\":500,\"y\":200}],\"links\":[{\"source\":\"t1\",\"target\":\"t2\"},{\"source\":\"t2\",\"target\":\"t3\"},{\"source\":\"t3\",\"target\":\"t4\"}]}");

        // 3. Image Classifier (CNN)
        ForgeSession s3 = createSession("Image Classifier (CNN)", "CNN");
        s3.getModelState().setModelGraph("{\"nodes\":[{\"id\":\"c1\",\"name\":\"conv_2d\",\"type\":\"LAYER\",\"x\":100,\"y\":100},{\"id\":\"c2\",\"name\":\"max_pool\",\"type\":\"LAYER\",\"x\":100,\"y\":200},{\"id\":\"c3\",\"name\":\"flatten\",\"type\":\"LAYER\",\"x\":300,\"y\":100},{\"id\":\"c4\",\"name\":\"dense_out\",\"type\":\"LAYER\",\"x\":300,\"y\":200}],\"links\":[{\"source\":\"c1\",\"target\":\"c2\"},{\"source\":\"c2\",\"target\":\"c3\"},{\"source\":\"c3\",\"target\":\"c4\"}]}");

        // 4. Sentiment Analysis (RNN)
        ForgeSession s4 = createSession("Sentiment Analysis (RNN)", "EXPERIMENTAL");
        s4.getModelState().setModelGraph("{\"nodes\":[{\"id\":\"r1\",\"name\":\"embedding\",\"type\":\"LAYER\",\"x\":50,\"y\":150},{\"id\":\"r2\",\"name\":\"lstm_cell\",\"type\":\"CUSTOM\",\"x\":200,\"y\":150},{\"id\":\"r3\",\"name\":\"dense_head\",\"type\":\"LAYER\",\"x\":350,\"y\":150}],\"links\":[{\"source\":\"r1\",\"target\":\"r2\"},{\"source\":\"r2\",\"target\":\"r3\"}]}");
    }

    public List<ForgeSession> getSessions() {
        Orchestrator orch = getOrchestratorModel();
        if (orch == null) return new ArrayList<>();
        return orch.getForgeSessions();
    }

    public ForgeSession createSession(String name, String modelType) {
        return createSession(name, modelType, false);
    }

    public ForgeSession createSession(String name, String modelType, boolean isDemo) {
        return createSessionWithId(UUID.randomUUID().toString(), name, modelType, isDemo);
    }

    /**
     * Creates a Forge session with an explicit session id. This is used by
     * {@link #getOrCreateForgeSession(String)} to bind a Forge session directly to a global
     * EVO session UUID (the single cross-application identity), and by the default seeding
     * path with a fresh random UUID.
     */
    public ForgeSession createSessionWithId(String sessionId, String name, String modelType) {
        return createSessionWithId(sessionId, name, modelType, false);
    }

    public ForgeSession createSessionWithId(String sessionId, String name, String modelType, boolean isDemo) {
        Orchestrator orch = getOrchestratorModel();
        if (orch == null) return null;

        ForgeSession session = OrchestrationFactory.eINSTANCE.createForgeSession();

        eu.kalafatic.evolution.model.orchestration.Git git = eu.kalafatic.evolution.model.orchestration.OrchestrationFactory.eINSTANCE.createGit();
        git.setRepositoryUrl(eu.kalafatic.evolution.controller.tools.EclipseGitEvoTool.getRepositoryRemote(eu.kalafatic.evolution.controller.tools.EclipseGitEvoTool.REPO_LLM));
        git.setLocalPath(eu.kalafatic.evolution.controller.tools.EclipseGitEvoTool.getRepositoryPath(eu.kalafatic.evolution.controller.tools.EclipseGitEvoTool.REPO_LLM));
        git.setBranch(eu.kalafatic.evolution.controller.tools.EclipseGitEvoTool.getRepositoryBranch(eu.kalafatic.evolution.controller.tools.EclipseGitEvoTool.REPO_LLM));
        session.setGit(git);

        session.setSessionId(sessionId);
        session.setName(name);
        session.setSelectedModelType(modelType);
        session.setCreatedAt(System.currentTimeMillis());
        session.setLastModified(System.currentTimeMillis());
        session.setStatus(ForgeStatus.IDLE);
        System.out.println("[SESSION][CREATE] sessionId=" + session.getSessionId()
                + " name=" + name + " modelType=" + modelType);

        SessionModelState state = OrchestrationFactory.eINSTANCE.createSessionModelState();
        state.setSessionId(session.getSessionId());
        state.setModelGraph("{}");
        state.setHyperparameters("{}");
        session.setModelState(state);

        orch.getForgeSessions().add(session);

        if (isDemo) {
            updateUiState(session.getSessionId(), "isDemo", true);
        }

        if (isDemo || modelType != null) {
            generateArchitecture(session, modelType);
        }

        publishEvent(session, RuntimeEventType.FORGE_SESSION_CREATED, "SESSION_CREATED");

        return session;
    }

    public void generateArchitecture(ForgeSession session, String modelType) {
        String currentParams = session.getModelState().getHyperparameters();
        JSONObject uiState = (currentParams != null && !currentParams.isEmpty() && !currentParams.equals("{}")) ? new JSONObject(currentParams) : new JSONObject();

        AutomaticArchitectureGenerator.ArchitectureResult result = architectureGenerator.generate(modelType, uiState);
        session.getModelState().setModelGraph(result.graph);

        // Merge with existing uiState to preserve workflow status
        JSONObject defaults = result.defaults;
        for (Object keyObj : uiState.keySet()) {
            String key = (String) keyObj;
            if (!defaults.has(key)) defaults.put(key, uiState.get(key));
        }
        session.getModelState().setHyperparameters(defaults.toString());
        session.setSelectedModelType(modelType);
        session.setLastModified(System.currentTimeMillis());

        updateWorkflowStatus(session.getSessionId(), "ARCH_GENERATED");
        if (uiState.optBoolean("isDemo", false)) {
            updateUiState(session.getSessionId(), "isDemo", true);
        }
        publishEvent(session, RuntimeEventType.FORGE_MODEL_CHANGED, "ARCHITECTURE_GENERATED");
    }

    public boolean deleteSession(String sessionId) {
        if (sessionId == null) return false;
        Orchestrator orch = getOrchestratorModel();
        if (orch == null) return false;

        ForgeSession toRemove = findSessionById(sessionId);
        if (toRemove == null) {
            toRemove = findSession(sessionId);
        }

        if (toRemove != null) {
            String resolvedId = toRemove.getSessionId();
            synchronized (orch.getForgeSessions()) {
                orch.getForgeSessions().remove(toRemove);
            }

            // Stop active trainer for deleted session
            eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer trainer = activeTrainers.remove(resolvedId);
            if (trainer != null) {
                trainer.requestStop();
            }
            if (!resolvedId.equals(sessionId)) {
                activeTrainers.remove(sessionId);
            }
            java.util.List<eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener> removedListeners = trainerListeners.remove(resolvedId);
            if (trainer != null && removedListeners != null) {
                for (eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener l : removedListeners) {
                    trainer.removeProgressListener(l);
                }
            }
            if (!resolvedId.equals(sessionId)) {
                trainerListeners.remove(sessionId);
            }

            // Publish the deletion notification (so live subscribers are informed),
            // THEN clean up the event buffer for the deleted session: the buffer
            // must be empty for the deleted session afterwards.
            publishEvent(toRemove, RuntimeEventType.VIEW_UPDATED, "SESSION_DELETED");

            eventBuffer.remove(resolvedId);
            if (!resolvedId.equals(sessionId)) {
                eventBuffer.remove(sessionId);
            }

            telemetryMap.remove(resolvedId);
            if (!resolvedId.equals(sessionId)) {
                telemetryMap.remove(sessionId);
            }
            return true;
        }
        return false;
    }

    public ForgeSession cloneSession(String sessionId, String newName) {
        ForgeSession original = findSessionById(sessionId);
        if (original == null) {
            original = findSession(sessionId);
        }
        if (original == null) return null;

        ForgeSession clone = createSession(newName, original.getSelectedModelType());
        if (original.getModelState() != null && clone.getModelState() != null) {
            clone.getModelState().setModelGraph(original.getModelState().getModelGraph());
            clone.getModelState().setHyperparameters(original.getModelState().getHyperparameters());
            clone.getModelState().setDatasetBindings(original.getModelState().getDatasetBindings());
        }

        publishEvent(clone, RuntimeEventType.VIEW_UPDATED, "SESSION_CLONED");
        return clone;
    }

    public ForgeSession findSessionById(String sessionId) {
        if (sessionId == null) return null;
        Orchestrator orch = getOrchestratorModel();
        if (orch == null) return null;
        synchronized (orch.getForgeSessions()) {
            return orch.getForgeSessions().stream()
                    .filter(s -> s != null && sessionId.equals(s.getSessionId()))
                    .findFirst().orElse(null);
        }
    }

    /**
     * Resolves a forge session by its canonical ID, or — for callers that only hold
     * a display name — by case-insensitive name. A non-empty identifier that matches
     * neither is treated as INVALID REQUEST and returns {@code null}: it is never
     * silently substituted with another (e.g. the default) session. Callers that
     * genuinely want the default session must use {@link #findDefaultSession()}.
     *
     * <p>A {@code null}/blank identifier is interpreted as an explicit
     * "select default" request and returns {@link #findDefaultSession()}.
     */
    public ForgeSession findSession(String sessionId) {
        if (sessionId == null || sessionId.trim().isEmpty()) {
            return findDefaultSession();
        }
        Orchestrator orch = getOrchestratorModel();
        if (orch == null) return null;

        ForgeSession found = findSessionById(sessionId);
        if (found != null) return found;

        synchronized (orch.getForgeSessions()) {
            found = orch.getForgeSessions().stream()
                    .filter(s -> s != null && s.getName() != null && s.getName().equalsIgnoreCase(sessionId))
                    .findFirst().orElse(null);
        }
        if (found != null) return found;

        logSessionNotFound(sessionId);
        return null;
    }

    /**
     * Explicitly selects the default forge session ("Self-Evo Forging") — the single
     * well-defined entry point for callers that want the default session rather than a
     * specific one. This is an intentional SELECT DEFAULT operation, not a fallback:
     * it is never reached implicitly for an arbitrary missing session ID.
     *
     * <p>Returns the seeded "Self-Evo Forging" session when present, otherwise the
     * first session, otherwise {@code null}. Never creates a session as a side effect.
     */
    public ForgeSession findDefaultSession() {
        Orchestrator orch = getOrchestratorModel();
        if (orch == null) return null;
        synchronized (orch.getForgeSessions()) {
            for (ForgeSession s : orch.getForgeSessions()) {
                if (s != null && "Self-Evo Forging".equals(s.getName())) {
                    return s;
                }
            }
            if (!orch.getForgeSessions().isEmpty()) {
                return orch.getForgeSessions().get(0);
            }
        }
        return null;
    }

    /**
     * Logs a failed session resolution at most once per dedup key within the
     * configured window, so repeated lookups of the same stale/foreign ID (page
     * pollers, mismatched namespaces) produce a single, clear INVALID-REQUEST
     * diagnostic instead of flooding the log. This is diagnostic only — the lookup
     * still returns {@code null} and no other session is touched.
     */
    private void logSessionNotFound(String sessionId) {
        long now = System.currentTimeMillis();
        synchronized (lastSessionLogAt) {
            Long last = lastSessionLogAt.get(sessionId);
            if (last != null && now - last < SESSION_LOG_DEDUP_WINDOW_MS) {
                return;
            }
            lastSessionLogAt.put(sessionId, now);
        }
        System.err.println("[SESSION][ERROR] sessionId=" + sessionId
                + " reason=NOT_FOUND operation=RESOLVE (no session substitution performed; caller must handle a missing session)");
    }

    public void updateModel(String sessionId, String modelGraph) {
        ForgeSession session = findSession(sessionId);
        if (session != null) {
            session.getModelState().setModelGraph(modelGraph);
            session.setLastModified(System.currentTimeMillis());
            publishEvent(session, RuntimeEventType.FORGE_MODEL_CHANGED, "MODEL_CHANGED");
        }
    }

    public void updateStatus(String sessionId, ForgeStatus status) {
        ForgeSession session = findSession(sessionId);
        if (session != null) {
            session.setStatus(status);
            session.setLastModified(System.currentTimeMillis());
            RuntimeEventType type = (status == ForgeStatus.TRAINING) ? RuntimeEventType.FORGE_TRAINING_STARTED :
                                   (status == ForgeStatus.IDLE) ? RuntimeEventType.FORGE_TRAINING_STOPPED :
                                   RuntimeEventType.VIEW_UPDATED;

            if (status == ForgeStatus.TRAINING) {
                updateWorkflowStatus(sessionId, "TRAINING_ACTIVE");
            }

            publishEvent(session, type, "STATUS_CHANGED");
        }
    }

    public void updateWorkflowStatus(String sessionId, String status) {
        updateUiState(sessionId, "forge.workflow.status", status);
    }

    /**
     * Publishes the actual architecture of the run that is being trained so the live
     * monitor shows real parameters/dimensions/effective batch (especially for Model-Auto,
     * whose architecture is not known from the configured preset name).
     */
    public void updateModelInfo(String sessionId, long paramCount, int vocabSize, int dModel,
                                int layers, int heads, int maxSeqLen, int effectiveBatch) {
        if (sessionId == null || sessionId.trim().isEmpty()) return;
        TrainingTelemetry telemetry = getTelemetry(sessionId);
        if (telemetry == null) return;
        telemetry.modelParamCount = paramCount;
        telemetry.modelVocabSize = vocabSize;
        telemetry.modelDModel = dModel;
        telemetry.modelLayers = layers;
        telemetry.modelHeads = heads;
        telemetry.modelMaxSeqLen = maxSeqLen;
        telemetry.modelEffectiveBatch = effectiveBatch;
        publishTelemetryUpdated(sessionId);
    }

    public void updateUiState(String sessionId, String key, Object value) {
        ForgeSession session = resolveSessionForState(sessionId);
        if (session == null) {
            // A global EVO session (UUID or legacy chat id) has no Forge state yet: bind it
            // now so the configured datasets/hyperparameters persist under the SAME global
            // session id the Darwin engine and the Training Monitor later read from.
            String gid = resolveGlobalSessionId(sessionId);
            if (gid == null) gid = sessionId;
            session = getOrCreateForgeSession(gid);
        }
        if (session != null && session.getModelState() != null) {
            String current = session.getModelState().getHyperparameters();
            JSONObject json = (current != null && !current.isEmpty() && !current.equals("{}")) ? new JSONObject(current) : new JSONObject();

            // Try to parse number if possible for hyperparameters
            Object finalValue = value;
            if (value instanceof String) {
                try {
                    if (((String) value).contains(".")) {
                        finalValue = Double.parseDouble((String) value);
                    } else {
                        finalValue = Integer.parseInt((String) value);
                    }
                } catch (NumberFormatException e) {
                    // Stay as string
                }
            }
            json.put(key, finalValue);

            session.getModelState().setHyperparameters(json.toString());
            session.setLastModified(System.currentTimeMillis());

            // If structural property changed, regenerate architecture
            java.util.List<String> structuralProps = java.util.Arrays.asList("layers", "hidden_size", "filters", "heads", "vocab_size", "context_length", "d_model", "kernel_size");
            if (structuralProps.contains(key)) {
                generateArchitecture(session, session.getSelectedModelType());
            }

            publishEvent(session, RuntimeEventType.UI_STATE_UPDATED, "UI_STATE_UPDATED");
        }
    }

    public JSONObject getUiState(String sessionId) {
        ForgeSession session = resolveSessionForState(sessionId);
        if (session != null && session.getModelState() != null) {
            String current = session.getModelState().getHyperparameters();
            return (current != null && !current.isEmpty() && !current.equals("{}")) ? new JSONObject(current) : new JSONObject();
        }
        return new JSONObject();
    }

    public String generateSyntheticDataset(String type) {
        return "{\"type\": \"" + type + "\", \"samples\": 1000, \"status\": \"generated\"}";
    }

    /**
     * Resolves any EVO session reference to the single canonical {@link ForgeSession}
     * holding the Forge training state. The global EVO session is the ONE identity shared
     * across the EVO family; a Forge training state is associated with it by keying the
     * Forge session's {@code sessionId} on the global EVO session UUID (see
     * {@link #getOrCreateForgeSession(String)}).
     *
     * <p>Resolution order (first match wins, otherwise {@code null} — a missing session is
     * NEVER silently substituted with another session):
     * <ol>
     *   <li>exact {@link ForgeSession#getSessionId()} match (a global EVO session UUID or a
     *       legacy Forge UUID);</li>
     *   <li>a global EVO session UUID / legacy chat id mapped through the orchestrator's
     *       {@code AiChat.sessions} to the associated Forge session;</li>
     *   <li>a case-insensitive Forge session display-name match (legacy demo sessions).</li>
     * </ol>
     */
    private ForgeSession resolveSessionForState(String sessionId) {
        if (sessionId == null || sessionId.trim().isEmpty()) {
            return null;
        }
        ForgeSession s = findSessionById(sessionId);
        if (s != null) {
            return s;
        }
        // Map a global EVO session UUID / legacy chat id to its associated Forge session.
        String globalUuid = resolveGlobalSessionId(sessionId);
        if (globalUuid != null) {
            ForgeSession gs = findSessionById(globalUuid);
            if (gs != null) {
                return gs;
            }
        }
        Orchestrator orch = getOrchestratorModel();
        if (orch != null) {
            synchronized (orch.getForgeSessions()) {
                for (ForgeSession fs : orch.getForgeSessions()) {
                    if (fs != null && fs.getName() != null && fs.getName().equalsIgnoreCase(sessionId)) {
                        return fs;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Maps any EVO session reference — a global EVO session UUID or a legacy chat id
     * (display name) — to the canonical global EVO session UUID, or {@code null} when the
     * reference does not correspond to any AI Commander session. This is the bridge between
     * the human-readable chat id and the global UUID that is the single cross-application
     * identity.
     */
    public String resolveGlobalSessionId(String ref) {
        if (ref == null) return null;
        String t = ref.trim();
        if (t.isEmpty()) return null;
        Orchestrator orch = getOrchestratorModel();
        if (orch == null || orch.getAiChat() == null) return null;
        synchronized (orch.getAiChat().getSessions()) {
            for (eu.kalafatic.evolution.model.orchestration.ChatSession cs : orch.getAiChat().getSessions()) {
                if (cs == null) continue;
                String gid = cs.getGlobalSessionId();
                if (gid != null && gid.equals(t)) {
                    return gid; // already the global UUID
                }
                if (t.equals(cs.getId())) {
                    return gid; // legacy chat id -> global UUID (null if not yet backfilled)
                }
            }
        }
        return null;
    }

    /**
     * Returns (or lazily creates) the Forge session whose {@code sessionId} is the given
     * global EVO session UUID. This is the single association point between the global EVO
     * session and its Forge training state: telemetry, uiState, dataset configuration and
     * the active trainer are all keyed by the same global UUID.
     *
     * <p>Returns {@code null} for a blank input. Never creates a session for a non-global
     * (legacy Forge UUID) reference.
     */
    public ForgeSession getOrCreateForgeSession(String globalSessionId) {
        if (globalSessionId == null || globalSessionId.trim().isEmpty()) {
            return null;
        }
        ForgeSession existing = findSessionById(globalSessionId);
        if (existing != null) {
            return existing;
        }
        String displayName = chatDisplayNameFor(globalSessionId);
        ForgeSession created = createSessionWithId(globalSessionId, displayName != null ? displayName : "EVO Session", null);
        // One-time migration: carry over the configured training state (dataset folders,
        // model size, epochs, ...) from the legacy default "Self-Evo Forging" session so a
        // previously-configured dataset is used immediately under the new global id. Without
        // this, the Darwin engine reads an empty uiState under the global UUID and silently
        // falls back to the chat target folder.
        migrateFromLegacyDefault(globalSessionId);
        return created;
    }

    /**
     * Copies missing configuration keys (dataset folders, model size, epochs, ...) from the
     * legacy seeded "Self-Evo Forging" session into a newly created global-EVO-session Forge
     * session. Runs once per new session; never overwrites an already-present key, so a
     * user's later edits always win.
     */
    private void migrateFromLegacyDefault(String targetSessionId) {
        try {
            ForgeSession def = findDefaultSession();
            if (def == null || def.getSessionId() == null || def.getSessionId().equals(targetSessionId)) {
                return;
            }
            JSONObject defUi = getUiState(def.getSessionId());
            if (defUi == null || defUi.length() == 0) {
                return;
            }
            JSONObject targetUi = getUiState(targetSessionId);
            boolean migrated = false;
            for (Object keyObj : defUi.keySet()) {
                String key = String.valueOf(keyObj);
                if ("isDemo".equals(key) || "forge.workflow.status".equals(key)) {
                    continue;
                }
                if (targetUi.has(key)) {
                    continue;
                }
                updateUiState(targetSessionId, key, defUi.get(key));
                migrated = true;
            }
            if (migrated) {
                System.out.println("[SESSION][MIGRATE] Migrated legacy 'Self-Evo Forging' config to global session '" + targetSessionId + "'");
            }
        } catch (Exception ignored) {
            // Best-effort migration; never block session creation.
        }
    }

    private String chatDisplayNameFor(String globalSessionId) {
        Orchestrator orch = getOrchestratorModel();
        if (orch == null || orch.getAiChat() == null) return null;
        synchronized (orch.getAiChat().getSessions()) {
            for (eu.kalafatic.evolution.model.orchestration.ChatSession cs : orch.getAiChat().getSessions()) {
                if (cs != null && globalSessionId.equals(cs.getGlobalSessionId())) {
                    return cs.getId();
                }
            }
        }
        return null;
    }

    public TrainingTelemetry getTelemetry(String sessionId) {
        if (sessionId == null) return null;
        ForgeSession s = resolveSessionForState(sessionId);
        String key = s != null ? s.getSessionId() : sessionId;
        TrainingTelemetry telemetry = telemetryMap.computeIfAbsent(key, TrainingTelemetry::new);
        if (!key.equals(sessionId)) {
            telemetryMap.put(sessionId, telemetry);
        }
        return telemetry;
    }

    public void registerActiveTrainer(String sessionId, eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer trainer) {
        registerActiveTrainer(sessionId, trainer, false);
    }

    /**
     * Registers a running trainer with the session telemetry. When freshStart
     * is true (a genuinely new run, not a checkpoint resume), the previous
     * run's metric history and log stream are cleared so graphs never mix
     * measurements from different training runs of the same session.
     */
    public void registerActiveTrainer(String sessionId, eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer trainer, boolean freshStart) {
        if (sessionId == null || trainer == null) return;

        ForgeSession s = resolveSessionForState(sessionId);
        String key = s != null ? s.getSessionId() : sessionId;

        activeTrainers.put(key, trainer);
        if (!key.equals(sessionId)) activeTrainers.put(sessionId, trainer);

        TrainingTelemetry telemetry = getTelemetry(key);
        if (freshStart) {
            synchronized (telemetry.history) {
                telemetry.history.clear();
            }
            synchronized (telemetry.logStream) {
                telemetry.logStream.clear();
            }
            telemetry.bestValLoss = Double.MAX_VALUE;
            telemetry.learningRate = -1.0;
            telemetry.currentLoss = 0.0;
            telemetry.valLoss = 0.0;
            telemetry.perplexity = 0.0;
            telemetry.valPerplexity = 0.0;
            telemetry.skippedBatches = 0;
            telemetry.processedTokens = 0;
            telemetry.totalTokens = 0;
            telemetry.tokensPerSec = 0.0;
            telemetry.stepsPerSec = 0.0;
            telemetry.estimatedRemainingSeconds = 0.0;
            telemetry.currentEpoch = 0;
            telemetry.totalEpochs = 0;
            telemetry.currentStep = 0;
            telemetry.totalSteps = 0;
            telemetry.currentSample = 0;
            telemetry.totalSamples = 0;
            telemetry.modelParamCount = -1L;
            telemetry.modelVocabSize = -1;
            telemetry.modelDModel = -1;
            telemetry.modelLayers = -1;
            telemetry.modelHeads = -1;
            telemetry.modelMaxSeqLen = -1;
            telemetry.modelEffectiveBatch = -1;
        }
        telemetry.setStatus("RUNNING", "Training session attached to EvoLlmTrainer.");
        telemetry.startTimeMs = System.currentTimeMillis();
        telemetry.durationMs = 0;

        if (s != null) {
            s.setStatus(ForgeStatus.TRAINING);
            updateWorkflowStatus(s.getSessionId(), "TRAINING_ACTIVE");
            publishEvent(s, RuntimeEventType.FORGE_TRAINING_STARTED, "TRAINING_STARTED");
        }

        eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener listener =
                createTelemetryProgressListener(telemetry);
        trainer.addProgressListener(listener);
        // Keep the listener reference so it can be detached when the trainer is
        // unregistered; without removal, the trainer would retain the telemetry
        // reference chain for its whole lifetime.
        trainerListeners.computeIfAbsent(key, k -> new ArrayList<>()).add(listener);

        persistSessionState(key);
    }

    /**
     * Builds the single progress listener that publishes an active trainer's metrics into
     * the session {@link TrainingTelemetry} (loss, epochs, steps, samples and log stream).
     * It is shared by both the CPU trainer ({@code EvoLlmTrainer}) and the GPU adapter
     * ({@code GpuTrainingAdapter}) so a GPU run publishes exactly the same telemetry the
     * Forge page / Training Monitor reads.
     */
    private eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener createTelemetryProgressListener(
            final TrainingTelemetry telemetry) {
        return new eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener() {
            private long lastSampleTime = 0;
            private long lastPublishTime = 0;

            @Override
            public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount, double currentLoss) {
                onProgressMetrics(epoch, totalEpochs, sampleIndex, totalSamplesCount, 0, 0, 0, 0, 0, currentLoss);
            }

            @Override
            public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
                telemetry.updateMetrics(epoch, totalEpochs, telemetry.currentStep, telemetry.totalSteps,
                        telemetry.processedTokens, telemetry.totalTokens,
                        telemetry.tokensPerSec, telemetry.stepsPerSec,
                        telemetry.estimatedRemainingSeconds, trainLoss, valLoss, telemetry.learningRate);
                telemetry.addLog("INFO", String.format("Epoch %d/%d completed in %s | Train Loss: %.4f | Val Loss: %s",
                        epoch, totalEpochs, eu.kalafatic.utils.time.DateUtils.formatDuration(durationMs), trainLoss,
                        valLoss > 0 ? String.format("%.4f", valLoss) : "N/A"));
            }

            @Override
            public void onSkippedBatch(long cumulativeSkipped, String reason) {
                telemetry.skippedBatches = cumulativeSkipped;
                telemetry.addLog("WARN", "Skipped batch: " + reason);
            }

            @Override
            public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                           long processedTokens, long totalTokens,
                                           double tokensPerSec, double stepsPerSec,
                                           double estimatedRemainingSeconds, double currentLoss) {
                onProgressMetrics(epoch, totalEpochs, currentStep, totalSteps, processedTokens, totalTokens,
                        tokensPerSec, stepsPerSec, estimatedRemainingSeconds, currentLoss, -1.0);
            }

            @Override
            public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                           long processedTokens, long totalTokens,
                                           double tokensPerSec, double stepsPerSec,
                                           double estimatedRemainingSeconds, double currentLoss,
                                           double learningRate, int sampleIndex, int totalSamplesCount) {
                // Record the actual per-epoch sample position before delegating.
                telemetry.currentSample = sampleIndex;
                telemetry.totalSamples = totalSamplesCount;
                onProgressMetrics(epoch, totalEpochs, currentStep, totalSteps, processedTokens, totalTokens,
                        tokensPerSec, stepsPerSec, estimatedRemainingSeconds, currentLoss, learningRate);
            }

            @Override
            public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                           long processedTokens, long totalTokens,
                                           double tokensPerSec, double stepsPerSec,
                                           double estimatedRemainingSeconds, double currentLoss,
                                           double learningRate) {
                telemetry.updateMetrics(epoch + 1, totalEpochs, currentStep, totalSteps,
                        processedTokens, totalTokens, tokensPerSec, stepsPerSec,
                        estimatedRemainingSeconds, currentLoss, telemetry.valLoss, learningRate);

                long now = System.currentTimeMillis();
                if (now - lastSampleTime >= 800 || currentStep == totalSteps) {
                    lastSampleTime = now;
                    MetricSample sample = new MetricSample();
                    sample.timestamp = now;
                    sample.epoch = epoch + 1;
                    sample.step = currentStep;
                    sample.loss = currentLoss;
                    sample.valLoss = telemetry.valLoss;
                    sample.tokensPerSec = tokensPerSec;
                    sample.stepsPerSec = stepsPerSec;
                    sample.ramMb = telemetry.ramUsedMb;
                    sample.cpuPct = telemetry.cpuPercent;
                    sample.learningRate = learningRate > 0.0 ? learningRate : telemetry.learningRate;
                    telemetry.addSample(sample);

                    // Publish a throttled telemetry-change event on the shared runtime event
                    // bus so the Forge page / Training Monitor / Forge Settings dialog can
                    // subscribe and refresh live without relying exclusively on polling.
                    if (now - lastPublishTime >= 1000 || currentStep == totalSteps) {
                        lastPublishTime = now;
                        publishTelemetryUpdated(telemetry.sessionId);
                    }

                    if (currentStep % Math.max(1, totalSteps / 10) == 0 || currentStep == totalSteps) {
                        telemetry.addLog("INFO", String.format("Epoch %d/%d | Step %d/%d | Loss: %.4f | Speed: %.1f tok/s",
                                epoch + 1, totalEpochs, currentStep, totalSteps, currentLoss, tokensPerSec));
                    }
                }
            }
        };
    }

    /**
     * Publishes a throttled {@code FORGE_TELEMETRY_UPDATED} event on the shared runtime
     * event bus for a session whose training telemetry just changed. Live subscribers (the
     * Forge page / Training Monitor / Forge Settings dialog) observe this event and refresh,
     * so telemetry is pushed through the event bus rather than only discovered by polling.
     */
    private void publishTelemetryUpdated(String sessionId) {
        if (sessionId == null || sessionId.trim().isEmpty()) {
            return;
        }
        try {
            ForgeSession session = findSessionById(sessionId);
            if (session == null) {
                session = findSession(sessionId);
            }
            if (session != null) {
                publishEvent(session, RuntimeEventType.FORGE_TELEMETRY_UPDATED, "TELEMETRY_UPDATED");
            }
        } catch (Exception ignored) {
            // Telemetry publication is best-effort; a transient EMF/registry read from the
            // training thread must never abort the actual training loop.
        }
    }

    /**
     * Registers a running GPU training adapter (EVO-CUDA) with the session telemetry, so a
     * GPU forge run publishes the same live metrics the Forge page / Training Monitor reads.
     * Mirrors {@link #registerActiveTrainer(String, eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer, boolean)}.
     */
    public void registerActiveGpuTrainer(String sessionId, eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter gpu, boolean freshStart) {
        if (sessionId == null || gpu == null) return;

        ForgeSession s = resolveSessionForState(sessionId);
        String key = s != null ? s.getSessionId() : sessionId;

        activeGpuTrainers.put(key, gpu);
        if (!key.equals(sessionId)) activeGpuTrainers.put(sessionId, gpu);

        TrainingTelemetry telemetry = getTelemetry(key);
        if (freshStart) {
            synchronized (telemetry.history) {
                telemetry.history.clear();
            }
            synchronized (telemetry.logStream) {
                telemetry.logStream.clear();
            }
            telemetry.bestValLoss = Double.MAX_VALUE;
            telemetry.learningRate = -1.0;
            telemetry.currentLoss = 0.0;
            telemetry.valLoss = 0.0;
            telemetry.perplexity = 0.0;
            telemetry.valPerplexity = 0.0;
            telemetry.skippedBatches = 0;
            telemetry.processedTokens = 0;
            telemetry.totalTokens = 0;
            telemetry.tokensPerSec = 0.0;
            telemetry.stepsPerSec = 0.0;
            telemetry.estimatedRemainingSeconds = 0.0;
            telemetry.currentEpoch = 0;
            telemetry.totalEpochs = 0;
            telemetry.currentStep = 0;
            telemetry.totalSteps = 0;
            telemetry.currentSample = 0;
            telemetry.totalSamples = 0;
            telemetry.modelParamCount = -1L;
            telemetry.modelVocabSize = -1;
            telemetry.modelDModel = -1;
            telemetry.modelLayers = -1;
            telemetry.modelHeads = -1;
            telemetry.modelMaxSeqLen = -1;
            telemetry.modelEffectiveBatch = -1;
        }
        telemetry.setStatus("RUNNING", "GPU training session attached to GpuTrainingAdapter.");
        telemetry.startTimeMs = System.currentTimeMillis();
        telemetry.durationMs = 0;

        if (s != null) {
            s.setStatus(ForgeStatus.TRAINING);
            updateWorkflowStatus(s.getSessionId(), "TRAINING_ACTIVE");
            publishEvent(s, RuntimeEventType.FORGE_TRAINING_STARTED, "TRAINING_STARTED");
        }

        eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener listener =
                createTelemetryProgressListener(telemetry);
        gpu.addProgressListener(listener);
        trainerListeners.computeIfAbsent(key, k -> new ArrayList<>()).add(listener);

        persistSessionState(key);
    }

    public void unregisterActiveTrainer(String sessionId) {
        unregisterActiveTrainer(sessionId, true);
    }

    public void unregisterActiveTrainer(String sessionId, boolean sessionComplete) {
        if (sessionId == null) return;
        completeActiveTrainer(sessionId, sessionComplete ? "COMPLETED" : "DETACHED");
    }

    /**
     * Terminates the training association for a forge session with the REAL
     * terminal status produced by the backend: COMPLETED, STOPPED, PAUSED,
     * ABORTED, INTERRUPTED or FAILED. This is the single place where the
     * authoritative telemetry status is derived from actual backend state.
     */
    public void completeActiveTrainer(String sessionId, String terminalStatus) {
        if (sessionId == null) return;
        String status = (terminalStatus == null || terminalStatus.trim().isEmpty()) ? "COMPLETED" : terminalStatus.trim().toUpperCase();

        ForgeSession s = findSessionById(sessionId);
        if (s == null) s = findSession(sessionId);
        String key = s != null ? s.getSessionId() : sessionId;

        // Detach the progress listeners from the trainer BEFORE removing it from
        // the active map, so the trainer never retains the telemetry reference
        // chain after unregistration.
        java.util.List<eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener> listeners = trainerListeners.remove(key);
        java.util.List<eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener> rawListeners = trainerListeners.remove(sessionId);
        if (listeners == null) listeners = rawListeners;
        // Remove BOTH the resolved key and the raw caller key: registration stores the
        // trainer/adapter under both when the session resolves from a legacy chat id to
        // the global UUID. Leaving the raw entry retained the completed candidate's
        // GpuTrainingAdapter (and its full model/moment arrays) in heap.
        eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer trainer = activeTrainers.remove(key);
        eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer trainerRaw = activeTrainers.remove(sessionId);
        if (trainer == null) trainer = trainerRaw;
        if (trainer != null && listeners != null) {
            for (eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener l : listeners) {
                trainer.removeProgressListener(l);
            }
        }
        eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter gpu = activeGpuTrainers.remove(key);
        eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter gpuRaw = activeGpuTrainers.remove(sessionId);
        if (gpu == null) gpu = gpuRaw;
        if (gpu != null && listeners != null) {
            for (eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener l : listeners) {
                gpu.removeProgressListener(l);
            }
        }
        if (gpuRaw != null && gpuRaw != gpu && listeners != null) {
            for (eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer.ProgressListener l : listeners) {
                gpuRaw.removeProgressListener(l);
            }
        }
        trainerListeners.remove(sessionId);

        TrainingTelemetry telemetry = getTelemetry(key);
        if (telemetry != null) {
            telemetry.setStatus(status, "Training terminated: " + status);
            if (telemetry.startTimeMs > 0) {
                telemetry.durationMs = System.currentTimeMillis() - telemetry.startTimeMs;
            }
        }

        if (s != null) {
            // The EMF enum only carries IDLE/TRAINING/RUNNING/ERROR; any
            // terminal state maps back to IDLE while the richer status lives in
            // telemetry + the workflow status uiState.
            s.setStatus("FAILED".equals(status) || "ABORTED".equals(status) || "INTERRUPTED".equals(status)
                    ? ForgeStatus.ERROR : ForgeStatus.IDLE);
            updateWorkflowStatus(s.getSessionId(), "TRAINING_" + status);
            if ("FAILED".equals(status) || "ABORTED".equals(status) || "INTERRUPTED".equals(status)) {
                publishEvent(s, RuntimeEventType.FORGE_TRAINING_FAILED, "TRAINING_" + status);
            } else {
                publishEvent(s, RuntimeEventType.FORGE_TRAINING_STOPPED, "TRAINING_" + status);
            }
        }

        persistSessionState(key);
    }

    /**
     * Updates the terminal status of an already-detached training (e.g. when a
     * completed training run later fails model validation or export). Does not
     * touch the active trainer map.
     */
    public void updateSessionTerminalStatus(String sessionId, String terminalStatus) {
        if (sessionId == null) return;
        String status = (terminalStatus == null || terminalStatus.trim().isEmpty()) ? "COMPLETED" : terminalStatus.trim().toUpperCase();
        ForgeSession s = findSessionById(sessionId);
        if (s == null) s = findSession(sessionId);
        String key = s != null ? s.getSessionId() : sessionId;

        TrainingTelemetry telemetry = getTelemetry(key);
        if (telemetry != null) {
            telemetry.setStatus(status, "Training terminated: " + status);
            if (telemetry.startTimeMs > 0 && telemetry.durationMs == 0) {
                telemetry.durationMs = System.currentTimeMillis() - telemetry.startTimeMs;
            }
        }
        if (s != null) {
            s.setStatus("FAILED".equals(status) || "ABORTED".equals(status) || "INTERRUPTED".equals(status)
                    ? ForgeStatus.ERROR : ForgeStatus.IDLE);
            updateWorkflowStatus(s.getSessionId(), "TRAINING_" + status);
            if ("FAILED".equals(status) || "ABORTED".equals(status) || "INTERRUPTED".equals(status)) {
                publishEvent(s, RuntimeEventType.FORGE_TRAINING_FAILED, "TRAINING_" + status);
            }
        }
        persistSessionState(key);
    }

    /**
     * Emits a {@link ForgeDiagnostic} into the session's Training Monitor log stream and the
     * runtime event bus, so a resource/execution failure is visible to the user rather than
     * being confined to technical logs. The diagnostic's global session id is populated from
     * the resolved session and the diagnostic object is returned for chaining.
     */
    public ForgeDiagnostic emitDiagnostic(String sessionId, ForgeDiagnostic diagnostic) {
        if (sessionId == null || diagnostic == null) return diagnostic;
        ForgeSession s = findSessionById(sessionId);
        if (s == null) s = findSession(sessionId);
        String key = s != null ? s.getSessionId() : sessionId;

        diagnostic.globalSessionId = key;
        TrainingTelemetry telemetry = getTelemetry(key);
        if (telemetry != null) {
            String level = diagnostic.severity == ForgeDiagnosticSeverity.ERROR ? "ERROR"
                    : (diagnostic.severity == ForgeDiagnosticSeverity.WARNING ? "WARN" : "INFO");
            telemetry.addLog(level, diagnostic.title + " — " + diagnostic.explanation);
            if (diagnostic.recommendedAction != null) {
                telemetry.addLog("INFO", "Recommended recovery: " + diagnostic.recommendedAction.getLabel());
            }
        }
        if (s != null && diagnostic.severity == ForgeDiagnosticSeverity.ERROR) {
            publishEvent(s, RuntimeEventType.FORGE_TRAINING_FAILED, diagnostic.category.name());
        }
        return diagnostic;
    }

    public boolean requestFinish(String sessionId) {
        if (sessionId == null || sessionId.trim().isEmpty()) {
            return requestFinishAll();
        }
        boolean requested = false;

        // Target trainer registered directly under sessionId
        eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer trainer = activeTrainers.get(sessionId);
        if (trainer != null) {
            trainer.requestStop();
            requested = true;
        }
        eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter gpu = activeGpuTrainers.get(sessionId);
        if (gpu != null) {
            gpu.requestStop();
            requested = true;
        }

        // Target trainer registered under actual resolved session UUID
        ForgeSession session = findSessionById(sessionId);
        if (session == null) {
            session = findSession(sessionId);
        }

        if (session != null) {
            String actualId = session.getSessionId();
            eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer sessionTrainer = activeTrainers.get(actualId);
            if (sessionTrainer != null && sessionTrainer != trainer) {
                sessionTrainer.requestStop();
                requested = true;
            }
            eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter sessionGpu = activeGpuTrainers.get(actualId);
            if (sessionGpu != null && sessionGpu != gpu) {
                sessionGpu.requestStop();
                requested = true;
            }
            updateWorkflowStatus(actualId, "FINISHING_EXPORTING");
        }

        // Session-scoped control: a finish request for a session with no active
        // trainer must NOT stop other sessions' trainings.
        return requested;
    }

    public boolean requestPause(String sessionId) {
        if (sessionId == null || sessionId.trim().isEmpty()) {
            boolean req = false;
            for (eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer t : activeTrainers.values()) {
                if (t != null) { t.requestPause(); req = true; }
            }
            return req;
        }
        eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer trainer = activeTrainers.get(sessionId);
        if (trainer != null) {
            trainer.requestPause();
            return true;
        }
        return false;
    }

    public boolean requestAbort(String sessionId) {
        if (sessionId == null || sessionId.trim().isEmpty()) {
            boolean req = false;
            for (eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer t : activeTrainers.values()) {
                if (t != null) { t.requestAbort(); req = true; }
            }
            return req;
        }
        eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer trainer = activeTrainers.get(sessionId);
        if (trainer != null) {
            trainer.requestAbort();
            return true;
        }
        return false;
    }

    public boolean requestFinishAll() {
        boolean requested = false;
        for (eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer t : activeTrainers.values()) {
            if (t != null) {
                t.requestStop();
                requested = true;
            }
        }
        return requested;
    }

    public void addExperiment(String sessionId, String modelId, String datasetId, String metrics) {
        ForgeSession session = findSession(sessionId);
        if (session != null) {
            eu.kalafatic.evolution.model.orchestration.SessionExperiment exp = eu.kalafatic.evolution.model.orchestration.OrchestrationFactory.eINSTANCE.createSessionExperiment();
            exp.setId(UUID.randomUUID().toString());
            exp.setSessionId(sessionId);
            exp.setModelId(modelId);
            exp.setDatasetId(datasetId);
            exp.setMetrics(metrics);
            exp.setLogs("Experiment recorded at " + new java.util.Date());
            session.getExperiments().add(exp);
            publishEvent(session, RuntimeEventType.VIEW_UPDATED, "EXPERIMENT_ADDED");
        }
    }

    public SessionSnapshot createSnapshot(String sessionId, String genomeSnapshotId) {
        ForgeSession session = findSessionById(sessionId);
        if (session == null) {
            session = findSession(sessionId);
        }
        if (session == null) return null;

        SessionSnapshot snapshot = OrchestrationFactory.eINSTANCE.createSessionSnapshot();
        snapshot.setId(UUID.randomUUID().toString());
        snapshot.setSessionId(session.getSessionId());
        snapshot.setGenomeSnapshotId(genomeSnapshotId);
        snapshot.setTimestamp(System.currentTimeMillis());

        JSONObject stateJson = new JSONObject();
        if (session.getModelState() != null) {
            stateJson.put("modelGraph", session.getModelState().getModelGraph());
            stateJson.put("hyperparameters", session.getModelState().getHyperparameters());
            stateJson.put("datasetBindings", session.getModelState().getDatasetBindings());
        }
        stateJson.put("selectedModelType", session.getSelectedModelType());
        if (session.getStatus() != null) {
            stateJson.put("status", session.getStatus().getName());
        }

        snapshot.setFullSerializedState(stateJson.toString());

        synchronized (session.getSnapshots()) {
            session.getSnapshots().add(snapshot);
        }
        publishEvent(session, RuntimeEventType.FORGE_SNAPSHOT_CREATED, "SNAPSHOT_CREATED");
        return snapshot;
    }

    public void runE2EDemo(String sessionId) {
        ForgeSession session = findSessionById(sessionId);
        if (session == null) {
            session = findSession(sessionId);
        }
        if (session == null) return;

        // The legacy demo simulated training progress with sleeps and wrote a
        // placeholder .gguf file containing dummy bytes. Telemetry honesty forbids
        // simulated progress and fabricated artifacts, so the demo now reports the
        // truth: the real pipeline is the authoritative forging flow.
        publishEvent(session, RuntimeEventType.VIEW_UPDATED,
                "E2E demo replaced: use the real forging flow (POST /forge/session/{id}/forging/start). No simulated training or placeholder model files are produced.");
    }

    public List<RuntimeEvent> getRecentEvents(String sessionId) {
        List<RuntimeEvent> buffer = eventBuffer.getOrDefault(sessionId, Collections.emptyList());
        synchronized (buffer) {
            return new ArrayList<>(buffer);
        }
    }

    private void publishEvent(ForgeSession session, RuntimeEventType type, String action) {
        Orchestrator orch = getOrchestratorModel();
        if (orch == null || orch.getId() == null) return;

        RuntimeEvent event = new RuntimeEvent(type, orch.getId(), "ForgeSessionManager", action)
                .withEntityId(session.getSessionId())
                .withMetadata("sessionName", session.getName());

        JSONObject uiState = getUiState(session.getSessionId());
        if (uiState.has("forge.workflow.status")) {
            event.withMetadata("forge.workflow.status", uiState.getString("forge.workflow.status"));
        }

        List<RuntimeEvent> buffer = eventBuffer.computeIfAbsent(session.getSessionId(), k -> Collections.synchronizedList(new ArrayList<>()));
        synchronized (buffer) {
            buffer.add(event);
            if (buffer.size() > 50) buffer.remove(0);
        }

        SessionContainer container = SessionManager.getInstance().getSession(orch.getId());
        if (container != null) {
            RuntimeEventBus bus = container.getEventBus();
            if (bus != null) {
                bus.publish(event);
            }
        }
    }
}
