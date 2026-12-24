# EVO LLM MODEL MATRIX

**Generated:** 2026-12-23T14:38:42+0100  
**Repository:** `/home/petr/git/evolution-221126`  
**Benchmark harness (external, isolated):** `/tmp/opencode/evo-llm-bench`  
**Source snapshot:** `/tmp/opencode/evo-llm-bench/snapshot/evolution` — 4764 files, tree SHA-256 `d780f15ea39af227173fb670daba46172667020055e721bc0c22f2978e2260b1` (created 2026-12-23T12:30:48+0100, no Git commands, read-only copy)  

## 1. Scope, discovery and boundaries

This matrix inventories every locally discoverable non-EVO model artifact found through `ollama list`/Ollama API and both Ollama manifest stores (`manifests` and `manifests-v2`), ENR catalog/artifacts, local GGUF directories (ENR managed/verify-arch/cuda-verify, LM Studio, Hugging Face cache, Downloads, Projects), the local llama.cpp models directory, and local Hugging Face safetensors model directories. No models were downloaded, converted, modified, or re-quantized. Model artifacts are never copied or rewritten; all paths are the original read-only paths.

**Discovery sources and counts:**
- Ollama API/name inventory: 60 names total, 29 non-EVO external names (including context variants and legacy-store names).
- ENR catalog entries inspected: 89 (includes EVO/test fixtures and native/Ollama-derived entries).
- Unique local artifact files hashed/metadata-parsed: 55 (GGUF + safetensors; duplicates deduplicated by SHA-256 in the matrix).
- Raw runtime evidence files: {"raw_runtime.jsonl": 31, "raw_enr_runtime.jsonl": 17, "raw_llamacpp_runtime.jsonl": 12}.

**Excluded as EVO-trained / EVO internal / service / fixture artifacts (not benchmark candidates):**
- `deepseek-coder-6.7b-base-adapted:latest` — EVO Forge adapted model (EVO-trained variant); excluded per EVO/external model boundary
- `evo-*, evo_model, evo-aaa-*, evo-oasst*, evo-q-*, final-snapshot-evo, tiny-evo, test-evo*, test_model, test-model, e2e-real-model` — EVO experimental/internal/trained models or test fixtures
- `dcode,dstudio,enr,tryst,dcode:latest etc.` — EVO internal service models
- `workspace/forge-output/**, workspace/self-dev/** EVO artifacts` — EVO experimental/trained outputs, duplicates
- `ggml-vocab-*.gguf in llama.cpp/models` — Vocabulary test fixtures, not runnable language models
- `mmproj-model-f16.gguf` — Multimodal projector component for Gemma 3 12B; not standalone language model

**Important runtime/ecosystem facts discovered:**
- Running Ollama service (`ollama serve`, 0.40.16) serves tags from `/usr/share/ollama/.ollama/models` including `manifests-v2`; the separate legacy `/home/petr/.ollama/models` manifests are not exposed via the running Ollama `/api/tags`, but ENR native can load those local blobs directly (verified for DeepSeek-R1-7B, DeepSeek-Coder-6.7B/33B, Llama-3.1-8B, Llama-3-8B).
- Local llama.cpp build at `/home/petr/git/llama.cpp/build/bin` is CPU-only (`libggml-cpu` present; no CUDA backend library). All llama.cpp runs are explicitly CPU (`-ngl 0`) and were checked for no GPU allocation/no leftover processes. No silent CUDA fallback is claimed.
- `qwen4-oracle:latest` and `qwen4.gguf`/Ollama blob `daea797e…` are byte-identical (SHA-256 `daea797ee6a0390bb39e5326cc8655400d2adaff038a9ef663991723546af1f5`). Ollama fails to load it (`unknown pre-tokenizer type: 'qwen4'`); ENR native loads it on CUDA/hybrid and generates text.
- Context variants (`qwen3-coder-30b-*`, `qwen3.8-*`, `qwen3-coder-next:32k`, etc.) share identical model blobs/digests with their canonical artifact; they differ only in stored parameters/context defaults. They are listed in the context-variant table and not double-counted as distinct models.
- ENR reports `backend: cuda` and `execution_path: cuda` even when `fused_fallback_reason` is `unsupported quantized weights (token_embd.weight)` (observed for Q4_0 legacy DeepSeek-Coder-6.7B and Llama-3-8B, effective CPU ~1 tps). This is recorded explicitly, not treated as CUDA-verified.
- ENR reports `backend: cuda` for Qwen4-56B in 0.5 s with `vram_bytes=0`, but GPU sampling observed 14,855 MiB peak and generation works; classified as CUDA/hybrid generation verified with observed VRAM.

## 2. Runtime state legend and required VRAM policy

States recorded per model: `ARTIFACT_DISCOVERED` → `ARCHITECTURE_REGISTERED` → `CUDA_LOAD_VERIFIED` → `GENERATION_VERIFIED` → `BENCHMARKED` → `EVO_TASK_VERIFIED`. A failed model is never promoted beyond its verified state; failure reason text is preserved exactly.
- **Required VRAM** is reported as (a) observed runtime peak from `nvidia-smi` sampling and/or (b) minimum weights footprint from the file size. This RTX 5070 Ti has 16 GiB (15,344 MiB free at clean baseline); models larger than VRAM were run by verified runtime GPU/CPU hybrid behavior (Ollama/Qwen4) and this is noted, never hidden.
- **Baseline:** clean GPU baseline was 271 MiB initially (Ollama lifecycle tests); after ENR's CUDA context was first created, clean baseline is 499–501 MiB (gnome-remote-desktop 225 MiB + ENR JVM CUDA context ~222 MiB). No model memory remained loaded between normal tests (`ollama ps` empty, ENR loaded list empty, llama.cpp processes absent). Exception: the ENR-native Qwen4 engineering T1 attempt at a ~3.7k-token prompt exceeded the 900 s client timeout; ENR reported `backend close deferred to active generation` and held the CUDA context during its blocking native prefill even after force unload/cancel; subsequent llama.cpp engineering attempts were marked `BLOCKED_BASELINE` rather than run on a dirty baseline. See section 9.

## 3. Model architecture, quantization, context, tokenizer, template and exact SHA-256

Full chat-template strings, full GGUF metadata KV sets, tokenizer metadata and exact artifact SHA-256 values are preserved verbatim in `EVO_LLM_RAW_RESULTS.jsonl` (`artifact_discovery`, `model_matrix_entry`) and `/tmp/opencode/evo-llm-bench/inventory.json`; the table summarizes template presence/format and length.

| Key / model | Family / priority | Architecture | Params | Quantization (file_type / dominant tensor) | Context | Tokenizer / chat template | Artifact SHA-256 (full) |
|---|---|---|---:|---|---:|---|---|
| **deepseek-coder-1.3b-q4** — DeepSeek-Coder-1.3B-Instruct Q4_K_M | DeepSeek / P0 | llama | 1346471936 | MOSTLY_Q4_K_M / Q4_K | 16384 | gpt2; not present in GGUF / runtime default | `04cebb6fafa40ae628cf6bfeb76032ec792852f54020c559ad0a56b9f2839118` |
| **deepseek-coder-v2** — DeepSeek-Coder-V2-Lite-Instruct 15.7B Q4_K_M | DeepSeek / P0 | deepseek2 | 15706484224 | MOSTLY_Q4_K_M / Q4_K | 163840 | gpt2/deepseek-llm; embedded GGUF chat_template (459 chars) | `50ec78036433265965ed1afd0667c00c71c12aa70bcf383be462cb8e159db6c0` |
| **deepseek-moe-16b** — DeepSeek-MoE-16B-Base Q2_K | DeepSeek / P0 | deepseek | 16375728128 | MOSTLY_Q2_K / Q2_K | 4096 | gpt2/deepseek-llm; not present in GGUF / runtime default | `7137332d0c772429e26cddbb54ef0e0c76f98d872472817e98687b567116fa13` |
| **deepseek-r1-7b** — DeepSeek-R1-Distill-Qwen-7B Q4_K_M (legacy artifact) | DeepSeek / P0 | qwen2 | 7615616512 | MOSTLY_Q4_K_M / Q4_K | 131072 | gpt2/qwen2; embedded GGUF chat_template (2081 chars) | `96c415656d377afbff962f6cdb2394ab092ccbcbaab4b82525bc4ca800fe8a49` |
| **deepseek-r1-distill-3b** — DeepSeek-R1-Distill-Llama-3B Q5_K_M | DeepSeek / P0 | llama | 3212749888 | MOSTLY_Q5_K_M / Q5_K | 131072 | gpt2/llama-bpe; embedded GGUF chat_template (484 chars) | `9a705121318ecfd7944af47666d4f27a3d3bfd5634adb7d68765172bad3f5968` |
| **mimo** — MiMo-V2.6-Distill-Qwen-9B-heretic Q8_0 | MiMo / P0 | qwen35 | 8953803264 | MOSTLY_Q8_0 / Q8_0 | 262144 | gpt2/qwen35; embedded GGUF chat_template (3916 chars) | `c97c89c47c99b41bada8544236693deb8f40e2bc4979daf14a9acd9b153c787b` |
| **nemotron-3.5** — Nemotron-3.5-Lightning 32.9B Q4_K_M | Nemotron / P0 | nemotron_h_moe | 32913266240 | MOSTLY_Q4_K_M / F32 | 1048576 | gpt2/pixtral; embedded GGUF chat_template (10152 chars) | `5c19f6282f4fc51cb114cb6c876d70ca2fc3b9cf0fbd0a018d9908f4fe1f63b3` |
| **qwen3-14b** — Qwen3-14B Q4_K_M | Qwen / P0 | qwen3 | 14768307200 | MOSTLY_Q4_K_M / Q4_K | 40960 | gpt2/qwen2; embedded GGUF chat_template (4100 chars) | `500a8806e85ee9c83f3ae08420295592451379b4f8cf2d0f41c15dffeb6b81f0` |
| **qwen3-8b** — Qwen3-8B Q2_K | Qwen / P0 | qwen3 | 8190735360 | MOSTLY_Q2_K / F32 | 40960 | gpt2/qwen2; embedded GGUF chat_template (4116 chars) | `a075639b8c4f04d5d1243d10285001fe932233cf2c06ee23863c3bfb4b5e3a26` |
| **qwen3-coder-30b** — Qwen3-Coder-30B-A3B Q4_K_M | Qwen-Coder / P0 | qwen3moe | 30532122624 | MOSTLY_Q4_K_M / Q4_K | 262144 | gpt2/qwen2; embedded GGUF chat_template (6722 chars) | `1194192cf2a187eb02722edcc3f77b11d21f537048ce04b67ccf8ba78863006a` |
| **qwen3-coder-next** — Qwen3-Coder-Next 79.7B Q8_0 | Qwen-Coder / P0 | qwen3next | 79674391296 | MOSTLY_Q8_0 / Q8_0 | 262144 | gpt2/qwen2; embedded GGUF chat_template (6067 chars) | `ab44d15ca172bc6204adb8fecb962811c9b801dccb8fadec3ccd451b557f6891` |
| **qwen3.8** — Qwen3.8 27.3B Q4_K_M | Qwen35 / P0 | qwen35 | 27320697856 | MOSTLY_Q4_K_M / Q4_K | 262144 | gpt2/qwen35; embedded GGUF chat_template (8952 chars) | `f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d` |
| **qwen4-35b-a3b** — Qwen4-35B-A3B BF16 | Qwen4 / P0 | qwen4exp | 18039978560 | MOSTLY_BF16 / BF16 | 1048576 | gpt2/qwen4; embedded GGUF chat_template (11373 chars) | `395c2816afa6350a6ad980d892c562912962d59c3057bde68c186536ead23bf1` |
| **qwen4-enr** — Qwen4-56B Q4_K_M (qwen4.gguf) | Qwen4 / P0 | qwen4exp | 56376690560 | MOSTLY_Q4_K_M / Q4_K | 1048576 | gpt2/qwen4; embedded GGUF chat_template (11373 chars) | `daea797ee6a0390bb39e5326cc8655400d2adaff038a9ef663991723546af1f5` |
| **deepseek-coder-1.3b-q5** — DeepSeek-Coder-1.3B-Instruct Q5_K_M | DeepSeek / P1 | llama | 1346471936 | MOSTLY_Q5_K_M / Q5_K | 16384 | gpt2; not present in GGUF / runtime default | `d5dcc2a484498b412b8bf5821b0ef2a7ea2e1984b37d15e14344259068d19a31` |
| **deepseek-coder-33b** — DeepSeek-Coder-33B-Instruct Q4_0 (legacy artifact) | DeepSeek / P1 | llama | 33342991360 | MOSTLY_Q4_0 / Q4_0 | 16384 | gpt2; embedded GGUF chat_template (1041 chars) | `065b9a7416ba28634cd4efc2cd3024d4755731c1275dc0286b81b01793185fbb` |
| **deepseek-coder-6.7b** — DeepSeek-Coder-6.7B Q4_0 (legacy artifact) | DeepSeek / P1 | llama | 6740512768 | MOSTLY_Q4_0 / Q4_0 | 16384 | gpt2; embedded GGUF chat_template (1041 chars) | `59bb50d8116b6a1f9bfbb940d6bb946a05554e591e30c8c2429ed6c854867ecb` |
| **deepseek-coder-6.7b-instruct** — DeepSeek-Coder-6.7B-Instruct Q4_K_M | DeepSeek / P1 | llama | 6740512768 | MOSTLY_Q4_K_M / Q4_K | 16384 | gpt2; not present in GGUF / runtime default | `92da6238854f2fa902d8b2ad79d548536af1d3ab06821f323bd5bbcea2013276` |
| **deepseek-r1-32b** — DeepSeek-R1-32B Q4_K_M (legacy artifact) | DeepSeek / P1 | qwen2 | 32763876352 | MOSTLY_Q4_K_M / Q4_K | 131072 | gpt2/deepseek-r1-qwen; embedded GGUF chat_template (2081 chars) | `6150cb382311b69f09cc0f9a1b69fc029cbd742b66bb8ec531aa5ecf5c613e93` |
| **deepseek-r1-70b** — DeepSeek-R1-70B Q4_K_M (legacy artifact) | DeepSeek / P1 | llama | 70553706560 | MOSTLY_Q4_K_M / Q4_K | 131072 | gpt2/llama-bpe; embedded GGUF chat_template (2081 chars) | `4cd576d9aa16961244012223abf01445567b061f1814b57dfef699e4cf8df339` |
| **minitron-4b-q4** — Minitron-4B-Base Q4_K_M | Nemotron / P1 | nemotron | 4190509056 | MOSTLY_Q4_K_M / Q4_K | 4096 | llama/default; not present in GGUF / runtime default | `d9ce641918a5d410e2eeaf964c11810b766190d9b520357c47a998151bdad368` |
| **nemotron-h-8b** — Nemotron-H-8B-Reasoning-128K Q2_K | Nemotron / P1 | nemotron_h | 8100852736 | MOSTLY_Q2_K / F32 | 1048576 | gpt2/tekken; embedded GGUF chat_template (695 chars) | `dcd51eba859f78de0544405cdf8d2ce67aa8fb106effbfdb829d7888065c6edd` |
| **qwen2.5-0.5b** — Qwen2.5-0.5B-Instruct Q4_K_M | Qwen / P1 | qwen2 | 630167424 | MOSTLY_Q4_K_M / Q5_0 | 32768 | gpt2/qwen2; embedded GGUF chat_template (2509 chars) | `74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db` |
| **qwen2.5-1.5b** — Qwen2.5-1.5B-Instruct Q4_K_M | Qwen / P1 | qwen2 | 1777088000 | MOSTLY_Q4_K_M / Q4_K | 32768 | gpt2/qwen2; embedded GGUF chat_template (2509 chars) | `6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e` |
| **qwen3-0.6b** — Qwen3-0.6B Q4_K_M | Qwen / P1 | qwen3 | 596049920 | MOSTLY_Q4_K_M / Q4_K | 40960 | gpt2/qwen2; embedded GGUF chat_template (4905 chars) | `ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a` |
| **llama3-8b** — Llama-3-8B Q4_0 (legacy artifact) | Llama / P2 | llama | 8030261248 | MOSTLY_Q4_0 / Q4_0 | 8192 | gpt2/llama-bpe; embedded GGUF chat_template (389 chars) | `6a0746a1ec1aef3e7ec53868f220ff6e389f6f8ef87a01d77c96807de94ca2aa` |
| **llama3.1-8b** — Llama-3.1-8B Q4_K_M (legacy artifact) | Llama / P2 | llama | 8030261312 | MOSTLY_Q4_K_M / Q4_K | 131072 | gpt2/llama-bpe; embedded GGUF chat_template (4614 chars) | `667b0c1932bc6ffc593ed1d03f895bf2dc8dc6df21db3042284a6f4416b06a29` |
| **llama3.2-3b** — Llama-3.2-3B-Instruct Q4_K_M | Llama / P2 | llama | 3212749888 | MOSTLY_Q4_K_M / Q4_K | 131072 | gpt2/llama-bpe; embedded GGUF chat_template (3827 chars) | `dde5aa3fc5ffc17176b5e8bdc82f587b24b2678c6c66101bf7da77af9f7ccdff` |
| **artifact-7ec957ac** — gemma-2b-it.Q2_K.gguf | Gemma / P3 | gemma | 2506172416 | MOSTLY_Q2_K / Q2_K | 8192 | llama; embedded GGUF chat_template (591 chars) | `7ec957ac58fecffb2a136e246bc9de8bbb3fcbc5dc9b485d01408e34f84e8d21` |
| **artifact-f551e329** — gemma-2b-it.Q4_K_M.gguf | Gemma / P3 | gemma | 2506172416 | MOSTLY_Q4_K_M / Q4_K | 8192 | llama; embedded GGUF chat_template (591 chars) | `f551e32944bb95f79ff69f45271cb4f885b75b4b933dd547c69ba013688133ff` |
| **gemma-3-12b** — Gemma-3-12B-IT Q4_K_M | Gemma / P3 | gemma3 | 11765788416 | MOSTLY_Q4_K_M / F32 | 131072 | llama/default; embedded GGUF chat_template (1532 chars) | `9610e3e07375303f6cd89086b496bcc1ab581177f52042eff536475a29283ba2` |
| **artifact-e0aee850** — gemma-2-2b-it-Q4_K_M.gguf | Gemma2 / P3 | gemma2 | 2614341888 | MOSTLY_Q4_K_M / Q4_K | 8192 | llama/default; embedded GGUF chat_template (591 chars) | `e0aee85060f168f0f2d8473d7ea41ce2f3230c1bc1374847505ea599288a7787` |
| **artifact-b1baabd6** — gemma-3-270m-it-Q4_K_M.gguf | Gemma3 / P3 | gemma3 | 268098176 | MOSTLY_Q4_K_M / F32 | 32768 | llama/default; embedded GGUF chat_template (1654 chars) | `b1baabd6b729e4041822220d3e648e00d99cac5df86b10dffb77bcccf0688e39` |
| **artifact-d156a515** — gemma-3-270m-it-Q8_0.gguf | Gemma3 / P3 | gemma3 | 268098176 | MOSTLY_Q8_0 / Q8_0 | 32768 | llama/default; embedded GGUF chat_template (1654 chars) | `d156a5159f2f79c1b1d53c7c1cc20f1ff28ab8d00f17a292620aad13399b9698` |
| **artifact-6f96e579** — Minitron-4B-Base-Q2_K.gguf | Nemotron / P3 | nemotron | 4190509056 | MOSTLY_Q2_K / F32 | 4096 | llama/default; not present in GGUF / runtime default | `6f96e5793cf21d4d40f28f14b4dfc3a74f005f72ea50908833414e72f7fe943d` |
| **artifact-32435666** — phi-2.Q4_K_M.gguf | Phi2 / P3 | phi2 | 2779683840 | MOSTLY_Q4_K_M / F32 | 2048 | gpt2; not present in GGUF / runtime default | `324356668fa5ba9f4135de348447bb2bbe2467eaa1b8fcfb53719de62fbd2499` |
| **artifact-af07a221** — phi-2.Q2_K.gguf | Phi2 / P3 | phi2 | 2779683840 | MOSTLY_Q2_K / F32 | 2048 | gpt2; not present in GGUF / runtime default | `af07a221ea51d3be7eabdc5fb9564a4c2af6cf8d6d277016ba2e86c5b4fef17f` |
| **artifact-28a89b4d** — Phi-3-mini-4k-instruct-Q4_K_M.gguf | Phi3 / P3 | phi3 | 3821079552 | MOSTLY_Q4_K_M / Q4_K | 4096 | llama/default; embedded GGUF chat_template (279 chars) | `28a89b4ddb5766355f24e362ae4078b4c35b9ca9568df5fc9e6d9aeee4dee834` |
| **artifact-8a83c7fb** — Phi-3-mini-4k-instruct-q4.gguf | Phi3 / P3 | phi3 | 3821079552 | MOSTLY_Q4_K_M / Q4_K | 4096 | llama/default; embedded GGUF chat_template (269 chars) | `8a83c7fb9049a9b2e92266fa7ad04933bb53aa1e85136b7b30f1b8000ff2edef` |
| **smollm-135m** — SmolLM-135M Q4_0 | SmolLM / P3 | llama | 134515008 | MOSTLY_Q4_0 / Q4_0 | 2048 | gpt2/smollm; embedded GGUF chat_template (196 chars) | `eb2c714d40d4b35ba4b8ee98475a06d51d8080a17d2d2a75a23665985c739b94` |

## 4. Artifacts, paths, backends, observed VRAM and availability

| Key | Size (GiB) | Original artifact path(s) | Available / verified backends | Runtime states | Required VRAM / observed peak | Unavailable / failure reason (exact runtime text) |
|---|---:|---|---|---|---|---|
| **deepseek-coder-1.3b-q4** | 0.81 | `/home/petr/.cache/huggingface/hub/models--TheBloke--deepseek-coder-1.3B-instruct-GGUF/snapshots/4595af8c3dff738094bd6c86054dfb5a90d5c41e/deepseek-coder-1.3b-instruct.Q4_K_M.gguf`<br>`/home/petr/Projects/Python/deepseek-coder-1.3b-instruct.Q4_K_M.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 0.81 GiB; llama.cpp explicit CPU 16.0 tps; duplicate copies in HF cache and Projects/Python (identical SHA).; weights footprint 0.81 GiB; observed peaks: llamacpp:499MiB | — |
| **deepseek-coder-v2** | 9.65 | `/usr/share/ollama/.ollama/models/blobs/sha256-50ec78036433265965ed1afd0667c00c71c12aa70bcf383be462cb8e159db6c0` | Ollama (CUDA/hybrid); ENR native CUDA | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 9.65 GiB file; observed Ollama peak 11,631 MiB; ENR backend cuda peak 8,689 MiB but slow native path.; weights footprint 9.65 GiB; observed peaks: ollama:11631MiB, enr:8689MiB | — |
| **deepseek-moe-16b** | 6.25 | `/home/petr/.enr/models/verify-arch/deepseek-moe-16b-base-q2_k.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 6.25 GiB; llama.cpp explicit CPU 11.3 tps; ENR verify-arch artifact not catalog-registered.; weights footprint 6.25 GiB; observed peaks: llamacpp:499MiB | — |
| **deepseek-r1-7b** | 4.36 | `/home/petr/.ollama/models/blobs/sha256-96c415656d377afbff962f6cdb2394ab092ccbcbaab4b82525bc4ca800fe8a49` | ENR native CUDA | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 4.36 GiB file; ENR fused CUDA peak 5,179 MiB; running Ollama API does not expose legacy store name.; weights footprint 4.36 GiB; observed peaks: enr:5179MiB | — |
| **deepseek-r1-distill-3b** | 2.16 | `/home/petr/Downloads/evo/DeepSeek-R1-Distill-Llama-3B.Q5_K_M.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 2.16 GiB; llama.cpp explicit CPU 6.4 tps.; weights footprint 2.16 GiB; observed peaks: llamacpp:499MiB | — |
| **mimo** | 8.87 | `/home/petr/.enr/models/MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0/MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0.gguf`<br>`/usr/share/ollama/.ollama/models/blobs/sha256-c97c89c47c99b41bada8544236693deb8f40e2bc4979daf14a9acd9b153c787b` | Ollama (CUDA/hybrid); ENR native CUDA | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 8.9 GiB file; observed GPU peak 8,901 MiB (ENR), 8,873 MiB (Ollama).; weights footprint 8.87 GiB; observed peaks: ollama:8873MiB, enr:8901MiB | — |
| **nemotron-3.5** | 23.68 | `/usr/share/ollama/.ollama/models/blobs/sha256-5c19f6282f4fc51cb114cb6c876d70ca2fc3b9cf0fbd0a018d9908f4fe1f63b3` | Ollama (CUDA/hybrid); ENR native CUDA | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 23.7 GiB file; observed Ollama peak 14,905 MiB hybrid; ENR backend cuda peak 6,739 MiB (slow).; weights footprint 23.68 GiB; observed peaks: ollama:14905MiB, enr:6739MiB | — |
| **qwen3-14b** | 8.38 | `/usr/share/ollama/.ollama/models/blobs/sha256-500a8806e85ee9c83f3ae08420295592451379b4f8cf2d0f41c15dffeb6b81f0` | Ollama (CUDA/hybrid); ENR native CUDA | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 8.4 GiB file; observed GPU peak 9,487 MiB (Ollama), 9,437 MiB (ENR fused CUDA).; weights footprint 8.38 GiB; observed peaks: ollama:9487MiB, enr:9437MiB | — |
| **qwen3-8b** | 3.06 | `/home/petr/Downloads/evo/Qwen3-8B.Q2_K.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 3.06 GiB; only explicit CPU llama.cpp run verified (5.3 tps); no Ollama/ENR registration.; weights footprint 3.06 GiB; observed peaks: llamacpp:499MiB | — |
| **qwen3-coder-30b** | 17.28 | `/usr/share/ollama/.ollama/models/blobs/sha256-1194192cf2a187eb02722edcc3f77b11d21f537048ce04b67ccf8ba78863006a` | Ollama (CUDA/hybrid); ENR native (load/generation failed) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 17.3 GiB Q4_K_M file; observed Ollama GPU/hybrid peak 14,855 MiB with 15.0 GB resident VRAM split.; weights footprint 17.28 GiB; observed peaks: ollama:14855MiB, ollama:14855MiB, ollama:14855MiB, ollama:14855MiB, ollama:14855MiB, ollama:14855MiB, ollama:14855MiB | — |
| **qwen3-coder-next** | 78.99 | `/usr/share/ollama/.ollama/models/blobs/sha256-ab44d15ca172bc6204adb8fecb962811c9b801dccb8fadec3ccd451b557f6891` | Ollama (CUDA/hybrid); ENR native (load/generation failed) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 79.0 GiB Q8_0 file; observed Ollama GPU/hybrid peak 14,493 MiB (14.6 GB resident VRAM); ENR generation fails missing ssm_alpha tensor.; weights footprint 78.99 GiB; observed peaks: ollama:14493MiB, ollama:14493MiB | — |
| **qwen3.8** | 15.66 | `/usr/share/ollama/.ollama/models/blobs/sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d` | Ollama (CUDA/hybrid); ENR native (load/generation failed) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED, EVO_TASK_VERIFIED | 16.8 GiB Q4_K_M file (+0.93 GiB clip projector blob ac3714...); observed Ollama GPU/hybrid peak 14,951 MiB; ENR load fails d_model/num_heads divisibility.; weights footprint 15.66 GiB; observed peaks: ollama:14951MiB, ollama:14951MiB, ollama:14951MiB, ollama:14951MiB, ollama:14951MiB, ollama:14951MiB | — |
| **qwen4-35b-a3b** | 33.63 | `/home/petr/.enr/models/Qwen4-35B-A3B-BF16-00001-of-00003/Qwen4-35B-A3B-BF16-00001-of-00003.gguf` | ENR native (load/generation failed) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED | 33.6 GiB file; ENR CUDA load fails missing QSA indexer tensor blk.23.indexer.q_proj.weight; Ollama registration absent.; weights footprint 33.63 GiB | enr:Qwen4-35B-A3B-BF16-00001-of-00003: {"error":{"code":"START_FAILED","message":"Qwen4 QSA layer 23 is missing indexer tensor blk.23.indexer.q_proj.weight"}} |
| **qwen4-enr** | 33.60 | `/home/petr/.enr/models/qwen4/qwen4.gguf`<br>`/usr/share/ollama/.ollama/models/blobs/sha256-daea797ee6a0390bb39e5326cc8655400d2adaff038a9ef663991723546af1f5` | Ollama (failed load/generation); ENR native CUDA | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | Observed ENR CUDA/hybrid peak 14,855 MiB; 33.6 GiB file; Ollama load fails on unknown pre-tokenizer 'qwen4'.; weights footprint 33.60 GiB; observed peaks: enr:14855MiB | — |
| **deepseek-coder-1.3b-q5** | 0.93 | `/home/petr/Downloads/evo/deepseek-coder-1.3b-instruct.Q5_K_M.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 0.93 GiB; llama.cpp explicit CPU 10.9 tps.; weights footprint 0.93 GiB; observed peaks: llamacpp:499MiB | — |
| **deepseek-coder-33b** | 17.53 | `/home/petr/.ollama/models/blobs/sha256-065b9a7416ba28634cd4efc2cd3024d4755731c1275dc0286b81b01793185fbb` | ENR native (load/generation failed) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED | 17.5 GiB Q4_0; ENR load succeeds with explicit CPU fallback but generation exceeds 300s timeout; not EVO-verified.; weights footprint 17.53 GiB | enr:deepseek-coder:33b-instruct: timed out |
| **deepseek-coder-6.7b** | 3.56 | `/home/petr/.ollama/models/blobs/sha256-59bb50d8116b6a1f9bfbb940d6bb946a05554e591e30c8c2429ed6c854867ecb` | ENR native explicit fallback | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 3.56 GiB Q4_0; ENR explicitly reports fused_fallback_reason 'unsupported quantized weights (token_embd.weight)' and runs effectively CPU (~1.1 tps).; weights footprint 3.56 GiB; observed peaks: enr:621MiB | — |
| **deepseek-coder-6.7b-instruct** | 3.80 | `/home/petr/Projects/Python/deepseek-dev/deepseek-coder-6.7b-instruct.Q4_K_M.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 3.80 GiB; llama.cpp explicit CPU 4.4 tps.; weights footprint 3.80 GiB; observed peaks: llamacpp:499MiB | — |
| **deepseek-r1-32b** | 18.49 | `/home/petr/.ollama/models/blobs/sha256-6150cb382311b69f09cc0f9a1b69fc029cbd742b66bb8ec531aa5ecf5c613e93` | ENR native (load/generation failed) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED | 18.5 GiB Q4_K_M; ENR load fails cuMemAlloc failed: 2 (device allocation); not exposed by running Ollama.; weights footprint 18.49 GiB | enr:DeepSeek-R1:32b: {"error":{"code":"START_FAILED","message":"Device allocation failed: cuMemAlloc failed: 2"}} |
| **deepseek-r1-70b** | 39.60 | `/home/petr/.ollama/models/blobs/sha256-4cd576d9aa16961244012223abf01445567b061f1814b57dfef699e4cf8df339` | ENR native (load/generation failed) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED | 39.6 GiB Q4_K_M; ENR start request timed out after 420s; no load completion; not exposed by running Ollama.; weights footprint 39.60 GiB | enr:DeepSeek-R1:70b: start request timed out after 420.0347s; no model became loaded; ENR catalog loaded list empty after timeout |
| **minitron-4b-q4** | 2.51 | `/home/petr/.enr/models/cuda-verify/Minitron-4B-Base-Q4_K_M.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 2.51 GiB; Nemotron-family base artifact; llama.cpp explicit CPU 6.3 tps verified.; weights footprint 2.51 GiB; observed peaks: llamacpp:501MiB | — |
| **nemotron-h-8b** | 2.94 | `/home/petr/.enr/models/verify-arch/nvidia_Nemotron-H-8B-Reasoning-128K-Q2_K.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 2.94 GiB; llama.cpp explicit CPU 5.0 tps.; weights footprint 2.94 GiB; observed peaks: llamacpp:499MiB | — |
| **qwen2.5-0.5b** | 0.46 | `/home/petr/.enr/models/verify-arch/qwen2.5-0.5b-instruct-q4_k_m.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 0.46 GiB; llama.cpp explicit CPU 25.7 tps.; weights footprint 0.46 GiB; observed peaks: llamacpp:499MiB | — |
| **qwen2.5-1.5b** | 1.04 | `/home/petr/.enr/models/cuda-verify/Qwen2.5-1.5B-Instruct-Q4_K_M.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 1.04 GiB; llama.cpp explicit CPU 15.3 tps.; weights footprint 1.04 GiB; observed peaks: llamacpp:499MiB | — |
| **qwen3-0.6b** | 0.37 | `/home/petr/.enr/models/cuda-verify/Qwen3-0.6B-Q4_K_M.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 0.37 GiB; llama.cpp explicit CPU 29.7 tps; ENR cuda-verify artifact.; weights footprint 0.37 GiB; observed peaks: llamacpp:499MiB | — |
| **llama3-8b** | 4.34 | `/home/petr/.ollama/models/blobs/sha256-6a0746a1ec1aef3e7ec53868f220ff6e389f6f8ef87a01d77c96807de94ca2aa` | ENR native explicit fallback | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 4.34 GiB Q4_0; ENR fused_fallback_reason unsupported quantized weights; effective CPU ~1.0 tps.; weights footprint 4.34 GiB; observed peaks: enr:943MiB | — |
| **llama3.1-8b** | 4.58 | `/home/petr/.ollama/models/blobs/sha256-667b0c1932bc6ffc593ed1d03f895bf2dc8dc6df21db3042284a6f4416b06a29` | ENR native CUDA | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 4.58 GiB; ENR fused CUDA peak 5,433 MiB; legacy Ollama API name not registered.; weights footprint 4.58 GiB; observed peaks: enr:5433MiB | — |
| **llama3.2-3b** | 1.88 | `/home/petr/.enr/models/llama3.2-3b/Llama-3.2-3B-Instruct-Q4_K_M.gguf`<br>`/usr/share/ollama/.ollama/models/blobs/sha256-dde5aa3fc5ffc17176b5e8bdc82f587b24b2678c6c66101bf7da77af9f7ccdff` | Ollama (CUDA/hybrid); ENR native CUDA; llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 1.88 GiB; Ollama peak 2,979 MiB; ENR fused CUDA 2,583 MiB; llama.cpp CPU verified explicit CPU-only.; weights footprint 1.88 GiB; observed peaks: ollama:2979MiB, enr:2583MiB, llamacpp:499MiB | — |
| **artifact-7ec957ac** | 1.08 | `/home/petr/.enr/models/verify-arch/gemma-2b-it.Q2_K.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 1.08 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **artifact-f551e329** | 1.52 | `/home/petr/.enr/models/cuda-verify/gemma-2b-it.Q4_K_M.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 1.52 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **gemma-3-12b** | 6.80 | `/home/petr/.lmstudio/models/lmstudio-community/gemma-3-12b-it-GGUF/gemma-3-12b-it-Q4_K_M.gguf` | llama.cpp CPU explicit (local build has no CUDA backend) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED | 6.80 GiB; llama.cpp explicit CPU 2.4 tps; low-priority family, not assigned engineering tasks.; weights footprint 6.80 GiB; observed peaks: llamacpp:499MiB | — |
| **artifact-e0aee850** | 1.59 | `/home/petr/.enr/models/verify-arch/gemma-2-2b-it-Q4_K_M.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 1.59 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **artifact-b1baabd6** | 0.24 | `/home/petr/.enr/models/verify-arch/gemma-3-270m-it-Q4_K_M.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 0.24 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **artifact-d156a515** | 0.27 | `/home/petr/.enr/models/cuda-verify/gemma-3-270m-it-Q8_0.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 0.27 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **artifact-6f96e579** | 1.77 | `/home/petr/.enr/models/verify-arch/Minitron-4B-Base-Q2_K.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 1.77 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **artifact-32435666** | 1.67 | `/home/petr/.enr/models/cuda-verify/phi-2.Q4_K_M.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 1.67 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **artifact-af07a221** | 1.09 | `/home/petr/.enr/models/verify-arch/phi-2.Q2_K.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 1.09 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **artifact-28a89b4d** | 2.23 | `/home/petr/.enr/models/cuda-verify/Phi-3-mini-4k-instruct-Q4_K_M.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 2.23 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **artifact-8a83c7fb** | 2.23 | `/home/petr/.enr/models/verify-arch/Phi-3-mini-4k-instruct-q4.gguf` | GGUF artifact discovered; llama.cpp CPU backend available but not executed | ARTIFACT_DISCOVERED | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark.; weights footprint 2.23 GiB | Discovered local GGUF; low-priority verify-arch/quant variant; not runtime-benchmarked in this benchmark. |
| **smollm-135m** | 0.09 | `/usr/share/ollama/.ollama/models/blobs/sha256-eb2c714d40d4b35ba4b8ee98475a06d51d8080a17d2d2a75a23665985c739b94` | Ollama (CUDA/hybrid) | ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED | 0.09 GiB; Ollama peak 679 MiB; tiny baseline model.; weights footprint 0.09 GiB; observed peaks: ollama:679MiB | — |

## 5. Runtime evidence detail (all engines and attempts)

### deepseek-coder-1.3b-q4 — DeepSeek-Coder-1.3B-Instruct Q4_K_M
- Artifact: `04cebb6fafa40ae628cf6bfeb76032ec792852f54020c559ad0a56b9f2839118`, 0.81 GiB, architecture `llama`, params `1346471936`, context `16384`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['deepseek-coder-1.3b-instruct.Q4_K_M'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=209.60t/s decode=16.00t/s elapsed=6.60s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL`.

### deepseek-coder-v2 — DeepSeek-Coder-V2-Lite-Instruct 15.7B Q4_K_M
- Artifact: `50ec78036433265965ed1afd0667c00c71c12aa70bcf383be462cb8e159db6c0`, 9.65 GiB, architecture `deepseek2`, params `15706484224`, context `163840`.
- Aliases: Ollama=['deepseek-coder-v2:16b-lite-instruct-q4_K_M'], ENR=['deepseek-coder-v2:16b-lite-instruct-q4_K_M'], llama.cpp=[].
- Ollama `deepseek-coder-v2:16b-lite-instruct-q4_K_M`: OK load=4.34s cold=5.01s decode=213.90t/s prefill=5098.04t/s peak=11631MiB VRAMresident=10.79GiB unload=True
- ENR native `deepseek-coder-v2:16b-lite-instruct-q4_K_M`: OK backend=cuda/cuda load=0.30s decode=9.08t/s prefill=8.93t/s peak=8689MiB unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL_JAVA_VERIFIED`.

### deepseek-moe-16b — DeepSeek-MoE-16B-Base Q2_K
- Artifact: `7137332d0c772429e26cddbb54ef0e0c76f98d872472817e98687b567116fa13`, 6.25 GiB, architecture `deepseek`, params `16375728128`, context `4096`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['deepseek-moe-16b-base-q2_k'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=76.20t/s decode=11.30t/s elapsed=13.84s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL`.

### deepseek-r1-7b — DeepSeek-R1-Distill-Qwen-7B Q4_K_M (legacy artifact)
- Artifact: `96c415656d377afbff962f6cdb2394ab092ccbcbaab4b82525bc4ca800fe8a49`, 4.36 GiB, architecture `qwen2`, params `7615616512`, context `131072`.
- Aliases: Ollama=['deepseek-r1:7b'], ENR=['deepseek-r1:7b'], llama.cpp=[].
- ENR native `deepseek-r1:7b`: OK backend=cuda/fused_cuda load=6.82s decode=154.40t/s prefill=838.89t/s peak=5179MiB unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL`.

### deepseek-r1-distill-3b — DeepSeek-R1-Distill-Llama-3B Q5_K_M
- Artifact: `9a705121318ecfd7944af47666d4f27a3d3bfd5634adb7d68765172bad3f5968`, 2.16 GiB, architecture `llama`, params `3212749888`, context `131072`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['DeepSeek-R1-Distill-Llama-3B.Q5_K_M'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=68.70t/s decode=6.40t/s elapsed=12.57s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL`.

### mimo — MiMo-V2.6-Distill-Qwen-9B-heretic Q8_0
- Artifact: `c97c89c47c99b41bada8544236693deb8f40e2bc4979daf14a9acd9b153c787b`, 8.87 GiB, architecture `qwen35`, params `8953803264`, context `262144`.
- Aliases: Ollama=['mimo-oracle:latest'], ENR=['MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0'], llama.cpp=[].
- Ollama `mimo-oracle:latest`: OK load=5.60s cold=6.66s decode=71.32t/s prefill=400.00t/s peak=8873MiB VRAMresident=8.14GiB unload=True
- ENR native `MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0`: OK backend=cuda/cuda load=0.39s decode=54.81t/s prefill=86.94t/s peak=8901MiB unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL_JAVA_VERIFIED`.

### nemotron-3.5 — Nemotron-3.5-Lightning 32.9B Q4_K_M
- Artifact: `5c19f6282f4fc51cb114cb6c876d70ca2fc3b9cf0fbd0a018d9908f4fe1f63b3`, 23.68 GiB, architecture `nemotron_h_moe`, params `32913266240`, context `1048576`.
- Aliases: Ollama=['nemotron-3.5-lightning:latest'], ENR=['nemotron-3.5-lightning:latest'], llama.cpp=[].
- Ollama `nemotron-3.5-lightning:latest`: OK load=17.77s cold=21.66s decode=20.56t/s prefill=245.44t/s peak=14905MiB VRAMresident=13.93GiB unload=True
- ENR native `nemotron-3.5-lightning:latest`: OK backend=cuda/cuda load=0.46s decode=1.84t/s prefill=2.53t/s peak=6739MiB unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL_JAVA_VERIFIED`.

### qwen3-14b — Qwen3-14B Q4_K_M
- Artifact: `500a8806e85ee9c83f3ae08420295592451379b4f8cf2d0f41c15dffeb6b81f0`, 8.38 GiB, architecture `qwen3`, params `14768307200`, context `40960`.
- Aliases: Ollama=['hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M'], ENR=['Qwen-Qwen3-14B-GGUF:Q4_K_M'], llama.cpp=[].
- Ollama `hf.co/Qwen/Qwen3-14B-GGUF:Q4_K_M`: OK load=4.37s cold=5.34s decode=77.46t/s prefill=2043.80t/s peak=9487MiB VRAMresident=8.74GiB unload=True
- ENR native `Qwen-Qwen3-14B-GGUF:Q4_K_M`: OK backend=cuda/fused_cuda load=14.16s decode=76.99t/s prefill=621.69t/s peak=9437MiB unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL_JAVA_VERIFIED`.

### qwen3-8b — Qwen3-8B Q2_K
- Artifact: `a075639b8c4f04d5d1243d10285001fe932233cf2c06ee23863c3bfb4b5e3a26`, 3.06 GiB, architecture `qwen3`, params `8190735360`, context `40960`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['Qwen3-8B.Q2_K'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=43.70t/s decode=5.30t/s elapsed=15.55s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL`.

### qwen3-coder-30b — Qwen3-Coder-30B-A3B Q4_K_M
- Artifact: `1194192cf2a187eb02722edcc3f77b11d21f537048ce04b67ccf8ba78863006a`, 17.28 GiB, architecture `qwen3moe`, params `30532122624`, context `262144`.
- Aliases: Ollama=['qwen3-coder:30b', 'qwen3-coder-30b-8k:latest', 'qwen3-coder-30b-16k:latest', 'qwen3-coder-30b-32k:latest', 'qwen3-coder-30b-64k:latest', 'qwen3-coder-30b-96k:latest', 'qwen3-coder-30b-128k:latest'], ENR=['qwen3-coder:30b', 'qwen3-coder-30b-8k:latest', 'qwen3-coder-30b-16k:latest', 'qwen3-coder-30b-32k:latest', 'qwen3-coder-30b-64k:latest', 'qwen3-coder-30b-96k:latest', 'qwen3-coder-30b-128k:latest'], llama.cpp=[].
- Ollama `qwen3-coder:30b`: OK load=8.03s cold=9.57s decode=61.57t/s prefill=1413.04t/s peak=14855MiB VRAMresident=13.94GiB unload=True
- Ollama `qwen3-coder-30b-8k:latest`: OK load=7.78s cold=9.39s decode=54.02t/s prefill=1181.82t/s peak=14855MiB VRAMresident=13.94GiB unload=True
- Ollama `qwen3-coder-30b-16k:latest`: OK load=8.52s cold=10.18s decode=38.48t/s prefill=1326.53t/s peak=14855MiB VRAMresident=13.94GiB unload=True
- Ollama `qwen3-coder-30b-32k:latest`: OK load=7.98s cold=9.55s decode=61.05t/s prefill=1354.17t/s peak=14855MiB VRAMresident=13.94GiB unload=True
- Ollama `qwen3-coder-30b-64k:latest`: OK load=7.72s cold=9.19s decode=59.73t/s prefill=1460.67t/s peak=14855MiB VRAMresident=13.94GiB unload=True
- Ollama `qwen3-coder-30b-96k:latest`: OK load=7.79s cold=9.34s decode=52.65t/s prefill=1452.51t/s peak=14855MiB VRAMresident=13.94GiB unload=True
- Ollama `qwen3-coder-30b-128k:latest`: OK load=7.99s cold=9.60s decode=43.96t/s prefill=1354.17t/s peak=14855MiB VRAMresident=13.94GiB unload=True
- ENR native `qwen3-coder:30b`: LOAD_FAILED — {"error":{"code":"START_FAILED","message":"ENR native model 'qwen3-coder:30b' is not executable by the native engine: No architecture adapter registered for family 'qwen3moe'"}}
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL_JAVA_VERIFIED`.

### qwen3-coder-next — Qwen3-Coder-Next 79.7B Q8_0
- Artifact: `ab44d15ca172bc6204adb8fecb962811c9b801dccb8fadec3ccd451b557f6891`, 78.99 GiB, architecture `qwen3next`, params `79674391296`, context `262144`.
- Aliases: Ollama=['qwen3-coder-next:q8_0', 'qwen3-coder-next:32k'], ENR=['qwen3-coder-next:q8_0', 'qwen3-coder-next:32k'], llama.cpp=[].
- Ollama `qwen3-coder-next:q8_0`: OK load=51.56s cold=78.09s decode=14.26t/s prefill=83.07t/s peak=14493MiB VRAMresident=13.58GiB unload=True
- Ollama `qwen3-coder-next:32k`: OK load=57.13s cold=72.02s decode=10.97t/s prefill=103.05t/s peak=14493MiB VRAMresident=13.58GiB unload=True
- ENR native `qwen3-coder-next:q8_0`: LOAD_OR_GENERATION_FAILED — {"content":"","model":"qwen3-coder-next:q8_0","local":true,"finish_reason":"error","prompt_tokens":26,"completion_tokens":0,"elapsed_ms":488,"provider_latency_ms":488,"tokenization_ms":0.253297,"prefill_ms":0,"decode_ms":0,"ttft_ms":0.253297,"prefill_tokens_pe
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL_JAVA_VERIFIED`.

### qwen3.8 — Qwen3.8 27.3B Q4_K_M
- Artifact: `f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d`, 15.66 GiB, architecture `qwen35`, params `27320697856`, context `262144`.
- Aliases: Ollama=['qwen3.8:latest', 'qwen3.8-8k:latest', 'qwen3.8-16k:latest', 'qwen3.8-24k:latest', 'qwen3.8-32k:latest', 'qwen3.8-64k:latest'], ENR=['qwen3.8:latest', 'qwen3.8-8k:latest', 'qwen3.8-16k:latest', 'qwen3.8-24k:latest', 'qwen3.8-32k:latest', 'qwen3.8-64k:latest'], llama.cpp=[].
- Ollama `qwen3.8:latest`: OK load=8.20s cold=18.51s decode=7.33t/s prefill=67.34t/s peak=14951MiB VRAMresident=12.86GiB unload=True
- Ollama `qwen3.8-8k:latest`: OK load=8.58s cold=18.96s decode=6.99t/s prefill=69.12t/s peak=14951MiB VRAMresident=12.86GiB unload=True
- Ollama `qwen3.8-16k:latest`: OK load=8.60s cold=18.93s decode=7.22t/s prefill=68.38t/s peak=14951MiB VRAMresident=12.86GiB unload=True
- Ollama `qwen3.8-24k:latest`: OK load=8.52s cold=19.43s decode=7.04t/s prefill=45.37t/s peak=14951MiB VRAMresident=12.86GiB unload=True
- Ollama `qwen3.8-32k:latest`: OK load=8.62s cold=18.96s decode=7.48t/s prefill=59.31t/s peak=14951MiB VRAMresident=12.86GiB unload=True
- Ollama `qwen3.8-64k:latest`: OK load=9.07s cold=20.08s decode=7.12t/s prefill=68.54t/s peak=14951MiB VRAMresident=12.86GiB unload=True
- ENR native `qwen3.8:latest`: LOAD_FAILED — {"error":{"code":"START_FAILED","message":"d_model (5120) not divisible by num_heads (24)"}}
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED, EVO_TASK_VERIFIED`; EVO task verification: `FULL`.

### qwen4-35b-a3b — Qwen4-35B-A3B BF16
- Artifact: `395c2816afa6350a6ad980d892c562912962d59c3057bde68c186536ead23bf1`, 33.63 GiB, architecture `qwen4exp`, params `18039978560`, context `1048576`.
- Aliases: Ollama=[], ENR=['Qwen4-35B-A3B-BF16-00001-of-00003'], llama.cpp=[].
- ENR native `Qwen4-35B-A3B-BF16-00001-of-00003`: LOAD_FAILED — {"error":{"code":"START_FAILED","message":"Qwen4 QSA layer 23 is missing indexer tensor blk.23.indexer.q_proj.weight"}}
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED`; EVO task verification: `NOT_RUN`.

### qwen4-enr — Qwen4-56B Q4_K_M (qwen4.gguf)
- Artifact: `daea797ee6a0390bb39e5326cc8655400d2adaff038a9ef663991723546af1f5`, 33.60 GiB, architecture `qwen4exp`, params `56376690560`, context `1048576`.
- Aliases: Ollama=['qwen4-oracle:latest'], ENR=['qwen4', 'qwen4-oracle:latest'], llama.cpp=[].
- Ollama `qwen4-oracle:latest`: LOAD_OR_GENERATION_FAILED — {"error":"llama-server process has terminated: exit status 1: error loading model: error loading model vocabulary: unknown pre-tokenizer type: 'qwen4'\nerror loading model: error loading model vocabulary: unknown pre-tok
- ENR native `qwen4`: OK backend=cuda/cuda load=0.49s decode=11.02t/s prefill=10.04t/s peak=14855MiB unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL`.

### deepseek-coder-1.3b-q5 — DeepSeek-Coder-1.3B-Instruct Q5_K_M
- Artifact: `d5dcc2a484498b412b8bf5821b0ef2a7ea2e1984b37d15e14344259068d19a31`, 0.93 GiB, architecture `llama`, params `1346471936`, context `16384`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['deepseek-coder-1.3b-instruct.Q5_K_M'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=159.90t/s decode=10.90t/s elapsed=4.97s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### deepseek-coder-33b — DeepSeek-Coder-33B-Instruct Q4_0 (legacy artifact)
- Artifact: `065b9a7416ba28634cd4efc2cd3024d4755731c1275dc0286b81b01793185fbb`, 17.53 GiB, architecture `llama`, params `33342991360`, context `16384`.
- Aliases: Ollama=['deepseek-coder:33b-instruct'], ENR=['deepseek-coder:33b-instruct'], llama.cpp=[].
- ENR native `deepseek-coder:33b-instruct`: LOAD_OR_GENERATION_FAILED — timed out
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED`; EVO task verification: `NOT_RUN`.

### deepseek-coder-6.7b — DeepSeek-Coder-6.7B Q4_0 (legacy artifact)
- Artifact: `59bb50d8116b6a1f9bfbb940d6bb946a05554e591e30c8c2429ed6c854867ecb`, 3.56 GiB, architecture `llama`, params `6740512768`, context `16384`.
- Aliases: Ollama=['deepseek-coder:6.7b'], ENR=['deepseek-coder:6.7b'], llama.cpp=[].
- ENR native `deepseek-coder:6.7b`: OK backend=cuda/cuda load=4.15s decode=1.08t/s prefill=2.71t/s peak=621MiB fallback='unsupported quantized weights (token_embd.weight)' unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### deepseek-coder-6.7b-instruct — DeepSeek-Coder-6.7B-Instruct Q4_K_M
- Artifact: `92da6238854f2fa902d8b2ad79d548536af1d3ab06821f323bd5bbcea2013276`, 3.80 GiB, architecture `llama`, params `6740512768`, context `16384`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['deepseek-coder-6.7b-instruct.Q4_K_M'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=63.20t/s decode=4.40t/s elapsed=25.89s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### deepseek-r1-32b — DeepSeek-R1-32B Q4_K_M (legacy artifact)
- Artifact: `6150cb382311b69f09cc0f9a1b69fc029cbd742b66bb8ec531aa5ecf5c613e93`, 18.49 GiB, architecture `qwen2`, params `32763876352`, context `131072`.
- Aliases: Ollama=['DeepSeek-R1:32b'], ENR=['DeepSeek-R1:32b'], llama.cpp=[].
- ENR native `DeepSeek-R1:32b`: LOAD_FAILED — {"error":{"code":"START_FAILED","message":"Device allocation failed: cuMemAlloc failed: 2"}}
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED`; EVO task verification: `NOT_RUN`.

### deepseek-r1-70b — DeepSeek-R1-70B Q4_K_M (legacy artifact)
- Artifact: `4cd576d9aa16961244012223abf01445567b061f1814b57dfef699e4cf8df339`, 39.60 GiB, architecture `llama`, params `70553706560`, context `131072`.
- Aliases: Ollama=['DeepSeek-R1:70b'], ENR=['DeepSeek-R1:70b'], llama.cpp=[].
- ENR native `DeepSeek-R1:70b`: LOAD_FAILED — start request timed out after 420.0347s; no model became loaded; ENR catalog loaded list empty after timeout
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED`; EVO task verification: `NOT_RUN`.

### minitron-4b-q4 — Minitron-4B-Base Q4_K_M
- Artifact: `d9ce641918a5d410e2eeaf964c11810b766190d9b520357c47a998151bdad368`, 2.51 GiB, architecture `nemotron`, params `4190509056`, context `4096`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['Minitron-4B-Base-Q4_K_M'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=120.00t/s decode=6.30t/s elapsed=14.92s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### nemotron-h-8b — Nemotron-H-8B-Reasoning-128K Q2_K
- Artifact: `dcd51eba859f78de0544405cdf8d2ce67aa8fb106effbfdb829d7888065c6edd`, 2.94 GiB, architecture `nemotron_h`, params `8100852736`, context `1048576`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['nvidia_Nemotron-H-8B-Reasoning-128K-Q2_K'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=23.30t/s decode=5.00t/s elapsed=16.72s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### qwen2.5-0.5b — Qwen2.5-0.5B-Instruct Q4_K_M
- Artifact: `74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db`, 0.46 GiB, architecture `qwen2`, params `630167424`, context `32768`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['qwen2.5-0.5b-instruct-q4_k_m'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=219.50t/s decode=25.70t/s elapsed=3.81s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### qwen2.5-1.5b — Qwen2.5-1.5B-Instruct Q4_K_M
- Artifact: `6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e`, 1.04 GiB, architecture `qwen2`, params `1777088000`, context `32768`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['Qwen2.5-1.5B-Instruct-Q4_K_M'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=174.60t/s decode=15.30t/s elapsed=6.79s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### qwen3-0.6b — Qwen3-0.6B Q4_K_M
- Artifact: `ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a`, 0.37 GiB, architecture `qwen3`, params `596049920`, context `40960`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['Qwen3-0.6B-Q4_K_M'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=365.00t/s decode=29.70t/s elapsed=3.98s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### llama3-8b — Llama-3-8B Q4_0 (legacy artifact)
- Artifact: `6a0746a1ec1aef3e7ec53868f220ff6e389f6f8ef87a01d77c96807de94ca2aa`, 4.34 GiB, architecture `llama`, params `8030261248`, context `8192`.
- Aliases: Ollama=['llama3:8b'], ENR=['llama3:8b'], llama.cpp=[].
- ENR native `llama3:8b`: OK backend=cuda/cuda load=5.03s decode=0.99t/s prefill=2.73t/s peak=943MiB fallback='unsupported quantized weights (token_embd.weight)' unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### llama3.1-8b — Llama-3.1-8B Q4_K_M (legacy artifact)
- Artifact: `667b0c1932bc6ffc593ed1d03f895bf2dc8dc6df21db3042284a6f4416b06a29`, 4.58 GiB, architecture `llama`, params `8030261312`, context `131072`.
- Aliases: Ollama=['llama3.1:8b'], ENR=['llama3.1:8b'], llama.cpp=[].
- ENR native `llama3.1:8b`: OK backend=cuda/fused_cuda load=7.78s decode=138.82t/s prefill=1436.97t/s peak=5433MiB unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL_JAVA_VERIFIED`.

### llama3.2-3b — Llama-3.2-3B-Instruct Q4_K_M
- Artifact: `dde5aa3fc5ffc17176b5e8bdc82f587b24b2678c6c66101bf7da77af9f7ccdff`, 1.88 GiB, architecture `llama`, params `3212749888`, context `131072`.
- Aliases: Ollama=['llama3.2:3b'], ENR=['llama3.2:3b'], llama.cpp=['llama3.2-3b'].
- Ollama `llama3.2:3b`: OK load=2.98s cold=3.39s decode=213.48t/s prefill=8571.43t/s peak=2979MiB VRAMresident=2.39GiB unload=True
- ENR native `llama3.2:3b`: OK backend=cuda/fused_cuda load=2.01s decode=281.82t/s prefill=2379.91t/s peak=2583MiB unload=True
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=114.30t/s decode=7.00t/s elapsed=13.60s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `PARTIAL`.

### gemma-3-12b — Gemma-3-12B-IT Q4_K_M
- Artifact: `9610e3e07375303f6cd89086b496bcc1ab581177f52042eff536475a29283ba2`, 6.80 GiB, architecture `gemma3`, params `11765788416`, context `131072`.
- Aliases: Ollama=[], ENR=[], llama.cpp=['gemma-3-12b-it-Q4_K_M'].
- llama.cpp CPU (explicit `-ngl 0`): OK prompt=18.30t/s decode=2.40t/s elapsed=45.28s leftover=''
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

### smollm-135m — SmolLM-135M Q4_0
- Artifact: `eb2c714d40d4b35ba4b8ee98475a06d51d8080a17d2d2a75a23665985c739b94`, 0.09 GiB, architecture `llama`, params `134515008`, context `2048`.
- Aliases: Ollama=['smollm:135m'], ENR=['smollm:135m'], llama.cpp=[].
- Ollama `smollm:135m`: OK load=1.67s cold=1.82s decode=719.10t/s prefill=16875.00t/s peak=679MiB VRAMresident=0.14GiB unload=True
- States: `ARTIFACT_DISCOVERED, ARCHITECTURE_REGISTERED, CUDA_LOAD_VERIFIED, GENERATION_VERIFIED, BENCHMARKED`; EVO task verification: `NOT_RUN`.

## 6. Ollama context-variant aliases sharing artifacts

| Alias | Shared artifact SHA | Configured num_ctx / params snippet | Runtime status | Decode t/s (warm) | Cold elapsed s | Peak VRAM MiB | Cleanup |
|---|---|---|---|---:|---:|---:|---|
| `qwen3-coder-30b-128k:latest` | `1194192cf2a187eb…` | 131072 — top_p                          0.8; num_ctx                        131072; repeat_penalty                 1.05; stop                           "<\|im_start\|>"; stop                           "<\|im_end\|>"; stop                           "<\|endoftext\|>"; temperature                    0.7; top_k        | GENERATION_VERIFIED | 43.96 | 9.60 | 14855 | True |
| `qwen3-coder-30b-16k:latest` | `1194192cf2a187eb…` | 16384 — repeat_penalty                 1.05; stop                           "<\|im_start\|>"; stop                           "<\|im_end\|>"; stop                           "<\|endoftext\|>"; temperature                    0.7; top_k                          20; top_p                          0.8; num_ctx          | GENERATION_VERIFIED | 38.48 | 10.18 | 14855 | True |
| `qwen3-coder-30b-32k:latest` | `1194192cf2a187eb…` | 32768 — stop                           "<\|im_start\|>"; stop                           "<\|im_end\|>"; stop                           "<\|endoftext\|>"; temperature                    0.7; top_k                          20; top_p                          0.8; num_ctx                        32768; repeat_penalty  | GENERATION_VERIFIED | 61.05 | 9.55 | 14855 | True |
| `qwen3-coder-30b-64k:latest` | `1194192cf2a187eb…` | 65536 — stop                           "<\|im_start\|>"; stop                           "<\|im_end\|>"; stop                           "<\|endoftext\|>"; temperature                    0.7; top_k                          20; top_p                          0.8; num_ctx                        65536; repeat_penalty  | GENERATION_VERIFIED | 59.73 | 9.19 | 14855 | True |
| `qwen3-coder-30b-8k:latest` | `1194192cf2a187eb…` | 8192 — temperature                    0.7; top_k                          20; top_p                          0.8; num_ctx                        8192; repeat_penalty                 1.05; stop                           "<\|im_start\|>"; stop                           "<\|im_end\|>"; stop                        | GENERATION_VERIFIED | 54.02 | 9.39 | 14855 | True |
| `qwen3-coder-30b-96k:latest` | `1194192cf2a187eb…` | 98304 — num_ctx                        98304; repeat_penalty                 1.05; stop                           "<\|im_start\|>"; stop                           "<\|im_end\|>"; stop                           "<\|endoftext\|>"; temperature                    0.7; top_k                          20; top_p          | GENERATION_VERIFIED | 52.65 | 9.34 | 14855 | True |
| `qwen3-coder-next:32k` | `ab44d15ca172bc62…` | 32768 — num_ctx                        32768; temperature                    1; top_k                          40; top_p                          0.95 | GENERATION_VERIFIED | 10.97 | 72.02 | 14493 | True |
| `qwen3.8-16k:latest` | `f5f1dd8920d417aa…` | 16384 — temperature                    1; top_k                          20; top_p                          0.95; draft_num_predict              4; min_p                          0; num_ctx                        16384; presence_penalty               0; repeat_penalty                 1 | GENERATION_VERIFIED | 7.22 | 18.93 | 14951 | True |
| `qwen3.8-24k:latest` | `f5f1dd8920d417aa…` | 24576 — draft_num_predict              4; min_p                          0; num_ctx                        24576; presence_penalty               0; repeat_penalty                 1; temperature                    1; top_k                          20; top_p                          0.95 | GENERATION_VERIFIED | 7.04 | 19.43 | 14951 | True |
| `qwen3.8-32k:latest` | `f5f1dd8920d417aa…` | 32768 — num_ctx                        32768; presence_penalty               0; repeat_penalty                 1; temperature                    1; top_k                          20; top_p                          0.95; draft_num_predict              4; min_p                          0 | GENERATION_VERIFIED | 7.48 | 18.96 | 14951 | True |
| `qwen3.8-64k:latest` | `f5f1dd8920d417aa…` | 65536 — top_k                          20; top_p                          0.95; draft_num_predict              4; min_p                          0; num_ctx                        65536; presence_penalty               0; repeat_penalty                 1; temperature                    1 | GENERATION_VERIFIED | 7.12 | 20.08 | 14951 | True |
| `qwen3.8-8k:latest` | `f5f1dd8920d417aa…` | 8192 — top_p                          0.95; draft_num_predict              4; min_p                          0; num_ctx                        8192; presence_penalty               0; repeat_penalty                 1; temperature                    1; top_k                          20 | GENERATION_VERIFIED | 6.99 | 18.96 | 14951 | True |

## 7. Non-GGUF Hugging Face safetensors artifacts (discovered, not executable by local GGUF runtimes without conversion)

| Model | Config path | model_type / architectures | hidden / layers / heads | max positions | vocab | dtype | Execution state |
|---|---|---|---|---:|---:|---|---|
| DeepSeek-V2-Lite-Chat (HF safetensors) | `/home/petr/.cache/huggingface/hub/models--deepseek-ai--DeepSeek-V2-Lite-Chat/snapshots/85864749cd611b4353ce1decdb286193298f64c7/config.json` | deepseek_v2 / ['DeepseekV2ForCausalLM'] | 2048 / 27 / 16 | 163840 | 102400 | bfloat16 | ARTIFACT_DISCOVERED only; no GGUF conversion permitted in benchmark; no local runtime registers safetensors |
| DeepSeek-Coder-V2-Lite-Base (forge-input safetensors) | `/home/petr/workspace/forge-input/DeepSeek-Coder-V2-Lite-Base/config.json` | deepseek_v2 / ['DeepseekV2ForCausalLM'] | 2048 / 27 / 16 | 163840 | 102400 | bfloat16 | ARTIFACT_DISCOVERED only; no GGUF conversion permitted in benchmark; no local runtime registers safetensors |
| deepseek-coder-6.7b-base (forge-input safetensors) | `/home/petr/workspace/forge-input/deepseek-coder-6.7b-base/config.json` | llama / ['LlamaForCausalLM'] | 4096 / 32 / 32 | 16384 | 32256 | bfloat16 | ARTIFACT_DISCOVERED only; no GGUF conversion permitted in benchmark; no local runtime registers safetensors |

## 8. Exclusions and non-language artifacts

- `deepseek-coder-6.7b-base-adapted:latest` (Ollama blob 13.48 GB) is an EVO Forge adapted model, excluded as EVO-trained variant; original base weights under `/home/petr/workspace/forge-input/deepseek-coder-6.7b-base` are inventoried separately above.
- Ollama/ENR EVO models (`evo`, `evo-*`, `tiny-evo`, `test-evo-*`, `test_model`, `test-model`, `e2e-real-model`, `final-snapshot-evo`, `evo-aaa-*`, `evo-e2e-project-*`, `evo_model`) and service tags (`dcode:latest`, `dstudio:latest`, `enr:latest`, `tryst:latest`) are excluded.
- `/home/petr/workspace/forge-output/**` and `/home/petr/workspace/self-dev/**` contain EVO experimental outputs and duplicate test copies; excluded.
- `llama.cpp/models/ggml-vocab-*.gguf` are vocabulary test fixtures, not runnable language models; `mmproj-model-f16.gguf` is a multimodal projector component for Gemma 3; both excluded from model ranking.
- `sentence-transformers/all-MiniLM-L6-v2` (safetensors/openvino embedding model) is not an engineering LLM; discovered but excluded from engineering model ranking.
- Duplicate copies of identical DeepSeek-Coder-1.3B Q4_K_M exist in Hugging Face cache and `/home/petr/Projects/Python` (same SHA-256 `04cebb6fafa40ae6…`); deduplicated once in matrix and both paths are listed.

## 9. Matrix limitations

- Runtime states for unexecuted low-priority verify-arch quant variants (e.g., Phi/Gemma/Minitron Q2 variants) are `ARTIFACT_DISCOVERED`; their GGUF metadata/SHA-256 is recorded, but they were not benchmarked to respect the stated priority focus (Qwen/Qwen-Coder/Qwen35/Qwen4, MiMo, DeepSeek, Nemotron) and are not claimed as verified.
- LLM runtime behavior for ENR was verified on the running ENR 2.6.12-SNAPSHOT service on `127.0.0.1:28780`; Ollama on `127.0.0.1:11434`; llama.cpp on the local CPU-only build. No runtime binaries were rebuilt or reconfigured.
- Cleanup limitation/incident: ENR-native Qwen4 long-prompt engineering T1 hit the 900 s benchmark timeout while ENR's synchronous prefill remained active. ENR removed the model from the catalog but logged `Unloaded model qwen4 (backend close deferred to active generation)`; `/api/v1/inference/cancel` accepted `cancelled:true` for the active session but prefill did not return promptly. No ENR service kill was attempted because it is a user service. Subsequent `qwen4-enr` T2 and an initial llama.cpp engineering attempt were marked `BLOCKED_BASELINE` (GPU used ~14,851–14,853 MiB) rather than tested on an unclean baseline. ENR eventually released the backend after the blocking native prefill returned (~27 min after timeout), GPU returned to 501 MiB baseline, and the llama.cpp engineering subset was re-run cleanly. Runtime performance evidence for Qwen4 was already captured with short prompts before this incident, and remaining Qwen4 long-prompt tasks were not re-attempted to avoid another multi-minute blocking prefill.
