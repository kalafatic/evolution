package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.forge.controller.service.impl.CandidateConfig;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;

import java.util.List;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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
    public void overriddenEpochCountReachesGeneratedCandidateConfigurations() {
        ForgeAutoConfigurator.Config base = ForgeAutoConfigurator.suggest(10_000_000L, 16L << 30);
        assertNotNull(base);
        int requested = base.epochs + 5;
        ForgeAutoConfigurator.Config overridden = LLMDarwinEngine.applyEpochOverride(base, true, requested);

        List<CandidateConfig> candidates = CandidateConfig.generate(overridden, 4);
        assertNotNull(candidates);
        assertTrue("candidate search must generate at least the baseline candidate", !candidates.isEmpty());
        for (CandidateConfig c : candidates) {
            assertEquals("every candidate (and therefore the winner passed to final refinement) "
                    + "must carry the requested epoch count", requested, c.epochs);
            assertTrue("candidate signature must reflect the executed epoch budget: " + c.signature(),
                    c.signature().contains("-ep" + requested + "-"));
        }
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
