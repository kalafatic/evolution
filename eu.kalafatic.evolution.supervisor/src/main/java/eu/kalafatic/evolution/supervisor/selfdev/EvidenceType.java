package eu.kalafatic.evolution.supervisor.selfdev;

/** Evidence categories collected by the read-only project observer. */
public enum EvidenceType {
    SUREFIRE_FAILURE("HIGH"),
    BUILD_FAILURE("CRITICAL"),
    RUNTIME_EXCEPTION("HIGH"),
    LOG_ERROR("MEDIUM"),
    TODO_MARKER("LOW"),
    DEFECT_REGISTER("HIGH"),
    AUDIT_FINDING("MEDIUM"),
    PERFORMANCE_MEASUREMENT("LOW"),
    ITERATION_REJECTION("MEDIUM"),
    EVO_ADDITIONAL_PROBLEM("MEDIUM"),
    MISSING_SOURCE("INFO");

    private final String defaultSeverity;

    EvidenceType(String defaultSeverity) {
        this.defaultSeverity = defaultSeverity;
    }

    public String defaultSeverity() {
        return defaultSeverity;
    }
}
