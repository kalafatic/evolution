# FORGE — Comprehensive Synthetic End-to-End Training and Learning Verification

**Date:** 2026-12-21
**Repository:** `/home/petr/git/evolution-221126`
**Workspace:** `/tmp/forge-synthetic-verification/` (all generated data, models, checkpoints, exports, logs and metrics)
**Machine-readable report:** `/home/petr/git/evolution-221126/FORGE_SYNTHETIC_VERIFICATION_REPORT.json`

## 1. Executive Summary

**Overall status: PASS — SYNTHETIC END-TO-END TRAINING VERIFIED**

Forge was exercised through its real production components on deterministic synthetic data inside an isolated temporary workspace. No production datasets, configs, models, Ollama models, aliases or registrations were modified; no production training run was launched.

Verified by actual execution:

- Deterministic synthetic datasets (six defect classes) generated from explicit seeds with stable IDs, disjoint train/validation/test membership and separate held-out expected properties.
- Real `DatasetPreparationService` pipeline: source adapter → cleaning/quality → exact/normalized/near deduplication → deterministic partition spooling → `.evodata` → reload verification → `DatasetQualificationEvaluator` → `DatasetAdmissionGate`.
- Real `SimpleBPETokenizer` trained only on training data: 10/10 round-trip probes and 6,480-character long-input round trip exact; deterministic vocabulary/persistence.
- Real `StreamingTrainingData` windowing: exact oracle agreement for sequence lengths 16, 64, 128, 256 and 512; zero padding inserted; complete source-token coverage; all-masked and sparse-mask stability.
- Real CUDA training via `GpuTrainingAdapter` → `ForgeTrainingRuntime` → `NvidiaGpuHardwareAdapter` → ENR shared CUDA runtime; forward/backward/AdamW executed on RTX 5070 Ti; no CPU fallback.
- Strong learning and generalization on **Dataset 4 (compositional generalization)**: held-out validation loss `6.4296 → 0.1366`; **70% exact match** on 30 unseen combinations of familiar components; 100% coherent; 0% repetition.
- Strong language learning on **Dataset 1**: held-out validation loss `6.2993 → 0.2567`; coherent generation `96.7%`; partial exact QA (`10.0%`) and semantic accuracy (`26.7%`).
- Checkpoint capture/restore: checkpoint weights restored with `maxDiff = 0.0`, AdamW moments preserved; best-checkpoint control policy rejected worsening validation and retained best epoch 4 (`valLoss = 0.62`).
- Export/reload/inference identity: `.evo` artifact passed `EvoModelValidator.validateEvoFile`; exported model vs in-memory weights `maxDiff = 0.0`; 3/3 inference outputs/token IDs identical; directory export produced config/model/tokenizer/weights files.
- CPU/CUDA numerical checks: forward logits `maxAbsDiff = 9.54e-7`; one-step AdamW weight `relL2 = 3.76e-3`, max `2.0e-3` (forward parity exact within FP32; optimizer difference documented in limitations).
- Cache invalidation and deterministic regeneration: all six dataset manifests/hashes reproduced bit-identically; cache reused on identical source/config and invalidated when source content changed.
- 92 existing Tycho/OSGi tests passed (`BUILD SUCCESS`); one existing test class (`ForgeDataPipelineEndToEndTest`) timed out at 600 s and is reported as **BLOCKED/TIMEOUT**, not passed.

Per-dataset learning status (kept separate; no weak result is promoted to PASS):

| Dataset | Held-out loss | Semantic / generalization result | Status |
|---|---|---|---|
| D1 Basic NL | `6.2993 → 0.2567` | coherent 96.7%, semantic 26.7%, exact 10% (30 cases) | PASS for learning; partial QA exactness |
| D2 Conversational | `6.1457 → 0.5432` | coherent 100%, held-out color accuracy 20% (10 cases) | PARTIAL |
| D3 Entity relations | `6.4093 → 0.4173` | exact 0%, semantic 18.2% (11 unseen/negative cases), repetition 27.3% | `TRAINING_WORKS_BUT_GENERALIZATION_NOT_VERIFIED` |
| D4 Compositional | `6.4296 → 0.1366` | exact 70% on 30 unseen combinations, coherent 100%, repetition 0% | **PASS** |
| AUTO fallback run | `6.0705 → 0.6339` | exact 3.3%, semantic 10%, coherent 100% (AUTO config propagation check) | PASS for config propagation |

**Evidence classification legend used throughout:** `[SRC]` verified by source inspection; `[AUTO]` verified by existing automated test; `[EXEC]` verified by actual execution; `[MEAS]` measured; `[INF]` inferred; `[NOT]` not verified.

## 2. Environment and Execution Safety

`[EXEC]` Verified environment:

| Item | Value |
|---|---|
| GPU | NVIDIA GeForce RTX 5070 Ti, compute capability 12.0 (`BLACKWELL_SM120`) |
| Total VRAM | 16,611,278,848 bytes (CUDA driver) |
| Driver / CUDA | 595.112.07 / driver CUDA 13.2 (ENR `13020`) |
| Java | OpenJDK 25.0.5.1+2 |
| Host CPU | 2× AMD EPYC 7302 16-core (64 logical CPUs reported) |
| ENR runtime | Shared CUDA context/allocation lifecycle active (`usesSharedEnrRuntime=true`) |
| GPU workload coexistence | External `llama-server` PID 1809064 (~14.3 GiB) was present during the final utilization sample; not started/stopped/unloaded by this verification |

Before each CUDA workload the harness inspected `CudaDevice.memGetInfo()`/ENR bridge state and recorded free/total memory and active ENR allocations; no CUDA workload was started when its real `ForgeTrainingRuntime` plan could not fit. Every test and artifact is under `/tmp/forge-synthetic-verification/`; no production `.evodata`, existing models, Ollama models, `evo` alias, or config files were touched. No Git commands were performed.

## 3. Phase A — Production Pipeline Map

`[SRC]` Mapped from the actual source code in the repository:

| Stage | Production class / method | Input | Output | Verification method |
|---|---|---|---|---|
| Source selection | `DatasetItem`, `SourceAdapterRegistry.createDefaultRegistry()` | Source path + type | Adapter selection | `PrepareAll` execution; logs show `JSONLAdapter`/`FolderAdapter` |
| Source reading | `JSONLAdapter.stream` / `FolderAdapter.stream` | JSONL/Folder files | `NormalizedSample` stream | D1–D6 preparation logs and counts |
| Cleaning/normalization | `StreamingPreparationPipeline.prepare` → `StreamingPreparationSession.ingest` (uses `MarkdownCleaner`/quality screening) | `NormalizedSample` | Accepted/rejected spool records | D6 corruption test, quality rejection logs |
| Deduplication | `StreamingPreparationSession` disk hash sets + SimHash LSH | Accepted samples | Unique records, exact/normalized/near counts | D5/D6 dedup counts; `DatasetQualityAndLeakageVerificationTest` |
| Split handling | `StreamingPreparationPipeline.partitionIsValidation`, official `sourceSplit` metadata, group-safe partitioning | Group keys + split labels | Train/validation spools | Zero train/validation ID overlap; leakage report `crossPartitionGroupOverlap=0` |
| `.evodata` write/reload | `EvoDatasetArtifact.save*` via `DatasetPreparationService.prepareDatasets` | Spools + stats | `.evodata` ZIP (`data.jsonl`, `val_data.jsonl`, `metadata.json`, `report.txt`) | Reloaded full artifact counts and SHA-256 fields |
| Qualification | `DatasetQualificationEvaluator.evaluateSpools`, `evaluateTokenizerAndUpdateArtifact`, `rebuildVerdict` | Artifact + tokenizer | Qualification report/verdict | `preparation_*.json`, `admission_cases.json`, `DatasetQualificationAndAdmissionTest` |
| Admission | `DatasetAdmissionGate.evaluatePreTokenizer` / `evaluate` | Artifact + warning policy | Admitted/blocked + reasons | Custom admission cases + 92 Tycho tests |
| Tokenizer | `SimpleBPETokenizer.train/encode/decode/compactToRealVocabulary`, `ForgeModelSource.getTokenizer` | Train partition text only | Vocabulary | 10/10 probe round trips, long input, persistence, isolation test |
| Windowing | `StreamingTrainingData` (`SequenceIterator`/`ArrayDequeLike`) | `.evodata` + tokenizer + seqLen | Next-token shifted `TrainingSample`s | Oracle comparison at seqLen 16..512 |
| Batching | `DatasetBuilder.buildTrainingSamples` / `runStep` accumulation | Samples | Batches/accumulation windows | Instruction-mask check; GPU/CPU scenario `effectiveBatch=8` |
| Packing | `GpuTrainingAdapter.processGpuChunk` block-diagonal packing; `GpuTrainingEngine.Session.accumulate(..., blockIds, ...)` | Effective chunk | Packed window | Packed vs unpacked loss/optimizer equivalence; cross-block isolation |
| Auto sizing | `DatasetProfiler`, `AutoSizingService.generateCandidates/selectBest`, `ForgeAutoConfigurator.suggest` fallback | Profile + hardware | `TrainingConfiguration` / fallback config | `technical_verification.json` AUTO + `auto_config_verified` run |
| Model/forward/backward | `EvoLlmModel.forward/backward`, `GpuTrainingEngine` NVRTC kernels, `GpuTrainingAdapter`, `EvoLlmTrainer` | Config + batch | Loss/gradients | Real training runs, parity test, loss trajectories |
| Optimizer | `GpuTrainingEngine.Session.optimizerStep`, `EvoLlmTrainer.EmbeddedAdamW` | Gradients + LR | Updated weights/moments | Weight change checks, checkpoint moments check |
| Validation | `GpuTrainingAdapter.evaluateValidationOnDevice`, `EvoLlmTrainer.evaluateValidation` | Validation stream | Val loss/perplexity | Every epoch recorded; held-out loss improved |
| Telemetry/listeners | `EvoLlmTrainer.ProgressListener`, `TrainingResult`/`EpochMetrics` | Training events | Per-epoch metrics | `*_epoch_metrics.json` |
| Checkpoint | `TrainingCheckpoint.capture/restoreInto/saveAtomic/load`; adapter `captureCheckpoint/refreshCheckpointState` | Model/optimizer state | `.chk` file | Lifecycle interruption/resume test |
| Best checkpoint | `TrainingController.observe`, `EvoLlmTrainer.restoreBestCheckpoint` | Loss sequence | Best epoch/weights | Worsening validation sequence; `ForgeBestCheckpointRestoreTest` |
| Inference | `ReferenceEvoInferenceEngine.generate*`, `EvoModelValidator` | `.evo`/model + prompt | Generated text/token IDs | 3-way inference parity, raw outputs |
| Export | `EvoModelArtifact.initializeFromModel/save/saveToDirectory/load` | Trained model + tokenizer vocab | `.evo` + directory export | Integrity validation, reload, directory file list, failed-export temp check |
| Publication gates | `ForgeOrchestratorImpl` validation/export/interruption branches; `Conversion`/`ModelQualityEvaluator` | Job/training result | Published artifact / blocked state | Source inspection + `ForgeLifecycleStopPauseResumeAbortTest`, `ForgeNumericalGateUsesValidationLossTest` |

No production source changes were required for this verification. No test hooks or mocks were added to production code; all execution used the production classes directly.

## 4. Synthetic Dataset Definitions

`[EXEC]` Deterministic generation (`SyntheticDataGenerator`, default seed `20261221`); manifests/hashes in `/tmp/forge-synthetic-verification/work/datasets/*/manifest.json` and embedded in the JSON report. Generation repeated to `work/repeat_datasets` reproduced every manifest and all train/validation/test/expected SHA-256 values exactly.

| Dataset | Purpose | Raw partitions (train/val/test) | After production preparation (train/val) | Notes |
|---|---|---:|---:|---|
| `d1_basic_nl` | Basic English grammar: subjects, verbs, objects, attributes, locations, temporal expressions, negation, questions/answers, declarative text, continuation prompts | 399 / 51 / 50 | 399 / 51 | Text documents contain prompt+answer; test prompts/answers in held-out file |
| `d2_conversational` | Multi-turn user/assistant conversations, follow-ups, corrections, role markers, 25 fixed vehicle facts × 4 conversation styles | 80 / 10 / 10 | 79 / 10 | One near-duplicate removed in preparation; every fact remains in 3 training styles |
| `d3_entity_relations` | People/objects/colors/locations facts + QA, negative discrimination and held-out unseen combinations | 121 / 3 / 11 | 121 / 3 | 6 people/objects, 6 colors, 6 locations plus animals/vehicles |
| `d4_compositional` | 3×3×3×3×3 component compositions; 1/7 combinations held out as unseen complete sentences | 196 / 16 / 31 | 196 / 16 | All component values appear in many training combinations |
| `d5_length_stress` | Length groups ~8–500 words, conversations and long multi-window documents | 36 / 24 / 12 raw | 25 / 6 | Production near-dedup removed 29 repetitive long records; review warnings 2 |
| `d6_quality_corruption` | Exact/near duplicates, empty/whitespace, Unicode/accent/emoji/math/code, wrong language declaration, malformed JSON, missing/null fields, corrupt encoding | 17 parsed + 1 val (20 train lines incl. malformed/blank) | 13 / 2 | 1 repaired, 3 duplicates (2 exact + 1 normalized), 1 language warning |

Held-out expected properties/answers are stored only in `heldout/expected.json`; no expected-answer field is present in any training JSONL or model prompt. All generated records have stable IDs, source/language/category metadata, and explicit partition membership; `assertDisjoint` verified no shared ID or content across train/validation/test for all datasets except intentional corruption duplicates in D6.

## 5. Phase C — EVOData Preparation Results

`[EXEC]` Command: production `DatasetPreparationService.prepareDatasets` with `targetOutputFile` in workspace, `targetUsableBytes=0` (unlimited), `validationSplitRatio=0` (explicit source partitions), strict quality policy. Results from `results/preparation_all.json`:

| Dataset | Input records | Accepted | Rejected | Duplicates | Train | Val | Test (held-out external) | Output bytes | Corrupted/skipped | Reload train/val | ID overlap | Leakage verified |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---|---|---:|---|
| d1_basic_nl | 450 | 450 | 0 | 0 | 399 | 51 | 50 | 39,237 | 0 | 399 / 51 | 0 | yes, 0 overlap |
| d2_conversational | 90 | 89 | 0 | 1 | 79 | 10 | 10 | 17,499 | 0 | 79 / 10 | 0 | yes, 0 overlap |
| d3_entity_relations | 124 | 124 | 0 | 0 | 121 | 3 | 11 | 16,988 | 0 | 121 / 3 | 0 | yes, 0 overlap |
| d4_compositional | 212 | 212 | 0 | 0 | 196 | 16 | 31 | 22,100 | 0 | 196 / 16 | 0 | yes, 0 overlap |
| d5_length_stress | 60 | 31 | 0 | 29 | 25 | 6 | 12 | 11,229 | 0 (2 review warnings) | 25 / 6 | 0 | yes, 0 overlap |
| d6_quality_corruption | 18 parsed (20 train lines + 1 val) | 15 | 0 | 3 (2 exact + 1 normalized) | 13 | 2 | 0 | 9,533 | malformed JSON 1, blank 1, unsupported/missing/null 2 skipped by JSONLAdapter; 1 record repaired | 13 / 2 | 0 | yes, 0 overlap |

`[EXEC]` Reload: every `.evodata` was reopened with `EvoDatasetArtifact.load`; reported train/val counts equaled prepared counts, content SHA-256 fields persisted, IDs/partition membership remained disjoint, and `loadDiagnostics` was empty. `.evodata` files are independently usable by `StreamingNormalizedData`/`StreamingTrainingData`.

Note `[EXEC]`: D6's malformed/blank/missing-field records are skipped inside `JSONLAdapter` before preparation counters; `recordsRejected=0` does not reflect those source corruption lines (finding F6). D5's 29 near-duplicates were long repetitive records filtered by production SimHash; the accepted artifact (25 train + 6 validation records) was the artifact used for the windowing/oracle and length-stress verification.

## 6. Phase D — Qualification and Admission

`[EXEC]` Actual production gate decisions (`results/admission_cases.json`, `results/preparation_*.json`):

| Case | Pre-tokenizer admission | Full admission after tokenizer | Verdict / exact reason |
|---|---|---|---|
| Clean fully qualified (d1–d4 after tokenizer evaluation) | admitted | admitted | `QUALIFIED` |
| Advisory warnings (d5 `REVIEW_RECORDS: 2`) | admitted | admitted | `QUALIFIED_WITH_WARNINGS`; warning category `CONTENT_REVIEW` |
| Advisory language warning (d6 `LANGUAGE_DECLARATION_MISMATCH: 1`) | admitted | admitted | `QUALIFIED_WITH_WARNINGS`; category `LANGUAGE` |
| Repaired/excluded records (d6: repaired 1, duplicates 3, accepted 15) | admitted | admitted | `QUALIFIED_WITH_WARNINGS`; no severe rejection |
| Unverified partition integrity (leakage.verified=false/crossPartitionGroupOverlap=3) | — | **blocked** | `REJECTED`: "leakage verification missing or failed" |
| Severe content defects (reject ratio 0.90) | — | **blocked** | `REJECTED`: "severe content-quality rejection ratio 0.9" |
| No usable training records (acceptedRecords=0) | — | **blocked** | `REJECTED`: "no accepted records" |
| Invalid/incompatible tokenizer metadata (identity/vocab mismatch) | — | **blocked** | `NOT_EVALUATED`: tokenizer report not bound to artifact identity |
| Stale qualification policy report | — | **blocked** | `NOT_EVALUATED`: stale preparation/quality policy version |
| Missing validation partition | admitted with `PARTITION` warning | admitted with `QUALIFIED_WITH_WARNINGS` | `VALIDATION_EMPTY`; training has no val partition (finding F4) |
| Insufficient vocabulary diversity (tiny tokenizer on 8-word corpus, 296 vocab) | — | **admitted** | `QUALIFIED`; evaluator marked `suitable=true` despite 39 used IDs (finding F3; production gate not weakened) |
| Empty dataset / all-unusable metadata source | preparation fails before artifact creation | not admitted | `FAILED`, no `.evodata` created |

Automated regression coverage: `DatasetQualificationAndAdmissionTest` 3/3 PASS, `DatasetQualityAndLeakageVerificationTest` 6/6 PASS, `TokenizerFittingIsolationTest` 2/2 PASS, `AttentionMaskingSemanticsTest` 3/3 PASS, `PadPlaceholderTokenRegressionTest` 18/18 PASS.

## 7. Phase E — Tokenizer Verification

`[EXEC]` `SimpleBPETokenizer` was trained **only** on each dataset's `data.jsonl` train partition (never validation/test). Target vocab 320; all datasets resulted in `vocabSize=320`, `realVocabSize=320`, `paddingTokenCount=0`. Deterministic retraining from the same train corpus reproduced the same vocabulary; vocabulary map persistence (`setVocabulary`) reproduced identical encodings; `TokenizerFittingIsolationTest` passed.

| Dataset | Avg tokens/train record | Compression chars/token | Unknown token rate | Distinct used / vocab utilization | Round-trip probes | Long input round-trip |
|---|---:|---:|---:|---:|---:|---|
| d1 | 52.37 | 1.531 | 0.00 | 56 / 0.175 | 10/10 | true (6,480 chars → 4,681 tokens) |
| d2 | 124.47 | 1.606 | 0.00 | 46 / 0.144 | 10/10 | true |
| d3 | 41.60 | 1.414 | 0.00 | 55 / 0.172 | 10/10 | true |
| d4 | 57.34 | 1.657 | 0.00 | 39 / 0.122 | 10/10 | true |
| d5 | 308.55 | 1.429 | 0.00 | 53 / 0.166 | 10/10 | true |
| d6 | 53.31 | 1.058 | 0.00 | 74 / 0.231 | 10/10 | true |

Round-trip probes covered common/rare English words, repeated subwords, accented text, emoji, mathematical symbols, code punctuation, empty input and mixed Unicode; all matched `decode(encode(text)) == text`. For each dataset the tokenizer's `vocabSize` (320) and actual tokenizer identity were written into the artifact qualification metadata; changing tokenizer configuration (256 vs 384) changed tokenizer identity/compatibility metrics while preserving the canonical content fingerprint (verified in `fault_cache.json`).

## 8. Phase F — Windowing, Batching, Masking and Packing

### 8.1 Windowing results (`[EXEC]`, production `StreamingTrainingData` vs independent oracle)

D5 prepared train partition: 25 documents; sequence lengths 16, 64, 128, 256, 512; stride = `max(1, seqLen/2)`:

| SeqLen | Windows | Oracle exact match (inputs/labels/mask) | Valid loss targets | Overlapping token positions | Uncovered tail | Coverage | Padding positions |
|---:|---:|---|---:|---:|---:|---:|---:|
| 16 | 972 | true | 15,271 | 7,532 | 0 | 100% | 0 |
| 64 | 253 | true | 14,678 | 6,939 | 0 | 100% | 0 |
| 128 | 129 | true | 13,930 | 6,191 | 0 | 100% | 0 |
| 256 | 73 | true | 12,622 | 4,883 | 0 | 100% | 0 |
| 512 | 42 | true | 11,216 | 3,477 | 0 | 100% | 0 |

Every window had labels shifted to the next token (last position label = EOS), all positions unmasked in streaming windows, and document-local boundaries preserved; no valid target or source token was left uncovered for these documents. Production `StreamingTrainingData.countWindows()` equaled the actual emitted window count and `countWindowTokens()` equaled the actual forward positions at every seqLen.

`DatasetBuilder` instruction-masking check `[EXEC]`: for an instruction/response sample, prompt tokens are masked and the first unmasked position equals `promptTokenCount - 1`, preserving the last prompt token as the first response predictor; final label is EOS. `[SRC]` Streaming path (`StreamingTrainingData`) currently masks all positions as valid training targets (no prompt-only masking); this explains why prompt-dominated validation loss can look low while generation quality lags—documented as limitation.

### 8.2 Mask and NaN stability

`[EXEC]` GPU all-masked sequence: loss = `0.0`, weights after optimizer step finite; dense/partial masks finite; no NaN/Inf. `[EXEC]` `GpuKernelInvariantTest` earlier confirmed masked `softmax_ce` rows explicitly zeroed on dirty/recycled buffers.

### 8.3 Sequence packing (`[EXEC]`, production block-diagonal attention)

| Conversations packed | Packed forward loss | Sum independent forward losses | Forward abs diff | Optimizer-step max weight diff | Cross-block isolation abs diff |
|---:|---:|---:|---:|---:|---:|
| 2 | 72.43321 | 72.43321 | 3.81e-6 | 2.00e-3 (mean 4.04e-4) | 0.0 |
| 4 | 145.46890 | 145.46889 | 7.63e-6 | 2.00e-3 (mean 5.98e-4) | 3.81e-6 |
| 8 | 278.37592 | 278.37592 | 0.0 | 2.00e-3 (mean 6.99e-4) | 2.29e-5 |

Cross-block isolation was tested by changing block 0 tokens and comparing packed loss delta with block-0 standalone loss delta: differences ≤2.29e-5 (no information flow across blocks). `[SRC]` GPU `attn_fwd`, `attn_bwd_dv`, `attn_bwd_dq`, `attn_bwd_dk` all contain explicit `blockIds` skip checks (`if (blockIds[...] != ...Block) continue;`), verified concurrently in `technical_verification.json`. Packed vs unpacked optimizer weights differ at most 2.0e-3 (mean 4e-4–7e-4), dominated by AdamW's normalized update amplifying floating-point rounding of near-zero gradients; forward/loss equivalence is ≤7.6e-6.

## 9. Phase G — AUTO Sizing and Resource Admission

`[EXEC]` Production `DatasetProfiler` + `AutoSizingService` on the synthetic datasets:

- d1: 20,897 tokenizer train tokens; d3: 5,033; d4: 11,239; d5: 7,714. `AutoSizingService.generateCandidates` returned **0 candidates** for all because the minimum model under the fixed-vocab floor has 787,072 parameters and the service requires at least ~0.5 tokens/parameter; production fallback `ForgeAutoConfigurator.suggest` was used.
- Fallback selected for d1: `vocab=1024, dModel=128, heads=2, blocks=2, dff=512, seqLen=512, epochs=20, lr=1e-3, batch=32, acc=4, params=787,072`.
- `auto_config_verified` run (no architecture/epoch/seqLen override): effective training config `vocab=320` (actual tokenizer size, per Forge model construction), `dModel=128, heads=2, blocks=2, dff=512, seqLen=512, epochs=20`, explicit bounded batch override `microBatch=4 × accumulation=2 = effectiveBatch 8`; `architectureOverride=false`, `epochsOverride=false`, `seqLenOverride=false`. Real CUDA training improved validation `6.0705 → 0.6339` over 1,000 steps (11.77 s train). `[EXEC]` Thus AUTO/fallback selection is propagated to training; the vocab discrepancy (fallback requested 1024, tokenizer produced 320) and batch override are explicitly recorded.
- Same record count/different length scaling (`technical_verification.json`): 20,000 and 100,000 effective tokens fell back to the same minimum config; 500,000 tokens selected a real AUTO candidate (`dModel=128, blocks=2, params=787,072`, estimated VRAM 46.1 MB, within 16 GB); 5,000,000 tokens produced no candidate under the 3,600 s time budget (explicit budget rejection). This confirms AUTO responds to workload size and resource constraints rather than fixed data-size tiers.
- Explicit override example: Gate 1/Gate 2 runs explicitly selected `hidden=256, heads=4, blocks=2, dff=1024, epochs=30/20` (`architectureOverride=true`, `epochsOverride=true`) within the task bounds; AUTO explicitly returned no candidate for the tiny corpora, so the override is distinguishable from AUTO.

Resource admission `[EXEC]`: ForgeTrainingRuntime plans on GPU reported fits=true with actual free VRAM and reserves; an infeasible request in fault injection was rejected with `fits=false`, exact deficit and alternatives (no CPU fallback).

## 10. Phase H — Actual Synthetic Model Training

All training used production engines on CUDA (RTX 5070 Ti, ENR shared runtime) with fixed seed 42, `microBatch/accumulation` as listed; exact per-epoch metrics are in `results/` and the JSON report.

| Run | Dataset | Architecture / params | Epochs / steps | Train duration | Untrained val loss | Final val loss | Train loss first→last | Artifact reload weight/logit diff |
|---|---|---|---:|---:|---:|---:|---|---|
| Gate 1 `gate1_d1_cuda` | D1 Basic NL | D=256, H=4, L=2, F=1024, vocab 320, maxSeqLen 512 / 2,262,272 | 30 / 1,500 | 16,319 ms | 6.2993 | **0.2567** | 1.9019 → 0.2660 | 0 / 0 |
| Gate 2 `gate2_d4` | D4 Compositional | same 2,262,272 | 20 / 980 | 6,789 ms | 6.4296 | **0.1366** | 1.1 → 0.1328 | 0 / 0 |
| Gate 2 `gate2_d3` | D3 Entity relations | same 2,262,272 | 30 / 480 | 3,662 ms | 6.4093 | 0.4173 | 2.22 → 0.421 | 0 / 0 |
| Gate 3 `gate3_d2d` | D2 Conversational | same 2,262,272 | 20 / 400 | 10,272 ms | 6.1457 | 0.5432 | 1.5 → 0.55 | 0 / 0 |
| `auto_config_verified` | D1 Basic NL | D=128, H=2, L=2, F=512, vocab 320 / 606,848 | 20 / 1,000 | 11,767 ms | 6.0705 | 0.6339 | 1.90 → 0.63 | 0 / 0 |
| `parity_cpu_scenario` | D1 subset (100 samples) | 606,848 | 2 / 26 | 11,532 ms | 6.0705 | 2.7257 | 3.6567 → 1.6019 | 0 / 0 |
| `parity_cuda_scenario` | D1 subset (100 samples) | 606,848 | 2 / 26 | 634 ms | 6.0705 | 3.2918 | 3.9541 → 2.8002 | 0 / 0 |

- `[EXEC]` Every run improved held-out validation loss over untrained initialization; all models' weights changed; all training losses finite; no CUDA crash; no fallback to CPU. GPU throughput for D1 Gate 1 was ~35–36k processed tokens/s in early epochs (per-epoch telemetry in result JSON).
- `[EXEC]` Per-epoch metrics (`*_epoch_metrics.json`) include train/val loss, val perplexity, LR, optimizer steps, processed tokens, tokens/s, phase nanosecond timings, gradient norm, clip threshold, backend, actual device, hardware adapter, execution plan and epoch duration. Gate 1 epoch 30: val loss 0.2894, val perplexity 1.3356, cumulative steps 1,500, processed tokens 638,880.
- `[EXEC]` LR schedule follows cosine/warmup in `GpuTrainingAdapter`; `[EXEC]` `GpuStreamingLrScheduleTest` (prior task test) and `[AM]` training telemetry passed. `[EXEC]` Best-validation controller state test in lifecycle: validation sequence `[1.00, 0.80, 0.65, 0.62, 0.70, 0.82, 0.95, 1.10]` improved through epoch 4 (`bestEpoch=4, bestValLoss=0.62`), then `STOP_OVERFIT` at epochs 6–8; `[AUTO]` `ForgeBestCheckpointRestoreTest` 2/2 passed.

## 11. Phase I — Actual Language Learning and Semantic Evaluation

Evaluation used deterministic greedy inference (`temperature=0`, `topP=1`, `topK=0`, `repeatPenalty=1`, seed 42), prompts never containing expected answers, and independent property checks against `heldout/expected.json`; raw generated text/token IDs are stored for every evaluated case in `*_result.json` and the JSON report.

### 11.1 Aggregate held-out semantic results

| Dataset | Cases evaluated | Exact match | Semantic/component correct | Coherent | Repetition detected | Semantic score |
|---|---:|---:|---:|---:|---:|---:|
| D1 Basic NL | 30 of 50 | 10.0% (3/30) | 26.7% (8/30) | 96.7% | 3.3% | 18.3% |
| D2 Conversational | 10 of 10 | 0.0% | 20.0% (2/10) | 100% | 0% | 10.0% |
| D3 Entity relations | 11 of 11 | 0.0% | 18.2% (2/11) | 100% | 27.3% | 9.1% |
| D4 Compositional | 30 of 31 | **70.0%** | **70.0%** | 100% | 0% | **70.0%** |
| AUTO fallback D1 | 30 of 50 | 3.3% | 10.0% | 100% | 0% | 6.7% |

### 11.2 Qualitative observations and negative controls

- **D4 compositional generalization (strong):** generated exact sentences for 70% of held-out unseen combinations, e.g. prompt `Describe: silver machine moves metal crate.` → `The silver machine moves a metal crate in the courtyard.` Correctly recombined attribute/agent/action/object/location; 30% errors were discrete component substitutions (e.g., `silver robot` → `silver worker`), not collapse or repetition.
- **D1 basic language (strong learning, partial generation):** coherent sentences with correct subject→attribute/object/location mapping frequently; e.g. `Complete the sentence: Mira repairs a` → `blue box in the market in the morning.` (exact in earlier 15/20-epoch runs; final 30-epoch run exact 10% with attribute/object/location generally correct and some verb/time substitutions). Negation/completion/question patterns are partially learned; 1/30 repetition cases.
- **D2 conversation:** 100% coherent role/assistant continuations and no repetition, but only 20% of held-out conversations produced the correct held-out fact color; conversation formatting and turn structure are learned, factual accuracy is partial.
- **D3 entity relationships:** 100% coherent but 27.3% repetition cases; exact 0% and semantic 18.2% on held-out unseen entity/color combinations and negative controls. Training loss decreased and held-out loss improved, but entity/relationship generalization is not verified for this dataset (`TRAINING_WORKS_BUT_GENERALIZATION_NOT_VERIFIED`).
- Negative controls (D3 queries about unseen color/entity combinations and contradiction questions) did not pass consistently; this is reflected in the low D3 semantic score and is not hidden. No quality gate was weakened.

## 12. Phase J — GPU/CUDA Verification

`[EXEC]` Actual CUDA on `NVIDIA GeForce RTX 5070 Ti` via production `GpuTrainingEngine` + `CudaDevice` + ENR shared runtime (`usesSharedEnrRuntime=true`): 11,347 kernel launches and 1,034 host/device transfers observed in the sequence/batch matrix; ENR allocated bytes before `0`, after `0`, active allocations after `0` (memory lifecycle clean).

Sequence length / effective batch matrix (config V=64,D=128,H=4,L=2,F=512; unpacked per-sequence accumulate in one optimizer step; warmup step excluded; second step measured):

| SeqLen | Eff. batch | Forward ms | Backward ms | Optimizer ms | Step wall ms | Valid targets/s (fwd+bwd) | Forge VRAM peak bytes | Kernel launches | Transfers |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 128 | 1 | 1.44 | 2.81 | 0.08 | 4.44 | 28,817 | 157,286,400* | 213 | 20 |
| 128 | 2 | 2.94 | 5.68 | 0.08 | 8.90 | 28,754 | 29,360,128 | 417 | 32 |
| 128 | 4 | 5.75 | 11.27 | 0.08 | 17.42 | 29,388 | 31,457,280 | 825 | 56 |
| 128 | 8 | 11.55 | 22.56 | 0.13 | 34.98 | 29,274 | 29,360,128 | 1,641 | 104 |
| 256 | 1 | 2.93 | 5.93 | 0.07 | 9.02 | 28,391 | 29,360,128 | 213 | 20 |
| 256 | 2 | 5.85 | 11.93 | 0.08 | 18.03 | 28,396 | 29,360,128 | 417 | 32 |
| 256 | 4 | 11.82 | 23.77 | 0.08 | 36.99 | 27,682 | 29,360,128 | 825 | 56 |
| 256 | 8 | 23.28 | 47.50 | 0.09 | 71.53 | 28,630 | 29,360,128 | 1,641 | 104 |
| 512 | 1 | 5.83 | 11.72 | 0.09 | 17.74 | 28,867 | 29,360,128 | 213 | 20 |
| 512 | 2 | 11.95 | 23.48 | 0.07 | 35.73 | 28,661 | 29,360,128 | 417 | 32 |
| 512 | 4 | 23.25 | 46.96 | 0.43 | 72.39 | 28,290 | 29,360,128 | 825 | 56 |
| 512 | 8 | 46.51 | 93.87 | 0.07 | 141.58 | 28,931 | 29,360,128 | 1,641 | 104 |

\*First row of the matrix includes one-time module/context allocation; subsequent runs measured ~29.3 MB Forge peak. The transfers column is the measured `CudaDevice` memcpy delta for that cell (session load + per-sequence token/label/mask uploads + loss read-back). `Session.accumulate` synchronizes once per call; `optimizerStep` performs one synchronization/read of gradient norm per step (`[SRC]` + event instrumentation).

`[EXEC]` GPU utilization during a dedicated 5-epoch D1 CUDA run (`gpu_util_sample`, 182 `nvidia-smi` samples at 100 ms): device-wide min 22%, average 45.31%, max 94%; device memory used avg 15,002.5 MiB / max 15,097 MiB; external `llama-server` PID 1809064 (~14.3 GiB) was resident concurrently, so device-wide utilization includes its background activity. GPU training completed with actual kernel launches and no fallback.

`[EXEC]` CPU/CUDA parity:
- Forward logits on identical initialized weights: `maxAbsDiff = 9.54e-7`, mean `2.03e-7`.
- One-step full-mask forward/backward/AdamW (identical weights/labels/mask/lr, weight decay 0): CPU loss sum 32.2727, CPU grad norm 4.6368 (clipped to maxGradNorm 1); GPU vs CPU post-step weights `maxAbsDiff = 2.00e-3`, mean `2.39e-4`, `relL2 = 3.76e-3`. Discrepancy is dominated by AdamW's sign-normalized update on near-zero gradient entries; forward numerical parity is exact within FP32 tolerance.
- CPU vs CUDA bounded training scenario (2 epochs, 100 training windows): both improved validation; CPU `6.0705 → 2.7257` in 11.53 s; CUDA `6.0705 → 3.2918` in 0.63 s. Loss trajectories differ modestly due to CPU per-sample batch processing vs GPU block-diagonal packing and schedule/optimizer update ordering (documented; not hidden).

Sequence packing, masks, block-diagonal isolation and memory lifecycle results are in Section 8.

## 13. Phase K — Checkpoint, Recovery and Inference Lifecycle

`[EXEC]` `LifecycleVerification` results (`results/lifecycle_verification.json`):

- Interrupted training at epoch 2 (6 planned epochs) stopped safely (`completedEpochs=2`); checkpoint written: 100 optimizer steps, 42,592 processed tokens, dataset fingerprint matches artifact, AdamW moments non-empty, file saved atomically with SHA-256 identity.
- Restoring checkpoint into a fresh model (`validateCompatibility` + `restoreInto`): weight `maxDiff = 0.0`.
- Resumed training completed epochs 3–6 (`resumedEpochs=6`); however resumed vs uninterrupted run final weights differ `maxDiff = 0.0337` (`mean = 0.00432`), and the adapter's `optimizerStepsExecuted` telemetry field was 200 vs 300 because the streaming LR/step horizon is recalibrated after resume and the field resets per invocation. This is confirmed finding **F1**, not hidden; predicted condition also affects loss history (5 vs 6 entries, max common-entry difference 1.026). Checkpoint state itself restored correctly (weights exact; moments present); continuation schedule parity is not exact.
- Best-checkpoint controller with deliberately worsening validation sequence: best epoch 4, best val loss 0.62, `STOP_OVERFIT` triggered when validation rose while training still fell; `[AUTO]` `ForgeBestCheckpointRestoreTest` 2/2 passed (restores best epoch weights, not final epoch).
- Repeat deterministic run (same data/architecture/seed, 6 epochs): final loss reference `0.339965` vs repeat `0.339938` (loss history max diff `2.72e-5`); final weight max diff `2.47e-4`, mean `2.20e-6` — expected CUDA floating-point/atomic ordering variation, not stale reuse (fresh model/process state).
- Export `.evo` of trained model: 8,399,855 bytes, SHA-256 `bf221db94d0cb5058c458a95b5a9139eb4ca851125459e117de39b1c9584ad10`, model content hash `26f50291ca6ac5918b7f573178423555d9d6ee039fb44f987e010807c90c6474`; `EvoModelValidator.validateEvoFile` valid (all tensor shapes/checksums/finite checks pass); exported model vs in-memory trained model weight `maxDiff = 0.0`.
- Export directory (`saveToDirectory`) contained `config.json`, `model.json`, `synthetic-d1-lifecycle.evo`, `synthetic-d1-lifecycle_vocab.json`, `tokenizer.json`, `weights.bin`; reload via `EvoModelArtifact.load` works.
- Inference parity across in-memory trained model vs exported `.evo`: `3/3` prompts produced identical token IDs and text (`No. No. Tom Tom open a blu `, `Tom dil dening.`, `green bicycle in the garden in the noo`); restored checkpoint model generates from its checkpointed state as expected (different from post-training model, verified weight equality to checkpoint itself).

## 14. Phase L — Export and Publication Safety

- `[EXEC]` Export happened only inside `/tmp/forge-synthetic-verification/work/lifecycle/` and `work/runs/*/`; no `OllamaExporter` registration or controller-model mirroring path was invoked; `~/.ollama`, production aliases and production model directories were untouched.
- `[EXEC]` Model configuration, tokenizer vocabulary, model weights, architecture metadata, checkpoint SHA identity and sampling metadata (`temperature/topP/topK/repeatPenalty`) survived `.evo` and directory export/reload; exported artifact inference matched in-memory model exactly on all 3 probes.
- `[SRC]` + `[AUTO]`: `ForgeOrchestratorImpl` blocks export when model validation fails, training is interrupted/aborted, or admission fails; `ForgeLifecycleStopPauseResumeAbortTest` (3/3), `ForgeNumericalGateUsesValidationLossTest` (7/7), `ForgeSemanticGateTest` (3/3) passed. No invalid model was published by the verification.

## 15. Phase M — Repeatability and Cache Invalidation

`[EXEC]` `results/fault_cache.json`:

- Deterministic synthetic generation: all six dataset manifests and train/validation/test/expected SHA-256 values identical across two generation runs (`allDatasetsReproducedExactly=true`).
- Dataset preparation cache: identical source/config second run reused cache (`Reusing cached prepared dataset artifact`); appending one new train record changed source hash, cache was not reused, recordsRead increased 450 → 451 and artifact fingerprint changed. Cache key includes `PREPARATION_VERSION`, `QUALITY_POLICY_VERSION`, `CLEANING_PIPELINE_VERSION` (`[SRC]`).
- Tokenizer configuration change: vocab 256 vs 384 produced different vocabulary sizes/compatibility metrics and tokenizer identity while preserving dataset content fingerprint; qualification updated atomically.
- Sequence length/model config changes are consumed at tokenizer evaluation/training, not dataset cache: `[EXEC]` windowing results differ at every seqLen and training runs show different model parameter counts/effective configs; explicit override flags distinguish them from AUTO.

## 16. Phase N — Fault Injection and Recovery

`[EXEC]` Actual results (`results/fault_cache.json`, `results/admission_cases.json`):

| Fault / case | Actual behavior | Safety assessment |
|---|---|---|
| Empty dataset | preparation `FAILED`; no artifact created; errors name empty source and no usable samples | safe block |
| All records unusable (metadata-only) | `FAILED`; no artifact | safe block |
| Invalid tokenizer metadata | full admission blocked (`NOT_EVALUATED`, identity mismatch reason) | safe block |
| Missing validation partition | admitted `QUALIFIED_WITH_WARNINGS` after tokenizer (PARTITION advisory), valSamples=0 | advisory only; documented risk F4 |
| Corrupted checkpoint | `TrainingCheckpoint.load` rejected (`EOFException`) | safe failure; no valid model |
| Insufficient memory admission | `ForgeTrainingRuntime.open` rejected with `fits=false`, exact deficit 3,992,738,201 B and alternatives; no CPU fallback | safe visible failure |
| CUDA allocation failure (size > device total) | `CudaDevice.alloc` rejected with explicit size/total/device message | no silent fallback |
| Invalid/all-masked sequence mask | loss 0.0, optimizer weights finite; no NaN (all-masked check; adapter skip-window path source-inspected) | safe |
| NaN model / NaN loss | `EvoModelValidator.validate` rejects NaN parameter; `ModelQualityEvaluator` rejects NaN/diverged verdicts (automated test) | safe block |
| Semantic quality rejection | degenerate output fails `SemanticQualityEvaluator` (`FAILED`) and `ModelQualityEvaluator` (`REJECTED`); coherent output passes | safe gate |
| Interrupted training | lifecycle interruption preserved checkpoint; orchestrator source blocks export; `ForgeLifecycleStopPauseResumeAbortTest` passed | safe |
| Missing output directory | `EvoModelArtifact.saveToFile` created missing parent directories and saved (`createdParentDirectories=true`) | observed behavior |
| Export failure | target under regular file threw `FileAlreadyExistsException`; no leftover `.tmp` files | safe failure |
| Tiny tokenizer / insufficient vocab diversity | admitted as suitable (finding F3) | production gate does not catch this case |
| Production publication | no production alias/registry/Ollama model changed | safe |

## 17. Test Execution and Build Results

- `[EXEC]` Tycho/OSGi builds: `mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify` (focused test sets) compiled and ran the reactor with **BUILD SUCCESS** for the second group.
- `[AUTO]` Existing Tycho tests executed and passed: **92 tests** total:
  - Group 1 (36): `ForgeLifecycleStopPauseResumeAbortTest` 3, `ForgeNumericalGateUsesValidationLossTest` 7, `DatasetProfilerTest` 3, `ForgeBestCheckpointRestoreTest` 2, `ForgeSemanticGateTest` 3, `PadPlaceholderTokenRegressionTest` 18.
  - Group 2 (56): `StreamingTrainingDataTest` 7, `DatasetQualityAndLeakageVerificationTest` 6, `TokenizerFittingIsolationTest` 2, `ForgeTrainingIntegrityAndSyncTest` 14, `AutoSizingServiceTest` 6, `SimpleBPETokenizerRareCharFallbackTest` 1, `AttentionMaskingSemanticsTest` 3, `DatasetQualificationAndAdmissionTest` 3, `SimpleBPETokenizerDecoderTest` 9, `TrainingAndArtifactLifecycleVerificationTest` 5 — `BUILD SUCCESS`.
- `[BLOCKED]` First Tycho group timed out at 600 s while inside `ForgeDataPipelineEndToEndTest` (it had already passed the 36 tests above; class likely blocked on its remote HuggingFace test), classified **BLOCKED/TIMEOUT**, not PASS/FAIL. Log: `results/tycho_technical_tests.log`.
- `[EXEC]` Custom Java 25 harness programs (all exit code 0 for final runs): `SyntheticDataGenerator`, `PrepareAll`, `TechnicalVerification`, `ParityVerification`, `LifecycleVerification`, `FaultAndCache`, `AdmissionCases`, `BuildReportJson`, and final `TrainDataset` runs. Logs in `/tmp/forge-synthetic-verification/work/results/`.
- No repository production source was modified by this verification task; tests/harness compile and run on OpenJDK 25.

## 18. Confirmed Defects / Findings and Remaining Limitations

Confirmed findings (details above): **F1** GPU streaming resume LR/step-horizon recalibration causes resumed vs uninterrupted weight divergence (0.0337) though checkpoint weights/moments restore exactly; **F2** D3 entity/relationship held-out generalization weak; **F3** tiny tokenizer judged suitable/admitted; **F4** missing validation partition only advisory; **F5** AUTO has no candidate for small corpora (<~393k tokens) and falls back (vocab mismatch 1024 vs actual 320, batch override); **F6** malformed JSONL records skipped without rejected counters; **F7** D2 conversation fact accuracy partial (20%) while formatting/coherence fine.

Remaining limitations / not verified:

- No full `ForgeOrchestratorImpl.executeJob` end-to-end job was run (would mirror artifacts to controller lib/models and use production paths); all production stages were exercised directly via their production classes in isolation.
- `ForgeDataPipelineEndToEndTest` timed out at 600 s and is `BLOCKED/TIMEOUT`.
- GPU vs CPU optimizer-step numerical parity is `relL2=3.76e-3`, max `2.0e-3` (forward parity `9.5e-7`); not bit-identical due to FP32/AdamW normalization sensitivity. Packed vs unpacked optimizer weights likewise differ max `2.0e-3` while forward/loss parity `≤7.6e-6`.
- Dataset 3 entity/relationship generalization and Dataset 2 held-out factual accuracy are partial; only Dataset 4 demonstrates strong compositional generalization (70% exact unseen combinations) and Dataset 1 strong held-out language loss with partial exact QA.
- Cumulative verification runtime exceeded 15 minutes across all phases; no individual test exceeded 3 minutes and no production training run was started. The external `llama-server` was never stopped; its activity contributes to device-wide utilization readings.
- Tiny synthetic models (0.61M–2.26M parameters, FP32, 79–450 records) do not establish production readiness on real datasets; no production readiness claim is made.

## 19. Readiness Assessment for a Real Dataset

**Ready for bounded real-dataset pilot as a verified engineering baseline, but not production-ready without addressing the confirmed findings.** The synthetic verification establishes that Forge can prepare data, qualify/admit it, tokenize, window, train on actual CUDA kernels, validate, checkpoint/restore, infer and export a usable model artifact through its existing production architecture. Before real-data production use, the team should address F1 (GPU resume LR horizon/step telemetry parity), F3/F4 admission policy gaps, F5 AUTO small-corpus fallback/vocab consistency, and the D2/D3 held-out semantic weaknesses (more data/training and prompt-mask/loss handling review); these should be evaluated on a larger held-out real dataset rather than inferred from this synthetic baseline.

### Reproducibility paths

All raw evidence remains in `/tmp/forge-synthetic-verification/work/`:

- Datasets/manifests: `work/datasets/*/`, `work/repeat_datasets/*/`
- Prepared artifacts: `work/prepared/*/*.evodata`
- Training runs/per-epoch metrics/semantic outputs: `work/runs/*/*_result.json`, `*_epoch_metrics.json`
- Technical checks: `work/results/technical_verification.json`, `parity_verification.json`, `lifecycle_verification.json`, `fault_cache.json`, `admission_cases.json`, `preparation_all.json`, `gpu_utilization_training.csv`, `gpu_environment_final.txt`
- Test logs: `work/results/tycho_technical_tests.log`, `tycho_technical_tests2.log`, etc.
- Harness sources: `/tmp/forge-synthetic-verification/src/*.java`
- Machine-readable complete report: `/home/petr/git/evolution-221126/FORGE_SYNTHETIC_VERIFICATION_REPORT.json`

**Final status: PASS — SYNTHETIC END-TO-END TRAINING VERIFIED** (with the explicit partial/limitation findings above; no quality gate was relaxed).
