package eu.kalafatic.evolution.gpu.adapter;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Registry of hardware adapter factories. Future NVIDIA/AMD/Intel backends
 * register a factory here; Forge training always requests an adapter through
 * this registry and never selects vendor code directly.
 */
public final class GpuAdapterRegistry {

    private static final GpuAdapterRegistry DEFAULT = createDefault();

    private final List<GpuAdapterFactory> factories = new CopyOnWriteArrayList<>();

    public GpuAdapterRegistry() {
    }

    public static GpuAdapterRegistry createDefault() {
        GpuAdapterRegistry registry = new GpuAdapterRegistry();
        registry.register(new NvidiaGpuAdapterFactory());
        return registry;
    }

    public static GpuAdapterRegistry getDefault() {
        return DEFAULT;
    }

    public void register(GpuAdapterFactory factory) {
        if (factory == null) {
            throw new IllegalArgumentException("factory is required");
        }
        factories.add(factory);
    }

    public List<GpuAdapterFactory> factories() {
        return List.copyOf(factories);
    }

    public AdapterSelection select() {
        List<String> considered = new ArrayList<>();
        for (GpuAdapterFactory factory : factories) {
            try {
                Optional<GpuHardwareAdapter> created = factory.tryCreate();
                if (created.isPresent()) {
                    considered.add(factory.id() + ": selected");
                    return new AdapterSelection(created.get(), null, considered);
                }
                considered.add(factory.id() + ": " + factory.lastFailureReason());
            } catch (Throwable t) {
                considered.add(factory.id() + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
        String reason = considered.isEmpty()
                ? "No GPU hardware adapter factories registered"
                : "No supported GPU hardware adapter detected: " + String.join("; ", considered);
        return new AdapterSelection(null, reason, considered);
    }

    public Optional<GpuHardwareAdapter> openBest() {
        return Optional.ofNullable(select().adapter());
    }

    public record AdapterSelection(GpuHardwareAdapter adapter, String reason,
                                   List<String> considered) {
        public AdapterSelection {
            considered = considered == null ? List.of() : List.copyOf(considered);
        }

        public boolean available() {
            return adapter != null;
        }
    }
}
