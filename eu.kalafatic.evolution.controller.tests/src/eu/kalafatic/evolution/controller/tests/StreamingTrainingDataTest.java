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
import java.util.Iterator;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the streaming training-data source: it reads the canonical .evodata archive's
 * data.jsonl entry incrementally (bounded memory), preserves document boundaries, applies
 * correct next-token shifting, exhausts the complete entry, and re-iterates deterministically
 * without any artificial corpus or sample cap.
 */
public class StreamingTrainingDataTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File buildEvodata(int docCount, int charsPerDoc) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        StringBuilder vocabText = new StringBuilder();
        for (int i = 0; i < docCount; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("doc-" + i);
            s.setType(TrainingSampleType.TEXT);
            StringBuilder sb = new StringBuilder();
            sb.append("Document ").append(i).append(". ");
            while (sb.length() < charsPerDoc) {
                sb.append("the quick brown fox jumps over the lazy dog and the cat sat on the mat. ");
            }
            s.setText(sb.toString());
            samples.add(s);
            vocabText.append(sb).append('\n');
        }
        SimpleBPETokenizer tmp = new SimpleBPETokenizer();
        tmp.train(vocabText.toString(), 256);

        File f = new File(tempFolder.getRoot(), "streaming.evodata");
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(f);
        DatasetSourceConfig config = new DatasetSourceConfig();
        config.setSourceType("SYNTHETIC");
        DatasetSourceStats stats = new DatasetSourceStats();
        stats.setAcceptedRecords(docCount);
        artifact.save(samples, config, stats, 0.0);
        return f;
    }

    private SimpleBPETokenizer tokenizer(int vocabSize) {
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train("the quick brown fox jumps over the lazy dog and the cat sat on the mat. "
                + "Document number one two three four five six seven eight nine ten. ", vocabSize);
        return tok;
    }

    @Test
    public void testCountWindowsMatchesIteration() throws Exception {
        File evodata = buildEvodata(25, 240);
        SimpleBPETokenizer tok = tokenizer(256);
        StreamingTrainingData data = new StreamingTrainingData(evodata, "data.jsonl", tok, 64);

        long estimated = data.countWindows();
        long actual = 0;
        for (TrainingSample ignored : data) {
            actual++;
        }
        assertTrue("window count must be positive", estimated > 0);
        assertEquals("countWindows must match the iterator exactly", estimated, actual);
    }

    @Test
    public void testStreamingExhaustsAndReIterates() throws Exception {
        int docCount = 200;
        File evodata = buildEvodata(docCount, 300);
        SimpleBPETokenizer tok = tokenizer(256);

        StreamingTrainingData data = new StreamingTrainingData(evodata, "data.jsonl", tok, 64);

        int pass1 = 0;
        for (TrainingSample s : data) {
            assertTrue(s.inputIds.length >= 2);
            // Next-token shift: labels[i] == input[i+1] for all but the final position.
            for (int j = 0; j + 1 < s.inputIds.length; j++) {
                assertEquals("labels must be next-token shifted", s.inputIds[j + 1], s.labels[j]);
            }
            pass1++;
        }
        assertTrue("streaming must yield training sequences", pass1 > 0);

        // Re-iteration must produce the same count (fresh archive read, no residual state).
        int pass2 = 0;
        for (TrainingSample s : data) {
            pass2++;
        }
        assertEquals("re-iteration must be deterministic", pass1, pass2);
    }

    @Test
    public void testCountRecordsAndTokensMatchesDocumentCount() throws Exception {
        int docCount = 150;
        File evodata = buildEvodata(docCount, 200);
        SimpleBPETokenizer tok = tokenizer(256);
        StreamingTrainingData data = new StreamingTrainingData(evodata, "data.jsonl", tok, 64);

        long[] counts = data.countRecordsAndTokens();
        assertEquals("record count must equal the full document count (no truncation)",
                docCount, counts[0]);
        assertTrue("token count must be positive", counts[1] > 0);
    }

    @Test
    public void testCountWindowTokensMatchesIterator() throws Exception {
        // Documents longer than seqLen trigger the sliding-window overlap (stride seqLen/2),
        // so the true workload exceeds the raw token count. countWindowTokens must equal the
        // actual iterator's emitted positions (this was the December-9 ETA bug: the estimate
        // used the raw count and under-reported steps by ~2.3x).
        int docCount = 50;
        File evodata = buildEvodata(docCount, 300);
        SimpleBPETokenizer tok = tokenizer(256);
        StreamingTrainingData data = new StreamingTrainingData(evodata, "data.jsonl", tok, 64);

        long actualPositions = 0;
        for (TrainingSample s : data) {
            actualPositions += s.inputIds.length;
        }
        assertTrue("iterator must yield window positions", actualPositions > 0);

        long windowTokens = data.countWindowTokens();
        assertEquals("countWindowTokens must match the actual iterator positions",
                actualPositions, windowTokens);

        long rawTokens = data.countRecordsAndTokens()[1];
        assertTrue("window tokens (" + windowTokens + ") must exceed raw tokens (" + rawTokens
                + ") due to sliding-window overlap", windowTokens > rawTokens);
    }

    @Test
    public void testValidationEntryIsSeparateFromTraining() throws Exception {
        // Build with a validation split so val_data.jsonl is non-empty; verify the training
        // stream only reads data.jsonl and never the validation entry.
        List<NormalizedSample> samples = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("d" + i);
            s.setType(TrainingSampleType.TEXT);
            s.setText("doc " + i + " alpha beta gamma delta epsilon zeta eta theta iota kappa. ");
            samples.add(s);
        }
        File f = new File(tempFolder.getRoot(), "split.evodata");
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(f);
        DatasetSourceConfig config = new DatasetSourceConfig();
        config.setSourceType("SYNTHETIC");
        DatasetSourceStats stats = new DatasetSourceStats();
        stats.setAcceptedRecords(samples.size());
        artifact.save(samples, config, stats, 0.1);

        SimpleBPETokenizer tok = tokenizer(128);
        StreamingTrainingData train = new StreamingTrainingData(f, "data.jsonl", tok, 32);
        StreamingTrainingData val = new StreamingTrainingData(f, "val_data.jsonl", tok, 32);

        long[] trainCounts = train.countRecordsAndTokens();
        long[] valCounts = val.countRecordsAndTokens();
        assertTrue("training records must be present", trainCounts[0] > 0);
        assertTrue("validation records must be present", valCounts[0] > 0);
        assertEquals("train + val records must equal total", samples.size(), trainCounts[0] + valCounts[0]);

        // The training iterator must never yield a record from the validation partition:
        // since both partitions are disjoint by construction, a training stream that
        // consumes data.jsonl only is guaranteed disjoint. We assert exhaustibility.
        Iterator<TrainingSample> it = train.iterator();
        int n = 0;
        while (it.hasNext()) { it.next(); n++; }
        assertTrue(n > 0);
        assertFalse(it.hasNext());
    }

    @Test
    public void testDatasetFingerprintIsContentDerivedAndDeterministic() throws Exception {
        // The canonical dataset fingerprint must be derived from the training-entry content
        // (SHA-256 of data.jsonl), NOT from the archive filename or timestamp. The same
        // content written to two differently-named files must produce the same fingerprint.
        List<NormalizedSample> samples = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("fp-" + i);
            s.setType(TrainingSampleType.TEXT);
            s.setText("fingerprint content " + i + " alpha beta gamma delta epsilon. ");
            samples.add(s);
        }
        DatasetSourceConfig config = new DatasetSourceConfig();
        config.setSourceType("SYNTHETIC");
        DatasetSourceStats stats = new DatasetSourceStats();
        stats.setAcceptedRecords(samples.size());

        File f1 = new File(tempFolder.getRoot(), "fp-a.evodata");
        EvoDatasetArtifact a1 = new EvoDatasetArtifact(f1);
        a1.save(samples, config, stats, 0.0);
        String fp1 = EvoDatasetArtifact.load(f1).getDatasetFingerprint();

        File f2 = new File(tempFolder.getRoot(), "fp-b.evodata");
        EvoDatasetArtifact a2 = new EvoDatasetArtifact(f2);
        a2.save(samples, config, stats, 0.0);
        String fp2 = EvoDatasetArtifact.load(f2).getDatasetFingerprint();

        assertNotNull("fingerprint must be present", fp1);
        assertTrue("fingerprint must use the sha256: convention", fp1.startsWith("sha256:"));
        assertEquals("same content in different files must yield the same fingerprint", fp1, fp2);

        // Changing the content must change the fingerprint (content identity, not file name).
        List<NormalizedSample> changed = new ArrayList<>(samples);
        changed.get(0).setText("completely different content zeta eta theta. ");
        File f3 = new File(tempFolder.getRoot(), "fp-c.evodata");
        EvoDatasetArtifact a3 = new EvoDatasetArtifact(f3);
        a3.save(changed, config, stats, 0.0);
        String fp3 = EvoDatasetArtifact.load(f3).getDatasetFingerprint();
        assertFalse("different content must yield a different fingerprint", fp1.equals(fp3));
    }

    @Test
    public void testStreamingNormalizedDataBoundedSampling() throws Exception {
        // StreamingNormalizedData must yield every record incrementally (no list materialization)
        // and sampleBounded must return a bounded, deterministic strided subset.
        List<NormalizedSample> samples = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("rec-" + i);
            s.setType(TrainingSampleType.TEXT);
            s.setText("record " + i + " the quick brown fox jumps over the lazy dog. ");
            samples.add(s);
        }
        File f = new File(tempFolder.getRoot(), "streamnorm.evodata");
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(f);
        DatasetSourceConfig config = new DatasetSourceConfig();
        config.setSourceType("SYNTHETIC");
        DatasetSourceStats stats = new DatasetSourceStats();
        stats.setAcceptedRecords(samples.size());
        artifact.save(samples, config, stats, 0.0);

        eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData stream =
                new eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData(f, "data.jsonl");

        // Full iteration yields all records (no truncation).
        int seen = 0;
        for (NormalizedSample s : stream) {
            assertNotNull(s);
            seen++;
        }
        assertEquals("streaming must yield every record", samples.size(), seen);

        // countRecords matches the full count.
        assertEquals("countRecords must match", samples.size(), stream.countRecords());

        // sampleBounded returns exactly maxRecords and is deterministic across two calls.
        int cap = 20;
        List<NormalizedSample> sub1 = stream.sampleBounded(cap);
        List<NormalizedSample> sub2 = stream.sampleBounded(cap);
        assertEquals("bounded sample must be capped", cap, sub1.size());
        assertEquals("bounded sample must be deterministic", sub1.size(), sub2.size());
        for (int i = 0; i < sub1.size(); i++) {
            assertEquals("bounded sample records must match", sub1.get(i).getId(), sub2.get(i).getId());
        }

        // The bounded subset must be representative (strided across the whole entry),
        // i.e. not just the first `cap` records.
        boolean spansEntry = false;
        for (NormalizedSample s : sub1) {
            if (s.getId().equals("rec-119") || s.getId().equals("rec-100")) {
                spansEntry = true;
                break;
            }
        }
        assertTrue("bounded sample must span the entry (strided coverage)", spansEntry);
    }

    @Test
    public void testTextDocumentFinalEosSelfTargetIsMasked() throws Exception {
        // The text document is tokenized as text tokens + EOS. The last real text token is
        // supervised to predict EOS, but the final EOS-input position has no following
        // token; its placeholder EOS label must not be supervised (same rule already
        // applied to INSTRUCTION documents).
        File evodata = buildEvodata(4, 160);
        SimpleBPETokenizer tok = tokenizer(256);
        StreamingTrainingData data = new StreamingTrainingData(evodata, "data.jsonl", tok, 256);

        int documentWindows = 0;
        for (TrainingSample s : data) {
            int last = s.inputIds.length - 1;
            if (s.inputIds[last] == tok.getEosTokenId()) {
                // Only the terminal window of a document ends on the EOS token; its
                // self-target position must be masked while the preceding real token
                // is supervised to predict EOS.
                assertFalse("EOS-input self-target position must be masked in TEXT documents",
                        s.lossMask[last]);
                if (last > 0) {
                    assertTrue("the real last text token must be supervised to predict EOS",
                            s.lossMask[last - 1] && s.labels[last - 1] == tok.getEosTokenId());
                }
                documentWindows++;
            }
            assertFalse("at least one position in every window must be supervised",
                    allMasked(s.lossMask));
        }
        assertTrue("terminal windows must have been observed", documentWindows > 0);
    }

    private static boolean allMasked(boolean[] mask) {
        if (mask == null) return false;
        for (boolean b : mask) if (b) return false;
        return true;
    }
}
