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
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.KVCache;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * INDEPENDENT ADVERSARIAL AUDIT - Phases E, F and G on the fixed 4-document synthetic
 * dataset ("The sun is hot." / "Water is cold." / "The sky is blue." / "Grass is green.").
 *
 *   E - controlled learning experiments (E1 one document, E2 four documents,
 *       E2 list-path comparison, E3 determinism repeat)
 *   F - inference/generation: greedy first, teacher-forced top-1/top-5, full-document
 *       reproduction, engine-vs-independent consistency, KV-cache vs full forward
 *   G - position/epoch diagnostics: causal isolation, KV position offsets,
 *       windowed position restart and left-context dependence
 *
 * The production path exercised is EvoDatasetArtifact -> StreamingTrainingData ->
 * EvoLlmTrainer.train(Iterable, Iterable, epochs) (the ForgeOrchestrator entry), plus the
 * list overload train(List, epochs) for comparison. No production source is modified.
 * The independent oracles (top-k, argmax, greedy rollout, CE) never call audited
 * production helper methods.
 */
public class SyntheticLearningAndGenerationAuditTest {

    static final String[] DOCS = {
            "The sun is hot.",
            "Water is cold.",
            "The sky is blue.",
            "Grass is green."
    };
    static final String[] PROMPTS = {"The sun is", "Water is", "The sky is", "Grass is"};
    static final String CORPUS = String.join("\n", DOCS);

    // Bounded deterministic CPU configuration (tiny model, no GPU).
    static final int VOCAB_TARGET = 64;
    static final int D_MODEL = 32;
    static final int HEADS = 2;
    static final int BLOCKS = 1;
    static final int DFF = 128;
    static final int MAX_SEQ_LEN = 64;
    static final int SEQ_LEN = 32;

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    // ------------------------------------------------------------------
    // Helpers (mirror the production test patterns; independent oracles)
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

    static final class EpochRecorder implements EvoLlmTrainer.ProgressListener {
        final List<Integer> epochs = new ArrayList<>();
        final List<Double> trainLosses = new ArrayList<>();
        final List<Integer> steps = new ArrayList<>();
        /** Rolling FNV-style hash of the (epoch, step, loss) event sequence = batch order. */
        long metricsHash = 1469598103934665603L;

        @Override
        public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamplesCount, double currentLoss) {
        }

        @Override
        public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                      long processedTokens, long totalTokens,
                                      double tokensPerSec, double stepsPerSec,
                                      double estimatedRemainingSeconds, double currentLoss,
                                      double learningRate) {
            steps.add(currentStep);
            metricsHash ^= ((long) epoch << 40) ^ currentStep
                    ^ Double.doubleToRawLongBits(currentLoss);
            metricsHash *= 1099511628211L;
        }

        @Override
        public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
            epochs.add(epoch);
            trainLosses.add(trainLoss);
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
            float[] pa = a.get(i);
            float[] pb = b.get(i);
            for (int j = 0; j < pa.length; j++) {
                max = Math.max(max, Math.abs(pa[j] - pb[j]));
            }
        }
        return max;
    }

    private static long paramHash(List<float[]> snap) {
        long h = 1469598103934665603L;
        for (float[] a : snap) {
            for (float v : a) {
                h ^= Float.floatToRawIntBits(v);
                h *= 1099511628211L;
            }
        }
        return h;
    }

    /** Independent greedy argmax over the sampling-allowed vocabulary. */
    private static int argmaxAllowed(float[] row, Set<Integer> forbidden) {
        int best = -1;
        float bestV = Float.NEGATIVE_INFINITY;
        for (int v = 0; v < row.length; v++) {
            if (forbidden.contains(v)) continue;
            if (row[v] > bestV) {
                bestV = row[v];
                best = v;
            }
        }
        return best;
    }

    /** Independent top-k (desc) over the sampling-allowed vocabulary. */
    private static List<Integer> topKAllowed(float[] row, int k, Set<Integer> forbidden) {
        List<Integer> idx = new ArrayList<>();
        for (int v = 0; v < row.length; v++) if (!forbidden.contains(v)) idx.add(v);
        idx.sort((x, y) -> Float.compare(row[y], row[x]));
        return idx.subList(0, Math.min(k, idx.size()));
    }

    /** Sampling-allowed ids: all except BOS markers and <pad_N> placeholders. */
    private static Set<Integer> allowedIds(SimpleBPETokenizer tok, EvoLlmModel model) {
        Set<Integer> forbidden = new LinkedHashSet<>();
        for (var e : tok.getInvVocab().entrySet()) {
            String s = e.getValue();
            boolean pad = s != null && s.length() >= 7 && s.startsWith("<pad_") && s.endsWith(">");
            boolean bos = "<s>".equals(s) || "<bos>".equals(s) || "<|im_start|>".equals(s);
            if (pad || bos) forbidden.add(e.getKey());
        }
        Set<Integer> allowed = new LinkedHashSet<>();
        for (int v = 0; v < model.getVocabSize(); v++) if (!forbidden.contains(v)) allowed.add(v);
        return allowed;
    }

    private static int[] toArray(List<Integer> l) {
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }

    private static List<Integer> docTokensWithEos(SimpleBPETokenizer tok, String doc) {
        List<Integer> ids = new ArrayList<>(tok.encode(doc));
        ids.add(tok.getEosTokenId());
        return ids;
    }

    /** Teacher-forced next-token top-1 / top-5 accuracy over all loss-eligible positions. */
    private static double[] teacherForcedAccuracy(EvoLlmModel model, List<int[]> inputs,
                                                  List<int[]> labels, Set<Integer> allowed, int vocab) {
        int top1 = 0, top5 = 0, total = 0;
        for (int s = 0; s < inputs.size(); s++) {
            Tensor logits = model.forward(inputs.get(s));
            float[] d = logits.getData();
            int seqLen = inputs.get(s).length;
            for (int t = 0; t < seqLen; t++) {
                float[] row = Arrays.copyOfRange(d, t * vocab, (t + 1) * vocab);
                int target = labels.get(s)[t];
                List<Integer> top = topKAllowed(row, 5, complement(allowed, vocab));
                if (top.get(0) == target) top1++;
                if (top.contains(target)) top5++;
                total++;
            }
        }
        return new double[]{top1, top5, total};
    }

    private static Set<Integer> complement(Set<Integer> allowed, int vocab) {
        Set<Integer> forbidden = new LinkedHashSet<>();
        for (int v = 0; v < vocab; v++) if (!allowed.contains(v)) forbidden.add(v);
        return forbidden;
    }

    // ==================================================================
    // Phase E1 - ONE document, production streaming path
    // ==================================================================
    @Test
    public void phaseE1_oneDocumentStreamingLearning() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("e1-one.evodata", new String[]{DOCS[0]}, 0.0);
        int epochs = 300;

        EvoLlmModel model = newModel(tok);
        List<float[]> initSnap = snapshotParams(model);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());
        EpochRecorder rec = new EpochRecorder();
        trainer.setProgressListener(rec);

        System.out.println("===== PHASE E1: ONE DOCUMENT (production streaming path) =====");
        System.out.println("doc='" + DOCS[0] + "' epochs=" + epochs
                + " micro=1 accum=1 profile=EVO_FAST controller=fixed"
                + " | modelInitSeed=Random(42) (EvoLlmModel L65) dModel=" + D_MODEL
                + " heads=" + HEADS + " blocks=" + BLOCKS + " dff=" + DFF
                + " seqLen=" + SEQ_LEN + " vocab=" + tok.getVocabSize()
                + " | lr schedule: epoch1 initialLr=1e-3 -> cosine to minLr=5e-5");

        TrainingResult result = trainer.train(
                new StreamingTrainingData(archive, "data.jsonl", tok, SEQ_LEN),
                Collections.<TrainingSample>emptyList(), epochs);

        List<Double> loss = rec.trainLosses;
        assertEquals("all epochs must complete", epochs, result.getCompletedEpochs());
        assertEquals("one recorded loss per epoch", epochs, loss.size());
        double initial = loss.get(0);
        double finalLoss = loss.get(loss.size() - 1);
        for (double l : loss) assertTrue("loss must be finite and > 0: " + l, Double.isFinite(l) && l > 0.0);
        System.out.println("loss: initial=" + String.format("%.6f", initial)
                + " @50=" + String.format("%.6f", loss.get(49))
                + " @100=" + String.format("%.6f", loss.get(99))
                + " @200=" + String.format("%.6f", loss.get(199))
                + " final=" + String.format("%.6f", finalLoss)
                + " | optimizerSteps=" + trainer.getOptimizerStepsExecuted());
        assertEquals("optimizer steps = epochs (one window per epoch)",
                epochs, trainer.getOptimizerStepsExecuted());
        assertTrue("one-document training must reduce the loss substantially "
                        + "(initial=" + initial + " final=" + finalLoss + ")",
                finalLoss < initial * 0.75);
        double e1ParamDelta = maxAbsDiff(initSnap, snapshotParams(model));
        System.out.println("parameter change: maxAbsDiff(from init)=" + e1ParamDelta
                + " | hash(final)=" + paramHash(snapshotParams(model)));
        assertTrue("training must actually modify parameters", e1ParamDelta > 1e-6);

        // Greedy continuation evidence (mechanics are asserted in F; content recorded here).
        model.getIdToToken().putAll(tok.getInvVocab());
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        InferenceRequest req = InferenceRequest.builder().prompt("The sun is")
                .maxTokens(12).temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
        InferenceResult r = engine.generate(model, req, tok);
        System.out.println("greedy('The sun is') -> '" + r.getGeneratedText()
                + "' ids=" + Arrays.toString(r.getGeneratedTokenIds())
                + " termination=" + r.getTerminationReason());
    }

    // ==================================================================
    // Phase E2 - FOUR documents, production streaming path
    // ==================================================================
    @Test
    public void phaseE2_fourDocumentStreamingLearning() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("e2-four.evodata", DOCS, 0.0);
        int epochs = 300;

        EvoLlmModel model = newModel(tok);
        List<float[]> initSnap = snapshotParams(model);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());
        EpochRecorder rec = new EpochRecorder();
        trainer.setProgressListener(rec);

        System.out.println("===== PHASE E2: FOUR DOCUMENTS (production streaming path) =====");
        System.out.println("epochs=" + epochs + " micro=1 accum=1 profile=EVO_FAST controller=fixed");

        TrainingResult result = trainer.train(
                new StreamingTrainingData(archive, "data.jsonl", tok, SEQ_LEN),
                Collections.<TrainingSample>emptyList(), epochs);

        List<Double> loss = rec.trainLosses;
        assertEquals("all epochs must complete", epochs, result.getCompletedEpochs());
        assertEquals("one recorded loss per epoch", epochs, loss.size());
        double initial = loss.get(0);
        double finalLoss = loss.get(loss.size() - 1);
        for (double l : loss) assertTrue("loss must be finite and > 0: " + l, Double.isFinite(l) && l > 0.0);
        long positionsPerEpoch = 0;
        for (String d : DOCS) {
            // StreamingTrainingData tokenizes each document as text tokens + EOS and
            // excludes the final EOS-input self-target position from supervision.
            positionsPerEpoch += docTokensWithEos(tok, d).size() - 1;
        }
        System.out.println("loss: initial=" + String.format("%.6f", initial)
                + " @50=" + String.format("%.6f", loss.get(49))
                + " @100=" + String.format("%.6f", loss.get(99))
                + " @200=" + String.format("%.6f", loss.get(199))
                + " final=" + String.format("%.6f", finalLoss));
        assertEquals("optimizer steps = epochs * windowsPerEpoch",
                (long) epochs * DOCS.length, trainer.getOptimizerStepsExecuted());
        assertEquals("processed tokens = epochs * supervised positions (terminal EOS self-target masked)",
                positionsPerEpoch * epochs, trainer.getLastProcessedTokens());
        assertTrue("four-document training must reduce the loss substantially "
                        + "(initial=" + initial + " final=" + finalLoss + ")",
                finalLoss < initial * 0.75);
        double e2ParamDelta = maxAbsDiff(initSnap, snapshotParams(model));
        System.out.println("parameter change: maxAbsDiff(from init)=" + e2ParamDelta
                + " | hash(final)=" + paramHash(snapshotParams(model)));
        assertTrue("training must actually modify parameters", e2ParamDelta > 1e-6);

        model.getIdToToken().putAll(tok.getInvVocab());
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        for (String p : PROMPTS) {
            InferenceRequest req = InferenceRequest.builder().prompt(p)
                    .maxTokens(12).temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
            InferenceResult r = engine.generate(model, req, tok);
            System.out.println("greedy('" + p + "') -> '" + r.getGeneratedText()
                    + "' termination=" + r.getTerminationReason());
        }
    }

    // ==================================================================
    // Phase E2-list - SAME four documents via the list overload (comparison)
    // ==================================================================
    @Test
    public void phaseE2list_fourDocumentListPathComparison() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        int epochs = 300;

        // Equivalent in-memory samples (documents fit maxSeqLen -> one window each,
        // identical content to the streaming windows; archive order irrelevant here).
        List<NormalizedSample> norms = new ArrayList<>();
        for (int i = 0; i < DOCS.length; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("doc-" + i);
            s.setType(TrainingSampleType.TEXT);
            s.setText(DOCS[i]);
            norms.add(s);
        }
        List<TrainingSample> samples = new DatasetBuilder().buildTrainingSamples(norms, tok, SEQ_LEN);
        assertEquals("list path: one sample per document", DOCS.length, samples.size());

        EvoLlmModel model = newModel(tok);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());
        EpochRecorder rec = new EpochRecorder();
        trainer.setProgressListener(rec);

        System.out.println("===== PHASE E2-list: FOUR DOCUMENTS (list overload comparison) =====");
        TrainingResult result = trainer.train(samples, epochs);

        List<Double> loss = rec.trainLosses;
        assertEquals("all epochs must complete", epochs, result.getCompletedEpochs());
        assertEquals("one recorded loss per epoch", epochs, loss.size());
        double initial = loss.get(0);
        double finalLoss = loss.get(loss.size() - 1);
        for (double l : loss) assertTrue("loss must be finite and > 0: " + l, Double.isFinite(l) && l > 0.0);
        System.out.println("loss: initial=" + String.format("%.6f", initial)
                + " @50=" + String.format("%.6f", loss.get(49))
                + " @100=" + String.format("%.6f", loss.get(99))
                + " @200=" + String.format("%.6f", loss.get(199))
                + " final=" + String.format("%.6f", finalLoss));
        assertEquals("same optimizer-step budget as the streaming path",
                (long) epochs * DOCS.length, trainer.getOptimizerStepsExecuted());
        assertTrue("list-path training must reduce the loss substantially "
                        + "(initial=" + initial + " final=" + finalLoss + ")",
                finalLoss < initial * 0.75);
        System.out.println("list-path vs streaming-path: both trained with identical step "
                + "budget; trajectories printed above for comparison (E2 printed separately).");
    }

    // ==================================================================
    // Phase E3 - DETERMINISM: identical repeat must be bitwise identical
    // ==================================================================
    @Test
    public void phaseE3_determinismRepeat() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("e3-det.evodata", DOCS, 0.0);
        int epochs = 100;

        System.out.println("===== PHASE E3: DETERMINISM REPEAT =====");

        // Run A
        EvoLlmModel modelA = newModel(tok);
        EvoLlmTrainer trainerA = new EvoLlmTrainer(modelA, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainerA.setMicroBatchSize(1);
        trainerA.setAccumulationSteps(1);
        trainerA.setTrainingController(TrainingController.fixed());
        EpochRecorder recA = new EpochRecorder();
        trainerA.setProgressListener(recA);
        trainerA.train(new StreamingTrainingData(archive, "data.jsonl", tok, SEQ_LEN),
                Collections.<TrainingSample>emptyList(), epochs);

        // Run B (fresh identical model: deterministic Random(42) initialisation)
        EvoLlmModel modelB = newModel(tok);
        EvoLlmTrainer trainerB = new EvoLlmTrainer(modelB, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainerB.setMicroBatchSize(1);
        trainerB.setAccumulationSteps(1);
        trainerB.setTrainingController(TrainingController.fixed());
        EpochRecorder recB = new EpochRecorder();
        trainerB.setProgressListener(recB);
        trainerB.train(new StreamingTrainingData(archive, "data.jsonl", tok, SEQ_LEN),
                Collections.<TrainingSample>emptyList(), epochs);

        // 1. Loss trajectories must be BITWISE identical.
        assertEquals("same number of recorded epochs", recA.trainLosses.size(), recB.trainLosses.size());
        for (int i = 0; i < recA.trainLosses.size(); i++) {
            assertEquals("loss at epoch " + (i + 1) + " must be bitwise identical",
                    Double.doubleToRawLongBits(recA.trainLosses.get(i)),
                    Double.doubleToRawLongBits(recB.trainLosses.get(i)));
        }
        // 2. Final parameters must be BITWISE identical.
        double pd = maxAbsDiff(snapshotParams(modelA), snapshotParams(modelB));
        long ha = paramHash(snapshotParams(modelA));
        long hb = paramHash(snapshotParams(modelB));
        System.out.println("loss epochs identical=" + recA.trainLosses.size()
                + " | param maxAbsDiff=" + pd + " hashA=" + ha + " hashB=" + hb);
        assertEquals("parameters must be bitwise identical across identical runs", 0.0, pd, 0.0);
        assertEquals("parameter hash must match", ha, hb);

        // 2b. Batch order / per-step event sequence must be identical (E3: batch order).
        assertEquals("batch-order event sequence (epoch, step, loss) must be identical "
                        + "across identical runs", recA.metricsHash, recB.metricsHash);
        assertEquals("identical number of optimizer-step metric events",
                recA.steps.size(), recB.steps.size());
        System.out.println("batch order: metricsHashA=" + recA.metricsHash
                + " metricsHashB=" + recB.metricsHash
                + " events=" + recA.steps.size() + " (identical)");

        // 3. Greedy generation must be identical.
        modelA.getIdToToken().putAll(tok.getInvVocab());
        modelB.getIdToToken().putAll(tok.getInvVocab());
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        InferenceRequest req = InferenceRequest.builder().prompt("The sun is")
                .maxTokens(16).temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
        InferenceResult ra = engine.generate(modelA, req, tok);
        InferenceResult rb = engine.generate(modelB, req, tok);
        assertArrayEquals("greedy token streams must be identical",
                ra.getGeneratedTokenIds(), rb.getGeneratedTokenIds());
        assertEquals("greedy text must be identical", ra.getGeneratedText(), rb.getGeneratedText());
        System.out.println("greedy identical: '" + ra.getGeneratedText() + "' ids="
                + Arrays.toString(ra.getGeneratedTokenIds()));
        System.out.println("E3 VERDICT: DETERMINISTIC (loss, weights and generation all bitwise equal)");
    }

    // ==================================================================
    // Phase F - INFERENCE / GENERATION (greedy first) + engine consistency
    // ==================================================================
    @Test
    public void phaseF_greedyGenerationAndEngineConsistency() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("f-gen.evodata", DOCS, 0.0);
        int epochs = 800;
        int vocab = tok.getVocabSize();

        EvoLlmModel model = newModel(tok);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());
        EpochRecorder rec = new EpochRecorder();
        trainer.setProgressListener(rec);
        trainer.train(new StreamingTrainingData(archive, "data.jsonl", tok, SEQ_LEN),
                Collections.<TrainingSample>emptyList(), epochs);
        double trainLoss = rec.trainLosses.get(rec.trainLosses.size() - 1);
        model.getIdToToken().putAll(tok.getInvVocab());

        System.out.println("===== PHASE F: GREEDY GENERATION / ENGINE CONSISTENCY =====");
        System.out.println("epochs=" + epochs + " finalTrainLoss=" + String.format("%.6f", trainLoss));

        Set<Integer> allowed = allowedIds(tok, model);
        Set<Integer> forbidden = complement(allowed, vocab);
        System.out.println("sampling-allowed=" + allowed.size() + "/" + vocab
                + " forbidden=" + forbidden);

        // ---- F1. Teacher-forced top-1 / top-5 (independent oracle) ----
        List<int[]> inputs = new ArrayList<>();
        List<int[]> labels = new ArrayList<>();
        for (String d : DOCS) {
            List<Integer> ids = docTokensWithEos(tok, d);
            int[] in = toArray(ids);
            int[] lab = new int[in.length];
            for (int j = 0; j < in.length; j++) lab[j] = (j + 1 < in.length) ? in[j + 1] : tok.getEosTokenId();
            inputs.add(in);
            labels.add(lab);
        }
        double[] acc = teacherForcedAccuracy(model, inputs, labels, allowed, vocab);
        double top1 = acc[0] / acc[2];
        double top5 = acc[1] / acc[2];
        System.out.printf("teacher-forced next-token: top1=%d/%d (%.3f) top5=%d/%d (%.3f)%n",
                (int) acc[0], (int) acc[2], top1, (int) acc[1], (int) acc[2], top5);
        assertTrue("after overfitting 4 training documents the teacher-forced top-1 accuracy "
                        + "must exceed 0.5 (got " + top1 + ")", top1 >= 0.5);

        // ---- F2. Greedy generation for the four audit prompts ----
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        System.out.println("----- greedy prompts -----");
        for (String p : PROMPTS) {
            InferenceRequest req = InferenceRequest.builder().prompt(p)
                    .maxTokens(16).temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
            InferenceResult r = engine.generate(model, req, tok);
            assertNotNull("engine must return a result for prompt '" + p + "'", r);
            assertTrue("generated token stream must be non-empty", r.getGeneratedTokenIds().length > 0);
            System.out.println("PROMPT '" + p + "' -> '" + r.getGeneratedText()
                    + "' ids=" + Arrays.toString(r.getGeneratedTokenIds())
                    + " termination=" + r.getTerminationReason());
        }

        // ---- F2b. Per-step top-5 (full-sequence inference) vs engine (KV-cache
        //          incremental inference): token-by-token equality ----
        System.out.println("----- per-step top-5 (independent full forward) vs engine rollout -----");
        for (String p : PROMPTS) {
            List<Integer> seq = new ArrayList<>(tok.encode(p));
            List<Integer> rolled = new ArrayList<>();
            int stepNo = 0;
            while (stepNo < 16 && seq.size() < MAX_SEQ_LEN) {
                int[] arr = toArray(seq);
                Tensor lg = model.forward(arr);
                float[] d = lg.getData();
                float[] row = Arrays.copyOfRange(d, (seq.size() - 1) * vocab, seq.size() * vocab);
                List<Integer> top5Ids = topKAllowed(row, 5, forbidden);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < top5Ids.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(top5Ids.get(i)).append(":'")
                            .append(tok.getInvVocab().getOrDefault(top5Ids.get(i), "?")).append("'");
                }
                int next = top5Ids.get(0);
                System.out.printf("prompt '%s' step %d: top1=%d:'%s' top5=[%s]%n",
                        p, stepNo + 1, next,
                        tok.getInvVocab().getOrDefault(next, "?"), sb);
                rolled.add(next);
                stepNo++;
                if (next == tok.getEosTokenId()) break;
                seq.add(next);
            }
            InferenceRequest req2 = InferenceRequest.builder().prompt(p)
                    .maxTokens(16).temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
            InferenceResult r2 = engine.generate(model, req2, tok);
            assertArrayEquals("KV-cache incremental engine rollout must equal the "
                            + "full-sequence greedy rollout for prompt '" + p + "'",
                    toArray(rolled), r2.getGeneratedTokenIds());
        }

        // ---- F3. Full-document reproduction via INDEPENDENT greedy rollout ----
        System.out.println("----- full-document reproduction (independent argmax rollout) -----");
        int reproMatch = 0;
        int reproTotal = 0;
        for (int di = 0; di < DOCS.length; di++) {
            List<Integer> ids = docTokensWithEos(tok, DOCS[di]);
            List<Integer> gen = new ArrayList<>();
            gen.add(ids.get(0));
            for (int step = 1; step < ids.size(); step++) {
                Tensor logits = model.forward(toArray(gen));
                float[] d = logits.getData();
                float[] lastRow = Arrays.copyOfRange(d, (gen.size() - 1) * vocab, gen.size() * vocab);
                gen.add(argmaxAllowed(lastRow, forbidden));
            }
            int match = 0;
            for (int i = 0; i < ids.size(); i++) if (gen.get(i).equals(ids.get(i))) match++;
            reproMatch += match;
            reproTotal += ids.size();
            System.out.println("doc" + di + " '" + DOCS[di] + "' reproduction " + match + "/"
                    + ids.size() + " tokens; rolled='" + tok.decode(gen) + "'");
        }
        double reproRate = reproMatch / (double) reproTotal;
        System.out.printf("full-document reproduction rate=%.3f (%d/%d)%n", reproRate, reproMatch, reproTotal);
        assertTrue("a model trained to convergence on these four documents must reproduce "
                        + "at least half of the document tokens greedily (got " + reproRate + ")",
                reproRate >= 0.5);

        // ---- F4. Engine vs independent: KV prefill logits and greedy choice ----
        System.out.println("----- engine vs independent consistency -----");
        for (int di = 0; di < DOCS.length; di++) {
            // The engine prefills exactly tokenizer.encode(prompt) (NO EOS appended) -
            // verified in generateWithListener. Compare against the independent full
            // forward over that same sequence, last row.
            List<Integer> promptIdsList = new ArrayList<>(tok.encode(DOCS[di]));
            int[] promptIds = toArray(promptIdsList);
            Tensor full = model.forward(promptIds);
            float[] fd = full.getData();
            float[] lastRow = Arrays.copyOfRange(fd, (promptIds.length - 1) * vocab, promptIds.length * vocab);
            int independentChoice = argmaxAllowed(lastRow, forbidden);

            // Causal cross-check: appending EOS must not change the preceding row.
            int[] withEos = toArray(docTokensWithEos(tok, DOCS[di]));
            Tensor fullEos = model.forward(withEos);
            float[] fe = fullEos.getData();
            double causalDiff = 0.0;
            for (int v = 0; v < vocab; v++) {
                causalDiff = Math.max(causalDiff,
                        Math.abs(fe[(promptIds.length - 1) * vocab + v] - lastRow[v]));
            }

            // Engine with the FULL document as prompt and maxTokens=1: its lastLogits are
            // produced by the KV-cache prefill path and its token by the sampling path.
            InferenceRequest req = InferenceRequest.builder().prompt(DOCS[di])
                    .maxTokens(1).temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build();
            InferenceResult r = engine.generate(model, req, tok);
            float[] ed = r.getLastLogits().getData();
            // lastLogits is [1, vocab] -> single row.
            assertEquals("engine lastLogits must be a single row", vocab, ed.length);
            double diff = 0.0;
            for (int v = 0; v < vocab; v++) diff = Math.max(diff, Math.abs(ed[v] - lastRow[v]));
            int engineChoice = r.getGeneratedTokenIds()[0];
            System.out.printf("doc%d: KV-prefill vs full-forward maxAbsDiff=%.3e causalEOSdiff=%.3e "
                            + "engineChoice=%d independentChoice=%d match=%s%n",
                    di, diff, causalDiff, engineChoice, independentChoice, engineChoice == independentChoice);
            assertTrue("KV-cache prefill logits must match the full forward pass "
                            + "(maxAbsDiff=" + diff + ")", diff < 1e-4);
            assertTrue("appending EOS must not change the preceding position's logits "
                            + "(causalDiff=" + causalDiff + ")", causalDiff < 1e-4);
            assertEquals("greedy engine choice must equal the independent argmax "
                    + "over allowed ids", independentChoice, engineChoice);
        }
        System.out.println("F VERDICT: mechanics consistent; learning/generation results above.");
    }

    // ==================================================================
    // Phase G - POSITION / CAUSALITY / WINDOW DIAGNOSTICS
    // ==================================================================
    @Test
    public void phaseG_positionAndCausalityDiagnostics() throws Exception {
        SimpleBPETokenizer tok = newTokenizer();
        File archive = buildArchive("g-pos.evodata", DOCS, 0.0);
        int vocab = tok.getVocabSize();

        // Trained model so context effects are meaningful.
        EvoLlmModel model = newModel(tok);
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(1);
        trainer.setAccumulationSteps(1);
        trainer.setTrainingController(TrainingController.fixed());
        trainer.train(new StreamingTrainingData(archive, "data.jsonl", tok, SEQ_LEN),
                Collections.<TrainingSample>emptyList(), 100);

        System.out.println("===== PHASE G: POSITION / CAUSALITY / WINDOW DIAGNOSTICS =====");

        // ---- G1. Causal isolation: changing the LAST token must not change earlier rows ----
        int[] doc0 = toArray(docTokensWithEos(tok, DOCS[0]));
        int[] modified = doc0.clone();
        modified[modified.length - 1] = (doc0[doc0.length - 1] + 1) % vocab;
        if (modified[modified.length - 1] == doc0[0]) modified[modified.length - 1] = (modified[modified.length - 1] + 1) % vocab;
        Tensor tA = model.forward(doc0);
        Tensor tB = model.forward(modified);
        float[] a = tA.getData();
        float[] b = tB.getData();
        double prefixDiff = 0.0;
        for (int t = 0; t < doc0.length - 1; t++) {
            for (int v = 0; v < vocab; v++) {
                prefixDiff = Math.max(prefixDiff, Math.abs(a[t * vocab + v] - b[t * vocab + v]));
            }
        }
        double lastDiff = 0.0;
        for (int v = 0; v < vocab; v++) {
            lastDiff = Math.max(lastDiff, Math.abs(a[(doc0.length - 1) * vocab + v] - b[(doc0.length - 1) * vocab + v]));
        }
        System.out.println("G1 causality: max|logit diff| over positions < n-1 = " + prefixDiff
                + " | last position diff = " + lastDiff);
        assertTrue("changing the last token must not affect logits of earlier positions "
                        + "(diff=" + prefixDiff + ")", prefixDiff < 1e-6);
        assertTrue("changing the last token must change its own position's logits "
                        + "(diff=" + lastDiff + ")", lastDiff > 1e-6);

        // ---- G2. KV-cache prefill/step vs full forward (position offsets) ----
        KVCache kv = new KVCache(model.getNumBlocks());
        Tensor prefill = model.forwardWithCache(doc0, kv);
        float[] pd = prefill.getData();
        float[] fullLast = Arrays.copyOfRange(a, (doc0.length - 1) * vocab, doc0.length * vocab);
        double prefillDiff = 0.0;
        for (int v = 0; v < vocab; v++) prefillDiff = Math.max(prefillDiff, Math.abs(pd[v] - fullLast[v]));
        int nextTok = tok.getEosTokenId() == doc0[doc0.length - 1] ? doc0[0] : tok.getEosTokenId();
        int[] stepSeq = Arrays.copyOf(doc0, doc0.length + 1);
        stepSeq[stepSeq.length - 1] = nextTok;
        Tensor stepKv = model.forwardWithCache(new int[]{nextTok}, kv);
        Tensor stepFull = model.forward(stepSeq);
        float[] sk = stepKv.getData();
        float[] sf = stepFull.getData();
        float[] sfLast = Arrays.copyOfRange(sf, (stepSeq.length - 1) * vocab, stepSeq.length * vocab);
        double stepDiff = 0.0;
        for (int v = 0; v < vocab; v++) stepDiff = Math.max(stepDiff, Math.abs(sk[v] - sfLast[v]));
        System.out.println("G2 KV-cache: prefill maxAbsDiff=" + prefillDiff
                + " | single-step maxAbsDiff=" + stepDiff);
        assertTrue("KV prefill logits must match full forward (diff=" + prefillDiff + ")",
                prefillDiff < 1e-4);
        assertTrue("KV single-step logits must match full forward (diff=" + stepDiff + ")",
                stepDiff < 1e-4);

        // ---- G3. Windowed position restart / left-context dependence ----
        // The production windowing restarts positions at 0 for every window. Compare a
        // shared token computed inside window 2 (local positions 0..k) with the same
        // token computed in the full document (absolute positions): any difference is the
        // combined effect of the restarted position counter and the missing left context.
        int w = 6; // seqLen small enough that doc0 yields overlapping windows
        StreamingTrainingData data = new StreamingTrainingData(archive, "data.jsonl", tok, w);
        List<Integer> doc0Ids = docTokensWithEos(tok, DOCS[0]);
        TrainingSample window2 = null;
        int windowStart = -1;
        for (TrainingSample s : data) {
            if (s.inputIds.length == w) {
                for (int start = 0; start + w <= doc0Ids.size(); start++) {
                    boolean eq = true;
                    for (int j = 0; j < w; j++) {
                        if (doc0Ids.get(start + j) != s.inputIds[j]) { eq = false; break; }
                    }
                    if (eq && start > 0) {
                        window2 = s;
                        windowStart = start;
                        break;
                    }
                }
            }
            if (window2 != null) break;
        }
        assertNotNull("doc0 must produce an overlapping second window at seqLen=" + w, window2);
        Tensor tFull = model.forward(doc0);
        float[] tf = tFull.getData();
        Tensor tWin = model.forward(window2.inputIds, window2.attentionMask);
        float[] tw = tWin.getData();
        double windowDiff = 0.0;
        for (int j = 0; j < w; j++) {
            double rowDiff = 0.0;
            for (int v = 0; v < vocab; v++) {
                rowDiff = Math.max(rowDiff, Math.abs(tw[j * vocab + v] - tf[(windowStart + j) * vocab + v]));
            }
            windowDiff = Math.max(windowDiff, rowDiff);
            System.out.printf("G3 window2 localPos=%d (abs %d): maxAbsDiff=%.6f%n",
                    j, windowStart + j, rowDiff);
        }
        System.out.println("G3: window positions restart at 0 (structural: positions are "
                + "implicit 0..seqLen-1 per window); shared-token logit maxAbsDiff vs full "
                + "document = " + windowDiff + " (missing left context + position restart)");
        assertTrue("a shared token computed in an overlapping window must differ from the "
                        + "full-document computation (context/position dependence, diff="
                        + windowDiff + ")", windowDiff > 1e-6);

        // ---- G4. Padding inertness + attention-mask equivalence ----
        // Production buildBatches pads shorter rows with inputId=0, lossMask=false and
        // attMask=0 (EvoLlmTrainer L1446-1453). Real positions of a padded row must
        // produce the same logits as the unpadded sequence, and an all-ones mask must
        // be equivalent to no mask at all.
        int[] real = doc0;
        int padTo = real.length + 4;
        int[] paddedIds = Arrays.copyOf(real, padTo); // zero-filled tail = pad id 0
        float[] paddedMask = new float[padTo];
        Arrays.fill(paddedMask, 0.0f);
        for (int i = 0; i < real.length; i++) paddedMask[i] = 1.0f;
        float[] onesMask = new float[real.length];
        Arrays.fill(onesMask, 1.0f);

        Tensor tUnpadded = model.forward(real);
        Tensor tPadded = model.forward(paddedIds, paddedMask);
        Tensor tOnes = model.forward(real, onesMask);
        float[] up = tUnpadded.getData();
        float[] pd2 = tPadded.getData();
        float[] om = tOnes.getData();
        double padDiff = 0.0;
        double onesDiff = 0.0;
        for (int t = 0; t < real.length; t++) {
            for (int v = 0; v < vocab; v++) {
                padDiff = Math.max(padDiff, Math.abs(up[t * vocab + v] - pd2[t * vocab + v]));
                onesDiff = Math.max(onesDiff, Math.abs(up[t * vocab + v] - om[t * vocab + v]));
            }
        }
        System.out.println("G4 padding: max|logit diff| padded-row(real positions) vs unpadded = "
                + padDiff + " | all-ones-mask vs no-mask = " + onesDiff);
        assertTrue("padding must not change logits at real positions (diff=" + padDiff + ")",
                padDiff < 1e-5);
        assertTrue("an all-ones attention mask must be equivalent to no mask (diff="
                + onesDiff + ")", onesDiff < 1e-5);
        System.out.println("G VERDICT: causal isolation OK, KV offsets OK, window restart "
                + "measured, padding inert, mask equivalent.");
    }
}
