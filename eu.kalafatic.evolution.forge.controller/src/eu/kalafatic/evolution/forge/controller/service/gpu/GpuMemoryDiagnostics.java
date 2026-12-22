package eu.kalafatic.evolution.forge.controller.service.gpu;

import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Observable GPU occupancy / lifecycle diagnostics. Formats the live VRAM snapshot
 * (device totals, source, timestamp and per-process occupancy), the admission memory
 * breakdown and optional ENR shared-runtime allocation counters without importing GPU
 * implementation classes (reflection keeps this module usable in CPU-only/headless
 * environments and avoids initializing a CUDA context merely to format diagnostics).
 */
public final class GpuMemoryDiagnostics {

    private GpuMemoryDiagnostics() {
    }

    /** Structured snapshot including per-process occupancy when the inspector exposed it. */
    public static JSONObject snapshotJson(GpuVramSnapshot s) {
        JSONObject json = new JSONObject();
        if (s == null) {
            json.put("status", "UNKNOWN");
            return json;
        }
        json.put("status", s.status == null ? "UNKNOWN" : s.status.name());
        json.put("device", s.deviceName);
        json.put("totalBytes", s.totalBytes);
        json.put("usedBytes", s.usedBytes);
        json.put("freeBytes", s.freeBytes);
        json.put("gpuUtilizationPct", s.gpuUtilizationPct);
        json.put("memoryUtilizationPct", s.memoryUtilizationPct);
        json.put("driverVersion", s.driverVersion);
        json.put("source", s.diagnosticSource);
        json.put("diagnosticMessage", s.diagnosticMessage);
        json.put("timestampMs", s.timestampMs);
        JSONArray processes = new JSONArray();
        List<GpuProcessInfo> list = s.processes;
        if (list != null) {
            for (GpuProcessInfo p : list) {
                if (p == null) {
                    continue;
                }
                JSONObject pj = new JSONObject();
                pj.put("pid", p.pid);
                pj.put("name", p.name);
                pj.put("usedMemoryBytes", p.usedMemoryBytes);
                pj.put("usedMemoryMiB", p.usedMemoryBytes >= 0 ? p.usedMemoryBytes / (1024L * 1024L) : -1L);
                pj.put("looksLikeOllama", p.looksLikeOllama);
                pj.put("looksLikeEnr", p.looksLikeEnr);
                processes.put(pj);
            }
        }
        json.put("processes", processes);
        return json;
    }

    /** Human-readable occupancy summary used in admission/lifecycle log lines. */
    public static String occupancySummary(GpuVramSnapshot s) {
        if (s == null) {
            return "gpu=unavailable";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("status=").append(s.status)
                .append(" device=\"").append(s.deviceName).append("\"")
                .append(" totalMiB=").append(mib(s.totalBytes))
                .append(" usedMiB=").append(mib(s.usedBytes))
                .append(" freeMiB=").append(mib(s.freeBytes))
                .append(" source=").append(s.diagnosticSource)
                .append(" ts=").append(s.timestampMs);
        if (!s.diagnosticMessage.isEmpty()) {
            sb.append(" note=\"").append(s.diagnosticMessage).append("\"");
        }
        if (s.processes != null && !s.processes.isEmpty()) {
            sb.append(" processes=[");
            boolean first = true;
            for (GpuProcessInfo p : s.processes) {
                if (p == null) continue;
                if (!first) sb.append(", ");
                first = false;
                sb.append(p.pid).append(':').append(p.name)
                        .append(':').append(mib(p.usedMemoryBytes)).append("MiB");
                if (p.looksLikeOllama) sb.append("{ollama}");
                if (p.looksLikeEnr) sb.append("{enr}");
            }
            sb.append(']');
        } else {
            sb.append(" processes=[]");
        }
        return sb.toString();
    }

    /** Structured admission result including estimate breakdown and reserves. */
    public static JSONObject admissionJson(GpuAdmissionResult a) {
        JSONObject json = new JSONObject();
        if (a == null) {
            json.put("state", "UNKNOWN");
            return json;
        }
        json.put("state", a.state.name());
        json.put("classification", TrainingFailureClassifier.forAdmissionResult(a).name());
        json.put("message", a.message);
        json.put("snapshot", snapshotJson(a.snapshot));
        json.put("safetyMarginBytes", a.safetyMarginBytes);
        json.put("safetyReserveBytes", a.safetyReserveBytes);
        json.put("enrReserveBytes", a.enrReserveBytes);
        json.put("admissibleBytes", a.admissibleBytes);
        json.put("deficitBytes", a.deficitBytes);
        json.put("surplusBytes", a.surplusBytes);
        if (a.estimate != null) {
            JSONObject est = new JSONObject();
            est.put("requiredBytes", a.estimate.requiredBytes);
            est.put("confidence", a.estimate.confidence);
            est.put("complete", a.estimate.complete);
            est.put("note", a.estimate.note);
            JSONObject comps = new JSONObject();
            for (java.util.Map.Entry<String, Long> e : a.estimate.components.entrySet()) {
                comps.put(e.getKey(), e.getValue());
            }
            est.put("components", comps);
            json.put("estimate", est);
        }
        return json;
    }

    /** Human-readable admission summary including estimate breakdown and occupancy. */
    public static String admissionSummary(GpuAdmissionResult a) {
        if (a == null) {
            return "admission=null";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("state=").append(a.state)
                .append(" classification=").append(TrainingFailureClassifier.forAdmissionResult(a))
                .append(" freeBytes=").append(a.snapshot != null ? a.snapshot.freeBytes : -1)
                .append(" admissibleBytes=").append(a.admissibleBytes)
                .append(" requiredBytes=").append(a.estimate != null ? a.estimate.requiredBytes : -1)
                .append(" safetyMarginBytes=").append(a.safetyMarginBytes)
                .append(" safetyReserveBytes=").append(a.safetyReserveBytes)
                .append(" enrReserveBytes=").append(a.enrReserveBytes)
                .append(" deficitBytes=").append(a.deficitBytes);
        if (a.estimate != null) {
            sb.append(" estimate={").append(a.estimate.breakdownString()).append('}');
        }
        if (a.snapshot != null) {
            sb.append(" gpu={").append(occupancySummary(a.snapshot)).append('}');
        }
        return sb.toString();
    }

    /**
     * Optional shared ENR runtime allocation/lifecycle counters. Returns explicit
     * {@code available=false} when the GPU bridge is absent/unavailable; never fabricates
     * allocation numbers and never creates a GPU context unless the bridge already can.
     */
    public static JSONObject enrRuntimeJson() {
        JSONObject json = new JSONObject();
        try {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            Class<?> cls = Class.forName("eu.kalafatic.evolution.gpu.adapter.EnrCudaRuntimeBridge",
                    false, loader != null ? loader : GpuMemoryDiagnostics.class.getClassLoader());
            // Read the already-created singleton without calling tryGet(): diagnostics must
            // never initialize a CUDA context or consume VRAM merely to report state.
            java.lang.reflect.Field instanceField = cls.getDeclaredField("instance");
            instanceField.setAccessible(true);
            Object bridge = instanceField.get(null);
            if (bridge == null) {
                json.put("available", false);
                json.put("reason", "ENR runtime bridge not initialized (no side-effect probe)");
                return json;
            }
            boolean available = Boolean.TRUE.equals(cls.getMethod("available").invoke(bridge));
            json.put("available", available);
            if (!available) {
                json.put("reason", String.valueOf(cls.getMethod("unavailableReason").invoke(bridge)));
                return json;
            }
            json.put("allocatedBytes", ((Number) cls.getMethod("allocatedBytes").invoke(bridge)).longValue());
            json.put("peakAllocatedBytes", ((Number) cls.getMethod("peakAllocatedBytes").invoke(bridge)).longValue());
            json.put("activeAllocationCount", ((Number) cls.getMethod("activeAllocationCount").invoke(bridge)).longValue());
            json.put("allocationFailureCount", ((Number) cls.getMethod("allocationFailureCount").invoke(bridge)).longValue());
            json.put("cleanupFailureCount", ((Number) cls.getMethod("cleanupFailureCount").invoke(bridge)).longValue());
            json.put("freeMemoryBytes", ((Number) cls.getMethod("freeMemoryBytes").invoke(bridge)).longValue());
        } catch (Throwable t) {
            json.put("available", false);
            json.put("reason", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return json;
    }

    /** Human-readable lifecycle summary (lease, ENR allocation stats, live occupancy). */
    public static String lifecycleSummary(String phase, String event, GpuVramSnapshot snapshot,
                                          GpuAdmissionLease lease) {
        StringBuilder sb = new StringBuilder();
        sb.append("phase=").append(phase)
                .append(" event=").append(event)
                .append(" leaseHeld=").append(lease != null && lease.isHeld())
                .append(" leaseHolder=").append(lease != null ? lease.getHolder() : null)
                .append(" enr=").append(enrRuntimeJson().toString())
                .append(" gpu={").append(occupancySummary(snapshot)).append('}');
        return sb.toString();
    }

    private static long mib(long bytes) {
        return bytes < 0 ? -1L : bytes / (1024L * 1024L);
    }
}
