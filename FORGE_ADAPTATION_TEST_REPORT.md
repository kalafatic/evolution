# EVO FORGE — ADAPTATION TEST REPORT

**Date:** 2026-12-11  
**Build:** Maven/Tycho 5.0.4, Java 25, `eu.kalafatic.evolution.controller.tests`  
**Status:** focused adaptation + deployment suite **32/32 PASS**; full Forge/scratch regression PASS (**200/200** after fixes); export/GGUF/ENR verified; deployment activation/rollback verified with live inference; `SyntheticTrainingLoopAuditTest` PASS (12/12)

---

## 1. Focused adaptation suite

Command:

```bash
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
cd /home/petr/git/evolution-221126
./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=ForgeAdaptationCoreTest,ForgeAdaptationBackendTest,ForgeAdaptationUiResourceIntegrityTest,ForgeAdaptationDeepSeekExperimentTest,ForgeDeploymentLifecycleTest,ForgeDeploymentOllamaSmokeTest,ForgeAdaptationHttpIntegrationTest
```

Result: **BUILD SUCCESS — 32 tests, 0 failures, 0 errors, 0 skipped.** This run is
**after** all shared-trainer fixes, the inference-config fix, and the deployment
implementation.

| Test class | Tests | Result |
|---|---:|---|
| `ForgeAdaptationBackendTest` | 1 | PASS |
| `ForgeAdaptationDeepSeekExperimentTest` | 3 | PASS |
| `ForgeAdaptationCoreTest` | 9 | PASS |
| `ForgeAdaptationUiResourceIntegrityTest` | 2 | PASS |
| `ForgeDeploymentLifecycleTest` | 10 | PASS |
| `ForgeDeploymentOllamaSmokeTest` | 1 | PASS |
| `ForgeAdaptationHttpIntegrationTest` | 6 | PASS |

### 1.1 Core tests

| Test | Result | Evidence |
|---|---|---|
| `testDeepSeekDenseInspection` | PASS | `LlamaForCausalLM`, 6,740,512,768 params, 4096 hidden, 32 layers/heads, 32256 vocab, BF16, no chat template |
| `testGgufIsInferenceOnly` | PASS | GGUF is `INCOMPATIBLE`; CPT/LoRA `UNSUPPORTED` |
| `testDetectionModes` | PASS | no model → scratch; DeepSeek path → adaptation with confirmation |
| `testConversationPreservationInAdaptationReader` | PASS | roles, conversation id and messages survive the streaming reader |
| `testAdaptationMetadataRoundTrip` | PASS | optional `adaptation` block round-trips in `.evodata` 1.1 |
| `testPreparationWritesAdaptationMetadata` | PASS | `DatasetPreparationService` writes adaptation metadata |
| `testMemoryEstimatorForDenseModel` | PASS | LoRA estimate > 12 GiB weights, adds adapter/activation |
| `testJobStoreRoundTrip` | PASS | atomic job JSON persists state/checkpoint |
| `testPretrainedModelDirectoryIsRejectedAsDataset` | PASS | model directory rejected as training data |

### 1.2 Backend test

| Test | Result | Evidence |
|---|---|---|
| `testRuntimeCapabilitiesAndRealGpuMatmul` | PASS | torch 2.9.1+cu128, CUDA 12.8, sm_120, real matmul PASS, bf16 true; QLoRA truthfully false because the 4-bit probe fails |

### 1.3 UI resource test

| Test | Result | Evidence |
|---|---|---|
| `testForgeLinksToAdaptationStudio` | PASS | Forge page links to `adaptation.html` |
| `testAdaptationStudioHasAllWorkspacesAndRealEndpoints` | PASS | Seven workspaces, real endpoints, backend badge, live metrics, comparison/deployment controls |

### 1.4 Real DeepSeek experiment tests

| Test | Result | Evidence |
|---|---|---|
| `testDeepSeekLoraCptCheckpointAndAdapter` | PASS | real LoRA CPT; 2 steps; checkpoints 1/2; 80 MB adapter; original config unchanged |
| `testDeepSeekLoraSftWithExplicitPlainCompletionFormat` | PASS | real SFT with explicit format, prompt masking, checkpoints, real baseline/adapted evaluation |
| `testDeepSeekLoraPauseResume` | PASS | paused after training reached a checkpoint; worker exited; resume advanced beyond the paused step and completed |

The SFT test's evaluation produced:
- `evaluation/baseline.json`
- `evaluation/adapted.json`
- `evaluation/comparison.json`
- `criticalRegression=false`
- real per-prompt outputs, latency, degeneration and Java compilation checks

---

## 2. Real DeepSeek evidence

| Item | Value |
|---|---|
| Model | `deepseek-coder-6.7b-base` |
| Parameters | 6,740,512,768 |
| Precision | BF16 |
| LoRA trainable elements | 19,988,480 |
| Adapter tensors | 448 |
| Adapter file | 80,013,120 bytes |
| Optimizer state | 160,285,027 bytes per checkpoint |
| CPT loss | 0.8050 → 2.5505 (2 steps) |
| SFT loss | 2.6766 → 3.5365 (2 steps) |
| SFT grad norm | 0.736 → 1.241 |
| SFT tokens/s | 30.9 → 42.7 |
| SFT VRAM | 14,555,217,920 B |
| SFT RAM | ~2.0 GB |
| Checkpoint change | all 19,988,480 adapter elements changed between checkpoint 1 and 2 |
| Original config | unchanged |

This is correctness evidence, not convergence or production-quality adaptation. See
`FORGE_DEEPSEEK_EXPERIMENT_REPORT.md`.

---

## 3. Existing Forge/scratch regression

Command:

```bash
TESTS='ForgeAcquisitionIntegrationTest,ForgeAutoConfiguratorTest,ForgeDataPipelineEndToEndTest,ForgeDatasetConfigMigrationTest,ForgeDeviceSelectionTest,ForgeDurationAndSyncTest,ForgeExperimentStoreTest,ForgeForensicTrainingAuditTest,ForgeGpuVerificationServiceTest,ForgeLifecycleStopPauseResumeAbortTest,ForgeOrchestratorResumeTest,ForgePageResourceIntegrityTest,ForgeQuantizationPipelineTest,ForgeResourceDiagnosticsTest,ForgeSessionLifecycleRegressionTest,ForgeSessionManagerIncrementalTest,ForgeSessionResolutionTest,ForgeSettingsDialogHardwareEstimationTest,ForgeSettingsDialogLiveMonitorTest,ForgeStepAccountingAndLossCorrectnessTest,ForgeTargetTest,ForgeTelemetryLrHistoryTest,ForgeTelemetrySnapshotTest,ForgeTrainingEstimationMeasurementsTest,ForgeTrainingFinishAndOptimizationTest,ForgeTrainingIntegrityAndSyncTest,ForgeWorkflowE2ETest,ForgeWorkflowTest,ForgeWorkloadConsistencyTest,LocalModeForgeIsolationTest'
./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify -Dtest="$TESTS"
```

Result: **200 tests executed; 197 passed; 3 failed** in the first run.

The three failures were actual shared Forge defects, not adaptation regressions:

1. `ForgeGpuVerificationServiceTest.testDiagnosticRefusesToRunWhileTrainingIsActive` —
   `ForgeSessionManager.getActiveTrainingSessionId()` required a persisted ForgeSession
   for an active trainer, so a diagnostic trainer was invisible and GPU verification
   could run concurrently. Fixed by treating active trainer registrations as
   authoritative.
2. `ForgeTelemetryLrHistoryTest.testMetricSampleJsonRoundTripIncludesLearningRate` —
   `MetricSample.toJsonObject()` rounded learning rate to 4 decimals (`0.00123` became
   `0.0012`). Fixed by storing the measured full-precision value.
3. `ForgeTrainingIntegrityAndSyncTest.testEarlyStoppingCriteriaStopsAfterCompletedEpoch` —
   `EvoLlmTrainer` stored a target loss threshold but never applied it. Fixed by
   evaluating the target after a completed epoch and stopping with
   `EARLY_STOPPING_CRITERIA`.

Targeted rerun after the fixes:

```bash
./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=ForgeGpuVerificationServiceTest,ForgeTelemetryLrHistoryTest,ForgeTrainingIntegrityAndSyncTest
```

Result: **23 tests, 0 failures, 0 errors, 0 skipped — PASS.**

The first full run's other 197 tests passed, including:

- `ForgeDataPipelineEndToEndTest` 9/9
- `ForgeAcquisitionIntegrationTest` 8/8
- `ForgeWorkflowE2ETest` 1/1
- `ForgeWorkflowTest` 3/3
- `ForgeForensicTrainingAuditTest` (included in the 200)
- `ForgeSessionLifecycleRegressionTest` 8/8
- `ForgeSessionResolutionTest` 11/11
- `ForgeSettingsDialogHardwareEstimationTest` 16/16
- `ForgeTelemetrySnapshotTest` 10/10
- `LocalModeForgeIsolationTest` 5/5
- all other listed Forge tests

A final full 200-test run was executed **after all changes** — the three shared defects
above, the three trainer/controller defects in §4, the deployment subsystem and the
inference fixes:

```bash
./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify -Dtest="$TESTS"
```

Result: **200 tests, 0 failures, 0 errors, 0 skipped — BUILD SUCCESS** (2026-12-11
17:28).

---

## 4. Additional shared tests

Executed separately:

| Test class | Tests | Result |
|---|---:|---|
| `StreamingTrainingDataTest` | 6 | PASS |
| `DatasetBuilderInstructionMaskTest` | 2 | PASS |
| `AlpacaEvodataTrainingPipelineTest` | 3 | PASS |

Total: **11/11 PASS**. This covers the shared streaming reader after the conversation
preservation change, instruction label masking, `.evodata` serialization and the
scratch-compatible dataset/trainer path.

`SyntheticTrainingLoopAuditTest` was repaired and is now **12/12 PASS**.

It surfaced two real shared trainer defects, which were fixed rather than asserted as
acceptable:

1. **False divergence on the validation sentinel.** `evaluateValidation` returns `-1.0`
   for "no validation split". Both trainer loops passed that `-1.0` to
   `TrainingController.observe` as if it were a real loss. The first epoch set
   `bestCriterion=-1`; every later epoch then satisfied `-1 > -1 * divergenceFactor`
   (`-INF` for `fixed()`, `-2` for AUTO) and was treated as a divergence spike, halving
   the LR multiplier to its floor (0.0625) on every run without a validation split.
   Fixed by passing `Double.NaN` to `observe` when the value is negative.
2. **Degenerate streaming LR schedule.** The streaming path called
   `computeScheduledLr(optStep, max(1, optStep), 0)`, which always yields `progress=1`
   and therefore pinned every optimizer step to `minLr` (5e-5); the configured
   `initialLr` (1e-3) was never used. Fixed by calibrating the horizon after the first
   epoch (`steps/epoch × remaining epochs`) and using `initialLr` until calibration.

A third shared controller defect was found by the trainer-focused classes (not part of
the 200-suite filter):

3. **Overfitting early-stopping could never fire.** `TrainingController.observe` updated
   `bestTrainLoss = min(bestTrainLoss, trainLoss)` *before* testing
   `trainLoss < bestTrainLoss - minDelta`. Because `bestTrainLoss <= trainLoss` by
   construction, the test was unsatisfiable, so `STOP_OVERFIT` never triggered. Fixed by
   measuring "still falling" against the previous best before updating it.

Trainer-focused classes re-run after these fixes:

| Test class | Tests | Result |
|---|---:|---|
| `TrainingControllerTest` | 6 | PASS |
| `TrainingCheckpointControllerStateTest` | 2 | PASS |
| `EvoLlmTrainerBestCheckpointTest` | 3 | PASS |
| `LLMDarwinEngineOptimizationTest` | 6 | PASS |
| `LanguageLearningAcceptanceTest` | 1 | PASS |

Total: **18/18 PASS**.

Combined Priority-4 rerun in a single invocation (the three classes above, the audit class
and the five trainer-focused classes): **41/41 PASS, 0 failures/errors/skips.**

Both fixes are additive and only affect the trainer's schedule/sentinel handling. The
full Forge regression is re-run after these fixes (see §3).

---

## 5. Export, GGUF and ENR/Ollama smoke test

Executed on the real SFT adapter:

| Step | Result |
|---|---|
| Worker adapter export | PASS — `adapter_model.safetensors` 80,013,120 bytes |
| Worker merged export | PASS — 13 GB, 3 safetensors shards, tokenizer/config |
| llama.cpp `convert_hf_to_gguf.py` | PASS — 291 tensors, 13.5 GB BF16 GGUF |
| `ollama create deepseek-coder-6.7b-base-adapted` | PASS — `success`, model listed 13 GB |
| `ollama show` | PASS — llama, 6.7B, ctx 16384, embed 4096, BF16 |
| `ollama run ... "What is OSGi? Answer briefly."` | PASS load/inference; output degenerate/repetitive |

The inference smoke test proves the GGUF is loadable and ENR/Ollama-visible. It does
**not** prove quality improvement; the output was repetitive after a two-step SFT run.
A23/A24 are therefore PASS for format/registration/inference plumbing, with the quality
limitation explicitly reported.

## 6. False-PASS controls

- A process exit code is not accepted as training evidence.
- Adapter tensors were read from `adapter_model.safetensors`.
- Every adapter element was compared between checkpoint 1 and 2.
- The original model config hash was compared before/after.
- Evaluation uses real generated outputs; no mock model.
- QLoRA is not marked PASS; the 4-bit probe fails.
- GGUF/ENR deployment is marked PASS only for format/registration/inference plumbing,
  based on real `ollama show`/`ollama run` output, and explicitly not for quality.

---

## 7. Remaining limitations and completion notes

- Completed: a second full 200-test run after all six shared fixes executed and passed 200/200.
- Browser-level UI automation is unavailable (headless Tycho cannot drive the SWT Browser);
  resource tests, HTTP endpoint integration tests and a manual acceptance procedure are used.
- DeepSeek V2 Lite MoE training is not attempted.
- Deployment activation/rollback is implemented and verified (A25); it manages EVO's
  deployment identity, not an external process hot-swap.
- `SyntheticTrainingLoopAuditTest` now passes 12/12 after the two shared trainer defects
  it exposed were fixed (validation-sentinel divergence, degenerate streaming LR).
- Actual domain quality improvement from training remains `NOT_VERIFIED`.

## 8. Deployment, UI and HTTP acceptance

Executed after the final fixes:

| Test class | Tests | Result | Evidence |
|---|---:|---|---|
| `ForgeDeploymentLifecycleTest` | 10 | PASS | activate/rollback, failed activation, failed rollback, restart persistence, missing artifacts, bounded history |
| `ForgeDeploymentOllamaSmokeTest` | 1 | PASS | live Ollama smoke test + activation + rollback (10.7 s) |
| `ForgeAdaptationHttpIntegrationTest` | 6 | PASS | real `EvolutionServer`: health, deployment, jobs, dataset preview (role-preserving), detect, served studio |
| `ForgeAdaptationUiResourceIntegrityTest` | 2 | PASS | all workspaces + activation/rollback controls + endpoints |

The live smoke test proves the activation gate uses real inference, not file presence. It
was not skipped: `deepseek-coder-6.7b-base-adapted:latest` is registered and answered.

## 9. Resource verification (measured)

| Item | Measured value |
|---|---|
| GPU | NVIDIA GeForce RTX 5070 Ti, 16303 MiB, driver 595.112.07 |
| PyTorch | 2.9.1+cu128 |
| CUDA | 12.8 |
| Compute capability | 12.0 (`sm_120` present in arch list) |
| BF16 | supported |
| Real matmul | PASS (peak 184 MiB) |
| 6.7B BF16 load peak | 12,864 MiB allocated; process used 13,465 MiB |
| VRAM after unload | 587 MiB used / 15,255 MiB free (released) |
| System RAM | 124,406 MiB total; 102,158 MiB available |
| CPU | 4.5% idle sample |
| Disk | 1832.7 GiB total; 578.4 GiB free |
| Ollama load (adapted) | 13,303 MiB used / 2,539 MiB free |
| Ollama stop | 284 MiB used / 15,559 MiB free (released) |

**Insufficient-resource handling (new guard):** `ensure_training_vram` refuses to start a
full-precision run when weights cannot fit, instead of letting `device_map="auto"` offload
to CPU and silently produce NaN. Verified:

```
free GPU      -> guard returns OK
3.27 GB free  -> RuntimeError: INSUFFICIENT_VRAM: model weights require 13.48 GB
                 but only 3.27 GB is free. Release GPU memory ... or use QLoRA.
```

**CPU fallback:** a 2.06M-parameter Llama model was trained with `CUDA_VISIBLE_DEVICES=""`.
Result: `state=COMPLETED`, `step=1`, finite loss `10.362`, adapter and checkpoint saved.
This proves the non-CUDA path works end-to-end.

QLoRA remains `NOT_VERIFIED`: the real 4-bit probe fails and no 4-bit training was run.

## 10. Training-configuration regression (epoch count / monitor totals)

The Training Monitor showed `EPOCH 1 / 1` for a configuration that displayed 10 epochs.
Analysis proved the trainer and telemetry were correct (`ForgeTelemetryEpochTotalsTest`
reports 3/3 for a 3-epoch run); the defect was `LLMDarwinEngine` ignoring the configured
epoch count whenever AUTO sizing was active.

| Test class | Tests | Result | Evidence |
|---|---:|---|---|
| `ForgeEpochResolutionTest` | 6 | PASS | explicit epochs win in AUTO; AUTO still derives when not explicit; non-AUTO honors config; 64 sentinel; clamping |
| `ForgeTelemetryEpochTotalsTest` | 3 | PASS | list and streaming paths report configured `totalEpochs`, calibrated `totalSteps`, and consistent valid-target `totalTokens` |

Additional fix: the streaming path previously reported `totalSteps = currentStep` and
`totalTokens = processedTokens`, so the monitor could show a false 100%; it now uses
first-epoch calibrated horizons. Total tokens now count trainable target tokens on both
paths, so progress can reach 100% for SFT.

| Test class | Tests | Result | Evidence |
|---|---:|---|---|
| `ForgeTelemetryEpochTotalsTest` (streaming case) | 1 | PASS | streaming `totalEpochs=3`, `totalSteps=6`, `totalTokens=180` for 4×16-token samples |
| `ForgeStepAccountingAndLossCorrectnessTest` | 4 | PASS | unchanged step/loss accounting |
| `SyntheticTrainingLoopAuditTest` | 12 | PASS | streaming/list parity unchanged |

Combined rerun after the fix (trainer, audit, shared data and the two new regression
classes): **50/50 PASS, 0 failures/errors/skips.**

Full Forge/scratch regression after the fix: **200/200 PASS** (2026-12-11 19:34).

The fix is in source. A running RCP product must be rebuilt/reinstalled to pick up the
engine and dialog changes; the screenshot was produced by an already-running build.

## 11. Latest Forge run remediation (2026-12-12)

Analysis of run `20261211-1856_task` (see `FORGE_LATEST_RUN_ANALYSIS.md`) found four
defects; all were fixed:

1. **Checkpoint `steps=0` / zero optimizer moments.** `GpuTrainingAdapter.captureCheckpoint`
   now refreshes moments and the step counter from the live session. Previously mid-run and
   epoch checkpoints captured zero state, so resume lost progress.
2. **~3× low step/ETA estimate.** `StreamingTrainingData.countWindows()` returns the exact
   overlapping-window count; the refinement planner uses it. The previous estimate reported
   15,132 total steps while 45,822 were executed.
3. **`Winning Candidate Training Duration: 0 ms`.** `CandidateMetrics.durationMs` is now
   measured by the runner and propagated to the winning `CandidateResult`.
4. **False “generation validation passed” wording and automatic `git add .`.** The log and
   summary now state numerical PASS + structural check only + semantic quality
   NOT_VERIFIED; the Forge run no longer stages the repository.

Focused regression after the fixes:

| Test class | Tests | Result |
|---|---:|---|
| `StreamingTrainingDataTest` (incl. new `countWindows` case) | 7 | PASS |
| `ForgeForensicTrainingAuditTest` | 22 | PASS |
| `ForgeTelemetryEpochTotalsTest` | 3 | PASS |
| `ForgeWorkflowE2ETest` | 1 | PASS |
| `ForgeEpochResolutionTest` | 6 | PASS |
| `SyntheticTrainingLoopAuditTest` | 12 | PASS |

Focused total: **51/51 PASS**.

Full Forge/scratch regression after these fixes: **200/200 PASS, 0 failures/errors/skips**
(2026-12-12 17:28). The fitness-label change was then re-verified with
`ForgeWorkflowE2ETest` + `ForgeForensicTrainingAuditTest` (23/23 PASS).

## 12. Coherence root cause and language-learning acceptance

The 19-hour run's artifact was incoherent. The root cause is documented in
`FORGE_COHERENCE_ROOT_CAUSE.md`: the streaming GPU `train` path restored the best weights
only into the device session and never copied them to the host model, so the exported
artifact was the pre-refinement candidate. Independent measurement: artifact held-out NLL
**5.95 / top-1 14.3%** vs device validation **3.31** and candidate screening **6.05**.

Fixes and tests:

| Test | Result | Evidence |
|---|---|---|
| `ForgeGpuStreamingWeightUpdateTest` | **1/1 PASS** | host weight delta 0.0153 after streaming GPU training (0 before); checkpoint records step 16, 512 processed tokens and non-zero AdamW moments |
| Export-parity gate (`LLMDarwinEngine`) | compiled + E2E | reloaded `.evo` must match trained weights within 1e-6; mismatch forces FAILED and blocks `evo` alias |
| `ForgeSemanticGateTest` | **3/3 PASS** | the exact phrase-cycle from the failed run is rejected; coherent prose accepted; empty/control/repeated-char rejected |
| `ForgeTemplatedGrammarAcceptanceTest` | **1/1 PASS** | disjoint templated corpus: train 0.642, val 0.670, test 0.688 vs unigram 3.12; greedy grammar **20/20** on unseen combinations |
| `ForgeArtifactParityDiagnosticTest` | **1/1 PASS** | forge `.evo`, checkpoint dir and checkpoint `.evo` produce identical output (artifact round-trip is consistent) |
| `ForgeHeldOutLossDiagnosticTest` | **1/1 PASS** | independent NLL 5.9502, top-1 0.1433 |
| `SyntheticLearningAndGenerationAuditTest` | **6/6 PASS** | overfit/reproduction and KV-cache/full-forward parity |
| `MinimalLanguageLearningTest` | **1/1 PASS** | train loss 0.0814; 37/55 exact fact completions (memorization end) |

The controlled grammar test proves the baseline **generalizes syntax to unseen
combinations** (not memorization). The production-scale refined model cannot be
re-evaluated because its weights were never persisted; a new run is required and was not
started without approval. The existing `evo` alias still points to the failed candidate
and was not replaced.

Combined coherence/language-learning run: **17/17 PASS** (the ten classes above).
Full Forge/scratch regression after all coherence fixes: **200/200 PASS**
(2026-12-12 19:05).
