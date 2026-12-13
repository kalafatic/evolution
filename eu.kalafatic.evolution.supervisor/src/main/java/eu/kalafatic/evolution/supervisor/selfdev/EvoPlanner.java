package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * Seam for obtaining an EVO development proposal through TEIP.
 *
 * <p>The Supervisor owns the decision (validation, acceptance, commit); EVO
 * only analyses evidence and proposes a solution. Implementations must not
 * modify the source repository.</p>
 */
public interface EvoPlanner {

    DevelopmentProposal propose(File workspace, File sourceRepository,
                                DevelopmentTask task, EvidenceReport evidence,
                                String correlationId, long timeoutSeconds) throws Exception;

    /** Requests cooperative cancellation of an in-flight planning call. */
    default void cancel() {
    }
}
