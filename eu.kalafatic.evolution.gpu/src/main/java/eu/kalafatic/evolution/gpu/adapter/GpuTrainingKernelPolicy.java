package eu.kalafatic.evolution.gpu.adapter;

import ai.enr.compute.cuda.GpuCapabilities;
import ai.enr.compute.cuda.GpuDetector;
import ai.enr.compute.cuda.GpuProfile;

import java.util.Map;

/**
 * Hardware-specific training kernel policy isolated from Forge training
 * algorithms. It uses the shared ENR kernel registry/capability detection to
 * select the best available GEMM variant for the actual device; callers ask
 * for a kernel name rather than embedding compute-capability conditions in
 * training code.
 */
public final class GpuTrainingKernelPolicy {

    private static volatile String cachedGemmKernel;

    private GpuTrainingKernelPolicy() {
    }

    /**
     * When true, the engine runs the pre-optimization baseline kernel set (generic
     * GEMM, per-element atomic gradient norm and atomic attention-backward dK) so
     * baseline-vs-optimized measurements are reproducible from the same source.
     * Set via {@code -Devo.forge.kernel.set=legacy} (or {@code baseline}).
     */
    public static boolean legacyKernelSet() {
        String set = System.getProperty("evo.forge.kernel.set",
                System.getenv("EVO_FORGE_KERNEL_SET"));
        return set != null && ("legacy".equalsIgnoreCase(set)
                || "baseline".equalsIgnoreCase(set));
    }

    public static String activeKernelSetName() {
        return legacyKernelSet() ? "legacy" : "optimized";
    }

    /**
     * Returns the active training GEMM kernel function name.
     * {@code -Devo.forge.kernel.gemm=legacy} (or the legacy kernel set) forces the
     * pre-optimization generic kernel for A/B benchmarking; other values use
     * capability-based selection.
     */
    public static String gemmKernelName() {
        if (legacyKernelSet()) {
            return "gemm";
        }
        String forced = System.getProperty("evo.forge.kernel.gemm",
                System.getenv("EVO_FORGE_GEMM_KERNEL"));
        if (forced != null && !forced.isBlank()) {
            if ("legacy".equalsIgnoreCase(forced) || "gemm".equalsIgnoreCase(forced)) {
                return "gemm";
            }
            if ("tiled32".equalsIgnoreCase(forced) || "gemm_tiled32".equalsIgnoreCase(forced)) {
                return "gemm_tiled32";
            }
        }
        String cached = cachedGemmKernel;
        if (cached != null) {
            return cached;
        }
        synchronized (GpuTrainingKernelPolicy.class) {
            if (cachedGemmKernel != null) {
                return cachedGemmKernel;
            }
            GpuCapabilities caps = GpuDetector.detect();
            String selected = "gemm";
            if (caps.available()) {
                GpuProfile profile = caps.profile();
                if (profile == GpuProfile.BLACKWELL_SM120
                        || (caps.computeCapabilityMajor() >= 12)) {
                    var plan = GpuTrainingKernelCatalog.plan(caps, true);
                    var selection = plan.get(GpuOperationKind.MATRIX_MULTIPLY);
                    if (selection != null && selection.available()) {
                        selected = selection.kernel().functionName();
                    }
                }
            }
            cachedGemmKernel = selected;
            return selected;
        }
    }

    public static Map<GpuOperationKind, String> selectedKernels(GpuCapabilities caps, boolean runtimeReady) {
        return GpuTrainingKernelCatalog.selectedKernelNames(
                GpuTrainingKernelCatalog.plan(caps, runtimeReady));
    }

    public static Map<GpuOperationKind, String> selectedKernels(
            eu.kalafatic.evolution.gpu.adapter.GpuCapabilities caps, boolean runtimeReady) {
        return selectedKernels(caps == null ? null : caps.sourceCapabilities(), runtimeReady);
    }

    public static void resetCacheForTests() {
        cachedGemmKernel = null;
    }
}
