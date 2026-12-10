package eu.kalafatic.evolution.servers.mcp.demo;

import fi.iki.elonen.NanoHTTPD;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

public class DemoDocumentationProvider extends NanoHTTPD {
    private final DemoConfiguration config;
    private final DemoDocumentController controller;
    private final DemoDocumentService service;

    public DemoDocumentationProvider(DemoConfiguration config) {
        super(config.getHost(), config.getPort());
        if (config.getPort() == 28580 || config.getPort() == 8580) {
            throw new IllegalArgumentException("Cannot assign TCP control port " + config.getPort() + " to NanoHTTPD DemoDocumentationProvider");
        }
        this.config = config;
        this.service = new DemoDocumentService(config.getDocsFolder());
        this.controller = new DemoDocumentController(service);
        initializeDocs();
        initializeMcp();
    }

    private void initializeMcp() {
        eu.kalafatic.evolution.servers.mcp.tools.ToolRegistry toolRegistry = new eu.kalafatic.evolution.servers.mcp.tools.ToolRegistry();
        eu.kalafatic.evolution.servers.mcp.tools.DemoTools.registerAll(toolRegistry);

        eu.kalafatic.evolution.servers.mcp.resources.ResourceRegistry resourceRegistry = new eu.kalafatic.evolution.servers.mcp.resources.ResourceRegistry();
        eu.kalafatic.evolution.servers.mcp.resources.DemoResources.registerAll(resourceRegistry);

        McpDocumentResourceProvider docProvider = new McpDocumentResourceProvider(service);
        for (DemoDocumentScanner.DocumentInfo doc : service.listDocuments()) {
            resourceRegistry.register(new eu.kalafatic.evolution.servers.mcp.model.Resource(
                "docs://" + doc.getPath(),
                doc.getName(),
                "Documentation: " + doc.getName(),
                "text/markdown"
            ), docProvider);
        }

        eu.kalafatic.evolution.servers.mcp.prompts.PromptRegistry promptRegistry = new eu.kalafatic.evolution.servers.mcp.prompts.PromptRegistry();
        eu.kalafatic.evolution.servers.mcp.prompts.DemoPrompts.registerAll(promptRegistry);

        eu.kalafatic.evolution.servers.mcp.server.JsonRpcDispatcher dispatcher =
            new eu.kalafatic.evolution.servers.mcp.server.JsonRpcDispatcher(toolRegistry, resourceRegistry, promptRegistry);
        controller.setMcpDispatcher(dispatcher);
    }

    public DemoDocumentController getController() {
        return controller;
    }

    private void initializeDocs() {
        File docsDir = new File(config.getDocsFolder());
        if (!docsDir.exists()) {
            docsDir.mkdirs();
        }

        // Only create sample files if the directory is empty or contains no markdown files
        List<DemoDocumentScanner.DocumentInfo> existingDocs = service.listDocuments();
        if (!existingDocs.isEmpty()) {
            return;
        }

        createSampleFile("README.md", "# Demo Documentation\n\nThis is a demo MCP documentation server.\n\nIt exposes Markdown documents that can later be indexed by the Evolution LLM.");
        createSampleFile("getting-started.md", "# Getting Started\n\nTo use this server, simply query the endpoints provided.");
        createSampleFile("architecture.md", "# Architecture\n\nThis demo server follows a clean separation of concerns.");
        
        File useCasesDir = new File(docsDir, "use-cases");
        if (!useCasesDir.exists()) {
            useCasesDir.mkdirs();
        }
        createSampleFile("use-cases/hello-world.md", "# Hello World Use Case\n\nThis is a simple hello world example.");
    }

    private void createSampleFile(String relativePath, String content) {
        File file = new File(config.getDocsFolder(), relativePath);
        if (!file.exists()) {
            try {
                Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    /**
     * Optional transport-level security hook. The controller bundle installs a TEIP-SEC
     * handler here so this server stays protocol-agnostic and no dependency cycle is
     * introduced. A null return means "not a secure path, continue normally".
     */
    public interface SecureHandler {
        Response handle(IHTTPSession session);
    }

    private volatile SecureHandler secureHandler;

    public void setSecureHandler(SecureHandler handler) {
        this.secureHandler = handler;
    }

    @Override
    public Response serve(IHTTPSession session) {
        SecureHandler secure = secureHandler;
        if (secure != null) {
            Response secureResponse = secure.handle(session);
            if (secureResponse != null) {
                addIdentityHeaders(secureResponse);
                return secureResponse;
            }
        }
        Response response = controller.handle(session);
        if (response != null) {
            addIdentityHeaders(response);
        }
        return response;
    }

    private void addIdentityHeaders(Response response) {
        if (response != null) {
            // Backend identity so port diagnostics / clients can distinguish this EVO
            // MCP surface from an unrelated process occupying the port.
            response.addHeader("X-EVO-Application", "evolution");
            response.addHeader("X-EVO-Component", "McpDemoDocumentationServer");
            response.addHeader("Access-Control-Expose-Headers",
                    "X-EVO-Application, X-EVO-Component");
        }
    }

    public void startServer() throws IOException {
        start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
        List<DemoDocumentScanner.DocumentInfo> docs = service.listDocuments();
        System.out.println("-----------------------------------------");
        System.out.println("Demo Documentation MCP");
        System.out.println("-----------------------------------------");
        System.out.println("Host : " + config.getHost());
        System.out.println("Port : " + config.getPort());
        System.out.println("Docs : " + config.getDocsFolder() + "/");
        System.out.println("");
        System.out.println("Markdown files : " + docs.size());
        System.out.println("");
        System.out.println("Server started.");
        System.out.println("-----------------------------------------");
    }

    public void stopServer() {
        stop();
    }
}
