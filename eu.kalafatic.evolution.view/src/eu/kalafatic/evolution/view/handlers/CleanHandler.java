package eu.kalafatic.evolution.view.handlers;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.events.SelectionAdapter;
import org.eclipse.swt.events.SelectionEvent;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.handlers.HandlerUtil;
import org.json.JSONArray;
import org.json.JSONObject;

import eu.kalafatic.evolution.controller.clean.CleanProgressListener;
import eu.kalafatic.evolution.controller.clean.CleanScope;
import eu.kalafatic.evolution.controller.clean.UnifiedCleanService;

/**
 * RCP entry point for unified CLEAN. Preview, explicit confirmation, execution
 * and report all use the single {@link UnifiedCleanService} also used by the Web
 * surface and HTTP API. Nothing is deleted before explicit confirmation.
 */
public class CleanHandler extends AbstractHandler {

    public static final String COMMAND_ID = "eu.kalafatic.evolution.view.clean";
    public static final String COMMAND_MANIFESTS_ID =
            "eu.kalafatic.evolution.view.cleanManifests";
    public static final String PARAM_SCOPE = "eu.kalafatic.evolution.view.clean.scope";

    public static final String[] TABLE_COLUMNS = {
            "Application", "Category", "Found", "Retained", "To delete", "Blocked",
            "Excluded", "Status"
    };

    /** Hard display bound: large previews must never create an unbounded SWT Text layout. */
    public static final int MAX_DETAIL_CHARS = 80_000;
    static final int MAX_DETAIL_LINES = 1_200;

    public static String boundedDetails(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_DETAIL_CHARS) {
            int lines = 1;
            for (int i = 0; i < text.length(); i++) {
                if (text.charAt(i) == '\n' && ++lines > MAX_DETAIL_LINES) {
                    break;
                }
            }
            if (lines <= MAX_DETAIL_LINES) {
                return text;
            }
        }
        int end = Math.min(text.length(), MAX_DETAIL_CHARS);
        int lineCount = 0;
        int lastNewline = -1;
        for (int i = 0; i < end; i++) {
            if (text.charAt(i) == '\n') {
                lineCount++;
                lastNewline = i;
                if (lineCount >= MAX_DETAIL_LINES) {
                    end = i;
                    break;
                }
            }
        }
        if (end >= text.length()) {
            end = Math.min(text.length(), MAX_DETAIL_CHARS);
        }
        String prefix = text.substring(0, Math.max(0, Math.min(end, MAX_DETAIL_CHARS)));
        return prefix + "\n\n... display truncated (" + (text.length() - prefix.length())
                + " more characters; open CLEAN Manifests for complete persisted data)";
    }

    private static GridData detailsLayoutData() {
        GridData data = new GridData(SWT.FILL, SWT.FILL, true, true);
        data.widthHint = 1000;
        data.heightHint = 280;
        return data;
    }

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        String scopeParam = event.getParameter(PARAM_SCOPE);
        CleanScope scope = resolveScope(scopeParam);
        Shell shell = HandlerUtil.getActiveShell(event);
        if (shell == null && HandlerUtil.getActiveWorkbenchWindow(event) != null) {
            shell = HandlerUtil.getActiveWorkbenchWindow(event).getShell();
        }
        if (shell == null) {
            return null;
        }
        runPreviewAndExecute(shell, scope);
        return null;
    }

    public static CleanScope resolveScope(String parameter) {
        if (parameter == null || parameter.isBlank()) {
            return CleanScope.GLOBAL;
        }
        try {
            return CleanScope.parse(parameter);
        } catch (IllegalArgumentException e) {
            return CleanScope.GLOBAL;
        }
    }

    private static void runPreviewAndExecute(Shell shell, CleanScope scope) {
        final Display display = shell.getDisplay();
        Job job = Job.create("CLEAN Preview", monitor -> {
            try {
                UnifiedCleanService service = UnifiedCleanService.getInstance();
                if (service == null) {
                    if (display != null && !display.isDisposed()) {
                        display.asyncExec(() -> {
                            if (!shell.isDisposed()) {
                                MessageDialog.openError(shell, "CLEAN",
                                        "Unified CLEAN service is not available.");
                            }
                        });
                    }
                    return Status.OK_STATUS;
                }
                int previewSteps = service.getAdapters().size() + 3;
                monitor.beginTask("CLEAN preview (" + scope.name() + ")", previewSteps);
                CleanProgressListener listener = monitorListener(monitor);
                JSONObject preview = service.preview(scope, listener);
                if (display != null && !display.isDisposed()) {
                    display.asyncExec(() -> {
                        if (shell.isDisposed()) {
                            return;
                        }
                        CleanPreviewDialog dialog = new CleanPreviewDialog(shell, service,
                                preview, scope);
                        if (dialog.open() != Dialog.OK) {
                            return;
                        }
                        boolean confirmed = MessageDialog.openConfirm(shell,
                                "Confirm CLEAN execution",
                                "Execute CLEAN for scope " + scope.name() + "?\n\n"
                                        + "This permanently deletes the stale entries "
                                        + "listed in the preview review and writes "
                                        + "manifests. Project working trees, source "
                                        + "repositories, Git data and non-EVO models "
                                        + "are never deleted.");
                        if (!confirmed) {
                            return;
                        }
                        runExecute(shell, service, scope,
                                preview.optString("operationId", ""),
                                preview.optString("planHash", ""));
                    });
                }
            } catch (Exception e) {
                String message = e.getMessage() == null ? e.getClass().getSimpleName()
                        : e.getMessage();
                if (display != null && !display.isDisposed()) {
                    display.asyncExec(() -> {
                        if (!shell.isDisposed()) {
                            MessageDialog.openError(shell, "CLEAN preview failed", message);
                        }
                    });
                }
            }
            return Status.OK_STATUS;
        });
        job.setUser(true);
        job.schedule();
    }

    private static void runExecute(Shell shell, UnifiedCleanService service,
            CleanScope scope, String operationId, String planHash) {
        final Display display = shell.getDisplay();
        Job job = Job.create("CLEAN Execute", monitor -> {
            try {
                int executeSteps = 2 + (service.getAdapters().size() + 1) * 2;
                monitor.beginTask("CLEAN execute (" + operationId + ")", executeSteps);
                CleanProgressListener listener = monitorListener(monitor);
                JSONObject result = service.execute(operationId, scope, true, planHash,
                        listener);
                if (display != null && !display.isDisposed()) {
                    display.asyncExec(() -> {
                        if (shell.isDisposed()) {
                            return;
                        }
                        new CleanReportDialog(shell, service, result).open();
                    });
                }
            } catch (Exception e) {
                String message = e.getMessage() == null ? e.getClass().getSimpleName()
                        : e.getMessage();
                if (display != null && !display.isDisposed()) {
                    display.asyncExec(() -> {
                        if (!shell.isDisposed()) {
                            MessageDialog.openError(shell, "CLEAN execution failed",
                                    message);
                        }
                    });
                }
            }
            return Status.OK_STATUS;
        });
        job.setUser(true);
        job.schedule();
    }

    /**
     * Bridges controller CLEAN progress events into the Eclipse job monitor.
     * The controller also writes each stage to the Evo Orchestration Console/log;
     * this adapter keeps the Progress view sub-task and percentage current.
     */
    private static CleanProgressListener monitorListener(
            org.eclipse.core.runtime.IProgressMonitor monitor) {
        final int[] lastStep = { 0 };
        return (step, total, stage, detail) -> {
            if (monitor == null) {
                return;
            }
            monitor.subTask("[" + stage + "] " + detail);
            if (step > lastStep[0]) {
                monitor.worked(step - lastStep[0]);
                lastStep[0] = step;
            }
        };
    }

    static String previewDetails(JSONObject preview) {
        StringBuilder text = new StringBuilder();
        text.append("Scope: ").append(preview.optString("scope", "GLOBAL"))
                .append(" · Operation: ").append(preview.optString("operationId", ""))
                .append("\nPlan hash: ").append(preview.optString("planHash", ""))
                .append("\nStatus: ").append(preview.optString("status", ""))
                .append("\nDistributed atomicity: not claimed\n\n");
        JSONArray apps = preview.optJSONArray("applications");
        text.append("Applications:\n");
        if (apps != null) {
            for (int i = 0; i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null) {
                    continue;
                }
                text.append("  [").append(app.optString("status", ""))
                        .append("] ").append(app.optString("application", ""))
                        .append("  preview=").append(app.optString("operationId", ""))
                        .append("  manifest=").append(app.optString("manifestPath", ""));
                String error = app.optString("error", "");
                if (!error.isBlank()) {
                    text.append("  error=").append(error);
                }
                text.append('\n');
            }
        }
        text.append("\nExact objects and reasons:\n");
        appendCategories(text, preview.optJSONArray("categories"), false);
        return text.toString();
    }

    static String reportDetails(JSONObject result) {
        StringBuilder text = new StringBuilder();
        text.append("Status: ").append(result.optString("status", ""))
                .append("\nOperation: ").append(result.optString("operationId", ""))
                .append("\nExecuted: ").append(result.optString("executedAt", ""))
                .append("\nManifest: ").append(result.optString("manifestPath", ""))
                .append("\nDistributed atomicity: not claimed\n\n");
        JSONArray apps = result.optJSONArray("applications");
        text.append("Applications:\n");
        if (apps != null) {
            for (int i = 0; i < apps.length(); i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null) {
                    continue;
                }
                text.append("  [").append(app.optString("status", ""))
                        .append("] ").append(app.optString("application", ""))
                        .append("  operation=").append(app.optString("operationId", ""))
                        .append("  manifest=").append(app.optString("manifestPath", ""));
                String error = app.optString("error", "");
                if (!error.isBlank()) {
                    text.append("  error=").append(error);
                }
                text.append('\n');
                JSONArray items = app.optJSONArray("items");
                if (items != null) {
                    for (int j = 0; j < items.length(); j++) {
                        JSONObject item = items.optJSONObject(j);
                        if (item == null) {
                            continue;
                        }
                        if ("FAILED".equalsIgnoreCase(item.optString("result", ""))
                                || "FAILED".equalsIgnoreCase(
                                        item.optString("action", ""))) {
                            text.append("    FAILED ").append(item.optString("category", ""))
                                    .append('/').append(item.optString("subCategory", ""))
                                    .append(" id=").append(item.optString("id", ""))
                                    .append(" — ").append(item.optString(
                                            "failureReason", ""))
                                    .append('\n');
                        }
                    }
                }
            }
        }
        text.append("\nCategories:\n");
        appendCategories(text, result.optJSONArray("categories"), true);
        return text.toString();
    }

    private static void appendCategories(StringBuilder text, JSONArray categories,
            boolean includeResultItems) {
        if (categories == null) {
            return;
        }
        for (int i = 0; i < categories.length(); i++) {
            JSONObject category = categories.optJSONObject(i);
            if (category == null) {
                continue;
            }
            text.append("== ").append(category.optString("application", ""))
                    .append(" / ").append(category.optString("category", ""))
                    .append("  [").append(category.optString("status", "")).append("]")
                    .append("  found=").append(category.optInt("found", 0))
                    .append(" retained=").append(category.optInt("retained", 0))
                    .append(" delete=").append(category.optInt("toDelete", 0))
                    .append(" blocked=").append(category.optInt("blocked", 0))
                    .append(" excluded=").append(category.optInt("excluded", 0))
                    .append('\n');
            JSONArray items = category.optJSONArray("items");
            if (items != null) {
                for (int j = 0; j < items.length(); j++) {
                    JSONObject item = items.optJSONObject(j);
                    if (item == null) {
                        continue;
                    }
                    text.append("  [").append(item.optString("action", ""))
                            .append("] ").append(item.optString("subCategory", ""))
                            .append(" id=").append(item.optString("id",
                                    item.optString("objectId", "")))
                            .append(" location=").append(item.optString("location", ""));
                    long size = item.optLong("sizeBytes", 0L);
                    if (size > 0) {
                        text.append(" size=").append(size).append(" bytes");
                    }
                    String reason = item.optString("reason", "");
                    if (!reason.isBlank()) {
                        text.append(" reason=").append(reason);
                    }
                    if (includeResultItems) {
                        String resultValue = item.optString("result", "");
                        if (!resultValue.isBlank()) {
                            text.append(" result=").append(resultValue);
                        }
                    }
                    text.append('\n');
                }
            }
        }
    }

    static void populateTable(Table table, JSONArray categories) {
        if (table == null || table.isDisposed()) {
            return;
        }
        table.removeAll();
        if (categories == null) {
            return;
        }
        for (int i = 0; i < categories.length(); i++) {
            JSONObject category = categories.optJSONObject(i);
            if (category == null) {
                continue;
            }
            TableItem item = new TableItem(table, SWT.NONE);
            item.setText(new String[] {
                    category.optString("application", ""),
                    category.optString("category", ""),
                    String.valueOf(category.optInt("found", 0)),
                    String.valueOf(category.optInt("retained", 0)),
                    String.valueOf(category.optInt("toDelete", 0)),
                    String.valueOf(category.optInt("blocked", 0)),
                    String.valueOf(category.optInt("excluded", 0)),
                    category.optString("status", "")
            });
        }
    }

    static Table createTable(Composite parent) {
        Table table = new Table(parent, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL
                | SWT.H_SCROLL);
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        for (String column : TABLE_COLUMNS) {
            TableColumn tableColumn = new TableColumn(table, SWT.LEFT);
            tableColumn.setText(column);
            tableColumn.setWidth(column.equals("Application") ? 110
                    : column.equals("Category") ? 180 : 82);
        }
        GridData tableData = new GridData(SWT.FILL, SWT.FILL, true, false);
        tableData.heightHint = 190;
        table.setLayoutData(tableData);
        return table;
    }

    private static final class CleanPreviewDialog extends Dialog {
        private final UnifiedCleanService service;
        private final JSONObject preview;
        private final CleanScope scope;

        CleanPreviewDialog(Shell parent, UnifiedCleanService service, JSONObject preview,
                CleanScope scope) {
            super(parent);
            this.service = service;
            this.preview = preview;
            this.scope = scope;
            setShellStyle(getShellStyle() | SWT.RESIZE | SWT.MAX);
        }

        @Override
        protected void configureShell(Shell shell) {
            super.configureShell(shell);
            shell.setText("CLEAN preview — " + scope.name());
        }

        @Override
        protected Point getInitialSize() {
            return new Point(1080, 680);
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            area.setLayout(new GridLayout(1, false));
            org.eclipse.swt.widgets.Label header =
                    new org.eclipse.swt.widgets.Label(area, SWT.WRAP);
            header.setText("Review the unified CLEAN preview. Nothing has been deleted "
                    + "yet. Review the exact objects and reasons, then confirm to execute "
                    + "CLEAN for scope " + scope.name()
                    + ". Project working trees, Git data and non-EVO models are never "
                    + "deleted. Distributed atomicity is not claimed.");
            GridData headerData = new GridData(SWT.FILL, SWT.TOP, true, false);
            headerData.widthHint = 1020;
            header.setLayoutData(headerData);

            Table table = createTable(area);
            populateTable(table, preview.optJSONArray("categories"));

            Text details = new Text(area, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY
                    | SWT.V_SCROLL | SWT.H_SCROLL);
            details.setLayoutData(detailsLayoutData());
            details.setText(boundedDetails(previewDetails(preview)));
            return area;
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, OK, "Execute CLEAN…", true);
            createButton(parent, CANCEL, "Cancel", false);
        }
    }

    private static final class CleanReportDialog extends Dialog {
        private final Shell parentShell;
        private final UnifiedCleanService service;
        private final JSONObject result;

        CleanReportDialog(Shell parent, UnifiedCleanService service, JSONObject result) {
            super(parent);
            this.parentShell = parent;
            this.service = service;
            this.result = result;
            setShellStyle(getShellStyle() | SWT.RESIZE | SWT.MAX);
        }

        @Override
        protected void configureShell(Shell shell) {
            super.configureShell(shell);
            shell.setText("CLEAN report — " + result.optString("status", ""));
        }

        @Override
        protected Point getInitialSize() {
            return new Point(1080, 680);
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            area.setLayout(new GridLayout(1, false));
            org.eclipse.swt.widgets.Label summary =
                    new org.eclipse.swt.widgets.Label(area, SWT.WRAP);
            summary.setText("CLEAN status: " + result.optString("status", "")
                    + " · Operation: " + result.optString("operationId", "")
                    + " · Manifest: " + result.optString("manifestPath", ""));
            GridData summaryData = new GridData(SWT.FILL, SWT.TOP, true, false);
            summaryData.widthHint = 1020;
            summary.setLayoutData(summaryData);

            Table table = createTable(area);
            populateTable(table, result.optJSONArray("categories"));

            Text details = new Text(area, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY
                    | SWT.V_SCROLL | SWT.H_SCROLL);
            details.setLayoutData(detailsLayoutData());
            details.setText(boundedDetails(reportDetails(result)));
            return area;
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, OK, "Close", true);
            Button manifests = createButton(parent, CANCEL + 100, "Manifests…", false);
            manifests.addSelectionListener(new SelectionAdapter() {
                @Override
                public void widgetSelected(SelectionEvent e) {
                    showManifestBrowser(parentShell, service);
                }
            });
        }
    }

    public static void showManifestBrowser(Shell parent, UnifiedCleanService service) {
        if (parent == null || parent.isDisposed() || service == null) {
            return;
        }
        JSONObject listing;
        try {
            listing = service.listManifests();
        } catch (Exception e) {
            MessageDialog.openError(parent, "CLEAN manifests",
                    "Could not list CLEAN manifests: " + e.getMessage());
            return;
        }
        new ManifestBrowserDialog(parent, service, listing).open();
    }

    private static final class ManifestBrowserDialog extends Dialog {
        private final UnifiedCleanService service;
        private final JSONObject listing;
        private Table table;
        private Text details;

        ManifestBrowserDialog(Shell parent, UnifiedCleanService service,
                JSONObject listing) {
            super(parent);
            this.service = service;
            this.listing = listing;
            setShellStyle(getShellStyle() | SWT.RESIZE | SWT.MAX);
        }

        @Override
        protected void configureShell(Shell shell) {
            super.configureShell(shell);
            shell.setText("CLEAN manifests");
        }

        @Override
        protected Point getInitialSize() {
            return new Point(1040, 640);
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            area.setLayout(new GridLayout(1, false));
            table = new Table(area, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL);
            table.setHeaderVisible(true);
            table.setLinesVisible(true);
            for (String header : new String[] {"Operation", "Scope", "Status",
                    "Timestamp", "Manifest path"}) {
                TableColumn column = new TableColumn(table, SWT.LEFT);
                column.setText(header);
                column.setWidth(header.equals("Manifest path") ? 330 : 150);
            }
            GridData tableData = new GridData(SWT.FILL, SWT.FILL, true, false);
            tableData.heightHint = 210;
            table.setLayoutData(tableData);
            DetailsHolder holder = new DetailsHolder();
            JSONArray manifests = listing.optJSONArray("manifests");
            if (manifests != null) {
                for (int i = 0; i < manifests.length(); i++) {
                    JSONObject manifest = manifests.optJSONObject(i);
                    if (manifest == null) {
                        continue;
                    }
                    TableItem item = new TableItem(table, SWT.NONE);
                    item.setText(new String[] {
                            manifest.optString("operationId", ""),
                            manifest.optString("scope", ""),
                            manifest.optString("status", ""),
                            manifest.optString("timestamp", ""),
                            manifest.optString("manifestPath", "")
                    });
                    item.setData("manifest", manifest);
                }
            }
            details = new Text(area, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY
                    | SWT.V_SCROLL | SWT.H_SCROLL);
            details.setLayoutData(detailsLayoutData());
            table.addSelectionListener(new SelectionAdapter() {
                @Override
                public void widgetSelected(SelectionEvent e) {
                    if (table.getSelectionCount() == 0) {
                        return;
                    }
                    TableItem selected = table.getSelection()[0];
                    JSONObject summary = (JSONObject) selected.getData("manifest");
                    if (summary != null) {
                        loadManifestDetail(holder, summary);
                    }
                }
            });
            Button load = new Button(area, SWT.PUSH);
            load.setText("Load per-application manifests for selected operation");
            load.addSelectionListener(new SelectionAdapter() {
                @Override
                public void widgetSelected(SelectionEvent e) {
                    if (table.getSelectionCount() == 0) {
                        return;
                    }
                    TableItem selected = table.getSelection()[0];
                    JSONObject summary = (JSONObject) selected.getData("manifest");
                    if (summary == null) {
                        return;
                    }
                    String operationId = summary.optString("operationId", "");
                    StringBuilder text = new StringBuilder(details.getText());
                    JSONArray apps = summary.optJSONArray("applications");
                    List<String> names = new ArrayList<>();
                    if (apps != null) {
                        for (int i = 0; i < apps.length(); i++) {
                            JSONObject app = apps.optJSONObject(i);
                            if (app != null) {
                                names.add(app.optString("application", ""));
                            }
                        }
                    }
                    for (String appName : names) {
                        try {
                            JSONObject appManifest = service.readApplicationManifest(
                                    operationId, appName);
                            text.append("\n\n===== ").append(appName)
                                    .append(" manifest =====\n")
                                    .append(appManifest.toString(2));
                        } catch (Exception ex) {
                            text.append("\n\n===== ").append(appName)
                                    .append(" manifest unavailable: ")
                                    .append(ex.getMessage()).append(" =====");
                        }
                    }
                    details.setText(boundedDetails(text.toString()));
                    holder.loaded = true;
                }
            });
            return area;
        }

        private void loadManifestDetail(DetailsHolder holder, JSONObject summary) {
            String operationId = summary.optString("operationId", "");
            try {
                JSONObject manifest = service.findManifest(operationId)
                        .orElse(summary);
                details.setText(boundedDetails(manifest.toString(2)));
            } catch (Exception e) {
                details.setText("Manifest " + operationId + " unavailable: "
                        + e.getMessage());
            }
        }

        private static final class DetailsHolder {
            boolean loaded;
        }
    }
}
