# EVO FORGE — PRETRAINED LLM ADAPTATION DESIGN

**Date:** 2026-12-11  
**Status:** Design baseline for implementation  
**Depends on:** `FORGE_ADAPTATION_ARCHITECTURE_AUDIT.md`

---

## 1. Design objective

Add a pretrained-model adaptation path to Forge without changing the two existing
scratch-training paths, the native EVO model format, or `SimpleBPETokenizer`.

The design separates four concerns:

1. **Shared preparation** — import, normalize, deduplicate, classify and package data
   into a backward-compatible `.evodata`.
2. **Adaptation orchestration** — detection, model inspection, compatibility, job state,
   persistence, resource admission, monitoring, evaluation, promotion and registration.
3. **Isolated backend** — a managed Python worker that owns Hugging Face model loading,
   the original tokenizer, CPT/SFT/LoRA/QLoRA training, optimizer state, checkpoints and
   adapter/merged export.
4. **Adaptation Studio** — a complete UI surface inside the existing Forge page/dialog.

The scratch trainer (`EvoLlmTrainer`, `GpuTrainingAdapter`, `SimpleBPETokenizer`) must
never import adaptation code.

---

## 2. Package boundaries

All adaptation code lives under:

```text
eu.kalafatic.evolution.controller
  eu.kalafatic.evolution.controller.adaptation.backend
  eu.kalafatic.evolution.controller.adaptation.data
  eu.kalafatic.evolution.controller.adaptation.detect
  eu.kalafatic.evolution.controller.adaptation.evaluation
  eu.kalafatic.evolution.controller.adaptation.orchestration
  eu.kalafatic.evolution.controller.adaptation.registry
```

The implementation lives in the Evolution controller bundle because it must use
`ForgeSessionManager`, `ResourceManager` and the existing HTTP server. The controller
already depends on `forge.data`, `forge.model`, `forge.trainer` and `forge.controller`.
`forge.controller` must not depend on the Evolution controller (that would be circular);
the scratch Forge bundles gain no dependency on adaptation packages.

The worker is a resource tree, not a JVM dependency:

```text
eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/adaptation/
  evo_forge_adaptation_worker.py
  requirements-adaptation.txt
  README.md
```

The worker is not started by the Eclipse application. It is started only by an explicit
adaptation job.

---

## 3. Core interfaces

### 3.1 Detection

```java
enum TrainingMode { AUTO, TRAIN_FROM_SCRATCH, PRETRAINED_ADAPTATION }

final class TrainingModeDetector {
    DetectionResult detect(String modelPath, List<String> datasetPaths, boolean explicitAdaptation);
}
```

`DetectionResult` contains the resolved mode, reason, whether confirmation is required,
and the optional `ForgeTarget` / pretrained descriptor.

### 3.2 Model inspection

```java
final class PretrainedModelInspector {
    ModelCompatibilityReport inspect(Path modelPath);
}

final class ModelCompatibilityReport {
    String modelId, modelFamily, architecture, architectureType, modelFormat;
    long parameterCount;
    String precision, quantization;
    TokenizerIdentity tokenizer;
    boolean chatTemplateAvailable;
    Map<String, CapabilityStatus> objectives;    // CPT, SFT, LoRA, QLoRA, FULL_FT
    HardwareEstimate hardware;
    List<String> securityWarnings, limitations;
    Compatibility overallCompatibility;
}
```

`CapabilityStatus` is one of `SUPPORTED`, `UNSUPPORTED`, `REQUIRES_CONFIGURATION`,
`NOT_VERIFIED`.

Inspection is split into:

- **Java structural inspection** (safe, no model-supplied code):
  `config.json`, `model.safetensors.index.json`, safetensors headers, tokenizer files,
  dtype, shards, parameter count, license, hashes, `architectures`/`model_type`.
- **Backend tokenizer probe** (optional, authoritative):
  `AutoTokenizer`, chat template, special tokens, encode/decode round-trip.
- **Backend capability probe** (optional, authoritative):
  torch/CUDA, sm_120, bf16, PEFT, TRL, bitsandbytes, QLoRA.

A report is never `COMPATIBLE` for a method whose backend capability probe has not passed.

### 3.3 Adaptation backend

```java
interface AdaptationBackend {
    BackendCapabilities capabilities();
    void inspect(InspectionRequest request, Path jobDir) throws Exception;
    void train(AdaptationRequest request, Path jobDir) throws Exception;
    void resume(AdaptationRequest request, Path jobDir) throws Exception;
    void pause(long timeoutMs);
    void cancel(long timeoutMs);
    void evaluate(EvaluationRequest request, Path jobDir) throws Exception;
    void export(ExportRequest request, Path jobDir) throws Exception;
}
```

The Java-side `ProcessAdaptationBackend` starts a managed worker process per operation.
The worker communicates through a job directory:

```text
<jobDir>/
  request.json
  status.json            # atomic, current phase/metrics/pid
  events.jsonl           # append-only structured events
  result.json            # terminal result
  train.log / stderr.log
  checkpoints/
    checkpoint-<step>/
  adapter/
  merged/
  evaluation/
```

This is a versioned, structured protocol. It avoids hidden stdin/stdout state and makes
crash recovery inspectable.

### 3.4 Orchestration

```java
final class AdaptationOrchestrator {
    AdaptationJob create(CreateRequest request);
    void start(String jobId);
    void pause(String jobId);
    void resume(String jobId);
    void cancel(String jobId);
    void evaluate(String jobId);
    void export(String jobId);
    AdaptationJob status(String jobId);
    List<AdaptationJob> list();
    void recoverAfterRestart();
}
```

One active adaptation job per Forge session. The orchestrator owns the process, admission,
state transitions and persistence. It feeds `ForgeSessionManager.TrainingTelemetry` for
the existing monitor.

### 3.5 Persistence

```java
final class AdaptationJobStore {
    void save(AdaptationJob job);       // atomic temp + rename
    AdaptationJob load(String jobId);
    List<AdaptationJob> list();
    List<String> incomplete();
}
```

Root: `ResourceManager` `FORGE_OUTPUT/adaptation` when available; otherwise
`~/.evo/forge-adaptation/jobs`. Never the process working directory.

### 3.6 Evaluation

```java
final class AdaptationEvaluationService {
    EvaluationReport evaluate(EvaluationRequest request);
    ComparisonReport compare(EvaluationReport baseline, EvaluationReport adapted);
}
```

Evaluation is backend-driven for generation, Java-driven for orchestration and
comparison. It uses fixed prompts, identical generation parameters, held-out `.evodata`
perplexity, `ModelQualityEvaluator` degeneration checks and executable Java compilation
checks where applicable.

### 3.7 Registry/promotion

```java
final class AdaptationExperimentStore {
    void record(AdaptationExperiment experiment);
    AdaptationExperiment load(String experimentId);
    List<AdaptationExperiment> list();
}

final class PromotionService {
    PromotionDecision evaluate(AdaptationJob job, ComparisonReport comparison);
    void promote(String jobId, String decision, String actor, String reason);
}
```

Promotion is explicit or policy-based and auditable. No automatic promotion on worse
results. Original model remains untouched.

---

## 4. Detection rules

1. **Explicit model path** wins over heuristics.
2. If the model path is blank and no adaptation is requested → `TRAIN_FROM_SCRATCH`.
3. If the path is an EVO `.evo` / EVO workspace → existing EVO continuation
   (`TRAIN_FROM_SCRATCH`/`FROM_EVO_MODEL`), not general adaptation.
4. A Hugging Face model directory is recognized only when:
   - `config.json` parses and has `architectures`/`model_type`;
   - a `model.safetensors.index.json` or at least one `*.safetensors` exists;
   - a tokenizer (`tokenizer.json`, `tokenizer.model`, or `tokenizer_config.json` with
     a loadable tokenizer) exists.
5. GGUF is recognized but reported `GGUF_INFERENCE_ONLY`; adaptation is `INCOMPATIBLE`.
6. A directory containing both model artifacts and training data requires confirmation;
   Forge never silently treats a model directory as a dataset.
7. A model directory selected in the dataset table is rejected with a clear message; the
   model path must be a separate field.
8. `AUTO` proposes a mode; the resolved mode is displayed before an expensive start.

---

## 5. `.evodata` contract

Format major version remains `1`. `formatVersion` remains `1.1` (or `1.2` only if a
minor bump is needed; old loaders accept major `1`).

Existing fields are unchanged. New optional top-level object:

```json
"adaptation": {
  "datasetType": "CAUSAL_TEXT|SOURCE_CODE|CHAT_CONVERSATION|INSTRUCTION_RESPONSE|QUESTION_ANSWER|TOOL_INTERACTION|MIXED",
  "objective": "CPT|SFT|CPT_AND_SFT",
  "tokenizer": {
    "family": "deepseek",
    "modelId": "...",
    "revision": "...",
    "type": "LlamaTokenizerFast",
    "vocabSize": 32256,
    "specialTokens": [],
    "tokenizerHash": "sha256:...",
    "chatTemplatePresent": false,
    "chatTemplateHash": null
  },
  "sequence": { "maxSeqLen": 512, "boundaryPolicy": "DOCUMENT|TURN", "packing": false },
  "lossMasking": "NONE|RESPONSE_ONLY|ROLE_AWARE",
  "partitions": ["train", "validation"],
  "provenance": { "sources": [], "preparedBy": "FORGE", "createdAt": "..." },
  "qualityMetrics": { "records": 0, "duplicates": 0, "rejected": 0 },
  "sourceChecksums": [ { "path": "...", "sha256": "..." } ],
  "modelChecksums": [ { "path": "...", "sha256": "..." } ]
}
```

Per-record optional fields:

- `messages` (already supported; role/content/messageId/parentMessageId)
- `tool_calls`, `tool_call_id`, `name`
- `partition`, `language`, `category`, `metadata`

Raw text and roles are stored; DeepSeek token IDs are not stored. Tokenization is done
by the backend with the original tokenizer.

Compatibility:

- Old artifacts load and train with the scratch trainer.
- The scratch trainer ignores `adaptation`.
- The scratch `tokenizer` identity check remains unchanged.
- Adaptation rejects a declared tokenizer that is not the model tokenizer.
- Writes are new artifacts; existing datasets are never overwritten.

---

## 6. Conversation preservation

The audit found that `StreamingTrainingData.parseLine` and `StreamingNormalizedData`
drop `messages` and `conversationId`. The implementation adds a dedicated
`AdaptationDatasetReader` that parses the same `.evodata` entries and preserves:

- `conversationId`
- `messages` with role/content/messageId/parentMessageId
- tool calls/results
- sample type/source/quality/hash

The shared scratch streaming behavior is not silently changed. If the shared parser is
extended later, its scratch behavior must be regression-tested separately.

The adaptation reader is bounded: it streams line by line, never loads the full archive
into heap, and supports train/validation entries.

---

## 7. Tokenization and sample building

`AdaptationSampleBuilder`:

- obtains token IDs only from the backend's authoritative `AutoTokenizer`;
- uses the model's chat template when available;
- for a base model without a template, requires an explicit configured format
  (`REQUIRES_CONFIGURATION` if absent);
- for CPT: document boundaries, EOS between documents, no silent cross-document packing;
- for SFT: role-aware formatting and response-only label masking;
- validates EOS/turn boundaries;
- rejects malformed records and reports counts/reasons;
- never uses `SimpleBPETokenizer`.

The backend reads the `.evodata` archive directly (`zipfile` + `json`) or a Java-produced
temporary JSONL. Preferred: direct `.evodata` read, so Java remains the preparation
authority and no second pipeline is introduced.

---

## 8. Backend protocol and lifecycle

### 8.1 Worker invocation

```text
<venv>/bin/python <bundle-resource>/evo_forge_adaptation_worker.py \
  --job-dir <jobDir> \
  --operation train \
  --request <jobDir>/request.json
```

The worker writes `status.json` atomically and appends `events.jsonl`.

Status schema:

```json
{
  "protocol": 1,
  "state": "READY|RUNNING|PAUSED|COMPLETED|FAILED|CANCELLED",
  "phase": "LOADING_MODEL|TRAINING|CHECKPOINTING|EVALUATING|EXPORTING",
  "pid": 1234,
  "step": 10,
  "totalSteps": 100,
  "epoch": 1.0,
  "loss": 2.31,
  "valLoss": 2.5,
  "learningRate": 0.0002,
  "gradNorm": 0.8,
  "tokensPerSec": 1234.5,
  "vramUsedBytes": 0,
  "ramUsedBytes": 0,
  "checkpoint": "checkpoints/checkpoint-10",
  "message": "...",
  "updatedAt": 0
}
```

### 8.2 Handshake/health

Worker writes `READY` with Python/torch/transformers/peft/trl versions, GPU name,
compute capability, CUDA version, bf16 and QLoRA capability. Java requires `protocol=1`
and a `READY` state within the timeout. Missing packages or no sm_120 support produce a
structured `BACKEND_UNAVAILABLE`/`INCOMPATIBLE` result.

### 8.3 Pause/resume/cancel

- Pause: Java writes a `pause.request` file or sends SIGTERM; worker catches SIGTERM,
  checkpoints, writes `PAUSED`, exits. Java waits for exit and verifies the checkpoint.
- Resume: new worker process with `--operation resume`, same job dir, loads the latest
  valid checkpoint, verifies model/tokenizer/dataset identity.
- Cancel: Java sends SIGTERM, waits, then kills the process tree. Last valid checkpoint
  remains; state `CANCELLED`.
- No hidden process: Java tracks `ProcessHandle`, descendants, and kills on completion,
  cancellation, timeout and JVM shutdown.

### 8.4 Worker capabilities and security

- No `trust_remote_code` for the 6.7B dense Llama target.
- V2 Lite requires explicit opt-in, a pinned/hashed remote-code file and a warning.
- Sanitized environment; no EVO/TRYST/AWS/GitHub tokens.
- Working directory is the job dir.
- Original model directory is read-only from the worker's perspective; output goes to
  `jobDir/adapter` or `jobDir/merged`.

---

## 9. Job state machine

Legal transitions:

```text
CREATED → VALIDATING_INPUT → INSPECTING_MODEL → ASSESSING_COMPATIBILITY
 → PREPARING_DATA → ASSESSING_RESOURCES
 → WAITING_FOR_RESOURCES → INITIALIZING_BACKEND
 → TRAINING ⇄ CHECKPOINTING
 → PAUSED → TRAINING
 → EVALUATING → EXPORTING → REGISTERING → COMPLETED
```

Failure/terminal:

```text
FAILED, CANCELLED, INCOMPATIBLE, BACKEND_UNAVAILABLE, INSUFFICIENT_RESOURCES,
RECOVERABLE_FAILURE
```

Rules:

- Each transition is persisted with reason/evidence.
- `PAUSED` requires a verified checkpoint on disk.
- A job is never `RUNNING` when its worker PID is dead.
- On restart, `RUNNING`/`TRAINING`/`CHECKPOINTING` becomes `RECOVERABLE_FAILURE` or
  `INTERRUPTED`, with checkpoint references preserved.
- Resume validates checkpoint identity (model hash, tokenizer hash, dataset fingerprint).

---

## 10. Resource management

- Dynamic GPU discovery via `NvidiaSmiGpuVramInspector` / `GpuVramSnapshot`.
- Host RAM via `MemoryAdmissionService`.
- New `AdaptationMemoryEstimator`:
  - actual model bytes from safetensors headers;
  - full FT: weights + master + gradients + AdamW + activations;
  - LoRA: base + adapter + adapter optimizer + activations;
  - QLoRA: quantized base + dequant workspace + adapter + activations;
  - MoE: expert storage + routing workspace; confidence level.
- `GPU_UNAVAILABLE`, `INSUFFICIENT_VRAM`, `INSUFFICIENT_SYSTEM_RAM`,
  `CUDA_ALLOCATION_FAILED` map to `ForgeDiagnostic`/`ForgeRecoveryAction`.
- Existing ENR/Ollama GPU processes are identified from `GpuProcessInfo`; unload only via
  authorized `OllamaService`/ENR calls; re-inspect and verify free VRAM before training.
- Never kill unrelated processes.
- CPU fallback is offered only with an honest wall-clock estimate; it is not presented
  as practical for 6.7B/15.7B full training.

---

## 11. UI architecture

Add `adaptation.html` under the controller orchestration resources and a
`FORGE ADAPTATION` tab/button in `forge.html`. `ForgePage` already exposes
`forgeAction`, `browseDirectory`, `browseFile` and `logFunction`; reuse them.

The page has seven workspaces:

1. Model
2. Dataset
3. Strategy Studio
4. Training Control
5. Evaluation
6. Decisions
7. Deployment

Backend endpoints (new, under `/adaptation/...`):

```text
GET  /adaptation/health
GET  /adaptation/models?path=...
POST /adaptation/inspect
POST /adaptation/datasets/prepare
POST /adaptation/jobs
GET  /adaptation/jobs
GET  /adaptation/jobs/{id}
POST /adaptation/jobs/{id}/start
POST /adaptation/jobs/{id}/pause
POST /adaptation/jobs/{id}/resume
POST /adaptation/jobs/{id}/cancel
POST /adaptation/jobs/{id}/evaluate
POST /adaptation/jobs/{id}/export
POST /adaptation/jobs/{id}/promote
POST /adaptation/jobs/{id}/register
GET  /adaptation/jobs/{id}/events
GET  /adaptation/jobs/{id}/comparison
```

All responses are JSON; no HTML fragment fabrication. The existing Forge HTTP server and
session identity are reused. `ForgeSessionManager` receives telemetry updates so the
existing monitor graphs work.

The UI must not expose QLoRA/full-FT when the compatibility report says unsupported; it
must show the reason and the available actions.

---

## 12. Evaluation design

Fixed suite categories:

- general language;
- Java 25;
- Eclipse RCP;
- OSGi;
- MCP;
- EVO architecture;
- code completion;
- debugging;
- instruction following.

For each prompt record: exact text, tokenizer, generation parameters, precision, model
identity, output, latency, VRAM, timestamp and evaluator version.

Objective checks:

- Java code compilation via `javax.tools.JavaCompiler`;
- deterministic expected tokens/structures where valid;
- held-out perplexity/loss;
- `ModelQualityEvaluator` degeneration;
- general capability retention prompts.

`ComparisonReport` lists each category, baseline/adapted values, delta, verdict
(`IMPROVED`, `STABLE`, `REGRESSION`, `NOT_MEASURED`) and evidence. No aggregate score
hides a category regression.

Promotion requires:

- checkpoint integrity;
- inference smoke test;
- completed evaluation;
- no critical regression;
- compatibility verified;
- explicit user approval or an auditable policy.

---

## 13. Export and ENR

- Adapter-only: `adapter_model.safetensors`, `adapter_config.json`, tokenizer files,
  lineage JSON.
- Merged: new directory; never the original.
- GGUF: llama.cpp `convert_hf_to_gguf.py` + `llama-quantize`; verify with `llama-cli`.
- Ollama: `OllamaService.createModel(...)` with a Modelfile.
- ENR: `.gguf`/`llama-cpp:` discovery or Ollama; verify real inference.
- The existing EVO `GGUFValidator` is not used for DeepSeek V2; use llama.cpp load and
  generation.
- Registration success is not quality proof.

---

## 14. Error handling and diagnostics

Every error carries:

- category (`INCOMPATIBLE`, `BACKEND_UNAVAILABLE`, `INSUFFICIENT_RESOURCES`,
  `DATA_ERROR`, `TRAINING_ERROR`, `EVALUATION_ERROR`, `EXPORT_ERROR`, `SECURITY`);
- what was detected;
- why it matters;
- evidence (file/measurement);
- available actions;
- expected consequences.

No silent fallback to scratch training for a pretrained model. No fabricated metrics.
No UI-only success. No promotion without evidence.

---

## 15. Security

- Verify model/tokenizer/config checksums.
- Validate input paths; reject path traversal.
- Do not execute model-supplied code implicitly.
- `trust_remote_code` is explicit and hashed; default `false`.
- Sanitized worker environment.
- Job dir permissions; no secrets in logs.
- Original weights immutable; verify checksums after training.
- No Git operations by the worker.
- No destructive cleanup.

---

## 16. Test architecture

- Unit: detection, inspection, compatibility, classification, conversation preservation,
  masking, boundaries, estimator, state transitions, lineage.
- Integration: backend handshake, health, crash, timeout, pause/resume, cancel, job
  recovery, dataset streaming, export, registry, ENR.
- UI: endpoint contracts, SWT dialog state, HTML resource integrity, model selection,
  preview, strategy, start, live metrics, pause/resume, comparison, decision, deployment,
  restart.
- Real: DeepSeek 6.7B LoRA/CPT, checkpoint resume, adapter reload, inference, baseline
  comparison, original checksum equality.
- Regression: existing Forge and shared data/model/tokenizer tests.

---

## 17. Implementation order

1. Design (this document).
2. Java DTOs, detection, inspector, compatibility, memory estimator.
3. `.evodata` metadata + role-preserving reader.
4. Job store, orchestrator, process backend, endpoints.
5. Python worker: inspect, CPT, SFT, LoRA, resume, checkpoint, export.
6. UI page + server endpoints.
7. Evaluation, experiment store, promotion, ENR.
8. Real DeepSeek experiment.
9. Full regression and reports.

---

## 18. Explicit non-goals

- No third scratch trainer.
- No replacement of `EvoLlmTrainer`, `GpuTrainingAdapter`, `SimpleBPETokenizer`,
  `EvoLlmModel`, `.evo` or `.evodata` major format.
- No mandatory Python at application startup.
- No automatic promotion.
- No full fine-tuning claim on 16 GB VRAM.
- No QLoRA claim without a real sm_120/bitsandbytes verification.
- No DeepSeek V2 MoE claim merely because the dense 6.7B path works.
