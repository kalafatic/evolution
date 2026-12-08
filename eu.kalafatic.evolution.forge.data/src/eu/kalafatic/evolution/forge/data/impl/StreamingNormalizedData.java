package eu.kalafatic.evolution.forge.data.impl;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Streaming raw-record reader for the canonical {@code .evodata} archive. Unlike
 * {@link StreamingTrainingData} (which tokenizes into {@link eu.kalafatic.evolution.forge.data.api.TrainingSample}),
 * this yields {@link NormalizedSample} records one at a time, untokenized, with bounded
 * memory — no complete normalized-sample list is ever materialized in JVM heap.
 *
 * <p>It provides the building blocks the bounded-memory AUTO path needs:
 * <ul>
 *   <li>{@link #iterator()} — stream every record across the declared entries in order;</li>
 *   <li>{@link #countRecords()} — count documents without retaining them;</li>
 *   <li>{@link #sampleBounded(int)} — extract a bounded, uniformly-strided subset with
 *       representative coverage across all declared entries (deterministic, mirrors
 *       {@link DatasetBuilder}'s striding).</li>
 * </ul>
 * Each call re-opens the archive, so the source can be iterated multiple times.
 */
public final class StreamingNormalizedData implements Iterable<NormalizedSample> {

    private final File archiveFile;
    private final String[] entryNames;

    public StreamingNormalizedData(File archiveFile, String... entryNames) {
        this.archiveFile = archiveFile;
        this.entryNames = entryNames == null || entryNames.length == 0
                ? new String[] { "data.jsonl" }
                : entryNames;
    }

    @Override
    public Iterator<NormalizedSample> iterator() {
        return new RecordIterator();
    }

    /** Counts records across all declared entries without materializing them. */
    public long countRecords() {
        long count = 0;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(archiveFile), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (matches(entry.getName())) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (!line.trim().isEmpty()) count++;
                    }
                }
                zis.closeEntry();
            }
        } catch (Exception ignored) {
            // unreadable archive counts as zero records
        }
        return count;
    }

    /**
     * Extracts a bounded subset of up to {@code maxRecords} records with uniform striding
     * across all declared entries (mirroring {@link DatasetBuilder}'s representative-sampling
     * stride). When the total record count is no more than {@code maxRecords}, all records
     * are returned. Malformed lines are skipped without stalling selection.
     */
    public List<NormalizedSample> sampleBounded(int maxRecords) {
        List<NormalizedSample> result = new ArrayList<>();
        if (maxRecords <= 0) {
            return result;
        }
        long total = countRecords();
        if (total == 0) {
            return result;
        }
        double stride = (double) total / maxRecords;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(archiveFile), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            long idx = 0;
            int nextPick = 0;
            while ((entry = zis.getNextEntry()) != null) {
                if (matches(entry.getName())) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null && result.size() < maxRecords) {
                        if (line.trim().isEmpty()) continue;
                        if (idx == (long) (nextPick * stride)) {
                            nextPick++;
                            try {
                                result.add(StreamingTrainingData.parseLine(line, archiveFile.getName()));
                            } catch (Exception ignored) {
                                // malformed record is skipped; selection index still advances
                            }
                        }
                        idx++;
                    }
                }
                zis.closeEntry();
            }
        } catch (Exception ignored) {
            // unreadable archive yields an empty subset
        }
        return result;
    }

    private boolean matches(String entryPath) {
        if (entryPath == null) {
            return false;
        }
        String base = new File(entryPath).getName();
        for (String name : entryNames) {
            if (name.equals(base)) {
                return true;
            }
        }
        return false;
    }

    private final class RecordIterator implements Iterator<NormalizedSample> {
        private ZipInputStream zis;
        private BufferedReader reader;
        private NormalizedSample next;
        private int entryCursor = 0;

        RecordIterator() {
            try {
                zis = new ZipInputStream(new FileInputStream(archiveFile), StandardCharsets.UTF_8);
                openNextEntry();
            } catch (Exception e) {
                reader = null;
            }
            advance();
        }

        private void openNextEntry() throws Exception {
            reader = null;
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (matches(entry.getName())) {
                    reader = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
                    return;
                }
                zis.closeEntry();
            }
        }

        @Override
        public boolean hasNext() {
            return next != null;
        }

        @Override
        public NormalizedSample next() {
            if (next == null) {
                throw new NoSuchElementException();
            }
            NormalizedSample result = next;
            advance();
            return result;
        }

        private void advance() {
            next = null;
            try {
                while (true) {
                    if (reader != null) {
                        String line = reader.readLine();
                        if (line != null) {
                            if (line.trim().isEmpty()) continue;
                            next = StreamingTrainingData.parseLine(line, archiveFile.getName());
                            return;
                        }
                        reader = null;
                    }
                    openNextEntry();
                    if (reader == null) {
                        return; // no more matching entries
                    }
                }
            } catch (Exception ignored) {
                next = null;
            }
        }
    }
}
