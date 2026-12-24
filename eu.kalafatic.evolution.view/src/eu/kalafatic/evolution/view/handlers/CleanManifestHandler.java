package eu.kalafatic.evolution.view.handlers;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.handlers.HandlerUtil;

import eu.kalafatic.evolution.controller.clean.UnifiedCleanService;

/** RCP command opening the CLEAN manifest browser for individual manifests. */
public class CleanManifestHandler extends AbstractHandler {

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        Shell shell = HandlerUtil.getActiveShell(event);
        if (shell == null && HandlerUtil.getActiveWorkbenchWindow(event) != null) {
            shell = HandlerUtil.getActiveWorkbenchWindow(event).getShell();
        }
        if (shell == null) {
            return null;
        }
        UnifiedCleanService service = UnifiedCleanService.getInstance();
        if (service == null) {
            MessageDialog.openError(shell, "CLEAN manifests",
                    "Unified CLEAN service is not available.");
            return null;
        }
        CleanHandler.showManifestBrowser(shell, service);
        return null;
    }
}
