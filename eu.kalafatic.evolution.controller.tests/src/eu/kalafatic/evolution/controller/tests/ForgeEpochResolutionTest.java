package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import org.json.JSONObject;
import org.junit.Test;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;

/**
 * Regression for the "configured 10 epochs, monitor shows 1/1" defect. An explicitly set
 * epoch count must win over AUTO derivation; AUTO still derives when the user did not set it.
 */
public class ForgeEpochResolutionTest {

    @Test
    public void explicitEpochsWinOverAutoDerivation() {
        JSONObject ui = new JSONObject();
        ui.put("epochs", 10);
        ui.put("epochsExplicitlySet", true);
        assertEquals(10, LLMDarwinEngine.resolveEffectiveEpochs(1, true, ui));
    }

    @Test
    public void autoStillDerivesWhenUserDidNotOverride() {
        JSONObject ui = new JSONObject();
        ui.put("epochs", 10); // persisted value, but not marked explicit
        assertEquals("AUTO must derive when the user did not explicitly set epochs",
                1, LLMDarwinEngine.resolveEffectiveEpochs(1, true, ui));
    }

    @Test
    public void nonAutoHonoursConfiguredEpochs() {
        JSONObject ui = new JSONObject();
        ui.put("epochs", 12);
        assertEquals(12, LLMDarwinEngine.resolveEffectiveEpochs(4, false, ui));
    }

    @Test
    public void nonAutoTreats64AsUnconfiguredSentinel() {
        JSONObject ui = new JSONObject();
        ui.put("epochs", 64);
        assertEquals(4, LLMDarwinEngine.resolveEffectiveEpochs(4, false, ui));
    }

    @Test
    public void explicit64StillWins() {
        JSONObject ui = new JSONObject();
        ui.put("epochs", 64);
        ui.put("epochsExplicitlySet", true);
        assertEquals(64, LLMDarwinEngine.resolveEffectiveEpochs(4, true, ui));
    }

    @Test
    public void epochsAreClampedToSafeRange() {
        JSONObject ui = new JSONObject();
        ui.put("epochs", 500);
        ui.put("epochsExplicitlySet", true);
        assertEquals(100, LLMDarwinEngine.resolveEffectiveEpochs(2, true, ui));
        ui.put("epochs", 0);
        assertEquals(2, LLMDarwinEngine.resolveEffectiveEpochs(2, true, ui));
        assertEquals(1, LLMDarwinEngine.resolveEffectiveEpochs(0, true, null));
    }
}
