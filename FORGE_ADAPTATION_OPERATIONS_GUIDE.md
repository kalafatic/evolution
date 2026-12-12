# EVO FORGE — ADAPTATION OPERATIONS GUIDE

## 1. Runtime layout

The adaptation feature has two parts:

- Java orchestration in `eu.kalafatic.evolution.controller` (adaptation packages).
- An optional isolated Python worker in the controller bundle resources.

The JVM never loads PyTorch. The worker is started only by an explicit adaptation job.

### Runtime locations

- Worker source/resource:
  `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/adaptation/evo_forge_adaptation_worker.py`
- Python environment:
  `~/.evo/forge-adaptation/venv`
- Job state:
  `workspace/forged/output/adaptation/<jobId>` when `ResourceManager` is available,
  otherwise `~/.evo/forge-adaptation/jobs/<jobId>`.
- Per-job files:
  `request.json`, `status.json`, `events.jsonl`, `result.json`, `worker.stdout.log`,
  `worker.stderr.log`, `checkpoints/`, `adapter/`, `merged/`, `gguf/`, `evaluation/`,
  `lineage.json`.

## 2. Installing the isolated runtime

Do not modify the system Python or the pre-existing `ai_env`. Use a dedicated venv:

```bash
uv venv ~/.evo/forge-adaptation/venv --python /usr/bin/python3.12
uv pip install --python ~/.evo/forge-adaptation/venv/bin/python \
    --index-url https://download.pytorch.org/whl/cu128 torch==2.9.1
uv pip install --python ~/.evo/forge-adaptation/venv/bin/python \
    -r eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/adaptation/requirements-adaptation.txt
```

The exact PyTorch build must contain `sm_120` kernels. The historical
`torch 2.7.1+cu126` build does **not**; a GPU op fails with
`no kernel image is available for execution on the device`.

Verify:

```bash
~/.evo/forge-adaptation/venv/bin/python - <<'PY'
import torch
print(torch.__version__, torch.version.cuda, torch.cuda.get_arch_list())
a = torch.randn(128,128, device="cuda"); b = a @ a; torch.cuda.synchronize()
print("gpu matmul OK")
PY
```

Expected: `sm_120` is present in the arch list and the matmul succeeds.

### Runtime discovery

1. `-Devo.forge.adaptation.python=/path/to/python`
2. `EVO_FORGE_ADAPTATION_PYTHON`
3. `~/.evo/forge-adaptation/venv/bin/python`

If none is available, Forge reports `BACKEND_UNAVAILABLE`. Scratch training and ENR are
not affected.

## 3. Backend capability checks

The worker's `capabilities` operation reports:

- Python, torch, CUDA, transformers, peft, trl, bitsandbytes versions;
- GPU name and compute capability;
- real GPU matmul result;
- bf16 support;
- QLoRA status from a real 4-bit quantize/dequantize probe.

QLoRA is advertised only when the 4-bit probe passes. Package presence alone is not
sufficient. As of the initial implementation, `bitsandbytes==0.47.0` is installed but the
4-bit probe on this RTX 5070 Ti fails; QLoRA is therefore honestly reported unavailable.

## 4. Model requirements

### Supported first target

`/home/petr/workspace/forge-input/deepseek-coder-6.7b-base`

- Dense `LlamaForCausalLM`, 6.741B parameters, BF16 safetensors, 2 shards.
- No `trust_remote_code`.
- No native chat template; SFT requires `plain_completion` (explicit instruction/response)
  or another verified format.

### Evaluated but not the first target

`DeepSeek-Coder-V2-Lite-Base` / `DeepSeek-V2-Lite-Chat` — DeepSeek V2 MoE, 15.7B
parameters, 31.4 GB BF16, requires `trust_remote_code`. It requires explicit approval and
has not been trained in the first experiment.

### Rejected

GGUF files are inference/quantization artifacts. They are reported
`GGUF_INFERENCE_ONLY` and are not accepted as gradient-training checkpoints.

## 5. Data preparation

Use the existing Forge dataset preparation:

- Select source files/folders.
- The shared `DatasetPreparationService` handles import, normalization, deduplication,
  quality filtering and `.evodata` creation.
- A model directory is rejected as a dataset source.
- `.evodata` format major version remains 1. Adaptation metadata is optional and is
  ignored by the scratch trainer.
- DeepSeek token IDs are not stored; the worker tokenizes with the model's tokenizer.

### SFT format

For the 6.7B base model:

- `plain_completion` uses:
  `### Instruction:\n...\n\n### Response:\n...` and masks the prompt.
- `deepseek_chat` requires a tokenizer with a chat template.
- An empty format is `REQUIRES_CONFIGURATION`.

For V2 Lite Chat, `deepseek_chat` can use the model's native template.

## 6. Running a job

1. Create the job in the Adaptation Studio.
2. Review the compatibility report and resource estimate.
3. Press **Start**.
4. Monitor status/metrics/events.
5. Pause at a safe step if needed; resume from the checkpoint.
6. Run **Evaluate**.
7. Inspect the comparison and regressions.
8. Export adapter/merged model; convert to GGUF when llama.cpp is available.
9. Register the GGUF with Ollama/ENR.
10. Run a real inference smoke test.
11. Record an explicit promotion decision.
12. Activate the registered model (health + smoke test), or roll back to the previous one.

Deployment state is persisted in `deployments/deployments.json` under the adaptation
root. Activation requires `APPROVE` and a `REGISTERED:` model; it never overwrites the
original weights.

## 7. Checkpoints

A checkpoint contains:

- `adapter_config.json`
- `adapter_model.safetensors`
- tokenizer files
- `optimizer.pt`
- `trainer_state.json` (step/epoch/loss/objective)

Resume verifies that the latest checkpoint directory exists and contains
`adapter_config.json` for LoRA jobs. A missing/invalid checkpoint results in
`RECOVERABLE_FAILURE`, not a silent restart from zero.

Pause writes `pause.request` and sends SIGTERM; the worker checkpoints, writes `PAUSED`
and exits. Cancel writes `cancel.request`, sends SIGTERM, then kills the process tree if
it does not exit within the grace period.

## 8. Evaluation

Evaluation runs the original model and the adapted model with the same prompts and
generation settings, then compares:

- real outputs;
- latency;
- distinct-token ratio/repetition/degeneration;
- EOS termination and new-token count per prompt;
- Java compilation for Java prompts (Java-side enrichment);
- critical regression flag.

Generation uses sampled decoding (`temperature=0.7`, `top_p=0.9`,
`repetition_penalty=1.15`) with a fixed seed. Greedy decoding on this base model repeats
and frequently never emits EOS, so it must not be used for quality comparisons (see
`FORGE_DEEPSEEK_EXPERIMENT_REPORT.md` §6.3).

The comparison is stored in `evaluation/comparison.json`. No semantic score is fabricated.

## 9. Export and deployment

- Adapter-only: `adapter/`.
- Merged HF model: `merged/`.
- GGUF: optional llama.cpp conversion (`convert_hf_to_gguf.py`) to `gguf/model.gguf`.
- Ollama registration: Modelfile `FROM <gguf>` via `OllamaService.createModel` with
  `temperature 0.7`, `top_p 0.9`, `repeat_penalty 1.15`.
- ENR discovers registered Ollama models and GGUF artifacts.

### Activation and rollback

- `POST /adaptation/jobs/{id}/activate` — requires `APPROVE` and `REGISTERED:<model>`;
  verifies the GGUF exists and runs a live `OllamaSmokeTester` inference. On success the
  model becomes `current`, the prior model becomes `previous`.
- `POST /adaptation/deployment/rollback` — re-verifies the previous target (Ollama smoke
  test, or base-model path existence) before switching. Failure leaves the active model
  unchanged.
- `GET /adaptation/deployment` — current, previous and bounded history.
- History is append-only and persisted atomically in `deployments/deployments.json`.

The original model directory is never written. Registration success is not a quality
guarantee; activation proves health, not quality.

## 10. Troubleshooting

### `BACKEND_UNAVAILABLE`

The configured Python/worker is missing. Install the venv or set
`EVO_FORGE_ADAPTATION_PYTHON`.

### `CUDA error: no kernel image is available`

The PyTorch build does not contain `sm_120` kernels. Install a CUDA 12.8-or-newer build.

### `No trainable parameters`

The LoRA target modules did not match the model. For Llama use
`q_proj,k_proj,v_proj,o_proj,gate_proj,up_proj,down_proj`; for DeepSeek V2 verify the
module names before training.

### `REQUIRES_CONFIGURATION`

SFT was requested without a verified format, or the model has no chat template. Choose
`plain_completion` or provide a verified template.

### OOM / insufficient VRAM

- Reduce sequence length and microbatch.
- Keep gradient accumulation.
- Use LoRA with fewer target modules.
- QLoRA is not offered until the 4-bit probe passes.
- Close/release other GPU workloads through the existing EVO/ENR services; do not kill
  unrelated processes.

### Job is `INTERRUPTED` after restart

The worker is no longer alive. Inspect the checkpoint, then resume. The job is never
reported as running when its worker is dead.

### Repetitive or newline-only output

Check the inference configuration before blaming training. Greedy decoding on the DeepSeek
base model repeats and can emit only newlines. Use sampled decoding with
`repeat_penalty`/`repetition_penalty` and an explicit EOS. The worker and the registered
Ollama model now do this. See `FORGE_DEEPSEEK_EXPERIMENT_REPORT.md` §6.3.

### Activation failed but the model is registered

Activation requires `APPROVE` plus a passing live smoke test. Check that Ollama is running,
the model appears in `ollama list`, and the GGUF path still exists. The prior deployment
remains active on failure.

## 11. Logs and evidence

- `worker.stderr.log` — Python errors/tracebacks.
- `worker.stdout.log` — worker output.
- `events.jsonl` — structured phase/checkpoint/error events.
- `status.json` — last live state/metrics.
- `result.json` — terminal result.
- `lineage.json` and `experiments/<jobId>.json` — model/dataset/backend/checkpoint/eval
  lineage.

## 12. Safety rules

- Do not overwrite the original model or dataset.
- Do not enable `trust_remote_code` implicitly.
- Do not run Git operations from the worker.
- Do not delete user data or checkpoints.
- Do not promote without evaluation and explicit approval.
- Do not claim real training from a process exit code; verify adapter tensors and
  checkpoint files.
