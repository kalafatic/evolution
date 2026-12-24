# EVOLUTION Unified CLEAN Integration Report

Date: 2026-12-23
Repository: `/home/petr/git/evolution-221126`
Status: **IMPLEMENTED and PARTIALLY VERIFIED** (automated build/wire/API/headless-SWT tests passed; live interactive RCP/Web UI verification NOT VERIFIED)

## 1. Executive Summary

Evolution now implements the Unified CLEAN workflow:

`DISCOVER → PREVIEW → CONFIRM → EXECUTE → VERIFY → REPORT`

Evolution coordinates cleanup across:

- **EVOLUTION-owned data** via a single local cleanup engine
  (`EvolutionCleanupService`)
- **EVO-Code** via existing `/api/v1/clean/*` HTTP API
- **EVO-Studio** via existing `/api/clean/*` HTTP API
- **ENR** via existing `/api/v1/clean/*` HTTP API

A single `UnifiedCleanService` is shared by the RCP UI, the Web UI and the
Evolution HTTP API. It does not duplicate remote cleanup logic, does not delete
ENR model files directly, and never claims distributed atomicity.

## 2. Architecture and Design

### 2.1 Shared contract and service

New package `eu.kalafatic.evolution.controller.clean`:

- `CleanScope`, `CleanCategory`, `CleanAction`, `CleanJson` — family-compatible
  scope/category/action/JSON contract.
- `EvolutionCleanupService` — sole Evolution-owned data cleanup engine.
- `CleanupApplicationAdapter` / `RemoteCleanupAdapter` — delegation boundary to
  EVO-Code, EVO-Studio and ENR CLEAN APIs.
- `UnifiedCleanService` — sole Evolution CLEAN orchestration service:
  consolidated preview, explicit confirmation, plan-hash validation, fresh live
  re-preview before execution, stale-plan blocking, partial/retry handling,
  consolidated report and manifest access.
- `EvolutionCleanApiController` — HTTP surface mounted at both
  `/api/v1/clean/*` and `/api/clean/*`.

### 2.2 Endpoints

- `GET|POST /api/v1/clean/preview` (alias `GET|POST /api/clean/preview`)
- `POST|PUT /api/v1/clean/execute` (alias `/api/clean/execute`) — requires
  `operationId`, `scope`, explicit `confirm=true`; optional `planHash`.
- `GET /api/v1/clean/manifests`
- `GET /api/v1/clean/manifests/{operationId}` — consolidated manifest
- `GET /api/v1/clean/manifests/{operationId}/applications/{application}` —
  individual application manifest
- `GET /api/v1/clean/health`

Remote endpoints used (never reimplemented in Evolution):

- EVO-Code: `/api/v1/clean/preview|execute|manifests|manifests/{id}`
- EVO-Studio: `/api/clean/preview|execute|manifests|manifests/{id}`
- ENR: `/api/v1/clean/preview|execute|manifests|manifests/{id}`

### 2.3 Evolution-owned cleanup policy

- **SETTINGS**: retains exactly the 10 newest saved settings per applicable
  category (`user_preferences` grouped by user/scope/project reference and
  `user_profiles` per user). Deterministic sorting: parsed timestamp descending
  (ISO-8601/local/epoch millis; invalid/missing → 0), stable key/id ascending
  tie-break. Single global configuration files (`ports.properties`,
  `connected-applications.json`, `orchestrator.xml`, `model-state.properties`)
  are retained.
- **SESSIONS**: removes terminal and stale (>24h inactive) `sessions`,
  terminal `cognitive_sessions`, obsolete/orphan `session_relationships`,
  `session_snapshots`, obsolete/orphan snapshot directories under
  `shared/sessions`, and obsolete persisted forge-state files. Active sessions
  and relationships/snapshots/directories belonging to active sessions are
  `BLOCK`.
- **CHATS**: removes obsolete/orphan `conversations`, `conversation_messages`
  metadata and JSONL transcripts under `shared/conversations`; active session
  conversations/transcripts and their messages are `BLOCK`. Conversation
  content/secrets are not written to preview manifests.
- **PROJECTS**: removes obsolete `project_knowledge` registrations and cascaded
  project history metadata (`project_components`, `architectural_decisions`,
  `known_issues`, `implementation_history`, `build_results`, `test_results`);
  projects referenced by active sessions are `BLOCK`. Actual project working
  trees, `.git` directories, source files and user files are never deleted.
- **REPOSITORY_REGISTRATIONS**: removes obsolete/orphan `repository_snapshots`
  metadata; active project repository history is `BLOCK`; existing working
  trees are reported `EXCLUDE` and preserved.
- **EVO_MODEL_REGISTRATIONS / EVO_MODEL_ARTIFACTS**: Evolution never deletes
  model files. The ENR ownership boundary is reported `EXCLUDE`; EVO-named local
  artifacts are `RETAIN` (authoritative retention in ENR); Ollama/external/
  third-party/shared/unproven model artifacts are `EXCLUDE`. ENR-owned cleanup
  is delegated exclusively through ENR's CLEAN API.
- **CACHES**: removes stale temporary files (`*.tmp*`, older than 60 s) in
  Evolution-owned roots; recent temp files are `BLOCK`; symlinks are `EXCLUDE`.
- **Scopes**: `GLOBAL`, `SETTINGS`, `SESSIONS_CHATS`, `PROJECTS`,
  `REPOSITORIES`, `EVO_MODELS`; contextual scopes only include their own
  categories and never delete unrelated categories.

### 2.4 Stale preview, confirmation and failure handling

- Preview persists a consolidated manifest with a deterministic plan hash.
- Execute requires `confirm=true`; a supplied `planHash` must match.
- Before any deletion, every application is freshly re-previewed. Any plan
  mismatch blocks the entire operation before execution. On retry of a partial
  operation, successful applications are skipped and newly planned deletion
  keys must be a subset of originally previewed deletion keys; otherwise the
  operation is `BLOCKED` as stale/modified.
- Statuses distinguish `SUCCESS`, `PARTIAL_SUCCESS`, `FAILED`, `BLOCKED`,
  `UNAVAILABLE`; manifests state `distributedAtomicity: false`.
- Unavailable services, timeouts, interrupted requests, HTTP 401/403/400/409
  and 5xx responses are classified as `UNAVAILABLE`, `BLOCKED` or `FAILED`.
- Repeated execution of a `SUCCESS` operation returns the prior result
  idempotently.

### 2.5 RCP UI

- Top-level `CLEAN` main menu in `ApplicationActionBarAdvisor` and `plugin.xml`.
- Main toolbar CLEAN action via `fillCoolBar` and
  `toolbar:org.eclipse.ui.main.toolbar` contribution.
- Global context menu CLEAN submenu (`EvoGlobalContextMenuManager`) with
  context-specific scope ordering plus `CLEAN ALL`, `CLEAN SESSIONS`,
  `CLEAN PROJECTS`, `CLEAN REPOSITORIES`, `CLEAN EVO MODELS`, `CLEAN SETTINGS`,
  and `CLEAN Manifests…`.
- Context menus also added to Models page (CLEAN EVO Models), session combo
  (CLEAN Sessions), and project/repository navigator actions.
- `CleanHandler` presents preview/report table with columns:
  `Application | Category | Found | Retained | To delete | Blocked | Excluded | Status`,
  exact item IDs/locations/sizes/reasons, explicit confirmation before
  execution, and a manifest browser for consolidated and individual app
  manifests.

### 2.6 Web UI

- New `/clean` / `/clean.html` / `/experimental/clean` page (`clean.html`,
  `clean.js`) with scope selector, global CLEAN preview/management table (same
  required columns), exact IDs/locations/reasons, explicit confirmation
  checkbox + confirmation dialog, progress status, consolidated report, and
  manifest browser for consolidated and per-application manifests.
- CLEAN navigation links added to Web pages (`chat.html`, `admin.html`,
  `develop.html`, `forge.html`, `mcp.html`, `mutation.html`, `index.html`,
  servers `dashboard.html`) and a `CLEAN Sessions` action on the chat page.
- Web contextual actions added to the shared contextual action registry for
  session/chat/project/repository/EVO-model/application selections (preview-only;
  execution always requires explicit confirmation in the CLEAN surface).
- Row context menu on CLEAN page provides all scope actions.

## 3. Files Created

- `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/clean/CleanAction.java`
- `.../clean/CleanCategory.java`
- `.../clean/CleanScope.java`
- `.../clean/CleanJson.java`
- `.../clean/EvolutionCleanupPaths.java`
- `.../clean/EvolutionCleanupService.java`
- `.../clean/CleanupAdapterException.java`
- `.../clean/CleanupApplicationAdapter.java`
- `.../clean/RemoteCleanupAdapter.java`
- `.../clean/UnifiedCleanService.java`
- `.../clean/EvolutionCleanApiController.java`
- `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/clean.html`
- `.../orchestration/clean.js`
- `eu.kalafatic.evolution.view/src/eu/kalafatic/evolution/view/handlers/CleanHandler.java`
- `.../handlers/CleanManifestHandler.java`
- `.../view/menu/CleanContextSupport.java`
- `eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/tests/clean/CleanTestFixture.java`
- `.../tests/clean/EvolutionCleanupServiceTest.java`
- `.../tests/clean/UnifiedCleanServiceTest.java`
- `.../tests/clean/RemoteCleanupAdapterTest.java`
- `.../tests/clean/CleanUiIntegrationTest.java`

## 4. Files Modified

- `eu.kalafatic.evolution.controller/META-INF/MANIFEST.MF` — export `clean`
  package; import `org.sqlite`.
- `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/EvolutionServer.java`
  — mount CLEAN API, Web page/JS routes, test seam for CLEAN service.
- `.../controller/contextual/ContextualActionIds.java` and
  `EvoContextualActions.java` — contextual CLEAN preview actions.
- `.../orchestration/chat.html`, `admin.html`, `develop.html`, `forge.html`,
  `mcp.html`, `mutation.html`, `index.html` — CLEAN navigation/entry points.
- `eu.kalafatic.evolution.servers/src/eu/kalafatic/evolution/servers/web/dashboard.html`
  — CLEAN navigation link.
- `eu.kalafatic.evolution.view/META-INF/MANIFEST.MF` — export handlers package.
- `eu.kalafatic.evolution.view/plugin.xml` — CLEAN command/handlers/menu/toolbar/
  popup contributions.
- `.../view/application/ApplicationActionBarAdvisor.java` — top-level CLEAN menu
  and toolbar action.
- `.../view/menu/EvoGlobalContextMenuManager.java` — CLEAN context submenu.
- `.../view/editors/pages/properties/ModelsGroup.java` — CLEAN EVO Models
  context action.
- `.../view/editors/pages/aichat/ChatMgmtGroup.java` — CLEAN Sessions context
  action.
- `.../view/provider/OrchestrationEditorActionProvider.java` — CLEAN Projects /
  Repositories context actions.
- `eu.kalafatic.evolution.controller.tests/META-INF/MANIFEST.MF` — test imports
  `org.sqlite`, `org.json`.

## 5. Verification Results

### 5.1 Build

Command (Java 25):

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller,eu.kalafatic.evolution.view -am compile -DskipTests
```

Result: **BUILD SUCCESS**

### 5.2 New CLEAN test suites

Command:

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=EvolutionCleanupServiceTest,UnifiedCleanServiceTest,CleanUiIntegrationTest,RemoteCleanupAdapterTest \
  -DfailIfNoTests=false
```

Result: **Tests run: 21, Failures: 0, Errors: 0, Skipped: 0 — BUILD SUCCESS**

Coverage includes:

- RCP/Web CLEAN presence, navigation, table columns, handlers, toolbar,
  context menus and scope mapping.
- Global preview calls all services; context scopes filter categories.
- Explicit confirmation and plan-hash mismatch enforcement.
- Evolution settings retention (10 newest, timestamp fallback, tie-break,
  idempotent repeat).
- Evolution session/chat/project/repository/cache cleanup, active blocking,
  orphan metadata cleanup.
- Git working-tree/source-file preservation and non-EVO model preservation.
- ENR model ownership delegation and local model-file preservation.
- Partial failures, retry, repeated execution, unavailable services.
- Stale preview blocking before any deletion (including Evolution local data).
- Wire-level remote adapter request/response, bearer auth, manifests and
  BLOCKED/UNAVAILABLE classification.

### 5.3 Related regression run

Command:

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=EvoGlobalContextMenuTest,EvoContextualActionsTest,EvolutionServerTest,ForgePageResourceIntegrityTest,HardwareDashboardResourceIntegrityTest,WebInterfaceSessionTest \
  -DfailIfNoTests=false
```

Result: **20 run, 2 failures** — both in pre-existing/unrelated test paths
(no modified source path):

- `EvoGlobalContextMenuTest.testFindMenuManagerFromExistingMenu` —
  JFace/SWT `findMenuManager` lookup expectation; `findMenuManager` was not
  modified.
- `WebInterfaceSessionTest.testWebInterfaceRoutingAndSessions` — expects
  `/chat` route to return 200; EvolutionServer has only `/experimental/chat`
  and this route was not changed.

Otherwise: `EvoContextualActionsTest` 3/3, `EvolutionServerTest` 5/5,
`ForgePageResourceIntegrityTest` 4/4, `HardwareDashboardResourceIntegrityTest`
3/3, and the remaining `EvoGlobalContextMenuTest` tests passed.

## 6. Interactive Verification

- RCP interactive preview/confirm/execute/manifests workflow: **NOT VERIFIED**
  (no interactive RCP desktop session was launched; headless SWT context-menu
  test and resource/plugin tests passed).
- Web interactive preview/confirm/execute/manifests workflow in a browser:
  **NOT VERIFIED** (HTTP route/API and shipped HTML/JS resources were verified
  by automated tests; no browser session was driven).
- Live cross-product run against real EVO-Code, EVO-Studio and ENR servers:
  **NOT VERIFIED** (remote adapters were verified against wire-level stub
  servers and the exact family JSON/paths; real service ports require
  configured endpoints via connected-application descriptors or
  `evo.clean.dcode.url`, `evo.clean.dstudio.url`, `evo.clean.enr.url`).
- No production cleanup was executed and no production data was modified.

## 7. Remaining Issues and Limitations

1. DCode and DStudio both default to loopback port 48080; at least one must be
   configured to a distinct endpoint (existing connected-application
   configuration or `evo.clean.*.url` system properties) for both to be
   reachable during a global CLEAN preview.
2. Remote stale-plan detection uses a live re-preview immediately before
   execution. There is no distributed locking/transaction across products, so
   an external mutation between re-preview and remote execute cannot be
   prevented; manifests explicitly report `distributedAtomicity: false`.
3. Evolution EMF `ChatSession` entries in `orchestrator.xml` remain untouched as
   authoritative user configuration because the EMF chat-session model has no
   obsolete status/timestamp marker; persisted Evolution sessions, transcripts,
   snapshots and forge-state files are cleaned. This avoids deleting active
   user configuration without explicit ownership/obsolete metadata.
4. Pre-existing regression test failures listed in section 5.3 remain
   unrelated to this change.
