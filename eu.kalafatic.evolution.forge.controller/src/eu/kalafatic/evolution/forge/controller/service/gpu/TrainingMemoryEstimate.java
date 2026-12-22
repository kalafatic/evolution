package eu.kalafatic.evolution.forge.controller.service.gpu;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Conservative VRAM requirement estimate for a training configuration. {@code complete=false}
 * means the estimate could not be produced and must be surfaced as
 * {@code MEMORY_ESTIMATION_FAILED} — it must never be silently treated as sufficient.
 */
public final class TrainingMemoryEstimate {
    public final long requiredBytes;
    public final Map<String, Long> components; // named breakdown (weights, gradients, optimizer, activations, workspace)
    public final double confidence;            // 0..1 estimation quality
    public final boolean complete;
    public final String note;

    public TrainingMemoryEstimate(long requiredBytes, Map<String, Long> components,
                                  double confidence, boolean complete, String note) {
        this.requiredBytes = requiredBytes;
        this.components = components == null
                ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(components));
        this.confidence = confidence;
        this.complete = complete;
        this.note = note == null ? "" : note;
    }

    public static TrainingMemoryEstimate failed(String reason) {
        return new TrainingMemoryEstimate(0L, Collections.emptyMap(), 0.0, false, reason);
    }

    /** Stable component breakdown for logs/reports (weights, gradients, optimizer, ...). */
    public String breakdownString() {
        if (components.isEmpty()) {
            return "unavailable";
        }
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (java.util.Map.Entry<String, Long> e : components.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        sb.append(", total=").append(requiredBytes);
        return sb.toString();
    }
}
