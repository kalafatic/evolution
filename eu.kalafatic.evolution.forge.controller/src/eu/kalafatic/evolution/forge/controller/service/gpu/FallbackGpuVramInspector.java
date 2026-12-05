package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * Composite {@link GpuVramInspector} that tries a chain of inspectors in order and returns
 * the first {@link GpuInspectionStatus#GPU_AVAILABLE} result.
 *
 * <p>This makes VRAM inspection resilient: when the primary cross-process inspector (e.g.
 * {@code nvidia-smi}) fails — a stale driver tool, a mismatched NVML shared library, or a
 * non-zero exit such as the observed "nvidia-smi exited with code 9" — the admission layer
 * falls back to the in-JVM CUDA-context inspector instead of hard-failing the whole
 * training run. The in-JVM path reflects the memory the training itself will actually use,
 * so it is a sound fallback even though it cannot see other processes.</p>
 */
public final class FallbackGpuVramInspector implements GpuVramInspector {

    private final GpuVramInspector[] inspectors;

    public FallbackGpuVramInspector(GpuVramInspector... inspectors) {
        this.inspectors = (inspectors != null && inspectors.length > 0)
                ? inspectors
                : new GpuVramInspector[0];
    }

    @Override
    public GpuVramSnapshot inspect() {
        GpuVramSnapshot last = null;
        for (GpuVramInspector inspector : inspectors) {
            if (inspector == null) continue;
            GpuVramSnapshot snapshot = inspector.inspect();
            if (snapshot == null) continue;
            last = snapshot;
            if (snapshot.status == GpuInspectionStatus.GPU_AVAILABLE) {
                return snapshot;
            }
        }
        return last;
    }
}
