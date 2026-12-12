# EVO FORGE — LATEST RUN ANALYSIS

**Run:** `20261211-1856_task`  
**Model:** `evo-aaa-v4736-e512-l3-h8-11122026-194252`  
**Window:** 2026-12-11 18:57:26 → 2026-12-12 14:43:00 (19 h 45 m 33 s)  
**Verdict:** training pipeline completed; numerical validation passed; **semantic model quality is NOT verified** and the generated text is incoherent.

---

## 1. What the run actually did

| Stage | Evidence |
|---|---|
| Dataset preparation | 108,328 records, 0 rejected, 300,747,072 usable bytes, 299,558,099 chars, 61,512,279 effective tokens |
| AUTO sizing | `vocab=4736 dModel=512 heads=8 blocks=4 seqLen=2048 params=21,631,488 lr=5e-4 epochs=3` (tokens/param=2.8) |
| Candidate search | 4 candidates, 6 GPU admissions, selected `v4736-d512-l3-h8-sl2048-ep3-lr0.000500` with validation criterion 6.0525 in 45 m 25 s |
| Final refinement | 3 epochs, streaming, batch 8, seq 2048, 247,918,710 token positions, loss 4.5564 → 3.7360 → 3.4151; val 3.9750 → 3.5410 → 3.3131 |
| Artifact | 17,436,160 parameters, 4,736 real vocab entries, `.evo` + GGUF + Modelfile + tokenizer/config/weights |
| Validation | numerical PASS (3.4151 < unigram 7.1782 < uniform 8.4629); generation structural check PASS; **semantic quality gibberish** |
| Registration | Ollama model + `evo` alias |

The numerical result is real: the model learned substantially better than uniform and unigram baselines. The generated text, however, is incoherent (“Since in to this traer…”), so “successful generation” must not be read as a quality claim.

---

## 2. Defects found in this run

### 2.1 Checkpoints recorded `steps=0` and zero optimizer moments (FIXED)

Every `[FORGE][REFINE-CHECKPOINT]` line shows `steps=0` even after 15k+ optimizer steps, and the checkpoint size is constant at 209 MB (weights + two zero-filled AdamW moment arrays). Root cause: `GpuTrainingAdapter` only downloaded moments and the step counter at the **end** of `train()`; mid-run and epoch checkpoints captured `stepCountSnapshot=0` and zero moments.

Fix: `captureCheckpoint()` now refreshes moments and step count from the live session when checkpoint capture is enabled (`refreshCheckpointState`). A resumed run no longer restarts from step 0 with zero momentum.

### 2.2 Workload step estimate was ~3× too low (FIXED)

The log reported `EstStepsPerEpoch=5044`, `EstTotalSteps=15132`, but the executed run reached `steps=45822` (~15,274/epoch). Root cause: the estimate used `effectiveTokens / seqLen / batch`, ignoring the streaming source's overlapping window stride (~3× more windows). The progress/ETA was therefore misleading.

Fix: `StreamingTrainingData.countWindows()` counts the exact window count, and the refinement planner uses it. The workload report now includes `Windows: N`.

### 2.3 `Winning Candidate Training Duration: 0 ms` (FIXED)

`finishAutonomousSearch` built the winner with `durationMs=0` because the search did not carry per-candidate duration. Fix: `CandidateMetrics` carries `durationMs`, measured by the runner and propagated to `CandidateResult`.

### 2.4 “Generation validation both passed” overclaimed quality (FIXED, honesty)

The gate is structural only (control characters, repetition, stopword soup); incoherent but well-formed text passes. The log and summary now say: **numerical PASS; generation structural check PASS; semantic quality NOT VERIFIED**. No fabricated semantic score.

### 2.5 The Forge run automatically staged the repository (FIXED)

The log shows `GitTool: add .` / `git add .` at completion. The repository policy is that Git is user-controlled (EGit), and a Forge run must not stage unrelated working-tree changes. The automatic staging was removed; the run logs that artifacts are left for explicit user review.

---

## 3. Additional findings

### 3.1 Throughput is extremely low (OPEN)

Final refinement: forward 11,655,668.9 ms, backward 51,598,606.1 ms, optimizer 1,026,706.6 ms for 247.9M token positions → ~3.8k tok/s. For a 17.4M-parameter model on an RTX 5070 Ti this is very slow (a tuned kernel would be orders of magnitude faster). This is an EVO-CUDA engine performance limitation, not a training-correctness defect. It explains the 19 h run.

### 3.2 Candidate-run count reporting (OPEN, cosmetic)

`[FORGE-PIPELINE] ... Total Candidate Evaluation Runs: 1` is printed before AUTO generates 4 candidates. The later log correctly says 4. This is a cosmetic mismatch in the pre-search line.

### 3.2b Fitness score is the screening criterion, not the refined model (FIXED)

The final summary reported `Fitness Score: 6.0525` while the refined model achieved loss 3.4151. 6.0525 is the winner's screening criterion on a 500-sample/seq-256 subset; it is not the refined model's fitness. The summary now labels it **Screening Fitness Score** and points to Final Loss for the refined model. The JSON report already carried both `screeningLoss` and `finalLoss`.

### 3.3 Final chat summary template does not match the Forge task (OPEN, cosmetic)

The final LLM-authored response contains `Goal: Reconstruct Project Intent & Purpose`, `Iterations: 0`, `Branches explored` — self-development template fields unrelated to a Forge training run. The deterministic Forge summary (loss, baselines, artifacts) is correct; the chat-layer summary is misleading.

### 3.4 Model quality is not usable (OPEN, quality)

17.4M parameters, 3 epochs, loss 3.4151, vocab 4736. The numerical gate is honest but weak; the model is not a functional assistant. This run should be classified as **pipeline/numerical PASS, semantic quality NOT_VERIFIED**, not “generation completed successfully”.

### 3.5 Checkpoint interval cost (OPEN, performance)

Checkpoints were written every 5 minutes with a constant 209 MB. With the new moment refresh, each capture downloads the moment vectors; this is acceptable for 17M parameters but should be throttled for larger models.

---

## 4. What worked correctly

- Dataset preparation and `.evodata` reuse (`prepared_a53bcdd3bfcb7be0.evodata`).
- AUTO sizing from measured tokens and hardware; tokens/param efficiency band enforced.
- Durable experiment record and multi-candidate successive-halving search.
- GPU admission/memory gating (heap and VRAM stayed bounded; no OOM).
- 3-epoch streaming refinement with decreasing train/val loss.
- Numerical validation against uniform and unigram baselines.
- Artifact export and Ollama registration.

---

## 5. Fixes and tests added

| Fix | Test |
|---|---|
| Checkpoint steps/moments refresh | GPU adapter compiles; full regression |
| `countWindows()` exact window count | `StreamingTrainingDataTest.testCountWindowsMatchesIteration` |
| Candidate duration propagation | `SuccessiveHalvingSearch`/`LLMDarwinEngine` compile; full regression |
| Validation wording honesty | summary/log change; full regression |
| Fitness label (screening vs refined) | summary change; `ForgeWorkflowE2ETest` + `ForgeForensicTrainingAuditTest` 23/23 |
| Git auto-staging removed | `ForgeWorkflowE2ETest` and full regression |

Full regression result is recorded in `FORGE_ADAPTATION_TEST_REPORT.md`:
**200/200 PASS** after the fixes.

---

## 6. Classification

| Dimension | Result |
|---|---|
| Pipeline execution | PASS |
| Numerical training | PASS (loss < unigram < uniform) |
| Semantic model quality | **NOT_VERIFIED / FAIL for usefulness** |
| Export / registration | PASS |
| Checkpoint resume correctness | FIXED (was broken: steps=0, zero moments) |
| Progress/ETA accuracy | FIXED (window count) |
| Fitness reporting | FIXED (screening vs refined labelled) |
| Git safety | FIXED (no automatic staging) |
| Performance | POOR (~3.8k tok/s for 17.4M params) |

**Bottom line:** the run proves the Forge pipeline can prepare data, search architectures, train on GPU, checkpoint, validate numerically and export a model. It does not prove the model is useful, and three observability/correctness defects (checkpoint step/moments, 3× step estimate, false “success” wording) plus one safety defect (automatic `git add .`) were present and have been fixed.
