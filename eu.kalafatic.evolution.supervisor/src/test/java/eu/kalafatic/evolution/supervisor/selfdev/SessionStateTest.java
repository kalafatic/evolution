package eu.kalafatic.evolution.supervisor.selfdev;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SessionStateTest {

    @Test
    public void legalTransitionsAreAllowed() {
        assertTrue(SessionState.CREATED.canTransitionTo(SessionState.INITIALIZING));
        assertTrue(SessionState.INITIALIZING.canTransitionTo(SessionState.CLONING));
        assertTrue(SessionState.CLONING.canTransitionTo(SessionState.BASELINE_BUILD));
        assertTrue(SessionState.BASELINE_BUILD.canTransitionTo(SessionState.BASELINE_TEST));
        assertTrue(SessionState.BASELINE_TEST.canTransitionTo(SessionState.READY));
        assertTrue(SessionState.READY.canTransitionTo(SessionState.TASK_PREPARATION));
        assertTrue(SessionState.TASK_PREPARATION.canTransitionTo(SessionState.TASK_DELIVERY));
        assertTrue(SessionState.TASK_DELIVERY.canTransitionTo(SessionState.WAITING_FOR_EVO));
        assertTrue(SessionState.WAITING_FOR_EVO.canTransitionTo(SessionState.VERIFYING));
        assertTrue(SessionState.VERIFYING.canTransitionTo(SessionState.ACCEPTING));
        assertTrue(SessionState.ACCEPTING.canTransitionTo(SessionState.COMMITTING));
        assertTrue(SessionState.COMMITTING.canTransitionTo(SessionState.ITERATION_ACCEPTED));
        assertTrue(SessionState.ITERATION_ACCEPTED.canTransitionTo(SessionState.READY));
        assertTrue(SessionState.VERIFYING.canTransitionTo(SessionState.ROLLING_BACK));
        assertTrue(SessionState.ROLLING_BACK.canTransitionTo(SessionState.ITERATION_REJECTED));
        assertTrue(SessionState.ITERATION_REJECTED.canTransitionTo(SessionState.READY));
        assertTrue(SessionState.READY.canTransitionTo(SessionState.PAUSING));
        assertTrue(SessionState.PAUSING.canTransitionTo(SessionState.PAUSED));
        assertTrue(SessionState.PAUSED.canTransitionTo(SessionState.READY));
        assertTrue(SessionState.AWAITING_USER_DECISION.canTransitionTo(SessionState.ACCEPTING));
        assertTrue(SessionState.AWAITING_USER_DECISION.canTransitionTo(SessionState.ROLLING_BACK));
        assertTrue(SessionState.AWAITING_USER_DECISION.canTransitionTo(SessionState.PUSHING));
        assertTrue(SessionState.PUSHING.canTransitionTo(SessionState.PUSHED));
        assertTrue(SessionState.PUSHED.canTransitionTo(SessionState.COMPLETED));
        assertTrue(SessionState.RECOVERY_REQUIRED.canTransitionTo(SessionState.AWAITING_USER_DECISION));
    }

    @Test
    public void illegalTransitionsAreRejected() {
        assertFalse(SessionState.CREATED.canTransitionTo(SessionState.READY));
        assertFalse(SessionState.READY.canTransitionTo(SessionState.COMMITTING));
        assertFalse(SessionState.PAUSED.canTransitionTo(SessionState.COMMITTING));
        assertFalse(SessionState.COMPLETED.canTransitionTo(SessionState.READY));
        assertTrue(SessionState.STOPPED.canTransitionTo(SessionState.PUSHING));
        assertFalse(SessionState.PUSHED.canTransitionTo(SessionState.PUSHING));
        assertFalse(SessionState.ROLLING_BACK.canTransitionTo(SessionState.ACCEPTING));
        assertFalse(SessionState.INITIALIZING.canTransitionTo(SessionState.TASK_PREPARATION));
    }

    @Test
    public void stateCategoriesAreExplicit() {
        assertTrue(SessionState.READY.isLoopActive());
        assertTrue(SessionState.VERIFYING.isIterationInProgress());
        assertFalse(SessionState.READY.isIterationInProgress());
        assertTrue(SessionState.COMPLETED.isTerminal());
        assertFalse(SessionState.STOPPED.isTerminal());
        assertTrue(SessionState.PAUSED.isPaused());
    }
}
