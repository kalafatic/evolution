package eu.kalafatic.evolution.forge.controller.diagnostics;

/**
 * Resource-aware execution decision evaluated before training starts.
 *
 * <p>Evaluates GPU VRAM, system RAM (JVM heap), model configuration and backend
 * capabilities, and selects a viable strategy: {@code GPU}, {@code GPU_REDUCED_MICROBATCH},
 * {@code CPU}, or {@code STOP} with an actionable {@link ForgeDiagnostic}. It never
 * silently changes model dimensions, vocabulary, sequence length or epochs to make a
 * workload fit — it only recommends an execution strategy and reports the material
 * consequences.</p>
 */
public final class ForgeResourcePreflight {

    public static final class Decision {
        public final ForgeExecutionStrategy strategy;
        public final ForgeDiagnostic diagnostic; // null when no problem
        public final int recommendedMicroBatch;
        public final int recommendedAccumulation;

        Decision(ForgeExecutionStrategy strategy, ForgeDiagnostic diagnostic,
                 int recommendedMicroBatch, int recommendedAccumulation) {
            this.strategy = strategy;
            this.diagnostic = diagnostic;
            this.recommendedMicroBatch = recommendedMicroBatch;
            this.recommendedAccumulation = recommendedAccumulation;
        }

        public boolean hasDiagnostic() {
            return diagnostic != null;
        }
    }

    private ForgeResourcePreflight() {}

    /**
     * Builds a runtime CUDA allocation-failure diagnostic (distinct from the preflight
     * INSUFFICIENT_VRAM case): a GPU allocation failed while training was already running.
     * Recovery is recoverable: retry after freeing GPU memory, continue on CPU from the
     * latest checkpoint, or cancel.
     */
    public static ForgeDiagnostic cudaAllocationFailed(long requiredBytes, long availableBytes,
                                                       String technicalDetails) {
        ForgeDiagnostic d = new ForgeDiagnostic(
                ForgeDiagnosticCategory.CUDA_ALLOCATION_FAILED, ForgeDiagnosticSeverity.ERROR,
                "CUDA memory allocation failed",
                "A GPU memory allocation failed while training was running. The latest valid "
                        + "checkpoint (if any) has been preserved, so training can resume without "
                        + "restarting from initialization. Other GPU workloads may be consuming VRAM.");
        d.affectedResource = "GPU VRAM";
        d.requiredAmount = requiredBytes;
        d.availableAmount = availableBytes;
        d.technicalDetails = technicalDetails == null ? "" : technicalDetails;
        d.executionPhase = "TRAINING";
        d.withAction(ForgeRecoveryAction.RETRY_GPU);
        d.withAction(ForgeRecoveryAction.CONTINUE_ON_CPU);
        d.withAction(ForgeRecoveryAction.RESUME_FROM_CHECKPOINT);
        d.withAction(ForgeRecoveryAction.INSPECT_GPU);
        d.withAction(ForgeRecoveryAction.CANCEL);
        d.recommendedAction = ForgeRecoveryAction.CONTINUE_ON_CPU;
        return d;
    }

    private static long usable(long bytes, double marginFraction) {
        return (long) (bytes * (1.0 - marginFraction));
    }

    /**
     * Decides the execution strategy.
     *
     * @param gpuAvailable          whether the CUDA backend initializes on this machine
     * @param gpuRequiredBytes      estimated GPU memory (persistent + scratch)
     * @param gpuFreeBytes          currently free GPU VRAM
     * @param cpuRequiredBytes      estimated CPU memory
     * @param cpuAvailableBytes     available JVM heap (e.g. {@code Runtime.maxMemory()})
     * @param microbatchReductionHelps whether reducing the microbatch actually lowers peak
     *                              memory for this backend (in the current per-sequence
     *                              accumulation design it generally does not)
     */
    public static Decision decide(boolean gpuAvailable, long gpuRequiredBytes, long gpuFreeBytes,
                                  long cpuRequiredBytes, long cpuAvailableBytes,
                                  int microBatch, int accumulation, boolean microbatchReductionHelps) {
        long gpuUsable = usable(gpuFreeBytes, 0.10);
        long cpuUsable = usable(cpuAvailableBytes, CpuMemoryEstimator.SAFETY_MARGIN_FRACTION);

        // 1. GPU fits as configured.
        if (gpuAvailable && gpuRequiredBytes <= gpuUsable) {
            return new Decision(ForgeExecutionStrategy.GPU, null, microBatch, accumulation);
        }

        // 2. GPU available but insufficient VRAM.
        if (gpuAvailable) {
            ForgeDiagnostic diag = new ForgeDiagnostic(
                    ForgeDiagnosticCategory.INSUFFICIENT_VRAM, ForgeDiagnosticSeverity.ERROR,
                    "Insufficient GPU VRAM",
                    "Training cannot start on the GPU because there is not enough available VRAM. "
                            + "Other GPU workloads may be consuming the available memory. "
                            + "Training has not started and no progress has been lost.");
            diag.affectedResource = "GPU VRAM";
            diag.requiredAmount = gpuRequiredBytes;
            diag.availableAmount = gpuFreeBytes;
            diag.executionPhase = "RESOURCE_PREFLIGHT";
            diag.withAction(ForgeRecoveryAction.RETRY_GPU);
            diag.withAction(ForgeRecoveryAction.INSPECT_GPU);
            diag.withAction(ForgeRecoveryAction.CANCEL);

            // If a smaller microbatch actually reduces peak memory, offer it; otherwise the
            // meaningful fallback is CPU (or stop) since the model itself must fit somewhere.
            if (microbatchReductionHelps) {
                diag.withAction(ForgeRecoveryAction.REDUCE_MICROBATCH);
                diag.recommendedAction = ForgeRecoveryAction.REDUCE_MICROBATCH;
                return new Decision(ForgeExecutionStrategy.GPU_REDUCED_MICROBATCH, diag,
                        Math.max(1, microBatch / 2), accumulation * 2);
            }

            // CPU fallback (if it fits).
            if (cpuRequiredBytes <= cpuUsable) {
                diag.withAction(ForgeRecoveryAction.CONTINUE_ON_CPU);
                diag.recommendedAction = ForgeRecoveryAction.CONTINUE_ON_CPU;
                return new Decision(ForgeExecutionStrategy.CPU, diag, microBatch, accumulation);
            }
            // Neither GPU nor CPU fits: the definitive blocker is that system RAM is also
            // insufficient for the fallback, so report INSUFFICIENT_SYSTEM_RAM.
            ForgeDiagnostic ramDiag = new ForgeDiagnostic(
                    ForgeDiagnosticCategory.INSUFFICIENT_SYSTEM_RAM, ForgeDiagnosticSeverity.ERROR,
                    "Insufficient GPU VRAM and system RAM",
                    "The GPU has insufficient VRAM and the CPU fallback also does not have enough "
                            + "system memory to run this training configuration. Training has not started.");
            ramDiag.affectedResource = "GPU VRAM + system RAM";
            ramDiag.requiredAmount = cpuRequiredBytes;
            ramDiag.availableAmount = cpuAvailableBytes;
            ramDiag.executionPhase = "RESOURCE_PREFLIGHT";
            ramDiag.withAction(ForgeRecoveryAction.INSPECT_GPU);
            ramDiag.withAction(ForgeRecoveryAction.INSPECT_SYSTEM_RAM);
            ramDiag.withAction(ForgeRecoveryAction.CANCEL);
            ramDiag.recommendedAction = ForgeRecoveryAction.CANCEL;
            return new Decision(ForgeExecutionStrategy.STOP, ramDiag, microBatch, accumulation);
        }

        // 3. GPU unavailable.
        ForgeDiagnostic gpuDiag = new ForgeDiagnostic(
                ForgeDiagnosticCategory.GPU_UNAVAILABLE, ForgeDiagnosticSeverity.INFO,
                "GPU unavailable",
                "No usable CUDA device was detected. Training will use the CPU.");
        gpuDiag.executionPhase = "RESOURCE_PREFLIGHT";
        gpuDiag.requiresConfirmation = false;
        gpuDiag.withAction(ForgeRecoveryAction.INSPECT_GPU);

        if (cpuRequiredBytes <= cpuUsable) {
            gpuDiag.withAction(ForgeRecoveryAction.CONTINUE_ON_CPU);
            gpuDiag.recommendedAction = ForgeRecoveryAction.CONTINUE_ON_CPU;
            return new Decision(ForgeExecutionStrategy.CPU, gpuDiag, microBatch, accumulation);
        }

        // 4. CPU also insufficient -> stop.
        ForgeDiagnostic ramDiag = new ForgeDiagnostic(
                ForgeDiagnosticCategory.INSUFFICIENT_SYSTEM_RAM, ForgeDiagnosticSeverity.ERROR,
                "Insufficient system RAM",
                "Neither the GPU nor the CPU has enough memory to run this training configuration. "
                        + "Training has not started.");
        ramDiag.affectedResource = "System RAM (JVM heap)";
        ramDiag.requiredAmount = cpuRequiredBytes;
        ramDiag.availableAmount = cpuAvailableBytes;
        ramDiag.executionPhase = "RESOURCE_PREFLIGHT";
        ramDiag.withAction(ForgeRecoveryAction.INSPECT_SYSTEM_RAM);
        ramDiag.withAction(ForgeRecoveryAction.CANCEL);
        ramDiag.recommendedAction = ForgeRecoveryAction.CANCEL;
        return new Decision(ForgeExecutionStrategy.STOP, ramDiag, microBatch, accumulation);
    }
}
