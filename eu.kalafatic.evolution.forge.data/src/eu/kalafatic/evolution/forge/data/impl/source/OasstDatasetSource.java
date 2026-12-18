package eu.kalafatic.evolution.forge.data.impl.source;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSource;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.api.source.ResolvedSource;
import eu.kalafatic.evolution.forge.data.impl.source.adapters.OASST1Adapter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.NoSuchElementException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Dataset source for reading OASST1 message tree files (.jsonl/.jsonl.gz/.parquet).
 *
 * <p>Uses the canonical {@link OASST1Adapter} streaming implementation through a bounded
 * producer queue (512 samples): corpus/file contents are never accumulated into an
 * in-memory sample list. Closing the source interrupts and drains the producer.</p>
 */
public class OasstDatasetSource implements DatasetSource {

    private static final Object DONE = new Object();
    private final DatasetSourceConfig config;
    private final File oasstFile;
    private final DatasetSourceStats stats = new DatasetSourceStats();
    private final BlockingQueue<Object> queue = new ArrayBlockingQueue<>(512);
    private final Object nextLock = new Object();
    private NormalizedSample nextBufferedSample = null;
    private volatile Throwable producerError = null;
    private volatile boolean closed = false;
    private volatile boolean initialized = false;
    private Thread producer;

    public OasstDatasetSource(File oasstFile) {
        this.oasstFile = oasstFile;
        this.config = new DatasetSourceConfig("OASST1", oasstFile != null ? oasstFile.getName() : "oasst1");
    }

    public OasstDatasetSource(DatasetSourceConfig config, File oasstFile) {
        this.config = config != null ? config : new DatasetSourceConfig("OASST1", "oasst1");
        this.oasstFile = oasstFile;
    }

    @Override public String getSourceName() { return "OASST1: " + (oasstFile != null ? oasstFile.getName() : "oasst1"); }
    @Override public DatasetSourceConfig getConfig() { return config; }
    @Override public DatasetSourceStats getStats() { return stats; }

    @Override
    public ResolvedSource preflight() {
        boolean exists = oasstFile != null && oasstFile.exists();
        long size = exists ? oasstFile.length() : 0L;
        return new ResolvedSource("OASST1", oasstFile != null ? oasstFile.getPath() : "oasst1",
                "train", "train", "default", "main",
                oasstFile != null ? oasstFile.getAbsolutePath() : "", "jsonl", size,
                exists, exists, exists ? null : "OASST1 dataset file does not exist");
    }

    @Override
    public void initialize() throws Exception {
        synchronized (nextLock) {
            if (initialized) return;
            initialized = true;
            if (oasstFile == null || !oasstFile.exists()) return;
            final File sourceFile = oasstFile;
            producer = new Thread(() -> {
                try {
                    OASST1Adapter adapter = new OASST1Adapter();
                    DatasetItem item = new DatasetItem(true, sourceFile.getAbsolutePath(), "OASST1");
                    DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
                    ctx.setCancellationSupplier(() -> closed || Thread.currentThread().isInterrupted());
                    adapter.stream(item, ctx, sample -> {
                        if (sample == null || closed) return;
                        try {
                            queue.put(sample);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    });
                } catch (Throwable t) {
                    if (!closed) producerError = t;
                } finally {
                    try { queue.put(DONE); } catch (InterruptedException ignored) {}
                }
            }, "oasst-stream-source");
            producer.setDaemon(true);
            producer.start();
        }
    }

    @Override
    public boolean hasNext() {
        synchronized (nextLock) {
            if (nextBufferedSample != null) return true;
            if (closed) return false;
            if (!initialized) {
                try { initialize(); } catch (Exception e) { producerError = e; return false; }
                if (producer == null) return false;
            }
            while (true) {
                try {
                    Object o = queue.take();
                    if (o == DONE) {
                        if (producerError != null) {
                            Throwable err = producerError;
                            producerError = null;
                            if (err instanceof RuntimeException re) throw re;
                            throw new RuntimeException("OASST1 streaming failed: " + err.getMessage(), err);
                        }
                        return false;
                    }
                    if (o instanceof NormalizedSample s) {
                        nextBufferedSample = s;
                        return true;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
    }

    @Override
    public NormalizedSample next() {
        synchronized (nextLock) {
            if (!hasNext()) throw new NoSuchElementException();
            NormalizedSample sample = nextBufferedSample;
            nextBufferedSample = null;
            byte[] bytes = sample.toFullText().getBytes(StandardCharsets.UTF_8);
            long sampleBytes = bytes.length;
            long sampleTokens = sample.getTokenCount() > 0 ? sample.getTokenCount() : (sampleBytes / 4);
            stats.incrementSamplesRead();
            stats.addBytesRead(sampleBytes);
            stats.addAcceptedBytes(sampleBytes);
            stats.addEstimatedTokens(sampleTokens);
            return sample;
        }
    }

    @Override
    public void close() {
        closed = true;
        if (producer != null) producer.interrupt();
        queue.clear();
        synchronized (nextLock) {
            nextBufferedSample = null;
        }
    }
}
