package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.List;

import org.junit.Test;

import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionGate;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionResult;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionState;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuInspectionStatus;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryEstimate;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryEstimator;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryRequest;
import eu.kalafatic.evolution.forge.trainer.device.ForgeDeviceSelector;
import eu.kalafatic.evolution.forge.trainer.device.TrainingDevice;

/**
 * Hardware-independent GPU admission tests. Uses a stub inspector so no physical GPU or
 * nvidia-smi is required; verifies actual admission state transitions (not mock counts).
 */
public class GpuAdmissionServiceTest {

    private static final long GIB = 1024L * 1024 * 1024;

    private static GpuVramSnapshot snapshot(GpuInspectionStatus status, long totalBytes, long usedBytes, long freeBytes) {
        return new GpuVramSnapshot(status, "NVIDIA GeForce RTX 5070 Ti", 0,
                totalBytes, usedBytes, freeBytes, 50, 50, "595.99.02", true,
                List.of(), "stub", "", System.currentTimeMillis());
    }

    private static final class StubInspector implements GpuVramInspector {
        GpuVramSnapshot snapshot;
        StubInspector(GpuVramSnapshot snapshot) { this.snapshot = snapshot; }
        @Override public GpuVramSnapshot inspect() { return snapshot; }
    }

    private static TrainingMemoryRequest request(long vocab, int hidden, int layers, int heads, int dff, int seqLen, int batch) {
        return new TrainingMemoryRequest((int) vocab, hidden, layers, heads, dff, seqLen, batch, 1);
    }

    @Test
    public void testSufficientVramAdmits() {
        GpuVramInspector insp = new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, 16 * GIB, 4 * GIB, 12 * GIB));
        GpuAdmissionService svc = new GpuAdmissionService(insp);
        GpuAdmissionResult r = svc.preflight(request(50000, 512, 8, 8, 2048, 1024, 16));
        assertEquals(GpuAdmissionState.READY_GPU, r.state);
        assertTrue(r.admittedForGpu());
        assertTrue(r.surplusBytes > 0);
    }

    @Test
    public void testInsufficientVramBlocks() {
        GpuVramInspector insp = new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, 16 * GIB, 15 * GIB, 1 * GIB));
        GpuAdmissionService svc = new GpuAdmissionService(insp);
        GpuAdmissionResult r = svc.preflight(request(50000, 512, 32, 8, 2048, 2048, 32));
        assertEquals(GpuAdmissionState.INSUFFICIENT_VRAM, r.state);
        assertFalse(r.admittedForGpu());
        assertTrue("deficit must be positive", r.deficitBytes > 0);
    }

    @Test
    public void testGpuUnavailable() {
        GpuVramInspector insp = new StubInspector(snapshot(GpuInspectionStatus.GPU_UNAVAILABLE, -1, -1, -1));
        GpuAdmissionService svc = new GpuAdmissionService(insp);
        assertEquals(GpuAdmissionState.GPU_UNAVAILABLE, svc.preflight(request(50000, 512, 8, 8, 2048, 1024, 16)).state);
    }

    @Test
    public void testInspectionFailure() {
        GpuVramInspector insp = new StubInspector(snapshot(GpuInspectionStatus.INSPECTION_FAILED, -1, -1, -1));
        GpuAdmissionService svc = new GpuAdmissionService(insp);
        assertEquals(GpuAdmissionState.INSPECTION_FAILED, svc.preflight(request(50000, 512, 8, 8, 2048, 1024, 16)).state);
    }

    @Test
    public void testUnknownFreeVramNotAdmitted() {
        // GPU present but free VRAM unknown (-1): must not admit.
        GpuVramInspector insp = new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, 16 * GIB, -1, -1));
        GpuAdmissionService svc = new GpuAdmissionService(insp);
        assertEquals(GpuAdmissionState.INSPECTION_FAILED, svc.preflight(request(50000, 512, 8, 8, 2048, 1024, 16)).state);
    }

    @Test
    public void testEstimationFailsForIncompleteConfig() {
        GpuVramInspector insp = new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, 16 * GIB, 4 * GIB, 12 * GIB));
        GpuAdmissionService svc = new GpuAdmissionService(insp);
        TrainingMemoryRequest bad = request(50000, 0, 8, 8, 2048, 1024, 16); // hidden=0
        assertEquals(GpuAdmissionState.MEMORY_ESTIMATION_FAILED, svc.preflight(bad).state);
    }

    @Test
    public void testLargerModelNeedsMoreMemory() {
        TrainingMemoryEstimator est = new TrainingMemoryEstimator();
        TrainingMemoryEstimate small = est.estimate(request(15000, 512, 8, 8, 2048, 1024, 16));
        TrainingMemoryEstimate large = est.estimate(request(15000, 2048, 32, 16, 8192, 2048, 32));
        assertTrue(small.complete && large.complete);
        assertTrue("larger model must require more VRAM", large.requiredBytes > small.requiredBytes);
        assertTrue("estimate must break down into components", large.components.containsKey("weights")
                && large.components.containsKey("optimizer") && large.components.containsKey("activations"));
    }

    @Test
    public void testGateDoesNotSilentlyFallBackToCpu() {
        GpuVramInspector insp = new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, 16 * GIB, 15 * GIB, 1 * GIB));
        GpuAdmissionGate gate = new GpuAdmissionGate(new GpuAdmissionService(insp), ForgeDeviceSelector.Policy.AUTO);
        GpuAdmissionGate.GateResult r = gate.gate(request(50000, 512, 32, 8, 2048, 2048, 32));
        assertFalse(r.admitted());
        assertTrue(r.requiresUserAction);
        assertNull("must not silently select CPU", r.admittedDevice);
        assertEquals(GpuAdmissionState.INSUFFICIENT_VRAM, r.admission.state);
    }

    @Test
    public void testGateExplicitCpuSelection() {
        GpuAdmissionGate gate = new GpuAdmissionGate(new GpuAdmissionService(new StubInspector(
                snapshot(GpuInspectionStatus.GPU_AVAILABLE, 16 * GIB, 15 * GIB, 1 * GIB))), ForgeDeviceSelector.Policy.CPU);
        GpuAdmissionGate.GateResult r = gate.gate(request(50000, 512, 8, 8, 2048, 1024, 16));
        assertTrue(r.admitted());
        assertEquals(TrainingDevice.CPU, r.admittedDevice);
    }

    @Test
    public void testGateReadyGpu() {
        GpuVramInspector insp = new StubInspector(snapshot(GpuInspectionStatus.GPU_AVAILABLE, 16 * GIB, 4 * GIB, 12 * GIB));
        GpuAdmissionGate gate = new GpuAdmissionGate(new GpuAdmissionService(insp), ForgeDeviceSelector.Policy.CUDA);
        GpuAdmissionGate.GateResult r = gate.gate(request(15000, 512, 8, 8, 2048, 1024, 16));
        assertTrue(r.admitted());
        assertEquals(TrainingDevice.CUDA, r.admittedDevice);
        assertEquals(GpuAdmissionState.READY_GPU, r.admission.state);
    }
}
