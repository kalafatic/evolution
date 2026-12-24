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
import eu.kalafatic.evolution.forge.data.api.TrainingBatch;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.impl.DatasetBuilder;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.source.ForgeModelSource;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.model.orchestration.AiChat;
import eu.kalafatic.evolution.model.orchestration.Ollama;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;

import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * Comprehensive JVM memory-architecture verification for Forge:
 * dataset representation, shared immutable datasets, no candidate corpus copies,
 * training allocation behavior, streaming checkpointing, candidate retention,
 * repeated execution, GC behavior, pressure recovery, GPU lifecycle, checkpoint
 * compatibility, search recovery, four-candidate production path and soak stability.
 */
public class ForgeJvmMemoryArchitectureTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final int VOCAB = 64;
    private static final int D_MODEL = 16;
    private static final int HEADS = 1;
    private static final int BLOCKS = 1;
    private static final int DFF = 32;
    private static final int SEQ = 16;

    private static long allocatedBytes() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean) {
            return ((com.sun.management.ThreadMXBean) bean).getThreadAllocatedBytes(Thread.currentThread().getId());
        }
        return -1L;
    }

    private static EvoLlmModel tinyModel(int vocab, int dModel, int heads, int blocks, int dff, int seq) {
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
                ids[i] = (s * 5 + i * 3) % Math.max(2, vocab);
                labels[i] = (ids[i] + 1) % Math.max(2, vocab);
                mask[i] = i > 0;
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(ids, labels, mask, att));
        }
        return out;
    }

    private static EvoLlmTrainer fixedTrainer(EvoLlmModel model) {
        EvoLlmTrainer trainer = new EvoLlmTrainer(model, EvoLlmTrainer.TrainingProfile.EVO_FAST);
        trainer.setMicroBatchSize(2);
        trainer.setAccumulationSteps(1);
        trainer.setValidationSplitRatio(0.0f);
        trainer.setEarlyStoppingEnabled(false);
        trainer.setWarmupSteps(0);
        trainer.setTrainingController(TrainingController.fixed());
        return trainer;
    }

    private static List<NormalizedSample> normalizedSamples(String prefix, int count) {
        List<NormalizedSample> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId(prefix + "-" + i);
            s.setText("EVO Forge memory architecture record " + i + ": "
                    + "streamed corpus records, shared immutable dataset windows, "
                    + "bounded allocation, deterministic checkpoints and ordinary Java GC. "
                    + "Variant " + (i % 7) + " token pattern alpha beta gamma delta.");
            s.recalculateCountsAndHash();
            out.add(s);
        }
        return out;
    }

    private static String corpusText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            sb.append("EVO Forge memory architecture corpus record ").append(i)
                    .append(": transformer training, validation, checkpoints, shared immutable dataset. ")
                    .append("alpha beta gamma delta epsilon zeta theta lambda.\n");
        }
        return sb.toString();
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

    private static TrainingCheckpoint tinyCheckpoint(CandidateConfig c, String candidateId,
                                                     int epochs, float trainLoss, float valLoss,
                                                     String fingerprint) {
        EvoLlmModel m = tinyModel(VOCAB, c.dModel, c.numHeads, c.numBlocks, c.dff,
                Math.min(256, c.maxSeqLen));
        return TrainingCheckpoint.capture(candidateId, "auto-search", m, epochs, epochs * 2L,
                trainLoss, valLoss, c.learningRate, 42L, fingerprint,
                Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
    }

    /** Isolated bounded production harness using real engine, store, tokenizer and trainer. */
    private final class Harness implements AutoCloseable {
        final String oldHome = System.getProperty("user.home");
        final String oldDevice = System.getProperty("evo.forge.device");
        final Path oldStateDir = ForgeSessionManager.getForgeStateDirectory();
        final Path home;
        final Path stateDir;
        final String sessionId;
        final LLMDarwinEngine engine;
        final ForgeExperimentStore store;
        final String fingerprint;
        final String corpus;
        final List<NormalizedSample> normSamples;
        final ForgeAutoConfigurator.Config base;
        final List<CandidateConfig> initial;
        final SimpleBPETokenizer tokenizer;
        final int actualVocab;
        final TrainingConfiguration tinyConfig;

        Harness() throws Exception {
            home = tempFolder.newFolder("jvm-mem-home-" + System.nanoTime()).toPath();
            Path projectDir = tempFolder.newFolder("jvm-mem-project-" + System.nanoTime()).toPath();
            stateDir = tempFolder.newFolder("jvm-mem-state-" + System.nanoTime()).toPath();
            sessionId = "jvm-memory-" + System.nanoTime();
            System.setProperty("user.home", home.toString());
            System.setProperty("evo.forge.device", "CPU");
            ForgeSessionManager.setForgeStateDirectory(stateDir);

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
            ForgeSessionManager.getInstance().initialize(orchestrator);
            SessionManager.getInstance().getOrCreateSession(sessionId);
            engine = new LLMDarwinEngine(context,
                    new IterationMemoryService(projectDir.toFile()),
                    new SystemStateSignalProvider(projectDir.toFile(), context));

            corpus = corpusText();
            fingerprint = "sha256:jvm-memory-" + System.nanoTime();
            org.json.JSONArray arr = new org.json.JSONArray();
            org.json.JSONObject item = new org.json.JSONObject();
            item.put("checked", true);
            item.put("path", projectDir.toString());
            item.put("type", "FOLDER");
            arr.put(item);
            Field fpField = LLMDarwinEngine.class.getDeclaredField("activeDatasetFingerprint");
            fpField.setAccessible(true);
            fpField.set(engine, fingerprint);
            Method rootMethod = LLMDarwinEngine.class.getDeclaredMethod("resolveForgeExperimentsRoot");
            rootMethod.setAccessible(true);
            Path expRoot = (Path) rootMethod.invoke(engine);
            store = new ForgeExperimentStore(expRoot);

            tinyConfig = TrainingConfiguration.builder()
                    .vocabSize(VOCAB).dModel(D_MODEL).numHeads(HEADS).numBlocks(BLOCKS).dff(DFF)
                    .maxSeqLen(SEQ).paramCount(2048).learningRate(0.001f).batchSize(8)
                    .accumulationSteps(1).weightDecay(0.01f).clipFactor(4.0f).epochs(1)
                    .rationale("bounded JVM memory architecture verification").build();
            base = ForgeAutoConfigurator.Config.fromTrainingConfiguration(tinyConfig);
            initial = CandidateConfig.generate(base, 4);
            Method tokMethod = LLMDarwinEngine.class.getDeclaredMethod("getOrCreateCachedTokenizer",
                    String.class, int.class, ForgeModelSource.class);
            tokMethod.setAccessible(true);
            tokenizer = (SimpleBPETokenizer) tokMethod.invoke(engine, corpus, base.vocabSize, null);
            actualVocab = tokenizer.compactToRealVocabulary();
            normSamples = normalizedSamples("norm", 12);
        }

        String search(String expIdPrefill) throws Exception {
            Method searchMethod = LLMDarwinEngine.class.getDeclaredMethod("runAutonomousCandidateSearch",
                    String.class, List.class, ForgeAutoConfigurator.Config.class,
                    ForgeModelSource.class, long.class, long.class);
            searchMethod.setAccessible(true);
            LLMDarwinEngine.CandidateResult winner = (LLMDarwinEngine.CandidateResult) searchMethod.invoke(
                    engine, corpus, normSamples, base, null, 1000L, corpus.length());
            assertNotNull(winner);
            return activeExperimentId();
        }

        String activeExperimentId() throws Exception {
            Field field = LLMDarwinEngine.class.getDeclaredField("activeExperimentId");
            field.setAccessible(true);
            return (String) field.get(engine);
        }

        void prepopulateCompleted(String expId, int completedCount) throws Exception {
            store.createExperiment(fingerprint, new JSONObject());
            // createExperiment generates its own ID; ensure directory matching caller not needed
        }

        String createAndPrepopulate(int completedCount) throws Exception {
            String expId = store.createExperiment(fingerprint, new JSONObject());
            for (int i = 0; i < completedCount; i++) {
                CandidateConfig c = initial.get(i);
                TrainingCheckpoint cp = tinyCheckpoint(c, c.signature(), 1,
                        0.001f + i * 0.001f, 0.002f + i * 0.001f, fingerprint);
                store.savePhaseCheckpointPair(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING, cp, c.signature(), new JSONObject());
                store.recordCandidateStageResult(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING,
                        metricsJson(0.001 + i * 0.001, 0.002 + i * 0.001, 1, 4L, true, "SUCCESS"),
                        ForgeExperimentStore.CandidateState.SCREENED, null);
            }
            return expId;
        }

        Path experimentDir(String expId) {
            return store.root().resolve(expId);
        }

        @Override
        public void close() {
            try { SessionManager.getInstance().shutdownSession(sessionId); } catch (Exception ignored) {}
            ForgeSessionManager.setForgeStateDirectory(oldStateDir);
            if (oldDevice == null) System.clearProperty("evo.forge.device");
            else System.setProperty("evo.forge.device", oldDevice);
            if (oldHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", oldHome);
        }
    }

    // 1. Dataset representation efficiency
    @Test
    public void test01_datasetRepresentationEfficiencyPrimitiveEncoding() {
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        String corpus = corpusText();
        tok.train(corpus, VOCAB);
        tok.compactToRealVocabulary();
        String text = corpus.repeat(8);

        int[] primitive = tok.encodeToIntArray(text);
        List<Integer> boxed = tok.encode(text);
        assertEquals("primitive encoding must produce identical token count", boxed.size(), primitive.length);
        for (int i = 0; i < primitive.length; i++) {
            assertEquals("token id mismatch at " + i, boxed.get(i).intValue(), primitive[i]);
        }
        assertEquals("primitive encoding must avoid boxed Integer collection", int[].class, primitive.getClass());

        int[] encoded = tok.encodeToIntArray(text);
        DatasetBuilder builder = new DatasetBuilder();
        List<NormalizedSample> norms = normalizedSamples("rep", 4);
        List<TrainingSample> training = builder.buildTrainingSamples(norms, tok, SEQ, 20);
        assertFalse(training.isEmpty());
        assertTrue(encoded.length > 0);
        TrainingSample first = training.get(0);
        assertNotNull(first.inputIds);
        assertNotNull(first.labels);
        assertEquals(first.inputIds.length, first.labels.length);

        long before = allocatedBytes();
        for (int i = 0; i < 3; i++) tok.encodeToIntArray(text);
        long primitiveAlloc = allocatedBytes() - before;
        before = allocatedBytes();
        for (int i = 0; i < 3; i++) tok.encode(text);
        long boxedAlloc = allocatedBytes() - before;
        if (primitiveAlloc >= 0 && boxedAlloc >= 0) {
            assertTrue("primitive token API must not allocate more than boxed List<Integer> path (primitive="
                    + primitiveAlloc + ", boxed=" + boxedAlloc + ")", primitiveAlloc <= boxedAlloc);
        }
    }

    // 2. Shared immutable dataset access
    @Test
    public void test02_sharedImmutableDatasetAccess() throws Exception {
        try (Harness h = new Harness()) {
            Method getView = LLMDarwinEngine.class.getDeclaredMethod("getOrCreateCandidateDataset",
                    SimpleBPETokenizer.class, List.class, String.class, int.class, int.class, int.class);
            getView.setAccessible(true);
            Object view1 = getView.invoke(h.engine, h.tokenizer, h.normSamples, h.corpus, SEQ, 500, VOCAB);
            Object view2 = getView.invoke(h.engine, h.tokenizer, h.normSamples, h.corpus, SEQ, 500, VOCAB);
            assertSame("same dataset key must return the same immutable view", view1, view2);
            Field allField = view1.getClass().getDeclaredField("allSamples");
            allField.setAccessible(true);
            List<?> all1 = (List<?>) allField.get(view1);
            List<?> all2 = (List<?>) allField.get(view2);
            Field trainField = view1.getClass().getDeclaredField("trainSamples");
            trainField.setAccessible(true);
            Field valField = view1.getClass().getDeclaredField("valSamples");
            valField.setAccessible(true);
            List<?> train = (List<?>) trainField.get(view1);
            List<?> val = (List<?>) valField.get(view1);
            assertFalse(all1.isEmpty());
            assertSame(all1.get(0), all2.get(0));
            assertSame(all1.get(0), train.get(0));
            if (!val.isEmpty()) {
                assertSame(all1.get(train.size()), val.get(0));
            }
            try {
                ((List<Object>) all1).add(new Object());
                fail("dataset view must be immutable");
            } catch (UnsupportedOperationException expected) {
                // expected
            }
        }
    }

    // 3. No unnecessary candidate-specific corpus copies
    @Test
    public void test03_noUnnecessaryCandidateCorpusCopies() throws Exception {
        try (Harness h = new Harness()) {
            Method getView = LLMDarwinEngine.class.getDeclaredMethod("getOrCreateCandidateDataset",
                    SimpleBPETokenizer.class, List.class, String.class, int.class, int.class, int.class);
            getView.setAccessible(true);
            Object v1 = getView.invoke(h.engine, h.tokenizer, h.normSamples, h.corpus, SEQ, 500, VOCAB);
            Object v2 = getView.invoke(h.engine, h.tokenizer, h.normSamples, h.corpus, SEQ, 500, VOCAB);
            assertSame(v1, v2);
            Field cacheField = LLMDarwinEngine.class.getDeclaredField("cachedCandidateDatasets");
            cacheField.setAccessible(true);
            Map<?, ?> cache = (Map<?, ?>) cacheField.get(h.engine);
            assertEquals("two candidates with same dataset key must share one view", 1, cache.size());
            Field encodedField = LLMDarwinEngine.class.getDeclaredField("cachedEncodedCorpusTokens");
            encodedField.setAccessible(true);
            assertNull("candidate path with normalized samples must not materialize full encoded corpus tokens",
                    encodedField.get(h.engine));
            long before = allocatedBytes();
            getView.invoke(h.engine, h.tokenizer, h.normSamples, h.corpus, SEQ, 500, VOCAB);
            long alloc = allocatedBytes() - before;
            if (alloc >= 0) {
                assertTrue("repeated candidate dataset lookup must be a cheap shared hit", alloc < 2_000_000L);
            }
        }
    }

    // 4. Training allocation behavior
    @Test
    public void test04_trainingAllocationBehaviorAndDataOnlyTensors() {
        assertNotNull("model parameters must keep gradient buffers", tinyModel(16, 8, 2, 1, 16, 8).parameters().get(0).getGrad());
        eu.kalafatic.evolution.forge.math.api.Tensor a = new eu.kalafatic.evolution.forge.math.core.SimpleTensor(8, 8);
        eu.kalafatic.evolution.forge.math.api.Tensor b = new eu.kalafatic.evolution.forge.math.core.SimpleTensor(8, 8);
        eu.kalafatic.evolution.forge.math.api.Tensor product = a.matmul(b);
        assertNull("operation result tensors must not allocate unused gradient arrays", product.getGrad());

        EvoLlmModel model = tinyModel(128, 64, 4, 2, 128, 128);
        EvoLlmTrainer trainer = fixedTrainer(model);
        TrainingBatch batch = new TrainingBatch(
                new int[][]{fillSeq(128, 128)}, new int[][]{fillShifted(128, 128)},
                new float[][]{allOnes(128)}, new float[][]{allOnes(128)});
        // warm up JIT/class initialization
        double warmup = trainer.processMicroBatch(batch, 128L);
        assertTrue(Double.isFinite(warmup));
        long before = allocatedBytes();
        double loss = trainer.processMicroBatch(batch, 128L);
        long alloc = allocatedBytes() - before;
        assertTrue("micro-batch loss must be finite", Double.isFinite(loss));
        if (alloc >= 0) {
            System.out.printf("[JVM-MEMORY-TEST] trainingMicroBatch seq=128 blocks=2 heads=4 allocatedBytes=%d%n", alloc);
            assertTrue("row-wise attention + data-only tensors must keep per-microbatch allocation bounded, got "
                    + alloc + " bytes", alloc < 64L * 1024L * 1024L);
        }
        for (eu.kalafatic.evolution.forge.math.api.Tensor p : model.parameters()) {
            assertNotNull(p.getGrad());
            for (float g : p.getGrad()) assertTrue(Float.isFinite(g));
        }
    }

    private static int[] fillSeq(int seq, int vocab) {
        int[] out = new int[seq];
        for (int i = 0; i < seq; i++) out[i] = (i * 3 + 5) % vocab;
        return out;
    }

    private static int[] fillShifted(int seq, int vocab) {
        int[] out = new int[seq];
        for (int i = 0; i < seq; i++) out[i] = (i * 3 + 6) % vocab;
        return out;
    }

    private static float[] allOnes(int len) {
        float[] out = new float[len];
        Arrays.fill(out, 1.0f);
        return out;
    }

    // 5. Checkpoint serialization efficiency
    @Test
    public void test05_checkpointSerializationEfficiency() throws Exception {
        EvoLlmModel model = tinyModel(256, 64, 4, 2, 128, 32);
        EvoLlmTrainer trainer = fixedTrainer(model);
        trainer.train(samples(4, 32, 256), 1);
        TrainingCheckpoint metadata = trainer.captureCheckpointMetadata("run-stream", "m", 1,
                1.25f, 1.35f, "fp-stream", Collections.emptyMap());
        TrainingCheckpoint.PayloadSource source = trainer.capturePayloadSource();
        int totalParams = 0;
        for (eu.kalafatic.evolution.forge.math.api.Tensor p : model.parameters()) {
            totalParams += p.getData().length;
        }
        long payloadBytes = (long) totalParams * 4L * 2L; // weights + moments/variance (at least)
        Path file = tempFolder.newFolder("stream-chk").toPath().resolve("stream.chk");
        long before = allocatedBytes();
        metadata.saveAtomic(file, source);
        long allocated = allocatedBytes() - before;
        if (allocated >= 0) {
            System.out.printf("[JVM-MEMORY-TEST] streamingCheckpoint payloadBytes=%d allocatedBytes=%d%n",
                    payloadBytes, allocated);
            assertTrue("streaming checkpoint save must not clone the payload in heap (payload="
                    + payloadBytes + ", allocated=" + allocated + ")", allocated < payloadBytes / 2L + 2_000_000L);
        }
        TrainingCheckpoint loaded = TrainingCheckpoint.load(file);
        assertEquals("run-stream", loaded.getRunId());
        assertEquals(1.25f, loaded.getLastTrainLoss(), 1e-5f);
        assertEquals(model.parameters().size(), loaded.getModelWeights().size());
        for (int i = 0; i < model.parameters().size(); i++) {
            assertArrayEquals(model.parameters().get(i).getData(), loaded.getModelWeights().get(i), 0f);
        }
        TrainingCheckpoint meta = TrainingCheckpoint.loadMetadataOnly(file);
        assertFalse(meta.isPayloadLoaded());
        assertEquals(1, meta.getCompletedEpochs());
    }

    // 6. Candidate result retention
    @Test
    public void test06_candidateResultRetention() throws Exception {
        try (Harness h = new Harness()) {
            h.search(null);
            for (Field field : LLMDarwinEngine.class.getDeclaredFields()) {
                assertNotEquals("candidate search must not retain completed checkpoint map",
                        "candidateCheckpoints", field.getName());
                assertNotEquals("candidate search must not retain completed weight snapshot map",
                        "weightSnapshots", field.getName());
            }
            Field cacheField = LLMDarwinEngine.class.getDeclaredField("cachedCandidateDatasets");
            cacheField.setAccessible(true);
            assertTrue("candidate dataset cache must be cleared after search",
                    ((Map<?, ?>) cacheField.get(h.engine)).isEmpty());
            Field expField = LLMDarwinEngine.class.getDeclaredField("activeExperimentId");
            expField.setAccessible(true);
            String expId = (String) expField.get(h.engine);
            JSONObject metadata = h.store.loadExperiment(expId);
            assertTrue(metadata.getJSONArray("candidateIds").length() >= 4);
            for (String candidateId : h.store.listCandidates(expId)) {
                JSONObject cm = h.store.loadCandidateMetadata(expId, candidateId);
                assertFalse("candidate metadata must stay compact (no model weights)",
                        cm.toString().contains("trainedWeights"));
                assertTrue("candidate metadata should reference durable result state",
                        cm.has("state"));
            }
        }
    }

    // 7. Repeated candidate execution (direct real lifecycle)
    @Test
    public void test07_repeatedCandidateExecution() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("repeat-exp").toPath());
        String expId = store.createExperiment("sha256:repeat", new JSONObject());
        String fp = "sha256:repeat";
        for (int i = 0; i < 4; i++) {
            CandidateConfig c = new CandidateConfig(VOCAB + i, D_MODEL, HEADS, BLOCKS, DFF, SEQ,
                    1, 0.001f / (i + 1), 4, 1, 0.01f, 4f, "repeat-" + i);
            EvoLlmModel model = tinyModel(c.vocabSize, c.dModel, c.numHeads, c.numBlocks, c.dff, SEQ);
            EvoLlmTrainer trainer = fixedTrainer(model);
            TrainingResult r = trainer.train(samples(6, SEQ, c.vocabSize), 1);
            assertNotNull(r);
            TrainingCheckpoint metadata = trainer.captureCheckpointMetadata(c.signature(), "m", 1,
                    (float) r.getLastLoss(), (float) r.getLastLoss(), fp, Collections.emptyMap());
            store.savePhaseCheckpointPairStreaming(expId, c.signature(),
                    ForgeExperimentStore.Phase.SCREENING, metadata, trainer.capturePayloadSource(),
                    c.signature(), new JSONObject());
            store.recordCandidateStageResult(expId, c.signature(),
                    ForgeExperimentStore.Phase.SCREENING,
                    metricsJson(r.getLastLoss(), r.getLastLoss(), 1, r.getCompletedSteps(), true, "SUCCESS"),
                    ForgeExperimentStore.CandidateState.SCREENED, null);
            assertNotNull(store.loadCheckpointMetadataOnly(expId, c.signature(),
                    ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST));
        }
        assertEquals(4, store.listCandidates(expId).size());
        assertEquals(4, store.loadExperiment(expId).getJSONArray("candidateIds").length());
        try (Stream<Path> walk = Files.walk(store.root().resolve(expId))) {
            assertTrue("no temporary checkpoint files may remain",
                    walk.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }
    }

    // 8. GC behavior under realistic allocation pressure
    @Test
    public void test08_gcBehaviorUnderRealisticAllocationPressure() throws Exception {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        long beforeUsed = mem.getHeapMemoryUsage().getUsed();
        long gcBefore = totalGcCount();
        byte[][] keepAlive = new byte[32][];
        for (int round = 0; round < 160; round++) {
            for (int i = 0; i < keepAlive.length; i++) {
                keepAlive[i] = new byte[512 * 1024]; // realistic ~16 MB transient burst per round
                keepAlive[i][0] = (byte) round;
            }
            if ((round & 15) == 0) {
                // ordinary loop progress; no System.gc, no artificial collection
                MemoryUsage usage = mem.getHeapMemoryUsage();
                assertTrue("heap must remain below max during allocation pressure",
                        usage.getUsed() < usage.getMax());
            }
        }
        long afterUsed = mem.getHeapMemoryUsage().getUsed();
        long gcAfter = totalGcCount();
        System.out.printf("[JVM-MEMORY-TEST] allocationPressure heapBeforeMB=%d heapAfterMB=%d heapMaxMB=%d gcCountDelta=%d%n",
                beforeUsed / (1024 * 1024), afterUsed / (1024 * 1024),
                mem.getHeapMemoryUsage().getMax() / (1024 * 1024), gcAfter - gcBefore);
        MemoryAdmissionService admission = new MemoryAdmissionService(() -> null);
        MemoryAdmissionService.Snapshot snap = admission.snapshotHeapOnly();
        assertNotEquals(MemoryAdmissionService.PressureState.CRITICAL, admission.assessPressure(snap));
        assertNotEquals(MemoryAdmissionService.PressureState.RECOVERY_REQUIRED, admission.assessPressure(snap));
    }

    private static long totalGcCount() {
        long total = 0L;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = gc.getCollectionCount();
            if (count > 0) total += count;
        }
        return total;
    }

    // 9. Memory pressure recovery
    @Test
    public void test09_memoryPressureRecovery() throws Exception {
        MemoryAdmissionService mem = new MemoryAdmissionService(() -> null);
        assertEquals(MemoryAdmissionService.PressureState.HIGH,
                mem.assessPressure(MemoryAdmissionService.Snapshot.heapSnapshot(80, 100)));
        assertEquals(MemoryAdmissionService.PressureState.CRITICAL,
                mem.assessPressure(MemoryAdmissionService.Snapshot.heapSnapshot(90, 100)));
        assertTrue(mem.assessPressure(MemoryAdmissionService.Snapshot.heapSnapshot(97, 100)).requiresStop());

        CandidateConfig c1 = new CandidateConfig(VOCAB, D_MODEL, HEADS, BLOCKS, DFF, SEQ, 1,
                0.001f, 4, 1, 0.01f, 4f, "c1");
        CandidateConfig c2 = new CandidateConfig(VOCAB, D_MODEL, HEADS, BLOCKS, DFF, SEQ, 1,
                0.0005f, 4, 1, 0.01f, 4f, "c2");
        SuccessiveHalvingSearch.CandidateMetrics ok = new SuccessiveHalvingSearch.CandidateMetrics(
                1.0, 1.1, 1, 3L, 100L, false, false, null, 1L,
                TrainingFailureClass.SUCCESS, true);
        SuccessiveHalvingSearch.SearchResult result = new SuccessiveHalvingSearch(1, 2, 2)
                .search(Arrays.asList(c1, c2), new SuccessiveHalvingSearch.CandidateRunner() {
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
        assertTrue(result.interrupted);
        assertNull(result.winner);
        assertEquals(TrainingFailureClass.SUCCESS, result.classifications.get(c1.signature()));

        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("pressure2").toPath());
        String fp = "sha256:pressure2";
        String expId = store.createExperiment(fp, new JSONObject());
        TrainingCheckpoint cp = tinyCheckpoint(c1, c1.signature(), 1, 1f, 1.1f, fp);
        store.savePhaseCheckpointPair(expId, c1.signature(),
                ForgeExperimentStore.Phase.SCREENING, cp, c1.signature(), new JSONObject());
        store.recordCandidateStageResult(expId, c1.signature(),
                ForgeExperimentStore.Phase.SCREENING,
                metricsJson(1.0, 1.1, 1, 3L, true, "SUCCESS"),
                ForgeExperimentStore.CandidateState.SCREENED, null);
        store.registerCandidateAttempt(expId, c2.signature(), new JSONObject(),
                ForgeExperimentStore.CandidateState.SCREENING);
        store.recordCandidateStageResult(expId, c2.signature(),
                ForgeExperimentStore.Phase.SCREENING,
                metricsJson(Double.NaN, Double.NaN, 1, 0, true, "RESOURCE_UNAVAILABLE"),
                ForgeExperimentStore.CandidateState.INTERRUPTED, "heap pressure");
        store.markExperimentInterrupted(expId, "heap pressure", new JSONObject().put("status", "INTERRUPTED"));
        assertNotNull(LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, c1,
                SuccessiveHalvingSearch.StageType.SCREEN, 1, fp, SEQ, VOCAB));
        assertNull(LLMDarwinEngine.loadRecoverableCandidateStage(store, expId, c2,
                SuccessiveHalvingSearch.StageType.SCREEN, 1, fp, SEQ, VOCAB));
        assertEquals(expId, store.resumeOrCreateExperiment(fp, new JSONObject()));
    }

    // 10. GPU allocation lifecycle
    @Test
    public void test10_gpuAllocationLifecycle() throws Exception {
        EvoLlmModel model = tinyModel(64, 32, 2, 1, 64, 16);
        GpuTrainingAdapter gpu;
        try {
            gpu = new GpuTrainingAdapter(model);
        } catch (Throwable unavailable) {
            Assume.assumeNoException("EVO-CUDA runtime unavailable", unavailable);
            return;
        }
        gpu.setMicroBatchSize(1);
        gpu.setAccumulationSteps(1);
        gpu.setCaptureCheckpointEnabled(true);
        List<TrainingSample> gpuSamples = samples(8, 16, 64);
        gpu.train(gpuSamples, Collections.emptyList(), 1);
        assertTrue("GPU path must have executed optimizer steps", gpu.getOptimizerStepsExecuted() > 0);
        assertNotNull(gpu.getActualDevice());
        assertTrue("GPU adapter must report the CUDA backend, not silent CPU fallback: " + gpu.getBackendName(),
                gpu.getBackendName() != null && gpu.getBackendName().toUpperCase().contains("CUDA"));
        TrainingCheckpoint metadata = gpu.captureCheckpointMetadata("gpu-stream", "m", 1,
                0.5f, 0.6f, "gpu-fp", Collections.emptyMap());
        Path file = tempFolder.newFolder("gpu-stream-chk").toPath().resolve("gpu.chk");
        metadata.saveAtomic(file, gpu.capturePayloadSource());
        TrainingCheckpoint loaded = TrainingCheckpoint.load(file);
        assertEquals("gpu-stream", loaded.getRunId());
        assertTrue(loaded.getTotalOptimizerSteps() > 0);
        assertEquals("gpu-fp", loaded.getDatasetFingerprint());
        // Second bounded run on a fresh adapter verifies repeatability without native leak/OOM.
        EvoLlmModel model2 = tinyModel(64, 32, 2, 1, 64, 16);
        GpuTrainingAdapter gpu2 = new GpuTrainingAdapter(model2);
        gpu2.setMicroBatchSize(1);
        gpu2.setAccumulationSteps(1);
        gpu2.setCaptureCheckpointEnabled(false);
        gpu2.train(gpuSamples, Collections.emptyList(), 1);
        assertTrue(gpu2.getOptimizerStepsExecuted() > 0);
    }

    // 11. Checkpoint compatibility (streaming equals established in-memory capture format)
    @Test
    public void test11_checkpointCompatibilityStreamingFormat() throws Exception {
        EvoLlmModel model = tinyModel(128, 32, 2, 1, 64, 16);
        EvoLlmTrainer trainer = fixedTrainer(model);
        TrainingResult tr = trainer.train(samples(6, 16, 128), samples(2, 16, 128), 1);
        assertNotNull(tr);
        TrainingCheckpoint metadata = trainer.captureCheckpointMetadata("compat", "m", 1,
                (float) tr.getLastLoss(), (float) tr.getValLoss(), "compat-fp",
                Collections.emptyMap());
        Path streamFile = tempFolder.newFolder("compat-stream").toPath().resolve("s.chk");
        metadata.saveAtomic(streamFile, trainer.capturePayloadSource());
        TrainingCheckpoint full = trainer.captureCheckpoint("compat", "m", 1,
                (float) tr.getLastLoss(), (float) tr.getValLoss(), "compat-fp",
                Collections.emptyMap());
        Path fullFile = tempFolder.newFolder("compat-full").toPath().resolve("f.chk");
        full.saveAtomic(fullFile);
        TrainingCheckpoint a = TrainingCheckpoint.load(streamFile);
        TrainingCheckpoint b = TrainingCheckpoint.load(fullFile);
        assertEquals(b.getRunId(), a.getRunId());
        assertEquals(b.getCompletedEpochs(), a.getCompletedEpochs());
        assertEquals(b.getTotalOptimizerSteps(), a.getTotalOptimizerSteps());
        assertEquals(b.getProcessedTokens(), a.getProcessedTokens());
        assertEquals(b.getLastTrainLoss(), a.getLastTrainLoss(), 0f);
        assertEquals(b.getLastValLoss(), a.getLastValLoss(), 0f);
        assertEquals(b.getSchedulerTotalSteps(), a.getSchedulerTotalSteps());
        assertEquals(b.getLossHistory(), a.getLossHistory());
        assertEquals(b.getModelWeights().size(), a.getModelWeights().size());
        for (int i = 0; i < a.getModelWeights().size(); i++) {
            assertArrayEquals(b.getModelWeights().get(i), a.getModelWeights().get(i), 0f);
            assertArrayEquals(b.getAdamWMoments().get(i), a.getAdamWMoments().get(i), 0f);
            assertArrayEquals(b.getAdamWVariances().get(i), a.getAdamWVariances().get(i), 0f);
        }
        assertNotNull(TrainingCheckpoint.loadMetadataOnly(streamFile));
        TrainingCheckpoint.WeightsOnly weights = TrainingCheckpoint.loadWeightsOnly(streamFile);
        assertEquals(a.getModelWeights().size(), weights.weights.size());
    }

    // 12. Search recovery (completed candidates not retrained)
    @Test
    public void test12_searchRecoveryDoesNotRetrainCompletedCandidates() throws Exception {
        try (Harness h = new Harness()) {
            String expId = h.createAndPrepopulate(2);
            Path c1 = h.store.checkpointPathIfExists(expId, h.initial.get(0).signature(),
                    ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
            Path c2 = h.store.checkpointPathIfExists(expId, h.initial.get(1).signature(),
                    ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
            FileTime fixed = FileTime.fromMillis(1_700_000_000_000L);
            Files.setLastModifiedTime(c1, fixed);
            Files.setLastModifiedTime(c2, fixed);
            String selected = h.search(expId);
            assertEquals(expId, selected);
            assertEquals("completed candidate 1 checkpoint must not be retrained",
                    fixed, Files.getLastModifiedTime(c1));
            assertEquals("completed candidate 2 checkpoint must not be retrained",
                    fixed, Files.getLastModifiedTime(c2));
            for (int i = 2; i < 4; i++) {
                assertTrue("candidate " + (i + 1) + " must be initialized",
                        h.store.hasCandidateMetadata(expId, h.initial.get(i).signature()));
            }
            assertEquals("COMPLETED", h.store.loadExperiment(expId).getString("state"));
        }
    }

    // 13. Four-candidate production-path verification
    @Test
    public void test13_fourCandidateProductionPathVerification() throws Exception {
        try (Harness h = new Harness()) {
            MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
            long beforeUsed = mem.getHeapMemoryUsage().getUsed();
            String expId = h.search(null);
            long afterUsed = mem.getHeapMemoryUsage().getUsed();
            assertNotNull(expId);
            JSONObject exp = h.store.loadExperiment(expId);
            assertEquals("COMPLETED", exp.getString("state"));
            assertEquals(4, exp.getJSONArray("candidateIds").length());
            JSONObject searchState = h.store.loadSearchState(expId);
            assertEquals("COMPLETED", searchState.getString("status"));
            assertFalse("winner must be recorded", "null".equals(searchState.optString("winner", "")));
            assertFalse(searchState.optString("winner", "").isEmpty());
            for (int i = 0; i < 4; i++) {
                CandidateConfig c = h.initial.get(i);
                assertTrue(h.store.hasCandidateMetadata(expId, c.signature()));
                Path metrics = h.experimentDir(expId).resolve("candidates")
                        .resolve(c.signature()).resolve("metrics.json");
                assertTrue("durable metrics must exist for candidate " + (i + 1), Files.exists(metrics));
                JSONObject m = new JSONObject(Files.readString(metrics)).getJSONObject("screening");
                assertEquals("SUCCESS", m.getString("classification"));
                assertTrue(m.getLong("steps") > 0);
                assertTrue(Double.isFinite(m.getDouble("trainLoss")));
                Path best = h.store.checkpointPathIfExists(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST);
                Path latest = h.store.checkpointPathIfExists(expId, c.signature(),
                        ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.LATEST);
                assertNotNull(best);
                assertNotNull(latest);
                assertEquals(Files.size(best), Files.size(latest));
                TrainingCheckpoint meta = TrainingCheckpoint.loadMetadataOnly(best);
                assertEquals(0L, meta.getRetainedPayloadBytes());
                assertFalse(meta.isPayloadLoaded());
            }
            System.out.printf("[JVM-MEMORY-TEST] fourCandidateProduction heapBeforeMB=%d heapAfterMB=%d heapMaxMB=%d%n",
                    beforeUsed / (1024 * 1024), afterUsed / (1024 * 1024),
                    mem.getHeapMemoryUsage().getMax() / (1024 * 1024));
            try (Stream<Path> walk = Files.walk(h.experimentDir(expId))) {
                assertTrue("no temporary checkpoint artifacts may remain",
                        walk.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")));
            }
        }
    }

    // 14. Long-running stability (soak)
    @Test
    public void test14_longRunningStabilitySoak() throws Exception {
        try (Harness h = new Harness()) {
            MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
            int totalCandidates = 0;
            for (int round = 0; round < 3; round++) {
                String expId = h.search(null);
                JSONObject exp = h.store.loadExperiment(expId);
                assertEquals("COMPLETED", exp.getString("state"));
                totalCandidates += exp.getJSONArray("candidateIds").length();
                MemoryUsage usage = mem.getHeapMemoryUsage();
                System.out.printf("[JVM-MEMORY-TEST] soakRound=%d candidates=%d heapUsedMB=%d heapMaxMB=%d gcCount=%d%n",
                        round + 1, exp.getJSONArray("candidateIds").length(),
                        usage.getUsed() / (1024 * 1024), usage.getMax() / (1024 * 1024), totalGcCount());
                assertTrue("soak heap must stay below max", usage.getUsed() < usage.getMax());
            }
            assertTrue("soak must exercise at least twelve candidate transitions", totalCandidates >= 12);
            MemoryAdmissionService admission = new MemoryAdmissionService(() -> null);
            MemoryAdmissionService.PressureState pressure =
                    admission.assessPressure(admission.snapshotHeapOnly());
            assertNotEquals(MemoryAdmissionService.PressureState.CRITICAL, pressure);
            assertNotEquals(MemoryAdmissionService.PressureState.RECOVERY_REQUIRED, pressure);
        }
    }
}
