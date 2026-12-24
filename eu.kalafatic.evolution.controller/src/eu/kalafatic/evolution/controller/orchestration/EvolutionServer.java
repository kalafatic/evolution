package eu.kalafatic.evolution.controller.orchestration;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.eclipse.core.runtime.Platform;
import org.json.JSONArray;
import org.json.JSONObject;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;

import eu.kalafatic.evolution.controller.adaptation.data.AdaptationDatasetInfo;
import eu.kalafatic.evolution.controller.adaptation.data.AdaptationDatasetReader;
import eu.kalafatic.evolution.controller.adaptation.detect.DetectionResult;
import eu.kalafatic.evolution.controller.adaptation.detect.ModelCompatibilityReport;
import eu.kalafatic.evolution.controller.adaptation.detect.PretrainedModelInspector;
import eu.kalafatic.evolution.controller.adaptation.detect.TrainingMode;
import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationJob;
import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationOrchestrator;
import eu.kalafatic.evolution.controller.manager.OllamaManager;
import eu.kalafatic.evolution.controller.manager.OllamaModel;
import eu.kalafatic.evolution.controller.manager.OllamaService;
import eu.kalafatic.evolution.controller.manager.ProjectModelManager;
import eu.kalafatic.evolution.controller.tools.GitTool;
import eu.kalafatic.evolution.creatic.api.CreaticAgent;
import eu.kalafatic.evolution.forge.controller.api.DatasetController;
import eu.kalafatic.evolution.forge.controller.api.ModelController;
import eu.kalafatic.evolution.forge.controller.api.SessionController;
import eu.kalafatic.evolution.forge.controller.api.SnapshotController;
import eu.kalafatic.evolution.forge.controller.api.TrainingController;
import eu.kalafatic.evolution.forge.controller.service.SelfEvoForgingService;
import eu.kalafatic.evolution.forge.controller.service.impl.SelfEvoForgingServiceImpl;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.impl.pipeline.DataCleaner;
import eu.kalafatic.evolution.forge.data.impl.pipeline.DatasetDeduplicator;
import eu.kalafatic.evolution.forge.data.impl.pipeline.DatasetSampler;
import eu.kalafatic.evolution.forge.data.impl.pipeline.TrainingSampleQualityScorer;
import eu.kalafatic.evolution.forge.data.impl.source.HuggingFaceDatasetSource;
import eu.kalafatic.evolution.forge.data.impl.source.LocalDatasetSource;
import eu.kalafatic.evolution.model.orchestration.ChatMessage;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;
import eu.kalafatic.evolution.model.orchestration.PromptInstructions;
import eu.kalafatic.evolution.model.orchestration.ServerSession;
import eu.kalafatic.evolution.model.orchestration.SessionType;
import eu.kalafatic.evolution.servers.controller.AuthController;
import eu.kalafatic.evolution.servers.database.DatabaseManager;
import eu.kalafatic.evolution.servers.repository.SessionRepository;
import eu.kalafatic.evolution.servers.repository.UserRepository;
import eu.kalafatic.evolution.servers.service.AuthService;
import fi.iki.elonen.NanoHTTPD;

/**
 * Embedded REST server for remote control.
 */
public class EvolutionServer extends NanoHTTPD {

    private final Map<String, ServerSession> activeSessions = new ConcurrentHashMap<>();
    private final java.util.Set<String> completedForgingRefreshes = ConcurrentHashMap.newKeySet();

    /**
     * Cached Ollama status for {@code GET /server/status}. The probe performs network
     * calls to Ollama (models can take up to 10 s); doing it synchronously inside the
     * status handler made the response slow enough that short-timeout clients aborted
     * mid-response, which NanoHTTPD logs as a SEVERE "connection reset". The endpoint
     * now always answers from the cache and refreshes it on a daemon thread.
     */
    private final java.util.concurrent.atomic.AtomicReference<JSONObject> ollamaStatusCache =
            new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicLong ollamaStatusAt =
            new java.util.concurrent.atomic.AtomicLong(0);
    private final java.util.concurrent.atomic.AtomicBoolean ollamaRefreshInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final long OLLAMA_STATUS_TTL_MS = 15000;
    private final UserRepository userRepository;
    private final SessionRepository sessionRepository;
    private final AuthService authService;
    private final AuthController authController;
    private final eu.kalafatic.evolution.servers.controller.AdminApiController adminApiController;
    private final ArchitectureController architectureController;
    private final EvolutionDashboardController evolutionDashboardController;
    private final eu.kalafatic.evolution.servers.mcp.demo.DemoDocumentController demoDocumentController;
    private final eu.kalafatic.evolution.controller.teip.controller.TeipApiController teipApiController = new eu.kalafatic.evolution.controller.teip.controller.TeipApiController();
    private final eu.kalafatic.evolution.controller.clean.EvolutionCleanApiController cleanApiController =
            new eu.kalafatic.evolution.controller.clean.EvolutionCleanApiController(null);

    private SessionController sessionController;
    private ModelController modelController;
    private DatasetController datasetController;
    private TrainingController trainingController;
    private SnapshotController snapshotController;
    private SelfEvoForgingService selfEvoService = new SelfEvoForgingServiceImpl();
    private final AdaptationOrchestrator adaptationOrchestrator = AdaptationOrchestrator.getInstance();

    public EvolutionServer(int port) {
        this(null, port);
    }

    public EvolutionServer(String hostname, int port) {
        super(hostname, port);
        if (port == 28580 || port == 8580) {
            // The supervisor TCP control port must never be bound by the HTTP
            // server (same invariant as the servers-bundle EvolutionServer).
            throw new IllegalArgumentException("Cannot assign TCP control port " + port + " to NanoHTTPD EvolutionServer");
        }
        DatabaseManager dbManager = new DatabaseManager();
        this.userRepository = new UserRepository(dbManager);
        this.sessionRepository = new SessionRepository(dbManager);
        this.authService = new AuthService(userRepository, sessionRepository);
        this.authController = new AuthController(authService);
        this.authController.setAuthEnabledProvider(() -> {
            Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
            return orch != null && orch.getServerSettings() != null && orch.getServerSettings().isAuthenticate();
        });
        this.adminApiController = new eu.kalafatic.evolution.servers.controller.AdminApiController(dbManager);
        this.architectureController = new ArchitectureController();
        this.evolutionDashboardController = new EvolutionDashboardController();

        eu.kalafatic.evolution.servers.mcp.tools.ToolRegistry toolRegistry = new eu.kalafatic.evolution.servers.mcp.tools.ToolRegistry();
        eu.kalafatic.evolution.servers.mcp.tools.DemoTools.registerAll(toolRegistry);
        eu.kalafatic.evolution.controller.orchestration.mcp.EvoMcpToolProvider.registerAuthoritativeTools(toolRegistry);

        eu.kalafatic.evolution.servers.mcp.resources.ResourceRegistry resourceRegistry = new eu.kalafatic.evolution.servers.mcp.resources.ResourceRegistry();
        eu.kalafatic.evolution.servers.mcp.resources.DemoResources.registerAll(resourceRegistry);
        eu.kalafatic.evolution.servers.mcp.prompts.PromptRegistry promptRegistry = new eu.kalafatic.evolution.servers.mcp.prompts.PromptRegistry();
        eu.kalafatic.evolution.servers.mcp.prompts.DemoPrompts.registerAll(promptRegistry);
        eu.kalafatic.evolution.servers.mcp.server.JsonRpcDispatcher dispatcher =
            new eu.kalafatic.evolution.servers.mcp.server.JsonRpcDispatcher(toolRegistry, resourceRegistry, promptRegistry);
        dispatcher.setAuthorizationService(eu.kalafatic.evolution.servers.service.AuthorizationService.getInstance(dbManager));

        this.demoDocumentController = new eu.kalafatic.evolution.servers.mcp.demo.DemoDocumentController(
            new eu.kalafatic.evolution.servers.mcp.demo.DemoDocumentService("docs")
        );
        this.demoDocumentController.setMcpDispatcher(dispatcher);
    }

    /** Test seam: bind the unified CLEAN service used by the HTTP API. */
    public void setUnifiedCleanService(
            eu.kalafatic.evolution.controller.clean.UnifiedCleanService service) {
        cleanApiController.setServiceSupplier(service == null ? null : () -> service);
    }

    public void setForgeControllers(SessionController sc, ModelController mc, DatasetController dc, TrainingController tc, SnapshotController snc) {
        this.sessionController = sc;
        this.modelController = mc;
        this.datasetController = dc;
        this.trainingController = tc;
        this.snapshotController = snc;
    }

    public void startServer() throws IOException {
        try {
            start(30000, false);
        } catch (java.net.SocketException se) {
            System.err.println("[SERVER][ERROR] Failed to bind EvolutionServer on port " + getListeningPort() + ": " + se.getMessage());
            System.err.println("[SERVER][DIAGNOSTIC] Port " + getListeningPort() + " is already in use by another process.");
            System.err.println("[SERVER][DIAGNOSTIC] To inspect: 'lsof -i :" + getListeningPort() + "' (Unix) or 'netstat -ano | findstr :" + getListeningPort() + "' (Windows).");
            throw se;
        }
    }

    public void stopServer() {
        // Cancel and clean up all active server operations cleanly on shutdown
        for (ServerOperation op : SessionManager.getInstance().getAllOperations()) {
            if (op.getState().isActive()) {
                op.cancel("Server shutdown initiated");
            }
        }
        stop();
    }

    @Override
    public Response serve(IHTTPSession session) {
        Response response;
        if (Method.OPTIONS.equals(session.getMethod())) {
            response = newFixedLengthResponse(Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "");
        } else {
            response = handleInternal(session);
        }
        addCorsHeaders(response, session);
        return response;
    }

    private void addCorsHeaders(Response res, IHTTPSession session) {
        String origin = session == null ? null : session.getHeaders().get("origin");
        if (origin != null && isAllowedCorsOrigin(origin)) {
            res.addHeader("Access-Control-Allow-Origin", origin);
            res.addHeader("Vary", "Origin");
        }
        res.addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, PUT, OPTIONS");
        res.addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization, x-evo-runtime");
        // Cross-origin pages (file:// SWT pages) can only read headers explicitly exposed.
        res.addHeader("Access-Control-Expose-Headers", "X-EVO-Application, X-EVO-Component");
        // Backend identity: lets clients distinguish the EVO server from an unrelated
        // process that happens to occupy the same port and answers with HTTP 200.
        res.addHeader("X-EVO-Application", "evolution");
        res.addHeader("X-EVO-Component", "EvolutionServer");
    }

    /**
     * Explicit allow-list. Empty (the default) means same-origin only; `*` is only honoured
     * when an operator literally configures it, which is recorded as a security warning.
     */
    public static boolean isAllowedCorsOrigin(String origin) {
        String configured = System.getProperty("evo.http.cors.origins", "");
        if (configured == null || configured.isBlank()) {
            return false;
        }
        for (String candidate : configured.split(",")) {
            String value = candidate.trim();
            if (value.isEmpty()) {
                continue;
            }
            if ("*".equals(value) || value.equals(origin)) {
                return true;
            }
        }
        return false;
    }

    private Response handleInternal(IHTTPSession session) {
        String uri = session.getUri();
        Method method = session.getMethod();

        if ("/api/shutdown".equals(uri)) {
            new Thread(() -> {
                try { Thread.sleep(500); } catch (Exception ignored) {}
                System.out.println("[SHUTDOWN] Exiting JVM as requested headlessly...");
                System.exit(0);
            }).start();
            return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\":\"SHUTTING_DOWN\"}");
        }

        // 1. Authentication & Admin Routing
        if (uri.startsWith("/api/auth")) {
            return authController.handle(session);
        }
        if (uri.startsWith("/api/admin")) {
            return adminApiController.handle(session);
        }
        if (Method.GET.equals(method) && ("/admin".equals(uri) || "/admin.html".equals(uri))) {
            return handleGetAdminPage();
        }
        if (Method.GET.equals(method) && ("/teip".equals(uri) || "/teip.html".equals(uri))) {
            return handleGetTeipPage();
        }

        // 2. Static Resources (Bypass authorization)
        if ("/login.html".equals(uri) || uri.startsWith("/css/") || uri.startsWith("/js/")) {
            return serveExternalResource(uri);
        }
        if (uri.endsWith("/auth-integration.js")) {
            return handleGetResource("/auth-integration.js", "application/javascript");
        }
        if (uri.contains("/forge-viz/")) {
            int idx = uri.indexOf("/forge-viz/");
            String fileName = uri.substring(idx + "/forge-viz/".length());
            return handleGetResource("forge-viz/" + fileName, "application/javascript");
        }
        if (uri.endsWith("/creatic.js")) {
            return handleGetResource("/creatic.js", "application/javascript");
        }
        if (uri.endsWith("/clean.js")) {
            return handleGetResource("clean.js", "application/javascript");
        }
        if (uri.endsWith("/evo-style.css")) {
            String css = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().getEvoStyleCss();
            return newFixedLengthResponse(Response.Status.OK, "text/css", css);
        }
        if (uri.endsWith("/creatic.css")) {
            return handleGetResource("/creatic.css", "text/css");
        }
        if (uri.endsWith("/shared.css")) {
            return handleGetResource("/shared.css", "text/css");
        }
        if (uri.endsWith("/architecture.css")) {
            return handleGetResource("/architecture.css", "text/css");
        }
        if (uri.endsWith("/genome.js")) {
            return handleGetResource("/genome.js", "application/javascript");
        }
        if (uri.endsWith("/genome.css")) {
            return handleGetResource("/genome.css", "text/css");
        }

        // 3. Environment-Aware Authorization Check
        try {
            if (!isAuthorized(session)) {
                // For API calls, return 401.
                if (uri.startsWith("/server/") || uri.startsWith("/task") || uri.startsWith("/forge/") || uri.startsWith("/develop") || uri.startsWith("/mutation") || uri.startsWith("/adaptation") || uri.startsWith("/api/")) {
                    return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "application/json",
                        new JSONObject().put("error", "Unauthorized").toString());
                }
            }
        } catch (Exception e) {
            System.err.println("Auth validation failure: " + e.getMessage());
            // If it's an HTML page request, return a 500 error page instead of redirecting to login
            if (Method.GET.equals(method) && (uri.endsWith(".html") || uri.startsWith("/experimental/") || "/develop".equals(uri) || "/mutation".equals(uri))) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, NanoHTTPD.MIME_HTML,
                    "<html><body style='font-family:Tahoma;background:#ECE9D8;padding:50px;'><h1>Security Subsystem Busy</h1><p>The authentication database is currently locked. Please refresh the page in a few seconds.</p></body></html>");
            }
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                new JSONObject().put("error", "Security subsystem busy").toString());
        }

        // 4. Authorized Static Resources (Dashboard)
        if ("/dashboard.html".equals(uri)) {
            return serveExternalResource(uri);
        }

        // 4.0 Help page (Family UX Standard v1.0) — controller bundle resource
        if (Method.GET.equals(method) && "/help.html".equals(uri)) {
            return handleGetResource("help.html", "text/html");
        }
        if (Method.GET.equals(method) && ("/adaptation.html".equals(uri) || "/experimental/adaptation.html".equals(uri))) {
            return handleGetResource("adaptation.html", "text/html");
        }
        if (uri.startsWith("/adaptation/")) {
            Response adaptationResponse = handleAdaptationRoute(uri, method, session);
            if (adaptationResponse != null) return adaptationResponse;
        }

        // 4.1 TEIP 1.0 API Endpoints
        if (uri.startsWith("/teip/v1")) {
            return teipApiController.handle(session);
        }

        trackHttpSession(session);

        try {
            if (Method.GET.equals(method) && ("/".equals(uri) || "/index.html".equals(uri))) {
                return handleGetIndex();
            } else if (Method.GET.equals(method) && ("/develop".equals(uri) || "/experimental/develop".equals(uri))) {
                updateSessionWorkflow(session, "DEVELOP");
                return handleGetDevelopPage();
            } else if (Method.GET.equals(method) && ("/mutation".equals(uri) || "/experimental/mutation".equals(uri))) {
                updateSessionWorkflow(session, "MUTATION");
                return handleGetMutationPage();
            } else if (Method.POST.equals(method) && ("/develop/task".equals(uri) || "/develop/tasks".equals(uri))) {
                return handleCreateDevelopTask(session);
            } else if (Method.POST.equals(method) && "/develop/upload".equals(uri)) {
                return handleUploadDevelopArchive(session);
            } else if (Method.POST.equals(method) && "/develop/plan".equals(uri)) {
                return handlePlanDevelopCompoundRequest(session);
            } else if (Method.GET.equals(method) && "/develop/tasks".equals(uri)) {
                return handleGetDevelopTasks();
            } else if (uri.startsWith("/develop/tasks/")) {
                return handleDevelopTaskSubRoute(uri.substring("/develop/tasks/".length()), method, session);
            } else if (Method.POST.equals(method) && "/mutation/session".equals(uri)) {
                return handleCreateMutationSession(session);
            } else if (Method.GET.equals(method) && "/mutation/sessions".equals(uri)) {
                return handleGetMutationSessions();
            } else if (Method.GET.equals(method) && uri.startsWith("/mutation/session/")) {
                String sid = uri.substring("/mutation/session/".length());
                return handleGetMutationSession(sid);
            } else if (Method.GET.equals(method) && "/mutation/diff".equals(uri)) {
                return handleGetMutationDiff(session);
            } else if (Method.POST.equals(method) && "/mutation/commit".equals(uri)) {
                return handleMutationCommit(session);
            } else if (Method.POST.equals(method) && "/mutation/push".equals(uri)) {
                return handleMutationPush(session);
            } else if (Method.POST.equals(method) && "/mutation/build".equals(uri)) {
                return handleMutationBuild(session);
            } else if (Method.POST.equals(method) && "/mutation/approve".equals(uri)) {
                return handleMutationApprove(session);
            } else if (Method.POST.equals(method) && "/mutation/cancel".equals(uri)) {
                return handleMutationCancel(session);
            } else if (Method.GET.equals(method) && "/experimental/chat".equals(uri)) {
                updateSessionWorkflow(session, "CHAT");
                return handleGetChat();
            } else if (Method.GET.equals(method) && ("/clean".equals(uri)
                    || "/clean.html".equals(uri) || "/experimental/clean".equals(uri))) {
                updateSessionWorkflow(session, "CLEAN");
                return handleGetCleanPage();
            } else if (uri.startsWith("/api/v1/clean") || uri.startsWith("/api/clean")) {
                return cleanApiController.handle(session);
            } else if (Method.GET.equals(method) && "/experimental/forge".equals(uri)) {
                updateSessionWorkflow(session, "FORGE");
                return handleGetForge();
            } else if (Method.GET.equals(method) && "/experimental/architecture".equals(uri)) {
                updateSessionWorkflow(session, "ARCHITECTURE");
                return handleGetArchitecture(session);
            } else if (Method.GET.equals(method) && ("/mcp".equals(uri) || "/mcp/".equals(uri) || "/mcp.html".equals(uri) || "/experimental/mcp".equals(uri))) {
                updateSessionWorkflow(session, "MCP");
                return handleGetMcpPage();
            } else if (uri.startsWith("/ui/")) {
                return demoDocumentController.handle(session);
            } else if (Method.GET.equals(method) && "/experimental/evolution/tree".equals(uri)) {
                return handleGetEvolutionTreePage();
            } else if (Method.GET.equals(method) && "/evolution/tree".equals(uri)) {
                return handleGetEvolutionTreeJson(session);
            } else if (Method.POST.equals(method) && ("/server/project/create".equals(uri) || "/project/create".equals(uri))) {
                return handleCreateProject(session);
            } else if (Method.GET.equals(method) && "/server/status".equals(uri)) {
                return handleGetServerStatus();
            } else if (Method.GET.equals(method) && "/server/osgi".equals(uri)) {
                return handleGetOsgiStatus();
            } else if (Method.GET.equals(method) && "/server/system/state".equals(uri)) {
                return handleGetSystemState();
            } else if (Method.POST.equals(method) && "/server/session/ui".equals(uri)) {
                return handleRegisterUiSession(session);
            } else if (Method.GET.equals(method) && "/server/operations".equals(uri)) {
                return handleGetOperations(session);
            } else if (Method.GET.equals(method) && uri.startsWith("/server/operations/")) {
                String opId = uri.substring("/server/operations/".length());
                return handleGetOperation(opId);
            } else if (Method.POST.equals(method) && uri.startsWith("/server/operations/") && uri.endsWith("/cancel")) {
                String opId = uri.substring("/server/operations/".length(), uri.length() - "/cancel".length());
                return handleCancelOperation(opId, session);
            } else if (Method.GET.equals(method) && uri.startsWith("/server/conversation/")) {
                String sessionIdParam = uri.substring("/server/conversation/".length());
                return handleGetConversation(sessionIdParam);
            } else if (Method.GET.equals(method) && "/server/orchestrator/settings".equals(uri)) {
                return handleGetSettings();
            } else if (Method.POST.equals(method) && "/server/orchestrator/settings".equals(uri)) {
                return handleUpdateSettings(session);
            } else if (Method.POST.equals(method) && "/task".equals(uri)) {
                return handleCreateTask(session);
            } else if (Method.GET.equals(method) && uri.startsWith("/task/")) {
                String taskId = uri.substring(6);
                if (taskId.contains("/")) {
                    String[] parts = taskId.split("/");
                    if (parts.length == 2 && "approve".equals(parts[1])) {
                        return handleApproveTask(parts[0], session);
                    } else if (parts.length == 2 && "input".equals(parts[1])) {
                        return handleInputTask(parts[0], session);
                    }
                }
                return handleGetTask(taskId);
            } else if (Method.POST.equals(method) && uri.startsWith("/conversation/")) {
                String convId = uri.substring("/conversation/".length());
                if (convId.endsWith("/approve")) {
                    return handleApproveConversation(convId.substring(0, convId.length() - 8), session);
                } else if (convId.endsWith("/input")) {
                    return handleInputConversation(convId.substring(0, convId.length() - 6), session);
                } else if (convId.endsWith("/feedback")) {
                    return handleFeedbackConversation(convId.substring(0, convId.length() - 9), session);
                }
            } else if (Method.GET.equals(method) && "/workspace/files".equals(uri)) {
                return handleListFiles(session);
            } else if (Method.POST.equals(method) && "/workspace/applyPatch".equals(uri)) {
                return handleApplyPatch(session);
            } else if (Method.GET.equals(method) && "/git/branches".equals(uri)) {
                return handleGetGitBranches(session);
            } else if (Method.GET.equals(method) && "/forge/sessions".equals(uri)) {
                return handleGetForgeSessions();
            } else if (Method.POST.equals(method) && "/forge/session".equals(uri)) {
                return handleCreateForgeSession(session);
            } else if (Method.GET.equals(method) && "/api/contextual/actions".equals(uri)) {
                return handleContextualActions(session);
            } else if (Method.POST.equals(method) && "/api/contextual/execute".equals(uri)) {
                return handleContextualExecute(session);
            } else if (Method.GET.equals(method) && "/api/harnesses".equals(uri)) {
                return handleGetHarnesses();
            } else if (Method.POST.equals(method) && "/api/harnesses/select".equals(uri)) {
                return handleHarnessSelect(session);
            } else if (Method.POST.equals(method) && "/api/harnesses/test".equals(uri)) {
                return handleHarnessTest(session);
            } else if (Method.POST.equals(method) && "/api/harnesses/enable".equals(uri)) {
                return handleHarnessEnable(session);
            } else if (Method.POST.equals(method) && "/forge/llm/test".equals(uri)) {
                return handleTestLlmModel(session);
            } else if (Method.POST.equals(method) && uri.startsWith("/forge/session/") && uri.endsWith("/generate-architecture")) {
                String id = uri.substring("/forge/session/".length(), uri.length() - "/generate-architecture".length());
                return handleGenerateArchitecture(id, session);
            } else if (Method.POST.equals(method) && ("/forge/finish".equals(uri) || "/server/forge/finish".equals(uri))) {
                return handleForgeFinish(session, null);
            } else if (Method.POST.equals(method) && "/forge/save-all".equals(uri)) {
                return handleForgeSaveAll();
            } else if (uri.startsWith("/forge/session/")) {
                String idPart = uri.substring("/forge/session/".length());
                String[] parts = idPart.split("/");
                String id = parts[0];

                if (parts.length > 1) {
                    String subAction = idPart.substring(id.length());
                    if (Method.GET.equals(method)) {
                        if (subAction.equals("/model")) return handleGetForgeModel(id);
                        if (subAction.equals("/structure")) return handleGetForgeStructure(id);
                        if (subAction.equals("/dataset/stats")) return handleGetDatasetStats(id);
                        if (subAction.startsWith("/dataset/sample/")) return handleGetDatasetSample(id, Integer.parseInt(parts[3]));
                        if (subAction.equals("/training/metrics")) return handleGetTrainingMetrics(id);
                        if (subAction.equals("/training/events")) return handleGetTrainingEvents(id);
                        if (subAction.startsWith("/snapshots/compare/active/")) return handleCompareSnapshots(id, parts[4]);
                        if (subAction.equals("/snapshots")) return handleGetForgeSnapshots(id);
                        if (subAction.equals("/forging/stats")) return handleGetForgingStats(id);
                        if (subAction.equals("/events")) return handleGetForgeEvents(id);
                        if (subAction.equals("/datasources")) return handleGetDatasources(id);
                    } else if (Method.POST.equals(method)) {
                        if (subAction.equals("/model")) return handleUpdateForgeModel(id, session);
                        if (subAction.equals("/clone")) return handleCloneForgeSession(id, session);
                        if (subAction.startsWith("/uistate/")) return handleUpdateUiState(id, parts[2], session);
                        if (subAction.equals("/forging/start")) return handleStartForging(id);
                        if (subAction.equals("/forging/finish") || subAction.equals("/finish")) return handleForgeFinish(session, id);
                        if (subAction.equals("/forging/pause") || subAction.equals("/pause")) return handleForgePause(id);
                        if (subAction.equals("/forging/resume") || subAction.equals("/resume")) return handleForgeResume(id);
                        if (subAction.equals("/forging/abort") || subAction.equals("/abort")) return handleForgeAbort(id);
                        if (subAction.equals("/demo")) return handleRunForgeDemo(id);
                        if (subAction.equals("/generate-architecture")) return handleGenerateArchitecture(id, session);
                        if (subAction.equals("/open-folder")) return handleOpenFolder(id);
                        if (subAction.equals("/datasources")) return handleUpdateDatasources(id, session);
                    }
                } else {
                    if (Method.GET.equals(method)) return handleGetForgeSession(id);
                    if (Method.DELETE.equals(method)) return handleDeleteForgeSession(id);
                }
            } else if (Method.POST.equals(method) && "/creatic/analyze".equals(uri)) {
                return handleCreaticAnalyze(session);
            } else if (Method.POST.equals(method) && uri.startsWith("/forge/dataset/generate")) {
                return handleGenerateSyntheticDataset(session);
            } else if (Method.POST.equals(method) && "/forge/dataset/hf/preview".equals(uri)) {
                return handleDatasetHfPreview(session);
            } else if (Method.POST.equals(method) && "/forge/dataset/prepare".equals(uri)) {
                return handleDatasetPrepare(session);
            } else if (Method.GET.equals(method) && "/forge/dataset/artifacts".equals(uri)) {
                return handleGetDatasetArtifacts();
            } else if (Method.GET.equals(method) && uri.startsWith("/forge/dataset/report")) {
                return handleGetDatasetReport(session);
            } else if (isKnownDatasetRoute(uri)) {
                // A registered /forge/dataset/* route was reached with an unsupported
                // HTTP method. Report 405 Method Not Allowed instead of falling through
                // to 404 so clients can distinguish "wrong method" from "unknown route".
                Response r = newFixedLengthResponse(Response.Status.METHOD_NOT_ALLOWED, "application/json",
                    new JSONObject().put("error", "Method Not Allowed").put("path", uri).toString());
                r.addHeader("Allow", allowedMethodsForDatasetRoute(uri));
                return r;
            }
        } catch (Exception e) {
            System.err.println("[EvolutionServer] Error serving endpoint [" + method + " " + uri + "]: " + e.getMessage());
            System.out.println("[EvolutionServer] Error serving endpoint [" + method + " " + uri + "]: " + e.getMessage());
            e.printStackTrace(System.err);
            e.printStackTrace(System.out);

            java.io.StringWriter sw = new java.io.StringWriter();
            e.printStackTrace(new java.io.PrintWriter(sw));

            JSONObject errJson = new JSONObject();
            errJson.put("error", e.getMessage());
            errJson.put("stackTrace", sw.toString());
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", errJson.toString());
        }

        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found");
    }

    /**
     * True when {@code uri} is one of the registered dataset routes. Used to emit a
     * precise 405 (rather than 404) when such a route is hit with the wrong method.
     */
    private static boolean isKnownDatasetRoute(String uri) {
        return "/forge/dataset/hf/preview".equals(uri)
                || "/forge/dataset/prepare".equals(uri)
                || "/forge/dataset/artifacts".equals(uri)
                || uri.startsWith("/forge/dataset/generate")
                || uri.startsWith("/forge/dataset/report");
    }

    /**
     * Returns the {@code Allow} header value for a known dataset route.
     */
    private static String allowedMethodsForDatasetRoute(String uri) {
        if ("/forge/dataset/artifacts".equals(uri) || uri.startsWith("/forge/dataset/report")) {
            return "GET";
        }
        return "POST";
    }

    private Response handleCreateTask(IHTTPSession session) throws IOException, ResponseException {
        try {
            Map<String, String> files = new HashMap<>();
            session.parseBody(files);
            String postData = files.get("postData");
            if (postData == null || postData.trim().isEmpty()) {
                postData = session.getQueryParameterString();
            }
            if (postData == null || postData.trim().isEmpty()) {
                postData = "{}";
            }
            JSONObject json = new JSONObject(postData);

            TaskRequest request = new TaskRequest();
            request.setPrompt(json.optString("prompt", "hi"));

            String sid = json.optString("sessionId", null);
            if (sid != null && !sid.isEmpty()) {
                request.getContext().put("sessionId", sid);
                eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession mutSession =
                    eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getSession(sid);
                if (mutSession != null) {
                    request.setProjectRoot(mutSession.getWorkspaceDir());
                } else {
                    request.setProjectRoot(new File(json.optString("projectRoot", defaultProjectRootPath())));
                }
            } else {
                request.setProjectRoot(new File(json.optString("projectRoot", defaultProjectRootPath())));
            }

            if (json.has("model")) {
                request.getContext().put("model", json.getString("model"));
            }
            if (json.has("branch")) {
                request.getContext().put("branch", json.getString("branch"));
            }

            System.out.println("[EvolutionServer] [CREATE_TASK] Prompt=" + request.getPrompt() + ", SessionId=" + sid);

            final String effectiveSessionId = (sid != null && !sid.isEmpty()) ? sid : "session-" + UUID.randomUUID().toString();
            request.getContext().put("sessionId", effectiveSessionId);

            String ownerPrincipal = "ANONYMOUS";
            String authSessionId = getSessionIdFromRequest(session);
            if (authSessionId != null) {
                try {
                    java.util.Optional<eu.kalafatic.evolution.servers.model.User> userOpt = authService.validateSession(authSessionId);
                    if (userOpt.isPresent()) {
                        ownerPrincipal = userOpt.get().getUsername();
                    }
                } catch (Exception ignored) {}
            }

            String opId = "op-task-" + UUID.randomUUID().toString().substring(0, 8);
            ServerOperation op = new ServerOperation(opId, effectiveSessionId, ownerPrincipal, "INFERENCE_TASK");
            op.transitionTo(ServerOperationState.QUEUED, "Queued inference task");

            SessionContainer sessionContainer = SessionManager.getInstance().getOrCreateSession(effectiveSessionId);
            sessionContainer.registerOperation(op);

            // Execute non-blocking on session executor service
            java.util.concurrent.Future<?> future = sessionContainer.getExecutorService().submit(() -> {
                try {
                    op.setWorkerThread(Thread.currentThread());
                    op.transitionTo(ServerOperationState.RUNNING, "Executing inference task: " + request.getPrompt());
                    op.setProgress(0.1, "Submitting task to orchestrator");

                    OrchestratorServiceImpl.getInstance().submit(effectiveSessionId, request);
                    op.setProgress(0.5, "Task submitted and running");

                    // Track completion through TaskContext if present
                    TaskContext taskCtx = (sessionContainer instanceof SessionContext) ?
                        ((SessionContext) sessionContainer).getTaskContext() : null;
                    if (taskCtx != null) {
                        taskCtx.addLogListener(log -> {
                            op.setProgress(Math.min(0.9, op.getProgress() + 0.05), log);
                        });
                    }

                    Map<String, Object> payload = new HashMap<>();
                    payload.put("sessionId", effectiveSessionId);
                    payload.put("prompt", request.getPrompt());
                    op.complete("Inference task successfully submitted", payload);
                } catch (Throwable t) {
                    op.fail("Task execution failed: " + t.getMessage(), t);
                }
            });
            op.setExecutionFuture(future);

            JSONObject jsonRes = new JSONObject();
            jsonRes.put("status", "SUCCESS");
            jsonRes.put("operationId", opId);
            jsonRes.put("state", op.getState().name());
            jsonRes.put("summary", "Inference task submitted asynchronously");
            jsonRes.put("sessionId", effectiveSessionId);
            jsonRes.put("prompt", request.getPrompt());
            return newFixedLengthResponse(Response.Status.OK, "application/json", jsonRes.toString());
        } catch (Exception e) {
            System.err.println("[EvolutionServer] [CREATE_TASK_ERROR] " + e.getMessage());
            System.out.println("[EvolutionServer] [CREATE_TASK_ERROR] " + e.getMessage());
            e.printStackTrace(System.err);
            e.printStackTrace(System.out);

            java.io.StringWriter sw = new java.io.StringWriter();
            e.printStackTrace(new java.io.PrintWriter(sw));

            JSONObject errJson = new JSONObject();
            errJson.put("status", "ERROR");
            errJson.put("error", e.getMessage());
            errJson.put("stackTrace", sw.toString());
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", errJson.toString());
        }
    }

    private Response handleGetTask(String id) {
        // Legacy support
        TaskResult result = OrchestratorServiceImpl.getInstance().getTaskResult(id);
        if (result == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json",
                new JSONObject().put("error", "Task not found").toString());
        }

        JSONObject json = new JSONObject();
        json.put("id", result.getId());
        json.put("status", result.getStatus().toString());
        json.put("response", result.getResponse());
        json.put("logs", new JSONArray(result.getLogs()));
        json.put("fileChanges", new JSONArray(result.getFileChanges()));
        if (result.getError() != null) json.put("error", result.getError());
        if (result.getWaitingMessage() != null) json.put("waitingMessage", result.getWaitingMessage());

        return newFixedLengthResponse(Response.Status.OK, "application/json", json.toString());
    }

    private Response handleApproveTask(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData != null ? postData : "{\"approved\": true}");

        OrchestratorServiceImpl.getInstance().provideApproval(id, json.optBoolean("approved", true));
        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").toString());
    }

    private Response handleInputTask(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData);

        OrchestratorServiceImpl.getInstance().provideInput(id, json.getString("input"));
        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").toString());
    }

    private Response handleListFiles(IHTTPSession session) {
        String rootParam = session.getParms().get("root");
        File root = new File(rootParam != null ? rootParam : System.getProperty("user.dir"));

        // Security check
        if (!isPathSafe(root)) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, "application/json",
                new JSONObject().put("error", "Access denied: Root directory is outside allowed scope.").toString());
        }

        JSONArray array = new JSONArray();
        listFiles(root, root, array);

        return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString());
    }

    private void listFiles(File root, File current, JSONArray array) {
        File[] files = current.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.getName().startsWith(".")) continue;
                String relativePath = root.toURI().relativize(f.toURI()).getPath();
                array.put(new JSONObject()
                    .put("name", f.getName())
                    .put("path", relativePath)
                    .put("isDirectory", f.isDirectory()));
                if (f.isDirectory()) {
                    listFiles(root, f, array);
                }
            }
        }
    }

    private Response handleApplyPatch(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData);

        String path = json.getString("path");
        String content = json.getString("content");
        File root = new File(json.optString("projectRoot", defaultProjectRootPath()));

        if (!isPathSafe(root)) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, "application/json",
                new JSONObject().put("error", "Access denied: Project root is outside allowed scope.").toString());
        }

        File target = new File(root, path);
        if (!isChildOf(target, root)) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, "application/json",
                new JSONObject().put("error", "Access denied: Path is outside project root.").toString());
        }

        Files.writeString(target.toPath(), content);

        return newFixedLengthResponse(Response.Status.OK, "application/json",
            new JSONObject().put("status", "success").toString());
    }

    private Response handleOpenFolder(String sessionId) {
        try {
            File targetDir = null;
            File distDir = new File("dist");
            if (distDir.exists() && distDir.isDirectory()) {
                File[] matchingDirs = distDir.listFiles((dir, name) -> name.startsWith("forging-" + sessionId + "-"));
                if (matchingDirs != null && matchingDirs.length > 0) {
                    File latestDir = matchingDirs[0];
                    for (File d : matchingDirs) {
                        if (d.lastModified() > latestDir.lastModified()) {
                            latestDir = d;
                        }
                    }
                    targetDir = latestDir;
                }
            }
            if (targetDir == null) {
                targetDir = new File("dist/evo-" + sessionId);
            }
            if (!targetDir.exists()) {
                targetDir = new File("dist");
            }

            if (targetDir.exists() && java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().open(targetDir);
                return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"ok\"}");
            }
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{\"error\": \"Folder not found or Desktop not supported\"}");
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", "{\"error\": \"" + e.getMessage() + "\"}");
        }
    }

    private boolean isPathSafe(File file) {
        try {
            String path = file.getCanonicalPath();
            String userDir = new File(System.getProperty("user.dir")).getCanonicalPath();
            String tmpDir = new File(System.getProperty("java.io.tmpdir")).getCanonicalPath();

            return path.startsWith(userDir) || path.startsWith(tmpDir);
        } catch (IOException e) {
            return false;
        }
    }

    private boolean isChildOf(File child, File parent) {
        try {
            String childPath = child.getCanonicalPath();
            String parentPath = parent.getCanonicalPath();
            return childPath.startsWith(parentPath);
        } catch (IOException e) {
            return false;
        }
    }

    private Response handleCreateProject(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        try {
            session.parseBody(files);
        } catch (Exception ignored) {}

        String postData = files.get("postData");
        if (postData == null || postData.trim().isEmpty()) {
            postData = session.getQueryParameterString();
        }

        JSONObject json = new JSONObject();
        if (postData != null && !postData.trim().isEmpty()) {
            try {
                json = new JSONObject(postData);
            } catch (Exception e) {
                // Not a direct JSON string, check query / body params
            }
        }

        String name = json.optString("name", null);
        if (name == null || name.isEmpty()) {
            name = json.optString("projectName", null);
        }
        if (name == null || name.isEmpty()) {
            Map<String, String> parms = session.getParms();
            if (parms != null) {
                name = parms.get("name");
                if (name == null || name.isEmpty()) {
                    name = parms.get("projectName");
                }
            }
        }
        if (name == null || name.trim().isEmpty()) {
            name = "SelfDevProject";
        }

        try {
            eu.kalafatic.evolution.model.orchestration.EvoProject project = ProjectModelManager.getInstance().createProject(name);
            Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
            if (orch != null) {
                if (!project.getOrchestrations().contains(orch)) {
                    project.getOrchestrations().add(orch);
                }
                if (orch.eResource() != null) {
                    ProjectModelManager.getInstance().saveResource(orch.eResource());
                }
            }

            // Establish required session context for inference
            try {
                eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().createSession(null, "main", name);
            } catch (Exception ignored) {
                eu.kalafatic.evolution.controller.orchestration.SessionManager.getInstance().getOrCreateSession(name);
            }

            JSONObject res = new JSONObject();
            res.put("status", "OK");
            res.put("project", name);
            res.put("projectName", project != null && project.getName() != null ? project.getName() : name);
            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    new JSONObject().put("status", "ERROR").put("error", e.getMessage()).toString());
        }
    }

    private Response handleGetConversation(String sessionId) {
        List<ChatMessage> history = ConversationOutputController.getInstance().getSessionHistory(sessionId);
        JSONArray array = new JSONArray();
        for (ChatMessage msg : history) {
            array.put(new JSONObject()
                .put("sender", msg.getSender())
                .put("text", msg.getText())
                .put("agentType", msg.getAgentType())
                .put("timestamp", msg.getTimestamp())
                .put("priority", msg.getPriority())
                .put("sequenceNumber", msg.getSequenceNumber())
                .put("turnId", msg.getTurnId())
                .put("isTerminal", msg.isIsTerminal()));
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString());
    }

    private Response handleGetForgingStats(String sessionId) {
        eu.kalafatic.evolution.forge.controller.service.SelfEvoForgingService.ForgingStats stats = selfEvoService.getStats(sessionId);

        // Auto-refresh Ollama models when status transitions to COMPLETE
        if ("COMPLETE".equals(stats.status())) {
            if (completedForgingRefreshes.add(sessionId)) {
                try {
                    String ollamaUrl = "http://localhost:11434";
                    Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
                    if (orch != null && orch.getOllama() != null) {
                        ollamaUrl = orch.getOllama().getUrl();
                    }
                    OllamaManager.getInstance().getService(ollamaUrl).refreshModels();
                } catch (Exception e) {
                    // Ignore any refresh errors during stats polling
                }
            }
        } else {
            completedForgingRefreshes.remove(sessionId);
        }

        JSONObject json = new JSONObject()
            .put("status", stats.status())
            .put("progress", stats.progress())
            .put("filesScanned", stats.filesScanned())
            .put("totalFiles", stats.totalFiles())
            .put("instructionsGenerated", stats.instructionsGenerated())
            .put("currentLoss", stats.currentLoss())
            .put("currentEpoch", stats.currentEpoch())
            .put("outputFolder", stats.outputFolder());
        return newFixedLengthResponse(Response.Status.OK, "application/json", json.toString());
    }

    private Response handleTestLlmModel(IHTTPSession session) {
        String modelName = session.getParms().get("model");
        if (modelName == null || modelName.isEmpty()) modelName = "evo";

        JSONObject report = new JSONObject();
        String ollamaUrl = "http://localhost:11434";
        Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
        if (orch != null && orch.getOllama() != null) {
            ollamaUrl = orch.getOllama().getUrl();
        }

        OllamaService service = OllamaManager.getInstance().getService(ollamaUrl);
        boolean online = service.ping();
        report.put("ollama_online", online);
        report.put("version", online ? service.getVersion() : "N/A");

        if (!online) {
            report.put("status", "ERROR");
            report.put("error", "Ollama server is offline.");
            return newFixedLengthResponse(Response.Status.OK, "application/json", report.toString());
        }

        List<OllamaModel> models = service.loadModels();
        boolean found = false;
        for (OllamaModel m : models) {
            if (m.getName().equalsIgnoreCase(modelName) || m.getName().startsWith(modelName + ":")) {
                found = true;
                break;
            }
        }
        report.put("model_found", found);

        if (!found) {
            report.put("status", "ERROR");
            report.put("error", "Model '" + modelName + "' is not registered in Ollama.");
            return newFixedLengthResponse(Response.Status.OK, "application/json", report.toString());
        }

        // Test generation and measure latency
        long start = System.currentTimeMillis();
        try {
            service.setModel(modelName);
            String response = service.generate("Reply with exactly: OK");
            long latency = System.currentTimeMillis() - start;
            report.put("test_prompt_response", response.trim());
            report.put("latency_ms", latency);
            report.put("status", "SUCCESS");
        } catch (Exception e) {
            report.put("status", "ERROR");
            report.put("error", "Generation failed: " + e.getMessage());
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", report.toString());
    }

    private Response handleStartForging(String sessionId) {
        try {
            eu.kalafatic.evolution.model.orchestration.ForgeSession s = ForgeSessionManager.getInstance().findSession(sessionId);
            List<String> dataSources = new ArrayList<>();
            if (s != null) {
                String datasetBindings = s.getModelState().getDatasetBindings();
                if (datasetBindings != null && !datasetBindings.trim().isEmpty() && !datasetBindings.equals("[]")) {
                    try {
                        JSONArray arr = new JSONArray(datasetBindings);
                        for (int i = 0; i < arr.length(); i++) {
                            dataSources.add(arr.getString(i));
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                }
            }
            if (dataSources.isEmpty()) {
                // The settings UI stores dataset sources both as EMF dataset
                // bindings and as uiState "datasets". When the EMF binding is
                // empty (fresh REST-created sessions), fall back to the uiState
                // datasets so the REST/headless flow honors the configured
                // sources instead of silently training on the whole codebase.
                JSONObject uiState = ForgeSessionManager.getInstance().getUiState(sessionId);
                Object dsObj = uiState != null ? uiState.opt("datasets") : null;
                if (dsObj instanceof JSONArray) {
                    JSONArray arr = (JSONArray) dsObj;
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject dsItem = arr.optJSONObject(i);
                        if (dsItem != null && dsItem.optBoolean("checked", true)) {
                            String pStr = dsItem.optString("path", "").trim();
                            if (!pStr.isEmpty()) {
                                dataSources.add(pStr);
                            }
                        }
                    }
                }
            }
            if (dataSources.isEmpty()) {
                String codebase = ProjectModelManager.getCodebasePath();
                if (codebase != null) {
                    dataSources.add(codebase);
                } else {
                    dataSources.add(java.nio.file.Paths.get(System.getProperty("user.home"), "git", "evolution").toString());
                }
            }

            SessionContainer sessionCont = SessionManager.getInstance().getOrCreateSession(sessionId);
            final eu.kalafatic.evolution.controller.workflow.RuntimeEventBus bus = sessionCont.getEventBus();
            if (bus != null) {
                bus.publish(new eu.kalafatic.evolution.controller.workflow.RuntimeEvent(
                    eu.kalafatic.evolution.controller.workflow.RuntimeEventType.MODE_CHANGED,
                    sessionId, "EvolutionServer", "FORGE"
                ));
            }

            JSONObject uiState = ForgeSessionManager.getInstance().getUiState(sessionId);
            selfEvoService.startForging(sessionId, resolveForgeProjectPath(), dataSources,
                    uiState != null ? uiState.toString() : null);

            if (bus != null) {
                new Thread(() -> {
                    String lastStatus = "";
                    while (true) {
                        try {
                            Thread.sleep(300);
                            eu.kalafatic.evolution.forge.controller.service.SelfEvoForgingService.ForgingStats stats = selfEvoService.getStats(sessionId);
                            String status = stats.status();
                            if (status == null) status = "IDLE";

                            if (!status.equals(lastStatus)) {
                                lastStatus = status;
                                eu.kalafatic.evolution.controller.workflow.RuntimeEventType type = switch (status) {
                                    case "STARTING" -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.FLOW_STARTED;
                                    case "SCANNING" -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.FORGE_SESSION_CREATED;
                                    case "ENHANCING" -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.FORGE_MODEL_CHANGED;
                                    case "TRAINING" -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.FORGE_TRAINING_STARTED;
                                    case "EXPORTING" -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.EXPORT_READY;
                                    case "EXPORT_GGUF" -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.DEPLOYMENT_STARTED;
                                    case "COMPLETE" -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.FLOW_COMPLETED;
                                    case "ERROR" -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.TASK_FAILED;
                                    default -> eu.kalafatic.evolution.controller.workflow.RuntimeEventType.VIEW_UPDATED;
                                };

                                eu.kalafatic.evolution.controller.workflow.RuntimeEvent ev = new eu.kalafatic.evolution.controller.workflow.RuntimeEvent(type, sessionId, "ForgeService", status)
                                    .withMetadata("status", status)
                                    .withMetadata("progress", stats.progress())
                                    .withMetadata("filesScanned", stats.filesScanned())
                                    .withMetadata("totalFiles", stats.totalFiles())
                                    .withMetadata("instructionsGenerated", stats.instructionsGenerated())
                                    .withMetadata("currentLoss", stats.currentLoss())
                                    .withMetadata("currentEpoch", stats.currentEpoch())
                                    .withMetadata("outputFolder", stats.outputFolder());

                                bus.publish(ev);
                            } else if ("TRAINING".equals(status) || "SCANNING".equals(status) || "ENHANCING".equals(status) || "EXPORTING".equals(status) || "EXPORT_GGUF".equals(status)) {
                                eu.kalafatic.evolution.controller.workflow.RuntimeEvent ev = new eu.kalafatic.evolution.controller.workflow.RuntimeEvent(eu.kalafatic.evolution.controller.workflow.RuntimeEventType.EVOLUTION_PROGRESS, sessionId, "ForgeService", status)
                                    .withMetadata("status", status)
                                    .withMetadata("progress", stats.progress())
                                    .withMetadata("filesScanned", stats.filesScanned())
                                    .withMetadata("totalFiles", stats.totalFiles())
                                    .withMetadata("instructionsGenerated", stats.instructionsGenerated())
                                    .withMetadata("currentLoss", stats.currentLoss())
                                    .withMetadata("currentEpoch", stats.currentEpoch())
                                    .withMetadata("outputFolder", stats.outputFolder());

                                bus.publish(ev);
                            }

                            if ("COMPLETE".equals(status) || "ERROR".equals(status) || "IDLE".equals(status)) {
                                break;
                            }
                        } catch (Exception ex) {
                            ex.printStackTrace();
                            break;
                        }
                    }
                }, "ForgeStatsPoller-" + sessionId).start();
            }

            return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"started\"}");
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleGetTeipPage() {
        try (InputStream is = getClass().getResourceAsStream("teip.html")) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "teip.html not found");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                content = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().injectEvoStyle(content);
                return newFixedLengthResponse(Response.Status.OK, "text/html", content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleGetAdminPage() {
        try (InputStream is = getClass().getResourceAsStream("admin.html")) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "admin.html not found");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                content = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().injectEvoStyle(content);
                return newFixedLengthResponse(Response.Status.OK, "text/html", content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleGetDevelopPage() {
        InputStream is = getClass().getResourceAsStream("develop.html");
        if (is == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "develop.html not found");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String content = reader.lines().collect(Collectors.joining("\n"));
            content = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().injectEvoStyle(content);
            return newFixedLengthResponse(Response.Status.OK, "text/html", content);
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleGetMutationPage() {
        InputStream is = getClass().getResourceAsStream("mutation.html");
        if (is == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "mutation.html not found");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String content = reader.lines().collect(Collectors.joining("\n"));
            content = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().injectEvoStyle(content);
            return newFixedLengthResponse(Response.Status.OK, "text/html", content);
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleUploadDevelopArchive(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String title = json.optString("title", "Uploaded Project Task");
        String description = json.optString("description", title);
        String base64Archive = json.optString("archiveBase64", "");

        byte[] archiveBytes = null;
        if (!base64Archive.isEmpty()) {
            try {
                archiveBytes = java.util.Base64.getDecoder().decode(base64Archive);
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                        new JSONObject().put("error", "Invalid base64 archive payload").toString());
            }
        }

        eu.kalafatic.evolution.controller.orchestration.develop.DevelopPermissions perms =
            new eu.kalafatic.evolution.controller.orchestration.develop.DevelopPermissions(true, true, true, false);

        try {
            eu.kalafatic.evolution.controller.orchestration.develop.DevelopTask task =
                eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance()
                    .createTask(title, description, "", "main", perms);

            eu.kalafatic.evolution.controller.orchestration.develop.DevelopSession devSession =
                eu.kalafatic.evolution.controller.orchestration.develop.DevelopSessionManager.getInstance()
                    .createSessionFromArchive(task, archiveBytes, json.optString("model", null));

            eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance()
                .registerSessionForTask(task.getId(), devSession);

            JSONObject res = new JSONObject();
            res.put("id", task.getId());
            res.put("title", task.getTitle());
            res.put("status", task.getStatus().name());
            res.put("sessionId", devSession.getSessionId());
            res.put("workspaceDir", devSession.getWorkspaceDir().getAbsolutePath());

            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleCreateDevelopTask(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String title = json.optString("title", "Autonomous Development Task");
        String description = json.optString("description", title);
        String repository = json.optString("repository", json.optString("repoUrl", ""));
        String branch = json.optString("branch", "main");

        JSONObject permJson = json.optJSONObject("permissions");
        eu.kalafatic.evolution.controller.orchestration.develop.DevelopPermissions perms =
            new eu.kalafatic.evolution.controller.orchestration.develop.DevelopPermissions();
        if (permJson != null) {
            perms.setRead(permJson.optBoolean("read", true));
            perms.setWrite(permJson.optBoolean("write", true));
            perms.setExecute(permJson.optBoolean("execute", true));
            perms.setPush(permJson.optBoolean("push", false));
        }

        try {
            eu.kalafatic.evolution.controller.orchestration.develop.DevelopTask task =
                eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance()
                    .createTask(title, description, repository, branch, perms);

            eu.kalafatic.evolution.controller.orchestration.develop.DevelopSession devSession =
                eu.kalafatic.evolution.controller.orchestration.develop.DevelopSessionManager.getInstance()
                    .createSession(task, json.optString("model", null));

            eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance()
                .registerSessionForTask(task.getId(), devSession);

            JSONObject res = new JSONObject();
            res.put("id", task.getId());
            res.put("title", task.getTitle());
            res.put("status", task.getStatus().name());
            res.put("sessionId", devSession.getSessionId());
            res.put("workspaceDir", devSession.getWorkspaceDir().getAbsolutePath());

            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handlePlanDevelopCompoundRequest(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String instruction = json.optString("instruction", "");
        String repository = json.optString("repository", "");
        String branch = json.optString("branch", "main");
        String userContext = json.optString("user", "default");
        boolean autoMaterialize = json.optBoolean("autoMaterialize", false);

        eu.kalafatic.evolution.controller.orchestration.develop.agent.DevelopTaskPlanner planner =
                new eu.kalafatic.evolution.controller.orchestration.develop.agent.DevelopTaskPlanner();
        eu.kalafatic.evolution.controller.orchestration.develop.agent.DevelopTaskPlanner.ExecutionPlanProposal proposal =
                planner.planCompoundRequest(instruction, repository, branch);

        JSONObject res = proposal.toJson();
        if (autoMaterialize) {
            List<eu.kalafatic.evolution.controller.orchestration.develop.DevelopTask> created =
                    planner.materializePlan(proposal, repository, branch, userContext);
            JSONArray arr = new JSONArray();
            for (eu.kalafatic.evolution.controller.orchestration.develop.DevelopTask t : created) {
                arr.put(t.getId());
            }
            res.put("materializedTaskIds", arr);
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
    }

    private Response handleGetDevelopTasks() {
        Collection<eu.kalafatic.evolution.controller.orchestration.develop.DevelopTask> tasks =
            eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance().getAllTasks();

        JSONArray arr = new JSONArray();
        for (eu.kalafatic.evolution.controller.orchestration.develop.DevelopTask t : tasks) {
            JSONObject obj = new JSONObject();
            obj.put("id", t.getId());
            obj.put("title", t.getTitle());
            obj.put("status", t.getStatus().name());
            obj.put("repository", t.getRepository());
            obj.put("branch", t.getBranch());
            obj.put("createdAt", t.getCreatedAt());
            obj.put("sessionId", t.getSessionId());
            arr.put(obj);
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", arr.toString());
    }

    private Response handleDevelopTaskSubRoute(String subPath, Method method, IHTTPSession session) throws IOException, ResponseException {
        String[] parts = subPath.split("/");
        String taskId = parts[0];
        String action = (parts.length > 1) ? parts[1] : "";

        eu.kalafatic.evolution.controller.orchestration.develop.DevelopTask task =
            eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance().getTask(taskId);
        eu.kalafatic.evolution.controller.orchestration.develop.DevelopSession devSession =
            eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance().getSessionForTask(taskId);

        if (task == null && devSession == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", new JSONObject().put("error", "Task not found").toString());
        }

        if (action.isEmpty() || "status".equals(action)) {
            JSONObject res = new JSONObject();
            res.put("id", task.getId());
            res.put("status", task.getStatus().name());
            res.put("title", task.getTitle());
            res.put("repository", task.getRepository());
            res.put("branch", task.getBranch());
            res.put("deliveryStage", task.getDeliveryStage() != null ? task.getDeliveryStage().name() : "CREATED");
            if (task.getResult() != null) {
                res.put("pullRequestUrl", task.getResult().getPullRequestUrl());
                res.put("commitResult", task.getResult().getCommitResult());
                if (task.getResult().getBuildMetrics() != null) {
                    res.put("buildStatus", task.getResult().getBuildMetrics().getStatus().name());
                    res.put("buildDurationMs", task.getResult().getBuildMetrics().getDurationMs());
                }
                if (task.getResult().getTestMetrics() != null) {
                    res.put("testStatus", task.getResult().getTestMetrics().getStatus().name());
                    res.put("testDurationMs", task.getResult().getTestMetrics().getDurationMs());
                }
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        }

        if ("start".equals(action) && Method.POST.equals(method)) {
            if (devSession != null) {
                eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance().getExecutor().submit(() -> {
                    new eu.kalafatic.evolution.controller.orchestration.develop.agent.DevelopAgent().executeTask(devSession);
                });
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "started").toString());
        }

        if ("cancel".equals(action) && Method.POST.equals(method)) {
            eu.kalafatic.evolution.controller.orchestration.develop.DevelopTaskManager.getInstance().cancelTask(taskId);
            return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "cancelled").toString());
        }

        if ("logs".equals(action)) {
            List<String> logs = (devSession != null) ? devSession.getLogs() : new ArrayList<>();
            return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONArray(logs).toString());
        }

        if ("diff".equals(action)) {
            try {
                String diff = (devSession != null) ? devSession.getDiff() : "";
                List<String> files = (devSession != null) ? devSession.getChangedFiles() : new ArrayList<>();
                JSONObject res = new JSONObject();
                res.put("diff", diff);
                res.put("changedFiles", new JSONArray(files));
                return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", new JSONObject().put("error", e.getMessage()).toString());
            }
        }

        if ("commit".equals(action) && Method.POST.equals(method)) {
            Map<String, String> body = new HashMap<>();
            session.parseBody(body);
            JSONObject json = new JSONObject(body.getOrDefault("postData", "{}"));
            String msg = json.optString("message", "develop: update");
            try {
                if (devSession != null) devSession.commit(msg);
                return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").put("message", "Committed").toString());
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", new JSONObject().put("error", e.getMessage()).toString());
            }
        }

        if ("push".equals(action) && Method.POST.equals(method)) {
            try {
                if (devSession != null) devSession.push();
                return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").put("message", "Pushed").toString());
            } catch (Exception e) {
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", new JSONObject().put("error", e.getMessage()).toString());
            }
        }

        return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", new JSONObject().put("error", "Unknown subroute").toString());
    }

    private Response handleCreateMutationSession(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String repoUrl = json.optString("repoUrl", "");
        String branch = json.optString("branch", "main");
        String requestedSessionId = json.optString("sessionId", null);
        String model = json.optString("model", null);

        try {
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession mutSession =
                eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance()
                    .createSession(repoUrl, branch, requestedSessionId, model);

            JSONObject res = new JSONObject();
            res.put("status", "ok");
            res.put("sessionId", mutSession.getSessionId());
            res.put("repoUrl", mutSession.getRepoUrl());
            res.put("branch", mutSession.getBranch());
            res.put("workspaceDir", mutSession.getWorkspaceDir().getAbsolutePath());

            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleGetMutationSessions() {
        Collection<eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession> list =
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getAllSessions();

        JSONArray arr = new JSONArray();
        for (eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession s : list) {
            arr.put(s.toJsonObject());
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", arr.toString());
    }

    private Response handleGetMutationSession(String id) {
        eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession s =
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getSession(id);
        if (s == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", new JSONObject().put("error", "Session not found").toString());
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", s.toJsonObject().toString());
    }

    /**
     * Default project root for API calls that omit {@code projectRoot}. The process
     * working directory is the Eclipse/RCP install directory, not a project; using it
     * would create orchestrator state under the IDE installation. The EMF-configured
     * source repository is authoritative, with {@code user.dir} only as a last resort.
     */
    private static String defaultProjectRootPath() {
        try {
            java.nio.file.Path repo = eu.kalafatic.evolution.controller.resource.ResourceManager
                    .getInstance().getEvoGitRepository();
            if (repo != null && repo.toFile().exists()) {
                return repo.toAbsolutePath().normalize().toString();
            }
        } catch (Throwable ignored) {
        }
        return System.getProperty("user.dir");
    }

    private Response handleGetMutationDiff(IHTTPSession session) {
        Map<String, String> params = session.getParms();
        String sid = params.get("sessionId");
        if (sid == null || sid.trim().isEmpty()) {
            sid = "Default";
        }
        eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession mutSession =
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getSession(sid);
        if (mutSession == null) {
            mutSession = eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getAllSessions().stream().findFirst().orElse(null);
        }

        JSONObject res = new JSONObject();
        if (mutSession == null) {
            res.put("status", "ok");
            res.put("diff", "");
            res.put("changedFiles", new JSONArray());
            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        }

        try {
            String diff = mutSession.getDiff();
            List<String> changedFiles = mutSession.getChangedFiles();
            res.put("status", "ok");
            res.put("sessionId", mutSession.getSessionId());
            res.put("diff", diff);
            res.put("changedFiles", new JSONArray(changedFiles));
            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            res.put("status", "error");
            res.put("error", e.getMessage());
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", res.toString());
        }
    }

    private Response handleMutationCommit(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String sid = json.optString("sessionId", "Default");
        String message = json.optString("message", "Mutation interactive update");

        eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession mutSession =
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getSession(sid);

        if (mutSession == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", new JSONObject().put("error", "Mutation session not found").toString());
        }

        try {
            mutSession.commit(message);
            return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").put("message", "Committed successfully").toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleMutationPush(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String sid = json.optString("sessionId", "Default");

        eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession mutSession =
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getSession(sid);

        if (mutSession == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", new JSONObject().put("error", "Mutation session not found").toString());
        }

        try {
            mutSession.push();
            return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").put("message", "Pushed successfully").toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleMutationBuild(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String sid = json.optString("sessionId", "Default");

        eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession mutSession =
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getSession(sid);

        if (mutSession == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", new JSONObject().put("error", "Mutation session not found").toString());
        }

        try {
            String output = mutSession.executeBuildAndTest();
            return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").put("output", output).toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleMutationApprove(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String sid = json.optString("sessionId", "Default");
        boolean approve = json.optBoolean("approve", true);

        eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession mutSession =
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getSession(sid);

        if (mutSession == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", new JSONObject().put("error", "Mutation session not found").toString());
        }

        try {
            mutSession.setApproved(approve);
            if (approve && !mutSession.getProposedChanges().isEmpty()) {
                mutSession.applyProposedChanges();
            }
            return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").put("approved", approve).toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleMutationCancel(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = (postData != null && !postData.isEmpty()) ? new JSONObject(postData) : new JSONObject();

        String sid = json.optString("sessionId", "Default");

        eu.kalafatic.evolution.controller.orchestration.mutation.MutationSession mutSession =
            eu.kalafatic.evolution.controller.orchestration.mutation.MutationSessionManager.getInstance().getSession(sid);

        if (mutSession == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", new JSONObject().put("error", "Mutation session not found").toString());
        }

        mutSession.cancel();
        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").put("message", "Session cancelled").toString());
    }

    private Response handleGetDatasources(String id) {
        eu.kalafatic.evolution.model.orchestration.ForgeSession s = ForgeSessionManager.getInstance().findSession(id);
        if (s == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Session not found");

        String datasetBindings = s.getModelState().getDatasetBindings();
        JSONArray arr;
        if (datasetBindings == null || datasetBindings.trim().isEmpty() || datasetBindings.equals("[]")) {
            arr = new JSONArray();
            String codebase = ProjectModelManager.getCodebasePath();
            if (codebase != null) {
                arr.put(codebase);
            } else {
                arr.put(java.nio.file.Paths.get(System.getProperty("user.home"), "git", "evolution").toString());
            }
        } else {
            try {
                arr = new JSONArray(datasetBindings);
            } catch (Exception e) {
                arr = new JSONArray();
                String codebase = ProjectModelManager.getCodebasePath();
                if (codebase != null) {
                    arr.put(codebase);
                } else {
                    arr.put(java.nio.file.Paths.get(System.getProperty("user.home"), "git", "evolution").toString());
                }
            }
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", arr.toString());
    }

    private Response handleUpdateDatasources(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");

        eu.kalafatic.evolution.model.orchestration.ForgeSession s = ForgeSessionManager.getInstance().findSession(id);
        if (s == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Session not found");

        s.getModelState().setDatasetBindings(postData);
        s.setLastModified(System.currentTimeMillis());

        try {
            Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
            if (orch != null && orch.eResource() != null) {
                ProjectModelManager.getInstance().saveResource(orch.eResource());
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"ok\"}");
    }

    private Response handleGetSettings() {
        Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
        if (orch == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}");
        }

        JSONObject json = new JSONObject();
        json.put("aiMode", orch.getAiMode().getName());
        json.put("localModel", orch.getLocalModel());
        json.put("remoteModel", orch.getRemoteModel());
        json.put("darwinMode", orch.isDarwinMode());

        String userHome = System.getProperty("user.home");
        File ollamaHomeModels = new File(userHome, ".ollama/models");
        json.put("ollamaTargetDir", ollamaHomeModels.getAbsolutePath());

        String codebase = ProjectModelManager.getCodebasePath();
        File sourceModels = new File(codebase != null ? codebase : System.getProperty("user.dir"), "source/models");
        json.put("workspaceTargetDir", sourceModels.getAbsolutePath());

        if (orch.getServerSettings() != null) {
            json.put("authenticate", orch.getServerSettings().isAuthenticate());
        }

        if (orch.getAiChat() != null && orch.getAiChat().getPromptInstructions() != null) {
            PromptInstructions instr = orch.getAiChat().getPromptInstructions();
            json.put("iterativeMode", instr.isIterativeMode());
            json.put("selfIterativeMode", instr.isSelfIterativeMode());
            json.put("stepMode", instr.isStepMode());
            json.put("autoApprove", instr.isAutoApprove());
            json.put("gitAutomation", instr.isGitAutomation());
            json.put("maxIterations", instr.getPreferredMaxIterations());
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", json.toString());
    }

    private Response handleUpdateSettings(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData);

        String sessionId = json.optString("sessionId", "Default");
        Map<String, Object> settingsMap = new HashMap<>();

        if (json.has("aiMode")) {
            for (eu.kalafatic.evolution.model.orchestration.AiMode mode : eu.kalafatic.evolution.model.orchestration.AiMode.values()) {
                if (mode.getName().equalsIgnoreCase(json.getString("aiMode"))) {
                    settingsMap.put("aiMode", mode);
                    break;
                }
            }
        }
        if (json.has("localModel")) settingsMap.put("localModel", json.getString("localModel"));
        if (json.has("remoteModel")) settingsMap.put("remoteModel", json.getString("remoteModel"));
        if (json.has("darwinMode")) settingsMap.put("darwinMode", json.getBoolean("darwinMode"));
        if (json.has("iterativeMode")) settingsMap.put("iterativeMode", json.getBoolean("iterativeMode"));
        if (json.has("selfIterativeMode")) settingsMap.put("selfIterativeMode", json.getBoolean("selfIterativeMode"));
        if (json.has("stepMode")) settingsMap.put("stepMode", json.getBoolean("stepMode"));
        if (json.has("autoApprove")) settingsMap.put("autoApprove", json.getBoolean("autoApprove"));
        if (json.has("gitAutomation")) settingsMap.put("gitAutomation", json.getBoolean("gitAutomation"));
        if (json.has("maxIterations")) settingsMap.put("maxIterations", json.getInt("maxIterations"));

        OrchestratorServiceImpl.getInstance().updateConfiguration(sessionId, settingsMap);

        Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
        if (orch != null) {
            if (json.has("authenticate") && orch.getServerSettings() != null) {
                boolean auth = json.getBoolean("authenticate");
                orch.getServerSettings().setAuthenticate(auth);
                System.setProperty("evolution.api.authenticate", String.valueOf(auth));
            }
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").toString());
    }

    private Response handleGetChat() {
        try (InputStream is = getClass().getResourceAsStream("chat.html")) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "chat.html not found");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                content = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().injectEvoStyle(content);
                return newFixedLengthResponse(Response.Status.OK, "text/html", content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleGetCleanPage() {
        try (InputStream is = getClass().getResourceAsStream("clean.html")) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain",
                        "clean.html not found");
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                content = eu.kalafatic.evolution.controller.ui.EvoStyleManager
                        .getInstance().injectEvoStyle(content);
                return newFixedLengthResponse(Response.Status.OK, "text/html", content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain",
                    e.getMessage());
        }
    }

    private Response handleGetEvolutionTreePage() {
        try (InputStream is = getClass().getResourceAsStream("evolution_tree.html")) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "evolution_tree.html not found");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                content = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().injectEvoStyle(content);
                return newFixedLengthResponse(Response.Status.OK, "text/html", content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleGetEvolutionTreeJson(IHTTPSession session) {
        String sessionId = session.getParms().get("sessionId");
        if (sessionId == null) {
            Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
            if (orch != null && orch.getSelfDevSession() != null) {
                sessionId = orch.getSelfDevSession().getId();
            }
        }

        if (sessionId == null) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", "{\"error\": \"Missing sessionId\"}");
        }

        String json = evolutionDashboardController.getEvolutionTreeJson(sessionId);
        return newFixedLengthResponse(Response.Status.OK, "application/json", json);
    }

    private Response handleGetArchitecture(IHTTPSession session) {
        String path = session.getParms().get("path");
        String mode = session.getParms().get("mode");

        Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
        String html = architectureController.renderArchitecture(orch, path, mode);

        if (html == null || "Error: Template not found".equals(html)) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Architecture template not found.");
        }

        return newFixedLengthResponse(Response.Status.OK, "text/html", html);
    }

    private Response handleGetForge() {
        try (InputStream is = getClass().getResourceAsStream("forge.html")) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "forge.html not found");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                // forge.html ships its own self-contained design system (embedded
                // tokens, components and layout). Injecting the shared style here
                // would override the Forge-specific design and create a mismatch
                // with the SWT Browser rendering (file://), which loads the same
                // self-contained page.
                return newFixedLengthResponse(Response.Status.OK, "text/html", content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleApproveConversation(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData != null ? postData : "{\"approved\": true}");

        OrchestratorServiceImpl.getInstance().provideApproval(id, json.optBoolean("approved", true));
        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").toString());
    }

    private Response handleInputConversation(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData);

        OrchestratorServiceImpl.getInstance().provideInput(id, json.getString("input"));
        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").toString());
    }

    private Response handleFeedbackConversation(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData);

        // This is a bit tricky as submitFeedback on AiChatPage does more, but we can at least record it in the model
        Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
        if (orch != null && orch.getSelfDevSession() != null) {
             int satisfaction = json.optInt("satisfaction", 5);
             String comments = json.optString("comments", "");
             // Basic recording - in a real scenario we would trigger the same logic as AiChatPage.submitFeedback
             // For now we'll just return OK as the "non-authoritative" web UI
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("status", "ok").toString());
    }

    private boolean isAuthorized(IHTTPSession session) {
        // Check global authentication flag (default to bypass if not explicitly true)
        Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
        boolean authEnabled = orch != null && orch.getServerSettings() != null && orch.getServerSettings().isAuthenticate();
        if (!authEnabled) {
            return true;
        }

        // SWT Browser bypass
        String runtimeHeader = session.getHeaders().get("x-evo-runtime");
        if (runtimeHeader == null) runtimeHeader = session.getHeaders().get("X-Evo-Runtime");
        String runtimeParam = session.getParms().get("runtime");
        if ("SWT".equalsIgnoreCase(runtimeHeader) || "SWT".equalsIgnoreCase(runtimeParam)) {
            return true;
        }

        // Validate session via AuthService
        String sessionId = getSessionIdFromRequest(session);

        if (sessionId != null) {
            // validateSession throws RuntimeException(SQLException) if DB is busy
            java.util.Optional<eu.kalafatic.evolution.servers.model.User> userOpt = authService.validateSession(sessionId);
            return userOpt.isPresent();
        }

        return false;
    }

    private String getSessionIdFromRequest(IHTTPSession session) {
        Map<String, String> headers = session.getHeaders();

        // 1. Authorization Header (Case-insensitive)
        String authHeader = headers.get("authorization");
        if (authHeader == null) authHeader = headers.get("Authorization");

        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring(7).trim();
            if (!token.isEmpty() && !"undefined".equals(token) && !"null".equals(token)) {
                return token;
            }
        }

        // 2. Cookie (via NanoHTTPD CookieHandler)
        String sessionId = session.getCookies().read("sessionId");
        if (sessionId != null && !sessionId.isEmpty()) {
            return trimQuotes(sessionId);
        }

        // 3. Manual Cookie Header parsing (fallback)
        String cookieHeader = headers.get("cookie");
        if (cookieHeader == null) cookieHeader = headers.get("Cookie");

        if (cookieHeader != null) {
            String[] cookies = cookieHeader.split(";");
            for (String cookie : cookies) {
                String[] parts = cookie.trim().split("=");
                if (parts.length >= 2 && "sessionId".equalsIgnoreCase(parts[0])) {
                    return trimQuotes(parts[1]);
                }
            }
        }

        // 4. Query Parameter (fallback)
        String paramId = session.getParms().get("sessionId");
        return (paramId != null && !paramId.isEmpty()) ? paramId : null;
    }

    private String trimQuotes(String val) {
        if (val == null) return null;
        val = val.trim();
        if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
            return val.substring(1, val.length() - 1);
        }
        return val;
    }

    private Response serveExternalResource(String uri) {
        Bundle bundle = Platform.getBundle("eu.kalafatic.evolution.servers");
        if (bundle == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Bundle not found");

        String path = "/eu/kalafatic/evolution/servers/web" + uri;
        try (InputStream is = bundle.getResource(path).openStream()) {
            String mimeType = getMimeType(uri);
            byte[] data = is.readAllBytes();
            return newFixedLengthResponse(Response.Status.OK, mimeType, new java.io.ByteArrayInputStream(data), data.length);
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Resource not found: " + uri);
        }
    }

    private String getMimeType(String uri) {
        if (uri.endsWith(".html")) return "text/html";
        if (uri.endsWith(".css")) return "text/css";
        if (uri.endsWith(".js")) return "application/javascript";
        if (uri.endsWith(".png")) return "image/png";
        if (uri.endsWith(".jpg") || uri.endsWith(".jpeg")) return "image/jpeg";
        if (uri.endsWith(".svg")) return "image/svg+xml";
        return "application/octet-stream";
    }

    private void updateSessionWorkflow(IHTTPSession session, String workflowType) {
        String sessionId = getSessionIdFromRequest(session);
        if (sessionId != null) {
            try {
                authService.updateWorkflowType(sessionId, workflowType);
            } catch (Exception e) {
                // Ignore update errors
            }
        }
    }

    private void trackHttpSession(IHTTPSession session) {
        String clientIp = session.getRemoteIpAddress();
        String sessionId = getSessionIdFromRequest(session);
        if (sessionId == null || sessionId.trim().isEmpty() || "null".equalsIgnoreCase(sessionId) || "undefined".equalsIgnoreCase(sessionId)) {
            sessionId = "session-" + UUID.randomUUID().toString();
        }

        ServerSession s = activeSessions.get(sessionId);
        if (s == null) {
            s = OrchestrationFactory.eINSTANCE.createServerSession();
            s.setId(sessionId);
            s.setType(SessionType.HTTPD);
            s.setStartTime(System.currentTimeMillis());
            s.setClientIp(clientIp);
            activeSessions.put(sessionId, s);
        }
        s.setLastActivity(System.currentTimeMillis());

        // Determine workflow type from request URI
        String uri = session.getUri();
        String inferredWorkflow = "GENERAL";
        if (uri.startsWith("/mutation") || uri.startsWith("/experimental/mutation")) {
            inferredWorkflow = "MUTATION";
        } else if (uri.startsWith("/develop") || uri.startsWith("/experimental/develop")) {
            inferredWorkflow = "DEVELOP";
        } else if (uri.startsWith("/experimental/chat") || uri.startsWith("/conversation") || uri.startsWith("/server/conversation")) {
            inferredWorkflow = "CHAT";
        } else if (uri.startsWith("/forge") || uri.startsWith("/experimental/forge")) {
            inferredWorkflow = "FORGE";
        } else if (uri.startsWith("/mcp") || uri.startsWith("/experimental/mcp")) {
            inferredWorkflow = "MCP";
        } else if (uri.startsWith("/api/admin") || uri.startsWith("/admin")) {
            inferredWorkflow = "ADMIN";
        }

        // Register and sync session in SQLite database (sessions table)
        try {
            java.util.Optional<eu.kalafatic.evolution.servers.model.Session> dbSession = authService.getSession(sessionId);
            if (dbSession.isEmpty()) {
                long userId = 1L;
                java.util.Optional<eu.kalafatic.evolution.servers.model.User> adminUser = userRepository.findByUsername("admin");
                if (adminUser.isPresent()) {
                    userId = adminUser.get().getId();
                }

                eu.kalafatic.evolution.servers.model.Session newDbSession = new eu.kalafatic.evolution.servers.model.Session();
                newDbSession.setSessionId(sessionId);
                newDbSession.setUserId(userId);
                newDbSession.setCreatedAt(java.time.LocalDateTime.now());
                newDbSession.setLastAccess(java.time.LocalDateTime.now());
                newDbSession.setClientIp(clientIp);
                newDbSession.setWorkflowType(inferredWorkflow);
                newDbSession.setStatus("ACTIVE");
                newDbSession.setSessionType("HTTPD");
                // Idempotent insert: concurrent requests for the same new session ID
                // race on the check-then-insert and previously produced
                // SQLITE_CONSTRAINT_UNIQUE violations in the log.
                sessionRepository.saveIfAbsent(newDbSession);
            } else {
                sessionRepository.updateLastAccess(sessionId, java.time.LocalDateTime.now());
                if (!"GENERAL".equals(inferredWorkflow) && !inferredWorkflow.equals(dbSession.get().getWorkflowType())) {
                    sessionRepository.updateWorkflowType(sessionId, inferredWorkflow);
                }
            }
        } catch (Exception e) {
            System.err.println("[EvolutionServer] Warning: Failed to sync session in database: " + e.getMessage());
        }
    }

    private Response handleGetMcpPage() {
        try (InputStream is = getClass().getResourceAsStream("mcp.html")) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "mcp.html not found");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                content = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().injectEvoStyle(content);
                return newFixedLengthResponse(Response.Status.OK, "text/html", content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    private Response handleGetOperations(IHTTPSession session) {
        String filterSession = session.getParms().get("sessionId");
        String filterState = session.getParms().get("state");

        Collection<ServerOperation> ops = SessionManager.getInstance().getAllOperations();
        JSONArray arr = new JSONArray();
        for (ServerOperation op : ops) {
            if (filterSession != null && !filterSession.isEmpty() && !filterSession.equals(op.getSessionId())) {
                continue;
            }
            if (filterState != null && !filterState.isEmpty() && !filterState.equalsIgnoreCase(op.getState().name())) {
                continue;
            }
            arr.put(op.toJsonObject());
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", arr.toString());
    }

    private Response handleGetOperation(String operationId) {
        ServerOperation op = SessionManager.getInstance().findOperation(operationId);
        if (op == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json",
                new JSONObject().put("error", "Operation not found: " + operationId).toString());
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", op.toJsonObject().toString());
    }

    private Response handleCancelOperation(String operationId, IHTTPSession session) throws IOException, ResponseException {
        ServerOperation op = SessionManager.getInstance().findOperation(operationId);
        if (op == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json",
                new JSONObject().put("error", "Operation not found: " + operationId).toString());
        }

        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        String reason = "Cancelled by user request";
        if (postData != null && !postData.trim().isEmpty()) {
            try {
                JSONObject json = new JSONObject(postData);
                reason = json.optString("reason", reason);
            } catch (Exception ignored) {}
        }

        boolean cancelled = SessionManager.getInstance().cancelOperation(operationId, reason);
        JSONObject res = new JSONObject();
        res.put("operationId", operationId);
        res.put("cancelled", cancelled);
        res.put("state", op.getState().name());
        res.put("statusMessage", op.getStatusMessage());
        return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
    }

    private Response handleRegisterUiSession(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData != null ? postData : "{}");

        String id = json.optString("id", "ui-" + UUID.randomUUID().toString());
        ServerSession s = OrchestrationFactory.eINSTANCE.createServerSession();
        s.setId(id);
        s.setType(SessionType.UI);
        s.setStartTime(System.currentTimeMillis());
        s.setLastActivity(System.currentTimeMillis());
        s.setClientIp(session.getRemoteIpAddress());
        activeSessions.put(id, s);

        return newFixedLengthResponse(Response.Status.OK, "application/json",
            new JSONObject().put("id", id).toString());
    }

    private Response handleGetIndex() {
        try (InputStream is = getClass().getResourceAsStream("index.html")) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "index.html not found");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                content = eu.kalafatic.evolution.controller.ui.EvoStyleManager.getInstance().injectEvoStyle(content);
                return newFixedLengthResponse(Response.Status.OK, "text/html", content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    public static void logOsgiStatusDiagnostics() {
        try {
            Bundle ctrlBundle = Platform.getBundle("eu.kalafatic.evolution.controller");
            BundleContext bc = ctrlBundle != null ? ctrlBundle.getBundleContext() : null;
            if (bc == null) {
                Bundle serverBundle = FrameworkUtil.getBundle(EvolutionServer.class);
                if (serverBundle != null) bc = serverBundle.getBundleContext();
            }
            if (bc == null) return;

            Bundle[] bundles = bc.getBundles();
            if (bundles == null) return;

            int active = 0, resolved = 0, installed = 0;
            List<String> unresolvedDetails = new ArrayList<>();

            for (Bundle b : bundles) {
                int st = b.getState();
                if (st == Bundle.ACTIVE) active++;
                else if (st == Bundle.RESOLVED) resolved++;
                else if (st == Bundle.INSTALLED) {
                    installed++;
                    String name = b.getSymbolicName() != null ? b.getSymbolicName() : "unknown";
                    java.util.Dictionary<String, String> h = b.getHeaders();
                    String req = h != null ? h.get("Require-Bundle") : null;
                    String imp = h != null ? h.get("Import-Package") : null;
                    unresolvedDetails.add("[EVO-OSGI] UNRESOLVED BUNDLE: " + name + " (v" + b.getVersion() + ")\n" +
                            "  State: INSTALLED (RESOLVED: NO)\n" +
                            (req != null ? "  Require-Bundle: " + req + "\n" : "") +
                            (imp != null ? "  Import-Package: " + imp + "\n" : ""));
                }
            }

            System.out.println("[EVO-OSGI] Runtime Bundle Diagnostics: Total=" + bundles.length + " Active=" + active + " Resolved=" + resolved + " Installed(Unresolved)=" + installed);
            for (String detail : unresolvedDetails) {
                System.out.println(detail);
            }
        } catch (Exception e) {
            System.err.println("[EVO-OSGI] Error logging bundle diagnostics: " + e.getMessage());
        }
    }

    private Response handleGetOsgiStatus() {
        JSONObject result = new JSONObject();
        JSONArray bundlesArray = new JSONArray();

        BundleContext bc = null;
        Bundle serverBundle = FrameworkUtil.getBundle(EvolutionServer.class);
        if (serverBundle != null) {
            bc = serverBundle.getBundleContext();
        }
        if (bc == null) {
            Bundle ctrlBundle = Platform.getBundle("eu.kalafatic.evolution.controller");
            if (ctrlBundle != null) bc = ctrlBundle.getBundleContext();
        }

        if (bc == null) {
            result.put("error", "BundleContext not available");
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", result.toString());
        }

        Bundle[] bundles = bc.getBundles();
        int total = bundles != null ? bundles.length : 0;
        int activeCount = 0;
        int resolvedCount = 0;
        int installedCount = 0;

        if (bundles != null) {
            for (Bundle b : bundles) {
                JSONObject bObj = new JSONObject();
                bObj.put("id", b.getBundleId());
                bObj.put("symbolicName", b.getSymbolicName() != null ? b.getSymbolicName() : "N/A");
                bObj.put("version", b.getVersion() != null ? b.getVersion().toString() : "0.0.0");
                bObj.put("location", b.getLocation() != null ? b.getLocation() : "");

                int state = b.getState();
                String stateStr = switch (state) {
                    case Bundle.ACTIVE -> "ACTIVE";
                    case Bundle.RESOLVED -> "RESOLVED";
                    case Bundle.INSTALLED -> "INSTALLED";
                    case Bundle.STARTING -> "STARTING";
                    case Bundle.STOPPING -> "STOPPING";
                    case Bundle.UNINSTALLED -> "UNINSTALLED";
                    default -> "UNKNOWN (" + state + ")";
                };
                bObj.put("state", stateStr);
                bObj.put("stateRaw", state);
                boolean isResolved = (state == Bundle.RESOLVED || state == Bundle.ACTIVE);
                bObj.put("resolved", isResolved);

                if (state == Bundle.ACTIVE) activeCount++;
                else if (state == Bundle.RESOLVED) resolvedCount++;
                else if (state == Bundle.INSTALLED) installedCount++;

                if (state == Bundle.INSTALLED) {
                    java.util.Dictionary<String, String> headers = b.getHeaders();
                    if (headers != null) {
                        if (headers.get("Require-Bundle") != null) bObj.put("requireBundle", headers.get("Require-Bundle"));
                        if (headers.get("Import-Package") != null) bObj.put("importPackage", headers.get("Import-Package"));
                        if (headers.get("Fragment-Host") != null) bObj.put("fragmentHost", headers.get("Fragment-Host"));
                    }
                }

                bundlesArray.put(bObj);
            }
        }

        result.put("totalBundles", total);
        result.put("activeBundles", activeCount);
        result.put("resolvedBundles", resolvedCount);
        result.put("installedBundles", installedCount);
        result.put("bundles", bundlesArray);

        return newFixedLengthResponse(Response.Status.OK, "application/json", result.toString());
    }

    private Response handleGetServerStatus() {
        JSONObject status = new JSONObject();

        // Monitoring Data
        OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
        double cpuLoad = osBean.getSystemLoadAverage(); // Simple load avg
        long freeMem = Runtime.getRuntime().freeMemory();
        long totalMem = Runtime.getRuntime().totalMemory();

        JSONObject monitoring = new JSONObject();
        monitoring.put("cpuUsage", cpuLoad);
        monitoring.put("memoryUsage", totalMem - freeMem);
        monitoring.put("totalMemory", totalMem);
        monitoring.put("timestamp", System.currentTimeMillis());
        status.put("monitoring", monitoring);

        // Ollama status from the background cache (never blocks the status response).
        status.put("ollama", ollamaStatusSnapshot());

        // Sessions
        JSONArray sessions = new JSONArray();
        long now = System.currentTimeMillis();
        List<String> toRemove = new ArrayList<>();

        for (ServerSession s : activeSessions.values()) {
            // Cleanup sessions inactive for > 1 hour
            if (now - s.getLastActivity() > 3600000) {
                toRemove.add(s.getId());
                continue;
            }

            sessions.put(new JSONObject()
                .put("id", s.getId())
                .put("type", s.getType().getName())
                .put("startTime", s.getStartTime())
                .put("lastActivity", s.getLastActivity())
                .put("clientIp", s.getClientIp()));
        }

        for (String id : toRemove) activeSessions.remove(id);

        status.put("sessions", sessions);
        status.put("port", getListeningPort());

        return newFixedLengthResponse(Response.Status.OK, "application/json", status.toString());
    }

    /** Returns the cached Ollama status and triggers a background refresh when stale. */
    private JSONObject ollamaStatusSnapshot() {
        long now = System.currentTimeMillis();
        JSONObject cached = ollamaStatusCache.get();
        if (cached == null || now - ollamaStatusAt.get() > OLLAMA_STATUS_TTL_MS) {
            if (ollamaRefreshInFlight.compareAndSet(false, true)) {
                Thread t = new Thread(() -> {
                    try {
                        ollamaStatusCache.set(probeOllamaStatus());
                        ollamaStatusAt.set(System.currentTimeMillis());
                    } catch (Throwable ignored) {
                        ollamaStatusCache.set(offlineOllamaStatus());
                        ollamaStatusAt.set(System.currentTimeMillis());
                    } finally {
                        ollamaRefreshInFlight.set(false);
                    }
                }, "evo-ollama-status");
                t.setDaemon(true);
                t.start();
            }
        }
        return cached != null ? cached : offlineOllamaStatus();
    }

    /** Performs the actual Ollama probe (bounded by OllamaService timeouts). */
    private JSONObject probeOllamaStatus() {
        JSONObject ollamaStatus = new JSONObject();
        String ollamaUrl = "http://localhost:11434";
        OllamaService ollama = new OllamaService(ollamaUrl, null);
        boolean ollamaOnline = ollama.ping();
        ollamaStatus.put("online", ollamaOnline);
        ollamaStatus.put("url", ollamaUrl);
        ollamaStatus.put("version", ollamaOnline ? ollama.getVersion() : "N/A");

        JSONArray modelsArray = new JSONArray();
        if (ollamaOnline) {
            List<OllamaModel> models = ollama.loadModels();
            for (OllamaModel m : models) {
                modelsArray.put(new JSONObject().put("name", m.getName()).put("size", m.getSize()));
            }
        }
        ollamaStatus.put("models", modelsArray);
        return ollamaStatus;
    }

    /** Truthful "not yet confirmed" status used until the first background probe finishes. */
    private JSONObject offlineOllamaStatus() {
        JSONObject ollamaStatus = new JSONObject();
        ollamaStatus.put("online", false);
        ollamaStatus.put("url", "http://localhost:11434");
        ollamaStatus.put("version", "N/A");
        ollamaStatus.put("models", new JSONArray());
        ollamaStatus.put("probing", true);
        return ollamaStatus;
    }

    private Response handleGetSystemState() {
        Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
        if (orch == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{}");

        JSONObject root = new JSONObject();
        root.put("name", orch.getName());
        root.put("aiMode", orch.getAiMode().getName());

        JSONArray agents = new JSONArray();
        for (eu.kalafatic.evolution.model.orchestration.Agent a : orch.getAgents()) {
            agents.put(new JSONObject().put("id", a.getId()).put("type", a.getType()));
        }
        root.put("agents", agents);

        JSONArray tasks = new JSONArray();
        for (eu.kalafatic.evolution.model.orchestration.Task t : orch.getTasks()) {
            JSONObject taskObj = new JSONObject()
                .put("id", t.getId())
                .put("name", t.getName())
                .put("status", t.getStatus().toString());

            JSONArray next = new JSONArray();
            for (eu.kalafatic.evolution.model.orchestration.Task n : t.getNext()) next.put(n.getId());
            taskObj.put("next", next);
            tasks.put(taskObj);
        }
        root.put("tasks", tasks);

        JSONObject session = new JSONObject();
        if (orch.getSelfDevSession() != null) {
            session.put("status", orch.getSelfDevSession().getStatus().toString());
            JSONArray iterations = new JSONArray();
            for (eu.kalafatic.evolution.model.orchestration.Iteration i : orch.getSelfDevSession().getIterations()) {
                iterations.put(new JSONObject().put("id", i.getId()).put("phase", i.getPhase()));
            }
            session.put("iterations", iterations);
        } else {
            session.put("status", "ACTIVE");
        }

        // Add Cognitive State for UI
        String sessionId = orch.getId();
        SessionContainer container = SessionManager.getInstance().getSession(sessionId);
        if (container != null) {
            eu.kalafatic.evolution.controller.orchestration.cognitive.SessionCognitiveState cs = container.getCognitiveState();
            if (cs != null) {
                JSONObject cog = new JSONObject();
                cog.put("intent", cs.getCurrentIntent().name());
                cog.put("capability", cs.getCurrentCapability().name());
                cog.put("direction", cs.getCurrentDirection().name());
                cog.put("confidence", cs.getConfidence());

                JSONArray trajectory = new JSONArray();
                cs.getTrajectory().forEach(t -> trajectory.put(t.name()));
                cog.put("trajectory", trajectory);

                session.put("cognitiveState", cog);
            }
        }

        root.put("session", session);

        return newFixedLengthResponse(Response.Status.OK, "application/json", root.toString());
    }

    private Response handleGetForgeSessions() {
        JSONArray array = new JSONArray();
        for (eu.kalafatic.evolution.model.orchestration.ForgeSession s : ForgeSessionManager.getInstance().getSessions()) {
            if (s == null || s.getSessionId() == null) continue;
            JSONObject uiState = ForgeSessionManager.getInstance().getUiState(s.getSessionId());
            array.put(new JSONObject()
                .put("id", s.getSessionId())
                .put("name", s.getName())
                .put("modelType", s.getSelectedModelType())
                .put("status", s.getStatus() != null ? s.getStatus().getName() : "IDLE")
                .put("lastModified", s.getLastModified())
                .put("uiState", uiState));
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString());
    }

    private Response handleGetForgeSession(String id) {
        eu.kalafatic.evolution.model.orchestration.ForgeSession s = ForgeSessionManager.getInstance().findSession(id);
        if (s == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Session not found");

        JSONObject json = new JSONObject()
            .put("id", s.getSessionId())
            .put("name", s.getName())
            .put("modelType", s.getSelectedModelType())
            .put("status", s.getStatus().getName())
            .put("createdAt", s.getCreatedAt())
            .put("lastModified", s.getLastModified())
            .put("uiState", ForgeSessionManager.getInstance().getUiState(id));

        return newFixedLengthResponse(Response.Status.OK, "application/json", json.toString());
    }

    private Response handleCreateForgeSession(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject body = new JSONObject(postData);

        boolean isDemo = body.optBoolean("isDemo", false);
        eu.kalafatic.evolution.model.orchestration.ForgeSession s = ForgeSessionManager.getInstance().createSession(
            body.getString("name"), body.getString("modelType"), isDemo);

        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("id", s.getSessionId()).toString());
    }

    /**
     * Resolves the project root used for forge run folders. Prefers the
     * authoritative codebase path (where model artifacts are mirrored) and only
     * falls back to the process working directory when it is unavailable.
     */
    private java.nio.file.Path resolveForgeProjectPath() {
        try {
            String codebase = ProjectModelManager.getCodebasePath();
            if (codebase != null && !codebase.trim().isEmpty()) {
                return java.nio.file.Paths.get(codebase);
            }
        } catch (Exception e) {
            System.err.println("[FORGE] Could not resolve codebase path for forging: " + e.getMessage());
        }
        return new File(".").toPath();
    }

    private Response handleForgeFinish(IHTTPSession session, String sessionIdOverride) {
        try {
            String sessionId = sessionIdOverride;
            if (sessionId == null || sessionId.trim().isEmpty()) {
                try {
                    Map<String, String> files = new HashMap<>();
                    session.parseBody(files);
                    String body = files.get("postData");
                    if (body != null && !body.trim().isEmpty()) {
                        JSONObject json = new JSONObject(body);
                        sessionId = json.optString("sessionId", null);
                    }
                } catch (Exception ignored) {}
            }
            if (sessionId == null || sessionId.trim().isEmpty()) {
                Map<String, String> params = session.getParms();
                if (params != null) {
                    sessionId = params.get("sessionId");
                }
            }
            boolean requested = ForgeSessionManager.getInstance().requestFinish(sessionId);
            if (!requested) {
                // No trainer is registered with the session manager (headless
                // products cannot wire the trainer through the reflective
                // registration). Fall back to the self-evo service stop, which
                // interrupts the running trainer thread; the orchestrator then
                // preserves a resume checkpoint and marks the job FAILED.
                selfEvoService.stopForging(sessionId);
            }
            JSONObject res = new JSONObject();
            res.put("status", "FINISHING");
            res.put("message", requested
                    ? "Gracefully finishing current epoch and exporting all model files."
                    : "No registered trainer; interrupting the active training thread (resume checkpoint preserved).");
            res.put("sessionId", sessionId != null ? sessionId : "active");
            res.put("requested", requested);
            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("error", e.getMessage());
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", err.toString());
        }
    }

    private Response handleContextualActions(IHTTPSession session) {
        try {
            Map<String, String> parms = session.getParms();
            String type = parms != null ? parms.get("type") : null;
            String id = parms != null ? parms.get("id") : null;
            eu.kalafatic.evolution.controller.contextual.ContextualSelection selection =
                    eu.kalafatic.evolution.controller.contextual.ContextualSelection
                            .builder("EVO", "WEB", type == null ? "" : type)
                            .object(id, parms != null ? parms.get("label") : null)
                            .build();
            eu.kalafatic.evolution.controller.contextual.ContextualActionRegistry registry =
                    eu.kalafatic.evolution.controller.contextual.EvoContextualRegistry
                            .getInstance();
            JSONArray actions = new JSONArray();
            for (eu.kalafatic.evolution.controller.contextual.ContextualAction action
                    : registry.resolve(selection)) {
                JSONObject entry = new JSONObject();
                entry.put("actionId", action.actionId());
                entry.put("label", action.descriptor().label());
                entry.put("description", action.descriptor().description());
                entry.put("group", action.descriptor().group());
                entry.put("enabled", action.enabled());
                entry.put("disabledReason", action.disabledReason());
                entry.put("confirmation",
                        action.descriptor().confirmation().name().toLowerCase());
                entry.put("dangerous", action.descriptor().dangerous());
                actions.put(entry);
            }
            JSONObject body = new JSONObject();
            body.put("contractVersion",
                    eu.kalafatic.evolution.controller.contextual.ContextualActionIds
                            .CONTRACT_VERSION);
            body.put("actions", actions);
            return newFixedLengthResponse(Response.Status.OK, "application/json",
                    body.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    "{\"ok\": false, \"error\": \"INTERNAL\", \"message\": \"" + e.getMessage()
                            + "\"}");
        }
    }

    private Response handleContextualExecute(IHTTPSession session) {
        try {
            Map<String, String> files = new HashMap<>();
            session.parseBody(files);
            String body = files.get("postData");
            JSONObject request = new JSONObject(body != null ? body : "{}");
            String actionId = request.optString("actionId", "");
            String objectType = request.optString("objectType", "");
            String objectId = request.optString("objectId", "");
            String objectLabel = request.optString("objectLabel", "");

            eu.kalafatic.evolution.controller.contextual.ContextualSelection selection =
                    eu.kalafatic.evolution.controller.contextual.ContextualSelection
                            .builder("EVO", "WEB", objectType)
                            .object(objectId, objectLabel).build();
            eu.kalafatic.evolution.controller.contextual.ContextualActionRegistry registry =
                    eu.kalafatic.evolution.controller.contextual.EvoContextualRegistry
                            .getInstance();
            eu.kalafatic.evolution.controller.contextual.ContextualExecutionResult result =
                    registry.execute(actionId, selection);
            JSONObject response = new JSONObject();
            response.put("ok", result.ok());
            response.put("actionId", result.actionId());
            response.put("message", result.message());
            response.put("error", result.errorCode());
            return newFixedLengthResponse(Response.Status.OK, "application/json",
                    response.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    "{\"ok\": false, \"error\": \"INTERNAL\", \"message\": \"" + e.getMessage()
                            + "\"}");
        }
    }

    private Response handleGetHarnesses() {
        try {
            eu.kalafatic.evolution.controller.harness.ConnectedApplicationRegistry registry =
                    eu.kalafatic.evolution.controller.harness.ConnectedApplicationRegistry.getInstance();
            java.util.Optional<String> selected = registry.getSelectedApplicationId();
            JSONArray arr = new JSONArray();
            for (eu.kalafatic.evolution.controller.harness.ConnectedApplicationDescriptor d
                    : registry.listApplications()) {
                JSONObject obj = new JSONObject();
                obj.put("id", d.getId());
                obj.put("name", d.getName());
                obj.put("applicationType", d.getApplicationType());
                obj.put("capabilities", new JSONArray(d.getCapabilities()));
                obj.put("enabled", d.isEnabled());
                obj.put("status", d.getStatus().name());
                obj.put("statusMessage", d.getStatusMessage());
                obj.put("isDefault", selected.map(d.getId()::equals).orElse(false));
                obj.put("isAvailable", registry.findAdapter(d.getId())
                        .map(eu.kalafatic.evolution.controller.harness.CodingHarnessAdapter::isAvailable)
                        .orElse(false));
                obj.put("configuration", new JSONObject(d.getConnectionConfiguration()));
                arr.put(obj);
            }
            JSONObject body = new JSONObject();
            body.put("harnesses", arr);
            body.put("selectedApplicationId", selected.isPresent() ? selected.get() : JSONObject.NULL);
            return newFixedLengthResponse(Response.Status.OK, "application/json", body.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private String readPostBody(IHTTPSession session) {
        try {
            Map<String, String> files = new HashMap<>();
            session.parseBody(files);
            return files.get("postData");
        } catch (Exception e) {
            return "{}";
        }
    }

    private Response handleHarnessSelect(IHTTPSession session) {
        try {
            JSONObject request = new JSONObject(readPostBody(session));
            String id = request.optString("id", "");
            if (id.isBlank()) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                        new JSONObject().put("error", "id required").toString());
            }
            eu.kalafatic.evolution.controller.harness.ConnectedApplicationRegistry.getInstance()
                    .selectApplication(id);
            return newFixedLengthResponse(Response.Status.OK, "application/json",
                    new JSONObject().put("ok", true).put("selectedApplicationId", id).toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleHarnessTest(IHTTPSession session) {
        try {
            JSONObject request = new JSONObject(readPostBody(session));
            String id = request.optString("id", "");
            if (id.isBlank()) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                        new JSONObject().put("error", "id required").toString());
            }
            eu.kalafatic.evolution.controller.harness.CodingHarnessAdapter.ConnectionTestResult result =
                    eu.kalafatic.evolution.controller.harness.ConnectedApplicationRegistry.getInstance()
                            .testConnection(id);
            JSONObject body = new JSONObject();
            body.put("success", result.success());
            body.put("message", result.message());
            return newFixedLengthResponse(Response.Status.OK, "application/json", body.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleHarnessEnable(IHTTPSession session) {
        try {
            JSONObject request = new JSONObject(readPostBody(session));
            String id = request.optString("id", "");
            boolean enabled = request.optBoolean("enabled", true);
            if (id.isBlank()) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
                        new JSONObject().put("error", "id required").toString());
            }
            eu.kalafatic.evolution.controller.harness.ConnectedApplicationRegistry.getInstance()
                    .setApplicationEnabled(id, enabled);
            return newFixedLengthResponse(Response.Status.OK, "application/json",
                    new JSONObject().put("ok", true).put("id", id).put("enabled", enabled).toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                    new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private Response handleForgePause(String sessionId) {
        try {
            boolean requested = ForgeSessionManager.getInstance().requestPause(sessionId);
            JSONObject res = new JSONObject();
            res.put("status", "PAUSING");
            res.put("message", "Pause requested. The trainer finishes the current batch and saves a resumption checkpoint.");
            res.put("sessionId", sessionId);
            res.put("requested", requested);
            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("error", e.getMessage());
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", err.toString());
        }
    }

    private Response handleForgeResume(String sessionId) {
        // Resume = start forging again for the same session. The orchestrator
        // discovers the fingerprint-matching checkpoint in the stable per-session
        // run folder and continues from the recorded epoch/step.
        return handleStartForging(sessionId);
    }

    private Response handleForgeAbort(String sessionId) {
        try {
            boolean requested = ForgeSessionManager.getInstance().requestAbort(sessionId);
            JSONObject res = new JSONObject();
            res.put("status", "ABORTING");
            res.put("message", "Abort requested. Training terminates immediately; no model export is performed.");
            res.put("sessionId", sessionId);
            res.put("requested", requested);
            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("error", e.getMessage());
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", err.toString());
        }
    }

    private Response handleForgeSaveAll() {
        try {
            Orchestrator orch = OrchestratorServiceImpl.getInstance().getOrchestrator();
            if (orch != null && orch.eResource() != null) {
                ProjectModelManager.getInstance().saveResource(orch.eResource());
                return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"ok\"}");
            }
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", "{\"error\": \"No active resource to save\"}");
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", "{\"error\": \"" + e.getMessage() + "\"}");
        }
    }

    private Response handleDeleteForgeSession(String id) {
        boolean deleted = ForgeSessionManager.getInstance().deleteSession(id);
        if (deleted) return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"ok\"}");
        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Session not found");
    }

    private Response handleGetForgeModel(String id) {
        eu.kalafatic.evolution.model.orchestration.ForgeSession s = ForgeSessionManager.getInstance().findSession(id);
        if (s == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Session not found");

        return newFixedLengthResponse(Response.Status.OK, "application/json", s.getModelState().getModelGraph());
    }

    private Response handleUpdateForgeModel(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");

        ForgeSessionManager.getInstance().updateModel(id, postData);
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"ok\"}");
    }

    private Response handleGenerateArchitecture(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject body = new JSONObject(postData);
        String modelType = body.getString("modelType");
        boolean isDemo = body.optBoolean("isDemo", false);

        eu.kalafatic.evolution.model.orchestration.ForgeSession s = ForgeSessionManager.getInstance().findSession(id);
        if (s == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Session not found");

        if (isDemo) {
            ForgeSessionManager.getInstance().updateUiState(id, "isDemo", true);
        }

        ForgeSessionManager.getInstance().generateArchitecture(s, modelType);
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"ok\"}");
    }

    private Response handleGenerateSyntheticDataset(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject body = new JSONObject(postData != null ? postData : "{}");
        String type = body.optString("type", "random");

        String result = ForgeSessionManager.getInstance().generateSyntheticDataset(type);
        return newFixedLengthResponse(Response.Status.OK, "application/json", result);
    }

    private Response handleDatasetHfPreview(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject body = new JSONObject(postData != null ? postData : "{}");

        String repo = body.optString("repository", "wikitext");
        String split = body.optString("split", "train");
        String configName = body.optString("configuration", "default");
        int count = body.optInt("count", 3);

        DatasetSourceConfig config = new DatasetSourceConfig("HUGGING_FACE", repo);
        config.setSplit(split);
        config.setConfiguration(configName);
        config.setMaxSamples(count);

        JSONArray previewArray = new JSONArray();
        DataCleaner cleaner = new DataCleaner();
        TrainingSampleQualityScorer scorer = new TrainingSampleQualityScorer();

        try (HuggingFaceDatasetSource source = new HuggingFaceDatasetSource(config)) {
            source.initialize();
            int i = 0;
            while (source.hasNext() && i < count) {
                NormalizedSample sample = source.next();
                NormalizedSample cleaned = cleaner.clean(sample);
                double score = scorer.calculateQualityScore(sample);

                JSONObject item = new JSONObject();
                item.put("index", i + 1);
                item.put("raw", sample.toFullText());
                item.put("cleaned", cleaned != null ? cleaned.toFullText() : "");
                item.put("qualityScore", score);
                item.put("accepted", score >= 0.5 && cleaned != null);
                item.put("tokenCount", sample.toFullText().length() / 4);
                previewArray.put(item);
                i++;
            }
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json",
                new JSONObject().put("error", e.getMessage()).toString());
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", previewArray.toString());
    }

    private Response handleDatasetPrepare(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject body = new JSONObject(postData != null ? postData : "{}");

        String sourceType = body.optString("sourceType", "HUGGING_FACE");
        String repo = body.optString("repository", "wikitext");
        String split = body.optString("split", "train");
        String rawOutputDir = body.optString("outputDir", "").trim();
        File targetDir = eu.kalafatic.evolution.controller.tools.DatasetAcquisitionTool.resolveDatasetOutputDir(rawOutputDir, repo);
        targetDir.mkdirs();
        String customOutputDir = targetDir.getAbsolutePath();

        long maxSamples = body.optLong("maxSamples", 0);
        long maxBytes = body.optLong("maxBytes", 0);
        long targetUsableBytes = body.optLong("targetUsableBytes", maxBytes > 0 ? maxBytes : 52_428_800L); // Default 50 MB usable target if not specified
        double minQuality = body.optDouble("minQuality", 0.5);
        double validationSplit = body.optDouble("validationSplit", 0.02);
        String language = body.optString("language", "").trim();

        String sessionId = body.optString("sessionId", "dataset_acq_" + UUID.randomUUID().toString());
        SessionContainer sessionCont = SessionManager.getInstance().getOrCreateSession(sessionId);

        String ownerPrincipal = "ANONYMOUS";
        String authSessionId = getSessionIdFromRequest(session);
        if (authSessionId != null) {
            try {
                java.util.Optional<eu.kalafatic.evolution.servers.model.User> userOpt = authService.validateSession(authSessionId);
                if (userOpt.isPresent()) {
                    ownerPrincipal = userOpt.get().getUsername();
                }
            } catch (Exception ignored) {}
        }

        String opId = "op-acq-" + UUID.randomUUID().toString().substring(0, 8);
        ServerOperation op = new ServerOperation(opId, sessionId, ownerPrincipal, "DATASET_PREPARATION");
        op.transitionTo(ServerOperationState.QUEUED, "Queued dataset preparation for " + repo);
        sessionCont.registerOperation(op);

        final long finalTargetBytes = targetUsableBytes;
        final String finalRepo = repo;
        final String finalSourceType = sourceType;
        final String finalSplit = split;
        final String finalCustomOutputDir = customOutputDir;
        final double finalMinQuality = minQuality;
        final double finalValidationSplit = validationSplit;
        final String finalLanguage = language;

        java.util.concurrent.Future<?> future = sessionCont.getExecutorService().submit(() -> {
            try {
                op.setWorkerThread(Thread.currentThread());
                op.transitionTo(ServerOperationState.RUNNING, "Preparing dataset for " + finalRepo);
                op.setProgress(0.1, "Initializing task context and cognitive goal");

                TaskContext taskContext = new TaskContext(OrchestratorServiceImpl.getInstance().getOrchestrator(), new File("."));
                taskContext.setSessionId(sessionId);
                taskContext.getOrchestrationState().setExecutionProfile(
                    eu.kalafatic.evolution.controller.kernel.EvolutionIntensityCalculator.calculate(taskContext, null, null)
                );
                taskContext.getMetadata().put("sourceType", finalSourceType);
                taskContext.getMetadata().put("repository", finalRepo);
                taskContext.getMetadata().put("split", finalSplit);
                taskContext.getMetadata().put("targetUsableBytes", finalTargetBytes);
                taskContext.getMetadata().put("customOutputDir", finalCustomOutputDir);
                taskContext.getMetadata().put("minQuality", finalMinQuality);
                taskContext.getMetadata().put("validationSplit", finalValidationSplit);
                if (!finalLanguage.isEmpty()) taskContext.getMetadata().put("language", finalLanguage);

                Map<String, Object> goalParams = new HashMap<>();
                goalParams.put("targetUsableBytes", finalTargetBytes);
                goalParams.put("targetMetric", (double) finalTargetBytes);
                goalParams.put("currentMetricKey", "quantity");
                goalParams.put("sourceType", finalSourceType);
                goalParams.put("repository", finalRepo);

                eu.kalafatic.evolution.controller.orchestration.cognitive.loop.CognitiveGoal goal =
                    new eu.kalafatic.evolution.controller.orchestration.cognitive.loop.CognitiveGoal(
                        "Acquire and prepare " + finalTargetBytes + " bytes of " + finalRepo + " training dataset",
                        "DATASET_ACQUISITION",
                        goalParams
                    );

                if (sessionCont.getIterationManager() == null) {
                    try {
                        IterationManager iterManager = KernelFactory.create(goal.getDescription(), taskContext, sessionCont);
                        sessionCont.setIterationManager(iterManager);
                    } catch (Exception e) {
                        eu.kalafatic.evolution.controller.log.Log.log("[EVO-SERVER] Warning: Failed to initialize IterationManager for session " + sessionId + ": " + e.getMessage());
                    }
                }

                op.setProgress(0.3, "Executing cognitive loop search");
                eu.kalafatic.evolution.controller.orchestration.cognitive.loop.CognitiveLoopEngine cognitiveEngine =
                    new eu.kalafatic.evolution.controller.orchestration.cognitive.loop.CognitiveLoopEngine(10, null);

                eu.kalafatic.evolution.controller.orchestration.cognitive.loop.CognitiveResult cognitiveResult =
                    cognitiveEngine.solve(sessionCont, taskContext, goal);

                eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionResult acqResult =
                    (eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionResult) taskContext.getMetadata().get("acquisitionResult");

                long usableBytes = acqResult != null ? acqResult.getAcceptedContentBytes() : 0L;
                String acqStatus = acqResult != null ? acqResult.getStatus().name() : cognitiveResult.getFinalState().name();
                String failureReason = acqResult != null ? (acqResult.getFailureReason() != null ? acqResult.getFailureReason() : "") : "";

                Map<String, Object> payload = new HashMap<>();
                payload.put("sessionId", sessionId);
                payload.put("status", acqStatus);
                payload.put("cognitiveState", cognitiveResult.getFinalState().name());
                payload.put("repository", finalRepo);
                payload.put("sourceType", finalSourceType);
                payload.put("split", finalSplit);
                payload.put("requestedUsableBytes", finalTargetBytes);
                payload.put("actualUsableBytes", usableBytes);
                payload.put("attempts", cognitiveResult.getAttempts());
                payload.put("failureReason", failureReason);
                if (acqResult != null && acqResult.getArtifactFile() != null
                        && acqResult.getArtifactFile().isFile()) {
                    try {
                        eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact meta =
                                eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact
                                        .loadMetadataOnly(acqResult.getArtifactFile());
                        payload.put("artifactPath", acqResult.getArtifactFile().getAbsolutePath());
                        payload.put("datasetFingerprint", meta.getDatasetFingerprint());
                        payload.put("qualificationVerdict", meta.getQualificationVerdict().name());
                        org.json.JSONObject qual = meta.getQualificationReport();
                        if (qual != null) {
                            payload.put("qualification", qual);
                            org.json.JSONObject sem = qual.optJSONObject("semanticSimilarity");
                            if (sem != null) payload.put("semanticStatus", sem.optString("status", "UNKNOWN"));
                        }
                    } catch (Exception ignored) {}
                }

                if (op.isCancellationRequested()) {
                    op.markCancelled("Cancelled during acquisition");
                } else if (acqResult != null || usableBytes > 0) {
                    op.complete(cognitiveResult.getSummary(), payload);
                } else {
                    op.fail("Dataset preparation failed: " + failureReason, null);
                }
            } catch (Throwable t) {
                if (op.isCancellationRequested()) {
                    op.markCancelled("Cancelled: " + t.getMessage());
                } else {
                    op.fail("Dataset acquisition exception: " + t.getMessage(), t);
                }
            }
        });
        op.setExecutionFuture(future);

        JSONObject result = new JSONObject();
        result.put("operationId", opId);
        result.put("sessionId", sessionId);
        result.put("status", "QUEUED");
        result.put("state", op.getState().name());
        result.put("repository", repo);
        result.put("sourceType", sourceType);
        result.put("split", split);
        result.put("requestedUsableBytes", targetUsableBytes);
        result.put("summary", "Dataset preparation task initiated asynchronously");

        return newFixedLengthResponse(Response.Status.ACCEPTED, "application/json", result.toString());
    }

    private Response handleGetDatasetArtifacts() {
        File userDir = new File(System.getProperty("user.dir"));
        List<File> searchDirs = List.of(
            new File(userDir, "forge-input"),
            new File(userDir, "forge-output"),
            new File(userDir, "dist"),
            new File(userDir, "data/datasets")
        );

        JSONArray array = new JSONArray();
        java.util.Set<String> seenNames = new java.util.HashSet<>();

        for (File dir : searchDirs) {
            scanDirectoryForArtifacts(dir, seenNames, array);
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString());
    }

    private void scanDirectoryForArtifacts(File dir, java.util.Set<String> seenNames, JSONArray array) {
        if (!dir.exists() || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                scanDirectoryForArtifacts(f, seenNames, array);
            } else if (f.getName().endsWith(".evodata") || f.getName().endsWith(".jsonl")) {
                if (seenNames.add(f.getName())) {
                    JSONObject obj = new JSONObject();
                    obj.put("name", f.getName());
                    obj.put("path", f.getAbsolutePath());
                    obj.put("size", f.length());
                    obj.put("lastModified", f.lastModified());
                    array.put(obj);
                }
            }
        }
    }

    private Response handleGetDatasetReport(IHTTPSession session) {
        String artifactName = session.getParms().get("name");
        if (artifactName == null || artifactName.isEmpty()) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", "{\"error\": \"Missing artifact name\"}");
        }

        File userDir = new File(System.getProperty("user.dir"));
        List<File> searchDirs = List.of(
            new File(userDir, "forge-input"),
            new File(userDir, "forge-output"),
            new File(userDir, "dist"),
            new File(userDir, "data/datasets")
        );

        File artifactFile = null;
        for (File dir : searchDirs) {
            artifactFile = findFileInDirectory(dir, artifactName);
            if (artifactFile != null) {
                break;
            }
        }

        if (artifactFile == null || !artifactFile.exists()) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{\"error\": \"Artifact not found\"}");
        }

        try {
            EvoDatasetArtifact artifact = EvoDatasetArtifact.load(artifactFile);
            JSONObject res = new JSONObject();
            res.put("name", artifact.getName());
            res.put("status", artifact.getStatus().name());
            res.put("report", artifact.buildReportText());
            res.put("trainSamples", artifact.getTrainSamples().size());
            res.put("trainTokens", artifact.getTotalTrainTokens());
            return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", new JSONObject().put("error", e.getMessage()).toString());
        }
    }

    private File findFileInDirectory(File dir, String filename) {
        if (!dir.exists() || !dir.isDirectory()) return null;
        File direct = new File(dir, filename);
        if (direct.exists()) return direct;

        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    File found = findFileInDirectory(child, filename);
                    if (found != null) return found;
                }
            }
        }
        return null;
    }

    private Response handleCloneForgeSession(String id, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject body = new JSONObject(postData);

        eu.kalafatic.evolution.model.orchestration.ForgeSession clone = ForgeSessionManager.getInstance().cloneSession(id, body.getString("name"));
        if (clone == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Original session not found");

        return newFixedLengthResponse(Response.Status.OK, "application/json", new JSONObject().put("id", clone.getSessionId()).toString());
    }

    private Response handleGetForgeStructure(String sessionId) {
        if (modelController == null) return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "ModelController not available");
        return newFixedLengthResponse(Response.Status.OK, "application/json", modelController.getModelStructure(sessionId));
    }

    private Response handleGetDatasetStats(String sessionId) {
        if (datasetController == null) return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "DatasetController not available");
        JSONObject stats = new JSONObject();
        Map<String, Object> data = datasetController.getDatasetStatistics(sessionId);
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            stats.put(entry.getKey(), entry.getValue());
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", stats.toString());
    }

    private Response handleGetDatasetSample(String sessionId, int index) {
        if (datasetController == null) return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "DatasetController not available");
        JSONObject sample = new JSONObject();
        Map<String, Object> data = datasetController.getDatasetSample(sessionId, index);
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            sample.put(entry.getKey(), entry.getValue());
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", sample.toString());
    }

    private Response handleGetTrainingMetrics(String sessionId) {
        ForgeSessionManager.TrainingTelemetry telemetry = ForgeSessionManager.getInstance().getTelemetry(sessionId);
        if (telemetry != null) {
            return newFixedLengthResponse(Response.Status.OK, "application/json", telemetry.toJsonObject().toString());
        }

        JSONObject metrics = new JSONObject();
        if (trainingController != null) {
            Map<String, Object> data = trainingController.getTrainingMetrics(sessionId);
            for (Map.Entry<String, Object> entry : data.entrySet()) {
                metrics.put(entry.getKey(), entry.getValue());
            }
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", metrics.toString());
    }

    private Response handleGetTrainingEvents(String sessionId) {
        ForgeSessionManager.TrainingTelemetry telemetry = ForgeSessionManager.getInstance().getTelemetry(sessionId);
        if (telemetry != null) {
            org.json.JSONArray logStream = telemetry.toJsonObject().optJSONArray("logStream");
            if (logStream != null) {
                return newFixedLengthResponse(Response.Status.OK, "application/json", logStream.toString());
            }
        }

        if (trainingController != null) {
            List<String> events = trainingController.getRecentEvents(sessionId);
            if (events != null) {
                JSONArray array = new JSONArray(events);
                return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString());
            }
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", "[]");
    }

    private Response handleGetForgeSnapshots(String sessionId) {
        if (snapshotController == null) return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "SnapshotController not available");
        JSONArray array = new JSONArray();
        List<Map<String, Object>> snapshots = snapshotController.getSnapshots(sessionId);
        for (Map<String, Object> s : snapshots) {
            array.put(new JSONObject(s));
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString());
    }

    private Response handleCompareSnapshots(String sessionId, String snapshotId) {
        if (snapshotController == null) return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "SnapshotController not available");
        JSONObject diff = new JSONObject();
        Map<String, Object> data = snapshotController.compareSnapshots("active", snapshotId);
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            diff.put(entry.getKey(), entry.getValue());
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", diff.toString());
    }

    private Response handleUpdateUiState(String sessionId, String key, IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject body = new JSONObject(postData);
        Object value = body.get("value");

        ForgeSessionManager.getInstance().updateUiState(sessionId, key, value);
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"ok\"}");
    }

    private Response handleRunForgeDemo(String sessionId) {
        ForgeSessionManager.getInstance().runE2EDemo(sessionId);
        return newFixedLengthResponse(Response.Status.OK, "application/json", "{\"status\": \"started\"}");
    }

    private Response handleGetForgeEvents(String sessionId) {
        List<eu.kalafatic.evolution.controller.workflow.RuntimeEvent> events = ForgeSessionManager.getInstance().getRecentEvents(sessionId);
        JSONArray array = new JSONArray();
        for (eu.kalafatic.evolution.controller.workflow.RuntimeEvent e : events) {
            array.put(new JSONObject()
                .put("type", e.getType().name())
                .put("entityId", e.getEntityId())
                .put("action", e.getAction())
                .put("timestamp", e.getTimestamp()));
        }
        return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString());
    }

    private Response handleGetGitBranches(IHTTPSession session) {
        String rootParam = session.getParms().get("root");
        File root = new File(rootParam != null ? rootParam : System.getProperty("user.dir"));

        if (!isPathSafe(root)) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, "application/json",
                new JSONObject().put("error", "Access denied: Root directory is outside allowed scope.").toString());
        }

        GitTool gitTool = new GitTool();
        List<String> branches = Collections.emptyList();
        try {
            branches = gitTool.getBranches(root);
        } catch (Exception e) {}
        JSONArray array = new JSONArray(branches);

        return newFixedLengthResponse(Response.Status.OK, "application/json", array.toString());
    }

    private Response handleCreaticAnalyze(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        JSONObject json = new JSONObject(postData != null ? postData : "{}");
        String pageId = json.optString("pageId", "general");

        Object response = CreaticAgent.getInstance().analyze(pageId);
        if (response == null) return newFixedLengthResponse(Response.Status.OK, "application/json", "{}");

        // Convert GuidanceResponse to JSON via Reflection to avoid compile-time dependency issues
        JSONObject res = new JSONObject();
        try {
            res.put("summary", (String) response.getClass().getMethod("getSummary").invoke(response));

            JSONArray actions = new JSONArray();
            List<?> actionsList = (List<?>) response.getClass().getMethod("getActions").invoke(response);
            for (Object a : actionsList) {
                actions.put(new JSONObject()
                    .put("label", a.getClass().getMethod("getLabel").invoke(a))
                    .put("actionId", a.getClass().getMethod("getActionId").invoke(a))
                    .put("description", a.getClass().getMethod("getDescription").invoke(a)));
            }
            res.put("actions", actions);

            JSONArray insights = new JSONArray();
            List<?> insightsList = (List<?>) response.getClass().getMethod("getInsights").invoke(response);
            for (Object i : insightsList) {
                insights.put(new JSONObject().put("text", i.getClass().getMethod("getText").invoke(i)));
            }
            res.put("insights", insights);

            JSONArray warnings = new JSONArray();
            List<?> warningsList = (List<?>) response.getClass().getMethod("getWarnings").invoke(response);
            for (Object w : warningsList) {
                warnings.put(new JSONObject().put("text", w.getClass().getMethod("getText").invoke(w)));
            }
            res.put("warnings", warnings);

            JSONArray tips = new JSONArray();
            List<?> tipsList = (List<?>) response.getClass().getMethod("getTips").invoke(response);
            for (Object t : tipsList) {
                tips.put(new JSONObject().put("text", t.getClass().getMethod("getText").invoke(t)));
            }
            res.put("tips", tips);

        } catch (Exception e) {
            e.printStackTrace();
        }

        return newFixedLengthResponse(Response.Status.OK, "application/json", res.toString());
    }

    private Response handleAdaptationRoute(String uri, Method method, IHTTPSession session) {
        try {
            if (Method.GET.equals(method) && "/adaptation/health".equals(uri)) {
                JSONObject o = new JSONObject();
                o.put("status", "ok");
                o.put("backendAvailable", eu.kalafatic.evolution.controller.adaptation.backend.AdaptationBackendLocator.python() != null);
                o.put("python", eu.kalafatic.evolution.controller.adaptation.backend.AdaptationBackendLocator.python() != null
                        ? eu.kalafatic.evolution.controller.adaptation.backend.AdaptationBackendLocator.python().toString() : "");
                o.put("worker", eu.kalafatic.evolution.controller.adaptation.backend.AdaptationBackendLocator.worker() != null
                        ? eu.kalafatic.evolution.controller.adaptation.backend.AdaptationBackendLocator.worker().toString() : "");
                o.put("jobs", adaptationOrchestrator.list().size());
                return json(o);
            }
            if (Method.GET.equals(method) && "/adaptation/capabilities".equals(uri)) {
                eu.kalafatic.evolution.controller.adaptation.backend.ProcessAdaptationBackend b =
                        new eu.kalafatic.evolution.controller.adaptation.backend.ProcessAdaptationBackend();
                return json(b.capabilities().toJson());
            }
            if (Method.POST.equals(method) && "/adaptation/detect".equals(uri)) {
                JSONObject req = readPostJson(session);
                TrainingMode requested;
                try { requested = TrainingMode.valueOf(req.optString("mode", "AUTO").toUpperCase()); }
                catch (Exception e) { requested = TrainingMode.AUTO; }
                DetectionResult d = adaptationOrchestrator.detect(req.optString("modelPath", ""), req.optString("datasetPath", ""), requested);
                return json(d.toJson());
            }
            if (Method.POST.equals(method) && "/adaptation/inspect".equals(uri)) {
                JSONObject req = readPostJson(session);
                ModelCompatibilityReport report = adaptationOrchestrator.inspector().inspect(
                        req.optString("modelPath", "").isBlank() ? null : java.nio.file.Path.of(req.optString("modelPath")));
                return json(report.toJson());
            }
            if (Method.POST.equals(method) && "/adaptation/datasets/inspect".equals(uri)) {
                JSONObject req = readPostJson(session);
                AdaptationDatasetInfo info = adaptationOrchestrator.datasetReader().inspect(new File(req.optString("datasetPath", "")));
                return json(info.toJson());
            }
            if (Method.POST.equals(method) && "/adaptation/datasets/prepare".equals(uri)) {
                JSONObject req = readPostJson(session);
                String src = req.optString("sourcePath", "").trim();
                String outDir = req.optString("outputDir", "").trim();
                if (src.isBlank()) return error(400, "sourcePath is required");
                java.io.File source = new java.io.File(src);
                if (!source.exists()) return error(400, "Source path does not exist: " + src);
                java.io.File output = outDir.isBlank()
                        ? new java.io.File(System.getProperty("user.home"), "workspace/datasets") : new java.io.File(outDir);
                output.mkdirs();
                String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date());
                java.io.File target = new java.io.File(output, "adaptation_" + stamp + ".evodata");
                eu.kalafatic.evolution.forge.data.api.source.DatasetItem item =
                        new eu.kalafatic.evolution.forge.data.api.source.DatasetItem(true, src, source.isDirectory() ? "FOLDER" : "FILE");
                eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext ctx =
                        new eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext(
                                req.optLong("targetUsableBytes", 0), msg -> {});
                ctx.setTargetOutputFile(target);
                ctx.setValidationSplitRatio(Math.max(0.0, Math.min(0.9, req.optDouble("validationSplit", 0.02))));
                ctx.setMinQualityScore(Math.max(0.0, Math.min(1.0, req.optDouble("minQuality", 0.0))));
                String adaptLang = req.optString("language", "").trim();
                if (!adaptLang.isEmpty()) ctx.setLanguage(adaptLang);
                JSONObject adaptation = new JSONObject();
                adaptation.put("datasetType", req.optString("datasetType", "MIXED"));
                adaptation.put("objective", req.optString("objective", "CPT"));
                adaptation.put("createdBy", "FORGE_ADAPTATION");
                adaptation.put("createdAt", java.time.Instant.now().toString());
                JSONObject at = new JSONObject();
                at.put("type", req.optString("tokenizerType", "unknown"));
                at.put("vocabSize", req.optInt("tokenizerVocabSize", 0));
                at.put("chatTemplatePresent", req.optBoolean("chatTemplatePresent", false));
                adaptation.put("tokenizer", at);
                adaptation.put("sourcePath", src);
                ctx.setAdaptationMetadata(adaptation);
                eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult prep =
                        new eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService()
                                .prepareDatasets(java.util.List.of(item), ctx, output);
                JSONObject o = new JSONObject();
                o.put("status", prep.getStatus() != null ? prep.getStatus().name() : "UNKNOWN");
                o.put("outputPath", prep.getOutputPath() != null ? prep.getOutputPath() : target.getAbsolutePath());
                o.put("recordsAccepted", prep.getRecordsAccepted());
                o.put("recordsRejected", prep.getRecordsRejected());
                o.put("acceptedBytes", prep.getAcceptedBytes());
                o.put("errors", new JSONArray(prep.getErrors()));
                o.put("warnings", new JSONArray(prep.getWarnings()));
                File produced = new File(o.optString("outputPath", target.getAbsolutePath()));
                if (produced.isFile()) {
                    try {
                        eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact meta =
                                eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact.loadMetadataOnly(produced);
                        o.put("datasetFingerprint", meta.getDatasetFingerprint());
                        o.put("qualificationVerdict", meta.getQualificationVerdict().name());
                        org.json.JSONObject qual = meta.getQualificationReport();
                        if (qual != null) {
                            o.put("qualification", qual);
                            org.json.JSONObject sem = qual.optJSONObject("semanticSimilarity");
                            if (sem != null) o.put("semanticStatus", sem.optString("status", "UNKNOWN"));
                        }
                    } catch (Exception ignored) {}
                }
                return json(o);
            }
            if (Method.POST.equals(method) && "/adaptation/datasets/preview".equals(uri)) {
                JSONObject req = readPostJson(session);
                int max = Math.max(1, Math.min(100, req.optInt("max", 20)));
                JSONArray arr = new JSONArray();
                for (eu.kalafatic.evolution.forge.data.api.NormalizedSample s :
                        adaptationOrchestrator.datasetReader().preview(new File(req.optString("datasetPath", "")), max)) {
                    JSONObject o = new JSONObject();
                    o.put("type", s.getType() != null ? s.getType().name() : "TEXT");
                    o.put("conversationId", s.getConversationId() != null ? s.getConversationId() : "");
                    o.put("text", s.toFullText());
                    o.put("instruction", s.getInstruction() != null ? s.getInstruction() : "");
                    o.put("response", s.getResponse() != null ? s.getResponse() : "");
                    JSONArray msgs = new JSONArray();
                    if (s.getConversationMessages() != null) {
                        for (eu.kalafatic.evolution.forge.data.api.NormalizedMessage m : s.getConversationMessages()) {
                            JSONObject mo = new JSONObject();
                            mo.put("role", m.getRole() != null ? m.getRole() : "");
                            mo.put("text", m.getText() != null ? m.getText() : "");
                            msgs.put(mo);
                        }
                    }
                    o.put("messages", msgs);
                    o.put("metadata", new JSONObject(s.getMetadata()));
                    arr.put(o);
                }
                return json(new JSONObject().put("samples", arr));
            }
            if (Method.GET.equals(method) && "/adaptation/jobs".equals(uri)) {
                JSONArray arr = new JSONArray();
                for (AdaptationJob j : adaptationOrchestrator.list()) arr.put(j.toJson());
                return json(new JSONObject().put("jobs", arr));
            }
            if (Method.POST.equals(method) && "/adaptation/jobs".equals(uri)) {
                AdaptationJob job = adaptationOrchestrator.create(readPostJson(session));
                return json(job.toJson());
            }
            if (Method.GET.equals(method) && "/adaptation/deployment".equals(uri)) {
                return json(adaptationOrchestrator.deploymentStatus());
            }
            if (Method.POST.equals(method) && "/adaptation/deployment/rollback".equals(uri)) {
                JSONObject req = readPostJson(session);
                return json(adaptationOrchestrator.rollback(
                        req.optString("actor", "user"), req.optString("reason", "")));
            }
            if (uri.startsWith("/adaptation/jobs/")) {
                String rest = uri.substring("/adaptation/jobs/".length());
                String[] parts = rest.split("/");
                String id = parts.length > 0 ? parts[0] : "";
                if (id.isBlank()) return error(400, "Missing job id");
                if (Method.GET.equals(method) && parts.length == 1) {
                    return json(adaptationOrchestrator.status(id).toJson());
                }
                if (Method.GET.equals(method) && parts.length > 1 && "events".equals(parts[1])) {
                    AdaptationJob job = adaptationOrchestrator.status(id);
                    JSONArray arr = new JSONArray();
                    if (job.jobDir != null && !job.jobDir.isBlank()) {
                        java.nio.file.Path p = java.nio.file.Path.of(job.jobDir).resolve("events.jsonl");
                        if (Files.isRegularFile(p)) {
                            for (String line : Files.readAllLines(p)) {
                                if (line.isBlank()) continue;
                                try { arr.put(new JSONObject(line)); } catch (Exception ignored) {}
                            }
                        }
                    }
                    return json(new JSONObject().put("events", arr));
                }
                if (Method.GET.equals(method) && parts.length > 1 && "comparison".equals(parts[1])) {
                    AdaptationJob job = adaptationOrchestrator.status(id);
                    if (job.comparisonPath == null || job.comparisonPath.isBlank() || !Files.isRegularFile(java.nio.file.Path.of(job.comparisonPath))) {
                        return error(404, "No comparison available");
                    }
                    return newFixedLengthResponse(Response.Status.OK, "application/json",
                            Files.readString(java.nio.file.Path.of(job.comparisonPath)));
                }
                if (Method.POST.equals(method) && parts.length > 1) {
                    String action = parts[1];
                    switch (action) {
                        case "start" -> { adaptationOrchestrator.start(id); return json(adaptationOrchestrator.status(id).toJson()); }
                        case "pause" -> { adaptationOrchestrator.pause(id); return json(adaptationOrchestrator.status(id).toJson()); }
                        case "resume" -> { adaptationOrchestrator.resume(id); return json(adaptationOrchestrator.status(id).toJson()); }
                        case "cancel" -> { adaptationOrchestrator.cancel(id); return json(adaptationOrchestrator.status(id).toJson()); }
                        case "evaluate" -> { adaptationOrchestrator.evaluate(id); return json(adaptationOrchestrator.status(id).toJson()); }
                        case "export" -> { adaptationOrchestrator.export(id); return json(adaptationOrchestrator.status(id).toJson()); }
                        case "promote" -> {
                            JSONObject req = readPostJson(session);
                            AdaptationJob j = adaptationOrchestrator.promote(id,
                                    req.optString("decision", "DEFER"), req.optString("actor", "user"), req.optString("reason", ""));
                            return json(j.toJson());
                        }
                        case "register" -> {
                            AdaptationJob j = adaptationOrchestrator.register(id);
                            return json(j.toJson());
                        }
                        case "activate" -> {
                            JSONObject req = readPostJson(session);
                            AdaptationJob j = adaptationOrchestrator.activate(id,
                                    req.optString("actor", "user"), req.optString("reason", ""));
                            return json(j.toJson());
                        }
                        default -> { return error(404, "Unknown adaptation action: " + action); }
                    }
                }
            }
            return error(404, "Unknown adaptation route: " + uri);
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            return error(500, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private JSONObject readPostJson(IHTTPSession session) throws IOException, ResponseException {
        Map<String, String> files = new HashMap<>();
        session.parseBody(files);
        String postData = files.get("postData");
        if (postData == null || postData.trim().isEmpty()) postData = session.getQueryParameterString();
        if (postData == null || postData.trim().isEmpty()) return new JSONObject();
        return new JSONObject(postData);
    }

    private Response json(JSONObject o) {
        return newFixedLengthResponse(Response.Status.OK, "application/json", o.toString());
    }

    private Response error(int status, String message) {
        Response.Status s = status == 400 ? Response.Status.BAD_REQUEST
                : status == 404 ? Response.Status.NOT_FOUND
                : Response.Status.INTERNAL_ERROR;
        return newFixedLengthResponse(s, "application/json", new JSONObject().put("error", message).toString());
    }

    private Response handleGetResource(String name, String mimeType) {
        try (InputStream is = getClass().getResourceAsStream(name)) {
            if (is == null) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", name + " not found");
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String content = reader.lines().collect(Collectors.joining("\n"));
                return newFixedLengthResponse(Response.Status.OK, mimeType, content);
            }
        } catch (IOException e) {
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", e.getMessage());
        }
    }

    public static void main(String[] args) {
        int port = eu.kalafatic.evolution.controller.resource.PortRegistry.EVO_HTTP_PRIMARY.getDefaultPort();
        if (args.length > 0) port = Integer.parseInt(args[0]);

        String bindAddress = eu.kalafatic.evolution.controller.resource.NetworkInterfaceHelper.resolveBindAddress(
                eu.kalafatic.evolution.controller.resource.PortRegistry.EVO_HTTP_PRIMARY.getServiceId(),
                eu.kalafatic.evolution.controller.resource.PortRegistry.EVO_HTTP_PRIMARY.getDefaultHost());

        EvolutionServer server = new EvolutionServer(bindAddress, port);
        try {
            server.startServer();
            System.out.println("Evolution Server started on " + bindAddress + ":" + port);
        } catch (IOException e) {
            System.err.println("Could not start server on " + bindAddress + ":" + port + ":\n" + e);
        }
    }
}
