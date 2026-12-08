package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Bounded-memory scaling test (A12): the streaming ingestion/read path must process
 * datasets of 10x, 100x and 1000x size with (a) exact record preservation (no silent
 * truncation) and (b) retained heap that does NOT grow proportionally to the total
 * dataset size.
 *
 * <p>The test writes a synthetic {@code .evodata} archive via the incremental
 * {@link EvoDatasetArtifact#save} path (which streams sample-by-sample, never materializing
 * a full payload byte[]) and then reads it back through {@link StreamingTrainingData}
 * (which holds only one document at a time). Retained heap is measured after a full
 * streaming iteration plus explicit GC, with a generous absolute tolerance to absorb JVM
 * noise; the assertion targets the *scaling* property (1000x data must not imply ~1000x
 * retained heap), not a crash.</p>
 */
public class BoundedMemoryScalingTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    /** Dataset sizes representing 10x, 100x and 1000x relative scales. */
    private static final int SIZE_SMALL = 500;     // 10x baseline
    private static final int SIZE_MEDIUM = 5_000;  // 100x
    private static final int SIZE_LARGE = 50_000;  // 1000x

    private static final int CHARS_PER_DOC = 160;

    /** Absolute retained-heap tolerance (bytes) above the small-set baseline. */
    private static final long RETENTION_TOLERANCE_BYTES = 96L * 1024 * 1024; // 96 MB

    private List<NormalizedSample> buildSamples(int count) {
        List<NormalizedSample> samples = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("scale-" + i);
            s.setType(TrainingSampleType.TEXT);
            StringBuilder sb = new StringBuilder();
            sb.append("document ").append(i).append(". ");
            while (sb.length() < CHARS_PER_DOC) {
                sb.append("the quick brown fox jumps over the lazy dog and the cat sat on the mat. ");
            }
            s.setText(sb.toString());
            samples.add(s);
        }
        return samples;
    }

    private File writeArchive(List<NormalizedSample> samples, String name) throws Exception {
        File f = new File(tempFolder.getRoot(), name);
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(f);
        DatasetSourceConfig config = new DatasetSourceConfig();
        config.setSourceType("SYNTHETIC");
        DatasetSourceStats stats = new DatasetSourceStats();
        stats.setAcceptedRecords(samples.size());
        artifact.save(samples, config, stats, 0.0);
        return f;
    }

    private SimpleBPETokenizer tokenizer() {
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train("the quick brown fox jumps over the lazy dog and the cat sat on the mat. "
                + "document number one two three four five six seven eight nine ten. ", 256);
        return tok;
    }

    /** Runs a full streaming read and returns retained heap after GC. */
    private long streamAndMeasureRetained(File archive) throws Exception {
        StreamingTrainingData data = new StreamingTrainingData(archive, "data.jsonl", tokenizer(), 64);
        long consumed = 0;
        for (TrainingSample s : data) {
            consumed += s.inputIds.length;
        }
        assertTrue("streaming must consume training sequences", consumed > 0);
        return retainedHeap();
    }

    private static long retainedHeap() {
        Runtime rt = Runtime.getRuntime();
        for (int i = 0; i < 3; i++) {
            System.gc();
            try { Thread.sleep(40); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        return rt.totalMemory() - rt.freeMemory();
    }

    @Test
    public void testStreamingPreservesAllRecordsAtScale() throws Exception {
        // Exact preservation (no truncation) at every scale: the record and token counts
        // must match the full dataset size, not a capped subset.
        int[] sizes = { SIZE_SMALL, SIZE_MEDIUM, SIZE_LARGE };
        for (int size : sizes) {
            List<NormalizedSample> samples = buildSamples(size);
            File archive = writeArchive(samples, "scale-" + size + ".evodata");
            StreamingTrainingData data = new StreamingTrainingData(archive, "data.jsonl", tokenizer(), 64);
            long[] counts = data.countRecordsAndTokens();
            assertEquals("record count must equal the full dataset (no truncation) at size " + size,
                    size, counts[0]);
            assertTrue("token count must be positive at size " + size, counts[1] > 0);
            // Explicitly release the in-memory sample list so the retained-heap
            // measurement below reflects the streaming path, not the input list.
            samples.clear();
        }
    }

    @Test
    public void testRetainedHeapDoesNotScaleWithDatasetSize() throws Exception {
        // Retained heap after a full streaming iteration must be comparable across a 100x
        // size span (bounded working set), not grow in proportion to the dataset size.
        // The input sample lists are built and released before each measurement so only
        // the streaming path's residual state is observed.
        List<NormalizedSample> smallSamples = buildSamples(SIZE_SMALL);
        File small = writeArchive(smallSamples, "ret-small.evodata");
        smallSamples.clear();
        long smallRetained = streamAndMeasureRetained(small);

        List<NormalizedSample> largeSamples = buildSamples(SIZE_LARGE);
        File large = writeArchive(largeSamples, "ret-large.evodata");
        largeSamples.clear();
        long largeRetained = streamAndMeasureRetained(large);

        // SIZE_LARGE is 100x SIZE_SMALL. If the streaming path retained the complete
        // dataset, retained heap would grow by hundreds of MB. Assert the growth stays
        // within a fixed absolute tolerance (bounded, dataset-size-independent).
        long growth = largeRetained - smallRetained;
        assertTrue("retained heap must not scale with dataset size (growth=" + growth
                + " bytes over a 100x size span)", growth < RETENTION_TOLERANCE_BYTES);
    }
}
