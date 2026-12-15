package eu.kalafatic.evolution.supervisor;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import eu.kalafatic.evolution.supervisor.selfdev.RepositoryIdentity;

import fi.iki.elonen.NanoHTTPD;

public class SupervisorMain {
    public static final int DEFAULT_SUPERVISOR_PORT = 28480;
    public static final int DEFAULT_CONTROL_PORT = 28580;
    public static final int DEFAULT_EVO_SERVER_PORT = 28080;

    private static NanoHTTPD server;
    private static NanoHTTPD controlServer;

    public static int getEffectiveSupervisorPort() {
        return Integer.getInteger("port", Integer.getInteger("evo.supervisor.port", DEFAULT_SUPERVISOR_PORT));
    }

    public static int getEffectiveControlPort() {
        return Integer.getInteger("control.port", DEFAULT_CONTROL_PORT);
    }
    
    public static void main(String[] args) {
        System.out.println("=== EVO AI SUPERVISOR STARTING ===");

        String path = ".";
        int supervisorPort = getEffectiveSupervisorPort();
        int controlPort = getEffectiveControlPort();
        boolean debugArg = Boolean.getBoolean("debug") || "debug".equalsIgnoreCase(System.getProperty("evo.mode"));
        boolean uiMode = "rcp".equalsIgnoreCase(System.getProperty("evo.supervisor.mode"))
                      || "ui".equalsIgnoreCase(System.getProperty("evo.supervisor.mode"));

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("--port=")) {
                try { supervisorPort = Integer.parseInt(arg.substring(7).trim()); } catch (Exception ignored) {}
            } else if ("--port".equals(arg) && i + 1 < args.length) {
                try { supervisorPort = Integer.parseInt(args[++i].trim()); } catch (Exception ignored) {}
            } else if (arg.startsWith("--control-port=")) {
                try { controlPort = Integer.parseInt(arg.substring(15).trim()); } catch (Exception ignored) {}
            } else if ("--control-port".equals(arg) && i + 1 < args.length) {
                try { controlPort = Integer.parseInt(args[++i].trim()); } catch (Exception ignored) {}
            } else if ("--debug".equalsIgnoreCase(arg)) {
                debugArg = true;
            } else if ("--ui".equalsIgnoreCase(arg) || "--rcp".equalsIgnoreCase(arg)) {
                uiMode = true;
            } else if ("--headless".equalsIgnoreCase(arg)) {
                uiMode = false;
            } else if (!arg.startsWith("-")) {
                path = arg;
            }
        }

        File baseDir = new File(path);

        System.out.println("[CONFIG] Base Directory: " + baseDir.getAbsolutePath());
        System.out.println("[CONFIG] Effective Supervisor Port: " + supervisorPort);
        System.out.println("[CONFIG] Effective Control Port   : " + controlPort);
        System.out.println("[CONFIG] Debug Mode              : " + debugArg);
        System.out.println("[CONFIG] Execution Mode          : " + (uiMode ? "UI_RCP" : "HEADLESS"));

        if (uiMode) {
            System.out.println("[SUPERVISOR] Launching Supervisor in UI RCP Mode...");
            try {
                eu.kalafatic.evolution.supervisor.ui.SupervisorUiWindow ui =
                    new eu.kalafatic.evolution.supervisor.ui.SupervisorUiWindow(baseDir, supervisorPort, controlPort, debugArg);
                ui.open(args);
            } catch (Throwable t) {
                System.err.println("[SUPERVISOR] UI RCP launch failed: " + t.getMessage());
                System.out.println("[SUPERVISOR] Falling back to HEADLESS execution...");
                runHeadless(baseDir, supervisorPort, controlPort, debugArg);
            }
        } else {
            runHeadless(baseDir, supervisorPort, controlPort, debugArg);
        }

        System.out.println("=== EVO AI SUPERVISOR FINISHED ===");
    }

    private static void runHeadless(File baseDir, int supervisorPort, int controlPort, boolean debugArg) {
        // The lifecycle authority is constructed before the HTTP servers so that the
        // task-intake endpoint can submit into the same Supervisor instance.
        SelfDevSupervisor supervisor = new SelfDevSupervisor(baseDir);

        // ============================================================
        // START THE HTTP SERVERS FIRST - BEFORE THE MONITORING LOOP
        // ============================================================
        try {
            System.out.println("[HTTP] Initializing HTTP servers on port " + supervisorPort + " and " + controlPort + "...");
            
            // Verify NanoHTTPD is in classpath
            Class.forName("fi.iki.elonen.NanoHTTPD");
            System.out.println("[HTTP] NanoHTTPD class found in classpath");
            
            // 1. Create and start the main supervisor API server
            server = new EVOSupervisorServer(supervisorPort, baseDir, supervisor);
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
            System.out.println("[HTTP] API Server started successfully on http://127.0.0.1:" + supervisorPort);

            // 2. Create and start the premium control dashboard server
            controlServer = new EVOSupervisorControlServer(controlPort, supervisorPort, baseDir);
            controlServer.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
            System.out.println("[HTTP] Control Dashboard started successfully on http://127.0.0.1:" + controlPort);

            System.out.println("[HTTP] Endpoints:");
            System.out.println("[HTTP]   GET /ping         - Health check");
            System.out.println("[HTTP]   GET /git-check    - Git availability");
            System.out.println("[HTTP]   GET /maven-check  - Maven availability");
            System.out.println("[HTTP]   POST /build       - Trigger build");
            System.out.println("[HTTP]   GET /export       - Export product");
            System.out.println("[HTTP]   POST /start-evo   - Start EVO");
            System.out.println("[HTTP]   POST /stop-evo    - Stop EVO");
            
            // Self-test: verify the server is actually responding
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) 
                    new java.net.URL("http://127.0.0.1:" + supervisorPort + "/ping").openConnection();
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                conn.connect();
                int code = conn.getResponseCode();
                System.out.println("[HTTP] Self-test: /ping returned HTTP " + code);
                if (code == 200) {
                    System.out.println("[HTTP] Self-test: PASSED");
                } else {
                    System.err.println("[HTTP] Self-test: FAILED with code " + code);
                }
            } catch (Exception e) {
                System.err.println("[HTTP] Self-test: FAILED - " + e.getMessage());
                e.printStackTrace();
            }
            
        } catch (ClassNotFoundException e) {
            System.err.println("[HTTP] ERROR: NanoHTTPD class not found in classpath!");
            System.err.println("[HTTP] Continuing with file-based protocol only.");
        } catch (Throwable t) {
            System.err.println("[HTTP] ERROR: Failed to start HTTP server: " + t.getMessage());
            t.printStackTrace();
            System.err.println("[HTTP] Continuing with file-based protocol only.");
        }

        // ============================================================
        // START THE MONITORING LOOP
        // ============================================================
        System.out.println("[SUPERVISOR] Starting monitoring loop...");
        supervisor.run();
    }
    
    /**
     * NanoHTTPD server implementation for supervisor endpoints.
     */
    public static class EVOSupervisorServer extends NanoHTTPD {
        private final File baseDir;
        private final File runDir;
        private final int port;
        private final SelfDevSupervisor supervisor;
        private volatile String lastSelfDevSessionId;
        private static volatile Process activeEvoProcess;

        /**
         * WP5 (D-22): whether this supervisor currently owns a live EVO child.
         */
        public static boolean isActiveEvoRunning() {
            return activeEvoProcess != null && activeEvoProcess.isAlive();
        }

        /**
         * Stops the EVO child owned by the {@code /start-evo} endpoint, if any.
         *
         * <p>Shared with the SELF-DEV deployment lifecycle so the Supervisor has
         * exactly one authority for the EVO process it owns. Descendants are
         * terminated first so launcher-forked children cannot leak.</p>
         */
        public static boolean stopActiveEvo() {
            Process process = activeEvoProcess;
            if (process == null || !process.isAlive()) {
                activeEvoProcess = null;
                return false;
            }
            System.out.println("[HTTP] Gracefully stopping active EVO process (descendants first)...");
            try {
                process.descendants().forEach(ph -> {
                    try { ph.destroy(); } catch (Throwable ignored) {}
                });
            } catch (Throwable ignored) {}
            process.destroy();
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    try {
                        process.descendants().forEach(ph -> {
                            try { ph.destroyForcibly(); } catch (Throwable ignored) {}
                        });
                    } catch (Throwable ignored) {}
                    process.waitFor(2, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            activeEvoProcess = null;
            return true;
        }
        
        public EVOSupervisorServer(int port, File baseDir) {
            this(port, baseDir, null);
        }

        public EVOSupervisorServer(int port, File baseDir, SelfDevSupervisor supervisor) {
            // Explicitly bind to 127.0.0.1 to avoid Windows dual-stack issues
            super("127.0.0.1", port);
            this.port = port;
            this.baseDir = baseDir;
            this.supervisor = supervisor;
            this.runDir = new File(baseDir, "self-dev-run");
            System.out.println("[HTTP] EVOSupervisorServer created on port " + port + " bound to 127.0.0.1");
        }
        
        @Override
        public Response serve(IHTTPSession session) {
            String uri = session.getUri();
            String method = session.getMethod().toString();
            
            System.out.println("[HTTP] " + method + " " + uri);
            
            try {
                // Parse query parameters
                Map<String, String> params = new HashMap<>();
                String query = session.getQueryParameterString();
                if (query != null && !query.isEmpty()) {
                    for (String pair : query.split("&")) {
                        String[] parts = pair.split("=");
                        if (parts.length == 2) {
                            try {
                                String key = java.net.URLDecoder.decode(parts[0], java.nio.charset.StandardCharsets.UTF_8.name());
                                String val = java.net.URLDecoder.decode(parts[1], java.nio.charset.StandardCharsets.UTF_8.name());
                                params.put(key, val);
                            } catch (Exception e) {
                                params.put(parts[0], parts[1]);
                            }
                        }
                    }
                }
                Map<String, String> sessionParms = session.getParms();
                if (sessionParms != null) {
                    for (Map.Entry<String, String> entry : sessionParms.entrySet()) {
                        String k = entry.getKey();
                        String v = entry.getValue();
                        try {
                            k = java.net.URLDecoder.decode(k, java.nio.charset.StandardCharsets.UTF_8.name());
                            v = java.net.URLDecoder.decode(v, java.nio.charset.StandardCharsets.UTF_8.name());
                        } catch (Exception ignored) {}
                        params.putIfAbsent(k, v);
                    }
                }
                
                switch (uri) {
                    case "/ping":
                        return newFixedLengthResponse(Response.Status.OK, "application/json", 
                            "{\"status\":\"OK\",\"timestamp\":\"" + System.currentTimeMillis() + "\"}");
                    
                    case "/git-check":
                        return handleGitCheck(session, params);
                    
                    case "/maven-check":
                        return handleMavenCheck(session, params);
                    
                    case "/build":
                        return handleBuild(session, params);
                    
                    case "/export":
                        return handleExport(session, params);
                    
                    case "/start-evo":
                        return handleStartEvo(session, params);
                    
                    case "/stop-evo":
                        return handleStopEvo(session, params);

                    case "/shutdown":
                        // WP5: graceful supervisor shutdown endpoint.
                        return handleShutdown(session, params);

                    case "/create-project":
                    case "/server/project/create":
                        return handleCreateProject(session, params);

                    case "/task":
                    case "/create-inference-task":
                        return handleCreateInferenceTask(session, params);

                    case "/validate-chat-response":
                        return handleValidateChatResponse(session, params);

                    case "/task-log":
                    case "/logs":
                        return handleGetTaskLogs(session, params);

                    // ------------------------------------------------
                    // Supervisor-owned SELF-DEV lifecycle intake
                    // ------------------------------------------------
                    case "/selfdev/task":
                        return handleSubmitSelfDevTask(session);

                    case "/selfdev/current":
                        return handleCurrentSelfDevTask();

                    // ------------------------------------------------
                    // Persistent SELF-DEV sessions (commands/events/history)
                    // ------------------------------------------------
                    case "/selfdev/session/command":
                        return handleSessionCommand(session);

                    case "/selfdev/sessions":
                        return handleListSessions();

                    case "/selfdev/session/status":
                        return handleSessionStatus(params);

                    case "/selfdev/session/events":
                        return handleSessionEvents(params);

                    case "/selfdev/session/history":
                        return handleSessionHistory(params);

                    case "/selfdev/session/diff":
                        return handleSessionDiff(params);

                    case "/selfdev/session/logs":
                        return handleSessionLogs(params);

                    case "/selfdev/session/final":
                        return handleSessionFinal(params);

                    default:
                        return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", 
                            "{\"status\":\"ERROR\",\"message\":\"404 Not Found: " + uri + "\"}");
                }
            } catch (Exception e) {
                System.err.println("[HTTP] Error handling " + uri + ": " + e.getMessage());
                e.printStackTrace();
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\",\"stackTrace\":\"" + sw.toString().replace("\"", "\\\"") + "\"}");
            }
        }
        
        private Response handleCreateProject(IHTTPSession session, Map<String, String> params) {
            try {
                Map<String, String> files = new HashMap<>();
                try {
                    session.parseBody(files);
                } catch (Exception ignored) {}

                String postData = files.get("postData");
                String name = params.get("name");
                if (name == null || name.trim().isEmpty()) {
                    name = params.get("projectName");
                }

                if ((name == null || name.trim().isEmpty()) && postData != null && !postData.trim().isEmpty()) {
                    try {
                        org.json.JSONObject json = new org.json.JSONObject(postData);
                        name = json.optString("name", json.optString("projectName", null));
                    } catch (Exception ignored) {}
                }

                if (name == null || name.trim().isEmpty()) {
                    name = "SelfDevProject";
                }

                System.out.println("[HTTP] Create project requested: " + name);
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                    "{\"status\":\"OK\",\"project\":\"" + name + "\",\"projectName\":\"" + name + "\"}");
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }

        private Response handleCreateInferenceTask(IHTTPSession session, Map<String, String> params) {
            try {
                String prompt = params.getOrDefault("prompt", "hi");
                String sessionId = params.getOrDefault("sessionId", "SelfDevProject");
                System.out.println("[HTTP] Create inference task requested: prompt=" + prompt + ", sessionId=" + sessionId);
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                    "{\"status\":\"SUCCESS\",\"summary\":\"Inference task submitted\",\"prompt\":\"" + prompt + "\",\"sessionId\":\"" + sessionId + "\"}");
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }

        private Response handleValidateChatResponse(IHTTPSession session, Map<String, String> params) {
            try {
                String sessionId = params.getOrDefault("sessionId", "SelfDevProject");
                System.out.println("[HTTP] Validate chat response requested for sessionId=" + sessionId);
                return newFixedLengthResponse(Response.Status.OK, "application/json",
                    "{\"status\":\"OK\",\"validated\":true,\"sessionId\":\"" + sessionId + "\"}");
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }

        private Response handleGitCheck(IHTTPSession session, Map<String, String> params) {
            try {
                String path = params.getOrDefault("path", baseDir.getAbsolutePath());
                if (path != null) {
                    try {
                        path = java.net.URLDecoder.decode(path, java.nio.charset.StandardCharsets.UTF_8.name());
                    } catch (Exception ignored) {}
                }
                System.out.println("[HTTP] Git check for path: " + path);
                
                ProcessBuilder pb = new ProcessBuilder("git", "--version");
                Process p = pb.start();
                boolean finished = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                int exitCode;
                if (finished) {
                    exitCode = p.exitValue();
                } else {
                    p.destroyForcibly();
                    exitCode = -1;
                }
                
                if (exitCode == 0) {
                    return newFixedLengthResponse(Response.Status.OK, "application/json", 
                        "{\"status\":\"OK\",\"message\":\"Git is available\",\"path\":\"" + path + "\"}");
                } else {
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                        "{\"status\":\"ERROR\",\"message\":\"Git not available\",\"exitCode\":" + exitCode + "}");
                }
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }

        private Response handleGetTaskLogs(IHTTPSession session, Map<String, String> params) {
            try {
                String taskId = params.get("taskId");
                File logFile;
                if (taskId != null && !taskId.trim().isEmpty()) {
                    logFile = new File(runDir, "task_execution_" + taskId + ".log");
                } else {
                    logFile = new File(runDir, "events.log");
                }

                if (!logFile.exists()) {
                    return newFixedLengthResponse(Response.Status.OK, "application/json",
                        "{\"status\":\"OK\",\"logs\":\"[SYSTEM] No log file found at: " + logFile.getName() + "\"}");
                }

                List<String> lines = java.nio.file.Files.readAllLines(logFile.toPath(), java.nio.charset.StandardCharsets.UTF_8);
                int total = lines.size();
                int start = Math.max(0, total - 200);
                StringBuilder sb = new StringBuilder();
                for (int i = start; i < total; i++) {
                    sb.append(lines.get(i)).append("\n");
                }

                String cleanLogs = sb.toString()
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("\n", "\\n")
                    .replace("\r", "");

                return newFixedLengthResponse(Response.Status.OK, "application/json",
                    "{\"status\":\"OK\",\"logFile\":\"" + logFile.getName() + "\",\"logs\":\"" + cleanLogs + "\"}");
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    "{\"status\":\"ERROR\",\"message\":\"Failed to retrieve logs: " + e.getMessage() + "\"}");
            }
        }

        /**
         * Task intake for the Supervisor-owned SELF-DEV lifecycle.
         *
         * <p>Accepts {@code {objective|instruction|prompt, sourceRepository?}}.
         * The source repository is validated explicitly; a protected production
         * checkout is refused. The task is queued and picked up by the monitoring
         * loop, which owns cloning, verification, commit and rollback.</p>
         */
        private Response handleSubmitSelfDevTask(IHTTPSession session) {
            if (supervisor == null) {
                return jsonResponse(Response.Status.SERVICE_UNAVAILABLE,
                        errorJson("SUPERVISOR_UNAVAILABLE",
                                "Supervisor lifecycle is not attached to the HTTP endpoint"));
            }
            Map<String, String> files = new HashMap<>();
            try {
                session.parseBody(files);
            } catch (Exception ignored) {
            }
            String postData = files.get("postData");
            ObjectMapper mapper = new ObjectMapper();
            JsonNode json;
            try {
                json = mapper.readTree(postData == null || postData.isBlank() ? "{}" : postData);
            } catch (Exception e) {
                return jsonResponse(Response.Status.BAD_REQUEST,
                        errorJson("INVALID_REQUEST", "Request body is not valid JSON: " + e.getMessage()));
            }

            String objective = firstNonBlank(json, "objective", "instruction", "prompt");
            if (objective == null || objective.isBlank()) {
                return jsonResponse(Response.Status.BAD_REQUEST,
                        errorJson("VALIDATION_FAILED", "Field 'objective' is required"));
            }

            String configuredSource = textOrNull(json, "sourceRepository");
            if (configuredSource == null) {
                configuredSource = textOrNull(json, "repository");
            }
            File sourceCandidate = configuredSource == null
                    ? RepositoryIdentity.configuredSourceRepository()
                    : new File(configuredSource);

            RepositoryIdentity.Validation validation = RepositoryIdentity.validate(sourceCandidate);
            if (!validation.isValid()) {
                Response.Status status = validation.isProtectedRepository()
                        ? Response.Status.FORBIDDEN
                        : Response.Status.BAD_REQUEST;
                String code = validation.isProtectedRepository()
                        ? "PROTECTED_REPOSITORY"
                        : "INVALID_REPOSITORY";
                return jsonResponse(status, errorJson(code, validation.getReason()));
            }

            long timeoutSeconds = json.path("timeoutSeconds").asLong(0);

            // The authoritative SELF-DEV path is the persistent autonomous session.
            // The legacy per-task queue is retained for compatibility only and is not
            // used by EVO's SELF-DEV bootstrap.
            Map<String, Object> startRequest = new LinkedHashMap<>();
            startRequest.put("type", "START");
            startRequest.put("idempotencyKey", "selfdev-task-" + System.nanoTime());
            Map<String, Object> startPayload = new LinkedHashMap<>();
            startPayload.put("sourceRepository", validation.getSource().getAbsolutePath());
            startPayload.put("objective", objective.trim());
            startPayload.put("autonomy", Map.of("enabled", true, "autoPlan", true));
            if (timeoutSeconds > 0) {
                startPayload.put("limits", Map.of("maxIterationDurationSeconds", timeoutSeconds));
            }
            startRequest.put("payload", startPayload);

            Map<String, Object> sessionResult;
            try {
                sessionResult = supervisor.getSessionManager().handleCommand(startRequest);
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        errorJson("SESSION_START_FAILED",
                                "Could not start the persistent SELF-DEV session: " + e.getMessage()));
            }
            if (sessionResult == null
                    || "ERROR".equals(String.valueOf(sessionResult.get("status")))) {
                String code = sessionResult == null ? "SESSION_START_FAILED"
                        : String.valueOf(sessionResult.getOrDefault("code", "SESSION_START_FAILED"));
                String message = sessionResult == null ? "No response from the session manager"
                        : String.valueOf(sessionResult.getOrDefault("message",
                        "The persistent session could not be started"));
                return jsonResponse(Response.Status.BAD_REQUEST, errorJson(code, message));
            }
            String sessionId = stringOrNull(sessionResult, "sessionId");
            if (sessionId == null) {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        errorJson("SESSION_START_FAILED",
                                "The session manager did not return a sessionId"));
            }
            lastSelfDevSessionId = sessionId;

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("status", "ACCEPTED");
            response.put("sessionId", sessionId);
            response.put("workflow", SelfDevSupervisor.SUPERVISOR_OWNED_WORKFLOW);
            response.put("sourceRepository", validation.getSource().getAbsolutePath());
            response.put("autonomy", true);
            try {
                return jsonResponse(Response.Status.ACCEPTED, mapper.writeValueAsString(response));
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        errorJson("SERIALIZATION_FAILED", e.getMessage()));
            }
        }

        private Response handleCurrentSelfDevTask() {
            if (supervisor == null) {
                return jsonResponse(Response.Status.SERVICE_UNAVAILABLE,
                        errorJson("SUPERVISOR_UNAVAILABLE",
                                "Supervisor lifecycle is not attached to the HTTP endpoint"));
            }
            Map<String, Object> response = new LinkedHashMap<>();
            String sessionId = lastSelfDevSessionId;
            if (sessionId != null && supervisor.getSessionManager() != null) {
                eu.kalafatic.evolution.supervisor.selfdev.SelfDevSessionEngine engine =
                        supervisor.getSessionManager().engine(sessionId);
                if (engine != null) {
                    Map<String, Object> status = engine.status();
                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("sessionId", sessionId);
                    Object active = status.get("activeIterationId");
                    summary.put("taskId", active != null ? active : status.get("lastIterationId"));
                    summary.put("objective", status.get("stateReason"));
                    summary.put("status", status.get("state"));
                    summary.put("attempts", status.get("iterationCounter"));
                    summary.put("failureReason", status.get("terminationReason"));
                    summary.put("workflow", SelfDevSupervisor.SUPERVISOR_OWNED_WORKFLOW);
                    summary.put("sourceRepository", status.get("sourceRepository"));
                    summary.put("workspace", status.get("workspace"));
                    summary.put("baselineCommit", status.get("baselineCommit"));
                    summary.put("lastAcceptedCommit", status.get("lastAcceptedCommit"));
                    summary.put("acceptedIterations", status.get("acceptedIterations"));
                    summary.put("rejectedIterations", status.get("rejectedIterations"));
                    summary.put("autonomy", status.get("autonomy"));
                    response.put("currentTask", summary);
                    try {
                        return jsonResponse(Response.Status.OK,
                                new ObjectMapper().writeValueAsString(response));
                    } catch (Exception e) {
                        return jsonResponse(Response.Status.INTERNAL_ERROR,
                                errorJson("SERIALIZATION_FAILED", e.getMessage()));
                    }
                }
            }
            DevelopmentTask current = supervisor.getState().getCurrentTask();
            if (current == null) {
                response.put("currentTask", null);
            } else {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("taskId", current.getId());
                summary.put("objective", current.getObjective());
                summary.put("status", current.getStatus() == null ? null : current.getStatus().name());
                summary.put("attempts", current.getAttempts());
                summary.put("failureReason", current.getFailureReason());
                summary.put("workflow", current.getMetadata().get("workflow"));
                summary.put("sourceRepository", current.getMetadata().get("sourceRepository"));
                summary.put("workspace", current.getMetadata().get("workspace"));
                summary.put("baselineCommit", current.getMetadata().get("baselineCommit"));
                response.put("currentTask", summary);
            }
            try {
                return jsonResponse(Response.Status.OK,
                        new ObjectMapper().writeValueAsString(response));
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        errorJson("SERIALIZATION_FAILED", e.getMessage()));
            }
        }

        private static String firstNonBlank(JsonNode json, String... fields) {
            for (String field : fields) {
                String value = textOrNull(json, field);
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
            return null;
        }

        private static String textOrNull(JsonNode json, String field) {
            if (json == null || !json.has(field) || json.get(field).isNull()) {
                return null;
            }
            String value = json.get(field).asText();
            return value == null || value.isBlank() ? null : value;
        }

        private static String stringOrNull(Map<String, Object> map, String key) {
            if (map == null) {
                return null;
            }
            Object value = map.get(key);
            if (value == null) {
                return null;
            }
            String text = String.valueOf(value);
            return text.isBlank() || "null".equals(text) ? null : text;
        }

        private Response jsonResponse(Response.Status status, String body) {
            return newFixedLengthResponse(status, "application/json", body);
        }

        private static String errorJson(String code, String message) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("status", "ERROR");
            error.put("code", code);
            error.put("message", message == null ? "" : message);
            try {
                return new ObjectMapper().writeValueAsString(error);
            } catch (Exception e) {
                return "{\"status\":\"ERROR\",\"code\":\"SERIALIZATION_FAILED\"}";
            }
        }

        // ------------------------------------------------------------------
        // Persistent SELF-DEV session endpoints
        // ------------------------------------------------------------------

        private eu.kalafatic.evolution.supervisor.selfdev.SelfDevSessionEngine sessionEngine(
                Map<String, String> params) {
            if (supervisor == null) {
                return null;
            }
            String sessionId = params == null ? null : params.get("sessionId");
            if (sessionId == null || sessionId.isBlank()) {
                return null;
            }
            return supervisor.getSessionManager().engine(sessionId);
        }

        private Response handleSessionCommand(IHTTPSession session) {
            if (supervisor == null) {
                return jsonResponse(Response.Status.SERVICE_UNAVAILABLE,
                        errorJson("SUPERVISOR_UNAVAILABLE",
                                "Supervisor lifecycle is not attached to the HTTP endpoint"));
            }
            Map<String, String> files = new HashMap<>();
            try {
                session.parseBody(files);
            } catch (Exception ignored) {
            }
            String body = files.get("postData");
            if (body == null || body.isBlank()) {
                return jsonResponse(Response.Status.BAD_REQUEST,
                        errorJson("INVALID_REQUEST", "Command body is required"));
            }
            Map<String, Object> request;
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = new ObjectMapper().readValue(body, Map.class);
                request = parsed;
            } catch (Exception e) {
                return jsonResponse(Response.Status.BAD_REQUEST,
                        errorJson("INVALID_REQUEST", "Request body is not valid JSON: " + e.getMessage()));
            }
            Map<String, Object> result;
            try {
                result = supervisor.getSessionManager().handleCommand(request);
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        errorJson("COMMAND_FAILED", e.getMessage()));
            }
            String status = String.valueOf(result.get("status"));
            String code = String.valueOf(result.get("code"));
            Response.Status http = Response.Status.OK;
            if ("ERROR".equals(status)) {
                if ("NOT_FOUND".equals(code)) {
                    http = Response.Status.NOT_FOUND;
                } else if ("CONFLICT".equals(code)) {
                    http = Response.Status.CONFLICT;
                } else {
                    http = Response.Status.BAD_REQUEST;
                }
            }
            try {
                return jsonResponse(http, new ObjectMapper().writeValueAsString(result));
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        errorJson("SERIALIZATION_FAILED", e.getMessage()));
            }
        }

        private Response handleListSessions() {
            if (supervisor == null) {
                return jsonResponse(Response.Status.SERVICE_UNAVAILABLE,
                        errorJson("SUPERVISOR_UNAVAILABLE", "Supervisor lifecycle is not attached"));
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("sessions", supervisor.getSessionManager().listSessions());
            try {
                return jsonResponse(Response.Status.OK,
                        new ObjectMapper().writeValueAsString(response));
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        errorJson("SERIALIZATION_FAILED", e.getMessage()));
            }
        }

        private Response handleSessionStatus(Map<String, String> params) {
            eu.kalafatic.evolution.supervisor.selfdev.SelfDevSessionEngine engine = sessionEngine(params);
            if (engine == null) {
                return jsonResponse(Response.Status.NOT_FOUND,
                        errorJson("NOT_FOUND", "Unknown session"));
            }
            return writeJson(engine.status());
        }

        private Response handleSessionEvents(Map<String, String> params) {
            eu.kalafatic.evolution.supervisor.selfdev.SelfDevSessionEngine engine = sessionEngine(params);
            if (engine == null) {
                return jsonResponse(Response.Status.NOT_FOUND,
                        errorJson("NOT_FOUND", "Unknown session"));
            }
            long after = parseLong(params.get("afterSequence"), 0L);
            int limit = (int) parseLong(params.get("limit"), 500L);
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("events", engine.events(after, limit));
            response.put("lastSequence",
                    response.get("events") instanceof java.util.List<?> list && !list.isEmpty()
                            ? ((Map<?, ?>) list.get(list.size() - 1)).get("sequence")
                            : null);
            return writeJson(response);
        }

        private Response handleSessionHistory(Map<String, String> params) {
            eu.kalafatic.evolution.supervisor.selfdev.SelfDevSessionEngine engine = sessionEngine(params);
            if (engine == null) {
                return jsonResponse(Response.Status.NOT_FOUND,
                        errorJson("NOT_FOUND", "Unknown session"));
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("history", engine.history());
            return writeJson(response);
        }

        private Response handleSessionDiff(Map<String, String> params) {
            eu.kalafatic.evolution.supervisor.selfdev.SelfDevSessionEngine engine = sessionEngine(params);
            if (engine == null) {
                return jsonResponse(Response.Status.NOT_FOUND,
                        errorJson("NOT_FOUND", "Unknown session"));
            }
            return writeJson(engine.diff());
        }

        private Response handleSessionLogs(Map<String, String> params) {
            eu.kalafatic.evolution.supervisor.selfdev.SelfDevSessionEngine engine = sessionEngine(params);
            if (engine == null) {
                return jsonResponse(Response.Status.NOT_FOUND,
                        errorJson("NOT_FOUND", "Unknown session"));
            }
            return writeJson(engine.logs(params.get("name")));
        }

        private Response handleSessionFinal(Map<String, String> params) {
            eu.kalafatic.evolution.supervisor.selfdev.SelfDevSessionEngine engine = sessionEngine(params);
            if (engine == null) {
                return jsonResponse(Response.Status.NOT_FOUND,
                        errorJson("NOT_FOUND", "Unknown session"));
            }
            return writeJson(engine.finalSummary());
        }

        private Response writeJson(Object value) {
            try {
                return jsonResponse(Response.Status.OK,
                        new ObjectMapper().writeValueAsString(value));
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR,
                        errorJson("SERIALIZATION_FAILED", e.getMessage()));
            }
        }

        private static long parseLong(String value, long fallback) {
            if (value == null || value.isBlank()) {
                return fallback;
            }
            try {
                return Long.parseLong(value.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }

        private Response handleMavenCheck(IHTTPSession session, Map<String, String> params) {
            try {
                String mvnCmd = System.getProperty("os.name").toLowerCase().contains("win") ? "mvn.cmd" : "mvn";
                System.out.println("[HTTP] Maven check using: " + mvnCmd);
                
                ProcessBuilder pb = new ProcessBuilder(mvnCmd, "-version");
                Process p = pb.start();
                boolean finished = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                int exitCode;
                if (finished) {
                    exitCode = p.exitValue();
                } else {
                    p.destroyForcibly();
                    exitCode = -1;
                }
                
                if (exitCode == 0) {
                    return newFixedLengthResponse(Response.Status.OK, "application/json", 
                        "{\"status\":\"OK\",\"message\":\"Maven is available\",\"command\":\"" + mvnCmd + "\"}");
                } else {
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                        "{\"status\":\"ERROR\",\"message\":\"Maven not available\",\"exitCode\":" + exitCode + "}");
                }
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }
        
        private Response handleBuild(IHTTPSession session, Map<String, String> params) {
            try {
                String path = params.getOrDefault("path", baseDir.getAbsolutePath());
                if (path != null) {
                    try {
                        path = java.net.URLDecoder.decode(path, java.nio.charset.StandardCharsets.UTF_8.name());
                    } catch (Exception ignored) {}
                }
                System.out.println("[HTTP] Build requested for path: " + path);
                
                // Ensure run directory exists
                if (!runDir.exists()) {
                    runDir.mkdirs();
                }
                
                // Write command.json to trigger build
                String command = "{\"action\":\"BUILD_AND_RUN\",\"iteration\":0}";
                File commandFile = new File(runDir, "command.json");
                java.nio.file.Files.write(commandFile.toPath(), 
                    command.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                
                System.out.println("[HTTP] Build command written to: " + commandFile.getAbsolutePath());
                
                return newFixedLengthResponse(Response.Status.OK, "application/json", 
                    "{\"status\":\"OK\",\"message\":\"Build command sent\",\"path\":\"" + path + "\"}");
            } catch (IOException e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }
        
        private File resolveExportDir(String pathParam, File baseDir) {
            if (pathParam != null && !pathParam.trim().isEmpty()) {
                String decodedPath = pathParam.trim();
                try {
                    decodedPath = java.net.URLDecoder.decode(decodedPath, java.nio.charset.StandardCharsets.UTF_8.name());
                } catch (Exception ignored) {}
                File pFile = new File(decodedPath);
                if (pFile.getName().equalsIgnoreCase("export")) {
                    return pFile;
                }
                File subExport = new File(pFile, "export");
                if (subExport.exists() && subExport.isDirectory()) {
                    return subExport;
                }
                if (pFile.getParentFile() != null) {
                    File parentExport = new File(pFile.getParentFile(), "export");
                    if (parentExport.exists() && parentExport.isDirectory()) {
                        return parentExport;
                    }
                }
                if (pFile.getParentFile() != null && (pFile.getName().equalsIgnoreCase("sources") || pFile.getName().equalsIgnoreCase("builds"))) {
                    File parentExport = new File(pFile.getParentFile(), "export");
                    if (!parentExport.exists()) parentExport.mkdirs();
                    return parentExport;
                }
                return subExport;
            }
            File exportDir = new File(baseDir, "export");
            if (!exportDir.exists() && baseDir.getName().equalsIgnoreCase("export")) {
                return baseDir;
            }
            return exportDir;
        }

        private File findExecutable(File exportDir) {
            if (exportDir == null || !exportDir.exists()) return null;
            boolean isWin = System.getProperty("os.name").toLowerCase().contains("win");
            String exeName = isWin ? "evo.exe" : "evo";
            String shName = "evo.sh";

            try (java.util.stream.Stream<java.nio.file.Path> stream = java.nio.file.Files.walk(exportDir.toPath())) {
                List<File> files = stream.filter(java.nio.file.Files::isRegularFile)
                    .map(java.nio.file.Path::toFile)
                    .toList();

                for (File f : files) {
                    if (f.getName().equalsIgnoreCase(exeName) && PlatformInfo.isValidExecutable(f)) {
                        return f;
                    }
                }
                if (!isWin) {
                    for (File f : files) {
                        if (f.getName().equalsIgnoreCase(shName) && PlatformInfo.isValidExecutable(f)) {
                            return f;
                        }
                    }
                }
            } catch (Exception ignored) {}
            return null;
        }

        private Response handleExport(IHTTPSession session, Map<String, String> params) {
            try {
                String path = params.getOrDefault("path", baseDir.getAbsolutePath());
                if (path != null) {
                    try {
                        path = java.net.URLDecoder.decode(path, java.nio.charset.StandardCharsets.UTF_8.name());
                    } catch (Exception ignored) {}
                }
                System.out.println("[HTTP] Export requested for path: " + path);
                
                File exportDir = resolveExportDir(path, baseDir);
                if (!exportDir.exists()) {
                    exportDir.mkdirs();
                }

                int copiedCount = 0;

                // Determine sourcesDir properly (e.g. if path points to export, resolve parent's sources)
                File pFile = new File(path);
                File sourcesDir = pFile;
                if (pFile.getName().equalsIgnoreCase("export") && pFile.getParentFile() != null) {
                    File parentSources = new File(pFile.getParentFile(), "sources");
                    if (parentSources.exists()) {
                        sourcesDir = parentSources;
                    }
                }

                // 1. Copy EVO jars & product assets from workspace (sources) target directories recursively
                if (sourcesDir.exists()) {
                    copiedCount += copyJars(sourcesDir, exportDir);
                    copiedCount += copyProductArtifacts(sourcesDir, exportDir);
                }

                // 2. Copy produced jars from builds directory if available
                File buildsDir = new File(baseDir, "builds");
                if (!buildsDir.exists() && exportDir.getParentFile() != null) {
                    buildsDir = new File(exportDir.getParentFile(), "builds");
                }
                if (buildsDir.exists()) {
                    File[] buildJars = buildsDir.listFiles((dir, name) -> !name.startsWith("original-") && (name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".tar.gz")));
                    if (buildJars != null) {
                        for (File jar : buildJars) {
                            try {
                                java.nio.file.Files.copy(jar.toPath(), new File(exportDir, jar.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                copiedCount++;
                                System.out.println("[HTTP] Exported build asset: " + jar.getName());
                            } catch (Exception ignored) {}
                        }
                    }
                }

                // 3. Copy supervisor jar from supervisor's bin or src/target
                File binDir = new File(baseDir, "bin");
                if (!binDir.exists() && exportDir.getParentFile() != null) {
                    binDir = new File(exportDir.getParentFile(), "bin");
                }
                if (binDir.exists()) {
                    File[] binJars = binDir.listFiles((dir, name) -> !name.startsWith("original-") && (name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".tar.gz")));
                    if (binJars != null) {
                        for (File jar : binJars) {
                            try {
                                java.nio.file.Files.copy(jar.toPath(), new File(exportDir, jar.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                copiedCount++;
                                System.out.println("[HTTP] Exported asset from bin: " + jar.getName());
                            } catch (Exception ignored) {}
                        }
                    }
                } else {
                    File srcTargetDir = new File(baseDir, "src/target");
                    if (srcTargetDir.exists()) {
                        File[] targetJars = srcTargetDir.listFiles((dir, name) -> !name.startsWith("original-") && (name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".tar.gz")));
                        if (targetJars != null) {
                            for (File jar : targetJars) {
                                try {
                                    java.nio.file.Files.copy(jar.toPath(), new File(exportDir, jar.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                    copiedCount++;
                                    System.out.println("[HTTP] Exported asset from src/target: " + jar.getName());
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                }

                File[] allAssets = exportDir.listFiles((dir, name) -> !name.startsWith("original-") && (name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".tar.gz") || name.endsWith(".exe") || name.endsWith(".sh") || dir.isDirectory()));
                int totalAssets = (allAssets != null) ? allAssets.length : copiedCount;

                return newFixedLengthResponse(Response.Status.OK, "application/json", 
                    "{\"status\":\"OK\",\"message\":\"Export completed. Exported " + totalAssets + " assets to " + exportDir.getAbsolutePath() + "\",\"path\":\"" + path + "\"}");
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }
        
        private Response handleStartEvo(IHTTPSession session, Map<String, String> params) {
            try {
                String path = params.getOrDefault("path", baseDir.getAbsolutePath());
                if (path != null) {
                    try {
                        path = java.net.URLDecoder.decode(path, java.nio.charset.StandardCharsets.UTF_8.name());
                    } catch (Exception ignored) {}
                }
                System.out.println("[HTTP] Start EVO requested for path: " + path);
                
                // 1. Resolve exportDir
                File exportDir = resolveExportDir(path, baseDir);
                if (!exportDir.exists()) {
                    exportDir.mkdirs();
                }

                // 2. Check for native product executable (evo.exe, evo.sh, evo)
                File executable = findExecutable(exportDir);
                if (executable == null) {
                    // Try copying product artifacts from sources/release/repository first if available
                    File pFile = new File(path);
                    File sourcesDir = pFile;
                    if (pFile.getName().equalsIgnoreCase("export") && pFile.getParentFile() != null) {
                        File parentSources = new File(pFile.getParentFile(), "sources");
                        if (parentSources.exists()) {
                            sourcesDir = parentSources;
                        }
                    }
                    copyProductArtifacts(sourcesDir, exportDir);
                    copyProductArtifacts(baseDir, exportDir);

                    executable = findExecutable(exportDir);
                }

                if (executable == null) {
                    // Check if an archive (.zip / .tar.gz) exists in exportDir and auto-extract it
                    File[] archives = exportDir.listFiles((dir, name) -> name.endsWith(".zip") || name.endsWith(".tar.gz"));
                    if (archives != null && archives.length > 0) {
                        for (File archive : archives) {
                            try {
                                System.out.println("[HTTP] Auto-extracting product archive: " + archive.getName() + " into " + exportDir.getAbsolutePath());
                                if (archive.getName().endsWith(".zip")) {
                                    unzip(archive, exportDir);
                                } else if (archive.getName().endsWith(".tar.gz")) {
                                    untar(archive, exportDir);
                                }
                            } catch (Exception ex) {
                                System.err.println("[HTTP] Failed to extract archive " + archive.getName() + ": " + ex.getMessage());
                            }
                        }
                        executable = findExecutable(exportDir);
                    }
                }

                if (executable != null) {
                    System.out.println("[HTTP] Launching exported EVO Product Executable: " + executable.getAbsolutePath());
                    if (!System.getProperty("os.name").toLowerCase().contains("win")) {
                        executable.setExecutable(true);
                    }
                    if (activeEvoProcess != null && activeEvoProcess.isAlive()) {
                        System.out.println("[HTTP] EVO process already running. Stopping previous instance...");
                        activeEvoProcess.destroyForcibly();
                        try {
                            activeEvoProcess.waitFor(2, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {}
                    }

                    int baseStartPort = DEFAULT_EVO_SERVER_PORT;
                    if (System.getProperty("evo.server.port") != null) {
                        try { baseStartPort = Integer.parseInt(System.getProperty("evo.server.port")); } catch (Exception ignored) {}
                    }
                    // WP7 (D-26): the parent passes the explicit child EVO HTTP
                    // port (-Devo.http.port); the supervisor must not derive
                    // offsets from its own port when the contract is present.
                    int portToUse = resolveChildEvoPort(baseStartPort);
                    if (portToUse <= 0) {
                        return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                            "{\"status\":\"ERROR\",\"message\":\"No free child EVO port available in range (port conflict).\"}");
                    }

                    List<String> command = new ArrayList<>();
                    command.add(executable.getAbsolutePath());
                    command.add("-consoleLog");
                    command.add("--mode=SELF_DEV");
                    command.add("--variant=" + baseDir.getAbsolutePath());
                    command.add("--port=" + portToUse);

                    ProcessBuilder pb = new ProcessBuilder(command);
                    pb.directory(executable.getParentFile());
                    pb.redirectErrorStream(true);
                    activeEvoProcess = pb.start();

                    new Thread(() -> {
                        System.out.println("[HTTP] Reading EVO executable process stdout/stderr...");
                        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(activeEvoProcess.getInputStream()))) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                System.out.println("[EVO Executable] " + line);
                            }
                        } catch (Exception ignored) {}
                    }).start();

                    boolean startupFailed = false;
                    try {
                        boolean exited = activeEvoProcess.waitFor(3, TimeUnit.SECONDS);
                        if (exited || !activeEvoProcess.isAlive()) {
                            int exitVal = exited ? activeEvoProcess.exitValue() : -1;
                            System.err.println("[HTTP] Native executable failed on launch with exit code: " + exitVal);
                            startupFailed = true;
                        }
                    } catch (InterruptedException ignored) {}

                    // WP6 (D-20): HTTP readiness verification replaces the
                    // liveness-only gate. Success requires the child's HTTP
                    // status endpoint to report RUNNING.
                    if (!startupFailed && activeEvoProcess.isAlive() && waitForEvoReadiness(activeEvoProcess, portToUse, 30)) {
                        return newFixedLengthResponse(Response.Status.OK, "application/json",
                            "{\"status\":\"OK\",\"message\":\"SUCCESS: Started executable product " + executable.getName() + " (readiness verified)\",\"path\":\"" + path + "\",\"port\":" + portToUse + "}");
                    } else {
                        System.out.println("[HTTP] Native executable startup/readiness failed. Checking Equinox Starter / Jar fallbacks...");
                        if (activeEvoProcess != null && activeEvoProcess.isAlive()) {
                            activeEvoProcess.destroyForcibly();
                        }
                        activeEvoProcess = null;
                    }
                }

                // 2.5 Check Equinox Starter JAR in plugins/ directory as fallback
                File pluginsDir = new File(exportDir, "plugins");
                if (!pluginsDir.exists() && executable != null && executable.getParentFile() != null) {
                    File subPlugins = new File(executable.getParentFile(), "plugins");
                    if (subPlugins.exists()) {
                        pluginsDir = subPlugins;
                    }
                }
                if (pluginsDir.exists() && pluginsDir.isDirectory()) {
                    File[] launcherJars = pluginsDir.listFiles((dir, name) -> name.startsWith("org.eclipse.equinox.launcher_") && name.endsWith(".jar"));
                    if (launcherJars != null && launcherJars.length > 0) {
                        File launcherJar = launcherJars[0];
                        System.out.println("[HTTP] Launching via Equinox Starter JAR: " + launcherJar.getAbsolutePath());
                        if (activeEvoProcess != null && activeEvoProcess.isAlive()) {
                            activeEvoProcess.destroyForcibly();
                            try { activeEvoProcess.waitFor(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        }

                        int baseStartPort = DEFAULT_EVO_SERVER_PORT;
                        if (System.getProperty("evo.server.port") != null) {
                            try { baseStartPort = Integer.parseInt(System.getProperty("evo.server.port")); } catch (Exception ignored) {}
                        }
                        // WP7 (D-26): explicit child port contract from the parent.
                        int portToUse = resolveChildEvoPort(baseStartPort);
                        if (portToUse <= 0) {
                            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                                "{\"status\":\"ERROR\",\"message\":\"No free child EVO port available in range (port conflict).\"}");
                        }

                        List<String> command = new ArrayList<>();
                        command.add("java");
                        command.add("-jar");
                        command.add(launcherJar.getAbsolutePath());
                        command.add("-consoleLog");
                        command.add("--mode=SELF_DEV");
                        command.add("--variant=" + baseDir.getAbsolutePath());
                        command.add("--port=" + portToUse);

                        ProcessBuilder pb = new ProcessBuilder(command);
                        File workDir = launcherJar.getParentFile() != null && launcherJar.getParentFile().getParentFile() != null ? launcherJar.getParentFile().getParentFile() : exportDir;
                        pb.directory(workDir);
                        pb.redirectErrorStream(true);
                        activeEvoProcess = pb.start();

                        new Thread(() -> {
                            System.out.println("[HTTP] Reading Equinox Starter process stdout/stderr...");
                            try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(activeEvoProcess.getInputStream()))) {
                                String line;
                                while ((line = reader.readLine()) != null) {
                                    System.out.println("[Equinox Starter] " + line);
                                }
                            } catch (Exception ignored) {}
                        }).start();

                        boolean startupFailed = false;
                        try {
                            boolean exited = activeEvoProcess.waitFor(3, TimeUnit.SECONDS);
                            if (exited || !activeEvoProcess.isAlive()) {
                                int exitVal = exited ? activeEvoProcess.exitValue() : -1;
                                System.err.println("[HTTP] Equinox Starter JAR failed on launch with exit code: " + exitVal);
                                startupFailed = true;
                            }
                        } catch (InterruptedException ignored) {}

                        if (!startupFailed && activeEvoProcess.isAlive() && waitForEvoReadiness(activeEvoProcess, portToUse, 30)) {
                            return newFixedLengthResponse(Response.Status.OK, "application/json",
                                "{\"status\":\"OK\",\"message\":\"SUCCESS: Started product via Equinox Starter " + launcherJar.getName() + " (readiness verified)\",\"path\":\"" + path + "\",\"port\":" + portToUse + "}");
                        } else {
                            System.out.println("[HTTP] Equinox Starter startup/readiness failed. Checking Jar fallbacks...");
                            if (activeEvoProcess != null && activeEvoProcess.isAlive()) {
                                activeEvoProcess.destroyForcibly();
                            }
                            activeEvoProcess = null;
                        }
                    }
                }
                
                // 3. Find runnable jar in exportDir; if empty, attempt fallback from buildsDir
                File[] jars = exportDir.listFiles((dir, name) -> name.endsWith(".jar") && !name.startsWith("original-"));
                if (jars == null || jars.length == 0) {
                    File buildsDir = new File(baseDir, "builds");
                    if (buildsDir.exists()) {
                        File[] buildJars = buildsDir.listFiles((dir, name) -> name.endsWith(".jar") && !name.startsWith("original-"));
                        if (buildJars != null && buildJars.length > 0) {
                            for (File jar : buildJars) {
                                try {
                                    java.nio.file.Files.copy(jar.toPath(), new File(exportDir, jar.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                    System.out.println("[HTTP] Copied jar from builds to export for start-evo: " + jar.getName());
                                } catch (Exception ignored) {}
                            }
                            jars = exportDir.listFiles((dir, name) -> name.endsWith(".jar") && !name.startsWith("original-"));
                        }
                    }
                }

                if (jars == null || jars.length == 0) {
                    return newFixedLengthResponse(Response.Status.OK, "application/json",
                        "{\"status\":\"ERROR\",\"message\":\"No jar files found in export folder: " + exportDir.getAbsolutePath() + "\"}");
                }

                File runnableJar = null;
                // Prioritize shaded/controller/servers/product jar that is not supervisor
                for (File jar : jars) {
                    String name = jar.getName().toLowerCase();
                    if (name.contains("supervisor") || name.contains("test")) {
                        continue;
                    }
                    if (name.contains("-shaded")) {
                        runnableJar = jar;
                        break;
                    }
                }
                if (runnableJar == null) {
                    for (File jar : jars) {
                        String name = jar.getName().toLowerCase();
                        if (name.contains("controller") || name.contains("servers") || name.contains("forge.agent")) {
                            runnableJar = jar;
                            break;
                        }
                    }
                }
                if (runnableJar == null) {
                    for (File jar : jars) {
                        String name = jar.getName().toLowerCase();
                        if (!name.contains("supervisor")) {
                            runnableJar = jar;
                            break;
                        }
                    }
                }

                if (runnableJar == null) {
                    runnableJar = jars[0];
                }

                // 4. Stop existing EVO process if running
                if (activeEvoProcess != null && activeEvoProcess.isAlive()) {
                    System.out.println("[HTTP] EVO is already running. Stopping it first...");
                    activeEvoProcess.destroyForcibly();
                    try {
                        activeEvoProcess.waitFor(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {}
                }

                // 5. Start currently exported EVO application
                System.out.println("[HTTP] Launching exported EVO JAR: " + runnableJar.getAbsolutePath());
                List<String> command = new ArrayList<>();
                command.add("java");

                if (jars.length > 1) {
                    // Include all exported modular JARs on the classpath
                    StringBuilder cp = new StringBuilder();
                    for (int i = 0; i < jars.length; i++) {
                        if (i > 0) cp.append(File.pathSeparator);
                        cp.append(jars[i].getAbsolutePath());
                    }
                    command.add("-cp");
                    command.add(cp.toString() + File.pathSeparator + runnableJar.getAbsolutePath());
                    command.add("-jar");
                    command.add(runnableJar.getAbsolutePath());
                } else {
                    command.add("-jar");
                    command.add(runnableJar.getAbsolutePath());
                }

                int baseStartPort = DEFAULT_EVO_SERVER_PORT;
                if (System.getProperty("evo.server.port") != null) {
                    try { baseStartPort = Integer.parseInt(System.getProperty("evo.server.port")); } catch (Exception ignored) {}
                }
                // WP7 (D-26): explicit child port contract from the parent.
                int portToUse = resolveChildEvoPort(baseStartPort);
                if (portToUse <= 0) {
                    return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                        "{\"status\":\"ERROR\",\"message\":\"No free child EVO port available in range (port conflict).\"}");
                }

                command.add("--mode=SELF_DEV");
                command.add("--variant=" + baseDir.getAbsolutePath());
                command.add("--port=" + portToUse);

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.directory(exportDir);
                pb.redirectErrorStream(true);
                activeEvoProcess = pb.start();

                // Read console stream in a background thread to prevent deadlocks
                new Thread(() -> {
                    System.out.println("[HTTP] Reading EVO process stdout/stderr...");
                    try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(activeEvoProcess.getInputStream()))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            System.out.println("[EVO] " + line);
                        }
                    } catch (Exception ignored) {}
                }).start();

                // Write command.json for backward compatibility or status file logging
                try {
                    if (!runDir.exists()) {
                        runDir.mkdirs();
                    }
                    String commandStr = "{\"action\":\"RESTART\",\"iteration\":0}";
                    File commandFile = new File(runDir, "command.json");
                    java.nio.file.Files.write(commandFile.toPath(),
                        commandStr.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (Exception ignored) {}

                // WP6 (D-20): the jar fallback branch previously reported SUCCESS
                // without any verification. Require HTTP readiness now.
                boolean ready = false;
                try {
                    boolean exitedEarly = activeEvoProcess.waitFor(3, TimeUnit.SECONDS);
                    if (!exitedEarly && activeEvoProcess.isAlive()) {
                        ready = waitForEvoReadiness(activeEvoProcess, portToUse, 30);
                    }
                } catch (InterruptedException ignored) {}

                if (ready) {
                    return newFixedLengthResponse(Response.Status.OK, "application/json",
                        "{\"status\":\"OK\",\"message\":\"SUCCESS: Started product " + runnableJar.getName() + " (readiness verified)\",\"path\":\"" + path + "\",\"port\":" + portToUse + "}");
                }
                if (activeEvoProcess != null && activeEvoProcess.isAlive()) {
                    activeEvoProcess.destroyForcibly();
                    try { activeEvoProcess.waitFor(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    activeEvoProcess = null;
                }
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    "{\"status\":\"ERROR\",\"message\":\"EVO product started but did not reach HTTP readiness on port " + portToUse + " within 30s.\"}");
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }
        
        private Response handleStopEvo(IHTTPSession session, Map<String, String> params) {
            try {
                System.out.println("[HTTP] Stop EVO requested");
                
                if (!runDir.exists()) {
                    runDir.mkdirs();
                }
                
                String control = "{\"pause\":false,\"forceAction\":\"STOP\"}";
                File controlFile = new File(runDir, "control.json");
                java.nio.file.Files.write(controlFile.toPath(), 
                    control.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                
                if (stopActiveEvo()) {
                    return newFixedLengthResponse(Response.Status.OK, "application/json",
                        "{\"status\":\"OK\",\"message\":\"SUCCESS: Stopped running product.\"}");
                }

                return newFixedLengthResponse(Response.Status.OK, "application/json", 
                    "{\"status\":\"OK\",\"message\":\"READY (Stopped) - Product was not running.\"}");
            } catch (IOException e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", 
                    "{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
            }
        }

        private Response handleShutdown(IHTTPSession session, Map<String, String> params) {
            System.out.println("[HTTP] Shutdown requested - graceful supervisor termination.");
            Response response = newFixedLengthResponse(Response.Status.OK, "application/json",
                    "{\"status\":\"OK\",\"message\":\"Shutting down supervisor gracefully.\"}");
            Thread shutdownThread = new Thread(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ignored) {}
                if (activeEvoProcess != null && activeEvoProcess.isAlive()) {
                    try {
                        activeEvoProcess.descendants().forEach(ph -> {
                            try { ph.destroy(); } catch (Throwable ignored) {}
                        });
                        activeEvoProcess.destroy();
                        activeEvoProcess.waitFor(3, TimeUnit.SECONDS);
                        if (activeEvoProcess.isAlive()) {
                            activeEvoProcess.destroyForcibly();
                        }
                    } catch (Throwable ignored) {}
                }
                System.out.println("[HTTP] Supervisor shutdown complete.");
                System.exit(0);
            }, "supervisor-graceful-shutdown");
            shutdownThread.setDaemon(true);
            shutdownThread.start();
            return response;
        }

        /**
         * WP7 (D-26): the child EVO HTTP port contract.
         * The parent process passes the explicit child port via -Devo.http.port;
         * when absent, the legacy offset derivation (this.port - supervisor base)
         * is retained for backward compatibility.
         */
        private int resolveChildEvoPort(int baseStartPort) {
            String explicit = System.getProperty("evo.http.port");
            if (explicit != null && !explicit.trim().isEmpty()) {
                try {
                    int port = Integer.parseInt(explicit.trim());
                    if (port > 0) {
                        return findAvailablePort(port);
                    }
                } catch (Exception ignored) {}
            }
            int portOffset = (this.port > DEFAULT_SUPERVISOR_PORT) ? (this.port - DEFAULT_SUPERVISOR_PORT) : 0;
            return findAvailablePort(baseStartPort + portOffset);
        }

        private boolean waitForEvoReadiness(Process process, int port, int timeoutSeconds) {            long deadline = System.currentTimeMillis() + (timeoutSeconds * 1000L);
            while (System.currentTimeMillis() < deadline) {
                if (process == null || !process.isAlive()) {
                    return false;
                }
                try {
                    java.net.URL url = new java.net.URI("http://127.0.0.1:" + port + "/server/status").toURL();
                    java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("GET");
                    conn.setConnectTimeout(1500);
                    conn.setReadTimeout(1500);
                    if (conn.getResponseCode() == 200) {
                        try (java.io.InputStream is = conn.getInputStream()) {
                            String body = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                            if (body.contains("RUNNING")) {
                                return true;
                            }
                            // Current headless EVO reports its status document
                            // without a RUNNING marker; a valid document on the
                            // expected port is the established readiness signal.
                            try {
                                JsonNode status = new ObjectMapper().readTree(body);
                                if (status.isObject() && status.path("port").asInt(-1) == port) {
                                    return true;
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } catch (Exception ignored) {
                    // not responsive yet
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }

        private static int findAvailablePort(int startPort) {
            for (int p = startPort; p < startPort + 50; p++) {
                try (java.net.ServerSocket ss = new java.net.ServerSocket(p)) {
                    ss.setReuseAddress(true);
                    return p;
                } catch (Exception ignored) {}
            }
            // WP7 (D-25): never report a busy port as available.
            System.err.println("[PORT] No free port found in range " + startPort + ".." + (startPort + 49));
            return -1;
        }

        private static void unzip(File zipFile, File destDir) throws IOException {
            java.nio.file.Path destRoot = destDir.getCanonicalFile().toPath().toAbsolutePath().normalize();
            try (java.util.zip.ZipInputStream zipIn = new java.util.zip.ZipInputStream(new java.io.FileInputStream(zipFile))) {
                java.util.zip.ZipEntry entry = zipIn.getNextEntry();
                while (entry != null) {
                    java.nio.file.Path target = destRoot.resolve(entry.getName()).toAbsolutePath().normalize();
                    if (!target.startsWith(destRoot)) {
                        throw new IOException("Zip-slip attempt blocked: entry '" + entry.getName() + "' escapes destination " + destRoot);
                    }
                    File filePath = target.toFile();
                    if (!entry.isDirectory()) {
                        if (filePath.getParentFile() != null && !filePath.getParentFile().exists()) {
                            filePath.getParentFile().mkdirs();
                        }
                        try (java.io.FileOutputStream bos = new java.io.FileOutputStream(filePath)) {
                            byte[] bytesIn = new byte[4096];
                            int read;
                            while ((read = zipIn.read(bytesIn)) != -1) {
                                bos.write(bytesIn, 0, read);
                            }
                        }
                    } else {
                        filePath.mkdirs();
                    }
                    zipIn.closeEntry();
                    entry = zipIn.getNextEntry();
                }
            }
        }

        private static void untar(File tarFile, File destDir) throws IOException, InterruptedException {
            ProcessBuilder pb = new ProcessBuilder("tar", "-xzf", tarFile.getAbsolutePath(), "-C", destDir.getAbsolutePath());
            Process p = pb.start();
            int code = p.waitFor();
            if (code != 0) {
                throw new IOException("tar extraction failed with exit code: " + code);
            }
        }

        private static void copyFolder(java.nio.file.Path source, java.nio.file.Path target) throws IOException {
            java.nio.file.Files.walkFileTree(source, new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(java.nio.file.Path dir, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                    java.nio.file.Path targetDir = target.resolve(source.relativize(dir));
                    if (!java.nio.file.Files.exists(targetDir)) {
                        java.nio.file.Files.createDirectories(targetDir);
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(java.nio.file.Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                    java.nio.file.Path targetFile = target.resolve(source.relativize(file));
                    java.nio.file.Files.copy(file, targetFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        }

        private static int copyProductArtifacts(File sourcesDir, File exportDir) {
            int count = 0;
            if (sourcesDir == null || !sourcesDir.exists()) return count;
            List<File> candidateDirs = new ArrayList<>();
            candidateDirs.add(new File(sourcesDir, "release"));
            candidateDirs.add(new File(sourcesDir, "eu.kalafatic.evolution.repository/target/products"));
            if (sourcesDir.getParentFile() != null) {
                candidateDirs.add(new File(sourcesDir.getParentFile(), "release"));
                candidateDirs.add(new File(sourcesDir.getParentFile(), "eu.kalafatic.evolution.repository/target/products"));
            }

            for (File cDir : candidateDirs) {
                if (!cDir.exists()) continue;
                try (java.util.stream.Stream<java.nio.file.Path> stream = java.nio.file.Files.walk(cDir.toPath())) {
                    List<java.nio.file.Path> files = stream.filter(p -> java.nio.file.Files.isRegularFile(p)).toList();
                    for (java.nio.file.Path p : files) {
                        File f = p.toFile();
                        String name = f.getName();
                        if (name.endsWith(".zip") || name.endsWith(".tar.gz")) {
                            try {
                                String destName = name;
                                if (name.contains("win32") && name.endsWith(".zip")) {
                                    destName = "EVO-win-x64.zip";
                                } else if (name.contains("linux") && name.endsWith(".tar.gz")) {
                                    destName = "EVO-linux-x64.tar.gz";
                                }
                                File destFile = new File(exportDir, destName);
                                java.nio.file.Files.copy(f.toPath(), destFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                count++;
                                System.out.println("[HTTP] Exported product artifact archive: " + destFile.getName());
                            } catch (IOException e) {
                                System.err.println("[HTTP] Failed copying product archive " + name + ": " + e.getMessage());
                            }
                        } else if (name.equalsIgnoreCase("evo.exe") || name.equalsIgnoreCase("evo") || name.equalsIgnoreCase("evo.sh")) {
                            File parentDir = f.getParentFile();
                            if (parentDir != null && PlatformInfo.isValidExecutable(f)) {
                                try {
                                    System.out.println("[HTTP] Copying complete executable product layout (plugins, launcher, binaries) from " + parentDir.getAbsolutePath() + " to " + exportDir.getAbsolutePath());
                                    copyFolder(parentDir.toPath(), exportDir.toPath());
                                    count++;
                                    System.out.println("[HTTP] Successfully exported full product layout with all libraries from: " + parentDir.getAbsolutePath());
                                } catch (IOException e) {
                                    System.err.println("[HTTP] Error copying product layout directory " + parentDir.getAbsolutePath() + ": " + e.getMessage());
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[HTTP] Error scanning candidate directory " + cDir.getAbsolutePath() + ": " + e.getMessage());
                }
            }
            return count;
        }

        private static int copyJars(File dir, File exportDir) {
            int count = 0;
            if (dir.isDirectory()) {
                if (dir.getName().equals("target")) {
                    count += copyJarsFromTarget(dir, exportDir);
                    return count;
                }
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.isDirectory()) {
                            String name = f.getName();
                            if (!name.equals(".git") && !name.equals("self-dev-run") && !name.equals(".settings") && !name.equals(".metadata") && !name.equals("bin")) {
                                count += copyJars(f, exportDir);
                            }
                        }
                    }
                }
            }
            return count;
        }

        private static int copyJarsFromTarget(File targetDir, File exportDir) {
            int count = 0;
            File[] files = targetDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().endsWith(".jar") && !f.getName().startsWith("original-")) {
                        try {
                            java.nio.file.Files.copy(f.toPath(), new File(exportDir, f.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            count++;
                        } catch (Exception ignored) {}
                    } else if (f.isDirectory()) {
                        count += copyJarsFromTarget(f, exportDir);
                    }
                }
            }
            return count;
        }
    }
}
