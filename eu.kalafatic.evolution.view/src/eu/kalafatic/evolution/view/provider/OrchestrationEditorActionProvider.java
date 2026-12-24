package eu.kalafatic.evolution.view.provider;

import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IFolder;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.emf.common.util.URI;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.jface.action.Action;
import org.eclipse.jface.action.IMenuManager;
import org.eclipse.jface.action.Separator;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.DoubleClickEvent;
import org.eclipse.jface.viewers.IDoubleClickListener;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.ui.ISharedImages;
import org.eclipse.ui.IWorkbenchActionConstants;
import org.eclipse.ui.ide.IDE;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.actions.ActionFactory;
import org.eclipse.ui.navigator.CommonActionProvider;
import org.eclipse.ui.navigator.ICommonActionConstants;
import org.eclipse.ui.navigator.ICommonActionExtensionSite;
import org.eclipse.ui.navigator.ICommonMenuConstants;
import eu.kalafatic.evolution.model.orchestration.EvoProject;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;
import eu.kalafatic.evolution.model.orchestration.Agent;
import eu.kalafatic.evolution.model.orchestration.Task;
import eu.kalafatic.evolution.view.editors.MultiPageEditor;
import eu.kalafatic.evolution.view.editors.OrchestratorEditorInput;

public class OrchestrationEditorActionProvider extends CommonActionProvider {

    private Action refreshAction;
    private Action removeAction;
    private Action rateTaskAction;
    private Action startSelfDevAction;
    private Action compareWithEachOtherAction;
    private Action openInMediatedEditorAction;

    @Override
    public void init(ICommonActionExtensionSite aSite) {
        super.init(aSite);
        makeActions();

        aSite.getStructuredViewer().addDoubleClickListener(new IDoubleClickListener() {
            @Override
            public void doubleClick(DoubleClickEvent event) {
                ISelection selection = event.getSelection();
                if (selection instanceof IStructuredSelection) {
                    Object element = ((IStructuredSelection) selection).getFirstElement();
                    if (element instanceof IFile || element instanceof EvoProject || element instanceof Orchestrator || element instanceof org.eclipse.core.resources.IProject) {
                        Action openAction = createOpenAction(element);
                        if (openAction != null) {
                            openAction.run();
                        }
                    }
                }
            }
        });
    }

    private void makeActions() {
        refreshAction = new Action("Refresh") {
            @Override
            public void run() {
                getActionSite().getStructuredViewer().refresh();
            }
        };
        refreshAction.setImageDescriptor(PlatformUI.getWorkbench().getSharedImages().getImageDescriptor(ISharedImages.IMG_ELCL_SYNCED));

        removeAction = new Action("Remove") {
            @Override
            public void run() {
                ISelection selection = getContext().getSelection();
                if (selection instanceof IStructuredSelection) {
                    for (Object obj : ((IStructuredSelection) selection).toList()) {
                        if (obj instanceof IResource) {
                            try {
                                ((IResource) obj).delete(true, null);
                            } catch (org.eclipse.core.runtime.CoreException e) {
                                e.printStackTrace();
                            }
                        } else if (obj instanceof EObject) {
                            EObject eobj = (EObject) obj;
                            if (eobj.eContainer() != null) {
                                org.eclipse.emf.edit.command.DeleteCommand.create(
                                    org.eclipse.emf.edit.domain.AdapterFactoryEditingDomain.getEditingDomainFor(eobj),
                                    eobj).execute();
                            }
                        }
                    }
                    getActionSite().getStructuredViewer().refresh();
                }
            }
        };
        removeAction.setImageDescriptor(PlatformUI.getWorkbench().getSharedImages().getImageDescriptor(ISharedImages.IMG_TOOL_DELETE));
        removeAction.setActionDefinitionId("org.eclipse.ui.edit.delete");
        refreshAction.setActionDefinitionId("org.eclipse.ui.file.refresh");

        rateTaskAction = new Action("Rate Task...") {
            @Override
            public void run() {
                ISelection selection = getContext().getSelection();
                if (selection instanceof IStructuredSelection) {
                    Object element = ((IStructuredSelection) selection).getFirstElement();
                    if (element instanceof Task) {
                        Task task = (Task) element;
                        org.eclipse.jface.dialogs.InputDialog dialog = new org.eclipse.jface.dialogs.InputDialog(
                            PlatformUI.getWorkbench().getActiveWorkbenchWindow().getShell(),
                            "Rate Task", "Enter rating (1-5):", String.valueOf(task.getRating()),
                            new org.eclipse.jface.dialogs.IInputValidator() {
                                @Override
                                public String isValid(String newText) {
                                    try {
                                        int val = Integer.parseInt(newText);
                                        if (val < 1 || val > 5) return "Rating must be between 1 and 5";
                                    } catch (NumberFormatException e) { return "Must be a number"; }
                                    return null;
                                }
                            });
                        if (dialog.open() == org.eclipse.jface.window.Window.OK) {
                            task.setRating(Integer.parseInt(dialog.getValue()));
                            MessageDialog.openInformation(null, "Success", "Task rated successfully.");
                        }
                    }
                }
            }
        };

        compareWithEachOtherAction = new Action("Compare with each other") {
            @Override
            public void run() {
                ISelection selection = getContext().getSelection();
                if (selection instanceof IStructuredSelection) {
                    IStructuredSelection ssel = (IStructuredSelection) selection;
                    if (ssel.size() == 2) {
                        Object first = ssel.toArray()[0];
                        Object second = ssel.toArray()[1];
                        if (first instanceof IFile && second instanceof IFile) {
                            org.eclipse.compare.CompareConfiguration config = new org.eclipse.compare.CompareConfiguration();
                            config.setLeftLabel(((IFile) first).getName());
                            config.setRightLabel(((IFile) second).getName());
                            eu.kalafatic.evolution.view.editors.compare.ResourceCompareInput input =
                                new eu.kalafatic.evolution.view.editors.compare.ResourceCompareInput(config, first, second);
                            org.eclipse.compare.CompareUI.openCompareEditor(input);
                        }
                    }
                }
            }
        };

        startSelfDevAction = new Action("Start Self-Dev Session") {
            @Override
            public void run() {
                ISelection selection = getContext().getSelection();
                if (selection instanceof IStructuredSelection) {
                    Object element = ((IStructuredSelection) selection).getFirstElement();
                    if (element instanceof Orchestrator) {
                        Orchestrator orchestrator = (Orchestrator) element;
                        openOrchestrator(orchestrator);
                        // In a real RCP app, we would trigger the specific command or find the editor
                        MessageDialog.openInformation(null, "Self-Dev", "Switch to 'Ai Chat' tab in the opened editor and click '🚀 Self-Dev' to start.");
                    }
                }
            }
        };

        openInMediatedEditorAction = new Action("Open in Mediated Editor") {
            @Override
            public void run() {
                ISelection selection = getContext().getSelection();
                if (selection instanceof IStructuredSelection) {
                    Object element = ((IStructuredSelection) selection).getFirstElement();
                    if (element instanceof IFile) {
                        IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
                        try {
                            IDE.openEditor(page, (IFile) element, eu.kalafatic.evolution.view.editors.MediatedEditor.ID);
                        } catch (PartInitException e) {
                            e.printStackTrace();
                        }
                    }
                }
            }
        };
    }

    @Override
    public void fillContextMenu(IMenuManager menu) {
        ISelection selection = getContext().getSelection();
        if (selection instanceof IStructuredSelection) {
            final Object firstElement = ((IStructuredSelection) selection).getFirstElement();
            Action openAction = createOpenAction(firstElement);
            if (openAction != null) {
                menu.insertAfter(ICommonMenuConstants.GROUP_OPEN, openAction);
            }
            if (firstElement instanceof Task) {
                menu.appendToGroup(ICommonMenuConstants.GROUP_EDIT, rateTaskAction);
            }
            if (firstElement instanceof Orchestrator) {
                menu.appendToGroup(ICommonMenuConstants.GROUP_OPEN, startSelfDevAction);
            }
            if (((IStructuredSelection) selection).size() == 1) {
                Object first = ((IStructuredSelection) selection).getFirstElement();
                if (first instanceof IFile && "zip".equalsIgnoreCase(((IFile) first).getFileExtension())) {
                    menu.appendToGroup(ICommonMenuConstants.GROUP_OPEN, openInMediatedEditorAction);
                }
            }

            if (((IStructuredSelection) selection).size() == 2) {
                Object first = ((IStructuredSelection) selection).toArray()[0];
                Object second = ((IStructuredSelection) selection).toArray()[1];
                if (first instanceof IFile && second instanceof IFile) {
                    menu.appendToGroup(ICommonMenuConstants.GROUP_OPEN, compareWithEachOtherAction);
                }
            }
            if (firstElement instanceof EvoProject
                    || firstElement instanceof org.eclipse.core.resources.IProject
                    || firstElement instanceof IResource) {
                menu.appendToGroup(ICommonMenuConstants.GROUP_ADDITIONS,
                        eu.kalafatic.evolution.view.menu.CleanContextSupport.action(
                                "CLEAN Projects…",
                                eu.kalafatic.evolution.controller.clean.CleanScope.PROJECTS));
                menu.appendToGroup(ICommonMenuConstants.GROUP_ADDITIONS,
                        eu.kalafatic.evolution.view.menu.CleanContextSupport.action(
                                "CLEAN Repositories…",
                                eu.kalafatic.evolution.controller.clean.CleanScope.REPOSITORIES));
            }
        }
        menu.appendToGroup(ICommonMenuConstants.GROUP_EDIT, removeAction);
        menu.appendToGroup(ICommonMenuConstants.GROUP_BUILD, refreshAction);
        menu.add(new Separator(IWorkbenchActionConstants.MB_ADDITIONS));
    }

    private Action createOpenAction(final Object element) {
        if (element instanceof IFile) {
            return new Action("Open File") {
                @Override
                public void run() {
                    IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
                    try {
                        IDE.openEditor(page, (IFile) element);
                    } catch (PartInitException e) {
                        e.printStackTrace();
                    }
                }
            };
        } else if (element instanceof EvoProject) {
            return new Action("Open Evo Project") {
                @Override
                public void run() {
                    IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
                    EvoProject ep = (EvoProject) element;
                    if (ep.eResource() != null) {
                        URI uri = ep.eResource().getURI();
                        if (uri.isPlatformResource()) {
                            String path = uri.toPlatformString(true);
                            IResource res = ResourcesPlugin.getWorkspace().getRoot().findMember(path);
                            if (res instanceof IFile) {
                                try {
                                    IDE.openEditor(page, (IFile) res, MultiPageEditor.ID);
                                } catch (PartInitException e) {
                                    MessageDialog.openError(page.getWorkbenchWindow().getShell(), "Error", "Could not open MultiPageEditor: " + e.getMessage());
                                }
                            }
                        }
                    }
                }
            };
        } else if (element instanceof org.eclipse.core.resources.IProject) {
            return new Action("Open Evolution Project") {
                @Override
                public void run() {
                    org.eclipse.core.resources.IProject project = (org.eclipse.core.resources.IProject) element;
                    IFile targetFile = findConfigurationFile(project);
                    if (targetFile != null && targetFile.exists()) {
                        IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
                        try {
                            IDE.openEditor(page, targetFile, MultiPageEditor.ID);
                        } catch (PartInitException e) {
                            MessageDialog.openError(page.getWorkbenchWindow().getShell(), "Error", "Could not open MultiPageEditor: " + e.getMessage());
                        }
                    }
                }
            };
        } else if (element instanceof Orchestrator) {
            return new Action("Open Orchestration") {
                @Override
                public void run() {
                    openOrchestrator((Orchestrator) element);
                }
            };
        } else if (element instanceof Agent || element instanceof Task) {
            return new Action("Open Parent Orchestration") {
                @Override
                public void run() {
                    EObject current = (EObject) element;
                    while (current != null && !(current instanceof Orchestrator)) {
                        current = current.eContainer();
                    }
                    if (current instanceof Orchestrator) {
                        openOrchestrator((Orchestrator) current);
                    }
                }
            };
        }
        return null;
    }

    private IFile findConfigurationFile(org.eclipse.core.resources.IProject project) {
        try {
            IFile primaryConfig = project.getFile("evo_config.xml");
            if (primaryConfig != null && primaryConfig.exists()) {
                return primaryConfig;
            }
            IResource[] members = project.members();
            for (IResource res : members) {
                if (res instanceof IFile) {
                    IFile file = (IFile) res;
                    if ("evo_config.xml".equalsIgnoreCase(file.getName()) || "evo".equalsIgnoreCase(file.getFileExtension())) {
                        return file;
                    }
                }
            }
            for (IResource res : members) {
                if (res instanceof IFile) {
                    IFile file = (IFile) res;
                    if ("xml".equalsIgnoreCase(file.getFileExtension())) {
                        return file;
                    }
                }
            }
        } catch (org.eclipse.core.runtime.CoreException e) {
            e.printStackTrace();
        }
        return null;
    }

    private void openOrchestrator(Orchestrator orchestrator) {
        IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
        try {
            page.openEditor(new OrchestratorEditorInput(orchestrator), eu.kalafatic.evolution.view.editors.MultiPageEditor.ID);
        } catch (PartInitException e) {
            MessageDialog.openError(page.getWorkbenchWindow().getShell(), "Error", "Could not open MultiPageEditor: " + e.getMessage());
            e.printStackTrace();
        }
    }

    @Override
    public void fillActionBars(org.eclipse.ui.IActionBars actionBars) {
        Action openAction = new Action("Open") {
            @Override
            public void run() {
                ISelection selection = getContext().getSelection();
                if (selection instanceof IStructuredSelection) {
                    Object firstElement = ((IStructuredSelection) selection).getFirstElement();
                    Action dynamicOpen = createOpenAction(firstElement);
                    if (dynamicOpen != null) {
                        dynamicOpen.run();
                    }
                }
            }
        };
        actionBars.setGlobalActionHandler(ICommonActionConstants.OPEN, openAction);
        actionBars.setGlobalActionHandler(ActionFactory.REFRESH.getId(), refreshAction);
        actionBars.setGlobalActionHandler(ActionFactory.DELETE.getId(), removeAction);
        actionBars.updateActionBars();
    }
}
