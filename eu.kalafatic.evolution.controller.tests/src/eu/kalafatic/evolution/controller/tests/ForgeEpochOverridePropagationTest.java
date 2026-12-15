package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertNull;

/**
 * Regression test for defect D4: an explicit user epoch override was logged as the
 * "Effective Epochs" but AUTO candidate search and the final refinement kept training for
 * the AUTO-derived epoch count. The override must be propagated into the AUTO configuration.
 */
public class ForgeEpochOverridePropagationTest {

    @Test
    public void explicitEpochOverrideIsPropagatedIntoAutoConfig() {
        ForgeAutoConfigurator.Config base = ForgeAutoConfigurator.suggest(10_000_000L, 16L << 30);
        assertNotNull(base);
        int requested = base.epochs + 7;

        ForgeAutoConfigurator.Config overridden = LLMDarwinEngine.applyEpochOverride(base, true, requested);
        assertNotNull(overridden);
        assertEquals("the executed epoch count must equal the requested override",
                requested, overridden.epochs);
        assertEquals("the original AUTO config must remain immutable", base.epochs,
                ForgeAutoConfigurator.suggest(10_000_000L, 16L << 30).epochs);
        assertNotNull(overridden.rationale);
        assertEquals("the architecture must be unchanged by the epoch override",
                base.vocabSize, overridden.vocabSize);
        assertEquals(base.dModel, overridden.dModel);
        assertEquals(base.numBlocks, overridden.numBlocks);
    }

    @Test
    public void noOverrideLeavesAutoConfigUnchanged() {
        ForgeAutoConfigurator.Config base = ForgeAutoConfigurator.suggest(10_000_000L, 16L << 30);
        assertNotNull(base);
        assertSame(base, LLMDarwinEngine.applyEpochOverride(base, false, base.epochs + 3));
        assertSame(base, LLMDarwinEngine.applyEpochOverride(base, true, base.epochs));
        org.junit.Assert.assertNull(LLMDarwinEngine.applyEpochOverride(null, true, 10));
    }
}
