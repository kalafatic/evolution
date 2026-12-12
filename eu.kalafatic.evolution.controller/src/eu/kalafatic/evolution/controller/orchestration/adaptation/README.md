# EVO Forge Adaptation Worker

This directory contains the optional isolated training worker used by Forge
pretrained-model adaptation.

It is **not** started by the EVO application at startup. It is started only by an
explicit adaptation job. The Java side owns the process, job state, cancellation and
telemetry; the worker owns model loading, the original tokenizer, CPT/SFT/LoRA/QLoRA,
optimizer/checkpoint state and adapter/merged export.

## Runtime

The worker requires a dedicated Python environment with a CUDA 12.8-or-newer PyTorch
build that contains `sm_120` kernels. The existing `ai_env` (torch 2.7.1+cu126) cannot
execute GPU kernels on the RTX 5070 Ti.

```bash
uv venv ~/.evo/forge-adaptation/venv --python /usr/bin/python3.12
uv pip install --python ~/.evo/forge-adaptation/venv/bin/python \
    --index-url https://download.pytorch.org/whl/cu128 torch==2.9.1
uv pip install --python ~/.evo/forge-adaptation/venv/bin/python \
    -r requirements-adaptation.txt
```

Java locates the runtime in this order:

1. `-Devo.forge.adaptation.python=/path/to/python`
2. `EVO_FORGE_ADAPTATION_PYTHON`
3. `~/.evo/forge-adaptation/venv/bin/python`

If it is absent, adaptation reports `BACKEND_UNAVAILABLE`; scratch training and ENR
are unaffected.

## Protocol

One process per operation, driven by `<job-dir>/request.json`:

- `capabilities` → `capabilities.json`
- `inspect` → `inspection.json`
- `train`/`resume` → `status.json`, `events.jsonl`, `result.json`, `checkpoints/`
- `evaluate` → `evaluation/baseline.json`, `evaluation/adapted.json`, `evaluation/comparison.json`
- `export` → `adapter/`, `merged/`, `export.json`

`status.json` is written atomically. `events.jsonl` is append-only. The worker never
writes to the original model directory and never runs Git.

Pause: Java writes `pause.request` and sends SIGTERM. The worker checkpoints and exits
with `PAUSED`. Resume: Java starts a new process with `--operation resume`; the worker
loads the latest `checkpoint-*`. Cancel: Java writes `cancel.request`, sends SIGTERM,
waits, then kills the process tree.

## Security

- `trust_remote_code` defaults to false. The dense DeepSeek Coder 6.7B target does not
  require it.
- A model directory that requires remote code must be explicitly approved and is hashed
  by the Java inspector.
- The worker runs with a sanitized environment (no EVO/TRYST/cloud tokens).
- Original weights are read-only from the worker's perspective.
