package eu.kalafatic.evolution.supervisor.selfdev;

/**
 * Durable SELF-DEV session event types.
 *
 * <p>Severity is a default; an event may override it (for example a failed
 * operation). Categories: session, iteration, user decision.</p>
 */
public enum SessionEventType {
    // Session
    SESSION_CREATED("INFO"),
    SESSION_INITIALIZING("INFO"),
    WORKSPACE_CREATED("INFO"),
    BASELINE_STARTED("INFO"),
    BASELINE_COMPLETED("INFO"),
    LOOP_STARTED("INFO"),
    SESSION_PAUSING("INFO"),
    SESSION_PAUSED("INFO"),
    SESSION_RESUMED("INFO"),
    SESSION_STOPPING("INFO"),
    SESSION_STOPPED("INFO"),
    SESSION_COMPLETED("INFO"),
    SESSION_FAILED("ERROR"),
    SESSION_RECOVERY_REQUIRED("WARNING"),
    SESSION_RECOVERED("WARNING"),
    // Iteration
    ITERATION_STARTED("INFO"),
    TASK_PREPARED("INFO"),
    TASK_DELIVERED("INFO"),
    EVO_PROGRESS("INFO"),
    EVO_COMPLETED("INFO"),
    VERIFICATION_STARTED("INFO"),
    BUILD_COMPLETED("INFO"),
    TESTS_COMPLETED("INFO"),
    ITERATION_ACCEPTED("INFO"),
    COMMIT_CREATED("INFO"),
    ITERATION_REJECTED("WARNING"),
    ROLLBACK_COMPLETED("WARNING"),
    RECOVERY_FAILED("ERROR"),
    // User decisions
    USER_DECISION_REQUIRED("INFO"),
    AWAITING_USER_DECISION("INFO"),
    PUSH_AUTHORIZATION_REQUESTED("INFO"),
    PUSH_PLAN_READY("INFO"),
    PUSH_COMPLETED("INFO"),
    PUSH_FAILED("ERROR"),
    PUSH_REJECTED("WARNING"),
    // Autonomous evidence-driven discovery, planning and selection
    DISCOVERY_STARTED("INFO"),
    DISCOVERY_COMPLETED("INFO"),
    DISCOVERY_FAILED("WARNING"),
    EVIDENCE_COLLECTED("INFO"),
    TASK_PROPOSED("INFO"),
    PROPOSAL_REQUESTED("INFO"),
    PROPOSAL_RECEIVED("INFO"),
    PROPOSAL_ACCEPTED("INFO"),
    PROPOSAL_REJECTED("WARNING"),
    PLANNING_FAILED("WARNING"),
    TASK_APPROVED("INFO"),
    TASK_SELECTED("INFO"),
    TASK_COMPLETED("INFO"),
    TASK_REJECTED("WARNING"),
    ADDITIONAL_PROBLEM("INFO"),
    NO_ELIGIBLE_TASKS("INFO"),
    STRATEGY_UPDATED("INFO"),
    // Commands / generic
    COMMAND_RECEIVED("INFO"),
    COMMAND_ACCEPTED("INFO"),
    COMMAND_COMPLETED("INFO"),
    COMMAND_REJECTED("WARNING"),
    COMMAND_FAILED("ERROR"),
    STATE_TRANSITION("INFO"),
    ILLEGAL_TRANSITION("WARNING"),
    LIMIT_REACHED("WARNING");

    private final String defaultSeverity;

    SessionEventType(String defaultSeverity) {
        this.defaultSeverity = defaultSeverity;
    }

    public String defaultSeverity() {
        return defaultSeverity;
    }
}
