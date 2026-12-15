package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;

/**
 * The Supervisor-owned stop → build → deploy → start → verify connection around
 * an iteration. The session engine remains the single iteration loop; this seam
 * only supplies the application lifecycle that the loop cannot perform itself.
 */
public interface DeploymentLifecycle {

    record Deployment(String deploymentId, File productDir, int port, String commit,
                      BuildTestEvidence evidence) {
        public Deployment withPort(int newPort) {
            return new Deployment(deploymentId, productDir, newPort, commit, evidence);
        }
    }

    /**
     * Identity of the EVO process that initiated the handover. The Supervisor
     * becomes the process owner at the first stop; until then this is the only
     * authoritative handle on the EVO under development.
     *
     * @param pid         OS process id, or -1 when unknown
     * @param port        HTTP port the EVO serves, or -1 when unknown
     * @param commandLine command line used to verify the PID identity, or null
     */
    record EvoProcessHint(long pid, int port, String commandLine) {
        public boolean isPresent() {
            return pid > 0;
        }
    }

    boolean isEnabled();

    /**
     * Stops the EVO under development, if running. A non-null hint identifies the
     * handover process that the Supervisor did not launch itself; the hint must
     * be identity-checked before termination.
     */
    void stopEvo(EvoProcessHint hint) throws Exception;

    /** Stops the EVO processes the Supervisor owns. */
    default void stopEvo() throws Exception {
        stopEvo(null);
    }

    /** Deploys an already-built product into a versioned deployment directory. */
    Deployment deployExisting(File workspace, String deploymentId, String commit,
                              BuildTestEvidence evidence) throws Exception;

    /** Builds the workspace, then deploys the resulting product. */
    Deployment buildAndDeploy(File workspace, String deploymentId, long timeoutSeconds)
            throws Exception;

    /** Starts the deployed product and verifies runtime health on the TEIP port. */
    Deployment startAndVerify(Deployment deployment, long timeoutSeconds) throws Exception;

    /** Records that the deployment became the accepted version. */
    void recordAccepted(Deployment deployment, String commit) throws Exception;

    /**
     * Restores the last accepted source (already rolled back by the engine),
     * rebuilds it, deploys it and starts/verifies it.
     */
    void restoreAndStart(File workspace, String lastAcceptedCommit, String deploymentId,
                         long timeoutSeconds) throws Exception;

    void close();
}
