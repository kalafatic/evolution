package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.gpu.FallbackGpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuInspectionStatus;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Unit tests for the fallback VRAM inspector. When the primary cross-process inspector
 * (nvidia-smi) fails, the admission layer must fall back to the in-JVM CUDA-context
 * inspector instead of hard-failing the whole training run (the observed
 * "nvidia-smi exited with code 9" regression).
 */
public class FallbackGpuVramInspectorTest {

    private static GpuVramSnapshot snapshot(GpuInspectionStatus status, String name) {
        return new GpuVramSnapshot(status, name, 0, 16L * 1024 * 1024 * 1024, -1,
                12L * 1024 * 1024 * 1024, -1, -1, "", true, List.of(), "stub", "", 0L);
    }

    private static final class StubInspector implements GpuVramInspector {
        final GpuVramSnapshot snapshot;
        StubInspector(GpuVramSnapshot snapshot) { this.snapshot = snapshot; }
        @Override public GpuVramSnapshot inspect() { return snapshot; }
    }

    @Test
    public void testPrimaryAvailableWinsWithoutFallback() {
        FallbackGpuVramInspector insp = new FallbackGpuVramInspector(
                new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, "primary")),
                new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, "fallback")));
        assertEquals("primary", insp.inspect().deviceName);
    }

    @Test
    public void testPrimaryFailureFallsBackToCudaDevice() {
        FallbackGpuVramInspector insp = new FallbackGpuVramInspector(
                new StubInspector(snapshot(GpuInspectionStatus.INSPECTION_FAILED, "primary")),
                new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, "fallback")));
        GpuVramSnapshot result = insp.inspect();
        assertEquals(GpuInspectionStatus.GPU_AVAILABLE, result.status);
        assertEquals("fallback", result.deviceName);
    }

    @Test
    public void testAllFailuresReturnLastResult() {
        FallbackGpuVramInspector insp = new FallbackGpuVramInspector(
                new StubInspector(snapshot(GpuInspectionStatus.INSPECTION_FAILED, "primary")),
                new StubInspector(snapshot(GpuInspectionStatus.GPU_UNAVAILABLE, "fallback")));
        GpuVramSnapshot result = insp.inspect();
        assertEquals(GpuInspectionStatus.GPU_UNAVAILABLE, result.status);
    }
}
