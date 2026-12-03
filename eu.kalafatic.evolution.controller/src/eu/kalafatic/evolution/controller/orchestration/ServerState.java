package eu.kalafatic.evolution.controller.orchestration;

/**
 * Authoritative runtime states for EVO network servers and web applications.
 *
 * <p>State semantics:</p>
 * <ul>
 *   <li>{@link #DISABLED} — configured off ({@code webServer.enabled=false}); start refused.</li>
 *   <li>{@link #CONFIGURED} — configuration resolved and validated, but not yet started.</li>
 *   <li>{@link #STOPPED} — was running and has been explicitly stopped (or never started).</li>
 *   <li>{@link #STARTING} — start requested, readiness not yet confirmed.</li>
 *   <li>{@link #RUNNING} — bound and answering the readiness probe.</li>
 *   <li>{@link #DEGRADED} — answering, but a non-fatal dependency check failed.</li>
 *   <li>{@link #BLOCKED} — start requested but refused by an external condition (e.g. port conflict).</li>
 *   <li>{@link #STOPPING} — stop requested, teardown not yet confirmed.</li>
 *   <li>{@link #FAILED} — start or runtime failure.</li>
 * </ul>
 */
public enum ServerState {
    DISABLED,
    CONFIGURED,
    STOPPED,
    STARTING,
    RUNNING,
    DEGRADED,
    BLOCKED,
    STOPPING,
    FAILED;

    public boolean isRunning() {
        return this == RUNNING || this == DEGRADED;
    }

    public boolean canStart() {
        return this == CONFIGURED || this == STOPPED || this == FAILED || this == BLOCKED;
    }

    public boolean canStop() {
        return this == RUNNING || this == DEGRADED || this == STARTING;
    }

    public boolean canRestart() {
        return this == RUNNING || this == DEGRADED || this == STOPPED
                || this == FAILED || this == BLOCKED || this == CONFIGURED;
    }
}
