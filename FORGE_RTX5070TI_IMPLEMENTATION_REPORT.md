# FORGE RTX 5070 Ti Implementation Report

**Date:** 2026-12-21
**Repository:** `/home/petr/git/evolution-221126`
**ENR repository:** `/home/petr/git/enr-221126`
**Status:** IMPLEMENTED and VERIFIED (with explicitly listed limitations)

## 1. Executive summary

The Forge training stack now has a reusable GPU hardware adapter layer and a verified NVIDIA
CUDA implementation tested on an actual NVIDIA GeForce RTX 5070 Ti (Blackwell, SM 12.0, 16 GB
VRAM). Hardware detection, kernel planning and shared CUDA context/allocation lifecycle reuse
the existing ENR CUDA infrastructure. Forge training algorithms remain free of vendor checks and
continue to use the existing `GpuTrainingEngine` NVRTC kernels, model layout and checkpoint
format.

Verified outcomes:

- Real GPU forward, backward and AdamW training runs through `GpuTrainingAdapter` →
  `ForgeTrainingRuntime` → `NvidiaGpuHardwareAdapter` → ENR shared CUDA runtime.
- No second CUDA context or native allocator is created when ENR is available; ENR allocation
  accounting returns to zero after session/runtime close.
- GPU module test suite: **34 tests, 0 failures, 0 errors, 0 skipped** (16 test classes).
- Tycho/OSGi Forge/GPU regression run: **22 tests, 0 failures, 0 errors, 0 skipped**
  (`BUILD SUCCESS`).
- Legacy-kernel A/B subset also passes (`-Devo.forge.kernel.set=legacy`; 15 tests).
- Bounded benchmark improvement: **25.7% lower step time on W1 and 24.4% lower step time on
  W2**, with identical loss trajectories and negligible final-weight differences.
- Several real correctness/memory defects were found and fixed during verification (masked-row
  stale gradients, session scratch leak, session close synchronization, attention kernel
  parameter-contract mismatch, shared-context `cuMemGetInfo_v2` signature mismatch).

Verification evidence is stored under `forge-gpu-rtx5070ti-evidence/`.

## 2. Verified hardware and runtime environment

| Item | Observed value |
|---|---|
| GPU | `NVIDIA GeForce RTX 5070 Ti` |
| Compute capability | `12.0` (Blackwell / `BLACKWELL_SM120`) |
| Total VRAM (CUDA driver) | `16,611,278,848` bytes (15,481 MiB; `nvidia-smi` reports 16,303 MiB) |
| Driver | `595.112.07` |
| Driver CUDA version (ENR detected) | `13.2` (`driver_cuda_version=13020`) |
| Java | OpenJDK 25 (`/usr/lib/jvm/java-25-openjdk-amd64`) |
| NVRTC | Runtime `libnvrtc.so.13` with Ollama CUDA vendor dependencies under `/usr/local/lib/ollama/cuda_v13/`; `nvcc` is not installed |
| Concurrent workload | External `/usr/local/lib/ollama/llama-server` remained active (typically ~9–14.5 GiB depending on its restart) throughout development/benchmarking; it was never interrupted or unloaded |
| ENR CUDA backend | `bridgeAvailable=true`, shared CUDA context bound, `usesSharedEnrRuntime=true` |

## 3. Confirmed requirements and root causes

1. **Adapter boundary requirement:** Forge training needs a hardware-independent contract
   exposing vendor, device, capability, memory, plan, allocation, execute, synchronize, release
   and metrics operations, with vendor-specific selection/planning outside training algorithms.
2. **ENR integration requirement:** Encountered existing ENR CUDA infrastructure provides verified
   device detection, capability profiles, kernel registry and process-wide shared CUDA context /
   allocation lifecycle. Re-inventing those would create competing runtime state.
3. **Correctness defects exposed during real verification:**
   - Attention kernels (`attn_fwd`, `attn_bwd_dv`, `attn_bwd_dqdk`) required a `blockIds`
     parameter for packed-sequence masking, but several call sites in legacy training paths and
     `Session.accumulate(null blockIds)` / `forwardLoss` passed the old parameter list. This
     caused a native `libcuda` crash in `cuLaunchKernel` due to a kernel-parameter count mismatch.
   - `softmax_ce` returned early for masked positions without writing their `dLogits` row. On
     freshly zeroed driver memory this was hidden, but after ENR's scratch-pool reused a
     previously used buffer, stale gradients corrupted the next backward pass (reproduced as
     synthetic-cycle loss divergence only after a prior session had been opened and closed).
   - `GpuTrainingEngine.Session.close()` did not free pre-allocated scratch buffers and did not
     synchronize before freeing persistent buffers. This leaked ~1.5 MB per small session and
     could return memory while kernels were still queued.
   - `CudaDevice` resolved `cuMemGetInfo_v2` with a spurious extra `int` argument and invoked
     legacy driver symbols while the ENR shared context was current, producing
     `cuMemGetInfo failed: invalid device context`; shared-context calls now delegate through ENR
     `CudaDriver`.
4. **Performance requirement:** Baseline-vs-optimized measurements needed a reproducible switch.
   The optimized path adds an exact-architecture SM 12.0 GEMM, a block-reduced gradient norm, and
   atomic-free split attention-backward dQ/dK kernels; baseline kernels remain selectable through
   `-Devo.forge.kernel.set=legacy`.

## 4. Files and components modified/created

### 4.1 ENR repository (`/home/petr/git/enr-221126`)

| File | Change |
|---|---|
| `enr-compute-cuda/src/main/java/ai/enr/compute/cuda/KernelOp.java` | Additive `TRAINING_*` operation constants used by the existing ENR `KernelRegistry` for Forge training operations. |

ENR was rebuilt/installed locally (`mvn -o -q -pl enr-compute-cuda -am install -DskipTests`) so
the Evolution GPU module compiles against the updated `KernelOp`. No ENR classes were copied into
Evolution source.

### 4.2 Evolution GPU module (`eu.kalafatic.evolution.gpu`)

#### New adapter package (`eu.kalafatic.evolution.gpu/src/main/java/eu/kalafatic/evolution/gpu/adapter/`)

`EnrCudaRuntimeBridge`, `ForgeTrainingRuntime`, `GpuAdapterFactory`, `GpuAdapterRegistry`,
`GpuBackendExecution`, `GpuBackend`, `GpuCapabilities`, `GpuDeviceInfo`, `GpuExecutionPlan`,
`GpuExecutionResult`, `GpuHardwareAdapter`, `GpuMemoryAllocation`, `GpuMemoryInfo`,
`GpuMemoryRequirements`, `GpuOperation`, `GpuOperationKind`, `GpuPerformanceMetrics`,
`GpuResourceCoordinator`, `GpuTrainingKernelCatalog`, `GpuTrainingKernelPolicy`, `GpuVendor`,
`HardwareCapabilityDetector`, `NvidiaCudaBackend`, `NvidiaGpuAdapterFactory`,
`NvidiaGpuHardwareAdapter`, `TrainingRequirements`.

#### Modified existing GPU files

| File | Change |
|---|---|
| `eu.kalafatic.evolution.gpu/pom.xml` | Added ENR Maven dependencies (`enr-compute-cuda`, `enr-compute`, `enr-compute-cpu`, `enr-core` 2.6.12-SNAPSHOT), keeping the standalone plain-jar packaging. |
| `.../cuda/CudaDevice.java` | Bind ENR shared context when bridge available; delegate allocation/free, memory query, copies, launches, synchronization and events to ENR `CudaDriver`/`CudaBackend`; do not destroy shared context in `close()`; cache resolved `CUfunction` handles with global-scoped segments; fix `cuMemGetInfo_v2` layout; synchronize before releasing allocations in `close()`; expose shared runtime diagnostics/counters. |
| `.../trainer/GpuTrainingEngine.java` | Added `gemm_tiled32` exact SM 12.0 GEMM, `layernorm_fwd`/`layernorm_bwd`, `copy_f32`; fixed all attention call sites to pass `blockIds`; fixed `softmax_ce` to explicitly zero masked `dLogits` rows; added optimized `grad_norm_sq` block reduction and atomic-free split `attn_bwd_dq`/`attn_bwd_dk` plus legacy baseline kernels; fixed `Session.close()` scratch release/synchronization and `forwardLogits` cleanup; added public `cudaSourceForTest()` wrapper. |
| `.../adapter/GpuTrainingKernelCatalog.java` | Registered training descriptors in ENR `KernelRegistry` including exact-architecture GEMM and split attention backward kernels; `copy_f32` tensor conversion; `host_device_memcpy` descriptor. |
| `.../adapter/GpuTrainingKernelPolicy.java` | Capability-based GEMM selection plus reproducible `legacy`/`baseline` kernel-set and GEMM overrides. |
| `.../adapter/GpuResourceCoordinator.java` | Fixed reservation handle creation and reporting; policy reserves/tracking. |
| `.../adapter/NvidiaGpuHardwareAdapter.java` | Track/only release adapter-owned logical reservations; execute/sync/metrics implementation. |
| `.../adapter/ForgeTrainingRuntime.java` | Runtime admission/release lifecycle and effective-configuration summary. |

#### New GPU tests

| File | Purpose |
|---|---|
| `eu.kalafatic.evolution.gpu/src/test/java/eu/kalafatic/evolution/gpu/adapter/GpuHardwareAdapterArchitectureTest.java` | Pure-logic and real-GPU adapter tests: capability mapping, ENR kernel registry selection (SM120 exact vs generic), registry failure isolation, coordinator reserve/deficit/reuse, shared ENR runtime binding, real detection/plan, oversized-plan rejection, execute success/failure propagation with kernel evidence, session close ENR allocation cleanup. |
| `eu.kalafatic.evolution.gpu/src/test/java/eu/kalafatic/evolution/gpu/trainer/GpuKernelInvariantTest.java` | Real-GPU regression: `softmax_ce` zeroes masked `dLogits` rows even when the buffer contains stale sentinel data. |

### 4.3 Forge trainer integration

| File | Change |
|---|---|
| `eu.kalafatic.evolution.forge.trainer/src/eu/kalafatic/evolution/forge/trainer/device/GpuTrainingAdapter.java` | Both training entry points (streaming and list/epoch paths) now open `ForgeTrainingRuntime` with `requirementsFrom(gpuCfg, microBatchSize, accumulationSteps, epochs)`, open the session through the adapter, expose `getHardwareAdapter()`, `getExecutionPlan()`, `getEffectiveExecutionConfiguration()`, and close the runtime after the session. Existing training/checkpoint/validation/fallback-visible error semantics preserved. |

### 4.4 OSGi bundle and build

| File | Change |
|---|---|
| `eu.kalafatic.evolution.gpu.bundle/META-INF/MANIFEST.MF` | Exports `eu.kalafatic.evolution.gpu.adapter`; adds unmodified ENR dependency jars to `Bundle-ClassPath`. |
| `eu.kalafatic.evolution.gpu.bundle/lib/gpu.jar` | Rebuilt/staged standalone GPU jar containing the adapter and fixed training kernels. |
| `eu.kalafatic.evolution.gpu.bundle/lib/enr-core.jar`, `enr-compute.jar`, `enr-compute-cpu.jar`, `enr-compute-cuda.jar` | Staged unmodified ENR dependency jars required for OSGi runtime reuse of ENR (no ENR source/class copying into Forge's jar). |
| `build.sh` | Corrected GPU jar artifact version to `2.6.12-SNAPSHOT`; stages ENR dependency jars alongside `gpu.jar` before the Tycho build. |

### 4.5 Evidence and reports added

- `FORGE_GPU_HARDWARE_ADAPTER_ARCHITECTURE.md`
- `FORGE_RTX5070TI_IMPLEMENTATION_REPORT.md`
- `FORGE_RTX5070TI_PERFORMANCE_REPORT.md`
- `forge-gpu-rtx5070ti-evidence/benchmark/`, `harness/`, `gpu/`, `tests/`, `build/`

Generated JVM crash logs from debugging are moved out of the repository to
`/tmp/evo-forge-gpu/crashlogs/`; pre-existing crash logs from earlier dates were left untouched.

## 5. Implementation decisions

1. **Reuse ENR rather than copy:** ENR remains authoritative for detection/profile/kernel
   registry/shared context/allocation lifecycle. Forge owns only the adapter abstractions and the
   existing NVRTC training kernel implementation.
2. **Logical reservations, not a new allocator:** `GpuMemoryAllocation` tracks admission and
   ownership; actual device pointers are allocated by ENR's shared backend or the existing
   `CudaDevice` path.
3. **Explicit failures:** `plan.fits=false` and allocation denials include exact deficit
   diagnostics. `GpuExecutionResult.failure` preserves exceptions. No CPU fallback occurs.
4. **Capability-driven kernel selection:** `gemm_tiled32` is selected by ENR kernel registry tier
   (`EXACT_ARCH`, Blackwell SM120). Non-SM120 capability snapshots select generic `gemm`.
5. **Reproducible baseline A/B:** legacy kernel set retains the pre-optimization GEMM, gradient
   norm reduction and attention backward kernels behind an explicit system property.
6. **OSGi runtime:** unmodified ENR dependency jars are embedded on the wrapper bundle's
   `Bundle-ClassPath` so Equinox resolves `ai.enr.*` without creating a Tycho p2 dependency or
   copying source.

## 6. Build and test verification (actually executed)

### 6.1 Builds

| Command | Result |
|---|---|
| `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -q -f eu.kalafatic.evolution.gpu/pom.xml -DskipTests package` | **PASS** (rc=0); produced `eu.kalafatic.evolution.gpu.native-2.6.12-SNAPSHOT.jar` |
| `JAVA_HOME=... ./mvnw -o -q -pl eu.kalafatic.evolution.forge.trainer -am -DskipTests compile` | **PASS** (rc=0) |
| `JAVA_HOME=... ./mvnw -o -pl eu.kalafatic.evolution.controller.tests -am -Dtest='...' -DfailIfNoTests=false -DextraJvmArgs='--enable-native-access=ALL-UNNAMED' verify` | **BUILD SUCCESS** (rc=0, Tycho/OSGi reactor, 22 tests) |

### 6.2 GPU module tests (final full suite)

Command:

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -q \
  -f eu.kalafatic.evolution.gpu/pom.xml test \
  -DargLine='-XX:ErrorFile=/tmp/evo-forge-gpu/hs_err_pid%p.log --enable-native-access=ALL-UNNAMED'
```

Result: **rc=0; 34 tests, 0 failures, 0 errors, 0 skipped** across 16 test classes, including:

- `GpuHardwareAdapterArchitectureTest`: 9 tests
- `GpuKernelInvariantTest`: 1 test
- `GpuTrainingFunctionalTest`: 3 tests
- `GpuSyntheticLearningTest`: 2 tests
- `GpuSmallProfileSmokeTest`: 1 test (passed when free VRAM was sufficient; it failed earlier during a window when an external `llama-server` left too little free VRAM — visible OOM diagnostic, no crash)
- `GpuCalibrationBenchmarkTest`: 4 tests
- `CudaDeviceMemoryReportingTest`: 3 tests
- Plus diagnostics, checkpoint, serializer, process, timing, memory estimator and severity tests.

Legacy-kernel subset command (`-Devo.forge.kernel.set=legacy` on adapter/functional/synthetic/
kernel-invariant tests): **15 tests, 0 failures, 0 errors, BUILD SUCCESS** (rc=0).

### 6.3 Tycho/OSGi Forge/GPU tests

Command:

```bash
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller.tests -am \
  -Dtest='GpuBundleWiringTest,GpuAdapterCpuParityTest,ForgeGpuStreamingWeightUpdateTest,GpuStreamingLrScheduleTest,CpuGpuSchedulerParityTest,GpuSchedulerMathTest,GpuTrainingThroughputPilotTest,RuntimeClassOriginTest,GpuTrainingTelemetryTest' \
  -DfailIfNoTests=false -DextraJvmArgs='--enable-native-access=ALL-UNNAMED' verify
```

Result: **BUILD SUCCESS; 22 tests, 0 failures, 0 errors, 0 skipped**. Evidence includes:

- `[GPU-CPU-PARITY] EvoLlmModel.forward == GpuTrainingEngine.forwardLogits (maxAbsDiff=1.3113E-6, weights=3632, tokens=12)`
- `[GPU-HOST] stepCount=16 hostWeightDelta=0.015997...; checkpointSteps=16 processedTokens=512 momentsNonZero=true`
- `[GPU-PILOT] params=6293760 seqLen=256 microBatch=32 steps=40; device=CUDA backend=EVO-CUDA (EVO-CUDA on NVIDIA GeForce RTX 5070 Ti (ENR shared CUDA runtime)); executedSteps=40 tokens=327680 elapsed=49046 ms throughput=6681 tok/s`
- `[D1-REGRESSION] GPU streaming LR schedule ... total observed steps=12`

## 7. CUDA execution evidence

- Real device/kernel execution is proven by `GpuHardwareAdapterArchitectureTest.adapterExecuteRecordsGpuEvidenceAndPropagatesFailure`
  (real `forwardLogits` through the adapter increases `kernelLaunchCount`, and an injected failure
  remains visible with `success=false`) and by the real-GPU functional/synthetic training tests.
- ENR coexistence evidence from the final benchmark JSONs (`forge-gpu-rtx5070ti-evidence/benchmark/final2_*.json`):
  - `bridgeAvailable=true`, `usesSharedEnrRuntime=true`
  - `allocatedBytesDuringSession=204,465,152` (W1) / `135,103,488` (W2)
  - `allocatedBytesAfterSessionClose=0`, `allocatedBytesAfterClose=0`, `activeCountAfterClose=0`
  - `allocationLeakBytes=0`
  - Shared context handles recorded (e.g., `72c804471670` in the W1 baseline run)
- Live `nvidia-smi` evidence is stored in
  `forge-gpu-rtx5070ti-evidence/gpu/gpu_env_before_benchmark.txt`,
  `gpu_env_after_benchmark.txt`, `nvidia-smi-current.txt`, and the per-run
  `*_gpu_samples.csv` files.
- External `llama-server` PIDs were enumerated before/after benchmark runs in the GPU environment
  logs; its process remained present and no external model was unloaded by this work.

## 8. Remaining issues and limitations

- **Test environment contention:** An external `llama-server` frequently occupied ~14 GiB VRAM.
  The SMALL-profile test failed during one low-free-VRAM window with an explicit ENR allocation
  OOM diagnostic and passed when free VRAM recovered (final full-suite run: PASS). Any future run
  on a contended GPU must be interpreted against live free VRAM.
- **Precision coverage:** Current training kernels are FP32. Adapter plans explicitly report that
  FP16/BF16, activation checkpointing and memory-efficient attention are not implemented by the
  existing training engine; no silent mixed-precision or dimension change is applied.
- **Other vendors:** AMD and Intel are extension points only; no placeholder/unverified factories
  exist.
- **OSGi packaging:** `build.sh` now stages unmodified ENR dependency jars into
  `eu.kalafatic.evolution.gpu.bundle/lib/`; a clean build must have the ENR 2.6.12-SNAPSHOT
  artifacts installed in the local Maven repository (the module already requires them to build).
- **Backward-compatible fallback:** If ENR runtime jars are absent or ENR initialization fails,
  `EnrCudaRuntimeBridge` reports the exact reason and `CudaDevice` retains the pre-existing
  Forge-native CUDA context path; this path is explicitly not the ENR-shared path. Forge adapter
  selection requires ENR detection and fails visibly with the bridge reason if unavailable.
- **No production training was launched**; only bounded tests and benchmarks were executed. No
  datasets or model weights were modified.

## 9. Manual verification

```bash
cd /home/petr/git/evolution-221126
JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o -q \
  -f eu.kalafatic.evolution.gpu/pom.xml test \
  -DargLine='--enable-native-access=ALL-UNNAMED'

JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./mvnw -o \
  -pl eu.kalafatic.evolution.controller.tests -am \
  -Dtest='GpuBundleWiringTest,GpuAdapterCpuParityTest,ForgeGpuStreamingWeightUpdateTest,GpuStreamingLrScheduleTest,CpuGpuSchedulerParityTest,GpuSchedulerMathTest,GpuTrainingThroughputPilotTest,RuntimeClassOriginTest,GpuTrainingTelemetryTest' \
  -DfailIfNoTests=false -DextraJvmArgs='--enable-native-access=ALL-UNNAMED' verify
```

Benchmark reproduction is documented in `FORGE_RTX5070TI_PERFORMANCE_REPORT.md`.
