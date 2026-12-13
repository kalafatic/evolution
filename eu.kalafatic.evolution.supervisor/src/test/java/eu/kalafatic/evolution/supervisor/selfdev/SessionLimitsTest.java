package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;

public class SessionLimitsTest {

    @Test
    public void zeroIsRejectedAndUnlimitedIsMinusOne() {
        assertThrows(IllegalArgumentException.class,
                () -> SessionLimits.fromMap(Map.of("maxIterations", 0)));
        assertThrows(IllegalArgumentException.class,
                () -> SessionLimits.fromMap(Map.of("maxSessionDurationSeconds", 0)));
        SessionLimits limits = SessionLimits.fromMap(Map.of("maxIterations", -1));
        assertTrue(limits.isIterationsUnlimited());
        assertTrue(limits.isDurationUnlimited());
    }

    @Test
    public void positiveLimitsAreAccepted() {
        SessionLimits limits = SessionLimits.fromMap(Map.of(
                "maxIterations", 5,
                "maxSessionDurationSeconds", 3600,
                "maxIterationDurationSeconds", 60,
                "maxConsecutiveFailures", 2,
                "maxRecoveryAttempts", 1));
        assertEquals(5, limits.getMaxIterations());
        assertEquals(3600, limits.getMaxSessionDurationSeconds());
        assertEquals(60, limits.getMaxIterationDurationSeconds());
        assertEquals(2, limits.getMaxConsecutiveFailures());
        assertEquals(1, limits.getMaxRecoveryAttempts());
        assertFalse(limits.isIterationsUnlimited());
    }

    @Test
    public void invalidUpdateDoesNotMutateExistingLimits() {
        SessionLimits limits = SessionLimits.fromMap(Map.of("maxIterations", 3));
        assertThrows(IllegalArgumentException.class,
                () -> limits.update(Map.of("maxIterations", 0)));
        assertEquals("a rejected update must not partially mutate the limits",
                3, limits.getMaxIterations());
    }

    @Test
    public void invalidStringIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> SessionLimits.fromMap(Map.of("maxIterations", "not-a-number")));
    }
}
