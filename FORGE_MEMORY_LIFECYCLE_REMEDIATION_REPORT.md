# FORGE Memory Lifecycle Remediation Report

> **Architecture update (2026-12-22):** This report records the earlier lifecycle remediation. The subsequent comprehensive memory-architecture remediation is documented in `FORGE_JVM_MEMORY_ARCHITECTURE_REPORT.md` / `.json` and supersedes the earlier pre-start heap gate behavior (`System.gc()` hint/blocking removed), explicit heap release calls (removed in favor of scoped candidate execution and streaming checkpoint serialization), and adds zero-copy tensor/attention/tokenizer improvements. Historical incident evidence and earlier test results remain valid.

- **Report ID:** `FORGE_MEMORY_LIFECYCLE_REMEDIATION`
- **Generated:** `2026-12-22T07:20:41+01:00`
- **Repository:** `/home/petr/git/evolution-221126`
- **Java / stack:** Java 25 (`/usr/lib/jvm/java-25-openjdk-amd64`), Eclipse RCP/Equinox/OSGi, Tycho, EMF, SWT, existing Forge/ENR GPU runtime
- **Original experiment (not modified by this task):** `/home/petr/workspace/forge-output/experiments/26edfb11-d4de-4c95-befc-9bcd4c73ea4b`
- **Original dataset (not modified):** `/home/petr/workspace/datasets/prepared_e4803b8de48b068e_prep_phase-4.7_qual_evodata-quality-policy-8_clean_conservative-clean-1.evodata`

## Status Matrix

| Requirement / Scope | Status | Evidence |
|---|---|---|
| Memory-lifecycle remediation implementation | **IMPLEMENTED** | Source changes below; module compile succeeds |
| Focused tests 1–10 + bounded production-path test | **UNIT_TESTED** — 11/11 PASS | `ForgeMemoryLifecycleRemediationTest` |
| Relevant regression tests | **UNIT_TESTED** — 127/127 PASS | Focused Tycho regression run |
| GPU module tests | **UNIT_TESTED** — 33/33 PASS | `eu.kalafatic.evolution.gpu/pom.xml test` |
| Bounded production-path verification | **PRODUCTION_PATH_VERIFIED** | Real `LLMDarwinEngine` candidate search + real `EvoLlmTrainer` CPU path; real `GpuTrainingAdapter` test |
| Original experiment recoverability | **ORIGINAL_EXPERIMENT_RECOVERABLE** | Read-only inspection + code recovery path; original not mutated/resumed |
| Full production-scale 144M-parameter training/search | **FULL_PRODUCTION_TRAINING_NOT_RUN** | Explicitly avoided |

## Executive Summary

The Forge autonomous candidate search was remediated in the existing classes without adding a parallel training engine, optimizer, checkpoint format, dataset cache, session manager or GPU memory manager. The changes:

1. Eliminate cross-candidate retention of full `TrainingCheckpoint` and weight snapshot payloads.
2. Add deterministic cleanup/release for trainer, GPU adapter and checkpoint payloads, including release after checkpoint persistence and after candidate failure/exception.
3. Fix `ForgeSessionManager` duplicate active-trainer key cleanup so completed adapter/trainer objects cannot remain reachable.
4. Persist candidate metrics, candidate lifecycle state (`SCREENING`, `SCREENED`, `REFINING`, `REFINED`, `INTERRUPTED`, `FAILED`), experiment `candidateIds`, search state and explicit interrupted experiment state.
5. Make completed candidate stages readable/reusable without loading multi-gigabyte payloads; recover candidates 1 and 2 from durable checkpoints/metrics without retraining, keep interrupted/missing candidates restartable, and allow candidate 4 to run.
6. Verify checkpoint durability by atomic write, metadata-only identity verification and checkpoint pairing without duplicating checkpoint bytes.
7. Share an immutable candidate dataset view across candidates and isolate/clear caches at lifecycle boundaries.
8. Preserve existing checkpoint (`EVO_CHK_V2`) and experiment metadata compatibility; old checkpoints without newer trailers remain readable.
9. Preserve ranking behavior and the existing 144,851,968-parameter AUTO configuration; no caps, thresholds, margins, heap size or GPU policy changes were made.

The original experiment was not mutated. Full production-scale training was not launched.

## Modified Files and Components

All changes are in the existing Forge/EVO architecture. No new training/optimizer/checkpoint/session/memory manager was introduced.

### 1. `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/api/TrainingCheckpoint.java`

- Added `payloadLoaded` / `bestValidationWeightsLength` metadata state.
- Added `captureFlat(...)`: captures checkpoint from flat optimizer moment/variance arrays directly into per-tensor checkpoint lists without building intermediate `Map<String,float[]>` moment maps.
- Added `loadMetadataOnly(Path)`: reads header/identity/architecture/loss/scheduler/best-weights-length/trailer metadata while skipping all large numeric payloads; returns `isPayloadLoaded()==false` and `getRetainedPayloadBytes()==0`.
- Added `WeightsOnly` and `loadWeightsOnly(Path)`: loads only model weights plus identity/architecture metadata for winner restoration; skips moments, variances, tokenizer vocabulary and resume payload.
- Added `releasePayload()`, `isPayloadLoaded()`, `getRetainedPayloadBytes()`, `getBestValidationWeightsLength()`.
- Updated `hasBestValidationWeights()` to preserve metadata-based presence after payload release.
- Updated `capture`/`load` bookkeeping for `bestValidationWeightsLength`.
- Reduced `restoreInto` transient copies: one optimizer-state copy per tensor is stored under canonical and legacy keys instead of cloning the same tensor twice.
- Existing `EVO_CHK_V2` write/read layout and trailer ordering remain unchanged; legacy readers/checkpoints remain compatible.

### 2. `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/device/GpuTrainingAdapter.java`

- Made model reference releasable (`private EvoLlmModel model`).
- `captureCheckpoint(...)` now calls `TrainingCheckpoint.captureFlat(...)` using the adapter's flat moment arrays instead of allocating per-tensor moment maps.
- Added `releaseResources()` (idempotent: clears listeners, downloaded moments, best weights, resume reference, active session/training controller, reusable mask/history/reasons, model reference), `isReleased()`, and `getRetainedPayloadBytes()`.
- Detaches the resume checkpoint reference after restore without mutating a caller-owned `TrainingCheckpoint` object.
- `releaseResources()` detaches (does not mutate) caller-owned resume checkpoint payload; ownership remains with the caller, which releases it at lifecycle end.

### 3. `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/impl/llm/EvoLlmTrainer.java`

- Made model reference releasable.
- `captureCheckpoint(...)` now copies optimizer moments into flat buffers via `EmbeddedAdamW.copyMomentsFlat(...)` and calls `TrainingCheckpoint.captureFlat(...)`.
- Added `EmbeddedAdamW.copyMomentsFlat(...)`.
- Added deterministic `releaseResources()`, `isReleased()`, `getRetainedPayloadBytes()` (clears best snapshot/optimizer/controller/listeners/reasons/loss history/model reference; detaches resume reference without mutating caller checkpoint).

### 4. `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/ForgeExperimentStore.java`

- Added `CandidateState.INTERRUPTED`.
- Added durable lifecycle APIs:
  - `registerCandidateAttempt(...)`: creates/updates candidate metadata before training starts and adds candidate id to experiment `candidateIds`.
  - `ensureCandidateIdInExperiment(...)`: idempotently updates `candidateIds`.
  - `recordCandidateStageResult(...)`: merges screening/refinement metrics into durable `metrics.json`, updates candidate state/reason and `lastCompletedPhase`.
  - `saveSearchState(...)` / `loadSearchState(...)`: persists/loads search outcome/criteria/classifications/winner in experiment metadata.
  - `markExperimentInterrupted(...)`: marks experiment `INTERRUPTED` with timestamp/reason/search state; experiment remains discoverable by `listIncompleteExperiments()` and `resumeOrCreateExperiment(...)`.
- Added checkpoint access/verification helpers:
  - `checkpointPathIfExists(...)`
  - `loadCheckpointMetadataOnly(...)` (identity-checked metadata-only read)
  - `loadCheckpointWeightsOnly(...)` (identity-checked weights-only read)
  - `savePhaseCheckpointPair(...)`: atomic write of BEST once, then hard link (or atomic copy fallback if hard links are unsupported) to LATEST, followed by metadata-only verification of both files and identity. Preserves the existing `best-checkpoint.chk`/`latest-checkpoint.chk` layout while eliminating duplicate checkpoint bytes where hard links are supported.
  - `verifyCheckpoint(...)`: checks existence/size and metadata-only identity.
- `saveCheckpoint(...)` now also ensures candidate id is present in experiment metadata after durable write.

### 5. `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/SuccessiveHalvingSearch.java`

- Added `StageType { SCREEN, REFINE }`.
- Added `SearchInterruptedException` carrying candidate and `TrainingFailureClass`.
- Added default `CandidateRunner.runStage(config, stage, epochs)` preserving binary/source compatibility for existing runners that implement only `run(config, epochs)`.
- Extended `SearchResult` with `interrupted` flag (old constructor preserved).
- Screening and refinement loops now catch `SearchInterruptedException`, record the resource classification, and return an interrupted result instead of incorrectly marking the candidate as a normal training failure or continuing to additional candidates.

### 6. `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/LLMDarwinEngine.java`

- Removed retained `candidateCheckpoints` and `weightSnapshots` maps from the candidate search path.
- Added immutable shared candidate dataset view:
  - `CandidateDatasetView` holding unmodifiable `allSamples`/`trainSamples`/`valSamples`.
  - `getOrCreateCandidateDataset(...)` keyed by `configuredVocabSize_seqLen_maxSamples`; returns the same view and same `TrainingSample` instances to candidates with the same key; candidates receive only shallow list copies for compatibility (`new ArrayList<>(datasetView.trainSamples)` etc.).
  - `cachedCandidateSamples` replaced by `cachedCandidateDatasets`; cache cleared at search end/cleanup.
- Added `ensureHeapCanStartCandidate(...)` boundary gate: checks `MemoryAdmissionService.snapshotHeapOnly()`/`assessPressure()`; only on HIGH+ issues one boundary GC hint (not primary remediation) then re-evaluates; blocks candidate start when still HIGH/CRITICAL/RECOVERY_REQUIRED and records candidate `INTERRUPTED` + returns `RESOURCE_UNAVAILABLE`.
- Rewrote `runAutonomousCandidateSearch(...)` to:
  - Use durable `ForgeExperimentStore` (`resumeOrCreateExperiment`, fallback temp store only when unavailable).
  - Use recovery-first runner: `loadRecoverableCandidateStage(...)` before any model allocation/training; reuse completed SCREEN/REFINE stages; heal missing `metrics.json` with recovered metrics without changing candidate state; log no-retraining reuse.
  - Register candidate attempts before training; persist candidate metrics/state on completion, failure, resource block or heap interruption.
  - Persist search state (`COMPLETED`/`FAILED`/`INTERRUPTED`) and update experiment metadata (`markExperimentComplete`/`markExperimentFailed`/`markExperimentInterrupted`), including winner and per-stage criteria/classifications.
  - Release all candidate resources in `finally`; release GPU admission lease.
  - Release `overallWinner.trainedWeights` after copying weights into the final refinement model so refinement does not retain a duplicate full-weight payload.
- Added `loadRecoverableCandidateStage(...)` (public static): metadata-only recovery validation (candidate state, checkpoint exists, checkpoint metadata-only identity/architecture/seqLen/vocab/fingerprint match); metrics from `metrics.json` when present and valid; legacy fallback reconstructs metrics from checkpoint header/trailer; corrupt/truncated/incompatible checkpoints return null and are treated as restartable; never returns resource-blocked/interrupted stages as completed.
- Added `candidateConfigJson(...)`, `candidateMetricsJson(...)`, `checkpointMatchesCandidate(...)`, `readCheckpointMetadataOnly(...)`, `findCandidateWeightsCheckpoint(...)`, `buildSearchStateJson(...)`, `persistInterruptedSearch(...)`, `logCandidateReport(...)`.
- Rewrote `candidateResultFromSearch(...)` to load only winning candidate weights via `TrainingCheckpoint.loadWeightsOnly(...)`, verify experiment/candidate identity, architecture and dataset fingerprint, and release checkpoint payload after loading.
- Added `loadResumeCheckpointForStage(...)`: validates candidate resume checkpoint metadata-only first; rejects corrupt/incompatible/incomplete checkpoints with explicit log; loads full payload only for the active candidate/stage.
- Added `trainCandidateForSearchStage(...)`: single-candidate lifecycle with heap gate, immutable dataset reuse, real GPU/CPU training (same device admission/no silent CUDA→CPU fallback), validation samples passed to both GPU and CPU trainers, checkpoint capture/persist/verification, metrics/state persistence, `SearchInterruptedException` on heap-pressure interruption, deterministic release of checkpoint/trainer/adapter/model/resume payload/GPU lease in `finally`.
- Updated `persistCandidateCheckpoint(...)` to accept phase, persist one verified BEST/LATEST pair via `savePhaseCheckpointPair`, mark candidate state, and return false on failure so candidate cannot be classified `SUCCESS` without durable checkpoint.
- Updated `persistRefinementCheckpoint(...)` to release checkpoint payload in `finally` immediately after atomic save.
- Added release of GPU adapter/CPU trainer and `refineResumeChk` payload in final refinement, and released winning candidate weight copy after restoration into `winningModel`.
- Updated legacy `runOfflineTraining(...)` to use the shared immutable dataset view, not clear shared sample lists, and deterministically release its `GpuTrainingAdapter` in `finally`.
- Added `clearEngineRunCaches()` clearing `cachedCandidateDatasets` (and existing corpus/tokenizer caches).
- Existing `enforceRefinementHeapPressure(...)` behavior retained; heap abort no longer loses durable completed candidates and now records interrupted candidate/search/experiment state.

### 7. `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/ForgeSessionManager.java`

- Fixed `completeActiveTrainer(...)` to remove **both** resolved key and raw caller session id from `activeTrainers`, `activeGpuTrainers` and `trainerListeners`, and to detach listeners from both GPU adapter references when present. This removes the duplicate-reference retention path for completed candidate adapters/trainers.

### 8. New focused test class

`eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/tests/ForgeMemoryLifecycleRemediationTest.java`

Contains tests 1–10 plus bounded production-path verification test.

## Before / After Lifecycle

### Before remediation

1. Dataset/tokenizer prepared; screening candidates generated.
2. For each candidate:
   - prior checkpoint loaded into heap and retained in `candidateCheckpoints`;
   - candidate trained; `weightSnapshots` retained a full copy of weights for every completed candidate;
   - checkpoint captured with redundant moment-map/clone copies plus best-weights duplicate;
   - same full checkpoint written twice (`latest` + `best`);
   - metrics not persisted; candidate state only `SCREENED`;
   - GPU adapter/trainer model/moments/best/resume references not released;
   - session registry could retain adapter under raw session key.
3. Candidate 3 starts while candidates 1/2 checkpoint payloads (~4.63 GB) and weight snapshots (~1.16 GB) remain live; candidate 3 capture adds several GB of copies; heap is exhausted.
4. Heap pressure requests stop; candidate 3 has no durable checkpoint/state; search throws; experiment metadata remains stale `RUNNING` with empty `candidateIds`; no metrics/winner; restart would retrain candidates 1/2.

### After remediation

1. Dataset/tokenizer prepared; immutable candidate dataset view created once per key and shared (no per-candidate sample duplication beyond shallow wrappers).
2. Before each candidate stage:
   - heap boundary gate checks `MemoryAdmissionService.PressureState`; if HIGH+ still after one boundary hint, candidate is not started, recorded `INTERRUPTED`, and search returns an interrupted result without continuing.
   - recovery check runs first using metadata-only checkpoint read + metrics/legacy checkpoint header; completed SCREEN/REFINE stages are reused without training and metrics are healed into `metrics.json` if missing.
3. Active candidate only:
   - candidate attempt registered durably before training (`candidateIds` updated);
   - training through existing `EvoLlmTrainer` or `GpuTrainingAdapter` (no parallel engine); no silent CUDA→CPU fallback;
   - one full payload captured; `TrainingCheckpoint.captureFlat` path used; one atomic checkpoint write followed by hard link/copy for `latest`/`best`; checkpoint verified via metadata-only read;
   - checkpoint payload released immediately after persistence; candidate metrics and state (`SCREENED`/`REFINED`) persisted durably;
   - adapter/trainer resources and resume payload released in `finally` on success, exception, validation failure or heap-stop; GPU lease released;
   - session registry removes both resolved and raw keys and listeners.
4. Heap pressure during training:
   - candidate stopped; state recorded `INTERRUPTED` with metrics/reason; no unverified checkpoint claimed;
   - `SuccessiveHalvingSearch` returns `interrupted=true`; experiment marked `INTERRUPTED` with durable search state;
   - previously completed candidates remain durable and reusable; interrupted candidate remains explicitly restartable.
5. Winner selection:
   - search ranking unchanged (`valLoss` when finite, otherwise `trainLoss`; divergent/invalid/unstarted resource-blocked candidates eliminated);
   - winner weights loaded via weights-only checkpoint read with identity/architecture/fingerprint verification (no optimizer/best payload loaded);
   - search state and experiment completion metadata persisted with winner and stage criteria/classifications;
   - duplicate winner weight list released after copying into the refinement model.
6. Final refinement:
   - existing streaming/refinement path unchanged; refinement checkpoint payloads released after each atomic save; adapter/trainer and resume payload released deterministically; winner copy released.

## Heap Measurements and Retention Accounting

### Incident architecture accounting (from read-only evidence)

- Parameters: `144,851,968`
- One full float payload (`4` bytes/float): `579,407,872` bytes
- One checkpoint containing weights + AdamW M + AdamW V + best-validation weights: `4 × 579,407,872 = 2,317,631,488` payload bytes
- Observed checkpoint file: `2,317,697,564` bytes
- Retained candidate checkpoints for two completed candidates: `2 × 2,317,631,488 = 4,635,262,976` bytes
- Retained weight snapshots for two completed candidates: `2 × 579,407,872 = 1,158,815,744` bytes
- Combined retained payload before candidate 3: `5,794,078,720` bytes (~5.79 GB)
- Additional candidate-3 live/capture payload copies in old code: approximately 5–6 GB (model, adapter moments/best weights, old per-tensor moment maps, checkpoint clones and copies); combined live payload footprint before corpus/tokenizer/runtime baseline is conservatively ~11.6–12.2 GB.
- Incident runtime log (`20261222-0558_task`) exact heap evidence:
  - JVM heap maximum `heapMax=16384MB` (16 GiB), with AUTO sizing `jvmHeapBudget=17179869184` bytes.
  - Candidate 1 completed `06:22:02` (`SUCCESS`, `steps=267`).
  - Candidate 2 at `search-step-1` (`06:22:11`, immediately after candidate 1 retained) was already `HIGH` at `heapUsed=13038MB / 16384MB`; candidate 2 ran at `ELEVATED` `10,433–12,617 MB` and completed `06:42:00` (`SUCCESS`, `steps=267`).
  - Candidate 3 GPU admission succeeded `06:42:04` (`READY_GPU`, `freeMiB=15293`, `requiredBytes=3240013824`) and then hit `RECOVERY_REQUIRED heapUsed=15821MB / 16384MB` at `search-step-1` (`06:42:07`), terminating `06:42:10` with `FORGE-OOM-CONTAINMENT`.
  - Candidate 1/2 `candidateCheckpoints` + `weightSnapshots` retention therefore consumed the headroom needed by candidate 3; GPU admission/VRAM was not the failure.
- Checkpoint disk footprint per candidate in original experiment: `2 × 2,317,697,564 = 4,635,395,128` bytes; two candidates total experiment directory `9,270,792,507` bytes (including metadata).

### Remediation test heap measurements (bounded real JVM, not production model)

From `ForgeMemoryLifecycleRemediationTest` output (`[MEM-LIFECYCLE-HEAP]`):

- Sequential candidate boundary test (`test03`, 4 candidates, real CPU trainer + checkpoint pair persist + release):
  - candidate-1 boundary: `heapUsedMB=377`, `heapMaxMB=30688`, `retainedBytes=0`
  - candidate-2 boundary: `heapUsedMB=377`, `heapMaxMB=30688`, `retainedBytes=0`
  - candidate-3 boundary: `heapUsedMB=377`, `heapMaxMB=30688`, `retainedBytes=0`
  - candidate-4 boundary: `heapUsedMB=377`, `heapMaxMB=30688`, `retainedBytes=0`
- Bounded production-path search end (`test11`): `heapUsedMB=473`, `heapMaxMB=30688`, with all released candidate/trainer checkpoint objects reporting `retainedPayloadBytes=0`; end pressure state not `CRITICAL`/`RECOVERY_REQUIRED`.

These bounded measurements prove lifecycle retention does not accumulate across candidates at the object/lifecycle level. They are not a substitute for full production-scale heap profiling (full production training was not run).

## Dataset Sharing Evidence

- Added immutable `CandidateDatasetView` in `LLMDarwinEngine`:
  - `allSamples`, `trainSamples`, `valSamples` are unmodifiable lists backed by shared `TrainingSample` objects.
  - Keyed by `configuredVocabSize + "_" + seqLen + "_" + maxSamples`.
- `getOrCreateCandidateDataset` returns the **same view instance** for the same key; test `test02` invoked via the real engine method and verified:
  - `view1 == view2` for same key (even with an equal corpus string copy),
  - `all1.get(0) == all2.get(0)` (same sample object),
  - attempt to mutate list throws `UnsupportedOperationException`,
  - different sequence length creates a separate view key.
- Candidate training receives shallow list wrappers (`new ArrayList<>(datasetView.trainSamples/valSamples)`) for existing trainer/list API compatibility; shared samples are not copied.
- Legacy `runOfflineTraining` no longer clears the shared sample list; it clears only its own temporary train/val wrappers.
- Candidate dataset cache is cleared at search end/cleanup; original dataset archive was never written or modified. No artificial corpus/token/sample caps were added.

## Cleanup Evidence

- **Checkpoint payloads:** `TrainingCheckpoint.releasePayload()` clears large weight/moment/variance/best arrays; `test01` verifies captured checkpoint has payload before persist and `0` bytes after release; `test04` verifies metadata-only read has `isPayloadLoaded()==false`, `0` retained bytes and still reads identity/architecture/loss fields.
- **Trainer/adapter objects:** `EvoLlmTrainer.releaseResources()` / `GpuTrainingAdapter.releaseResources()` verified via `getRetainedPayloadBytes()==0` and `isReleased()==true` after normal and failure paths (`test01`, `test03`, `test08`).
- **Session registry:** `test08` registered/unregistered unique CPU trainer and real GPU adapter through `ForgeSessionManager` and verified via reflection that `activeTrainers`, `activeGpuTrainers`, and `trainerListeners` no longer contain the session key after unregistration. It also verifies GPU cleanup on normal run, requested-stop path, and incompatible-resume validation exception; CPU cleanup on incompatible-resume exception.
- **Refinement checkpoints:** `persistRefinementCheckpoint` releases checkpoint payload in `finally`; final refinement releases GPU/CPU trainer resources, resume payload, and winner weight duplicate after restore.
- **Lease/caches:** search/training `finally` releases GPU admission lease; `clearEngineRunCaches` clears candidate dataset/tokenizer caches at run end.

## Checkpoint Durability and Recovery Evidence

- `savePhaseCheckpointPair` writes BEST atomically, creates LATEST via hard link (or atomic copy fallback), verifies both via metadata-only identity read. `test04` verifies:
  - both paths exist and have equal non-zero size,
  - on Linux `Files.isSameFile(best, latest)` is true (no duplicated bytes),
  - metadata-only read returns correct architecture/epochs/losses with no payload allocation,
  - wrong-candidate identity validation rejects,
  - full load still works with experiment/candidate identity and losses,
  - metrics are persisted to `metrics.json` and candidate id added to experiment metadata.
- Checkpoint persistence failure now returns false and prevents candidate `SUCCESS` classification/trained state.
- Recovery path:
  - `loadRecoverableCandidateStage` validates candidate metadata state, checkpoint existence, identity, architecture, seqLen, vocab and dataset fingerprint using metadata-only read.
  - For legacy/interrupted experiments without `metrics.json`, reconstructs metrics from checkpoint header (`lastTrainLoss`, `lastValLoss`, optimizer steps, processed tokens).
  - Corrupt/truncated checkpoints caught and return `null` (restartable, never reused); `test05` verifies this with a truncated checkpoint.
  - `test05` verifies state `SCREENED` candidate recovered with matching losses/steps; `INTERRUPTED` candidate without checkpoint returns `null`; experiment `INTERRUPTED` state/search state/`resumeOrCreateExperiment` recovery behaves correctly.
- Idempotency:
  - `test06` runs `SuccessiveHalvingSearch` twice with a durable runner. First run trains screen stages and promoted refinement stages; second run recovers all stages from durable checkpoint/metrics and performs **0 training calls**, produces the same winner, and retains durable metrics files.
  - Bounded production test `test11` prefilled candidates 1 and 2 as `SCREENED` with valid durable checkpoints and fixed file mtimes, then ran real `LLMDarwinEngine.runAutonomousCandidateSearch` with real CPU training for candidates 3/4 and refinement for promoted candidates 1/2. It verified candidates 1/2 screening checkpoints were **not modified** (mtimes unchanged), candidates 3/4 received real screening training with durable metrics/checkpoints (`started=true`, `steps>0`, finite `trainLoss`), promoted candidates 1/2 received real refinement checkpoints with resumed epochs/steps, experiment finalized `COMPLETED`, `candidateIds` length 4, search state winner recorded, and no `.tmp` checkpoint artifacts remained.

## Search Idempotency and Original Experiment Recoverability

- **Focused verification:** `test06` (durable search rerun zero training calls) and `test11` (real engine recovery skips completed candidates, runs next candidates) PASS.
- **Original experiment:** read-only inspection confirms candidates 1/2 have complete valid durable checkpoints and `SCREENED` metadata; candidate 3 has no durable directory/checkpoint; candidate 4 uninitialized. With the new recovery path, a future resumption against the same dataset fingerprint would:
  - reuse candidate 1 and candidate 2 screening checkpoints/metrics without training (and heal missing `metrics.json`),
  - treat candidate 3 as restartable (fresh attempt; durable `INTERRUPTED` marker if interrupted again),
  - run candidate 4 after prior stages,
  - persist search state/winner and final experiment state rather than leaving stale `RUNNING`.
- **Not executed against original experiment:** original experiment remains untouched; no candidate retraining, checkpoint overwrite, metadata write or resume was performed. Classification `ORIGINAL_EXPERIMENT_RECOVERABLE` is based on read-only artifact validation plus verified code paths; actual full recovery remains for a future authorized production run.

## Heap Pressure Handling Evidence

- `MemoryAdmissionService` pressure classification verified in `test07`:
  - 80% heap -> `HIGH`
  - 90% heap -> `CRITICAL`
  - 97% heap -> `RECOVERY_REQUIRED` (`requiresStop()==true`)
- `SuccessiveHalvingSearch` interruption behavior verified: first candidate success remains classified `SUCCESS`; second candidate raising `SearchInterruptedException` yields `result.interrupted=true`, no false winner, preservation of completed candidate classification, resource classification for interrupted candidate.
- Durable interruption state verified: completed candidate remains recoverable; interrupted candidate without checkpoint remains restartable; experiment marked `INTERRUPTED` with search state and discoverable by `resumeOrCreateExperiment`.
- In production candidate loop, heap pressure during candidate training triggers stop, records candidate `INTERRUPTED`, throws `SearchInterruptedException` caught by search, persists interrupted search/experiment state, and preserves completed outputs. No test allocates artificial heap pressure or raises `-Xmx`; classification and interruption semantics were tested deterministically.

## GPU Lifecycle Evidence

- No external GPU processes (Ollama/`llama-server`/ENR) were killed, unloaded or reconfigured at any point.
- No silent CUDA→CPU fallback and no GPU safety margin changes.
- GPU adapter cleanup:
  - `GpuTrainingAdapter.releaseResources()` clears model, last moments/variance, best weights, resume reference, active session/controller, listeners; idempotent.
  - `test08` exercised real `GpuTrainingAdapter` construction/training in this environment, verified checkpoint payload release, adapter release (`isReleased`, `getRetainedPayloadBytes()==0`), release idempotency, requested-stop cleanup path, and incompatible-resume exception cleanup path; also verified session registry cleanup.
- GPU module command `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -f eu.kalafatic.evolution.gpu/pom.xml test`: **33 tests, 0 failures, 0 errors, 0 skipped**. This included `GpuTrainingProcessTest` real `CUDA_GPU` training on `NVIDIA GeForce RTX 5070 Ti`, `GpuCheckpointStateTest` and `GpuSmallProfileSmokeTest` (passed in 6.343 s in this run). External GPU occupancy may vary between runs; no attempt was made to change it.

## Ranking Regression Evidence

- `test09` verifies validation-loss ranking, training-loss fallback when validation is non-finite, divergence elimination, and refined-stage selection; ranking rules and `SuccessiveHalvingSearch` `usable()` semantics were not changed.
- Existing `CandidateSearchTest` and `ForgeProductionFailureRemediationTest` also passed in the regression run.

## Existing Checkpoint / Experiment Compatibility Evidence

- `test10` hand-crafted legacy `EVO_CHK_V2` checkpoint without token/controller/resume trailers and verified:
  - existing `TrainingCheckpoint.load` still reads runId/epochs/steps/losses/fingerprint and defaults processed tokens to 0;
  - new `loadMetadataOnly` reads metadata with no payload and exact fields;
  - new `loadWeightsOnly` reads weights and metadata with no error;
  - old experiment candidate state `SCREENED` with no `metrics.json` and no search state is recoverable using checkpoint header fallback.
- Existing checkpoint compatibility regression tests passed: `ForgeExperimentStoreTest`, `TrainingCheckpointControllerStateTest`, `TrainingCheckpointTokenAccountingTest`, `TrainingResumeLifecycleTest`, `ForgeBestCheckpointRestoreTest`, `EvoLlmTrainerBestCheckpointTest`, `ForgeCheckpointResumeStateRegressionTest`, `NativePipelineRegressionTest`, `CheckpointContinuationTest`, `CheckpointDeterminismTest`, `SyntheticTrainingLoopAuditTest` and GPU `GpuCheckpointStateTest`.
- Existing format layout (`EVO_CHK_V2`, trailers `EVO_CHK_TOK`/`EVO_CHK_CTRL`/`EVO_CHK_RESUME`) and experiment JSON layout unchanged; new fields (`searchState`, `metrics.json`, `INTERRUPTED`) are additive and old readers tolerate/ignore them.

## Test Commands and Actual Results

### Module compile and focused test class

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=ForgeMemoryLifecycleRemediationTest -DfailIfNoTests=false
```

Result: **Tests run: 11, Failures: 0, Errors: 0, Skipped: 0 — PASS**

Tests:
1. `test01_sequentialCandidateCleanupReleasesMemoryBetweenCandidates` — PASS
2. `test02_candidateDatasetViewIsImmutableAndReusedAcrossCandidates` — PASS
3. `test03_memoryRetentionDoesNotGrowAcrossSequentialCandidates` — PASS
4. `test04_checkpointPairDurabilityVerificationAndMetrics` — PASS
5. `test05_interruptedRecoveryReusesCompletedCandidateAndRestartsIncomplete` — PASS
6. `test06_repeatedSearchReusesDurableStagesAndNeverRetrains` — PASS
7. `test07_heapPressureInterruptsSearchWithoutLosingDurableCandidates` — PASS
8. `test08_sessionRegistryAndGpuAdapterCleanupOnSuccessAndFailure` — PASS
9. `test09_rankingUsesValidationLossWithTrainFallbackAndEliminatesDiverged` — PASS
10. `test10_legacyCheckpointAndExperimentFormatsRemainReadable` — PASS
11. `test11_boundedProductionSearchRecoversCompletedCandidatesAndRunsNext` — PASS (`PRODUCTION_PATH_VERIFIED`, bounded configuration)

### Focused regression suite

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest='ForgeExperimentStoreTest,TrainingCheckpointControllerStateTest,TrainingCheckpointTokenAccountingTest,TrainingResumeLifecycleTest,ForgeBestCheckpointRestoreTest,EvoLlmTrainerBestCheckpointTest,ForgeCheckpointResumeStateRegressionTest,NativePipelineRegressionTest,ForgeGpuStreamingWeightUpdateTest,CandidateSearchTest,ForgeProductionFailureRemediationTest,ForgeSessionLifecycleRegressionTest,ForgeSessionManagerIncrementalTest,CheckpointContinuationTest,CheckpointDeterminismTest,MemoryAdmissionServiceTest,BoundedMemoryScalingTest,ForgeGpuBackwardAccumulationRegressionTest,ForgeWorkloadConsistencyTest,SyntheticTrainingLoopAuditTest,ForgeAutoConfiguratorTest,ForgeMemoryLifecycleRemediationTest' \
  -DfailIfNoTests=false
```

Result: **Tests run: 127, Failures: 0, Errors: 0, Skipped: 0 — PASS**

### GPU module

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -f eu.kalafatic.evolution.gpu/pom.xml test
```

Result: **Tests run: 33, Failures: 0, Errors: 0, Skipped: 0 — PASS**

### Final focused re-run after last source refinement

After adding metrics healing on recovery and winner/dataset release refinements:

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest='ForgeMemoryLifecycleRemediationTest,ForgeExperimentStoreTest' -DfailIfNoTests=false
```

Result: **Tests run: 17, Failures: 0, Errors: 0, Skipped: 0 — PASS**

Note: the 127-test regression run above reflects the immediately preceding revision that already contained all functional changes except the final additive recovery-metrics heal; the final additive heal was re-verified by the 17-test run and clean compilation of the full reactor.

## Bounded Production-Path Verification Details

`test11_boundedProductionSearchRecoversCompletedCandidatesAndRunsNext` exercises the real production method `LLMDarwinEngine.runAutonomousCandidateSearch` with real existing components (`ForgeExperimentStore`, `SimpleBPETokenizer`, `DatasetBuilder`, `EvoLlmTrainer`, `SuccessiveHalvingSearch`, `TrainingCheckpoint`, `ForgeSessionManager` state isolation) under a bounded tiny configuration:

- Tiny AUTO base via `ForgeAutoConfigurator.Config.fromTrainingConfiguration`: `vocab=64, dModel=16, heads=1, blocks=1, dff=32, maxSeqLen=16, epochs=1`, CPU device property (`evo.forge.device=CPU`), isolated temp project/state/home.
- Pre-populated durable experiment with candidates 1 and 2 as `SCREENED` with valid checkpoints/metrics and very low validation losses; their screening checkpoint files were stamped with fixed mtime.
- Ran production search: candidates 1 and 2 screening stages were recovered (no retraining; checkpoint mtimes unchanged); candidates 3 and 4 trained through real CPU engine and produced durable metrics/checkpoints (`steps>0`, finite loss, `SUCCESS`); promoted candidates 1 and 2 refined through real resumed training (refinement checkpoints completed epochs `>=2`, steps `>4`, `SUCCESS`); final search state `COMPLETED`, experiment `COMPLETED`, `candidateIds` length 4, winner recorded, no `.tmp` artifacts; each checkpoint pair had equal size.
- Heap after bounded search: `heapUsedMB=473 / heapMaxMB=30688`, pressure not critical/recovery; all released lifecycle objects reported `retainedBytes=0` in boundary tests.

This is real engine orchestration and real trainer execution, but at a tiny bounded scale; it does not claim full 144M-parameter production completion.

## Original Experiment Recovery Status

- **Status:** `ORIGINAL_EXPERIMENT_RECOVERABLE`
- **Original experiment modified:** NO (read-only inspection only; no resume/training/checkpoint write performed).
- **Read-only verified current state:**
  - experiment remains `state=RUNNING`, `candidateIds=[]`, metadata SHA-256 `d8819269212132f54a9bf2183a83402fa2500d38c1e4435060effac1675e4e77`;
  - candidate 1 and candidate 2 both `SCREENED` with complete `latest`/`best` checkpoints of `2,317,697,564` bytes, valid identity/architecture/dataset fingerprint, finite losses (`6.651884 / 6.131270` and `6.842930 / 6.383043`) and best-validation weights present;
  - candidate 3 absent (restartable); candidate 4 absent (can run);
  - total experiment directory usage unchanged from read-only inventory: `9,270,792,507` bytes.
- **Expected recovery behavior when a future authorized resume runs:** reuse candidate 1/2 screening stages from metadata-only reads (no retraining); heal missing `metrics.json`; train candidate 3 as a fresh/restartable candidate; then continue candidate 4/refinement/search completion normally. Because candidate 1/2 were never refined, refinement for promoted candidates still executes as normal work. No winner exists yet; final refinement/export/publication remain pending.
- **Not performed:** full resume against the original experiment or full production training (`FULL_PRODUCTION_TRAINING_NOT_RUN`).

## Remaining Issues and Limitations

1. **Full production training/search not run:** no full 144M-parameter Cosmopedia candidate search/refinement was executed. The original experiment remains in its original read-only state with stale `RUNNING` metadata, empty `candidateIds` and no `metrics.json` for candidates 1/2 until an authorized resume run is performed.
2. **Bounded vs production memory:** bounded lifecycle tests verify object retention release and monotonic boundary behavior, not full 144M model heap profile under production load. The arithmetic root cause is based on exact artifact sizes/formats and pre-remediation code inspection.
3. **Hard-link fallback:** on filesystems without hard-link support, `savePhaseCheckpointPair` falls back to an atomic copy; checkpoint disk usage would still be duplicated in that environment, though heap behavior is fixed. Linux workspace supports hard links and `Files.isSameFile` verification passed.
4. **Original experiment candidate 3:** no partial checkpoint exists for original candidate 3; it will restart from scratch, not resume mid-epoch. This satisfies "valid checkpoint if present or explicitly interrupted/restartable" for the observed artifacts.
5. **Legacy metrics healing:** for original candidates 1/2, durable losses exist in checkpoint headers but `metrics.json` is absent; recovery heals metrics on a future authorized run. Metrics were not written to the original experiment during this task.
6. **Heap-pressure test:** deterministic pressure classification and search interruption/store persistence were tested; no artificial OOM allocation or raised `-Xmx` was used. Production-scale heap-pressure behavior is implemented in the existing admission/containment path but not exercised with the 144M model here.
7. **GPU environment variability:** GPU tests passed in this run (`33/33`, including a tiny real CUDA training smoke). External GPU occupancy can change; no external Ollama/llama-server/ENR process was stopped or modified.

## Manual Verification Instructions

1. **Compile and focused tests (repository root):**
   ```bash
   cd /home/petr/git/evolution-221126
   export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
   ./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
     -Dtest=ForgeMemoryLifecycleRemediationTest -DfailIfNoTests=false
   ```
   Expected: 11 tests PASS.

2. **Relevant regression tests:**
   ```bash
   ./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
     -Dtest='ForgeExperimentStoreTest,TrainingCheckpointControllerStateTest,TrainingCheckpointTokenAccountingTest,TrainingResumeLifecycleTest,ForgeBestCheckpointRestoreTest,EvoLlmTrainerBestCheckpointTest,ForgeCheckpointResumeStateRegressionTest,NativePipelineRegressionTest,ForgeGpuStreamingWeightUpdateTest,CandidateSearchTest,ForgeProductionFailureRemediationTest,ForgeSessionLifecycleRegressionTest,ForgeSessionManagerIncrementalTest,CheckpointContinuationTest,CheckpointDeterminismTest,MemoryAdmissionServiceTest,BoundedMemoryScalingTest,ForgeGpuBackwardAccumulationRegressionTest,ForgeWorkloadConsistencyTest,SyntheticTrainingLoopAuditTest,ForgeAutoConfiguratorTest,ForgeMemoryLifecycleRemediationTest' \
     -DfailIfNoTests=false
   ```
   Expected: 127 tests PASS.

3. **GPU module tests (does not terminate/unload external GPU processes):**
   ```bash
   ./mvnw -o -f eu.kalafatic.evolution.gpu/pom.xml test
   ```
   Expected: 33 tests PASS; if external GPU occupancy prevents smoke admission, report blocked rather than killing external processes.

4. **Verify original experiment remained untouched (read-only):**
   ```bash
   python3 - <<'PY'
   import os, hashlib
   root='/home/petr/workspace/forge-output/experiments/26edfb11-d4de-4c95-befc-9bcd4c73ea4b'
   print('experiment state json sha256:',
         hashlib.sha256(open(os.path.join(root,'experiment-metadata.json'),'rb').read()).hexdigest())
   print('disk bytes:', sum(os.path.getsize(os.path.join(dp,f))
                             for dp,dn,fn in os.walk(root) for f in fn))
   print('candidate dirs:', sorted(os.listdir(os.path.join(root,'candidates'))))
   PY
   ```
   Expected: metadata SHA-256 unchanged, disk usage `9270792507`, exactly two candidate directories. Do not run the Forge resume against this experiment unless explicitly intended; if run later, expect `[FORGE][RECOVERY] Reusing durable candidate stage=SCREEN ...` for candidates 1/2, candidate 3 initializing/training, and no retraining of completed screening candidates.

5. **Production-scale validation (future, explicit approval required):**
   Run the normal EVO Forge AUTO workflow against the canonical dataset; monitor logs for `[FORGE-RECOVERY]` reuse, `[FORGE-HEAP-GATE]` pressure decisions, candidate metrics/checkpoints/metrics.json persistence, search state/winner, cleanup after each candidate and `INTERRUPTED` preservation on pressure. Full production training was not run in this task (`FULL_PRODUCTION_TRAINING_NOT_RUN`).
