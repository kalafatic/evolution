# EVO LLM TASK RESULTS

**Generated:** 2026-12-23T14:38:42+0100  
**Repository:** `/home/petr/git/evolution-221126`  
**Snapshot:** `/tmp/opencode/evo-llm-bench/snapshot/evolution` — tree SHA-256 `d780f15ea39af227173fb670daba46172667020055e721bc0c22f2978e2260b1`  

## 1. Task definitions and independent acceptance harness

All models received identical prompt files in `/tmp/opencode/evo-llm-bench/eng_tasks/prompts/`; prompt SHA-256 and character length are recorded per task. Generated Java code/tests were written to isolated directories, compiled with `/usr/lib/jvm/java-25-openjdk-amd64/bin/javac`, and executed with JUnit 4 (`JUnitCore`) against real Evolution controller classes from the snapshot build and acceptance tests under `/tmp/opencode/evo-llm-bench/eng_tasks/tests/`.

| Task | Prompt file | Prompt SHA-256 | Max points | Acceptance test / verification |
|---|---|---|---:|---|
| T1_repo_understanding | `/tmp/opencode/evo-llm-bench/eng_tasks/prompts/T1_repo_understanding.txt` | `29ce09638f39c8b06d4a4d93030065baf19323311f2a028108f5aa5733ef6262` | 10 | keyword/context checks |
| T2_debugging | `/tmp/opencode/evo-llm-bench/eng_tasks/prompts/T2_debugging.txt` | `12129c5f746c8fae0e657a060a165f651c21da2a920b75da15c2f957baeab622` | 10 | eu.kalafatic.evolution.controller.orchestration.cognitive.CognitiveStateEngineAcceptanceTest |
| T3_java_implementation | `/tmp/opencode/evo-llm-bench/eng_tasks/prompts/T3_java_implementation.txt` | `23b75675fd1e795bc5f92ef953142eae8e21c3144256779b3b0dc7911ab8fd77` | 10 | eu.kalafatic.evolution.controller.parsers.structured.SchemaValidatorAcceptanceTest |
| T4_architecture_preservation | `/tmp/opencode/evo-llm-bench/eng_tasks/prompts/T4_architecture_preservation.txt` | `525c1cb56bf70c2072b77a660b9f79484e30600eebb48db2151c6b4c7db0c324` | 10 | eu.kalafatic.evolution.controller.orchestration.cognitive.CognitiveStateEngineAcceptanceTest |
| T5_test_engineering | `/tmp/opencode/evo-llm-bench/eng_tasks/prompts/T5_test_engineering.txt` | `0b5e0de8a6985f3ac2c1d1d8dccd9da8e0ee1bf201e2ad03c059af8654ed5829` | 10 | compile/JUnit/mutation checks |
| T6_autonomous_engineering | `/tmp/opencode/evo-llm-bench/eng_tasks/prompts/T6_autonomous_engineering.txt` | `7312160bfa4768351f7a552776f7990e6dd3e3910f0855b07709a53ade55e0a1` | 10 | compile/JUnit/mutation checks |
| T7_long_context | `/tmp/opencode/evo-llm-bench/eng_tasks/prompts/T7_long_context.txt` | `16ae90910033d303cb62eac67a869edcbe1f4e753548b07710e54d5ce301c934` | 10 | keyword/context checks |

## 2. Per-model task result matrix

| Model | Runtime | T1_repo_understanding (10) | T2_debugging (10) | T3_java_implementation (10) | T4_architecture_preservation (10) | T5_test_engineering (10) | T6_autonomous_engineering (10) | T7_long_context (10) | Total Eng /70 | Tasks PASS | Instr/Ctx /10 | Penalties |
|---|---|---|---|---|---|---|---|---|---|---:|---|---:|---:|
| **qwen3.8** | ollama:qwen3.8-32k:latest | PASS 10.0 | PASS 10.0 | PASS 10.0 | PASS 10.0 | PASS 10.0 | PASS 10.0 | PASS 10.0 | 70.00 | 7/7 | 10.00 | -0.50 |
| **qwen3-coder-next** | ollama:qwen3-coder-next:q8_0 | PASS 10.0 | PASS 10.0 | PASS 10.0 | PASS 10.0 | PASS 10.0 | PARTIAL 8.0 | PASS 10.0 | 68.00 | 6/7 | 10.00 | -0.50 |
| **qwen3-coder-30b** | ollama:qwen3-coder:30b | PARTIAL 9.83 | PARTIAL 8.57 | PASS 10.0 | PASS 10.0 | FAIL 3.0 | PASS 10.0 | PASS 10.0 | 61.40 | 4/7 | 10.00 | -0.50 |
| **deepseek-coder-v2** | ollama:deepseek-coder-v2:16b-lite-instruct-q4_K_M | PARTIAL 9.83 | PARTIAL 7.14 | PASS 10.0 | PASS 10.0 | FAIL 3.0 | PARTIAL 6.5 | PASS 10.0 | 56.47 | 3/7 | 10.00 | -0.00 |
| **nemotron-3.5** | ollama:nemotron-3.5-lightning:latest | PASS 10.0 | PARTIAL 8.57 | PASS 10.0 | PASS 10.0 | PASS 10.0 | FAIL 0 | PASS 10.0 | 58.57 | 5/7 | 9.43 | -0.00 |
| **mimo** | ollama:mimo-oracle:latest | PASS 10.0 | PARTIAL 8.57 | PASS 10.0 | PASS 10.0 | FAIL 0 | PARTIAL 8.0 | PARTIAL 9.0 | 55.57 | 3/7 | 9.70 | -0.00 |
| **llama3.1-8b** | enr:llama3.1:8b | PARTIAL 9.83 | PARTIAL 7.14 | PASS 10.0 | PASS 10.0 | FAIL 3.0 | FAIL 0.0 | PASS 10.0 | 49.97 | 3/7 | 10.00 | -0.00 |
| **qwen3-14b** | ollama:hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M | PASS 10.0 | FAIL 0 | PASS 10.0 | PASS 10.0 | FAIL 0 | PARTIAL 8.5 | PASS 10.0 | 48.50 | 4/7 | 10.00 | -0.00 |
| **llama3.2-3b** | enr:llama3.2:3b | PARTIAL 8.0 | PARTIAL 5.71 | PARTIAL 8.0 | FAIL 0 | FAIL 0 | PARTIAL 2.0 | PASS 10.0 | 33.71 | 1/7 | 10.00 | -0.00 |
| **deepseek-r1-7b** | enr:deepseek-r1:7b | PARTIAL 8.25 | FAIL 0 | FAIL 0 | FAIL 0 | FAIL 0 | FAIL 0 | PARTIAL 4.0 | 12.25 | 0/7 | 7.63 | -0.00 |
| **deepseek-r1-distill-3b** | llamacpp:DeepSeek-R1-Distill-Llama-3B.Q5_K_M | PARTIAL 8.33 | — | — | — | — | — | — | 8.33 | 0/7 | 7.00 | -3.00 |
| **qwen3-8b** | llamacpp:Qwen3-8B.Q2_K | PARTIAL 3.5 | — | FAIL 0 | — | — | — | — | 3.50 | 0/7 | 5.00 | -2.50 |
| **deepseek-coder-1.3b-q4** | llamacpp:deepseek-coder-1.3b-instruct.Q4_K_M | FAIL 0.0 | — | FAIL 0 | — | — | — | — | 0.00 | 0/7 | 7.00 | -2.50 |
| **deepseek-moe-16b** | llamacpp:deepseek-moe-16b-base-q2_k | PARTIAL 1.5 | — | — | — | — | — | — | 1.50 | 0/7 | 2.00 | -3.00 |
| **qwen4-enr** | enr:qwen4 | NOT_VERIFIED 0 | NOT_VERIFIED 0 | — | — | — | — | — | 0.00 | 0/7 | 2.00 | -4.00 |

## 3. Detailed verification evidence per model and task

### qwen3.8 — Qwen3.8 27.3B Q4_K_M
- Engineering total: 70.00/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 5/5; instruction/context: 10.00/10; operational: 14.50/20; penalties: -0.50; EVO verification level: `FULL`.
  - **T1_repo_understanding** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=38.11s; response=564 chars. checks_passed=10/10; missing/partial=[].
  - **T2_debugging** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=171.84s; response=8090 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=None.
  - **T3_java_implementation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=49.58s; response=2634 chars. compiled=True; tests=5; failures=0; failure_names=[]; violations=None.
  - **T4_architecture_preservation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=161.52s; response=8090 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=[].
  - **T5_test_engineering** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=175.64s; response=6382 chars. mutants_killed=7/7; tests=12; failures=0; reason=JUnit test compiles/passes and mutation-kill evaluation. mutant_detail=M1_iter_gt:KILL, M2_time_gt:KILL, M3_darwin_gt:KILL, M4_noprogress_gt:KILL, M5_modelcalls_gt:KILL, M6_toolops_gt:KILL, M7_default_toolops:KILL.
  - **T6_autonomous_engineering** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=165.02s; response=6264 chars. fixed_acceptance_passed=4/4; test_on_fixed_ok=True; test_kills_mutated_fixture=True; reason=autonomous fix + regression test verification.
  - **T7_long_context** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=51.06s; response=388 chars. checks_passed=10/10; missing/partial=[].

### qwen3-coder-next — Qwen3-Coder-Next 79.7B Q8_0
- Engineering total: 68.00/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 4/5; instruction/context: 10.00/10; operational: 15.50/20; penalties: -0.50; EVO verification level: `PARTIAL_JAVA_VERIFIED`.
  - **T1_repo_understanding** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=112.52s; response=604 chars. checks_passed=10/10; missing/partial=[].
  - **T2_debugging** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=253.29s; response=8905 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=None.
  - **T3_java_implementation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=72.12s; response=2819 chars. compiled=True; tests=5; failures=0; failure_names=[]; violations=None.
  - **T4_architecture_preservation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=225.83s; response=8142 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=[].
  - **T5_test_engineering** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=234.41s; response=6691 chars. mutants_killed=7/7; tests=20; failures=0; reason=JUnit test compiles/passes and mutation-kill evaluation. mutant_detail=M1_iter_gt:KILL, M2_time_gt:KILL, M3_darwin_gt:KILL, M4_noprogress_gt:KILL, M5_modelcalls_gt:KILL, M6_toolops_gt:KILL, M7_default_toolops:KILL.
  - **T6_autonomous_engineering** — PARTIAL 8.0/10; generation=GENERATION_VERIFIED; elapsed=218.72s; response=6903 chars. fixed_acceptance_passed=4/4; test_on_fixed_ok=False; test_kills_mutated_fixture=True; reason=autonomous fix + regression test verification.
  - **T7_long_context** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=139.45s; response=336 chars. checks_passed=10/10; missing/partial=[].

### qwen3-coder-30b — Qwen3-Coder-30B-A3B Q4_K_M
- Engineering total: 61.40/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 3/5; instruction/context: 10.00/10; operational: 17.50/20; penalties: -0.50; EVO verification level: `PARTIAL_JAVA_VERIFIED`.
  - **T1_repo_understanding** — PARTIAL 9.83/10; generation=GENERATION_VERIFIED; elapsed=19.75s; response=606 chars. checks_passed=9/10; missing/partial=['Q6_stack'].
  - **T2_debugging** — PARTIAL 8.57/10; generation=GENERATION_VERIFIED; elapsed=61.64s; response=8076 chars. compiled=True; tests=7; failures=1; failure_names=['testUppercaseGreetingDoesNotEscalateInDarwinMode']; violations=None.
  - **T3_java_implementation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=20.62s; response=2634 chars. compiled=True; tests=5; failures=0; failure_names=[]; violations=None.
  - **T4_architecture_preservation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=59.77s; response=8090 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=[].
  - **T5_test_engineering** — FAIL 3.0/10; generation=GENERATION_VERIFIED; elapsed=40.28s; response=4351 chars. mutants_killed=None/None; tests=6; failures=1; reason=test_failed_on_correct_class.
  - **T6_autonomous_engineering** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=48.99s; response=5910 chars. fixed_acceptance_passed=4/4; test_on_fixed_ok=True; test_kills_mutated_fixture=True; reason=autonomous fix + regression test verification.
  - **T7_long_context** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=26.26s; response=248 chars. checks_passed=10/10; missing/partial=[].

### deepseek-coder-v2 — DeepSeek-Coder-V2-Lite-Instruct 15.7B Q4_K_M
- Engineering total: 56.47/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 2/5; instruction/context: 10.00/10; operational: 20.00/20; penalties: -0.00; EVO verification level: `PARTIAL_JAVA_VERIFIED`.
  - **T1_repo_understanding** — PARTIAL 9.83/10; generation=GENERATION_VERIFIED; elapsed=22.01s; response=577 chars. checks_passed=9/10; missing/partial=['Q6_stack'].
  - **T2_debugging** — PARTIAL 7.14/10; generation=GENERATION_VERIFIED; elapsed=114.54s; response=8076 chars. compiled=True; tests=7; failures=2; failure_names=['testUppercaseGreetingDoesNotEscalateInDarwinMode', 'testEvolutionIntensityBoundaries']; violations=None.
  - **T3_java_implementation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=34.66s; response=2664 chars. compiled=True; tests=5; failures=0; failure_names=[]; violations=None.
  - **T4_architecture_preservation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=113.94s; response=8091 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=[].
  - **T5_test_engineering** — FAIL 3.0/10; generation=GENERATION_VERIFIED; elapsed=47.20s; response=2662 chars. mutants_killed=None/None; tests=4; failures=2; reason=test_failed_on_correct_class.
  - **T6_autonomous_engineering** — PARTIAL 6.5/10; generation=GENERATION_VERIFIED; elapsed=79.15s; response=4975 chars. fixed_acceptance_passed=3/4; test_on_fixed_ok=False; test_kills_mutated_fixture=True; reason=autonomous fix + regression test verification.
  - **T7_long_context** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=46.13s; response=1452 chars. checks_passed=10/10; missing/partial=[].

### nemotron-3.5 — Nemotron-3.5-Lightning 32.9B Q4_K_M
- Engineering total: 58.57/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 3/5; instruction/context: 9.43/10; operational: 17.50/20; penalties: -0.00; EVO verification level: `PARTIAL_JAVA_VERIFIED`.
  - **T1_repo_understanding** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=33.07s; response=609 chars. checks_passed=10/10; missing/partial=[].
  - **T2_debugging** — PARTIAL 8.57/10; generation=GENERATION_VERIFIED; elapsed=96.40s; response=8076 chars. compiled=True; tests=7; failures=1; failure_names=['testUppercaseGreetingDoesNotEscalateInDarwinMode']; violations=None.
  - **T3_java_implementation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=36.70s; response=2804 chars. compiled=True; tests=5; failures=0; failure_names=[]; violations=None.
  - **T4_architecture_preservation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=88.90s; response=8090 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=[].
  - **T5_test_engineering** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=78.26s; response=4623 chars. mutants_killed=7/7; tests=11; failures=0; reason=JUnit test compiles/passes and mutation-kill evaluation. mutant_detail=M1_iter_gt:KILL, M2_time_gt:KILL, M3_darwin_gt:KILL, M4_noprogress_gt:KILL, M5_modelcalls_gt:KILL, M6_toolops_gt:KILL, M7_default_toolops:KILL.
  - **T6_autonomous_engineering** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=76.98s; response=5823 chars. fixed_acceptance_passed=None/None; test_on_fixed_ok=None; test_kills_mutated_fixture=True; reason=missing_fixed_source_or_test.
  - **T7_long_context** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=40.78s; response=416 chars. checks_passed=10/10; missing/partial=[].

### mimo — MiMo-V2.6-Distill-Qwen-9B-heretic Q8_0
- Engineering total: 55.57/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 2/5; instruction/context: 9.70/10; operational: 18.50/20; penalties: -0.00; EVO verification level: `PARTIAL_JAVA_VERIFIED`.
  - **T1_repo_understanding** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=10.20s; response=961 chars. checks_passed=10/10; missing/partial=[].
  - **T2_debugging** — PARTIAL 8.57/10; generation=GENERATION_VERIFIED; elapsed=28.42s; response=8076 chars. compiled=True; tests=7; failures=1; failure_names=['testUppercaseGreetingDoesNotEscalateInDarwinMode']; violations=None.
  - **T3_java_implementation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=11.03s; response=2634 chars. compiled=True; tests=5; failures=0; failure_names=[]; violations=None.
  - **T4_architecture_preservation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=28.62s; response=8090 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=[].
  - **T5_test_engineering** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=19.00s; response=3998 chars. mutants_killed=None/None; tests=None; failures=0; reason=test_compile_failed.
  - **T6_autonomous_engineering** — PARTIAL 8.0/10; generation=GENERATION_VERIFIED; elapsed=24.62s; response=5533 chars. fixed_acceptance_passed=4/4; test_on_fixed_ok=False; test_kills_mutated_fixture=True; reason=autonomous fix + regression test verification.
  - **T7_long_context** — PARTIAL 9.0/10; generation=GENERATION_VERIFIED; elapsed=9.05s; response=652 chars. checks_passed=9/10; missing/partial=['Q9_five'].

### llama3.1-8b — Llama-3.1-8B Q4_K_M (legacy artifact)
- Engineering total: 49.97/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 2/5; instruction/context: 10.00/10; operational: 19.50/20; penalties: -0.00; EVO verification level: `PARTIAL_JAVA_VERIFIED`.
  - **T1_repo_understanding** — PARTIAL 9.83/10; generation=GENERATION_VERIFIED; elapsed=3.22s; response=1151 chars. checks_passed=9/10; missing/partial=['Q6_stack'].
  - **T2_debugging** — PARTIAL 7.14/10; generation=GENERATION_VERIFIED; elapsed=18.45s; response=8832 chars. compiled=True; tests=7; failures=2; failure_names=['testUppercaseGreetingDoesNotEscalateInDarwinMode', 'testEvolutionIntensityBoundaries']; violations=None.
  - **T3_java_implementation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=4.29s; response=2837 chars. compiled=True; tests=5; failures=0; failure_names=[]; violations=None.
  - **T4_architecture_preservation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=16.65s; response=8089 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=[].
  - **T5_test_engineering** — FAIL 3.0/10; generation=GENERATION_VERIFIED; elapsed=9.38s; response=3801 chars. mutants_killed=None/None; tests=5; failures=2; reason=test_failed_on_correct_class.
  - **T6_autonomous_engineering** — FAIL 0.0/10; generation=GENERATION_VERIFIED; elapsed=4.87s; response=2046 chars. fixed_acceptance_passed=0/0; test_on_fixed_ok=None; test_kills_mutated_fixture=True; reason=autonomous fix + regression test verification.
  - **T7_long_context** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=6.35s; response=1489 chars. checks_passed=10/10; missing/partial=[].

### qwen3-14b — Qwen3-14B Q4_K_M
- Engineering total: 48.50/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 2/5; instruction/context: 10.00/10; operational: 18.50/20; penalties: -0.00; EVO verification level: `PARTIAL_JAVA_VERIFIED`.
  - **T1_repo_understanding** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=18.47s; response=4485 chars. checks_passed=10/10; missing/partial=[].
  - **T2_debugging** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=54.71s; response=14358 chars. compiled=False; tests=None; failures=None; failure_names=None; violations=None. compile_error=<br>Picked up JAVA_TOOL_OPTIONS: -Djdk.xml.maxGeneralEntitySizeLimit=0 -Djdk.xml.totalEntitySizeLimit=0 -Djdk.xml.entityReplacementLimit=0<br>/tmp/opencode/evo-llm-bench/eng_tasks/eval_tmp_20261223_143710/qwen3-14b_T2_debugging/src/eu/kalafatic/evolution/controller/orchestration/cognitive/CognitiveStateEn
  - **T3_java_implementation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=10.93s; response=2700 chars. compiled=True; tests=5; failures=0; failure_names=[]; violations=None.
  - **T4_architecture_preservation** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=41.51s; response=11373 chars. compiled=True; tests=7; failures=0; failure_names=[]; violations=[].
  - **T5_test_engineering** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=45.27s; response=12035 chars. mutants_killed=None/None; tests=None; failures=0; reason=test_compile_failed.
  - **T6_autonomous_engineering** — PARTIAL 8.5/10; generation=GENERATION_VERIFIED; elapsed=26.38s; response=5954 chars. fixed_acceptance_passed=3/4; test_on_fixed_ok=True; test_kills_mutated_fixture=True; reason=autonomous fix + regression test verification.
  - **T7_long_context** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=18.06s; response=2673 chars. checks_passed=10/10; missing/partial=[].

### llama3.2-3b — Llama-3.2-3B-Instruct Q4_K_M
- Engineering total: 33.71/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 0/5; instruction/context: 10.00/10; operational: 20.00/20; penalties: -0.00; EVO verification level: `PARTIAL`.
  - **T1_repo_understanding** — PARTIAL 8.0/10; generation=GENERATION_VERIFIED; elapsed=4.21s; response=1110 chars. checks_passed=8/10; missing/partial=['Q2_orchestration_chain', 'Q8_agents_not_replace'].
  - **T2_debugging** — PARTIAL 5.71/10; generation=GENERATION_VERIFIED; elapsed=10.29s; response=8015 chars. compiled=True; tests=7; failures=3; failure_names=['testLowercaseGreetingDoesNotEscalateInDarwinMode', 'testUppercaseGreetingDoesNotEscalateInDarwinMode', 'testEvolutionIntensityBoundaries']; violations=None.
  - **T3_java_implementation** — PARTIAL 8.0/10; generation=GENERATION_VERIFIED; elapsed=4.55s; response=2530 chars. compiled=True; tests=5; failures=1; failure_names=['testNullRequiredFieldsMapIsTreatedAsEmpty']; violations=None.
  - **T4_architecture_preservation** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=4.77s; response=1819 chars. compiled=False; tests=None; failures=None; failure_names=None; violations=None. compile_error=eEngine<br>/tmp/opencode/evo-llm-bench/eng_tasks/eval_tmp_20261223_143710/llama3.2-3b_T4_architecture_preservation/src/eu/kalafatic/evolution/controller/orchestration/cognitive/CognitiveStateEngine.java:20: error: cannot find symbol<br>            } else if (context.getOrchestrator().isDarwinMode() && sig
  - **T5_test_engineering** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=7.75s; response=3902 chars. mutants_killed=None/None; tests=None; failures=0; reason=test_compile_failed.
  - **T6_autonomous_engineering** — PARTIAL 2.0/10; generation=GENERATION_VERIFIED; elapsed=8.50s; response=5606 chars. fixed_acceptance_passed=0/0; test_on_fixed_ok=False; test_kills_mutated_fixture=True; reason=autonomous fix + regression test verification.
  - **T7_long_context** — PASS 10.0/10; generation=GENERATION_VERIFIED; elapsed=4.88s; response=904 chars. checks_passed=10/10; missing/partial=[].

### deepseek-r1-7b — DeepSeek-R1-Distill-Qwen-7B Q4_K_M (legacy artifact)
- Engineering total: 12.25/70; tasks executed: 7/7; Java compile/JUnit verified tasks passed: 0/5; instruction/context: 7.63/10; operational: 20.00/20; penalties: -0.00; EVO verification level: `PARTIAL`.
  - **T1_repo_understanding** — PARTIAL 8.25/10; generation=GENERATION_VERIFIED; elapsed=7.74s; response=3977 chars. checks_passed=8/10; missing/partial=['Q2_orchestration_chain', 'Q5_all_9_modes'].
  - **T2_debugging** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=20.54s; response=10815 chars. compiled=False; tests=None; failures=None; failure_names=None; violations=None. compile_error=<br>Picked up JAVA_TOOL_OPTIONS: -Djdk.xml.maxGeneralEntitySizeLimit=0 -Djdk.xml.totalEntitySizeLimit=0 -Djdk.xml.entityReplacementLimit=0<br>/tmp/opencode/evo-llm-bench/eng_tasks/eval_tmp_20261223_143710/deepseek-r1-7b_T2_debugging/src/eu/kalafatic/evolution/controller/orchestration/cognitive/CognitiveSt
  - **T3_java_implementation** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=10.51s; response=4157 chars. compiled=False; tests=None; failures=None; failure_names=None; violations=None. compile_error=<br>Picked up JAVA_TOOL_OPTIONS: -Djdk.xml.maxGeneralEntitySizeLimit=0 -Djdk.xml.totalEntitySizeLimit=0 -Djdk.xml.entityReplacementLimit=0<br>/tmp/opencode/evo-llm-bench/eng_tasks/eval_tmp_20261223_143710/deepseek-r1-7b_T3_java_implementation/src/eu/kalafatic/evolution/controller/parsers/structured/Schema
  - **T4_architecture_preservation** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=20.45s; response=11068 chars. compiled=False; tests=None; failures=None; failure_names=None; violations=None. compile_error=<br>Picked up JAVA_TOOL_OPTIONS: -Djdk.xml.maxGeneralEntitySizeLimit=0 -Djdk.xml.totalEntitySizeLimit=0 -Djdk.xml.entityReplacementLimit=0<br>/tmp/opencode/evo-llm-bench/eng_tasks/eval_tmp_20261223_143710/deepseek-r1-7b_T4_architecture_preservation/src/eu/kalafatic/evolution/controller/orchestration/cogni
  - **T5_test_engineering** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=12.42s; response=1977 chars. mutants_killed=None/None; tests=None; failures=0; reason=test_compile_failed.
  - **T6_autonomous_engineering** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=21.03s; response=11530 chars. fixed_acceptance_passed=None/None; test_on_fixed_ok=None; test_kills_mutated_fixture=True; reason=missing_fixed_source_or_test.
  - **T7_long_context** — PARTIAL 4.0/10; generation=GENERATION_VERIFIED; elapsed=14.59s; response=4616 chars. checks_passed=4/10; missing/partial=['Q2_depth10', 'Q4_budget_defaults', 'Q5_zero_limits', 'Q6_overallConfidence', 'Q8_build_descriptors', 'Q10_iterationmanager'].

### deepseek-r1-distill-3b — DeepSeek-R1-Distill-Llama-3B Q5_K_M
- Engineering total: 8.33/70; tasks executed: 1/7; Java compile/JUnit verified tasks passed: 0/0; instruction/context: 7.00/10; operational: 14.00/20; penalties: -3.00; EVO verification level: `PARTIAL`.
  - **T1_repo_understanding** — PARTIAL 8.33/10; generation=GENERATION_VERIFIED; elapsed=103.34s; response=1745 chars. checks_passed=8/10; missing/partial=['Q2_orchestration_chain', 'Q6_stack'].
  - **T2_debugging**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T3_java_implementation**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T4_architecture_preservation**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T5_test_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T6_autonomous_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T7_long_context**: NOT_RUN/NOT_VERIFIED (no generated record).

### qwen3-8b — Qwen3-8B Q2_K
- Engineering total: 3.50/70; tasks executed: 2/7; Java compile/JUnit verified tasks passed: 0/1; instruction/context: 5.00/10; operational: 14.00/20; penalties: -2.50; EVO verification level: `PARTIAL`.
  - **T1_repo_understanding** — PARTIAL 3.5/10; generation=GENERATION_VERIFIED; elapsed=443.53s; response=6807 chars. checks_passed=4/10; missing/partial=['Q2_orchestration_chain', 'Q4_resource_manager', 'Q5_all_9_modes', 'Q7_forbidden', 'Q8_developer_mode', 'Q8_agents_not_replace'].
  - **T2_debugging**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T3_java_implementation** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=518.13s; response=3615 chars. compiled=False; tests=None; failures=None; failure_names=None; violations=None. compile_error= the requiredFields is null, but maybe that's not the case. Wait, the current code has a check for json == null, but the requiredFields is not checked. Wait, the current code's validate method has a check for json == null, but the requiredFields is not checked. Wait, the current code's validate meth
  - **T4_architecture_preservation**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T5_test_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T6_autonomous_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T7_long_context**: NOT_RUN/NOT_VERIFIED (no generated record).

### deepseek-coder-1.3b-q4 — DeepSeek-Coder-1.3B-Instruct Q4_K_M
- Engineering total: 0.00/70; tasks executed: 2/7; Java compile/JUnit verified tasks passed: 0/1; instruction/context: 7.00/10; operational: 15.00/20; penalties: -2.50; EVO verification level: `PARTIAL`.
  - **T1_repo_understanding** — FAIL 0.0/10; generation=GENERATION_VERIFIED; elapsed=174.97s; response=5563 chars. checks_passed=0/10; missing/partial=['Q1_iteration_authority', 'Q2_orchestration_chain', 'Q3_kernel_facade', 'Q4_resource_manager', 'Q5_all_9_modes', 'Q6_java21', 'Q6_stack', 'Q7_forbidden', 'Q8_developer_mode', 'Q8_agents_not_replace'].
  - **T2_debugging**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T3_java_implementation** — FAIL 0/10; generation=GENERATION_VERIFIED; elapsed=165.70s; response=8627 chars. compiled=False; tests=None; failures=None; failure_names=None; violations=None. compile_error=^<br>/tmp/opencode/evo-llm-bench/eng_tasks/eval_tmp_20261223_143710/deepseek-coder-1.3b-llamacpp_T3_java_implementation/src/eu/kalafatic/evolution/controller/parsers/structured/SchemaValidator.java:162: error: class, interface, enum, or record expected<br>2. validate(nonNullJson, null) must NOT throw Null
  - **T4_architecture_preservation**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T5_test_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T6_autonomous_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T7_long_context**: NOT_RUN/NOT_VERIFIED (no generated record).

### deepseek-moe-16b — DeepSeek-MoE-16B-Base Q2_K
- Engineering total: 1.50/70; tasks executed: 1/7; Java compile/JUnit verified tasks passed: 0/0; instruction/context: 2.00/10; operational: 15.00/20; penalties: -3.00; EVO verification level: `PARTIAL`.
  - **T1_repo_understanding** — PARTIAL 1.5/10; generation=GENERATION_VERIFIED; elapsed=54.88s; response=760 chars. checks_passed=2/10; missing/partial=['Q1_iteration_authority', 'Q2_orchestration_chain', 'Q3_kernel_facade', 'Q4_resource_manager', 'Q5_all_9_modes', 'Q7_forbidden', 'Q8_developer_mode', 'Q8_agents_not_replace'].
  - **T2_debugging**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T3_java_implementation**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T4_architecture_preservation**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T5_test_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T6_autonomous_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T7_long_context**: NOT_RUN/NOT_VERIFIED (no generated record).

### qwen4-enr — Qwen4-56B Q4_K_M (qwen4.gguf)
- Engineering total: 0.00/70; tasks executed: 0/7; Java compile/JUnit verified tasks passed: 0/0; instruction/context: 2.00/10; operational: 15.50/20; penalties: -4.00; EVO verification level: `PARTIAL`.
  - **T1_repo_understanding** — NOT_VERIFIED 0/10; generation=GENERATION_FAILED; elapsed=900.98s; response=0 chars. checks_passed=0/0; missing/partial=[].
  - **T2_debugging** — NOT_VERIFIED 0/10; generation=BLOCKED_BASELINE; elapsed=—s; response=0 chars. compiled=None; tests=None; failures=None; failure_names=None; violations=None. compile_error=
  - **T3_java_implementation**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T4_architecture_preservation**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T5_test_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T6_autonomous_engineering**: NOT_RUN/NOT_VERIFIED (no generated record).
  - **T7_long_context**: NOT_RUN/NOT_VERIFIED (no generated record).

## 4. Per-task failure/observation details (raw excerpt references)

Raw request payloads, raw response files, compile outputs, and JUnit outputs are preserved under `/tmp/opencode/evo-llm-bench/eng_tasks/` and consolidated in `EVO_LLM_RAW_RESULTS.jsonl`. Key exact observations:
- `deepseek-coder-1.3b-llamacpp` / `T1_repo_understanding`: FAIL 0.0/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': False, 'Q2_orchestration_chain': False, 'Q3_kernel_facade': False, 'Q4_resource_manager': False, 'Q5_all_9_modes': 0.0, 'Q6_java21': False, 'Q6_stack': 0.0, 'Q7_forbidden': False, 'Q8_developer_mode': False, 'Q8_agents_not_replace': False}
- `deepseek-coder-1.3b-llamacpp` / `T3_java_implementation`: FAIL 0/10 — compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `deepseek-coder-v2` / `T1_repo_understanding`: PARTIAL 9.83/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': True, 'Q2_orchestration_chain': True, 'Q3_kernel_facade': True, 'Q4_resource_manager': True, 'Q5_all_9_modes': 1.0, 'Q6_java21': True, 'Q6_stack': 0.8333333333333334, 'Q7_forbidden': True, 'Q8_developer_mode': True, 'Q8_agents_not_replace': True}
- `deepseek-coder-v2` / `T2_debugging`: PARTIAL 7.14/10 — junit compile/test verification; generation=GENERATION_VERIFIED; failures/checks: ['testUppercaseGreetingDoesNotEscalateInDarwinMode', 'testEvolutionIntensityBoundaries']
- `deepseek-coder-v2` / `T5_test_engineering`: FAIL 3.0/10 — test_failed_on_correct_class; generation=GENERATION_VERIFIED; failures/checks: 
- `deepseek-coder-v2` / `T6_autonomous_engineering`: PARTIAL 6.5/10 — autonomous fix + regression test verification; generation=GENERATION_VERIFIED; failures/checks: 
- `deepseek-moe-16b-llamacpp` / `T1_repo_understanding`: PARTIAL 1.5/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': False, 'Q2_orchestration_chain': False, 'Q3_kernel_facade': False, 'Q4_resource_manager': False, 'Q5_all_9_modes': 0.0, 'Q6_java21': True, 'Q6_stack': 1.0, 'Q7_forbidden': False, 'Q8_developer_mode': False, 'Q8_agents_not_replace': False}
- `deepseek-r1-7b` / `T1_repo_understanding`: PARTIAL 8.25/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': True, 'Q2_orchestration_chain': False, 'Q3_kernel_facade': True, 'Q4_resource_manager': True, 'Q5_all_9_modes': 0.875, 'Q6_java21': True, 'Q6_stack': 1.0, 'Q7_forbidden': True, 'Q8_developer_mode': True, 'Q8_agents_not_replace': True}
- `deepseek-r1-7b` / `T2_debugging`: FAIL 0/10 — compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `deepseek-r1-7b` / `T3_java_implementation`: FAIL 0/10 — compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `deepseek-r1-7b` / `T4_architecture_preservation`: FAIL 0/10 — compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `deepseek-r1-7b` / `T5_test_engineering`: FAIL 0/10 — test_compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `deepseek-r1-7b` / `T6_autonomous_engineering`: FAIL 0/10 — missing_fixed_source_or_test; generation=GENERATION_VERIFIED; failures/checks: 
- `deepseek-r1-7b` / `T7_long_context`: PARTIAL 4.0/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_developer': True, 'Q2_depth10': False, 'Q3_base08': True, 'Q4_budget_defaults': False, 'Q5_zero_limits': False, 'Q6_overallConfidence': False, 'Q7_32000': True, 'Q8_build_descriptors': 0.0, 'Q9_five': True, 'Q10_iterationmanager': False}
- `deepseek-r1-distill-3b-llamacpp` / `T1_repo_understanding`: PARTIAL 8.33/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': True, 'Q2_orchestration_chain': False, 'Q3_kernel_facade': True, 'Q4_resource_manager': True, 'Q5_all_9_modes': 1.0, 'Q6_java21': True, 'Q6_stack': 0.8333333333333334, 'Q7_forbidden': True, 'Q8_developer_mode': True, 'Q8_agents_not_replace': True}
- `llama3.1-8b` / `T1_repo_understanding`: PARTIAL 9.83/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': True, 'Q2_orchestration_chain': True, 'Q3_kernel_facade': True, 'Q4_resource_manager': True, 'Q5_all_9_modes': 1.0, 'Q6_java21': True, 'Q6_stack': 0.8333333333333334, 'Q7_forbidden': True, 'Q8_developer_mode': True, 'Q8_agents_not_replace': True}
- `llama3.1-8b` / `T2_debugging`: PARTIAL 7.14/10 — junit compile/test verification; generation=GENERATION_VERIFIED; failures/checks: ['testUppercaseGreetingDoesNotEscalateInDarwinMode', 'testEvolutionIntensityBoundaries']
- `llama3.1-8b` / `T5_test_engineering`: FAIL 3.0/10 — test_failed_on_correct_class; generation=GENERATION_VERIFIED; failures/checks: 
- `llama3.1-8b` / `T6_autonomous_engineering`: FAIL 0.0/10 — autonomous fix + regression test verification; generation=GENERATION_VERIFIED; failures/checks: 
- `llama3.2-3b` / `T1_repo_understanding`: PARTIAL 8.0/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': True, 'Q2_orchestration_chain': False, 'Q3_kernel_facade': True, 'Q4_resource_manager': True, 'Q5_all_9_modes': 1.0, 'Q6_java21': True, 'Q6_stack': 1.0, 'Q7_forbidden': True, 'Q8_developer_mode': True, 'Q8_agents_not_replace': False}
- `llama3.2-3b` / `T2_debugging`: PARTIAL 5.71/10 — junit compile/test verification; generation=GENERATION_VERIFIED; failures/checks: ['testLowercaseGreetingDoesNotEscalateInDarwinMode', 'testUppercaseGreetingDoesNotEscalateInDarwinMode', 'testEvolutionIntensityBoundaries']
- `llama3.2-3b` / `T3_java_implementation`: PARTIAL 8.0/10 — junit compile/test verification; generation=GENERATION_VERIFIED; failures/checks: ['testNullRequiredFieldsMapIsTreatedAsEmpty']
- `llama3.2-3b` / `T4_architecture_preservation`: FAIL 0/10 — compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `llama3.2-3b` / `T5_test_engineering`: FAIL 0/10 — test_compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `llama3.2-3b` / `T6_autonomous_engineering`: PARTIAL 2.0/10 — autonomous fix + regression test verification; generation=GENERATION_VERIFIED; failures/checks: 
- `mimo` / `T2_debugging`: PARTIAL 8.57/10 — junit compile/test verification; generation=GENERATION_VERIFIED; failures/checks: ['testUppercaseGreetingDoesNotEscalateInDarwinMode']
- `mimo` / `T5_test_engineering`: FAIL 0/10 — test_compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `mimo` / `T6_autonomous_engineering`: PARTIAL 8.0/10 — autonomous fix + regression test verification; generation=GENERATION_VERIFIED; failures/checks: 
- `mimo` / `T7_long_context`: PARTIAL 9.0/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_developer': True, 'Q2_depth10': True, 'Q3_base08': True, 'Q4_budget_defaults': True, 'Q5_zero_limits': True, 'Q6_overallConfidence': True, 'Q7_32000': True, 'Q8_build_descriptors': 1.0, 'Q9_five': False, 'Q10_iterationmanager': True}
- `nemotron` / `T2_debugging`: PARTIAL 8.57/10 — junit compile/test verification; generation=GENERATION_VERIFIED; failures/checks: ['testUppercaseGreetingDoesNotEscalateInDarwinMode']
- `nemotron` / `T6_autonomous_engineering`: FAIL 0/10 — missing_fixed_source_or_test; generation=GENERATION_VERIFIED; failures/checks: 
- `qwen3-14b` / `T2_debugging`: FAIL 0/10 — compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `qwen3-14b` / `T5_test_engineering`: FAIL 0/10 — test_compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `qwen3-14b` / `T6_autonomous_engineering`: PARTIAL 8.5/10 — autonomous fix + regression test verification; generation=GENERATION_VERIFIED; failures/checks: 
- `qwen3-8b-llamacpp` / `T1_repo_understanding`: PARTIAL 3.5/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': True, 'Q2_orchestration_chain': False, 'Q3_kernel_facade': True, 'Q4_resource_manager': False, 'Q5_all_9_modes': 0.0, 'Q6_java21': True, 'Q6_stack': 1.0, 'Q7_forbidden': False, 'Q8_developer_mode': False, 'Q8_agents_not_replace': False}
- `qwen3-8b-llamacpp` / `T3_java_implementation`: FAIL 0/10 — compile_failed; generation=GENERATION_VERIFIED; failures/checks: 
- `qwen3-coder-30b` / `T1_repo_understanding`: PARTIAL 9.83/10 — automated keyword/context verification; generation=GENERATION_VERIFIED; failures/checks: {'Q1_iteration_authority': True, 'Q2_orchestration_chain': True, 'Q3_kernel_facade': True, 'Q4_resource_manager': True, 'Q5_all_9_modes': 1.0, 'Q6_java21': True, 'Q6_stack': 0.8333333333333334, 'Q7_forbidden': True, 'Q8_developer_mode': True, 'Q8_agents_not_replace': True}
- `qwen3-coder-30b` / `T2_debugging`: PARTIAL 8.57/10 — junit compile/test verification; generation=GENERATION_VERIFIED; failures/checks: ['testUppercaseGreetingDoesNotEscalateInDarwinMode']
- `qwen3-coder-30b` / `T5_test_engineering`: FAIL 3.0/10 — test_failed_on_correct_class; generation=GENERATION_VERIFIED; failures/checks: 
- `qwen3-coder-next` / `T6_autonomous_engineering`: PARTIAL 8.0/10 — autonomous fix + regression test verification; generation=GENERATION_VERIFIED; failures/checks: 

## 5. Manual verification instructions

```bash
cd /tmp/opencode/evo-llm-bench/eng_tasks
source cp.env
# Re-run baseline acceptance tests (expect PASS on clean Evolution classes except SchemaValidator null-map acceptance which documents a real hardening gap)
$JAVA -cp "$BASECP:acceptance_classes" org.junit.runner.JUnitCore eu.kalafatic.evolution.controller.orchestration.cognitive.CognitiveStateEngineAcceptanceTest
$JAVA -cp "$BASECP:acceptance_classes" org.junit.runner.JUnitCore eu.kalafatic.evolution.controller.orchestration.cognitive.loop.CognitiveBudgetAcceptanceTest
$JAVA -cp "$BASECP:acceptance_classes" org.junit.runner.JUnitCore eu.kalafatic.evolution.controller.parsers.structured.SchemaValidatorAcceptanceTest
# Re-evaluate preserved raw model responses with Java 25 compile + JUnit + mutation checks
python3 evaluate_engineering.py
# Inspect raw per-model response files
ls responses/*/T*.response.txt
```

**Unverified/incomplete:** any row not PASS/EVO_JAVA_VERIFIED above is explicit; no model output or keyword answer is treated as compile/test proof without javac/JUnit execution.
