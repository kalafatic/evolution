package eu.kalafatic.evolution.controller.clean;

import org.json.JSONObject;

/**
 * Delegation boundary to a family application's own CLEAN service. Evolution never
 * duplicates remote cleanup logic or deletes another application's data directly.
 */
public interface CleanupApplicationAdapter {

    /** Stable family application id, e.g. DCODE, DSTUDIO, ENR. */
    String application();

    /** Calls the application's CLEAN preview API. */
    JSONObject preview(CleanScope scope) throws CleanupAdapterException;

    /** Calls the application's CLEAN execute API with explicit confirmation. */
    JSONObject execute(String operationId, CleanScope scope, boolean confirm)
            throws CleanupAdapterException;

    /** Calls the application's CLEAN manifest listing API. */
    JSONObject listManifests() throws CleanupAdapterException;

    /** Reads one application-local CLEAN manifest by operation id. */
    JSONObject readManifest(String operationId) throws CleanupAdapterException;
}
