package eu.kalafatic.evolution.gpu.adapter;

import ai.enr.compute.cuda.KernelSelection;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;
import eu.kalafatic.evolution.gpu.trainer.GpuTrainingEngine;
import org.junit.Assume;
import org.junit.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Architecture tests for the GPU hardware adapter layer. Pure-logic tests run
 * everywhere; real-hardware tests require the actual RTX 5070 Ti / CUDA device
 * and are auto-skipped on CPU-only CI.
 */
public class GpuHardwareAdapterArchitectureTest {

    private static ai.enr.compute.cuda.GpuCapabilities fakeCapabilities(int major, int minor) {
        boolean blackwell = major >= 12;
        return ai.enr.compute.cuda.GpuCapabilities.builder()
                .hardwareSupported(true)
                .deviceIndex(0)
                .deviceName(major >= 12 ? "NVIDIA GeForce RTX 5070 Ti" : "NVIDIA Test GPU")
                .computeCapability(major, minor)
                .totalMemoryBytes(16L * 1024 * 1024 * 1024)
                .smCount(70)
                .warpSize(32)
                .maxThreadsPerBlock(1024)
                .maxThreadsPerMultiProcessor(2048)
                .maxBlocksPerMultiProcessor(32)
                .maxSharedMemoryPerBlock(48 * 1024)
                .maxSharedMemoryPerBlockOptin(blackwell ? 100 * 1024 : 48 * 1024)
                .maxSharedMemoryPerMultiProcessor(blackwell ? 228 * 1024 : 128 * 1024)
                .maxRegistersPerBlock(65536)
                .maxRegistersPerMultiProcessor(65536)
                .l2CacheSizeBytes(64 * 1024 * 1024)
                .driverCudaVersion(13020)
                .asyncEngineCount(2)
                .toolkitSupported(true, "fake supported toolkit")
                .hardwareReason("")
                .build();
    }

    @Test
    public void capabilitiesExposeVerifiedFormatsAndFeatures() {
        GpuCapabilities caps = GpuCapabilities.from(fakeCapabilities(12, 0));
        assertTrue(caps.hardwareSupported());
        assertTrue(caps.toolkitSupported());
        assertEquals("12.0", caps.computeCapability());
        assertEquals("blackwell", caps.architectureGeneration());
        assertEquals("BLACKWELL_SM120", caps.profileName());
        assertTrue(caps.supportsFp16());
        assertTrue(caps.supportsBf16());
        assertTrue(caps.supportsFp16TensorCores());
        assertTrue(caps.supportsInt8TensorCores());
        assertTrue(caps.supportsDp4a());
        assertTrue(caps.supportedNumericFormats().contains("FP32"));
        assertTrue(caps.supportedNumericFormats().contains("FP16"));
        assertTrue(caps.supportedNumericFormats().contains("BF16"));
        assertTrue(caps.supportedNumericFormats().contains("INT8"));
        assertTrue(caps.supportedKernelFeatures().contains("TENSOR_CORES"));
        assertTrue(caps.executionCapabilities().contains("TRAINING_BACKWARD"));
    }

    @Test
    public void kernelCatalogSelectsBlackwellExactGemmAndGenericFallback() {
        var sm120 = GpuTrainingKernelCatalog.plan(fakeCapabilities(12, 0), true);
        KernelSelection gemm120 = sm120.get(GpuOperationKind.MATRIX_MULTIPLY);
        assertNotNull(gemm120);
        assertTrue("SM120 must select an available kernel: " + gemm120.reason(), gemm120.available());
        assertEquals("gemm_tiled32", gemm120.kernel().functionName());
        assertEquals("EXACT_ARCH", gemm120.tier().name());

        var sm86 = GpuTrainingKernelCatalog.plan(fakeCapabilities(8, 6), true);
        KernelSelection gemm86 = sm86.get(GpuOperationKind.MATRIX_MULTIPLY);
        assertTrue(gemm86.available());
        assertEquals("gemm", gemm86.kernel().functionName());
        assertEquals("GENERIC_CUDA", gemm86.tier().name());

        // Every required training operation must have an explicit planned entry.
        for (GpuOperationKind kind : GpuOperationKind.values()) {
            assertTrue("missing plan for " + kind, sm120.containsKey(kind));
            KernelSelection selection = sm120.get(kind);
            assertNotNull(selection);
            if (selection.available()) {
                String fn = selection.kernel().functionName();
                if (!"host_device_memcpy".equals(fn)) {
                    assertTrue("selected kernel function missing from CUDA source: " + fn,
                            GpuTrainingEngine.cudaSourceForTest().contains("void " + fn + "("));
                }
            }
        }
        // The selected SM120 kernel must exist in the actual CUDA training source.
        assertTrue(GpuTrainingEngine.cudaSourceForTest().contains("void gemm_tiled32("));
        assertTrue(GpuTrainingEngine.cudaSourceForTest().contains("void layernorm_fwd("));
        assertTrue(GpuTrainingEngine.cudaSourceForTest().contains("void layernorm_bwd("));
        assertTrue(GpuTrainingEngine.cudaSourceForTest().contains("void copy_f32("));
    }

    @Test
    public void registryReportsMissingFactoriesAndUnsupportedAdapters() {
        GpuAdapterRegistry empty = new GpuAdapterRegistry();
        GpuAdapterRegistry.AdapterSelection none = empty.select();
        assertFalse(none.available());
        assertTrue(none.reason().contains("No GPU hardware adapter factories registered"));

        GpuAdapterFactory unsupported = new GpuAdapterFactory() {
            @Override public String id() { return "fake-amd"; }
            @Override public GpuVendor vendor() { return GpuVendor.AMD; }
            @Override public Optional<GpuHardwareAdapter> tryCreate() { return Optional.empty(); }
            @Override public String lastFailureReason() { return "no ROCm device detected"; }
        };
        empty.register(unsupported);
        GpuAdapterRegistry.AdapterSelection sel = empty.select();
        assertFalse(sel.available());
        assertTrue(sel.reason().contains("no ROCm device detected"));

        GpuAdapterFactory supported = new GpuAdapterFactory() {
            @Override public String id() { return "fake-nvidia"; }
            @Override public GpuVendor vendor() { return GpuVendor.NVIDIA; }
            @Override public Optional<GpuHardwareAdapter> tryCreate() {
                return Optional.of(new StubAdapter());
            }
            @Override public String lastFailureReason() { return ""; }
        };
        empty.register(supported);
        assertTrue(empty.select().available());
        assertEquals(GpuVendor.NVIDIA, empty.select().adapter().vendor());
    }

    @Test
    public void resourceCoordinatorEnforcesReservesReuseAndExactDeficits() {
        String[][] keys = {
                {GpuResourceCoordinator.PROP_RESERVE_FRACTION, "0.10"},
                {GpuResourceCoordinator.PROP_RESERVE_BYTES, null},
                {GpuResourceCoordinator.PROP_ENR_RESERVE_BYTES, "536870912"},
                {GpuResourceCoordinator.PROP_ENR_RESERVE_FRACTION, null},
                {GpuResourceCoordinator.PROP_ENR_COEXISTENCE, "true"}
        };
        String[] old = new String[keys.length];
        try {
            for (int i = 0; i < keys.length; i++) {
                old[i] = System.getProperty(keys[i][0]);
                if (keys[i][1] == null) System.clearProperty(keys[i][0]);
                else System.setProperty(keys[i][0], keys[i][1]);
            }
            GpuResourceCoordinator coordinator = new GpuResourceCoordinator();
            long total = 16L * 1024 * 1024 * 1024;
            long free = 1024L * 1024 * 1024;
            GpuResourceCoordinator.ReservationPolicy policy = coordinator.policy(total, free);
            assertEquals((long) (free * 0.10), policy.safetyReserveBytes());
            assertEquals(512L * 1024 * 1024, policy.enrReserveBytes());
            long usable = free - policy.safetyReserveBytes() - policy.enrReserveBytes();
            assertTrue("usable VRAM must remain after reserves", usable > 0L);

            GpuMemoryAllocation first = coordinator.reserve("dev0", 300L * 1024 * 1024,
                    total, free, 0L, "test");
            assertFalse(first.isReleased());
            assertEquals(300L * 1024 * 1024, coordinator.activeReservedBytes("dev0"));
            assertEquals(300L * 1024 * 1024, coordinator.peakReservedBytes());

            try {
                coordinator.reserve("dev0", 200L * 1024 * 1024, total, free, 0L, "test");
                throw new AssertionError("second reservation should have been denied");
            } catch (GpuResourceCoordinator.GpuAllocationException expected) {
                assertEquals(200L * 1024 * 1024, expected.requestedBytes());
                assertTrue("deficit must be positive: " + expected.deficitBytes(), expected.deficitBytes() > 0);
                assertTrue(expected.getMessage().contains("deficit="));
                assertEquals(300L * 1024 * 1024, expected.activeReservedBytes());
            }
            first.release();
            first.release(); // idempotent
            assertEquals(0L, coordinator.activeReservedBytes("dev0"));
            assertEquals(0, coordinator.activeReservationCount());

            try (GpuMemoryAllocation reused = coordinator.reserve("dev0", 300L * 1024 * 1024,
                    total, free, 0L, "test")) {
                assertFalse(reused.isReleased());
                assertEquals(1, coordinator.activeReservationCount());
            }
            assertEquals(0, coordinator.activeReservationCount());
        } finally {
            for (int i = 0; i < keys.length; i++) {
                if (old[i] == null) System.clearProperty(keys[i][0]);
                else System.setProperty(keys[i][0], old[i]);
            }
        }
    }

    @Test
    public void cudaDeviceUsesSharedEnrRuntimeWhenAvailable() {
        Assume.assumeTrue("CUDA device not available", CudaDevice.isAvailable());
        CudaDevice dev = CudaDevice.tryCreate();
        assertNotNull(dev);
        EnrCudaRuntimeBridge bridge = EnrCudaRuntimeBridge.tryGet();
        Assume.assumeTrue("ENR CUDA runtime bridge unavailable: " + bridge.unavailableReason(),
                bridge.available());
        assertTrue("Forge CudaDevice must bind the shared ENR CUDA context when ENR is available",
                dev.usesSharedEnrRuntime());
        assertTrue(dev.getSharedEnrActiveAllocationCount() >= 0L);
    }

    @Test
    public void realNvidiaAdapterDetectsHardwareAndProducesEffectivePlan() {
        GpuAdapterRegistry.AdapterSelection selection = GpuAdapterRegistry.createDefault().select();
        Assume.assumeTrue("No supported NVIDIA GPU adapter detected: " + selection.reason(),
                selection.available());
        GpuHardwareAdapter adapter = selection.adapter();
        try {
            GpuDeviceInfo device = adapter.detectDevice();
            assertEquals(GpuVendor.NVIDIA, adapter.vendor());
            assertTrue("device must be available", device.available());
            assertEquals("nvidia-cuda", adapter.adapterId().split(":")[0]);
            GpuCapabilities caps = adapter.getCapabilities();
            assertTrue(caps.hardwareSupported());
            assertTrue(caps.toolkitSupported());
            assertTrue(caps.supportedNumericFormats().contains("FP32"));
            GpuMemoryInfo mem = adapter.getMemoryInfo();
            assertTrue("live total VRAM must be reported", mem.totalBytes() > 8L * 1024 * 1024 * 1024);
            assertTrue("live free VRAM must be reported", mem.freeBytes() > 0L);

            TrainingRequirements req = TrainingRequirements.builder()
                    .vocabSize(64).dModel(32).numHeads(4).numBlocks(1).dff(64)
                    .maxSeqLen(32).microBatchSize(2).gradientAccumulationSteps(1)
                    .epochs(1).build();
            GpuExecutionPlan plan = adapter.createExecutionPlan(req);
            assertNotNull(plan);
            assertTrue("tiny plan must fit available VRAM (free=" + mem.freeBytes() + ")",
                    plan.fits());
            assertTrue(plan.selectedKernels().containsKey(GpuOperationKind.MATRIX_MULTIPLY));
            assertFalse(plan.selectedKernels().get(GpuOperationKind.MATRIX_MULTIPLY)
                    .startsWith("UNAVAILABLE"));
            assertNotNull(adapter.getPerformanceMetrics());
            adapter.synchronize();
        } finally {
            adapter.release();
        }
    }

    @Test
    public void oversizedPlanIsRejectedWithActionableDeficitDiagnostics() {
        GpuAdapterRegistry.AdapterSelection selection = GpuAdapterRegistry.createDefault().select();
        Assume.assumeTrue("No supported NVIDIA GPU adapter detected: " + selection.reason(),
                selection.available());
        GpuHardwareAdapter adapter = selection.adapter();
        try {
            // Larger than the device's entire 16 GB VRAM, so this is rejected
            // independently of how much free memory other processes leave at test time.
            TrainingRequirements huge = TrainingRequirements.builder()
                    .vocabSize(50000).dModel(2048).numHeads(16).numBlocks(16).dff(4096)
                    .maxSeqLen(64).microBatchSize(1).gradientAccumulationSteps(1)
                    .epochs(3).build();
            GpuExecutionPlan plan = adapter.createExecutionPlan(huge);
            assertFalse("oversized plan must be rejected against live free VRAM", plan.fits());
            assertTrue("plan must expose memory requirements",
                    plan.memoryRequirements().requiredBytes() > 0L);
            assertFalse("plan must expose actionable alternatives for an OOM-rejected plan",
                    plan.alternatives().isEmpty());
            assertTrue("diagnostic must include exact deficit guidance: " + plan.diagnosticSummary(),
                    plan.diagnosticSummary().contains("free at least")
                            || plan.diagnosticSummary().contains("reduce "));
        } finally {
            adapter.release();
        }
    }

    @Test
    public void adapterExecuteRecordsGpuEvidenceAndPropagatesFailure() {
        GpuAdapterRegistry.AdapterSelection selection = GpuAdapterRegistry.createDefault().select();
        Assume.assumeTrue("No supported NVIDIA GPU adapter detected: " + selection.reason(),
                selection.available());
        GpuHardwareAdapter adapter = selection.adapter();
        try {
            GpuTrainingEngine.Config cfg = new GpuTrainingEngine.Config();
            cfg.vocabSize = 32; cfg.dModel = 16; cfg.numHeads = 4;
            cfg.numBlocks = 1; cfg.dff = 32; cfg.maxSeqLen = 16; cfg.seed = 42;
            GpuTrainingEngine engine = new GpuTrainingEngine(cfg);
            float[] weights = engine.initWeights(cfg);
            int[] tokens = {1, 2, 3, 4, 5, 6, 7, 8};
            long kernelsBefore = adapter.getPerformanceMetrics().kernelLaunchCount();
            GpuExecutionResult result = adapter.execute(new GpuOperation(
                    "forward-test", GpuOperationKind.FORWARD_PASS,
                    () -> engine.forwardLogits(cfg, weights, tokens)));
            assertTrue("real GPU operation must succeed: " + result.message(), result.success());
            assertNotNull(result.value());
            assertTrue("wall time must be measured", result.wallNanos() > 0L);
            assertTrue("adapter must observe real kernel launches",
                    result.metrics().kernelLaunchCount() > kernelsBefore);

            GpuExecutionResult failed = adapter.execute(new GpuOperation(
                    "failure-test", GpuOperationKind.BACKWARD_PASS,
                    () -> { throw new IllegalStateException("injected GPU failure"); }));
            assertFalse("failure must stay visible, never fall back to CPU", failed.success());
            assertNotNull(failed.error());
            assertTrue(failed.message().contains("injected GPU failure"));
            adapter.synchronize();
        } finally {
            adapter.release();
        }
    }

    @Test
    public void trainingSessionCloseReleasesAllSharedEnrAllocations() {
        Assume.assumeTrue("CUDA device not available", CudaDevice.isAvailable());
        EnrCudaRuntimeBridge bridge = EnrCudaRuntimeBridge.tryGet();
        Assume.assumeTrue("ENR CUDA runtime bridge unavailable: " + bridge.unavailableReason(),
                bridge.available());
        long beforeBytes = bridge.allocatedBytes();
        long beforeCount = bridge.activeAllocationCount();
        GpuTrainingEngine.Config cfg = new GpuTrainingEngine.Config();
        cfg.vocabSize = 32; cfg.dModel = 16; cfg.numHeads = 4;
        cfg.numBlocks = 1; cfg.dff = 32; cfg.maxSeqLen = 16; cfg.seed = 42;
        GpuTrainingEngine engine = new GpuTrainingEngine(cfg);
        try (GpuTrainingEngine.Session session = engine.openSession(cfg)) {
            session.loadWeights(engine.initWeights(cfg));
            assertTrue("opening a session must allocate through the ENR shared allocator",
                    bridge.activeAllocationCount() > beforeCount);
            int t = 8;
            int[] tokens = {1, 2, 3, 4, 5, 6, 7, 8};
            int[] labels = {2, 3, 4, 5, 6, 7, 8, 0};
            float[] mask = {1, 1, 1, 1, 1, 1, 1, 0};
            session.accumulate(tokens, labels, mask, t, (float) (t - 1));
        }
        assertEquals("session close must release every ENR-shared allocation",
                beforeBytes, bridge.allocatedBytes());
        assertEquals("session close must leave no active ENR-shared allocations",
                beforeCount, bridge.activeAllocationCount());
    }

    private static final class StubAdapter implements GpuHardwareAdapter {
        @Override public String adapterId() { return "stub"; }
        @Override public String backendName() { return "stub"; }
        @Override public GpuVendor vendor() { return GpuVendor.NVIDIA; }
        @Override public GpuDeviceInfo detectDevice() { return null; }
        @Override public GpuCapabilities getCapabilities() { return null; }
        @Override public GpuMemoryInfo getMemoryInfo() { return null; }
        @Override public GpuExecutionPlan createExecutionPlan(TrainingRequirements r) { return null; }
        @Override public GpuMemoryAllocation allocate(GpuMemoryRequirements r) { return null; }
        @Override public GpuExecutionResult execute(GpuOperation o) { return null; }
        @Override public void synchronize() { }
        @Override public void release() { }
        @Override public GpuPerformanceMetrics getPerformanceMetrics() { return null; }
        @Override public GpuTrainingEngine.Session openTrainingSession(GpuTrainingEngine.Config c) {
            return null;
        }
    }
}
