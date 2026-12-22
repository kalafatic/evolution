package eu.kalafatic.evolution.gpu.adapter;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ownership handle for a logical VRAM reservation issued by a
 * {@link GpuHardwareAdapter}. It is not a second CUDA allocator: native
 * allocations remain owned by the existing backend (ENR CUDA runtime /
 * Forge training session); this handle enforces the shared budget and makes
 * release semantics explicit and idempotent.
 */
public final class GpuMemoryAllocation implements AutoCloseable {

    private final String id;
    private final String deviceKey;
    private final long bytes;
    private final Runnable releaseAction;
    private final AtomicBoolean released = new AtomicBoolean();

    GpuMemoryAllocation(String id, String deviceKey, long bytes, Runnable releaseAction) {
        this.id = id;
        this.deviceKey = deviceKey;
        this.bytes = bytes;
        this.releaseAction = releaseAction;
    }

    public String id() { return id; }
    public String deviceKey() { return deviceKey; }
    public long bytes() { return bytes; }
    public boolean isReleased() { return released.get(); }

    public void release() {
        if (released.compareAndSet(false, true)) {
            releaseAction.run();
        }
    }

    @Override
    public void close() {
        release();
    }
}
