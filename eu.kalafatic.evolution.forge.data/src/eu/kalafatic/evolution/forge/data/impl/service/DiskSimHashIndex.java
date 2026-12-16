package eu.kalafatic.evolution.forge.data.impl.service;

import java.io.Closeable;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Disk-backed LSH candidate index for SimHash near-duplicate detection.
 *
 * <p>Four 16-bit bands (65,536 buckets each) are held in a fixed 2 MiB head table
 * ({@code long[4][65536]}); the actual 64-bit SimHash records are appended to a temporary
 * file (16 bytes per record: long hash + long next pointer, 4 records per document). Heap is
 * bounded independently of dataset size.</p>
 *
 * <p>Recall guarantee: for {@code maxHamming <= 3}, at least one of the four 16-bit bands must
 * be identical (otherwise every band differs in at least one bit, giving Hamming distance
 * {@code >= 4}). For {@code maxHamming <= 7}, at least one band differs in at most one bit
 * (otherwise every band differs in at least two bits, giving Hamming distance {@code >= 8});
 * the index probes the exact bucket key and all 16 one-bit neighbour keys per band. For
 * {@code maxHamming > 7} this one-bit probing does not guarantee recall. No bucket scan
 * truncation limit is applied.</p>
 */
public final class DiskSimHashIndex implements Closeable {

    private static final int BANDS = 4;
    private static final int BUCKETS = 1 << 16;
    private static final int RECORD_BYTES = 16; // long hash + long next

    private final long[][] heads = new long[BANDS][BUCKETS];
    private final RandomAccessFile records;
    private final Path file;
    private final int maxHamming;
    private long recordCount;
    private long candidateChecks;

    public DiskSimHashIndex(Path dir, String name, int maxHamming) throws Exception {
        this.file = dir.resolve(name);
        this.records = new RandomAccessFile(file.toFile(), "rw");
        this.maxHamming = Math.max(0, maxHamming);
        for (int b = 0; b < BANDS; b++) java.util.Arrays.fill(heads[b], -1L);
    }

    private static int bandKey(long hash, int band) {
        return (int) ((hash >>> (band * 16)) & 0xFFFFL);
    }

    /** True when any indexed SimHash is within the configured Hamming distance. */
    public boolean mightContainNear(long hash) throws Exception {
        byte[] buf = new byte[RECORD_BYTES];
        // Recall guarantee up to Hamming distance 7 via one-bit neighbour probing.
        boolean probeNeighbours = maxHamming > 3;
        for (int band = 0; band < BANDS; band++) {
            int key = bandKey(hash, band);
            if (scanBucket(band, key, hash, buf)) return true;
            if (probeNeighbours) {
                for (int bit = 0; bit < 16; bit++) {
                    if (scanBucket(band, key ^ (1 << bit), hash, buf)) return true;
                }
            }
        }
        return false;
    }

    private boolean scanBucket(int band, int key, long hash, byte[] buf) throws Exception {
        long idx = heads[band][key];
        while (idx >= 0) {
            records.seek(idx * RECORD_BYTES);
            records.readFully(buf);
            candidateChecks++;
            long other = readLong(buf, 0);
            long next = readLong(buf, 8);
            if (Long.bitCount(hash ^ other) <= maxHamming) {
                return true;
            }
            idx = next;
        }
        return false;
    }

    public void add(long hash) throws Exception {
        byte[] buf = new byte[RECORD_BYTES];
        for (int band = 0; band < BANDS; band++) {
            int key = bandKey(hash, band);
            long next = heads[band][key];
            writeLong(buf, 0, hash);
            writeLong(buf, 8, next);
            long pos = recordCount * RECORD_BYTES;
            records.seek(pos);
            records.write(buf);
            heads[band][key] = recordCount;
            recordCount++;
        }
    }

    /** Number of candidate full-Hamming comparisons performed so far. */
    public long candidateChecks() {
        return candidateChecks;
    }

    /** Number of stored per-band records (4 records per indexed document). */
    public long recordCount() {
        return recordCount;
    }

    /** Highest Hamming distance for which this 4x16-bit + 1-bit neighbour probe design guarantees recall. */
    public static int guaranteedMaxHamming() {
        return 7;
    }

    private static long readLong(byte[] b, int off) {
        long v = 0L;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[off + i] & 0xFFL);
        return v;
    }

    private static void writeLong(byte[] b, int off, long v) {
        for (int i = 7; i >= 0; i--) {
            b[off + i] = (byte) (v & 0xFF);
            v >>>= 8;
        }
    }

    @Override
    public void close() {
        try { records.close(); } catch (Exception ignored) {}
        try { Files.deleteIfExists(file); } catch (Exception ignored) {}
    }
}
