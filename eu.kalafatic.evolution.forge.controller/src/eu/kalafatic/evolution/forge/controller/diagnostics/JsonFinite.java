package eu.kalafatic.evolution.forge.controller.diagnostics;

/**
 * Pure-Java finite-number helpers used at JSON serialization boundaries to guarantee that
 * NaN and Infinity never reach a JSON document (the underlying JSON implementations throw
 * {@code "JSON does not allow non-finite numbers"} when given a non-finite double).
 *
 * <p>Policy: non-finite values are replaced with an explicit fallback or omitted, never
 * silently converted to zero (which would fabricate a valid-looking metric). The concrete
 * JSON-object helpers live at the JSON boundary in the calling bundle; this class provides
 * the shared, dependency-free predicate and coercion logic.</p>
 */
public final class JsonFinite {

    private JsonFinite() {}

    /** True when the value is a normal, finite double. */
    public static boolean isFinite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    /** Returns {@code v} when finite, otherwise {@code fallback}. */
    public static double finiteOr(double v, double fallback) {
        return isFinite(v) ? v : fallback;
    }
}
