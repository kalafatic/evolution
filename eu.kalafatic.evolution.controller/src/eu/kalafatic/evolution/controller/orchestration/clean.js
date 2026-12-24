/**
 * Evolution Unified CLEAN Web UI.
 * Calls only the shared Evolution CLEAN HTTP API (/api/v1/clean/*). Preview is
 * read-only; execution requires an explicit reviewed confirmation and sends the
 * previewed plan hash so stale/modified plans are rejected by the backend.
 */
(function () {
    "use strict";

    var state = {
        preview: null,
        result: null,
        busy: false,
        manifests: []
    };

    function $(id) {
        return document.getElementById(id);
    }

    function esc(value) {
        return String(value == null ? "" : value)
            .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;");
    }

    function statusClass(status) {
        return "status-" + String(status || "").toUpperCase().replace(/[^A-Z0-9_]/g, "_");
    }

    function setProgress(text) {
        var el = $("clean-progress");
        if (el) el.textContent = text || "";
    }

    function setError(text) {
        var el = $("clean-error");
        if (el) el.textContent = text || "";
    }

    async function api(path, options) {
        options = options || {};
        var response = await fetch(path, {
            method: options.method || "GET",
            headers: Object.assign({ "Content-Type": "application/json" }, options.headers || {}),
            credentials: "include",
            body: options.body == null ? undefined : JSON.stringify(options.body)
        });
        var contentType = (response.headers.get("content-type") || "").toLowerCase();
        var data = null;
        if (contentType.indexOf("json") >= 0) {
            data = await response.json();
        } else {
            var text = await response.text();
            data = { code: response.status, message: text };
        }
        if (!response.ok) {
            var message = (data && (data.message || data.error)) || (response.status + " " + response.statusText);
            var error = new Error(message);
            error.status = response.status;
            error.code = data && data.code;
            throw error;
        }
        return data;
    }

    function currentScope() {
        return $("clean-scope").value || "GLOBAL";
    }

    function updateConfirmState() {
        var btn = $("clean-execute-btn");
        var check = $("clean-confirm-check");
        var hint = $("clean-execute-hint");
        var ready = !!(state.preview && state.preview.operationId && !state.busy && !state.result);
        btn.disabled = !(ready && check.checked);
        if (!state.preview) {
            hint.textContent = "Preview first; execution remains disabled until reviewed.";
        } else if (state.result) {
            hint.textContent = "Execution completed. Run a new preview for another CLEAN operation.";
        } else if (!check.checked) {
            hint.textContent = "Check the explicit confirmation box to enable execution.";
        } else {
            hint.textContent = "Ready to execute previewed operation " + state.preview.operationId + ".";
        }
    }

    function renderTable(categories) {
        var tbody = $("clean-table-body");
        if (!tbody) return;
        tbody.innerHTML = "";
        (categories || []).forEach(function (row, index) {
            var tr = document.createElement("tr");
            tr.className = "clickable";
            tr.dataset.rowIndex = String(index);
            tr.innerHTML = "<td>" + esc(row.application) + "</td>"
                + "<td>" + esc(row.category) + "</td>"
                + "<td>" + esc(row.found) + "</td>"
                + "<td>" + esc(row.retained) + "</td>"
                + "<td>" + esc(row.toDelete) + "</td>"
                + "<td>" + esc(row.blocked) + "</td>"
                + "<td>" + esc(row.excluded) + "</td>"
                + "<td><span class='status-chip " + statusClass(row.status) + "'>"
                + esc(row.status) + "</span></td>";
            tr.addEventListener("click", function () {
                showRowDetail(row);
            });
            tr.addEventListener("contextmenu", function (event) {
                event.preventDefault();
                showContextMenu(event.clientX, event.clientY, row);
            });
            tbody.appendChild(tr);
        });
    }

    function itemLinesForRow(row) {
        var lines = [];
        (row.items || []).forEach(function (item) {
            var line = "[" + (item.action || "") + "] " + (item.subCategory || "")
                + " id=" + (item.id || item.objectId || "")
                + " location=" + (item.location || "");
            if (item.sizeBytes) line += " size=" + item.sizeBytes + " bytes";
            if (item.updatedAtMillis) line += " updatedAtMillis=" + item.updatedAtMillis;
            if (item.reason) line += " reason=" + item.reason;
            lines.push(line);
        });
        return lines;
    }

    function showRowDetail(row) {
        var details = $("clean-details");
        if (!details) return;
        var lines = [];
        lines.push("Application: " + (row.application || "") + " | Category: " + (row.category || "")
            + " | Status: " + (row.status || ""));
        if (row.error) lines.push("Error: " + row.error);
        lines.push("Found=" + row.found + " Retained=" + row.retained + " ToDelete=" + row.toDelete
            + " Blocked=" + row.blocked + " Excluded=" + row.excluded);
        lines = lines.concat(itemLinesForRow(row));
        details.textContent = lines.join("\n");
    }

    function renderPreviewDetails(preview) {
        var lines = [];
        lines.push("Scope: " + preview.scope + " | Operation: " + preview.operationId
            + " | Status: " + preview.status);
        lines.push("Plan hash: " + (preview.planHash || ""));
        lines.push("Settings retention: " + (preview.settingsRetention || 10));
        lines.push("Distributed atomicity: not claimed");
        lines.push("");
        lines.push("Applications:");
        (preview.applications || []).forEach(function (app) {
            lines.push("  [" + app.status + "] " + app.application
                + "  preview=" + (app.operationId || "")
                + "  manifest=" + (app.manifestPath || "")
                + (app.error ? "  error=" + app.error : ""));
        });
        lines.push("");
        lines.push("Exact objects and reasons:");
        (preview.categories || []).forEach(function (row) {
            if (!(row.items || []).length && !row.error) return;
            lines.push("== " + row.application + " / " + row.category + " [" + row.status + "]");
            if (row.error) lines.push("  error=" + row.error);
            lines = lines.concat(itemLinesForRow(row).map(function (line) { return "  " + line; }));
        });
        var details = $("clean-details");
        if (details) details.textContent = lines.join("\n");
    }

    async function preview() {
        if (state.busy) return;
        state.busy = true;
        state.result = null;
        state.preview = null;
        $("clean-confirm-check").checked = false;
        $("clean-execute-btn").disabled = true;
        setError("");
        setProgress("DISCOVER + PREVIEW: requesting preview from Evolution, EVO-Code, EVO-Studio and ENR...");
        updateConfirmState();
        try {
            var data = await api("/api/v1/clean/preview", {
                method: "POST",
                body: { scope: currentScope() }
            });
            state.preview = data;
            $("clean-operation").textContent = "Preview " + data.operationId + " (" + data.status + ")";
            renderTable(data.categories);
            renderPreviewDetails(data);
            setProgress("PREVIEW ready — nothing has been deleted. Review exact items, then confirm.");
            if (typeof window !== "undefined") {
                window.dispatchEvent(new CustomEvent("evo:clean-preview", { detail: data }));
            }
        } catch (e) {
            var message = "CLEAN preview failed";
            if (e.status === 401 || e.status === 403) message += " (authorization)";
            else if (e.status === 0 || !e.status) message += " (service unavailable/timeout)";
            setError(message + ": " + (e.message || e));
            setProgress("");
        } finally {
            state.busy = false;
            updateConfirmState();
        }
    }

    async function execute() {
        if (state.busy || !state.preview) return;
        if (!$("clean-confirm-check").checked) {
            setError("Explicit confirmation is required before executing CLEAN.");
            return;
        }
        var op = state.preview.operationId;
        var scope = state.preview.scope || currentScope();
        var planHash = state.preview.planHash || "";
        if (!window.confirm("Execute CLEAN operation " + op + " (" + scope + ")?\n\n"
                + "This permanently deletes only the listed obsolete items. "
                + "Working trees, Git data and non-EVO models are never deleted. "
                + "Distributed atomicity is not claimed.")) {
            return;
        }
        state.busy = true;
        setError("");
        $("clean-execute-btn").disabled = true;
        setProgress("EXECUTE: running confirmed CLEAN operation " + op + " ...");
        try {
            var result = await api("/api/v1/clean/execute", {
                method: "POST",
                body: { operationId: op, scope: scope, planHash: planHash, confirm: true }
            });
            state.result = result;
            setProgress("VERIFY + REPORT: CLEAN status " + result.status);
            $("clean-operation").textContent = "Executed " + result.operationId + " (" + result.status + ")";
            renderTable(result.categories);
            renderReport(result);
            await loadManifests();
            if (typeof window !== "undefined") {
                window.dispatchEvent(new CustomEvent("evo:clean-completed", { detail: result }));
            }
        } catch (e) {
            var message = "CLEAN execution failed";
            if (e.status === 409) message = "CLEAN execution blocked (stale/modified plan or conflict)";
            else if (e.status === 401 || e.status === 403) message += " (authorization)";
            setError(message + ": " + (e.message || e));
            setProgress("");
        } finally {
            state.busy = false;
            updateConfirmState();
        }
    }

    function renderReport(result) {
        var summary = $("clean-report-summary");
        if (summary) {
            summary.textContent = "Status: " + result.status + " | Operation: " + result.operationId
                + " | Executed: " + (result.executedAt || "")
                + " | Manifest: " + (result.manifestPath || "")
                + " | Distributed atomicity: not claimed";
        }
        var lines = [];
        lines.push("Applications:");
        (result.applications || []).forEach(function (app) {
            lines.push("  [" + app.status + "] " + app.application
                + "  operation=" + (app.operationId || "")
                + "  manifest=" + (app.manifestPath || "")
                + (app.error ? "  error=" + app.error : ""));
            (app.items || []).forEach(function (item) {
                if (String(item.result || "").toUpperCase() === "FAILED") {
                    lines.push("    FAILED " + item.category + "/" + (item.subCategory || "")
                        + " id=" + (item.id || item.objectId || "") + " — "
                        + (item.failureReason || ""));
                }
            });
        });
        lines.push("");
        lines.push("Categories:");
        (result.categories || []).forEach(function (row) {
            lines.push("== " + row.application + " / " + row.category + " [" + row.status + "]"
                + " found=" + row.found + " retained=" + row.retained
                + " delete=" + row.toDelete + " blocked=" + row.blocked
                + " excluded=" + row.excluded + (row.error ? " error=" + row.error : ""));
        });
        var details = $("clean-report-details");
        if (details) details.textContent = lines.join("\n");
    }

    async function loadManifests() {
        try {
            var data = await api("/api/v1/clean/manifests");
            state.manifests = data.manifests || [];
            var container = $("clean-manifests");
            container.innerHTML = "";
            if (!state.manifests.length) {
                container.textContent = "No CLEAN manifests yet.";
                return;
            }
            state.manifests.forEach(function (m) {
                var div = document.createElement("div");
                div.className = "manifest-item";
                var title = document.createElement("div");
                title.innerHTML = "<strong>" + esc(m.operationId) + "</strong> ["
                    + "<span class='status-chip " + statusClass(m.status) + "'>"
                    + esc(m.status) + "</span>] scope=" + esc(m.scope)
                    + " time=" + esc(m.timestamp);
                div.appendChild(title);
                var actions = document.createElement("div");
                actions.className = "row";
                var view = document.createElement("button");
                view.textContent = "View consolidated manifest";
                view.addEventListener("click", function () { viewManifest(m); });
                actions.appendChild(view);
                var apps = m.applications || [];
                apps.forEach(function (app) {
                    if (!app.operationId) return;
                    var btn = document.createElement("button");
                    btn.textContent = app.application + " manifest";
                    btn.addEventListener("click", function () {
                        viewApplicationManifest(m.operationId, app.application);
                    });
                    actions.appendChild(btn);
                });
                div.appendChild(actions);
                container.appendChild(div);
            });
        } catch (e) {
            $("clean-manifests").textContent = "Manifest listing unavailable: " + (e.message || e);
        }
    }

    async function viewManifest(summary) {
        try {
            var manifest = await api("/api/v1/clean/manifests/" + encodeURIComponent(summary.operationId));
            var detail = $("clean-manifest-detail");
            if (detail) detail.textContent = JSON.stringify(manifest, null, 2);
        } catch (e) {
            var detail = $("clean-manifest-detail");
            if (detail) detail.textContent = "Manifest unavailable: " + (e.message || e);
        }
    }

    async function viewApplicationManifest(operationId, application) {
        try {
            var manifest = await api("/api/v1/clean/manifests/"
                + encodeURIComponent(operationId) + "/applications/"
                + encodeURIComponent(application));
            var detail = $("clean-manifest-detail");
            if (detail) detail.textContent = JSON.stringify(manifest, null, 2);
        } catch (e) {
            var detail = $("clean-manifest-detail");
            if (detail) detail.textContent = application + " manifest unavailable: " + (e.message || e);
        }
    }

    var contextMenu = null;

    function closeContextMenu() {
        if (contextMenu) {
            contextMenu.style.display = "none";
            contextMenu.innerHTML = "";
        }
    }

    function showContextMenu(x, y, row) {
        closeContextMenu();
        contextMenu = $("clean-context-menu");
        var actions = [
            { label: "CLEAN ALL", scope: "GLOBAL" },
            { label: "CLEAN SESSIONS", scope: "SESSIONS_CHATS" },
            { label: "CLEAN PROJECTS", scope: "PROJECTS" },
            { label: "CLEAN REPOSITORIES", scope: "REPOSITORIES" },
            { label: "CLEAN EVO MODELS", scope: "EVO_MODELS" }
        ];
        actions.forEach(function (action) {
            var item = document.createElement("div");
            item.className = "ctx-item";
            item.textContent = action.label;
            item.addEventListener("click", function () {
                $("clean-scope").value = action.scope;
                closeContextMenu();
                preview();
            });
            contextMenu.appendChild(item);
        });
        contextMenu.style.display = "block";
        contextMenu.style.left = Math.max(4, Math.min(x, window.innerWidth - 230)) + "px";
        contextMenu.style.top = Math.max(4, Math.min(y, window.innerHeight - 170)) + "px";
    }

    function init() {
        var scopeFromQuery = new URLSearchParams(window.location.search).get("scope");
        if (scopeFromQuery) {
            var upper = scopeFromQuery.toUpperCase();
            var select = $("clean-scope");
            for (var i = 0; i < select.options.length; i++) {
                if (select.options[i].value === upper) {
                    select.value = upper;
                    break;
                }
            }
        }
        $("clean-preview-btn").addEventListener("click", preview);
        $("clean-execute-btn").addEventListener("click", execute);
        $("clean-confirm-check").addEventListener("change", updateConfirmState);
        $("clean-manifests-btn").addEventListener("click", loadManifests);
        document.addEventListener("mousedown", function (event) {
            if (contextMenu && !contextMenu.contains(event.target)) closeContextMenu();
        }, true);
        updateConfirmState();
        loadManifests();
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", init);
    } else {
        init();
    }

    window.EvoClean = { preview: preview, execute: execute, loadManifests: loadManifests,
        state: state };
})();
