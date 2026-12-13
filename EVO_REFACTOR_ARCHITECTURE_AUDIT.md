# EVO-REFACTOR — EVOLUTION ARCHITECTURE, MODES AND EXECUTION AUDIT

**Type:** read-only architectural audit  
**Repository:** `/home/petr/git/evolution-221126` (Evolution, Java 25 / RCP / OSGi / EMF)  
**Date:** 2026-12-13  
**Constraints honoured:** no production source, configuration or runtime changes; no Git operations; no training; no mode consolidation.  
**Evidence:** actual source (file:line), existing tests executed read-only.

---

# A. CURRENT ARCHITECTURE

## A.1 Single dispatch spine

```
OrchestratorServiceImpl.handle
  -> new KernelFacade().handle(request, context)          (OrchestratorServiceImpl.java:107/140/193/561)
     -> SessionManager session -> IterationManager        (KernelFacade.java:24-45)
        -> KernelFactory.create(...) when no kernel       (KernelFactory.java:45-160)
        -> iterationManager.handle(taskRequest)           (KernelFacade.java:~120)
           -> IterationManager.handle                     (IterationManager.java:393)
              -> darwinEngine.orchestrateEvolution(...)   (IterationManager.java:402-404)
```

`IterationManager` is the per-session state machine; `ADarwinEngine` is the execution unit. A `DarwinEngineRegistry` static map lets the UI reach the live engine by session id (`DarwinEngineRegistry.java:10-25`, consumers in `AiCommanderPage.java:1511/1531/1571`, `ProcessAdapterFactory.java:53`).

`EvolutionOrchestrator` is an **alternate facade**, not a second engine: its `handle` delegates to the same `KernelFactory.create(...)` + `kernel.handle(...)` (`EvolutionOrchestrator.java:73-82`). Its `executeTask`/`applyPatch` path is a task-level legacy executor used by self-dev (`TaskExecutor.java`), not the user-request spine.

## A.2 Darwin inheritance

```
BaseAiAgent
  └─ ADarwinEngine (abstract, 3849 lines)  implements IDarwinEngine, IMutationContract
       ├─ ChatEngine            (SIMPLE_CHAT)        instructions only
       ├─ CodingEngine          (ASSISTED_CODING)    instructions only
       │    ├─ DeveloperEngine  (DEVELOPER)          overrides evolve + runDarwinIteration (384 lines)
       │    ├─ MutationEngine   (MUTATION)           instructions + platformType only
       │    └─ CodingEngine2    @Deprecated, unused
       ├─ DarwinEngine          (DARWIN_MODE)        instructions only
       ├─ SelfDevelopmentEngine (SELF_DEV_MODE)      empty subclass
       ├─ MediatedEngine        (HYBRID_MANUAL_EXPORT) overrides evolve (target resolution)
       ├─ IntentReconstructionEngine (INTENT_RECONSTRUCTION) overrides runDarwinIteration (730 lines)
       ├─ LLMDarwinEngine       (FORGE)              overrides orchestrateEvolution (4056 lines)
       └─ DreamEngine           (DREAM_MODE)         overrides orchestrateEvolution (310 lines)

Commented-out / dead: SelfDevDarwinEngine, MediatedDarwinEngine, TaskDarwinEngine (whole class commented)
```

`ADarwinEngine` is the shared foundation **and** the generic workflow: `orchestrateEvolution` (line 177) → `handleIntentRouting` (3404) → `evolve` (544) evolutionary loop → `runDarwinIteration` (748). Engines that do not override these inherit the full evolutionary workflow.

## A.3 Three different "mode" concepts

| Concept | Type | Values | Used for |
|---|---|---|---|
| `AiMode` | EMF enum (`AiMode.java`) | LOCAL, HYBRID, REMOTE, PROXY, MEDIATED, INTENT, FORGE, DREAM, DEVELOPER | UI selection **and** provider routing **and** (indirectly) workflow |
| `PlatformType` | enum (`PlatformType.java`) | SIMPLE_CHAT, ASSISTED_CODING, DARWIN_MODE, SELF_DEV_MODE, HYBRID_MANUAL_EXPORT, INTENT_RECONSTRUCTION, FORGE, MUTATION, DREAM_MODE, DEVELOPER | engine selection |
| `PlatformMode` | class (`PlatformMode.java`) | type + autonomy/iteration/allowSelfModify/allowedPaths | UI fast-router result |

There is **no 1:1 mapping**. LOCAL/HYBRID/REMOTE/PROXY exist only in `AiMode`; SIMPLE_CHAT/ASSISTED_CODING/DARWIN_MODE/SELF_DEV_MODE/MUTATION exist only in `PlatformType`. `ModeRecognizer` has no branch for LOCAL/HYBRID/REMOTE/PROXY (`ModeRecognizer.determineType`, lines 48-120; `isForcedTechnicalMode` excludes them). Provider routing is real: `RoutingPolicyRegistry` selects LOCAL for `LOCAL/PROXY` (line 82), HYBRID (92), REMOTE (104), local fallback for MEDIATED/INTENT/DEVELOPER (114); `LlmRouter.sendLlmRequest` chooses the model by `AiMode` (89-100).

## A.4 Routing authorities (multiple, sequential, repeated)

1. UI fast router: `ModeRouter.routeFast(prompt, orchestrator)` (`AiCommanderPage.java:609`). Explicit overrides for DREAM/MEDIATED/INTENT/FORGE/DEVELOPER; LOCAL/HYBRID/REMOTE/PROXY fall through; `isSpecificProgrammingRequest` → DEVELOPER; cognitive pipeline fallback.
2. `KernelFacade.handle` re-resolves via `ModeRecognizer` when a kernel already exists (`KernelFacade.java:35-60`).
3. `KernelFactory.create` re-resolves via `ModeRecognizer` (`KernelFactory.java:51-60`).
4. `ADarwinEngine.handleIntentRouting` re-runs `PromptIntentAnalyzer` for every engine (3404+).
5. `ModeRouter.resolveFlow` maps modes to flows — **no callers** (only definitions at `ModeRouter.java:22`, `IterationManager.java:1003`). `AtomicFlow` is referenced only by itself. The flow layer is effectively dead.
6. Provider routing: `RoutingPolicyRegistry`/`LlmRouter` by `AiMode`.

## A.5 Shared vs mode-specific

**Shared (Darwin):** context/state machine, intent analysis (`handleIntentRouting`), evolution loop (`evolve`/`runDarwinIteration`), mediation (`MediationEngine`/`ContextCurator` called at 889/905/988), approval lock, telemetry, trajectory, capability registry, git/task services, `DarwinEngineRegistry`.

**Mode-specific:** FORGE training pipeline (`LLMDarwinEngine.orchestrateEvolution`), DREAM lifecycle (`DreamEngine.orchestrateEvolution`), INTENT exploration (`IntentReconstructionEngine.runDarwinIteration`), DEVELOPER harness delegation (`DeveloperEngine.runDarwinIteration`/`delegateToHarness`), MEDIATED target resolution (`MediatedEngine.resolveMediatedTarget`). CHAT/CODING/DARWIN/SELF_DEV/MUTATION add only instruction strings or a platform type.

---

# B. MODE RESPONSIBILITY MATRIX

| Mode | Darwin inheritance | Actual responsibility | Execution process | Independent implementation | Status |
|---|---|---|---|---|---|
| LOCAL (`AiMode.LOCAL`) | none (provider mode); chat path via `ChatEngine extends ADarwinEngine` | general interaction + provider selection | `RoutingPolicyRegistry` LOCAL; UI fast router falls through to intent/cognitive detection; chat short-circuit in `ADarwinEngine.handleIntentRouting` | **No Local instance.** Routing lives in KernelFactory/ModeRecognizer; chat in base/`ChatEngine` | **PARTIALLY IMPLEMENTED / local router MISSING** |
| HYBRID (`AiMode.HYBRID`) | none | local context build → remote model → local verify | `RoutingPolicyRegistry` HYBRID (92-98) | provider policy only | **VERIFIED as provider policy; no engine** |
| REMOTE (`AiMode.REMOTE`) | none | remote inference | `RoutingPolicyRegistry` REMOTE (104) | provider policy only | **VERIFIED as provider policy; no engine** |
| PROXY (`AiMode.PROXY`) | none | proxy model routing | LOCAL policy applies to PROXY (82) + `isProxy` model filter | provider policy only | **PARTIALLY IMPLEMENTED** |
| MEDIATED (`AiMode.MEDIATED`) | `MediatedEngine extends ADarwinEngine` | target resolution + context preparation | `MediatedEngine.evolve` → `super.evolve`; context prep via base `MediationEngine` | context prep is **shared base**, not mode-owned | **PARTIALLY IMPLEMENTED** |
| INTENT (`AiMode.INTENT`) | `IntentReconstructionEngine extends ADarwinEngine` | request understanding + project investigation | independent `runDarwinIteration` (54-150) using `IntentUnderstandingService`, exploration queue | **YES** (730 lines) | **VERIFIED engine; not mandatory in LOCAL chain** |
| FORGE (`AiMode.FORGE`) | `LLMDarwinEngine extends ADarwinEngine` | LLM training lifecycle | independent `orchestrateEvolution` (618) | **YES** (4056 lines) | **VERIFIED** |
| DREAM (`AiMode.DREAM`) | `DreamEngine extends ADarwinEngine` | experimental background cycle | independent `orchestrateEvolution` (36) + `executeDreamLifecycle` (129), gated by `WakeDreamCoordinator` | **YES** | **PARTIALLY IMPLEMENTED** (no autonomous scheduler) |
| DEVELOPER (`AiMode.DEVELOPER`) | `DeveloperEngine extends CodingEngine extends ADarwinEngine` | development via external harness | `evolve` (62) → base loop → `runDarwinIteration` (195) → `delegateToHarness` (141) → `HarnessSupervisor.supervise` | **YES** (384 lines) | **BROKEN** (duplicate harness execution, D1) |
| SIMPLE_CHAT (`PlatformType`) | `ChatEngine extends ADarwinEngine` | simple chat | base chat short-circuit; `ChatEngine` only instructions | NO (configuration variant) | **PARTIALLY IMPLEMENTED** |
| ASSISTED_CODING | `CodingEngine extends ADarwinEngine` | coding tasks | base evolutionary loop | NO (instructions only) | **PARTIALLY IMPLEMENTED** |
| DARWIN_MODE | `DarwinEngine extends ADarwinEngine` | evolutionary coding | base evolutionary loop | NO (instructions only) | **VERIFIED core / config variant** |
| SELF_DEV_MODE | `SelfDevelopmentEngine extends ADarwinEngine` | self-development | base loop + `PromptInstructions.isSelfIterativeMode` | NO (empty subclass) | **PARTIALLY IMPLEMENTED** |
| MUTATION | `MutationEngine extends CodingEngine` | interactive repo mutation | base loop; instructions + platformType | NO | **NOT VERIFIED** (outside mission list) |

---

# C. EXECUTION FLOW MATRIX

### A. Simple prompt: USER → LOCAL → MODEL → RESPONSE
1. UI `ModeRouter.routeFast` → SIMPLE_CHAT (greeting) or cognitive pipeline.
2. `KernelFactory` → `ChatEngine`.
3. `ChatEngine.orchestrateEvolution` (inherited) → `handleIntentRouting` detects chat/low confidence → `generateChatResponse` → `DONE`.
**Defects:** works, but the "LOCAL" instance is not the decision owner; three analyzers may run. ChatEngine's `getAgentInstructions` is evolutionary, not chat, if the path ever uses it.

### B. Intent analysis: USER → LOCAL → INTENT → LOCAL/SPECIALIZED
1. `ModeRecognizer.determineType` may return `INTENT_RECONSTRUCTION` only if `AiMode.INTENT` is explicitly selected or the intent reasoning text matches heuristics (lines 84-96).
2. `KernelFactory` creates `IntentReconstructionEngine`; `KernelFacade` may recreate the engine if the resolved type differs.
3. INTENT runs `runDarwinIteration` until `checkTermination`; it does **not** dispatch the user's request to a specialized engine; it records `reconstructedIntent`/`recommendedExecutionMode` in metadata.
**Defects:** LOCAL → INTENT is not an orchestrated transition; INTENT's recommendation is not automatically executed; no LOCAL owner.

### C. Development: USER → LOCAL → INTENT → DEVELOPER → HARNESS → VERIFICATION
1. `ModeRecognizer.isDeveloperMode` → `DeveloperEngine` (when explicit/DEVELOPER or intent maps to it).
2. `DeveloperEngine.evolve` injects context → `super.evolve` loop.
3. Each iteration: `runDarwinIteration` → discover → `delegateToHarness` → `HarnessSupervisor.supervise` (one adapter) → verify.
4. `getMinIterationLimit` forces **≥2** iterations for non-chat (3179-3182); the base loop forces continuation when `safetyCounter < minIterations` (611-620); DEVELOPER is not excluded.
**Defects:** **the harness can execute twice for one request** (D1); no idempotency key in `HarnessSupervisor`; no INTENT step in this path (unless explicitly selected).

### D. Context preparation: USER → LOCAL → INTENT → MEDIATED → LARGER MODEL
1. MEDIATED is `AiMode.MEDIATED` → `PlatformType.HYBRID_MANUAL_EXPORT` → `MediatedEngine`.
2. `MediatedEngine.evolve` resolves the target and calls `super.evolve`; the base loop calls `getMediationEngine().mediate(...)` every iteration (889/905/988).
3. The "larger model" step is manual/export (`MediatedInstructionModule`, prompt package); routing policy sends local for MEDIATED.
**Defects:** MEDIATED is not a distinct context-preparation process; mediation also runs for coding/self-dev modes; INTENT → MEDIATED is not linked.

### E. Training: USER → FORGE → PIPELINE → EVALUATION
1. `AiMode.FORGE` → `isForcedTechnicalMode` → `PlatformType.FORGE` → `LLMDarwinEngine`.
2. `LLMDarwinEngine.orchestrateEvolution` (618) runs its own dataset/training/validation/export pipeline (does not call `super.orchestrateEvolution`).
**Defects:** none found in dispatch; FORGE is genuinely independent. (Training correctness is outside this audit.)

### F. Background: DREAM → BACKGROUND → RESULT
1. `AiMode.DREAM` → `DreamEngine.orchestrateEvolution` (36).
2. `WakeDreamCoordinator.requestDreamStart(cycleId, isManual)` (91) gates eligibility; `executeDreamLifecycle` (111/129) runs the cycle; checkpoints persist.
3. `WakeDreamCoordinator` is a singleton, `dreamEnabled=false` by default (`evo.dream.enabled`, line 34). No scheduler/daemon calls `requestDreamStart` except `DreamEngine` itself; `KernelFacade` only calls `notifyWakeStart/End`.
**Defects:** "background execution" is request-driven, not autonomously scheduled; manual mode bypasses the enable flag (`isManual=true`).

---

# D. ARCHITECTURAL DEFECTS

### D1 — DEVELOPER executes the coding harness more than once per request — **P0**
- Evidence: `ADarwinEngine.getMinIterationLimit` forces `minIterations=2` for non-chat (3167-3182); `evolve` forces continuation while `safetyCounter < minIterations` for non-INTENT/MEDIATED (611-620); `DeveloperEngine.runDarwinIteration` calls `delegateToHarness` every iteration (195-237); `HarnessSupervisor.supervise` executes once per call with no lock/idempotency (85-121).
- Affected: DEVELOPER.
- Root cause: a global iteration policy is applied to a side-effecting mode.
- Consequence: duplicate source modifications, duplicate builds, duplicate harness sessions, non-deterministic results.
- Correction: per-mode side-effect budget (DEVELOPER = 1 harness run), idempotency key `(session, target, request hash)`, and a `SingleExecutionGuard`.

### D2 — Multiple conflicting mode-resolution authorities — **P1**
- Evidence: UI `ModeRouter.routeFast` (AiCommanderPage:609), `KernelFacade` (35-60), `KernelFactory` (51-60), `ADarwinEngine.handleIntentRouting` (3404+), `ModeRecognizer`. `ModeRouter.resolveFlow` is dead (no callers). Executed evidence: 4 of 51 mode tests fail — `PlatformModeFunctionalTest.testSimpleChatMode`/`testAssistedCodingMode` set `PlatformMode` directly but the router deliberately treats it as a non-authoritative cache, so a different engine executes; `ChatShortCircuitFixTest` fails on stale summary/mock expectations after the mediated output and `sendLlmRequest` API changed.
- Affected: all modes.
- Root cause: routing is not owned by one component.
- Consequence: displayed mode ≠ executed mode; repeated LLM intent analyses; non-deterministic routing; hard to trace.
- Correction: one `ExecutionPlan` resolver at the kernel boundary; all downstream layers consume the plan without re-analysis.

### D3 — `AiMode` conflates provider routing and workflow selection — **P1**
- Evidence: `AiMode` has LOCAL/HYBRID/REMOTE/PROXY **and** MEDIATED/INTENT/FORGE/DREAM/DEVELOPER; `PlatformType` has the workflow list; `ModeRecognizer.determineType` ignores LOCAL/HYBRID/REMOTE/PROXY.
- Affected: UI, routing, provider selection.
- Root cause: two orthogonal dimensions in one enum.
- Consequence: selecting LOCAL can execute ASSISTED_CODING/DEVELOPER; HYBRID/REMOTE/PROXY have no workflow identity; tests assert mode strings rather than plans.
- Correction: separate `InteractionMode`/`ProviderPolicy` from `ExecutionMode`/`WorkflowType`; keep a compatibility mapping for persisted EMF data.

### D4 — Most specialized modes are configuration variants of one workflow — **P1**
- Evidence: `ChatEngine`/`CodingEngine`/`DarwinEngine` override only `getAgentInstructions`; `SelfDevelopmentEngine` is empty; `MutationEngine` adds instructions; `MediatedEngine` only resolves a target then `super.evolve`; `ADarwinEngine.runDarwinIteration` runs mediation for all modes.
- Affected: SIMPLE_CHAT, ASSISTED_CODING, DARWIN_MODE, SELF_DEV_MODE, MUTATION, MEDIATED.
- Root cause: the generic evolutionary loop is the base implementation, not a shared service.
- Consequence: changing one mode's process requires editing the shared base (or adding overrides), violating independent evolvability.
- Correction: narrow `EngineContract` per mode; Darwin services composed, not inherited as the workflow.

### D5 — God classes — **P1**
- Evidence: `ADarwinEngine` 3,849 lines, `LLMDarwinEngine` 4,056; `ADarwinEngine` contains intent routing, chat, mediation, approval waiting, iteration policy, git/task services, telemetry, trajectory.
- Affected: all modes.
- Root cause: incremental accumulation in one base class.
- Consequence: high regression risk; mode changes touch unrelated behavior; difficult independent testing.
- Correction: extract `IntentRoutingService`, `ChatService`, `ApprovalService`, `IterationPolicy`, `MediationContextService`; keep `ADarwinEngine` as a thin lifecycle shell (or deprecate it in favour of composition).

### D6 — Dead/parallel architecture obscures the real design — **P2**
- Evidence: `ModeRouter.resolveFlow` no callers; `AtomicFlow` only self-referenced; `SelfDevDarwinEngine`/`MediatedDarwinEngine`/`TaskDarwinEngine` fully commented; `CodingEngine2` `@Deprecated` unused; `DarwinEngineFactory.createEngineForIntent` unused.
- Affected: maintainability, auditability.
- Correction: remove after a deprecation window; document the one real dispatch spine.

### D7 — INTENT/MEDIATED/LOCAL are not linked as designed — **P1**
- Evidence: no `LocalEngine`; `KernelFactory` routes directly to an engine; INTENT writes `recommendedExecutionMode` but does not dispatch; MEDIATED context prep is in the base and also runs for other modes; `handleIntentRouting` chat short-circuit bypasses specialized engines.
- Affected: LOCAL, INTENT, MEDIATED.
- Consequence: the intended LOCAL → INTENT → SPECIALIZED / MEDIATED chain is only partially realized.
- Correction: `LocalCoordinator` owns the per-prompt plan; `IntentService` returns a plan; `MediatedContextService` builds a `ContextPackage`; the kernel executes the plan once.

### D8 — Static global engine registry — **P2**
- Evidence: `DarwinEngineRegistry` static `ConcurrentHashMap` (10-25); registered in the `ADarwinEngine` constructor (174) and `KernelFacade` (206); UI reads it directly (AiCommanderPage 1511/1531/1571); unregistered on session shutdown (SessionManager 63-68, SessionContext 319, tested).
- Affected: UI, session lifecycle.
- Consequence: hidden coupling, lifecycle races, UI/engine divergence.
- Correction: session-scoped engine accessor (already partly via `SessionContainer`); keep the registry only as a read-only lookup or remove it.

### D9 — Approval is blocking and split across two mechanisms — **P1**
- Evidence: `awaitVariantApproval` calls `context.requestApproval(...)` then ignores the returned future and blocks on `approvalLock.wait()` with no timeout (3547-3571); `resumeApproval` notifies (3628-3636); the generic `OrchestratorServiceImpl.provideApproval` only completes the future (838-850), it does **not** notify the lock.
- Affected: DARWIN/CODING/DEVELOPER manual variant approval.
- Consequence: the generic approval path can leave the engine blocked; cancellation cannot break the wait; a lost notify hangs the request thread.
- Correction: single non-blocking approval API with timeout + cancellation + persisted pending approval; one completion path.

### D10 — DREAM has no autonomous scheduler — **P2**
- Evidence: `WakeDreamCoordinator` singleton, `dreamEnabled=false` default (`evo.dream.enabled`), `requestDreamStart` called only from `DreamEngine` (91); `KernelFacade` only `notifyWakeStart/End` (24-31/123); checkpoint recovery in `DreamCheckpointStore`.
- Affected: DREAM.
- Consequence: "background" DREAM is manual/request-driven; automatic cycles do not occur without a caller.
- Correction: a real `ScheduledExecutorService`/timer that calls `requestDreamStart` when idle and enabled, with persistence and cancellation.

### D11 — Provider/path controls are configuration, not enforcement — **P1**
- Evidence: `PlatformMode.getAutonomyLevel()` has no consumers; `getAllowedPaths()` is populated by `ModeRouter` (374-376) and asserted by tests, but no execution path checks it; `isAllowSelfModify()` is consulted only in `ReviewerAgent` (42).
- Affected: all modes, especially SELF_DEV/DEVELOPER/FORGE.
- Consequence: a displayed autonomy/path restriction does not actually constrain file writes.
- Correction: enforce allowed paths and self-modify at the tool/git/file-write boundary (one `AccessGuard`), fail closed.

### D12 — Hardcoded prompt-keyword branch in the kernel facade — **P2**
- Evidence: `KernelFacade.handle` intercepts prompts containing "acquire" + "data/dataset" and runs `CognitiveLoopEngine` (60-110), bypassing the selected engine.
- Affected: all modes.
- Correction: move to a registered capability/planner decision, not a string match in the facade.

### D13 — Mode registration is switch-based and duplicated — **P2**
- Evidence: `DarwinEngineFactory` switch (17-55), `ModeRecognizer` switches, `ModeRouter.routeFast` chain, `ProjectModelManager.getLlmModels` chain, UI combo. A new mode requires edits in several places.
- Correction: `Map<WorkflowType, EngineFactory>` + `ModeDescriptor`; register new modes without editing call sites.

### D14 — ChatEngine carries evolutionary instructions — **P3**
- Evidence: `ChatEngine.getAgentInstructions` returns "materialize architectural lineages" (19-27), while the chat path is a short-circuit.
- Correction: chat-specific instructions or remove the unused override.

### D15 — Empty/instruction-only subclasses — **P3**
- Evidence: `SelfDevelopmentEngine` (empty), `CodingEngine`/`DarwinEngine` (instructions only), `MutationEngine` (instructions + type).
- Consequence: the class hierarchy suggests specialization that does not exist; misleading for evolution.
- Correction: either implement mode processes or model them as `ModeDescriptor` configuration of a shared engine until they earn independence.

### D16 — Documentation/architecture drift — **P3**
- Evidence: commented engines, `CodingEngine2`, `MUTATION` absent from the mission's mode list, `ModeRouter.resolveFlow` dead.
- Correction: document the authoritative spine; delete dead code after deprecation; keep `MUTATION` if it is a real product mode (verify).

---

# E. TARGET ARCHITECTURE

## E.1 Principles
- **Darwin is a foundation of services, not a mandatory workflow.** It provides context/state, telemetry, trajectory/memory, approval, capability registry, resource admission and tool access. It does not own the mode's process.
- **Each specialized mode owns an `EngineContract` process** (`execute(ExecutionRequest) -> ExecutionResult`) and may be replaced independently.
- **LOCAL is a real coordinator instance**, not a provider label. It receives every prompt, decides direct-response vs intent vs dispatch, and transfers context.
- **INTENT produces a plan**, not side effects: structured `IntentResult` + `ExecutionPlan` (target, outcome, workflow, provider policy, autonomy).
- **MEDIATED is a distinct context-preparation service/engine**: builds a verified `ContextPackage` (scanner, curator, semantic extractor, completeness check) for a larger model; it is not the shared evolutionary loop.
- **One resolver authority**: a `ModeResolver`/`KernelDispatch` consumes explicit selection + intent + target and returns exactly one `ExecutionPlan`; no downstream re-analysis.
- **Separate orthogonal dimensions**: `ProviderPolicy` (LOCAL/HYBRID/REMOTE/PROXY) and `WorkflowType` (CHAT, CODING, DARWIN, INTENT, MEDIATED, FORGE, DREAM, DEVELOPER, SELF_DEV, MUTATION) instead of one `AiMode`.
- **Side-effect safety**: every mode declares an execution budget and idempotency key; DEVELOPER runs one harness per request unless explicitly continued.

## E.2 Components

```
LocalCoordinator (LOCAL instance)
  ├─ DirectChatService (simple prompt)
  ├─ IntentService (INTENT) -> IntentResult + ExecutionPlan
  ├─ MediatedContextService (MEDIATED) -> ContextPackage -> LargerModelClient
  └─ EngineDispatcher -> EngineRegistry.get(WorkflowType) -> EngineContract

DarwinServices (composition, shared)
  ├─ Session/Context/State        ├─ Telemetry/Events
  ├─ Memory/Trajectory            ├─ ApprovalService (non-blocking, timeout)
  ├─ CapabilityRegistry           ├─ ResourceAdmission
  ├─ ToolAccess + AccessGuard     └─ CheckpointStore

EngineRegistry: Map<WorkflowType, EngineFactory>
  CHAT | CODING | DARWIN | INTENT | MEDIATED | FORGE | DREAM | DEVELOPER | SELF_DEV | MUTATION
ProviderRouter: LOCAL | HYBRID | REMOTE | PROXY (independent of workflow)
```

## E.3 Relationships
- `LocalCoordinator` is the only entry point for user prompts; it may hand off to `IntentService` and then to an engine, or invoke `MediatedContextService`.
- Engines never call `PromptIntentAnalyzer` and never re-resolve modes.
- `FORGE`, `DREAM`, `DEVELOPER`, `INTENT` remain independent processes; `CHAT`/`CODING`/`DARWIN`/`SELF_DEV`/`MUTATION` may share a *service* but each has its own `EngineContract` implementation (even if initially a configuration of a shared engine, the boundary must be explicit and replaceable).
- Provider policy is orthogonal and applied by the engine's model client, not by the workflow selector.

---

# F. REFACTORING PLAN

| Phase | Priority | Scope | Modules | Changes | Dependencies | Risks | Acceptance | Regression |
|---|---|---|---|---|---|---|---|---|
| P0 | P0 | DEVELOPER single execution | controller/selfdev, controller/harness | per-mode iteration policy (DEVELOPER=1), `ExecutionGuard` idempotency key, harness lock | none | low | one request = one harness run (test) | `DarwinDeveloperModeIntegrationTest`, `HarnessSupervisorTest`, new duplicate test |
| P1 | P1 | Single mode resolution | controller/orchestration, view | `ModeResolver` + `ExecutionPlan`; remove re-analysis in KernelFacade/KernelFactory/ADarwinEngine; delete dead `ModeRouter.resolveFlow` usage | P0 | medium | selected workflow == executed engine for all modes | `DarwinModesAndRoutingRegressionTest`, `ModeRouterTest`, `PlatformModeFunctionalTest` |
| P1 | P1 | Split AiMode | model, controller, view | `ProviderPolicy` + `WorkflowType`; EMF compatibility mapping; UI combo reads descriptors | P1 | medium (persistence) | LOCAL/HYBRID/REMOTE/PROXY never silently become another workflow; mapping tests | `HybridModeTest`, `LocalModeForgeIsolationTest`, migration test |
| P1 | P1 | LOCAL coordinator | controller/orchestration | `LocalCoordinator` owns prompt → intent → dispatch; `ChatEngine` becomes direct-chat service | P1 | medium | simple prompt, intent prompt, specialized dispatch all traceable | `ChatShortCircuitFixTest`, `ExplicitModeIntentBypassTest`, new E2E |
| P1 | P1 | MEDIATED context service | controller/mediation, controller/selfdev | extract `MediatedContextService` (`TargetScanner`+`ContextCurator`+`SemanticExtractor`), completeness check; `MediatedEngine` uses it; other modes stop running mediation unless needed | P1 | medium | MEDIATED produces a `ContextPackage`; INTENT/MEDIATED distinct | `MediatedModeIntegrationTest`, `MediatedModeComprehensiveVerificationTest` |
| P2 | P1 | Approval service | controller/orchestration | non-blocking `CompletableFuture` + timeout + cancellation + persistence; single completion path | P1 | medium | no thread hang; generic approval resumes engine | `DarwinApprovalGateTest`, new timeout/cancel tests |
| P2 | P1 | AccessGuard | controller/tools, controller/selfdev | enforce `allowedPaths`/`allowSelfModify` at file/git write boundary | P1 | medium | out-of-path write rejected | new guard tests, developer isolation |
| P2 | P2 | Darwin composition | controller/selfdev | extract intent/chat/approval/iteration policy from `ADarwinEngine`; narrow base | P1 | high | engines testable in isolation; <1500-line base | all Darwin tests |
| P2 | P2 | Engine registry | controller/selfdev | `Map<WorkflowType, EngineFactory>`; delete switch duplication | P1 | low | new mode registers without editing call sites | `DarwinEngineRobustnessTest`, factory tests |
| P2 | P2 | DREAM scheduler | controller/dream | real scheduled executor + eligibility + checkpoint recovery | P1 | medium | DREAM runs autonomously when enabled; manual still works | `WakeDreamCoordinatorTest`, new scheduler test |
| P3 | P3 | Dead code removal | controller/selfdev | remove commented engines, `CodingEngine2`, `createEngineForIntent`, dead flow layer | P2 | low | compile + regression | full suite |
| P3 | P3 | Docs | all | authoritative architecture + mode contracts | P2 | low | docs match code | doc review |

**Do not consolidate** FORGE/DREAM/DEVELOPER/INTENT/MEDIATED into one workflow. Consolidation is justified only for the duplicated **routing/flow/dead-code layers**, not for the specialized processes.

---

# G. TEST PLAN

| # | Area | Type | Test |
|---|---|---|---|
| 1 | Darwin inheritance | unit | every engine is an `ADarwinEngine`/`EngineContract`; registry maps all workflows |
| 2 | Independent init | unit | create each engine in its own session; no shared mutable state |
| 3 | Independent execution | integration | each engine handles a request without touching another engine's state |
| 4 | LOCAL standalone | unit/integration | prompt → direct chat response; no engine loop |
| 5 | LOCAL → INTENT | integration | ambiguous prompt invokes INTENT; plan returned |
| 6 | INTENT → specialized | integration | plan dispatches exactly one engine; no duplicate |
| 7 | INTENT vs MEDIATED | unit | INTENT produces intent/plan; MEDIATED produces ContextPackage; assertions distinguish |
| 8 | MEDIATED context quality | unit/integration | package contains target files, dependencies, constraints; completeness check |
| 9 | FORGE independent | integration | FORGE never calls the base evolutionary loop; training pipeline invoked |
| 10 | DREAM background | unit/integration | scheduler triggers when idle/enabled; paused on wake; checkpoint recovery |
| 11 | DEVELOPER single harness | integration | one request = one `HarnessSupervisor.supervise` call; failure/cancel paths |
| 12 | HYBRID/REMOTE/PROXY | unit | provider policy selection and model choice; no workflow mutation |
| 13 | UI→runtime | integration | selected `AiMode`/combo → `ExecutionPlan.workflow` matches executed engine |
| 14 | Failure isolation | integration | engine A failure does not change engine B/session state |
| 15 | Cancellation/recovery | integration | cancel breaks loop/approval; checkpoint restore; interrupt |
| 16 | Independent replacement | integration | replace one `EngineFactory` with a stub; other modes unaffected |

Existing tests already cover several areas: `DarwinModesAndRoutingRegressionTest`, `CoderDeveloperSeparationTest`, `LocalModeForgeIsolationTest`, `HybridModeTest`, `DarwinApprovalGateTest`, `PlatformModeFunctionalTest`, `ModeRouterTest`, `ExplicitModeIntentBypassTest`, `ChatShortCircuitFixTest`, `DarwinDynamicModeLifecycleTest`, `HarnessSupervisorTest`, `MediatedModeIntegrationTest`, `IntentModeComprehensiveIntegrationTest`, `WakeDreamCoordinatorTest`, `DarwinExecutionLifecycleTest`, `NativeEvoProviderIndependenceTest`.

---

# H. FINAL ARCHITECTURAL VERDICT

**1. Is the current architecture fundamentally suitable?**  
**Partially.** The dispatch spine (Orchestrator → KernelFacade → IterationManager → engine) and per-session isolation are sound foundations. But routing is fragmented, `AiMode` conflates provider and workflow, most modes are configuration variants of one god-class workflow, LOCAL is not an instance, MEDIATED is not a distinct process, and DEVELOPER can execute the harness twice.

**2. Is Darwin an appropriate common foundation?**  
**Yes**, if it becomes a **service composition** rather than the mandatory workflow. FORGE, DREAM, INTENT and DEVELOPER already demonstrate that independent processes can sit on it.

**3. Are the specialized modes architecturally justified?**  
**Yes.** FORGE (training), DREAM (background), INTENT (understanding/investigation), MEDIATED (context preparation) and DEVELOPER (harness development) are genuinely distinct responsibilities. CHAT/CODING/DARWIN/SELF_DEV/MUTATION currently have weak implementation independence but valid responsibilities; they should remain and earn real processes rather than be merged.

**4. Where is consolidation actually necessary?**  
Consolidate the **duplicated mode-resolution authorities**, the **dead flow layer** (`ModeRouter.resolveFlow`/`AtomicFlow` usage), and the **dead/deprecated engine files**. Not the specialized modes.

**5. Where would consolidation damage the architecture?**  
Merging FORGE/DREAM/DEVELOPER/INTENT/MEDIATED into one generic workflow would destroy the independent experimentation the platform is for. `AiMode` must not be "simplified" by deleting HYBRID/REMOTE/PROXY.

**6. Most critical defects:**  
D1 (DEVELOPER duplicate harness execution, P0), D2/D3 (fragmented routing + provider/workflow conflation, P1), D9 (approval can hang), D11 (autonomy/path controls not enforced), D4/D5 (configuration-variant modes + god classes).

**7. What should be changed first?**  
1. **P0:** single-execution guard + per-mode iteration policy for DEVELOPER.  
2. **P1:** one `ModeResolver`/`ExecutionPlan`, with `AiMode` split into provider policy + workflow.  
3. **P1:** introduce `LocalCoordinator` and a dedicated `MediatedContextService`; make INTENT return a plan.  
4. **P1:** non-blocking approval with timeout/cancel and an enforced `AccessGuard`.  
5. **P2:** extract Darwin services from `ADarwinEngine`, replace switches with an engine registry, add a real DREAM scheduler, remove dead code.

**Do not** collapse modes, do not remove HYBRID/REMOTE/PROXY, and do not prescribe one universal execution pipeline. The target is a shared Darwin foundation with independently replaceable specialized instances.

---

## Appendix — Executed commands and results (read-only)

**Audit tests executed (existing tests only; no source change):**

```bash
./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=DarwinModesAndRoutingRegressionTest,CoderDeveloperSeparationTest,LocalModeForgeIsolationTest,HybridModeTest,DarwinApprovalGateTest,PlatformModeFunctionalTest,ModeRouterTest,ExplicitModeIntentBypassTest,ChatShortCircuitFixTest,DarwinDynamicModeLifecycleTest,HarnessSupervisorTest
```

**Result: 51 tests, 47 passed, 4 failed** (BUILD FAILURE on the test goal).

| Failing test | Evidence / root cause |
|---|---|
| `PlatformModeFunctionalTest.testSimpleChatMode` (line 73) | sets `PlatformMode(SIMPLE_CHAT)` directly; the current router treats `PlatformMode` as a derived cache and re-classifies the prompt, so the expected chat response is not produced. Confirms the mode-authority ambiguity (D2/D3). |
| `PlatformModeFunctionalTest.testAssistedCodingMode` (line 98) | same `PlatformMode`-as-authority mismatch; the expected task is not executed by the resolved engine. Confirms D2/D3. |
| `ChatShortCircuitFixTest.testAnalyzeInMediatedModeDoesNotShortCircuitToChat` | the behavior is correct (a mediated export package was produced); the assertion expects the older `"Evolution completed"` summary. Stale test oracle. |
| `ChatShortCircuitFixTest.testHiInMediatedModeSTILLShortCircuitsToChat` | the mock overrides `AiService.sendRequest`, but the chat path now calls `aiService.sendLlmRequest`/`LlmRouter`; the mock is bypassed. Test-harness drift. |

Interpretation: failures 1–2 are direct evidence of the **selected-vs-executed mode ambiguity**; failures 3–4 are stale test oracles/harness mocks. None proves that a specialized engine fails to execute. Tests and source were **not** modified.

Note: the surefire report directory also contains reports from earlier runs; only the 51 tests above were executed in this audit.

Other inspection commands: `find`, `grep`, `sed`, `wc` over the controller/model/view/test bundles (all read-only).

*No production source, configuration, runtime state, Git state or model was changed during this audit.*
