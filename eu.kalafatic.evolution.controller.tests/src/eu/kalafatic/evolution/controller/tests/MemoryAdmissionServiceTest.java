package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.gpu.GpuInspectionStatus;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;
import eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService.Admission;
import eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService.Decision;
import eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService.Domain;
import eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService.Snapshot;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the central memory admission authority's decision contract: it distinguishes
 * the four memory domains (heap / native / system RAM / VRAM), returns explicit ADMIT /
 * ADMIT_WITH_REDUCED_WORKSPACE / REJECT_WITH_REASON decisions with observed availability and
 * safety margin, and never conflates free JVM heap with free system RAM or VRAM.
 */
public class MemoryAdmissionServiceTest {

    /** Stub inspector: an empty list yields no VRAM (unobservable). */
    private static final GpuVramInspector NO_GPU = () -> new GpuVramSnapshot(
            GpuInspectionStatus.GPU_UNAVAILABLE, "", -1, -1, -1, -1, -1, -1, "", false,
            java.util.Collections.emptyList(), "stub", "", System.currentTimeMillis());

    private static GpuVramInspector gpuWithFree(long total, long free) {
        return () -> new GpuVramSnapshot(
                GpuInspectionStatus.GPU_AVAILABLE, "stub-gpu", 0, total, total - free, free,
                -1, -1, "", true, java.util.Collections.emptyList(), "stub", "", System.currentTimeMillis());
    }

    @Test
    public void testHeapAdmitRejectReduce() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        Snapshot s = svc.snapshot();
        long headroom = s.heapHeadroom();
        assertTrue("heap max must be observable", headroom > 0);

        // Tiny demand within headroom → ADMIT.
        Admission small = svc.admit("ingestion", Domain.JVM_HEAP, 1024L);
        assertEquals(Decision.ADMIT, small.decision);

        // Demand far exceeding heap → REJECT_WITH_REASON (no silent reduction).
        Admission huge = svc.admit("ingestion", Domain.JVM_HEAP, headroom * 4L);
        assertEquals(Decision.REJECT_WITH_REASON, huge.decision);
        assertFalse(huge.admitted());

        // A demand between reduced-workspace and full margin → ADMIT_WITH_REDUCED_WORKSPACE.
        // Choose a demand just above the reduced threshold but below the full threshold.
        // reduced = demand*0.5; reducedRequired = reduced*1.2 = demand*0.6; fullRequired = demand*1.2.
        long demand = (long) (headroom * 1.0); // demand == headroom → fullRequired = 1.2*headroom > headroom
        Admission reduce = svc.admit("validation", Domain.JVM_HEAP, demand);
        // reducedRequired = 0.6*demand = 0.6*headroom < headroom → ADMIT_WITH_REDUCED_WORKSPACE
        assertEquals(Decision.ADMIT_WITH_REDUCED_WORKSPACE, reduce.decision);
        assertTrue(reduce.reducedDemandBytes > 0);
        assertTrue("reduced demand must be below the full demand", reduce.reducedDemandBytes < reduce.estimatedDemandBytes);
    }

    @Test
    public void testVramDomainIndependentFromHeap() {
        // A heap with ample headroom but NO free VRAM must not admit GPU training.
        MemoryAdmissionService svc = new MemoryAdmissionService(gpuWithFree(16L * 1024 * 1024 * 1024, 0L), 0.2, 0.5);
        Admission vram = svc.admit("cuda-training", Domain.VRAM, 1024L * 1024 * 1024);
        assertEquals(Decision.REJECT_WITH_REASON, vram.decision);

        // With ample VRAM, the same demand is admitted.
        MemoryAdmissionService gpuOk = new MemoryAdmissionService(gpuWithFree(16L * 1024 * 1024 * 1024, 8L * 1024 * 1024 * 1024), 0.2, 0.5);
        Admission ok = gpuOk.admit("cuda-training", Domain.VRAM, 1024L * 1024 * 1024);
        assertEquals(Decision.ADMIT, ok.decision);
    }

    @Test
    public void testUnobservableDomainDefers() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        Admission vram = svc.admit("cuda-training", Domain.VRAM, 1024L * 1024 * 1024);
        assertEquals(Decision.DEFER, vram.decision);
    }

    @Test
    public void testAdmitTrainingRequiresBothDomains() {
        // No GPU: GPU-requiring training is rejected even if heap is fine.
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        Admission gpuTraining = svc.admitTraining("refinement", 1024L, 1024L * 1024 * 1024, true);
        assertEquals(Decision.DEFER, gpuTraining.decision);

        // CPU-only training is admitted based on heap alone.
        Admission cpuTraining = svc.admitTraining("refinement", 1024L, 1024L * 1024 * 1024, false);
        assertEquals(Decision.ADMIT, cpuTraining.decision);
    }
}
