package eu.kalafatic.evolution.controller.orchestration;

import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import eu.kalafatic.evolution.controller.log.Log;

/**
 * Resolves the HTTP port of a live EVO backend that exposes the Dataset API
 * ({@code /forge/dataset/*}). Server ownership and lifecycle remain with
 * {@link ServerManager}; this resolver only reads ServerManager's authoritative
 * entries and verifies — via the {@code X-EVO-Application} identity header plus a
 * Dataset-API probe — that a candidate genuinely serves the EVO backend rather than
 * some unrelated process that happens to occupy the port.
 *
 * <p>Candidate order: {@code HTTP_PRIMARY} (when running), then {@code DEVELOP}
 * (when running — it runs the same {@code EvolutionServer} and exposes the dataset
 * routes), then the configured port as a last resort that is still identity-verified
 * before it is ever trusted. No candidate is selected without identity verification,
 * and a port occupied by a foreign process is never treated as an EVO server.</p>
 */
public final class DatasetBackendResolver {

    /** Value the embedded EvolutionServer emits as {@code X-EVO-Application}. */
    public static final String EVO_IDENTITY = "evolution";

    /** Lightweight, side-effect-free Dataset API endpoint used for identity probing. */
    public static final String PROBE_PATH = "/forge/dataset/artifacts";

    /** Per-probe connect/read timeout (milliseconds). */
    public static final int PROBE_TIMEOUT_MS = 2000;

    private DatasetBackendResolver() {
        // static utility
    }

    /**
     * Outcome of a backend resolution.
     */
    public static final class Resolution {
        /** Selected port, or -1 when no EVO backend could be verified. */
        public final int port;
        /** ServerManager service id ({@code HTTP_PRIMARY}/{@code DEVELOP}) or {@code CONFIGURED}. */
        public final String serviceId;
        /** True when the selected port answered with the EVO identity header. */
        public final boolean identityVerified;
        /** The observed {@code X-EVO-Application} value, or null. */
        public final String observedIdentity;
        /** Human-readable reason for the selection / fallback / failure. */
        public final String reason;

        Resolution(int port, String serviceId, boolean identityVerified, String observedIdentity, String reason) {
            this.port = port;
            this.serviceId = serviceId;
            this.identityVerified = identityVerified;
            this.observedIdentity = observedIdentity;
            this.reason = reason;
        }

        /** True when a live, identity-verified EVO backend was resolved. */
        public boolean isResolved() {
            return port > 0 && identityVerified;
        }
    }

    /**
     * Resolves a live EVO dataset backend from ServerManager's authoritative entries.
     *
     * @param configuredPort the configured EVO HTTP port (typically ServerSettings.port / 28080)
     * @param entries        the ServerManager server entries (source of truth for ownership/state)
     * @return a {@link Resolution} describing the selected backend (or the failure)
     */
    public static Resolution resolve(int configuredPort, List<ServerEntry> entries) {
        Log.log("[DatasetBackendResolver] Resolving EVO dataset backend. configuredPort=" + configuredPort
                + ", entries=" + (entries == null ? 0 : entries.size()));

        Set<Integer> probed = new HashSet<>();

        // 1. HTTP_PRIMARY — preferred when genuinely running.
        ServerEntry primary = find(entries, "HTTP_PRIMARY");
        if (primary != null && primary.isRunning()) {
            Resolution r = probeCandidate(primary.getPort(), "HTTP_PRIMARY", primary.getState().name());
            probed.add(primary.getPort());
            if (r.isResolved()) {
                return r;
            }
        }

        // 2. DEVELOP — allowed only when it actually exposes the Dataset API (same
        //    EvolutionServer class; verified by the probe below).
        ServerEntry develop = find(entries, "DEVELOP");
        if (develop != null && develop.isRunning()) {
            Resolution r = probeCandidate(develop.getPort(), "DEVELOP", develop.getState().name());
            probed.add(develop.getPort());
            if (r.isResolved()) {
                return r;
            }
        }

        // 3. Configured port — last resort, never blindly trusted: identity verified.
        if (!probed.contains(configuredPort)) {
            Resolution r = probeCandidate(configuredPort, "CONFIGURED", "UNKNOWN");
            if (r.isResolved()) {
                return r;
            }
        }

        Resolution failure = new Resolution(-1, null, false, null,
                "No EVO backend found: configured port " + configuredPort
                        + " and all running EVO servers failed identity verification. "
                        + "Start the EVO server (Server Manager) or free the configured EVO HTTP port.");
        Log.log("[DatasetBackendResolver] " + failure.reason);
        return failure;
    }

    private static ServerEntry find(List<ServerEntry> entries, String serviceId) {
        if (entries == null) {
            return null;
        }
        for (ServerEntry e : entries) {
            if (serviceId.equals(e.getServiceId())) {
                return e;
            }
        }
        return null;
    }

    private static Resolution probeCandidate(int port, String serviceId, String state) {
        ProbeResult probe = probe(port);
        String reason;
        if (probe.reachable && EVO_IDENTITY.equalsIgnoreCase(probe.identity)) {
            reason = "Selected " + serviceId + " port " + port + " (state=" + state
                    + "), identity verified (" + probe.identity + ").";
            Log.log("[DatasetBackendResolver] " + reason);
            return new Resolution(port, serviceId, true, probe.identity, reason);
        }
        if (!probe.reachable) {
            reason = "Skipped " + serviceId + " port " + port + " (state=" + state
                    + "): probe failed (" + probe.error + ").";
        } else {
            reason = "Skipped " + serviceId + " port " + port + " (state=" + state
                    + "): responder identity=" + (probe.identity == null ? "<none>" : probe.identity)
                    + " is not EVO.";
        }
        Log.log("[DatasetBackendResolver] " + reason);
        return new Resolution(-1, serviceId, false, probe.identity, reason);
    }

    private static ProbeResult probe(int port) {
        HttpURLConnection conn = null;
        try {
            URL url = new URI("http://127.0.0.1:" + port + PROBE_PATH).toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(PROBE_TIMEOUT_MS);
            conn.setReadTimeout(PROBE_TIMEOUT_MS);
            conn.setRequestProperty("x-evo-runtime", "SWT");
            conn.setRequestProperty("Connection", "close");
            int code = conn.getResponseCode();
            String identity = conn.getHeaderField("X-EVO-Application");
            return new ProbeResult(code >= 200 && code < 300, code, identity, null);
        } catch (Exception e) {
            return new ProbeResult(false, -1, null, e.getMessage());
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static final class ProbeResult {
        final boolean reachable;
        final int code;
        final String identity;
        final String error;

        ProbeResult(boolean reachable, int code, String identity, String error) {
            this.reachable = reachable;
            this.code = code;
            this.identity = identity;
            this.error = error;
        }
    }
}
