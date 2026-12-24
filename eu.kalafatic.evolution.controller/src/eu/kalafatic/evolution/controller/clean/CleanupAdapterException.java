package eu.kalafatic.evolution.controller.clean;

/** Failure raised by a remote application CLEAN adapter with a classified status. */
public class CleanupAdapterException extends Exception {

    private static final long serialVersionUID = 1L;

    public static final String STATUS_UNAVAILABLE = "UNAVAILABLE";
    public static final String STATUS_BLOCKED = "BLOCKED";
    public static final String STATUS_FAILED = "FAILED";

    private final String status;

    public CleanupAdapterException(String status, String message) {
        super(message);
        this.status = status == null || status.isBlank() ? STATUS_FAILED : status;
    }

    public CleanupAdapterException(String status, String message, Throwable cause) {
        super(message, cause);
        this.status = status == null || status.isBlank() ? STATUS_FAILED : status;
    }

    public String status() {
        return status;
    }
}
