package eu.kalafatic.evolution.gpu.adapter;

import ai.enr.compute.cuda.CudaBackend;
import ai.enr.compute.cuda.GpuCapabilities;
import ai.enr.compute.cuda.GpuDetector;

import java.lang.foreign.Arena;
import java.util.logging.Logger;

/**
 * Bridge to the reusable ENR CUDA runtime infrastructure.
 *
 * <p>The ENR CUDA backend owns the process-wide shared CUDA context and the
 * allocation lifecycle/accounting implementation. Forge training uses this
 * bridge for detection, shared context binding and allocation/free delegation
 * rather than creating a second CUDA context or memory manager. If the ENR
 * runtime cannot initialize (e.g. optional deployment without ENR jars), the
 * bridge remains explicitly unavailable and the Forge runtime reports that
 * fact instead of pretending ENR integration succeeded.</p>
 */
public final class EnrCudaRuntimeBridge {

    private static final Logger LOG = Logger.getLogger(EnrCudaRuntimeBridge.class.getName());
    private static volatile EnrCudaRuntimeBridge instance;
    private static volatile boolean initialized;

    private final CudaBackend backend;
    private final long sharedContextHandle;
    private final String unavailableReason;

    private EnrCudaRuntimeBridge(CudaBackend backend, long sharedContextHandle, String reason) {
        this.backend = backend;
        this.sharedContextHandle = sharedContextHandle;
        this.unavailableReason = reason;
    }

    public static EnrCudaRuntimeBridge tryGet() {
        if (initialized) {
            return instance;
        }
        synchronized (EnrCudaRuntimeBridge.class) {
            if (initialized) {
                return instance;
            }
            initialized = true;
            try {
                CudaBackend backend = new CudaBackend();
                GpuCapabilities caps = backend.capabilities();
                if (!caps.available()) {
                    instance = new EnrCudaRuntimeBridge(null, 0L,
                            "ENR CUDA hardware unavailable: " + caps.hardwareReason());
                    return instance;
                }
                backend.ensureFusedReady();
                long context;
                try (Arena arena = Arena.ofConfined()) {
                    context = ai.enr.compute.cuda.CudaDriver.cuCtxGetCurrent(arena);
                }
                if (context == 0L) {
                    instance = new EnrCudaRuntimeBridge(null, 0L,
                            "ENR CUDA shared context was not created");
                } else {
                    instance = new EnrCudaRuntimeBridge(backend, context, null);
                }
            } catch (Throwable t) {
                String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
                LOG.warning("ENR CUDA runtime bridge unavailable: " + msg);
                instance = new EnrCudaRuntimeBridge(null, 0L, msg);
            }
            return instance;
        }
    }

    public boolean available() {
        return backend != null && sharedContextHandle != 0L;
    }

    public long sharedContextHandle() {
        return sharedContextHandle;
    }

    public String unavailableReason() {
        return unavailableReason == null ? "" : unavailableReason;
    }

    public long allocate(long bytes) {
        if (!available()) {
            throw new IllegalStateException("ENR CUDA runtime bridge unavailable: "
                    + unavailableReason());
        }
        return backend.allocateDevice(bytes);
    }

    public void free(long devicePtr, long bytes) {
        if (!available()) {
            throw new IllegalStateException("ENR CUDA runtime bridge unavailable: "
                    + unavailableReason());
        }
        backend.freeDevicePtr(devicePtr, bytes);
    }

    public long allocatedBytes() {
        return available() ? backend.allocatedVramBytes() : 0L;
    }

    public long peakAllocatedBytes() {
        return available() ? backend.peakAllocatedVramBytes() : 0L;
    }

    public long activeAllocationCount() {
        return available() ? backend.activeAllocationCount() : 0L;
    }

    public long allocationFailureCount() {
        return available() ? backend.allocationFailureCount() : 0L;
    }

    public long cleanupFailureCount() {
        return available() ? backend.cleanupFailureCount() : 0L;
    }

    public long freeMemoryBytes() {
        if (!available()) {
            return 0L;
        }
        return backend.deviceInfo().freeMemoryBytes();
    }

    public CudaBackend backend() {
        return backend;
    }

    public GpuCapabilities capabilities() {
        return available() ? backend.capabilities() : GpuDetector.detect();
    }
}
