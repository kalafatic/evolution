package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import org.junit.Test;

import eu.kalafatic.evolution.forge.controller.diagnostics.CpuMemoryEstimator;
import eu.kalafatic.evolution.forge.controller.diagnostics.ForgeDiagnostic;
import eu.kalafatic.evolution.forge.controller.diagnostics.ForgeDiagnosticCategory;
import eu.kalafatic.evolution.forge.controller.diagnostics.ForgeDiagnosticSeverity;
import eu.kalafatic.evolution.forge.controller.diagnostics.ForgeExecutionStrategy;
import eu.kalafatic.evolution.forge.controller.diagnostics.ForgeRecoveryAction;
import eu.kalafatic.evolution.forge.controller.diagnostics.ForgeResourcePreflight;
import eu.kalafatic.evolution.forge.controller.diagnostics.JsonFinite;

/**
 * Tests the unified resource-diagnostic model, finite-number coercion helpers, CPU memory
 * estimation and the adaptive GPU/CPU execution-strategy decision.
 */
public class ForgeResourceDiagnosticsTest {

    @Test
    public void jsonFiniteHelpersClassifyAndCoerceNonFiniteValues() {
        assertFalse("NaN is not finite", JsonFinite.isFinite(Double.NaN));
        assertFalse("+Inf is not finite", JsonFinite.isFinite(Double.POSITIVE_INFINITY));
        assertFalse("-Inf is not finite", JsonFinite.isFinite(Double.NEGATIVE_INFINITY));
        assertTrue("a normal value is finite", JsonFinite.isFinite(7.9715));

        assertEquals("finite value passed through", 7.9715, JsonFinite.finiteOr(7.9715, 0.0), 1e-12);
        assertEquals("NaN coerced to explicit fallback", -1.0, JsonFinite.finiteOr(Double.NaN, -1.0), 1e-12);
        assertEquals("Infinity coerced to explicit fallback", -1.0, JsonFinite.finiteOr(Double.POSITIVE_INFINITY, -1.0), 1e-12);
    }

    @Test
    public void diagnosticCarriesFullModelAndRecoveryActions() {
        ForgeDiagnostic d = new ForgeDiagnostic(
                ForgeDiagnosticCategory.INSUFFICIENT_VRAM, ForgeDiagnosticSeverity.ERROR,
                "Insufficient GPU VRAM", "Not enough memory.");
        d.globalSessionId = "ses-123";
        d.trainingRunId = "run-456";
        d.withAction(ForgeRecoveryAction.CONTINUE_ON_CPU);
        d.withAction(ForgeRecoveryAction.RETRY_GPU);
        d.recommendedAction = ForgeRecoveryAction.CONTINUE_ON_CPU;

        assertTrue(d.recoverable);
        assertEquals(2, d.recoveryActions.size());
        assertFalse(d.diagnosticId.isEmpty());
        assertEquals(ForgeDiagnosticCategory.INSUFFICIENT_VRAM, d.category);

        String msg = d.toUserMessage();
        assertTrue(msg.contains("Insufficient GPU VRAM"));
        assertTrue(msg.contains("Continue on CPU"));
        assertTrue(msg.contains("Recommended: Continue on CPU"));
    }

    @Test
    public void cpuMemoryEstimateFitsAndDoesNotFit() {
        int totalParams = 48_923_136; // SMALL
        long bigHeap = 16L * 1024 * 1024 * 1024; // 16 GiB
        CpuMemoryEstimator.MemoryEstimate fits = CpuMemoryEstimator.estimate(
                totalParams, 15000, 512, 8, 8, 2048, 1024, bigHeap);
        assertTrue("SMALL must fit in 16 GiB heap", fits.fits);
        assertEquals("moments = 2 * params * 4 bytes", 2L * totalParams * 4L, fits.momentBytes);

        long smallHeap = 512L * 1024 * 1024; // 512 MiB
        CpuMemoryEstimator.MemoryEstimate noFit = CpuMemoryEstimator.estimate(
                totalParams, 15000, 512, 8, 8, 2048, 1024, smallHeap);
        assertFalse("SMALL cannot fit in 512 MiB heap", noFit.fits);
    }

    @Test
    public void preflightSelectsGpuWhenVramIsSufficient() {
        ForgeResourcePreflight.Decision d = ForgeResourcePreflight.decide(
                true, 2L * 1024 * 1024 * 1024, 10L * 1024 * 1024 * 1024,
                4L * 1024 * 1024 * 1024, 16L * 1024 * 1024 * 1024,
                4, 2, false);
        assertEquals(ForgeExecutionStrategy.GPU, d.strategy);
        assertFalse(d.hasDiagnostic());
    }

    @Test
    public void preflightFallsBackToCpuOnInsufficientVram() {
        ForgeResourcePreflight.Decision d = ForgeResourcePreflight.decide(
                true, 12L * 1024 * 1024 * 1024, 2L * 1024 * 1024 * 1024,
                4L * 1024 * 1024 * 1024, 16L * 1024 * 1024 * 1024,
                4, 2, false);
        assertEquals(ForgeExecutionStrategy.CPU, d.strategy);
        assertTrue(d.hasDiagnostic());
        assertEquals(ForgeDiagnosticCategory.INSUFFICIENT_VRAM, d.diagnostic.category);
        assertTrue(d.diagnostic.recoveryActions.contains(ForgeRecoveryAction.CONTINUE_ON_CPU));
        assertEquals(ForgeRecoveryAction.CONTINUE_ON_CPU, d.diagnostic.recommendedAction);
    }

    @Test
    public void preflightStopsWhenNeitherBackendFits() {
        ForgeResourcePreflight.Decision d = ForgeResourcePreflight.decide(
                true, 30L * 1024 * 1024 * 1024, 2L * 1024 * 1024 * 1024,
                30L * 1024 * 1024 * 1024, 512L * 1024 * 1024,
                4, 2, false);
        assertEquals(ForgeExecutionStrategy.STOP, d.strategy);
        assertEquals(ForgeDiagnosticCategory.INSUFFICIENT_SYSTEM_RAM, d.diagnostic.category);
    }

    @Test
    public void preflightUsesCpuWhenGpuUnavailable() {
        ForgeResourcePreflight.Decision d = ForgeResourcePreflight.decide(
                false, 0, 0,
                4L * 1024 * 1024 * 1024, 16L * 1024 * 1024 * 1024,
                4, 2, false);
        assertEquals(ForgeExecutionStrategy.CPU, d.strategy);
        assertEquals(ForgeDiagnosticCategory.GPU_UNAVAILABLE, d.diagnostic.category);
    }

    @Test
    public void preflightOffersMicrobatchReductionOnlyWhenItHelps() {
        ForgeResourcePreflight.Decision d = ForgeResourcePreflight.decide(
                true, 12L * 1024 * 1024 * 1024, 2L * 1024 * 1024 * 1024,
                4L * 1024 * 1024 * 1024, 16L * 1024 * 1024 * 1024,
                8, 2, true);
        assertEquals(ForgeExecutionStrategy.GPU_REDUCED_MICROBATCH, d.strategy);
        assertEquals(4, d.recommendedMicroBatch);
        assertEquals(4, d.recommendedAccumulation);
        assertTrue(d.diagnostic.recoveryActions.contains(ForgeRecoveryAction.REDUCE_MICROBATCH));
    }
}
