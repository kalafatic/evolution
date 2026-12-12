package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.io.File;

import org.junit.Assume;
import org.junit.Test;

import eu.kalafatic.evolution.controller.adaptation.backend.BackendCapabilities;
import eu.kalafatic.evolution.controller.adaptation.backend.ProcessAdaptationBackend;

/** Verifies the isolated runtime actually exposes sm_120 kernels, not just CUDA presence. */
public class ForgeAdaptationBackendTest {

    @Test
    public void testRuntimeCapabilitiesAndRealGpuMatmul() {
        Assume.assumeTrue("adaptation venv not installed",
                new File(System.getProperty("user.home"), ".evo/forge-adaptation/venv/bin/python").isFile());
        ProcessAdaptationBackend backend = new ProcessAdaptationBackend();
        assertTrue(backend.isAvailable());
        BackendCapabilities c = backend.capabilities();
        assertTrue("backend diagnostic: " + c.diagnostic, c.available);
        assertTrue(c.torch.contains("cu128") || c.cuda.startsWith("12.8"));
        assertTrue(c.cudaAvailable);
        assertEquals(12, c.computeCapabilityMajor);
        assertEquals(0, c.computeCapabilityMinor);
        assertTrue("bf16 required", c.bf16);
        assertTrue("gpu matmul must be real", "PASS".equals(c.raw.get("gpuMatmul")));
        assertTrue(c.raw.getOrDefault("archList", "").contains("sm_120"));
        assertEquals("QLoRA capability must be honest",
                "PASS".equals(c.raw.get("qloraProbe")), c.qlora);
    }
}
