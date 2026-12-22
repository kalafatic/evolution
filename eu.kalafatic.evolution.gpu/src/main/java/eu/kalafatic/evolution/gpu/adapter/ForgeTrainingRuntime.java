package eu.kalafatic.evolution.gpu.adapter;

import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;

/**
 * Adapter-layer entry point for Forge training execution. It obtains the best
 * hardware adapter from the registry, creates and validates the memory/kernel
 * execution plan, reserves the planned budget and opens the training session
 * through the selected backend. No vendor-specific code or hardware condition
 * lives in Forge training algorithms.
 */
public final class ForgeTrainingRuntime implements AutoCloseable {

    private final String phase;
    private final GpuHardwareAdapter adapter;
    private final GpuExecutionPlan plan;
    private final GpuMemoryAllocation allocation;
    private final String selectionDiagnostics;
    private volatile boolean closed;

    private ForgeTrainingRuntime(String phase, GpuHardwareAdapter adapter,
                                 GpuExecutionPlan plan, GpuMemoryAllocation allocation,
                                 String selectionDiagnostics) {
        this.phase = phase;
        this.adapter = adapter;
        this.plan = plan;
        this.allocation = allocation;
        this.selectionDiagnostics = selectionDiagnostics;
    }

    public static ForgeTrainingRuntime open(TrainingRequirements requirements, String phase) {
        if (requirements == null) {
            throw new IllegalArgumentException("training requirements are required");
        }
        String label = phase == null || phase.isBlank() ? "forge-training" : phase;
        GpuAdapterRegistry.AdapterSelection selection = GpuAdapterRegistry.getDefault().select();
        if (!selection.available()) {
            throw new IllegalStateException("No supported GPU hardware adapter available for "
                    + label + ": " + selection.reason());
        }
        GpuHardwareAdapter adapter = selection.adapter();
        try {
            GpuExecutionPlan plan = adapter.createExecutionPlan(requirements);
            if (plan == null) {
                throw new IllegalStateException("Hardware adapter returned no execution plan");
            }
            if (!plan.fits()) {
                throw new IllegalStateException("GPU memory plan rejected " + label + ": "
                        + plan.diagnosticSummary()
                        + (plan.alternatives().isEmpty() ? "" : "; alternatives=" + plan.alternatives()));
            }
            GpuMemoryAllocation allocation = adapter.allocate(plan.memoryRequirements());
            return new ForgeTrainingRuntime(label, adapter, plan, allocation,
                    String.join("; ", selection.considered()));
        } catch (Throwable t) {
            try {
                adapter.release();
            } catch (Throwable ignored) {
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Failed to prepare GPU training plan: " + t.getMessage(), t);
        }
    }

    public static TrainingRequirements requirementsFrom(GpuTrainingEngine.Config cfg,
                                                        int microBatchSize,
                                                        int gradientAccumulationSteps,
                                                        int epochs) {
        return TrainingRequirements.builder()
                .vocabSize(cfg.vocabSize)
                .dModel(cfg.dModel)
                .numHeads(cfg.numHeads)
                .numBlocks(cfg.numBlocks)
                .dff(cfg.dff)
                .maxSeqLen(Math.max(1, cfg.maxSeqLen))
                .microBatchSize(Math.max(1, microBatchSize))
                .gradientAccumulationSteps(Math.max(1, gradientAccumulationSteps))
                .epochs(Math.max(1, epochs))
                .useRoPE(cfg.useRoPE)
                .precisionPolicy("auto")
                .build();
    }

    public GpuTrainingEngine.Session openSession(GpuTrainingEngine.Config config) {
        if (closed) {
            throw new IllegalStateException("training runtime is closed");
        }
        return adapter.openTrainingSession(config);
    }

    public String phase() { return phase; }
    public GpuHardwareAdapter adapter() { return adapter; }
    public GpuExecutionPlan plan() { return plan; }
    public GpuMemoryAllocation allocation() { return allocation; }
    public String selectionDiagnostics() { return selectionDiagnostics; }

    public String effectiveConfigurationSummary() {
        return "phase=" + phase + "; " + plan.diagnosticSummary()
                + (selectionDiagnostics.isBlank() ? "" : "; selection=" + selectionDiagnostics);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            allocation.release();
        } finally {
            adapter.release();
        }
    }
}
