# EVO FORGE — PRETRAINED ADAPTATION IMPLEMENTATION REPORT

**Date:** 2026-12-11  
**Repository:** `/home/petr/git/evolution-221126`  
**Scope:** DeepSeek 6.7B first-class adaptation path, shared `.evodata`, isolated backend, integrated Adaptation Studio, evaluation, persistence and deployment.

---

## 1. Executive summary

Implemented a separate pretrained-model adaptation subsystem inside the Evolution
controller bundle. The existing two scratch Forge paths (`LLMDarwinEngine` and
`ForgeOrchestratorImpl`/`SelfEvoForgingServiceImpl`) are unchanged and do not depend on
the adaptation code. The native EVO model, `EvoLlmTrainer`, `GpuTrainingAdapter`,
`SimpleBPETokenizer` and `.evo` format are preserved.

The implementation provides:

- explicit `AUTO` / `TRAIN_FROM_SCRATCH` / `PRETRAINED_ADAPTATION` detection;
- safe structural inspection of Hugging Face models (config, safetensors headers,
  tokenizer, precision, shards, license, remote-code hash);
- a structured compatibility report with truthful capability statuses;
- shared `DatasetPreparationService` reuse and backward-compatible `.evodata`
  adaptation metadata;
- role/tool-preserving records in the streaming path;
- an isolated, managed Python worker for CPT, SFT, LoRA, checkpoint/resume, evaluation
  and adapter/merged export;
- persistent job state, restart recovery and structured events;
- an integrated Adaptation Studio with Model, Dataset, Strategy, Training Control,
  Evaluation, Decisions and Deployment workspaces;
- Java-side executable evaluation enrichment and lineage;
- optional GGUF conversion and Ollama/ENR registration.

The first real experiment used `deepseek-coder-6.7b-base` with LoRA (rank 8) and the
shared `.evodata` pipeline. It produced real adapter tensors, checkpoints and a real
baseline/adapted comparison. The SFT adapter was merged, converted to a 13.5 GB BF16
GGUF with llama.cpp, registered in Ollama as `deepseek-coder-6.7b-base-adapted`, and
loaded for a real inference smoke test. The smoke output was repetitive after the
two-step experiment; the deployment plumbing is verified, quality improvement is not
claimed.

---

## 2. Architectural boundary

```
Evolution controller bundle
  eu.kalafatic.evolution.controller.adaptation.*
    detect, data, backend, orchestration, evaluation, registry

Existing Forge bundles (unchanged dependency direction)
  forge.data / forge.model / forge.trainer / forge.controller
```

`forge.controller` cannot depend on the Evolution controller (circular), so the
adaptation implementation lives in the Evolution controller. It can use
`ForgeSessionManager`, `ResourceManager`, the HTTP server and all Forge APIs.

The scratch trainer has no import of any `adaptation` package.

---

## 3. New components

### 3.1 Detection and inspection

- `TrainingMode`
- `TrainingModeDetector`
- `CapabilityStatus`
- `Compatibility`
- `ModelFormat`
- `ArchitectureType`
- `TokenizerIdentity`
- `HardwareEstimate`
- `ModelCompatibilityReport`
- `PretrainedModelInspector`
- `AdaptationMemoryEstimator`

`PretrainedModelInspector` reads actual artifacts:

- `config.json` for architecture/model type/dimensions;
- safetensors index/shards and headers for tensor count, dtype and exact parameter
  count;
- `tokenizer.json` / `tokenizer.model` / `tokenizer_config.json` for tokenizer identity,
  vocab, special tokens and chat-template presence;
- remote-code files and hashes;
- license file;
- shard sizes and a checksum note.

It never executes model-supplied Python. It never infers compatibility from a directory
name.

### 3.2 Data compatibility

- `AdaptationDatasetInfo`
- `AdaptationDatasetReader`

The reader is a bounded, role-preserving reader for `.evodata` (`data.jsonl`,
`val_data.jsonl`). It parses `messages`, `conversationId`, roles, tool-call metadata,
language/category/metadata and source/quality/hash.

The shared data pipeline was extended backward-compatibly:

- `EvoDatasetArtifact` supports an optional top-level `"adaptation"` object.
- `DatasetPreparationContext` accepts optional adaptation metadata.
- `DatasetPreparationService` writes it to the artifact/cache, and includes it in the
  cache key.
- `DatasetPreparationService` rejects a Hugging Face model directory as a dataset
  source.
- `NormalizedSample` serializes optional `language`, `category`, `metadata`, tool
  message fields.
- `NormalizedMessage` supports optional `name`, `tool_call_id`, `tool_calls`.
- `StreamingTrainingData.parseLine` and therefore `StreamingNormalizedData` preserve
  `messages`/`conversationId` and message metadata. This fixes the audit defect while
  preserving the existing role-delimited text behavior.

### 3.3 Backend and lifecycle

- `AdaptationBackend`
- `BackendCapabilities`
- `AdaptationBackendLocator`
- `ProcessAdaptationBackend`
- `AdaptationState`
- `AdaptationJob`
- `AdaptationJobStore`
- `AdaptationOrchestrator`

The worker is one managed process per operation. It uses a job directory:

`request.json`, `status.json` (atomic), `events.jsonl`, `result.json`,
`worker.stdout.log`, `worker.stderr.log`, `checkpoints/`, `adapter/`, `merged/`,
`gguf/`, `evaluation/`, `lineage.json`.

Pause writes `pause.request` and sends SIGTERM; the worker checkpoints and exits
`PAUSED`. Cancel writes `cancel.request`, sends SIGTERM, then kills the process tree.
No worker is started at application startup.

### 3.4 Evaluation and lineage

- `AdaptationEvaluationService`
- `AdaptationExperimentStore`
- `AdaptationGgufExporter`

The evaluation service adds executable Java compilation checks, degeneration/repetition
signals, latency and category summaries to the worker's real baseline/adapted outputs.
It sets a `criticalRegression` flag. It does not fabricate a semantic score.

The experiment store records model/tokenizer/dataset identity, backend versions,
hyperparameters, checkpoints, adapter/merged/GGUF paths, evaluation and promotion.

### 3.5 UI

- `adaptation.html` inside the controller orchestration resources.
- A `Adaptation Studio` button in `forge.html`.
- Seven workspaces with real HTTP endpoints.
- Backend capability/status badges.
- QLoRA disabled unless the real 4-bit probe passes.
- Live job/metrics/events, pause/resume/cancel/evaluate/export/promote/register.
- Deployment workspace with activation status, current/previous model and a reason field;
  **Activate (health + smoke test)** and **Rollback to previous** controls.

### 3.6 Isolated worker

`evo_forge_adaptation_worker.py`:

- capabilities probe (Python/torch/CUDA/transformers/peft/trl/bitsandbytes, real GPU
  matmul, real 4-bit probe);
- safe model/tokenizer inspection;
- `.evodata` direct read;
- CPT (causal LM, document boundaries/EOS);
- SFT (explicit `plain_completion` or chat-template `deepseek_chat`, prompt masking);
- LoRA, optional QLoRA only if probe passes;
- checkpoint/optimizer/tokenizer persistence and resume;
- pause/cancel signal handling;
- baseline/adapted evaluation using sampled decoding with a repetition penalty and a fixed
  seed, recording EOS termination;
- adapter and merged export.

### 3.7 Deployment lifecycle

- `DeploymentRegistry` — persistent, append-only `deployments.json` with current, previous
  and bounded history. Activation is explicit; it never overwrites the original weights.
- `DeploymentService` — health-gated activation and rollback state machine with an
  injectable `SmokeTester`; a failed verification records `ACTIVATION_FAILED` and leaves
  the active deployment unchanged.
- `OllamaSmokeTester` — live `api/generate` smoke test (model present + real response).
- `AdaptationOrchestrator.activate/rollback/deploymentStatus` — requires an `APPROVE`
  promotion decision and a `REGISTERED:` model; rollback re-verifies the previous target.
- HTTP: `GET /adaptation/deployment`, `POST /adaptation/jobs/{id}/activate`,
  `POST /adaptation/deployment/rollback`.

---

## 4. Modified components

| File | Change |
|---|---|
| `eu.kalafatic.evolution.controller/META-INF/MANIFEST.MF` | Export adaptation packages. |
| `EvolutionServer.java` | Adaptation routes (`/adaptation/*`, `/adaptation.html`). |
| `forge.html` | Adaptation Studio link, port/session persistence. |
| `adaptation.html` | New complete studio UI (seven workspaces + activation/rollback controls). |
| `evo_forge_adaptation_worker.py` | New worker; sampled reproducible generation, EOS termination recording, evaluation directory creation. |
| `AdaptationOrchestrator.java` | New deployment lifecycle (`activate`/`rollback`/`deploymentStatus`); registration Modelfile now sets `temperature 0.7`, `top_p 0.9`, `repeat_penalty 1.15`. |
| `DeploymentRegistry.java` | New persistent deployment history and current/previous identity. |
| `DeploymentService.java` | New health-gated activation/rollback state machine. |
| `OllamaSmokeTester.java` | New live inference smoke test. |
| `requirements-adaptation.txt`, `README.md` | Runtime/worker documentation. |
| `EvoDatasetArtifact.java` | Optional adaptation metadata read/write. |
| `DatasetPreparationContext.java` | Optional adaptation metadata. |
| `DatasetPreparationService.java` | Write metadata, cache key, model-dir rejection. |
| `NormalizedSample.java` | Serialize language/category/metadata and tool message fields. |
| `NormalizedMessage.java` | Optional tool/name fields. |
| `StreamingTrainingData.java` | Preserve messages/conversation id/metadata. |
| `ForgeSessionManager.java` | Fix LR precision loss (`0.00123`→`0.0012`) and make an active-trainer registration authoritative for `getActiveTrainingSessionId()` (a diagnostic trainer was previously invisible, allowing GPU diagnostics to run during training). |
| `EvoLlmTrainer.java` | Apply the configured `targetLossThreshold` after a completed epoch and stop with `EARLY_STOPPING_CRITERIA`; previously it was stored but never evaluated. |
| `EvoLlmTrainer.java` | Pass `Double.NaN` to `TrainingController.observe` when validation is the `-1` "not measured" sentinel. Previously `-1` became the best criterion and every later epoch falsely triggered `RECOVER_DIVERGED`, halving the LR multiplier to its floor. |
| `EvoLlmTrainer.java` | Calibrate the streaming LR horizon after the first epoch (`steps/epoch × remaining epochs`) and use `initialLr` until then. Previously `computeScheduledLr(step, step, 0)` always yielded `progress=1`, pinning every streaming step to `minLr`. |
| `TrainingController.java` | Measure "training still falling" against the previous best train loss before updating `bestTrainLoss`. Previously the update happened first, making `trainLoss < bestTrainLoss - minDelta` unsatisfiable, so overfitting early-stopping could never fire. |
| `LLMDarwinEngine.java` | Honor an explicitly configured epoch count in AUTO via `resolveEffectiveEpochs`; previously AUTO always overwrote the Settings epoch count, so a 10-epoch configuration ran 1 epoch. |
| `EvoLlmTrainer.java` | Streaming telemetry reports calibrated total steps/tokens instead of `optStep`/`lastProcessedTokens`; total tokens count trainable target tokens, matching the processed-token counter. |
| `ForgeSettingsDialog.java` | Forward `epochsExplicitlySet` to the session UI state, mark Quick/Small presets explicit, and show an AUTO epoch hint. |
| `GpuTrainingAdapter.java` | Refresh AdamW moments and optimizer-step count from the live session before a checkpoint capture; previously mid-run/epoch checkpoints recorded `steps=0` and zero moments. |
| `SuccessiveHalvingSearch.java` | Carry per-candidate `durationMs`; the autonomous winner no longer reports a 0 ms training duration. |
| `StreamingTrainingData.java` | Add `countWindows()`; the refinement workload estimate now uses the exact overlapping-window count instead of `tokens/seqLen` (which was ~3× low). |
| `LLMDarwinEngine.java` | Use the exact window count for the step estimate; propagate winner duration; distinguish numerical PASS from semantic quality; remove the automatic `git add .` staging. |
| `GpuTrainingAdapter.java` | Streaming GPU training now downloads the final/best weights and calls `restoreWeights(flat)`, so the exported artifact is the trained model (previously the refinement was discarded at export). |
| `LLMDarwinEngine.java` | Export-parity gate: reload the `.evo` and compare every tensor to the trained host model; a mismatch forces validation FAILED and blocks the `evo` alias. |
| `LLMDarwinEngine.java` | Semantic gate: reject a repeated 4-gram phrase loop (the exact failure mode of the 19h run); exposed as `isGenerationAcceptable` for positive/negative tests. |

No existing scratch trainer or model-format class was rewritten. The `EvoLlmTrainer` change
is additive and only active when early stopping is explicitly enabled, so default scratch
training behavior is unchanged.

---

## 5. External dependencies

Dedicated runtime under `~/.evo/forge-adaptation/venv`:

- Python 3.12.3
- PyTorch 2.9.1+cu128
- transformers 4.52.4
- accelerate 1.8.1
- datasets 3.6.0
- safetensors 0.5.3
- sentencepiece 0.2.0
- tokenizers 0.21.2
- huggingface_hub 0.33.1
- peft 0.16.0
- trl 0.19.1
- bitsandbytes 0.47.0
- psutil

The existing `ai_env` (torch 2.7.1+cu126) was not modified.

The Python runtime is optional at EVO startup. If absent, adaptation reports
`BACKEND_UNAVAILABLE`.

---

## 6. Data format guarantees

- `.evodata` major format remains `1`; `formatVersion` remains `1.1`.
- Existing artifacts load and train with the scratch trainer.
- Adaptation metadata is optional and ignored by scratch code.
- No DeepSeek token IDs are stored in `.evodata`; the worker tokenizes raw text/messages
  with the model tokenizer.
- A dataset declaring `SimpleBPETokenizer` is re-tokenized, never reused by ID; the job
  records a warning.
- A declared tokenizer hash mismatch is reported for verification.
- A Hugging Face model directory is not accepted as training data.

---

## 7. Hardware/resource behavior

- Dynamic GPU inspection reuses `NvidiaSmiGpuVramInspector`.
- Host RAM/JVM pressure reuses `MemoryAdmissionService`.
- New adaptation estimator accounts for full FT, LoRA, QLoRA and MoE differently.
- Full fine-tuning is marked unsupported for the 6.7B model on 16 GB VRAM.
- LoRA bf16 is attempted; the job records free VRAM and estimates.
- QLoRA is advertised only when the worker's real 4-bit probe passes. On the tested
  runtime `bitsandbytes==0.47.0` is present but the 4-bit probe fails, so QLoRA is
  reported unavailable.
- CPU fallback is possible but not presented as practical for 6.7B full training.

### 7.1 Training-configuration truthfulness

The Live Training Control Center showed a 10-epoch configuration while the run reported
`EPOCH 1 / 1`. Root cause: `LLMDarwinEngine` ignored `uiState.epochs` whenever AUTO sizing
was active, even though the Settings UI states that Model-Auto controls the architecture
only and that epochs remain user-controlled. The trainer/telemetry itself was correct
(verified by `ForgeTelemetryEpochTotalsTest` for a 3-epoch run).

Fix: `resolveEffectiveEpochs` honors an explicit epoch choice in AUTO, while AUTO still
derives epochs when the user did not override. The dialog now forwards
`epochsExplicitlySet`, marks Quick/Small presets explicit, and shows an AUTO hint. The
streaming path now reports calibrated total steps/tokens instead of the current step, and
total tokens count trainable target tokens consistently with the processed counter.

---

## 8. Security

- Model-supplied Python is never executed by Java inspection.
- `trust_remote_code` defaults off; the 6.7B target does not need it.
- Remote-code models require explicit approval and hashes are reported.
- Worker environment is sanitized (no EVO/TRYST/cloud tokens).
- Worker working directory is the job directory.
- Original model directory is never written.
- GGUF is reported inference-only for training.
- No Git operations from the worker.

---

## 9. Known limitations

- QLoRA is not verified on this GPU/runtime (4-bit probe fails).
- Full fine-tuning of 6.7B on 16 GB is not feasible.
- DeepSeek V2 Lite MoE is inspected as `PARTIALLY_COMPATIBLE` but was not trained in
  the first experiment; LoRA/QLoRA for MoE remains `NOT_VERIFIED`.
- The 6.7B base model has no chat template; SFT requires the explicit
  `plain_completion` format or a user-provided verified template.
- GGUF conversion requires llama.cpp's converter and is optional; the real SFT adapter
  was converted to a 13.5 GB BF16 GGUF and registered in Ollama.
- Repetition in earlier outputs was traced to greedy decoding; the worker and registration
  now use sampled decoding with a repetition penalty. Training/data remain too small to
  demonstrate domain improvement.
- The first experiment is a correctness experiment, not a production-quality domain
  adaptation; two optimizer steps cannot prove measurable domain improvement.
- UI browser automation is not available in the headless test harness; resource contracts,
  HTTP endpoint integration tests and SWT-adjacent tests are used. A manual acceptance
  procedure is provided in `FORGE_ADAPTATION_UI_GUIDE.md`.
- Deployment activation/rollback manages EVO's deployment registry and verifies Ollama
  inference; it does not hot-swap a running external process's selected model. The active
  identity is consumed by EVO/ENR.

---

## 10. Verification status

See `FORGE_ADAPTATION_TEST_REPORT.md` and
`FORGE_DEEPSEEK_EXPERIMENT_REPORT.md` for executed commands and evidence. No result is
reported as PASS unless the test was actually executed.
