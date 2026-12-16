package eu.kalafatic.evolution.forge.data.impl.service;

import java.io.File;
import java.io.IOException;

/**
 * Proactive disk-space guard used before writing canonical artifacts. It provides an
 * explicit failure instead of relying on a partially written archive when storage is
 * exhausted or unwritable.
 */
public final class DatasetDiskGuard {

    private DatasetDiskGuard() {}

    public static long usableSpace(File directory) {
        if (directory == null) return -1L;
        File probe = directory;
        while (probe != null && !probe.exists()) {
            probe = probe.getParentFile();
        }
        if (probe == null) return -1L;
        return probe.getUsableSpace();
    }

    public static void requireUsableSpace(File directory, long requiredBytes) throws IOException {
        if (directory == null) return;
        if (requiredBytes <= 0) return;
        long usable = usableSpace(directory);
        if (usable < 0) {
            throw new IOException("Cannot determine usable disk space for output directory: " + directory);
        }
        if (usable < requiredBytes) {
            throw new IOException("Insufficient disk space for artifact write in " + directory
                    + ": required=" + requiredBytes + " bytes, usable=" + usable + " bytes");
        }
    }
}
