# FORGE JVM Memory Architecture Report

- **Report ID:** `FORGE_JVM_MEMORY_ARCHITECTURE`
- **Generated:** `2026-12-22T10:05:00+01:00`
- **Repository:** `/home/petr/git/evolution-221126`
- **Runtime:** Java 25 (`OpenJDK 25.0.5.1` Ubuntu build); Eclipse RCP/Equinox/OSGi/Tycho, EMF, SWT
- **Failed session:** `20261222-0558_task`
- **Experiment:** `26edfb11-d4de-4c95-befc-9bcd4c73ea4b`
- **Experiment root:** `/home/petr/workspace/forge-output/experiments`
- **Hardware:** 2× AMD EPYC 7302 (64 logical cores visible), 121 GiB RAM, NVIDIA RTX 5070 Ti 16 GB

## Final Status

| Criterion | Status |
|---|---|
| Root cause identification | **ROOT_CAUSE_IDENTIFIED** |
| Underlying architectural fix | **ARCHITECTURAL_FIX_IMPLEMENTED** |
| JVM/GC behavior verification | **JVM_BEHAVIOR_VERIFIED** |
| Four-candidate production-path verification | **FOUR_CANDIDATE_STRESS_TEST_PASSED** |
| Regression suites | **REGRESSION_TESTS_PASSED** |
| Original experiment recovery assessment | **ORIGINAL_EXPERIMENT_RECOVERABLE** (read-only verified; original untouched) |
| Full production-scale Cosmopedia training/refinement | **FULL_PRODUCTION_TRAINING_NOT_RUN** |

## Executive Summary

The incident heap exhaustion had two layers of cause:

1. **Original incident (confirmed from artifacts and runtime log):** the old candidate search retained full `TrainingCheckpoint` objects (`candidateCheckpoints`, ~4.64 GB) and full weight snapshots (`weightSnapshots`, ~1.16 GB) for two completed candidates — at least `5.79 GB` of live payloads before candidate 3 — while also creating ~5–6 GB of transient capture copies during candidate 3. The production JVM had `heapMax=16384 MB`; heap was already `HIGH` at `13,038 MB` at candidate 2 step 1 and reached `RECOVERY_REQUIRED` at `15,821 / 16,384 MB` at candidate 3 step 1. GPU admission succeeded (`READY_GPU`, 15.3 GB free).
2. **Deeper architectural causes still present after the earlier lifecycle fix:** even with cross-candidate maps removed, the implementation still materialized a full `TrainingCheckpoint` payload (model weights + moments + variances + best weights = 2.317 GB for the incident architecture) in heap before writing it; candidate GPU validation used CPU-side attention; Java attention retained O(numHeads × seqLen²) softmax matrices per layer and allocated huge per-head temp arrays during backward; `SimpleTensor` allocated an unused `grad` array for every operation/intermediate; backward created full transposed copies of weight matrices; candidate models/adapters lived in a large method scope; and `ForgeOrchestratorImpl` checkpoint paths also built full in-memory checkpoint objects.

The remediation changes the memory architecture itself:

- Checkpoints are written by **streaming directly from live model/optimizer/GPU-moment arrays** into the existing `EVO_CHK_V2` binary format; no full checkpoint payload is cloned into heap.
- Candidate execution is **scoped to a single method invocation**; model/trainer/adapter/checkpoint-source objects become ordinary unreachable garbage on return and are reclaimed by normal Java GC. There is no manual heap disposal and no `System.gc()`.
- Java attention is **row-wise recomputed**: O(seqLen) scratch instead of retained O(seqLen²) tensors, eliminating ~3.93 GB of retained softmax activations and ~7.86 GB/sample of backward temp allocations at the incident sequence length.
- Intermediate tensors are **data-only** (no unused gradient arrays) and backward uses direct transposed matmul without materializing transpose copies.
- Tokenization and streaming training documents use **primitive `int[]` token arrays** rather than boxed `List<Integer>`.
- Candidate datasets remain a **single immutable shared view**, with no candidate-specific corpus copies.
- Candidate GPU validation uses the device-observed validation loss already computed during training instead of allocating CPU attention activations afterward.
- `ForgeOrchestratorImpl` periodic/pause/interrupted checkpoints also use streaming serialization.

No model configuration, dataset size, GPU safety margins, checkpoint format or ranking behavior was changed. No JVM heap increase or forced GC was introduced.

## Root Cause Analysis

### 1. Incident evidence (`20261222-0558_task`)

The incident log and experiment artifacts establish:

- JVM heap maximum: **16,384 MB** (`heapMax=16384MB`; historical launch command line `-Xms2g -Xmx16g`; AUTO log `jvmHeapBudget=17179869184` bytes).
- GPU: RTX 5070 Ti, `freeMiB=15558` initially; candidate 1/2/3 GPU admissions all `READY_GPU` / `SUCCESS`. Candidate 3 admission `06:42:04`: `freeBytes=16035872768`, `requiredBytes=3240013824`, lease acquired. GPU admission/VRAM was not the failure.
- Candidate 1 completed `06:22:02`: `trainLoss=6.651884`, `valLoss=6.131270`, `steps=267`, `durationMs=1187708`.
- Candidate 2 at `06:22:11` (`search-step-1`, immediately after candidate 1 retained): `pressure=HIGH heapUsed=13038MB heapMax=16384MB`; pressure remained `ELEVATED` `10,433–12,617 MB` during candidate 2; completed `06:42:00`: `trainLoss=6.842930`, `valLoss=6.383043`, `steps=267`, `durationMs=1197104`.
- Candidate 3 at `06:42:07` (`search-step-1`): `pressure=RECOVERY_REQUIRED heapUsed=15821MB heapMax=16384MB`; terminated `06:42:10` with `[FORGE-OOM-CONTAINMENT] Candidate search (GPU) aborted due to CRITICAL heap pressure.`
- After abort: `heapUsed=10845MB / 16384MB` — a ~4.98 GB drop.

**Interpretation of the ~5 GB drop:** This is consistent with a large temporary/unreachable working set being reclaimed by ordinary GC when the aborted workflow unwound, not evidence that GC was ineffective. The drop does not prove a small leak; the problem was that live retained state plus transient working set was too large for the heap before/at candidate 3. The original artifact retention calculation shows at least **~5.79 GB** of completed-candidate checkpoint + weight-snapshot payloads were still reachable while candidate 3 was allocated, on top of candidate 3 capture copies (~5–6 GB transient) and corpus/tokenizer/runtime baseline.

### 2. Retained object graph in the incident implementation

| Retained object/collection | Per-unit size | Incident retention |
|---|---:|---:|
| `TrainingCheckpoint` payloads for candidate 1/2 | 4 × `144,851,968 × 4` = `2,317,631,488` B | `4,635,262,976` B for 2 candidates |
| `weightSnapshots` for candidate 1/2 | `144,851,968 × 4` = `579,407,872` B | `1,158,815,744` B for 2 candidates |
| **Retained before candidate 3** | | **`5,794,078,720` B (~5.79 GB)** |
| Observed checkpoint files | `2,317,697,564` B each | `9,270,792,507` B total experiment |

Candidate 3 capture additionally created model/adapter/checkpoint clone copies (flat weights, downloaded moments, best weights, per-tensor moment maps, checkpoint clones), as detailed in the previous root-cause report; the log directly confirms candidate 3 started at ~96.6% heap.

### 3. Architectural inefficiencies found in the current baseline

1. **Checkpoint materialization:** `LLMDarwinEngine` called `captureCheckpoint(...)`, which cloned model weights, AdamW moments, variances and best weights into a `TrainingCheckpoint` object in heap, then wrote that object to disk. For the incident architecture this was a 2.317 GB extra heap graph per checkpoint, on top of the live model/adapter arrays.
2. **Refinement checkpoint path:** progress listeners periodically called `captureCheckpoint` and built full checkpoint payloads per epoch/mid-step; the old code then relied on explicit heap-release calls.
3. **Java training attention:** `MultiHeadAttention.forward` allocated and retained `SimpleTensor(seqLen, seqLen)` probability matrices for every head of every layer; `backward` allocated `dHeadAttn`, full `dSoftData` and `dScoresData` per head. At incident `seqLen=2771`, `heads=16`, `blocks=8`:
   - retained softmax matrices: `16 × 2771² × 4 × 8 ≈ 3.93 GB` per forward/backward sample,
   - backward temp arrays: ~`2 × 2771² × 4 × 16 × 8 ≈ 7.86 GB` of garbage per sample (excluding `SimpleTensor` gradient buffer duplication).
4. **Tensor allocation duplication:** `SimpleTensor` allocated a full `float[] grad` alongside `float[] data` for every operation/intermediate result, even though only parameter tensors consume gradients. Backward also created transposed full-matrix copies for every `A^T B` / `A B^T`.
5. **Candidate execution scope:** candidate model/trainer/adapter/checkpoint objects remained in the large `trainCandidateForSearchStage` method frame during post-training/persistence logic and relied on explicit lifecycle cleanup calls.
6. **Dataset/tokenizer representation:** `SimpleBPETokenizer.encode` returned `List<Integer>` (boxed token objects); `DatasetBuilder` and `StreamingTrainingData` converted through boxed lists; candidate datasets were shared but wrapped in per-candidate lists.
7. **GPU validation:** candidate search called `gpu.evaluateValidation(valSamples)` after GPU training, which ran CPU-side model forward/large attention allocations for all validation samples, despite validation loss already being computed on-device during training.
8. **`ForgeOrchestratorImpl` checkpoints:** periodic, pause and interrupted checkpoint paths also built full in-memory `TrainingCheckpoint` objects.

Earlier lifecycle remediation (cross-candidate maps removal, metadata-only/weights-only readers, hard-linked BEST/LATEST pair, durable metrics/search state, session registry cleanup) addressed part of the problem; this report completes the underlying memory architecture remediation.

## JVM Configuration and GC Analysis

### Actual runtime configuration

- Java runtime: OpenJDK `25.0.5.1` Ubuntu (`25.0.5.1+2-1-24.04.1-Ubuntu`), built `2026-11-18`; Eclipse RCP launcher also bundles Temurin 25.0.5+8 (`eclipse.ini` points to `org.eclipse.justj.openjdk.hotspot.jre.full.linux.x86_64_25.0.5`).
- Incident session: `-Xms2g -Xmx16g` effective command line (confirmed by log `heapMax=16384MB` and historical `hs_err` command line from the same launcher family); production session had no GC log or JFR enabled by default.
- GC: G1 (`-XX:+UseG1GC` in `eclipse.ini`; JFR `gc-configuration` reports `G1New`/`G1Old`, 43 parallel GC threads, 11 concurrent GC threads, dynamic threads, GC time ratio 12). `-XX:+UseStringDeduplication` is configured in `eclipse.ini`.
- Saved launch files vary (`EVO_RCP_Application.launch` shows `-Xms2g -Xmx8g` while `eclipse.ini` shows `-Xms4g -Xmx32g`); the failed session itself ran with 16 GiB max heap. No JVM flags were changed by this task.

### Baseline JFR / GC (before architectural changes)

`/tmp/opencode/baseline-1.jfr` captured with `settings=profile` on the then-current implementation (focused test class):
- JFR 2.1, ~4 s, 8 GC events (Young/Old mark cycles, no Full GC), GC configuration G1.
- Allocation by class included `byte[] 38.65%`, `float[] 10.08%`, `int[] 7.76%`, `String 4.82%`; allocation sample included test/OSGi startup and validation, so it is a baseline diagnostic rather than a direct production comparison.
- Production incident GC evidence (from session log, no GC log): heap reached 13,038 MB at candidate 2 step 1, 15,821 MB at candidate 3 step 1, and fell to 10,845 MB after abort.

### Final JFR / GC under constrained 512 MB heap

Command:

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=ForgeJvmMemoryArchitectureTest -DfailIfNoTests=false \
  -DextraJvmArgs='-Xmx512m -XX:+UseG1GC -XX:StartFlightRecording=filename=/tmp/opencode/final-xmx512-v3.jfr,settings=profile,dumponexit=true -Xlog:gc*:file=/tmp/opencode/final-xmx512-v3-gc.log:time,uptime,level,tags'
```

Result: **14/14 tests PASS under 512 MB heap**, including four-candidate production path, 12-candidate soak, allocation churn, GPU lifecycle test and checkpoint streaming.

GC log summary (`final-xmx512-v3-gc.log`):
- 73 pause events: 45 Young, 14 Remark, 14 Cleanup, **0 Full GC**.
- Max pause: **22.234 ms**; total pause: **306.727 ms** over an 18.6 s run.
- Exit heap: **41,078 KB used**, 99,328 KB committed, 524,288 KB reserved (512 MB max), metaspace ~38.7 MB.
- Temporary bursts clearly reclaimed, e.g. phases show `510M->290M`, `510M->282M`, then settle to ~27–28 MB live between tests.

Production-only run (`final-prod-v3.jfr`, `test13` four-candidate + `test14` 12-candidate soak under 512 MB):
- 22 GC pauses (18 Young, 2 Remark, 2 Cleanup, **0 Full**), max 20.287 ms, total 131.269 ms over 13.9 s.
- Exit heap: 48,471 KB used / 102,400 KB committed / 524,288 KB reserved.
- Per-iteration soak prints:
  - round 1: 4 candidates, heapUsed `84 MB`
  - round 2: 4 candidates, heapUsed `98 MB`
  - round 3: 4 candidates, heapUsed `43 MB`
  - four-candidate production test: heapBefore `56 MB`, heapAfter `60 MB`.
- No monotonic retained growth; G1 reclaims temporary objects effectively. No GC switch to ZGC is justified by these measurements; G1 met pause target comfortably and no Full GC occurred. No production GC flags were modified.

### Distinguishing allocation pressure, live heap and retained heap

- **Allocation pressure** is the rate of temporary objects/arrays (`SimpleTensor` matmuls/adds, tokenizer symbols/zip reads). JFR after remediation shows float[] at 70% of allocation pressure in production-only path, dominated by ephemeral per-operation model math; this is expected and reclaimed by Young/Remark/Cleanup cycles.
- **Live heap** is what is reachable at a lifecycle boundary. Under 512 MB, heap used stays ~40–100 MB after GC; candidate boundary `logMemory` logs show bounded working set and drops after candidate completion.
- **Retained heap** is the set reachable by long-lived caches/collections. The incident had ~5.79 GB retained candidate maps/snapshots; after remediation, candidate model/optimizer/checkpoint objects are scoped to candidate execution, and the only persistent candidate structures are small JSON metadata/metrics and shared immutable dataset view; bounded caches are cleared at run end.

## JFR / Heap Evidence and Allocation Hot Spots

### Final production-only JFR (`final-prod-v3.jfr`)

Allocation by class:

| Class | Allocation pressure |
|---|---:|
| `float[]` | 70.17% |
| `byte[]` | 10.96% |
| `java.lang.String` | 1.93% |
| `char[]` | 1.67% |
| `ConcurrentHashMap$Node[]` | 1.45% |
| `java.lang.Object[]` | 1.22% |
| `int[]` | 1.17% |
| `long[]` | 1.10% |
| `SimpleTensor` | 0.97% |
| `Integer` | below top-16 (<1%; primitive token path) |

Allocation by site:

| Method | Allocation pressure |
|---|---:|
| `SimpleTensor.dataOnly(long[])` | 21.63% |
| `SimpleTensor.matmul(Tensor)` | 17.33% |
| `SimpleTensor.transposeMatmul(Tensor)` | 15.71% |
| `SimpleTensor.matmulTranspose(Tensor)` | 9.40% |
| `SimpleTensor.add(Tensor)` | 6.75% |
| `ZipFile$Source.initCEN` | 2.27% |
| `StringUTF16.compress` | 1.80% |
| `Arrays.copyOfRange(byte[], int, int)` | 1.74% |
| `ConcurrentHashMap.initTable()` | 1.35% |
| `HashMap.newNode` | 1.07% |
| `BufferedReader` / `Zip` reading | ~2–3% combined |

Key observations:
- Dominant production allocation pressure is ordinary model math (`SimpleTensor` operations), all short-lived and reclaimed by G1; no huge `seqLen²` per-head arrays or full checkpoint clone arrays appear in final JFR sites.
- `Integer` boxing is no longer a significant production allocation source after primitive tokenization/output arrays.
- `memory-leaks-by-site` for `final-prod-v3.jfr` shows only Eclipse/OSGi test infrastructure and ordinary JVM startup/class-loading objects; no Forge candidate/checkpoint/model graph retained. `object-statistics` reports no events occupying >1% of heap.
- `TrainingCheckpoint.load` appears only at ~0.64% allocation in mixed production/soak JFR (from loading resume checkpoints for promoted refinement candidates; bounded to the active resume path, not retained across candidates).
- No production-process heap dump was necessary; controlled JFR + GC logs + exact artifact arithmetic provide the evidence without risking a production-scale training run.

## Dataset Memory Footprint

- Full production corpus: `293,128,967` chars, `108,328` read / `108,276` accepted / `29` rejected / `23` duplicates; `300,497,758` usable bytes.
- The pipeline intentionally streams the `.evodata` archive:
  - `StreamingNormalizedData.sampleTextBounded(5,000,000)` retains one representative tokenizer sample (~5M chars) and `cleanCorpus` (one cleaned string), not a 293M-char full corpus string or list.
  - Candidate screening samples a bounded strided subset (`500` normalized records, existing policy), producing ~`2,662` `TrainingSample` windows in the incident workload at `seqLen=256`: primitive arrays approximately `2,662 × 256 × (4+4+1+4) ≈ 8.9 MB` plus object overhead (single shared view, not per-candidate copies).
  - Final refinement streams records from the archive via `StreamingTrainingData`; tokenization is per document and window generation is incremental.
- **Shared immutable view:** `CandidateDatasetView` holds unmodifiable `allSamples`, `trainSamples`, `valSamples`; `getOrCreateCandidateDataset` keys by `configuredVocabSize_seqLen_maxSamples` and returns the exact same view/sample objects to every candidate with that key. Candidates receive shallow list wrappers for trainer API compatibility; `TrainingSample` primitive arrays are shared, not copied.
- **No candidate-specific corpus copies:** test `test03` verifies one cache entry for repeated candidate lookups and `cachedEncodedCorpusTokens == null` when normalized samples are used; test `test02` verifies sample object identity across `all/train/val` and unmodifiable lists.
- **Tokenizer representation efficiency:** added `SimpleBPETokenizer.encodeToIntArray(String)` with a primitive growable `IntTokenBuffer`; existing `encode(String)` is preserved and returns identical token IDs. `DatasetBuilder` and `StreamingTrainingData` now operate on `int[]` tokens instead of `List<Integer>`; `StreamingTrainingData.TokenizedDocument` holds `int[]`, and candidate token measurement uses `encodeToIntArray(...).length` rather than boxing 1.29M tokens.
- **No artificial dataset caps introduced:** the complete dataset remains consumed; nothing was truncated or filtered. Existing screening subset semantics were preserved (2662 windows from 500 strided records in the incident case).
- Remaining dataset cost: `SimpleBPETokenizer` BPE merge internals still create transient per-character strings/priority queue nodes during encoding; JFR shows these are reclaimed and not major production allocation pressure vs model math. Tokenizer vocabulary (`5,184` entries) and one 5M-char sample are small relative to model/training state.

## Training Memory Footprint

For the incident `144,851,968`-parameter model:

- Model weights: `579,407,872` bytes (`144,851,968 × 4`).
- Gradients: `579,407,872` bytes (`Tensor.getGrad` for parameters).
- AdamW first + second moments: `1,158,815,744` bytes (`2 × 579,407,872`).
- Total persistent host model/optimizer state ≈ `2,317,631,488` bytes.
- GPU adapter host working copies:
  - `flattenWeights` upload buffer ~`579 MB` per train call (needed to upload initial/reloaded weights);
  - optional `bestWeights` ~`579 MB` when best-validation tracking records an epoch;
  - downloaded optimizer moments `lastMomentsM/V` ~`1,158 MB` only when checkpoint capture is enabled (needed for durable checkpoint/resume).
- GPU candidate validation now uses `getLastValLoss()`/`getBestValLoss()` from on-device validation (`GpuTrainingAdapter.evaluateValidationOnDevice`) rather than `gpu.evaluateValidation(valSamples)` CPU model forward over all val samples; this removes the large CPU attention/logits allocations after each GPU candidate.
- Java CPU training attention (before fix at incident dimensions): retained softmax ~`3.93 GB`, backward temp allocations ~`7.86 GB/sample`; the new implementation has linear row scratch:
  - `forward` computes each query row into `float[seqLen]` and accumulates directly into `[seqLen, dModel]` concat output; no `[seqLen, seqLen]` tensor exists.
  - `backward` recomputes each row's causal softmax from cached Q/K into reusable `float[seqLen]` buffers (`probsRow`, `dSoftRow`, `dScoresRow`) and directly accumulates dV/dQ/dK; no per-head `seqLen²` arrays.
  - `lastSoftmaxPerHead` / `lastAttnPerHead` retained fields removed; `lastAttentionMask` stores only `float[seqLen]`.
- `FeedForward` recomputes SwiGLU hidden activation in backward instead of retaining `lastH` (~`seqLen × dff` per layer).
- `TransformerBlock` removed unused cached `attnOutput`/`ffnOutput` references.
- `SimpleTensor`:
  - `dataOnly(...)` tensors have `grad = null`; only parameter tensors allocate gradient buffers. `getGrad()` returns null for operation results; `zeroGrad()` safely no-ops on null.
  - `transposeMatmul` / `matmulTranspose` compute direct transposed products without allocating transposed matrix copies; model backward uses these for all 17 former `transpose().matmul(...)` / `matmul(...transpose())` sites.
  - All elementwise/matmul/transpose/softmax/layerNorm/exp/log/sqrt/pow operations return data-only tensors.
- Measured training allocation (`test04`, model `vocab=128,dModel=64,heads=4,blocks=2,dff=128,seqLen=128`, one micro-batch):
  - Before transpose-elimination step: `4,237,904` bytes warm measured allocation.
  - After final implementation (`transposeMatmul`/`matmulTranspose`): **`3,328,816` bytes (~3.33 MB)** for one micro-batch, with all gradients finite and parameter gradient buffers intact.
  - Theoretical elimination at incident scale: ~`3.93 GB` retained softmax + ~`7.86 GB` transient per sample removed from CPU attention graphs; GPU path avoids CPU validation allocation completely.
- CPU/GPU numerical correctness: gradient finite-difference tests, attention tests, causal LM consistency tests, optimizer reference tests, GPU module tests and 254 regression tests all pass.

## Candidate-Search Memory Footprint

- `LLMDarwinEngine.runAutonomousCandidateSearch` no longer has `candidateCheckpoints` or `weightSnapshots` fields/maps.
- Candidate training is isolated in `executeCandidateStage(...)`: model, `GpuTrainingAdapter`/`EvoLlmTrainer`, checkpoint metadata/source, resume checkpoint and outcomes are local to that method. On return, all references are gone; ordinary reachability lets GC reclaim them. No per-candidate heap nulling/release calls or forced GC.
- Durable candidate results are compact JSON:
  - candidate config/state/metrics/checkpoint reference under `candidates/<signature>/`;
  - `metrics.json` contains losses/steps/tokens/classification/duration; search state contains stage criteria/classifications/winner; `candidateIds` lists candidate ids;
  - no trained weights, checkpoints or model state are persisted in JSON or retained in engine fields.
- Recovery is metadata-only/weights-only:
  - `loadRecoverableCandidateStage` reads checkpoint header/trailer only (`TrainingCheckpoint.loadMetadataOnly`) and metrics JSON; completed SCREENED/REFINED stages are reused without loading payload or retraining.
  - `candidateResultFromSearch` loads only winner weights (`loadWeightsOnly`) and releases no manual objects; the sole full-weight handoff is copied into `winningModel` and then dereferenced by clearing the result field; final export uses `winningModel`.
- Dataset cache is shared and cleared at search end; bounded tokenizer/corpus sample cache is small.
- Search stress: 12 sequential candidate evaluations (3 rounds × 4 candidates) under 512 MB heap completed with `heapUsed` 84/98/43 MB at round boundaries and no Full GC / no OOM.

## Checkpoint Memory Footprint and Serialization

- Existing format `EVO_CHK_V2`: header, weights, moments, variances, vocabulary, `EVO_CHK_TOK`, `EVO_CHK_CTRL`, `EVO_CHK_RESUME` trailers; `processedTokens`, controller state, scheduler state, loss history, best-validation weights, partial-epoch cursor. Unchanged.
- **New streaming writer:** `TrainingCheckpoint.PayloadSource` with `saveAtomic(Path, PayloadSource)` writes header/vocab/trailers from a metadata-only `TrainingCheckpoint` (`captureMetadata`) and streams:
  - weights directly from live `EvoLlmModel.parameters()` arrays;
  - moments/variances directly from adapter flat arrays or CPU `EmbeddedAdamW` live arrays;
  - best-validation weights directly from adapter `bestWeights` or CPU `bestCheckpointWeights` (concatenated without allocating a flat copy).
- **No full payload clone in heap:** production candidate and refinement paths use `captureCheckpointMetadata` + `capturePayloadSource` + `ForgeExperimentStore.savePhaseCheckpointPairStreaming` / `TrainingCheckpoint.saveAtomic(Path, PayloadSource)`.
- **Measured streaming efficiency (`test05`):** checkpoint payload `920,064` bytes; save call allocated **`12,096` bytes** total (only small buffers/streams) — ~98.7% less transient allocation than the payload; loaded checkpoint weights match model exactly.
- **Best/latest pair:** one atomic BEST write + hard link (or atomic copy fallback) to LATEST, metadata-only identity/size verification; `Files.isSameFile` verified on Linux; no duplicate checkpoint bytes.
- **GPU checkpoint scratch reuse:** `GpuTrainingAdapter` reuses a single `checkpointWeightsScratch` array for device-to-host weight mirroring instead of allocating a fresh 579 MB flat array per mid-run capture; cleared only by scope/GC after candidate adapter lifecycle.
- **CPU resume retention:** after restoring `resumeCheckpoint` into model/optimizer/best snapshot/controller, the trainer clears its field reference so the training loop does not retain the full checkpoint payload; adapter already detaches its resume reference after restore. No caller-owned object is mutated; no explicit payload disposal API remains.
- **Evidence from `ForgeOrchestratorImpl`:** periodic epoch, pause and interrupted checkpoint saves migrated from `trainer.captureCheckpoint` + `saveAtomic` to `captureCheckpointMetadata` + `capturePayloadSource` streaming `saveAtomic`.
- **Compatibility:** `test11` verifies streaming checkpoint loads with identical runId/epochs/steps/tokens/losses/scheduler/lossHistory/weights/moments/variances vs in-memory capture; legacy checkpoint tests (`test10` previous suite, `TrainingCheckpointControllerStateTest`, `TrainingCheckpointTokenAccountingTest`, `ForgeExperimentStoreTest`) pass. `loadMetadataOnly` and `loadWeightsOnly` support old checkpoints without newer trailers.

## Logging and Telemetry

- `ForgeSessionManager.TrainingTelemetry` history is bounded to ~1000 samples with deterministic compaction; log stream bounded to 200 entries.
- `refineLrTrajectory` bounded to 400 samples; candidate-report JSON compact; no tensor content logging.
- Heap pressure log throttled to one line per 30 s for non-fatal pressure; `logMemory` structured lifecycle telemetry at dataset/candidate/refinement/search boundaries.
- JFR final production profile shows `Formatter$FormatSpecifier`/`StringBuilder`/logging classes collectively small (<1% allocation pressure); `BufferedReader`/zip reading ~3% combined from streaming dataset. No unbounded metric history/collections were found.
- No important diagnostics removed; candidate reports, metrics and recovery messages preserved.

## Implemented Architectural Changes

### Modified files

1. `eu.kalafatic.evolution.forge.math/src/eu/kalafatic/evolution/forge/math/api/Tensor.java`
   - Added default `transposeMatmul(Tensor)` and `matmulTranspose(Tensor)` methods for allocation-free transposed products (source-compatible for implementors).
2. `eu.kalafatic.evolution.forge.math/src/eu/kalafatic/evolution/forge/math/core/SimpleTensor.java`
   - Added data-only constructors/factories (`dataOnly(long[], float[])`, `dataOnly(long...)`) with `grad = null`; `zeroGrad` null-safe.
   - All operation results are data-only (no unused grad arrays).
   - Added direct `transposeMatmul` and `matmulTranspose` implementations avoiding transpose matrix allocations.
3. `eu.kalafatic.evolution.forge.model/src/eu/kalafatic/evolution/forge/model/llm/MultiHeadAttention.java`
   - Replaced retained per-head `seqLen²` softmax tensors and `lastAttnPerHead` with row-wise computation and `float[seqLen]` scratch (`computeSoftmaxRow`).
   - Backward recomputes causal softmax rows from cached Q/K into O(seqLen) scratch; no per-head `seqLen²` temp arrays; data-only intermediates; transposed matmul helpers.
4. `eu.kalafatic.evolution.forge.model/src/eu/kalafatic/evolution/forge/model/llm/FeedForward.java`
   - Data-only intermediates; removed retained `lastH` (recomputed in backward); direct transposed matmuls.
5. `eu.kalafatic.evolution.forge.model/src/eu/kalafatic/evolution/forge/model/llm/RMSNorm.java`
   - Data-only output/gradient tensors.
6. `eu.kalafatic.evolution.forge.model/src/eu/kalafatic/evolution/forge/model/llm/Embedding.java`
   - Data-only embedding output tensor.
7. `eu.kalafatic.evolution.forge.model/src/eu/kalafatic/evolution/forge/model/llm/PositionalEncoding.java`
   - Data-only position tensor.
8. `eu.kalafatic.evolution.forge.model/src/eu/kalafatic/evolution/forge/model/llm/EvoLlmModel.java`
   - Data-only batch/logit temporaries; direct transposed matmuls.
9. `eu.kalafatic.evolution.forge.model/src/eu/kalafatic/evolution/forge/model/llm/TransformerBlock.java`
   - Removed unused cached activation references.
10. `eu.kalafatic.evolution.forge.tokenizer/src/eu/kalafatic/evolution/forge/tokenizer/impl/SimpleBPETokenizer.java`
    - Added primitive `IntTokenBuffer` and `encodeToIntArray(String)`; existing `encode(String)` returns identical boxed list.
11. `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/impl/DatasetBuilder.java`
    - Uses primitive token arrays (`encodeToIntArray`) for instruction/continuous/window sample generation; no boxed token lists.
12. `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/impl/StreamingTrainingData.java`
    - Tokenized documents and sliding-window buffer use `int[]`; primitive token encoding; bounded per-document window generation.
13. `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/api/TrainingCheckpoint.java`
    - Added `PayloadSource` streaming serialization, `saveAtomic(Path, PayloadSource)`, `captureMetadata(...)`, tensor/float/zero write helpers, metadata best-length support; preserved `EVO_CHK_V2` layout and legacy compatibility.
    - Removed previous explicit `releasePayload` heap-disposal method.
14. `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/device/GpuTrainingAdapter.java`
    - Added `captureCheckpointMetadata`, `capturePayloadSource`, reusable checkpoint weight scratch, `getLastValLoss`; detaches resume checkpoint after restore; production no manual release calls.
15. `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/impl/llm/EvoLlmTrainer.java`
    - Added `captureCheckpointMetadata`, `capturePayloadSource`, `EmbeddedAdamW` live moment/variance accessors, detaches resume reference after restore; production no manual release calls.
16. `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/ForgeExperimentStore.java`
    - Added `saveCheckpointStreaming`, `savePhaseCheckpointPairStreaming`, shared linked-pair publication/verification; existing non-streaming APIs retained for compatibility.
17. `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/ForgeOrchestratorImpl.java`
    - Migrated periodic/pause/interrupted checkpoint saves to streaming metadata + payload source.
18. `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/LLMDarwinEngine.java`
    - Replaced pre-start `System.gc()` hint/blocking gate with observational boundary telemetry (`ensureHeapCanStartCandidate` observes and allows allocation; no forced GC; normal GC handles unreachable completed-candidate objects).
    - Scoped candidate training into `executeCandidateStage(...)`; candidate objects are local and unreachable on return.
    - Streaming candidate/refinement checkpoint persistence via metadata + payload source; no in-memory full checkpoint clone; uses device `getLastValLoss` for GPU candidate validation; added lifecycle `logMemory` boundaries; removed explicit heap release/disposal calls.
19. `eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/tests/ForgeJvmMemoryArchitectureTest.java` (new)
    - 14 focused tests covering all required areas (1–14).
20. `eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/tests/ForgeMemoryLifecycleRemediationTest.java`
    - Updated previous lifecycle tests to streaming/scoped architecture without manual heap disposal calls.

### Behaviour preserved

- Model architecture and AUTO 144,851,968-parameter configuration unchanged; no model dimension/dataset caps added.
- Existing Forge modes, GPU admission (no silent CPU fallback), GPU safety margins, checkpoint format/trailers, ranking rules, recovery semantics and public APIs preserved.
- No Spring/Node/Python runtime; no duplicate training engine/admin/registry/event bus; no external process termination or Ollama/ENR unload; no Git operations.

## Before / After Memory Measurements

| Measurement | Before remediation | After remediation |
|---|---|---|
| Incident heap max | `16,384 MB` | unchanged production config; verification under constrained `512 MB` |
| Incident retained candidate payload before candidate 3 | ~`5.79 GB` (`candidateCheckpoints` + `weightSnapshots`) | `0` cross-candidate maps; candidate objects scoped/unreachable on return |
| Incident candidate 2 step-1 heap | `HIGH`, `13,038 MB / 16,384 MB` | four-candidate bounded production test `heapBefore=56 MB`, `heapAfter=60 MB` under 512 MB |
| Incident candidate 3 step-1 heap | `RECOVERY_REQUIRED`, `15,821 MB / 16,384 MB` | 12-candidate soak round heaps `84 / 98 / 43 MB` under 512 MB |
| Checkpoint capture heap copies | full `2.317 GB` payload cloned (plus best clone) | streaming direct write; `920,064 B` payload test allocated **`12,096 B`** |
| Checkpoint disk duplicate | two full checkpoint files per candidate | BEST atomic write + hard-linked LATEST (verified `Files.isSameFile`) |
| CPU attention softmax retained (incident dims) | ~`3.93 GB` | `0` (`seqLen²` tensors eliminated; O(seqLen) row scratch) |
| CPU attention backward temp garbage/sample (incident dims) | ~`7.86 GB` | no `seqLen²` arrays; O(seqLen) scratch/buffers |
| Tensor operation allocation | `data + grad` per op; transpose copies | data-only tensors; direct transposed matmuls; measured micro-batch `3.33 MB` at seq128 |
| G1 GC under 512 MB final full suite | n/a | 73 pauses (45 Young,14 Remark,14 Cleanup, **0 Full**), max **22.234 ms**, sum **306.727 ms**; exit heap `41 MB` used |
| G1 GC under 512 MB production 4-candidate+soak | n/a | 22 pauses (18 Young,2 Remark,2 Cleanup, **0 Full**), max **20.287 ms**, sum **131.269 ms**; exit heap `48.5 MB` used |

## Four-Candidate Production-Path Verification

`test13_fourCandidateProductionPathVerification` (`ForgeJvmMemoryArchitectureTest`) executes the real `LLMDarwinEngine.runAutonomousCandidateSearch` with real `ForgeExperimentStore`, `SimpleBPETokenizer`, `DatasetBuilder`, `EvoLlmTrainer`, `SuccessiveHalvingSearch` and `TrainingCheckpoint` under isolated temp home/project/state and CPU device property:

- Bounded config: `vocab=64,dModel=16,heads=1,blocks=1,dff=32,seqLen=16,epochs=1`; real synthetic normalized records; full production candidate generation (4 candidates), screening, promotion, refinement, ranking, validation, durable metrics/checkpoint persistence and final search completion.
- Verified:
  - experiment `COMPLETED`, `candidateIds` length 4, `searchState` status `COMPLETED` with winner recorded;
  - each of 4 candidates has durable metadata, `metrics.json` with `classification=SUCCESS`, `steps>0`, finite `trainLoss`, and durable BEST/LATEST checkpoints of equal size;
  - metadata-only read has `payloadLoaded=false` and `retainedPayloadBytes=0`;
  - no `.tmp` checkpoint files;
  - heap before/after under 512 MB: `56 MB -> 60 MB` (GC normal; no OOM).
- Additional production recovery test `test12` prepopulates 2 completed `SCREENED` candidates, fixes their checkpoint mtimes, runs real search and verifies their screening checkpoints are not touched/retrained while candidates 3/4 initialize and complete.
- GPU real execution verified separately (`test10_gpuAllocationLifecycle`) with actual `GpuTrainingAdapter` training on RTX 5070 Ti (not skipped in this environment), streaming GPU checkpoint save/load, and second adapter repeat run; plus GPU module 33/33 pass including real CUDA smoke (`GpuTrainingProcessTest`, `GpuSmallProfileSmokeTest`).

## Stress / Soak Test Results

- `test14_longRunningStabilitySoak`: 3 rounds × 4 candidates = **12 sequential candidate transitions** through real production search, all completing successfully; under `-Xmx512m` round heap usage `84/98/43 MB`, GC count 12→15→19, no Full GC, no OOM, no leaked `.tmp` artifacts; all experiments completed with durable candidate data.
- `test08_gcBehaviorUnderRealisticAllocationPressure`: 160 rounds of 512 KB×32 = ~16 MB transient bursts per round (~2.5 GB total churn) under 512 MB; completed with GC reclaiming temporary allocations (`gcCountDelta=43–75` across runs), no OOM, pressure not critical at end.
- `test07_repeatedCandidateExecution`: 4 sequential candidate training/checkpoint streaming cycles directly through real trainer/store; all checkpoints valid, no `.tmp` files.
- Full 14-test class passes under both default heap and constrained **512 MB** heap with JFR/GC logging enabled.

## Regression Test Results

Commands executed:

```bash
# Final focused architecture suite under constrained 512 MB + JFR/GC logging
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=ForgeJvmMemoryArchitectureTest -DfailIfNoTests=false \
  -DextraJvmArgs='-Xmx512m -XX:+UseG1GC -XX:StartFlightRecording=filename=/tmp/opencode/final-xmx512-v3.jfr,settings=profile,dumponexit=true -Xlog:gc*:file=/tmp/opencode/final-xmx512-v3-gc.log:time,uptime,level,tags'
# Result: 14 tests, 0 failures, 0 errors, 0 skipped — PASS

# Final broad regression suite
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest='ForgeExperimentStoreTest,TrainingCheckpointControllerStateTest,TrainingCheckpointTokenAccountingTest,TrainingResumeLifecycleTest,ForgeBestCheckpointRestoreTest,EvoLlmTrainerBestCheckpointTest,ForgeCheckpointResumeStateRegressionTest,NativePipelineRegressionTest,ForgeGpuStreamingWeightUpdateTest,CandidateSearchTest,ForgeProductionFailureRemediationTest,ForgeSessionLifecycleRegressionTest,ForgeSessionManagerIncrementalTest,CheckpointContinuationTest,CheckpointDeterminismTest,MemoryAdmissionServiceTest,BoundedMemoryScalingTest,ForgeGpuBackwardAccumulationRegressionTest,ForgeWorkloadConsistencyTest,SyntheticTrainingLoopAuditTest,ForgeAutoConfiguratorTest,ForgeMemoryLifecycleRemediationTest,ForgeJvmMemoryArchitectureTest,SimpleBPETokenizerDecoderTest,SimpleBPETokenizerPadTokenTest,SimpleBPETokenizerRareCharFallbackTest,TokenizerCorpusCoverageTest,TokenizerFittingIsolationTest,TokenizerVocabularyUtilizationRegressionTest,StreamingTrainingDataTest,StreamingInstructionMaskAndValidationPolicyTest,MultiHeadAttentionMathematicalTest,CausalLmGradientFiniteDifferenceTest,CausalLmTrainingInferenceConsistencyTest,CausalLmContextualLearningTest,RoPEPositionalEncodingTest,OptimizerAndClippingReferenceTest,ForgeForensicTrainingAuditTest,ForgeOrchestratorResumeTest,ForgeTrainingFinishAndOptimizationTest,ForgeLifecycleStopPauseResumeAbortTest,ForgeTrainingIntegrityAndSyncTest,TrainingAndArtifactLifecycleVerificationTest,TelemetryHonestyRegressionTest,ForgeWorkflowE2ETest' \
  -DfailIfNoTests=false
# Result: 254 tests, 0 failures, 0 errors, 0 skipped — PASS

# GPU module
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -f eu.kalafatic.evolution.gpu/pom.xml test
# Result: 33 tests, 0 failures, 0 errors, 0 skipped — PASS
```

Required focused test coverage mapping:

| # | Requirement | Test (all PASS) |
|---:|---|---|
| 1 | Dataset representation efficiency | `test01_datasetRepresentationEfficiencyPrimitiveEncoding` |
| 2 | Shared immutable dataset access | `test02_sharedImmutableDatasetAccess` |
| 3 | No unnecessary candidate-specific corpus copies | `test03_noUnnecessaryCandidateCorpusCopies` |
| 4 | Training allocation behavior | `test04_trainingAllocationBehaviorAndDataOnlyTensors` |
| 5 | Checkpoint serialization efficiency | `test05_checkpointSerializationEfficiency` |
| 6 | Candidate result retention | `test06_candidateResultRetention` |
| 7 | Repeated candidate execution | `test07_repeatedCandidateExecution` |
| 8 | GC behavior under realistic allocation pressure | `test08_gcBehaviorUnderRealisticAllocationPressure` |
| 9 | Memory pressure recovery | `test09_memoryPressureRecovery` |
| 10 | GPU allocation lifecycle | `test10_gpuAllocationLifecycle` |
| 11 | Checkpoint compatibility | `test11_checkpointCompatibilityStreamingFormat` |
| 12 | Search recovery | `test12_searchRecoveryDoesNotRetrainCompletedCandidates` |
| 13 | Four-candidate production-path verification | `test13_fourCandidateProductionPathVerification` |
| 14 | Long-running stability | `test14_longRunningStabilitySoak` |

Additional previous lifecycle tests (`ForgeMemoryLifecycleRemediationTest`, 11 tests) and all checkpoint/resume/tokenizer/streaming/GPU/Forge workflow regressions passed in the 254-test run.

## Original Experiment Recovery Assessment (Read-Only)

Inspection of `/home/petr/workspace/forge-output/experiments/26edfb11-d4de-4c95-befc-9bcd4c73ea4b` was read-only; the original experiment was not modified, resumed, refined, or exported.

- `experiment-metadata.json`: `state=RUNNING`, `candidateIds=[]`, SHA-256 `d8819269212132f54a9bf2183a83402fa2500d38c1e4435060effac1675e4e77`, dataset fingerprint `sha256:f2bb6e7c1fa81f6648e43c8c68f362350fa8fe50584833badd5369735cbc79b9`; no search state/metrics.
- **Candidate 1** (`...lr0.000300...`): `state=SCREENED`, `screening/latest-checkpoint.chk` and `best-checkpoint.chk` each `2,317,697,564` bytes, valid complete `EVO_CHK_V2` identity/architecture/fingerprint, epochs=1, steps=267, trainLoss=6.651884, valLoss=6.131270, bestValidationWeights length 144,851,968.
- **Candidate 2** (`...lr0.000150...`): `state=SCREENED`, both checkpoints `2,317,697,564` bytes, valid complete identity/architecture/fingerprint, epochs=1, steps=267, trainLoss=6.842930, valLoss=6.383043, bestValidationWeights length 144,851,968.
- **Candidate 3** (`v5184-d1024-l7-h16-sl2771-ep3-lr0.000300...` from session log): admitted to GPU at `06:42:04`, aborted at step 1 due `RECOVERY_REQUIRED`; **no durable directory, metadata, metrics or checkpoint exists**. It cannot resume mid-epoch from a local checkpoint; it is restartable from scratch with the new recovery/lifecycle code; the original experiment has no explicit durable `INTERRUPTED` marker for it because the old code did not write one.
- **Candidate 4** (`v5184-d1024-l7-h16-sl2771-ep3-lr0.000150...` from session log): never initialized; pending and can run after prior candidates.
- Original experiment total disk usage remains `9,270,792,507` bytes, two candidate directories; no files were modified by this task.
- **Expected future authorized resume:** candidates 1/2 SCREENED stages are reusable from metadata-only checkpoint inspection without retraining; missing `metrics.json` can be healed from checkpoint header metrics; candidate 3 restarts; candidate 4 runs; search state/winner/refinement/export remain pending until an explicitly authorized production run. **Status:** `ORIGINAL_EXPERIMENT_RECOVERABLE`, **FULL_PRODUCTION_TRAINING_NOT_RUN**.

## Remaining Limitations

1. **Full production 144M-parameter training/search was not run.** The original experiment remains untouched (`RUNNING` stale metadata) until an explicitly authorized production resume; no full Cosmopedia refinement/export was started.
2. **Bounded verification vs production heap profile:** JFR/GC verification used bounded synthetic models/datasets under 512 MB and default test heap; the incident arithmetic and architecture analysis are based on exact model dimensions/artifact sizes and source inspection, not a fresh 144M-parameter run.
3. **CPU BPE internals:** `SimpleBPETokenizer` still creates transient per-character String/priority-queue structures during BPE encoding; token output is now primitive `int[]` and data documents stream per-record, but deeper BPE symbol representation optimization remains possible if profiling of tokenizer-dominated workloads shows it necessary.
4. **Remaining per-step CPU model math allocations:** `SimpleTensor.matmul`/`transposeMatmul`/`matmulTranspose`/`add` allocate result arrays as expected for the existing OOP Tensor architecture; JFR shows these are the dominant ephemeral allocations and G1 reclaims them with low pauses under 512 MB. Replacing the tensor engine or adding a second kernel architecture was intentionally avoided.
5. **GPU host working arrays:** `GpuTrainingAdapter` still needs a host model (~579 MB for incident architecture), downloaded moments (~1.16 GB) when checkpoint capture is enabled, optional best weights (~579 MB), and a reusable flat upload/scratch buffer (~579 MB); these are bounded per active candidate and scoped/unreachable after candidate completion. Full 144M GPU peak memory under production should be re-profiled in the future authorized run.
6. **Original candidate 3:** no durable partial checkpoint exists; restart from scratch is expected, not mid-epoch resume.
7. **No production GC flag change:** G1 was verified as effective under measured tests; ZGC comparison was not justified and no JVM `-Xmx` or GC option was changed.
8. **External GPU occupancy variability:** GPU tests passed in this run (RTX 5070 Ti, 33/33 GPU module tests including real CUDA smoke), but external Ollama/ENR occupancy may vary; no external GPU processes were stopped or modified.
9. **Legacy non-AUTO path:** `runOfflineTraining` remains the legacy single-candidate/screening path for non-autonomous modes; this task migrated the AUTO production search, refinement and `ForgeOrchestratorImpl` checkpoint paths, and left existing public behavior intact.

## Manual Verification Instructions

1. **Focused architecture suite (bounded heap + JFR/GC):**
   ```bash
   cd /home/petr/git/evolution-221126
   export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
   ./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
     -Dtest=ForgeJvmMemoryArchitectureTest -DfailIfNoTests=false \
     -DextraJvmArgs='-Xmx512m -XX:+UseG1GC -XX:StartFlightRecording=filename=/tmp/opencode/verify.jfr,settings=profile,dumponexit=true -Xlog:gc*:file=/tmp/opencode/verify-gc.log:time,uptime,level,tags'
   ```
   Expected: 14 tests PASS; inspect `verify-gc.log` for low pauses/no Full GC and `jfr summary/view` for allocation/reclamation behavior.

2. **Broad regression suite:** use the 254-test Tycho command in the Regression Test Results section; expected all PASS.

3. **GPU module:** `./mvnw -o -f eu.kalafatic.evolution.gpu/pom.xml test`; expected 33 PASS. If external occupancy blocks smoke admission, record blocked; never terminate/unload external GPU processes.

4. **Original experiment read-only check:** verify metadata SHA-256 `d8819269212132f54a9bf2183a83402fa2500d38c1e4435060effac1675e4e77`, disk usage `9,270,792,507`, two candidate directories, no `metrics.json`. Do not run production training/resume without explicit approval.

5. **Production-scale run (future, explicit approval):** run normal Forge AUTO workflow on the canonical dataset, observe `[FORGE-MEMORY]` lifecycle logs at candidate boundaries, verify heap remains bounded across multiple candidates, checkpoint streaming/verification works, original candidates 1/2 are reused without retraining, candidate 3 restarts and candidate 4 runs, no OOM/forced GC, and no silent GPU fallback.
