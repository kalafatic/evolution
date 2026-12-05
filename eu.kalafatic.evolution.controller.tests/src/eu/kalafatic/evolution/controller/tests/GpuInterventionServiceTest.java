package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import eu.kalafatic.evolution.controller.orchestration.selfdev.GpuInterventionService;
import eu.kalafatic.evolution.controller.orchestration.selfdev.VramReleaseCoordinator;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionResult;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionState;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuInspectionStatus;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryRequest;

/** Tests the insufficient-VRAM intervention workflow (plan + release-and-retry). */
public class GpuInterventionServiceTest {

    private static final long GIB = 1024L * 1024 * 1024;

    private static GpuVramSnapshot snap(long freeBytes) {
        return new GpuVramSnapshot(GpuInspectionStatus.GPU_AVAILABLE, "RTX 5070 Ti", 0, 16 * GIB, -1, freeBytes,
                -1, -1, "595.99.02", true, List.of(), "stub", "", System.currentTimeMillis());
    }

    private static final class SeqInspector implements GpuVramInspector {
        final List<GpuVramSnapshot> seq = new ArrayList<>();
        int idx = 0;
        @Override public GpuVramSnapshot inspect() {
            return seq.get(Math.min(idx++, seq.size() - 1));
        }
    }

    private static final class StubOllama implements VramReleaseCoordinator.OllamaOps {
        final List<String> names;
        boolean unloadResult = true;
        StubOllama(List<String> names) { this.names = names; }
        @Override public List<String> listModelNames() { return names; }
        @Override public boolean unloadModel(String name) { return unloadResult; }
    }

    private static final class StubEnr implements VramReleaseCoordinator.EnrOps {
        @Override public boolean unloadModel(String modelId) { return false; }
    }

    private static TrainingMemoryRequest req() {
        return new TrainingMemoryRequest(15000, 512, 8, 8, 2048, 1024, 16, 1);
    }

    @Test
    public void testPlanReportsDeficitAndCandidates() {
        SeqInspector insp = new SeqInspector();
        insp.seq.add(snap(1 * GIB)); // insufficient free VRAM
        GpuAdmissionService admission = new GpuAdmissionService(insp);
        VramReleaseCoordinator release = new VramReleaseCoordinator(insp, new StubOllama(List.of("m1", "m2")), new StubEnr());

        GpuInterventionService svc = new GpuInterventionService(admission, release);
        GpuInterventionService.Intervention p = svc.plan(req());

        assertTrue(p.requiresIntervention());
        assertEquals(GpuAdmissionState.INSUFFICIENT_VRAM, p.admission.state);
        assertTrue("deficit must be positive", p.deficitBytes > 0);
        assertEquals(List.of("m1", "m2"), p.ollamaModels);
    }

    @Test
    public void testReleaseAndRetryAdmits() {
        SeqInspector insp = new SeqInspector();
        insp.seq.add(snap(1 * GIB));  // release "before"
        insp.seq.add(snap(8 * GIB));  // release "after"
        insp.seq.add(snap(8 * GIB));  // recheck
        GpuAdmissionService admission = new GpuAdmissionService(insp);
        VramReleaseCoordinator release = new VramReleaseCoordinator(insp, new StubOllama(List.of("m1")), new StubEnr());

        GpuInterventionService svc = new GpuInterventionService(admission, release);
        GpuAdmissionResult r = svc.releaseAndRetry(req(), List.of("m1"));

        assertEquals(GpuAdmissionState.READY_GPU, r.state);
        assertTrue(r.admittedForGpu());
    }

    @Test
    public void testReleaseAndRetryStillBlockedWhenVramNotFreed() {
        SeqInspector insp = new SeqInspector();
        insp.seq.add(snap(1 * GIB));  // before
        insp.seq.add(snap(1 * GIB));  // after (unload "succeeded" but VRAM unchanged)
        insp.seq.add(snap(1 * GIB));  // recheck
        GpuAdmissionService admission = new GpuAdmissionService(insp);
        StubOllama ollama = new StubOllama(List.of("m1"));
        ollama.unloadResult = true; // command "succeeds" but does not free VRAM
        VramReleaseCoordinator release = new VramReleaseCoordinator(insp, ollama, new StubEnr());

        GpuInterventionService svc = new GpuInterventionService(admission, release);
        GpuAdmissionResult r = svc.releaseAndRetry(req(), List.of("m1"));

        assertEquals("must remain blocked when VRAM was not actually freed",
                GpuAdmissionState.INSUFFICIENT_VRAM, r.state);
    }
}
