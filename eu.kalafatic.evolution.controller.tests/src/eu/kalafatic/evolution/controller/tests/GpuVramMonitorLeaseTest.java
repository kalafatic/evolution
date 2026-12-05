package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionLease;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuInspectionStatus;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramMonitor;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;

/** Tests for continuous VRAM monitoring and the admission mutual-exclusion lease. */
public class GpuVramMonitorLeaseTest {

    private static final long GIB = 1024L * 1024 * 1024;

    private static GpuVramSnapshot snap(long freeBytes) {
        return new GpuVramSnapshot(GpuInspectionStatus.GPU_AVAILABLE, "RTX 5070 Ti", 0, 16 * GIB, -1, freeBytes,
                -1, -1, "595.99.02", true, List.of(), "stub", "", System.currentTimeMillis());
    }

    private static final class StubInspector implements GpuVramInspector {
        GpuVramSnapshot snapshot;
        StubInspector(GpuVramSnapshot s) { this.snapshot = s; }
        @Override public GpuVramSnapshot inspect() { return snapshot; }
    }

    @Test
    public void testMonitorOkWarningCriticalUnknown() {
        GpuVramMonitor ok = new GpuVramMonitor(new StubInspector(snap(8 * GIB)), 2 * GIB, 1 * GIB);
        assertEquals(GpuVramMonitor.Level.OK, ok.check());

        GpuVramMonitor warn = new GpuVramMonitor(new StubInspector(snap(1500 * 1024 * 1024)), 2 * GIB, 1 * GIB);
        assertEquals(GpuVramMonitor.Level.WARNING, warn.check());

        GpuVramMonitor crit = new GpuVramMonitor(new StubInspector(snap(512 * 1024 * 1024)), 2 * GIB, 1 * GIB);
        assertEquals(GpuVramMonitor.Level.CRITICAL, crit.check());

        GpuVramMonitor unknown = new GpuVramMonitor(new StubInspector(
                new GpuVramSnapshot(GpuInspectionStatus.INSPECTION_FAILED, "", -1, -1, -1, -1,
                        -1, -1, "", false, List.of(), "stub", "boom", System.currentTimeMillis())),
                2 * GIB, 1 * GIB);
        assertEquals(GpuVramMonitor.Level.UNKNOWN, unknown.check());
    }

    @Test
    public void testMonitorNotifiesListenerOnPressure() {
        StubInspector insp = new StubInspector(snap(512 * 1024 * 1024));
        GpuVramMonitor monitor = new GpuVramMonitor(insp, 2 * GIB, 1 * GIB);
        AtomicReference<GpuVramMonitor.Level> seen = new AtomicReference<>();
        monitor.addListener((level, snapshot, message) -> seen.set(level));

        monitor.check();

        assertNotNull("listener must be notified on pressure", seen.get());
        assertEquals(GpuVramMonitor.Level.CRITICAL, seen.get());
    }

    @Test
    public void testLeaseAcquireReleaseAndContention() {
        GpuAdmissionLease lease = new GpuAdmissionLease();
        assertTrue("first acquire must succeed", lease.tryAcquire("job-1"));
        assertTrue(lease.isHeld());
        assertEquals("job-1", lease.getHolder());

        assertFalse("second acquire must be blocked while held", lease.tryAcquire("job-2"));

        lease.release();
        assertFalse(lease.isHeld());
        assertTrue("acquire after release must succeed", lease.tryAcquire("job-2"));
        assertEquals("job-2", lease.getHolder());
        lease.release();
    }
}
