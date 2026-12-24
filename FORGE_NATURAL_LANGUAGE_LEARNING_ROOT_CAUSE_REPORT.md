# FORGE Natural-Language Learning Root-Cause and Remediation Report

- **Report ID:** `FORGE_NATURAL_LANGUAGE_LEARNING_ROOT_CAUSE`
- **Date:** 2026-12-22
- **Repository:** `/home/petr/git/evolution-221126`
- **Failed experiment:** `8021120e-9e9b-47c4-95dc-b81c3dbc7108`
- **Failed session:** `20261222-1013_task`
- **Failed model:** `evo-aaa-v1664-e512-l3-h8-22122026-102451`
- **Machine-readable report:** `/home/petr/git/evolution-221126/FORGE_NATURAL_LANGUAGE_LEARNING_ROOT_CAUSE_REPORT.json`
- **Runtime:** Java 25 (`OpenJDK 25.0.5.1`), Eclipse RCP/Equinox/OSGi/Tycho, EMF, SWT; NVIDIA RTX 5070 Ti (CUDA)

## Final Status

| Criterion | Status |
|---|---|
| Root-cause investigation | **ROOT_CAUSE_IDENTIFIED** |
| Original failed model quality | **FAILED** (remains incoherent/repetitive; immutable, not modified or re-registered) |
| Failed experiment remediation (code defects) | **IMPLEMENTED** (streaming best-checkpoint parity + deterministic streaming shuffle) |
| Remediation verification (unit/regression/GPU) | **VERIFIED** (new 4/4 PASS; 41/41 and 64/64 regression tests PASS) |
| Remediated natural-language model quality | **NOT_VERIFIED** (no controlled retraining/production training was run) |
| Original artifact modification | **NONE** (diagnostic evidence directories untouched) |
| Git operations | **NONE** |

## A. Scope, Constraints and Evidence Policy

- Diagnostic evidence directories `/home/petr/workspace/forge-output/experiments/8021120e-9e9b-47c4-95dc-b81c3dbc7108` and `/home/petr/workspace/forge-output/evo-aaa-v1664-e512-l3-h8-22122026-102451` (plus the refinement checkpoint and prepared dataset) were treated as **read-only**.
- No model was overwritten, deleted, or re-registered. The failed experiment metadata reports `publicationState=NOT_PUBLISHED` and `finalQualityGateResult=FAILED`.
- No Git command was executed (no status/diff/add/commit/push/reset/checkout/clean).
- No long production training run was launched. Only bounded diagnostic Java programs under `/tmp/opencode` and focused unit/regression tests were executed.
- Evidence classification used below: **PROVEN** (observed in artifacts/source/test execution), **HYPOTHESIS** (mechanism plausible, controlled retraining would be required to isolate), **NOT_VERIFIED** (not tested in this task).
- The failure was investigated at the actual execution path: `LLMDarwinEngine` AUTO candidate search/refinement → `GpuTrainingAdapter` → `GpuTrainingEngine` CUDA kernels → checkpoint → `.evo`/GGUF export → native `ReferenceEvoInferenceEngine` and quality gate.

## B. Experiment Reconstruction

### B.1 Pipeline and configuration

| Item | Observed value |
|---|---|
| Experiment state | `COMPLETED`; `finalQualityGateResult=FAILED`; `publicationState=NOT_PUBLISHED` |
| Winning candidate | `v1664-d512-l3-h8-sl2048-ep11-lr0.000500-b8-acc4-wd0.01000-clip4.00` |
| Candidate set | 4 candidates: base `d512-l4` and depth-reduced `d512-l3`, each at `lr=5e-4` and `lr=2.5e-4` |
| `autoConfiguration` base | `vocab=1664, dModel=512, heads=8, blocks=4, dff=2048, maxSeqLen=2048, epochs=11, lr=5e-4, batch=8, acc=4`, params `18,485,760`, rationale `effectiveTokens=10787331 tokens/param=0.6` |
| Winner exported config | `d_model=512, num_blocks=3, num_heads=8, dff=2048, vocab_size=1664, max_seq_len=2048, rope, rms_norm, swiglu`, params `14,290,432` |
| Dataset preparation | `prepared_1600004e25e08a12_prep_phase-4.7_qual_evodata-quality-policy-8_clean_conservative-clean-1.evodata`; fingerprint `sha256:75aeb3cce807c3543408ea3381a6a7745fbe2b0d9128881bcf34da3c2cb3f652` |
| Tokenizer training | 5,000,000-char uniformly strided sample; cleaned sample 4,968,900 chars; BPE statistics sampled `1,000,072` chars in 8 strata; final tokenizer `1,664` real entries (`0` `<pad_N>` placeholders) |
| Final refinement (GPU) | CUDA via `GpuTrainingAdapter`/`GpuTrainingEngine`; `seqLen=2048`, `epochs=11`, `microBatch=2`, `accumulation=4`, effective batch `8`; 30,206 optimizer steps; 136,164,479 processed token positions; duration 18,040,144 ms (~5 h 0 m 40 s) |
| Training losses (11 epochs) | `3.9436, 3.2426, 2.8126, 2.5481, 2.3492, 2.1841, 2.0355, 1.9071, 1.7987, 1.7043, 1.6601` |
| Validation losses (11 epochs) | `3.5217, 3.0769, 2.8290, 2.7259, 2.6855, 2.6689 (best, epoch 6), 2.6787, 2.7083, 2.7308, 2.7334, 2.7501` |
| Controller state in checkpoint | `bestValLoss=2.6689473593690063`, `bestEpoch=6`, `lrMultiplier=0.5`, `reducedLrCount=1`, `stagnantEpochs=2` |
| Checkpoint final state | `epochs=11`, `steps=30206`, final train loss `1.6600736`, final val loss `2.7500513` |
| Quality gate | numerical PASS (`valLoss=2.6689 < unigram=6.3176 < uniform=7.4170`); generation integrity FAILED (`repeated 4-gram loop`); semantic verification FAILED (all 12 held-out cases); `publicationApproved=false` |

### B.2 Candidate search observation

`CandidateConfig.generate(autoConfig, 4)` was called with `maxCandidates=4`. Because the base is emitted first and the loop traverses `{base.dModel, base.dModel*2}` × `{4,3,5}` blocks × `{1.0,0.5}` LR in that order, the four generated candidates were all `dModel=512` variants (`l4/l3`, `lr=5e-4/2.5e-4`). Width alternatives and smaller architectures were never evaluated in this run. The winner (`l3`) was selected because its screening/refinement criterion (`5.2292`/`4.8672`) was marginally lower than `l4` (`5.2846`/`4.8989`). This narrow search is recorded as an architectural-search limitation; the base heuristic issue is discussed in Section D.

## C. Diagnostics and Evidence

### C.1 Dataset structure and duplication (PROVEN from `.evodata`)

| Metric | Train (`data.jsonl`) | Validation (`val_data.jsonl`) |
|---|---:|---:|
| Records | 18,857 | 936 |
| Conversation roots (`conversationId` prefix) | 3,488 | 188 |
| Records per root (mean) | 5.41 | 4.98 |
| Root runs in archive order | 3,488 (mean run 5.41, max 42) | 188 (mean run 4.98, max 12) |
| Record types | all `CONVERSATION` | all `CONVERSATION` |
| Chars min/mean/median/p95/max | 51 / 1,596.5 / 1,305 / 3,910 / 13,456 | 61 / 1,615.2 / 1,257.5 / 4,100 / 10,675 |
| Words mean/median/p95/max | 261.2 / 218 / 616 / 2,161 | 267.1 / 214 / — / — |
| Records ending with `user` role | 5,666 (30.0%) | — |
| Records starting with `assistant` role | 7 | — |
| Message occurrences / unique message texts | 68,037 / 37,119 (duplication factor 1.43) | 3,401 / 1,930 (1.38) |
| Assistant chars share | 24,525,771 chars (84.1%); unique-union 18,597,032 (dup ratio 1.32) | 1,211,698 chars (82.7%); unique 1,179 messages |
| User chars share | 4,644,280 chars (15.9%); message dup factor 2.55 | 253,383 chars (17.3%); dup factor 2.45 |
| Within-root common prefix (sampled pairs, first 4,000 chars) | mean 0.379, median 0.27 | mean 0.361, median 0.247 |
| Exact first-user-prompt duplicate fraction in batch of 8 | 0.71 | 0.70 |
| Distinct roots per batch of 8 | mean 2.30; 126/2,357 batches all-same-root | mean 2.42 |
| Exact text overlap train/val | 0 (root-group atomic split) | 0 |
| Cross-partition messages (len≥20) | only 3 common generic messages covered 10/3,321 val occurrences | — |

Additional findings:

- The archive is ordered by `conversationId`/root (`roots == sorted(roots)`), and each root has ~5.4 branch records sharing the prompt and a large common assistant prefix. Within a raw stream of 8 samples, the expected gradient update is dominated by 1–3 conversation roots rather than 8 independent examples.
- Flattening a conversation tree into independent full-context records duplicates shared ancestor/prefix content; unique message text is ~70% of total message text. This is a data-representation property (the dataset is read-only evidence), not a runtime bug.
- Exact/normalized/near duplicate fields were consistent with history (`870` duplicates removed during preparation: 20 exact, 15 normalized, 835 near; dataset-level metadata). The dominant duplication is cross-branch conversation-tree reuse rather than exact record duplication.
- 30% of training records end with a `user` turn (no assistant answer in that branch); these complete-tree leaf records add noise to assistant-style generation training.

### C.2 Tokenizer representation (PROVEN)

| Tokenizer metric | Value |
|---|---:|
| Vocabulary | 1,664 real entries (`<unk>=0`, `<s>=1`, `</s>=2`, `▁=3`, 256 byte tokens `<0x00>..<0xFF>`) |
| BPE statistics coverage | `1,000,072` chars from a 4,968,900-char sample (8 strata) drawn from a 30,105,440-char corpus (~3.3% of corpus chars) |
| Validation sample (936 docs, 1,511,843 chars, 249,960 words) | 556,555 tokens incl. EOS; `2.227 tokens/word`, `0.368 tokens/char`; 1,338/1,664 vocab used (80.4%); 0 UNK; 1,678 byte tokens (0.301%) |
| Word fragmentation (val) | 48.6% single-token, 51.4% multi-token, **32.7% of words >2 tokens**; byte-containing words 260 |
| Train sample (4,000 docs) | 2,367,061 tokens; `2.271 tokens/word`, `0.370 tokens/char`; 1,346/1,664 used; 33.0% words >2 tokens; 0.056% byte tokens |
| Round-trip `decode(encode(text))` | 200/200 exact |
| Token vocabulary observations | 35 tokens contain `\n`; 6 contain `###`; template merge tokens include `▁assistant:\nThe`, `▁assistant:\nI`, `▁user:\nWhat`, `▁assistant:\n` |
| Unigram entropy on validation | `6.294` nats/token (`2.31` nats/char) |

Controlled tokenizer comparison (same production `SimpleBPETokenizer`, same 500-doc val sample, 5M-char sample / 4.97M clean chars):

| Config | tok/word | tok/char | words >2 tokens | used/vocab | unigram H (nats/tok) | char NLL proxy (nats/char) | train time |
|---|---:|---:|---:|---:|---:|---:|---:|
| Current `v1664, BPE budget 1M` | 2.211 | 0.3674 | 32.7% | 1,326/1,664 | 6.290 | 2.311 | 21.7 s |
| `v1664, BPE budget 5M` | 2.196 | 0.3649 | 32.2% | 1,339/1,664 | 6.313 | 2.304 | 142.1 s |
| `v4096, BPE budget 1M` | 1.769 | 0.2939 | 18.5% | 3,434/4,096 | 6.862 | 2.017 | 59.1 s |
| `v8192, BPE budget 1M` | 1.584 | 0.2631 | 13.5% | 6,068/8,192 | 7.135 | 1.878 | 108.4 s |

**Interpretation (PROVEN representation property):** Increasing BPE sampling budget 1M→5M has negligible effect at vocab 1,664; the limiting factor is the vocabulary size itself. A 4,096-token vocabulary reduces token count per word and >2-token fragmentation substantially. Whether this alone fixes generation is **HYPOTHESIS / NOT_VERIFIED** without retraining.

### C.3 Model quality and teacher-forced/free-running diagnostics (PROVEN)

The model's actual behavior was measured with the exported/checkpoint best-validation weights using the production `EvoLlmModel` and `ReferenceEvoInferenceEngine`:

| Metric | Result |
|---|---:|
| Checkpoint best val loss | `2.668947` |
| Independent CPU validation loss, best weights, 40 val windows | `2.653799` (valid tokens 19,540) |
| Independent CPU validation loss, final weights, 8 val windows | `2.902046` (final checkpoint reported `2.7500513`) |
| Independent CPU validation loss, best weights, 60 windows | NLL `2.7439`, top-1 `0.450`, top-5 `0.656` (29,398 tokens) |
| User-token role loss (40 docs, 2,338 tokens) | top-1 `0.409`, NLL `3.0886` |
| Assistant-token role loss (40 docs, 18,897 tokens) | top-1 `0.470`, NLL `2.6056` |
| N-gram baselines on validation | add-alpha unigram `6.3082`, bigram `4.2456`, trigram `4.6870` nats/token |
| Token-class NLL (60 windows) | whole-word tokens (`▁word`) NLL `3.9701`, top-1 `0.251` (n=12,236); subword NLL `1.6403`, top-1 `0.638` (n=9,565); char/frag NLL `1.9206`, top-1 `0.572` (n=6,755); byte tokens NLL `6.1553`, top-1 `0.029` (n=349) |

Teacher-forced accuracy (~45% top-1 next token) is far above chance and the model beats unigram/bigram/trigram baselines, so the training pipeline did learn real context. However, ~45% top-1 with 2.6–2.7 nats/token is far too uncertain for long coherent free-running English, and greedy decoding compounds errors into memorized phrase attractors.

Semantic-gate/held-out continuation observations:

- The first two semantic cases are the same root (mayonnaise prompt); greedy continuation is:
  - reference: `or the egg yolk wasn't emulsified properly. Here are some steps you can take to fix it:\n\n1.`
  - generated: `. There are many ways to fix running the following:\n\n* Levagena: There are many other ways to fi`
  - continuation teacher-forced top-1 `.455`, NLL `2.623`; first ranks `3,4,52,4,18,7`.
- Held-out full user prompts (`### user:\n...\n\n### assistant:\n`):
  - `I am making mayonnaise...` (all 5 branches): greedy loops `If you are interested in learning more about the current concept of the concept of the concept...`; temp 0.2 gives grammatical fragments but unrelated content or malformed words (`...I mightnaise...`).
  - `Can you help me understand how I can estimate the variance of a variable?`: greedy `Sure! Here's a simple example of a simple example of a simple "Hello, World" program in Python:\n\n```python\nimport random...`; temp 0.2 gives generic unrelated output (`I can help you with that estimate the exact code...`).
- Semantic cases in the quality gate were not independent: cases 1/2 share root, 4/6 share root, and 9/10/11 share root (first 12 val windows are file-order root-grouped). The gate still failed all cases, so this did not cause publication; it is a gate-evidence weakness.

### C.4 Inference, cache, export and CPU/GPU parity (PROVEN)

- Native full forward logits vs `forwardWithCache` prefill: `maxAbsDiff = 0.0`.
- Native incremental KV-cache step vs full forward row: `maxAbsDiff = 0.0`.
- CPU validation loss on best checkpoint weights (`2.6538` over 40 windows) is consistent with GPU-reported best validation loss (`2.6689` over 936 windows); no evidence of GPU/CPU weight or forward mismatch.
- Exported `.evo`/named `weights.bin`/GGUF tensors previously verified equal to checkpoint `bestValidationWeights` (8 direct tensors + 22 transposed 2D tensors), not final-epoch weights.
- Existing `GpuAdapterCpuParityTest` (passed in this run) confirms CPU model forward matches GPU engine forward on the same weights (`maxAbsDiff = 9.54e-7` in prior synthetic verification).
- Packed GPU sequence diagnostic (`PackParityDiag`, small synthetic config, RoPE enabled): independent per-sequence loss sum `77.716785` vs packed block-diagonal `accumulate` `77.716790` (difference ~`5e-6`), confirming block-diagonal packing and RoPE translation invariance within blocks; no packed-RoPE defect affects this run. (`forwardLoss` with all-zero block IDs gave `76.78285` as expected because that call intentionally has no block mask.)
- **Conclusion:** the repetitive/unrelated text is a learned-model-quality failure, not an inference, KV-cache, export, tokenizer-decode, or CPU/GPU forward-parity defect.

### C.5 Streaming order simulation (PROVEN)

Using the actual train root order and the exact `StreamingShuffle` reservoir algorithm (buffer capacity 256, epoch seed `baseSeed+epoch+1`):

| Ordering | Mean distinct roots per batch 8 | Mean duplicate-record fraction | All-same-root batches | Max root run |
|---|---:|---:|---:|---:|
| Original `.evodata` order | 2.30 | 0.71 | 126 / 2,357 | 42 |
| Shuffled epoch 0 | 7.70 | 0.04 | 0 / 2,357 | 3 |
| Shuffled epoch 1 | 7.71 | 0.04 | 0 / 2,357 | 3 |

## D. Root Cause Analysis

### D.1 Primary proven causes of the observed failed generation

1. **The model never achieved sufficiently low held-out uncertainty for coherent free-running English (PROVEN).** Best validation NLL was `2.669` (per-token perplexity ~14.4 at `2.227 tokens/word`), independent window NLL `2.744`, top-1 accuracy `45.0%`, and greedy decoding loops into memorized generic phrases. Whole-word tokens have NLL `3.97`/top-1 `25%`, and byte fallback NLL `6.16`/top-1 `2.9%`, explaining malformed words and generic phrase loops. Native and Ollama generations both fail; inference/export parity is verified correct.
2. **Insufficient effective data diversity and overfitting (PROVEN facts; causal share high confidence).** The corpus has 18,857 records but only 3,488 conversation roots (5.4 branches/root; 37.9% shared prefix; unique message text duplication factor 1.43); estimated unique token content ~8.6M, while the final model has 14.29M parameters (`~0.60 unique tokens/parameter`; 0.75 per raw token). Eleven epochs produced 136.16M exposures (`~9.5 tokens/parameter` total), training loss fell to `1.660` while validation best was `2.669` and rose to `2.750` by epoch 11. The model memorizes branch/token patterns rather than generalizing enough for held-out assistant continuations.
3. **Streaming training order was unshuffled over a root-grouped archive (PROVEN code defect; fixed; causal magnitude unisolated).** `streaming` refinement iterated `StreamingTrainingData` in archive order every epoch. Raw batch-8 composition had only 2.30 distinct roots and 71% duplicate-record/prompt fraction; 126 batches were entirely one root. The list-training paths already shuffled per epoch; streaming did not. This is a real training-quality defect in the production refinement path.
4. **Tokenizer undersizing/fragmentation (PROVEN representation defect; causal magnitude HYPOTHESIS).** `ForgeAutoConfigurator.suggestVocabularySize(7.5M estimated tokens)` produced vocab `1,664` (of which 260 slots are specials/bytes), leaving ~1,400 language tokens. Validation encoding gives 2.227 tokens/word, 32.7% of words >2 tokens, and 0.301% byte fallback; controlled tests show 4,096 vocab reduces this to 1.769 tokens/word and 18.5% >2 tokens. BPE statistics saw only 1M chars (~3.3% of the 30.1M-char corpus), although the 1M→5M comparison shows negligible further gain at fixed vocab 1,664. A tiny fragmented vocabulary increases sequence length and forces the model to spell words from fragments/bytes, directly matching observed malformed words. Replacing the tokenizer alone is not proven sufficient without retraining.

### D.2 Proven code defects remediated in this task

5. **`EvoLlmTrainer` streaming path lacked best-checkpoint tracking (PROVEN code defect; not active on the failed GPU run, active on CPU streaming runs).** The batch path captured best weights on `IMPROVED`, restored on `RECOVER_DIVERGED`, and updated `bestValLoss`/`bestEpoch`. The streaming path never reset/captured/updated these fields, so `hasBestCheckpoint()`/`getBestValLoss()`/`getBestEpoch()` remained unset and CPU streaming refinement would export the final (possibly overfit) epoch. The GPU path already did capture/restore best weights, which is confirmed by export matching `bestValidationWeights`.
6. **Streaming shuffle missing (PROVEN code defect; fixed and enabled for `LLMDarwinEngine` final refinement).** Implemented deterministic bounded per-epoch shuffle and enabled it for both CPU and GPU production streaming refinement.

### D.3 Contributing factors and hypotheses (not isolated by retraining)

- **Capacity-first AUTO sizing:** `AutoSizingService` uses `MIN_TOKENS_PER_PARAM=0.5` and ranks candidates by **lowest** tokens/parameter (largest model first), while `ForgeAutoConfigurator` documents a `TOKENS_PER_PARAM=20` Chinchilla-informed target. For this 10.79M estimated-token corpus it selected an 18.49M-parameter base (`0.58` tokens/param); the winning depth-reduced candidate was 14.29M (`0.75` raw tokens/param, ~`0.60` unique-content tokens/param estimate). This likely contributed to overfitting; changing the heuristic without a controlled retrain could trade one failure mode for another and was not implemented.
- **Narrow candidate search:** `CandidateConfig.generate(..., 4)` did not reach width variants, so AUTO only tested `dModel=512`, `l=4/l=3`, and two LRs.
- **Dataset representation:** conversation-tree flattening duplicates common prefixes/branches and includes 30% user-terminated records; a branch-aware/deduplicated dataset or assistant-focused objective may improve effective data efficiency. Not changed because the dataset is immutable evidence and an upstream policy decision.
- **Generation/validation mismatch:** the numerical gate checks only `valLoss < unigram 6.318`; validation loss is computed over all tokens/windows including repeated root-grouped prefixes, and the semantic gate samples the first 12 file-order windows (duplicate roots). The gate correctly failed and blocked publication; however, if it had been absent the numerical metric would have overstated language quality. No threshold was relaxed; deduplicating semantic cases and role/unique-content validation metrics are recommended follow-ups.
- **Hyperparameters:** no dropout was present; 11 epochs with cosine decay to `2.5e-5` overfit after epoch 6 (GPU best-checkpoint restoration correctly kept epoch 6 weights). The reported candidate `clipFactor=4.0` was not actually applied by `GpuTrainingAdapter` (`buildConfig` forces `clipFactor=0, maxGradNorm=1.0`); this is a metadata/reporting inconsistency, not proven causal.
- **Inference decoding:** repetition penalty is not the cause; greedy (`temperature=0, repeatPenalty=1.0`), temperature 0.2, and Ollama all fail with repetitive/unrelated output. The semantic gate intentionally uses greedy/no-penalty decoding; adding penalties would mask rather than fix the learned distribution.

## E. Remediation Implemented

### E.1 `EvoLlmTrainer` streaming best-validation checkpoint parity

File: `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/impl/llm/EvoLlmTrainer.java`

- In `train(Iterable<TrainingSample>, Iterable<TrainingSample>, int)`:
  - reset `bestValLoss`/`bestEpoch` and `bestCheckpointWeights` per fresh run; on resume restore persisted best weights and controller best state;
  - on controller `IMPROVED` with measured validation (`avgValLoss > 0`) call `captureBestCheckpoint()`;
  - on `RECOVER_DIVERGED` restore the best checkpoint;
  - update `bestValLoss`/`bestEpoch` from measured validation loss;
  - abort cleanly with `NAN_OR_INF_LOSS` on non-finite train/validation loss;
  - notify `onEarlyStopping` when the controller stops for overfit/stagnation.
- Existing checkpoint metadata/payload paths now persist the best snapshot for streaming CPU runs; `LLMDarwinEngine`'s existing `restoreBestCheckpoint()` before CPU export now actually has a best snapshot to restore.

### E.2 Deterministic bounded streaming shuffle

New file: `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/api/StreamingShuffle.java`

- Reservoir-style bounded-buffer iterator (`DEFAULT_BUFFER_CAPACITY=256`) emitting every source sample exactly once in a deterministic per-epoch order using `new Random(baseSeed + epoch + 1)`.
- Pure function of source order + seed + epoch, so a mid-epoch resume that skips `partialSamplesConsumed` reproduces the exact suffix (resume-safe).
- Opt-in APIs:
  - `EvoLlmTrainer.setStreamingShuffleEnabled(boolean)` / `isStreamingShuffleEnabled()` (default off to preserve established default streaming order and existing audit tests);
  - `GpuTrainingAdapter.setStreamingShuffleEnabled(boolean)` / `isStreamingShuffleEnabled()` (default off).
- Production enablement in `LLMDarwinEngine` final refinement for both CPU and GPU streaming sources (`refineTrainSource`), directly addressing the root-group-ordered corpus batches. Validation streams are not shuffled.
- Bounded memory preserved (256 sample references, not a materialized dataset); no parallel trainer/tokenizer/tensor/checkpoint architecture introduced.

### E.3 New regression tests

New file: `eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/tests/ForgeStreamingLearningRemediationTest.java`

1. `streamingShuffleIsBoundedDeterministicPermutationAndResumeSafe` (permutation, determinism, epoch variation, bounded buffer, resume suffix equality).
2. `trainerStreamingShuffleIsOptInAndPerEpochDeterministic` (default off; shuffled trainer matches pre-shuffled per-epoch orders exactly in loss history and weights; repeated run bitwise identical on CPU).
3. `gpuStreamingShuffleCompletesDeterministically` (real CUDA streaming path, 2 epochs, finite loss history; repeated-run loss diff `<1e-4`, weight `maxAbsDiff=5.96e-8`).
4. `streamingTrainerCapturesAndRestoresBestValidationCheckpoint` (streaming trainer captures best epoch weights, updates `bestValLoss`/`bestEpoch`, restores best snapshot and differs from final overfit epoch).

### E.4 Deliberately not changed

- No immutable experiment/model/dataset artifact was touched.
- No model re-registration or publication was performed.
- No repetition-penalty/suppressed-token workaround was added.
- No threshold was relaxed.
- Tokenizer vocabulary-size heuristic, tokenizer sampling budget, `AutoSizingService` capacity band, dataset preparation, and decode parameters were not changed because a controlled retraining run is required to verify their effect on language quality; they are documented as root-cause contributors/recommendations instead.

## F. Build and Test Verification

All commands executed offline with Java 25 via `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o ...`.

| Command / suite | Result |
|---|---|
| `./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am verify -Dtest=ForgeStreamingLearningRemediationTest -DfailIfNoTests=false` | **BUILD SUCCESS**; `Tests run: 4, Failures: 0, Errors: 0, Skipped: 0` |
| Regression suite 1: `ForgeStreamingLearningRemediationTest,EvoLlmTrainerBestCheckpointTest,ForgeBestCheckpointRestoreTest,ForgeCheckpointResumeStateRegressionTest,SyntheticTrainingLoopAuditTest,StreamingTrainingTest,StreamingStepAccountingTest,StreamingInstructionMaskAndValidationPolicyTest,SyntheticLearningAndGenerationAuditTest,GpuStreamingLrScheduleTest,CpuGpuSchedulerParityTest,ForgeTelemetryEpochTotalsTest,GpuAdapterCpuParityTest,ForgeGpuStreamingWeightUpdateTest` | **BUILD SUCCESS**; `Tests run: 41, Failures: 0, Errors: 0, Skipped: 0` |
| Regression suite 2: `ForgeWorkflowE2ETest,ForgeForensicTrainingAuditTest,ForgeNumericalGateUsesValidationLossTest,ForgeTrainingIntegrityAndSyncTest,TrainingAndArtifactLifecycleVerificationTest,TrainingResumeLifecycleTest,ForgeLifecycleStopPauseResumeAbortTest,ForgeStepAccountingAndLossCorrectnessTest,ForgeBestCheckpointRestoreTest,EvoLlmTrainerBestCheckpointTest` | **BUILD SUCCESS**; `Tests run: 64, Failures: 0, Errors: 0, Skipped: 0` |

Across both regression commands, 100 distinct tests passed (105 executions including 5 intentional duplicates); no failures/errors/skips.

### Diagnostic programs actually executed (temporary, under `/tmp/opencode`, not committed)

- `DeepDiag.java`: checkpoint/tokenizer/corpus metrics, CPU validation loss, full-vs-cache prefill/incremental parity.
- `TeacherForcedDiag.java`: teacher-forced NLL/top-1/top-5, token-class loss, semantic continuation reproduction.
- `RoleAndPromptDiag.java`: role-wise loss and held-out full-prompt greedy/temperature generation.
- `TokenizerCompare.java`: controlled tokenizer vocabulary/budget comparison on validation text.
- `NgramDiag.java`: validation unigram/bigram/trigram baselines.
- `PackParityDiag.java`: packed vs independent forward/loss parity on CUDA with RoPE.

## G. Remaining Limitations and Risks

1. **Original model remains bad.** Model quality is **FAILED** and immutable artifacts were not modified. Exported model still produces repetitive/unrelated text; the failed experiment remains `finalQualityGateResult=FAILED`, `publicationState=NOT_PUBLISHED`.
2. **Remediation effectiveness on full natural-language quality is NOT_VERIFIED.** The streaming shuffle and best-checkpoint fixes address proven training pipeline defects, but no controlled/production retraining was run to measure the new model's generation quality. No claim is made that the next full run will pass semantic verification.
3. **Tokenizer and sizing remain unchanged.** Vocab 1,664 fragmentation and capacity-first model sizing (`~0.6 unique tokens/param`) remain known risks for future runs. Any fix should be validated by a bounded controlled experiment before another multi-hour production refinement.
4. **Dataset tree duplication and incomplete leaf conversations remain upstream properties.** Dataset preparation/partition policy was not changed; conversation-tree flattening still creates root-grouped, overlapping branches.
5. **Semantic validation case independence.** The 12 semantic cases can include duplicate conversation roots because they are taken from the first file-order validation windows. The gate failed conservatively here, but future evaluations should deduplicate roots/sample uniformly for independent evidence.
6. **Reported `clipFactor=4.0` mismatch:** candidate metadata records `clip4.00` while `GpuTrainingAdapter.buildConfig` forces `clipFactor=0, maxGradNorm=1.0`. Not shown to cause this failure, but metadata should be reconciled or the configured clipping applied in a future change.
7. **CPU refinement parity:** the CPU final-refinement path still constructs `EvoLlmTrainer` with profile default LR (1e-3) and no AUTO early-stopping/adaptive-LR setup, unlike GPU refinement (AUTO LR 5e-4 and controller enabled). This was not changed in this task; CPU streaming runs can follow a different trajectory from GPU runs.
8. **GGUF/Ollama runtime parity not re-executed in this task.** Native model quality already proves the failure is model-side; exported tensor parity to best checkpoint was verified from prior evidence. Full Ollama/GGUF inference parity was not re-run.

## H. Recommended Next Controlled Steps (Not Executed)

1. Run a **bounded controlled retraining experiment** (small subset / fixed token exposure) comparing:
   - current tokenizer `v1664` vs `v4096` (and optionally `v8192`) with fixed model shape and fixed character/token exposure;
   - streaming shuffle enabled vs disabled;
   - `AutoSizingService` current capacity-first (`0.58–0.75 tokens/param`) vs data-efficiency-sized model (`≥~10–20 unique tokens/param`).
   Measure teacher-forced NLL/top-1 and free-running greedy/sampled generation on disjoint validation prompts before launching any full production refinement.
2. Consider deduplicating conversation-tree branch prefixes or weighting assistant responses / excluding user-terminated leaf records in dataset preparation, and evaluating assistant-only/unique-content validation loss.
3. Deduplicate semantic-gate evaluation windows by conversation root and include a held-out free-running generation metric in the pre-refinement screening evidence.
4. Only after controlled proof, retrain and run the full quality gate; keep the original failed experiment immutable and never publish the failed model.

## I. Evidence Artifacts and Locations

- Experiment metadata: `/home/petr/workspace/forge-output/experiments/8021120e-9e9b-47c4-95dc-b81c3dbc7108/experiment-metadata.json`
- Immutable failed model artifacts: `/home/petr/workspace/forge-output/evo-aaa-v1664-e512-l3-h8-22122026-102451/` (`config.json`, `tokenizer.json`, `training-report.json`, `weights.bin`, `evo.gguf`, `exports/ollama/`)
- Refinement checkpoint: `/home/petr/workspace/forge-output/checkpoint/evo-aaa-v1664-e512-l3-h8-22122026-102451/refinement/latest-checkpoint.chk`
- Prepared dataset: `/home/petr/workspace/datasets/prepared_1600004e25e08a12_prep_phase-4.7_qual_evodata-quality-policy-8_clean_conservative-clean-1.evodata`
- Diagnostic outputs: `/tmp/opencode/deepdiag-out.txt`, `/tmp/opencode/teacherdiag-out.txt`, `/tmp/opencode/rolediag-out.txt`, `/tmp/opencode/tokcompare-1664.txt`, `/tmp/opencode/tokcompare-large.txt`, `/tmp/opencode/remediation-test-5.log`, `/tmp/opencode/remediation-regression-1.log`, `/tmp/opencode/remediation-regression-2.log`
- Source modifications:
  - `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/api/StreamingShuffle.java` (new)
  - `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/impl/llm/EvoLlmTrainer.java`
  - `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/device/GpuTrainingAdapter.java`
  - `eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/LLMDarwinEngine.java`
  - `eu.kalafatic.evolution.controller.tests/src/eu/kalafatic/evolution/controller/tests/ForgeStreamingLearningRemediationTest.java` (new)

## Manual Verification Instructions

```bash
# Reproduce targeted remediation tests
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller.tests -am verify \
  -Dtest=ForgeStreamingLearningRemediationTest -DfailIfNoTests=false

# Reproduce the failed model diagnostics (temporary standalone programs; no repo artifacts modified)
CP="/home/petr/git/evolution-221126/eu.kalafatic.evolution.forge.math/target/classes:\
/home/petr/git/evolution-221126/eu.kalafatic.evolution.forge.model/target/classes:\
/home/petr/git/evolution-221126/eu.kalafatic.evolution.forge.tokenizer/target/classes:\
/home/petr/git/evolution-221126/eu.kalafatic.evolution.forge.trainer/target/classes:\
/home/petr/git/evolution-221126/eu.kalafatic.evolution.forge.data/target/classes:\
/home/petr/git/evolution-221126/eu.kalafatic.evolution.controller.tests/target/work/configuration/org.eclipse.osgi/29/0/.cp/lib/json-20140107.jar"
/usr/lib/jvm/java-25-openjdk-amd64/bin/java -Xmx4g -DvalSamples=40 \
  -cp "/tmp/opencode/classes:$CP" DeepDiag
/usr/lib/jvm/java-25-openjdk-amd64/bin/java -Xmx4g -DmaxWin=60 \
  -cp "/tmp/opencode/classes:$CP" TeacherForcedDiag
```
