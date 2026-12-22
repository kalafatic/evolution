# FORGE RTX 5070 Ti Performance Report

**Date:** 2026-12-21
**Repository:** `/home/petr/git/evolution-221126`
**Evidence directory:** `forge-gpu-rtx5070ti-evidence/`

## 1. Executive summary

On the verified `NVIDIA GeForce RTX 5070 Ti` (Blackwell, SM 12.0, 16 GB VRAM), the optimized
Forge training kernel path reduced measured step time by **25.7%** on workload W1 and **24.4%**
on workload W2 compared with the reproducible legacy baseline kernel set, while producing
identical loss trajectories (to displayed precision) and negligible final-weight differences
(max absolute difference `< 8e-5`, relative L2 `~2e-8–5e-8`).

| Workload | Mode | Avg step ms | Tokens/s | GPU util avg (measured window) | GPU util max | Peak Forge VRAM | Loss first → last |
|---|---|---:|---:|---:|---:|---:|---|
| W1 (`V=512, D=256, H=8, L=8, F=1024, T=128, B=4`, 8,655,104 params) | baseline (`legacy` kernel set) | 163.9602 | 3098.31 | 95.57% | 100% | 241,172,480 B | 6.0047 → 4.8440 |
| W1 | optimized | 121.7613 | 4172.10 | 97.15% | 99% | 239,075,328 B | 6.0047 → 4.8440 |
| W2 (`V=1024, D=256, H=8, L=4, F=1024, T=256, B=4`, 4,720,896 params) | baseline (`legacy` kernel set) | 154.0739 | 6620.20 | 89.44% | 100% | 169,869,312 B | 6.9627 → 5.9978 |
| W2 | optimized | 116.4956 | 8755.69 | 94.42% | 98% | 169,869,312 B | 6.9627 → 5.9978 |

Improvement ratios (baseline / optimized):

- W1: step time `1.346x` (25.7% reduction); tokens/s `1.347x`.
- W2: step time `1.322x` (24.4% reduction); tokens/s `1.322x`.

The end-to-end benefit comes from three kernel-level optimizations, not only GEMM: the baseline's
single-address atomic gradient-norm kernel and atomic attention-backward dK path were the dominant
costs in these workloads. GEMM microbenchmarks separately show up to ~1.9x higher FP32 GEMM
throughput on the largest measured tile, with bit-identical outputs across the tested shapes.

## 2. Environment

| Item | Value |
|---|---|
| GPU | NVIDIA GeForce RTX 5070 Ti, SM 12.0, total VRAM 16,611,278,848 bytes |
| Driver | 595.112.07, driver CUDA 13.2 |
| Runtime | OpenJDK 25 (FFM stable API), NVRTC from `/usr/local/lib/ollama/cuda_v13/` |
| ENR runtime | Shared ENR CUDA context + allocator (`usesSharedEnrRuntime=true`) |
| Concurrent GPU activity | External `/usr/local/lib/ollama/llama-server` active (PIDs recorded in `gpu_env_before_benchmark.txt` / `gpu_env_after_benchmark.txt`); no external process was stopped or unloaded |
| Forge benchmark reserve | `-Devo.forge.gpu.enr.reserve.bytes=268435456` (256 MiB) to keep explicit ENR coexistence headroom under the externally loaded GPU; this is a benchmark configuration, while the product default remains 512 MiB |

`nvidia-smi` reports device-wide utilization/memory including the external process; the measured
window statistics below therefore include that shared device activity. The external process was
present before and after both W1 and W2 runs.

## 3. Benchmark methodology

Harness sources are preserved in `forge-gpu-rtx5070ti-evidence/harness/`:

- `Bench.java` — runs the real `GpuTrainingEngine.Session` through
  `ForgeTrainingRuntime.open(...)` / `openSession(...)` (the same admission and ENR-shared path
  used by Forge), with deterministic initial weights (`GpuTrainingEngine.initWeights`, seed 42),
  deterministic inputs/labels/masks, identical sequence batches per step, warmup steps excluded
  from statistics, and per-step wall/forward/backward/optimizer timing.
- `GemmBench.java` — CUDA-event microbenchmark of generic `gemm` vs SM120 `gemm_tiled32` with
  numerical comparison for each shape.
- `CompareWeights.java` — compares final `float` parameter dumps between baseline and optimized
  runs.

Configuration:

- Baseline mode: `-Devo.forge.kernel.set=legacy` → generic `gemm`, per-element atomic
  `grad_norm_sq_legacy`, combined atomic `attn_bwd_dqdk_legacy`.
- Optimized mode: default → capability-selected `gemm_tiled32`, block-reduction `grad_norm_sq`,
  split atomic-free `attn_bwd_dq` + fully parallel `attn_bwd_dk`.
- Sampling: `nvidia-smi` query loop at 100 ms intervals for device utilization, memory used/free,
  power and SM clock; statistics are computed over samples inside the measured-step window.
- Learning rate `1e-4` (bounded synthetic benchmark; selected to keep the loss stable over the
  measured horizon). No production training run was started.

## 4. W1 detailed results

Config: `vocab=512, dModel=256, heads=8, blocks=8, dff=1024, seqLen=128, batch=4, warmup=3,
measured steps=30, seed=42, lr=1e-4`.

| Metric | Baseline | Optimized | Change |
|---|---:|---:|---:|
| Avg wall step (ms) | 163.9602 | 121.7613 | **-25.74%** |
| Median wall step (ms) | 160.1833 | 123.3841 | -22.97% |
| P90 wall step (ms) | 176.0866 | 126.6489 | -28.07% |
| Forward avg (ms) | 37.0631 | 36.9681 | ~0% |
| Backward avg (ms) | 100.9214 | 66.2920 | **-34.31%** |
| Optimizer avg (ms) | 13.5128 | 1.2581 | **-90.69%** |
| Tokens/s avg | 3098.31 | 4172.10 | **+34.66%** |
| Steps/s avg | 6.0990 | 8.2128 | +34.66% |
| GPU utilization avg / max | 95.57% / 100% | 97.15% / 99% | device saturated in both |
| GPU memory used (window avg/max, device-wide MiB) | 15113 / 15113 | 15113 / 15113 | unchanged external envelope |
| Measured GPU samples | 51 | 39 | 100 ms cadence |
| Peak Forge VRAM (bytes) | 241,172,480 | 239,075,328 | ~-0.9% |
| ENR allocated during session (bytes) | 204,465,152 | 204,465,152 | identical |
| ENR allocated after close / active count | 0 / 0 | 0 / 0 | no leak |
| Triggered loss first → last | 6.0047 → 4.8440 | 6.0047 → 4.8440 | identical |
| Validation loss before → after | 6.6712 → 6.6865 | 6.6712 → 6.6865 | identical |
| Final weight L2 | 178.6240 | 178.6240 | identical to 4 dp |
| Max abs final-weight difference | — | — | `3.6598e-5` |
| Mean abs / relative L2 weight difference | — | — | `1.033e-8` / `2.414e-8` |

Validation loss is flat because the vocabulary is large and only a short bounded run was
performed; the held-out tokens are not all visited by training. This is a benchmark property, not
a quality regression: the training quality gates are covered in Section 7.

## 5. W2 detailed results

Config: `vocab=1024, dModel=256, heads=8, blocks=4, dff=1024, seqLen=256, batch=4, warmup=2,
measured steps=15, seed=42, lr=1e-4`.

| Metric | Baseline | Optimized | Change |
|---|---:|---:|---:|
| Avg wall step (ms) | 154.0739 | 116.4956 | **-24.39%** |
| Median wall step (ms) | 155.8960 | 111.4611 | -28.50% |
| P90 wall step (ms) | 159.1450 | 131.8764 | -17.14% |
| Forward avg (ms) | 34.8297 | 37.2330 | +6.9% (noise/KV shape) |
| Backward avg (ms) | 101.9864 | 68.3757 | **-32.95%** |
| Optimizer avg (ms) | 7.4654 | 0.5540 | **-92.58%** |
| Tokens/s avg | 6620.20 | 8755.69 | **+32.25%** |
| GPU utilization avg / max | 89.44% / 100% | 94.42% / 98% | device saturated |
| GPU memory used (window avg/max, device-wide MiB) | 15047 / 15047 | 15047 / 15047 | unchanged external envelope |
| Measured GPU samples | 25 | 19 | 100 ms cadence |
| Peak Forge VRAM (bytes) | 169,869,312 | 169,869,312 | identical |
| ENR allocated during session (bytes) | 135,103,488 | 135,103,488 | identical |
| ENR allocated after close / active count | 0 / 0 | 0 / 0 | no leak |
| Triggered loss first → last | 6.9627 → 5.9978 | 6.9627 → 5.9978 | identical |
| Final weight L2 | 130.6102 | 130.6102 | identical to 4 dp |
| Max abs / mean abs / relative L2 final-weight difference | — | — | `7.1829e-5` / `1.2014e-8` / `4.929e-8` |

## 6. GEMM microbenchmark (CUDA events)

Source evidence: `forge-gpu-rtx5070ti-evidence/benchmark/gemm_microbench_final.csv` and `.log`.
All runs: 30 timed launches after warmup, CUDA event timing; `max_abs_diff_vs_generic=0.0`
(bit-exact outputs for all tested shapes).

| M | N | K | ta | tb | Generic ms | Tiled32 ms | Generic GFLOP/s | Tiled32 GFLOP/s | Speedup |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 256 | 1024 | 256 | 0 | 0 | 0.08763 | 0.04399 | 1531.7 | 3050.9 | **1.99x** |
| 256 | 256 | 1024 | 0 | 1 | 0.07299 | 0.04052 | 1838.8 | 3312.6 | **1.80x** |
| 256 | 256 | 256 | 0 | 0 | 0.06275 | 0.05400 | 534.7 | 621.4 | 1.16x |
| 256 | 1024 | 256 | 0 | 1 | 0.04761 | 0.03136 | 2819.3 | 4280.3 | **1.52x** |
| 256 | 256 | 256 | 1 | 0 | 0.02187 | 0.02016 | 1534.4 | 1664.5 | 1.08x |
| 256 | 1024 | 1024 | 0 | 0 | 0.14733 | 0.07635 | 3644.1 | 7032.1 | **1.93x** |
| 512 | 2048 | 512 | 0 | 0 | 0.27356 | 0.13685 | 3925.0 | 7845.9 | **2.00x** |

The end-to-end training gain is dominated by the gradient-norm and attention-backward
optimizations: a standalone kernel probe measured `grad_norm_sq` at ~13.7 ms per optimizer step
before block reduction, and `attn_bwd_dqdk` at ~2.8 ms per call in the legacy atomic form. The
optimizer-phase drop from ~13.5 ms to ~1.26 ms and backward-phase drop from ~101 ms to ~66 ms in
W1 match those findings.

## 7. Quality and numerical verification

### 7.1 Baseline/optimized equivalence

- W1 final weights: `maxAbsDiff=3.6598e-5`, `meanAbsDiff=1.0330e-8`, `relL2=2.4145e-8`
  over 8,655,104 parameters (`forge-gpu-rtx5070ti-evidence/benchmark/quality_weight_diff_w1.txt`).
- W2 final weights: `maxAbsDiff=7.1829e-5`, `meanAbsDiff=1.2014e-8`, `relL2=4.9288e-8`
  over 4,720,896 parameters (`quality_weight_diff_w2.txt`).
- Per-step marked losses are identical at 4 decimal places across all measured steps in both
  workloads.

### 7.2 Forge training/evaluation quality gates executed

| Test / gate | Result |
|---|---|
| `GpuSyntheticLearningTest.testDeterministicCycleIsLearned` (seqLen 256, learn cycle far below ln(vocab)) | PASS (also passes in legacy kernel mode) |
| `GpuSyntheticLearningTest.testInitialLossIsNearUniformBaseline` | PASS |
| `GpuTrainingFunctionalTest` (genuine loss decrease, GPU forward matches CPU reference, forwardLoss == accumulate loss) | 3/3 PASS |
| `GpuAdapterCpuParityTest` (EvoLlmModel forward == GPU engine forward, weight layout parity) | PASS (`maxAbsDiff=1.3113E-6`) |
| `ForgeGpuStreamingWeightUpdateTest` (host model receives trained weights, checkpoint moments non-zero, token counts) | PASS (`hostWeightDelta=0.015997`, steps=16, tokens=512) |
| `GpuStreamingLrScheduleTest` (D1 calibration/horizon fix on GPU streaming path) | PASS |
| `CpuGpuSchedulerParityTest`, `GpuSchedulerMathTest`, `GpuTrainingTelemetryTest` | PASS |
| `GpuTrainingThroughputPilotTest` (bounded 40-step Forge pilot through the adapter/ENR backend) | PASS (`6,681 tok/s`, device labeled `EVO-CUDA ... (ENR shared CUDA runtime)`) |
| `GpuSmallProfileSmokeTest` (48.9M-parameter SMALL profile, 8 samples, 64-token sequences) | PASS in final full-suite run (requires sufficient free VRAM; under external contention it can fail with a visible OOM diagnostic) |
| `GpuKernelInvariantTest` (masked `softmax_ce` rows zeroed on dirty/recycled buffers) | PASS |
| `GpuBundleWiringTest` (OSGi bundle exports/embedded jar/no duplicate identity) | 8/8 PASS |

## 8. GPU utilization evidence

Per-sample evidence files:

- `benchmark/final2_w1_baseline_gpu_samples.csv` / `final2_w1_optimized_gpu_samples.csv`
- `benchmark/final2_w2_baseline_gpu_samples.csv` / `final2_w2_optimized_gpu_samples.csv`
- `benchmark/final2_*.json` (`gpuSamples.measuredWindow` summaries)
- `gpu/gpu_env_before_benchmark.txt`, `gpu/gpu_env_after_benchmark.txt`,
  `gpu/nvidia-smi-current.txt`

Observed device-wide utilization in measured windows: W1 95.6%→97.2% avg (100%/99% max), W2
89.4%→94.4% avg (100%/98% max), with GPU power ~110–114 W and SM clocks ~2.84–2.90 GHz. These
readings include any background activity of the external `llama-server`; it remained alive and
retained its allocations before/after the runs.

## 9. Limitations and caveats

- The benchmark ran under concurrent external GPU load; device-wide memory/utilization includes
  that process. The Forge memory evidence is additionally reported from CUDA free-memory deltas
  and ENR allocation counters (`peakForgeUsedBytes`, `enrAllocatedBytesPeakInSteps`).
- Benchmark workloads are bounded synthetic training workloads (8.66M and 4.72M parameters), not
  a long production refinement. Relative speedups may differ on larger models where forward and
  other kernels have different shares; the GEMM microbenchmark quantifies the kernel-level gain
  separately.
- `nvidia-smi` sampling at 100 ms can miss sub-100 ms spikes; per-step timing and CUDA-event
  phase timings are the authoritative timing evidence.
- Benchmark runs used an explicit 256 MiB ENR reserve override to operate safely alongside the
  external loaded model; product defaults remain 512 MiB and the policy is configurable.
- No claims are made for AMD/Intel GPUs or other NVIDIA architectures; SM120 exact selection was
  verified on the RTX 5070 Ti and generic fallback selection is unit-tested with synthetic
  capability snapshots.

## 10. Reproduction

Harness compilation and execution used:

```bash
CP="/home/petr/git/evolution-221126/eu.kalafatic.evolution.gpu/target/classes:\
/home/petr/.m2/repository/ai/enr/enr-compute-cuda/2.6.12-SNAPSHOT/enr-compute-cuda-2.6.12-SNAPSHOT.jar:\
/home/petr/.m2/repository/ai/enr/enr-compute/2.6.12-SNAPSHOT/enr-compute-2.6.12-SNAPSHOT.jar:\
/home/petr/.m2/repository/ai/enr/enr-compute-cpu/2.6.12-SNAPSHOT/enr-compute-cpu-2.6.12-SNAPSHOT.jar:\
/home/petr/.m2/repository/ai/enr/enr-core/2.6.12-SNAPSHOT/enr-core-2.6.12-SNAPSHOT.jar"
javac -cp "$CP" -d /tmp/evo-forge-gpu/classes \
  /tmp/evo-forge-gpu/Bench.java /tmp/evo-forge-gpu/GemmBench.java /tmp/evo-forge-gpu/CompareWeights.java

# W1 baseline / optimized
java --enable-native-access=ALL-UNNAMED -Devo.forge.gpu.enr.reserve.bytes=268435456 \
  -Devo.forge.kernel.set=legacy -cp "/tmp/evo-forge-gpu/classes:$CP" \
  Bench --mode=baseline --out=/tmp/evo-forge-gpu/results/final2_w1_baseline \
  --warmup=3 --steps=30 --vocab=512 --dmodel=256 --heads=8 --blocks=8 --dff=1024 \
  --seq=128 --batch=4 --seed=42 --lr=0.0001

java --enable-native-access=ALL-UNNAMED -Devo.forge.gpu.enr.reserve.bytes=268435456 \
  -cp "/tmp/evo-forge-gpu/classes:$CP" \
  Bench --mode=optimized --out=/tmp/evo-forge-gpu/results/final2_w1_optimized \
  --warmup=3 --steps=30 --vocab=512 --dmodel=256 --heads=8 --blocks=8 --dff=1024 \
  --seq=128 --batch=4 --seed=42 --lr=0.0001

# W2 uses --vocab=1024 --blocks=4 --seq=256 --warmup=2 --steps=15 (same other flags).
# GEMM microbenchmark:
java --enable-native-access=ALL-UNNAMED -cp "/tmp/evo-forge-gpu/classes:$CP" \
  GemmBench /tmp/evo-forge-gpu/results/gemm_microbench_final.csv 30
```

Harness sources are also copied under `forge-gpu-rtx5070ti-evidence/harness/`.
