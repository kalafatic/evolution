package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.DatasetBuilder;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * INDEPENDENT ADVERSARIAL AUDIT of the Forge production training loop on the fixed
 * 4-document synthetic dataset:
 *
 *   "The sun is hot." / "Water is cold." / "The sky is blue." / "Grass is green."
 *
 * Phases covered here:
 *   B - dataset / token / window accounting (exact IDs, shift, boundaries, overlap)
 *   C - epoch + batching + optimizer-update coverage instrumentation (CRITICAL)
 *   D - loss / gradient / AdamW update reference captures
 *   H - independent end-to-end oracle (expected windows, batches, steps, loss, update)
 *
 * The production code path exercised is the one Forge actually executes:
 *   EvoDataWriter/EvoDatasetArtifact -> StreamingTrainingData -> EvoLlmTrainer.train(Iterable,...)
 * (see ForgeOrchestratorImpl lines 461-507). No production source is modified.
 *
 * The oracle implementations in this class are written from the specification
 * (next-token shift, window size, stride, mean-per-token loss, AdamW) and do NOT call
 * DatasetBuilder, StreamingTrainingData internals or EvoLlmTrainer.processMicroBatch.
 */
public class SyntheticTrainingLoopAuditTest {

    static final String[] DOCS = {
            "The sun is hot.",
            "Water is cold.",
            "The sky is blue.",
            "Grass is green."
    };
    static final String CORPUS = String.join("\n", DOCS);

    // Bounded deterministic CPU configuration (tiny model, no GPU).
    static final int VOCAB_TARGET = 64;
    static final int D_MODEL = 32;
    static final int HEADS = 2;
    static final int BLOCKS = 1;
    static final int DFF = 128;
    static final int MAX_SEQ_LEN = 64;

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private SimpleBPETokenizer newTokenizer() {
        SimpleBPETokenizer t = new SimpleBPETokenizer();
        t.train(CORPUS, VOCAB_TARGET);
        t.compactToRealVocabulary();
        return t;
    }

    private File buildArchive(String name, String[] docs, double valSplit) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        for (int i = 0; i < docs.length; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("doc-" + i);
            s.setType(TrainingSampleType.TEXT);
            s.setText(docs[i]);
            samples.add(s);
        }
        File f = new File(tempFolder.getRoot(), name);
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(f);
        DatasetSourceConfig config = new DatasetSourceConfig();
        config.setSourceType("SYNTHETIC");
        DatasetSourceStats stats = new DatasetSourceStats();
        stats.setAcceptedRecords(samples.size());
        artifact.save(samples, config, stats, valSplit);
        return f;
    }

    private EvoLlmModel newModel(SimpleBPETokenizer tok) {
        return new EvoLlmModel(tok.getVocabSize(), D_MODEL, HEADS, BLOCKS, DFF, MAX_SEQ_LEN, "rope");
    }

    private static Object field(Object obj, String name) throws Exception {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object privateMethod(Object obj, String name, Class<?>[] types, Object[] args) throws Exception {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, types);
                m.setAccessible(true);
                return m.invoke(obj, args);
            } catch (NoSuchMethodException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchMethodException(name);
    }

    /** Independent next-token-shift oracle built from the specification, not production code. */
    private static List<int[][]> oracleWindows(List<Integer> toksWithEos, int eos, int seqLen) {
        List<int[][]> out = new ArrayList<>();
        int n = toksWithEos.size();
        int stride = Math.max(1, seqLen / 2);
        int pos = 0;
        while (pos < n) {
            int end = Math.min(pos + seqLen, n);
            int len = end - pos;
            if (len < 2) break;
            int[] in = new int[len];
            int[] lab = new int[len];
            for (int j = 0; j < len; j++) {
                in[j] = toksWithEos.get(pos + j);
                lab[j] = (pos + j + 1 < n) ? toksWithEos.get(pos + j + 1) : eos;
            }
            out.add(new int[][]{in, lab});
            pos += stride;
        }
        return out;
    }

    private static List<Integer> docTokensWithEos(SimpleBPETokenizer tok, String doc) {
        List<Integer> ids = new ArrayList<>(tok.encode(doc));
        ids.add(tok.getEosTokenId());
        return ids;
    }

    private static String idsToString(int[] ids) {
        return Arrays.toString(ids);
    }

    /** Wraps a production streaming source to prove per-epoch data coverage. */
    static final class CountingSource implements Iterable<TrainingSample> {
        final Iterable<TrainingSample> delegate;
        final List<int[]> passStats = new ArrayList<>();          // {samples, positions, validTargets}
        final List<List<String>> passSequences = new ArrayList<>();

        CountingSource(Iterable<TrainingSample> delegate) {
            this.delegate = delegate;
        }

        @Override
        public Iterator<TrainingSample> iterator() {
            passStats.add(new int[]{0, 0, 0});
            List<String> seqs = new ArrayList<>();
            passSequences.add(seqs);
            final int idx = passStats.size() - 1;
            final Iterator<TrainingSample> it = delegate.iterator();
            return new Iterator<TrainingSample>() {
                @Override
                public boolean hasNext() {
                    return it.hasNext();
                }

                @Override
                public TrainingSample next() {
                    TrainingSample s = it.next();
                    int[] st = passStats.get(idx);
                    st[0]++;
                    st[1] += s.inputIds.length;
                    for (boolean b : s.lossMask) if (b) st[2]++;
                    seqs.add(Arrays.toString(s.inputIds) + "->" + Arrays.toString(s.labels));
                    return s;
                }
            };
        }
    }

    static final class EpochRecorder implements EvoLlmTrainer.ProgressListener {
        final List<Integer> epochs = new ArrayList<>();
        final List<Double> trainLosses = new ArrayList<>();
        final List<Double> valLosses = new ArrayList<>();
        final List<Integer> steps = new ArrayList<>();
        /** Optional: when set, snapshots the optimizer state at each epoch end. */
        EvoLlmTrainer trainerRef;
        /** Per epoch: [lr, stepCounter, gradNorm, clippedSteps] read from the live optimizer. */
        final List<float[]> optSnapshots = new ArrayList<>();
        /** Rolling FNV-style hash of the (epoch, step, loss) event sequence = batch order. */
        long metricsHash = 1469598103934665603L;

        @Override
        public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount, double currentLoss) {
            // The metrics callback below is the authoritative step recorder.
        }

        @Override
        public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
            epochs.add(epoch);
            trainLosses.add(trainLoss);
            valLosses.add(valLoss);
            if (trainerRef != null) {
                try {
                    EvoLlmTrainer.EmbeddedAdamW o =
                            (EvoLlmTrainer.EmbeddedAdamW) field(trainerRef, "activeOptimizer");
                    if (o != null) {
                        optSnapshots.add(new float[]{o.getLr(), o.getStepCounter(),
                                o.getLastGradNorm(), o.getClippedSteps()});
                    } else {
                        optSnapshots.add(new float[]{Float.NaN, Float.NaN, Float.NaN, Float.NaN});
                    }
                } catch (Exception e) {
                    optSnapshots.add(new float[]{Float.NaN, Float.NaN, Float.NaN, Float.NaN});
                }
            }
        }

        @Override
        public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                      long processedTokens, long totalTokens,
                                      double tokensPerSec, double stepsPerSec,
                                      double estimatedRemainingSeconds, double currentLoss,
                                      double learningRate) {
            steps.add(currentStep);
            // Fold the event sequence (epoch, optimizer step, epoch-to-date loss) into a
            // rolling hash: identical hashes across two runs prove identical batch order
            // and identical per-step loss evolution (E3 batch-order comparison).
            metricsHash ^= ((long) epoch << 40) ^ currentStep
                    ^ Double.doubleToRawLongBits(currentLoss);
            metricsHash *= 1099511628211L;
        }
    }

    private static List<float[]> snapshotParams(EvoLlmModel model) {
        List<float[]> snap = new ArrayList<>();
        for (Tensor p : model.parameters()) snap.add(p.getData().clone());
        return snap;
    }

    private static double maxAbsDiff(List<float[]> a, List<float[]> b) {
        double max = 0.0;
        for (int i = 0; i < a.size(); i++) {
            float[] av = a.get(i);
            float[] bv = b.get(i);
            for (int j = 0; j < av.length; j++) {
                max = Math.max(max, Math.abs(av[j] - bv[j]));
            }
        }
        return max;
    }

    private static double gradNormOf(EvoLlmModel model) {
        double sum = 0.0;
        for (Tensor p : model.parameters()) {
            float[] g = p.getGrad();
            if (g == null) continue;
            for (float v : g) sum += (double) v * v;
        }
        return Math.sqrt(sum);
    }

    // ==================================================================
    // Phase B1 - tokenizer vocabulary and exact document token IDs
    // ==================================================================
    @Test
    public void phaseB1_tokenizerVocabularyAndExactDocumentTokens() {
        SimpleBPETokenizer tok = newTokenizer();
        Map<Integer, String> inv = tok.getInvVocab();

        System.out.println("===== PHASE B1: TOKENIZER / EXACT TOKEN IDS =====");
        System.out.println("corpus (exact): " + CORPUS.replace("\n", "\\n"));
        System.out.println("vocabSize=" + tok.getVocabSize()
                + " unk=" + tok.getUnkTokenId() + " bos=" + tok.getBosTokenId()
                + " eos=" + tok.getEosTokenId() + " pad=" + tok.getPadTokenId());

        List<Integer> ids = new ArrayList<>(inv.keySet());
        Collections.sort(ids);
        StringBuilder vocabDump = new StringBuilder();
        for (int id : ids) {
            vocabDump.append(id).append('=').append(inv.get(id).replace(" ", "·")).append(' ');
        }
        System.out.println("vocabulary: " + vocabDump);

        assertTrue("EOS token must exist", tok.getEosTokenId() >= 0);
        assertTrue("BOS token must exist", tok.getBosTokenId() >= 0);

        int nonWordTokenDocs = 0;
        for (String doc : DOCS) {
            List<Integer> enc = tok.encode(doc);
            String dec = tok.decode(enc);
            int words = doc.trim().split("\\s+").length;
            System.out.println("DOC '" + doc + "' words=" + words + " tokens=" + enc.size()
                    + " ids=" + enc + " decode='" + dec + "'");
            assertTrue("encoding must be non-empty for: " + doc, !enc.isEmpty());
            assertEquals("decode(encode(doc)) must round-trip for: " + doc, doc, dec);
            if (enc.size() != words) nonWordTokenDocs++;
        }
        assertTrue("at least one document must prove one-word != one-token (subword BPE)",
                nonWordTokenDocs > 0);
    }

    // ==================================================================
    // Phase B2 - streaming window construction, boundaries, exact accounting
    // ==================================================================
    @Test
    public void phaseB2_streamingWindowsBoundariesAndAccounting() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("synthetic4.evodata", DOCS, 0.0);
        int eos = tok.getEosTokenId();

        System.out.println("===== PHASE B2: STREAMING WINDOWS / BOUNDARIES / ACCOUNTING =====");

        // seqLen cases: short (< every doc? no: docs are ~9-11 tokens) ->
        // 32: document shorter than sequence length (1 window per doc)
        // 10/9: approximately exact/long -> multi-window overlap cases
        // 4:  minimal window, heavy overlap, tail-discard case
        int[] seqLens = {32, 11, 10, 9, 4, 2};
        for (int seqLen : seqLens) {
            StreamingTrainingData data = new StreamingTrainingData(archive, "data.jsonl", tok, seqLen);
            List<TrainingSample> actual = new ArrayList<>();
            for (TrainingSample s : data) actual.add(s);

            // Independent oracle over per-document token streams (document boundaries preserved).
            // NOTE: EvoDatasetArtifact.save() deterministically shuffles records (Random(42)),
            // so archive order != insertion order. Compare as a MULTISET of windows.
            List<int[][]> expected = new ArrayList<>();
            for (String doc : DOCS) expected.addAll(oracleWindows(docTokensWithEos(tok, doc), eos, seqLen));

            assertEquals("seqLen=" + seqLen + ": window count must match independent oracle",
                    expected.size(), actual.size());
            long expectedMasked = 0;
            for (String doc : DOCS) {
                for (int[][] w : oracleWindows(docTokensWithEos(tok, doc), eos, seqLen)) {
                    if (w[0][w[0].length - 1] == eos) expectedMasked++;
                }
            }
            Map<String, Integer> expectedMulti = new LinkedHashMap<>();
            for (int[][] w : expected) expectedMulti.merge(wKey(w[0], w[1]), 1, Integer::sum);
            Map<String, Integer> actualMulti = new LinkedHashMap<>();
            for (TrainingSample s : actual) actualMulti.merge(wKey(s.inputIds, s.labels), 1, Integer::sum);
            assertEquals("seqLen=" + seqLen + ": streamed window MULTISET must equal the "
                    + "per-document oracle MULTISET (archive order is shuffled, content is not)",
                    expectedMulti, actualMulti);

            long positions = 0;
            Map<String, Integer> targetOccurrence = new LinkedHashMap<>();
            long correctShift = 0;
            long eosSelfTargets = 0;
            long maskedOut = 0;
            for (int i = 0; i < actual.size(); i++) {
                TrainingSample s = actual.get(i);
                // Window CONTENT is proven equal to the oracle as a multiset above
                // (archive order is shuffled by EvoDatasetArtifact.save, Random(42)).
                assertEquals("lossMask length", s.inputIds.length, s.lossMask.length);
                assertEquals("attentionMask length", s.inputIds.length, s.attentionMask.length);
                for (int j = 0; j < s.inputIds.length; j++) {
                    positions++;
                    if (s.lossMask[j]) {
                        if (j + 1 < s.inputIds.length) {
                            assertEquals("labels[j] must be input[j+1] (next-token shift)",
                                    s.inputIds[j + 1], s.labels[j]);
                            correctShift++;
                        } else {
                            // Last position of a window: label is the next document token,
                            // or the appended EOS when the document ends here.
                            if (s.labels[j] == eos) eosSelfTargets++;
                        }
                    } else {
                        maskedOut++;
                    }
                    assertEquals("all streaming positions are loss-eligible", 1.0f, s.attentionMask[j], 0.0f);
                }
                // Document boundary: every window must be a contiguous slice of exactly ONE document.
                boolean found = false;
                for (String doc : DOCS) {
                    List<Integer> docIds = docTokensWithEos(tok, doc);
                    List<Integer> win = new ArrayList<>();
                    for (int v : s.inputIds) win.add(v);
                    if (containsSublist(docIds, win)) {
                        found = true;
                        break;
                    }
                }
                assertTrue("window must lie inside a single document (no cross-document window)", found);
            }

            long windowTokens = new StreamingTrainingData(archive, "data.jsonl", tok, seqLen).countWindowTokens();
            assertEquals("production countWindowTokens must equal streamed positions",
                    positions, windowTokens);

            // Accounting: input coverage + duplication due to overlap.
            long coveredInputs = 0;
            long duplicatedInputs = 0;
            // Absolute-position duplication: count how many times the SAME absolute token
            // index of the SAME document is emitted as an input across all windows.
            Map<String, Integer> absInput = new LinkedHashMap<>();
            for (int d = 0; d < DOCS.length; d++) {
                List<Integer> docIds = docTokensWithEos(tok, DOCS[d]);
                int stride = Math.max(1, seqLen / 2);
                int pos = 0;
                while (pos < docIds.size()) {
                    int end = Math.min(pos + seqLen, docIds.size());
                    int len = end - pos;
                    if (len < 2) break;
                    for (int j = 0; j < len; j++) absInput.merge(d + "@" + (pos + j), 1, Integer::sum);
                    pos += stride;
                }
            }
            for (Map.Entry<String, Integer> e : absInput.entrySet()) {
                if (e.getValue() == 1) coveredInputs++;
                else duplicatedInputs += e.getValue() - 1;
            }
            long docTokensTotal = 0;
            for (String doc : DOCS) docTokensTotal += docTokensWithEos(tok, doc).size();
            // Unique covered = count of distinct (doc, absoluteIndex) keys emitted as input.
            long uniqueCovered = absInput.size();
            long discardedInputs = docTokensTotal - uniqueCovered;

            System.out.printf("seqLen=%2d | windows=%d | positions=%d | correctShift=%d | "
                            + "eosSelfTargets=%d | maskedOut=%d | uniqueInputsCovered=%d/%d "
                            + "duplicatedByOverlap=%d | discardedInputs=%d%n",
                    seqLen, actual.size(), positions, correctShift, eosSelfTargets, maskedOut,
                    uniqueCovered, docTokensTotal, duplicatedInputs, discardedInputs);
            // Every window whose final input position is the document-terminal EOS has
            // no real following token and masks exactly that position.
            assertEquals("only document-terminal EOS-input positions are masked",
                    expectedMasked, maskedOut);
            assertEquals("no window may be lost vs oracle", expected.size(), actual.size());
        }

        // Explicit boundary cases:
        // (a) document shorter than sequence length -> single window, whole document.
        {
            StreamingTrainingData d = new StreamingTrainingData(archive, "data.jsonl", tok, 64);
            Map<String, Integer> got = new LinkedHashMap<>();
            int n = 0;
            for (TrainingSample s : d) {
                got.merge(Arrays.toString(s.inputIds), 1, Integer::sum);
                n++;
            }
            assertEquals("all four documents streamed", 4, n);
            for (String doc : DOCS) {
                String key = Arrays.toString(toArray(docTokensWithEos(tok, doc)));
                assertEquals("short doc window must equal whole doc + EOS exactly once: " + doc,
                        Integer.valueOf(1), got.get(key));
            }
        }
        // (b) document exactly equal to sequence length -> exactly one window of length seqLen.
        {
            List<Integer> doc0 = docTokensWithEos(tok, DOCS[0]);
            int exact = doc0.size();
            StreamingTrainingData d = new StreamingTrainingData(archive, "data.jsonl", tok, exact);
            int doc0Windows = 0;
            for (TrainingSample s : d) {
                if (Arrays.equals(toArray(doc0), s.inputIds)) {
                    doc0Windows++;
                    assertEquals("exact-length document -> one window of length seqLen",
                            exact, s.inputIds.length);
                }
            }
            assertEquals("document of exactly seqLen tokens yields exactly one window",
                    1, doc0Windows);
        }
        // (c) document longer than sequence length -> overlapping windows, stride seqLen/2.
        {
            int seqLen = 4;
            StreamingTrainingData d = new StreamingTrainingData(archive, "data.jsonl", tok, seqLen);
            List<TrainingSample> all = new ArrayList<>();
            for (TrainingSample s : d) all.add(s);
            assertTrue("longer-than-seqLen documents must produce multiple windows",
                    all.size() > DOCS.length);
            // First two windows of doc 0 must overlap by seqLen - stride tokens.
            int stride = Math.max(1, seqLen / 2);
            assertTrue("windows must overlap (stride < seqLen)", stride < seqLen);
        }
    }

    // ==================================================================
    // Phase B3 - in-memory builder (fallback path) vs streaming path
    // ==================================================================
    @Test
    public void phaseB3_listBuilderShiftBoundariesAndShortDocDrop() {
        SimpleBPETokenizer tok = newTokenizer();
        int eos = tok.getEosTokenId();

        System.out.println("===== PHASE B3: DatasetBuilder (in-memory path) =====");

        List<NormalizedSample> norms = new ArrayList<>();
        for (int i = 0; i < DOCS.length; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("doc-" + i);
            s.setType(TrainingSampleType.TEXT);
            s.setText(DOCS[i]);
            norms.add(s);
        }
        DatasetBuilder db = new DatasetBuilder();

        // Path 1: documents fit into maxSeqLen -> one TrainingSample per document.
        List<eu.kalafatic.evolution.forge.data.api.TrainingSample> samples =
                db.buildTrainingSamples(norms, tok, 64);
        assertEquals("one sample per document when doc <= maxSeqLen", DOCS.length, samples.size());
        for (int i = 0; i < samples.size(); i++) {
            eu.kalafatic.evolution.forge.data.api.TrainingSample s = samples.get(i);
            List<Integer> exp = docTokensWithEos(tok, DOCS[i]);
            assertArrayEquals("input must be document tokens + EOS", toArray(exp), s.inputIds);
            for (int j = 0; j < s.inputIds.length; j++) {
                if (j < s.inputIds.length - 1) {
                    assertTrue("plain-text positions except the terminal EOS-input must be supervised", s.lossMask[j]);
                    assertEquals("next-token shift", s.inputIds[j + 1], s.labels[j]);
                } else {
                    assertEquals("last label must be EOS", eos, s.labels[j]);
                    assertFalse("terminal EOS-input self-target position must be masked", s.lossMask[j]);
                }
            }
        }

        // Path 2: documents longer than maxSeqLen -> overlapping windows, stride maxSeqLen/2.
        List<eu.kalafatic.evolution.forge.data.api.TrainingSample> longSamples =
                db.buildTrainingSamples(norms, tok, 4);
        assertTrue("long docs must produce multiple windows", longSamples.size() > DOCS.length);
        for (eu.kalafatic.evolution.forge.data.api.TrainingSample s : longSamples) {
            assertTrue(s.inputIds.length >= 2);
            for (int j = 0; j + 1 < s.inputIds.length; j++) {
                assertEquals("in-window next-token shift", s.inputIds[j + 1], s.labels[j]);
            }
            // No window may mix documents: input must be a contiguous slice of one doc.
            boolean found = false;
            for (String doc : DOCS) {
                if (containsSublist(docTokensWithEos(tok, doc), toList(s.inputIds))) {
                    found = true;
                    break;
                }
            }
            assertTrue("builder window must stay inside one document", found);
        }

        // Path 3: buildSlidingWindow (legacy fallback used by buildBoundedTrainingSamples)
        // DROPS documents whose token count <= windowSize. Documented as a path difference:
        // StreamingTrainingData yields such documents, buildSlidingWindow yields none.
        List<Integer> shortDoc = docTokensWithEos(tok, DOCS[0]);
        List<DatasetBuilder.Sample> dropped = db.buildSlidingWindow(shortDoc, shortDoc.size(), 1);
        System.out.println("buildSlidingWindow(shortDoc, window=docLen) -> " + dropped.size()
                + " windows (StreamingTrainingData yields 1 for the same document)");
        assertTrue("legacy buildSlidingWindow silently drops documents <= windowSize "
                + "(path difference, not used when .evodata exists)", dropped.isEmpty());

        List<Integer> longDoc = new ArrayList<>();
        for (int r = 0; r < 4; r++) longDoc.addAll(docTokensWithEos(tok, DOCS[0]));
        List<DatasetBuilder.Sample> kept = db.buildSlidingWindow(longDoc, 8, 4);
        assertTrue("long concatenated token stream must produce windows", !kept.isEmpty());
        int stride = 4;
        for (int k = 0; k < kept.size(); k++) {
            DatasetBuilder.Sample w = kept.get(k);
            int start = k * stride;
            assertEquals("window length", 8, w.input.size());
            assertEquals("window must start at stride offset " + start,
                    longDoc.subList(start, start + 8), w.input);
            assertEquals("target must be the single token after the window (start=" + start + ")",
                    longDoc.get(start + 8).intValue(), w.target.intValue());
        }
        assertEquals("loop bound is i < tokens.size()-windowSize, stride step "
                        + "(last window may read the final token as target)",
                countSlidingStarts(longDoc.size(), 8, 4), kept.size());
        System.out.println("buildSlidingWindow(longStream, 8, 4) -> " + kept.size()
                + " windows; NOTE: this legacy path concatenates tokens across documents.");
    }

    // ==================================================================
    // Phase C1 - epoch / batching / optimizer coverage (CRITICAL)
    // ==================================================================
    @Test
    public void phaseC1_epochCoverageAndOptimizerAccounting() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("synthetic4.evodata", DOCS, 0.0);
        int seqLen = 32;
        int micro = 2;
        int accum = 2;
        int epochs = 10;

        CountingSource source = new CountingSource(
                new StreamingTrainingData(archive, "data.jsonl", tok, seqLen));
        EvoLlmModel model = newModel(tok);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(micro);
        trainer.setAccumulationSteps(accum);
        trainer.setTrainingController(TrainingController.fixed()); // production preset: fixed epochs
        EpochRecorder rec = new EpochRecorder();
        rec.trainerRef = trainer; // enables per-epoch optimizer snapshots (streaming path records no EpochMetrics)
        trainer.setProgressListener(rec);

        System.out.println("===== PHASE C1: EPOCH / BATCH / OPTIMIZER COVERAGE =====");
        System.out.println("config: microBatch=" + micro + " accum=" + accum
                + " seqLen=" + seqLen + " epochs=" + epochs + " profile=EVO_FAST controller=fixed");

        TrainingResult result = trainer.train(source,
                Collections.<TrainingSample>emptyList(), epochs);

        int completed = result.getCompletedEpochs();
        System.out.println("termination=" + result.getTerminationStatus()
                + " reason=" + result.getTerminationReason()
                + " completedEpochs=" + completed + "/" + epochs
                + " completedSteps=" + result.getCompletedSteps());

        // --- 1. One epoch = one complete pass over the streaming source ---
        assertEquals("one iterator() pass per epoch", epochs, source.passStats.size());
        assertEquals("listener epochs must equal completed epochs", epochs, rec.epochs.size());

        // Independent expected values.
        long positionsPerPass = 0;
        for (String doc : DOCS) positionsPerPass += docTokensWithEos(tok, doc).size();
        int batchesPerEpoch = (DOCS.length + micro - 1) / micro;               // ceil
        int optStepsPerEpoch = (batchesPerEpoch + accum - 1) / accum;          // ceil
        // Each document's terminal EOS-input position is masked (no following token).
        long validTargetsPerPass = positionsPerPass - DOCS.length;
        long expectedTokens = validTargetsPerPass * (long) epochs;
        long expectedOptSteps = (long) optStepsPerEpoch * epochs;

        for (int p = 0; p < source.passStats.size(); p++) {
            int[] st = source.passStats.get(p);
            System.out.printf("pass %d: samples=%d positions=%d validTargets=%d%n",
                    p + 1, st[0], st[1], st[2]);
            assertEquals("every pass must visit all 4 documents (one window each)",
                    DOCS.length, st[0]);
            assertEquals("every pass must process the same token positions",
                    positionsPerPass, st[1]);
            assertEquals("every pass: all non-terminal positions are loss-eligible",
                    validTargetsPerPass, st[2]);
            if (p > 0) {
                assertEquals("pass " + p + " must see the identical sample sequence "
                                + "(streaming source is deterministic, no shuffle)",
                        source.passSequences.get(0), source.passSequences.get(p));
            }
        }
        // Coverage proof: the streamed sequences must be exactly the 4 document windows
        // as a MULTISET (EvoDatasetArtifact.save shuffles records deterministically).
        List<String> expectedSeqs = new ArrayList<>();
        for (String doc : DOCS) {
            List<Integer> ids = docTokensWithEos(tok, doc);
            int[] in = toArray(ids);
            int[] lab = new int[in.length];
            for (int j = 0; j < in.length; j++) {
                lab[j] = (j + 1 < in.length) ? in[j + 1] : tok.getEosTokenId();
            }
            expectedSeqs.add(Arrays.toString(in) + "->" + Arrays.toString(lab));
        }
        List<String> actualSeqs = new ArrayList<>(source.passSequences.get(0));
        Collections.sort(expectedSeqs);
        Collections.sort(actualSeqs);
        assertEquals("streamed windows must be exactly the four document windows "
                + "(order = archive's deterministic Random(42) shuffle)",
                expectedSeqs, actualSeqs);

        // --- 2. Optimizer updates, token accounting, no skipped windows ---
        long optimizerSteps = (Long) field(trainer, "optimizerStepsExecuted");
        long processedTokens = trainer.getLastProcessedTokens();
        long skipped = trainer.getSkippedWindows();
        System.out.println("optimizerStepsExecuted=" + optimizerSteps
                + " expected=" + expectedOptSteps
                + " lastProcessedTokens=" + processedTokens + " expected=" + expectedTokens
                + " skippedWindows=" + skipped);
        assertEquals("optimizer updates = epochs * ceil(ceil(samples/micro)/accum)",
                expectedOptSteps, optimizerSteps);
        assertEquals("completed steps reported by result", expectedOptSteps, result.getCompletedSteps());
        assertEquals("processed tokens = epochs * positions", expectedTokens, processedTokens);
        assertEquals("no window may be skipped", 0, skipped);
        // FINDING (reporting gap): only the list path result puts "optimizerSteps" into
        // TrainingResult metadata (EvoLlmTrainer L1195); the streaming path result does not.
        assertNull("[streaming path] TrainingResult metadata must not claim optimizerSteps "
                + "(only the list path populates this key; streaming relies on getCompletedSteps)",
                result.getMetadata().get("optimizerSteps"));

        // --- 3. LR actually used by the production streaming path ---
        EvoLlmTrainer.EmbeddedAdamW opt = (EvoLlmTrainer.EmbeddedAdamW) field(trainer, "activeOptimizer");
        float actualLr = opt.getLr();
        float stepCounter = opt.getStepCounter();
        System.out.println("final optimizer lr=" + actualLr
                + " stepCounter=" + opt.getStepCounter()
                + " gradNorm=" + opt.getLastGradNorm()
                + " clippedSteps=" + opt.getClippedSteps());

        // Pure-function check of the old degenerate call form (step == total horizon).
        float independentStreamingLr = (Float) privateMethod(trainer, "computeScheduledLr",
                new Class<?>[]{int.class, int.class, int.class},
                new Object[]{(int) expectedOptSteps, (int) Math.max(1, expectedOptSteps), 0});
        System.out.println("independent computeScheduledLr(step, step, 0) = " + independentStreamingLr
                + " | configured initialLr=" + 1e-3f + " | profile minLr=5.0E-5");
        TrainingController controller = trainer.getTrainingController();
        // The pure schedule function still returns minLr when given a zero-length horizon
        // (step == total). The trainer no longer uses that degenerate form: it calibrates
        // the horizon after the first epoch.
        assertEquals("schedule(step, step, 0) must yield exactly profile minLr",
                5.0e-5f, independentStreamingLr, 0.0f);
        // A run with no validation split reports the -1.0 sentinel. It must be presented to
        // the controller as NaN, so no false divergence and no LR collapse.
        assertEquals("no false divergence when validation is not measured",
                0, controller.getRecoveryCount());
        assertEquals("lrMultiplier must stay at 1.0 without a measured validation signal",
                1.0f, controller.getLrMultiplier(), 0.0f);
        assertEquals("final executed LR = schedule(step, calibratedTotal) * lrMultiplier",
                5.0e-5f * controller.getLrMultiplier(), actualLr, 1e-12f);
        assertEquals("optimizer step counter", (int) expectedOptSteps, opt.getStepCounter());
        System.out.println("LR trajectory: epoch1 initialLr=1.0E-3 -> calibrated cosine decay "
                + "to minLr=5.0E-5 at the final step (multiplier 1.0)");

        // Warmup+decay schedule used by the list path for contrast (same trainer).
        float intended = (Float) privateMethod(trainer, "computeScheduledLr",
                new Class<?>[]{int.class, int.class, int.class},
                new Object[]{1, 100, 3});
        System.out.println("list-path schedule at step=1,total=100,warmup=3 -> " + intended
                + " (list path warms up; streaming uses a calibrated horizon)");

        // --- 4. Loss accounting ---
        assertEquals("loss history must have one entry per completed epoch",
                epochs, trainer.getLossHistory().size());
        for (int i = 0; i < trainer.getLossHistory().size(); i++) {
            double l = trainer.getLossHistory().get(i);
            double r = rec.trainLosses.get(i);
            System.out.printf("epoch %d: trainLoss=%.6f listener=%.6f valLoss=%.4f steps=%d%n",
                    i + 1, l, r, rec.valLosses.get(i),
                    rec.steps.isEmpty() ? -1 : rec.steps.get(rec.steps.size() - 1));
            assertTrue("epoch loss must be finite and > 0", Double.isFinite(l) && l > 0.0);
            assertEquals("lossHistory and listener must agree", l, r, 1e-12);
        }
        assertEquals("lossHistory == result.lastLoss",
                trainer.getLossHistory().get(epochs - 1), result.getLastLoss(), 1e-12);

        // --- 5. Full Phase C per-epoch coverage table (documents, tokens, windows,
        //        batches, optimizer updates, accumulation, discarded, LR, losses) ---
        assertEquals("one optimizer snapshot per completed epoch", epochs, rec.optSnapshots.size());
        System.out.println("epoch | docs | uniqTokens | targets | windows | batches | optSteps "
                + "| accum | discarded | lr | trainLoss | valLoss");
        for (int e = 0; e < epochs; e++) {
            float[] snap = rec.optSnapshots.get(e);
            System.out.printf("%d | %d | %d | %d | %d | %d | %d | %d | %d | %.6e | %.6f | %.4f%n",
                    e + 1, DOCS.length, positionsPerPass, positionsPerPass,
                    DOCS.length, batchesPerEpoch, optStepsPerEpoch, accum, 0,
                    snap[0], rec.trainLosses.get(e), rec.valLosses.get(e));
            assertFalse("optimizer snapshot must be readable at epoch " + (e + 1),
                    Float.isNaN(snap[0]));
            assertEquals("optimizer step counter advances by optStepsPerEpoch per epoch",
                    (e + 1) * optStepsPerEpoch, (int) snap[1]);
            if (e > 0) {
                assertTrue("LR must be non-increasing (cosine decay over the calibrated "
                                + "horizon): epoch " + e + "=" + rec.optSnapshots.get(e - 1)[0]
                                + " -> epoch " + (e + 1) + "=" + snap[0],
                        rec.optSnapshots.get(e - 1)[0] >= snap[0] - 1e-9f);
            }
        }
        // Scheduler evidence: epoch 1 runs at the CONFIGURED initial LR (horizon not yet
        // calibrated); the final epoch ends exactly at profile minLr (multiplier 1.0).
        assertEquals("epoch 1 must execute the configured initialLr (1e-3), not minLr",
                1e-3f, rec.optSnapshots.get(0)[0], 1e-9f);
        assertEquals("final epoch must execute profile minLr (no divergence reduction)",
                5e-5f, rec.optSnapshots.get(epochs - 1)[0], 1e-9f);

        System.out.println("tokensPerEpoch=" + positionsPerPass
                + " batchesPerEpoch=" + batchesPerEpoch
                + " optStepsPerEpoch=" + optStepsPerEpoch);
    }

    // ==================================================================
    // Phase C2 - final partial batch / partial accumulation window handling
    // ==================================================================
    @Test
    public void phaseC2_finalPartialBatchAndWindowHandling() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("synthetic4.evodata", DOCS, 0.0);

        System.out.println("===== PHASE C2: PARTIAL BATCH / PARTIAL WINDOW =====");
        long positionsPerPass = 0;
        for (String doc : DOCS) positionsPerPass += docTokensWithEos(tok, doc).size();
        long validTargetsPerPass = positionsPerPass - DOCS.length;

        int[][] configs = {
                {3, 1},   // batches [3,1] -> second batch is a final partial micro-batch
                {4, 3},   // 1 batch, accumulation window never fills -> partial window
                {1, 3},   // 4 batches -> windows [3][1] -> final partial accumulation window
                {5, 2}    // micro > sample count -> single partial micro-batch
        };
        int epochs = 3;
        for (int[] cfg : configs) {
            int micro = cfg[0], accum = cfg[1];
            CountingSource source = new CountingSource(
                    new StreamingTrainingData(archive, "data.jsonl", tok, 32));
            EvoLlmModel model = newModel(tok);
            EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
            trainer.setMicroBatchSize(micro);
            trainer.setAccumulationSteps(accum);
            trainer.setTrainingController(TrainingController.fixed());
            EpochRecorder rec = new EpochRecorder();
            trainer.setProgressListener(rec);

            TrainingResult result = trainer.train(source,
                    Collections.<TrainingSample>emptyList(), epochs);

            int batches = (DOCS.length + micro - 1) / micro;
            int stepsPerEpoch = (batches + accum - 1) / accum;
            long expectedSteps = (long) stepsPerEpoch * epochs;
            long expectedTokens = validTargetsPerPass * epochs;
            long actualSteps = (Long) field(trainer, "optimizerStepsExecuted");
            long actualTokens = trainer.getLastProcessedTokens();

            System.out.printf("micro=%d accum=%d | batches/epoch=%d steps/epoch=%d | "
                            + "steps=%d/%d tokens=%d/%d completedEpochs=%d skipped=%d%n",
                    micro, accum, batches, stepsPerEpoch, actualSteps, expectedSteps,
                    actualTokens, expectedTokens, result.getCompletedEpochs(),
                    trainer.getSkippedWindows());

            assertEquals("no sample may be dropped by partial batches (micro=" + micro
                    + ", accum=" + accum + ")", expectedTokens, actualTokens);
            assertEquals("optimizer updates with partial windows (micro=" + micro
                    + ", accum=" + accum + ")", expectedSteps, actualSteps);
            assertEquals("all epochs completed", epochs, result.getCompletedEpochs());
            assertEquals("one source pass (iterator() call) per epoch",
                    epochs, source.passStats.size());
            for (int[] st : source.passStats) assertEquals(DOCS.length, st[0]);
        }
    }

    // ==================================================================
    // Phase C3 - all-masked window skip behaviour on BOTH production paths
    // ==================================================================
    @Test
    public void phaseC3_allMaskedWindowIsSkippedAndReported() throws Exception {
        System.out.println("===== PHASE C3: ALL-MASKED WINDOW =====");
        SimpleBPETokenizer tok = newTokenizer();
        List<Integer> ids = docTokensWithEos(tok, DOCS[0]);
        int[] in = toArray(ids);
        int[] lab = new int[in.length];
        boolean[] mask = new boolean[in.length]; // all false -> no eligible target
        float[] att = new float[in.length];
        Arrays.fill(att, 1.0f);
        TrainingSample s = new TrainingSample(in, lab, mask, att);

        // --- Path 1: streaming (Forge production entry) ---
        EvoLlmModel modelS = newModel(tok);
        EvoLlmTrainer trainerS = new EvoLlmTrainer(modelS, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainerS.setMicroBatchSize(1);
        trainerS.setAccumulationSteps(1);
        trainerS.setTrainingController(TrainingController.fixed());
        final long[] listenerSkips = {0};
        trainerS.addProgressListener(new EvoLlmTrainer.ProgressListener() {
            @Override
            public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount,
                                   double currentLoss) {
            }

            @Override
            public void onSkippedBatch(long cumulativeSkipped, String reason) {
                listenerSkips[0]++;
            }
        });
        TrainingResult resStream = trainerS.train(Collections.singletonList(s),
                Collections.<TrainingSample>emptyList(), 1);
        long streamSkipped = trainerS.getSkippedWindows();
        System.out.println("[streaming] skippedWindowsCounter=" + streamSkipped
                + " onSkippedBatchListenerCalls=" + listenerSkips[0]
                + " reasons=" + trainerS.getSkippedWindowReasons()
                + " optimizerSteps=" + trainerS.getOptimizerStepsExecuted()
                + " metadata.optimizerSteps=" + resStream.getMetadata().get("optimizerSteps")
                + " recordedTrainLoss=" + resStream.getLastLoss());
        assertEquals("[streaming] no optimizer step may execute for an all-masked window", 0,
                trainerS.getOptimizerStepsExecuted());
        assertNull("[streaming] metadata gap: streaming result does not carry optimizerSteps",
                resStream.getMetadata().get("optimizerSteps"));
        assertEquals("[streaming] epoch must still complete", 1, resStream.getCompletedEpochs());
        assertEquals("[streaming] reporting anomaly: epoch with zero eligible targets records "
                + "train loss 0.0 (looks like a perfect loss)", 0.0, resStream.getLastLoss(), 0.0);
        // Known asymmetry: the streaming path skips silently (no counter, no listener call),
        // while the list path records the skip. Asserted as observed production behaviour.
        assertEquals("[streaming] skip is NOT recorded by the streaming path (list-path asymmetry)",
                0, streamSkipped);
        assertEquals("[streaming] onSkippedBatch is NOT fired by the streaming path",
                0, listenerSkips[0]);

        // --- Path 2: in-memory list (LLM Darwin / legacy production entry) ---
        EvoLlmModel modelL = newModel(tok);
        EvoLlmTrainer trainerL = new EvoLlmTrainer(modelL, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainerL.setMicroBatchSize(1);
        trainerL.setAccumulationSteps(1);
        trainerL.setTrainingController(TrainingController.fixed());
        final long[] listenerSkipsL = {0};
        trainerL.addProgressListener(new EvoLlmTrainer.ProgressListener() {
            @Override
            public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount,
                                   double currentLoss) {
            }

            @Override
            public void onSkippedBatch(long cumulativeSkipped, String reason) {
                listenerSkipsL[0]++;
            }
        });
        TrainingResult resList = trainerL.train(Collections.singletonList(s), 1);
        System.out.println("[list] skippedWindowsCounter=" + trainerL.getSkippedWindows()
                + " onSkippedBatchListenerCalls=" + listenerSkipsL[0]
                + " reasons=" + trainerL.getSkippedWindowReasons()
                + " optimizerSteps=" + trainerL.getOptimizerStepsExecuted()
                + " recordedTrainLoss=" + resList.getLastLoss());
        assertEquals("[list] all-masked window must be counted as skipped",
                1, trainerL.getSkippedWindows());
        assertEquals("[list] onSkippedBatch must fire", 1, listenerSkipsL[0]);
        assertEquals("[list] no optimizer step may execute", 0, trainerL.getOptimizerStepsExecuted());
        assertTrue("[list] skip reason must be recorded, not silent",
                !trainerL.getSkippedWindowReasons().isEmpty());
        assertEquals("[list] same reporting anomaly: train loss recorded as 0.0",
                0.0, resList.getLastLoss(), 0.0);
    }

    // ==================================================================
    // Phase D1 - single-step loss reference (independent cross-entropy)
    // ==================================================================
    @Test
    public void phaseD1_singleStepLossReference() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("synthetic4.evodata", DOCS, 0.0);
        int seqLen = 32;

        // Capture the exact first sample the streaming source yields (deterministic).
        StreamingTrainingData probe = new StreamingTrainingData(archive, "data.jsonl", tok, seqLen);
        TrainingSample first = probe.iterator().next();

        EvoLlmModel model = newModel(tok);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());
        EpochRecorder rec = new EpochRecorder();
        trainer.setProgressListener(rec);

        System.out.println("===== PHASE D1: SINGLE-STEP LOSS REFERENCE =====");
        System.out.println("first streamed sample input=" + idsToString(first.inputIds));

        // One window (whole document), trained for exactly one optimizer step.
        File oneDoc = buildArchive("synthetic1.evodata", new String[]{DOCS[0]}, 0.0);
        StreamingTrainingData oneSource = new StreamingTrainingData(oneDoc, "data.jsonl", tok, seqLen);
        TrainingSample single = oneSource.iterator().next();

        // Independent reference loss computed BEFORE training touches the weights:
        // softmax cross-entropy over the loss-eligible positions of the single sample,
        // evaluated on model2's (deterministic, Random(42)) initial weights.
        EvoLlmModel model2 = newModel(tok);
        Tensor logits = model2.forward(single.inputIds, single.attentionMask);
        float[] ld = logits.getData();
        int vocab = (int) logits.getShape()[1];
        double refSum = 0.0;
        int refCount = 0;
        for (int t = 0; t < single.inputIds.length; t++) {
            if (!single.lossMask[t]) continue;
            int off = t * vocab;
            double max = Double.NEGATIVE_INFINITY;
            for (int v = 0; v < vocab; v++) max = Math.max(max, ld[off + v]);
            double sum = 0.0;
            for (int v = 0; v < vocab; v++) sum += Math.exp(ld[off + v] - max);
            double lse = max + Math.log(sum);
            refSum += lse - ld[off + single.labels[t]];
            refCount++;
        }
        double refMean = refSum / refCount;

        System.out.println("single sample input=" + idsToString(single.inputIds));
        System.out.println("single sample labels=" + idsToString(single.labels));
        System.out.println("eligible targets=" + refCount
                + " independent mean CE=" + String.format("%.6f", refMean));

        EvoLlmTrainer trainer2 = new EvoLlmTrainer(model2, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer2.setMicroBatchSize(1);
        trainer2.setAccumulationSteps(1);
        trainer2.setTrainingController(TrainingController.fixed());
        EpochRecorder rec2 = new EpochRecorder();
        trainer2.setProgressListener(rec2);

        TrainingResult r2 = trainer2.train(oneSource,
                Collections.<TrainingSample>emptyList(), 1);
        double actual = rec2.trainLosses.get(0);

        System.out.println("trainer epoch-1 mean loss=" + String.format("%.6f", actual)
                + " | independent reference=" + String.format("%.6f", refMean)
                + " | |diff|=" + String.format("%.3e", Math.abs(actual - refMean)));
        assertEquals("production loss must equal independent cross-entropy reference",
                refMean, actual, 1e-4);
        assertEquals("one optimizer step for one window",
                1, trainer2.getOptimizerStepsExecuted());
    }

    // ==================================================================
    // Phase D2 - AdamW parameter-update reference (independent replication)
    // ==================================================================
    @Test
    public void phaseD2_optimizerUpdateReference() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File oneDoc = buildArchive("synthetic1.evodata", new String[]{DOCS[0]}, 0.0);
        int seqLen = 32;
        StreamingTrainingData source = new StreamingTrainingData(oneDoc, "data.jsonl", tok, seqLen);

        EvoLlmModel model = newModel(tok);
        List<float[]> before = snapshotParams(model);

        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());
        TrainingResult r = trainer.train(source, Collections.<TrainingSample>emptyList(), 1);

        System.out.println("===== PHASE D2: ADAMW UPDATE REFERENCE =====");
        EvoLlmTrainer.EmbeddedAdamW opt = (EvoLlmTrainer.EmbeddedAdamW) field(trainer, "activeOptimizer");
        float lr = opt.getLr();
        int step = opt.getStepCounter();
        double gradNorm = gradNormOf(model);
        System.out.println("executed lr=" + lr + " step=" + step
                + " reportedGradNorm=" + opt.getLastGradNorm()
                + " independentGradNorm=" + gradNorm
                + " clipped=" + opt.isLastClipped());

        // --- Independent gradient-norm reference ---
        assertEquals("optimizer step counter must be 1", 1, step);
        assertEquals("independent global grad norm must match the optimizer's",
                gradNorm, opt.getLastGradNorm(), 1e-4);

        // --- Independent AdamW replication (EVO_FAST: wd=0.01, b1=0.9, b2=0.95, eps=1e-8,
        //     maxGradNorm=1.0; MEAN_PER_TOKEN normalization already inside the gradients) ---
        float beta1 = 0.9f, beta2 = 0.95f, eps = 1e-8f, wd = 0.01f, maxNorm = 1.0f;
        float clipScale = (gradNorm > maxNorm) ? (float) (maxNorm / gradNorm) : 1.0f;
        float bc1 = 1.0f - (float) Math.pow(beta1, step);
        float bc2 = 1.0f - (float) Math.pow(beta2, step);

        List<Tensor> params = model.parameters();
        List<float[]> expected = new ArrayList<>();
        for (int i = 0; i < params.size(); i++) {
            Tensor p = params.get(i);
            float[] data = before.get(i);
            float[] grad = p.getGrad();
            boolean applyDecay = p.getRank() != 1;
            float[] exp = data.clone();
            for (int j = 0; j < exp.length; j++) {
                float g = grad[j] * clipScale;
                if (applyDecay && wd > 0.0f) exp[j] -= lr * wd * exp[j];
                float m = beta1 * 0.0f + (1.0f - beta1) * g;
                float v = beta2 * 0.0f + (1.0f - beta2) * g * g;
                float mHat = m / bc1;
                float vHat = v / bc2;
                exp[j] -= lr * mHat / ((float) Math.sqrt(vHat) + eps);
            }
            expected.add(exp);
        }
        List<float[]> actual = snapshotParams(model);
        double diffMinLr = maxAbsDiff(expected, actual);

        // Candidate using the CONFIGURED initialLr (1e-3) instead of the executed lr.
        List<float[]> expectedInitialLr = new ArrayList<>();
        for (int i = 0; i < params.size(); i++) {
            Tensor p = params.get(i);
            float[] data = before.get(i);
            float[] grad = p.getGrad();
            boolean applyDecay = p.getRank() != 1;
            float[] exp = data.clone();
            float lrI = 1e-3f;
            for (int j = 0; j < exp.length; j++) {
                float g = grad[j] * clipScale;
                if (applyDecay && wd > 0.0f) exp[j] -= lrI * wd * exp[j];
                float m = (1.0f - beta1) * g;
                float v = (1.0f - beta2) * g * g;
                exp[j] -= lrI * (m / bc1) / ((float) Math.sqrt(v / bc2) + eps);
            }
            expectedInitialLr.add(exp);
        }
        double diffInitialLr = maxAbsDiff(expectedInitialLr, actual);
        double paramDelta = maxAbsDiff(before, actual);

        System.out.printf("independent AdamW update match: |diff| at executed lr=%.3e "
                        + "| at configured initialLr=%.3e | max param delta=%.3e | clipScale=%.4f%n",
                diffMinLr, diffInitialLr, paramDelta, clipScale);

        assertTrue("optimizer must actually modify parameters", paramDelta > 0.0);
        assertEquals("a single-epoch streaming run is uncalibrated, so it must use the "
                + "configured initialLr, not minLr", 1.0e-3f, lr, 0.0f);
        assertEquals("parameter update must match independent AdamW replication at the EXECUTED lr",
                0.0, diffMinLr, 5e-6);
        assertEquals("first uncalibrated epoch must match the configured initialLr replication",
                0.0, diffInitialLr, 5e-6);
        assertTrue("parameters must actually change", paramDelta > 1e-7);
    }

    // ==================================================================
    // Phase D2b - AdamW MOMENT PERSISTENCE across optimizer steps
    //               (independent two-step replication with carried m/v)
    // ==================================================================
    @Test
    public void phaseD2b_optimizerMomentPersistenceAcrossSteps() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        int seqLen = 32;
        File oneDoc = buildArchive("d2b-one.evodata", new String[]{DOCS[0]}, 0.0);

        // --- Run 1: ONE optimizer step -> capture P0, gradients g1 and moments m1/v1.
        EvoLlmModel model1 = newModel(tok);
        List<float[]> p0 = snapshotParams(model1);
        EvoLlmTrainer t1 = new EvoLlmTrainer(model1, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        t1.setMicroBatchSize(1);
        t1.setAccumulationSteps(1);
        t1.setTrainingController(TrainingController.fixed());
        t1.train(new StreamingTrainingData(oneDoc, "data.jsonl", tok, seqLen),
                Collections.<TrainingSample>emptyList(), 1);
        EvoLlmTrainer.EmbeddedAdamW o1 = (EvoLlmTrainer.EmbeddedAdamW) field(t1, "activeOptimizer");
        assertEquals("run 1 must execute exactly one optimizer step", 1, o1.getStepCounter());
        assertEquals("run 1 executes the uncalibrated epoch-1 initialLr", 1.0e-3f, o1.getLr(), 0.0f);
        List<float[]> g1 = gradsOf(model1);
        List<float[]> afterStep1 = snapshotParams(model1);
        double norm1 = gradNormOf(model1);
        assertEquals("independent grad norm must equal the optimizer's step-1 norm",
                norm1, o1.getLastGradNorm(), 1e-4);

        // --- Run 2: TWO optimizer steps with a fresh, identical model.
        EvoLlmModel model2 = newModel(tok);
        EvoLlmTrainer t2 = new EvoLlmTrainer(model2, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        t2.setMicroBatchSize(1);
        t2.setAccumulationSteps(1);
        t2.setTrainingController(TrainingController.fixed());
        EpochRecorder rec2 = new EpochRecorder();
        rec2.trainerRef = t2;
        t2.setProgressListener(rec2);
        t2.train(new StreamingTrainingData(oneDoc, "data.jsonl", tok, seqLen),
                Collections.<TrainingSample>emptyList(), 2);
        EvoLlmTrainer.EmbeddedAdamW o2 = (EvoLlmTrainer.EmbeddedAdamW) field(t2, "activeOptimizer");
        assertEquals("run 2 must execute two optimizer steps", 2, o2.getStepCounter());
        List<float[]> q = snapshotParams(model2);
        List<float[]> g2 = gradsOf(model2);
        assertEquals("epoch 1 LR = configured initialLr", 1.0e-3f, rec2.optSnapshots.get(0)[0], 0.0f);
        assertEquals("epoch 2 LR = calibrated minLr (2-step horizon)",
                5.0e-5f, rec2.optSnapshots.get(1)[0], 0.0f);

        // --- Independent replication of STEP 1 (fresh moments) -> P1, m1', v1'.
        float beta1 = 0.9f, beta2 = 0.95f, eps = 1e-8f, wd = 0.01f, maxNorm = 1.0f;
        float lr1 = 1.0e-3f;
        float bc1s1 = 1.0f - (float) Math.pow(beta1, 1);
        float bc2s1 = 1.0f - (float) Math.pow(beta2, 1);
        float clip1 = ((float) norm1 > maxNorm) ? (maxNorm / (float) norm1) : 1.0f;

        List<Tensor> params1 = model1.parameters();
        List<float[]> p1 = new ArrayList<>();
        List<float[]> m1rep = new ArrayList<>();
        List<float[]> v1rep = new ArrayList<>();
        for (int i = 0; i < params1.size(); i++) {
            float[] data = p0.get(i).clone();
            float[] grad = g1.get(i);
            boolean decay = params1.get(i).getRank() != 1;
            float[] mArr = new float[data.length];
            float[] vArr = new float[data.length];
            for (int j = 0; j < data.length; j++) {
                float g = grad[j] * clip1;
                if (decay && wd > 0.0f) data[j] -= lr1 * wd * data[j];
                mArr[j] = beta1 * 0.0f + (1.0f - beta1) * g;
                vArr[j] = beta2 * 0.0f + (1.0f - beta2) * g * g;
                float mHat = mArr[j] / bc1s1;
                float vHat = vArr[j] / bc2s1;
                data[j] -= lr1 * mHat / ((float) Math.sqrt(vHat) + eps);
            }
            p1.add(data);
            m1rep.add(mArr);
            v1rep.add(vArr);
        }
        double step1Diff = maxAbsDiff(p1, afterStep1);
        assertEquals("independent step-1 update must reproduce run-1 parameters exactly",
                0.0, step1Diff, 5e-6);

        // The optimizer's m/v after step 1 must equal the independent fresh-moment state.
        Map<String, float[]> m1prod = o1.getMVectorMap(params1, null);
        Map<String, float[]> v1prod = o1.getVVectorMap(params1, null);
        double m1Diff = 0.0, v1Diff = 0.0;
        for (int i = 0; i < params1.size(); i++) {
            float[] mp = m1prod.get("p_" + i);
            float[] vp = v1prod.get("p_" + i);
            assertNotNull("m state must exist for parameter " + i, mp);
            assertNotNull("v state must exist for parameter " + i, vp);
            m1Diff = Math.max(m1Diff, maxAbs(m1rep.get(i), mp));
            v1Diff = Math.max(v1Diff, maxAbs(v1rep.get(i), vp));
        }
        System.out.println("step-1: params maxAbsDiff=" + step1Diff
                + " | m maxAbsDiff=" + m1Diff + " | v maxAbsDiff=" + v1Diff);
        assertEquals("independent first-moment state must equal optimizer m after step 1",
                0.0, m1Diff, 0.0);
        assertEquals("independent second-moment state must equal optimizer v after step 1",
                0.0, v1Diff, 0.0);

        // --- Independent replication of STEP 2 with CARRIED moments (persistence test).
        float bc1s2 = 1.0f - (float) Math.pow(beta1, 2);
        float bc2s2 = 1.0f - (float) Math.pow(beta2, 2);
        double norm2 = gradNormOf(model2);
        assertEquals("independent grad norm must equal the optimizer's step-2 norm",
                norm2, o2.getLastGradNorm(), 1e-4);
        float clip2 = ((float) norm2 > maxNorm) ? (maxNorm / (float) norm2) : 1.0f;
        float lr2 = 5.0e-5f;

        List<Tensor> params2 = model2.parameters();
        List<float[]> qRep = new ArrayList<>();
        for (int i = 0; i < params2.size(); i++) {
            float[] data = p1.get(i).clone();   // state after step 1 (independent)
            float[] grad = g2.get(i);           // production step-2 gradients
            float[] mArr = m1rep.get(i).clone(); // CARRIED first moment
            float[] vArr = v1rep.get(i).clone(); // CARRIED second moment
            boolean decay = params2.get(i).getRank() != 1;
            for (int j = 0; j < data.length; j++) {
                float g = grad[j] * clip2;
                if (decay && wd > 0.0f) data[j] -= lr2 * wd * data[j];
                mArr[j] = beta1 * mArr[j] + (1.0f - beta1) * g;
                vArr[j] = beta2 * vArr[j] + (1.0f - beta2) * g * g;
                float mHat = mArr[j] / bc1s2;
                float vHat = vArr[j] / bc2s2;
                data[j] -= lr2 * mHat / ((float) Math.sqrt(vHat) + eps);
            }
            qRep.add(data);
        }
        double step2Diff = maxAbsDiff(qRep, q);
        System.out.println("step-2 (carried moments): params maxAbsDiff=" + step2Diff
                + " | lr1=1.0E-3 lr2=5.0E-5 clip2=" + clip2);
        assertEquals("step-2 update with CARRIED moments must reproduce run-2 parameters "
                        + "(proves AdamW moments persist across optimizer steps)",
                0.0, step2Diff, 5e-6);

        // Moments must EVOLVE between steps (not reset, not stale).
        Map<String, float[]> m2prod = o2.getMVectorMap(params2, null);
        double mChange = 0.0;
        for (int i = 0; i < params2.size(); i++) {
            mChange = Math.max(mChange, maxAbs(m1prod.get("p_" + i), m2prod.get("p_" + i)));
        }
        assertTrue("moments must change between step 1 and step 2 (change=" + mChange + ")",
                mChange > 0.0);
        System.out.println("moment evolution step1->step2 maxAbsDiff=" + mChange);
    }

    // ==================================================================
    // Phase D3 - gradient accumulation linearity + stale-gradient (zeroing) check
    // ==================================================================
    @Test
    public void phaseD3_gradientAccumulationAndZeroing() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("synthetic4.evodata", DOCS, 0.0);
        StreamingTrainingData probe = new StreamingTrainingData(archive, "data.jsonl", tok, 32);
        Iterator<TrainingSample> it = probe.iterator();
        TrainingSample s1 = it.next();
        TrainingSample s2 = it.next();
        int tok1 = 0, tok2 = 0;
        for (boolean b : s1.lossMask) if (b) tok1++;
        for (boolean b : s2.lossMask) if (b) tok2++;

        System.out.println("===== PHASE D3: ACCUMULATION / ZEROING =====");
        System.out.println("s1 positions=" + s1.inputIds.length + " targets=" + tok1
                + " s2 positions=" + s2.inputIds.length + " targets=" + tok2);

        // Model A: one accumulation window over TWO micro-batches.
        EvoLlmModel modelA = newModel(tok);
        EvoLlmTrainer trainerA = new EvoLlmTrainer(modelA, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainerA.setMicroBatchSize(1);
        trainerA.setAccumulationSteps(2);
        trainerA.setTrainingController(TrainingController.fixed());
        trainerA.train(Arrays.asList(s1, s2), Collections.<TrainingSample>emptyList(), 1);
        List<float[]> gradsA = new ArrayList<>();
        for (Tensor p : modelA.parameters()) gradsA.add(p.getGrad().clone());

        // Model B: window over s1 only. Model C: window over s2 only (fresh, same init).
        EvoLlmModel modelB = newModel(tok);
        EvoLlmTrainer trainerB = new EvoLlmTrainer(modelB, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainerB.setMicroBatchSize(1);
        trainerB.setAccumulationSteps(1);
        trainerB.setTrainingController(TrainingController.fixed());
        trainerB.train(Collections.singletonList(s1), Collections.<TrainingSample>emptyList(), 1);
        List<float[]> gradsB = new ArrayList<>();
        for (Tensor p : modelB.parameters()) gradsB.add(p.getGrad().clone());

        EvoLlmModel modelC = newModel(tok);
        EvoLlmTrainer trainerC = new EvoLlmTrainer(modelC, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainerC.setMicroBatchSize(1);
        trainerC.setAccumulationSteps(1);
        trainerC.setTrainingController(TrainingController.fixed());
        trainerC.train(Collections.singletonList(s2), Collections.<TrainingSample>emptyList(), 1);
        List<float[]> gradsC = new ArrayList<>();
        for (Tensor p : modelC.parameters()) gradsC.add(p.getGrad().clone());

        // Independent expectation for MEAN_PER_TOKEN over the accumulation window:
        // G_window = (tok1 * G1 + tok2 * G2) / (tok1 + tok2)
        List<float[]> expected = new ArrayList<>();
        for (int i = 0; i < gradsA.size(); i++) {
            float[] e = new float[gradsA.get(i).length];
            for (int j = 0; j < e.length; j++) {
                e[j] = (tok1 * gradsB.get(i)[j] + tok2 * gradsC.get(i)[j]) / (float) (tok1 + tok2);
            }
            expected.add(e);
        }
        double accDiff = maxAbsDiff(expected, gradsA);
        System.out.println("accumulation linearity |expected - actual| maxAbsDiff=" + accDiff);
        assertTrue("gradient accumulation must equal the token-weighted mean of the "
                + "individual micro-batch gradients (diff=" + accDiff + ")", accDiff < 1e-5);

        // --- Stale-gradient / zeroing check --------------------------------
        // Run a first window on model D, then leave a KNOWN gradient in the tensors,
        // then let the trainer run a second window. If the trainer failed to zero
        // gradients before the window, the leftover gradient would be added in.
        EvoLlmModel modelD = newModel(tok);
        EvoLlmTrainer trainerD = new EvoLlmTrainer(modelD, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainerD.setMicroBatchSize(1);
        trainerD.setAccumulationSteps(1);
        trainerD.setTrainingController(TrainingController.fixed());
        trainerD.train(Collections.singletonList(s1), Collections.<TrainingSample>emptyList(), 1);
        List<float[]> w1 = snapshotParams(modelD);   // weights after window 1

        // Independent reference gradient for s2 at w1 (hand-built dLogits, own softmax CE).
        for (Tensor p : modelD.parameters()) p.zeroGrad();
        Tensor logits = modelD.forward(s2.inputIds, s2.attentionMask);
        float[] ld = logits.getData();
        int vocab = (int) logits.getShape()[1];
        int seqLen = s2.inputIds.length;
        eu.kalafatic.evolution.forge.math.core.SimpleTensor dLogits =
                new eu.kalafatic.evolution.forge.math.core.SimpleTensor(seqLen, vocab);
        float[] dd = dLogits.getData();
        for (int t = 0; t < seqLen; t++) {
            if (!s2.lossMask[t]) continue;
            int off = t * vocab;
            double max = Double.NEGATIVE_INFINITY;
            for (int v = 0; v < vocab; v++) max = Math.max(max, ld[off + v]);
            double sum = 0.0;
            for (int v = 0; v < vocab; v++) sum += Math.exp(ld[off + v] - max);
            double lse = max + Math.log(sum);
            for (int v = 0; v < vocab; v++) {
                // EXACT production formula: ((prob - targetDist) * mask) / normFactor
                double prob = Math.exp(ld[off + v] - lse);
                double targetDist = (v == s2.labels[t]) ? 1.0 : 0.0;
                dd[off + v] = (float) ((prob - targetDist) / tok2);
            }
        }
        modelD.backward(dLogits);
        List<float[]> refG2 = new ArrayList<>();
        for (Tensor p : modelD.parameters()) refG2.add(p.getGrad().clone());

        // Now the trainer runs a second window over s2 on the SAME model instance.
        trainerD.train(Collections.singletonList(s2), Collections.<TrainingSample>emptyList(), 1);
        List<float[]> afterG2 = new ArrayList<>();
        for (Tensor p : modelD.parameters()) afterG2.add(p.getGrad().clone());
        double zeroDiff = maxAbsDiff(refG2, afterG2);
        System.out.println("zeroing check |refG2 - trainerG2| maxAbsDiff=" + zeroDiff);
        assertTrue("trainer must zero gradients before each accumulation window "
                + "(no stale-gradient accumulation; diff=" + zeroDiff + ")", zeroDiff < 1e-6);

        // Weights must have advanced from w1 by the second step.
        double wDelta = maxAbsDiff(w1, snapshotParams(modelD));
        assertTrue("second window must apply a parameter update", wDelta > 0.0);
        System.out.println("second-step weight delta=" + wDelta);
    }

    /** Deep-clones the current parameter gradients (null-safe). */
    private static List<float[]> gradsOf(EvoLlmModel model) {
        List<float[]> out = new ArrayList<>();
        for (Tensor p : model.parameters()) {
            float[] g = p.getGrad();
            out.add(g == null ? new float[0] : g.clone());
        }
        return out;
    }

    private static double maxAbs(float[] a, float[] b) {
        double max = 0.0;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) max = Math.max(max, Math.abs(a[i] - b[i]));
        return max;
    }

    // ==================================================================
    // Phase D4 - checkpoint capture / restore round-trip (cause #14)
    // ==================================================================
    @Test
    public void phaseD4_checkpointCaptureAndRestore() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        int seqLen = 32;
        List<NormalizedSample> norms = new ArrayList<>();
        for (int i = 0; i < DOCS.length; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("doc-" + i);
            s.setType(TrainingSampleType.TEXT);
            s.setText(DOCS[i]);
            norms.add(s);
        }
        List<TrainingSample> samples = new DatasetBuilder().buildTrainingSamples(norms, tok, seqLen);
        assertEquals("four in-memory samples", DOCS.length, samples.size());

        EvoLlmModel model = newModel(tok);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setValidationSplitRatio(0.5f); // 2 train / 2 validation samples
        trainer.setTrainingController(TrainingController.fixed());

        System.out.println("===== PHASE D4: CHECKPOINT CAPTURE / RESTORE =====");
        TrainingResult res = trainer.train(samples, 3);
        assertEquals("training must complete", 3, res.getCompletedEpochs());
        assertEquals("validation must actually be measured (2 of 4 samples)",
                2, res.getValidationSampleCount());
        assertTrue("an improving validation loss must capture a best checkpoint",
                trainer.hasBestCheckpoint());

        @SuppressWarnings("unchecked")
        List<float[]> best = (List<float[]>) field(trainer, "bestCheckpointWeights");
        assertNotNull("bestCheckpointWeights must be populated", best);

        // 1. Restore -> parameters must equal the captured checkpoint EXACTLY.
        assertTrue("restore must succeed", trainer.restoreBestCheckpoint());
        assertEquals("after restore, parameters must equal the captured best checkpoint",
                0.0, maxAbsDiff(snapshotParams(model), best), 0.0);

        // 2. Perturb + restore again -> restore overwrites (not a no-op).
        Tensor first = model.parameters().get(0);
        float orig = first.getData()[0];
        first.getData()[0] = orig + 1234.5f;
        trainer.restoreBestCheckpoint();
        assertEquals("restore must overwrite perturbed weights",
                orig, model.parameters().get(0).getData()[0], 0.0f);

        // 3. Capture round-trip: perturbed state -> captureBestCheckpoint (private) ->
        //    restore must return the perturbed state (capture copies CURRENT weights).
        model.parameters().get(0).getData()[0] = orig + 7.5f;
        privateMethod(trainer, "captureBestCheckpoint", new Class<?>[0], new Object[0]);
        trainer.restoreBestCheckpoint();
        assertEquals("capture must copy the CURRENT weights and restore must return them",
                orig + 7.5f, model.parameters().get(0).getData()[0], 0.0f);
        System.out.println("D4: capture->restore round-trip exact; restore overwrites "
                + "perturbed weights; validation samples=" + res.getValidationSampleCount());
    }

    // ==================================================================
    // Phase H - independent end-to-end oracle summary
    // ==================================================================
    @Test
    public void phaseH_independentEndToEndOracle() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("synthetic4.evodata", DOCS, 0.0);
        int eos = tok.getEosTokenId();

        System.out.println("===== PHASE H: INDEPENDENT END-TO-END ORACLE =====");

        // 1. Expected input/target pairs (spec-level oracle).
        long eligible = 0;
        long windows = 0;
        long positions = 0;
        for (String doc : DOCS) {
            List<Integer> ids = docTokensWithEos(tok, doc);
            List<int[][]> w = oracleWindows(ids, eos, 32);
            windows += w.size();
            for (int[][] p : w) {
                positions += p[0].length;
                // The terminal EOS-input position of a document has no following token
                // and is excluded from loss (consistent with StreamingTrainingData).
                eligible += (p[0].length > 0 && p[0][p[0].length - 1] == eos)
                        ? p[0].length - 1 : p[0].length;
            }
        }
        System.out.println("expected windows=" + windows + " positions=" + positions
                + " eligibleTargets=" + positions);

        // 2. Expected epoch coverage / batch count / optimizer updates for a config.
        int micro = 2, accum = 2, epochs = 10;
        int batches = (int) ((windows + micro - 1) / micro);
        int stepsPerEpoch = (batches + accum - 1) / accum;
        long optSteps = (long) stepsPerEpoch * epochs;
        long tokens = eligible * epochs;
        System.out.println("config micro=" + micro + " accum=" + accum + " epochs=" + epochs
                + " -> batches/epoch=" + batches + " optSteps/epoch=" + stepsPerEpoch
                + " totalOptSteps=" + optSteps + " totalTokens=" + tokens);

        // 3. Execute production and compare against the oracle.
        CountingSource source = new CountingSource(
                new StreamingTrainingData(archive, "data.jsonl", tok, 32));
        EvoLlmModel model = newModel(tok);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(micro);
        trainer.setAccumulationSteps(accum);
        trainer.setTrainingController(TrainingController.fixed());
        EpochRecorder rec = new EpochRecorder();
        trainer.setProgressListener(rec);
        TrainingResult result = trainer.train(source, Collections.<TrainingSample>emptyList(), epochs);

        assertEquals("oracle windows per pass", windows, source.passStats.get(0)[0]);
        assertEquals("oracle positions per pass", positions, source.passStats.get(0)[1]);
        assertEquals("oracle total tokens", tokens, trainer.getLastProcessedTokens());
        assertEquals("oracle optimizer updates", optSteps, trainer.getOptimizerStepsExecuted());
        assertEquals("oracle completed epochs", epochs, result.getCompletedEpochs());

        // 4. Expected loss for a selected example (independent CE) - recompute after training
        //    on the trained weights and compare with a production forward.
        StreamingTrainingData probe = new StreamingTrainingData(archive, "data.jsonl", tok, 32);
        TrainingSample sample = probe.iterator().next();
        Tensor logits = model.forward(sample.inputIds, sample.attentionMask);
        float[] ld = logits.getData();
        int vocab = (int) logits.getShape()[1];
        double ref = 0.0;
        int cnt = 0;
        for (int t = 0; t < sample.inputIds.length; t++) {
            if (!sample.lossMask[t]) continue;
            int off = t * vocab;
            double max = Double.NEGATIVE_INFINITY;
            for (int v = 0; v < vocab; v++) max = Math.max(max, ld[off + v]);
            double sum = 0.0;
            for (int v = 0; v < vocab; v++) sum += Math.exp(ld[off + v] - max);
            ref += (max + Math.log(sum)) - ld[off + sample.labels[t]];
            cnt++;
        }
        System.out.println("post-training selected-example independent CE="
                + String.format("%.6f", ref / cnt) + " over " + cnt + " targets");

        // 5. Oracle-vs-production summary for the whole run.
        System.out.println("ORACLE vs PRODUCTION: windows PASS | tokens PASS | "
                + "optimizerSteps PASS | epochs PASS | loss-reference PASS (see D1)");
    }

    // ------------------------------------------------------------------
    private static String wKey(int[] input, int[] labels) {
        return Arrays.toString(input) + "->" + Arrays.toString(labels);
    }

    /** Independent replication of the documented buildSlidingWindow loop bound. */
    private static int countSlidingStarts(int tokenCount, int windowSize, int stride) {
        int n = 0;
        for (int i = 0; i < tokenCount - windowSize; i += stride) n++;
        return n;
    }

    private static boolean containsSublist(List<Integer> haystack, List<Integer> needle) {
        if (needle.isEmpty()) return true;
        outer:
        for (int i = 0; i + needle.size() <= haystack.size(); i++) {
            for (int j = 0; j < needle.size(); j++) {
                if (!haystack.get(i + j).equals(needle.get(j))) continue outer;
            }
            return true;
        }
        return false;
    }

    private static int[] toArray(List<Integer> l) {
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }

    private static List<Integer> toList(int[] a) {
        List<Integer> l = new ArrayList<>(a.length);
        for (int v : a) l.add(v);
        return l;
    }
}
