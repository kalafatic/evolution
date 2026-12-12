# EVO FORGE — PRETRAINED-MODEL ADAPTATION ARCHITECTURE AUDIT

**Audit date:** 2026-12-11  
**Repository:** `/home/petr/git/evolution-221126`  
**Phase:** 1 — independent architecture audit, before implementation  
**Status:** AUDIT COMPLETE — implementation started after this audit  
**Implementation references:** `FORGE_ADAPTATION_DESIGN.md`,
`FORGE_ADAPTATION_IMPLEMENTATION_REPORT.md`, `FORGE_ADAPTATION_TEST_REPORT.md`,
`FORGE_DEEPSEEK_EXPERIMENT_REPORT.md`

---

## 1. Executive summary

EVO Forge today is a real, working **train-from-scratch** pipeline for the native EVO model
format. It is not a pretrained-model adaptation system.

The existing implementation has four important properties:

1. It creates a **randomly initialized** `EvoLlmModel` and trains it with a custom Java
   transformer implementation (`EvoLlmTrainer` / `GpuTrainingAdapter`).
2. It prepares data through a substantial shared pipeline
   (`DatasetPreparationService`, adapters, normalization, deduplication, `.evodata`).
3. It can restore and continue training an **EVO-native `.evo` model**, but only with the
   EVO architecture and EVO tokenizer. That is not general pretrained adaptation and does
   not load Hugging Face DeepSeek weights.
4. It has **no** HF model inspector, no DeepSeek tokenizer integration, no CPT/SFT/LoRA
   implementation, no external adaptation backend, no real baseline/adapted evaluation,
   and no adaptation UI.

Two compatible local DeepSeek training checkpoints exist and are trainable in principle:

- `deepseek-coder-6.7b-base` — dense Llama architecture, **6.741B** parameters, BF16,
  standard HF Llama + PEFT path. This is the recommended first real target.
- `DeepSeek-Coder-V2-Lite-Base` and cached `DeepSeek-V2-Lite-Chat` — DeepSeek V2 MoE,
  **15.706B** parameters, BF16, 64 routed experts, custom `trust_remote_code`. Trainable
  only with the model's remote code and significantly more complex memory planning.

The local GGUF DeepSeek files are **inference-only** and are not acceptable gradient
training checkpoints.

**Primary blocker for a real experiment today:** the only local PyTorch environment
(`/home/petr/Projects/AI/ai_env`) is `torch 2.7.1+cu126` and has **no sm_120 kernels** for
the RTX 5070 Ti. A GPU matrix multiplication fails with
`CUDA error: no kernel image is available for execution on the device`. `peft`, `trl` and
`bitsandbytes` are not installed. This must be corrected in a dedicated, isolated
adaptation runtime before any real DeepSeek gradient step can be claimed.

**Architectural recommendation:** keep the scratch trainer completely independent; add a
separate adaptation subsystem behind stable Java interfaces; reuse the shared data
preparation, `.evodata`, hardware/VRAM inspection, telemetry, export and ENR discovery
where they are technically compatible; use an **isolated external Python training worker**
(Hugging Face Transformers + PEFT + TRL + Accelerate, optionally bitsandbytes) as the
adaptation backend. The Python worker is optional at application startup and is never a
mandatory production runtime: Forge must fail closed with a clear `BACKEND_UNAVAILABLE`
diagnostic when it is absent.

---

## 2. Scope, method and evidence

### 2.1 What was inspected

- All Forge OSGi bundles and their manifests.
- The native trainer, GPU adapter, model format, tokenizer, checkpoint and inference code.
- The shared data pipeline, source adapters, `.evodata` writer/reader and streaming readers.
- Hardware discovery, VRAM admission, memory estimation and resource diagnostics.
- Forge orchestration, session/telemetry persistence, export, Ollama/ENR registration.
- The Forge web page, SWT settings dialog, live monitor and existing UI tests.
- Existing Forge test sources and available Surefire reports.
- The actual local DeepSeek artifacts (configuration, safetensors headers, tokenizer,
  precision and parameter count).
- The installed Python ML environment and a read-only GPU capability probe.

### 2.2 What was executed

Read-only inspection commands only:

- `find`, `ls`, `sed`, `grep`, `wc`, `du`, `df`, `free`, `lscpu`, `nvidia-smi`.
- Python safetensors header parsing (no model load).
- `AutoTokenizer.from_pretrained(...)` and a small encode/decode probe for both DeepSeek
  checkpoints.
- `AutoConfig.from_pretrained(...)` for both checkpoints.
- A tiny PyTorch CUDA matrix multiplication probe (read-only; it failed on sm_120).

No Forge test suite was executed in this audit. Existing test sources and the one available
current Surefire report were inspected; historical reports are treated as historical
evidence, not as proof of the current source. The test plan in §16 defines the required
execution.

### 2.3 Evidence labels used

- **VERIFIED (source)** — confirmed by reading the cited source.
- **VERIFIED (runtime probe)** — confirmed by a read-only command executed in this audit.
- **NOT IMPLEMENTED** — no implementation exists in the current source.
- **NOT VERIFIED** — not tested in this audit.
- **HISTORICAL** — prior report claim; not independently re-executed here.

---

## 3. Current Forge architecture (actual, not documented intent)

### 3.1 Bundles and responsibilities

| Bundle | Actual role |
|---|---|
| `eu.kalafatic.evolution.forge.math` | `Tensor` API and `SimpleTensor` implementation. |
| `eu.kalafatic.evolution.forge.model` | EVO-native model (`EvoLlmModel`, transformer blocks, RoPE, RMSNorm), `.evo` protocol, `EvoModelArtifact`, quantizer, native inference, `ForgeModelSource` / `ForgeTargetDetector`. |
| `eu.kalafatic.evolution.forge.tokenizer` | `SimpleBPETokenizer` (production scratch tokenizer), simple/word/whitespace tokenizers. |
| `eu.kalafatic.evolution.forge.data` | `DatasetPreparationService`, source adapters, normalization/dedup, `EvoDatasetArtifact` (`.evodata`), `DatasetBuilder`, streaming readers, acquisition/discovery. |
| `eu.kalafatic.evolution.forge.trainer` | `EvoLlmTrainer` (CPU/JVM), `GpuTrainingAdapter` (EVO-CUDA), checkpoints, training controller. |
| `eu.kalafatic.evolution.forge.controller` | Forge orchestration (`ForgeOrchestratorImpl`, `SelfEvoForgingServiceImpl`), auto-configuration, sizing, GPU admission, resource diagnostics, export/registration, legacy REST/controller facades. |
| `eu.kalafatic.evolution.forge.agent.api` | GGUF writer/validator, `OllamaExporter`, `HuggingFaceExporter`, llama.cpp builder/runner. |
| `eu.kalafatic.evolution.forge.agent` | Legacy demo/Forge server and Python scaffolding; not the production training lifecycle. |
| `eu.kalafatic.evolution.gpu` | EVO-CUDA kernels (NVRTC) for the **EVO architecture only**, diagnostics and calibration. |
| `eu.kalafatic.evolution.enr` | Unified inference/runtime registry over Ollama, `.evo` native and llama.cpp GGUF. |
| `eu.kalafatic.evolution.controller` | Darwin/Forge mode routing, `LLMDarwinEngine` (the other scratch training path), `ForgeSessionManager`, server endpoints, model management. |
| `eu.kalafatic.evolution.view` | SWT Forge page/browser, `ForgeSettingsDialog`, live monitor, telemetry graphs. |

### 3.2 There are two scratch training paths

This is an existing architectural duplication that the adaptation work must not amplify.

**Path A — Darwin Forge:**

```
AiMode.FORGE
  → DarwinEngineFactory.createEngine(...)
  → LLMDarwinEngine.orchestrateEvolution(...)
      → DatasetPreparationService.prepareDatasets(...)
      → SimpleBPETokenizer.train(...)
      → EvoLlmModel (random init or EVO .evo restore)
      → EvoLlmTrainer / GpuTrainingAdapter
      → EvoModelArtifact.save(...)
      → OllamaExporter / OllamaService.createModel(...)
```

**Path B — Forge REST/UI service:**

```
ForgeSettingsDialog / forge.html / EvolutionServer
  → SelfEvoForgingServiceImpl.startForging(...)
  → ForgeOrchestratorImpl.executeJob(...)
      → ForgeSourceAnalyzer / ForgeDatasetComposer
      → DatasetPreparationService.prepareDatasets(...)
      → SimpleBPETokenizer.train(...)
      → EvoLlmModel (random init or EVO .evo restore)
      → EvoLlmTrainer / GpuTrainingAdapter
      → EvoModelArtifact.save(...)
      → OllamaExporter / OllamaService.createModel(...)
```

Both paths share the same lower-level components but duplicate orchestration and parts of
the dataset/export flow. The adaptation subsystem must add a **third lifecycle only for
pretrained models**, not a third scratch pipeline. It must call the shared data-preparation
service and shared telemetry/registration services rather than reimplementing them.

### 3.3 Existing "pretrained" support is EVO-native only

`ForgeModelSourceFactory` returns `ExistingEvoModelSource` for `ForgeTargetType.EVO_MODEL`
or `EVO_WORKSPACE` and reports `isPretrained() == true`. It restores an `EvoModelArtifact`
and its tokenizer vocabulary. This is genuine continuation training of an EVO `.evo`
model, but:

- it is not a Hugging Face model loader;
- it cannot load Llama/DeepSeek safetensors;
- it still requires the EVO model dimensions and the EVO `SimpleBPETokenizer` vocabulary;
- it does not implement CPT/SFT/LoRA/QLoRA objectives.

`LLMDarwinEngine` already contains a branch that copies parent EVO architecture dimensions
when `modelSource.isPretrained()` is true. That branch is not a DeepSeek compatibility path.

---

## 4. Existing data pipeline — what is genuinely reusable

### 4.1 Authoritative preparation path

`DatasetPreparationService.prepareDatasets(...)` is the authoritative shared preparation
implementation. It performs:

- checked-source filtering and deterministic ordering;
- adapter discovery (`EVODataAdapter`, `OASST1Adapter`, `ParquetAdapter`, `CSVAdapter`,
  `JSONLAdapter`, `JSONAdapter`, `HuggingFaceAdapter`, `GitAdapter`, `TextAdapter`,
  `FolderAdapter`);
- source inspection, conversion, failure isolation;
- exact-hash and normalized-text deduplication;
- quality-score filtering when a threshold is actually set;
- target-byte limiting;
- train/validation split with conversation-tree isolation and leakage checks;
- `.evodata` compilation with per-entry SHA-256 checksums;
- caching by source/configuration.

This is the component adaptation must reuse for import, normalization, deduplication,
quality analysis, splitting and `.evodata` creation.

### 4.2 Existing legacy preparation path

`DataPreparationPipeline` in `forge.data.impl.collector` is a separate, simpler
instruction-generation pipeline used by collector tests. It is not the authoritative
`DatasetPreparationService` path. Adaptation must not use it and must not create another
equivalent. This existing duplication is a maintenance risk; it is not a justification for
adding a third pipeline.

### 4.3 `.evodata` format (current)

`EvoDatasetArtifact` is a ZIP container with:

- `data.jsonl`
- `val_data.jsonl`
- `metadata.json`
- `report.txt`

Current format version: **1.1**.

Metadata includes:

- `formatVersion`, `datasetId`, `name`, timestamps, `status`;
- source/repository/split/downloaded/accepted bytes;
- per-entry `files` SHA-256 and byte counts;
- optional `tokenizer` block: `type`, `version`, `vocabSize`, `specialTokens`;
- statistics (samples, duplicates, leakage, bytes, estimated tokens);
- `schema` with sample types and columns;
- train/validation sample and token counts.

Record fields written by `NormalizedSample.toJsonLine()` include:

- `id`, `type`, `text`, `conversationId`, `messages` (role/text/content/messageId/parentMessageId),
  `instruction`/`prompt`, `response`, `source`, `qualityScore`, `tokenCount`, `hash`.

**Verified gaps:**

1. There is no `profile.json` entry despite the class comment claiming one.
2. The sample's `metadata` map, `category` and `language` are not serialized by
   `toJsonLine()` and are therefore lost on `.evodata` reload.
3. There is no dataset-level objective, dataset type, chat-template identity, tool-call
   structure, partition identity beyond train/val, or model/tokenizer compatibility block.
4. Existing streaming readers (`StreamingTrainingData.parseLine`,
   `StreamingNormalizedData`) **do not parse the `messages` array**. They set `type` and
   `text` but drop `conversationId`, `messages`, roles and parent/child structure.
   `EvoDatasetArtifact.load()` does parse messages; the streaming path does not.
5. The existing `DatasetBuilder` hardcodes `SimpleBPETokenizer` and formats instruction
   samples with `### Instruction:\n...\n\n### Response:\n...`. It cannot produce a
   DeepSeek chat-template SFT sample and must not be used for adaptation SFT.

### 4.4 What can be reused without modification

- `DatasetPreparationService` and its source adapters.
- `EvoDatasetArtifact` ZIP container, checksums, deterministic serialization and
  `datasetFingerprint`.
- `NormalizedSample`, `NormalizedMessage`, `TrainingSampleType`.
- `DatasetProfile` (record/token/diversity/duplicate statistics).
- `DatasetSourceConfig`, `DatasetSourceStats`, `DatasetPreparationContext`,
  `DatasetPreparationResult`.
- `StreamingNormalizedData` / `StreamingTrainingData` for **plain text/instruction** data
  only; not for role-preserving SFT without an extension.
- `ForgeSessionManager` telemetry, UI state and restart recovery, for the shared session
  identity and live metrics.
- `NvidiaSmiGpuVramInspector`, `GpuVramSnapshot`, `ForgeDiagnostic`,
  `ForgeRecoveryAction`, `MemoryAdmissionService`.
- `ForgeDiagnostic`-based error reporting and existing UI telemetry graphs.

### 4.5 What requires a backward-compatible extension

- Add optional dataset-level adaptation metadata (objective, dataset type, tokenizer
  identity, chat-template hash, sequence boundaries, loss-masking policy, partitions,
  source/model checksums, tool schema).
- Add optional per-record tool-call fields (`tool_calls`, `tool_call_id`, `name`) and
  optional message metadata. Do not reinterpret old records.
- Add an adaptation-specific role-preserving `.evodata` reader. It must reuse the existing
  archive format and `NormalizedSample`; it must not reimplement normalization/dedup.
- Add a DeepSeek/HF tokenizer adapter that obtains token IDs from the model's authoritative
  tokenizer, never from `SimpleBPETokenizer`.
- Add an adaptation sample builder that uses the model's chat template and loss masks.

### 4.6 What must not be duplicated

- No second ingestion/normalization/dedup/quality pipeline.
- No second `.evodata` writer or alternate archive format.
- No second dataset fingerprint implementation.
- No second VRAM inspector.
- No second session/telemetry manager.

---

## 5. Existing trainer — what it can and cannot do

### 5.1 Genuine capabilities

`EvoLlmTrainer` is a real decoder-only transformer trainer for the **EVO-native model**:

- random initialization (`EvoLlmModel` constructor uses `new Random(42)`);
- forward/backward for EVO embedding, RoPE/sinusoidal attention, SwiGLU FFN, RMSNorm,
  lm head;
- causal language-modeling cross-entropy with `lossMask` and `attentionMask` support;
- gradient accumulation, AdamW, warmup/cosine LR, gradient clipping;
- checkpoint save/load with weights, AdamW moments, step/epoch, vocabulary;
- pause/stop/abort and resume from checkpoints;
- CPU/JVM execution and an EVO-CUDA adapter (`GpuTrainingAdapter` /
  `GpuTrainingEngine`) for the same EVO architecture.

### 5.2 Not supported

- Loading Hugging Face Llama/DeepSeek safetensors.
- Loading a Hugging Face tokenizer.
- DeepSeek V2 MoE attention/MLP.
- `transformers`, `PEFT`, `TRL`, `bitsandbytes`, `accelerate`.
- Arbitrary pretrained architecture dimensions and tensor naming.
- Adapter-only checkpoints.
- QLoRA.
- HF `Trainer`/`SFTTrainer` features (packing, chat templates, DataCollator masking).

`EvoModelSerializer` and `TrainingCheckpoint` are EVO-specific: config plus flat float
arrays, not safetensors/PEFT checkpoints. They cannot be reused for DeepSeek weights.

**Conclusion:** the scratch trainer must remain untouched and must never be made dependent
on the adaptation subsystem. Adaptation requires an external backend.

---

## 6. Tokenization — the critical compatibility boundary

### 6.1 Current scratch tokenizer

`SimpleBPETokenizer` is a SentencePiece-style BPE implementation designed to match
llama.cpp's SPM session. It is correct for EVO native models and is used by both scratch
paths.

### 6.2 DeepSeek tokenizers (verified by runtime probe)

**`deepseek-coder-6.7b-base`**

- `AutoTokenizer` class: `LlamaTokenizerFast`
- vocabulary: 32,000 BPE entries + 22 added tokens (reported length 32,022)
- BOS/EOS: `<｜begin▁of▁sentence｜>` id 32013, `<｜end▁of▁sentence｜>` id 32014
- pad token: EOS id 32014
- no chat template
- encode/decode round-trip works for a Java source sample

**`DeepSeek-Coder-V2-Lite-Base`**

- `AutoTokenizer` class: `LlamaTokenizerFast` via `trust_remote_code`
- vocabulary: 100,000 BPE entries + 18 added tokens (reported length 100,018)
- BOS/EOS ids 100000 / 100001
- chat template present:
  `bos + "User: ...\n\nAssistant: ..." + eos`
- special tokens include FIM, User/Assistant, EOT, tool-call markers
- encode/decode round-trip works for a Java source sample

### 6.3 Consequence

The `.evodata` corpus is stored as **raw text/messages**, not as `SimpleBPETokenizer`
token IDs. That is good: the shared preparation work is reusable. However:

- Existing `.evodata` records prepared with a declared tokenizer identity must not be
  silently reused with DeepSeek. `EvoDatasetArtifact.validateTokenizerCompatibility(...)`
  correctly fails on a type/vocab mismatch.
- Adaptation must always tokenize with the pretrained model's tokenizer.
- Do not write DeepSeek token IDs into `.evodata` as `SimpleBPETokenizer` IDs.
- Do not feed `SimpleBPETokenizer` token IDs to a DeepSeek model.
- SFT must use the model's actual chat template, not `DatasetBuilder`'s
  `### Instruction` format.
- For the 6.7B base model, no chat template is defined. The UI must require an explicit
  template choice or SFT must use a documented completion format; it must not invent a
  chat template silently.

---

## 7. Hardware, VRAM and memory management

### 7.1 Actual machine (verified at audit time)

- GPU: NVIDIA GeForce RTX 5070 Ti, 16,303 MiB total, 284 MiB used, **15,559 MiB free**,
  driver 595.112.07, compute capability sm_120.
- CPU: 2 × AMD EPYC 7302, 16 cores/socket, 32 cores / 64 threads total.
- RAM: 121 GiB total, 72 GiB available; 8 GiB swap, 7.7 GiB used.
- Disk: 1.8 TB root, 634 GB available.
- OS: Ubuntu 24.04.5 LTS.
- Python: 3.12.3.

### 7.2 Reusable resource components

`NvidiaSmiGpuVramInspector` is a real, machine-readable VRAM/process inspector with
timeouts and explicit `GPU_UNAVAILABLE` / `INSPECTION_FAILED` states. It can be reused
directly for adaptation.

`MemoryAdmissionService` observes JVM heap, RSS, system RAM and VRAM and supports
reservations and pressure states. It can be reused for host-side admission, but its
training working-set estimator is EVO-specific.

`GpuAdmissionService` and `TrainingMemoryEstimator` compute EVO parameter/activation
memory from `vocabSize`, `hiddenSize`, `layers`, `heads`, `dff`, `seqLen`, `batch`. They
assume a dense EVO transformer and fp32 AdamW. They are not valid for DeepSeek V2 MoE,
LoRA or QLoRA.

`ForgeResourcePreflight` / `ForgeDiagnostic` / `ForgeRecoveryAction` provide a good
structured diagnostic vocabulary and can be extended/reused for adaptation decisions. The
existing `ForgePreflightValidator` mutates model dimensions to fit JVM heap and must not be
used for pretrained models.

### 7.3 Memory estimate for the real checkpoints

Approximate, excluding allocator fragmentation and MoE routing overhead:

**`deepseek-coder-6.7b-base` (6.741B, BF16, 13.48 GB weights)**

| Strategy | Persistent weights | Gradients/optimizer | Activations (rough) | Feasibility on 15.5 GB free |
|---|---|---|---|---|
| Full fine-tune (bf16/fp32 AdamW) | 13.5 GB bf16 + 27 GB fp32 master | ~27 GB gradients + ~54 GB AdamW | several GB | **NO** |
| LoRA (bf16 base) | 13.5 GB | adapter + tiny optimizer | 1–3 GB with checkpointing | **BORDERLINE**, must be measured; may OOM |
| QLoRA (4-bit NF4) | ~3.4 GB | adapter | 2–4 GB | **FEASIBLE if bitsandbytes/sm_120 works**; unverified |
| CPU LoRA | 13.5 GB RAM | adapter | CPU-bound | Technically possible, not practical |

**`DeepSeek-Coder-V2-Lite-Base` / `DeepSeek-V2-Lite-Chat` (15.706B, BF16, 31.4 GB weights)**

| Strategy | Persistent weights | Feasibility |
|---|---|---|
| Full fine-tune | 31.4 GB bf16 + optimizer | **NO** |
| LoRA (bf16 base) | 31.4 GB | **NO** on 16 GB VRAM without offload |
| QLoRA (4-bit) | ~8–9 GB + MoE activations | **BORDERLINE**; needs verification; more complex than dense Llama |
| CPU/offload | 31.4 GB RAM | Possible but very slow |

### 7.4 Current runtime blocker (verified)

`/home/petr/Projects/AI/ai_env` contains:

- `torch 2.7.1+cu126`
- `transformers 4.52.4`
- `accelerate 1.8.1`
- `datasets 3.6.0`
- `safetensors 0.5.3`
- `sentencepiece 0.2.0`, `tokenizers 0.21.2`
- **no `peft`, no `trl`, no `bitsandbytes`**

`torch.cuda.is_available()` is true, but the wheel only contains
`sm_50, sm_60, sm_70, sm_75, sm_80, sm_86, sm_90`. A 512×512 GPU matmul fails with:

```
RuntimeError: CUDA error: no kernel image is available for execution on the device
```

Therefore the current environment **cannot execute real GPU training** on this GPU. A
PyTorch build with sm_120 support (for example a cu128-or-newer wheel) must be installed
in an isolated adaptation runtime and verified with a real kernel launch. This is a hard
precondition for the real DeepSeek experiment.

### 7.5 EVO-CUDA is not a DeepSeek backend

`eu.kalafatic.evolution.gpu` has real NVRTC kernels and an sm_120 code path, but its
`GpuTrainingEngine` implements the **EVO architecture** (embedding, EVO attention/FFN,
EVO parameter layout). It cannot execute a DeepSeek Llama/MoE graph. It must not be
presented as a DeepSeek training backend.

---

## 8. DeepSeek compatibility findings

### 8.1 Local artifact inventory (verified)

| Path | Identity | Architecture | Params | Precision | Trainable |
|---|---|---|---|---|---|
| `/home/petr/workspace/forge-input/deepseek-coder-6.7b-base` | DeepSeek Coder 6.7B Base | `LlamaForCausalLM`, dense, 32 layers, hidden 4096, 32 heads, dff 11008, vocab 32256, max positions 16384, rope linear factor 4 | **6,740,512,768 (6.741B)** | BF16 safetensors (2 shards); also `.bin` shards | **YES — recommended first target** |
| `/home/petr/workspace/forge-input/DeepSeek-Coder-V2-Lite-Base` | DeepSeek Coder V2 Lite Base | `DeepseekV2ForCausalLM`, MoE, 27 layers, hidden 2048, 16 heads, 64 routed experts + 2 shared, top-6, first layer dense, kv_lora_rank 512, q_lora_rank null, vocab 102400, max positions 163840, yarn rope | **15,706,484,224 (15.706B)** | BF16 safetensors (4 shards) | **YES in principle; complex; second target** |
| `/home/petr/.cache/huggingface/hub/models--deepseek-ai--DeepSeek-V2-Lite-Chat` | DeepSeek V2 Lite Chat (instruct) | same DeepSeek V2 MoE family | same family | BF16 safetensors (4 shards) | Trainable in principle; use for instruct/SFT comparison |
| `/home/petr/Downloads/evo/DeepSeek-R1-Distill-Llama-3B.Q5_K_M.gguf` | DeepSeek R1 Distill Llama 3B | GGUF inference file | — | Q5_K_M | **NO — inference-only** |
| `/home/petr/Downloads/evo/deepseek-coder-1.3b-instruct.Q5_K_M.gguf` | DeepSeek Coder 1.3B Instruct | GGUF inference file | — | Q5_K_M | **NO — inference-only** |
| `/home/petr/Projects/AI/DeepSeek/Online/ai-models/deepseek-coder-6.7b-instruct.Q4_K_M.gguf` | DeepSeek Coder 6.7B Instruct | GGUF inference file | — | Q4_K_M | **NO — inference-only** |
| `/home/petr/.cache/huggingface/hub/models--deepseek-ai--deepseek-llm-7b-chat` | DeepSeek LLM 7B Chat | incomplete cache (config only) | — | — | **NO — incomplete** |

### 8.2 Detailed compatibility

**`deepseek-coder-6.7b-base` — COMPATIBLE (preferred)**

- Standard `LlamaForCausalLM`; no `trust_remote_code` required.
- Safetensors headers are BF16; 291 tensors; total 13,481,025,536 bytes.
- Tokenizer is a 32k BPE `LlamaTokenizerFast`; no chat template.
- `LICENSE` file present (DeepSeek License Agreement).
- LoRA via PEFT is straightforward; QLoRA depends on bitsandbytes sm_120 support.
- Full fine-tune is not feasible on 16 GB VRAM.
- Because it is a base model, SFT needs either an explicit chat template or a documented
  completion-style SFT format. Do not silently convert it to a chat model.

**`DeepSeek-Coder-V2-Lite-Base` / `DeepSeek-V2-Lite-Chat` — PARTIALLY COMPATIBLE**

- `DeepseekV2ForCausalLM`; transformers 4.52.4 does **not** have a built-in
  `transformers.models.deepseek_v2` module, but `AutoConfig(..., trust_remote_code=True)`
  resolves the local `configuration_deepseek.py` and `modeling_deepseek.py`.
- `trust_remote_code=True` executes model-supplied Python. This is a **security risk** and
  must require explicit user approval, a pinned/hashed code file, and an isolated process.
- 64 routed experts, 2 shared experts, top-6 routing; LoRA target-module selection and
  memory behavior need explicit verification. QLoRA on MoE is not assumed.
- The base checkpoint has no `LICENSE` file in the local directory although the README
  links the DeepSeek model license. The chat variant cache has the model files but the
  local base directory's missing license is a provenance gap.
- 31.4 GB BF16 weights exceed 16 GB VRAM; cannot be loaded bf16 on GPU without offload.
- This is not the recommended first real experiment.

**GGUF files — INCOMPATIBLE for gradient training**

A GGUF file is an inference/quantization container. It does not provide the original
trainable parameter layout, optimizer state, or a supported gradient-training path. The
audit explicitly rejects treating any local DeepSeek GGUF as a training checkpoint. If a
GGUF is the only artifact for a model, the correct report is
`TRAINING_FORMAT=GGUF_INFERENCE_ONLY`, `CPT/SFT/LoRA/QLoRA=UNSUPPORTED`.

### 8.3 `trust_remote_code` risk

`modeling_deepseek.py` is 78,672 bytes of model-supplied Python. Loading it with
`trust_remote_code=True` is arbitrary code execution with the user's privileges. The
adaptation worker must:

- require explicit user consent for a model directory containing remote code;
- verify a user-approved SHA-256 of `modeling_deepseek.py` and
  `configuration_deepseek.py`;
- run in a separate process with a sanitized environment and no unnecessary credentials;
- never enable `trust_remote_code` automatically for an arbitrary path;
- prefer standard Llama models where remote code is not needed.

---

## 9. Existing orchestration, persistence and monitoring

### 9.1 Forge session and telemetry

`ForgeSessionManager` provides:

- the global EVO session UUID as the single identity;
- per-session `TrainingTelemetry` (epoch, step, loss, val loss, LR, throughput, RAM/CPU,
  GPU status, history, log stream);
- persisted session state under `workspace/forge-state` (or a test override);
- restart recovery: an interrupted RUNNING/TRAINING/PAUSED session is marked
  `INTERRUPTED`, with checkpoints preserved;
- active trainer tracking for stop/pause/abort.

This is reusable for adaptation telemetry, but **not** the adaptation job state machine:
`TrainingTelemetry` has no `VALIDATING_INPUT`, `INSPECTING_MODEL`,
`ASSESSING_COMPATIBILITY`, `ASSESSING_RESOURCES`, `WAITING_FOR_RESOURCES`,
`INITIALIZING_BACKEND`, `EVALUATING`, `INCOMPATIBLE`, `INSUFFICIENT_RESOURCES` or
`RECOVERABLE_FAILURE` states. A separate adaptation job record is required, feeding the
shared telemetry.

### 9.2 Training checkpoints

`TrainingCheckpoint` is EVO-specific: flat float arrays of EVO parameter order, AdamW
moments, vocabulary map, and EVO architecture dimensions. It cannot store a DeepSeek
safetensors checkpoint or PEFT adapter. The adaptation backend must own its own
checkpoints (`adapter_model.safetensors`, `optimizer.pt`, `scheduler.pt`,
`trainer_state.json`, tokenizer files), while Java validates existence, identity and
checksums.

### 9.3 Existing monitoring UI

`ForgeSettingsDialog` already has:

- a live status strip;
- live cards (loss, LR, throughput, RAM, CPU, GPU status);
- loss/capacity/resource graphs;
- monitoring tabs (Loss, LR, Throughput, Hardware, Memory, Timeline);
- checkpoint and start/pause/stop/finish controls;
- auto-refresh and restart-safe telemetry snapshots.

This is a good base for the adaptation live control center. It should be extended, not
duplicated. The existing hardware note that says “pure-Java JVM CPU trainer; GPU
acceleration is NOT active” is stale/misleading relative to the EVO-CUDA path and must be
corrected for adaptation (report the selected backend truthfully).

### 9.4 Existing Forge web UI behavior gaps

- `forge.html` `startTraining()` only invokes the real backend for `SELF_EVO` sessions
  when `window.startForging` is present. For other model types it only changes the UI
  status. The real generic start is in `ForgeSettingsDialog`
  (`/forge/session/{id}/forging/start`).
- `forge.html` `runEvaluation()` only sets the workflow status to `EVALUATED`; it does not
  run any evaluation.
- The web page shows workflow steps and controls that are not always backed by a real
  operation.
- The Forge UI has no pretrained-model selector, no compatibility report, no strategy
  studio, no baseline/adapted comparison, no decision center and no deployment studio.

These are pre-existing defects. The adaptation UI must not copy the fake patterns.

---

## 10. Evaluation and quality control — current state

`ModelEvaluationService` evaluates a model with six prompts and asks the same model to
rate its own response from 1–10. It compares category scores and flags a regression when a
score drops by more than 1. It is not a baseline/adapted evaluation system:

- no fixed baseline artifact;
- no side-by-side identical prompt execution;
- no executable code tests or compilation;
- no held-out perplexity;
- no token-distribution/entropy/repetition checks;
- no promotion gate or audit record;
- it is wired to the model management page, not Forge.

`ModelQualityEvaluator` provides useful deterministic signals (distinct-token ratio,
word entropy, stopword fraction, repetition, numerical loss verdict). It can be reused as
part of adaptation evaluation, but it is structural/statistical, not a semantic judge.

`ForgeOrchestratorImpl` "evaluation" stage only records train/val loss and sets
`qualityScore = -1` (not computed). There is no adapted-vs-original comparison.

**Conclusion:** a real adaptation evaluation service must be added. It must use fixed
prompts, identical generation parameters and tokenizer, and executable checks where
possible. It must not rely on the model judging itself.

---

## 11. Model registry, export and ENR integration

### 11.1 Existing export

- `.evo` is the EVO-native model format (`EvoModelArtifact`), not a Hugging Face format.
- `HuggingFaceExporter` is **not** a real HF exporter: it writes a Llama-shaped
  `config.json` and a raw `model.bin` float dump. It is not compatible with DeepSeek and
  must not be used for adaptation.
- `OllamaExporter` writes a GGUF for the EVO Llama layout and validates it with
  `GGUFValidator`, which is EVO-specific. It cannot validate an arbitrary DeepSeek V2
  GGUF.
- `LlamaCppBuilder` / `LlamaCppRunner` can build/run llama.cpp tools and run inference;
  this can be reused for DeepSeek GGUF smoke tests.
- `OllamaService.createModel(...)` can register a model from a Modelfile and supports
  approval for base-model pulls.

### 11.2 ENR discovery

`EnrRuntime.listModels()` discovers:

- Ollama models (`ollama:` prefix);
- native `.evo` artifacts (`evo-native:` prefix);
- `.gguf` artifacts (`llama-cpp:` prefix).

It does **not** discover Hugging Face safetensors directories. Therefore an adapted
DeepSeek model is not ENR-visible until it is exported as GGUF (or registered in Ollama).
Adapter-only PEFT checkpoints are not directly deployable through ENR; they must be merged
and exported.

### 11.3 Lineage

`ForgeExperimentStore` provides a good atomic JSON/checkpoint persistence pattern for
scratch experiments, but it is tied to `TrainingCheckpoint` and EVO candidate phases. It
cannot store HF/PEFT checkpoint identities directly. Adaptation needs an equivalent
experiment store with:

- original model path, model ID, config hash, shard checksums, tokenizer hash;
- dataset fingerprint(s) and `.evodata` checksums;
- objective, hyperparameters, backend/version, hardware;
- checkpoint history, adapter hash, merged model hash;
- baseline and adapted evaluation results;
- promotion decision and deployment record.

Do not overwrite the original model or the original `.evodata`.

---

## 12. UI and UX assessment (Forge-specific)

### 12.1 Existing UI architecture

- `ForgePage` is a `Browser`-based SWT page loading
  `forge.html` from the controller bundle.
- JavaScript bridges exist for `forgeAction`, `browseDirectory`, `browseFile`,
  `logFunction`.
- `ForgeSettingsDialog` is a large SWT dialog with preset/model/training/termination/
  checkpoint/hardware/dataset groups and a live monitor.
- `ForgeSessionManager` persists UI state and telemetry; `/forge/session/.../uistate/...`
  endpoints persist settings.
- Existing tests cover HTML resource integrity, dialog estimation, live monitor graph
  rendering, lifecycle stop/pause/resume and session isolation.

### 12.2 Gaps for adaptation

- No model path field separate from the dataset target. Today the "Select Target" dialog
  filters `*.evo` and data files; a DeepSeek model directory cannot be selected as a
  model.
- No model inspection/compatibility display.
- No CPT/SFT/LoRA/QLoRA strategy selection.
- No dataset type/objective classification UI.
- No baseline/adapted comparison.
- No decision center or promotion controls.
- No deployment/rollback workspace.
- The dataset quality checkbox is labeled "not yet applied by backend"; it is a precedent
  for a control that is not real.
- The "Evaluate Now" button is UI-only.
- The hardware note is stale (CPU-only claim).

### 12.3 UI direction

Extend the existing Forge page/dialog, not a new application. Add an adaptation tab/page
within the existing Forge surface, using the existing browser bridges and the existing
telemetry. The seven required workspaces can be tabs or sections:

1. **Model** — model selection, inspection report, compatibility, tokenizer, lineage,
   checkpoints, adaptation history.
2. **Dataset** — reuse the existing dataset table and add type/objective classification,
   preview, quality/duplicate statistics, role/tool preview and tokenizer compatibility.
3. **Strategy Studio** — objective (CPT/SFT/LoRA/QLoRA/sequential), AUTO/manual
   hyperparameters, explainable AUTO choices, hardware allocation.
4. **Live Control Center** — reuse `ForgeSessionManager` telemetry and existing graphs;
   start/pause/resume/stop/cancel/save checkpoint; clearly distinguish restart-required
   vs live-changeable parameters.
5. **Evaluation & Comparison Studio** — baseline vs adapted side-by-side, executable
   checks, domain/coding/general retention, test history and rerun.
6. **Feedback & Decision Center** — structured findings (what, why, evidence, actions,
   consequences), accept/reject/modify; critical decisions explicit.
7. **Deployment Studio** — adapter vs merged, GGUF export, ENR/Ollama registration,
   inference verification, activation and rollback; never implicit replacement.

All controls must be backed by real endpoints. No fabricated metrics, status flips or
simulated evaluation.

---

## 13. Missing capabilities (explicit)

| Capability | State |
|---|---|
| HF/DeepSeek model inspector | **NOT IMPLEMENTED** |
| `AUTO` / `TRAIN_FROM_SCRATCH` / `PRETRAINED_ADAPTATION` detection | **NOT IMPLEMENTED** |
| Model compatibility report | **NOT IMPLEMENTED** |
| HF tokenizer integration | **NOT IMPLEMENTED** |
| Chat-template SFT sample builder | **NOT IMPLEMENTED** |
| Role-preserving streaming `.evodata` reader | **NOT IMPLEMENTED** (roles are parsed by `EvoDatasetArtifact.load`, lost by streaming readers) |
| Dataset objective/type metadata | **NOT IMPLEMENTED** |
| Tool-call / role preservation in `.evodata` | **PARTIAL** (roles exist in `messages`; tool calls not modeled) |
| CPT | **NOT IMPLEMENTED** |
| SFT | **NOT IMPLEMENTED** |
| LoRA | **NOT IMPLEMENTED** |
| QLoRA | **NOT IMPLEMENTED** |
| Sequential CPT→SFT | **NOT IMPLEMENTED** |
| Isolated adaptation backend | **NOT IMPLEMENTED** |
| Adaptation job state machine/persistence | **NOT IMPLEMENTED** |
| Adaptation memory estimator (full/LoRA/QLoRA) | **NOT IMPLEMENTED** |
| GPU release verification before adaptation | **PARTIAL** (VRAM inspector exists; no adaptation flow) |
| Baseline vs adapted evaluation | **NOT IMPLEMENTED** |
| Catastrophic-forgetting/regression detection | **NOT IMPLEMENTED** |
| Promotion policy/audit | **NOT IMPLEMENTED** |
| Adapted model lineage store | **NOT IMPLEMENTED** |
| HF adapter/merged model export | **NOT IMPLEMENTED** |
| DeepSeek GGUF export/validation | **NOT IMPLEMENTED** (existing GGUF path is EVO-specific) |
| ENR registration of adapted model | **NOT IMPLEMENTED** (only after GGUF/Ollama export) |
| Adaptation UI workspaces | **NOT IMPLEMENTED** |
| Adaptation UI/restart recovery tests | **NOT IMPLEMENTED** |

---

## 14. Required extensions and boundaries

### 14.1 Recommended module/package layout

Do not make the scratch trainer depend on adaptation. A practical layout:

```
eu.kalafatic.evolution.forge.controller
  └── adaptation
      ├── api
      │   ├── AdaptationBackend
      │   ├── AdaptationJob
      │   ├── AdaptationRequest
      │   ├── AdaptationResult
      │   ├── AdaptationCheckpoint
      │   ├── AdaptationMetrics
      │   └── AdaptationBackendCapabilities
      ├── detect
      │   ├── TrainingMode
      │   ├── PretrainedModelInspector
      │   └── ModelCompatibilityReport
      ├── data
      │   ├── AdaptationDatasetReader
      │   ├── AdaptationDatasetMetadata
      │   └── AdaptationSampleBuilder
      ├── orchestration
      │   ├── AdaptationOrchestrator
      │   ├── AdaptationJobStore
      │   └── AdaptationStateMachine
      ├── backend
      │   ├── ProcessAdaptationBackend
      │   └── AdaptationBackendLocator
      ├── evaluation
      │   ├── AdaptationEvaluationService
      │   └── RegressionDetector
      └── registry
          ├── AdaptationExperimentStore
          └── PromotionService
```

A dedicated OSGi bundle is possible but not required for correctness. A package set inside
`forge.controller` avoids new Tycho/product wiring while preserving the dependency rule:
`forge.trainer` and the scratch paths never import `adaptation`.

### 14.2 Stable backend interface

The external worker must be behind Java interfaces. Forge owns:

- job creation/validation/configuration;
- dataset preparation and `.evodata` ownership;
- scheduling and resource admission;
- monitoring, cancellation, recovery;
- evaluation orchestration;
- registration and promotion.

The backend owns:

- loading pretrained weights;
- loading the model's authoritative tokenizer;
- CPT/SFT/LoRA/QLoRA training;
- optimizer/scheduler state;
- checkpoint generation;
- adapter save/merge;
- backend capability reporting.

### 14.3 External process protocol (recommended)

Use newline-delimited JSON over stdin/stdout, with stderr reserved for human-readable
logs:

- Java starts the worker with an explicit executable, script path, job directory and
  sanitized environment.
- The worker must emit a `ready` handshake with protocol version, Python/torch/
  transformers/peft/trl versions, GPU name/capability, and capabilities.
- Commands: `inspect`, `prepare`, `train`, `resume`, `pause`, `cancel`, `evaluate`,
  `export`.
- Events: `phase`, `progress`, `metrics`, `checkpoint`, `warning`, `error`, `result`.
- Java watchdog enforces handshake/health/timeouts and kills the process tree on timeout.
- Pause = checkpoint at the next safe step and graceful exit; resume = a new process from
  the checkpoint. This avoids idle hidden processes.
- Cancel = SIGTERM, grace period, then `ProcessHandle.descendants()` termination.
- The worker must never be started at application startup. If absent, the feature is
  disabled with `BACKEND_UNAVAILABLE`.

A local socket/HTTP worker is also possible, but stdin/stdout is simpler and avoids port
allocation collisions. If HTTP is chosen, use an ephemeral loopback port and an
authentication token, and reuse the existing server lifecycle conventions.

### 14.4 Backend technology recommendation

Primary: **Hugging Face Transformers + PEFT + TRL + Accelerate** in an isolated venv.

- 6.7B dense Llama: standard `AutoModelForCausalLM`, `AutoTokenizer`, PEFT LoRA.
- V2 Lite: `deepseek_v2` via `trust_remote_code=True`, PEFT target modules verified
  against the actual module names.
- CPT: causal LM loss on document blocks with explicit sequence boundaries (no silent
  cross-document packing).
- SFT: TRL `SFTTrainer` or a custom loop using the model's chat template and explicit
  prompt/response loss masking.
- QLoRA: `bitsandbytes` 4-bit NF4 only if the worker's capability probe proves it works
  on sm_120. Do not offer it otherwise.
- Export: adapter-only (`adapter_model.safetensors`), merged HF directory, then llama.cpp
  `convert_hf_to_gguf.py` + `llama-quantize` for GGUF; verify with `llama-cli` and
  Ollama/ENR.

Rejected as primary:

- **llama.cpp `llama-finetune`**: useful as a fallback for GGUF LoRA, but weaker
  checkpoint/resume, SFT masking, adapter lifecycle and evaluation integration. Do not
  make it the primary backend.
- **Unsloth/Axolotl**: additional heavy dependencies; standard PEFT/TRL is smaller and
  more transparent for Forge's requirements.
- **Java-only DeepSeek training**: not realistic for 6.7B/15.7B within this project.

### 14.5 Runtime isolation

- Dedicated venv, not the system Python and not the existing `ai_env` by default.
- Pin exact versions and record them in every experiment.
- Do not add Python packages to OSGi manifests.
- Do not require Python for scratch training, application startup, ENR inference, or the
  Forge UI.
- The worker must run with a sanitized environment (reuse the `SandboxProcessExecutor`
  allow-list idea) and must not inherit EVO/TRYST tokens, SSH keys or cloud credentials.
- The worker's working directory must be the adaptation job directory, with no write
  access to the original model directory.

---

## 15. Recommended architecture

### 15.1 High-level

```
EVO FORGE
├── Existing scratch system (unchanged)
│   ├── LLMDarwinEngine / ForgeOrchestratorImpl
│   ├── DatasetPreparationService
│   ├── SimpleBPETokenizer
│   ├── EvoLlmModel / EvoLlmTrainer / GpuTrainingAdapter
│   ├── .evodata
│   └── .evo / GGUF / Ollama / ENR
│
├── Adaptation extension (new, isolated)
│   ├── Input detection (AUTO / SCRATCH / ADAPTATION)
│   ├── PretrainedModelInspector + ModelCompatibilityReport
│   ├── AdaptationDatasetReader (role-preserving, HF tokenizer)
│   ├── AdaptationSampleBuilder (CPT/SFT, chat template, masks)
│   ├── AdaptationOrchestrator + state machine + job store
│   ├── AdaptationEvaluationService + regression detector
│   ├── PromotionService + AdaptationExperimentStore
│   └── UI workspaces (inside existing Forge surface)
│
├── Shared infrastructure (reused)
│   ├── DatasetPreparationService / adapters / .evodata
│   ├── DatasetProfile / DatasetSourceStats
│   ├── NvidiaSmiGpuVramInspector / GpuVramSnapshot
│   ├── MemoryAdmissionService
│   ├── ForgeDiagnostic / ForgeRecoveryAction
│   ├── ForgeSessionManager telemetry / UI state / restart recovery
│   ├── OllamaService / ProjectModelManager
│   └── ENR discovery (GGUF/Ollama)
│
└── Isolated external adaptation backend
    ├── Python worker (optional at startup)
    ├── Transformers + PEFT + TRL + Accelerate
    ├── optional bitsandbytes QLoRA
    ├── CPT / SFT / LoRA / QLoRA
    ├── checkpoint/resume
    └── adapter/merged export
```

### 15.2 One detection authority

Introduce a single `TrainingModeDetector` used by the UI and orchestrator. It must:

1. Inspect the explicit model path and the explicit dataset sources.
2. Recognize EVO `.evo` / EVO workspace as `TRAIN_FROM_SCRATCH` continuation (or a
   distinct `EVO_CONTINUATION` sub-mode if the UI needs clarity).
3. Recognize a Hugging Face model directory only when `config.json` + weight index or
   safetensors shards + tokenizer are present and valid.
4. Recognize GGUF as inference-only and return `INCOMPATIBLE` for gradient adaptation.
5. Return `AUTO` only as a proposal; the resolved mode must be shown to the user and
   confirmed before expensive work.
6. Never infer from a display name or a folder name alone.

### 15.3 Model compatibility report

Return a structured report with both facts and estimates:

```
Model
  path, modelId, family, architecture, variant (BASE/INSTRUCT/DISTILLED/UNKNOWN)
  parameterCount, precision, quantization, shardCount, configHash, weightChecksums
  tokenizerType, tokenizerModelId, tokenizerHash, chatTemplatePresent/Hash
  license, remoteCodeRequired/Hash
Capabilities
  CPT, SFT, LoRA, QLoRA, fullFineTune: SUPPORTED/UNSUPPORTED/UNVERIFIED
  reason per capability
Hardware
  modelBytes, estimatedWeightsBytes, estimatedOptimizerBytes, estimatedActivationBytes
  estimatedVRAM, estimatedRAM, availableVRAM, availableRAM
  recommended strategies
Overall
  COMPATIBLE / PARTIALLY_COMPATIBLE / INCOMPATIBLE
```

Never report `SUPPORTED` for QLoRA until the backend capability probe proves it. Never
report `SUPPORTED` for full fine-tuning when the estimate does not fit.

### 15.4 Adaptation job state machine

```
CREATED
 → VALIDATING_INPUT
 → INSPECTING_MODEL
 → ASSESSING_COMPATIBILITY
 → PREPARING_DATA
 → ASSESSING_RESOURCES
 → WAITING_FOR_RESOURCES
 → INITIALIZING_BACKEND
 → TRAINING
 ↔ CHECKPOINTING
 → EVALUATING
 → COMPLETED
```

Exceptional/terminal:

```
FAILED, CANCELLED, PAUSED, INCOMPATIBLE, INSUFFICIENT_RESOURCES,
RECOVERABLE_FAILURE, BACKEND_UNAVAILABLE, EVALUATION_FAILED, EXPORT_FAILED
```

Persist every transition with timestamp, reason, evidence and checkpoint reference.
`PAUSED` must mean a durable checkpoint exists; it must not be a UI-only flag.

### 15.5 `.evodata` extension proposal (backward compatible)

Keep `formatVersion` major 1. Add optional fields; do not reinterpret old records.

Dataset-level `metadata.json` additions:

```json
{
  "adaptation": {
    "datasetId": "...",
    "datasetType": "CAUSAL_TEXT|SOURCE_CODE|CHAT_CONVERSATION|INSTRUCTION_RESPONSE|TOOL_INTERACTION|MIXED",
    "objective": "CPT|SFT|LORA|QLORA|CPT_THEN_SFT",
    "createdBy": "FORGE_ADAPTATION",
    "tokenizer": {
      "family": "deepseek",
      "modelId": "deepseek-ai/deepseek-coder-6.7b-base",
      "revision": "...",
      "type": "LlamaTokenizerFast",
      "vocabSize": 32256,
      "specialTokens": ["..."],
      "tokenizerHash": "sha256:...",
      "chatTemplatePresent": false,
      "chatTemplateHash": null
    },
    "sequence": {
      "maxSeqLen": 512,
      "boundaryPolicy": "DOCUMENT|TURN",
      "packing": false
    },
    "lossMasking": "NONE|RESPONSE_ONLY|ROLE_AWARE",
    "partitions": ["train", "validation"],
    "sourceChecksums": [{"path": "...", "sha256": "..."}],
    "modelChecksums": [{"path": "...", "sha256": "..."}]
  }
}
```

Per-record additions (optional):

- `messages` with `role`, `content`, `name`, `tool_call_id`;
- `tool_calls` for assistant tool calls;
- `partition` (`train`/`validation`);
- `language`, `category`, `metadata` (preserve provenance);
- no DeepSeek token IDs in the archive; tokenization happens at training time.

Compatibility rules:

- Existing format 1.0/1.1 artifacts continue to load and train with the scratch trainer.
- The scratch trainer must ignore `"adaptation"` and must still validate its own
  `tokenizer` identity.
- Adaptation must reject a dataset whose declared tokenizer is not the selected model's
  tokenizer.
- Never rewrite an existing dataset in place; write a new artifact.

### 15.6 Data flow

```
User dataset sources
  → DatasetPreparationService (shared: import/normalize/dedup/quality/split)
  → .evodata (raw text + roles/tools; shared format, extended metadata)
  → AdaptationDatasetReader (role-preserving, bounded, no Java token IDs)
  → AdaptationSampleBuilder (HF tokenizer, chat template, loss masks, boundaries)
  → external training worker
```

The scratch path remains:

```
same .evodata → SimpleBPETokenizer → DatasetBuilder → EvoLlmTrainer
```

The two paths share preparation and archive format, not tokenization results.

### 15.7 Resource planning

- Reuse `NvidiaSmiGpuVramInspector` for fresh VRAM/free/process data.
- Reuse `MemoryAdmissionService` for host RAM/JVM pressure and reservations.
- New `AdaptationMemoryEstimator` computes:
  - weights bytes from safetensors header (actual dtype), not a display name;
  - full fine-tune: master weights + gradients + AdamW moments + activations;
  - LoRA: base weights + adapter params + adapter optimizer + activations;
  - QLoRA: quantized base + dequantization workspace + adapter + activations;
  - MoE: expert storage and routing workspace, with an explicit confidence level.
- Before training:
  1. inspect VRAM, GPU utilization, RAM, disk;
  2. identify Ollama/ENR GPU consumers from `GpuProcessInfo`;
  3. request unload only through authorized existing services (`OllamaService`/ENR);
  4. re-inspect and verify actual free VRAM;
  5. start only when the required bytes plus safety margin fit.
- Never terminate unrelated processes.
- CPU fallback only with a measured/estimated wall-clock warning; do not present CPU as
  practical for 6.7B/15.7B full training.

### 15.8 Evaluation architecture

Add `AdaptationEvaluationService`:

- fixed prompt suite (general language, Java 25, Eclipse RCP, OSGi, MCP, EVO
  architecture, coding/debugging, instruction following);
- identical tokenizer, prompts, generation parameters and precision for baseline and
  adapted model;
- executable checks where possible (Java compilation via `javax.tools.JavaCompiler`,
  exact assertions for deterministic tasks);
- held-out perplexity/loss on the same `.evodata` validation split;
- generation diversity/repetition/entropy via `ModelQualityEvaluator`;
- latency/VRAM/RAM measurements;
- regression thresholds and explicit `REGRESSION_DETECTED` findings;
- no automatic promotion on worse results;
- promotion record with user approval or auditable policy.

Reuse `ModelQualityEvaluator`; do not reuse `ModelEvaluationService` as the sole judge.

### 15.9 Registry/lineage architecture

Add `AdaptationExperimentStore` using the same atomic-write discipline as
`ForgeExperimentStore`, but with HF/PEFT fields:

- original model identity and checksums;
- tokenizer identity/hash;
- dataset IDs/fingerprints/checksums;
- objective and hyperparameters;
- backend/version/hardware;
- checkpoint history and adapter hash;
- evaluation results;
- export path/format/hash;
- promotion/deployment record.

The original model directory is never written to. The adapted model gets a new ID and
output directory. Adapter-only and merged exports are separate artifacts.

### 15.10 ENR/Ollama deployment

- Adapter-only: not directly registerable; keep as a Forge artifact with lineage.
- Merged HF: convert to GGUF with llama.cpp, quantize if requested, smoke-test with
  `llama-cli`.
- Register GGUF via `OllamaService.createModel(...)` (Modelfile) and/or place it where
  `EnrRuntime` discovers `llama-cpp:` artifacts.
- Verify real inference after registration; registration alone is not proof of quality.
- Keep the original model registered/available for rollback.

---

## 16. Implementation plan (stages)

### Stage 1 — Audit (this document)

No implementation changes. **COMPLETE.**

### Stage 2 — Design

Produce `FORGE_ADAPTATION_DESIGN.md` with:

- exact interfaces and package boundaries;
- detection rules and ambiguity handling;
- `.evodata` extension schema and migration rules;
- state machine and persistence schema;
- worker protocol and lifecycle;
- memory estimator formulas;
- evaluation suite and regression thresholds;
- UI component map and endpoint contract;
- test matrix.

No production code before the design is reviewed.

### Stage 3 — Compatibility foundation

- Add `PretrainedModelInspector` and `ModelCompatibilityReport`.
- Add Java structural inspection of `config.json`, safetensors index/headers, tokenizer
  files, precision, shards, parameter count, license, remote-code hash.
- Add backend `inspect` capability probe for tokenizer/chat-template verification.
- Add `TrainingModeDetector` with explicit user confirmation.
- Extend `ForgeTargetDetector`/`ForgeTargetType` only if needed; do not classify a model
  directory as training data.
- Tests: no model, dense DeepSeek, MoE DeepSeek, GGUF-only, missing tokenizer, invalid
  config, incomplete shards, unknown family, ambiguous target.

### Stage 4 — Data integration

- Extend `.evodata` metadata backward-compatibly.
- Add role-preserving `AdaptationDatasetReader` (or a bounded reader that uses
  `EvoDatasetArtifact`/`NormalizedSample` and preserves `messages`).
- Add `AdaptationDatasetMetadata` and dataset type/objective classification.
- Add `AdaptationSampleBuilder` using the model tokenizer/chat template and loss masks.
- Do not modify the scratch tokenization path.
- Tests: text, code, chat, instruction, tool calls, malformed conversations, duplicates,
  empty data, incompatible tokenizer, long sequences, special tokens, old `.evodata`
  regression.

### Stage 5 — Isolated training backend

- Add `AdaptationBackend`, `AdaptationBackendLocator`, `ProcessAdaptationBackend`.
- Add the Python worker with `inspect`, `train`, `resume`, `pause`, `cancel`, `evaluate`,
  `export`.
- Implement CPT first, then SFT, then LoRA, then QLoRA only if capability-proven.
- Add adapter/merged export and checkpoint validation.
- Add backend lifecycle health/version/timeout/kill-tree handling.
- Tests: CPT/SFT/LoRA/QLoRA, sequential CPT→SFT, checkpoint save/resume, cancellation,
  backend failure, unsupported capability, insufficient VRAM.

### Stage 6 — Monitoring/evaluation

- Feed adaptation progress/metrics into `ForgeSessionManager.TrainingTelemetry`.
- Add adaptation job persistence and restart recovery.
- Add baseline/adapted evaluation and regression detection.
- Add decision records and promotion policy.
- Tests: live metrics, pause/resume, cancellation, restart recovery, evaluation
  comparison, regression warning, no auto-promotion.

### Stage 7 — UI

- Add Model, Dataset, Strategy Studio, Live Control, Evaluation/Comparison,
  Feedback/Decision, Deployment workspaces inside the existing Forge surface.
- Use existing browser bridges and telemetry; no separate application.
- Hide unsupported controls; every control maps to a real endpoint.
- Tests: model selection/inspection, compatibility warnings, dataset preview,
  preparation config, strategy config, AUTO explanation/overrides, launch, live metrics,
  pause/resume, cancel, checkpoint inspection, error presentation, comparison,
  accept/reject recommendation, deployment, rollback, restart recovery.

### Stage 8 — Real DeepSeek experiment

- Prefer `deepseek-coder-6.7b-base` (dense Llama).
- Fix the isolated PyTorch sm_120 runtime first; verify a real GPU kernel.
- Run a small CPT/SFT or LoRA experiment; verify parameter/adapter changes, checkpoint
  resume, original checksum unchanged, and baseline/adapted comparison.
- Do not claim success from a process exit code; prove changed tensors.
- If the 6.7B LoRA bf16 path OOMs, use QLoRA only if bitsandbytes is proven, or document
  the blocker.
- V2 Lite only after the dense path works and with explicit `trust_remote_code` approval.

### Stage 9 — Full regression

- Re-run all Forge/scratch/data/model/ENR/UI tests.
- Add the new adaptation tests.
- Re-run the real experiment or a reproducible reduced experiment.
- Produce all six required reports and the acceptance matrix.

---

## 17. Test plan

### 17.1 Existing Forge regression

Run the existing Forge test classes, including at minimum:

- `ForgeDataPipelineEndToEndTest`
- `ForgeDatasetConfigMigrationTest`
- `ForgeAcquisitionIntegrationTest`
- `ForgeAutoConfiguratorTest`
- `ForgeDeviceSelectionTest`
- `ForgeDurationAndSyncTest`
- `ForgeExperimentStoreTest`
- `ForgeForensicTrainingAuditTest`
- `ForgeGpuVerificationServiceTest`
- `ForgeLifecycleStopPauseResumeAbortTest`
- `ForgeOrchestratorResumeTest`
- `ForgePageResourceIntegrityTest`
- `ForgeQuantizationPipelineTest`
- `ForgeResourceDiagnosticsTest`
- `ForgeSessionLifecycleRegressionTest`
- `ForgeSessionManagerIncrementalTest`
- `ForgeSessionResolutionTest`
- `ForgeSettingsDialogHardwareEstimationTest`
- `ForgeSettingsDialogLiveMonitorTest`
- `ForgeStepAccountingAndLossCorrectnessTest`
- `ForgeTargetTest`
- `ForgeTelemetryLrHistoryTest`
- `ForgeTelemetrySnapshotTest`
- `ForgeTrainingEstimationMeasurementsTest`
- `ForgeTrainingFinishAndOptimizationTest`
- `ForgeTrainingIntegrityAndSyncTest`
- `ForgeWorkflowE2ETest`
- `ForgeWorkflowTest`
- `ForgeWorkloadConsistencyTest`
- `LocalModeForgeIsolationTest`

Also run the shared data/model/trainer tests:

- `DatasetSelectionAndAdapterIntegrationTest`
- `UniversalDatasetPreparationPipelineTest`
- `StreamingTrainingDataTest`
- `AlpacaEvodataTrainingPipelineTest`
- `DatasetBuilderInstructionMaskTest`
- `PortableEvodataAdapterTest`
- `TrainingAndArtifactLifecycleVerificationTest`
- `EvoModelPersistentArtifactTest`
- `EvoNativeModelCoreTest`
- `EvoTrainedModelNativeInferenceTest`
- `EvoModelQuantizerTest`
- `DynamicModelSizingTest`
- `DatasetProfileTest` / `DatasetProfilerTest`
- `SimpleBPETokenizerDecoderTest` / `SimpleBPETokenizerPadTokenTest`

A scratch regression failure is a release blocker. Do not weaken or delete a test to make
the build pass.

### 17.2 Detection tests

- no model path → `TRAIN_FROM_SCRATCH`;
- 6.7B dense DeepSeek → `PRETRAINED_ADAPTATION`, `COMPATIBLE`;
- V2 Lite base → `PRETRAINED_ADAPTATION`, `PARTIALLY_COMPATIBLE`, remote-code warning;
- V2 Lite chat → instruct indication if verifiable;
- GGUF only → `INCOMPATIBLE` for gradient training;
- missing tokenizer → `INCOMPATIBLE`;
- incomplete shards → `INCOMPATIBLE`;
- unsupported architecture → `INCOMPATIBLE`;
- ambiguous folder (model + data) → confirmation required;
- model folder selected as dataset → explicitly rejected/misclassified prevention.

### 17.3 Dataset tests

- plain text, source code, chat, instruction, tool-call, mixed;
- malformed conversation rejected;
- duplicate/near-duplicate detection;
- empty dataset;
- incompatible tokenizer;
- long sequence/boundary behavior;
- special tokens and EOS;
- old 1.0/1.1 `.evodata` still loads and trains with scratch;
- adaptation metadata does not change scratch behavior;
- roles/tool calls survive the adaptation reader;
- the existing streaming reader behavior is not silently changed for scratch.

### 17.4 Training tests

- CPT;
- SFT;
- LoRA;
- QLoRA only if capability-proven;
- sequential CPT→SFT;
- checkpoint save/resume;
- pause/cancel;
- insufficient VRAM;
- CPU fallback with honest ETA;
- backend failure/timeout/kill-tree;
- invalid configuration;
- original model checksum unchanged;
- adapter parameters actually changed;
- no hidden process after completion/cancel.

### 17.5 Real DeepSeek experiment

Minimum viable experiment:

1. Inspect `deepseek-coder-6.7b-base`.
2. Establish a fixed baseline on 20–30 prompts; record tokenizer, precision, generation
   parameters and outputs.
3. Prepare a small but meaningful corpus from `forge-input` (Java/EVO/OSGi docs + a
   small chat/instruction sample) through `DatasetPreparationService`.
4. Generate a compatible `.evodata`; verify roles/tokenizer metadata.
5. Load original weights and original tokenizer in the isolated worker.
6. Perform real gradient-based LoRA (or QLoRA if proven) training for a modest number of
   steps.
7. Save a checkpoint; resume from it; prove optimizer/step continuation.
8. Export adapter; merge to a new directory.
9. Verify the original model files are byte-identical (checksums).
10. Run inference on baseline and adapted model with identical prompts.
11. Run executable/structural evaluation; record improvements and regressions.
12. Register/export to GGUF/Ollama/ENR if the format is compatible; verify inference.
13. Report exact model identity, parameters, precision, dataset, tokenizer, objective,
    hyperparameters, duration, GPU/RAM, loss, checkpoint verification, baseline/adapted
    results and limitations.

A process exit code of 0 is not evidence. Evidence must include changed adapter tensors,
checkpoint identity, original checksum equality and real generated outputs.

### 17.6 UI/integration tests

Use the existing SWT test patterns plus endpoint contract tests:

- model selection/inspection;
- compatibility warnings;
- dataset selection/preview;
- data preparation configuration;
- strategy configuration;
- AUTO recommendations and manual overrides;
- launch;
- live metrics;
- pause/resume;
- cancellation;
- checkpoint inspection;
- error presentation;
- evaluation comparison;
- accept/reject recommendation;
- deployment;
- rollback;
- restart and experiment recovery.

For the browser UI, test the HTML/JS resource contract and the backend endpoints; do not
claim full browser automation unless a real harness is added. A presenter/controller layer
should hold the testable logic.

---

## 18. Acceptance matrix (current baseline)

| ID | Criterion | Current status | Evidence / blocker |
|---|---|---|---|
| A01 | Existing Forge preserved | **NOT RE-VERIFIED** | Source and tests exist; full suite not executed in this audit. |
| A02 | Dynamic mode detection | **NOT IMPLEMENTED** | No `TrainingModeDetector` / `TRAIN_FROM_SCRATCH` / `PRETRAINED_ADAPTATION`. |
| A03 | DeepSeek architecture detection | **PARTIAL (audit only)** | Manual/runtime inspection of config/safetensors succeeded; no production inspector. |
| A04 | Model compatibility assessment | **NOT IMPLEMENTED** | No `ModelCompatibilityReport`. |
| A05 | Shared data preparation | **PARTIAL** | `DatasetPreparationService` is reusable; adaptation reader/tokenizer bridge missing. |
| A06 | Backward-compatible `.evodata` | **PARTIAL** | Format 1.1 works for scratch; adaptation metadata not implemented. |
| A07 | Correct DeepSeek tokenizer | **VERIFIED (probe) / NOT IMPLEMENTED (integration)** | `AutoTokenizer` works for both checkpoints; no Forge integration. |
| A08 | CPT implementation | **NOT IMPLEMENTED** | No backend/objective. |
| A09 | SFT implementation | **NOT IMPLEMENTED** | No chat-template builder/backend. |
| A10 | LoRA support | **NOT IMPLEMENTED** | No PEFT backend. |
| A11 | QLoRA support | **NOT IMPLEMENTED / UNVERIFIED** | No bitsandbytes; sm_120 support unverified. |
| A12 | Checkpoint recovery | **NOT IMPLEMENTED (adaptation)** | Scratch checkpointing exists but is EVO-specific. |
| A13 | Hardware management | **PARTIAL** | VRAM inspector and admission exist; adaptation estimator missing. |
| A14 | Evaluation | **NOT IMPLEMENTED (real)** | Forge evaluation is loss-only; UI `Evaluate Now` is fake. |
| A15 | Original model preserved | **NOT IMPLEMENTED** | No adaptation flow/checksum enforcement yet. |
| A16 | Model registry integration | **PARTIAL** | Ollama/ENR discovery exists; adaptation lineage store missing. |
| A17 | ENR integration | **PARTIAL** | `.evo`/GGUF/Ollama discovery exists; adapted export not implemented. |
| A18 | UI integration | **NOT IMPLEMENTED** | No adaptation workspaces. |
| A19 | No duplicate data pipeline | **DESIGN CONSTRAINT** | Must reuse `DatasetPreparationService`; do not create a third pipeline. |
| A20 | Isolated backend | **NOT IMPLEMENTED** | No external backend/lifecycle. |

No criterion is marked PASS. This is a Phase 1 audit, not an implementation acceptance run.

---

## 19. Risks to existing functionality

1. **Do not make the scratch trainer depend on adaptation.** The adaptation packages must
   only be imported by the controller/UI, never by `forge.trainer` or `forge.model`.
2. **Do not change `SimpleBPETokenizer` behavior.** It is bit-compatible with llama.cpp
   and is used by the scratch/GGUF path.
3. **Do not change `.evodata` semantics.** Add optional fields only; preserve format major
   1 and old artifact loading.
4. **Do not change the existing streaming reader semantics silently.** A role-preserving
   adaptation reader is safer than changing scratch behavior.
5. **Do not change `ForgeTargetDetector` in a way that classifies datasets as models.**
   Add explicit model-path detection and tests.
6. **Do not change `ForgeSessionManager` telemetry fields incompatibly.** Add adaptation
   job records; do not repurpose EVO trainer maps.
7. **Do not reuse `TrainingCheckpoint` for HF/PEFT.** It cannot represent those weights.
8. **Do not reuse `HuggingFaceExporter`.** It is not a real HF exporter.
9. **Do not reuse `GGUFValidator` for DeepSeek V2.** It validates the EVO Llama layout.
10. **Do not register an unverified model.** Original model remains available; promotion
    is explicit.
11. **Do not run `trust_remote_code` automatically.** It is arbitrary code execution.
12. **Do not require Python at application startup.** The feature must fail closed with a
    clear diagnostic.
13. **Do not let the external worker write to the original model or dataset directory.**
14. **Do not create hidden processes.** Track PID/descendants; terminate on completion,
    cancel, timeout and application shutdown.
15. **Do not claim success from loss alone.** Verify changed tensors, checkpoint integrity,
    baseline/adapted comparison and original checksum.

---

## 20. Blockers and limitations

### Hard blockers for the real DeepSeek experiment

1. **No compatible GPU PyTorch build.** `torch 2.7.1+cu126` has no sm_120 kernels; a GPU
   op fails. Install a cu128-or-newer PyTorch in an isolated venv and verify.
2. **No PEFT/TRL/bitsandbytes.** `peft`, `trl`, `bitsandbytes` are absent.
3. **16 GB VRAM.** Full fine-tuning of 6.7B is impossible; LoRA bf16 is borderline;
   QLoRA is the likely path but unverified on sm_120.
4. **V2 Lite is 31.4 GB BF16 and MoE.** It cannot be loaded bf16 on GPU without offload;
   it requires remote code and more complex memory planning.

### Implementation blockers (not environment)

1. No adaptation code exists.
2. No HF model inspector/tokenizer integration.
3. No role-preserving adaptation reader/sample builder.
4. No adaptation job state machine/persistence.
5. No external backend.
6. No real baseline/adapted evaluation.
7. No adaptation UI/workspaces.
8. No adaptation lineage/promotion store.

### Limitations to disclose

- The audit did not run the Forge test suite; current pass/fail status is NOT VERIFIED.
- The audit did not load the full 6.7B/15.7B models; parameter counts came from safetensors
  headers and config, which is exact for tensor element counts.
- QLoRA sm_120 support is not verified.
- CPU fallback timing for 6.7B/15.7B is not measured; it must not be presented as
  practical without measurement.
- The existing Forge UI has fake evaluation/status behavior that must not be reused.
- The existing `.evodata` streaming path drops roles; adaptation must use a different
  reader.
- The existing `HuggingFaceExporter` and `GGUFValidator` are not compatible with DeepSeek.

---

## 21. Recommended first implementation slice

To reach a real, defensible result with minimal risk:

1. Build the isolated Python adaptation runtime and prove a real sm_120 GPU kernel.
2. Implement `PretrainedModelInspector` for dense Llama/DeepSeek 6.7B (config/safetensors/
   tokenizer) and return a compatibility report.
3. Implement the role-preserving `.evodata` reader and a DeepSeek-tokenizer SFT/CPT
   sample builder.
4. Implement the `AdaptationBackend` + process worker with `inspect`, `train`, `pause`,
   `cancel`, `resume`, `evaluate`, `export`.
5. Implement LoRA on `deepseek-coder-6.7b-base` with a small corpus; verify changed
   adapter tensors, checkpoint resume and original checksum.
6. Add baseline/adapted evaluation and a real UI live/evaluation surface.
7. Only then attempt QLoRA and V2 Lite.

Do not attempt V2 Lite first. Do not attempt full fine-tuning. Do not claim DeepSeek
adaptation from GGUF inference files.

---

## 22. Files and components inspected

### Forge modules and core files

- `eu.kalafatic.evolution.forge.model/src/eu/kalafatic/evolution/forge/model/llm/EvoLlmModel.java`
- `.../llm/EvoLlmArchitecture.java`
- `.../llm/EvoModelSerializer.java`
- `.../llm/EvoModelArtifact.java`
- `.../llm/ModelMetadata.java`
- `.../llm/EvoModelQuantizer.java`
- `.../protocol/EvoModelReader.java`
- `.../protocol/EvoModelInspector.java`
- `.../protocol/EvoModelIntegrity.java`
- `.../source/ForgeModelSource.java`
- `.../source/ForgeModelSourceFactory.java`
- `.../target/ForgeTarget.java`
- `.../target/ForgeTargetDetector.java`
- `.../target/ForgeTargetType.java`
- `.../target/ForgeTargetValidator.java`

- `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/api/artifact/EvoDatasetArtifact.java`
- `.../api/NormalizedSample.java`
- `.../api/NormalizedMessage.java`
- `.../api/TrainingSample.java`
- `.../api/TrainingSampleType.java`
- `.../api/DatasetProfile.java`
- `.../api/source/DatasetItem.java`
- `.../api/source/DatasetPreparationContext.java`
- `.../api/source/DatasetSourceConfig.java`
- `.../api/source/DatasetSourceStats.java`
- `.../api/service/DatasetPreparationResult.java`
- `.../impl/service/DatasetPreparationService.java`
- `.../impl/DatasetBuilder.java`
- `.../impl/StreamingTrainingData.java`
- `.../impl/StreamingNormalizedData.java`
- `.../impl/collector/DataPreparationPipeline.java`
- `.../impl/source/DatasetMetadataFilter.java`
- `.../impl/source/adapters/*.java`

- `eu.kalafatic.evolution.forge.tokenizer/src/eu/kalafatic/evolution/forge/tokenizer/impl/SimpleBPETokenizer.java`
- `.../impl/EvoTokenizer.java`
- `.../api/Tokenizer.java`

- `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/impl/llm/EvoLlmTrainer.java`
- `.../device/GpuTrainingAdapter.java`
- `.../device/ForgeDeviceSelector.java`
- `.../api/TrainingCheckpoint.java`
- `.../api/TrainingResult.java`

- `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/ForgeOrchestratorImpl.java`
- `.../service/impl/SelfEvoForgingServiceImpl.java`
- `.../service/impl/ForgeAutoConfigurator.java`
- `.../service/impl/ForgePreflightValidator.java`
- `.../service/impl/ForgeExperimentStore.java`
- `.../service/sizing/AutoSizingService.java`
- `.../service/sizing/HardwareProfile.java`
- `.../service/sizing/DatasetProfiler.java`
- `.../service/gpu/TrainingMemoryEstimator.java`
- `.../service/gpu/TrainingMemoryRequest.java`
- `.../service/gpu/GpuAdmissionService.java`
- `.../service/gpu/NvidiaSmiGpuVramInspector.java`
- `.../service/gpu/GpuVramSnapshot.java`
- `.../service/memory/MemoryAdmissionService.java`
- `.../diagnostics/ForgeResourcePreflight.java`
- `.../diagnostics/CpuMemoryEstimator.java`
- `.../api/ForgeJob.java`
- `.../api/ModelInfo.java`

- `eu.kalafatic.evolution.forge.agent.api/src/eu/kalafatic/evolution/forge/agent/export/OllamaExporter.java`
- `.../export/HuggingFaceExporter.java`
- `.../export/LlamaCppBuilder.java`
- `.../export/LlamaCppRunner.java`
- `.../gguf/GGUFReader.java`
- `.../gguf/GGUFValidator.java`

### Controller / Darwin / server

- `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/LLMDarwinEngine.java`
- `.../selfdev/DarwinEngineFactory.java`
- `.../orchestration/ForgeSessionManager.java`
- `.../orchestration/OrchestratorServiceImpl.java`
- `.../orchestration/EvolutionServer.java`
- `.../services/ModelEvaluationService.java`
- `.../manager/OllamaService.java`
- `.../manager/ProjectModelManager.java`
- `.../manager/ModelStateStore.java`
- `.../orchestration/develop/executor/ProcessExecutorImpl.java`
- `.../orchestration/develop/executor/SandboxProcessExecutor.java`
- `.../harness/HarnessSupervisor.java`
- `.../harness/OpenCodeCodingHarnessAdapter.java`

### ENR

- `eu.kalafatic.evolution.enr/src/eu/kalafatic/evolution/enr/EnrRuntime.java`
- `.../EnrMain.java`
- `.../EnrInferenceEngine.java`
- `.../EnrLlmProvider.java`
- `.../EnrHttpServer.java`

### View / UI

- `eu.kalafatic.evolution.view/src/eu/kalafatic/evolution/view/editors/pages/ForgePage.java`
- `.../dialogs/ForgeSettingsDialog.java`
- `.../dialogs/ForgeTelemetrySnapshot.java`
- `.../editors/pages/aichat/ForgeStatusGroup.java`
- `.../editors/pages/ForgePageFactory.java`
- `.../editors/pages/AiCommanderPage.java`
- `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/forge.html`
- `.../mutation.html` (pattern reference only)

### Tests

- Forge tests listed in §17.1 under
  `eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/tests/`.
- Data/model/trainer tests listed in §17.1.
- Available Surefire report:
  `eu.kalafatic.evolution.controller.tests/target/surefire-reports/eu.kalafatic.evolution.controller.tests.ForgeForensicTrainingAuditTest.txt`
  (22/22 PASS at the time of that report; historical, not re-executed here).

### Local model artifacts

- `/home/petr/workspace/forge-input/deepseek-coder-6.7b-base`
- `/home/petr/workspace/forge-input/DeepSeek-Coder-V2-Lite-Base`
- `/home/petr/.cache/huggingface/hub/models--deepseek-ai--DeepSeek-V2-Lite-Chat`
- `/home/petr/.cache/huggingface/hub/models--deepseek-ai--deepseek-llm-7b-chat`
- GGUF files under `/home/petr/Downloads/evo/` and
  `/home/petr/Projects/AI/DeepSeek/Online/ai-models/` (inference-only).

### Python / hardware

- `/home/petr/Projects/AI/ai_env`
- `/home/petr/hf-env`
- `/home/petr/venvs/hf`
- `/home/petr/Projects/Python/VS/.venv`
- `nvidia-smi`, `/usr/lib/jvm/*`, `free`, `lscpu`, `df`.

---

## 23. Final audit conclusion

Forge is a credible **scratch** training system with a reusable data pipeline and a
working native model ecosystem. It is not yet a pretrained-model adaptation system.

The correct architecture is not to extend `EvoLlmTrainer` to understand DeepSeek, and not
to rewrite the scratch pipeline. The correct architecture is:

- keep the scratch system unchanged;
- reuse shared preparation, `.evodata`, hardware inspection, telemetry, export and ENR
  discovery;
- add a separate adaptation subsystem with its own detection, compatibility report,
  state machine, persistence, evaluation and UI;
- use an isolated external Python backend for real DeepSeek CPT/SFT/LoRA/QLoRA, with
  explicit lifecycle and no mandatory Python at application startup;
- never treat GGUF inference files as trainable;
- never overwrite original weights;
- never promote a model on worse evaluation results without explicit user approval.

The first real target should be `deepseek-coder-6.7b-base` (dense Llama). The immediate
precondition is a working sm_120 PyTorch environment. The first implementation slice
should be inspection + data integration + a minimal LoRA/CPT backend, not UI breadth.

---

## 24. Audit integrity statement

This was a **read-only architecture audit**. No application source, configuration,
database, model weights, datasets, build outputs or running application state were
modified. The only file created is this audit document. No Git commands were executed. No
tests were executed; existing test sources and one available Surefire report were
inspected. The model/tokenizer/GPU probes were read-only. Historical reports are clearly
marked as historical and were not treated as current verification.
