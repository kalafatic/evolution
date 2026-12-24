package eu.kalafatic.evolution.controller.tests.clean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import org.eclipse.core.runtime.Platform;
import org.eclipse.jface.action.MenuManager;
import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.json.JSONObject;
import org.junit.Test;
import org.osgi.framework.Bundle;

import eu.kalafatic.evolution.controller.clean.CleanScope;
import eu.kalafatic.evolution.controller.contextual.ContextualAction;
import eu.kalafatic.evolution.controller.contextual.ContextualActionIds;
import eu.kalafatic.evolution.controller.contextual.ContextualActionRegistry;
import eu.kalafatic.evolution.controller.contextual.ContextualSelection;
import eu.kalafatic.evolution.controller.contextual.DefaultContextualActionRegistry;
import eu.kalafatic.evolution.controller.contextual.EvoContextualActions;
import eu.kalafatic.evolution.controller.harness.ConnectedApplicationRegistry;
import eu.kalafatic.evolution.model.orchestration.AIProvider;
import eu.kalafatic.evolution.model.orchestration.ChatSession;
import eu.kalafatic.evolution.model.orchestration.EvoProject;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;
import eu.kalafatic.evolution.view.menu.CleanContextSupport;
import eu.kalafatic.evolution.view.menu.EvoGlobalContextMenuManager;

/**
 * Verifies the RCP and Web CLEAN surfaces actually ship and that context menus
 * map Session/Chat → CLEAN SESSIONS, Project → CLEAN PROJECTS, Repository →
 * CLEAN REPOSITORIES, EVO model → CLEAN EVO MODELS and Global → CLEAN ALL.
 */
public class CleanUiIntegrationTest {

    private static String read(Bundle bundle, String path) throws Exception {
        assertNotNull("bundle must be present", bundle);
        java.net.URL url = bundle.getEntry(path);
        assertNotNull("resource not found: " + path, url);
        try (InputStream in = url.openStream();
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            return reader.lines().collect(Collectors.joining("\n"));
        }
    }

    @Test
    public void rcpPluginDeclaresCleanMenuToolbarContextMenusAndHandlers()
            throws Exception {
        Bundle view = Platform.getBundle("eu.kalafatic.evolution.view");
        String pluginXml = read(view, "plugin.xml");
        // Main menu and toolbar CLEAN entries are built once programmatically in
        // ApplicationActionBarAdvisor; plugin.xml must not duplicate them (which made
        // every CLEAN menu item appear twice). The popup context CLEAN submenu remains.
        assertFalse("plugin.xml must not duplicate the programmatic main CLEAN menu",
                pluginXml.contains("id=\"eu.kalafatic.evolution.menu.clean\""));
        assertFalse("plugin.xml must not duplicate the programmatic CLEAN toolbar action",
                pluginXml.contains("toolbar:org.eclipse.ui.main.toolbar"));
        assertTrue(pluginXml.contains("label=\"CLEAN\""));
        assertTrue(pluginXml.contains("commandId=\"eu.kalafatic.evolution.view.clean\""));
        assertTrue(pluginXml.contains(
                "commandId=\"eu.kalafatic.evolution.view.cleanManifests\""));
        assertTrue(pluginXml.contains("label=\"CLEAN ALL\""));
        assertTrue(pluginXml.contains("label=\"CLEAN SESSIONS\""));
        assertEquals("CLEAN SESSIONS menu item must appear once in plugin.xml",
                1, countOccurrences(pluginXml, "label=\"CLEAN SESSIONS\""));
        assertTrue(pluginXml.contains("label=\"CLEAN PROJECTS\""));
        assertTrue(pluginXml.contains("label=\"CLEAN REPOSITORIES\""));
        assertTrue(pluginXml.contains("label=\"CLEAN EVO MODELS\""));
        assertTrue(pluginXml.contains("eu.kalafatic.evolution.view.contextMenu.clean"));
        assertTrue(pluginXml.contains(
                "class=\"eu.kalafatic.evolution.view.handlers.CleanHandler\""));
        assertTrue(pluginXml.contains(
                "class=\"eu.kalafatic.evolution.view.handlers.CleanManifestHandler\""));
        assertEquals("eu.kalafatic.evolution.view.clean",
                eu.kalafatic.evolution.view.handlers.CleanHandler.COMMAND_ID);
        assertEquals("eu.kalafatic.evolution.view.cleanManifests",
                eu.kalafatic.evolution.view.handlers.CleanHandler.COMMAND_MANIFESTS_ID);
    }

    @Test
    public void webCleanPageJsAndNavigationShipWithExpectedTableAndApi()
            throws Exception {
        Bundle controller = Platform.getBundle("eu.kalafatic.evolution.controller");
        String base = "eu/kalafatic/evolution/controller/orchestration/";
        String cleanHtml = read(controller, base + "clean.html");
        assertTrue(cleanHtml.contains("<th>Application</th>"));
        assertTrue(cleanHtml.contains("<th>Category</th>"));
        assertTrue(cleanHtml.contains("<th>Found</th>"));
        assertTrue(cleanHtml.contains("<th>Retained</th>"));
        assertTrue(cleanHtml.contains("<th>To delete</th>"));
        assertTrue(cleanHtml.contains("<th>Blocked</th>"));
        assertTrue(cleanHtml.contains("<th>Excluded</th>"));
        assertTrue(cleanHtml.contains("<th>Status</th>"));
        assertTrue(cleanHtml.contains("clean-scope"));
        assertTrue(cleanHtml.contains("CLEAN SESSIONS"));
        assertTrue(cleanHtml.contains("CLEAN PROJECTS"));
        assertTrue(cleanHtml.contains("CLEAN REPOSITORIES"));
        assertTrue(cleanHtml.contains("CLEAN EVO MODELS"));
        assertTrue(cleanHtml.contains("CLEAN ALL"));
        String cleanJs = read(controller, base + "clean.js");
        assertTrue(cleanJs.contains("/api/v1/clean/preview"));
        assertTrue(cleanJs.contains("/api/v1/clean/execute"));
        assertTrue(cleanJs.contains("/api/v1/clean/manifests"));
        assertTrue(cleanJs.contains("confirm: true"));
        assertTrue(cleanJs.contains("planHash"));
        assertTrue(cleanJs.contains("Explicit confirmation is required"));
        assertTrue(cleanJs.contains("contextmenu"));
        String chat = read(controller, base + "chat.html");
        assertTrue(chat.contains("href=\"/clean\""));
        assertTrue(chat.contains("CLEAN Sessions"));
        String index = read(controller, base + "index.html");
        assertTrue(index.contains("href=\"/clean\""));
        String forge = read(controller, base + "forge.html");
        assertTrue(forge.contains("href=\"/clean\""));
        Bundle servers = Platform.getBundle("eu.kalafatic.evolution.servers");
        if (servers != null) {
            String dashboard = read(servers,
                    "eu/kalafatic/evolution/servers/web/dashboard.html");
            assertTrue(dashboard.contains("href=\"/clean\""));
            assertTrue(dashboard.contains("CLEAN"));
        }
    }

    @Test
    public void contextScopesMapToRequiredCleanActions() {
        ChatSession chat = OrchestrationFactory.eINSTANCE.createChatSession();
        assertEquals(CleanScope.SESSIONS_CHATS,
                CleanContextSupport.scopeForContext(chat, "aiChatPage"));
        EvoProject project = OrchestrationFactory.eINSTANCE.createEvoProject();
        assertEquals(CleanScope.PROJECTS,
                CleanContextSupport.scopeForContext(project, "navigator"));
        AIProvider model = OrchestrationFactory.eINSTANCE.createAIProvider();
        assertEquals(CleanScope.EVO_MODELS,
                CleanContextSupport.scopeForContext(model, "properties"));
        Object repository = new Object() {
            @Override
            public String toString() {
                return "/home/user/git/repository/.git";
            }
        };
        assertEquals(CleanScope.REPOSITORIES,
                CleanContextSupport.scopeForContext(repository, "navigator"));
        assertEquals(CleanScope.GLOBAL,
                CleanContextSupport.scopeForContext(null, "unknownPart"));
        assertEquals("CLEAN SESSIONS",
                CleanContextSupport.labelForScope(CleanScope.SESSIONS_CHATS));
        assertEquals("CLEAN PROJECTS",
                CleanContextSupport.labelForScope(CleanScope.PROJECTS));
        assertEquals("CLEAN REPOSITORIES",
                CleanContextSupport.labelForScope(CleanScope.REPOSITORIES));
        assertEquals("CLEAN EVO MODELS",
                CleanContextSupport.labelForScope(CleanScope.EVO_MODELS));
        assertEquals("CLEAN ALL",
                CleanContextSupport.labelForScope(CleanScope.GLOBAL));
    }

    @Test
    public void contextualActionsExposeCleanPreviewForFamilyObjects() {
        ContextualActionRegistry registry = new DefaultContextualActionRegistry();
        EvoContextualActions.install(registry, ConnectedApplicationRegistry.hermetic());
        ContextualSelection session = ContextualSelection.builder("EVO", "WEB",
                "session").object("s1", "Session").build();
        assertTrue(hasAction(registry.resolve(session),
                ContextualActionIds.CLEAN_SESSIONS));
        ContextualSelection project = ContextualSelection.builder("EVO", "WEB",
                "project").object("p1", "Project").build();
        assertTrue(hasAction(registry.resolve(project),
                ContextualActionIds.CLEAN_PROJECTS));
        ContextualSelection repo = ContextualSelection.builder("EVO", "WEB",
                "repository").object("r1", "Repo").build();
        assertTrue(hasAction(registry.resolve(repo),
                ContextualActionIds.CLEAN_REPOSITORIES));
        ContextualSelection model = ContextualSelection.builder("EVO", "WEB",
                "evo-model").object("m1", "Model").build();
        assertTrue(hasAction(registry.resolve(model),
                ContextualActionIds.CLEAN_EVO_MODELS));
    }

    @Test
    public void rcpGlobalContextMenuContainsCleanSubmenu() {
        Display display = Display.getDefault();
        if (display == null) {
            return;
        }
        display.syncExec(() -> {
            Shell shell = new Shell(display);
            Text text = new Text(shell, SWT.MULTI);
            EvoGlobalContextMenuManager manager = EvoGlobalContextMenuManager.getInstance();
            MenuManager menu = new MenuManager();
            Event event = new Event();
            event.widget = text;
            manager.fillGlobalContextMenu(menu, text, event);
            assertNotNull("Global context menu must include CLEAN submenu",
                    menu.find("evo_clean_menu"));
            assertNotNull("Global context menu must keep CLEAN section marker",
                    menu.find("CLEAN"));
            shell.dispose();
        });
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    @Test
    public void cleanDetailsTextIsBoundedBeforeSwtLayout() {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            huge.append("preview line ").append(i)
                    .append(" a very long location/reason value for layout safety\n");
        }
        String bounded = eu.kalafatic.evolution.view.handlers.CleanHandler
                .boundedDetails(huge.toString());
        assertTrue("bounded preview text must stay under char cap",
                bounded.length() <= eu.kalafatic.evolution.view.handlers.CleanHandler
                        .MAX_DETAIL_CHARS + 200);
        assertTrue("bounded preview text must disclose truncation",
                bounded.contains("display truncated"));
        String small = "scope=GLOBAL\noperation=clean-1";
        assertEquals(small, eu.kalafatic.evolution.view.handlers.CleanHandler
                .boundedDetails(small));
    }

    private static boolean hasAction(List<ContextualAction> actions, String id) {
        for (ContextualAction action : actions) {
            if (id.equals(action.actionId())) {
                return true;
            }
        }
        return false;
    }
}
