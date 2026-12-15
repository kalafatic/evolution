package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Strategy is explicit, validated and durable; autonomy is opt-in.
 */
public class AutonomyStrategyTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void defaultsKeepAutonomyDisabled() {
        AutonomyStrategy strategy = new AutonomyStrategy();
        assertFalse(strategy.isEnabled());
        assertTrue(strategy.isAutoPlan());
        assertTrue(strategy.isAllowOptimization());
        assertTrue(strategy.isAllowRefactoring());
    }

    @Test
    public void roundTripsThroughTheSessionDirectory() throws Exception {
        File dir = temp.newFolder("session");
        AutonomyStrategy strategy = new AutonomyStrategy();
        strategy.setEnabled(true);
        strategy.setAllowOptimization(false);
        strategy.setMinimumPriority(25.0);
        strategy.setMaxTaskAttempts(4);
        strategy.save(dir);

        AutonomyStrategy loaded = AutonomyStrategy.load(dir);
        assertTrue(loaded.isEnabled());
        assertFalse(loaded.isAllowOptimization());
        assertEquals(25.0, loaded.getMinimumPriority(), 0.0001);
        assertEquals(4, loaded.getMaxTaskAttempts());
    }

    @Test
    public void rejectsAmbiguousOrInvalidLimits() {
        AutonomyStrategy strategy = new AutonomyStrategy();
        try {
            strategy.update(Map.of("maxTaskAttempts", 0));
            fail("zero attempts must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("maxTaskAttempts"));
        }
        try {
            strategy.update(Map.of("minimumPriority", -1.0));
            fail("negative minimum priority must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("minimumPriority"));
        }
    }

    @Test
    public void extractsNestedAndFlatPayloadSettings() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("autonomy", Map.of("enabled", true, "allowRefactoring", false));
        payload.put("autonomyEnabled", true);
        payload.put("maxPlanningAttempts", 5);

        Map<String, Object> patch = AutonomyStrategy.patchFromPayload(payload);
        assertEquals(Boolean.TRUE, patch.get("enabled"));
        assertEquals(Boolean.FALSE, patch.get("allowRefactoring"));
        assertEquals(5, patch.get("maxPlanningAttempts"));
    }
}
