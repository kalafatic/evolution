package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.IOException;

/**
 * Classified failure of an EVO planning round-trip.
 *
 * <p>Carries the complete planning instruction and the raw model response (when
 * one was received) so the Supervisor can preserve both as evidence and never
 * silently accept malformed output. Retry eligibility is explicit and bounded
 * by the task's {@code maxPlanningAttempts} strategy.</p>
 */
public final class PlanningFailureException extends IOException {

    public enum Category {
        EMPTY_RESPONSE,
        NO_JSON,
        MALFORMED_JSON,
        UNSUPPORTED_SHAPE,
        EXECUTION_FAILED,
        TIMED_OUT,
        CANCELLED,
        MODEL_UNAVAILABLE
    }

    private final Category category;
    private final String instruction;
    private final String rawResponse;
    private final boolean retryable;

    public PlanningFailureException(Category category, String message, Throwable cause,
                                    String instruction, String rawResponse, boolean retryable) {
        super(message, cause);
        this.category = category == null ? Category.EXECUTION_FAILED : category;
        this.instruction = instruction;
        this.rawResponse = rawResponse;
        this.retryable = retryable;
    }

    public Category getCategory() {
        return category;
    }

    public String getInstruction() {
        return instruction;
    }

    public String getRawResponse() {
        return rawResponse;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public PlanningFailureException withInstruction(String value) {
        return new PlanningFailureException(category, getMessage(), getCause(), value,
                rawResponse, retryable);
    }

    public static boolean defaultRetryable(Category category) {
        return switch (category) {
            case MODEL_UNAVAILABLE, CANCELLED -> false;
            case EMPTY_RESPONSE, NO_JSON, MALFORMED_JSON, UNSUPPORTED_SHAPE,
                    EXECUTION_FAILED, TIMED_OUT -> true;
        };
    }
}
