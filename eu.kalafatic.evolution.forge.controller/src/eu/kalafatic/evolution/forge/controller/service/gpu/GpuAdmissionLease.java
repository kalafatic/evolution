package eu.kalafatic.evolution.forge.controller.service.gpu;

/**
 * In-process mutual-exclusion token guarding GPU admission, so multiple Forge training jobs
 * cannot independently pass admission against the same free VRAM. Acquire before admission +
 * allocation, release after training concludes (or on failure). This is a cooperative JVM
 * lock, not a global OS lock: it serialises Forge jobs within the process while still
 * allowing external (Ollama/ENR) allocations to be observed by re-inspection.
 */
public final class GpuAdmissionLease {

    private final Object monitor = new Object();
    private boolean held;
    private String holder;

    /** Attempts to acquire the lease for {@code owner}. Returns false when already held. */
    public boolean tryAcquire(String owner) {
        synchronized (monitor) {
            if (held) {
                return false;
            }
            held = true;
            holder = owner == null ? "unknown" : owner;
            return true;
        }
    }

    public void release() {
        synchronized (monitor) {
            held = false;
            holder = null;
        }
    }

    public boolean isHeld() {
        synchronized (monitor) {
            return held;
        }
    }

    public String getHolder() {
        synchronized (monitor) {
            return holder;
        }
    }
}
