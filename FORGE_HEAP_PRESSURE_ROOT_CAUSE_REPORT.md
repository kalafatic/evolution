# FORGE Heap Pressure Root Cause Report

> **Architecture update (2026-12-22):** The broader memory-architecture remediation and verification is documented in `FORGE_JVM_MEMORY_ARCHITECTURE_REPORT.md` / `.json`. The root-cause analysis and incident evidence in this report remain valid.

- **Report ID:** `FORGE_HEAP_PRESSURE_ROOT_CAUSE`
- **Generated:** `2026-12-22T07:20:41+01:00`
- **Repository:** `/home/petr/git/evolution-221126`
- **Failed session:** `20261222-0558_task`
- **Affected experiment:** `/home/petr/workspace/forge-output/experiments/26edfb11-d4de-4c95-befc-9bcd4c73ea4b`
- **Original dataset (not modified):** `/home/petr/workspace/datasets/prepared_e4803b8de48b068e_prep_phase-4.7_qual_evodata-quality-policy-8_clean_conservative-clean-1.evodata`

## Status Matrix

| Scope | Status |
|---|---|
| Root cause investigation | **CONFIRMED** |
| Remediation implementation | **IMPLEMENTED** |
| Focused lifecycle tests (1–10 + bounded production-path test) | **UNIT_TESTED** (11/11 PASS) |
| Relevant regression tests | **UNIT_TESTED** (127/127 PASS) |
| GPU module tests | **UNIT_TESTED** (33/33 PASS) |
| Bounded production-path search verification | **PRODUCTION_PATH_VERIFIED** (bounded real `LLMDarwinEngine` search + real `EvoLlmTrainer`; see remediation report) |
| Original experiment recoverability | **ORIGINAL_EXPERIMENT_RECOVERABLE** (read-only verified; original experiment was not modified or resumed) |
| Full production-scale training/search | **FULL_PRODUCTION_TRAINING_NOT_RUN** |

## Executive Summary

The JVM heap exhaustion during Forge autonomous candidate search was **not** caused by GPU admission refusal, CUDA-to-CPU fallback, dataset truncation, or model divergence. It was caused by **unbounded retention of full candidate training state in heap across candidates**, compounded by redundant checkpoint copies created during capture/persistence:

1. `LLMDarwinEngine.runAutonomousCandidateSearch` retained the complete `TrainingCheckpoint` object for every completed candidate (`candidateCheckpoints` map) and a separate full weight snapshot for every completed candidate (`weightSnapshots` map).
2. Each persisted checkpoint for the incident auto-selected architecture contains four full parameter-size payloads: model weights, AdamW first moments, AdamW second moments, and best-validation weights. At `144,851,968` parameters and 4 bytes per float, one payload is `579,407,872` bytes; one checkpoint payload is `2,317,631,488` bytes, matching the observed file size `2,317,697,564` bytes (payload plus header/trailer/vocabulary).
3. Two completed candidates therefore retained approximately:
   - `2 × 2,317,631,488 = 4,635,262,976` bytes of checkpoint payloads (observed file payload equivalent),
   - `2 × 579,407,872 = 1,158,815,744` bytes of weight snapshots,
   - **at least ~5.79 GB of live heap payloads before candidate 3 even started**.
4. During candidate 3 training/capture, the old GPU capture path created additional full-size copies (`lastMomentsM/V`, best weights, model weights, per-tensor moment maps, checkpoint clones), adding roughly another 5–6 GB of transient payloads on top of the retained candidates and normal corpus/tokenizer/runtime baseline.
5. Each candidate also wrote the same full checkpoint bytes twice (`best-checkpoint.chk` and `latest-checkpoint.chk`), doubling candidate checkpoint disk usage (~4.63 GB per candidate; original experiment disk usage `9,270,792,507` bytes for two candidates).
6. On heap pressure, the old search path stopped training and then threw after the GPU phase without durably recording candidate 3 as interrupted or finalizing search/experiment metadata. The experiment remained `state=RUNNING` with `candidateIds=[]`, no metrics files, and no winner/failure record. Recovery had no idempotent reuse path, so a restart would have repeated completed candidates.

The remediation is documented in `FORGE_MEMORY_LIFECYCLE_REMEDIATION_REPORT.md` / `.json`.

## Incident Artifact Inventory (Read-Only Evidence)

Read-only inspection of the original experiment directory showed the following state.

### Experiment metadata

File: `experiment-metadata.json` (`635` bytes, SHA-256 `d8819269212132f54a9bf2183a83402fa2500d38c1e4435060effac1675e4e77`)

- `experimentId = 26edfb11-d4de-4c95-befc-9bcd4c73ea4b`
- `state = RUNNING` (no `INTERRUPTED`/`FAILED`/`COMPLETED` terminal state)
- `candidateIds = []`
- `datasetFingerprint = sha256:f2bb6e7c1fa81f6648e43c8c68f362350fa8fe50584833badd5369735cbc79b9`
- Base AUTO configuration:
  - `vocabSize = 5184`
  - `dModel = 1024`
  - `numBlocks = 8`
  - `numHeads = 16`
  - `dff = 4096`
  - `maxSeqLen = 2771`
  - `epochs = 3`
  - `batchSize = 8`, `accumulationSteps = 4`
  - `paramCount = 144851968`
- No `searchState`, no candidate metrics, no failed/interrupted marker.

### Candidate directories

Only two candidate directories exist. Both are in `state = SCREENED`, with no `metrics.json` and no refinement files.

#### Candidate 1: `v5184-d1024-l8-h16-sl2771-ep3-lr0.000300-b8-acc4-wd0.01000-clip4.00`

- `candidate-metadata.json`: `state=SCREENED`, `config` matches AUTO candidate configuration; `screeningCheckpointRef` points to `screening/best-checkpoint.chk`.
- `screening/latest-checkpoint.chk`: `2,317,697,564` bytes
- `screening/best-checkpoint.chk`: `2,317,697,564` bytes
- Checkpoint header parsed from the file:
  - magic `EVO_CHK_V2`, modelName `auto-search`
  - `completedEpochs = 1`, `totalOptimizerSteps = 267`
  - `lastTrainLoss = 6.651884078979492`, `lastValLoss = 6.131269931793213`
  - `currentLr = 5.0e-5`
  - architecture `(vocab=5184, dModel=1024, heads=16, blocks=8, dff=4096, maxSeqLen=256)`
  - valid experiment/candidate identity trailers
  - `bestValidationWeights` present, length `144,851,968`
  - complete file with trailers ending at exact file size

#### Candidate 2: `v5184-d1024-l8-h16-sl2771-ep3-lr0.000150-b8-acc4-wd0.01000-clip4.00`

- `candidate-metadata.json`: `state=SCREENED`, `config` matches AUTO candidate configuration; `screeningCheckpointRef` points to `screening/best-checkpoint.chk`.
- `screening/latest-checkpoint.chk`: `2,317,697,564` bytes
- `screening/best-checkpoint.chk`: `2,317,697,564` bytes
- Checkpoint header:
  - magic `EVO_CHK_V2`, modelName `auto-search`
  - `completedEpochs = 1`, `totalOptimizerSteps = 267`
  - `lastTrainLoss = 6.842929840087891`, `lastValLoss = 6.38304328918457`
  - `currentLr = 5.0e-5`
  - same architecture and identity validation as candidate 1
  - `bestValidationWeights` present, length `144,851,968`
  - complete file with trailers ending at exact file size

#### Runtime session log evidence (`20261222-0558_task`)

The persisted Forge session log confirms the exact heap pressure progression and rules out GPU admission refusal:

- `06:02:21`: Candidate 1 GPU admission `state=READY_GPU classification=SUCCESS`, `freeBytes=16313745408`, `requiredBytes=3632222208`, lease acquired. Candidate 1 completed `06:22:02` with `trainLoss=6.651884009`, `valLoss=6.131269851`, `steps=267`, `classification=SUCCESS`, `durationMs=1187708`.
- `06:22:08`: Candidate 2 GPU admission `state=READY_GPU classification=SUCCESS`, `freeBytes=16035872768`, `requiredBytes=3632222208`, lease acquired.
- `06:22:11`: During candidate 2 at `search-step-1`, heap pressure was already `HIGH` with `heapUsed=13038MB heapMax=16384MB` — immediately after candidate 1's retained checkpoint/weights were in heap.
- Candidate 2 continued with repeated `ELEVATED` pressure samples `10,433–12,617 MB` used and `HIGH` at `12,617 MB`; it completed `06:42:00` with `trainLoss=6.842930`, `valLoss=6.383043`, `steps=267`, `classification=SUCCESS`, `durationMs=1197104`.
- `06:42:04`: Candidate 3 GPU admission `state=READY_GPU classification=SUCCESS`, `freeBytes=16035872768`, `requiredBytes=3240013824`, lease acquired. GPU admission and VRAM were not the limitation.
- `06:42:07`: Candidate 3 at `search-step-1` hit `phase=search-step-1 pressure=RECOVERY_REQUIRED heapUsed=15821MB heapMax=16384MB — stopping refinement, preserving last checkpoint`.
- `06:42:10`: Lease released and the run terminated with `[FORGE-OOM-CONTAINMENT] Candidate search (GPU) aborted due to CRITICAL heap pressure.`

The JVM heap maximum in the incident was **16,384 MB (16 GiB)**, while the AUTO sizing log recorded `jvmHeapBudget=17179869184` bytes. Candidate 3 was already at `15,821 MB` used (`~96.6%`) at its first logged step after two completed candidates remained retained. This directly corroborates the root-cause memory accounting below: retained candidate 1/2 payloads and snapshots consumed the headroom needed for candidate 3, not GPU admission or dataset loss.

### Candidate 3 and candidate 4

- Candidate 3 has **no directory, no metadata, and no checkpoint** in the original experiment. It was only admitted/in-memory; no durable interrupted marker was written.
- Candidate 4 was never initialized.
- There are no `.tmp` checkpoint artifacts under the experiment directory.
- Total experiment files: `9,270,792,507` bytes (four files of `2,317,697,564` bytes plus JSON metadata), i.e. the same full checkpoint was stored twice per completed candidate.

## Root Cause Detail

### 1. Completed candidate payloads retained in heap

Confirmed in the pre-remediation `LLMDarwinEngine` candidate search path:

- `candidateCheckpoints` (`Map<String, TrainingCheckpoint>`) stored every completed candidate's full checkpoint in heap.
- `weightSnapshots` (`Map<String, List<float[]>>`) stored another full copy of every completed candidate's weights.
- Neither map was bounded or cleared until the search ended; completed candidates remained reachable while candidate 3 was allocated, trained, and checkpointed.

For the incident model, one checkpoint holds:

| Payload | Bytes |
|---|---:|
| `modelWeights` (`144,851,968 × 4`) | 579,407,872 |
| `adamWMoments` (`144,851,968 × 4`) | 579,407,872 |
| `adamWVariances` (`144,851,968 × 4`) | 579,407,872 |
| `bestValidationWeights` (`144,851,968 × 4`) | 579,407,872 |
| **Total checkpoint payload** | **2,317,631,488** |

Observed checkpoint file size is `2,317,697,564` bytes; the difference (`66,076` bytes) is the header, tokenizer vocabulary, loss history, controller/scheduler/resume trailers, and file metadata. This confirms the observed files are full 4-payload checkpoints.

The two retained `TrainingCheckpoint` objects alone equal `4,635,262,976` bytes of payload. The two `weightSnapshots` equal `1,158,815,744` bytes. Combined retained state before candidate 3 is **at least `5,794,078,720` bytes (~5.79 GB / ~5.40 GiB)**.

### 2. Candidate capture/training transient copies

During candidate 3 training/capture, the old path additionally held:

- live `EvoLlmModel` parameters: `579,407,872` bytes,
- adapter last moments/variance arrays: `2 × 579,407,872 = 1,158,815,744` bytes,
- adapter best weights: `579,407,872` bytes,
- old GPU `captureCheckpoint` per-tensor moment/variance maps (`mMap`/`vMap`): `~1,158,815,744` bytes,
- `TrainingCheckpoint.capture` clones of model weights, moments and variances: `~1,737,815,616` bytes,
- `setBestValidationWeights` clone: `~579,407,872` bytes,
- the captured checkpoint object itself until persistence finished: `~2,317,631,488` bytes.

These overlap in time during checkpoint capture. A conservative lower bound for candidate 3's live payload/copy footprint is **~5–6 GB**, and combining it with the retained completed-candidate state produces **~11.6–12.2 GB of live payload/copy bytes** before counting the already-cached corpus/tokenizer/normalized-sample state and JVM runtime overhead. The incident session logged `heapMax=16384MB`: candidate 2 already showed `HIGH` (`13,038 MB` used) at step 1 after candidate 1 completed, and candidate 3 was at `RECOVERY_REQUIRED` (`15,821 / 16,384 MB`) at its first step after candidates 1 and 2 were retained. This directly confirms heap exhaustion by retained candidate state/copies during candidate 3.

### 3. Deterministic cleanup missing

- `GpuTrainingAdapter` and `EvoLlmTrainer` had no deterministic release method. They retained model references, last optimizer moments (`lastMomentsM/V`), best-weight snapshots (`bestWeights` / `bestCheckpointWeights`), resume checkpoint references, and model/optimizer state after candidate completion.
- `ForgeSessionManager.registerActiveGpuTrainer` / `registerActiveTrainer` stored trainers under both a resolved key and the raw caller session id when they differed. `completeActiveTrainer` removed the resolved key first and only removed the raw key if the resolved removal returned null, leaving a duplicate raw-key reference to the completed candidate's trainer/adapter. This retained the model and all adapter payloads beyond unregistration.
- Refinement checkpoint listeners created `TrainingCheckpoint` objects (with full payloads) per step/epoch and passed them to `persistRefinementCheckpoint`, which did not release the checkpoint payload after atomic save; those objects remained eligible for heap pressure until GC.

### 4. Checkpoint persistence duplication and missing durability metadata

- `persistCandidateCheckpoint` called `ForgeExperimentStore.saveCheckpoint` twice with the same full checkpoint (`LATEST` and `BEST`), writing duplicate files with no link/verification.
- Candidate metrics were never persisted: `ForgeExperimentStore.saveMetrics`/`loadMetrics` existed but were not called by candidate search.
- Experiment `candidateIds` was never updated; candidate metadata stored only `SCREENED` and checkpoint reference, without criteria/metrics/winner selection data.
- Completion ordering did not verify the persisted checkpoint before marking a candidate successful, and persistence failures were logged but not reflected in candidate outcome.

### 5. Heap-pressure abort did not preserve recoverable state

- `enforceRefinementHeapPressure` used `MemoryAdmissionService.snapshotHeapOnly()` and `assessPressure()`, and requested stop on `CRITICAL`/`RECOVERY_REQUIRED`.
- In the old search path, after GPU training returned with `forgeOomAborted`, the method threw `IllegalStateException("[FORGE-OOM-CONTAINMENT] Candidate search (GPU) aborted due to CRITICAL heap pressure.")` without capturing/persisting candidate 3's checkpoint or writing candidate 3 as `INTERRUPTED`, and without persisting search state or finalizing the experiment.
- As a result the experiment directory shows stale `RUNNING` metadata, `candidateIds=[]`, two `SCREENED` candidates with no metrics files, and no durable record of candidate 3 as interrupted/restartable.

### 6. Recovery/idempotency missing

- On restart, `ForgeExperimentStore.resumeOrCreateExperiment` could find the incomplete experiment by dataset fingerprint, but the old search path lacked a metadata-only/legacy recovery lookup to reuse already completed candidate stages. Candidate 1/2 would have been retrained instead of reused.
- Candidate 1/2's train/validation losses were present in checkpoint header/trailers, not in `metrics.json`; nothing in the old search consumed them as durable completed-stage metrics.

## Confirmed Non-Causes

- **Not GPU admission refusal:** the incident had a valid CUDA-capable GPU admission context; the previous production remediation task had already fixed admission sizing and reported available GPU memory. The observed experiment contains real trained checkpoints and real loss values, not admission-refused placeholders.
- **No silent CUDA→CPU fallback:** existing policy and code path prohibit fallback after GPU admission; this incident reached actual GPU training/checkpointing, and the fix preserves that behavior.
- **Not dataset truncation or dataset mutation:** the original dataset file was not modified. Screening intentionally used the existing bounded `maxScreeningSamples=500`/`seqLen<=256` policy; changing that policy was out of scope. The immutable dataset view is shared across candidates in the remediation; the small per-candidate screen sample cache was not the source of multi-gigabyte retention.
- **Not model divergence:** candidate 1/2 losses are finite and their checkpoints are structurally complete; the failure occurred during candidate 3 progression under heap load, not from non-finite loss or a failed numerical gate.
- **Not lack of checkpoint format compatibility:** the existing checkpoints are complete `EVO_CHK_V2` files with valid experiment/candidate identity trailers and exact trailer end positions.

## Original Experiment Recovery Assessment (Read-Only)

- **Classification:** `ORIGINAL_EXPERIMENT_RECOVERABLE`
- **Original experiment mutated during this investigation:** NO. Only read-only parsing/inspection was performed. File sizes, headers, metadata, and total directory usage were inspected; no writes/resumes were performed against the original experiment.
- **Candidate 1 & 2:** durable complete screening checkpoints exist with valid identity, architecture, dataset fingerprint, and persisted losses. The new recovery path can read header/trailer metadata without materializing the multi-gigabyte payload and reuse the completed screening stage without retraining. On a future resume run it also heals missing `metrics.json` from the recovered metrics without changing the candidate state.
- **Candidate 3:** no durable directory/checkpoint exists. On resume it is explicitly restartable (fresh training started; if interrupted again, state is recorded durably as `INTERRUPTED` and no partial payload is guessed).
- **Candidate 4:** can run after candidates 1–3; no prior state to recover.
- **Remaining limitation:** this report verifies recoverability structurally/read-only; actual resumption of the original experiment was not executed because the task required leaving the original experiment untouched and avoiding full production-scale training. Full production training remains `FULL_PRODUCTION_TRAINING_NOT_RUN`.

## Evidence Sources

- Original experiment directory: `/home/petr/workspace/forge-output/experiments/26edfb11-d4de-4c95-befc-9bcd4c73ea4b`
- `experiment-metadata.json`, both candidate `candidate-metadata.json` files, and both candidate `screening/{latest,best}-checkpoint.chk` headers parsed read-only.
- Pre-remediation source files inspected:
  - `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/LLMDarwinEngine.java`
  - `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/api/TrainingCheckpoint.java`
  - `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/device/GpuTrainingAdapter.java`
  - `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/impl/llm/EvoLlmTrainer.java`
  - `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/ForgeExperimentStore.java`
  - `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/ForgeSessionManager.java`
  - `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/SuccessiveHalvingSearch.java`
- Remediation verification evidence: `FORGE_MEMORY_LIFECYCLE_REMEDIATION_REPORT.md` / `.json`.
