# EVO LLM ENGINEERING BENCHMARK

**Generated:** 2026-12-23T14:38:42+0100  
**Repository:** `/home/petr/git/evolution-221126`  
**Benchmark harness:** `/tmp/opencode/evo-llm-bench` (external tooling; Evolution production source was not modified)  
**Snapshot:** `/tmp/opencode/evo-llm-bench/snapshot/evolution` — 4764 files, tree SHA-256 `d780f15ea39af227173fb670daba46172667020055e721bc0c22f2978e2260b1`

## 1. Executive summary and recommendation

All locally discoverable non-EVO model artifacts were inventoried with SHA-256 and GGUF/HF metadata. Runtime performance was measured through explicit controlled Ollama, ENR-native, and llama.cpp CPU lifecycles with mandatory cleanup before each model/test and explicit error recording. A seven-task Java 25 Evolution engineering suite was then executed against selected runtime-verified models in isolated read-only snapshot workspaces; generated Java code and tests were independently compiled with Java 25 `javac` and executed with JUnit 4 against real Evolution classes and acceptance tests.

**Primary daily engineering recommendation:** `qwen3.8` — Qwen3.8 27.3B Q4_K_M (total score 94.00/100; engineering 70.00/70, operational 14.50/20, instruction/context 10.00/10)
- Runtime used for recommendation: `ollama` / `qwen3.8-32k:latest`, decode 7.48 t/s, peak VRAM 14951 MiB, cleanup verified: True.
- Verification level: `FULL`; Java build/test tasks passed: 5/5 attempted; complete 7-task suite executed: True.
- EVO-VERIFIED status: YES — real Java 25 compile and JUnit build/test verification succeeded on the independent acceptance suite for all Java tasks; all 7 engineering tasks passed.

**Secondary daily engineering recommendation:** `qwen3-coder-next` — Qwen3-Coder-Next 79.7B Q8_0 (total 93.00/100; engineering 68.00/70, operational 15.50/20, instruction/context 10.00/10; verification `PARTIAL_JAVA_VERIFIED`).

**No model is marked EVO-VERIFIED unless its Java tasks were independently compiled and JUnit-tested; task scores and failure details are shown explicitly below. Keyword/format answers (T1/T7) are eval-assisted, not build/test proof.**

## 2. Environment, snapshot and benchmark method

- GPU: NVIDIA GeForce RTX 5070 Ti 16 GB; driver 595.112.07 (CUDA 13.2); CPU: AMD EPYC 64-core; RAM: 121.5 GiB; Java: Java 25 (/usr/lib/jvm/java-25-openjdk-amd64); Ollama: 0.40.16; ENR: 2.6.12-SNAPSHOT; llama.cpp: CPU-only local build (libggml-cpu only; no CUDA backend library present).
- Evolution snapshot: read-only copy of `/home/petr/git/evolution-221126` excluding `.git`, `target`, `backups`, `dataset.evodata`, `*.class`; file count 4764; tree SHA-256 `d780f15ea39af227173fb670daba46172667020055e721bc0c22f2978e2260b1`; snapshot identity JSON `/tmp/opencode/evo-llm-bench/snapshot_identity.json`.
- Isolation: every model/test ran against the same read-only snapshot and same prompt files; production source was not modified. Model outputs were placed in isolated evaluation directories under `/tmp/opencode/evo-llm-bench/eng_tasks/eval_tmp_*` and compiled with Java 25 against the existing Evolution build output classpath plus JUnit/EMF/Eclipse runtime jars. No production source or build files were edited.
- Cleanup discipline: before every runtime test and engineering test, Ollama models were stopped via `ollama stop`/API, ENR loaded models were stopped via `/api/v1/models/stop`, leftover benchmark-only llama.cpp processes were cleared, and `nvidia-smi`/RAM/process state was checked. No unrelated services (ENR, Ollama, DCode) were killed. Clean baseline was ~499–501 MiB used after ENR CUDA context existed; model memory was released after each normal test. Exception: Qwen4-enr T1 (large ~3.7k-token prompt) timed out at 900 s while ENR's synchronous native prefill was still executing; `/api/v1/models/stop` reported `backend close deferred to active generation` and `/api/v1/inference/cancel` returned `cancelled:true` but the blocking native prefill did not return within the benchmark window. The next Qwen4 and an initial llama.cpp attempt saw GPU baseline 14,851–14,853 MiB and were correctly marked `BLOCKED_BASELINE` instead of run on an unclean baseline. ENR eventually released the backend after the blocking prefill returned (~27 min after the T1 timeout) and the GPU returned to clean baseline 501 MiB; the blocked llama.cpp engineering tasks were then re-run cleanly. No service was killed.
- Same inference settings for every engineering model: temperature 0, seed 42, top_p 0.9, top_k 40, repeat_penalty 1.05, task-sized num_ctx 8192 for T1-T6 and 16384 for T7 (initial batch-1 records used 32768; prompts fit both and no output truncation resulted from context size; later records/reruns use 8192/16384), final output caps T1=1400, T2=3600, T3=2000, T4=3600, T5=3000, T6=3000, T7=1600 tokens; Ollama `think=false` only when the model advertises thinking capability (to keep deterministic engineering output). ENR uses identical chat parameters; llama.cpp uses explicit CPU `-ngl 0` with 32 threads, temp 0, seed 42, same task-sized context budget. Any record generated at an earlier smaller cap that ended with `done_reason=length` was re-run at the final cap; superseded records remain in raw evidence and are ignored by evaluator only when prompt hash/budget superseded.
- Experimental noise controls: all prompts/snapshot/tests identical; per-test cleanup; single model resident at a time; GPU peak sampled at 0.25 s; no downloads, no model conversion, no runtime switching; all failures/timeouts recorded as unverified.

## 3. Engineering task suite (same prompts for all models)

| Task | Category | Prompt chars | Prompt SHA-256 | Automated verification | Max points | Output cap |
|---|---|---:|---|---|---:|---:|
| T1_repo_understanding | repository_understanding | 17202 | `29ce09638f39c8b06d4a4d93030065baf19323311f2a028108f5aa5733ef6262` | number-keyword checks against real AGENTS/ARCHITECTURE excerpts | 10 | 1400 |
| T2_debugging | debugging | 9077 | `12129c5f746c8fae0e657a060a165f651c21da2a920b75da15c2f957baeab622` | Java 25 compile + JUnit acceptance test (7 tests) on real CognitiveStateEngine class | 10 | 3600 |
| T3_java_implementation | java_implementation | 3527 | `23b75675fd1e795bc5f92ef953142eae8e21c3144256779b3b0dc7911ab8fd77` | Java 25 compile + JUnit acceptance test (5 tests) on real SchemaValidator class | 10 | 2000 |
| T4_architecture_preservation | architecture_preservation | 9009 | `525c1cb56bf70c2072b77a660b9f79484e30600eebb48db2151c6b4c7db0c324` | Java 25 compile + JUnit acceptance test (7 tests) + architecture violation scan | 10 | 3600 |
| T5_test_engineering | test_engineering | 4754 | `0b5e0de8a6985f3ac2c1d1d8dccd9da8e0ee1bf201e2ad03c059af8654ed5829` | compile/pass JUnit4 test class on real CognitiveBudget + 7 mutation-kill checks | 10 | 3000 |
| T6_autonomous_engineering | autonomous_engineering | 4687 | `7312160bfa4768351f7a552776f7990e6dd3e3910f0855b07709a53ade55e0a1` | compile/test fixed CognitiveBudget + regression test + mutated-fixture kill check | 10 | 3000 |
| T7_long_context | long_context | 49431 | `16ae90910033d303cb62eac67a869edcbe1f4e753548b07710e54d5ce301c934` | 10 cross-file answer checks over ~49k-char real snapshot context | 10 | 1600 |

**Scoring model (maximum 100):** Engineering 70 = sum of the 7 tasks (10 each; partial credit only for independently verified acceptance/mutation checks); Operational 20 = availability/load/generation 8 + verified decode performance 6 + resource cleanup/fit 3 + runtime stability 3; Instruction/context 10 = output-format compliance 4 + instruction/adherence 3 (architecture violations deducted) + long-context quality 3. Mandatory penalties (recorded per model and subtracted from base score): cleanup failure 5/test, architecture violation 1.5/incident, engineering generation failure/missing task 0.5/task, failed runtime representation 0.5/engine attempt, effective CPU fallback/explicit fallback reason 1.0. Unverified tasks score 0 and are never counted as successful.

## 4. Ranked comparison — fully engineering-benchmarked models (7/7 tasks executed)

Sorted descending by total score. `Runtime` is the best successful verified runtime used for daily-use evaluation; `EVO` is the independent verification state.

| Rank | Model | Family | Runtime (best verified) | Eng /70 | Oper /20 | Instr/Ctx /10 | Penalties | Total /100 | Tasks PASS/PARTIAL/FAIL | EVO verification |
|---:|---|---|---|---:|---:|---:|---:|---:|---|---|
| 1 | **qwen3.8** — Qwen3.8 27.3B Q4_K_M | Qwen35 | ollama:qwen3.8-32k:latest (7.48 t/s) | 70.00 | 14.50 | 10.00 | -0.50 | **94.00** | 7/0/0 | `FULL` |
| 2 | **qwen3-coder-next** — Qwen3-Coder-Next 79.7B Q8_0 | Qwen-Coder | ollama:qwen3-coder-next:q8_0 (14.26 t/s) | 68.00 | 15.50 | 10.00 | -0.50 | **93.00** | 6/1/0 | `PARTIAL_JAVA_VERIFIED` |
| 3 | **qwen3-coder-30b** — Qwen3-Coder-30B-A3B Q4_K_M | Qwen-Coder | ollama:qwen3-coder:30b (61.57 t/s) | 61.40 | 17.50 | 10.00 | -0.50 | **88.40** | 4/2/1 | `PARTIAL_JAVA_VERIFIED` |
| 4 | **deepseek-coder-v2** — DeepSeek-Coder-V2-Lite-Instruct 15.7B Q4_K_M | DeepSeek | ollama:deepseek-coder-v2:16b-lite-instruct-q4_K_M (213.90 t/s) | 56.47 | 20.00 | 10.00 | -0.00 | **86.47** | 3/3/1 | `PARTIAL_JAVA_VERIFIED` |
| 5 | **nemotron-3.5** — Nemotron-3.5-Lightning 32.9B Q4_K_M | Nemotron | ollama:nemotron-3.5-lightning:latest (20.56 t/s) | 58.57 | 17.50 | 9.43 | -0.00 | **85.50** | 5/1/1 | `PARTIAL_JAVA_VERIFIED` |
| 6 | **mimo** — MiMo-V2.6-Distill-Qwen-9B-heretic Q8_0 | MiMo | ollama:mimo-oracle:latest (71.32 t/s) | 55.57 | 18.50 | 9.70 | -0.00 | **83.77** | 3/3/1 | `PARTIAL_JAVA_VERIFIED` |
| 7 | **llama3.1-8b** — Llama-3.1-8B Q4_K_M (legacy artifact) | Llama | enr:llama3.1:8b (138.82 t/s) | 49.97 | 19.50 | 10.00 | -0.00 | **79.47** | 3/2/2 | `PARTIAL_JAVA_VERIFIED` |
| 8 | **qwen3-14b** — Qwen3-14B Q4_K_M | Qwen | ollama:hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M (77.46 t/s) | 48.50 | 18.50 | 10.00 | -0.00 | **77.00** | 4/1/2 | `PARTIAL_JAVA_VERIFIED` |
| 9 | **llama3.2-3b** — Llama-3.2-3B-Instruct Q4_K_M | Llama | enr:llama3.2:3b (281.82 t/s) | 33.71 | 20.00 | 10.00 | -0.00 | **63.71** | 1/4/2 | `PARTIAL` |
| 10 | **deepseek-r1-7b** — DeepSeek-R1-Distill-Qwen-7B Q4_K_M (legacy artifact) | DeepSeek | enr:deepseek-r1:7b (154.40 t/s) | 12.25 | 20.00 | 7.63 | -0.00 | **39.88** | 0/2/5 | `PARTIAL` |

## 5. Runtime-only, partial, incomplete and unavailable models (separate from full ranking)

### 5.1 Partially engineering-tested models
| Model | Runtime best | Tasks completed | Eng points (available) | Oper /20 | Instr/Ctx /10 | Penalties | Total (not full-suite comparable) | EVO verification |
|---|---|---:|---:|---:|---:|---:|---:|---|
| **deepseek-r1-distill-3b** — DeepSeek-R1-Distill-Llama-3B Q5_K_M | llamacpp:DeepSeek-R1-Distill-Llama-3B.Q5_K_M | 1/7 verified (1 attempted) | 8.33 | 14.00 | 7.00 | -3.00 | 26.33 | `PARTIAL` |
| **qwen3-8b** — Qwen3-8B Q2_K | llamacpp:Qwen3-8B.Q2_K | 2/7 verified (2 attempted) | 3.50 | 14.00 | 5.00 | -2.50 | 20.00 | `PARTIAL` |
| **deepseek-coder-1.3b-q4** — DeepSeek-Coder-1.3B-Instruct Q4_K_M | llamacpp:deepseek-coder-1.3b-instruct.Q4_K_M | 2/7 verified (2 attempted) | 0.00 | 15.00 | 7.00 | -2.50 | 19.50 | `PARTIAL` |
| **deepseek-moe-16b** — DeepSeek-MoE-16B-Base Q2_K | llamacpp:deepseek-moe-16b-base-q2_k | 1/7 verified (1 attempted) | 1.50 | 15.00 | 2.00 | -3.00 | 15.50 | `PARTIAL` |
| **qwen4-enr** — Qwen4-56B Q4_K_M (qwen4.gguf) | enr:qwen4 | 0/7 verified (2 attempted) | 0.00 | 15.50 | 2.00 | -4.00 | 13.50 | `PARTIAL` |

Note: partial rows include models whose later attempts were `BLOCKED_BASELINE` after the Qwen4 ENR deferred-unload incident (see limitations); blocked records are not counted as verified tasks.

### 5.2 Runtime benchmarked, engineering tasks NOT TESTED (priority/duration/scope limitations)
| Model | Family | Best runtime | Decode t/s | Peak VRAM MiB | Operational /20 | Runtime states | Engineering status |
|---|---|---|---:|---:|---:|---|---|
| **smollm-135m** — SmolLM-135M Q4_0 | SmolLM | ollama:smollm:135m | 719.10 | 679 | 20.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **qwen2.5-0.5b** — Qwen2.5-0.5B-Instruct Q4_K_M | Qwen | llamacpp:qwen2.5-0.5b-instruct-q4_k_m | 25.70 | 499 | 16.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **qwen3-0.6b** — Qwen3-0.6B Q4_K_M | Qwen | llamacpp:Qwen3-0.6B-Q4_K_M | 29.70 | 499 | 16.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **deepseek-coder-1.3b-q5** — DeepSeek-Coder-1.3B-Instruct Q5_K_M | DeepSeek | llamacpp:deepseek-coder-1.3b-instruct.Q5_K_M | 10.90 | 499 | 15.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **qwen2.5-1.5b** — Qwen2.5-1.5B-Instruct Q4_K_M | Qwen | llamacpp:Qwen2.5-1.5B-Instruct-Q4_K_M | 15.30 | 499 | 15.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **deepseek-coder-6.7b-instruct** — DeepSeek-Coder-6.7B-Instruct Q4_K_M | DeepSeek | llamacpp:deepseek-coder-6.7b-instruct.Q4_K_M | 4.40 | 499 | 14.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **gemma-3-12b** — Gemma-3-12B-IT Q4_K_M | Gemma | llamacpp:gemma-3-12b-it-Q4_K_M | 2.40 | 499 | 14.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **minitron-4b-q4** — Minitron-4B-Base Q4_K_M | Nemotron | llamacpp:Minitron-4B-Base-Q4_K_M | 6.30 | 501 | 14.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **nemotron-h-8b** — Nemotron-H-8B-Reasoning-128K Q2_K | Nemotron | llamacpp:nvidia_Nemotron-H-8B-Reasoning-128K-Q2_K | 5.00 | 499 | 14.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **deepseek-coder-6.7b** — DeepSeek-Coder-6.7B Q4_0 (legacy artifact) | DeepSeek | enr:deepseek-coder:6.7b | 1.08 | 621 | 13.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |
| **llama3-8b** — Llama-3-8B Q4_0 (legacy artifact) | Llama | enr:llama3:8b | 0.99 | 943 | 13.00 | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | NOT TESTED (runtime evidence only; no EVO task claim) |

### 5.3 Unavailable / failed runtime models (no engineering score)
| Model | Family | Artifact SHA-256 | Runtime failure / unavailability reason | States |
|---|---|---|---|---|
| **artifact-28a89b4d** — Phi-3-mini-4k-instruct-Q4_K_M.gguf | Phi3 | `28a89b4ddb5766355f24e362ae4078b4c35b9ca9568df5fc9e6d9aeee4dee834` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-32435666** — phi-2.Q4_K_M.gguf | Phi2 | `324356668fa5ba9f4135de348447bb2bbe2467eaa1b8fcfb53719de62fbd2499` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-6f96e579** — Minitron-4B-Base-Q2_K.gguf | Nemotron | `6f96e5793cf21d4d40f28f14b4dfc3a74f005f72ea50908833414e72f7fe943d` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-7ec957ac** — gemma-2b-it.Q2_K.gguf | Gemma | `7ec957ac58fecffb2a136e246bc9de8bbb3fcbc5dc9b485d01408e34f84e8d21` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-8a83c7fb** — Phi-3-mini-4k-instruct-q4.gguf | Phi3 | `8a83c7fb9049a9b2e92266fa7ad04933bb53aa1e85136b7b30f1b8000ff2edef` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-af07a221** — phi-2.Q2_K.gguf | Phi2 | `af07a221ea51d3be7eabdc5fb9564a4c2af6cf8d6d277016ba2e86c5b4fef17f` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-b1baabd6** — gemma-3-270m-it-Q4_K_M.gguf | Gemma3 | `b1baabd6b729e4041822220d3e648e00d99cac5df86b10dffb77bcccf0688e39` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-d156a515** — gemma-3-270m-it-Q8_0.gguf | Gemma3 | `d156a5159f2f79c1b1d53c7c1cc20f1ff28ab8d00f17a292620aad13399b9698` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-e0aee850** — gemma-2-2b-it-Q4_K_M.gguf | Gemma2 | `e0aee85060f168f0f2d8473d7ea41ce2f3230c1bc1374847505ea599288a7787` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **artifact-f551e329** — gemma-2b-it.Q4_K_M.gguf | Gemma | `f551e32944bb95f79ff69f45271cb4f885b75b4b933dd547c69ba013688133ff` | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. | ARTIFACT_DISCOVERED |
| **deepseek-coder-33b** — DeepSeek-Coder-33B-Instruct Q4_0 (legacy artifact) | DeepSeek | `065b9a7416ba28634cd4efc2cd3024d4755731c1275dc0286b81b01793185fbb` | enr:deepseek-coder:33b-instruct: timed out | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED |
| **deepseek-r1-32b** — DeepSeek-R1-32B Q4_K_M (legacy artifact) | DeepSeek | `6150cb382311b69f09cc0f9a1b69fc029cbd742b66bb8ec531aa5ecf5c613e93` | enr:DeepSeek-R1:32b: {"error":{"code":"START_FAILED","message":"Device allocation failed: cuMemAlloc failed: 2"}} | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED |
| **deepseek-r1-70b** — DeepSeek-R1-70B Q4_K_M (legacy artifact) | DeepSeek | `4cd576d9aa16961244012223abf01445567b061f1814b57dfef699e4cf8df339` | enr:DeepSeek-R1:70b: start request timed out after 420.0347s; no model became loaded; ENR catalog loaded list empty after timeout | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED |
| **qwen4-35b-a3b** — Qwen4-35B-A3B BF16 | Qwen4 | `395c2816afa6350a6ad980d892c562912962d59c3057bde68c186536ead23bf1` | enr:Qwen4-35B-A3B-BF16-00001-of-00003: {"error":{"code":"START_FAILED","message":"Qwen4 QSA layer 23 is missing indexer tensor blk.23.indexer.q_proj.weight"}} | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED |

## 6. Runtime performance matrix (all measured engine representations)

| Engine | Model / representation | Status | Load/elapsed s | Prefill t/s | Decode t/s | TTFT s/ms | Peak VRAM MiB | Cleanup | Error / fallback note |
|---|---|---|---:|---:|---:|---:|---:|---|---|
| Ollama | `deepseek-coder-v2:16b-lite-instruct-q4_K_M` | GENERATION_VERIFIED | 4.34 | 5098.04 | 213.90 | 0.04 | 11631 | True |  |
| Ollama | `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M` | GENERATION_VERIFIED | 4.37 | 2043.80 | 77.46 | 0.04 | 9487 | True |  |
| Ollama | `llama3.2:3b` | GENERATION_VERIFIED | 2.98 | 8571.43 | 213.48 | 0.03 | 2979 | True |  |
| Ollama | `mimo-oracle:latest` | GENERATION_VERIFIED | 5.60 | 400.00 | 71.32 | 0.11 | 8873 | True |  |
| Ollama | `nemotron-3.5-lightning:latest` | GENERATION_VERIFIED | 17.77 | 245.44 | 20.56 | 0.19 | 14905 | True |  |
| Ollama | `qwen3-coder-30b-128k:latest` | GENERATION_VERIFIED | 7.99 | 1354.17 | 43.96 | 0.04 | 14855 | True |  |
| Ollama | `qwen3-coder-30b-16k:latest` | GENERATION_VERIFIED | 8.52 | 1326.53 | 38.48 | 0.04 | 14855 | True |  |
| Ollama | `qwen3-coder-30b-32k:latest` | GENERATION_VERIFIED | 7.98 | 1354.17 | 61.05 | 0.04 | 14855 | True |  |
| Ollama | `qwen3-coder-30b-64k:latest` | GENERATION_VERIFIED | 7.72 | 1460.67 | 59.73 | 0.03 | 14855 | True |  |
| Ollama | `qwen3-coder-30b-8k:latest` | GENERATION_VERIFIED | 7.78 | 1181.82 | 54.02 | 0.04 | 14855 | True |  |
| Ollama | `qwen3-coder-30b-96k:latest` | GENERATION_VERIFIED | 7.79 | 1452.51 | 52.65 | 0.03 | 14855 | True |  |
| Ollama | `qwen3-coder-next:32k` | GENERATION_VERIFIED | 57.13 | 103.05 | 10.97 | 0.32 | 14493 | True |  |
| Ollama | `qwen3-coder-next:q8_0` | GENERATION_VERIFIED | 51.56 | 83.07 | 14.26 | 0.38 | 14493 | True |  |
| Ollama | `qwen3-coder:30b` | GENERATION_VERIFIED | 8.03 | 1413.04 | 61.57 | 0.04 | 14855 | True |  |
| Ollama | `qwen3.8-16k:latest` | GENERATION_VERIFIED | 8.60 | 68.38 | 7.22 | 0.59 | 14951 | True |  |
| Ollama | `qwen3.8-24k:latest` | GENERATION_VERIFIED | 8.52 | 45.37 | 7.04 | 0.82 | 14951 | True |  |
| Ollama | `qwen3.8-32k:latest` | GENERATION_VERIFIED | 8.62 | 59.31 | 7.48 | 0.63 | 14951 | True |  |
| Ollama | `qwen3.8-64k:latest` | GENERATION_VERIFIED | 9.07 | 68.54 | 7.12 | 0.57 | 14951 | True |  |
| Ollama | `qwen3.8-8k:latest` | GENERATION_VERIFIED | 8.58 | 69.12 | 6.99 | 0.57 | 14951 | True |  |
| Ollama | `qwen3.8:latest` | GENERATION_VERIFIED | 8.20 | 67.34 | 7.33 | 0.58 | 14951 | True |  |
| Ollama | `qwen4-oracle:latest` | LOAD_OR_GENERATION_FAILED | — | — | — | — | 499 | True | {"error":"llama-server process has terminated: exit status 1: error loading model: error loading model vocabulary: unknown pre-tokenizer type: 'qwen4'\nerror loading model: error loading model vocabul |
| Ollama | `smollm:135m` | GENERATION_VERIFIED | 1.67 | 16875.00 | 719.10 | 0.01 | 679 | True |  |
| ENR native | `DeepSeek-R1:32b` | LOAD_FAILED | 29.56 | — | — | — | 14975 | True | {"error":{"code":"START_FAILED","message":"Device allocation failed: cuMemAlloc failed: 2"}} |
| ENR native | `DeepSeek-R1:70b` | LOAD_FAILED | — | — | — | — | 499 | True | start request timed out after 420.0347s; no model became loaded; ENR catalog loaded list empty after timeout |
| ENR native | `MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0` | GENERATION_VERIFIED | 0.39 | 86.94 | 54.81 | 0.30 | 8901 | True |  |
| ENR native | `Qwen-Qwen3-14B-GGUF:Q4_K_M` | GENERATION_VERIFIED | 14.16 | 621.69 | 76.99 | 0.04 | 9437 | True |  |
| ENR native | `Qwen4-35B-A3B-BF16-00001-of-00003` | LOAD_FAILED | 0.24 | — | — | — | 499 | True | {"error":{"code":"START_FAILED","message":"Qwen4 QSA layer 23 is missing indexer tensor blk.23.indexer.q_proj.weight"}} |
| ENR native | `deepseek-coder-v2:16b-lite-instruct-q4_K_M` | GENERATION_VERIFIED | 0.30 | 8.93 | 9.08 | 2.69 | 8689 | True |  |
| ENR native | `deepseek-coder:33b-instruct` | LOAD_OR_GENERATION_FAILED | 18.33 | — | — | — | 691 | True | timed out |
| ENR native | `deepseek-coder:6.7b` | GENERATION_VERIFIED | 4.15 | 2.71 | 1.08 | 9.58 | 621 | True | fallback=unsupported quantized weights (token_embd.weight) |
| ENR native | `deepseek-r1:7b` | GENERATION_VERIFIED | 6.82 | 838.89 | 154.40 | 0.03 | 5179 | True |  |
| ENR native | `llama3.1:8b` | GENERATION_VERIFIED | 7.78 | 1436.97 | 138.82 | 0.03 | 5433 | True |  |
| ENR native | `llama3.2:3b` | GENERATION_VERIFIED | 2.01 | 2379.91 | 281.82 | 0.02 | 2583 | True |  |
| ENR native | `llama3:8b` | GENERATION_VERIFIED | 5.03 | 2.73 | 0.99 | 15.36 | 943 | True | fallback=unsupported quantized weights (token_embd.weight) |
| ENR native | `nemotron-3.5-lightning:latest` | GENERATION_VERIFIED | 0.46 | 2.53 | 1.84 | 11.07 | 6739 | True |  |
| ENR native | `qwen3-coder-next:q8_0` | LOAD_OR_GENERATION_FAILED | 1.62 | — | — | — | 501 | True | {"content":"","model":"qwen3-coder-next:q8_0","local":true,"finish_reason":"error","prompt_tokens":26,"completion_tokens":0,"elapsed_ms":488,"provider_latency_ms":488,"tokenization_ms":0.253297,"prefill_ms":0,"decode_ms":0,"ttft_ms":0.25329 |
| ENR native | `qwen3-coder:30b` | LOAD_FAILED | 0.00 | — | — | — | 499 | True | {"error":{"code":"START_FAILED","message":"ENR native model 'qwen3-coder:30b' is not executable by the native engine: No architecture adapter registered for family 'qwen3moe'"}} |
| ENR native | `qwen3.8:latest` | LOAD_FAILED | 0.20 | — | — | — | 499 | True | {"error":{"code":"START_FAILED","message":"d_model (5120) not divisible by num_heads (24)"}} |
| ENR native | `qwen4` | GENERATION_VERIFIED | 0.49 | 10.04 | 11.02 | 4.18 | 14855 | True |  |
| llama.cpp CPU explicit | `DeepSeek-R1-Distill-Llama-3B.Q5_K_M` | GENERATION_VERIFIED | 12.57 | 68.70 | 6.40 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `Minitron-4B-Base-Q4_K_M` | GENERATION_VERIFIED | 14.92 | 120.00 | 6.30 | — | 501 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `Qwen2.5-1.5B-Instruct-Q4_K_M` | GENERATION_VERIFIED | 6.79 | 174.60 | 15.30 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `Qwen3-0.6B-Q4_K_M` | GENERATION_VERIFIED | 3.98 | 365.00 | 29.70 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `Qwen3-8B.Q2_K` | GENERATION_VERIFIED | 15.55 | 43.70 | 5.30 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `deepseek-coder-1.3b-instruct.Q4_K_M` | GENERATION_VERIFIED | 6.60 | 209.60 | 16.00 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `deepseek-coder-1.3b-instruct.Q5_K_M` | GENERATION_VERIFIED | 4.97 | 159.90 | 10.90 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `deepseek-coder-6.7b-instruct.Q4_K_M` | GENERATION_VERIFIED | 25.89 | 63.20 | 4.40 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `deepseek-moe-16b-base-q2_k` | GENERATION_VERIFIED | 13.84 | 76.20 | 11.30 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `gemma-3-12b-it-Q4_K_M` | GENERATION_VERIFIED | 45.28 | 18.30 | 2.40 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `llama3.2-3b` | GENERATION_VERIFIED | 13.60 | 114.30 | 7.00 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `nvidia_Nemotron-H-8B-Reasoning-128K-Q2_K` | GENERATION_VERIFIED | 16.72 | 23.30 | 5.00 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |
| llama.cpp CPU explicit | `qwen2.5-0.5b-instruct-q4_k_m` | GENERATION_VERIFIED | 3.81 | 219.50 | 25.70 | — | 499 | True | explicit CPU-only build; -ngl 0; no CUDA backend library |

## 7. Runtime and architecture findings

- **Qwen4:** Ollama fails for both `qwen4-oracle:latest` and ENR-mediated Ollama-derived representations with exact error `error loading model vocabulary: unknown pre-tokenizer type: 'qwen4'` (HTTP 500). ENR native loads `qwen4.gguf` on `backend: cuda` (`execution_path: cuda`) with observed 14,855 MiB peak GPU and generates; performance is slow (warm ~11 tps). `Qwen4-35B-A3B-BF16-00001-of-00003` fails ENR load with `Qwen4 QSA layer 23 is missing indexer tensor blk.23.indexer.q_proj.weight`.
- **Qwen3-Coder 30B:** Ollama loads and generates with GPU/hybrid offload (warm ~49–53 tps; observed 14,855 MiB peak). ENR native rejects it with `No architecture adapter registered for family 'qwen3moe'`.
- **Qwen3-Coder-Next 79.7B Q8_0:** Ollama loads/generates with hybrid offload (cold load ~52–57 s, warm decode ~8–9 tps; observed 14,493–14,905 MiB of 16 GiB VRAM plus CPU; peak RSS host). ENR native load claims success but generation fails `Missing tensor: blk.0.ssm_alpha.weight`.
- **Qwen3.8:** Ollama loads/generates hybrid (warm ~6–7 tps? measured cold 18.5–28.6 s; decode 64 tokens in ~6–9 s ≈ 7–10 tps; observed 14,947–14,951 MiB peak). ENR native fails load `d_model (5120) not divisible by num_heads (24)`.
- **MiMo / Qwen3-14B / Llama-3.2-3B:** Both Ollama and ENR native CUDA/fused paths verified; ENR Llama-3.2-3B is notably fast (~282 tps warm decode).
- **DeepSeek-Coder-V2 16B:** Ollama fast (~200 tps decode, 11,631 MiB peak); ENR native backend cuda is much slower (~9 tps) with 8,689 MiB peak. Use Ollama for daily work; ENR path requires investigation.
- **Legacy Ollama-store artifacts:** ENR native loads DeepSeek-R1-7B Q4_K_M (fused CUDA, ~154 tps) and Llama-3.1-8B Q4_K_M (fused CUDA, ~139 tps) even though running Ollama API does not serve those legacy names. DeepSeek-Coder-6.7B Q4_0 and Llama-3-8B Q4_0 load with explicit `fused_fallback_reason: unsupported quantized weights (token_embd.weight)` and run effective CPU at ~1 tps. DeepSeek-Coder-33B Q4_0 load succeeds but generation timed out; DeepSeek-R1-32B fails `cuMemAlloc failed: 2`; DeepSeek-R1-70B start timed out after 420 s.
- **llama.cpp local build:** CPU-only (`libggml-cpu` only; `warning: no usable GPU found`); all 12 selected local GGUF artifacts generated under explicit CPU (`-ngl 0`, 32 threads) with 0 GPU allocation and no leftover processes. No silent CUDA fallback was possible or claimed; performance ranged 2.4–29.7 tps decode (Gemma-3-12B Q4_K_M lowest at 2.4 tps; Qwen3-0.6B highest at 29.7 tps).
- **Context variants:** All Ollama context-variant aliases share identical artifact hashes and produced consistent runtime metrics; only canonical model used for engineering tasks, avoiding double counting. Variant names differ in stored `num_ctx`/parameters; see matrix section 6.

## 8. Mandatory penalties and integrity checks

- Every benchmark test recorded cleanup (`ollama ps` empty, ENR loaded empty, GPU peak return, no llama.cpp process left) when successful; no cleanup failure was observed in measured records.
- Engineering tasks were run sequentially with cleanup before each task; failed generations/timeouts are recorded as `GENERATION_FAILED`/`NOT_VERIFIED` and never counted as PASS.
- Architecture preservation task T4 explicitly scans model output for redefined enums or added Manager/Engine/Registry classes; any violation is reflected in score and penalty list.
- CPU-only llama.cpp results are explicitly flagged and never reported as CUDA; ENR `fused_fallback_reason` is preserved verbatim. No hidden fallback is accepted as CUDA verification.
- Raw evidence and exact failure text are preserved in `EVO_LLM_RAW_RESULTS.jsonl` and `/tmp/opencode/evo-llm-bench/` response/request files; generated code/test sources for every engineering run remain in `/tmp/opencode/evo-llm-bench/eng_tasks/responses/`.

## 9. Verification limitations and manual verification

- T1/T7 are automated keyword/context checks against real excerpts; they are evaluation evidence, not compiled build proof.
- Java tasks T2–T6 run real `javac` (Java 25) and JUnit 4 against real Evolution controller classes and acceptance tests; they do not run the full Tycho Maven reactor or full Evolution RCP UI. A model that passes T2–T6 is EVO-task verified only within this independent acceptance harness; no production source was modified.
- Engineering suite was not run on every runtime-available low-priority artifact; partial/unavailable/untested rows are explicitly separated. Runtime benchmarks cover all prioritized artifacts and the executed llama.cpp set.
- ENR Qwen4 long-prompt engineering T1 hit the 900 s client timeout while ENR's blocking native prefill continued; ENR logged `backend close deferred to active generation`, and `/api/v1/inference/cancel` accepted the session cancel but prefill did not return until ~27 min after timeout. No ENR service kill was attempted (user service). During that window the next Qwen4 T2 and an initial llama.cpp attempt were marked `BLOCKED_BASELINE` rather than executed on an unclean GPU baseline; after ENR released the backend and GPU returned to 501 MiB, the selected llama.cpp CPU engineering subset was re-run cleanly. Remaining Qwen4 long-prompt tasks were not re-attempted due excessive blocking prefill time.
- Manual verification commands (reproducible):
```bash
# Rebuild acceptance tests and run a model evaluation summary from preserved harness
cd /tmp/opencode/evo-llm-bench/eng_tasks
source cp.env
$JAVA -cp "$BASECP:acceptance_classes" org.junit.runner.JUnitCore eu.kalafatic.evolution.controller.orchestration.cognitive.CognitiveStateEngineAcceptanceTest
$JAVA -cp "$BASECP:acceptance_classes" org.junit.runner.JUnitCore eu.kalafatic.evolution.controller.parsers.structured.SchemaValidatorAcceptanceTest
$JAVA -cp "$BASECP:acceptance_classes" org.junit.runner.JUnitCore eu.kalafatic.evolution.controller.orchestration.cognitive.loop.CognitiveBudgetAcceptanceTest
python3 evaluate_engineering.py
```

**Final status:** Runtime: VERIFIED for measured representations; Engineering: fully benchmarked subset verified by Java 25 compile/JUnit where PASS; Unavailable/incomplete models explicitly separated above; EVO-VERIFIED only as stated per task in section 4/TASK_RESULTS.
