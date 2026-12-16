package eu.kalafatic.evolution.forge.data.impl.service;

import java.io.Closeable;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

/**
 * Disk-backed exact-key set with constant heap usage (an open-addressing 128-bit
 * fingerprint table stored in a temporary file). Used by the streaming preparation
 * pipeline for exact and normalized-text deduplication so that very large datasets never
 * require retaining hash keys in the JVM heap.
 */
final class DiskHashSet implements Closeable {

    private static final int SLOT_BYTES = 16;
    private static final double MAX_LOAD = 0.6;

    private final Path dir;
    private Path file;
    private RandomAccessFile raf;
    private int capacity;
    private long size;

    DiskHashSet(Path dir, String name) throws Exception {
        this.dir = dir;
        this.file = dir.resolve(name);
        this.capacity = 1 << 16; // 1 MiB initial table
        this.raf = new RandomAccessFile(file.toFile(), "rw");
        this.raf.setLength(capacity * (long) SLOT_BYTES);
    }

    private static long[] fingerprint(String key) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest((key == null ? "" : key).getBytes(StandardCharsets.UTF_8));
        long a = 0L, b = 0L;
        for (int i = 0; i < 8; i++) a = (a << 8) | (d[i] & 0xFFL);
        for (int i = 8; i < 16; i++) b = (b << 8) | (d[i] & 0xFFL);
        if (a == 0L && b == 0L) a = 1L; // never equal to an empty slot marker (0,0)
        return new long[]{a, b};
    }

    private static int slotFor(long a, long b, int cap) {
        long h = a ^ (b * 0x9E3779B97F4A7C15L);
        h ^= (h >>> 33);
        h *= 0xFF51AFD7ED558CCDL;
        h ^= (h >>> 33);
        return (int) (h & (cap - 1));
    }

    boolean contains(String key) throws Exception {
        long[] fp = fingerprint(key);
        int mask = capacity - 1;
        int idx = slotFor(fp[0], fp[1], capacity);
        byte[] buf = new byte[SLOT_BYTES];
        for (int probes = 0; probes < capacity; probes++) {
            long pos = (long) idx * SLOT_BYTES;
            raf.seek(pos);
            raf.readFully(buf);
            long a = readLong(buf, 0), b = readLong(buf, 8);
            if (a == 0L && b == 0L) return false;
            if (a == fp[0] && b == fp[1]) return true;
            idx = (idx + 1) & mask;
        }
        return false;
    }

    /** Adds the key; returns true if it was newly inserted (single probing pass). */
    boolean add(String key) throws Exception {
        long[] fp = fingerprint(key);
        if ((size + 1) * 1.0 / capacity > MAX_LOAD) {
            grow();
        }
        int mask = capacity - 1;
        int idx = slotFor(fp[0], fp[1], capacity);
        byte[] buf = new byte[SLOT_BYTES];
        for (int probes = 0; probes < capacity; probes++) {
            long pos = (long) idx * SLOT_BYTES;
            raf.seek(pos);
            raf.readFully(buf);
            long a = readLong(buf, 0), b = readLong(buf, 8);
            if (a == 0L && b == 0L) {
                writeLong(buf, 0, fp[0]);
                writeLong(buf, 8, fp[1]);
                raf.seek(pos);
                raf.write(buf);
                size++;
                return true;
            }
            if (a == fp[0] && b == fp[1]) return false;
            idx = (idx + 1) & mask;
        }
        return false;
    }

    private boolean containsWithFingerprint(long[] fp) throws Exception {
        int mask = capacity - 1;
        int idx = slotFor(fp[0], fp[1], capacity);
        byte[] buf = new byte[SLOT_BYTES];
        for (int probes = 0; probes < capacity; probes++) {
            long pos = (long) idx * SLOT_BYTES;
            raf.seek(pos);
            raf.readFully(buf);
            long a = readLong(buf, 0), b = readLong(buf, 8);
            if (a == 0L && b == 0L) return false;
            if (a == fp[0] && b == fp[1]) return true;
            idx = (idx + 1) & mask;
        }
        return false;
    }

    private static void insert(long fa, long fb, RandomAccessFile target, int cap) throws Exception {
        int mask = cap - 1;
        int idx = slotFor(fa, fb, cap);
        byte[] buf = new byte[SLOT_BYTES];
        while (true) {
            long pos = (long) idx * SLOT_BYTES;
            target.seek(pos);
            target.readFully(buf);
            long a = readLong(buf, 0), b = readLong(buf, 8);
            if (a == 0L && b == 0L) {
                writeLong(buf, 0, fa);
                writeLong(buf, 8, fb);
                target.seek(pos);
                target.write(buf);
                return;
            }
            idx = (idx + 1) & mask;
        }
    }

    private void grow() throws Exception {
        int newCap = capacity * 2;
        Path newFile = dir.resolve(file.getFileName().toString() + ".grow");
        Files.deleteIfExists(newFile);
        try (RandomAccessFile nraf = new RandomAccessFile(newFile.toFile(), "rw")) {
            nraf.setLength(newCap * (long) SLOT_BYTES);
            byte[] buf = new byte[SLOT_BYTES];
            for (int i = 0; i < capacity; i++) {
                raf.seek((long) i * SLOT_BYTES);
                raf.readFully(buf);
                long a = readLong(buf, 0), b = readLong(buf, 8);
                if (a != 0L || b != 0L) {
                    insert(a, b, nraf, newCap);
                }
            }
            raf.close();
            Files.deleteIfExists(file);
            Files.move(newFile, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            raf = new RandomAccessFile(file.toFile(), "rw");
            capacity = newCap;
        }
    }

    long size() {
        return size;
    }

    /** Clears all entries and recreates the fixed-size table (bounded memory). */
    void reset() throws Exception {
        if (raf != null) {
            try { raf.close(); } catch (Exception ignored) {}
        }
        Files.deleteIfExists(file);
        this.capacity = 1 << 16;
        this.raf = new RandomAccessFile(file.toFile(), "rw");
        this.raf.setLength(capacity * (long) SLOT_BYTES);
        this.size = 0;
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
        try { if (raf != null) raf.close(); } catch (Exception ignored) {}
        try { Files.deleteIfExists(file); } catch (Exception ignored) {}
    }
}
