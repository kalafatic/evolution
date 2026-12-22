package eu.kalafatic.evolution.gpu.adapter;

/**
 * One executable GPU operation submitted through a {@link GpuHardwareAdapter}.
 *
 * <p>The operation carries the training intent (kind, id) and the concrete
 * backend work as a callable. The adapter owns device selection, synchronization,
 * timing and failure propagation; Forge training code does not need vendor
 * conditionals.</p>
 */
public final class GpuOperation {

    @FunctionalInterface
    public interface Action {
        Object run() throws Exception;
    }

    private final String id;
    private final GpuOperationKind kind;
    private final Action action;

    public GpuOperation(String id, GpuOperationKind kind, Action action) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("operation id is required");
        }
        if (kind == null) {
            throw new IllegalArgumentException("operation kind is required");
        }
        if (action == null) {
            throw new IllegalArgumentException("operation action is required");
        }
        this.id = id;
        this.kind = kind;
        this.action = action;
    }

    public String id() {
        return id;
    }

    public GpuOperationKind kind() {
        return kind;
    }

    Object execute() throws Exception {
        return action.run();
    }
}
