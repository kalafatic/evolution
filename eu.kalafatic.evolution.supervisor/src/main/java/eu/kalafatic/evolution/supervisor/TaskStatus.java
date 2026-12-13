package eu.kalafatic.evolution.supervisor;

/**
 * Lifecycle status of a Supervisor development task.
 *
 * <p>The first block is used by the legacy in-memory Supervisor task queue. The
 * second block is used by the persistent, evidence-driven SELF-DEV backlog
 * (see {@code eu.kalafatic.evolution.supervisor.selfdev}). The two share one
 * model so the platform does not grow a second task abstraction.</p>
 */
public enum TaskStatus {
    // Legacy Supervisor queue
    CREATED,
    READY,
    EVO_RUNNING,
    EVO_COMPLETED,
    EVO_SHUTDOWN,
    BUILDING,
    TESTING,
    RUNNING,
    VERIFYING,
    EVO_FAILED,
    BUILD_FAILED,
    TEST_FAILED,
    RUN_FAILED,
    VERIFICATION_FAILED,
    CANCELLED,

    // Persistent evidence-driven backlog
    /** Discovered from evidence, not yet planned/approved. */
    PROPOSED,
    /** A Supervisor-validated proposal exists; eligible for selection. */
    APPROVED,
    /** Selected for the next iteration. */
    SELECTED,
    /** Currently being developed. */
    IN_PROGRESS,
    /** Completed and committed locally. */
    COMPLETED,
    /** An iteration failed or was rejected; requires new evidence to retry. */
    REJECTED,
    /** Planning or execution is blocked; the reason is recorded. */
    BLOCKED,
    /** Explicitly deferred by the user or a dependency. */
    DEFERRED,
    /** Duplicate of another backlog task. */
    DUPLICATE,
    /** Replaced by another backlog task. */
    SUPERSEDED
}
