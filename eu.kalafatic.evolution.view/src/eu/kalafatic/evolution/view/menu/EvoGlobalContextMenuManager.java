package eu.kalafatic.evolution.view.menu;

import java.util.List;
import org.eclipse.jface.action.Action;
import org.eclipse.jface.action.IMenuManager;
import org.eclipse.jface.action.MenuManager;
import org.eclipse.jface.action.Separator;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Listener;
import org.eclipse.swt.widgets.Menu;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.eclipse.swt.widgets.Widget;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchPart;
import org.eclipse.ui.PlatformUI;

import eu.kalafatic.evolution.controller.log.Log;
import eu.kalafatic.evolution.controller.manager.OrchestrationStatusManager;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.controller.orchestration.llm.LlmRouter;
import eu.kalafatic.evolution.model.orchestration.ForgeSession;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;
import eu.kalafatic.evolution.view.editors.MultiPageEditor;
import eu.kalafatic.evolution.view.workbench.EvoDesktopLauncher;

/**
 * Global EVO Context Menu Manager.
 * Installs a global display filter intercepting right clicks (SWT.MenuDetect) everywhere across the RCP app.
 */
public class EvoGlobalContextMenuManager {

    private static final EvoGlobalContextMenuManager INSTANCE = new EvoGlobalContextMenuManager();
    private boolean installed = false;
    private Listener menuDetectFilter;

    private EvoGlobalContextMenuManager() {}

    public static EvoGlobalContextMenuManager getInstance() {
        return INSTANCE;
    }

    /**
     * Installs the global menu detector on the default Display.
     */
    public synchronized void install() {
        if (installed) {
            return;
        }

        Display display = Display.getDefault();
        if (display == null || display.isDisposed()) {
            return;
        }

        menuDetectFilter = new Listener() {
            @Override
            public void handleEvent(Event event) {
                if (event.type == SWT.MenuDetect) {
                    onMenuDetect(event);
                }
            }
        };

        display.addFilter(SWT.MenuDetect, menuDetectFilter);
        installed = true;
        Log.log("[EVO_MENU] Global EVO Context Menu Manager installed successfully.");
    }

    public synchronized void uninstall() {
        if (!installed) {
            return;
        }
        Display display = Display.getDefault();
        if (display != null && !display.isDisposed() && menuDetectFilter != null) {
            display.removeFilter(SWT.MenuDetect, menuDetectFilter);
        }
        installed = false;
    }

    private void onMenuDetect(Event event) {
        Widget widget = event.widget;
        if (!(widget instanceof Control)) {
            return;
        }

        Control control = (Control) widget;
        Shell shell = control.getShell();
        if (shell == null || shell.isDisposed()) {
            return;
        }

        IWorkbenchPart activePart = getActivePart();
        String partName = (activePart != null) ? activePart.getTitle() : "Workbench";
        Log.log("[EVO_CONTEXT_MENU] part=" + partName + " control=" + control.getClass().getSimpleName());

        Menu existingMenu = control.getMenu();
        if (existingMenu != null && !existingMenu.isDisposed()) {
            IMenuManager menuMgr = findMenuManager(control, existingMenu);
            if (menuMgr != null) {
                // Attach listener to existing JFace MenuManager to merge EVO context actions alongside default actions
                attachEvoMenuListener(menuMgr, control);
            } else {
                // Attach SWT menu listener to existing SWT Menu to append EVO context actions
                attachEvoSwtMenuListener(existingMenu, control);
            }
            // Do NOT suppress native/default menu - allow standard context menu to be shown
            event.doit = true;
            return;
        }

        // If no existing context menu, create and show standalone EVO context menu
        MenuManager menuMgr = new MenuManager("#EvoGlobalContextMenu");
        menuMgr.setRemoveAllWhenShown(true);
        menuMgr.addMenuListener(manager -> fillGlobalContextMenu(manager, control, event));

        Menu menu = menuMgr.createContextMenu(shell);
        menu.addMenuListener(new org.eclipse.swt.events.MenuAdapter() {
            @Override
            public void menuHidden(org.eclipse.swt.events.MenuEvent e) {
                shell.getDisplay().asyncExec(() -> {
                    if (!menu.isDisposed()) {
                        menu.dispose();
                    }
                    menuMgr.dispose();
                });
            }
        });

        Point mouseLoc = new Point(event.x, event.y);
        menu.setLocation(mouseLoc);
        menu.setVisible(true);

        // Suppress native popup since no standard menu existed and standalone EVO menu was created
        event.doit = false;
    }

    public IMenuManager findMenuManager(Control control, Menu menu) {
        if (menu != null && !menu.isDisposed()) {
            Object data = menu.getData();
            if (data instanceof IMenuManager) {
                return (IMenuManager) data;
            }
            Object mgrData = menu.getData("org.eclipse.jface.action.MenuManager");
            if (mgrData instanceof IMenuManager) {
                return (IMenuManager) mgrData;
            }
        }
        if (control != null && !control.isDisposed()) {
            Object data = control.getData();
            if (data instanceof IMenuManager) {
                return (IMenuManager) data;
            }
            Object mgrData = control.getData("org.eclipse.jface.action.MenuManager");
            if (mgrData instanceof IMenuManager) {
                return (IMenuManager) mgrData;
            }
        }
        return null;
    }

    private void attachEvoMenuListener(IMenuManager manager, Control control) {
        if (Boolean.TRUE.equals(control.getData("EVO_MENU_LISTENER_ADDED"))) {
            return;
        }
        control.setData("EVO_MENU_LISTENER_ADDED", Boolean.TRUE);

        manager.addMenuListener(m -> fillEvoContextMenuSection(m, control));
    }

    private void attachEvoSwtMenuListener(Menu menu, Control control) {
        if (Boolean.TRUE.equals(menu.getData("EVO_SWT_LISTENER_ADDED"))) {
            return;
        }
        menu.setData("EVO_SWT_LISTENER_ADDED", Boolean.TRUE);

        menu.addMenuListener(new org.eclipse.swt.events.MenuAdapter() {
            @Override
            public void menuShown(org.eclipse.swt.events.MenuEvent e) {
                fillEvoSwtMenuItems(menu, control);
            }
        });
    }

    private void fillEvoSwtMenuItems(Menu menu, Control control) {
        if (Boolean.TRUE.equals(menu.getData("EVO_SWT_POPULATED"))) {
            return;
        }
        menu.setData("EVO_SWT_POPULATED", Boolean.TRUE);

        MenuManager tempMgr = new MenuManager();
        fillEvoContextMenuSection(tempMgr, control);
        tempMgr.fill(menu, -1);
    }

    /**
     * Appends the EVO platform context section (EVO_SECTION, Process actions, AI smart proposals, Quick navigation)
     * onto an existing MenuManager alongside default/standard context actions.
     */
    public void fillEvoContextMenuSection(IMenuManager manager, Control control) {
        if (manager.find("EVO_SECTION") != null) {
            return;
        }

        manager.add(new Separator("EVO_SECTION"));

        String controlType = (control != null) ? control.getClass().getSimpleName() : "Control";
        IWorkbenchPart activePart = getActivePart();
        String partName = (activePart != null) ? activePart.getTitle() : "Workbench";

        Action headerAction = new Action("EVO Platform [" + partName + " • " + controlType + "]") {};
        headerAction.setEnabled(false);
        manager.add(headerAction);

        // Family UX Standard v1.0: file/folder selections — Copy Path + Open Terminal
        addFileSelectionActions(manager, control);

        manager.add(new Separator("PROCESS"));
        addProcessAndSessionActions(manager, control);

        addCleanActions(manager, control);

        manager.add(new Separator("AI_ASSIST"));
        addAiSmartProposals(manager, control);

        manager.add(new Separator("NAVIGATION"));
        addQuickNavigationActions(manager);
    }

    /**
     * Adds the unified CLEAN section to a context menu. All scope actions preview
     * through the single shared UnifiedCleanService; no deletion occurs without
     * explicit confirmation. A context-specific action is ordered first based on
     * the selected object/active part where derivable.
     */
    public void addCleanActions(IMenuManager manager, Control control) {
        if (manager.find("evo_clean_menu") != null) {
            return;
        }
        manager.add(new Separator("CLEAN"));
        org.eclipse.jface.action.MenuManager cleanMenu =
                new org.eclipse.jface.action.MenuManager("CLEAN",
                        "evo_clean_menu");
        Object selected = selectedContextObject(control);
        IWorkbenchPart activePart = getActivePart();
        String activePartId = activePart == null || activePart.getSite() == null
                ? null : activePart.getSite().getId();
        eu.kalafatic.evolution.controller.clean.CleanScope contextScope =
                CleanContextSupport.scopeForContext(selected, activePartId);
        if (contextScope != eu.kalafatic.evolution.controller.clean.CleanScope.GLOBAL) {
            cleanMenu.add(CleanContextSupport.action(
                    CleanContextSupport.labelForScope(contextScope), contextScope));
            cleanMenu.add(new Separator());
        }
        cleanMenu.add(CleanContextSupport.action("CLEAN ALL",
                eu.kalafatic.evolution.controller.clean.CleanScope.GLOBAL));
        cleanMenu.add(CleanContextSupport.action("CLEAN SESSIONS",
                eu.kalafatic.evolution.controller.clean.CleanScope.SESSIONS_CHATS));
        cleanMenu.add(CleanContextSupport.action("CLEAN PROJECTS",
                eu.kalafatic.evolution.controller.clean.CleanScope.PROJECTS));
        cleanMenu.add(CleanContextSupport.action("CLEAN REPOSITORIES",
                eu.kalafatic.evolution.controller.clean.CleanScope.REPOSITORIES));
        cleanMenu.add(CleanContextSupport.action("CLEAN EVO MODELS",
                eu.kalafatic.evolution.controller.clean.CleanScope.EVO_MODELS));
        cleanMenu.add(CleanContextSupport.action("CLEAN SETTINGS",
                eu.kalafatic.evolution.controller.clean.CleanScope.SETTINGS));
        cleanMenu.add(new Separator());
        cleanMenu.add(CleanContextSupport.manifestBrowserAction());
        manager.add(cleanMenu);
    }

    private Object selectedContextObject(Control control) {
        if (control instanceof Tree) {
            TreeItem[] selection = ((Tree) control).getSelection();
            if (selection.length > 0 && selection[0].getData() != null) {
                return selection[0].getData();
            }
        } else if (control instanceof Table) {
            TableItem[] selection = ((Table) control).getSelection();
            if (selection.length > 0 && selection[0].getData() != null) {
                return selection[0].getData();
            }
        } else if (control instanceof Combo) {
            Combo combo = (Combo) control;
            String text = combo.getText();
            if (text != null && !text.isBlank()) {
                return text;
            }
        }
        return null;
    }

    /**
     * Main builder populating context menu based on targeted control, session state, and AI proposals.
     */
    public void fillGlobalContextMenu(IMenuManager manager, Control control, Event event) {
        // 1. Context Information Header / Status
        addContextHeader(manager, control);

        manager.add(new Separator("EDITING"));

        // 2. Default Context Actions (Text editing, table/tree selection actions)
        addDefaultEditingActions(manager, control);

        // 2.1 Family UX Standard v1.0: file/folder selections — Copy Path + Open Terminal
        addFileSelectionActions(manager, control);

        manager.add(new Separator("PROCESS"));

        // 3. Global Session & Running Process Actions
        addProcessAndSessionActions(manager, control);

        manager.add(new Separator("CONTEXTUAL"));

        // 3.5 Unified contextual actions (Darwin Family Contextual Action Contract
        //     v1.0): forge-session and connected-harness operations resolved from the
        //     single EVO registry — same ids/domain operations as the web surface.
        addContextualActions(manager);

        addCleanActions(manager, control);

        manager.add(new Separator("AI_ASSIST"));

        // 4. Neural / LLM Smart Proposals
        addAiSmartProposals(manager, control);

        manager.add(new Separator("NAVIGATION"));

        // 5. Workbench Page / View Quick Navigation
        addQuickNavigationActions(manager);
    }

    private void addContextualActions(IMenuManager manager) {
        try {
            eu.kalafatic.evolution.controller.contextual.ContextualActionRegistry registry =
                    eu.kalafatic.evolution.controller.contextual.EvoContextualRegistry
                            .getInstance();
            eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager
                    forgeManager =
                    eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager
                            .getInstance();
            String sessionId = forgeManager.getActiveTrainingSessionId();
            java.util.List<eu.kalafatic.evolution.model.orchestration.ForgeSession>
                    sessions = forgeManager.getSessions();
            if ((sessionId == null || sessionId.isBlank()) && !sessions.isEmpty()) {
                sessionId = sessions.get(0).getSessionId();
            }
            if (sessionId == null || sessionId.isBlank()) {
                return;
            }
            final String targetSessionId = sessionId;
            eu.kalafatic.evolution.controller.contextual.ContextualSelection selection =
                    eu.kalafatic.evolution.controller.contextual.ContextualSelection
                            .builder("EVO", "RCP", "session")
                            .object(targetSessionId, "Forge Session").build();
            java.util.List<eu.kalafatic.evolution.controller.contextual.ContextualAction>
                    actions = registry.resolve(selection);
            if (actions.isEmpty()) {
                return;
            }
            MenuManager submenu = new MenuManager("Forge Session Actions",
                    "ctx_forge_session");
            String currentGroup = null;
            for (eu.kalafatic.evolution.controller.contextual.ContextualAction action
                    : actions) {
                String group = action.descriptor().group();
                if (!group.equals(currentGroup)) {
                    if (currentGroup != null) {
                        submenu.add(new org.eclipse.jface.action.Separator());
                    }
                    currentGroup = group;
                }
                final eu.kalafatic.evolution.controller.contextual.ContextualAction
                        capturedAction = action;
                Action jfaceAction = new Action(action.descriptor().label()) {
                    @Override
                    public void run() {
                        eu.kalafatic.evolution.controller.contextual.ContextualExecutionResult
                                result = registry.executeResolved(capturedAction, selection);
                        if (!result.ok()) {
                            org.eclipse.swt.widgets.Shell shell =
                                    org.eclipse.swt.widgets.Display.getDefault() != null
                                            ? org.eclipse.swt.widgets.Display.getDefault()
                                                    .getActiveShell()
                                            : null;
                            if (shell != null) {
                                org.eclipse.jface.dialogs.MessageDialog.openError(shell,
                                        capturedAction.descriptor().label(),
                                        result.message());
                            }
                        }
                    }
                };
                jfaceAction.setId(action.actionId());
                jfaceAction.setEnabled(action.enabled());
                jfaceAction.setToolTipText(action.descriptor().description()
                        + (action.enabled() ? "" : " — " + action.disabledReason()));
                submenu.add(jfaceAction);
            }
            manager.add(submenu);
        } catch (Exception e) {
            System.err.println("[EVO] Contextual menu section skipped: " + e.getMessage());
        }
    }

    private void addContextHeader(IMenuManager manager, Control control) {
        String controlType = control.getClass().getSimpleName();
        IWorkbenchPart activePart = getActivePart();
        String partName = (activePart != null) ? activePart.getTitle() : "Workbench";

        Action headerAction = new Action("EVO Platform [" + partName + " • " + controlType + "]") {};
        headerAction.setEnabled(false);
        manager.add(headerAction);
    }

    private void addDefaultEditingActions(IMenuManager manager, Control control) {
        if (control instanceof Text) {
            Text text = (Text) control;
            String sel = text.getSelectionText();

            Action cutAction = new Action("Cut") {
                @Override public void run() { text.cut(); }
            };
            cutAction.setEnabled(!sel.isEmpty() && text.getEditable());

            Action copyAction = new Action("Copy") {
                @Override public void run() { text.copy(); }
            };
            copyAction.setEnabled(!sel.isEmpty());

            Action pasteAction = new Action("Paste") {
                @Override public void run() { text.paste(); }
            };
            pasteAction.setEnabled(text.getEditable());

            Action selectAllAction = new Action("Select All") {
                @Override public void run() { text.selectAll(); }
            };

            manager.add(cutAction);
            manager.add(copyAction);
            manager.add(pasteAction);
            manager.add(selectAllAction);

        } else if (control instanceof StyledText) {
            StyledText st = (StyledText) control;
            String sel = st.getSelectionText();

            Action cutAction = new Action("Cut") {
                @Override public void run() { st.cut(); }
            };
            cutAction.setEnabled(!sel.isEmpty() && st.getEditable());

            Action copyAction = new Action("Copy") {
                @Override public void run() { st.copy(); }
            };
            copyAction.setEnabled(!sel.isEmpty());

            Action pasteAction = new Action("Paste") {
                @Override public void run() { st.paste(); }
            };
            pasteAction.setEnabled(st.getEditable());

            Action selectAllAction = new Action("Select All") {
                @Override public void run() { st.selectAll(); }
            };

            manager.add(cutAction);
            manager.add(copyAction);
            manager.add(pasteAction);
            manager.add(selectAllAction);

        } else if (control instanceof Combo) {
            Combo combo = (Combo) control;
            Action clearAction = new Action("Clear Selection") {
                @Override public void run() { combo.deselectAll(); }
            };
            manager.add(clearAction);

        } else if (control instanceof Table) {
            Table table = (Table) control;
            TableItem[] selection = table.getSelection();

            Action copyRowAction = new Action("Copy Selected Row(s)") {
                @Override
                public void run() {
                    StringBuilder sb = new StringBuilder();
                    for (TableItem item : selection) {
                        int cols = table.getColumnCount();
                        if (cols > 0) {
                            for (int c = 0; c < cols; c++) {
                                if (c > 0) sb.append("\t");
                                sb.append(item.getText(c));
                            }
                        } else {
                            sb.append(item.getText());
                        }
                        sb.append("\n");
                    }
                    if (sb.length() > 0) {
                        org.eclipse.swt.dnd.Clipboard cb = new org.eclipse.swt.dnd.Clipboard(control.getDisplay());
                        cb.setContents(new Object[]{sb.toString()}, new org.eclipse.swt.dnd.Transfer[]{org.eclipse.swt.dnd.TextTransfer.getInstance()});
                        cb.dispose();
                    }
                }
            };
            copyRowAction.setEnabled(selection.length > 0);

            Action selectAllTableAction = new Action("Select All Rows") {
                @Override public void run() { table.selectAll(); }
            };

            manager.add(copyRowAction);
            manager.add(selectAllTableAction);

        } else if (control instanceof Tree) {
            Tree tree = (Tree) control;
            TreeItem[] selection = tree.getSelection();

            Action copyTreeItemAction = new Action("Copy Tree Node Text") {
                @Override
                public void run() {
                    StringBuilder sb = new StringBuilder();
                    for (TreeItem item : selection) {
                        sb.append(item.getText()).append("\n");
                    }
                    if (sb.length() > 0) {
                        org.eclipse.swt.dnd.Clipboard cb = new org.eclipse.swt.dnd.Clipboard(control.getDisplay());
                        cb.setContents(new Object[]{sb.toString()}, new org.eclipse.swt.dnd.Transfer[]{org.eclipse.swt.dnd.TextTransfer.getInstance()});
                        cb.dispose();
                    }
                }
            };
            copyTreeItemAction.setEnabled(selection.length > 0);
            manager.add(copyTreeItemAction);

        } else {
            // Generic control
            Action refreshAction = new Action("Refresh Control") {
                @Override public void run() { control.redraw(); }
            };
            manager.add(refreshAction);
        }
    }

    /**
     * Family UX Standard v1.0: adds a small file/folder selection section
     * ("Copy Path", "Open Terminal") when the targeted tree/table widget
     * selection contains a resource (IFile/IFolder/IResource) or a
     * Project/File object with a real filesystem path. The section is skipped
     * entirely when no path can be derived.
     */
    private void addFileSelectionActions(IMenuManager manager, Control control) {
        if (manager.find("EVO_FILE_SECTION") != null) {
            return;
        }
        if (!(control instanceof Tree) && !(control instanceof Table)) {
            return;
        }

        String path = null;
        String directory = null;
        if (control instanceof Tree) {
            for (TreeItem item : ((Tree) control).getSelection()) {
                path = EvoDesktopLauncher.pathFor(item.getData());
                directory = EvoDesktopLauncher.directoryFor(item.getData());
                if (path != null) {
                    break;
                }
            }
        } else {
            for (TableItem item : ((Table) control).getSelection()) {
                path = EvoDesktopLauncher.pathFor(item.getData());
                directory = EvoDesktopLauncher.directoryFor(item.getData());
                if (path != null) {
                    break;
                }
            }
        }

        if (path == null) {
            // Only add the section when a real filesystem path can be derived
            return;
        }
        final String finalPath = path;
        final String finalDirectory = (directory != null) ? directory : path;

        manager.add(new Separator("EVO_FILE_SECTION"));

        Action copyPathAction = new Action("Copy Path") {
            @Override
            public void run() {
                org.eclipse.swt.dnd.Clipboard cb = new org.eclipse.swt.dnd.Clipboard(control.getDisplay());
                cb.setContents(new Object[]{finalPath}, new org.eclipse.swt.dnd.Transfer[]{org.eclipse.swt.dnd.TextTransfer.getInstance()});
                cb.dispose();
            }
        };
        manager.add(copyPathAction);

        Action openTerminalAction = new Action("Open Terminal") {
            @Override
            public void run() {
                EvoDesktopLauncher.openTerminalIn(finalDirectory);
            }
        };
        manager.add(openTerminalAction);
    }

    private void addProcessAndSessionActions(IMenuManager manager, Control control) {
        // Query active sessions and processes
        ForgeSession activeForgeSession = ForgeSessionManager.getInstance().findDefaultSession();
        List<ForgeSession> allSessions = ForgeSessionManager.getInstance().getSessions();

        // 1. Finish Forging Action
        Action finishForgingAction = new Action("🏁 Finish Forging Session") {
            @Override
            public void run() {
                try {
                    String sid = (activeForgeSession != null) ? activeForgeSession.getSessionId() : "active";
                    ForgeSessionManager.getInstance().updateUiState(sid, "requestStop", true);
                    MessageDialog.openInformation(control.getShell(), "Finish Forging", "Finish training requested for session: " + sid + ". Exporting model artifacts...");
                } catch (Exception e) {
                    MessageDialog.openError(control.getShell(), "Error", "Failed to trigger finish forging: " + e.getMessage());
                }
            }
        };
        finishForgingAction.setEnabled(activeForgeSession != null || !allSessions.isEmpty());
        manager.add(finishForgingAction);

        // 2. Show Progress & Telemetry
        Action showProgressAction = new Action("📊 Show Session Telemetry & Progress") {
            @Override
            public void run() {
                StringBuilder info = new StringBuilder("Active EVO Sessions & Running Processes:\n\n");
                for (ForgeSession s : allSessions) {
                    info.append("• Session: ").append(s.getName()).append(" (ID: ").append(s.getSessionId()).append(")\n");
                    if (s.getStatus() != null) {
                        info.append("  Status: ").append(s.getStatus()).append("\n");
                    }
                }
                String statusMsg = OrchestrationStatusManager.getInstance().toString();
                if (statusMsg != null && !statusMsg.isEmpty()) {
                    info.append("\nOrchestration Status:\n").append(statusMsg);
                }
                MessageDialog.openInformation(control.getShell(), "EVO Session & Process Status", info.toString());
            }
        };
        manager.add(showProgressAction);

        // 3. Active Session Details Dialog
        Action sessionDetailsAction = new Action("ℹ️ View Active Session Details...") {
            @Override
            public void run() {
                if (activeForgeSession != null) {
                    MessageDialog.openInformation(control.getShell(), "Forge Session Details",
                        "Session Name: " + activeForgeSession.getName() +
                        "\nSession ID: " + activeForgeSession.getSessionId() +
                        "\nCreated At: " + activeForgeSession.getCreatedAt() +
                        "\nStatus: " + activeForgeSession.getStatus());
                } else if (!allSessions.isEmpty()) {
                    ForgeSession first = allSessions.get(0);
                    MessageDialog.openInformation(control.getShell(), "Forge Session Details",
                        "Session Name: " + first.getName() +
                        "\nSession ID: " + first.getSessionId() +
                        "\nCreated At: " + first.getCreatedAt());
                } else {
                    MessageDialog.openInformation(control.getShell(), "Session Details", "No active Forge session currently loaded.");
                }
            }
        };
        manager.add(sessionDetailsAction);

        // 4. Cancel / Stop Active Self-Dev Process
        Action stopProcessAction = new Action("⛔ Stop Active Self-Dev Process") {
            @Override
            public void run() {
                try {
                    Orchestrator orchestrator = getActiveOrchestrator();
                    if (orchestrator != null && orchestrator.getSelfDevSession() != null) {
                        orchestrator.getSelfDevSession().getIterations().clear();
                        MessageDialog.openInformation(control.getShell(), "Self-Dev Process", "Self-Dev session stopped.");
                    } else {
                        MessageDialog.openInformation(control.getShell(), "Self-Dev Process", "No active Self-Dev session process running.");
                    }
                } catch (Exception e) {
                    MessageDialog.openError(control.getShell(), "Error", "Failed to stop Self-Dev process: " + e.getMessage());
                }
            }
        };
        manager.add(stopProcessAction);
    }

    private void addAiSmartProposals(IMenuManager manager, Control control) {
        MenuManager aiSubmenu = new MenuManager("🧠 AI Smart Assistance", "ai_smart_assistance");

        String selectedText = getSelectedText(control);

        if (selectedText != null && !selectedText.trim().isEmpty()) {
            // Proposals based on text selection
            Action explainAction = new Action("💡 Explain Selection") {
                @Override
                public void run() {
                    executeAiAction(control, "Explain the following text or code:\n\n" + selectedText);
                }
            };

            Action refactorAction = new Action("⚡ Refactor / Optimize Selection") {
                @Override
                public void run() {
                    executeAiAction(control, "Refactor and optimize the following code:\n\n" + selectedText);
                }
            };

            Action summarizeAction = new Action("📝 Summarize Selection") {
                @Override
                public void run() {
                    executeAiAction(control, "Summarize the key points of the following content:\n\n" + selectedText);
                }
            };

            Action createTaskAction = new Action("📋 Generate Task from Selection") {
                @Override
                public void run() {
                    executeAiAction(control, "Create a structured task plan based on this requirement:\n\n" + selectedText);
                }
            };

            aiSubmenu.add(explainAction);
            aiSubmenu.add(refactorAction);
            aiSubmenu.add(summarizeAction);
            aiSubmenu.add(createTaskAction);

        } else {
            // Proposals when no text selection exists
            Action proposeNextAction = new Action("🎯 Propose Next Action for Active View") {
                @Override
                public void run() {
                    IWorkbenchPart part = getActivePart();
                    String partTitle = (part != null) ? part.getTitle() : "Workbench";
                    executeAiAction(control, "Analyze the current workbench view [" + partTitle + "] and propose the best next engineering actions for the user.");
                }
            };

            Action analyzeContextAction = new Action("🔍 Analyze Active Context & Environment") {
                @Override
                public void run() {
                    executeAiAction(control, "Analyze current workspace environment and summarize active project state.");
                }
            };

            aiSubmenu.add(proposeNextAction);
            aiSubmenu.add(analyzeContextAction);
        }

        manager.add(aiSubmenu);
    }

    private void addQuickNavigationActions(IMenuManager manager) {
        MenuManager navSubmenu = new MenuManager("🧭 Quick Navigation", "quick_navigation");

        IWorkbenchPage page = getActivePage();
        if (page != null && page.getActiveEditor() instanceof MultiPageEditor) {
            MultiPageEditor editor = (MultiPageEditor) page.getActiveEditor();

            navSubmenu.add(new Action("💬 AI Chat Page") {
                @Override public void run() { editor.switchToPageIndex(0); }
            });
            navSubmenu.add(new Action("🥞 Task Stack Page") {
                @Override public void run() { editor.switchToPageIndex(1); }
            });
            navSubmenu.add(new Action("📐 Architecture Page") {
                @Override public void run() { editor.switchToPageIndex(2); }
            });
            navSubmenu.add(new Action("⚙️ Development Page") {
                @Override public void run() { editor.switchToPageIndex(3); }
            });
            navSubmenu.add(new Action("🛠️ Properties / Models Page") {
                @Override public void run() { editor.switchToPageIndex(4); }
            });
        }

        manager.add(navSubmenu);
    }

    private String getSelectedText(Control control) {
        if (control instanceof Text) {
            return ((Text) control).getSelectionText();
        } else if (control instanceof StyledText) {
            return ((StyledText) control).getSelectionText();
        }
        return null;
    }

    private void executeAiAction(Control control, String prompt) {
        org.eclipse.core.runtime.jobs.Job job = new org.eclipse.core.runtime.jobs.Job("AI Smart Proposal") {
            @Override
            protected org.eclipse.core.runtime.IStatus run(org.eclipse.core.runtime.IProgressMonitor monitor) {
                try {
                    Orchestrator orchestrator = getActiveOrchestrator();
                    String response;
                    if (orchestrator != null && orchestrator.getOllama() != null && orchestrator.getOllama().getUrl() != null) {
                        response = LlmRouter.getInstance().getLocalProvider().sendRequest(
                            orchestrator, prompt, 0.3f, null, null);
                    } else {
                        response = "AI Smart Proposal Result:\n\nBased on prompt:\n\"" + prompt + "\"\n\nSuggested Actions:\n1. Review active task stack.\n2. Run preflight verification.\n3. Verify model training progress.";
                    }

                    Display.getDefault().asyncExec(() -> {
                        if (!control.isDisposed()) {
                            MessageDialog.openInformation(control.getShell(), "AI Smart Proposal", response);
                        }
                    });

                    return org.eclipse.core.runtime.Status.OK_STATUS;
                } catch (Exception e) {
                    Display.getDefault().asyncExec(() -> {
                        if (!control.isDisposed()) {
                            MessageDialog.openError(control.getShell(), "AI Assistance Failed", "Failed to query AI proposal: " + e.getMessage());
                        }
                    });
                    return new org.eclipse.core.runtime.Status(org.eclipse.core.runtime.IStatus.ERROR, "eu.kalafatic.evolution.view", "AI proposal failed", e);
                }
            }
        };
        job.schedule();
    }

    private IWorkbenchPage getActivePage() {
        try {
            return PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
        } catch (Exception e) {
            return null;
        }
    }

    private IWorkbenchPart getActivePart() {
        IWorkbenchPage page = getActivePage();
        return (page != null) ? page.getActivePart() : null;
    }

    private Orchestrator getActiveOrchestrator() {
        IWorkbenchPage page = getActivePage();
        if (page != null && page.getActiveEditor() instanceof MultiPageEditor) {
            return null; // Orchestrator is managed internally by MultiPageEditor and pages
        }
        return null;
    }
}
