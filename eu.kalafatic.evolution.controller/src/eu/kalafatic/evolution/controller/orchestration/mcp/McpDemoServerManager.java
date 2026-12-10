package eu.kalafatic.evolution.controller.orchestration.mcp;

import java.io.IOException;
import java.util.logging.Logger;

import eu.kalafatic.evolution.controller.resource.PortAllocationManager;
import eu.kalafatic.evolution.controller.resource.PortRegistry;
import eu.kalafatic.evolution.servers.database.DatabaseManager;
import eu.kalafatic.evolution.servers.mcp.demo.DemoConfiguration;
import eu.kalafatic.evolution.servers.mcp.demo.DemoDocumentationProvider;
import eu.kalafatic.evolution.servers.mcp.server.BearerTokenAuthenticator;
import eu.kalafatic.evolution.servers.mcp.server.JsonRpcDispatcher;
import eu.kalafatic.evolution.servers.service.AuthorizationService;

/**
 * Singleton manager for the MCP Demo Documentation Server.
 *
 * <p>The 28280 MCP server hosts the Cognitive Services tool set:
 * authentication (bearer application/user tokens), scope enforcement,
 * cognitive tools/resources and auditing are wired on the existing
 * dispatcher. Demo documentation resources are preserved.</p>
 */
public class McpDemoServerManager {
    private static final Logger LOGGER = Logger.getLogger(McpDemoServerManager.class.getName());

    private static McpDemoServerManager instance;
    private DemoDocumentationProvider demoServer;
    private eu.kalafatic.evolution.controller.teip.mcp.TeipSecureMcpHandler secureHandler;
    private int port = PortRegistry.EVO_MCP.getDefaultPort();

    private McpDemoServerManager() {}

    public static synchronized McpDemoServerManager getInstance() {
        if (instance == null) {
            instance = new McpDemoServerManager();
        }
        return instance;
    }

    public synchronized void start() throws IOException {
        if (demoServer != null && demoServer.isAlive()) {
            return; // Already running
        }

        int configuredPort = PortAllocationManager.getInstance().getPort(PortRegistry.EVO_MCP.getServiceId());
        int effectivePort = (this.port > 0) ? this.port : (configuredPort > 0 ? configuredPort : PortRegistry.EVO_MCP.getDefaultPort());
        this.port = effectivePort;

        eu.kalafatic.evolution.controller.resource.PortAvailabilityChecker.ConflictReport report =
                eu.kalafatic.evolution.controller.resource.PortAvailabilityChecker.inspectPort(effectivePort, "MCP Demo Documentation Server");
        if (report.isInUse()) {
            throw new IOException(report.toString());
        }

        String bindAddress = eu.kalafatic.evolution.controller.resource.NetworkInterfaceHelper.resolveBindAddress(
                PortRegistry.EVO_MCP.getServiceId(), PortRegistry.EVO_MCP.getDefaultHost());

        DemoConfiguration config = new DemoConfiguration();
        config.setPort(effectivePort);
        config.setHost(bindAddress);
        config.setDocsFolder("docs");
        config.setEnabled(true);

        demoServer = new DemoDocumentationProvider(config);
        wireCognitiveServices();
        try {
            secureHandler = new eu.kalafatic.evolution.controller.teip.mcp
                    .TeipSecureMcpHandler(demoServer.getController(),
                            eu.kalafatic.evolution.controller.teip.security
                                    .TeipSecurityConfig.fromEnvironment());
            demoServer.setSecureHandler(secureHandler);
        } catch (RuntimeException securityError) {
            // Fail closed: do not start the MCP surface without its security handler when
            // the configured mode requires it.
            demoServer = null;
            throw new IOException("Cannot initialize TEIP-SEC for the MCP server: "
                    + securityError.getMessage(), securityError);
        }
        demoServer.startServer();
    }

    /**
     * Wires authentication, authorization and the cognitive tools/resources
     * onto the dispatcher of the 28280 server. Cognitive tools require a
     * valid bearer token with the tool's scope; the demo documentation tools
     * keep their legacy behavior.
     */
    private void wireCognitiveServices() {
        try {
            if (demoServer == null || demoServer.getController() == null) {
                return;
            }
            JsonRpcDispatcher dispatcher = demoServer.getController().getMcpDispatcher();
            if (dispatcher == null) {
                LOGGER.warning("[MCP 28280] Dispatcher unavailable - cognitive services not wired");
                return;
            }
            DatabaseManager dbManager = new DatabaseManager();
            dispatcher.setAuthorizationService(AuthorizationService.getInstance(dbManager));
            dispatcher.setAuthenticator(new BearerTokenAuthenticator());
            dispatcher.setEnforcePromptAuthorization(true);
            CognitiveMcpToolProvider.registerCognitiveTools(dispatcher.getToolRegistry(), dispatcher);
            CognitiveMcpToolProvider.registerCognitiveResources(dispatcher.getResourceRegistry());
            LOGGER.info("[MCP 28280] Cognitive Services wired: authentication + authorization + tools + resources");
        } catch (Exception e) {
            LOGGER.severe("[MCP 28280] Failed to wire cognitive services: " + e.getMessage());
        }
    }

    /** Live TEIP-SEC status of the MCP responder (null when the server is stopped). */
    public org.json.JSONObject getSecurityStatus() {
        eu.kalafatic.evolution.controller.teip.mcp.TeipSecureMcpHandler handler =
                secureHandler;
        if (handler == null || !isRunning()) {
            return null;
        }
        try {
            return handler.security().status();
        } catch (Exception e) {
            org.json.JSONObject error = new org.json.JSONObject();
            error.put("error", e.getMessage());
            return error;
        }
    }

    public synchronized void stop() {
        secureHandler = null;
        if (demoServer != null) {
            demoServer.stopServer();
            demoServer = null;
        }
    }

    public synchronized boolean isRunning() {
        return demoServer != null && demoServer.isAlive();
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    /** Test/diagnostic access to the demo server provider. */
    public DemoDocumentationProvider getDemoServer() {
        return demoServer;
    }
}
