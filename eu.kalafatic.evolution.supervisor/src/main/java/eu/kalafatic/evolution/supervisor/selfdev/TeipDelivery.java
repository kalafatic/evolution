package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;

/**
 * Seam between the Supervisor lifecycle and the TEIP transport.
 *
 * <p>The production implementation is {@link TeipTaskClient}; tests can inject a
 * deterministic implementation without starting an EVO server.</p>
 */
public interface TeipDelivery {

    /** Identifiers of an accepted TEIP execution. */
    record Submission(String executionId, String correlationId) {
    }

    /** TEIP execution status snapshot. */
    record State(String status, String message, int progress) {
        public boolean isTerminal() {
            return "COMPLETED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status);
        }

        public boolean isCompleted() {
            return "COMPLETED".equals(status);
        }
    }

    /**
     * Delivers the task and prompt to EVO, bound to the assigned disposable
     * workspace.
     */
    Submission submit(File workspace, File sourceRepository, String instruction,
                      String correlationId) throws Exception;

    /**
     * Submits a read-only analysis instruction (evidence-based planning) to
     * EVO. The workspace is provided as context only; write/execute scopes are
     * not granted. Implementations that cannot support analysis submissions
     * keep the default and planning fails explicitly.
     */
    default Submission submitAnalysis(File workspace, File sourceRepository, String instruction,
                                      String correlationId) throws Exception {
        throw new UnsupportedOperationException(
                "This TEIP transport does not support analysis submissions");
    }

    /** Polls the current execution status. */
    State poll(String executionId) throws Exception;

    /** Returns the completion summary once terminal. */
    String result(String executionId) throws Exception;

    /** Requests cooperative cancellation of an execution. */
    void cancel(String executionId, String reason) throws Exception;
}
