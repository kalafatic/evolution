package eu.kalafatic.evolution.supervisor.selfdev;

/**
 * Development categories for the autonomous SELF-DEV backlog.
 *
 * <p>The category expresses the nature of the work and drives both
 * prioritisation (correctness and stability first, cosmetics last) and the
 * verification contract (an optimisation requires measurement, a refactoring
 * requires behaviour preservation, a defect requires a regression test).</p>
 */
public enum DevelopmentCategory {

    /** Restore build, test or runtime stability. Highest priority. */
    STABILIZATION(60, "Restore build/test/runtime stability without changing intended behaviour"),

    /** Fix incorrect behaviour. */
    CORRECTNESS(55, "Fix an incorrect or missing behaviour with a regression test where practical"),

    /** Improve measured performance. */
    OPTIMIZATION(30, "Improve a measured performance characteristic (before/after evidence required)"),

    /** Behaviour-preserving structural improvement. */
    REFACTORING(20, "Improve structure while preserving observable behaviour (tests must stay green)"),

    /** Capability or quality improvement. */
    IMPROVEMENT(15, "Add or improve a capability that is not a defect");

    private final int weight;
    private final String description;

    DevelopmentCategory(int weight, String description) {
        this.weight = weight;
        this.description = description;
    }

    /** Base priority weight; higher means more important. */
    public int weight() {
        return weight;
    }

    public String description() {
        return description;
    }

    /** Optimisation work requires a before/after measurement. */
    public boolean requiresMeasurement() {
        return this == OPTIMIZATION;
    }

    /** Refactoring must explicitly preserve behaviour. */
    public boolean requiresBehaviourPreservation() {
        return this == REFACTORING;
    }

    /** Correctness/stability work requires a regression test where practical. */
    public boolean requiresRegressionTest() {
        return this == CORRECTNESS || this == STABILIZATION;
    }

    public static DevelopmentCategory parse(String value, DevelopmentCategory fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return valueOf(value.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
