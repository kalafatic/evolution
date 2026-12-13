# FORGE — WHY THE 19-HOUR MODEL WAS INCOHERENT: ROOT CAUSE AND FIX

**Run:** `20261211-1856_task` → `evo-aaa-v4736-e512-l3-h8-11122026-194252`  
**Method:** artifact forensics + independent NLL measurement + code tracing; **no new long training run**.  
**Verdict:** the refinement was **not exported**. The published artifact was the pre-refinement candidate. This is the primary cause of the incoherent output, and the publication gate failed to detect it.

---

## 1. Evidence chain

| Measurement | Value | Meaning |
|---|---|---|
| GPU-reported final validation loss | **3.3131** | measured on the refined **device** weights |
| Artifact's independent held-out NLL (`val_data.jsonl`, training context length) | **5.9502**, top-1 **14.3%** | the exported model is much worse than the reported model |
| Screening criterion of the winning candidate | **6.0525** | the artifact NLL (5.95) matches the **candidate**, not the refinement (3.31) |
| Artifact / checkpoint dir / checkpoint `.evo` | **identical outputs** | all representations carry the same (candidate) weights |
| Native `.evo` inference | word salad + phrase loop | not an export-runtime-only problem: the exported model itself is weak |
| Ollama GGUF inference | word salad + phrase loop | consistent with the native artifact |

The artifact NLL (5.95) is essentially the candidate's screening loss (6.05), while the refined device model's validation loss was 3.31. That is not a small discrepancy; it is the difference between "refined for 19 hours" and "not exported".

---

## 2. Confirmed root cause

`GpuTrainingAdapter` has two training entry points:

- the **list** path downloads the final/best weights and calls `restoreWeights(flat)`;
- the **streaming** path (used by the final refinement) ended with:

```java
if (bestWeights != null) {
    session.loadWeights(bestWeights);   // device only
}
activeSession = null;
```

It loaded the best weights back into the **device session** but never copied them into the host `EvoLlmModel`. The artifact is created from that host model:

```java
GpuTrainingAdapter gpu = new GpuTrainingAdapter(winningModel); // host model
...
gpu.train(refineTrainSource, refineValSource, finalEpochs);   // streaming path
...
artifact.initializeFromModel(dynamicModelName, winningModel, finalVocab);
```

So `winningModel` still held the **pre-refinement candidate** weights. The 19-hour refinement was discarded at export. The log's “Successfully restored 30 trained parameter tensors from winning candidate” confirms the host model started from the candidate; the refined weights never came back from the GPU.

**Fix:** the streaming path now downloads the final/best weights into the host flat buffer and calls `restoreWeights(flat)` (mirroring the list path). Verified by `ForgeGpuStreamingWeightUpdateTest`: after a streaming GPU run the host weight delta is **0.0153**; before the fix it was **0**. The same test verifies that a post-training checkpoint captures the real optimizer step (16), processed tokens (512) and non-zero AdamW moments.

---

## 3. Why the publication gate did not catch it

The numerical gate used `reportedLoss = finalRefinementLoss` — the **device** model's loss — and the generation gate queried the **Ollama** model. It never compared the **exported artifact** to the model that was just trained. A stale export therefore passed.

**Fix (DEFECT 2): export-parity gate.** After loading the `.evo`, the engine now compares every parameter tensor of the reloaded artifact against the trained host model:

```java
loadedModel = loadedArtifact.createModel();
for each tensor: maxAbsDiff = max(|trained[i] - loaded[i]|);
artifactParityFailed = maxAbsDiff > 1e-6;
```

On failure the verdict is forced to `FAILED` before generation validation and before any `evo` alias publication. The gate logs `[FORGE][EXPORT-PARITY] PASS/FAILED maxAbsDiff=...`. This gate would have rejected the original run (candidate vs refined).

---

## 4. Semantic gate defect

The generation gate is structural (control characters, repetition, stopword soup). The published output was a phrase cycle:

> “... of the same set of the same set of the same set ...”

It is not a repeated character and is not stopword soup, so it passed. **Fix (DEFECT 3):** a 4-gram loop detector rejects text where one 4-gram covers ≥15% of all 4-gram positions. Positive/negative tests: the exact failing output is rejected; ordinary coherent prose is accepted (`ForgeSemanticGateTest` 3/3).

---

## 5. Controlled language-learning evidence (baseline is mathematically correct)

To separate "the loop is broken" from "the data/model is weak", a bounded controlled acceptance was executed through the **real production trainer and inference engine**:

- Corpus: deterministic template `The <subject> <verb> the <object>.`, 6×6×6 = 216 sentences.
- Train/val/test are **disjoint sentences**, so test prompts are **unseen combinations**.
- Model: dModel 64, 2 heads, 2 blocks, dff 128, seqLen 32, RoPE; vocab 122.
- Training: `EvoLlmTrainer`, 40 epochs, lr 0.01, batch 8.

| Metric | Value |
|---|---|
| train loss | 0.6423 |
| validation loss | 0.6697 |
| test loss | **0.6879** |
| unigram (val / test) | 3.1455 / 3.1197 |
| greedy grammar on 20 unseen prompts | **20/20 (1.000)** |

Example continuations (the model was **not** asked to reproduce the exact expected object):

```
prompt='The fish follows'      expected-object=river. -> 'the stone.'  grammatical=true
prompt='The cat watches'       expected-object=tree.  -> 'the river.'  grammatical=true
prompt='The child finds'       expected-object=tree.  -> 'the river.'  grammatical=true
prompt='The bird watches'      expected-object=stone. -> 'the river.'  grammatical=true
```

This is generalization to unseen combinations and coherent syntax, not memorization. The baseline causal-LM path (forward, backward, optimizer, KV-cached inference) is therefore correct at this scale.

Separately, the synthetic overfit/reproduction audit (`SyntheticLearningAndGenerationAuditTest` 6/6) and the minimal fact test (train loss 0.08, 37/55 exact reproductions) confirm the mechanics at the memorization end.

---

## 6. Why the production-scale model still needs a re-run

The refined production weights were **never saved anywhere**: the host checkpoint and the artifact contain the candidate. They cannot be recovered from the GPU after the process ended. Re-evaluating the 19-hour refined model would require a new training run, which this task explicitly forbids without approval. The candidate artifact remains incoherent and is correctly classified as an **unaccepted candidate**, not a product model.

---

## 7. Tests actually executed for these fixes

| Test | Result |
|---|---|
| `ForgeGpuStreamingWeightUpdateTest` (host weight update; would fail before) | **1/1 PASS**, delta 0.0153 |
| `ForgeSemanticGateTest` (real loop rejected, prose accepted) | **3/3 PASS** |
| `ForgeTemplatedGrammarAcceptanceTest` (unseen-combination grammar) | **1/1 PASS**, 20/20 |
| `SyntheticLearningAndGenerationAuditTest` (overfit/reproduction/KV parity) | **6/6 PASS** |
| `MinimalLanguageLearningTest` (memorization diagnostic) | **1/1 PASS** (37/55) |
| `ForgeArtifactParityDiagnosticTest` (`.evo`/dir/checkpoint equality) | **1/1 PASS** (identical word salad) |
| `ForgeHeldOutLossDiagnosticTest` (artifact NLL) | **1/1 PASS**, NLL 5.95 |
| Full Forge/scratch regression | **200/200 PASS** (2026-12-12 19:05) |

---

## 8. Acceptance assessment

| Dimension | Status |
|---|---|
| Standard causal-LM math (forward/backward/optimizer) | **PASS** |
| Tokenizer train/inference parity | **PASS** (vocab maps identical; encode needs only the vocab) |
| Training→inference forward parity (KV cache) | **PASS** (existing consistency test) |
| Controlled language learning / grammar generalization | **PASS** (templated, unseen combinations) |
| Production-scale refinement export | **FIXED** (was FAIL: host never updated) |
| Export-parity gate | **PASS** (new) |
| Semantic gate rejects word salad | **PASS** (new loop detector) |
| GPU throughput | **POOR** (~3.8k tok/s; open performance issue) |
| Production-model semantic quality of the existing artifact | **FAIL / NOT_VERIFIED** (artifact is the candidate) |
| Re-validated refined production model | **NOT_VERIFIED** (weights lost; requires new run) |
| AUTO suitability at production scale | **PARTIAL / NOT_VERIFIED** |
| Publication safety for failed models | **PASS** (parity + semantic gates block; `evo` alias only on PASS) |

---

## 9. Remaining risks (explicit)

1. The **existing `evo` Ollama alias still points to the incoherent candidate** from the failed run. It must be re-published from a fixed run or removed by the user; this investigation did not replace it (per instructions).
2. The refined production weights are unrecoverable; a new run is required to establish production-scale coherent generation.
3. GPU throughput is very low and should be profiled/optimized after correctness.
4. `LanguageLearningAcceptanceTest` on the small natural corpus still produces word salad by design of the diagnostic; it is not a success claim.
