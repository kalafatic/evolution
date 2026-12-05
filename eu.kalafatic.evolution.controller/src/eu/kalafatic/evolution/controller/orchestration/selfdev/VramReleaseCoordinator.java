package eu.kalafatic.evolution.controller.orchestration.selfdev;

import java.util.ArrayList;
import java.util.List;

import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;
import eu.kalafatic.evolution.controller.manager.OllamaModel;
import eu.kalafatic.evolution.controller.manager.OllamaService;

/**
 * Coordinates explicit, user-authorized VRAM release for inference workloads (Ollama and ENR)
 * and verifies the release by re-inspecting the GPU. Never terminates a process and never
 * claims VRAM was released unless a fresh inspection confirms it. The runtime operations are
 * injected as tiny functional seams so unit tests run without a real Ollama/ENR runtime.
 */
public final class VramReleaseCoordinator {

    /** Unload/list operations for an Ollama runtime (DI seam). */
    public interface OllamaOps {
        List<String> listModelNames();
        boolean unloadModel(String name);
    }

    /** Unload operation for an ENR runtime (DI seam). */
    public interface EnrOps {
        boolean unloadModel(String modelId);
    }

    public static final class ModelRelease {
        public final String name;
        public final boolean requested;
        public final boolean success;
        public final String message;

        public ModelRelease(String name, boolean requested, boolean success, String message) {
            this.name = name;
            this.requested = requested;
            this.success = success;
            this.message = message == null ? "" : message;
        }
    }

    public static final class ReleaseResult {
        public final List<ModelRelease> releases;
        public final GpuVramSnapshot before;
        public final GpuVramSnapshot after;
        public final long releasedBytes; // after.free - before.free, or -1 when unknown
        public final boolean anySuccess;

        ReleaseResult(List<ModelRelease> releases, GpuVramSnapshot before, GpuVramSnapshot after,
                      long releasedBytes, boolean anySuccess) {
            this.releases = releases;
            this.before = before;
            this.after = after;
            this.releasedBytes = releasedBytes;
            this.anySuccess = anySuccess;
        }
    }

    private final GpuVramInspector inspector;
    private final OllamaOps ollama;
    private final EnrOps enr;

    public VramReleaseCoordinator(GpuVramInspector inspector, OllamaOps ollama, EnrOps enr) {
        this.inspector = inspector;
        this.ollama = ollama;
        this.enr = enr;
    }

    /** Releases the given Ollama models and re-inspects VRAM to confirm the release. */
    public ReleaseResult releaseOllamaModels(List<String> modelNames) {
        GpuVramSnapshot before = inspector.inspect();
        List<ModelRelease> releases = new ArrayList<>();
        boolean anySuccess = false;
        for (String name : modelNames) {
            boolean ok;
            String message;
            try {
                ok = ollama.unloadModel(name);
                message = ok ? "unloaded" : "unload failed or model not loaded";
            } catch (Exception e) {
                ok = false;
                message = "unload exception: " + e.getMessage();
            }
            anySuccess |= ok;
            releases.add(new ModelRelease(name, true, ok, message));
        }
        GpuVramSnapshot after = inspector.inspect();
        return new ReleaseResult(releases, before, after, deltaFree(before, after), anySuccess);
    }

    /** Releases an ENR-hosted model (when the runtime supports it) and re-inspects VRAM. */
    public ReleaseResult releaseEnrModel(String modelId) {
        GpuVramSnapshot before = inspector.inspect();
        boolean ok;
        String message;
        try {
            ok = enr.unloadModel(modelId);
            message = ok ? "unloaded" : "unload failed or unsupported";
        } catch (Exception e) {
            ok = false;
            message = "unload exception: " + e.getMessage();
        }
        GpuVramSnapshot after = inspector.inspect();
        List<ModelRelease> releases = new ArrayList<>();
        releases.add(new ModelRelease(modelId, true, ok, message));
        return new ReleaseResult(releases, before, after, deltaFree(before, after), ok);
    }

    /** Lists Ollama model names (installed models) for the intervention UI. */
    public List<String> listOllamaModels() {
        try {
            return ollama.listModelNames();
        } catch (Exception e) {
            return List.of();
        }
    }

    private static long deltaFree(GpuVramSnapshot before, GpuVramSnapshot after) {
        if (before == null || after == null || before.freeBytes < 0 || after.freeBytes < 0) {
            return -1L;
        }
        return Math.max(0L, after.freeBytes - before.freeBytes);
    }

    /** Production adapter: wraps an {@link OllamaService} into the {@link OllamaOps} seam. */
    public static OllamaOps ollamaOps(final OllamaService service) {
        return new OllamaOps() {
            @Override
            public List<String> listModelNames() {
                OllamaService.OllamaModelListResult r = service.listModelsEx();
                List<String> names = new ArrayList<>();
                if (r.success() && r.models() != null) {
                    for (OllamaModel m : r.models()) {
                        names.add(m.getName());
                    }
                }
                return names;
            }

            @Override
            public boolean unloadModel(String name) {
                return service.unloadModelEx(name).success();
            }
        };
    }
}
