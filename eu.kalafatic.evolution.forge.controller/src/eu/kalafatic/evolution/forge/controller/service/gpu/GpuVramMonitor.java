package eu.kalafatic.evolution.forge.controller.service.gpu;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Continuous GPU memory-pressure monitor. Evaluates the current free VRAM against
 * configurable warning/critical thresholds and notifies registered listeners on pressure
 * transitions. It never mutates training state and never terminates processes — it only
 * observes and reports, so callers can preserve checkpoints and offer recovery.
 */
public final class GpuVramMonitor {

    public enum Level {
        OK,
        WARNING,
        CRITICAL,
        UNKNOWN // inspection failed / not measured
    }

    /** Receives memory-pressure notifications (WARNING / CRITICAL). */
    public interface Listener {
        void onMemoryPressure(Level level, GpuVramSnapshot snapshot, String message);
    }

    private final GpuVramInspector inspector;
    private final long warningThresholdBytes;  // free VRAM <= this -> WARNING
    private final long criticalThresholdBytes; // free VRAM <= this -> CRITICAL
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile Level lastLevel = Level.UNKNOWN;

    public GpuVramMonitor(GpuVramInspector inspector, long warningThresholdBytes, long criticalThresholdBytes) {
        this.inspector = inspector;
        this.warningThresholdBytes = warningThresholdBytes;
        this.criticalThresholdBytes = criticalThresholdBytes;
    }

    public void addListener(Listener listener) {
        if (listener != null) listeners.add(listener);
    }

    public Level getLastLevel() {
        return lastLevel;
    }

    /** Inspects the GPU and returns the current memory-pressure level, notifying on pressure. */
    public Level check() {
        GpuVramSnapshot snapshot = inspector.inspect();
        Level level;
        String message;
        if (snapshot == null || !snapshot.isMeasured()) {
            level = Level.UNKNOWN;
            message = "GPU VRAM not measured";
        } else if (snapshot.freeBytes <= criticalThresholdBytes) {
            level = Level.CRITICAL;
            message = "free VRAM " + snapshot.freeBytes + " bytes <= critical threshold " + criticalThresholdBytes;
        } else if (snapshot.freeBytes <= warningThresholdBytes) {
            level = Level.WARNING;
            message = "free VRAM " + snapshot.freeBytes + " bytes <= warning threshold " + warningThresholdBytes;
        } else {
            level = Level.OK;
            message = null;
        }

        lastLevel = level;
        if ((level == Level.WARNING || level == Level.CRITICAL) && message != null) {
            for (Listener listener : listeners) {
                try {
                    listener.onMemoryPressure(level, snapshot, message);
                } catch (Exception ignored) {
                    // a listener must never break monitoring
                }
            }
        }
        return level;
    }
}
