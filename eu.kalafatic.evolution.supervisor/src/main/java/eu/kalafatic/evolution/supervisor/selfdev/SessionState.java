package eu.kalafatic.evolution.supervisor.selfdev;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Explicit, validated SELF-DEV session lifecycle states.
 *
 * <p>Transitions are declared centrally; any transition not listed is rejected
 * and recorded. The engine never relies on loosely coupled boolean flags.</p>
 */
public enum SessionState {
    CREATED,
    INITIALIZING,
    CLONING,
    BASELINE_BUILD,
    BASELINE_TEST,
    READY,
    TASK_PREPARATION,
    TASK_DELIVERY,
    WAITING_FOR_EVO,
    VERIFYING,
    ACCEPTING,
    COMMITTING,
    ITERATION_ACCEPTED,
    ROLLING_BACK,
    ITERATION_REJECTED,
    PAUSING,
    PAUSED,
    STOPPING,
    STOPPED,
    COMPLETED,
    FAILED,
    RECOVERY_REQUIRED,
    AWAITING_USER_DECISION,
    PUSHING,
    PUSHED;

    private static final Map<SessionState, Set<SessionState>> ALLOWED;

    static {
        Map<SessionState, Set<SessionState>> map = new EnumMap<>(SessionState.class);
        map.put(CREATED, EnumSet.of(INITIALIZING, STOPPED, FAILED, STOPPING));
        map.put(INITIALIZING, EnumSet.of(CLONING, STOPPING, STOPPED, FAILED));
        map.put(CLONING, EnumSet.of(BASELINE_BUILD, STOPPING, STOPPED, FAILED));
        map.put(BASELINE_BUILD, EnumSet.of(BASELINE_TEST, STOPPING, STOPPED, FAILED));
        map.put(BASELINE_TEST, EnumSet.of(READY, STOPPING, STOPPED, FAILED));
        map.put(READY, EnumSet.of(TASK_PREPARATION, PAUSING, PAUSED, STOPPING, STOPPED,
                COMPLETED, AWAITING_USER_DECISION, FAILED));
        map.put(TASK_PREPARATION, EnumSet.of(TASK_DELIVERY, ROLLING_BACK, STOPPING, STOPPED, FAILED));
        map.put(TASK_DELIVERY, EnumSet.of(WAITING_FOR_EVO, ROLLING_BACK, STOPPING, STOPPED, FAILED));
        map.put(WAITING_FOR_EVO, EnumSet.of(VERIFYING, ROLLING_BACK, STOPPING, STOPPED, FAILED));
        map.put(VERIFYING, EnumSet.of(ACCEPTING, AWAITING_USER_DECISION, ROLLING_BACK,
                STOPPING, STOPPED, FAILED));
        map.put(ACCEPTING, EnumSet.of(COMMITTING, ROLLING_BACK, STOPPING, STOPPED, FAILED));
        map.put(COMMITTING, EnumSet.of(ITERATION_ACCEPTED, ROLLING_BACK, STOPPING, STOPPED, FAILED));
        map.put(ITERATION_ACCEPTED, EnumSet.of(READY, PAUSING, PAUSED, AWAITING_USER_DECISION,
                STOPPING, STOPPED, FAILED));
        map.put(ROLLING_BACK, EnumSet.of(ITERATION_REJECTED, FAILED, STOPPING, STOPPED));
        map.put(ITERATION_REJECTED, EnumSet.of(READY, PAUSING, PAUSED, AWAITING_USER_DECISION,
                STOPPING, STOPPED, FAILED));
        map.put(PAUSING, EnumSet.of(PAUSED, STOPPING, STOPPED, FAILED));
        map.put(PAUSED, EnumSet.of(READY, TASK_PREPARATION, AWAITING_USER_DECISION, STOPPING,
                STOPPED, COMPLETED, FAILED, PUSHING));
        map.put(STOPPING, EnumSet.of(STOPPED, FAILED));
        map.put(STOPPED, EnumSet.of(AWAITING_USER_DECISION, PUSHING, COMPLETED, FAILED, READY,
                ACCEPTING, ROLLING_BACK));
        map.put(AWAITING_USER_DECISION, EnumSet.of(READY, TASK_PREPARATION, PAUSED, STOPPED,
                PUSHING, COMPLETED, FAILED, ACCEPTING, ROLLING_BACK, STOPPING, PAUSING));
        map.put(PUSHING, EnumSet.of(PUSHED, AWAITING_USER_DECISION, STOPPED, FAILED));
        map.put(PUSHED, EnumSet.of(COMPLETED, STOPPED, FAILED, AWAITING_USER_DECISION));
        map.put(COMPLETED, EnumSet.noneOf(SessionState.class));
        map.put(FAILED, EnumSet.of(COMPLETED, STOPPED, AWAITING_USER_DECISION));
        map.put(RECOVERY_REQUIRED, EnumSet.of(AWAITING_USER_DECISION, PAUSED, STOPPED, FAILED));
        ALLOWED = Collections.unmodifiableMap(map);
    }

    public boolean canTransitionTo(SessionState target) {
        if (target == null) {
            return false;
        }
        return ALLOWED.getOrDefault(this, EnumSet.noneOf(SessionState.class)).contains(target);
    }

    public Set<SessionState> allowedTargets() {
        return ALLOWED.getOrDefault(this, EnumSet.noneOf(SessionState.class));
    }

    /** State in which the development loop may schedule work. */
    public boolean isLoopActive() {
        return this == READY || this == TASK_PREPARATION || this == TASK_DELIVERY
                || this == WAITING_FOR_EVO || this == VERIFYING || this == ACCEPTING
                || this == COMMITTING || this == ROLLING_BACK;
    }

    /** State in which an iteration is currently owned by the engine. */
    public boolean isIterationInProgress() {
        return this == TASK_PREPARATION || this == TASK_DELIVERY || this == WAITING_FOR_EVO
                || this == VERIFYING || this == ACCEPTING || this == COMMITTING
                || this == ROLLING_BACK;
    }

    public boolean isTerminal() {
        return this == COMPLETED;
    }

    public boolean isPaused() {
        return this == PAUSED;
    }

    public boolean isStopped() {
        return this == STOPPED;
    }
}
