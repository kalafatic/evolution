package eu.kalafatic.evolution.forge.data.api.source;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;

import java.util.function.Consumer;

/**
 * Optional streaming capability for {@link DatasetSourceAdapter}s. Adapters that can emit
 * samples incrementally implement this interface so preparation never needs to retain a
 * whole source in JVM heap. Existing adapters remain compatible: the preparation service
 * falls back to {@link DatasetSourceAdapter#convert} for adapters that do not stream.
 */
public interface StreamingDatasetSourceAdapter extends DatasetSourceAdapter {

    /**
     * Emits each production sample to {@code sink} in deterministic order. Implementations
     * must respect {@link DatasetPreparationContext#isCancelled()} and must not retain the
     * complete converted dataset in memory.
     */
    void stream(DatasetItem item, DatasetPreparationContext context, Consumer<NormalizedSample> sink) throws Exception;
}
