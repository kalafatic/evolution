# FORGE — Controlled Natural-Language Learning Experiment and Quality Verification Report

- **Report ID:** `FORGE_CONTROLLED_NATURAL_LANGUAGE_EXPERIMENT`
- **Date:** 2026-12-22
- **Repository:** `/home/petr/git/evolution-221126`
- **Experimental workspace:** `/tmp/opencode/forge-controlled-nl-20261222`
- **Machine-readable report:** `/home/petr/git/evolution-221126/FORGE_CONTROLLED_NATURAL_LANGUAGE_EXPERIMENT_REPORT.json`
- **Runtime:** Java 25 (`OpenJDK 25.0.5.1`), Eclipse RCP/Equinox/OSGi/Tycho, EMF, SWT; NVIDIA GeForce RTX 5070 Ti 16,303 MiB (14,525 MiB free at start)

## Final Status

| Dimension | Status |
|---|---|
| Implementation (confirmed defects) | **COMPLETE** |
| AUTO sizing redesign | **OPEN** (documented; no arbitrary threshold introduced) |
| Test verification | **PASS** (101 test executions across 3 targeted runs, 0 failures/errors/skips) |
| Controlled training | **COMPLETED** (7 bounded CUDA runs) |
| Natural-language quality | **FAILED** |
| Generalization | **FAILED** |
| Production readiness | **NOT_READY / NOT_VERIFIED** |
| Original failed experiment / production model modified | **NO** |
| Experimental models published / registered | **NO** |
| Git operations | **NONE** |
| CUDA→CPU silent fallback | **NONE** |

**Ultimate answer:** In these controlled experiments the remediated Forge pipeline measurably improved likelihood metrics (especially from streaming shuffle), but it **still only optimized loss**: every trained model produced repetitive, pseudo-word, or generic unrelated text, failed every production semantic check, and failed held-out generation/generalization. Do **not** publish or treat these models as capable natural-language models.

---

## 1. Executive Summary

The experiment reused the production Forge training components (`StreamingTrainingData`, production tokenizers, `GpuTrainingAdapter`/`GpuTrainingEngine` on CUDA, checkpoint capture/restore, `.evo` export, GGUF export, native inference, `SemanticQualityEvaluator`) in an isolated workspace, with root-aware train/validation/test separation and fixed evaluation prompts/decoding settings.

Key measured effects:

- **Streaming shuffle is real and has a large positive optimization effect.** Real-path batch composition changed from `1.26` distinct roots/batch (`84.2%` duplicate records, `479` all-same-root batches, max root run `108`) to `6.51` distinct roots/batch (`18.6%` duplicate records, `0` all-same-root batches, max root run `4`). At fixed token budget and architecture, shuffle (`A`) reduced best validation NLL from `5.4353 → 4.9168`, held-out test NLL/token from `5.8283 → 5.1585`, and held-out top-1 from `0.0733 → 0.1041`, and reduced greedy repetition (`0.476 → 0.141`).
- **Root-aware deduplication** modestly improved likelihood: `A→C` validation `4.9168 → 4.8197`, test NLL `5.1585 → 4.9454`; `B→D` validation `5.5725 → 5.5279`, test NLL `5.5322 → 5.3229`. It did not yield coherent generation or pass semantic checks.
- **Vocabulary 4,096 vs 1,664** improved per-character/per-word compression and held-out NLL/char (`A 4.9568 → B 4.768`; `C 4.7521 → D 4.5877`) but increased per-token NLL by construction of the larger vocabulary and did not improve semantic/coherent outputs. Larger vocabulary is **not** established as better for generation quality.
- **Capacity** (v1664 original, same budget): 0.95M/1.48M/2.0M parameters gave validation `4.9264/4.9292/4.9168` but held-out test NLL/token `5.2852/5.1585/5.3155` and NLL/char `5.0786/4.9568/5.1077`; the largest AUTO-like model was not best on held-out data.
- **All models failed generation quality.** On the fixed independent 13-case suite × 3 decoding modes (39 generations/model):
  - Production `SemanticQualityEvaluator`: `0` verified, `12–13` failed per decoding; set status `FAILED` for all models.
  - Strict coherent+topic-relevant diagnostic: `0/13` for every model and decoding.
  - Expected-topic keyword hit rate averaged `0.000–0.006`; output text was mostly pseudo-words, memorized templates, or repetitive generic phrases unrelated to the prompt/reference.

---

## 2. Initial Architecture and Implementation Assessment

Read/inspected:

- `FORGE_NATURAL_LANGUAGE_LEARNING_ROOT_CAUSE_REPORT.md/.json`
- Original failed experiment and preserved model/checkpoint/dataset artifacts (read-only)
- `EvoLlmTrainer`, `StreamingShuffle`, `GpuTrainingAdapter`, `GpuTrainingEngine`
- `LLMDarwinEngine`
- `SimpleBPETokenizer` and `ForgeAutoConfigurator`
- `DatasetProfiler`/`AutoSizingService`/`CandidateConfig`
- `StreamingNormalizedData`/`StreamingTrainingData`/`MarkdownCleaner`
- `TrainingCheckpoint`, `ReferenceEvoInferenceEngine`, `SemanticQualityEvaluator`, `OllamaExporter`

Findings against current code:

- `StreamingShuffle` exists in `eu.kalafatic.evolution.forge.trainer.api` with bounded reservoir buffer (`DEFAULT_BUFFER_CAPACITY=256`) and deterministic `baseSeed+epoch+1` per-epoch ordering; both `EvoLlmTrainer` and `GpuTrainingAdapter` streaming paths call it when enabled.
- `LLMDarwinEngine` enables streaming shuffle for both final-refinement paths: `gpu.setStreamingShuffleEnabled(true)` and `trainer.setStreamingShuffleEnabled(true)`.
- `EvoLlmTrainer` streaming path now tracks/captures/restores best-validation weights and updates `bestValLoss`/`bestEpoch`; `GpuTrainingAdapter` streaming path already did.
- **New defect found during artifact verification:** `TrainingCheckpoint.saveAtomic(Path)` (legacy in-memory payload fallback) wrote the best-validation weights length twice (`writeInt(len)` followed by `writeFloatSlice`, which writes its own length), corrupting best-weight payload alignment on reload. Fixed.
- **Metadata mismatch:** `CandidateConfig.generate` emitted `clipFactor=4.0`, while `GpuTrainingAdapter.buildConfig` forces `clipFactor=0`, `maxGradNorm=1.0`. Corrected metadata to `1.0`.
- **CPU/GPU refinement parity gap:** CPU final refinement constructed `EvoLlmTrainer` with EVO_FAST default LR (`1e-3`) and no shared early-stopping/adaptive controller, unlike GPU refinement's AUTO LR and controller. Added `LLMDarwinEngine.configureCpuRefinementTraining(...)` and wired it into CPU refinement.
- **AUTO sizing defect/risk confirmed:** `AutoSizingService` uses `MIN_TOKENS_PER_PARAM=0.5` and ranks largest feasible model first (lowest tokens/parameter); it does not use tokenizer fragmentation or root-aware uniqueness, and `LLMDarwinEngine`'s preliminary `profileCorpus` sets `effectiveTokens` to the raw/estimated token count. On the full failed dataset this reproduces the `d512-l4` 18.48M-parameter base at `0.6 tokens/param`; on bounded data it selects 2.0M/2.1M models at `0.52–0.55 tokens/param`, and for 427–481k tokens with vocab 4,096 finds **no candidate**. This remains an open design correction (no arbitrary fixed threshold was introduced).

---

## 3. Dataset Analysis

Source: `/home/petr/workspace/datasets/prepared_1600004e25e08a12_prep_phase-4.7_qual_evodata-quality-policy-8_clean_conservative-clean-1.evodata` (read-only).

Full archive: `19,793` records, all `CONVERSATION`, all `language=en`; `3,676` unique conversation roots (`conversationId` prefix before `:`), mean `5.38` branches/root.

Full root-aware split (seed `20261222`, `sha256(seed|root)[:8] mod 10`: 0–7 train, 8 val, 9 test):

| Partition | Roots | Records | Branches/root | Chars | Words |
|---|---:|---:|---:|---:|---:|
| Full train | 2,954 | 15,870 | 5.37 | 25,356,667 | 4,157,992 |
| Full val | 376 | 2,065 | 5.49 | 3,255,855 | 534,115 |
| Full test | 346 | 1,858 | 5.37 | 3,004,030 | 483,953 |

Root overlap between any partition pair: `0`.

### 3.1 Bounded experimental root subset

Because the controlled objective requires bounded training rather than another multi-hour run, a deterministic root subset was selected within the full split using `sha256(selectionSeed|root)` rank (`selectionSeed=20261223`): first `200` train roots and first `50` validation roots; the full `346`-root test partition was retained independent for evaluation. Excluded train/val roots are outside the experiment; impact is quantified below.

| Bounded partition | Roots | Records | Chars | Words | Mean chars | Median chars | Mean turns | User-end records | Assistant-start records |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Original train | 200 | 1,089 | 1,693,108 | 277,026 | 1,554.7 | 1,288 | 3.5 | 337 (31.0%) | 1 |
| Original val | 50 | 288 | 407,611 | 67,661 | 1,415.3 | 1,016 | 3.1 | 80 (27.8%) | 0 |
| Original test | 346 | 1,858 | 3,004,030 | 483,953 | 1,616.8 | 1,289.5 | 3.3 | 522 (28.1%) | 2 |
| Dedup train | 189 | 470 | 853,081 | 138,772 | 1,815.1 | 1,597 | 3.8 | 0 | 0 |
| Dedup val | 49 | 121 | 201,361 | 33,071 | 1,664.1 | — | — | 0 | 0 |
| Dedup test | 337 | 850 | 1,572,281 | 251,152 | — | — | — | 0 | 0 |

Linguistic/structure measurements (bounded original/complete):

- Assistant character share: train `0.830`, val `0.829`, test `0.854`; user share `0.146–0.171`.
- Function-word rate: `0.419–0.428`; assistant sentence length mean `16–17` words.
- Turn count distribution (train): 2 turns 149, 3 turns 241, 4 turns 583, 5 turns 95, 6 turns 21; branches are conversation-tree paths, not independent documents.
- Topic buckets by first-user keywords (train): other 428, technology/AI 259, coding/software 154, history/society 65, creative writing 53, science/math 42, general advice 61, cooking/food 14, health 12, business/finance 19. Test topics are more balanced across history/society `170`, coding `284`, technology `288`, creative `93`, science `92`, health `28`, business `51`, cooking `39`, other `669`.
- 28–31% of records end with a `user` turn (incomplete/unanswered branch leaf); dedup policy excludes them and overlapping branches.

**Conversation-tree flattening impact:** branches of the same root share prompt/assistant prefixes; within-root common-prefix mean `0.379` train / `0.361` val (first 4,000 chars sampled pairs), and raw batch composition is heavily root-correlated (Section 6). Dedup policy retained complete `user → ... → assistant` branches only, sorted complete branches per root by descending char length (deterministic hash tie-break), and kept a branch only when its prefix-overlap ratio with every already-kept branch was `< 0.5`. Exclusions (bounded): train `337` incomplete + `282` prefix-overlap ≥0.5; val `80` + `87`; test `524` + `484`. Full-root dataset threshold sensitivity (kept records): `0.5→8,798`, `0.7→10,958`, `0.8→12,089`, `0.9→13,094`.

---

## 4. Dataset Fingerprints and Split Provenance

Split/selection provenance is stored at `/tmp/opencode/forge-controlled-nl-20261222/datasets/exp200_provenance.json` and `split_provenance.json`; SHA-256 fingerprints at `datasets/fingerprints.json`:

| Artifact | SHA-256 |
|---|---|
| `exp200_original.evodata` | `71af2fa1792bd17218544d880a0dd657cbd22fc6b7467a183fcdf19da5f85cc6` |
| `exp200_dedup.evodata` | `f61a5012593838f9e6a88c3c957be4493bf57de339af0294cc1496a7434a5a58` |
| `exp200_original_train.jsonl` | `890eed0d2f4ddcb915a4263413dd3bb90d1858fe9baa478907b21f5276d34c31` |
| `exp200_original_val.jsonl` | `b16b50d95e0ba6b32ad63199bed83fcd751cd4bdbc98f6a77b9eef15ebc90d9b` |
| `exp200_original_test.jsonl` | `049de2c48642f66bd74c881f8aec6a061b40440216f66695c4d836f1351835f2` |
| `exp200_dedup_train.jsonl` | `8d371eebf66a685126f6c5ee08dacf0240c925bf2b11b722ed8519aca53f2a34` |
| `exp200_dedup_val.jsonl` | `26c31974347349dabad4843872e3a9095ebcc51b339b4c1720a516a66615a288` |
| `exp200_dedup_test.jsonl` | `714da0faa9625cc4f017c37af666ce43c4adf864794e492f2b39a8b0978ef849` |
| `eval_suite.json` | `eb6ab878719311d19f4b5c467c11b925f1a82e964fd89b23e6c89cbd7e3a9f0c` |
| `tok_v1664.json` | `7c36ca30a311d24804f8c75034ae6dce72ea0d1efe0ea89a67a35789884621f9` |
| `tok_v4096.json` | `881d64bb32ddfa33ff332c908a63449e68613dba35824b9a6f67fdf1c26c79d9` |

Split rules: exact root identity from `conversationId` prefix; no branch/root appears in more than one partition; selection of bounded roots by hash rank (not by score/content); dedup transformation deterministic (length desc then SHA-256 of `conversationId|hash`). No record was removed to improve benchmark scores.

### 4.1 Leakage / contamination audit

| Check | Result |
|---|---:|
| Train/val root overlap | `0` |
| Train/test root overlap | `0` |
| Val/test root overlap | `0` |
| Exact normalized recorded-text overlap test vs train / val | `0 / 0` |
| Test records whose normalized first prompt occurs in train | `0 / 1,858` |
| Test message occurrences also in train (all) | `23 / 6,612` |
| Unique test messages (len ≥20) also in train | `3` (generic short phrases) |
| Test record SimHash min-Hamming-distance to train: mean / near ≤3 / near ≤8 | `19.11 / 0 / 0` of 1,858 |
| Evaluation-suite prompts found as substrings in train/val documents | `0 / 0` |

The held-out suite uses 13 fixed prompts/references from root-disjoint test roots (plus one explicitly synthetic compositional prompt not present in train/val), so held-out results are not evidence from related training branches.

---

## 5. Experiment Configuration Matrix

All runs used production `StreamingTrainingData` + `GpuTrainingAdapter` streaming path on CUDA (no CPU fallback), tokenizers trained only on bounded original train text, `EvoLlmModel` with RoPE/RMSNorm/SwiGLU, `learningRate=0.001`, `microBatch=4`, `accumulation=2`, effective batch `8`, `seqLen=256`, `seed=42`, `epochs=1`, `total valid token positions=1,100,000` (per-epoch budget `1,100,000`, with deterministic cycle restarts for datasets whose full epoch token positions are below budget), 4 mid-run validation milestones (`275k, 550k, 825k, 1,100k`).

| Experiment | Tokenizer vocab | Dataset | Streaming shuffle | Blocks | Params | Full-epoch window tokens | Raw tokens single pass |
|---|---:|---|---|---:|---:|---:|---:|
| A0 baseline | 1,664 | Original | Disabled | 4 | 1,475,712 | 1,045,436 | 590,385 |
| A | 1,664 | Original | Enabled | 4 | 1,475,712 | 1,045,436 | 590,385 |
| B | 4,096 | Original | Enabled | 2 | 1,573,504 | 829,316 | 481,185 |
| C | 1,664 | Root-aware dedup | Enabled | 4 | 1,475,712 | 539,027 | 299,005 |
| D | 4,096 | Root-aware dedup | Enabled | 2 | 1,573,504 | 427,051 | 242,725 |
| E small (capacity probe) | 1,664 | Original | Enabled | 2 | 950,912 | 1,045,436 | 590,385 |
| E large (capacity probe) | 1,664 | Original | Enabled | 6 | 2,000,512 | 1,045,436 | 590,385 |

**Parameter matching:** same `dModel=128`, `heads=2`, `dff=512`, `seqLen=256`; total parameter counts for vocab 1,664 vs 4,096 were matched within `6.2%` by adjusting depth (`blocks=4` vs `blocks=2`) because embedding/output-head parameters necessarily grow with vocabulary. Depth difference is a disclosed limitation; actual parameter counts are reported and are not treated as vocabulary-only equivalence.

**Token budget execution:** each run processed exactly `1,100,000` valid token positions (`processedTokens=1,100,000`) via the experiment source wrapper around production `StreamingTrainingData`; `A/B/C/D` full dataset coverage occurs at least once per cycle (`A/B` one full epoch plus a bounded prefix of a second cycle; `C/D` two/three cycles). The wrapper is an experiment harness only; the production trainer/adapter, shuffle, batching, optimizer, validation, checkpoint and export paths are production classes.

---

## 6. Streaming Shuffle Measurements

### 6.1 Real production streaming source order verification (`exp200_original.evodata`, v1664, seqLen 256, batch 8)

File: `/tmp/opencode/forge-controlled-nl-20261222/shuffle_verification.json`

| Ordering | Windows | Distinct roots/batch | Duplicate-record fraction/batch | All-same-root batches | Max root run |
|---|---:|---:|---:|---:|---:|
| Original archive order | 5,156 | `1.2609` | `0.8424` | `479 / 644` | `108` |
| Shuffle epoch 0 | 5,156 | `6.5093` | `0.1863` | `0 / 644` | `4` |
| Shuffle epoch 1 | 5,156 | `6.4953` | `0.1881` | `0 / 644` | `4` |

Verified on the full real streaming path:

- `permutationEpoch0=true`: shuffled epoch emits every one of 5,156 windows exactly once (multiset/content counts equal, no missing or repeated window in an epoch).
- `deterministicRepeatEpoch0=true`: repeating the same seed/epoch gives identical order.
- `epoch0DiffersFromEpoch1=true`: epochs are independently shuffled.
- `resumeSuffixMatches=true`: skipping the first 1,000 emitted samples on a fresh iterator yields the exact suffix of the same deterministic epoch order (resume-safe).
- `validationDeterministicUnshuffled=true`: validation source has 1,268 windows and is not shuffled; repeated iteration is identical.
- `bufferCapacity=256` (`StreamingShuffle.DEFAULT_BUFFER_CAPACITY`), bounded memory; no complete dataset materialization.
- Experiment run metrics confirm `shuffle=true` on all A–D/E runs through `GpuTrainingAdapter` streaming path; CPU trainer test `trainerStreamingShuffleIsOptInAndPerEpochDeterministic` verifies the CPU streaming path consumes the exact `StreamingShuffle` per-epoch order and weights/loss match pre-shuffled source; new GPU test verifies deterministic GPU streaming shuffle (`weightMaxAbsDiff=5.96e-8`).
- `LLMDarwinEngine` production final refinement enables shuffle on both paths (`gpu.setStreamingShuffleEnabled(true)`, `trainer.setStreamingShuffleEnabled(true)`).

Experiment source coverage (content-hash based, 4 milestones/cycles; content hashes merge byte-identical windows and cycles repeat when full epoch is smaller than the fixed token budget):

| Run | Emitted window samples | Distinct window content hashes | Repeated emissions |
|---|---:|---:|---:|
| A0 | 5,427 | 4,520 | 907 |
| A | 5,428 | 4,520 | 908 |
| B | 5,716 | 3,842 | 1,874 |
| C | 5,246 | 2,551 | 2,695 |
| D | 5,501 | 2,125 | 3,376 |

All A/B/C/D source cycles cover the full shuffled epoch (permutation verified separately); repetition arises from reaching the fixed 1.1M-token budget after full cycles for the smaller datasets/tokenizers.

---

## 7. Tokenizer Comparison

Tokenizers trained on the bounded original training partition only (`1,089` records, `200` roots); production `SimpleBPETokenizer` with `maxSamplingChars=1,000,000` (actual sampled `1,000,707` chars, 8 strata), compacted real vocab, round-trip probes true.

| Metric | v1664 | v4096 |
|---|---:|---:|
| Real vocabulary size | 1,664 | 4,096 |
| Train time | 17.2 s | 42.3 s |
| Train tokens/word (original / dedup) | `2.127 / 2.151` | `1.733 / 1.746` |
| Train tokens/char | `0.348` | `0.2835` |
| Words split >2 tokens (train) | `28.99%` | `17.40%` |
| Single-token words (train) | `50.4%` | `63.6%` |
| Validation tokens/word | `2.138` | `1.805` |
| Validation >2-token words | `30.96%` | `20.75%` |
| Byte-token frequency (val) | `0.349%` | `0.413%` |
| UNK | `0` | `0` |
| Vocab used (train / val) | `84.7% / 80.3%` | `88.5% / 73.4%` |
| Unigram entropy (train nats/token) | `6.360` | `6.892` |
| Unigram char-NLL proxy (train) | `2.214` | `1.954` |
| Round-trip probes | all exact | all exact |

Context/window behavior at `seqLen=256` (`StreamingTrainingData` uses overlapping windows, no content truncation):

| Dataset / tokenizer | Records | Raw tokens incl. EOS | Windows | Window token positions/epoch | Docs needing >1 window |
|---|---:|---:|---:|---:|---:|
| Original / v1664 | 1,089 | 590,385 | 5,156 | 1,045,436 | 70.3% |
| Original / v4096 | 1,089 | 481,185 | 4,288 | 829,316 | 62.7% |
| Dedup / v1664 | 470 | 299,005 | 2,570 | 539,027 | 79.8% |
| Dedup / v4096 | 470 | 242,725 | 2,134 | 427,051 | 74.9% |

Tokenizer/checkpoint/model consistency (`artifact_verification.json`): for all runs `tokenizerVocabSize == modelVocabSize == artifactVocabSize == checkpointVocabSize`; artifact/checkpoint tokenizer maps equal; native inference used the same tokenizer; GGUF export succeeded from the same artifact with the same snapshot vocabulary.

Larger vocabulary clearly reduces fragmentation/compression (22% fewer tokens per word, 39% fewer >2-token words, lower char-NLL proxy), but held-out generation quality did not pass; larger vocabulary is **not** by itself a fix (Section 11/15).

---

## 8. AUTO Sizing Analysis

Production `AutoSizingService`/`ForgeAutoConfigurator` inspected and probed (`auto_sizing_analysis.json`):

| Scenario (vocab, effective tokens) | AUTO candidates/selection | Params | Tokens/param |
|---|---|---:|---:|
| Full original v1664, 11M | d512-l4, seq2048, epochs11, lr5e-4 (reproduces failed base) | 18,485,760 | `0.60` |
| Full original v4096, 9M | d512-l2, seq2048, epochs13 | 12,585,472 | `0.72` |
| Full dedup v1664, 3.4M | d256-l4, seq1024, epochs20 | 5,048,576 | `0.67` |
| Full dedup v4096, 2.8M | d256-l2, seq1024, epochs20 | 4,195,584 | `0.67` |
| Bounded budget v1664, 1.1M | d128-l6, seq512, epochs20 | 2,000,512 | `0.55` |
| Bounded budget v4096, 1.1M | d128-l4, seq512, epochs20 | 2,098,304 | `0.52` |
| Bounded dedup v1664, 539k | d128-l2 | 950,912 | `0.57` |
| Bounded dedup v4096, 427k | **no candidate** | — | — |

**Conclusion:** the current `MIN_TOKENS_PER_PARAM=0.5` band and capacity-first ranking (largest feasible model first) select models with only ~0.5–0.7 tokens/parameter, far above the documented Chinchilla-informed data-efficiency target (`ForgeAutoConfigurator.TOKENS_PER_PARAM=20`), while ignoring root-aware uniqueness and tokenizer fragmentation. In the failed production run this selected the 18.5M base (`d512-l4`) on an ~8.6M unique-token corpus. In bounded experiments, capacity probe `E small/A/E large` (0.95M/1.48M/2.0M) showed validation NLL `4.9264/4.9292/4.9168` but held-out test NLL/token `5.2852/5.1585/5.3155` and NLL/char `5.0786/4.9568/5.1077`: larger was not reliably better; the middle capacity had best held-out generalization.

**Correction status:** no arbitrary fixed threshold or model-tier cap was introduced. A data-aware AUTO redesign using measured unique effective tokens, root diversity, tokenizer fragmentation, expected workload and held-out validation is required; this is recorded as an open defect (`D5`), not hidden.

---

## 9. Training and Validation Curves

All runs used the real Forge CUDA streaming trainer (`GpuTrainingAdapter` + `GpuTrainingEngine`) with `setStreamingShuffleEnabled(true)` for A–E, fixed controller (`earlyStoppingEnabled=false`, `adaptiveLrEnabled=false`), best-checkpoint capture enabled, and fixed token budget.

### Per-epoch / token-milestone validation (CPU evaluation over 128 evenly strided validation windows; full device validation also recorded per epoch)

| Run | 25% NLL / top1 | 50% | 75% | 100% final | Final bestVal (all val, device) | Final val CPU sample | Final top1 |
|---|---:|---:|---:|---:|---:|---:|---:|
| A0 baseline | `6.1712 / .0460` | `5.8196 / .0640` | `5.5715 / .0784` | `5.4458 / .0926` | `5.4353` | `5.4458` | `0.0926` |
| A | `5.7790 / .0759` | `5.2917 / .1080` | `5.0104 / .1243` | `4.9292 / .1363` | `4.9168` | `4.9292` | `0.1363` |
| B | `6.4990 / .0740` | `5.9930 / .1022` | `5.7571 / .1206` | `5.6100 / .1324` | `5.5725` | `5.6100` | `0.1324` |
| C | `5.8190 / .0706` | `5.2578 / .1145` | `4.9666 / .1385` | `4.8407 / .1455` | `4.8197` | `4.8407` | `0.1455` |
| D | `6.4621 / .0683` | `5.9747 / .1015` | `5.6939 / .1273` | `5.5385 / .1394` | `5.5279` | `5.5385` | `0.1394` |

Epoch/training metrics:

| Run | Steps | Tokens | Completed epochs | Train loss | Best val | Best epoch | Last LR | Last grad norm | Clipped steps | Duration | GPU memory/utilization |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| A0 | 679 | 1,100,000 | 1 | `5.8491` | `5.4353` | 1 | `1e-3` | `1.0761` | 169 | 130.0 s | not sampled; GPU idle 0% before/after |
| A | 679 | 1,100,000 | 1 | `4.8720` | `4.9168` | 1 | `1e-3` | `1.4613` | 365 | 129.7 s | not sampled; GPU idle 0% before/after |
| B | 715 | 1,100,000 | 1 | `5.5926` | `5.5725` | 1 | `1e-3` | `1.4456` | 206 | 73.3 s | not sampled; GPU idle 0% before/after |
| C | 656 | 1,100,000 | 1 | `5.0602` | `4.8197` | 1 | `1e-3` | `1.4841` | 108 | 126.3 s | not sampled; GPU idle 0% before/after |
| D | 688 | 1,100,000 | 1 | `5.6766` | `5.5279` | 1 | `1e-3` | `1.7105` | 99 | 71.2 s | not sampled; GPU idle 0% before/after |

Note: because the bounded experiment budget was one epoch of 1.1M tokens, the streaming cosine schedule used the configured initial LR `1e-3` for that first (uncalibrated) epoch and `bestEpoch=1`; best weights equal the final epoch weights; best-checkpoint multi-epoch restore behavior is covered by existing unit tests and by the mid-run milestone checkpoints (`chkBestDiff=0.0`, `exportDiff=0.0`). Per-run device-side validation used all validation windows; milestone CPU evaluation sampled 128 evenly-strided windows for cost. GPU utilization/VRAM was not sampled per run (GPU was idle at `0%` before/after; production memory estimates fit comfortably in `14.5 GB` free; this is disclosed as a limitation).

---

## 10. Held-Out Generation Examples

Fixed independent suite: 13 cases from root-disjoint test roots + deterministic continuation prompts + synthetic compositional prompt; three decodings per case. The suite covers all required evaluation dimensions: (1) natural sentence continuation, (2) paragraph continuation, (3) topic preservation via expected reference keywords, (4) contextual relevance via prompt/reference overlap, (5) grammar/sentence structure via function-word/valid-word metrics, (6) coherent multi-sentence generation (including normal sampling outputs), (7) similar-topic discrimination via expected vs distractor keywords, (8) fact/relationship consistency (`qa_fact` carbon protons=6; biography), (9) unseen compositional combination (bias/variance + Stable Diffusion), (10) repetition/degeneration resistance via trigram/4-gram repeat metrics, plus short/long text variation:

- Greedy: `temperature=0.0, topP=1.0, topK=0, repeatPenalty=1.0, seed=42`
- Low-temp: `temperature=0.2, topP=0.9, topK=40, repeatPenalty=1.0, seed=42`
- Normal: `temperature=0.8, topP=0.95, topK=50, repeatPenalty=1.0, seed=42`

No repetition penalties or token suppression were used. Full outputs are in `/tmp/opencode/forge-controlled-nl-20261222/runs/<id>/generation_eval.json`; representative outputs (truncated):

**A0 (unshuffled baseline, v1664, original)**
- `qa_programming` greedy: `Theeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee`
- `qa_cooking` low-temp: `The you have athing to the cheases of the muse of the best to the cheases of the pa of the muse of the pay and`
- `qa_math` normal: `The you a vonsmve to a best to the chy in the point of those nots of the person would beic a dusts to the bops and bet`

**A (shuffle, v1664, original)**
- `qa_cooking` greedy: `Here is a fewayer of the pickled peppers, the pickledgength, the pickledgence of the pickledgeng`
- `qa_math` greedy: `You're a feeling that is affect the Earth is affect the Earth is affect the Earth is affected by the Earth is affect the Earth is affect the Earth is`
- `qa_math` normal: `Thgar: Pragarget, there are due to make the world or guident. It does not work. I do to airations of a music`

**B (shuffle, v4096, original)**
- `qa_cooking` greedy: `Yes, is a ratwork of the most important to the most important to the most important to the most important to the most important to better to better to better to`
- `qa_programming` greedy: `Yes, is a list of the following command "p" is a list of the following command:\n''' "p" is a list of the command:\n``` \n```     `
- `qa_fact` normal: `Yes,, or a brience of a variety of all mightning of randers. It is a common certains. The Bosslfranded millal`

**C (shuffle, v1664, dedup)**
- `qa_cooking` greedy: `Here are someonents of the world issuesed to make a fastical to the world, and the world, and the world, and the world, and the world`
- `qa_math` normal: `2. \n-29237, 2020242579, 2,737957.0201282016,`
- `qa_programming` low-temp: `PUs a pickme of the world, the picker's important to the world, and the world and the world.`

**D (shuffle, v4096, dedup)**
- `qa_cooking` greedy: `Yes, the Blay of the importance of the importance of the density of the importance of the density of the range of the range of the rang`
- `qa_programming` greedy: `Yes, the following command?\n\n### assistant:\nYes, the volume of the volume of the volume...`
- `qa_fact` normal: `Yes,hter, and then the life of a variety of the state of their ownques from these key to began to be able to the context of the specific methods and the most context.`

All outputs are preserved verbatim in the workspace JSON files. None answers the prompt coherently or stays on topic.

---

## 11. Semantic and Coherence Evaluation

Production evaluator: `SemanticQualityEvaluator` v2.1 (`evaluateSet` with all cases treated as truncated at a token cap, so sentence-boundary-only failure is not used as an excuse; word validity, function-word band, repetition, content overlap and bigram overlap still apply).

| Run | Decoding | Semantic status | Verified / Failed / NotVerified | Strict coherent+topic-relevant | Avg greedy/low repetition | Avg words | Avg expected keyword hit | Avg distractor hit |
|---|---|---|---:|---:|---:|---:|---:|---:|
| A0 | greedy | FAILED | `0 / 13 / 0` | `0/13` | `0.476` | 18.0 | `0.000` | `0.000` |
| A0 | low_temp | FAILED | `0 / 12 / 1` | `0/13` | `0.226` | 16.3 | `0.000` | `0.000` |
| A0 | normal | FAILED | `0 / 12 / 1` | `0/13` | `0.000` | 23.5 | `0.006` | `0.000` |
| A | greedy | FAILED | `0 / 13 / 0` | `0/13` | `0.141` | 19.3 | `0.000` | `0.000` |
| A | low_temp | FAILED | `0 / 12 / 1` | `0/13` | `0.100` | 23.2 | `0.006` | `0.000` |
| A | normal | FAILED | `0 / 12 / 1` | `0/13` | `0.000` | 23.4 | `0.005` | `0.000` |
| B | greedy | FAILED | `0 / 12 / 1` | `0/13` | `0.393` | 29.3 | `0.000` | `0.000` |
| B | low_temp | FAILED | `0 / 13 / 0` | `0/13` | `0.232` | 29.5 | `0.000` | `0.000` |
| B | normal | FAILED | `0 / 12 / 1` | `0/13` | `0.003` | 27.8 | `0.000` | `0.000` |
| C | greedy | FAILED | `0 / 12 / 1` | `0/13` | `0.303` | 23.5 | `0.000` | `0.000` |
| C | low_temp | FAILED | `0 / 12 / 1` | `0/13` | `0.159` | 22.5 | `0.000` | `0.000` |
| C | normal | FAILED | `0 / 12 / 1` | `0/13` | `0.000` | 20.5 | `0.000` | `0.002` |
| D | greedy | FAILED | `0 / 13 / 0` | `0/13` | `0.633` | 35.8 | `0.000` | `0.000` |
| D | low_temp | FAILED | `0 / 13 / 0` | `0/13` | `0.495` | 32.8 | `0.000` | `0.000` |
| D | normal | FAILED | `0 / 12 / 1` | `0/13` | `0.000` | 27.9 | `0.000` | `0.031` |

`Expected keyword hit` is the diagnostic topic-preservation proxy derived from reference content keywords; `distractor hit` checks unrelated topic words. Every model has near-zero expected-topic overlap and does not produce coherent answers. v4096 models produce more word-like token sequences (valid-word ratio 1.0) but they are pseudo-words/grammatically meaningless strings, so word-shape validity alone is not a quality pass. No model produces a fluent-looking but unrelated text that is accepted: strict coherent+topic-relevant passes are `0/13` for all.

---

## 12. CPU/GPU Parity

- `GpuAdapterCpuParityTest`: PASS — CPU model forward matches GPU engine forward on identical weights.
- `CpuGpuSchedulerParityTest`: PASS — CPU and GPU streaming paths schedule identical learning rates.
- GPU runs used actual CUDA (`GpuTrainingAdapter`/`GpuTrainingEngine`, RTX 5070 Ti); no CPU fallback was triggered; `device` metrics for all runs = CUDA.
- CPU final-refinement AUTO parity fix: `LLMDarwinEngine.configureCpuRefinementTraining` now sets AUTO model-size LR (`ForgeAutoConfigurator.suggestLearningRate(refineParamCount)`) and enables the shared early-stopping/adaptive controller, matching the GPU AUTO setup; explicit presets retain fixed-epoch/fixed-LR behavior. New regression assertion passed (`42/42` suite).
- `clipFactor` metadata corrected from `4.0` to `1.0`, matching `GpuTrainingAdapter` actual `maxGradNorm=1.0`; regression assertion passed.

---

## 13. Checkpoint and Export Verification

For every experiment run (A0, A, B, C, D, E-small, E-large), `artifact_verification.json` records:

- Tokenizer vocabulary maps identical across `tokenizer.json`, `model.evo`, and `latest-checkpoint.chk` (`artifactVocabEqualsTokenizer=true`, `checkpointVocabEqualsTokenizer=true`).
- `.evo` reloaded model weights equal checkpoint best-validation weights and current weights with `maxAbsDiff = 0.0` for all runs.
- `checkpointBestLength` matches model parameter count; best validation weights survived save/load without offset corruption after the `TrainingCheckpoint` fix.
- GGUF export from the same artifact succeeded for all runs (`exports/ollama/evo.gguf`, e.g., 5.94 MB v1664 and 6.39 MB v4096).
- Mid-training milestone checkpoints loaded and evaluated successfully; all runs had `chkBestDiff=0.0`, `exportDiff=0.0`.
- Runtime inference evaluation loaded `.evo` artifacts and used the exact tokenizer; native inference tokenizer/model vocabulary consistent.
- GGUF runtime inference in Ollama was not executed; only GGUF artifact export verified.

---

## 14. Defects Discovered and Corrections

1. **`TrainingCheckpoint.saveAtomic(Path)` best-validation payload corruption**
   - Reproduction: smoke/experiment checkpoint best weights differed from host model (`maxAbsDiff≈1.15`) while current weights matched; direct inspection showed an extra length word in the resume trailer.
   - Root cause: `saveAtomic(Path)` legacy fallback wrote `dos.writeInt(len)`, then called `writeFloatSlice(...)`, which writes another length prefix; loader reads one length.
   - Fix: use `writeRawFloatSlice` after the explicit length in `TrainingCheckpoint.java`.
   - Regression: `TrainingCheckpointControllerStateTest.testBestValidationWeightsRoundTripThroughInMemorySaveAtomic` PASS.

2. **Candidate gradient-clipping metadata mismatch (`clipFactor=4.0` vs applied `1.0`)**
   - Root cause: `CandidateConfig.generate` hardcoded `clipFactor=4.0`; `GpuTrainingAdapter.buildConfig` forces `clipFactor=0, maxGradNorm=1.0`; `AutoSizingService` builds `TrainingConfiguration.clipFactor=1.0`.
   - Fix: emit `1.0` consistently in `CandidateConfig.java`.
   - Regression: `ForgeStreamingLearningRemediationTest` candidate metadata assertion PASS.

3. **CPU vs GPU final-refinement LR/controller parity**
   - Root cause: CPU branch did not set AUTO LR nor enable shared controller; GPU branch did.
   - Fix: `LLMDarwinEngine.configureCpuRefinementTraining(...)` called in CPU refinement; AUTO uses model-size LR and enables shared controller; explicit presets stay fixed.
   - Regression: new parity assertion PASS; `GpuAdapterCpuParityTest`/`CpuGpuSchedulerParityTest` PASS.

4. **Prior streaming shuffle/best-checkpoint remediation verified**
   - `StreamingShuffle` bounded deterministic order verified on the real archive/stream; production `LLMDarwinEngine` enables it on CPU and CUDA; GPU streaming shuffle deterministic test PASS; empirical NLL improvement measured.

5. **Open defect `D5`: AUTO sizing not data-efficient**
   - `MIN_TOKENS_PER_PARAM=0.5` + capacity-first ranking selects 0.5–0.7 tokens/param models and ignores fragmentation/root uniqueness; bounded dedup v4096 has no candidate. No arbitrary fixed threshold was added; redesign recommended with controlled evidence. Status: **OPEN / NOT_CORRECTED**.

---

## 15. Full Experiment Comparison

### 15.1 Primary matrix table (required metrics)

| Metric | A (v1664, original, shuffle) | B (v4096, original, shuffle) | C (v1664, dedup, shuffle) | D (v4096, dedup, shuffle) |
|---|---:|---:|---:|---:|
| Parameters | 1,475,712 | 1,573,504 | 1,475,712 | 1,573,504 |
| Unique training tokens | 299,005 | 242,725 | 299,005 | 242,725 |
| Unique tokens/parameter | 0.203 | 0.154 | 0.203 | 0.154 |
| Tokens/parameter (processed budget 1.1M) | 0.745 | 0.699 | 0.745 | 0.699 |
| Tokens/word (train) | 2.127 | 1.733 | 2.151 | 1.746 |
| Best validation NLL/token | **4.9168** | 5.5725 | **4.8197** | 5.5279 |
| Held-out test NLL/token | 5.1585 | 5.5322 | **4.9454** | 5.3229 |
| Held-out test NLL/char | 4.9568 | 4.7680 | 4.7521 | **4.5877** |
| Held-out test NLL/word | 40.8282 | 39.2735 | 39.1417 | **37.7877** |
| Held-out top-1 accuracy | **0.1041** | 0.0952 | **0.1084** | 0.0983 |
| Semantic quality (production) | FAILED | FAILED | FAILED | FAILED |
| Semantic verified cases | 0/13 | 0/13 | 0/13 | 0/13 |
| Topic preservation (expected keyword hit avg) | 0.000–0.006 | 0.000 | 0.000 | 0.000 |
| Coherence (strict coherent+topic pass) | 0/13 | 0/13 | 0/13 | 0/13 |
| Repetition rate (greedy / low-temp repeated trigram avg) | 0.141 / 0.100 | 0.393 / 0.232 | 0.303 / 0.159 | 0.633 / 0.495 |
| Generation pass rate | 0% | 0% | 0% | 0% |
| Training duration | 129.7 s | 73.3 s | 126.3 s | 71.2 s |

### 15.2 Baseline and capacity probes

| Run | Params | Best val NLL | Test NLL/token | Test NLL/char | Test top1 | Semantic | Coherent | Duration |
|---|---:|---:|---:|---:|---:|---|---:|---:|
| A0 baseline unshuffled | 1,475,712 | 5.4353 | 5.8283 | 5.6005 | 0.0733 | FAILED 0/13 | 0/13 | 130.0 s |
| E small v1664 blocks2 | 950,912 | 4.9264 | 5.2852 | 5.0786 | 0.0985 | FAILED 0/13 | 0/13 | 174.1 s* |
| A v1664 blocks4 | 1,475,712 | 4.9168 | 5.1585 | 4.9568 | 0.1041 | FAILED 0/13 | 0/13 | 129.7 s |
| E large v1664 blocks6 | 2,000,512 | 4.9107 | 5.3155 | 5.1077 | 0.0998 | FAILED 0/13 | 0/13 | 264.0 s* |

\* E small and E large were run concurrently on the GPU and their wall durations include contention; matrix durations are sequential.

### 15.3 Which changes improved learning?

- **Streaming shuffle:** clearly improved optimization and held-out likelihood (`A0→A`: test NLL `5.8283→5.1585`, top1 `0.0733→0.1041`, validation `5.4353→4.9168`, greedy repetition `0.476→0.141`). This is the strongest demonstrated effect of the remediation.
- **Root-aware deduplication:** modest likelihood gain (`A→C`, `B→D`), mixed repetition effect (`D` greedy repetition worsened to `0.633`), no semantic/coherent pass. It did not independently fix language quality.
- **Larger vocabulary:** improved compression and per-char/per-word held-out NLL (`A→B`, `C→D`) but not per-token NLL or semantic/coherent generation; tokenization choice alone is insufficient.
- **Model capacity:** larger capacity slightly improved validation NLL (`E small→A→E large`), but the largest AUTO-like model was not best on held-out test/char NLL; increasing capacity is not justified by this experiment.
- **Overall:** despite measurable loss improvements, **no combination** produced coherent, relevant, non-repetitive text or generalization on held-out root-independent prompts.

---

## 16. Limitations and Unresolved Risks

1. **Bounded scope:** experiments used 200 train roots / 50 val roots, 1.1M token positions, one epoch (with 4 mid-run validation milestones), and a ~1.5M-parameter matched pair. This is sufficient for controlled comparative diagnosis and failure detection but not equivalent to full production training; larger-scale retraining could behave differently, but this task explicitly forbids another multi-hour production run before credible bounded evidence.
2. **Depth matching:** matched parameter counts required different block counts (`4` vs `2`) for vocab `1,664` vs `4,096`; tokenizer effect is therefore not purely isolated from depth, though total parameter counts differ by only `6.2%`.
3. **Unique-token proxy:** `unique effective train tokens` was measured as the token count of the root-aware deduplicated complete-branch dataset for the same roots (`299,005` v1664 / `242,725` v4096), a lower-bound proxy; exact message-level union token counts were not computed.
4. **GPU telemetry:** per-run `nvidia-smi` utilization/VRAM sampling was not attached to the trainer runs; GPU was idle before/after and model memory estimates (~390–490 MB) fit within 14.5 GiB free. Wall durations and CUDA backend/device are recorded; E probe durations have concurrent-run contention.
5. **Checkpoint epoch curve:** bounded runs had `epochs=1` (budget over full coverage + cycles), so `bestEpoch=1`; multi-epoch best-checkpoint selection/restore is verified by unit tests (`EvoLlmTrainerBestCheckpointTest`, `ForgeBestCheckpointRestoreTest`, `ForgeStreamingLearningRemediationTest`) and milestone checkpoint/export parity, not by an overfitting multi-epoch run in this experiment.
6. **GGUF:** GGUF files were exported and verified to exist from the same artifact/vocabulary; Ollama/llama.cpp runtime inference parity was not executed.
7. **AUTO sizing:** open defect; no arbitrary threshold/model-tier change was introduced. A proper redesign should use measured unique effective tokens, root diversity, tokenizer fragmentation, workload and held-out validation.
8. **Generation evaluation:** evaluation uses 13 fixed prompts/cases × 3 decodings; this is intentional and independent but not exhaustive. All outputs are preserved; failure is unambiguous (0 production semantic passes, 0 strict coherent/topic passes, ~0 topic keyword hits, extensive repetition/pseudo-words).

---

## 17. Final Acceptance Verdict

| Acceptance criterion | Result |
|---|---|
| Real Forge training pipeline completed | **YES** (7 bounded CUDA runs through production streaming trainer) |
| Streaming shuffle active and verified | **YES** (source enabled CPU+GPU; real-stream permutation/coverage/determinism/resume metrics; empirical loss improvement) |
| Dataset provenance and root-aware separation verified | **YES** (0 root/text/prompt/near-duplicate leakage across train/val/test; independent test suite) |
| Tokenizer and model dimensions consistent | **YES** (vocab/model/checkpoint/artifact/GGUF export consistent) |
| Best checkpoint restored correctly | **YES** (artifact == checkpoint best/current max abs diff `0.0`; regression tests pass) |
| Exported model matches checkpoint weights | **YES** (`maxAbsDiff=0.0` all runs; GGUF exported) |
| Numerical validation is valid | **YES for numerical NLL measurement**, but insufficient for acceptance |
| Held-out evaluation independent | **YES** (root-disjoint test roots; leakage audit clean) |
| Generated text coherent, relevant, non-repetitive | **NO — FAILED** (`0/13` semantic verified, `0/13` strict coherent/topic pass for every model/decoding; repetitive/pseudo-word/template outputs) |
| Generalization beyond memorized passages | **NO — FAILED** (held-out root-independent prompts/topics show ~0 topic keyword hit; no semantic overlap) |
| No production model / original experiment modified | **YES** (read-only evidence; isolated workspace; no publication/registration) |

### Final classification

- **IMPLEMENTATION:** COMPLETE for confirmed defects (`TrainingCheckpoint` best-weight persistence, `CandidateConfig` clip metadata, CPU/GPU refinement parity); AUTO sizing redesign remains OPEN.
- **TEST VERIFICATION:** PASS — Tycho `BUILD SUCCESS`; targeted/regression runs `42/42 PASS`, `54/54 PASS`, `5/5 PASS` (101 test executions, 0 failures/errors/skips).
- **CONTROLLED TRAINING:** COMPLETED — A0, A, B, C, D plus E-small/E-large capacity probes on CUDA.
- **NATURAL-LANGUAGE QUALITY:** **FAILED**.
- **GENERALIZATION:** **FAILED**.
- **PRODUCTION READINESS:** **NOT_READY / NOT_VERIFIED**.

### Ultimate answer

**The remediated Forge pipeline now measurably improves optimization/held-out likelihood and reduces repetition when streaming shuffle is enabled, but it still merely optimizes training/validation loss on the available data: no tested configuration learned a coherent, topic-relevant, generalizing natural-language model. Do not publish the experimental models or treat the remediation as having solved natural-language capability.**

---

### Evidence paths

- JSON report: `/home/petr/git/evolution-221126/FORGE_CONTROLLED_NATURAL_LANGUAGE_EXPERIMENT_REPORT.json`
- Workspace: `/tmp/opencode/forge-controlled-nl-20261222`
  - `datasets/` (experimental `.evodata`, JSONL splits, provenance, fingerprints, `eval_suite.json`, leakage analysis)
  - `tokenizers200/` (v1664/v4096 tokenizer JSON and metrics)
  - `runs/<id>/` (`metrics.json`, `model.evo`, `latest-checkpoint.chk`, `milestone_*.chk`, `config.json`, `tokenizer.json`, `generation_eval.json`, `gguf_export/`, `eval.log`)
  - `shuffle_verification.json`, `auto_sizing_analysis.json`, `experiment_comparison.json`, `artifact_verification.json`
- Test logs: `/tmp/opencode/forge-controlled-tests-1.log`, `/tmp/opencode/forge-controlled-tests-2.log`, `/tmp/opencode/forge-controlled-tests-3.log`
- Source changes: `TrainingCheckpoint.java`, `CandidateConfig.java`, `LLMDarwinEngine.java`, plus regression tests in `TrainingCheckpointControllerStateTest.java` and `ForgeStreamingLearningRemediationTest.java`.
