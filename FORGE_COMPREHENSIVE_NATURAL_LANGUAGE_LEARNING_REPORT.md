# FORGE — Comprehensive Natural-Language Learning Investigation and Verification Report

- **Report ID:** `FORGE_COMPREHENSIVE_NATURAL_LANGUAGE_LEARNING`
- **Date:** 2026-12-22
- **Repository:** `/home/petr/git/evolution-221126`
- **Experimental workspace:** `/tmp/opencode/forge-comprehensive-nl-20261222`
- **Machine-readable report:** `/home/petr/git/evolution-221126/FORGE_COMPREHENSIVE_NATURAL_LANGUAGE_LEARNING_REPORT.json`
- **Runtime:** OpenJDK 25.0.5.1, Eclipse RCP/Equinox/OSGi/Tycho 5.0.4 (Maven 3.9.12 via `./mvnw`), EMF, SWT, production Forge tokenizer/data/model/trainer/CUDA adapter; NVIDIA GeForce RTX 5070 Ti 16,303 MiB.

## Final Status

| Dimension | Status |
|---|---|
| Implementation (confirmed defects) | **COMPLETE** |
| AUTO sizing redesign | **IMPLEMENTED & VERIFIED** (unit/regression + real-profile probes; small-corpus under-capacity trade-off disclosed) |
| Test verification | **PASS** (101/101 targeted tests across 2 Maven/Tycho runs: 99 + 2; 0 failures/errors/skips; `BUILD SUCCESS`) |
| Objective/data-path verification | **VERIFIED** |
| Architecture/numerical diagnostics | **VERIFIED** |
| Dataset splits/leakage audit | **COMPLETED** |
| Tokenizer evaluation | **COMPLETED** (1664 and 4096 compared on 3 corpora; byte/Unicode round-trip exact) |
| Controlled training | **COMPLETED** (9 bounded CUDA runs; no CUDA→CPU fallback) |
| Checkpoint/resume/export integrity | **VERIFIED** (all per-run diffs 0; GGUF export ok; resume tests exact) |
| CPU/CUDA parity | **VERIFIED** (forward loss abs diff 2.0e-7; parity/scheduler tests PASS) |
| Natural-language generation quality | **FAILED** (production semantic set status FAILED for every run/decoding; 0 verified for Cosmopedia/Evolution; TinyStories partial coherent prose but max 5/13 strict coherent+relevant) |
| Generalization | **FAILED** (held-out exact-reference/topic relevance fails; Evolution NLL does not beat trigram baseline) |
| Production readiness | **NOT_READY / NOT_VERIFIED** |
| Original failed experiment / production model modified | **NO** |
| Experimental models published / registered | **NO** |
| Git operations | **NONE** |
| Silent CUDA→CPU fallback | **NONE** |

**Overall final verdict: `FAILED` / `NOT_VERIFIED`**

> The production Forge pipeline can be made to learn coherent, grammatical, multi-sentence TinyStories continuations with bounded CUDA training (best held-out TinyStories test NLL 3.1008/token, 1.1272/char, top-1 0.3824; normal-decoding strict coherent+relevant 5/13 and production SemanticQualityEvaluator 3/13 verified on ts16k; coherent story prose observed). However it still fails essential language-quality acceptance: production SemanticQualityEvaluator set status is FAILED for every run and every decoding; 0 verified cases for all Cosmopedia and Evolution runs; strict coherent+topic-relevant passes remain low (max 5/13); repetition/topic drift occur; Evolution held-out NLL does not beat a trigram baseline. Per instruction, essential language-quality failure keeps the overall status FAILED/NOT_VERIFIED.

---
## 1. Executive Summary

This investigation verified the complete Forge natural-language learning path (`StreamingTrainingData` → production tokenizer → `GpuTrainingAdapter`/`GpuTrainingEngine` CUDA streaming trainer → checkpoints → `.evo`/GGUF export → `ReferenceEvoInferenceEngine` → `SemanticQualityEvaluator`) and ran controlled CUDA experiments across three datasets: TinyStories (simple narrative control), a Cosmopedia educational-prose subset (diverse natural language), and the Evolution/OASST1 conversation dataset (root-disjoint complete branches).

Key measured outcomes:
- **The objective/training path is sound after the EOS-mask fix.** Next-token shifting, causal masking, cross-entropy, backward gradients, finite-difference gradients, GPU/CPU loss parity, parameter formulas and weight initialization were independently verified. A real fixed issue was found and corrected: `StreamingTrainingData` was supervising a terminal `EOS → EOS` self-target on TEXT/CONVERSATION documents; it is now loss-masked consistently with INSTRUCTION documents.
- **Coherent language learning is achievable when data and budget are favorable.** On TinyStories with 16k stories, one epoch (5.20M token positions), production RoPE/RMSNorm/SwiGLU + CUDA streaming/shuffle, the d128-l4 model (2.10M params, v4096) reached best validation NLL `3.1711`, independent CPU validation NLL `3.2621`, held-out test NLL/token `3.1008`, NLL/char `1.1272`, top-1 `0.3824`, top-5 `0.6347`, beating interpolated unigram/bigram/trigram baselines (`6.451 / 4.265 / 3.547`). Normal-decoding outputs are grammatical, multi-sentence story continuations with low repetition (e.g., case 4 production semantic `VERIFIED`, strict coherent+relevant 5/13 across normal decoding; up to 5/13 for low_temp/normal).
- **The best TinyStories result still does not meet acceptance.** Production `SemanticQualityEvaluator` set status is `FAILED` for all runs/decodings (max 3/13 verified on ts16k normal; other TinyStories runs 0–3/13); strict coherent+relevant max is 5/13; outputs drift from exact references, repeat sentence templates at greedy/low temperature, and occasionally reproduce source mojibake (`â€™`/`âœ`).
- **Diverse hard corpora still fail generation quality.** Cosmopedia (v4096 val `4.4155`, test NLL/char `2.2312`) and Evolution/OASST1 (v4096 val `5.0073`, test NLL/char `2.6822`) produced malformed formulas/word salad; 0/13 production semantic verified cases in all decodings for both corpora. Evolution v4096 test NLL `4.9715` is worse than its trigram baseline `4.9498`, showing it did not even beat a 3-gram count model on held-out content at this bounded budget.
- **AUTO sizing was redesigned** (v4) to use measured unique effective tokens, content diversity, tokenizer fragmentation, workload/window overlap, memory admission and a wider 42-architecture candidate grid, replacing capacity-first over-sizing. Synthetic/regression tests and real-profile probes pass; on bounded TinyStories it selected a smaller balanced d128-l1 model which underperformed d128-l4 (val `3.8108` vs `3.4329`), disclosed as a calibration limitation.
- **All artifact integrity checks passed:** checkpoint/vocab/model parity `maxAbsDiff=0`, `.evo` reload parity 0, GGUF export ok for all 9 runs, resume tests exact (weights/moments 0 diff).

## 2. Scope, Constraints and Evidence Policy

- Production model, original failed experiment, original datasets and published artifacts were treated as read-only and were not registered or overwritten.
- No Git command was executed (no status/add/commit/push/reset/checkout/clean).
- Controlled training ran in an isolated workspace with bounded budgets and preserved every run directory, checkpoint, evaluation output and fingerprint.
- All controlled runs used the production classes in the repository; external parallel training architectures were not introduced.
- CUDA was used for every controlled training run; no silent CPU fallback occurred. CPU was used only for independent diagnostics/evaluation and the targeted test suite.

## 3. Source/Awareness Findings and Code Changes

### 3.1 Files modified in this comprehensive task

| File | Change | Rationale |
|---|---|---|
| `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/impl/StreamingTrainingData.java` | Unified loss mask `lossMask[j] = globalPos >= firstLossPosition && globalPos < tokens.length - 1` | Removes bogus terminal EOS→EOS self-target for TEXT/CONVERSATION documents; preserves instruction prompt masking and supervision of the real final token predicting EOS. |
| `eu.kalafatic.evolution.forge.controller/.../service/sizing/DatasetProfile.java` | Added `contentDiversity` and `tokenFragmentation` measured fields + JSON serialization; backward-compatible constructors | Supplies measured diversity/fragmentation to AUTO sizing instead of coarse proxies. |
| `.../service/sizing/DatasetProfiler.java` | Computes content diversity (unique/total sequences or unique/total sampled words) and fragmentation (rawTokens/totalCharacters) | Makes sizing inputs measured and deterministic. |
| `.../service/sizing/AutoSizingService.java` | Rewritten to `auto-sizing-v4`: balanced target tokens/parameter, measured diversity/fragmentation, wider grid, width-diversified top-6, window-overlap workload, explicit fallback | Fixes capacity-first over-sizing and no-candidate small-corpus behavior; exposes rationale provenance. |
| `eu.kalafatic.evolution.controller.tests/.../StreamingTrainingDataTest.java` | Added `testTextDocumentFinalEosSelfTargetIsMasked` | Regression coverage for masked terminal EOS self-target and real final token→EOS supervision. |
| `.../AutoSizingServiceTest.java` | Added `testMeasuredDiversityAndFragmentationDriveBalancedSizing` | Regression coverage for diversity/fragmentation sensitivity. |
| `.../AutoSizingAndEpochProvenanceRegressionTest.java` | Replaced capacity-first assertions with balanced data-fit, non-oversized selection and exploration assertions; added rationale-driver assertions | Codifies corrected sizing behavior. |
| `.../ForgeProductionFailureRemediationTest.java` | Scenario 10 now expects a balanced model (< incident 143.9M) with canonical parameter formula and measurable rationale instead of preserving the over-sized incident architecture | Reflects confirmed AUTO defect remediation. |
| `.../SyntheticLearningAndGenerationAuditTest.java` | Position expectation corrected to `docTokensWithEos - 1` supervised positions | Matches fixed terminal EOS masking. |

Prior working-tree remediations retained (not introduced in this task): `TrainingCheckpoint.saveAtomic(Path)` best-weight length fix, `CandidateConfig.clipFactor` metadata `4.0→1.0`, `LLMDarwinEngine.configureCpuRefinementTraining(...)` CPU/GPU AUTO parity, `StreamingShuffle` bounded deterministic streaming shuffle and best-checkpoint restoration. No prior modification was reverted.

## 4. Objective / Data-Path Verification

The independent diagnostics used production `StreamingTrainingData`, `SimpleBPETokenizer`, `EvoLlmModel`, `GpuTrainingAdapter`, `GpuTrainingEngine` and a manual CE/dLogits implementation:

| Check | Result |
|---|---|
| Streaming window count / expected | `26 / 26` |
| Shift/window alignment incl. fixed mask | `True` |
| Causal mask: future token change → earlier logits max diff | `0` (synthetic); `0` (real-shape model) |
| Causal mask: past token change → later logits max diff | `0.9259570837020874` (nonzero, expected) |
| Manual CE loss vs model forward (tiny deterministic example) | `1.663218905854013` |
| Finite-difference gradient check (tiny) | 36 weights, max rel `0.021868577179606656` |
| Finite-difference gradient check (real model/sample) | 78 weights, median rel `0.003099`, max abs `1.199217521019591e-05` |
| GPU forwardLoss vs CPU loss (same flattened weights) | diff `1.9998465550230549e-07` |
| Parameter count actual vs canonical formula | `2098304 / 2098304` match=`True` |
| Tokenizer real-vocab round-trip (Unicode/emoji/spacing) | all exact, 0 UNK; 256 byte tokens |

Additional numerical/architecture findings: embedding init RMS `0.08832` matches `1/sqrt(128)=0.08839`; untied lmHead RMS `0.02174` matches Xavier `0.02175`; 9 RMSNorm tensors init to `1.0`; `0` duplicate non-norm initial parameter prefixes; single-sample embedding gradient is sparse (94/4096 rows touched), which is expected and not a zero-gradient defect. Real sample loss at random init was `8.3793` over `163` supervised positions with every layer group receiving nonzero gradients and no NaN/Inf.

## 5. Dataset Analysis, Splits and Leakage

### 5.1 TinyStories (simple narrative control)

- Source: `/home/petr/workspace/forge-input/TinyStories/roneneldan_TinyStories.evodata`. The archive has 31675 rows: `{'TEXT': 6201, 'INSTRUCTION': 25474}`. **Important schema finding:** 25,474 INSTRUCTION rows pair two independently complete but semantically unrelated stories (instruction/response word Jaccard mean `0.181`). Each field was extracted as its own complete story document while both fields of a row shared one root/partition identity, preventing cross-story response targets.
- Extraction/dedup: `57149` stories extracted; `319` exact/normalized duplicates removed; `56830` unique; near-duplicates removed `0` (SimHash). Split rule: `sha256(seed|sourceRowHash)[:8] mod 10: 0-7 train,8 val,9 test; both extracted fields of a row share rowKey/partition`.
- Full deterministic split:

| Partition | Stories | Rows/roots | Chars | Words |
|---|---:|---:|---:|---:|
| train | 45248 | 25152 | 40384504 | 7880606 |
| val | 5798 | 3216 | 5119601 | 999287 |
| test | 5784 | 3211 | 5179955 | 1011254 |

- Leakage audit: root overlap `{'trainVal': 0, 'trainTest': 0, 'valTest': 0}`, exact normalized text overlap `{'trainVal': 0, 'trainTest': 0, 'valTest': 0}`; eval prompts found in train/val = `0 / 0`; eval suite 13 cases, `13` unique test roots, all clean/no mojibake `True`.
- Source encoding limitation: `{'train': 2693, 'val': 372, 'test': 339}` docs contain mojibake (`â€™/âœ`); 32,240 of 529,930 upstream parquet rows contain the same substrings. The corruption is in the upstream source, not the EVO codec; real tokenizer round-trips are exact.
- Bounded subsets: `ts4k` = 4,000 train / 500 val docs (3,586,650 / 440,682 chars); `ts16k` = 16,000 train / 1,000 val docs (14,311,821 / 886,106 chars); `ts4k ⊂ ts16k`; both selected by deterministic SHA-256 rank from full train/val partitions.

### 5.2 Cosmopedia (diverse educational/natural-language corpus)

- Source archive: `/home/petr/workspace/datasets/20261221_211847.evodata` (metadata sourcePath points to `/home/petr/workspace/forge-input/cosmopedia/0001.parquet`). No explicit license field is stored in the prepared archive or input directory; provenance is recorded from sourcePath/metadata. Not republished.
- Full corpus scan: `{'read': 108276, 'unique': 82490, 'source_code_filtered': 25649, 'low_alpha_filtered': 137}`; content classes `{'TECHNICAL_DOCUMENTATION': 81829, 'SOURCE_CODE': 25649, 'NATURAL_LANGUAGE_PROSE': 588, 'UNKNOWN': 104, 'CONFIGURATION': 83, 'CONVERSATION': 15, 'STRUCTURED_TABLE': 8}`. SOURCE_CODE-classified docs and low-alpha docs were excluded before deterministic hash split (0–7 train / 8 val / 9 test).
- Parent selected split: `{'train': {'docs': 2500, 'chars': 6600232, 'words': 1067610, 'meanChars': 2640.1}, 'val': {'docs': 300, 'chars': 813506, 'words': 130260, 'meanChars': 2711.7}, 'test': {'docs': 400, 'chars': 1051418, 'words': 169565, 'meanChars': 2628.5}}`; exact/normalized cross-split overlap: `{'exactNormalizedTrainValOverlap': 0, 'exactNormalizedTrainTestOverlap': 0, 'exactNormalizedValTestOverlap': 0, 'evalPromptsFoundInTrain': 0, 'evalPromptsFoundInVal': 0}`; near-duplicates removed across partitions: `[]`.
- Experiment subset: `first 1200/200/300 records of the already deterministic hash-ranked parent split (no score/content based selection)` -> `{'train': {'docs': 1200, 'chars': 3132494, 'words': 507961, 'meanChars': 2610.4}, 'val': {'docs': 200, 'chars': 522916, 'words': 83957, 'meanChars': 2614.6}, 'test': {'docs': 300, 'chars': 786733, 'words': 126905, 'meanChars': 2622.4}}`; leakage `{'exactNormalizedTrainValOverlap': 0, 'exactNormalizedTrainTestOverlap': 0}`.
- Eval suite: 13 held-out continuation cases from held-out test roots, prompt leakage train/val `0 / 0`; SHA-256 `8192b1c32168360d530e0b614f38c5d08cc0ee13d23d5f41f936018e3cb19936`.

### 5.3 Evolution conversation dataset (OASST1 root-disjoint complete branches)

- Source archive: `/home/petr/workspace/datasets/prepared_1600004e25e08a12_prep_phase-4.7_qual_evodata-quality-policy-8_clean_conservative-clean-1.evodata`. Full corpus `{'read': 19793, 'records': 19793, 'roots': 3676}`; cleaning exclusions `{'incomplete_user_end': 5945, 'prefix_overlap_ge_0.5': 3547, 'starts_non_user': 4}`, clean roots `3527`.
- Split rule: `root = conversationId prefix before ":"; sha256(seed|root)[:8] mod 10 -> 0-7 train,8 val,9 test; complete user->...->assistant branches only; per-root deterministic branch dedup retaining longest first, dropping branches with 4000-char prefix overlap >= 0.5 against kept branches; bounded root selection by sha256(selectionSeed|root) rank within train/val; all clean test roots retained`. Selected parent split: train/val/test roots `{'train': 1000, 'val': 150, 'test': 296}`; partition stats `{'train': {'records': 2910, 'roots': 1000, 'chars': 4985126, 'words': 814257, 'meanChars': 1713.1, 'medianChars': 1415.5}, 'val': {'records': 451, 'roots': 150, 'chars': 790856, 'words': 128612, 'meanChars': 1753.6, 'medianChars': 1547}, 'test': {'records': 856, 'roots': 296, 'chars': 1512318, 'words': 245372, 'meanChars': 1766.7, 'medianChars': 1491.0}}`.
- Leakage: `{'trainValRootOverlap': 0, 'trainTestRootOverlap': 0, 'valTestRootOverlap': 0, 'exactNormalizedTrainValTextOverlap': 0, 'exactNormalizedTrainTestTextOverlap': 0, 'exactNormalizedValTestTextOverlap': 0, 'testFirstPromptsAlsoInTrain': 3, 'evalPromptsFoundInTrain': 0, 'evalPromptsFoundInVal': 0}`. The 3 coincident test first prompts are generic short phrases in the full test corpus; eval suite prompts found in train/val = `0 / 0`.
- Experiment subset: `500 train roots, 100 val roots, 200 test roots selected by sha256(20261231|root) rank from the parent root-disjoint split; records for each selected root retained in parent order`; stats `{'train': {'docs': 1418, 'chars': 2399969, 'words': 391584, 'meanChars': 1692.5, 'roots': 500}, 'val': {'docs': 318, 'chars': 524392, 'words': 85960, 'meanChars': 1649.0, 'roots': 100}, 'test': {'docs': 591, 'chars': 1024188, 'words': 166363, 'meanChars': 1733.0, 'roots': 200}}`; root overlap `{'trainValRootOverlap': 0, 'trainTestRootOverlap': 0, 'valTestRootOverlap': 0}`.
- Eval suite: 13 held-out cases (12 QA + 1 multi-turn continuation), bounded prompt word max `53`; prompt leakage `0 / 0`.

### 5.4 Corpus linguistics summary (experiment splits)

| Corpus / split | Docs | Mean words/doc | Function-word rate | Distinct word types | Entropy (nats) | Non-alpha heavy |
|---|---:|---:|---:|---:|---:|---:|
| tinystories / train | 45248 | 174.6 | 0.496 | 30069 | 6.073 | 0.0% |
| tinystories / val | 5798 | 172.7 | 0.496 | 9765 | 6.050 | 0.0% |
| tinystories / test | 5784 | 175.2 | 0.496 | 10098 | 6.057 | 0.0% |
| cosmopedia / train | 1200 | 430.9 | 0.364 | 14048 | 6.982 | 1.2% |
| cosmopedia / val | 200 | 430.2 | 0.363 | 6428 | 6.873 | 2.5% |
| cosmopedia / test | 300 | 433.6 | 0.357 | 7691 | 6.898 | 3.3% |
| evolution / train | 1418 | 277.7 | 0.418 | 19137 | 7.167 | 0.4% |
| evolution / val | 318 | 270.7 | 0.429 | 8097 | 6.873 | 0.6% |
| evolution / test | 591 | 282.7 | 0.416 | 11623 | 7.055 | 0.2% |

Evolution conversation structure (subset train): assistant char share `86.7%`, user `13.3%`, mean turns/record `3.45`; topics dominated by other + coding/software, creative writing, history/society. This is still much smaller than the production archive and was intentionally bounded.

## 6. Tokenizer Evaluation

| Corpus | Vocab | Train scope | tok/word (train) | tok/char (train) | >2-token words (train) | Vocab used (train) | UNK | Byte-token rate | Train ms |
|---|---:|---|---:|---:|---:|---:|---:|---:|---:|
| TinyStories (full train partition sample) | v1664 | train partition only, 45,248 stories, 1M sampled chars; metrics on first 10k train docs + all val docs | 1.523 | 0.297 | 14.43% | 83.8% | 0 | 0.007% | 10335 |
| TinyStories (full train partition sample) | v4096 | train partition only, 45,248 stories, 1M sampled chars; metrics on first 10k train docs + all val docs | 1.294 | 0.252 | 7.25% | 87.6% | 0 | 0.008% | 23364 |
| Cosmopedia experiment subset | v1664 | subset train only, 1,200 docs, 1M sampled chars | 2.125 | 0.345 | 29.42% | 86.5% | 0 | 0.030% | 21573 |
| Cosmopedia experiment subset | v4096 | subset train only, 1,200 docs, 1M sampled chars | 1.651 | 0.268 | 15.98% | 89.0% | 0 | 0.039% | 53380 |
| Evolution experiment subset | v1664 | subset train only, 1,418 docs, 1M sampled chars | 2.215 | 0.361 | 31.06% | 86.7% | 0 | 0.041% | 21391 |
| Evolution experiment subset | v4096 | subset train only, 1,418 docs, 1M sampled chars | 1.792 | 0.292 | 18.45% | 90.8% | 0 | 0.051% | 53679 |

Validation metrics follow the same ordering (tokens/word and >2-token words lower with v4096; e.g. TinyStories val 1.518→1.288, 14.42%→7.18%; Cosmopedia val 2.167→1.697, 29.88%→16.78%; Evolution val 2.164→1.761, 32.03%→19.55%). Both 1664 and 4096 tokenizers trained on train-only text, have zero UNK, retain 256 byte tokens, and passed real-vocabulary Unicode/emoji round-trip probes exactly.

### Window workloads at seqLen=256 (production StreamingTrainingData)

| Experiment | Tokenizer | Train windows | Train window tokens/epoch | Val windows |
|---|---:|---:|---:|---:|
| tinystories_ts4k | v1664 | 10228 | 1624968 | 1267 |
| tinystories_ts4k | v4096 | 9175 | 1306339 | 1129 |
| tinystories_ts16k | v1664 | 40790 | 6471059 | 2543 |
| tinystories_ts16k | v4096 | 36587 | 5198544 | 2265 |
| cosmopedia_subset | v1664 | 9013 | 2007628 | 1517 |
| cosmopedia_subset | v4096 | 7144 | 1526112 | 1214 |
| evolution_subset | v1664 | 7479 | 1561447 | 1616 |
| evolution_subset | v4096 | 6178 | 1232440 | 1342 |

v4096 reduces fragmentation/compression strongly but did not by itself fix generation quality: TinyStories test NLL/char favors v4096 (`1.234` vs v1664 `1.282` for ts4k), while per-token NLL/top-1 favors v1664; generation strict semantic still failed for both.

## 7. AUTO Sizing Redesign (auto-sizing-v4)

### 7.1 Confirmed defect

Old v3 used MIN_TOKENS_PER_PARAM=0.5 and capacity-first ranking (lowest tokens/parameter = largest feasible architecture), picking up to 144M parameters for 80M tokens (incident), 12.6M for 9M tokens and returning no candidates for 427–481k tokens with vocab 4096; it ignored measured content diversity/fragmentation and used a narrow 4x4 grid.

### 7.2 New algorithm

- **Inputs:** effectiveTokens (content-deduped), rawTokens, totalDocuments, totalCharacters, tokenEntropy, uniqueTokens, contentDiversity (unique sequences/total sequences), tokenFragmentation (rawTokens/totalCharacters), hardware VRAM/RAM, throughput/time budget
- **Balanced target:** `targetTokensPerParam = 4.0 * (2.0 - contentDiversity) * clamp(tokenFragmentation/0.25, 0.75, 1.5); targetParams = effectiveTokens / targetTokensPerParam; candidates ranked by |ln(paramCount/targetParams)| (balanced data-fit, not capacity-first)`
- **Feasibility/memory:** effectiveTokens/params must remain in [0.5, 500]; shared TrainingMemoryEstimator + safety margin, sequence-length reduction, JVM heap working set, and time-budget check using window-overlap-adjusted workload
- **Candidate exploration:** primary grid dModels={128,256,384,512,768,1024} × blocks={1,2,3,4,6,8,12} (42 architectures); small-vocab actual tokenizer grid {16,32,64,128,256,512}×{1,2,4,6}; bounded fallback {64,32,16} only when primary has no feasible candidate; top-6 selected with width diversification
- **Provenance:** rationale records effectiveTokens, params, tokens/param, batch/acc, VRAM breakdown, targetParams, targetTokensPerParam, diversity, fragmentation, windowOverlap and capacityScore

### 7.3 Before/after probes

Old v3 full-profile probes (capacity-first):


New v4 sequence-profile probes (balanced data-fit):

- `cosmopedia_v4096`: effective=1523334, diversity=0.998, fragmentation=0.487 -> **d128-l1 params 1311104** (tokens/param 1.16, candidate count 5); rationale targetParams shown.
- `cosmopedia_v1664`: effective=2003618, diversity=0.998, fragmentation=0.641 -> **d128-l1 params 688512** (tokens/param 2.91, candidate count 6); rationale targetParams shown.
- `evolution_v4096`: effective=1210097, diversity=0.982, fragmentation=0.514 -> **d128-l1 params 1311104** (tokens/param 0.92, candidate count 4); rationale targetParams shown.
- `ts4k_v4096`: effective=1305484, diversity=0.999, fragmentation=0.364 -> **d128-l1 params 1311104** (tokens/param 1.00, candidate count 4); rationale targetParams shown.
- `evolution_v1664`: effective=1522823, diversity=0.975, fragmentation=0.651 -> **d128-l1 params 688512** (tokens/param 2.21, candidate count 6); rationale targetParams shown.
- `ts4k_v1664`: effective=1621631, diversity=0.998, fragmentation=0.453 -> **d128-l1 params 688512** (tokens/param 2.36, candidate count 6); rationale targetParams shown.

New v4 profileCorpus probes (the production preliminary path):

- `ts4k_v4096`: effective=907954, diversity=0.059, fragmentation=0.253 -> **v4096-d128-l1 params 1311104**
- `cosmo_v4096`: effective=839862, diversity=0.133, fragmentation=0.268 -> **v4096-d128-l1 params 1311104**
- `evo_v1664`: effective=868711, diversity=0.143, fragmentation=0.362 -> **v1664-d128-l1 params 688512**
- `cosmo_v1664`: effective=1080618, diversity=0.133, fragmentation=0.345 -> **v1664-d128-l1 params 688512**
- `ts4k_v1664`: effective=1068081, diversity=0.059, fragmentation=0.298 -> **v1664-d128-l1 params 688512**
- `evo_v4096`: effective=703022, diversity=0.143, fragmentation=0.293 -> **v4096-d128-l1 params 1311104**

Regression outcomes: `AutoSizingServiceTest` 7/7, `AutoSizingAndEpochProvenanceRegressionTest` 5/5, `AutoSizingProductionIntegrationTest` 3/3, `AutoSizingSmallCorpusFixedVocabRegressionTest` 1/1, `ForgeProductionFailureRemediationTest` 10/10, `DatasetProfilerTest` 3/3 PASS. The incident 80M-token idle-GPU case now selects 21,631,488 params (d512-l4) instead of the 143,934,464 over-sized incident model; the 61.5M synthetic regression profile selects 5,572,352 params (d256-l3) with dModel≥256 and does not select the largest explored architecture.

**Controlled small-corpus trade-off:** AUTO v4 selected d128-l1 (1,311,104 params) for TinyStories ts4k (both sequence and profileCorpus probes). In the controlled run ts4k_auto_d128l1_v4096_e2, best val=3.8108, test NLL=3.7952, coherentRelevant normal=2/13 versus d128-l4 post-fix val=3.4329, test NLL=3.3945, coherentRelevant=3/13. Balanced sizing avoided over-parameterization but was under-capacity for this small narrative corpus; calibration of the target on small corpora remains a disclosed limitation.

## 8. Controlled Experiment Matrix and Training Dynamics

All runs: production `StreamingTrainingData` + `GpuTrainingAdapter`/`GpuTrainingEngine` CUDA streaming path; `shuffle=true`; RoPE/RMSNorm/SwiGLU; microBatch=4, accumulation=2, effective batch=8, seqLen=256, lr=1e-3, seed=42, fixed grad clip 1.0, AdamW weight decay 0.01 (norms excluded). No CUDA→CPU fallback.

| Run | Corpus / note | Params | Vocab | Epochs | Processed tokens | Steps | Best val | CPU val | Val top-1 | Duration s | Test NLL/tok | Test NLL/char | Test NLL/word | Test top-1 | Distinct/emitted | chk/export diff |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---|
| `ts4k_d128l4_e2` | tinystories — existing baseline run (full ts4k, tokenizer fitted on train partition); pre-terminal-EOS-mask-fix diagnostic baseline (authoritative matched post-fix run is ts4k_d128l4_v4096_e2_postfix) | 2098304 | 4096 | 2 | 2612678 | 2294 | 3.4219 | 3.4516 | 0.3455 | 271 | 3.3555 | 1.2198 | 6.1701 | 0.3566 | 9169/18350 | 0/0 |
| `ts4k_d128l4_v4096_e2_postfix` | tinystories — baseline rerun after EOS-mask fix (matched ts4k full epoch x2) | 2098304 | 4096 | 2 | 2612678 | 2308 | 3.4329 | 3.4639 | 0.3471 | 274 | 3.3945 | 1.2340 | 6.2419 | 0.3494 | 9171/18459 | 0/0 |
| `ts4k_d128l4_v1664_e2` | tinystories — tokenizer-matched comparison | 1475712 | 1664 | 2 | 3249936 | 2570 | 2.9048 | 2.9051 | 0.3829 | 338 | 2.8697 | 1.2817 | 6.4835 | 0.3921 | 10209/20555 | 0/0 |
| `ts4k_auto_d128l1_v4096_e2` | tinystories — AUTO v4 selected on measured profile | 1311104 | 4096 | 2 | 2612678 | 2308 | 3.8108 | 3.8332 | 0.2964 | 96 | 3.7952 | 1.3796 | 6.9786 | 0.2991 | 9171/18459 | 0/0 |
| `ts16k_d128l4_v4096_e1` | tinystories — larger-data 16k documents, one full epoch | 2098304 | 4096 | 1 | 5198544 | 4603 | 3.1711 | 3.2621 | 0.3626 | 533 | 3.1008 | 1.1272 | 5.7018 | 0.3824 | 36518/36818 | 0/0 |
| `cosmo_d128l4_v4096_e2` | cosmopedia — diverse educational text subset | 2098304 | 4096 | 2 | 3052224 | 1790 | 4.4155 | 4.4179 | 0.2417 | 373 | 4.4252 | 2.2312 | 14.0951 | 0.2451 | 7133/14311 | 0/0 |
| `cosmo_d128l4_v1664_e2` | cosmopedia — tokenizer-matched comparison | 1475712 | 1664 | 2 | 3052224 | 1718 | 3.5634 | 3.5352 | 0.3136 | 365 | 3.5501 | 2.3410 | 14.7887 | 0.3139 | 6967/13739 | 0/0 |
| `evo_d128l4_v4096_e2` | evolution — OASST1 conversation root-disjoint subset | 2098304 | 4096 | 2 | 2464880 | 1548 | 5.0073 | 5.0075 | 0.1824 | 301 | 4.9715 | 2.6822 | 16.3014 | 0.1933 | 6070/12383 | 0/0 |
| `evo_d128l4_v1664_e2` | evolution — tokenizer-matched comparison | 1475712 | 1664 | 2 | 2464880 | 1480 | 4.1822 | 4.1891 | 0.2215 | 296 | 4.1975 | 2.7979 | 17.0046 | 0.2259 | 5896/11831 | 0/0 |

Epoch-level loss/val curves and gradient clipping:

- `ts4k_d128l4_e2`: ep1: train 4.5052, val 3.7466, dur 135s; ep2: train 3.4181, val 3.4219, dur 134s; lastGradNorm=1.739, clip=1, clippedSteps=1127
- `ts4k_d128l4_v4096_e2_postfix`: ep1: train 4.5264, val 3.7580, dur 137s; ep2: train 3.4253, val 3.4329, dur 136s; lastGradNorm=1.474, clip=1, clippedSteps=1173
- `ts4k_d128l4_v1664_e2`: ep1: train 3.9295, val 3.2355, dur 169s; ep2: train 2.8962, val 2.9048, dur 168s; lastGradNorm=1.187, clip=1, clippedSteps=1595
- `ts4k_auto_d128l1_v4096_e2`: ep1: train 4.7040, val 4.0482, dur 48s; ep2: train 3.7962, val 3.8108, dur 47s; lastGradNorm=1.428, clip=1, clippedSteps=1109
- `ts16k_d128l4_v4096_e1`: ep1: train 3.5678, val 3.1711, dur 532s; lastGradNorm=2.411, clip=1, clippedSteps=3419
- `cosmo_d128l4_v4096_e2`: ep1: train 5.5956, val 4.8117, dur 186s; ep2: train 4.2658, val 4.4155, dur 185s; lastGradNorm=1.605, clip=1, clippedSteps=685
- `cosmo_d128l4_v1664_e2`: ep1: train 4.6955, val 3.8960, dur 182s; ep2: train 3.4079, val 3.5634, dur 181s; lastGradNorm=1.663, clip=1, clippedSteps=1061
- `evo_d128l4_v4096_e2`: ep1: train 5.7653, val 5.3953, dur 150s; ep2: train 4.7108, val 5.0073, dur 149s; lastGradNorm=1.174, clip=1, clippedSteps=416
- `evo_d128l4_v1664_e2`: ep1: train 4.9713, val 4.5540, dur 148s; ep2: train 3.8682, val 4.1822, dur 147s; lastGradNorm=2.324, clip=1, clippedSteps=817

Accuracy of learning vs n-gram baselines on held-out test (same training subset / same first 80 test docs; baseline is add-alpha/interpolated count model):

| Run | Model test NLL/token | Unigram | Bigram (interp) | Trigram (interp) | Beats trigram? |
|---|---:|---:|---:|---:|---|
| `ts4k_d128l4_e2` | 3.3555 | 6.4561 | 4.3491 | 3.7839 | **YES** |
| `ts4k_d128l4_v4096_e2_postfix` | 3.3945 | 6.4561 | 4.3491 | 3.7839 | **YES** |
| `ts4k_d128l4_v1664_e2` | 2.8697 | 6.1332 | 4.0822 | 3.3407 | **YES** |
| `ts4k_auto_d128l1_v4096_e2` | 3.7952 | 6.4561 | 4.3491 | 3.7839 | **NO** |
| `ts16k_d128l4_v4096_e1` | 3.1008 | 6.4511 | 4.2654 | 3.5471 | **YES** |
| `cosmo_d128l4_v4096_e2` | 4.4252 | 7.1067 | 5.1163 | 4.6433 | **YES** |
| `cosmo_d128l4_v1664_e2` | 3.5501 | 6.4386 | 4.5515 | 3.7748 | **YES** |
| `evo_d128l4_v4096_e2` | 4.9715 | 6.8863 | 5.2906 | 4.9498 | **NO** |
| `evo_d128l4_v1664_e2` | 4.1975 | 6.2863 | 4.7305 | 4.1667 | **NO** |

Interpretation: TinyStories models clearly learn contextual structure above trigram baselines (and ts16k improves over ts4k). Cosmopedia models only marginally beat trigram; Evolution models do not beat trigram on held-out test, consistent with their low top-1 and malformed generation. The AUTO-selected smaller TinyStories model (`d128-l1`) does not beat trigram on held-out test (`3.7952` vs `3.7839`), illustrating under-capacity at this budget.

## 9. Independent Generation-Quality Evaluation

13 fixed held-out cases per corpus × 3 decoding modes = 39 generations/model; no repetition penalty, frequency penalty, presence penalty or token suppression (repeatPenalty=1.0, frequencyPenalty=0, presencePenalty=0; topK only standard sampling filters: greedy temp=0 topK=0 topP=1; low_temp temp=0.2 topK=40 topP=0.9; normal temp=0.8 topK=50 topP=0.95; seed=42). Production ReferenceEvoInferenceEngine + SemanticQualityEvaluator; strict coherent+topic-relevant diagnostic; expected vs distractor keyword hits; prompt/reference overlap; entity retention; held-out test NLL/char/word/top1/top5.

Categories/dimensions covered: 1 Natural sentence continuation; 2 Paragraph continuation; 3 Topic preservation via expected reference keywords; 4 Contextual relevance via prompt/reference overlap; 5 Grammar and sentence structure (function-word rate, valid-word ratio); 6 Coherent multi-sentence generation; 7 Similar-topic discrimination via expected vs distractor keywords; 8 Relationship/fact/entity consistency (proper entity retention and expected keywords); 9 Generalization to unseen held-out test roots/content; 10 Repetition/degeneration resistance (trigram/4-gram repeat); Text length and decoding robustness across greedy/low-temp/normal.

### 9.1 Aggregate results by run and decoding

| Run | Decoding | Semantic verified/failed/notv | Strict coherent+relevant | Words mean | FW rate | Trigram repeat | Max 4-gram | Valid word ratio | Expected KW hit | Distractor KW hit | Prompt overlap | Entity retention |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `ts4k_d128l4_e2` | greedy | 2/11/0 (set FAILED) | 3/13 | 66.1 | 0.583 | 0.249 | 0.055 | 1 | 0.096 | 0 | 0.305 | 0.209 |
| `ts4k_d128l4_e2` | low_temp | 2/11/0 (set FAILED) | 3/13 | 70.1 | 0.593 | 0.258 | 0.049 | 1 | 0.096 | 0 | 0.307 | 0.199 |
| `ts4k_d128l4_e2` | normal | 2/11/0 (set FAILED) | 3/13 | 67.2 | 0.549 | 0.015 | 0.039 | 1 | 0.135 | 0 | 0.327 | 0.243 |
| `ts4k_d128l4_v4096_e2_postfix` | greedy | 3/10/0 (set FAILED) | 3/13 | 68 | 0.588 | 0.297 | 0.051 | 1 | 0.051 | 0 | 0.318 | 0.178 |
| `ts4k_d128l4_v4096_e2_postfix` | low_temp | 3/10/0 (set FAILED) | 3/13 | 71.1 | 0.585 | 0.184 | 0.040 | 1 | 0.077 | 0 | 0.313 | 0.194 |
| `ts4k_d128l4_v4096_e2_postfix` | normal | 0/13/0 (set FAILED) | 3/13 | 60 | 0.554 | 0.022 | 0.024 | 1 | 0.115 | 0 | 0.314 | 0.211 |
| `ts4k_d128l4_v1664_e2` | greedy | 0/13/0 (set FAILED) | 1/13 | 62.5 | 0.566 | 0.389 | 0.072 | 1 | 0.077 | 0 | 0.359 | 0.167 |
| `ts4k_d128l4_v1664_e2` | low_temp | 0/13/0 (set FAILED) | 1/13 | 60.4 | 0.583 | 0.248 | 0.068 | 1 | 0.103 | 0 | 0.352 | 0.186 |
| `ts4k_d128l4_v1664_e2` | normal | 1/12/0 (set FAILED) | 2/13 | 62.6 | 0.560 | 0.029 | 0.024 | 1 | 0.103 | 0 | 0.314 | 0.209 |
| `ts4k_auto_d128l1_v4096_e2` | greedy | 0/13/0 (set FAILED) | 0/13 | 77.2 | 0.709 | 0.673 | 0.152 | 1 | 0.038 | 0 | 0.426 | 0.119 |
| `ts4k_auto_d128l1_v4096_e2` | low_temp | 0/13/0 (set FAILED) | 0/13 | 60.9 | 0.661 | 0.406 | 0.100 | 1 | 0.045 | 0 | 0.372 | 0.139 |
| `ts4k_auto_d128l1_v4096_e2` | normal | 1/12/0 (set FAILED) | 2/13 | 62.8 | 0.589 | 0.021 | 0.039 | 1 | 0.077 | 0 | 0.356 | 0.205 |
| `ts16k_d128l4_v4096_e1` | greedy | 1/12/0 (set FAILED) | 2/13 | 64.3 | 0.551 | 0.390 | 0.081 | 1 | 0.070 | 0 | 0.330 | 0.157 |
| `ts16k_d128l4_v4096_e1` | low_temp | 1/12/0 (set FAILED) | 4/13 | 66 | 0.576 | 0.217 | 0.067 | 1 | 0.103 | 0 | 0.351 | 0.184 |
| `ts16k_d128l4_v4096_e1` | normal | 3/10/0 (set FAILED) | 5/13 | 68 | 0.575 | 0.016 | 0.033 | 1 | 0.128 | 0 | 0.335 | 0.224 |
| `cosmo_d128l4_v4096_e2` | greedy | 0/13/0 (set FAILED) | 0/13 | 56.6 | 0.407 | 0.380 | 0.089 | 0.769 | 0.051 | 0 | 0.272 | 0.074 |
| `cosmo_d128l4_v4096_e2` | low_temp | 0/13/0 (set FAILED) | 0/13 | 44.7 | 0.388 | 0.229 | 0.080 | 0.769 | 0.051 | 0 | 0.297 | 0.089 |
| `cosmo_d128l4_v4096_e2` | normal | 0/13/0 (set FAILED) | 3/13 | 65.3 | 0.485 | 0.005 | 0.017 | 1 | 0.077 | 0 | 0.238 | 0.159 |
| `cosmo_d128l4_v1664_e2` | greedy | 0/13/0 (set FAILED) | 0/13 | 57.9 | 0.441 | 0.456 | 0.070 | 0.769 | 0.038 | 0 | 0.280 | 0.075 |
| `cosmo_d128l4_v1664_e2` | low_temp | 0/13/0 (set FAILED) | 0/13 | 60.7 | 0.478 | 0.284 | 0.053 | 0.846 | 0.038 | 0 | 0.293 | 0.103 |
| `cosmo_d128l4_v1664_e2` | normal | 0/13/0 (set FAILED) | 0/13 | 52.5 | 0.527 | 0.006 | 0.022 | 1 | 0.051 | 0 | 0.268 | 0.143 |
| `evo_d128l4_v4096_e2` | greedy | 0/13/0 (set FAILED) | 0/13 | 53.8 | 0.616 | 0.491 | 0.118 | 0.971 | 0.006 | 0 | 0.227 | 0.061 |
| `evo_d128l4_v4096_e2` | low_temp | 0/13/0 (set FAILED) | 0/13 | 47.9 | 0.500 | 0.262 | 0.051 | 0.998 | 0.006 | 0 | 0.138 | 0.047 |
| `evo_d128l4_v4096_e2` | normal | 0/13/0 (set FAILED) | 1/13 | 54.2 | 0.595 | 0.004 | 0.060 | 0.985 | 0.038 | 0 | 0.190 | 0.129 |
| `evo_d128l4_v1664_e2` | greedy | 0/13/0 (set FAILED) | 0/13 | 49.2 | 0.655 | 0.532 | 0.137 | 1 | 0.019 | 0 | 0.251 | 0.052 |
| `evo_d128l4_v1664_e2` | low_temp | 0/13/0 (set FAILED) | 0/13 | 40.2 | 0.636 | 0.286 | 0.104 | 1 | 0.026 | 0 | 0.247 | 0.066 |
| `evo_d128l4_v1664_e2` | normal | 0/13/0 (set FAILED) | 0/13 | 49.3 | 0.590 | 0 | 0.024 | 1 | 0.051 | 0 | 0.190 | 0.112 |

Dimension pass fractions (across 13 cases) for selected runs/decoding:

| Run | Decoding | ≥8 words | valid words | grammar band | multi-sentence | non-repetitive trigram | expected-topic ≥20% | beats distractor | reference content ≥10% | reference bigram ≥10% | semantic verified | strict coherent+relevant | entity ≥20% |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `ts4k_d128l4_e2` | greedy | 100.0% | 100.0% | 100.0% | 84.6% | 84.6% | 7.7% | 76.9% | 38.5% | 23.1% | 15.4% | 23.1% | 53.8% |
| `ts4k_d128l4_e2` | low_temp | 100.0% | 100.0% | 100.0% | 92.3% | 69.2% | 7.7% | 69.2% | 46.2% | 23.1% | 15.4% | 23.1% | 53.8% |
| `ts4k_d128l4_e2` | normal | 100.0% | 100.0% | 100.0% | 92.3% | 100.0% | 7.7% | 84.6% | 30.8% | 30.8% | 15.4% | 23.1% | 69.2% |
| `ts4k_d128l4_v4096_e2_postfix` | greedy | 100.0% | 100.0% | 100.0% | 92.3% | 69.2% | 7.7% | 38.5% | 53.8% | 23.1% | 23.1% | 23.1% | 30.8% |
| `ts4k_d128l4_v4096_e2_postfix` | low_temp | 100.0% | 100.0% | 100.0% | 92.3% | 92.3% | 7.7% | 69.2% | 38.5% | 30.8% | 23.1% | 23.1% | 53.8% |
| `ts4k_d128l4_v4096_e2_postfix` | normal | 100.0% | 100.0% | 100.0% | 100.0% | 100.0% | 23.1% | 69.2% | 7.7% | 0.0% | 0.0% | 23.1% | 69.2% |
| `ts4k_d128l4_v1664_e2` | greedy | 100.0% | 100.0% | 100.0% | 92.3% | 46.2% | 7.7% | 69.2% | 30.8% | 0.0% | 0.0% | 7.7% | 30.8% |
| `ts4k_d128l4_v1664_e2` | low_temp | 100.0% | 100.0% | 100.0% | 92.3% | 61.5% | 15.4% | 69.2% | 23.1% | 15.4% | 0.0% | 7.7% | 46.2% |
| `ts4k_d128l4_v1664_e2` | normal | 100.0% | 100.0% | 100.0% | 100.0% | 100.0% | 7.7% | 76.9% | 15.4% | 15.4% | 7.7% | 15.4% | 53.8% |
| `ts4k_auto_d128l1_v4096_e2` | greedy | 100.0% | 100.0% | 69.2% | 69.2% | 0.0% | 0.0% | 38.5% | 23.1% | 0.0% | 0.0% | 0.0% | 7.7% |
| `ts4k_auto_d128l1_v4096_e2` | low_temp | 100.0% | 100.0% | 92.3% | 76.9% | 23.1% | 0.0% | 46.2% | 15.4% | 0.0% | 0.0% | 0.0% | 15.4% |
| `ts4k_auto_d128l1_v4096_e2` | normal | 100.0% | 100.0% | 100.0% | 100.0% | 100.0% | 7.7% | 61.5% | 30.8% | 15.4% | 7.7% | 15.4% | 53.8% |
| `ts16k_d128l4_v4096_e1` | greedy | 100.0% | 100.0% | 100.0% | 84.6% | 46.2% | 7.7% | 61.5% | 23.1% | 7.7% | 7.7% | 15.4% | 15.4% |
| `ts16k_d128l4_v4096_e1` | low_temp | 100.0% | 100.0% | 100.0% | 92.3% | 84.6% | 23.1% | 61.5% | 30.8% | 7.7% | 7.7% | 30.8% | 46.2% |
| `ts16k_d128l4_v4096_e1` | normal | 100.0% | 100.0% | 100.0% | 100.0% | 100.0% | 15.4% | 92.3% | 38.5% | 23.1% | 23.1% | 38.5% | 61.5% |
| `cosmo_d128l4_v4096_e2` | greedy | 76.9% | 76.9% | 76.9% | 46.2% | 46.2% | 0.0% | 46.2% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% |
| `cosmo_d128l4_v4096_e2` | low_temp | 76.9% | 76.9% | 76.9% | 46.2% | 76.9% | 0.0% | 46.2% | 7.7% | 0.0% | 0.0% | 0.0% | 7.7% |
| `cosmo_d128l4_v4096_e2` | normal | 100.0% | 100.0% | 100.0% | 92.3% | 100.0% | 23.1% | 46.2% | 0.0% | 0.0% | 0.0% | 23.1% | 7.7% |
| `cosmo_d128l4_v1664_e2` | greedy | 76.9% | 76.9% | 76.9% | 61.5% | 30.8% | 0.0% | 30.8% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% |
| `cosmo_d128l4_v1664_e2` | low_temp | 84.6% | 84.6% | 84.6% | 76.9% | 69.2% | 0.0% | 38.5% | 7.7% | 0.0% | 0.0% | 0.0% | 7.7% |
| `cosmo_d128l4_v1664_e2` | normal | 100.0% | 100.0% | 100.0% | 92.3% | 100.0% | 0.0% | 46.2% | 0.0% | 0.0% | 0.0% | 0.0% | 23.1% |
| `evo_d128l4_v4096_e2` | greedy | 92.3% | 92.3% | 84.6% | 38.5% | 23.1% | 0.0% | 7.7% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% |
| `evo_d128l4_v4096_e2` | low_temp | 76.9% | 100.0% | 76.9% | 30.8% | 53.8% | 0.0% | 7.7% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% |
| `evo_d128l4_v4096_e2` | normal | 92.3% | 92.3% | 84.6% | 76.9% | 100.0% | 7.7% | 30.8% | 0.0% | 0.0% | 0.0% | 7.7% | 23.1% |
| `evo_d128l4_v1664_e2` | greedy | 100.0% | 100.0% | 92.3% | 76.9% | 23.1% | 0.0% | 23.1% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% |
| `evo_d128l4_v1664_e2` | low_temp | 100.0% | 100.0% | 100.0% | 76.9% | 69.2% | 0.0% | 30.8% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% |
| `evo_d128l4_v1664_e2` | normal | 100.0% | 100.0% | 100.0% | 92.3% | 100.0% | 0.0% | 46.2% | 0.0% | 0.0% | 0.0% | 0.0% | 0.0% |

### 9.2 Corpus summaries

**tinystories** — Coherent grammatical multi-sentence story prose with low normal-sampling repetition was observed, but exact-reference relevance and production semantic set status failed; outputs show semantic drift, entity/name substitutions, template repetition at greedy/low-temp, and occasional mojibake punctuation inherited from source data.

**cosmopedia** — Outputs contain mathematical/technical fragments and some sentence-shaped spans but low validity, topic drift, wrong/missing context continuation, frequent malformed formulas/LaTeX, and 0 production semantic verifications.

**evolution** — Outputs are pseudo-language/word salad with very high NLL/word, low expected-keyword/topic overlap, frequent malformed tokens/inconsistent roles; 0 production semantic verifications in all decodings; held-out NLL does not beat interpolated trigram baseline.

### 9.3 Representative generated outputs

- **ts16k_d128l4_v4096_e1 / normal / tinystories_story_4** (production=VERIFIED, strictCoherentRelevant=True)
  - Prompt: `Once upon a time there was a strong pink tower. It was so tall, it could touch the clouds. Every day the tower would store different things inside it.`
  - Reference: `One day, a little girl named Lisa wanted to see what was inside. She wasn't scared, even though it was big and strong. Lisa called out, "Hello? Can anyone hear me in there?". Suddenly, a tiny voice came from the tower. "`
  - Generated: `It was so big and sparkly. It could do lots of beautiful flowers and different colors.  One day, a little girl was so happy. She said to her friend, the people in the town and she was very happy to see. She had a wonderful surf that she wanted to have a surf of the world.  She was so happy to see it and promised to always find a new toy - if it was`
  - Assessment: Grammatical, multi-sentence, low repetition, but drifts from the exact reference continuation; demonstrates partial coherent language learning on constrained TinyStories data.
- **ts16k_d128l4_v4096_e1 / low_temp / tinystories_story_2** (production=VERIFIED, strictCoherentRelevant=True)
  - Prompt: `Tom liked to play with his frog. His frog was green and flexible. He could bend his frog's legs and make him jump high.`
  - Reference: `Tom's frog was his best friend. He owned his frog and no one else. One day, Tom went to the park with his frog. He saw a big pond with many ducks. He wanted to show his frog the ducks. He put his frog on the grass and ra`
  - Generated: `He was very happy.  Tom was very sad. He wanted to play with the frog and his brother. He wanted to go on his way. He wanted to play with it, but he was too slow. He wanted to go back to his house and play with his friends.  Tom was so sad. He wanted to go back to his house. He wanted to play with the ball and he was scared. He ran to the ball and saw the ball in the street.`
  - Assessment: Coherent sentences and named-entity continuity (Tom), but repetitive sentence frames and semantic non-sequiturs; exact-reference relevance is weak.
- **cosmo_d128l4_v4096_e2 / normal / cosmopedia_doc_1** (production=FAILED, strictCoherentRelevant=False)
  - Prompt: `Let us consider the given scenario where two classical objects, denoted as $car\_a$ and $car\_b$, are traveling towards each other with identical masses, $m$, and velocities, $v\_{car\_a} = v\_{car\_b}$ = 50 $\_{\frac{km}{h}}$.`
  - Reference: `Upon collision, these objects come to a stop relative to each other due to the force exerted during impact. We aim to find out the equivalent speed at which $car\_a$ hits an infinitely massive and frictionless wall, ther`
  - Generated: ` * $T$  **Butative conditional (\over{n}{2}$, the total number of integers is constant, and $N$ and $\alpha$ be the final answer is the product of $m$ and $E\_$ and $\sqrt{1$, where $r$ is indeed equal to the second equation. This implies that $h$ satisfying the first condition (`
  - Assessment: Malformed LaTeX and incoherent technical continuation; Cosmopedia v4096 held-out NLL 4.425/token barely beats trigram 4.643 and fails all semantic cases.
- **evo_d128l4_v4096_e2 / normal / evolution_qa_1** (production=FAILED, strictCoherentRelevant=False)
  - Prompt: `### user: Do you know what Akinator is?  I want to create similar thing, but instead of it guessing who the person is, I want it to generate a web app that have all the constraints in the questions. What would be good questions for this kind of product?  ### a`
  - Reference: `Is the web app open source? Does the web app enable social interactions? Is the web related to finance? Does the web app use a camera? Did the web app exist before the year 2020? Does the web app show ads? Is the web app`
  - Generated: `TMeFE's hearts and there is a powerful sources or a way to take what I am a more efficient for the way for to be a fewity of ments that the language to the amounts of?  ### assistant: Complains are in a bit that would be able to use a powerful for that it might be used in a self?  ### assistant: The story`
  - Assessment: Pseudo-language/role leakage; Evolution v4096 held-out NLL 4.971/token is worse than trigram 4.950; zero semantic verified.
- **evo_d128l4_v1664_e2 / normal / evolution_qa_2** (production=FAILED, strictCoherentRelevant=False)
  - Prompt: `### user: Why does my cell phone get less efficient with each update, regardless of the fact that I do not install apps, and I clean off the old data regularly? Are the phone manufacturers engaged in planned obsolescence, or is it the service providers?  ### a`
  - Reference: `There is evidence to suggest that both phone manufacturers and service providers may engage in planned obsolescence to some extent. Phone manufacturers may use strategies such as releasing frequent software updates that `
  - Generated: `Thanks to build a first code of the data and consciousness, eithering, and how to must be a vailing to the constructions of the school, and music, and if they can help you more able to your application for the way. There are not to detailed ingredients to understand with the most`
  - Assessment: Grammar-like word strings but no answer to the question; v1664 improves token NLL but not semantic relevance; all semantic cases fail.

### 9.4 Acceptance assessment

- **Coherence/language machine-learning:** TinyStories runs demonstrate genuine learning of grammatical narrative patterns above n-gram baselines and produce multi-sentence coherent story text, with best normal-decoding strict coherent+relevant `5/13` (ts16k) and production semantic verified `3/13` (ts16k normal); other TinyStories runs 1–3/13. This is partial evidence of learning, not acceptance.
- **Relevance/generalization:** Production semantic set status is `FAILED` for every run and every decoding; max semantic verified is 3/13; outputs drift from held-out references, repeat templates under greedy/low-temp decoding, and show entity/name substitutions. Cosmopedia and Evolution fail all semantic cases; Evolution held-out NLL does not beat trigram baseline.
- **Non-repetition:** repetition resistance is good at normal sampling for TinyStories/Cosmopedia (trigram repeat ~0.01–0.02), but greedy/low-temp decoding on TinyStories reaches mean trigram repeat 0.25–0.39 (some cases 47–91% per case) and Evolution has high repetition/invalid tokens. Repetition thresholds are not met broadly at non-normal decoding.
- Therefore essential language-quality requirements fail; final status remains **FAILED / NOT_VERIFIED** and production readiness **NOT_READY**.

## 10. Checkpoint, Resume and Export Integrity

Per-run artifact verification (`artifact_verification_comprehensive.json`):

| Run | Tokenizer/model/checkpoint vocab equal | Artifact == checkpoint best/current max diff | Restore fresh model diff | Config formula == actual | GGUF export |
|---|---|---:|---:|---|---|
| `ts4k_d128l4_e2` | True | 0 / 0 | 0 | True | True (8488960 bytes) |
| `ts4k_d128l4_v4096_e2_postfix` | True | 0 / 0 | 0 | True | True (8488960 bytes) |
| `ts4k_d128l4_v1664_e2` | True | 0 / 0 | 0 | True | True (5941952 bytes) |
| `ts4k_auto_d128l1_v4096_e2` | True | 0 / 0 | 0 | True | True (5338592 bytes) |
| `ts16k_d128l4_v4096_e1` | True | 0 / 0 | 0 | True | True (8488960 bytes) |
| `cosmo_d128l4_v4096_e2` | True | 0 / 0 | 0 | True | True (8487872 bytes) |
| `cosmo_d128l4_v1664_e2` | True | 0 / 0 | 0 | True | True (5941056 bytes) |
| `evo_d128l4_v4096_e2` | True | 0 / 0 | 0 | True | True (8487328 bytes) |
| `evo_d128l4_v1664_e2` | True | 0 / 0 | 0 | True | True (5940992 bytes) |

All runs also recorded `checkpointBestHostMaxAbsDiff=0.0`, `checkpointCurrentHostMaxAbsDiff=0.0`, `exportReloadMaxAbsDiff=0.0` in `metrics.json`. All milestone checkpoints `milestone_1..4.chk` exist and load with model weights. Resume exactness is covered by `ForgeCheckpointResumeStateRegressionTest` (weights and AdamW moments exact 0.0 diff, scheduler horizon/tokens/loss history/partial cursor match), `TrainingResumeLifecycleTest` (3/3), `TrainingAndArtifactLifecycleVerificationTest` (5/5), `CheckpointContinuationTest` and `ForgeLifecycleStopPauseResumeAbortTest` (3/3), all PASS.

## 11. CPU/CUDA Parity and Test Verification

- CUDA vs CPU forward loss on identical flattened model weights: GPU sum `6.6528754234313965`, CPU sum `6.652875623416052`, absolute diff `1.9998465550230549e-07`.
- Parity/scheduler tests: `CpuGpuSchedulerParityTest`, `GpuAdapterCpuParityTest`, `EvoLlmModelReferenceParityTest`, `RopeCacheParityTest` (2/2), `RopeNumericalReferenceTest` (4/4), `ForgeGpuStreamingWeightUpdateTest` PASS.
- All controlled training runs report CUDA/EVO-CUDA on RTX 5070 Ti; no CUDA→CPU fallback was observed.
- Targeted Maven/Tycho test execution:

| Log | Classes | Tests run | Failures | Errors | Skipped | Result |
|---|---:|---:|---:|---:|---:|---|
| `/tmp/opencode/forge-comprehensive-final-tests-2.log` | 26 | 99 | 0 | 0 | 0 | BUILD SUCCESS |
| `/tmp/opencode/forge-comprehensive-language-tests.log` | 2 | 2 | 0 | 0 | 0 | BUILD SUCCESS |

Total **101/101 targeted tests PASS** (0 failures/errors/skips). `FormalLanguageGenerationTest` (1 test, 166.9 s CPU) passed its learned conditional grammar generation control; `SyntheticLearningAndGenerationAuditTest` 6/6 passed after the terminal-EOS expectation update; `LanguageLearningAcceptanceTest` and `MinimalLanguageLearningTest` passed. Broader unrelated repository tests were not executed.

## 12. Defects Found and Remediated

- **StreamingTrainingData supervised a terminal EOS->EOS self-target on TEXT/CONVERSATION documents (placeholder label at final position), inconsistent with INSTRUCTION documents and next-token semantics.**
  - Files: `eu.kalafatic.evolution.forge.data/src/eu/kalafatic/evolution/forge/data/impl/StreamingTrainingData.java`
  - Change: Unified lossMask rule: globalPos >= firstLossPosition && globalPos < tokens.length - 1, masking the final EOS-input position for all document types while retaining supervision of the real last text token predicting EOS.
  - Tests: StreamingTrainingDataTest.testTextDocumentFinalEosSelfTargetIsMasked (new) ; StreamingTrainingDataTest 8/8 PASS ; StreamingInstructionMaskAndValidationPolicyTest 2/2 PASS ; SyntheticLearningAndGenerationAuditTest 6/6 PASS (updated processed-token expectation to supervised positions)
- **AUTO sizing v3 used capacity-first ranking and MIN_TOKENS_PER_PARAM=0.5 with narrow 4x4 grid, selecting over-sized models (e.g. 143.9M params for 80M tokens incident; 12.6M for 9M tokens), ignoring measured content diversity/tokenizer fragmentation, and finding no candidate for 427–481k-token vocab-4096 profiles.**
  - Files: `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/sizing/AutoSizingService.java`, `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/sizing/DatasetProfile.java`, `eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/sizing/DatasetProfiler.java`
  - Change: auto-sizing-v4: measured contentDiversity and tokenFragmentation fields added; balanced targetParams scoring; 42-architecture exploration grid plus small-vocab/fallback grids; width-diversified top-6 selection; window-overlap-adjusted workload duration; rationale exposes measured drivers.
  - Tests: AutoSizingServiceTest 7/7 PASS (including new testMeasuredDiversityAndFragmentationDriveBalancedSizing) ; AutoSizingAndEpochProvenanceRegressionTest 5/5 PASS (updated to balanced data-fit expectations) ; AutoSizingProductionIntegrationTest 3/3 PASS ; AutoSizingSmallCorpusFixedVocabRegressionTest PASS ; ForgeProductionFailureRemediationTest 10/10 PASS (scenario10 updated: idle GPU selects balanced 21.6M instead of 143.9M incident model; compatible parameter formula and feasibility) ; DatasetProfilerTest 3/3 PASS
- **SyntheticLearningAndGenerationAuditTest expected old double-supervised position count (epochs * positions including terminal EOS self-target).**
  - Files: `eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/tests/SyntheticLearningAndGenerationAuditTest.java`
  - Change: Expectation corrected to epochs * supervised positions (docTokensWithEos - 1 per document), matching the fixed objective.
  - Tests: SyntheticLearningAndGenerationAuditTest 6/6 PASS

Prior remediations preserved in working tree: TrainingCheckpoint.saveAtomic(Path) best-validation double-length write fixed (TrainingCheckpointControllerStateTest 3/3 PASS); CandidateConfig clipFactor metadata corrected 4.0->1.0 and adapter fixed clipping norm=1.0 (ForgeStreamingLearningRemediationTest 5/5 PASS); LLMDarwinEngine.configureCpuRefinementTraining(...) CPU/GPU AUTO LR/controller parity helper (ForgeStreamingLearningRemediationTest PASS); StreamingShuffle + CPU/GPU streaming shuffling and best-validation restoration (tests PASS; all new runs shuffle=true).

## 13. Remaining Issues and Limitations

- Bounded controlled budgets (~1.2–6.5M token positions per run, 1.3–2.1M params) are far below the scale typically required for open-domain instruction following or broad encyclopedic continuation; results are controlled diagnostic evidence, not a production-capable model claim.
- Production SemanticQualityEvaluator requires overlap with one specific held-out reference continuation; a valid alternative continuation can fail it. Even so, production set status FAILED for all runs/decodings and strict coherence/relevance scores are low, so acceptance remains failed under the required criteria.
- TinyStories source text contains ~6% mojibake stories; the eval suite was cleaned but models can and do sample mojibake tokens.
- Evolution subset uses 500 train roots (1,418 records) after complete-branch/prefix-overlap dedup; only 3 test first prompts coincidentally overlap train (generic short prompts), eval prompts do not overlap train/val. This is a bounded subset of the full 3,527 clean roots.
- Cosmopedia subset is 1,200 train docs (SOURCE_CODE-filtered); its metadata lacks an explicit license field; original source distribution includes 81,829 technical docs and 25,649 source-code-classified docs before filtering.
- Token-matched v1664 Cosmopedia/Evolution runs used a 3,052,224/2,464,880-token budget giving partial per-epoch coverage (~76%/79% of v1664 window epochs); v4096 runs covered full epochs.
- FormalLanguageGenerationTest, SyntheticLearningAndGenerationAuditTest, and the 101 targeted tests were executed; broader unrelated repository tests were not run. BoundedEnglishLanguageLearningTest was not run because earlier invocations did not complete within the bounded diagnostic window.
- AUTO v4 balanced target selected d128-l1 for bounded small corpora and under-performed d128-l4 on TinyStories test NLL (3.7952 vs 3.3945); target calibration for small corpora is a disclosed design trade-off, not a claim of optimal model sizing.
- The original failed experiment and production model were not modified, retrained, or republished; no Git operations were performed.

## 14. Manual Verification

- Inspect JSON/MD reports and /tmp/opencode/forge-comprehensive-nl-20261222/consolidated_results.json.
- Re-run targeted tests: export JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64; ./mvnw -o -B integration-test -pl eu.kalafatic.evolution.controller.tests -am -Dtest='AutoSizingServiceTest,AutoSizingAndEpochProvenanceRegressionTest,StreamingTrainingDataTest,StreamingInstructionMaskAndValidationPolicyTest,ForgeProductionFailureRemediationTest,SyntheticLearningAndGenerationAuditTest,FormalLanguageGenerationTest' -Dsurefire.failIfNoSpecifiedTests=false
- Inspect per-run metrics in /tmp/opencode/forge-comprehensive-nl-20261222/runs/<id>/metrics.json and generation outputs in eval_generation.json.
- Inspect artifact_verification_comprehensive.json, numerical_diagnostics.json, objective_diagnostics.json, auto_sizing_real_probe.json, ngram_baselines.json and datasets/*/provenance*.json.
- Confirm no production model/artifact was written and no Git operation was performed.

## 15. Deliverables and Completion

- Markdown report: `/home/petr/git/evolution-221126/FORGE_COMPREHENSIVE_NATURAL_LANGUAGE_LEARNING_REPORT.md`
- JSON report: `/home/petr/git/evolution-221126/FORGE_COMPREHENSIVE_NATURAL_LANGUAGE_LEARNING_REPORT.json`
- Experimental workspace: `/tmp/opencode/forge-comprehensive-nl-20261222` (runs, checkpoints, tokenizers, datasets, provenance, diagnostics, eval outputs, logs)
- **Implementation status: COMPLETE for confirmed defects**; **Test verification: PASS (101/101)**; **Controlled training: COMPLETED (9 CUDA runs)**; **Natural-language quality: FAILED**; **Generalization: FAILED**; **Production readiness: NOT_READY / NOT_VERIFIED**.
