package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.ADarwinEngine;
import eu.kalafatic.evolution.controller.orchestration.selfdev.CodingEngine;
import eu.kalafatic.evolution.controller.orchestration.selfdev.DeveloperEngine;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Separation test (§12): proves the Coder/Developer architectural boundary structurally.
 *
 * <ul>
 *   <li>Coder Mode uses the internal {@link CodingEngine} — EVO owns the agent loop; it does
 *       not delegate to an external harness.</li>
 *   <li>Developer Mode uses {@link DeveloperEngine}, which extends the internal engine but
 *       adds a harness-delegation path ({@code delegateToHarness}) — the external harness
 *       owns the agent loop and EVO supervises.</li>
 * </ul>
 *
 * <p>Engine construction (and thus factory routing) requires a fully-wired session
 * container, which is exercised separately by {@code DarwinDeveloperModeIntegrationTest};
 * this test asserts the structural boundary without the heavyweight session bootstrap.</p>
 */
public class CoderDeveloperSeparationTest {

    @Test
    public void testCoderAndDeveloperShareInternalBaseButAreDistinct() {
        // Developer Mode reuses the internal Darwin loop base (shared infrastructure) ...
        assertEquals("DeveloperEngine must extend the internal CodingEngine",
                CodingEngine.class, DeveloperEngine.class.getSuperclass());
        assertEquals("CodingEngine must extend the shared ADarwinEngine",
                ADarwinEngine.class, CodingEngine.class.getSuperclass());
    }

    @Test
    public void testDelegationBoundaryIsStructural() {
        // DeveloperEngine owns a harness-delegation path; CodingEngine (internal Coder)
        // does not. This proves the two modes do not silently share the delegation path.
        boolean developerDelegates = Arrays.stream(DeveloperEngine.class.getDeclaredMethods())
                .anyMatch(m -> "delegateToHarness".equals(m.getName()));
        boolean coderDelegates = Arrays.stream(CodingEngine.class.getDeclaredMethods())
                .anyMatch(m -> "delegateToHarness".equals(m.getName()));
        assertTrue("DeveloperEngine must own a harness-delegation method", developerDelegates);
        assertFalse("Internal CodingEngine must not own a harness-delegation method", coderDelegates);
    }
}
