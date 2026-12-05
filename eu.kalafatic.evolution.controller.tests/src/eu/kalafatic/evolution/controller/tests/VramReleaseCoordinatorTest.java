package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import eu.kalafatic.evolution.controller.orchestration.selfdev.VramReleaseCoordinator;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuInspectionStatus;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;

/**
 * VRAM release coordinator tests (hardware-independent via stub inspector/runtimes).
 * Verifies that a release is only claimed after a fresh inspection confirms the VRAM change.
 */
public class VramReleaseCoordinatorTest {

    private static final long GIB = 1024L * 1024 * 1024;

    private static GpuVramSnapshot snap(long freeBytes) {
        return new GpuVramSnapshot(GpuInspectionStatus.GPU_AVAILABLE, "NVIDIA GeForce RTX 5070 Ti", 0,
                16 * GIB, -1, freeBytes, -1, -1, "595.99.02", true, List.of(), "stub", "", System.currentTimeMillis());
    }

    private static final class StubInspector implements GpuVramInspector {
        final List<GpuVramSnapshot> seq = new ArrayList<>();
        int idx = 0;
        @Override public GpuVramSnapshot inspect() {
            if (seq.isEmpty()) return null;
            return seq.get(Math.min(idx++, seq.size() - 1));
        }
    }

    private static final class StubOllama implements VramReleaseCoordinator.OllamaOps {
        List<String> names = new ArrayList<>();
        Map<String, Boolean> results = new HashMap<>();
        List<String> unloaded = new ArrayList<>();
        @Override public List<String> listModelNames() { return names; }
        @Override public boolean unloadModel(String name) {
            unloaded.add(name);
            return results.getOrDefault(name, Boolean.FALSE);
        }
    }

    private static final class StubEnr implements VramReleaseCoordinator.EnrOps {
        boolean result;
        List<String> unloaded = new ArrayList<>();
        @Override public boolean unloadModel(String modelId) {
            unloaded.add(modelId);
            return result;
        }
    }

    @Test
    public void testOllamaReleaseFreesVram() {
        StubInspector insp = new StubInspector();
        insp.seq.add(snap(2 * GIB)); // before
        insp.seq.add(snap(8 * GIB)); // after
        StubOllama ollama = new StubOllama();
        ollama.results.put("llama3.2:3b", true);

        VramReleaseCoordinator c = new VramReleaseCoordinator(insp, ollama, new StubEnr());
        VramReleaseCoordinator.ReleaseResult r = c.releaseOllamaModels(List.of("llama3.2:3b"));

        assertTrue(r.anySuccess);
        assertEquals(1, ollama.unloaded.size());
        assertEquals("llama3.2:3b", ollama.unloaded.get(0));
        assertEquals(6 * GIB, r.releasedBytes);
    }

    @Test
    public void testOllamaReleaseFailureReported() {
        StubInspector insp = new StubInspector();
        insp.seq.add(snap(2 * GIB));
        StubOllama ollama = new StubOllama();
        ollama.results.put("llama3.2:3b", false);

        VramReleaseCoordinator c = new VramReleaseCoordinator(insp, ollama, new StubEnr());
        VramReleaseCoordinator.ReleaseResult r = c.releaseOllamaModels(List.of("llama3.2:3b"));

        assertFalse(r.anySuccess);
        assertFalse(r.releases.get(0).success);
        assertEquals(0, r.releasedBytes); // before == after free
    }

    @Test
    public void testReleaseClaimedButVramNotFreed() {
        // Unload reports success, but a fresh inspection shows no VRAM change: do not claim release.
        StubInspector insp = new StubInspector();
        insp.seq.add(snap(2 * GIB)); // before and after identical (no VRAM freed)
        StubOllama ollama = new StubOllama();
        ollama.results.put("model-x", true);

        VramReleaseCoordinator c = new VramReleaseCoordinator(insp, ollama, new StubEnr());
        // after == before: no VRAM freed despite successful unload command
        VramReleaseCoordinator.ReleaseResult r = c.releaseOllamaModels(List.of("model-x"));

        assertTrue("command succeeded", r.releases.get(0).success);
        assertEquals("must not claim VRAM was released", 0, r.releasedBytes);
    }

    @Test
    public void testEnrRelease() {
        StubInspector insp = new StubInspector();
        insp.seq.add(snap(3 * GIB)); // before
        insp.seq.add(snap(9 * GIB)); // after
        StubEnr enr = new StubEnr();
        enr.result = true;

        VramReleaseCoordinator c = new VramReleaseCoordinator(insp, new StubOllama(), enr);
        VramReleaseCoordinator.ReleaseResult r = c.releaseEnrModel("enr-model-1");

        assertTrue(r.anySuccess);
        assertEquals("enr-model-1", enr.unloaded.get(0));
        assertEquals(6 * GIB, r.releasedBytes);
    }

    @Test
    public void testListOllamaModels() {
        StubOllama ollama = new StubOllama();
        ollama.names = List.of("llama3.2:3b", "evo-aaa:latest");
        StubInspector insp = new StubInspector();
        insp.seq.add(snap(1));
        VramReleaseCoordinator c = new VramReleaseCoordinator(insp, ollama, new StubEnr());
        assertEquals(List.of("llama3.2:3b", "evo-aaa:latest"), c.listOllamaModels());
    }
}
