# FORGE GPU Hardware Adapter Architecture

**Status:** IMPLEMENTED and VERIFIED on NVIDIA GeForce RTX 5070 Ti (Blackwell, SM 12.0, 16 GB VRAM)
**Repository:** `/home/petr/git/evolution-221126`
**Related ENR repository:** `/home/petr/git/enr-221126`
**Evidence directory:** `forge-gpu-rtx5070ti-evidence/`

## 1. Purpose and scope

This architecture makes Forge GPU training hardware-aware without putting vendor-specific or
compute-capability-specific conditions into Forge training algorithms. It preserves the existing
Forge model, dataset, tokenizer, training, checkpoint, export and evaluation pipeline and the
existing `GpuTrainingEngine` NVRTC training kernels.

The first fully implemented adapter family is NVIDIA CUDA. Detection, capability reporting,
kernel planning, shared CUDA context binding and device allocation lifecycle are reused from
the existing ENR CUDA infrastructure. AMD and Intel are explicit extension points only; no fake
or placeholder adapters are registered.

## 2. Architectural principles

- **Single source of truth for training math:** Forge still uses `GpuTrainingEngine` and its
  existing NVRTC CUDA-C training kernels. The adapter layer plans, admits, times, synchronizes
  and reports; it does not reimplement the transformer trainer.
- **Reuse ENR infrastructure:** `GpuDetector`, `GpuCapabilities`, `GpuProfile`, `KernelRegistry`,
  `KernelDescriptor`, `KernelQuery`, `KernelSelection`, `KernelTier`, `CudaBackend` and
  `CudaDriver` are reused from ENR. Training operation enum constants were added additively to
  ENR's `KernelOp`; no ENR source or class files were copied into Evolution.
- **No second CUDA runtime or allocator:** When ENR is available, `CudaDevice` binds the shared
  ENR CUDA context and delegates device allocation/free lifecycle, memory queries, transfers,
  launches, synchronization and events to the existing ENR runtime. `GpuMemoryAllocation` is a
  logical reservation/ownership handle, not a second native allocator.
- **No silent CPU fallback:** Adapter planning rejects infeasible workloads with exact deficit
  diagnostics. GPU operation failures are returned as failed `GpuExecutionResult` values and
  remain visible. A GPU runtime failure never silently executes on CPU.
- **No hardcoded device assumptions:** Model name, compute capability, driver/toolkit support,
  memory, shared-memory attributes, warp size and throughput-relevant limits come from live
  detection. The RTX 5070 Ti profile is discovered, not embedded as a universal rule.
- **Explicit compatibility boundary:** The existing `GpuTrainingEngine`/`GpuTrainingAdapter`
  training and checkpoint semantics are preserved. Existing engine failure behavior remains
  visible.

## 3. Component architecture

```
eu.kalafatic.evolution.forge.trainer
  GpuTrainingAdapter (existing Forge integration)
        |
        v
eu.kalafatic.evolution.gpu.adapter
  ForgeTrainingRuntime
        |
        +--> GpuAdapterRegistry ---> GpuAdapterFactory (extension point)
        |                                |
        |                                +--> NvidiaGpuAdapterFactory
        |                                          |
        |                                          v
        |                                 NvidiaGpuHardwareAdapter
        |                                   |-- HardwareCapabilityDetector
        |                                   |     |-- ENR GpuDetector / GpuCapabilities / GpuProfile
        |                                   |     +-- existing NvidiaGpuDetector (live nvidia-smi data)
        |                                   |-- GpuResourceCoordinator ---> GpuMemoryAllocation
        |                                   |-- GpuTrainingKernelPolicy
        |                                   |     |-- GpuTrainingKernelCatalog
        |                                   |     +-- ENR KernelRegistry / KernelDescriptor / KernelSelection
        |                                   +-- NvidiaCudaBackend
        |                                         +-- GpuTrainingEngine.Session / CudaDevice
        |
        +--> GpuExecutionPlan (requirements, memory breakdown, selected kernels, diagnostics)
        +--> GpuMemoryAllocation (logical reservation; idempotent release)
        +--> GpuOperation / GpuOperationKind / GpuExecutionResult / GpuPerformanceMetrics
```

### 3.1 Component responsibilities

| Component | Responsibility |
|---|---|
| `GpuHardwareAdapter` | Vendor-neutral contract: detect device, expose capabilities/memory, create execution plan, allocate logical memory, execute operations, synchronize, release, report metrics, open training session. |
| `GpuAdapterFactory` / `GpuAdapterRegistry` | Discover a real vendor adapter via registered factories. Reports explicit failure reasons when no adapter is available; no placeholder factories. |
| `NvidiaGpuAdapterFactory` / `NvidiaGpuHardwareAdapter` | NVIDIA CUDA implementation. Uses ENR detection and kernel registry; never embeds compute-capability branches in Forge training algorithms. |
| `HardwareCapabilityDetector` | Combines ENR hardware/toolkit capabilities with live driver/device data from the existing NVIDIA detector; separates hardware support, toolkit/driver support, supported formats, kernel features and execution capabilities. |
| `GpuCapabilities` / `GpuDeviceInfo` / `GpuMemoryInfo` | Immutable capability, device and live memory snapshots with explicit unavailable reasons. |
| `TrainingRequirements` / `GpuMemoryRequirements` | Hardware-independent description of a training request and its memory breakdown (parameters, gradients, AdamW moments, decay mask, activations, runtime overhead, ENR reserve, safety reserve). |
| `GpuResourceCoordinator` | Policy and admission control: applies configurable safety/ENR reserves, accounts active reservations per device, rejects impossible requests with exact deficit diagnostics, and supports idempotent release. Not a native allocator. |
| `GpuMemoryAllocation` | Logical reservation/ownership handle. Native memory remains owned by ENR shared lifecycle or the training session. |
| `GpuTrainingKernelCatalog` / `GpuTrainingKernelPolicy` | Declarative training kernel catalog registered in the existing ENR `KernelRegistry`. Capability-driven selection with explicit fallback reasons; `-Devo.forge.kernel.set=legacy` and `-Devo.forge.kernel.gemm=legacy` provide reproducible baseline A/B switches. |
| `GpuExecutionPlan` | Combined plan: effective micro-batch/accumulation/sequence/precision, memory breakdown, fits/reject decision, selected kernels, warnings and actionable alternatives. |
| `GpuOperation` / `GpuExecutionResult` / `GpuPerformanceMetrics` | Operation submission with adapter-owned synchronization, CUDA-event timing, failure propagation and live backend instrumentation. |
| `EnrCudaRuntimeBridge` | Reuses ENR `CudaBackend`: shared context, allocation/free lifecycle, allocation accounting, ENR capability snapshot. Reports unavailability explicitly if the optional ENR runtime cannot initialize. |
| `ForgeTrainingRuntime` | One-call Forge admission path: select adapter → create/validate plan → reserve logical budget → open session through adapter → release on close. Exposes plan and effective configuration diagnostics. |
| `GpuTrainingEngine` (existing) | Real GPU forward/backward/AdamW through NVRTC-compiled CUDA-C kernels. The optimized kernel set is selected through policy; legacy kernels remain available for A/B benchmarks. |

### 3.2 Request and execution flow

```mermaid
sequenceDiagram
    participant Forge as GpuTrainingAdapter / Forge
    participant Runtime as ForgeTrainingRuntime
    participant Registry as GpuAdapterRegistry
    participant Adapter as NvidiaGpuHardwareAdapter
    participant Plan as GpuResourceCoordinator
    participant ENR as ENR CudaBackend (shared context/allocator)
    participant Engine as GpuTrainingEngine (NVRTC kernels)

    Forge->>Runtime: open(requirementsFrom(gpuCfg, microBatch, accumulation, epochs))
    Runtime->>Registry: select()
    Registry->>Adapter: tryCreate()
    Runtime->>Adapter: createExecutionPlan(requirements)
    Adapter->>ENR: live memory/capabilities via bridge
    Adapter->>Plan: reserve(device, requiredBytes, ...)
    alt plan fits and reservation accepted
        Plan-->>Adapter: GpuMemoryAllocation
        Runtime->>Runtime: validate plan.fits()
        Forge->>Runtime: openSession(gpuCfg)
        Runtime->>Adapter: openTrainingSession(gpuCfg)
        Adapter->>Engine: new GpuTrainingEngine(cfg).openSession(cfg)
        Engine->>ENR: allocate device buffers via CudaDevice/EnrCudaRuntimeBridge
        loop training steps
            Forge->>Engine: accumulate(...) / optimizerStep()
            Engine->>ENR: kernel launches/copies/events on shared context
        end
        Forge->>Runtime: close() (after session close)
        Runtime->>Adapter: release()
        Adapter->>Plan: release owned logical reservations
        Engine-->>ENR: free session device buffers
    else infeasible
        Adapter-->>Runtime: GpuExecutionPlan(fits=false, deficit + alternatives)
        Runtime-->>Forge: IllegalStateException with diagnostic summary (no CPU fallback)
    end
```

### 3.3 Operation kinds

`GpuOperationKind` expresses training intent without vendor leakage:

`MATRIX_MULTIPLY`, `LINEAR_LAYER`, `EMBEDDING_LOOKUP`, `EMBEDDING_GRADIENT`,
`ATTENTION_FORWARD`, `ATTENTION_BACKWARD`, `FEED_FORWARD_FORWARD`, `FEED_FORWARD_BACKWARD`,
`LAYER_NORMALIZATION`, `RMS_NORMALIZATION`, `ACTIVATION`, `RESIDUAL`, `LOSS`,
`GRADIENT_ACCUMULATION`, `GRADIENT_CLIPPING`, `OPTIMIZER_UPDATE`, `WEIGHT_UPDATE`,
`TENSOR_CONVERSION`, `MEMORY_TRANSFER`, `FORWARD_PASS`, `BACKWARD_PASS`, `TRAINING_STEP`.

`GpuTrainingKernelCatalog` maps these to real functions present in the existing NVRTC
training source:

| Operation kind(s) | Kernel function | Selection tier |
|---|---|---|
| `MATRIX_MULTIPLY`, `LINEAR_LAYER`, `FORWARD_PASS` | `gemm_tiled32` (SM 12.0 exact architecture) or `gemm` fallback | `EXACT_ARCH` → `GENERIC_CUDA` |
| `EMBEDDING_LOOKUP` / `EMBEDDING_GRADIENT` | `embed_fwd` / `embed_bwd` | `GENERIC_CUDA` |
| `ATTENTION_FORWARD` | `attn_fwd` | `GENERIC_CUDA` |
| `ATTENTION_BACKWARD` | `attn_bwd_dq`, `attn_bwd_dk`, `attn_bwd_dv` (optimized split) / legacy `attn_bwd_dqdk_legacy` for baseline A/B | `GENERIC_CUDA` |
| `FEED_FORWARD_FORWARD` / `ACTIVATION` | `swiglu_fwd` | `GENERIC_CUDA` |
| `FEED_FORWARD_BACKWARD` | `swiglu_bwd` | `GENERIC_CUDA` |
| `RMS_NORMALIZATION` | `rmsnorm_fwd` / `rmsnorm_bwd` | `GENERIC_CUDA` |
| `LAYER_NORMALIZATION` | `layernorm_fwd` / `layernorm_bwd` | `GENERIC_CUDA` |
| `RESIDUAL` | `addv` | `GENERIC_CUDA` |
| `LOSS` | `softmax_ce` | `GENERIC_CUDA` |
| `GRADIENT_ACCUMULATION` | `add_into` | `GENERIC_CUDA` |
| `GRADIENT_CLIPPING` | `grad_norm_sq` (block reduction) / `grad_norm_sq_legacy` for baseline A/B | `GENERIC_CUDA` |
| `OPTIMIZER_UPDATE`, `WEIGHT_UPDATE`, `TRAINING_STEP` | `adamw` | `GENERIC_CUDA` |
| `TENSOR_CONVERSION` | `copy_f32` | `GENERIC_CUDA` |
| `MEMORY_TRANSFER` | `host_device_memcpy` | `GENERIC_CUDA` |

ENR `KernelOp` was extended additively with `TRAINING_*` constants so the catalog uses the
existing ENR registry and fallback hierarchy rather than a parallel planner.

### 3.4 Memory admission and ENR coexistence policy

`GpuResourceCoordinator` reads explicit policy properties (falling back to environment
variables when properties are absent). Values are not derived from a particular GPU model:

| Property | Environment variable | Default | Purpose |
|---|---|---|---|
| `evo.forge.gpu.reserve.fraction` | `EVO_FORGE_GPU_RESERVE_FRACTION` | `0.10` | Fraction of live free VRAM kept as a safety boundary. |
| `evo.forge.gpu.reserve.bytes` | `EVO_FORGE_GPU_RESERVE_BYTES` | unset (`-1`) | Explicit safety reserve overriding the fraction. |
| `evo.forge.gpu.enr.reserve.bytes` | `EVO_FORGE_GPU_ENR_RESERVE_BYTES` | `536870912` (512 MiB) | Headroom reserved for concurrent ENR inference allocations. |
| `evo.forge.gpu.enr.reserve.fraction` | `EVO_FORGE_GPU_ENR_RESERVE_FRACTION` | `0.0` | Optional additional fractional ENR reserve; takes the larger of bytes/fraction. |
| `evo.forge.gpu.enr.coexistence` | `EVO_FORGE_GPU_ENR_COEXISTENCE` | `true` | Enables the ENR reserve; does not disable ENR lifecycle cleanup. |

Admission computes:

`usable = free - safetyReserve - enrReserve - activeForgeReservations`

and rejects requests with an exception containing `required`, `free`, `usable`, positive
`deficit`, active reservations, reserves and memory source. `GpuExecutionPlan` includes an
exact deficit and actionable alternatives (release VRAM, adjust reserves, bounded sequence
length suggestion). No dimension is silently changed.

### 3.5 Shared context and allocation lifecycle

- ENR owns the process-wide shared CUDA context. `EnrCudaRuntimeBridge.tryGet()` initializes the
  existing ENR `CudaBackend`, calls `ensureFusedReady()`, and captures the current shared
  context handle via ENR `CudaDriver`.
- `CudaDevice` binds that context when the bridge is available, routes allocations/frees through
  ENR `CudaBackend` (`allocateDevice` / `freeDevicePtr`), and routes CUDA driver calls through
  ENR `CudaDriver` where ENR exposes them.
- `CudaDevice` never destroys the shared context. Its `close()` only synchronizes, frees
  Forge-owned shared allocations, and closes Forge's own FFM arena. ENR's context and active
  inference allocations survive.
- `GpuTrainingEngine.Session` owns its device buffers and explicitly synchronizes before freeing
  them; all persistent and scratch buffers are released on close (verified zero active ENR
  allocations after close).
- Whenever the optional ENR runtime cannot initialize, `EnrCudaRuntimeBridge` records an explicit
  unavailable reason and the Forge native `CudaDevice` context path remains available as the
  pre-existing lifecycle. No inference or model state is unloaded or modified.

### 3.6 Kernel execution policy and A/B switches

- Default (`optimized`) policy: exact-architecture `gemm_tiled32` when ENR capability selection
  chooses `EXACT_ARCH` (Blackwell SM 12.0), block-reduction `grad_norm_sq`, and split
  attention backward (`attn_bwd_dq` atomic-free + fully parallel `attn_bwd_dk`).
- `-Devo.forge.kernel.set=legacy` (or environment `EVO_FORGE_KERNEL_SET=legacy`) selects the
  pre-optimization baseline kernel set (`gemm`, `grad_norm_sq_legacy`,
  `attn_bwd_dqdk_legacy`) for reproducible baseline-vs-optimized measurements from the same
  source.
- `-Devo.forge.kernel.gemm=legacy` alone forces the generic GEMM while leaving the remaining
  optimized kernels active.
- The policy lives in the adapter package; `GpuTrainingEngine` asks the policy for kernel names
  rather than embedding compute-capability conditions.

### 3.7 Failure semantics and observability

- Device/toolkit incompatibility produces `UNSUPPORTED_DRIVER_RUNTIME` and an explicit reason in
  `GpuCapabilities` and `GpuDeviceInfo`.
- `GpuExecutionResult` preserves thrown errors and messages; failed operations are never silently
  retried on CPU.
- `GpuPerformanceMetrics` reports observed kernel launches, copies, allocation/free counts, active
  and peak bytes, ENR-tracked bytes, allocation/cleanup failures, live free/total VRAM, device
  utilization (when available), selected kernels and per-operation wall/GPU timing.
- Device memory failures preserve the requested bytes, live free memory, total memory and device
  name in the diagnostic message.

### 3.8 OSGi / Tycho packaging

- `eu.kalafatic.evolution.gpu` remains the standalone Maven jar compiled by `eu.kalafatic.evolution.gpu/pom.xml`
  against the stable Java 25 FFM API and the ENR Maven dependencies.
- `eu.kalafatic.evolution.gpu.bundle` remains the sole OSGi bundle identity
  (`eu.kalafatic.evolution.gpu`), exports `eu.kalafatic.evolution.gpu.cuda`,
  `.diag`, `.trainer` and `.adapter`, and embeds `lib/gpu.jar` plus the unmodified ENR dependency
  jars (`enr-core.jar`, `enr-compute.jar`, `enr-compute-cpu.jar`, `enr-compute-cuda.jar`) on its
  `Bundle-ClassPath`. This preserves ENR reuse inside Equinox without copying ENR source or
  repackaging ENR classes into Forge's jar.
- `build.sh` stages the updated `gpu.jar` (artifact version aligned to `2.6.12-SNAPSHOT`) and the
  ENR dependency jars before the Tycho reactor build.
- No Tycho target-platform dependency on an `ai.enr` OSGi bundle is required.

## 4. Future adapter extension

Adding a new vendor requires registering a real `GpuAdapterFactory` that implements
`GpuHardwareAdapter` and `GpuBackend`. Training code and `ForgeTrainingRuntime` do not change.
Documented extension contracts cover detection/capability mapping, plan validation, memory
reservation, operation timing/failure semantics, session lifecycle and metrics. No AMD/Intel
factory is registered until a real backend is verified.
