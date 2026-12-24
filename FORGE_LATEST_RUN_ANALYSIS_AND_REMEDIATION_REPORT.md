# FORGE — Latest Production Run Analysis and Remediation Report

**Date:** 2026-12-23  
**Repository:** `/home/petr/git/evolution-221126` (EVOLUTION / Forge)  
**Analyzed production run:** `20261222-2015_task` → `evo-aaa-v1664-e128-l2-h2-22122026-201916`  
**Verdict:** `PARTIALLY FIXED — REMAINING ISSUES`

---

## A. Objective, Scope, Constraints and Evidence Policy

**Objective.** Analyze the latest real production Forge run, identify why numerical training/validation loss improved while generated text remained repetitive/incoherent, fix the actual implementation root causes, improve automatic model selection, tokenizer/data representation, training dynamics and exported decode configuration, and verify the result with bounded, reproducible, controlled experiments.

**Primary Forge objective used for decisions.** Extract the maximum learnable signal from any supplied dataset and automatically select an appropriate model/training configuration for that dataset. Basic conversational language generation (Tests A–F) is reported as a **separate diagnostic capability** and was not used as a substitute for dataset-specific learning metrics.

**Constraints honored.**

- Java 25, Eclipse RCP / Equinox / OSGi / Tycho / EMF / SWT / Forge native trainer, model, tokenizer, checkpoint, inference and CUDA architecture.
- No Spring, Node.js or Python runtime introduced; no duplicate engine/manager/registry; no `System.gc()`; no arbitrary memory/dataset cap added to production; no silent CUDA→CPU fallback.
- Original dataset, production artifacts and existing experiment/model artifacts were treated as read-only. No production model was overwritten or published.
- No Git operations were performed.
- Bounded, reproducible experiments were run before changes were judged; a longer bounded verification run (4M tokens) was run for the combined configuration. No multi-hour production training run was launched.

---

## B. Latest Real Production Run — Verification Against Actual Data

### B.1 Artifact, checkpoint and metric parity (verified, not assumed)

The latest production artifacts in `/home/petr/workspace/forge-output/` and `/home/petr/workspace/forge-output/checkpoint/` were independently loaded and compared; no write access was used.

- Model artifact: `/home/petr/workspace/forge-output/evo-aaa-v1664-e128-l2-h2-22122026-201916.evo` (3,553,877 bytes).
- Checkpoint directory: `/home/petr/workspace/forge-output/checkpoint/evo-aaa-v1664-e128-l2-h2-22122026-201916` (raw `weights.bin` 3,803,648 bytes = 950,912 float32 values; snapshot `weights.bin` in model dir 3,804,492 bytes including tensor headers).
- Weight parity: `model.evo` == checkpoint best/current == checkpoint `.evo` == raw `weights.bin`; maxAbsDiff = **0** for every comparison. Export reload parity maxAbsDiff = **0**.
- Tokenizer parity: artifact tokenizer == checkpoint tokenizer == model-dir tokenizer (SHA-256 `ef4893e7…` / `7260961e…` for tokenizer JSON); vocabs identical (1,664 entries, EOS=2, BOS=1, UNK=0, 256 byte tokens).
- Confirmed configuration: params **950,912**, vocab **1,664**, dModel **128**, blocks **2**, heads **2**, dff **512**, seqLen **512**, epochs **11**, steps **18,117**, processed token positions **196,031,836**, final train loss **2.9313**, final val loss **3.1983**, duration **11,534,179 ms (~3 h 12 min)**, CUDA/EVO-CUDA on RTX 5070 Ti.
- Stored sampling on the production artifact: temperature **0.416**, topP **0.5**, topK **20**, repeatPenalty **1.1**.
- The production `Modelfile` in the model output directory was independently inspected and contained only `PARAMETER temperature 0.2`, `PARAMETER num_ctx 512` and stop tokens — it did **not** carry the artifact's selected `temperature/top_p/top_k/repeat_penalty`. This is a confirmed export defect (fixed below).
- The production `training-report.json` recorded `autoArchitectureAlgorithmVersion: "auto-sizing-v3"` even though the log and algorithm were `auto-sizing-v4`; confirmed metadata defect (fixed below). It also records `validation: FAILED`.

### B.2 Dataset composition and split evidence

Original prepared archive inspected read-only:
`/home/petr/workspace/datasets/prepared_1600004e25e08a12_prep_phase-4.7_qual_evodata-quality-policy-8_clean_conservative-clean-1.evodata`

- Training: **18,857 records / 3,488 roots**; **30.0% (5,666 records) are incomplete conversation branches ending with a user message**; **81.5%** of consecutive records share the same root; message duplication factor **1.83**; within-root prefix overlap mean **0.271**.
- Validation: **936 records / 188 roots**, root-disjoint from training (overlap **0**); **29.8%** of validation records are also incomplete user-final branches. Archive train/val exact text overlap = **0**.
- The OASST1 flat/nested tree converters emitted leaf paths whenever `hasUser && hasAssistant`, regardless of the final message role. A branch ending on a user message therefore produced training text ending in `### user:\n…`; appending EOS teaches the model to emit EOS after a user prompt instead of answering. This is a direct supervision defect.
- Additionally, `DatasetBuilder.buildTrainingSamples` (list path) previously supervised the terminal EOS-input position with a self-target EOS (`lossMask=true`), inconsistent with `StreamingTrainingData` (which masks the terminal position). This defect was fixed and covered by updated regression tests.

### B.3 Independent numerical diagnostics of the latest production model

Diagnostics were run offline against the exact checkpoint raw weights and tokenizer (read-only; cache parity exact):

| Metric | Value |
|---|---:|
| Validation NLL/token (masked, stride half; 936 docs, 894,873 valid tokens) | **3.1983** |
| Validation top-1 / top-5 | **35.84% / 57.63%** |
| Training sample (80 docs) NLL/token / top-1 | 2.9541 / 38.96% |
| N-gram baselines on 200 val docs: unigram / bigram / trigram | 6.3278 / 4.6297 / **3.9037** |
| Root-hash halves validation NLL | 3.1830 / 3.2140 |
| NLL by token class: word_start / subword / byte / punctuation / EOS | 4.2001 / 2.2665 / 6.000 / 3.038 / 0.526 |
| Tokenizer (5,000 train docs): bytes/token, tokens/word, vocab used, byte fallback, UNK | 2.697, **2.273**, 81.6%, 0.061%, 0 |
| Vocabulary entries / real vocab | 1,664 / 1,664 (1,358 used in sample) |

The model demonstrably learns beyond token frequency (validation NLL 3.198 < trigram 3.904 < bigram 4.630 < unigram 6.328) and is stable across root-hash halves. However, its per-token prediction remains weak on word starts/bytes, and greedy generation degenerates (e.g. `Hi!` → `!!!!!!!!…`; `A dog is an animal. A cat is an animal. What is a dog?` → `a bit of a bit of…`). Exact cache/manual generation parity was verified.

Latest model basic-language diagnostic summary (Tests A–F, greedy vs production-sampled temperature 0.42/topP 0.5/topK 20/repeatPenalty 1.1/max 32 tokens):
- Greedy: 0/6 heuristic semantic passes; 3/6 degenerate loops; `Hi!` loops on `!`; `How are you?` emits EOS after 1 token; others are generic/repetitive or off-topic.
- Sampled: 1/6 heuristic semantic pass (`Hi!` produces a fluent generic sentence); remaining cases include premature EOS, generic/off-topic continuations and repetition loops.
- Chat-template wrapping (`### user:\n…\n\n### assistant:\n`) improves structural validity in several cases but does not establish semantic correctness for A–F; therefore basic language generation is for this bounded model/compute **not solved**, and is tracked separately from dataset-specific learning.

### B.4 Confirmed defects found in the production code path

1. **Conversation supervision defect (upstream):** OASST converters admitted user-final incomplete branches; 30% of training records supervise EOS after a user prompt; branching prefixes are duplicated.
2. **Terminal EOS supervision defect:** `DatasetBuilder` list path supervised terminal EOS→EOS, inconsistent with streaming.
3. **Candidate-screening protocol defects:** fixed `SCREENING_SAMPLE_CAP=500`; screening `seqLen` silently clamped to `256` while configured context was 512; candidate validation built from an 80/20 split of the same 500 sampled records/windows (leaky, root-mixed, not archive `val_data.jsonl`); only ~52 optimizer steps per screen epoch; candidate grid only varied `lr` and depth 1 vs 2 at d128 (width never explored).
4. **Candidate training-dynamics defects:** candidate streaming path had no warmup/horizon from step 1; candidate refinement resumed the scheduler horizon saved after the 1-epoch screen (52 steps) and then extended epochs to 3, clamping cosine progress >1 so refinement ran at **minLr 5e-5**; final refinement ignored the winning candidate learning rate and always used `suggestLearningRate(paramCount)`.
5. **Candidate search coverage defect:** width variant was never reached with a 4-candidate cap; the newest width+2-block candidate was not guaranteed for shallow base configs.
6. **Semantic validation defect:** validation gate took the first 12 overlapping windows from `refineValSource`, which frequently came from only a few roots, so “independent” cases were not independent.
7. **Tokenizer/representation defect:** v1664 configured vocabulary split ~51% of words into multiple tokens (`tokens/word 2.273`, `over2TokenWords 33.1%`); controlled runs showed monotonic held-out NLL/char improvement up to v8192.
8. **Exporter defect:** main `OllamaExporter` Modelfile hardcoded temperature 0.2 and omitted selected top_p/top_k/repeat_penalty.
9. **Metadata defect:** hardcoded `auto-sizing-v3` report value.
10. **Streaming sample bug:** `StreamingNormalizedData.sampleBounded(cap)` with `cap >= totalRecords` used a fractional stride and returned only record 0 instead of all records.

---

## C. Root-Cause Analysis

### C.1 Why numerical loss improved but generation was repetitive/incoherent

- The 950k model was trained on ~196M token positions over 11 epochs and learned token/word statistics well enough to beat n-gram baselines (val 3.198 vs trigram 3.904), but the corpus and objective contained strong degenerate signals: 30% user-final branches teaching EOS after prompts, repeated conversation prefixes, a transient terminal EOS self-target bug in one data path, and a tokenizer that fractured words (51% multi-token words) and lost rare-token signal (byte tokens NLL 6.0).
- Model selection picked d128-l2 on a 500-record, 256-context, same-sample 80/20 validation signal where 0.17% differences decided the winner; width capacity was not searched. It then exported/ran with a different sampler than the artifact selected.
- Candidate search refinement was inadvertently trained at minLr due to an epoch-horizon mismatch, and final refinement ignored the selected LR. This made the selection signal both narrow and dynamically inconsistent.
- At the same time, the post-training gate correctly blocked publication (`validation: FAILED`); the core issue was not merely a gate verdict, but that the underlying data/model selection/training/export path could not reliably produce a functioning language model at this scale.

### C.2 What the controlled experiments proved

- **Capacity matters:** d256-l2 at fixed 2M tokens reduced held-out NLL/char from 2.028 → **1.820** (-10.2%) and NLL/word 12.105 → **10.866** at +17% wall time and ~3.9 GiB observed guard memory; deeper d128 stacks (l3/l4) did not help, showing width is the productive axis.
- **Tokenizer capacity matters:** at fixed 2M tokens, held-out NLL/char improved monotonically with vocabulary: v1024 2.092 → v1664 2.028 → v2048 1.988 → v4096 1.865 → **v8192 1.785** (-12.0% vs baseline); v8192 also lowered NLL/word 12.105 → 10.656 and increased single-token word coverage.
- **Context is a compute trade-off:** seq256 improved fixed-token held-out NLL/char to **1.889** (more optimizer steps per fixed token budget) with half context; seq512 with larger capacity/tokenizer achieved better results without reducing context.
- **LR schedule:** LR 5e-4 was worse than 1e-3 at the fixed 2M-token horizon (2.193 vs 2.028 NLL/char), confirming the initial LR should remain searchable and be used consistently in refinement.
- **Data completeness:** removing incomplete user-final branches alone (J) or combined with prefix dedup (I) changed held-out NLL/char only marginally at 1 epoch (2.0255 / 2.0278 vs 2.0280), but fixes invalid supervision in future data preparation and is semantically important for generation; the OASST converter fix is therefore applied at source.
- **Combined best (H = v8192 + d256-l2 + seq512 + lr1e-3, 2M tokens):** held-out raw test NLL/char **1.6769** (-17.3% vs baseline), NLL/word **10.010** (-17.3%), training time +30% (158 s vs 122 s), params 6.29M. This is the strongest bounded dataset-learning result.
- **Candidate protocol:** old vs new screening on identical configs: both select the width winner, but the new protocol (1,260-record representative sample, seq512, 1027 independent archive-val windows, 82 steps) yields a 0.258-val-loss margin for width vs 0.060 under the old leaked 500-record/seq256/402-window validation, with Spearman rank correlation to final 2M-token NLL/char improving from 0.60 → **0.70**.

---

## D. Implemented Changes

### D.1 Production source changes

| File | Change |
|---|---|
| `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/impl/DatasetBuilder.java` | Mask terminal EOS-input position in instruction/text/window training samples (no EOS→EOS self-supervision), consistent with streaming. |
| `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/impl/StreamingNormalizedData.java` | Fixed `sampleBounded(cap)` stride when `cap >= totalRecords` so all records are returned instead of record 0 only. |
| `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/impl/source/adapters/OASST1Adapter.java` | Only emit conversation paths whose final message is an assistant response (reject incomplete user-final branches). |
| `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/impl/source/OasstConverter.java` | Same assistant-final validation for nested/flat OASST trees. |
| `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/CandidateConfig.java` | Round-robin candidate axes: baseline, wider dModel (with at least 2 blocks), deeper, lower-LR, narrower/shallower; guarantees width+breadth exploration within a 4-candidate cap. |
| `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/ForgeAutoConfigurator.java` | Vocabulary sizing `2.8·√tokens`, capped at 8,192 and rounded to 64, based on controlled tokenizer results. |
| `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/sizing/AutoSizingService.java` | Made `ALGORITHM_VERSION` public for report metadata; bounded architecture grid blocks to ≤8 so extreme depth cannot beat productive width at equal params. |
| `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/device/GpuTrainingAdapter.java` | Streaming horizon hint + 3% warmup; checkpoint warmup persistence; rescale resumed streaming scheduler horizon when epochs are extended (fixes candidate refinement minLr clamp). |
| `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/impl/llm/EvoLlmTrainer.java` | Same streaming horizon hint/warmup and resumed-horizon rescaling for CPU parity. |
| `eu.kalafatic.evolution.forge.agent.api/src/eu/kalafatic/evolution/forge/agent/export/OllamaExporter.java` | Export selected artifact `temperature`, `top_p`, `top_k`, `repeat_penalty` into Modelfile; keep old snapshot fallback behavior. |
| `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/LLMDarwinEngine.java` | Representative screening sample sizing; candidate archive `val_data.jsonl` independent validation and full configured seqLen; winner LR propagation to final refinement; streaming horizon hints for final/candidate trainers; independent one-case-per-root semantic validation; report uses `AutoSizingService.ALGORITHM_VERSION`; `LlmConfig.learningRate` preserved through candidate serialization/copy. |
| `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/quality/BasicLanguageGenerationDiagnostics.java` | **New** deterministic A–F diagnostic suite, separate from dataset-learning gates, with per-case generated text, token count, duration, tok/s, repetition metrics, EOS/premature-EOS, structural validity, degenerate-loop flag and explicitly heuristic semantic assessment. |

### D.2 Tests added/updated

- `DatasetBuilderInstructionMaskTest.java`, `AlpacaEvodataTrainingPipelineTest.java`, `SyntheticTrainingLoopAuditTest.java`: updated terminal EOS mask expectations and streaming audit (B2/C1/C2/H) for masked terminal position.
- `CandidateSearchTest.java`: asserts a 4-candidate search varies width, depth and LR.
- `ForgeMemoryLifecycleRemediationTest.java`: new test verifying archive-independent candidate validation, no silent seqLen clamp to 256, and one semantic-validation case per held-out root.
- `EvoModelPersistentArtifactTest.java`: asserts Modelfile persists selected temperature/top_p/top_k/repeat_penalty.
- `OasstParquetReaderTest.java`, `StructuredConversationAndOasstTest.java`: assert incomplete user-final OASST branches are not emitted.
- `BasicLanguageGenerationDiagnosticsTest.java` (**new**): deterministic 6-prompt contract and repeatable metrics.
- `ForgeLatestRunRemediationTest.java` (**new**): screening sample derivation, winner LR propagation, and `sampleBounded(cap>=total)` behavior.

---

## E. Controlled Experiments and Verification Results

### E.1 Fixed-token-budget matrix (2,000,000 tokens, seed 42, root-disjoint raw/clean test splits)

All runs used identical 400-root training subset and independent 94-root held-out splits; held-out NLL/char and NLL/word are exact per-character/per-word metrics from unique-position scoring. Lower is better.

| Run | Configuration | Params | Steps | Time (s) | Train loss | Raw NLL/char | Raw NLL/word | Raw top-1 | Clean NLL/char |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| A_baseline_raw_v1664_seq512_l2 | Baseline v1664 d128 l2 seq512 lr1e-3 raw | 950,912 | 186 | 121.9 | 5.9200 | 2.0280 | 12.105 | 10.76% | 2.0617 |
| C_tokenizer_v1024 | v1024 | 787,072 | 175 | 115.9 | 5.3339 | 2.0918 | 12.486 | 12.00% | 2.1235 |
| D_tokenizer_v2048 | v2048 | 1,049,216 | 189 | 116.9 | 6.0835 | 1.9876 | 11.864 | 10.69% | 2.0217 |
| D_tokenizer_v4096 | v4096 | 1,573,504 | 203 | 119.5 | 6.6375 | 1.8646 | 11.129 | 8.94% | 1.9005 |
| D_tokenizer_v8192 | v8192 | 2,622,080 | 216 | 131.1 | 7.0691 | **1.7852** | 10.656 | 8.61% | 1.8194 |
| E_context_256 | seq256 | 950,912 | 304 | 115.7 | 5.6023 | 1.8888 | 11.274 | 13.31% | 1.9207 |
| F_capacity_l1 | d128 l1 | 688,512 | 186 | 61.9 | 5.9307 | 2.0315 | 12.126 | 10.86% | 2.0656 |
| F_capacity_l3 | d128 l3 | 1,213,312 | 186 | 171.1 | 5.9234 | 2.0272 | 12.100 | 10.83% | 2.0595 |
| F_capacity_l4 | d128 l4 | 1,475,712 | 186 | 226.2 | 5.9388 | 2.0367 | 12.157 | 10.35% | 2.0698 |
| F_capacity_d256l2 | d256 l2 | 2,950,400 | 186 | 142.3 | 5.4521 | 1.8204 | 10.866 | 15.04% | 1.8526 |
| G_lr_5e4 | lr 5e-4 | 950,912 | 186 | 117.9 | 6.2481 | 2.1927 | 13.088 | 8.22% | 2.2293 |
| I_clean_data | complete + prefix-dedup clean data | 950,912 | 181 | 116.3 | 5.9049 | 2.0278 | 12.104 | 10.71% | 2.0607 |
| J_incomplete_only | incomplete-only clean data | 950,912 | 181 | 119.6 | 5.8960 | 2.0255 | 12.090 | 10.81% | 2.0592 |
| **H_combined_v8192_d256l2** | **v8192 + d256 l2 raw** | **6,292,736** | **216** | **158.3** | **6.6968** | **1.6769** | **10.010** | **11.36%** | **1.7098** |

Key observations: H reduces held-out NLL/char by **17.3%** and NLL/word by **17.3%** versus baseline on the root-disjoint raw test split; equivalent improvement is seen on the clean test split (2.0617 → 1.7098, -17.1%). H uses 6.6× parameters and 30% longer wall time; this is a real capacity/compute trade-off. Width d256-l2 outperformed deeper d128 stacks and shallow d128-l1; v8192 outperformed all smaller vocabularies; LR 5e-4 was worse at fixed token budget; data cleaning alone did not materially change 1-epoch held-out NLL.

### E.2 Tokenizer efficiency evidence (full archive-training-sample tokenizers)

| Vocab | tokens/word | chars/token | over-2-token words | vocab used (train sample) | Held-out raw NLL/char |
|---:|---:|---:|---:|---:|---:|
| 1024 | 2.676 | 2.303 | 43.5% | 72.8% | 2.0918 |
| 1664 | 2.293 | 2.330 | 33.1% | 80.6% | 2.0280 |
| 2048 | 2.177 | 2.271 | 29.3% | 83.2% | 1.9876 |
| 4096 | 1.835 | 2.045 | 18.7% | 88.9% | 1.8646 |
| 8192 | 1.611 | 1.908 | 13.5% | 90.9% | 1.7852 |

### E.3 Candidate-screening protocol verification

Controlled old-vs-new protocol experiment on `raw_train.evodata` (2,187 records; root-disjoint archive `val_data` 474 records):

| Protocol | Train sample | SeqLen | Train windows / steps | Val windows (independent?) | Winner | Width vs base val margin | Spearman vs final 2M NLL/char |
|---|---:|---:|---:|---:|---|---:|---:|
| Old | 500 records | 256 | 1,608 / 51 | 402 windows, same 500-record 80/20 split (leaky) | d256-l2 | 0.060 | 0.60 |
| New | 1,260 records derived from 2M-char target | 512 | 2,618 / 82 | 1,027 windows from `val_data.jsonl` (root-disjoint) | d256-l2 | 0.258 | 0.70 |

Both protocols selected the same winner that was best at 2M final training, but the new protocol gives >4× clearer separation on independent validation and higher rank correlation to final held-out NLL. New screening costs ~2.5× longer per candidate (~73–107 s vs 13–34 s on the 400-root subset); this is an explicit compute trade-off replacing the unrepresentative ~52-step screen.

### E.4 Representative bounded verification run (4M tokens)

The best combined configuration (v8192 tokenizer, d256-l2, seq512, lr1e-3, raw archive) was trained for **4,000,000 tokens** (430 optimizer steps, 314.7 s, 12,710 tok/s, 6,292,736 params, export-reload maxAbsDiff 0, no CPU fallback):

| Test split | NLL/token | NLL/char | NLL/word | Top-1 | Top-5 |
|---|---:|---:|---:|---:|---:|
| Root-disjoint raw test | 5.7134 | **1.5313** | **9.140** | 15.64% | 28.20% |
| Root-disjoint clean test | 5.6744 | 1.5602 | 9.354 | 16.28% | 28.68% |
| Incomplete-only clean test | 5.6844 | 1.5380 | 9.194 | 15.98% | 28.51% |

Training loss at 4M tokens was 5.9018 (vs 6.6968 at 2M tokens). Versus baseline A, 4M H reduces held-out NLL/char by **24.5%** (2.0280 → 1.5313) and NLL/word by **24.5%** (12.105 → 9.140); versus H at 2M tokens it improves a further **8.7%** on NLL/char (1.6769 → 1.5313). This confirms continued learning with more bounded compute on the root-disjoint split.

Basic language diagnostics on the 4M model remain mostly degenerate: 0/6 greedy heuristic passes (6/6 flagged degenerate), 1/6 sampled heuristic pass (2/6 degenerate), with premature EOS on 3/6 straightforward prompts. Thus dataset-specific cross-entropy continues to improve with training, while basic conversational generation remains the unresolved separate diagnostic dimension. System-wide nvidia-smi peak was 1209 MiB for this run (per-process guard peak; see telemetry caveat in F).

### E.5 Basic language-generation diagnostic suite (Tests A–F)

The deterministic suite was added under `eu.kalafatic.evolution.controller.quality.BasicLanguageGenerationDiagnostics`, with tests in `BasicLanguageGenerationDiagnosticsTest`. It records for each of the six fixed prompts: generated text, token count, duration, tokens/s, termination/EOS, premature EOS, repeated token fraction, bigram/trigram repetition ratios, max repeated-token run, structural validity, degenerate-loop flag and an explicitly heuristic semantic assessment. It is intentionally **not** part of the primary dataset-learning acceptance score.

Observed results:
- Latest production model: greedy 0/6 heuristic passes, 3/6 degenerate loops; production-sampled 1/6 pass, with premature EOS on `How are you?` and repetitive/off-topic outputs on others. Basic conversational generation is **not fixed** by this remediation alone.
- Bounded 2M H combined model: greedy 0/6 heuristic passes (6/6 degenerate loops), sampled 0/6 heuristic passes (4/6 degenerate loops); still undertrained for conversational fluency, but dataset-learning NLL is substantially improved and generation diagnostics are now measured separately and deterministically.

### E.6 Build and test verification actually executed

- Build/test command: `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -B integration-test -pl eu.kalafatic.evolution.controller.tests -am -Dtest=<focused suite> -Dsurefire.failIfNoSpecifiedTests=false`
- Result: **BUILD SUCCESS**, **145/145 tests passed**, including the original focused suite plus `GpuStreamingLrScheduleTest`, `CpuGpuSchedulerParityTest`, `StreamingInstructionMaskAndValidationPolicyTest`, `StreamingStepAccountingTest`, `TrainingCheckpointControllerStateTest`, `TrainingResumeLifecycleTest`, `ForgeBestCheckpointRestoreTest`, `EvoArchitectureAndExporterPipelineTest` and `CheckpointContinuationTest`:
  - DatasetBuilder mask, SyntheticTrainingLoopAudit (12), Alpaca pipeline;
  - CandidateSearch (6), ForgeMemoryLifecycleRemediation (12, including independent archive validation/seqLen/semantic-root tests);
  - BasicLanguageGenerationDiagnostics (1), ForgeLatestRunRemediation (3), StreamingTrainingData (8);
  - OasstParquetReader (7), StructuredConversationAndOasst (9);
  - ForgeJvmMemoryArchitecture (14), ForgeStreamingLearningRemediation (5), ForgeCheckpointResumeStateRegression (1), GpuAdapterCpuParity (1), EvoModelPersistentArtifact (8), ForgeAutoConfigurator (9), AutoSizingService (7), AutoSizingAndEpochProvenanceRegression (5), AutoSizingSmallCorpusFixedVocabRegression (1), ForgeProductionFailureRemediation (10), ForgeWorkflow (3).
- A concurrent external build/user edit in unrelated files caused transient build races during the first two test launches; after the edited files stabilized and no concurrent Maven was running, the final focused suite passed cleanly. No unrelated files were modified by this work.
- Existing production CPU/CUDA parity, checkpoint-resume, export artifact and export-reload parity tests were included and passed. Export-reload parity for the latest production artifact was independently verified exact (maxAbsDiff 0). No new production multi-hour training was launched; all controlled experiments are bounded and reproducible from the recorded configs/seeds.

---

## F. Structured Assessment

**Dataset-specific learning (primary objective): IMPROVED / VERIFIED in bounded experiments; PARTIAL for production scale.** The latest production model does learn beyond n-gram baselines, and controlled remediation improves held-out character/word cross-entropy substantially (-17.3% NLL/char with tokenizer+capacity at 2M tokens; -12% from tokenizer alone; -10% from width alone; -24.5% at 4M verification tokens) while maintaining root-disjoint evaluation. The absolute held-out loss (1.531 nats/char at 4M tokens on the hard raw split) still reflects a small model on a hard conversation corpus.

**Model-selection quality: IMPROVED, PARTIALLY VERIFIED.** Candidate search now explores width/depth/LR, screens on a representative sample with full context and independent archive validation, propagates winner LR into final refinement, fixes streaming horizon/warmup and resume horizon scaling, and uses independent root-distinct semantic cases. The old/new protocol experiment confirms improved validation separation and rank correlation; however, selection still relies on a bounded 1-epoch/2-epoch screening proxy, so full long-run ranking calibration remains approximate.

**Basic language generation (separate diagnostic): NOT SOLVED / FAILED at bounded scale.** Tests A–F remain far from fluent/semantic success for the latest 950k production model and bounded 2M H model. The remediation fixes defective supervision (user-final EOS, terminal EOS self-target), increases tokenizer/capacity signal, and preserves selected decode settings, but it does not make a 1M–6M parameter model trained for 2M tokens conversant. This must not be conflated with dataset-learning score.

**Generalization: IMPROVED / VERIFIED on root-disjoint held-out splits.** Baseline raw held-out NLL/char 2.0280 → H 1.6769 (-17.3%); clean split 2.0617 → 1.7098 (-17.1%); tokenizer and width effects replicate on both splits. Root-disjoint train/val/test design and archive validation eliminate the previous same-sample window leakage. No claim is made for compositions/out-of-domain generalization beyond these bounded splits.

**Computational efficiency: TRADE-OFF EXPLICITLY MEASURED.** Baseline 122 s/2M tokens; H 158 s (+30%) with 6.6× params and higher VRAM (observed per-process guard peaks ~1–4 GiB; the harness's system-wide `nvidia-smi memory.used` sampler was contaminated by unrelated GPU workloads on two runs, so per-process values should be taken as approximate). Deeper d128 stacks were slower and worse; width d256-l2 was the productive capacity axis. Candidate screening with the new protocol costs ~2.5× the old screen time but is still bounded (~73–107 s per candidate on the controlled subset) and is far below final refinement cost. No arbitrary resource caps were added; production allocation remains governed by existing admission services.

---

## G. Remaining Issues, Limitations, Manual Verification and Final Classification

### Remaining issues

- Basic conversational generation remains weak/failed at the tested model scale/horizon; the 4M verification (see E.4) provides a bounded check, not proof of production 196M-token quality.
- Existing already-prepared `.evodata` archives still contain user-final incomplete branches (the OASST adapter fix applies to newly prepared data; a training-time filter for legacy archives was not added because bounded cleaning experiments showed negligible held-out NLL change and the production path is being fixed at preparation).
- Branching prefix duplication remains (prefix dedup did not materially improve held-out NLL at 1 epoch).
- Production candidate search still evaluates candidates at a bounded screen/refine budget; multi-hour scaling of architecture ranking is not exhaustively validated.
- GPU memory telemetry in the standalone harness used system-wide `nvidia-smi memory.used`; two runs were contaminated by external GPU activity. Production memory admission services were used for real training path tests, and per-run model/VRAM estimates remain approximate.
- The secondary `OllamaProvider` self-healing path still emits a legacy Modelfile with temperature 0.2; the authoritative Forge export path (`OllamaExporter`) now persists selected settings, but that fallback path could be aligned in a later targeted change.

### Manual verification instructions

1. Focused test verification (run only when no other Maven build shares the workspace):
```bash
cd /home/petr/git/evolution-221126
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -B integration-test \
  -pl eu.kalafatic.evolution.controller.tests -am \
  -Dtest=DatasetBuilderInstructionMaskTest,SyntheticTrainingLoopAuditTest,AlpacaEvodataTrainingPipelineTest,CandidateSearchTest,ForgeMemoryLifecycleRemediationTest,EvoModelPersistentArtifactTest,BasicLanguageGenerationDiagnosticsTest,ForgeLatestRunRemediationTest,StreamingTrainingDataTest,OasstParquetReaderTest,StructuredConversationAndOasstTest,ForgeJvmMemoryArchitectureTest,ForgeStreamingLearningRemediationTest,AutoSizingServiceTest,ForgeAutoConfiguratorTest,AutoSizingAndEpochProvenanceRegressionTest,ForgeCheckpointResumeStateRegressionTest,GpuAdapterCpuParityTest,ForgeWorkflowTest,AutoSizingSmallCorpusFixedVocabRegressionTest,ForgeProductionFailureRemediationTest \
  -Dsurefire.failIfNoSpecifiedTests=false
```
Expected: `BUILD SUCCESS`, all selected tests pass.
2. Inspect latest production artifacts read-only:
   - `/home/petr/workspace/forge-output/evo-aaa-v1664-e128-l2-h2-22122026-201916.evo`
   - `/home/petr/workspace/forge-output/checkpoint/evo-aaa-v1664-e128-l2-h2-22122026-201916/`
   - For the new exporter behavior, export an `EvoModelArtifact` and inspect generated `Modelfile` for `PARAMETER temperature/top_p/top_k/repeat_penalty` matching the artifact.
3. Run BasicLanguageGenerationDiagnostics against any loaded model/tokenizer with greedy and sampled settings; the result is a separate diagnostic report, not the dataset-learning gate.
4. Reproduce controlled runs using the recorded parameters in `/tmp/opencode/forge-latest-20261223/` (dataset provenance/fingerprints, tokenizer metrics, `runs/*/metrics.json`, `runs/*/eval_*.json`, `screening_protocol_results.json`).

### Final classification

**`PARTIALLY FIXED — REMAINING ISSUES`**

Dataset-specific learning, candidate protocol, supervision consistency, training dynamics, tokenizer efficiency and decode export were concretely improved and verified in bounded experiments and tests; basic conversational language generation and full production-scale validation remain unresolved and are explicitly disclosed.

