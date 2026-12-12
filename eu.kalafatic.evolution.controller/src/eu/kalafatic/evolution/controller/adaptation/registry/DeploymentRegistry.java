package eu.kalafatic.evolution.controller.adaptation.registry;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Persistent, append-only deployment history for adapted models.
 *
 * <p>It records which model is currently active and which model was active before it.
 * Activation is explicit and never silently replaces a running deployment: the caller
 * must first verify the model (health check + real inference smoke test) and persist the
 * decision. The registry only tracks EVO's notion of the active model; it never writes to
 * or overwrites the original pretrained weights.</p>
 */
public final class DeploymentRegistry {

    private final Path dir;
    private final Path file;

    public DeploymentRegistry(Path dir) {
        this.dir = dir;
        this.file = dir.resolve("deployments.json");
        try {
            Files.createDirectories(dir);
        } catch (Exception ignored) {
            // A later write reports the real failure through status/history.
        }
    }

    public Path file() {
        return file;
    }

    /** Current + previous + full history. Returned as a defensive copy. */
    public synchronized JSONObject status() {
        return new JSONObject(read().toString());
    }

    public synchronized String currentModelName() {
        JSONObject current = read().optJSONObject("current");
        return current == null ? "" : current.optString("modelName", "");
    }

    /**
     * Activates {@code candidate}. The previous active model becomes {@code previous};
     * when there is no prior deployment, {@code fallbackPrevious} (for example the original
     * pretrained model identity) is used so a rollback target always exists.
     */
    public synchronized JSONObject activate(JSONObject candidate, JSONObject fallbackPrevious) {
        JSONObject state = read();
        JSONObject prior = state.optJSONObject("current");
        if (prior == null) {
            prior = fallbackPrevious;
        }
        if (prior != null) {
            prior = new JSONObject(prior.toString());
            if (!prior.has("kind")) prior.put("kind", "OLLAMA");
        }
        JSONObject active = new JSONObject(candidate.toString());
        active.put("state", "ACTIVE");
        active.put("activatedAt", System.currentTimeMillis());
        state.put("current", active);
        state.put("previous", prior == null ? JSONObject.NULL : prior);
        append(state, active, "ACTIVATED", null);
        write(state);
        return new JSONObject(state.toString());
    }

    /**
     * Rolls back to the previous deployment. The current deployment is retained as the
     * new previous entry so the rollback is itself reversible. Throws when no rollback
     * target exists, so callers cannot fabricate a successful rollback.
     */
    public synchronized JSONObject rollback(String actor, String reason) {
        JSONObject state = read();
        JSONObject current = state.optJSONObject("current");
        JSONObject previous = state.optJSONObject("previous");
        if (previous == null) {
            throw new IllegalStateException("No previous deployment is recorded; rollback is not possible.");
        }
        JSONObject target = new JSONObject(previous.toString());
        target.put("state", "ACTIVE");
        target.put("activatedAt", System.currentTimeMillis());
        target.put("rolledBackFrom", current == null ? "" : current.optString("modelName", ""));
        if (current != null) {
            current = new JSONObject(current.toString());
            current.put("state", "INACTIVE");
        }
        state.put("current", target);
        state.put("previous", current == null ? JSONObject.NULL : current);
        JSONObject event = new JSONObject(target.toString());
        event.put("actor", actor == null ? "" : actor);
        event.put("reason", reason == null ? "" : reason);
        append(state, event, "ROLLED_BACK", null);
        write(state);
        return new JSONObject(state.toString());
    }

    /**
     * Records a failed activation without changing the active model. This is how a broken
     * or missing artifact is reported while the previously active deployment stays in
     * service.
     */
    public synchronized void recordFailure(JSONObject candidate, String error) {
        JSONObject state = read();
        JSONObject event = candidate == null ? new JSONObject() : new JSONObject(candidate.toString());
        event.put("state", "FAILED");
        append(state, event, "ACTIVATION_FAILED", error);
        write(state);
    }

    private void append(JSONObject state, JSONObject entry, String event, String error) {
        JSONArray history = state.optJSONArray("history");
        if (history == null) {
            history = new JSONArray();
            state.put("history", history);
        }
        JSONObject row = new JSONObject(entry.toString());
        row.put("event", event);
        row.put("at", System.currentTimeMillis());
        if (error != null) row.put("error", error);
        history.put(row);
        // Bound the history so a long-lived installation cannot grow without limit.
        int max = 500;
        while (history.length() > max) {
            history.remove(0);
        }
    }

    private JSONObject read() {
        try {
            if (Files.isRegularFile(file)) {
                return new JSONObject(Files.readString(file, StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
            // A corrupt/unreadable history is reported as empty rather than crashing the UI.
        }
        JSONObject state = new JSONObject();
        state.put("current", JSONObject.NULL);
        state.put("previous", JSONObject.NULL);
        state.put("history", new JSONArray());
        return state;
    }

    private void write(JSONObject state) {
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve("deployments.json.tmp");
            Files.writeString(tmp, state.toString(2), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Unable to persist deployment history: " + e.getMessage(), e);
        }
    }
}
