package eu.kalafatic.evolution.forge.trainer.api;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Random;

/**
 * Deterministic, bounded-memory shuffle for streaming training sources.
 *
 * <p>The canonical {@code .evodata} archives group conversation-tree branches by root
 * ({@code conversationId}) and prepare records in that order. Streaming the archive
 * directly into gradient-accumulation windows therefore feeds whole root groups into a
 * single optimizer step, producing highly correlated batches and repeating the identical
 * order every epoch. The list-based training paths already shuffle each epoch; this
 * utility gives streaming training the same property without materializing the dataset.</p>
 *
 * <p>Reservoir-style buffering: the iterator retains at most {@code bufferCapacity}
 * samples, repeatedly emits a uniformly selected buffered sample and refills the freed
 * slot from the underlying iterator until exhaustion, then drains the buffer in random
 * order. Every source sample is emitted exactly once.</p>
 *
 * <p>Determinism is a pure function of the source order, {@code baseSeed} and zero-based
 * {@code epoch} ({@code new Random(baseSeed + epoch + 1)}, matching the list path's
 * per-epoch shuffle). A mid-epoch resume that re-creates the iterator for the same epoch
 * and skips the persisted sample count therefore resumes the exact same sequence.</p>
 */
public final class StreamingShuffle {

    /** Default bounded buffer size (samples held in memory at once). */
    public static final int DEFAULT_BUFFER_CAPACITY = 256;

    private StreamingShuffle() {}

    /** Shuffled view of {@code source} for one epoch using the default buffer capacity. */
    public static Iterable<TrainingSample> forEpoch(Iterable<TrainingSample> source,
                                                    long baseSeed, int epoch) {
        return forEpoch(source, baseSeed, epoch, DEFAULT_BUFFER_CAPACITY);
    }

    /** Shuffled view of {@code source} for one epoch with an explicit bounded buffer. */
    public static Iterable<TrainingSample> forEpoch(Iterable<TrainingSample> source,
                                                    long baseSeed, int epoch, int bufferCapacity) {
        Objects.requireNonNull(source, "source");
        final int capacity = Math.max(1, bufferCapacity);
        final long seed = baseSeed + epoch + 1L;
        return () -> new ShuffledIterator(source.iterator(), new Random(seed), capacity);
    }

    /** Convenience overload returning the epoch iterator directly. */
    public static Iterator<TrainingSample> iterator(Iterable<TrainingSample> source,
                                                    long baseSeed, int epoch) {
        return forEpoch(source, baseSeed, epoch).iterator();
    }

    private static final class ShuffledIterator implements Iterator<TrainingSample> {
        private final Iterator<TrainingSample> source;
        private final Random random;
        private final int capacity;
        private final List<TrainingSample> buffer;

        ShuffledIterator(Iterator<TrainingSample> source, Random random, int capacity) {
            this.source = Objects.requireNonNull(source, "source iterator");
            this.random = random;
            this.capacity = capacity;
            this.buffer = new ArrayList<>(Math.min(capacity, 1024));
            fill();
        }

        private void fill() {
            while (buffer.size() < capacity && source.hasNext()) {
                buffer.add(source.next());
            }
        }

        @Override
        public boolean hasNext() {
            return !buffer.isEmpty() || source.hasNext();
        }

        @Override
        public TrainingSample next() {
            if (buffer.isEmpty()) {
                fill();
            }
            if (buffer.isEmpty()) {
                throw new NoSuchElementException();
            }
            int pick = random.nextInt(buffer.size());
            TrainingSample selected = buffer.get(pick);
            int last = buffer.size() - 1;
            if (pick != last) {
                buffer.set(pick, buffer.get(last));
            }
            buffer.remove(last);
            if (source.hasNext()) {
                buffer.add(source.next());
            }
            return selected;
        }
    }
}
