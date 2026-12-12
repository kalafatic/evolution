# EVO FORGE — ADAPTATION STUDIO UI GUIDE

## 1. Opening the studio

Open **Forge** in the Evolution workbench. The Forge page toolbar contains:

`Adaptation Studio`

The studio opens `adaptation.html` inside the existing SWT Browser. The page uses the
same Forge HTTP server, session identity, file pickers and telemetry as the rest of Forge.
No separate application is launched.

The header shows:

- the current EVO session id;
- the adaptation backend status (Python/torch/sm_120 capability);
- a **Refresh** control.

If the backend is unavailable, the badge is red and adaptation jobs report
`BACKEND_UNAVAILABLE`. Scratch training, ENR and the rest of Forge are unaffected.

## 2. Model workspace

1. Enter or browse to a pretrained model directory, for example:
   `/home/petr/workspace/forge-input/deepseek-coder-6.7b-base`
2. Press **Inspect model**.
3. Review:
   - model ID, family, architecture and architecture type;
   - parameter count, precision, format and shard count;
   - tokenizer type/vocabulary, chat-template presence;
   - config hash, license and remote-code warning;
   - capability table: CPT, SFT, LoRA, QLoRA, full fine-tuning;
   - free VRAM and the recommended strategy;
   - limitations and security warnings.
4. **Detect mode** explains whether Forge resolves `TRAIN_FROM_SCRATCH` or
   `PRETRAINED_ADAPTATION`. AUTO requires confirmation before an expensive start.

The report distinguishes verified facts (configuration/safetensors/tokenizer artifacts)
from estimates (VRAM/activation memory).

## 3. Dataset workspace

1. Enter or browse to an existing `.evodata` artifact and press **Inspect dataset**.
2. Review record counts, conversation/message counts, tool-call records, format version,
   tokenizer identity, sample types and warnings.
3. Press **Preview records** to inspect the exact text, roles, conversation ids and
   metadata that the model will learn from.
4. To create a new artifact, enter a source folder/file and an output directory, then
   press **Prepare .evodata**. This calls the shared `DatasetPreparationService`; it does
   not create a second ingestion pipeline.
5. A Hugging Face model directory is rejected as a dataset source. The model path belongs
   in the Model workspace.

SFT requires an explicit training format. `plain_completion` is a documented
instruction/response format. `deepseek_chat` requires a tokenizer with a chat template
(the 6.7B base model does not have one). An empty format means
`REQUIRES_CONFIGURATION`.

## 4. Strategy Studio

Select:

- objective: `CPT`, `SFT`, `CPT_AND_SFT`;
- method: `LORA`, `QLORA` (only when the capability probe proves 4-bit support on this
  device), or `FULL_FINE_TUNE` (not advertised as feasible on 16 GB VRAM);
- training format;
- precision.

Configure maximum sequence length, batch size, gradient accumulation, epochs, maximum
optimizer steps, learning rate, checkpoint interval, LoRA rank/alpha/dropout and target
modules.

**Epoch count and Model-Auto:** Model-Auto derives the architecture *and* a data-driven
epoch count. If you set an epoch count explicitly, that value is honored even in AUTO mode;
the Training Monitor then reports `EPOCH n / N` with your N. If you leave the default,
AUTO derives N from the dataset and the monitor reports the derived N. The hint under the
epoch field states this. A configuration must never display 10 epochs while the run reports
`1 / 1`.

Press **Create job**. The job is persisted immediately with its model/dataset identity and
compatibility report. Starting is a separate action so the user can review the plan.

## 5. Training Control Center

Select a job and use:

- **Start** — validates input, probes the backend, computes resource estimates and starts
  the isolated worker;
- **Pause** — asks the worker to checkpoint at the next safe step and exit;
- **Resume** — verifies the latest checkpoint and starts a new worker from it;
- **Cancel** — terminates the worker tree; the last valid checkpoint is preserved;
- **Evaluate** — runs real baseline and adapted generations with the same prompts and
  settings;
- **Export** — saves the adapter and merges a new model; when llama.cpp is available, it
  also converts the merged model to GGUF.

The live panel shows state, phase, step/total steps, epoch, loss, validation loss, learning
rate, gradient norm, tokens/sec, VRAM, RAM, checkpoint, worker PID, torch and CUDA
versions. Values come from the worker's `status.json`; there are no simulated metrics.

The event pane reads the worker's append-only `events.jsonl`.

## 6. Evaluation Studio

After **Evaluate**, press **Load comparison**. The comparison contains:

- exact prompts and baseline/adapted outputs;
- per-prompt latency;
- distinct-token ratio and repetition;
- degenerate-output flags;
- Java compilation results where the prompt asks for Java code;
- a `criticalRegression` flag.

The Java enrichment layer adds executable compilation checks and structural degeneration
signals. It does not fabricate a single semantic quality score.

## 7. Decisions

The **Findings** panel shows errors, warnings and security warnings from the job. The
**Promotion decision** panel records `APPROVE`, `REJECT` or `DEFER` with actor and reason.

APPROVE is rejected if:

- no comparison exists; or
- the comparison has `criticalRegression=true`.

Promotion is explicit and auditable; the original model remains available and is never
overwritten.

## 8. Deployment, activation and rollback

The Deployment workspace shows:

- adapter path;
- merged model path;
- GGUF export path;
- deployment/registration status;
- promotion decision;
- **current** and **previous** active model identity and recent deployment history.

**Export** produces adapter and merged artifacts. **Register GGUF** creates an Ollama
model from the exported GGUF, which ENR discovers as an Ollama/llama-cpp model. If no GGUF
exists, the UI reports `NOT_REGISTERED` and explains that conversion is required.

**Activate** is explicit and health-gated:

1. It requires an `APPROVE` promotion decision and a `REGISTERED:` model.
2. It confirms the GGUF artifact exists.
3. It runs a live inference smoke test (`OllamaSmokeTester`) and refuses to activate if the
   model is absent or does not respond.
4. On success, the model becomes `current`, the prior model becomes `previous`, and an
   `ACTIVATED` entry is appended to the persistent history.
5. On failure, `ACTIVATION_FAILED` is recorded and the active deployment is unchanged.

**Rollback** re-verifies the previous target (Ollama smoke test, or base-model path
existence) before switching. A failed rollback leaves the active deployment unchanged. The
rollback is itself reversible because the prior active model is retained as `previous`.

Activation never writes to or overwrites the original pretrained model. The active identity
is EVO's deployment record; it is not an automatic hot-swap of an external process.

Registration is not proof of quality; activation proves health, not quality.

## 9. Restart and recovery

Jobs are persisted under the Forge adaptation state root (normally
`workspace/forged/output/adaptation` or `~/.evo/forge-adaptation/jobs`). On restart,
jobs that were running without a verified worker are marked `INTERRUPTED` or
`RECOVERABLE_FAILURE`, with checkpoint references preserved. Reopen the studio, select the
job and press **Resume** after verifying the checkpoint exists.

Deployment history is persisted atomically in `deployments/deployments.json` under the
adaptation root. A restart preserves `current`, `previous` and the bounded event history;
`GET /adaptation/deployment` reflects it immediately.

## 10. Manual acceptance procedure (full workflow)

Browser automation is not available in the headless Tycho harness. The following procedure
is the reproducible acceptance run. Every step must show backend data, not a placeholder.

Prerequisites: Forge server running (`EvolutionServer`, default `28080`), adaptation venv
installed, DeepSeek checkpoint present, Ollama running.

1. **Open Model Workspace** — open Forge → `Adaptation Studio`. Confirm the session badge
   shows the current session and the backend badge is green.
2. **Select local DeepSeek model** — enter
   `/home/petr/workspace/forge-input/deepseek-coder-6.7b-base`.
3. **Inspect compatibility** — press **Inspect model**. Confirm 6.74B params, BF16,
   `LlamaForCausalLM`, 32256 vocab, no chat template, LoRA supported, QLoRA unsupported.
4. **Select datasets** — enter a `.evodata` path in the Dataset workspace.
5. **Preview normalized data** — press **Preview records**; confirm roles, conversation id
   and text match the archive (`{"samples":[...]}` endpoint).
6. **Inspect conversation formatting** — confirm user/assistant messages survive the
   preview and that SFT uses `plain_completion` or a verified chat template.
7. **Configure CPT/SFT** — choose objective and format.
8. **Configure LoRA** — rank, alpha, dropout; QLoRA must be disabled because the real 4-bit
   probe fails.
9. **Inspect resource estimates** — confirm VRAM/RAM estimate and the LoRA recommendation.
10. **Start training** — **Start**; confirm the worker PID and real `status.json` metrics.
11. **Observe live metrics** — loss, step/total, tokens/s, VRAM, RAM update from the worker.
12. **Pause and resume** — **Pause** → worker checkpoints and exits; **Resume** advances
    beyond the paused step.
13. **Inspect checkpoints** — confirm `checkpoints/checkpoint-N` exist with adapter and
    optimizer state.
14. **Cancel a test job** — **Cancel** terminates the worker tree; the last checkpoint is
    preserved and the state is terminal.
15. **Inspect errors and warnings** — Findings panel shows worker warnings/errors verbatim.
16. **Compare original and adapted** — **Evaluate** then **Load comparison**; confirm real
    baseline/adapted outputs, repetition, distinct ratio, termination and latency.
17. **Review evaluation results** — confirm `criticalRegression` and Java compilation flags
    are real, not fabricated.
18. **Approve or reject promotion** — record `APPROVE`/`REJECT`/`DEFER` with actor/reason.
    APPROVE is rejected without a comparison or with a critical regression.
19. **Register the model** — **Register GGUF**; confirm `REGISTERED:<model>` or a precise
    failure message.
20. **Execute inference** — **Activate** (health + smoke test), then confirm current/previous
    in the Activation panel; run **Rollback** and confirm the previous model becomes active.

HTTP integration tests that automate the backend half of this procedure:
`ForgeAdaptationHttpIntegrationTest` (health, deployment status, jobs, dataset preview,
detect, served studio resource) and `ForgeDeploymentOllamaSmokeTest` (live activation and
rollback against Ollama).

## 11. Truthfulness rules

- Unsupported capabilities are shown as `UNSUPPORTED`, `REQUIRES_CONFIGURATION` or
  `NOT_VERIFIED`.
- QLoRA is disabled unless the backend's real 4-bit probe passes.
- No UI-only status changes: Start/Pause/Resume/Cancel/Evaluate/Export call backend
  endpoints.
- An absent backend is reported, not hidden.
- Registration and export successes are reported separately from evaluation quality.
