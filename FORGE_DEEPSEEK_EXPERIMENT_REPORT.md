# EVO FORGE — DEEPSEEK 6.7B EXPERIMENT REPORT

**Date:** 2026-12-11  
**Model:** `deepseek-coder-6.7b-base`  
**Path:** `/home/petr/workspace/forge-input/deepseek-coder-6.7b-base`  
**Experiment type:** correctness-focused LoRA CPT and LoRA SFT on the real checkpoint  
**Result:** real training, real checkpoints, real adapter tensors and real baseline/adapted
generation. No production-quality domain improvement is claimed.

---

## 1. Model identity and integrity

### 1.1 Identity

| Property | Value |
|---|---|
| Model ID | `deepseek-coder-6.7b-base` |
| Architecture | `LlamaForCausalLM` |
| Model type | `llama` (dense) |
| Parameters | **6,740,512,768** (6.741B) |
| Layers | 32 |
| Hidden size | 4096 |
| Attention heads | 32 |
| Intermediate size | 11008 |
| Vocabulary | 32256 |
| Max positions | 16384 |
| RoPE scaling | linear factor 4 |
| Precision | BF16 |
| Weight format | safetensors, 2 shards |
| Tokenizer | `LlamaTokenizerFast`, 32022 logical tokens |
| BOS | `<｜begin▁of▁sentence｜>` id 32013 |
| EOS | `<｜end▁of▁sentence｜>` id 32014 |
| Pad | EOS id 32014 |
| Chat template | **absent** |
| Remote code | not required |
| License | `LICENSE` present (DeepSeek License Agreement) |

### 1.2 SHA-256 evidence

```text
d6e95333839ce9726d6619ae3e055dd2cbf854f003bc45c426e0550860fa6448  config.json
ef48ebdc8546c2d8092349d321f1d162de804a1c8900df2b615c7dc8b02ce141  tokenizer.json
c185a68412e595b34f9a32a2ffd68b726a1286b0936a2b616e7d1a236197fc48  tokenizer_config.json
aee1459302885cf8614f024bd29adae66b518baf640dea6ed8abb2a39aece832  generation_config.json
726f9234cc8761581e25ac3555e69683b7ef02a1a913358398ec296c8a6bac58  model-00001-of-00002.safetensors
aca644afc72b8f4e86910c5bd130b32d5e21c92120a820b085e69b0a3a44ac53  model-00002-of-00002.safetensors
```

The test verified that `config.json` was unchanged before and after training. The
original shard files were never written by the worker; the adapter and checkpoints were
created in a separate job directory.

---

## 2. Runtime and GPU

| Property | Value |
|---|---|
| Python | 3.12.3 |
| PyTorch | **2.9.1+cu128** |
| CUDA runtime | 12.8 |
| GPU | NVIDIA GeForce RTX 5070 Ti |
| Compute capability | **12.0 (sm_120)** |
| GPU arch list | `sm_70, sm_75, sm_80, sm_86, sm_90, sm_100, sm_120` |
| Real GPU matmul | **PASS** |
| BF16 | supported |
| transformers | 4.52.4 |
| peft | 0.16.0 |
| trl | 0.19.1 |
| bitsandbytes | 0.47.0 |
| QLoRA 4-bit probe | **FAIL** on this runtime; QLoRA reported unavailable |
| 6.7B BF16 load peak | 12,864 MiB allocated (13,465 MiB process used) |
| VRAM after unload | 587 MiB used / 15,255 MiB free (released) |
| Ollama load/stop | 13,303 MiB used → 284 MiB used after `ollama stop` |
| Insufficient-VRAM guard | `INSUFFICIENT_VRAM` at 3.27 GB free (weights need 13.48 GB) |
| CPU fallback | tiny model, 1 step, finite loss 10.362, adapter saved |

The existing `ai_env` was not modified. Its `torch 2.7.1+cu126` build has no sm_120
kernels and was not used.

---

## 3. Dataset

### 3.1 CPT experiment

Prepared through the shared `DatasetPreparationService` from real repository
documentation and Java source:

- `docs/ARCHITECTURE_GUIDELINES.MD`
- `docs/DARWIN.MD`
- `docs/PROJECT_STRUCTURE.md`
- `ADarwinEngine.java`
- `TaskPlanner.java`
- `ForgeOrchestratorImpl.java`

`.evodata`:

- Path: `/tmp/evo-adapt-experiment-14858782364577168294/deepseek-domain.evodata`
- Size: 63,322 bytes
- Format: 1.1
- Samples: 6 total, 5 train, 1 validation
- Estimated tokens: 25,996
- Duplicates: 0
- Rejected: 0
- Train/val leakage: 0
- `data.jsonl` SHA-256: `f0baa79469e567d04d543f1cdb38c54a2df835aad6ea2c866735c9744856381c`
- `val_data.jsonl` SHA-256: `6898455dff2708176e75e52c7dfeff7dcebd9ad7abb8a69391041f889b03e911`

### 3.2 SFT experiment

Prepared through the same service from an explicit instruction/response JSONL covering
OSGi, Java 25, EVO IterationManager, Eclipse RCP and MCP.

`.evodata`:

- Path: `/tmp/evo-adapt-experiment-6879460019468272283/deepseek-sft.evodata`
- Size: 2,727 bytes
- Samples: 5 total, 4 train, 1 validation
- Estimated tokens: 158
- Duplicates: 0
- Rejected: 0
- Fingerprint recorded in lineage:
  `sha256:f7e783b13beb532276f6dfef7a0ca390cfb9b551f053d3d299e9f5656066c616`
- `data.jsonl` SHA-256: `6052f50fcbdd4bf5a25f2f9b48fa45052bba21b1f1aff00cb5b920e8a41fc628`
- `val_data.jsonl` SHA-256: `761264e76eb05bd5bfdf75c8176e1d2c02cfe9dd7be4b6cd4268330fb1c805a0`

---

## 4. Training configuration

| Parameter | CPT | SFT |
|---|---|---|
| Objective | CPT | SFT |
| Method | LoRA | LoRA |
| Base model | DeepSeek-Coder-6.7B-Base | DeepSeek-Coder-6.7B-Base |
| LoRA rank | 8 | 8 |
| LoRA alpha | 16 | 16 |
| LoRA dropout | 0.05 | 0.05 |
| Target modules | default Llama linear modules | default Llama linear modules |
| Max sequence length | 128 | 128 |
| Batch size | 1 | 1 |
| Gradient accumulation | 1 | 1 |
| Epochs | 1 | 1 |
| Max optimizer steps | 2 | 2 |
| Learning rate | 2e-4 | 2e-4 |
| Precision | BF16 | BF16 |
| Checkpoint interval | 1 | 1 |
| SFT format | n/a | `plain_completion` (explicit) |

The 6.7B base model has no chat template. The SFT experiment therefore used the
explicit `plain_completion` instruction/response format; no chat template was invented.

---

## 5. Measured training evidence

### 5.1 CPT

Job: `/tmp/evo-adapt-experiment-14858782364577168294/cc41df03-9cc6-44d4-bd85-0fbbcf740fd9`

| Step | Loss | Checkpoint |
|---|---|---|
| 1 | 0.805024 | `checkpoint-1` |
| 2 | 2.550482 | `checkpoint-2` |

- Final result: `COMPLETED`
- Adapter: 80,013,120 bytes
- Optimizer: 160,285,027 bytes per checkpoint
- Adapter tensors: 448, all F32
- Adapter trainable elements: 19,988,480
- Checkpoint 1 → checkpoint 2 changed elements: **19,988,480 / 19,988,480**
- Original config hash unchanged.

The single-sample batches make the loss trajectory non-monotonic; the experiment proves
real gradient updates, not convergence.

### 5.2 SFT

Job: `/tmp/evo-adapt-experiment-6879460019468272283/8891ef0f-c77f-41a9-a756-e5e32cc4e869`

| Step | Loss | Grad norm | Tokens/s | VRAM | RAM |
|---|---|---|---|---|---|
| 1 | 2.676552 | 0.736202 | 30.90 | 14,555,217,920 B | 1,994,211,328 B |
| 2 | 3.536512 | 1.241285 | 42.68 | 14,555,217,920 B | 2,001,362,944 B |

- Training elapsed (job `elapsedMs`): 12,025 ms (model load excluded from step timing but
  included in the job)
- Final result: `COMPLETED`
- Adapter: 80,013,120 bytes
- Optimizer per checkpoint: 160,285,027 bytes
- Original config hash unchanged
- 4 train records / 1 validation record
- SFT prompt masking: prompt tokens set to -100; final prompt position predicts the first
  response token

The observed VRAM peak is about **13.55 GiB used** on a 16 GB card, leaving little
headroom. This is consistent with the LoRA-bf16 estimate; QLoRA would be the safer
production path if its 4-bit kernel support is established.

---

## 6. Evaluation

Evaluation ran the original and adapted model with the same six prompts, tokenizer,
greedy generation and 64 new tokens. The comparison is in:

`/tmp/evo-adapt-experiment-6879460019468272283/8891ef0f-c77f-41a9-a756-e5e32cc4e869/evaluation/comparison.json`

### 6.1 Result summary

- Baseline and adapted outputs were both non-empty for Java, OSGi, MCP, EVO and coding
  prompts.
- The Eclipse RCP prompt produced blank output in both baseline and adapted models;
  it was marked degenerate in both, not an adapted-only regression.
- The OSGi answer changed between baseline and adapted; the adapted answer was shorter
  and did not demonstrate a measurable improvement.
- `criticalRegression` = **false**.
- Java compilation checks were **false for both** baseline and adapted outputs; the
  generated snippets were incomplete. This is reported honestly, not scored as a pass.
- No catastrophic forgetting or adapted-only degeneration was observed in this small
  six-prompt set.
- No production-quality improvement is claimed from two optimizer steps on 4–5 records.

### 6.2 Evaluation limitations

- Six prompts and two optimizer steps cannot establish domain improvement.
- The Java compilation check is a real executable check, but the model's snippets were
  incomplete.
- Semantic quality requires a larger, versioned benchmark; the implementation does not
  fabricate a semantic score.

### 6.3 Repetition root-cause diagnosis (controlled experiment)

The historical evaluation above used **greedy decoding** (`do_sample=False`, 64 new
tokens). That is the critical confound. A controlled experiment re-ran identical prompts
and settings across the original model, the original + adapter, the merged model and the
GGUF in Ollama, isolating training from generation and conversion.

Prompts: general explanation, Java 25 code, Eclipse RCP, OSGi, process/thread, instruction
following. Settings: `greedy_eval` (`do_sample=False`, 64) and `sampled_rep`
(`temperature=0.7`, `top_p=0.9`, `repetition_penalty=1.15`, 96).

| Model | Setting | Avg repetition | Avg distinct | EOS reached | Degenerate/empty |
|---|---|---:|---:|---:|---:|
| base | greedy | 0.283 | 0.476 | **0/6** | 1 |
| base | sampled+penalty | 0.010 | 0.777 | 4/6 | 1 |
| base + adapter | greedy | 0.227 | 0.505 | **0/6** | 1 |
| base + adapter | sampled+penalty | 0.002 | 0.779 | 3/6 | 1 |
| merged | greedy | 0.180 | 0.543 | **0/6** | 1 |
| merged | sampled+penalty | 0.028 | 0.754 | 2/6 | 1 |

**Adapters vs merge correctness (greedy, deterministic):** for `osgi`, `tech` and `instr`
the base+adapter and merged outputs are byte-identical to each other and differ from the
base model. For `general`, `java25` and `rcp` no adapter effect was expected after two
steps and all three are identical. This proves the adapter is actually applied and the PEFT
merge reproduces adapter behavior exactly; it also rules out "adapter not loaded" and
"merge wrong" as causes of the repetition.

**GGUF / Ollama (same model, controlled options):**

| Setting | Avg repetition | EOS (`done_reason=stop`) | Notes |
|---|---:|---:|---|
| greedy (`temperature=0`) | up to 0.447 | 0/6 (`length`) | RCP prompt produced only newlines |
| sampled+penalty | ~0.0–0.02 | 4/6 | coherent, terminated answers |

Conclusion of the diagnosis:

- Repetition originates from the **inference configuration** (greedy decoding, no
  repetition penalty, no reliable EOS), not from CPT/SFT formatting, loss masking, label
  shifting, padding/attention masks, adapter loading, merging or GGUF conversion.
- The base model alone already repeats under greedy decoding, so the adapted model cannot
  be blamed for it.
- Training itself is correct but statistically negligible (4 SFT records, 2 optimizer
  steps). Insufficient data is a **quality** limitation, not the repetition cause.
- A longer training run would not fix greedy-decoding repetition, so no longer run is
  justified for this symptom. Real domain improvement would require a real corpus and a
  benchmark, which is not claimed here.

Fixes implemented after the diagnosis:

- `evo_forge_adaptation_worker.generate` now samples (`temperature=0.7`, `top_p=0.9`,
  `repetition_penalty=1.15`), passes the EOS token and uses a fixed seed for reproducibility.
- Evaluation records `terminated` and `newTokens` per prompt.
- Ollama registration writes `temperature 0.7`, `top_p 0.9`, `repeat_penalty 1.15`
  (previously only `temperature 0.2` and `num_ctx`).

Re-running the pipeline evaluation with the fixed configuration produced: baseline average
repetition **0.026**, adapted **0.031**, zero degenerate outputs in either model, and EOS
termination **2/6 adapted vs 0/6 baseline**. The previously "blank" Eclipse RCP prompt now
returns a relevant `plugin.xml` answer. These are honest measurements; the small training
effect is not presented as domain improvement.

---

## 7. Checkpoint and adapter verification

- `checkpoint-1` and `checkpoint-2` contain:
  - `adapter_config.json`
  - `adapter_model.safetensors`
  - `optimizer.pt`
  - `trainer_state.json`
  - tokenizer files
- `adapter_config.json` reports `peft_type: LORA`.
- Every adapter element changed between checkpoint 1 and checkpoint 2.
- The adapter can be reloaded by PEFT (`adapter_model.safetensors` is a real safetensors
  file, 80 MB).
- The original model directory was never used as an output directory.

---

## 8. Export and ENR/Ollama deployment

The SFT adapter was exported through the worker:

```text
adapter: <job>/adapter/adapter_model.safetensors (80,013,120 bytes)
merged:  <job>/merged (13 GB, 3 safetensors shards, tokenizer/config)
```

llama.cpp conversion:

```bash
~/.evo/forge-adaptation/venv/bin/python \
  /home/petr/git/llama.cpp/convert_hf_to_gguf.py <job>/merged \
  --outfile <job>/gguf/model.gguf --outtype bf16
```

Result:

- `n_tensors = 291`, `total_size = 13.5G`
- architecture `llama`, 6.7B parameters, context 16384, embedding 4096,
  key/value heads 32, RoPE linear, BF16
- GGUF written successfully

Ollama registration:

```bash
ollama create deepseek-coder-6.7b-base-adapted -f <job>/gguf/Modelfile
```

Result: `success`; `ollama list` shows:

```text
deepseek-coder-6.7b-base-adapted:latest  9679dcc2c45d  13 GB
```

`ollama show` reports `architecture llama`, `parameters 6.7B`, `context length 16384`,
`embedding length 4096`, `quantization BF16`.

A real inference smoke test was executed:

```bash
ollama run deepseek-coder-6.7b-base-adapted "What is OSGi? Answer briefly."
```

The model loaded and generated output, but the output was degenerate/repetitive
(`A fragment is a bundle that is used to provide a service.` repeated). This is consistent
with a two-step SFT run on four records; it is **not** a quality PASS. It proves the
exported artifact is loadable and ENR/Ollama-visible, not that the adaptation improved
quality.

## 9. Reproduction commands

```bash
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
cd /home/petr/git/evolution-221126
./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=ForgeAdaptationCoreTest,ForgeAdaptationBackendTest,ForgeAdaptationUiResourceIntegrityTest,ForgeAdaptationDeepSeekExperimentTest
```

Environment:

```bash
~/.evo/forge-adaptation/venv/bin/python -c \
  'import torch; print(torch.__version__, torch.version.cuda, torch.cuda.get_arch_list())'
```

---

## 10. Final conclusion

The implementation successfully:

- inspected the real DeepSeek checkpoint;
- loaded the original BF16 weights and original tokenizer;
- ran real LoRA CPT and SFT forward/backward/optimizer updates;
- produced real adapter tensors and optimizer checkpoints;
- paused and resumed from a real checkpoint;
- preserved the original model files;
- ran real baseline/adapted inference and a structural comparison;
- merged the adapter into a new model;
- converted the merged model to a 13.5 GB BF16 GGUF;
- registered `deepseek-coder-6.7b-base-adapted` in Ollama and ran real inference;
- activated it through the new health-gated deployment path (live smoke test) and rolled
  back to the previous identity.

It did **not** produce a production-quality domain adaptation. Two optimizer steps on
tiny datasets are a correctness experiment. The earlier repetitive output was traced to
greedy decoding (see §6.3), not to training or conversion; the worker and registration now
use sampled decoding with a repetition penalty. QLoRA is not available on the tested
runtime because the real 4-bit probe fails; it is reported as unavailable rather than
simulated. DeepSeek V2 Lite MoE was not trained in this experiment.

Separate acceptance dimensions:

| Dimension | Result |
|---|---|
| Training implementation correctness | PASS (real forward/backward/optimizer, checkpoints, resume) |
| Actual model quality improvement | NOT_VERIFIED (4 records, 2 steps) |
| Export / GGUF conversion | PASS (merge equals adapter behavior; 13.5 GB BF16 GGUF) |
| Deployment / registration | PASS |
| Activation / rollback | PASS (live smoke test, reversible) |
| UI acceptance | PASS at HTTP/resource level; manual browser procedure provided |
