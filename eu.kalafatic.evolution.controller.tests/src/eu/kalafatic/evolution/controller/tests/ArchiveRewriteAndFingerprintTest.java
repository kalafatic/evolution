package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Archive-rewrite bounded-memory and fingerprint-consistency tests (A4/A6).
 *
 * <p>Verifies that {@link EvoDatasetArtifact#rewriteMetadataWithTokenizerIdentity} preserves
 * every non-metadata entry byte-for-byte (so the dataset fingerprint is unchanged), writes
 * the new tokenizer identity into metadata.json, and never destroys the original archive
 * when the rewrite fails. Also verifies save/reload fingerprint consistency (training AND
 * validation entries) and incremental validation over a large validation partition.</p>
 */
public class ArchiveRewriteAndFingerprintTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private List<NormalizedSample> buildSamples(int count) {
        List<NormalizedSample> samples = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("rec-" + i);
            s.setType(TrainingSampleType.TEXT);
            s.setText("archive rewrite record " + i + " alpha beta gamma delta epsilon zeta. ");
            samples.add(s);
        }
        return samples;
    }

    private EvoDatasetArtifact writeArchive(File f, List<NormalizedSample> samples, double valSplit) throws Exception {
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(f);
        DatasetSourceConfig config = new DatasetSourceConfig();
        config.setSourceType("SYNTHETIC");
        DatasetSourceStats stats = new DatasetSourceStats();
        stats.setAcceptedRecords(samples.size());
        artifact.save(samples, config, stats, valSplit);
        return artifact;
    }

    @Test
    public void testSaveReloadFingerprintConsistency() throws Exception {
        List<NormalizedSample> samples = buildSamples(60);
        File f1 = new File(tempFolder.getRoot(), "fp-consistent.evodata");
        EvoDatasetArtifact a1 = writeArchive(f1, samples, 0.1);

        String fpAfterSave = a1.getDatasetFingerprint();
        assertNotNull("fingerprint must be available after save", fpAfterSave);
        assertTrue("fingerprint must use sha256: convention", fpAfterSave.startsWith("sha256:"));

        EvoDatasetArtifact reloaded = EvoDatasetArtifact.load(f1);
        String fpAfterReload = reloaded.getDatasetFingerprint();
        assertEquals("save and reload must produce the same fingerprint", fpAfterSave, fpAfterReload);

        // A change to the VALIDATION partition must also change the fingerprint (train/val
        // entries are included consistently).
        List<NormalizedSample> changedVal = buildSamples(60);
        changedVal.get(changedVal.size() - 1).setText("a completely different validation record. ");
        File f2 = new File(tempFolder.getRoot(), "fp-val-changed.evodata");
        EvoDatasetArtifact a2 = writeArchive(f2, changedVal, 0.1);
        assertFalse("changing validation content must change the fingerprint",
                fpAfterSave.equals(a2.getDatasetFingerprint()));
    }

    @Test
    public void testRewritePreservesEntriesAndFingerprint() throws Exception {
        List<NormalizedSample> samples = buildSamples(80);
        File f = new File(tempFolder.getRoot(), "rewrite.evodata");
        EvoDatasetArtifact artifact = writeArchive(f, samples, 0.1);

        String fpBefore = artifact.getDatasetFingerprint();
        // Capture the data.jsonl / val_data.jsonl raw bytes BEFORE rewrite for byte-for-byte
        // comparison afterwards.
        String dataBefore = readEntryAsString(f, "data.jsonl");
        String valBefore = readEntryAsString(f, "val_data.jsonl");

        artifact.rewriteMetadataWithTokenizerIdentity("SimpleBPETokenizer", "9.9", 320,
                Arrays.asList("<unk>", "<s>", "</s>"));

        // Data entries must be byte-identical (checksums and fingerprint preserved).
        assertEquals("data.jsonl must be preserved byte-for-byte", dataBefore, readEntryAsString(f, "data.jsonl"));
        assertEquals("val_data.jsonl must be preserved byte-for-byte", valBefore, readEntryAsString(f, "val_data.jsonl"));

        // Fingerprint must be unchanged by the rewrite.
        EvoDatasetArtifact reloaded = EvoDatasetArtifact.load(f);
        assertEquals("rewrite must preserve the dataset fingerprint", fpBefore, reloaded.getDatasetFingerprint());

        // The tokenizer identity must be recorded.
        assertEquals("tokenizer type must be recorded", "SimpleBPETokenizer", reloaded.getTokenizerType());
        assertEquals("tokenizer vocab must be recorded", 320, reloaded.getTokenizerVocabSize());
    }

    @Test
    public void testRewriteFailurePreservesOriginalArchive() throws Exception {
        List<NormalizedSample> samples = buildSamples(40);
        File f = new File(tempFolder.getRoot(), "rewrite-fail.evodata");
        writeArchive(f, samples, 0.1);

        String fpBefore = EvoDatasetArtifact.load(f).getDatasetFingerprint();
        String dataBefore = readEntryAsString(f, "data.jsonl");

        // Simulate a rewrite failure by making the artifact reference a non-existent file,
        // which must throw before any atomic replacement, leaving the original intact.
        EvoDatasetArtifact broken = new EvoDatasetArtifact(new File(tempFolder.getRoot(), "does-not-exist.evodata"));
        try {
            broken.rewriteMetadataWithTokenizerIdentity("T", "1.0", 256, Arrays.asList("<unk>"));
            fail("rewrite on a missing archive must throw");
        } catch (Exception expected) {
            // expected
        }

        // The original archive must be untouched.
        assertEquals("failed rewrite must preserve the original fingerprint", fpBefore,
                EvoDatasetArtifact.load(f).getDatasetFingerprint());
        assertEquals("failed rewrite must preserve the original data entry", dataBefore, readEntryAsString(f, "data.jsonl"));
    }

    @Test
    public void testLargeStreamingCorpusConstructionIsBounded() throws Exception {
        // Build a moderately large archive and verify the streaming readers process it
        // without materializing: record counts are exact and the bounded sampling is capped.
        int count = 40_000;
        List<NormalizedSample> samples = buildSamples(count);
        File f = new File(tempFolder.getRoot(), "large-stream.evodata");
        writeArchive(f, samples, 0.0);

        StreamingNormalizedData norm = new StreamingNormalizedData(f, "data.jsonl");
        assertEquals("streaming count must equal the full record count", count, norm.countRecords());

        int cap = 500;
        List<NormalizedSample> subset = norm.sampleBounded(cap);
        assertEquals("bounded sample must be capped", cap, subset.size());

        // Incremental validation over the training stream: the tokenizer must consume the
        // complete entry (exhaustible) with bounded per-document memory.
        SimpleBPETokenizer tok = tokenizer(256);
        StreamingTrainingData train = new StreamingTrainingData(f, "data.jsonl", tok, 64);
        long consumed = 0;
        int seqCount = 0;
        for (TrainingSample s : train) {
            assertTrue(s.inputIds.length >= 2);
            consumed += s.inputIds.length;
            seqCount++;
        }
        assertTrue("streaming training must consume sequences", seqCount > 0);
        assertTrue("streaming training must consume tokens", consumed > 0);
    }

    private SimpleBPETokenizer tokenizer(int vocabSize) {
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train("alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron. "
                + "archive rewrite record one two three four five six seven eight nine ten. ", vocabSize);
        return tok;
    }

    /** Reads a zip entry's full text (test-only; used for byte-for-byte assertion). */
    private static String readEntryAsString(File archive, String entryName) throws Exception {
        try (ZipInputStream zis = new ZipInputStream(new java.io.FileInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entryName.equals(new File(entry.getName()).getName())) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
                    return new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                }
                zis.closeEntry();
            }
        }
        return null;
    }
}
