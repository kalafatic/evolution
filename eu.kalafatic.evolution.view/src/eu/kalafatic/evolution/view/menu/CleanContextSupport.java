package eu.kalafatic.evolution.view.menu;

import java.util.Map;

import org.eclipse.core.commands.Command;
import org.eclipse.core.commands.ParameterizedCommand;
import org.eclipse.jface.action.Action;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.commands.ICommandService;
import org.eclipse.ui.handlers.IHandlerService;

import eu.kalafatic.evolution.controller.clean.CleanScope;
import eu.kalafatic.evolution.model.orchestration.ChatSession;
import eu.kalafatic.evolution.model.orchestration.EvoProject;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;
import eu.kalafatic.evolution.view.handlers.CleanHandler;

/**
 * Scope mapping and action helpers shared by RCP menus, the global context menu
 * and compact CLEAN context menus. Mapping follows the required context scopes:
 * Session/chat → CLEAN SESSIONS, Project → CLEAN PROJECTS, Repository →
 * CLEAN REPOSITORIES, EVO model → CLEAN EVO MODELS, Global → CLEAN ALL.
 */
public final class CleanContextSupport {

    private CleanContextSupport() {
    }

    public static CleanScope scopeForContext(Object selected, String activePartId) {
        String part = activePartId == null ? "" : activePartId.toLowerCase();
        if (selected != null) {
            if (selected instanceof ChatSession) {
                return CleanScope.SESSIONS_CHATS;
            }
            if (selected instanceof EvoProject || selected instanceof Orchestrator
                    || selected instanceof org.eclipse.core.resources.IProject) {
                return CleanScope.PROJECTS;
            }
            String className = selected.getClass().getSimpleName().toLowerCase();
            String text = String.valueOf(selected).toLowerCase();
            if (className.contains("modelrow")
                    || className.contains("aiprovider")
                    || className.contains("evomodel")) {
                return CleanScope.EVO_MODELS;
            }
            if (className.contains("repository") || className.contains("evorepository")
                    || text.contains("/.git") || text.contains("\\.git")) {
                return CleanScope.REPOSITORIES;
            }
            if (className.contains("chat") || className.contains("session")
                    || className.contains("message")) {
                return CleanScope.SESSIONS_CHATS;
            }
            if (className.contains("project")) {
                return CleanScope.PROJECTS;
            }
        }
        if (part.contains("model")) {
            return CleanScope.EVO_MODELS;
        }
        if (part.contains("aichat") || part.contains("aioutput")
                || part.contains("chat")) {
            return CleanScope.SESSIONS_CHATS;
        }
        return CleanScope.GLOBAL;
    }

    public static String labelForScope(CleanScope scope) {
        if (scope == null) {
            return "CLEAN ALL";
        }
        return switch (scope) {
            case GLOBAL -> "CLEAN ALL";
            case SESSIONS_CHATS -> "CLEAN SESSIONS";
            case PROJECTS -> "CLEAN PROJECTS";
            case REPOSITORIES -> "CLEAN REPOSITORIES";
            case EVO_MODELS -> "CLEAN EVO MODELS";
            case SETTINGS -> "CLEAN SETTINGS";
        };
    }

    public static Action action(String label, CleanScope scope) {
        Action action = new Action(label) {
            @Override
            public void run() {
                runClean(scope);
            }
        };
        action.setId("eu.kalafatic.evolution.view.clean.action."
                + (scope == null ? "GLOBAL" : scope.name()));
        action.setToolTipText("Preview unified CLEAN (" + label
                + "); explicit confirmation is required before deletion.");
        return action;
    }

    public static Action manifestBrowserAction() {
        Action action = new Action("CLEAN Manifests…") {
            @Override
            public void run() {
                runManifests();
            }
        };
        action.setId("eu.kalafatic.evolution.view.clean.manifests.action");
        return action;
    }

    /** Executes a command carrying the CLEAN scope parameter. */
    public static boolean executeCommand(IWorkbenchWindow window, String commandId,
            CleanScope scope) throws Exception {
        if (window == null) {
            return false;
        }
        IHandlerService handlerService = window.getService(IHandlerService.class);
        ICommandService commandService = window.getService(ICommandService.class);
        if (handlerService == null || commandService == null) {
            return false;
        }
        Command command = commandService.getCommand(commandId);
        if (command == null) {
            return false;
        }
        java.util.Map<String, String> parameters = scope == null
                ? Map.of() : Map.of(CleanHandler.PARAM_SCOPE, scope.name());
        ParameterizedCommand parameterized = ParameterizedCommand.generateCommand(
                command, parameters);
        handlerService.executeCommand(parameterized, null);
        return true;
    }

    public static void runClean(CleanScope scope) {
        CleanScope effective = scope == null ? CleanScope.GLOBAL : scope;
        try {
            IWorkbenchWindow window = PlatformUI.getWorkbench()
                    .getActiveWorkbenchWindow();
            if (window == null) {
                return;
            }
            if (executeCommand(window, CleanHandler.COMMAND_ID, effective)) {
                return;
            }
            IHandlerService handlerService = window.getService(IHandlerService.class);
            if (handlerService != null) {
                return;
            }
            Shell shell = window.getShell();
            eu.kalafatic.evolution.controller.clean.UnifiedCleanService service =
                    eu.kalafatic.evolution.controller.clean.UnifiedCleanService
                            .getInstance();
            if (service != null) {
                org.eclipse.jface.dialogs.MessageDialog.openInformation(shell,
                        "CLEAN preview",
                        "Unified CLEAN service is ready for scope " + effective.name()
                                + ". Open the CLEAN command from the main menu to run "
                                + "the interactive preview.");
            }
        } catch (Exception e) {
            Shell shell = PlatformUI.getWorkbench().getActiveWorkbenchWindow() == null
                    ? null
                    : PlatformUI.getWorkbench().getActiveWorkbenchWindow().getShell();
            if (shell != null) {
                org.eclipse.jface.dialogs.MessageDialog.openError(shell,
                        "CLEAN failed", e.getMessage() == null
                                ? e.getClass().getSimpleName() : e.getMessage());
            }
        }
    }

    private static void runManifests() {
        try {
            IWorkbenchWindow window = PlatformUI.getWorkbench()
                    .getActiveWorkbenchWindow();
            if (window == null) {
                return;
            }
            if (!executeCommand(window, CleanHandler.COMMAND_MANIFESTS_ID, null)) {
                IHandlerService handlerService = window.getService(IHandlerService.class);
                if (handlerService != null) {
                    handlerService.executeCommand(CleanHandler.COMMAND_MANIFESTS_ID, null);
                }
            }
        } catch (Exception e) {
            Shell shell = PlatformUI.getWorkbench().getActiveWorkbenchWindow() == null
                    ? null
                    : PlatformUI.getWorkbench().getActiveWorkbenchWindow().getShell();
            if (shell != null) {
                org.eclipse.jface.dialogs.MessageDialog.openError(shell,
                        "CLEAN manifests", e.getMessage());
            }
        }
    }
}
