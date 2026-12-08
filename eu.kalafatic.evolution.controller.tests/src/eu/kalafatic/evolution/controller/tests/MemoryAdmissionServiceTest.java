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

    @Test
    public void testEstimatorRejectsImplausibleDemand() {
        // December-8 production parameters: 3,049,344 params, seqLen=512, batch=32,
        // 7 blocks, dModel=128, dff=512. The old estimator reported ~110 MB (115,898,368
        // bytes) and admitted a refinement that required gigabytes. The corrected estimator
        // must account for weights + gradients + AdamW moments + per-token activations.
        long paramCount = 3_049_344L;
        long demand = MemoryAdmissionService.estimateTrainingWorkingSetBytes(
                paramCount, 512, 32, 7, 128, 512);

        // Reject the implausible ~110 MB figure outright.
        assertTrue("demand must exceed the implausible 110 MB estimate", demand > 300_000_000L);
        // Must account for more than weights+grads+moments alone (12 bytes/param).
        assertTrue("demand must exceed params+grads+moments", demand > paramCount * 12L);

        // Activations dominate and must scale with batch size (not fixed).
        long smallBatch = MemoryAdmissionService.estimateTrainingWorkingSetBytes(
                paramCount, 512, 4, 7, 128, 512);
        assertTrue("larger batch must imply larger activation demand", demand > smallBatch);
    }

    @Test
    public void testReservationReducesAvailabilityAndReleaseRestores() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        long headroom = svc.snapshot().heapHeadroom();
        assertTrue("heap max must be observable", headroom > 0);

        long demand = (long) (headroom * 0.5);
        // Baseline: fits comfortably without any outstanding reservation.
        assertEquals(Decision.ADMIT, svc.admit("probe", Domain.JVM_HEAP, demand).decision);

        // Hold 90% of headroom under another phase: the same demand no longer fits.
        svc.reserve("other-phase", Domain.JVM_HEAP, (long) (headroom * 0.9));
        assertEquals("reservation must reduce observed availability",
                Decision.REJECT_WITH_REASON, svc.admit("probe", Domain.JVM_HEAP, demand).decision);

        // Releasing the reservation restores the original headroom.
        svc.release("other-phase");
        assertEquals(Decision.ADMIT, svc.admit("probe", Domain.JVM_HEAP, demand).decision);
        assertEquals(0L, svc.reservedBytes(Domain.JVM_HEAP));
    }

    @Test
    public void testHeapOnlySnapshotSkipsVram() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        Snapshot s = svc.snapshotHeapOnly();
        assertTrue("heap-only snapshot must report an observable heap max", s.heapMax > 0);
        assertFalse("heap-only snapshot must not perform VRAM inspection", s.vramAvailable);
        // Classifies against the same thresholds as a full snapshot.
        assertEquals(MemoryAdmissionService.PressureState.NORMAL,
                svc.assessPressure(Snapshot.heapSnapshot(0, s.heapMax)));
    }

    @Test
    public void testPressureStateClassification() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        // Utilization thresholds: NORMAL <0.60, ELEVATED <0.75, HIGH <0.85,
        // CRITICAL <0.95, RECOVERY_REQUIRED >=0.95.
        assertEquals(MemoryAdmissionService.PressureState.NORMAL,
                svc.assessPressure(Snapshot.heapSnapshot(500, 1000)));
        assertEquals(MemoryAdmissionService.PressureState.ELEVATED,
                svc.assessPressure(Snapshot.heapSnapshot(650, 1000)));
        assertEquals(MemoryAdmissionService.PressureState.HIGH,
                svc.assessPressure(Snapshot.heapSnapshot(800, 1000)));
        assertEquals(MemoryAdmissionService.PressureState.CRITICAL,
                svc.assessPressure(Snapshot.heapSnapshot(880, 1000)));
        assertEquals(MemoryAdmissionService.PressureState.RECOVERY_REQUIRED,
                svc.assessPressure(Snapshot.heapSnapshot(960, 1000)));

        // Only the top two states command a stop.
        assertFalse(MemoryAdmissionService.PressureState.HIGH.requiresStop());
        assertTrue(MemoryAdmissionService.PressureState.CRITICAL.requiresStop());
        assertTrue(MemoryAdmissionService.PressureState.RECOVERY_REQUIRED.requiresStop());
    }

    @Test
    public void testReservationStressNoRetention() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        // Repeated reserve/admit/release cycles must not accumulate reservations or leak
        // registry entries (a bounded-stress regression against gradual retention).
        for (int i = 0; i < 50_000; i++) {
            svc.reserve("phase", Domain.JVM_HEAP, 1024L);
            svc.admit("probe", Domain.JVM_HEAP, 1024L);
            svc.release("phase");
        }
        assertEquals(0L, svc.reservedBytes(Domain.JVM_HEAP));
        assertTrue("reservation registry must be empty after full release",
                svc.activeReservations().isEmpty());

        // Re-reserving under the same operation name replaces, never appends.
        svc.reserve("phase", Domain.JVM_HEAP, 1024L);
        svc.reserve("phase", Domain.JVM_HEAP, 2048L);
        assertEquals(1, svc.activeReservations().size());
        assertEquals(2048L, svc.reservedBytes(Domain.JVM_HEAP));

        svc.releaseAll();
        assertTrue(svc.activeReservations().isEmpty());
    }

    @Test
    public void testPressureHysteresisPreventsOscillation() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        // Escalate to CRITICAL at 0.88 utilization.
        assertEquals(MemoryAdmissionService.PressureState.CRITICAL,
                svc.assessPressure(Snapshot.heapSnapshot(880, 1000)));
        // 0.83 is within the hysteresis band below CRITICAL's 0.85 entry → stays CRITICAL.
        assertEquals(MemoryAdmissionService.PressureState.CRITICAL,
                svc.assessPressure(Snapshot.heapSnapshot(830, 1000)));
        // 0.81 has dropped below 0.85 - 0.03 = 0.82 → de-escalates to HIGH.
        assertEquals(MemoryAdmissionService.PressureState.HIGH,
                svc.assessPressure(Snapshot.heapSnapshot(810, 1000)));
        // Reset returns to NORMAL for the next run.
        svc.resetPressure();
        assertEquals(MemoryAdmissionService.PressureState.NORMAL, svc.getCurrentPressure());
    }

    @Test
    public void testProcessMemoryDistinguishesRssFromVmSize() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        Snapshot s = svc.snapshot();
        if (s.processRss > 0) {
            // Linux: virtual memory (VmSize) must be >= resident memory (VmRSS).
            assertTrue("VmSize must be >= VmRSS", s.processVmSize >= s.processRss);
            assertTrue("native (RSS - committed heap) must be non-negative", s.nativeMemoryBytes() >= 0);
        } else {
            // Non-Linux: both must be reported unavailable (-1), never a fabricated zero.
            assertEquals(-1, s.processVmSize);
        }
    }

    @Test
    public void testReserveAdmittedMatchesGrantedWorkspace() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        // A reduced-workspace admission must reserve the reduced demand, not the full one.
        Admission reduced = Admission.of("op", Domain.JVM_HEAP, Decision.ADMIT_WITH_REDUCED_WORKSPACE,
                1000L, 500L, 200L, 500L, "reduced");
        svc.reserveAdmitted("op", Domain.JVM_HEAP, reduced);
        assertEquals("reduced admission must reserve the reduced demand", 500L, svc.reservedBytes(Domain.JVM_HEAP));

        // A full admission reserves the full demand.
        svc.releaseAll();
        Admission full = Admission.of("op", Domain.JVM_HEAP, Decision.ADMIT,
                1000L, 2000L, 200L, 1000L, "full");
        svc.reserveAdmitted("op", Domain.JVM_HEAP, full);
        assertEquals("full admission must reserve the full demand", 1000L, svc.reservedBytes(Domain.JVM_HEAP));
    }

    @Test
    public void testConcurrentReservationsAreSummed() {
        MemoryAdmissionService svc = new MemoryAdmissionService(NO_GPU, 0.2, 0.5);
        svc.reserve("phase-a", Domain.JVM_HEAP, 1000L);
        svc.reserve("phase-b", Domain.JVM_HEAP, 2000L);
        assertEquals(3000L, svc.reservedBytes(Domain.JVM_HEAP));
        // Reserving a different domain does not affect the heap total.
        svc.reserve("phase-c", Domain.VRAM, 999L);
        assertEquals(3000L, svc.reservedBytes(Domain.JVM_HEAP));
        assertEquals(999L, svc.reservedBytes(Domain.VRAM));
        svc.release("phase-a");
        assertEquals(2000L, svc.reservedBytes(Domain.JVM_HEAP));
        svc.releaseAll();
        assertEquals(0L, svc.reservedBytes(Domain.JVM_HEAP));
        assertEquals(0L, svc.reservedBytes(Domain.VRAM));
    }
}
