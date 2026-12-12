package eu.kalafatic.evolution.controller.adaptation.registry;

import java.nio.file.Files;
import java.nio.file.Path;

import org.json.JSONObject;

/**
 * Deployment lifecycle: health-gated activation, explicit rollback and failed-activation
 * recovery. It is deliberately independent of the HTTP server and the worker so it can be
 * unit-tested with a fake smoke tester.
 *
 * <p>The active deployment is only changed after a successful verification. A failed
 * smoke test is recorded as a failure and leaves the previously active deployment in
 * service.</p>
 */
public final class DeploymentService {

    /** Performs a real inference smoke test for a model identity. */
    public interface SmokeTester {
        JSONObject test(String modelName);
    }

    private final DeploymentRegistry registry;
    private final SmokeTester smokeTester;

    public DeploymentService(DeploymentRegistry registry, SmokeTester smokeTester) {
        this.registry = registry;
        this.smokeTester = smokeTester;
    }

    public DeploymentRegistry registry() {
        return registry;
    }

    public JSONObject status() {
        return registry.status();
    }

    /**
     * Verifies {@code candidate} (real inference unless it is the base model) and activates
     * it only on success. Returns a result object with {@code activated} and the reason.
     */
    public JSONObject activate(JSONObject candidate, JSONObject baseFallback) {
        JSONObject result = new JSONObject();
        result.put("candidate", candidate);
        String kind = candidate.optString("kind", "OLLAMA");
        JSONObject smoke;
        if ("BASE".equals(kind)) {
            smoke = verifyBase(candidate);
        } else {
            smoke = smokeTester == null ? failed("No smoke tester configured.") : smokeTester.test(candidate.optString("modelName", ""));
        }
        result.put("smoke", smoke);
        if (!smoke.optBoolean("passed", false)) {
            String error = smoke.optString("error", "Smoke test did not pass.");
            registry.recordFailure(candidate, error);
            result.put("activated", false);
            result.put("error", error);
            result.put("deployment", registry.status());
            return result;
        }
        registry.activate(candidate, baseFallback);
        result.put("activated", true);
        result.put("deployment", registry.status());
        return result;
    }

    /**
     * Rolls back to the recorded previous deployment after re-verifying it. If verification
     * fails the active deployment is unchanged and the returned result says so.
     */
    public JSONObject rollback(String actor, String reason) {
        JSONObject state = registry.status();
        JSONObject previous = state.optJSONObject("previous");
        if (previous == null) {
            throw new IllegalStateException("No previous deployment is recorded; rollback is not possible.");
        }
        String kind = previous.optString("kind", "OLLAMA");
        JSONObject smoke = "BASE".equals(kind)
                ? verifyBase(previous)
                : (smokeTester == null ? failed("No smoke tester configured.")
                : smokeTester.test(previous.optString("modelName", "")));
        JSONObject result = new JSONObject();
        result.put("rollbackTarget", previous);
        result.put("smoke", smoke);
        if (!smoke.optBoolean("passed", false)) {
            String error = smoke.optString("error", "Rollback target failed verification.");
            registry.recordFailure(previous, error);
            result.put("rolledBack", false);
            result.put("error", error);
            result.put("deployment", registry.status());
            return result;
        }
        JSONObject after = registry.rollback(actor, reason);
        result.put("rolledBack", true);
        result.put("deployment", after);
        return result;
    }

    private JSONObject verifyBase(JSONObject base) {
        JSONObject r = new JSONObject();
        r.put("kind", "BASE");
        String path = base.optString("modelPath", "");
        boolean exists = !path.isBlank() && Files.exists(Path.of(path));
        r.put("path", path);
        r.put("exists", exists);
        r.put("passed", exists);
        if (!exists) r.put("error", "Base model path is missing: " + path);
        return r;
    }

    private static JSONObject failed(String error) {
        JSONObject r = new JSONObject();
        r.put("passed", false);
        r.put("error", error);
        return r;
    }
}
