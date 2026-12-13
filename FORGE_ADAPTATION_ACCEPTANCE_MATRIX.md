# EVO FORGE — ADAPTATION ACCEPTANCE MATRIX

**Date:** 2026-12-11  
**Status:** implementation evidence matrix. Statuses reflect actually executed tests;
unexecuted items are never marked PASS.

Status vocabulary: **PASS**, **PARTIAL**, **FAIL**, **BLOCKED**, **NOT_IMPLEMENTED**,
**NOT_APPLICABLE**, **NOT_RUN**.

---

## A01 — Existing Forge scratch functionality preserved

| Field | Value |
|---|---|
| Status | PASS |
| Test | Existing Forge test suite |
| Evidence | First run: 200 tests, 197 passed, 3 shared defects found and fixed; final full run after all fixes (shared trainer, deployment, inference): **200/200 PASS, 0 failures/errors/skips**. Focused adaptation+deployment suite: 32/32. Trainer/audit/shared: 41/41. |
| Limitation | Six shared product defects were fixed (see test report); every fix is additive and the full suite passes. |

## A02 — Both existing scratch paths operational

| Field | Value |
|---|---|
| Status | PASS |
| Test | `LLMDarwinEngine`/scratch and `ForgeOrchestratorImpl` tests |
| Evidence | `ForgeWorkflowE2ETest` 1/1, `ForgeWorkflowTest` 3/3, `ForgeDataPipelineEndToEndTest` 9/9, `ForgeAcquisitionIntegrationTest` 8/8 |
| Limitation | Both existing paths were compiled and exercised by the Forge regression; no adaptation code is imported by either. |

## A03 — Dynamic mode detection

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationCoreTest.testDetectionModes`, `testGgufIsInferenceOnly` |
| Evidence | AUTO without a model → `TRAIN_FROM_SCRATCH`; DeepSeek path → `PRETRAINED_ADAPTATION`; GGUF → incompatible |
| Limitation | Ambiguous model+data folder confirmation is implemented by policy; no dedicated fixture yet. |

## A04 — DeepSeek architecture inspection

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationCoreTest.testDeepSeekDenseInspection` |
| Evidence | `LlamaForCausalLM`, 6,740,512,768 parameters, 4096 hidden, 32 layers, 32 heads, 32256 vocab, BF16 |
| Limitation | V2 Lite MoE inspected as partial only. |

## A05 — Tokenizer compatibility

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationCoreTest.testDeepSeekDenseInspection`; worker `inspect` probe |
| Evidence | `LlamaTokenizerFast`, 32022 logical tokens, BOS 32013/EOS 32014, no chat template; encode/decode round-trip |
| Limitation | None for 6.7B. |

## A06 — Shared data preparation

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationCoreTest.testPreparationWritesAdaptationMetadata`; `ForgeDataPipelineEndToEndTest` 9/9 |
| Evidence | `DatasetPreparationService` produces the `.evodata` used by the real experiment; the shared pipeline regression passed 9/9 including dedup and byte-target accumulation |
| Limitation | None material. |

## A07 — Streaming conversation preservation

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationCoreTest.testConversationPreservationInAdaptationReader` |
| Evidence | Streaming reader yields 2 messages with user/assistant roles; conversation id preserved |
| Limitation | `SyntheticTrainingLoopAuditTest` now passes 12/12 after two shared trainer defects it exposed were fixed (validation-sentinel divergence and streaming LR schedule). |

## A08 — Backward-compatible EVODATA

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationCoreTest.testAdaptationMetadataRoundTrip`; `StreamingTrainingDataTest` 6/6; `AlpacaEvodataTrainingPipelineTest` 3/3 |
| Evidence | Format 1.1 loads, optional `adaptation` object round-trips, fingerprints deterministic, existing major version unchanged |
| Limitation | A deliberately legacy/corrupted fixture suite beyond these tests was not added. |

## A09 — CPT

| Field | Value |
|---|---|
| Status | PASS |
| Test | Real DeepSeek LoRA CPT experiment |
| Evidence | Loss 0.8050 → 2.5505 over 2 steps; checkpoint-1/2; adapter 80 MB; all adapter elements changed |
| Limitation | Two steps are correctness evidence, not convergence. |

## A10 — SFT

| Field | Value |
|---|---|
| Status | PASS |
| Test | Real DeepSeek LoRA SFT experiment with explicit `plain_completion` format |
| Evidence | Loss 2.6766 → 3.5365; prompt masking; checkpoint-1/2; adapter reloadable |
| Limitation | Base model has no chat template; explicit format is required. |

## A11 — LoRA

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationDeepSeekExperimentTest` (CPT/SFT) |
| Evidence | 448 LoRA tensors, 19,988,480 trainable elements; all changed between checkpoints; PEFT `adapter_config.json` |
| Limitation | Rank 8 only; other ranks not exhaustively tested. |

## A12 — QLoRA

| Field | Value |
|---|---|
| Status | BLOCKED / UNSUPPORTED on tested runtime |
| Test | `ForgeAdaptationBackendTest` real 4-bit probe |
| Evidence | `bitsandbytes==0.47.0` installed, but 4-bit quantize/dequantize fails; capability reports `qlora=false`; UI disables QLoRA |
| Limitation | Not claimed as implemented. A different compatible runtime must be established before retesting. |

## A13 — External backend isolation

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationBackendTest`; real job lifecycle |
| Evidence | Managed worker process, capabilities handshake, job dir, no startup dependency, clean exit |
| Limitation | Crash/timeout test coverage is partial. |

## A14 — GPU sm_120 compatibility

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationBackendTest` |
| Evidence | torch 2.9.1+cu128, CUDA 12.8, arch list includes `sm_120`, real GPU matmul PASS |
| Limitation | QLoRA 4-bit kernel fails. |

## A15 — Memory management

| Field | Value |
|---|---|
| Status | PARTIAL |
| Test | Worker metrics + estimator |
| Evidence | Measured VRAM 14,555,217,920 B; RAM ~2.0 GB; tokens/s 30.9–42.7; estimator marks LoRA borderline |
| Limitation | No peak sampler beyond per-step status; no CPU fallback timing. |

## A16 — Persistent training state

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationCoreTest.testJobStoreRoundTrip`; real jobs persist JSON |
| Evidence | Atomic job JSON, checkpoints, lineage |
| Limitation | Full restart recovery test pending. |

## A17 — Checkpoint recovery

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeAdaptationDeepSeekExperimentTest.testDeepSeekLoraPauseResume` |
| Evidence | Real pause produced a durable checkpoint; the worker exited; resume advanced beyond the paused step and completed; focused suite 15/15 PASS |
| Limitation | The test corpus is intentionally small; it proves lifecycle recovery, not long-run stability. |

## A18 — Independent evaluation

| Field | Value |
|---|---|
| Status | PASS |
| Test | Real baseline/adapted evaluation on six prompts |
| Evidence | `evaluation/baseline.json`, `adapted.json`, `comparison.json`; real outputs |
| Limitation | Six prompts/two steps cannot establish domain improvement. |

## A19 — Regression detection

| Field | Value |
|---|---|
| Status | PASS |
| Test | `AdaptationEvaluationService` over real outputs |
| Evidence | Degeneration/repetition/latency/Java compilation checks; `criticalRegression=false` |
| Limitation | Semantic scoring requires a larger benchmark. |

## A20 — Full Adaptation Studio UI

| Field | Value |
|---|---|
| Status | PASS (resource + HTTP) / PARTIAL for browser E2E |
| Test | `ForgeAdaptationUiResourceIntegrityTest` 2/2; `ForgeAdaptationHttpIntegrationTest` 6/6 |
| Evidence | Seven workspaces, activation/rollback controls, real backend data over HTTP (health, jobs, deployment, dataset preview, detect, served studio) |
| Limitation | No browser automation in headless Tycho; a reproducible manual procedure is in `FORGE_ADAPTATION_UI_GUIDE.md` §10. |

## A21 — Live feedback and control

| Field | Value |
|---|---|
| Status | PASS (HTTP control) |
| Test | Job action routes + HTTP integration |
| Evidence | Start/Pause/Resume/Cancel/Evaluate/Export/Promote/Register/Activate/Rollback map to backend endpoints; `/adaptation/deployment` returns live state |
| Limitation | A long-running browser session (pause/resume clicks) is covered by the manual procedure, not automated. |

## A22 — Model lineage

| Field | Value |
|---|---|
| Status | PASS |
| Test | Real jobs produced `lineage.json` and `experiments/<jobId>.json` |
| Evidence | Model/config/tokenizer hashes, dataset fingerprint, backend, checkpoints, adapter paths |
| Limitation | Full shard checksums are recorded separately in the experiment report, not in every lineage record. |

## A23 — Model export

| Field | Value |
|---|---|
| Status | PASS |
| Test | Real SFT adapter export + llama.cpp conversion |
| Evidence | Adapter 80 MB; merged 13 GB; GGUF 291 tensors / 13.5 GB BF16 |
| Limitation | GGUF is unquantized BF16; quantization is optional and not exercised. |

## A24 — ENR integration

| Field | Value |
|---|---|
| Status | PASS (deployment plumbing) / quality not claimed |
| Test | Ollama create + `ollama show` + controlled `api/generate` |
| Evidence | `deepseek-coder-6.7b-base-adapted:latest`, 13 GB, llama 6.7B, ctx 16384; greedy repetition traced to inference config; sampled+penalty ~0 repetition with `done_reason=stop` |
| Limitation | Two-step training does not demonstrate quality improvement. |

## A25 — Deployment activation and rollback

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeDeploymentLifecycleTest` 10/10; `ForgeDeploymentOllamaSmokeTest` 1/1; `GET /adaptation/deployment` |
| Evidence | Explicit, health-gated activation; live Ollama smoke test; persisted current/previous and append-only history; rollback re-verifies and is reversible; failed activation/rollback leaves the active model unchanged; restart persistence |
| Limitation | Manages EVO's deployment identity; it does not hot-swap an external process's selected model. Original weights are never written. |

## A26 — Security and process isolation

| Field | Value |
|---|---|
| Status | PARTIAL |
| Test | Code inspection + worker environment |
| Evidence | Sanitized env, remote-code off for 6.7B, original dir read-only, GGUF rejected for training |
| Limitation | No dedicated adversarial security test suite. |

## A27 — Complete documentation

| Field | Value |
|---|---|
| Status | PASS |
| Test | Document review |
| Evidence | Audit, design, implementation, experiment, test, UI, operations, acceptance matrix |
| Limitation | `SyntheticTrainingLoopAuditTest` now passes 12/12 after two shared trainer defects it exposed were fixed. |

## A28 — Repetition root-cause diagnosis

| Field | Value |
|---|---|
| Status | PASS (diagnosis) |
| Test | Controlled base / base+adapter / merged / GGUF experiment, identical prompts and settings |
| Evidence | Greedy: avg repetition 0.18–0.28, **0/6 EOS**. Sampled+penalty: 0.002–0.028, EOS up to 4/6. Merged output is byte-identical to base+adapter where the adapter acts; GGUF shows the same pattern. |
| Limitation | One seed and a six-prompt set; sufficient to localise the cause, not to characterise quality. |

## A29 — Inference-quality fix

| Field | Value |
|---|---|
| Status | PASS |
| Test | Re-run pipeline evaluation with fixed generation; worker `py_compile` |
| Evidence | Baseline avg repetition 0.026, adapted 0.031, 0 degenerate, EOS 2/6 adapted vs 0/6 baseline; RCP prompt now returns a relevant answer |
| Limitation | This improves generation behaviour, not the trained model's domain knowledge. |

## A30 — Actual model quality improvement from training

| Field | Value |
|---|---|
| Status | NOT_VERIFIED |
| Test | Baseline vs adapted on six prompts |
| Evidence | Two optimizer steps on 4 SFT records; outputs differ but no measurable domain gain is demonstrated |
| Limitation | Requires a real corpus and a versioned benchmark; not claimed. |

## A31 — Resource management and failure handling

| Field | Value |
|---|---|
| Status | PASS (except QLoRA) |
| Test | `resource_probe.py`, Ollama load/stop, `ensure_training_vram`, CPU fallback run |
| Evidence | sm_120 + BF16 matmul; 6.7B load peak 12,864 MiB; VRAM released to 587 MiB; Ollama 13,303→284 MiB on stop; `INSUFFICIENT_VRAM` raised with exact numbers at 3.27 GB free; CPU-only training completed with finite loss |
| Limitation | QLoRA remains unsupported (real 4-bit probe fails); no 4-bit training performed. |

## A32 — Training-configuration truthfulness (epochs / monitor totals)

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeEpochResolutionTest` 6/6; `ForgeTelemetryEpochTotalsTest` 3/3; `ForgeStepAccountingAndLossCorrectnessTest` 4/4; `SyntheticTrainingLoopAuditTest` 12/12 |
| Evidence | An explicit epoch count wins over AUTO derivation; a 3-epoch run reports `totalEpochs=3` on both list and streaming paths; streaming `totalSteps`/`totalTokens` are calibrated, not equal to the current step; total tokens count trainable targets consistently |
| Limitation | The SWT dialog is compiled but not instantiated in the headless harness; the `epochsExplicitlySet` JSON flag and engine resolution are covered by unit tests, and the dialog hint is resource-verified. |

## A33 — Latest Forge run observability and safety remediation

| Field | Value |
|---|---|
| Status | PASS (fixes verified) |
| Test | `StreamingTrainingDataTest` 7/7; `ForgeForensicTrainingAuditTest` 22/22; `ForgeWorkflowE2ETest` 1/1; full regression 200/200 |
| Evidence | Checkpoint capture now records current step/moments; `countWindows()` makes the workload estimate exact; winner duration is measured; validation wording distinguishes numerical/structural from semantic; automatic `git add .` removed |
| Limitation | EVO-CUDA throughput remains poor (~3.8k tok/s for 17.4M params); semantic model quality is NOT_VERIFIED; the chat-layer summary template mismatch is cosmetic and open. |

## A34 — Export of the trained model (root cause of the incoherent 19h run)

| Field | Value |
|---|---|
| Status | PASS (defect fixed and regression-tested) |
| Test | `ForgeGpuStreamingWeightUpdateTest` 1/1; `ForgeArtifactParityDiagnosticTest` 1/1; code trace of `GpuTrainingAdapter.train(Iterable, ...)` |
| Evidence | Streaming GPU training previously left the host model at the pre-refinement candidate; the artifact's independent NLL was 5.95 vs the device validation 3.31 and the candidate screening 6.05. The streaming path now downloads/restores best weights; host weight delta 0.0153 after one run (0 before) |
| Limitation | The already-exported 19h artifact remains the candidate; the refined weights were never persisted and cannot be recovered. |

## A35 — Publication parity and semantic gates

| Field | Value |
|---|---|
| Status | PASS |
| Test | Export-parity gate in `LLMDarwinEngine`; `ForgeSemanticGateTest` 3/3 |
| Evidence | The reloaded `.evo` is compared tensor-by-tensor against the trained host model; mismatch forces FAILED and blocks the `evo` alias. A 4-gram loop detector rejects the exact phrase-cycle observed in the failed run; coherent prose passes |
| Limitation | Structural gates only; no semantic quality score is fabricated. The semantics of a genuinely poor model remain a human/benchmark decision. |

## A36 — Controlled language learning (grammar generalization)

| Field | Value |
|---|---|
| Status | PASS |
| Test | `ForgeTemplatedGrammarAcceptanceTest` 1/1; `SyntheticLearningAndGenerationAuditTest` 6/6; `MinimalLanguageLearningTest` 1/1 |
| Evidence | Disjoint templated corpus (216 sentences, unseen test combinations): train 0.642, val 0.670, test **0.688** vs unigram 3.12; greedy grammar **20/20** on unseen subject-verb combinations. Synthetic overfit reproduces ≥50% of document tokens and KV-cache inference matches full forward |
| Limitation | Small controlled corpus; this proves the baseline learns syntax, not production-scale domain quality. |

## A37 — Production-scale refined model semantic quality

| Field | Value |
|---|---|
| Status | NOT_VERIFIED (refined weights lost) |
| Test | Independent NLL on the exported artifact (`ForgeHeldOutLossDiagnosticTest`) |
| Evidence | The exported artifact is the pre-refinement candidate (NLL 5.95, top-1 14.3%); its generation is a phrase loop rejected by the new gate. The refined device model (val 3.31) was never saved |
| Limitation | Establishing production-scale coherent generation requires a new, properly exported training run; not performed without approval. The existing `evo` alias still points to the bad candidate and was not replaced. |
