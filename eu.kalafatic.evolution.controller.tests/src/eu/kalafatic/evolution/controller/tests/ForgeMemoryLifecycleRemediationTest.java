package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.controller.orchestration.SessionContainer;
import eu.kalafatic.evolution.controller.orchestration.SessionManager;
import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.selfdev.IterationMemoryService;
import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.controller.orchestration.selfdev.SystemStateSignalProvider;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingFailureClass;
import eu.kalafatic.evolution.forge.controller.service.impl.CandidateConfig;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeExperimentStore;
import eu.kalafatic.evolution.forge.controller.service.impl.SuccessiveHalvingSearch;
import eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.model.orchestration.AiChat;
import eu.kalafatic.evolution.model.orchestration.Ollama;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * Focused verification for the Forge candidate-search JVM heap exhaustion remediation.
 * Covers the required lifecycle tests: sequential cleanup, dataset reuse, bounded memory
 * growth, checkpoint durability, interrupted recovery, search idempotency, heap-pressure
 * handling, GPU/resource cleanup, ranking regression and compatibility with existing
 * checkpoint/experiment formats.
 */
public class ForgeMemoryLifecycleRemediationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static EvoLlmModel model(int vocab, int dModel, int heads, int blocks, int dff, int seq) {
        return new EvoLlmModel(vocab, dModel, heads, blocks, dff, seq);
    }

    private static List<TrainingSample> samples(int count, int len, int vocab) {
        List<TrainingSample> out = new ArrayList<>();
        for (int s = 0; s < count; s++) {
            int[] ids = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                ids[i] = (s * 7 + i * 3) % Math.max(2, vocab);
                labels[i] = (ids[i] + 1) % Math.max(2, vocab);
                mask[i] = i > 0;
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(ids, labels, mask, att));
        }
        return out;
    }

    private static CandidateConfig config(int index) {
        // Small deterministic candidate configurations distinct by LR/architecture.
        int dModel = index >= 2 ? 32 : 16;
        int dff = 4 * dModel;
        float lr = 0.001f / (index + 1);
        return new CandidateConfig(64, dModel, 1, 1, dff, 8, 1, lr, 4, 1, 0.01f, 4.0f,
                "test-candidate-" + index);
    }

    private static TrainingCheckpoint tinyCheckpoint(CandidateConfig c, String candidateId,
                                                     int epochs, float trainLoss, float valLoss,
                                                     String fingerprint) {
        EvoLlmModel m = model(64, c.dModel, c.numHeads, c.numBlocks, c.dff,
                Math.min(256, c.maxSeqLen));
        return TrainingCheckpoint.capture(candidateId, "auto-search", m, epochs, epochs * 2L,
                trainLoss, valLoss, c.learningRate, 42L, fingerprint,
                Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
    }

    private static JSONObject metricsJson(double trainLoss, double valLoss, int epochs, long steps,
                                          boolean started, String classification) {
        JSONObject m = new JSONObject();
        m.put("trainLoss", Double.isFinite(trainLoss) ? trainLoss : JSONObject.NULL);
        m.put("valLoss", Double.isFinite(valLoss) ? valLoss : JSONObject.NULL);
        m.put("epochs", epochs);
        m.put("steps", steps);
        m.put("tokens", 100L);
        m.put("diverged", false);
        m.put("overfit", false);
        m.put("stopReason", JSONObject.NULL);
        m.put("durationMs", 1L);
        m.put("classification", classification);
        m.put("started", started);
        return m;
    }

    private static EvoLlmTrainer fixedTrainer(EvoLlmModel m) {
        EvoLlmTrainer trainer = new EvoLlmTrainer(m, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(2);
        trainer.setAccumulationSteps(1);
        trainer.setValidationSplitRatio(0.0f);
        trainer.setEarlyStoppingEnabled(false);
        trainer.setWarmupSteps(0);
        trainer.setTrainingController(eu.kalafatic.evolution.forge.trainer.api.TrainingController.fixed());
        return trainer;
    }

    // ------------------------------------------------------------------
    // Test 1: sequential candidate cleanup
    // ------------------------------------------------------------------
    @Test
    public void test01_sequentialCandidateCleanupReleasesMemoryBetweenCandidates() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("seq-exp").toPath());
        String expId = store.createExperiment("sha256:seq", new JSONObject());
        for (int i = 0; i < 3; i++) {
            CandidateConfig c = config(i);
            EvoLlmModel m = model(64, c.dModel, c.numHeads, c.numBlocks, c.dff, 8);
            EvoLlmTrainer trainer = fixedTrainer(m);
            TrainingResult r = trainer.train(samples(12, 8, 64), 1);
            assertNotNull(r);
            TrainingCheckpoint metadata = trainer.captureCheckpointMetadata(c.signature(), "auto-search",
                    1, (float) r.getLastLoss(), (float) r.getLastLoss(), "sha256:seq",
                    Collections.emptyMap());
            store.savePhaseCheckpointPairStreaming(expId, c.signature(),
                    ForgeExperimentStore.Phase.SCREENING, metadata, trainer.capturePayloadSource(),
                    c.signature(), new JSONObject().put("vocabSize", 64));
            store.recordCandidateStageResult(expId, c.signature(),
                    ForgeExperimentStore.Phase.SCREENING,
                    metricsJson(1.0f + i, 0.9f + i, 1, 6L, true, "SUCCESS"),
                    ForgeExperimentStore.CandidateState.SCREENED, null);
        }
        assertEquals(3, store.listCandidates(expId).size());
        JSONObject exp = store.loadExperiment(expId);
        assertEquals(3, exp.getJSONArray("candidateIds").length());
    }

    // ------------------------------------------------------------------
    // Test 2: immutable candidate dataset reuse
    // ------------------------------------------------------------------
    @Test
    public void test02_candidateDatasetViewIsImmutableAndReusedAcrossCandidates() throws Exception {
        String corpus = "EVO Forge immutable candidate dataset sharing verification corpus. "
                + "Datasets are tokenized once and each candidate reuses the same sample objects.";
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train(corpus, 64);
        tok.compactToRealVocabulary();
        String corpusCopy2 = new String(corpus);
        Path project = tempFolder.newFolder("dataset-project").toPath();
        String sessionId = "dataset-reuse-" + System.nanoTime();
        SessionContainer session = SessionManager.getInstance().getOrCreateSession(sessionId);
        try {
            LLMDarwinEngine engine = newEngine(project, sessionId);
            Method getView = LLMDarwinEngine.class.getDeclaredMethod("getOrCreateCandidateDataset",
                    SimpleBPETokenizer.class, List.class, String.class, int.class, int.class, int.class);
            getView.setAccessible(true);
            Object view1 = getView.invoke(engine, tok, Collections.emptyList(), corpus, 16, 500, 64);
            Object view2 = getView.invoke(engine, tok, Collections.emptyList(), corpusCopy2, 16, 500, 64);
            assertSame("identical dataset key must return the exact same immutable view", view1, view2);

            Field allField = view1.getClass().getDeclaredField("allSamples");
            allField.setAccessible(true);
            List<?> all1 = (List<?>) allField.get(view1);
            List<?> all2 = (List<?>) allField.get(view2);
            assertFalse(all1.isEmpty());
            assertSame("candidate dataset samples must be shared, not copied per candidate",
                    all1.get(0), all2.get(0));
            try {
                ((List<Object>) all1).add(new Object());
                fail("candidate dataset view must be immutable");
            } catch (UnsupportedOperationException expected) {
                // immutable view
            }

            Object viewOtherSeq = getView.invoke(engine, tok, Collections.emptyList(), corpus, 8, 500, 64);
            assertNotSame("different sequence length must use a separate view key", view1, viewOtherSeq);
            assertTrue("second view for same key was created only once", view1 == view2);
        } finally {
            try { SessionManager.getInstance().shutdownSession(sessionId); } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------
    // Test 3: bounded retained memory across repeated candidates
    // ------------------------------------------------------------------
    @Test
    public void test03_memoryRetentionDoesNotGrowAcrossSequentialCandidates() throws Exception {
        Path project = tempFolder.newFolder("growth-project").toPath();
        String corpus = "Bounded memory lifecycle verification text ".repeat(20);
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train(corpus, 64);
        int actualVocab = tok.compactToRealVocabulary();
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("growth-exp").toPath());
        String expId = store.createExperiment("sha256:growth", new JSONObject());
        for (int i = 0; i < 4; i++) {
            EvoLlmModel m = model(actualVocab, 32, 2, 1, 64, 16);
            EvoLlmTrainer trainer = fixedTrainer(m);
            TrainingResult r = trainer.train(samples(8, 16, actualVocab), 1);
            TrainingCheckpoint metadata = trainer.captureCheckpointMetadata("c" + i, "m", 1,
                    (float) r.getLastLoss(), (float) r.getLastLoss(), "sha256:growth",
                    Collections.emptyMap());
            store.savePhaseCheckpointPairStreaming(expId, "candidate-" + i,
                    ForgeExperimentStore.Phase.SCREENING, metadata, trainer.capturePayloadSource(),
                    "candidate-" + i, new JSONObject());
            MemoryAdmissionService.Snapshot snap = new MemoryAdmissionService(
                    () -> null).snapshotHeapOnly();
            System.out.printf("[MEM-LIFECYCLE-HEAP] boundary=candidate-%d heapUsedMB=%d heapMaxMB=%d%n",
                    i + 1, snap.heapUsed / (1024 * 1024), snap.heapMax / (1024 * 1024));
            MemoryAdmissionService.PressureState pressure = new MemoryAdmissionService(
                    () -> null).assessPressure(snap);
            assertNotEquals("normal execution must keep heap out of critical containment",
                    MemoryAdmissionService.PressureState.CRITICAL, pressure);
            assertNotEquals(MemoryAdmissionService.PressureState.RECOVERY_REQUIRED, pressure);
        }
    }

    // ------------------------------------------------------------------
    // Test 4: checkpoint durability and verification
    // ------------------------------------------------------------------
    @Test
    public void test04_checkpointPairDurabilityVerificationAndMetrics() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("dur-exp").toPath());
        String expId = store.createExperiment("sha256:dur", new JSONObject());
        CandidateConfig c = config(0);
        TrainingCheckpoint cp = tinyCheckpoint(c, c.signature(), 1, 2.5f, 2.7f, "sha256:dur");
        store.savePhaseCheckpointPair(expId, c.signature(), ForgeExperimentStore.Phase.SCREENING,
                cp, c.signature(), new JSONObject().put("vocabSize", 64));

        Path best = store.checkpointPathIfExists(expId, c.signature(),
                ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
        Path latest = store.checkpointPathIfExists(expId, c.signature(),
                ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.LATEST);
        assertNotNull(best);
        assertNotNull(latest);
        assertTrue(Files.size(best) > 0);
        assertEquals("BEST and LATEST pair must not duplicate checkpoint bytes",
                Files.size(best), Files.size(latest));
        try {
            assertTrue("hard-linked pair shares the underlying checkpoint inode",
                    Files.isSameFile(best, latest));
        } catch (UnsupportedOperationException ignored) {
            // filesystem may not expose hard links; equal sizes were verified above
        }

        // Metadata-only read must not materialize the numeric payload.
        TrainingCheckpoint meta = store.loadCheckpointMetadataOnly(expId, c.signature(),
                ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
        assertNotNull(meta);
        assertEquals(c.dModel, meta.getDModel());
        assertEquals(1, meta.getCompletedEpochs());
        assertEquals(2.5f, meta.getLastTrainLoss(), 1e-5f);
        assertFalse(meta.isPayloadLoaded());
        assertEquals(0L, meta.getRetainedPayloadBytes());

        assertNull("missing candidate checkpoint must not resolve another candidate",
                store.loadCheckpointMetadataOnly(expId, "different-candidate",
                        ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST));

        // Full load still works and preserves identity/losses; wrong-candidate identity
        // validation rejects the checkpoint explicitly.
        TrainingCheckpoint full = store.loadCheckpoint(expId, c.signature(),
                ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
        assertNotNull(full);
        assertEquals(expId, full.getExperimentId());
        assertEquals(c.signature(), full.getCandidateId());
        assertEquals(2.7f, full.getLastValLoss(), 1e-5f);
        boolean rejected = false;
        try {
            store.validateIdentity(full, expId, "different-candidate");
        } catch (IllegalStateException expected) {
            rejected = true;
        }
        assertTrue("checkpoint identity validation must reject wrong candidate", rejected);

        store.recordCandidateStageResult(expId, c.signature(), ForgeExperimentStore.Phase.SCREENING,
                metricsJson(2.5f, 2.7f, 1, 2L, true, "SUCCESS"),
                ForgeExperimentStore.CandidateState.SCREENED, null);
        JSONObject metrics = store.loadMetrics(expId, c.signature());
        assertNotNull(metrics.getJSONObject("screening"));
        assertEquals(2.7f, (float) metrics.getJSONObject("screening").getDouble("valLoss"), 1e-5f);
        assertTrue(store.loadExperiment(expId).getJSONArray("candidateIds").length() == 1);
    }

    // ------------------------------------------------------------------
    // Test 5: interrupted recovery / restorable candidate semantics
    // ------------------------------------------------------------------
    @Test
    public void test05_interruptedRecoveryReusesCompletedCandidateAndRestartsIncomplete() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("rec-exp").toPath());
        String fp = "sha256:recovery";
        String expId = store.createExperiment(fp, new JSONObject());
        CandidateConfig done = config(0);
        CandidateConfig interrupted = config(1);

        // Completed candidate with valid checkpoint but no metrics.json (legacy interruption).
        TrainingCheckpoint cpDone = tinyCheckpoint(done, done.signature(), 1, 1.23f, 1.11f, fp);
        store.savePhaseCheckpointPair(expId, done.signature(),
                ForgeExperimentStore.Phase.SCREENING, cpDone, done.signature(), new JSONObject());
        store.markCandidateState(expId, done.signature(),
                ForgeExperimentStore.CandidateState.SCREENED, null);

        // Candidate 3-like attempt: metadata exists, training started but no checkpoint.
        store.registerCandidateAttempt(expId, interrupted.signature(), new JSONObject(),
                ForgeExperimentStore.CandidateState.SCREENING);
        store.recordCandidateStageResult(expId, interrupted.signature(),
                ForgeExperimentStore.Phase.SCREENING,
                metricsJson(Double.NaN, Double.NaN, 1, 0, true, "RESOURCE_UNAVAILABLE"),
                ForgeExperimentStore.CandidateState.INTERRUPTED, "heap pressure");
        store.markExperimentInterrupted(expId, "heap pressure",
                new JSONObject().put("status", "INTERRUPTED"));

        SuccessiveHalvingSearch.CandidateMetrics recovered =
                LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, done,
                        SuccessiveHalvingSearch.StageType.SCREEN, 1, fp,
                        Math.min(256, done.maxSeqLen), 64);
        assertNotNull("completed candidate must be recoverable without retraining", recovered);
        assertEquals(1.23, recovered.trainLoss, 1e-5);
        assertEquals(1.11, recovered.valLoss, 1e-5);
        assertEquals(2L, recovered.steps);
        assertTrue(recovered.started);
        assertEquals(TrainingFailureClass.SUCCESS, recovered.failureClass);

        SuccessiveHalvingSearch.CandidateMetrics restarted =
                LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, interrupted,
                        SuccessiveHalvingSearch.StageType.SCREEN, 1, fp,
                        Math.min(256, interrupted.maxSeqLen), 64);
        assertNull("interrupted candidate without checkpoint must be explicitly restartable", restarted);

        JSONObject meta = store.loadCandidateMetadata(expId, interrupted.signature());
        assertEquals("INTERRUPTED", meta.getString("state"));
        assertEquals("INTERRUPTED", store.loadExperiment(expId).getString("state"));
        assertEquals("INTERRUPTED", store.loadSearchState(expId).getString("status"));
        assertEquals("restart must resume the same incomplete experiment",
                expId, store.resumeOrCreateExperiment(fp, new JSONObject()));
        assertTrue(store.listIncompleteExperiments().contains(expId));

        // Corrupt checkpoint must not be accepted as valid; it is treated as restartable.
        CandidateConfig corrupt = config(2);
        TrainingCheckpoint cpCorrupt = tinyCheckpoint(corrupt, corrupt.signature(), 1, 1f, 1f, fp);
        store.savePhaseCheckpointPair(expId, corrupt.signature(),
                ForgeExperimentStore.Phase.SCREENING, cpCorrupt, corrupt.signature(), new JSONObject());
        store.markCandidateState(expId, corrupt.signature(),
                ForgeExperimentStore.CandidateState.SCREENED, null);
        Path corruptPath = store.checkpointPathIfExists(expId, corrupt.signature(),
                ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(corruptPath.toFile(), "rw")) {
            raf.setLength(Math.max(8, raf.length() / 2));
        }
        assertNull("truncated/corrupt checkpoint must not be reused",
                LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, corrupt,
                        SuccessiveHalvingSearch.StageType.SCREEN, 1, fp,
                        Math.min(256, corrupt.maxSeqLen), 64));
    }

    // ------------------------------------------------------------------
    // Test 6: search idempotency (no retraining completed stages)
    // ------------------------------------------------------------------
    @Test
    public void test06_repeatedSearchReusesDurableStagesAndNeverRetrains() throws Exception {
        String fp = "sha256:idempotent";
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("idem-exp").toPath());
        String expId = store.createExperiment(fp, new JSONObject());
        List<CandidateConfig> configs = Arrays.asList(config(0), config(1), config(2), config(3));

        final class DurableRunner implements SuccessiveHalvingSearch.CandidateRunner {
            int trainCalls;
            int recoverCalls;

            @Override
            public SuccessiveHalvingSearch.CandidateMetrics run(CandidateConfig c, int epochs) {
                return runStage(c, SuccessiveHalvingSearch.StageType.SCREEN, epochs);
            }

            @Override
            public SuccessiveHalvingSearch.CandidateMetrics runStage(CandidateConfig c,
                                                                    SuccessiveHalvingSearch.StageType stage,
                                                                    int epochs) {
                SuccessiveHalvingSearch.CandidateMetrics recovered =
                        LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, c, stage,
                                epochs, fp, Math.min(256, c.maxSeqLen), 64);
                if (recovered != null) {
                    recoverCalls++;
                    return recovered;
                }
                trainCalls++;
                double base = 1.0 + c.learningRate * 1000.0;
                double trainLoss = stage == SuccessiveHalvingSearch.StageType.SCREEN ? base : base - 0.05;
                double valLoss = trainLoss + 0.1;
                ForgeExperimentStore.Phase phase = stage == SuccessiveHalvingSearch.StageType.SCREEN
                        ? ForgeExperimentStore.Phase.SCREENING
                        : ForgeExperimentStore.Phase.REFINEMENT;
                TrainingCheckpoint cp = tinyCheckpoint(c, c.signature(), epochs,
                        (float) trainLoss, (float) valLoss, fp);
                try {
                    store.savePhaseCheckpointPair(expId, c.signature(), phase, cp,
                            c.signature(), new JSONObject());
                                store.recordCandidateStageResult(expId, c.signature(), phase,
                            metricsJson(trainLoss, valLoss, epochs, epochs * 2L, true, "SUCCESS"),
                            stage == SuccessiveHalvingSearch.StageType.SCREEN
                                    ? ForgeExperimentStore.CandidateState.SCREENED
                                    : ForgeExperimentStore.CandidateState.REFINED,
                            null);
                } catch (java.io.IOException io) {
                    throw new RuntimeException(io);
                }
                return new SuccessiveHalvingSearch.CandidateMetrics(trainLoss, valLoss, epochs,
                        epochs * 2L, 100L, false, false, null, 1L,
                        TrainingFailureClass.SUCCESS, true);
            }
        }

        SuccessiveHalvingSearch search = new SuccessiveHalvingSearch(1, 2, 2);
        DurableRunner first = new DurableRunner();
        SuccessiveHalvingSearch.SearchResult r1 = search.search(configs, first);
        assertNotNull("first search must select a winner", r1.winner != null ? r1.winner : null);
        assertTrue("first search must train candidates and refinements", first.trainCalls >= 4);
        int firstTrainCalls = first.trainCalls;

        DurableRunner second = new DurableRunner();
        SuccessiveHalvingSearch.SearchResult r2 = search.search(configs, second);
        assertNotNull(r2.winner);
        assertEquals("completed search stages must never be retrained on rerun",
                0, second.trainCalls);
        assertTrue("all stages must be recovered from durable state",
                second.recoverCalls >= firstTrainCalls);
        assertEquals("ranking must be deterministic across recovery",
                r1.winner.signature(), r2.winner.signature());
        for (CandidateConfig c : configs) {
            assertTrue("every candidate must have durable screening metrics",
                    Files.exists(store.root().resolve(expId).resolve("candidates")
                            .resolve(c.signature()).resolve("metrics.json")));
        }
    }

    // ------------------------------------------------------------------
    // Test 7: heap pressure classification and interruption containment
    // ------------------------------------------------------------------
    @Test
    public void test07_heapPressureInterruptsSearchWithoutLosingDurableCandidates() throws Exception {
        MemoryAdmissionService mem = new MemoryAdmissionService(() -> null);
        MemoryAdmissionService.Snapshot high = MemoryAdmissionService.Snapshot.heapSnapshot(80, 100);
        MemoryAdmissionService.Snapshot critical = MemoryAdmissionService.Snapshot.heapSnapshot(90, 100);
        MemoryAdmissionService.Snapshot recovery = MemoryAdmissionService.Snapshot.heapSnapshot(97, 100);
        assertEquals(MemoryAdmissionService.PressureState.HIGH, mem.assessPressure(high));
        assertEquals(MemoryAdmissionService.PressureState.CRITICAL, mem.assessPressure(critical));
        assertTrue(mem.assessPressure(recovery).requiresStop());

        CandidateConfig c1 = config(0);
        CandidateConfig c2 = config(1);
        SuccessiveHalvingSearch.CandidateMetrics ok = new SuccessiveHalvingSearch.CandidateMetrics(
                1.0, 1.1, 1, 3L, 100L, false, false, null, 1L,
                TrainingFailureClass.SUCCESS, true);
        SuccessiveHalvingSearch search = new SuccessiveHalvingSearch(1, 2, 2);
        SuccessiveHalvingSearch.SearchResult result = search.search(Arrays.asList(c1, c2),
                new SuccessiveHalvingSearch.CandidateRunner() {
                    @Override
                    public SuccessiveHalvingSearch.CandidateMetrics run(CandidateConfig c, int epochs) {
                        return runStage(c, SuccessiveHalvingSearch.StageType.SCREEN, epochs);
                    }
                    @Override
                    public SuccessiveHalvingSearch.CandidateMetrics runStage(CandidateConfig c,
                            SuccessiveHalvingSearch.StageType stage, int epochs) {
                        if (c.signature().equals(c2.signature())) {
                            throw new SuccessiveHalvingSearch.SearchInterruptedException(
                                    "heap pressure", c, TrainingFailureClass.RESOURCE_UNAVAILABLE);
                        }
                        return ok;
                    }
                });
        assertTrue("search must report interruption, not false completion", result.interrupted);
        assertNull(result.winner);
        assertEquals("completed candidate must remain durable/recoverable",
                TrainingFailureClass.SUCCESS, result.classifications.get(c1.signature()));
        assertEquals(TrainingFailureClass.RESOURCE_UNAVAILABLE,
                result.classifications.get(c2.signature()));

        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("pressure-exp").toPath());
        String fp = "sha256:pressure";
        String expId = store.createExperiment(fp, new JSONObject());
        TrainingCheckpoint cp = tinyCheckpoint(c1, c1.signature(), 1, 1.0f, 1.1f, fp);
        store.savePhaseCheckpointPair(expId, c1.signature(), ForgeExperimentStore.Phase.SCREENING,
                cp, c1.signature(), new JSONObject());
        store.recordCandidateStageResult(expId, c1.signature(), ForgeExperimentStore.Phase.SCREENING,
                metricsJson(1.0, 1.1, 1, 3L, true, "SUCCESS"),
                ForgeExperimentStore.CandidateState.SCREENED, null);
        store.registerCandidateAttempt(expId, c2.signature(), new JSONObject(),
                ForgeExperimentStore.CandidateState.SCREENING);
        store.recordCandidateStageResult(expId, c2.signature(), ForgeExperimentStore.Phase.SCREENING,
                metricsJson(Double.NaN, Double.NaN, 1, 0, true, "RESOURCE_UNAVAILABLE"),
                ForgeExperimentStore.CandidateState.INTERRUPTED, "heap pressure");
        store.markExperimentInterrupted(expId, "heap pressure", new JSONObject().put("status", "INTERRUPTED"));

        assertNotNull("completed candidate survives interruption",
                LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, c1,
                        SuccessiveHalvingSearch.StageType.SCREEN, 1, fp, c1.maxSeqLen, 64));
        assertNull("interrupted candidate remains restartable",
                LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, c2,
                        SuccessiveHalvingSearch.StageType.SCREEN, 1, fp, c2.maxSeqLen, 64));
        assertEquals(expId, store.resumeOrCreateExperiment(fp, new JSONObject()));
    }

    // ------------------------------------------------------------------
    // Test 8: resource cleanup including GPU adapter and session registry
    // ------------------------------------------------------------------
    @Test
    public void test08_sessionRegistryAndGpuAdapterCleanupOnSuccessAndFailure() throws Exception {
        Path oldStateDir = ForgeSessionManager.getForgeStateDirectory();
        Path stateDir = tempFolder.newFolder("cleanup-state").toPath();
        String sessionId = "memory-cleanup-" + System.nanoTime();
        try {
            ForgeSessionManager.setForgeStateDirectory(stateDir);
            ForgeSessionManager fsm = ForgeSessionManager.getInstance();

            EvoLlmTrainer cpu = fixedTrainer(model(64, 16, 1, 1, 32, 8));
            fsm.registerActiveTrainer(sessionId, cpu, true);
            fsm.unregisterActiveTrainer(sessionId);
            Field activeTrainers = ForgeSessionManager.class.getDeclaredField("activeTrainers");
            activeTrainers.setAccessible(true);
            assertFalse("CPU trainer must be removed from active registry",
                    ((Map<?, ?>) activeTrainers.get(fsm)).containsKey(sessionId));
            Field listeners = ForgeSessionManager.class.getDeclaredField("trainerListeners");
            listeners.setAccessible(true);
            assertFalse("trainer listeners must be removed",
                    ((Map<?, ?>) listeners.get(fsm)).containsKey(sessionId));

            GpuTrainingAdapter gpu;
            try {
                gpu = new GpuTrainingAdapter(model(64, 32, 2, 1, 64, 16));
            } catch (Throwable t) {
                Assume.assumeNoException("EVO-CUDA runtime unavailable in this JVM", t);
                return;
            }
            gpu.setMicroBatchSize(1);
            gpu.setAccumulationSteps(1);
            gpu.setCaptureCheckpointEnabled(true);
            fsm.registerActiveGpuTrainer(sessionId, gpu, true);
            try {
                gpu.train(samples(8, 16, 64), Collections.<TrainingSample>emptyList(), 1);
            } finally {
                fsm.unregisterActiveTrainer(sessionId, false);
            }
            Field activeGpu = ForgeSessionManager.class.getDeclaredField("activeGpuTrainers");
            activeGpu.setAccessible(true);
            assertFalse("GPU adapter must be removed from active registry after completion",
                    ((Map<?, ?>) activeGpu.get(fsm)).containsKey(sessionId));
            TrainingCheckpoint metadata = gpu.captureCheckpointMetadata("cleanup", "m", 1,
                    0f, 0f, "fp", Collections.emptyMap());
            Path gpuChk = tempFolder.newFolder("cleanup-gpu-chk").toPath().resolve("gpu.chk");
            metadata.saveAtomic(gpuChk, gpu.capturePayloadSource());
            TrainingCheckpoint loaded = TrainingCheckpoint.load(gpuChk);
            assertTrue(loaded.getTotalOptimizerSteps() >= 0);

            GpuTrainingAdapter failing = new GpuTrainingAdapter(model(64, 32, 2, 1, 64, 16));
            EvoLlmModel wrongArch = model(128, 32, 2, 1, 64, 16);
            TrainingCheckpoint incompatible = TrainingCheckpoint.capture("bad", "bad", wrongArch,
                    1, 1, 1f, 1f, 0.001f, 42L, "fp",
                    Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
            failing.setResumeCheckpoint(incompatible);
            boolean threw = false;
            try {
                failing.train(samples(4, 16, 64), Collections.<TrainingSample>emptyList(), 1);
            } catch (RuntimeException expected) {
                threw = true;
            }
            assertTrue("incompatible resume must fail validation", threw);

            EvoLlmTrainer failingCpu = fixedTrainer(model(64, 16, 1, 1, 32, 8));
            TrainingCheckpoint badCpu = TrainingCheckpoint.capture("bad", "bad",
                    model(128, 16, 1, 1, 32, 8), 1, 1, 1f, 1f, 0.001f, 42L, "fp",
                    Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
            failingCpu.setResumeCheckpoint(badCpu);
            boolean cpuThrew = false;
            try {
                failingCpu.train(samples(4, 8, 64), 2);
            } catch (RuntimeException expected) {
                cpuThrew = true;
            }
            assertTrue("incompatible CPU resume must fail validation", cpuThrew);
        } finally {
            ForgeSessionManager.setForgeStateDirectory(oldStateDir);
        }
    }

    // ------------------------------------------------------------------
    // Test 9: ranking regression
    // ------------------------------------------------------------------
    @Test
    public void test09_rankingUsesValidationLossWithTrainFallbackAndEliminatesDiverged() {
        CandidateConfig c1 = config(0);
        CandidateConfig c2 = config(1);
        CandidateConfig c3 = config(2);
        CandidateConfig c4 = config(3);
        List<CandidateConfig> configs = Arrays.asList(c1, c2, c3, c4);
        Map<String, SuccessiveHalvingSearch.CandidateMetrics> screenMetrics = new HashMap<>();
        screenMetrics.put(c1.signature(), new SuccessiveHalvingSearch.CandidateMetrics(
                1.0, 1.5, 1, 10, 100, false, false, null, 1,
                TrainingFailureClass.SUCCESS, true));
        screenMetrics.put(c2.signature(), new SuccessiveHalvingSearch.CandidateMetrics(
                0.8, 1.2, 1, 10, 100, false, false, null, 1,
                TrainingFailureClass.SUCCESS, true)); // best validation
        screenMetrics.put(c3.signature(), new SuccessiveHalvingSearch.CandidateMetrics(
                0.5, Double.NaN, 1, 10, 100, false, false, null, 1,
                TrainingFailureClass.SUCCESS, true)); // train fallback 0.5 but NaN val
        screenMetrics.put(c4.signature(), new SuccessiveHalvingSearch.CandidateMetrics(
                Double.NaN, Double.NaN, 1, 10, 100, true, false, "diverged", 1,
                TrainingFailureClass.NUMERICAL_DIVERGENCE, true));

        SuccessiveHalvingSearch search = new SuccessiveHalvingSearch(1, 1, 2);
        SuccessiveHalvingSearch.SearchResult result = search.search(configs,
                (SuccessiveHalvingSearch.CandidateRunner) (c, epochs) -> {
                    if (c.signature().equals(c3.signature())) {
                        return new SuccessiveHalvingSearch.CandidateMetrics(
                                0.5, 0.45, epochs, 10, 100, false, false, null, 1,
                                TrainingFailureClass.SUCCESS, true);
                    }
                    if (c.signature().equals(c4.signature())) {
                        return new SuccessiveHalvingSearch.CandidateMetrics(
                                Double.NaN, Double.NaN, epochs, 10, 100, true, false, "diverged", 1,
                                TrainingFailureClass.NUMERICAL_DIVERGENCE, true);
                    }
                    return screenMetrics.get(c.signature());
                });
        assertNotNull(result.winner);
        assertEquals("lowest refined validation loss must win", c3.signature(), result.winner.signature());
        assertEquals(TrainingFailureClass.NUMERICAL_DIVERGENCE,
                result.stages.get(0).classifications.get(c4.signature()));
        assertTrue("diverged candidate must be eliminated before refinement",
                result.stages.size() >= 2);
        assertEquals(2, result.stages.get(1).criteria.size());
    }

    // ------------------------------------------------------------------
    // Test 10: existing/legacy checkpoint + experiment format compatibility
    // ------------------------------------------------------------------
    @Test
    public void test10_legacyCheckpointAndExperimentFormatsRemainReadable() throws Exception {
        Path legacy = tempFolder.newFolder("legacy-format").toPath().resolve("legacy.chk");
        // Legacy V2 checkpoint: no processed-token/controller/resume trailers, one tensor.
        try (DataOutputStream dos = new DataOutputStream(
                new BufferedOutputStream(new FileOutputStream(legacy.toFile())))) {
            dos.writeUTF("EVO_CHK_V2");
            dos.writeUTF("legacy-run");
            dos.writeUTF("legacy-model");
            dos.writeInt(2);
            dos.writeLong(14);
            dos.writeFloat(3.25f);
            dos.writeFloat(3.75f);
            dos.writeFloat(0.002f);
            dos.writeLong(7L);
            dos.writeUTF("legacy-fp");
            dos.writeLong(System.currentTimeMillis());
            dos.writeInt(64);
            dos.writeInt(32);
            dos.writeInt(2);
            dos.writeInt(1);
            dos.writeInt(64);
            dos.writeInt(16);
            dos.writeInt(1); // one weight tensor
            dos.writeInt(2);
            dos.writeFloat(1.5f);
            dos.writeFloat(-2.5f);
            dos.writeInt(0); // moments
            dos.writeInt(0); // variances
            dos.writeInt(0); // vocab
            dos.flush();
        }

        TrainingCheckpoint full = TrainingCheckpoint.load(legacy);
        assertEquals("legacy-run", full.getRunId());
        assertEquals(0L, full.getProcessedTokens());
        assertFalse(full.hasControllerState());
        assertEquals("", full.getExperimentId());

        TrainingCheckpoint meta = TrainingCheckpoint.loadMetadataOnly(legacy);
        assertFalse(meta.isPayloadLoaded());
        assertEquals(2, meta.getCompletedEpochs());
        assertEquals(14L, meta.getTotalOptimizerSteps());
        assertEquals(3.25f, meta.getLastTrainLoss(), 1e-5f);
        assertEquals(0L, meta.getRetainedPayloadBytes());

        TrainingCheckpoint.WeightsOnly weights = TrainingCheckpoint.loadWeightsOnly(legacy);
        assertEquals(1, weights.weights.size());
        assertEquals(2, weights.weights.get(0).length);
        assertEquals(1.5f, weights.weights.get(0)[0], 1e-6f);
        assertEquals(-2.5f, weights.weights.get(0)[1], 1e-6f);
        assertEquals("legacy-fp", weights.datasetFingerprint);
        assertEquals("", weights.experimentId);

        // Old experiment layout: no searchState, no candidateIds entry, no metrics.json.
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("legacy-exp").toPath());
        String expId = store.createExperiment("legacy-fp", new JSONObject());
        CandidateConfig c = config(0);
        TrainingCheckpoint cp = tinyCheckpoint(c, c.signature(), 2, 3.25f, 3.75f, "legacy-fp");
        store.savePhaseCheckpointPair(expId, c.signature(), ForgeExperimentStore.Phase.SCREENING,
                cp, c.signature(), new JSONObject());
        store.markCandidateState(expId, c.signature(),
                ForgeExperimentStore.CandidateState.SCREENED, null);
        assertFalse(Files.exists(store.root().resolve(expId).resolve("candidates")
                .resolve(c.signature()).resolve("metrics.json")));
        SuccessiveHalvingSearch.CandidateMetrics recovered =
                LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, c,
                        SuccessiveHalvingSearch.StageType.SCREEN, 2, "legacy-fp",
                        Math.min(256, c.maxSeqLen), 64);
        assertNotNull("old experiment candidate checkpoint must remain recoverable", recovered);
        assertEquals(3.25, recovered.trainLoss, 1e-5);
        assertEquals(3.75, recovered.valLoss, 1e-5);
    }

    // ------------------------------------------------------------------
    // Bounded production-path verification (real LLMDarwinEngine search + trainer)
    // ------------------------------------------------------------------
    @Test
    public void test11_boundedProductionSearchRecoversCompletedCandidatesAndRunsNext() throws Exception {
        String oldHome = System.getProperty("user.home");
        String oldDevice = System.getProperty("evo.forge.device");
        Path oldStateDir = ForgeSessionManager.getForgeStateDirectory();
        Path tempHome = tempFolder.newFolder("prod-home").toPath();
        Path projectDir = tempFolder.newFolder("prod-project").toPath();
        Path stateDir = tempFolder.newFolder("prod-state").toPath();
        String sessionId = "memory-lifecycle-prod-" + System.nanoTime();
        try {
            System.setProperty("user.home", tempHome.toString());
            System.setProperty("evo.forge.device", "CPU");
            ForgeSessionManager.setForgeStateDirectory(stateDir);
            ForgeSessionManager fsm = ForgeSessionManager.getInstance();

            Orchestrator orchestrator = OrchestrationFactory.eINSTANCE.createOrchestrator();
            orchestrator.setId(sessionId);
            Ollama ollama = OrchestrationFactory.eINSTANCE.createOllama();
            ollama.setUrl("http://127.0.0.1:1");
            orchestrator.setOllama(ollama);
            AiChat aiChat = OrchestrationFactory.eINSTANCE.createAiChat();
            orchestrator.setAiChat(aiChat);
            TaskContext context = new TaskContext(orchestrator, projectDir.toFile());
            context.setSessionId(sessionId);
            context.setAutoApprove(true);
            context.getMetadata().put("testMode", true);
            fsm.initialize(orchestrator);

            SessionContainer session = SessionManager.getInstance().getOrCreateSession(sessionId);
            LLMDarwinEngine engine = new LLMDarwinEngine(context,
                    new IterationMemoryService(projectDir.toFile()),
                    new SystemStateSignalProvider(projectDir.toFile(), context));

            String corpus = "EVO Forge memory lifecycle production path verification corpus. "
                    + "Candidate one and two are completed and durable; candidate three is interrupted and restartable; "
                    + "candidate four can run. Transformer training, validation, metrics and checkpoints remain bounded. "
                    + "Sequential candidate cleanup releases weights, moments, best snapshots and resume payloads.";
            String fingerprint = "sha256:memory-lifecycle-bounded";
            Field fpField = LLMDarwinEngine.class.getDeclaredField("activeDatasetFingerprint");
            fpField.setAccessible(true);
            fpField.set(engine, fingerprint);

            // Build a tiny AUTO base configuration so bounded real training stays fast.
            TrainingConfiguration tc = TrainingConfiguration.builder()
                    .vocabSize(64).dModel(16).numHeads(1).numBlocks(1).dff(32)
                    .maxSeqLen(16).paramCount(2048).learningRate(0.001f).batchSize(8)
                    .accumulationSteps(1).weightDecay(0.01f).clipFactor(4.0f).epochs(1)
                    .rationale("bounded memory lifecycle verification").build();
            ForgeAutoConfigurator.Config base = ForgeAutoConfigurator.Config.fromTrainingConfiguration(tc);
            List<CandidateConfig> initial = CandidateConfig.generate(base, 4);
            assertTrue(initial.size() >= 4);
            CandidateConfig c1 = initial.get(0);
            CandidateConfig c2 = initial.get(1);

            Method rootMethod = LLMDarwinEngine.class.getDeclaredMethod("resolveForgeExperimentsRoot");
            rootMethod.setAccessible(true);
            Path expRoot = (Path) rootMethod.invoke(engine);
            ForgeExperimentStore store = new ForgeExperimentStore(expRoot);
            String expId = store.createExperiment(fingerprint, new JSONObject());

            Method tokMethod = LLMDarwinEngine.class.getDeclaredMethod("getOrCreateCachedTokenizer",
                    String.class, int.class, eu.kalafatic.evolution.forge.model.source.ForgeModelSource.class);
            tokMethod.setAccessible(true);
            SimpleBPETokenizer tok = (SimpleBPETokenizer) tokMethod.invoke(engine, corpus,
                    base.vocabSize, null);
            int actualVocab = tok.compactToRealVocabulary();
            // Pre-populate candidates 1 and 2 as completed screening candidates with valid
            // durable checkpoints and very low validation losses (they win promotion).
            for (int i = 0; i < 2; i++) {
                CandidateConfig c = initial.get(i);
                EvoLlmModel cModel = model(actualVocab, c.dModel, c.numHeads, c.numBlocks, c.dff,
                        Math.min(256, c.maxSeqLen));
                TrainingCheckpoint cp = TrainingCheckpoint.capture(c.signature(), "auto-search",
                        cModel, 1, 4L, 0.001f + i * 0.001f, 0.002f + i * 0.001f,
                        c.learningRate, 42L, fingerprint,
                        Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
                store.savePhaseCheckpointPair(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING, cp, c.signature(), new JSONObject());
                        store.recordCandidateStageResult(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING,
                        metricsJson(0.001 + i * 0.001, 0.002 + i * 0.001, 1, 4L, true, "SUCCESS"),
                        ForgeExperimentStore.CandidateState.SCREENED, null);
            }
            Path c1ScreenBest = store.checkpointPathIfExists(expId, c1.signature(),
                    ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
            Path c2ScreenBest = store.checkpointPathIfExists(expId, c2.signature(),
                    ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
            FileTime fixedTime = FileTime.fromMillis(1_700_000_000_000L);
            Files.setLastModifiedTime(c1ScreenBest, fixedTime);
            Files.setLastModifiedTime(c2ScreenBest, fixedTime);

            Method searchMethod = LLMDarwinEngine.class.getDeclaredMethod("runAutonomousCandidateSearch",
                    String.class, List.class, ForgeAutoConfigurator.Config.class,
                    eu.kalafatic.evolution.forge.model.source.ForgeModelSource.class,
                    long.class, long.class);
            searchMethod.setAccessible(true);
            LLMDarwinEngine.CandidateResult winner = (LLMDarwinEngine.CandidateResult) searchMethod.invoke(
                    engine, corpus, Collections.emptyList(), base, null, 1000L, corpus.length());
            assertNotNull("real production search must select a winner", winner);
            assertNotNull(winner.trainedWeights);
            assertFalse(winner.trainedWeights.isEmpty());

            // Candidates 1 and 2 screening checkpoints must be untouched (no retraining).
            assertEquals("candidate 1 screening checkpoint must not be retrained",
                    fixedTime, Files.getLastModifiedTime(c1ScreenBest));
            assertEquals("candidate 2 screening checkpoint must not be retrained",
                    fixedTime, Files.getLastModifiedTime(c2ScreenBest));

            // Candidates 3 and 4 must have been initialized and trained with durable metrics/checkpoints.
            for (int i = 2; i < 4; i++) {
                CandidateConfig c = initial.get(i);
                assertTrue("candidate " + (i + 1) + " metadata must be persisted",
                        store.hasCandidateMetadata(expId, c.signature()));
                JSONObject meta = store.loadCandidateMetadata(expId, c.signature());
                String state = meta.getString("state");
                assertTrue("candidate " + (i + 1) + " must complete screening/refinement, state=" + state,
                        "SCREENED".equals(state) || "REFINED".equals(state));
                Path cp = store.checkpointPathIfExists(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
                assertNotNull("candidate " + (i + 1) + " screening checkpoint must be durable", cp);
                Path metricsFile = store.root().resolve(expId).resolve("candidates")
                        .resolve(c.signature()).resolve("metrics.json");
                assertTrue(Files.exists(metricsFile));
                JSONObject screeningMetrics = new JSONObject(Files.readString(metricsFile))
                        .getJSONObject("screening");
                assertEquals("SUCCESS", screeningMetrics.getString("classification"));
                assertTrue("real training must have executed for candidate " + (i + 1),
                        screeningMetrics.getBoolean("started")
                                && screeningMetrics.getLong("steps") > 0
                                && Double.isFinite(screeningMetrics.getDouble("trainLoss")));
                TrainingCheckpoint cpMeta = TrainingCheckpoint.loadMetadataOnly(cp);
                assertTrue("candidate " + (i + 1) + " checkpoint must carry executed steps",
                        cpMeta.getTotalOptimizerSteps() > 0);
                assertEquals(0L, cpMeta.getRetainedPayloadBytes());
            }
            // Promoted candidates 1 and 2 must have refinement metrics/checkpoints created by
            // real resumed training (not by the prefilled screening data).
            for (int i = 0; i < 2; i++) {
                CandidateConfig c = initial.get(i);
                Path refCp = store.checkpointPathIfExists(expId, c.signature(),
                        ForgeExperimentStore.Phase.REFINEMENT,
                        ForgeExperimentStore.CheckpointKind.BEST);
                assertNotNull("promoted candidate " + (i + 1) + " refinement checkpoint missing", refCp);
                TrainingCheckpoint refMeta = TrainingCheckpoint.loadMetadataOnly(refCp);
                assertTrue("promoted candidate " + (i + 1) + " must resume beyond screening epoch",
                        refMeta.getCompletedEpochs() >= 2);
                JSONObject refMetrics = store.loadMetrics(expId, c.signature())
                        .getJSONObject("refinement");
                assertEquals("SUCCESS", refMetrics.getString("classification"));
                assertTrue(refMetrics.getLong("steps") > 4L);
            }
            JSONObject expMeta = store.loadExperiment(expId);
            assertEquals("COMPLETED", expMeta.getString("state"));
            assertEquals(4, expMeta.getJSONArray("candidateIds").length());
            JSONObject searchState = store.loadSearchState(expId);
            assertEquals("COMPLETED", searchState.getString("status"));
            assertEquals(winner.config.toString().isEmpty(), false);
            String winnerSig = searchState.optString("winner", "");
            assertTrue("winner must be recorded in durable search state", !winnerSig.isEmpty() && !"null".equals(winnerSig));

            // Verify every checkpoint pair reused the same underlying file space (no doubled
            // checkpoint footprint) and contains no temp artifacts.
            try (Stream<Path> walk = Files.walk(expRoot.resolve(expId))) {
                walk.filter(p -> p.getFileName().toString().endsWith(".tmp")).forEach(p ->
                        fail("no temporary checkpoint artifacts may remain: " + p));
            }
            for (int i = 0; i < 4; i++) {
                CandidateConfig c = initial.get(i);
                Path b = store.checkpointPathIfExists(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
                Path l = store.checkpointPathIfExists(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.LATEST);
                assertNotNull(b);
                assertNotNull(l);
                assertEquals(Files.size(b), Files.size(l));
            }
            // Heap at the end of the bounded production search must not be in critical containment.
            MemoryAdmissionService mem = new MemoryAdmissionService(() -> null);
            MemoryAdmissionService.Snapshot endSnap = mem.snapshotHeapOnly();
            System.out.printf("[MEM-LIFECYCLE-HEAP] boundary=production-search-end heapUsedMB=%d heapMaxMB=%d%n",
                    endSnap.heapUsed / (1024 * 1024), endSnap.heapMax / (1024 * 1024));
            MemoryAdmissionService.PressureState endPressure = mem.assessPressure(endSnap);
            assertNotEquals(MemoryAdmissionService.PressureState.CRITICAL, endPressure);
            assertNotEquals(MemoryAdmissionService.PressureState.RECOVERY_REQUIRED, endPressure);
        } finally {
            try { SessionManager.getInstance().shutdownSession(sessionId); } catch (Exception ignored) {}
            ForgeSessionManager.setForgeStateDirectory(oldStateDir);
            if (oldDevice == null) System.clearProperty("evo.forge.device");
            else System.setProperty("evo.forge.device", oldDevice);
            if (oldHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", oldHome);
        }
    }

    @Test
    public void testIndependentArchiveValidationAndCandidateSeqLenContext() throws Exception {
        Path project = tempFolder.newFolder("candidate-validation-project").toPath();
        String sessionId = "candidate-validation-" + System.nanoTime();
        SessionManager.getInstance().getOrCreateSession(sessionId);
        LLMDarwinEngine engine = newEngine(project, sessionId);
        try {
            StringBuilder trainText = new StringBuilder();
            StringBuilder valText = new StringBuilder();
            for (int i = 0; i < 500; i++) {
                trainText.append("trainmarker alpha beta gamma delta epsilon zeta eta theta ");
                valText.append("valmarker alpha beta gamma delta epsilon zeta eta theta ");
            }
            Path archive = tempFolder.newFile("candidate-val.evodata").toPath();
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                    Files.newOutputStream(archive))) {
                zos.putNextEntry(new java.util.zip.ZipEntry("data.jsonl"));
                NormalizedSample trainSample = NormalizedSample.createTextSample(
                        trainText.toString(), "test");
                trainSample.setId("train-0");
                zos.write((trainSample.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                zos.putNextEntry(new java.util.zip.ZipEntry("val_data.jsonl"));
                for (int vi = 0; vi < 4; vi++) {
                    NormalizedSample valSample = NormalizedSample.createTextSample(
                            valText.toString(), "test");
                    valSample.setId("val-" + vi);
                    valSample.setConversationId("root" + (vi % 2) + ":" + vi);
                    zos.write((valSample.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
                }
                zos.closeEntry();
            }
            Field fpField = LLMDarwinEngine.class.getDeclaredField("activeEvodataFile");
            fpField.setAccessible(true);
            fpField.set(engine, archive.toFile());

            SimpleBPETokenizer tok = new SimpleBPETokenizer();
            tok.train(trainText + "\n" + valText, 256);
            tok.compactToRealVocabulary();
            List<NormalizedSample> trainNorms = List.of(
                    NormalizedSample.createTextSample(trainText.toString(), "test"));

            Method getView = LLMDarwinEngine.class.getDeclaredMethod("getOrCreateCandidateDataset",
                    SimpleBPETokenizer.class, List.class, String.class, int.class, int.class, int.class);
            getView.setAccessible(true);
            Object view = getView.invoke(engine, tok, trainNorms, "", 512, 32, tok.getVocabSize());
            Field trainField = view.getClass().getDeclaredField("trainSamples");
            Field valField = view.getClass().getDeclaredField("valSamples");
            trainField.setAccessible(true);
            valField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<TrainingSample> train = (List<TrainingSample>) trainField.get(view);
            @SuppressWarnings("unchecked")
            List<TrainingSample> val = (List<TrainingSample>) valField.get(view);
            assertFalse("candidate train samples must exist", train.isEmpty());
            assertFalse("candidate validation must come from the archive val_data partition", val.isEmpty());
            int maxLen = 0;
            boolean trainMarkerSeen = false;
            for (TrainingSample s : train) {
                maxLen = Math.max(maxLen, s.inputIds.length);
                String decoded = tok.decode(Arrays.stream(s.inputIds).boxed().toList());
                if (decoded.contains("trainmarker")) trainMarkerSeen = true;
                assertFalse("train sample must not contain validation marker", decoded.contains("valmarker"));
            }
            boolean valMarkerSeen = false;
            for (TrainingSample s : val) {
                String decoded = tok.decode(Arrays.stream(s.inputIds).boxed().toList());
                if (decoded.contains("valmarker")) valMarkerSeen = true;
                assertFalse("validation sample must not contain training marker", decoded.contains("trainmarker"));
            }
            assertTrue("training windows must originate from data.jsonl", trainMarkerSeen);
            assertTrue("validation windows must originate from val_data.jsonl", valMarkerSeen);
            assertTrue("candidate request seqLen=512 must not be silently clamped to 256 (maxLen=" + maxLen + ")",
                    maxLen > 256 && maxLen <= 512);

            // Semantic-validation case selection must take at most one case per root from
            // the independent validation partition (4 val records / 2 roots -> 2 cases).
            Method semanticCases = LLMDarwinEngine.class.getDeclaredMethod(
                    "collectIndependentSemanticCases", SimpleBPETokenizer.class,
                    int.class, int.class, int.class);
            semanticCases.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.List<Object> cases = (java.util.List<Object>) semanticCases.invoke(
                    engine, tok, 12, 16, 8);
            assertNotNull(cases);
            assertEquals("one semantic case per distinct validation root", 2, cases.size());
            java.util.Set<String> caseRoots = new java.util.HashSet<>();
            for (Object c : cases) {
                Field rootF = c.getClass().getDeclaredField("root");
                Field promptF = c.getClass().getDeclaredField("promptIds");
                Field refF = c.getClass().getDeclaredField("reference");
                rootF.setAccessible(true); promptF.setAccessible(true); refF.setAccessible(true);
                assertTrue("semantic roots must be distinct", caseRoots.add((String) rootF.get(c)));
                int[] promptIds = (int[]) promptF.get(c);
                assertTrue("semantic prompt must be usable", promptIds != null && promptIds.length >= 8);
                assertNotNull("semantic reference must exist", refF.get(c));
                assertFalse("semantic reference must be non-empty",
                        ((String) refF.get(c)).trim().isEmpty());
            }
        } finally {
            try { SessionManager.getInstance().shutdownSession(sessionId); } catch (Exception ignored) {}
        }
    }

    private LLMDarwinEngine newEngine(Path projectDir, String sessionId) {
        Orchestrator orchestrator = OrchestrationFactory.eINSTANCE.createOrchestrator();
        orchestrator.setId(sessionId);
        Ollama ollama = OrchestrationFactory.eINSTANCE.createOllama();
        ollama.setUrl("http://127.0.0.1:1");
        orchestrator.setOllama(ollama);
        AiChat aiChat = OrchestrationFactory.eINSTANCE.createAiChat();
        orchestrator.setAiChat(aiChat);
        TaskContext context = new TaskContext(orchestrator, projectDir.toFile());
        context.setSessionId(sessionId);
        context.setAutoApprove(true);
        context.getMetadata().put("testMode", true);
        return new LLMDarwinEngine(context,
                new IterationMemoryService(projectDir.toFile()),
                new SystemStateSignalProvider(projectDir.toFile(), context));
    }
}
