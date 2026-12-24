package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.AiService;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.controller.orchestration.IterationManager;
import eu.kalafatic.evolution.controller.orchestration.KernelFactory;
import eu.kalafatic.evolution.controller.orchestration.OrchestratorResponse;
import eu.kalafatic.evolution.controller.orchestration.SessionContainer;
import eu.kalafatic.evolution.controller.orchestration.SessionManager;
import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.TaskRequest;
import eu.kalafatic.evolution.controller.orchestration.selfdev.IterationMemoryService;
import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.controller.orchestration.selfdev.SystemStateSignalProvider;
import eu.kalafatic.evolution.model.orchestration.AiChat;
import eu.kalafatic.evolution.model.orchestration.Ollama;
import eu.kalafatic.evolution.model.orchestration.OrchestrationFactory;
import eu.kalafatic.evolution.model.orchestration.Orchestrator;
import eu.kalafatic.evolution.model.orchestration.PromptInstructions;
import eu.kalafatic.evolution.forge.controller.service.gpu.CudaDeviceGpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.FallbackGpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionBlockedException;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionResult;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionState;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuInspectionStatus;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuMemoryDiagnostics;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuProcessInfo;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;
import eu.kalafatic.evolution.forge.controller.service.gpu.NvidiaSmiGpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingFailureClass;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingFailureClassifier;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryEstimate;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryEstimator;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryRequest;
import eu.kalafatic.evolution.forge.controller.service.impl.CandidateConfig;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeExperimentStore;
import eu.kalafatic.evolution.forge.controller.service.impl.SuccessiveHalvingSearch;
import eu.kalafatic.evolution.forge.controller.service.sizing.AutoSizingService;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfiler;
import eu.kalafatic.evolution.forge.controller.service.sizing.HardwareProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.view.dialogs.ForgeSettingsDialog;

import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * Regression suite for the production Forge/DARWIN failure where GPU admission rejected
 * every candidate for insufficient VRAM, screening/final workloads used the wrong
 * estimator/budget, AUTO sized from total VRAM, the UI promoted a restored epoch value to
 * an unexplained explicit override, and candidate search repeated resource-blocked work.
 *
 * <p>Scenarios map to the remediation acceptance matrix; scenario 8 (checkpoint recovery
 * including gradient accumulation and scheduler state) is covered by the existing
 * {@code ForgeCheckpointResumeStateRegressionTest}, {@code ForgeGpuBackwardAccumulationRegressionTest}
 * and GPU module {@code GpuCheckpointStateTest} executed in the same focused regression run.</p>
 */
public class ForgeProductionFailureRemediationTest {

    private static final long MIB = 1024L * 1024L;
    private static final long GIB = 1024L * 1024L * 1024L;
    private static final long INCIDENT_FREE = 1_353_711_616L;
    private static final long INCIDENT_TOTAL = 16L * GIB;
    private static final int INCIDENT_VOCAB = 4736;
    private static final int INCIDENT_DMODEL = 1024;
    private static final int INCIDENT_LAYERS = 8;
    private static final int INCIDENT_HEADS = 16;
    private static final int INCIDENT_DFF = 4096;
    private static final long INCIDENT_PARAMS = 143_934_464L;

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class StubInspector implements GpuVramInspector {
        GpuVramSnapshot snapshot;
        StubInspector(GpuVramSnapshot snapshot) { this.snapshot = snapshot; }
        @Override public GpuVramSnapshot inspect() { return snapshot; }
    }

    private static final class SequenceInspector implements GpuVramInspector {
        final List<GpuVramSnapshot> sequence;
        int index;
        SequenceInspector(GpuVramSnapshot... snapshots) {
            this.sequence = List.of(snapshots);
        }
        @Override public GpuVramSnapshot inspect() {
            GpuVramSnapshot s = sequence.get(Math.min(index++, sequence.size() - 1));
            return s;
        }
    }

    private static GpuVramSnapshot snapshot(long freeBytes) {
        long used = Math.max(0L, INCIDENT_TOTAL - freeBytes);
        List<GpuProcessInfo> processes = List.of(
                new GpuProcessInfo(3401320, "/usr/local/lib/ollama/llama-server",
                        14454L * MIB, true, false),
                new GpuProcessInfo(14652, "/usr/libexec/gnome-remote-desktop-daemon",
                        225L * MIB, false, false));
        return new GpuVramSnapshot(GpuInspectionStatus.GPU_AVAILABLE,
                "NVIDIA GeForce RTX 5070 Ti", 0, INCIDENT_TOTAL, used, freeBytes,
                36, 2, "595.112.07", true, processes, "nvidia-smi", "",
                System.currentTimeMillis());
    }

    private static DatasetProfile profile(long tokens) {
        String corpus = "evolution genome data management system transformer pipeline record stream";
        return DatasetProfiler.profileCorpus(corpus, tokens, 100L, tokens * 4L, 200_000);
    }

    /** Constructor order: vocab, hidden, layers, heads, dff, seqLen, microBatch, accumulation. */
    private static TrainingMemoryRequest request(int vocab, int hidden, int layers, int heads,
                                                 int dff, int seqLen, int microBatch, int accumulation,
                                                 String workload) {
        return new TrainingMemoryRequest(vocab, hidden, layers, heads, dff, seqLen,
                microBatch, accumulation, workload);
    }

    private static TrainingMemoryRequest requestFor(TrainingConfiguration tc, String workload) {
        int micro = Math.max(1, tc.batchSize / Math.max(1, tc.accumulationSteps));
        return request(tc.vocabSize, tc.dModel, tc.numBlocks, tc.numHeads, tc.dff,
                tc.maxSeqLen, micro, tc.accumulationSteps, workload);
    }

    private static long requiredWithMargin(TrainingMemoryEstimate est) {
        return est.requiredBytes
                + Math.round(est.requiredBytes * GpuAdmissionService.DEFAULT_SAFETY_MARGIN_RATIO);
    }

    // ------------------------------------------------------------------
    // Scenario 1: insufficient VRAM is NOT_STARTED and not numerical divergence
    // ------------------------------------------------------------------
    @Test
    public void scenario1_insufficientVramIsNotStartedNoDivergenceOrCheckpoint() throws Exception {
        TrainingMemoryRequest req = request(INCIDENT_VOCAB, INCIDENT_DMODEL, INCIDENT_LAYERS,
                INCIDENT_HEADS, INCIDENT_DFF, 256, 4, 2, "candidate-screening");
        GpuAdmissionService service = new GpuAdmissionService(new StubInspector(snapshot(INCIDENT_FREE)));
        GpuAdmissionResult result = service.preflight(req);

        assertEquals(GpuAdmissionState.INSUFFICIENT_VRAM, result.state);
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, result.failureClass());
        assertFalse(result.admittedForGpu());
        assertTrue("admission deficit must be positive", result.deficitBytes > 0);
        assertTrue("admissible bytes must account for shared reserves", result.admissibleBytes < INCIDENT_FREE);
        assertTrue("safety reserve must be reported", result.safetyReserveBytes > 0);
        assertTrue("ENR coexistence reserve must be reported", result.enrReserveBytes > 0);
        assertNotNull(result.estimate);
        for (String component : new String[] {"weights", "gradients", "optimizer",
                "decayMask", "activations", "workspace"}) {
            assertTrue("estimate must expose component " + component,
                    result.estimate.components.containsKey(component));
            assertTrue(result.estimate.components.get(component) > 0);
        }
        assertTrue("message must carry workload + occupancy diagnostics: " + result.message,
                result.message.contains("candidate-screening")
                        && result.message.contains("llama-server")
                        && result.message.contains("ollama")
                        && result.message.contains("deficit="));

        JSONObject admissionJson = GpuMemoryDiagnostics.admissionJson(result);
        assertEquals("INSUFFICIENT_VRAM", admissionJson.getString("classification"));
        assertEquals(2, admissionJson.getJSONObject("snapshot")
                .getJSONArray("processes").length());
        assertTrue(admissionJson.getJSONObject("estimate").getJSONObject("components")
                .has("decayMask"));

        GpuAdmissionBlockedException blocked = new GpuAdmissionBlockedException(
                "GPU admission failed", result.state, result);
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, blocked.failureClass());

        SuccessiveHalvingSearch.CandidateMetrics notStarted =
                new SuccessiveHalvingSearch.CandidateMetrics(Double.NaN, Double.NaN, 1,
                        0, 0, false, false, "insufficient vram", 5L,
                        TrainingFailureClass.INSUFFICIENT_VRAM, false);
        assertTrue("resource-blocked candidate must not be usable", !notStarted.usable());
        assertFalse("resource block is NOT numerical divergence", notStarted.diverged);
        assertFalse("candidate must be NOT_STARTED", notStarted.started);
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, notStarted.failureClass);

        CandidateConfig candidate = new CandidateConfig(INCIDENT_VOCAB, INCIDENT_DMODEL,
                INCIDENT_HEADS, INCIDENT_LAYERS, INCIDENT_DFF, 256, 3, 3e-4f, 8, 4,
                0.01f, 4.0f, "incident");
        SuccessiveHalvingSearch.SearchResult search = new SuccessiveHalvingSearch(1, 2, 2)
                .search(List.of(candidate), (cfg, epochs) -> notStarted);
        assertNull("blocked candidate must not be promoted to winner", search.winner);
        assertTrue(search.notStarted);
        assertTrue(search.allResourceBlocked());
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, search.dominantFailureClass());

        // No candidate checkpoint / export artifact is produced for a refusal that never started.
        Path root = tempFolder.newFolder("recourse-experiments").toPath();
        ForgeExperimentStore store = new ForgeExperimentStore(root);
        String expId = store.createExperiment("sha256:incident", new JSONObject());
        assertTrue(store.listCandidates(expId).isEmpty());
        try (Stream<Path> walk = Files.walk(root)) {
            assertTrue("no checkpoint may be written before training starts",
                    walk.noneMatch(p -> p.getFileName().toString().endsWith(".chk")));
        }
    }

    // ------------------------------------------------------------------
    // Scenario 2: resource-adjusted AUTO selects an admissible configuration
    // ------------------------------------------------------------------
    @Test
    public void scenario2_resourceAdjustedAutoSelectsFeasibleConfiguration() {
        long budget = GpuAdmissionService.usableBudgetBytes(INCIDENT_TOTAL, INCIDENT_FREE);
        assertTrue(budget > 0);
        assertTrue("budget must exclude reserves and be far below incident free",
                budget < INCIDENT_FREE);
        HardwareProfile hw = new HardwareProfile(true, budget, 16L * GIB, 3000.0, 0);
        TrainingConfiguration tc = AutoSizingService.selectBest(profile(80_000_000L), hw,
                INCIDENT_VOCAB);
        assertNotNull("resource-adjusted AUTO must find a feasible configuration", tc);
        assertTrue("selected configuration must be smaller than the incident model: "
                        + tc.configurationId(),
                tc.paramCount < INCIDENT_PARAMS);
        assertTrue("estimated requirement must fit the live budget",
                tc.estimatedVramBytes <= budget);
        assertTrue("rationale must expose VRAM requirement breakdown",
                tc.rationale.contains("vramRequiredWithMargin="));
        assertEquals(INCIDENT_VOCAB, tc.vocabSize);

        TrainingMemoryRequest finalReq = requestFor(tc, "final-refinement");
        GpuAdmissionResult admitted = new GpuAdmissionService(
                new StubInspector(snapshot(INCIDENT_FREE))).preflight(finalReq);
        assertEquals("AUTO-selected config must pass the same admission gate: " + admitted.message,
                GpuAdmissionState.READY_GPU, admitted.state);
        assertTrue(admitted.admittedForGpu());
    }

    // ------------------------------------------------------------------
    // Scenario 3: no feasible GPU configuration terminates cleanly
    // ------------------------------------------------------------------
    @Test
    public void scenario3_noFeasibleGpuTerminatesCleanly() {
        long free = 200L * MIB;
        long budget = GpuAdmissionService.usableBudgetBytes(INCIDENT_TOTAL, free);
        assertEquals("ENR coexistence reserve alone exceeds this free VRAM", 0L, budget);
        HardwareProfile hw = new HardwareProfile(true, budget, 16L * GIB, 3000.0, 0);
        DatasetProfile p = profile(80_000_000L);

        assertTrue(AutoSizingService.generateCandidates(p, hw, 6, INCIDENT_VOCAB).isEmpty());
        assertNull(AutoSizingService.selectBest(p, hw, INCIDENT_VOCAB));

        ForgeAutoConfigurator.Config legacyBase =
                ForgeAutoConfigurator.suggest(80_000_000L, INCIDENT_TOTAL);
        assertTrue("fallback must not fabricate a resource-infeasible candidate",
                eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine
                        .buildResourceAwareFallbackCandidates(p, hw, legacyBase, true,
                                Set.of()).isEmpty());

        TrainingMemoryRequest req = request(INCIDENT_VOCAB, INCIDENT_DMODEL, INCIDENT_LAYERS,
                INCIDENT_HEADS, INCIDENT_DFF, 256, 4, 2, "candidate-screening");
        GpuAdmissionResult result = new GpuAdmissionService(
                new StubInspector(snapshot(free))).preflight(req);
        assertEquals(GpuAdmissionState.INSUFFICIENT_VRAM, result.state);
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, result.failureClass());
        assertEquals(TrainingFailureClass.RESOURCE_UNAVAILABLE,
                TrainingFailureClassifier.forStopReason("no feasible configuration", false, false, false));
        assertEquals(TrainingFailureClass.RESOURCE_UNAVAILABLE,
                TrainingFailureClassifier.forAdmissionState(GpuAdmissionState.GPU_UNAVAILABLE));
    }

    // ------------------------------------------------------------------
    // Scenario 4: resource recovery recomputes from fresh snapshots
    // ------------------------------------------------------------------
    @Test
    public void scenario4_resourceRecoveryRecomputesAutoAndAdmission() {
        DatasetProfile p = profile(80_000_000L);
        long lowBudget = GpuAdmissionService.usableBudgetBytes(INCIDENT_TOTAL, INCIDENT_FREE);
        long highBudget = GpuAdmissionService.usableBudgetBytes(INCIDENT_TOTAL, INCIDENT_TOTAL);
        assertTrue(highBudget > lowBudget);
        HardwareProfile lowHw = new HardwareProfile(true, lowBudget, 16L * GIB, 3000.0, 0);
        HardwareProfile highHw = new HardwareProfile(true, highBudget, 16L * GIB, 3000.0, 0);

        TrainingConfiguration low = AutoSizingService.selectBest(p, lowHw, INCIDENT_VOCAB);
        TrainingConfiguration high = AutoSizingService.selectBest(p, highHw, INCIDENT_VOCAB);
        assertNotNull(low);
        assertNotNull(high);
        assertTrue("recovered resources must allow higher-capacity selection: low="
                        + low.paramCount + " high=" + high.paramCount,
                high.paramCount > low.paramCount);

        GpuAdmissionService service = new GpuAdmissionService(new SequenceInspector(
                snapshot(INCIDENT_FREE), snapshot(INCIDENT_TOTAL)));
        TrainingMemoryRequest highReq = requestFor(high, "final-refinement");
        GpuAdmissionResult rejected = service.preflight(highReq);
        assertEquals(GpuAdmissionState.INSUFFICIENT_VRAM, rejected.state);
        GpuAdmissionResult recovered = service.recheck(highReq);
        assertEquals("recheck must use fresh inspection and admit after recovery",
                GpuAdmissionState.READY_GPU, recovered.state);
        assertNotSame("fresh snapshot required", rejected.snapshot, recovered.snapshot);

        ForgeAutoConfigurator.Config base =
                ForgeAutoConfigurator.Config.fromTrainingConfiguration(low);
        List<CandidateConfig> lowFallback = LLMDarwinEngine.buildResourceAwareFallbackCandidates(
                p, lowHw, base, false, Set.of());
        assertFalse(lowFallback.isEmpty());
        Set<String> attempted = new HashSet<>();
        for (CandidateConfig c : lowFallback) attempted.add(c.signature());
        assertTrue("unchanged resources must not repeat attempted candidates",
                LLMDarwinEngine.buildResourceAwareFallbackCandidates(
                        p, lowHw, base, false, attempted).isEmpty());
        List<CandidateConfig> recoveredFallback = LLMDarwinEngine.buildResourceAwareFallbackCandidates(
                p, highHw, base, true, attempted);
        assertFalse("recovered resources must recompute feasible fallback candidates",
                recoveredFallback.isEmpty());
    }

    // ------------------------------------------------------------------
    // Scenario 5: UI/default vs explicit epoch provenance
    // ------------------------------------------------------------------
    @Test
    public void scenario5_explicitUiEpochProvenanceIsRecordedAndDefaultIsNotExplicit() throws Exception {
        ForgeSettingsDialog restored = new ForgeSettingsDialog(
                null, "AUTO", 10, "Stage 1", 1.0, null, null);
        JSONObject restoredUi = restored.getUiStateJson();
        assertEquals(10, restoredUi.getInt("epochs"));
        assertFalse("restored persisted epochs must not be marked explicit by value alone",
                restoredUi.optBoolean("epochsExplicitlySet", false));
        assertEquals("ui-restored", restoredUi.getString("epochsSource"));

        LLMDarwinEngine.EpochDecision noOverride =
                LLMDarwinEngine.resolveEpochDecision(3, true, restoredUi);
        assertEquals("AUTO 3 epochs must not become an unexplained 10-epoch override",
                3, noOverride.effectiveEpochs);
        assertFalse(noOverride.overrideApplied);
        assertEquals("auto-derived", noOverride.source);

        restored.setEpochProvenance(true, "ui-user-edit");
        JSONObject explicitUi = restored.getUiStateJson();
        assertTrue(explicitUi.getBoolean("epochsExplicitlySet"));
        assertEquals("ui-user-edit", explicitUi.getString("epochsSource"));
        LLMDarwinEngine.EpochDecision explicitDecision =
                LLMDarwinEngine.resolveEpochDecision(3, true, explicitUi);
        assertEquals(10, explicitDecision.effectiveEpochs);
        assertTrue(explicitDecision.overrideApplied);
        assertEquals("ui-user-edit", explicitDecision.source);

        ForgeAutoConfigurator.Config base =
                ForgeAutoConfigurator.suggest(80_000_000L, INCIDENT_TOTAL);
        ForgeAutoConfigurator.Config overridden = LLMDarwinEngine.applyEpochOverride(
                base, true, 10, explicitDecision.source);
        assertEquals("ui-user-edit", overridden.epochOverrideSource);
        assertEquals(base.epochs, overridden.autoEpochs);
        assertEquals(10, overridden.epochs);

        JSONObject legacy = new JSONObject();
        legacy.put("epochs", 10);
        legacy.put("epochsExplicitlySet", true);
        LLMDarwinEngine.EpochDecision legacyDecision =
                LLMDarwinEngine.resolveEpochDecision(3, true, legacy);
        assertEquals(10, legacyDecision.effectiveEpochs);
        assertEquals("legacy persisted explicit provenance must be labelled honestly",
                "uiState.epochs(legacy-explicit)", legacyDecision.source);
        assertFalse("hardcoded incident source string must not be fabricated",
                legacyDecision.source.contains("epochsExplicitlySet=true"));

        ForgeSettingsDialog defaultDialog = new ForgeSettingsDialog(
                null, "AUTO", 4, "Stage 1", 1.0, null, null);
        JSONObject defaultUi = defaultDialog.getUiStateJson();
        assertFalse(defaultUi.getBoolean("epochsExplicitlySet"));
        assertEquals("ui-default", defaultUi.getString("epochsSource"));

        // Web UI must not default to an unexplained 10 and must record explicit provenance.
        Path html = repoRoot().resolve(
                "eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/forge.html");
        if (Files.exists(html)) {
            String content = Files.readString(html);
            assertTrue(content.contains("id=\"epochs\" value=\"4\""));
            assertTrue(content.contains("uiState.epochs || 4"));
            assertTrue(content.contains("persistUiState('epochsSource', 'web-ui-user-edit')"));
        }
    }

    private static Path repoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path pom = dir.resolve("pom.xml");
            if (Files.isRegularFile(pom)) {
                try {
                    String text = Files.readString(pom);
                    if (text.contains("<packaging>pom</packaging>") && text.contains("<modules>")) {
                        return dir;
                    }
                } catch (Exception ignored) {
                }
            }
            dir = dir.getParent();
        }
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().getParent();
    }

    // ------------------------------------------------------------------
    // Scenario 6: screening and final refinement have separate workloads/admission
    // ------------------------------------------------------------------
    @Test
    public void scenario6_screeningAndFinalRefinementUseSeparateWorkloads() {
        TrainingMemoryEstimator estimator = new TrainingMemoryEstimator();
        TrainingMemoryRequest screen = request(INCIDENT_VOCAB, 512, 4, 8, 2048,
                256, 4, 2, "candidate-screening");
        TrainingMemoryRequest finalReq = request(INCIDENT_VOCAB, 512, 4, 8, 2048,
                2048, 4, 4, "final-refinement");
        TrainingMemoryEstimate screenEst = estimator.estimate(screen);
        TrainingMemoryEstimate finalEst = estimator.estimate(finalReq);
        assertNotNull(screenEst);
        assertNotNull(finalEst);
        assertTrue("final workload must need more activation memory",
                finalEst.components.get("activations") > screenEst.components.get("activations"));
        long screenReq = requiredWithMargin(screenEst);
        long finalReqWithMargin = requiredWithMargin(finalEst);
        assertTrue(finalReqWithMargin > screenReq + 512L * MIB);

        // Pick free VRAM that admits screening but rejects the full final workload.
        long free = (long) Math.ceil((screenReq + 512L * MIB) / 0.9) + 16L * MIB;
        GpuVramSnapshot snap = snapshot(free);
        GpuAdmissionService service = new GpuAdmissionService(new StubInspector(snap));
        GpuAdmissionResult screenResult = service.preflight(screen);
        GpuAdmissionResult finalResult = service.preflight(finalReq);
        assertEquals(GpuAdmissionState.READY_GPU, screenResult.state);
        assertEquals(GpuAdmissionState.INSUFFICIENT_VRAM, finalResult.state);
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, finalResult.failureClass());
        assertTrue(screenResult.message.contains("candidate-screening"));
        assertTrue(finalResult.message.contains("final-refinement"));
        assertNotEquals("screening and final admission must not share the same estimate",
                screenEst.requiredBytes, finalEst.requiredBytes);
    }

    // ------------------------------------------------------------------
    // Scenario 7: candidate failure classification covers every class
    // ------------------------------------------------------------------
    @Test
    public void scenario7_candidateFailureClassificationCoversAllClasses() {
        assertEquals(TrainingFailureClass.SUCCESS,
                TrainingFailureClassifier.forAdmissionState(GpuAdmissionState.READY_GPU));
        assertEquals(TrainingFailureClass.SUCCESS,
                TrainingFailureClassifier.forAdmissionState(GpuAdmissionState.READY_CPU));
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM,
                TrainingFailureClassifier.forAdmissionState(GpuAdmissionState.INSUFFICIENT_VRAM));
        assertEquals(TrainingFailureClass.RESOURCE_UNAVAILABLE,
                TrainingFailureClassifier.forAdmissionState(GpuAdmissionState.GPU_UNAVAILABLE));
        assertEquals(TrainingFailureClass.RESOURCE_UNAVAILABLE,
                TrainingFailureClassifier.forAdmissionState(GpuAdmissionState.MEMORY_ESTIMATION_FAILED));
        assertEquals(TrainingFailureClass.RESOURCE_UNAVAILABLE,
                TrainingFailureClassifier.forAdmissionState(GpuAdmissionState.INSPECTION_FAILED));
        assertEquals(TrainingFailureClass.CANCELLED,
                TrainingFailureClassifier.forAdmissionState(GpuAdmissionState.USER_CANCELLED));

        GpuAdmissionBlockedException vramBlocked = new GpuAdmissionBlockedException(
                "insufficient vram deficit=1", GpuAdmissionState.INSUFFICIENT_VRAM, null);
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM,
                TrainingFailureClassifier.forThrowable(vramBlocked, false));
        GpuAdmissionBlockedException gpuUnavailable = new GpuAdmissionBlockedException(
                "gpu unavailable", GpuAdmissionState.GPU_UNAVAILABLE, null);
        assertEquals(TrainingFailureClass.RESOURCE_UNAVAILABLE,
                TrainingFailureClassifier.forThrowable(gpuUnavailable, false));
        assertEquals(TrainingFailureClass.NUMERICAL_DIVERGENCE,
                TrainingFailureClassifier.forThrowable(
                        new IllegalStateException("non-finite training loss"), false));
        assertEquals(TrainingFailureClass.VALIDATION_FAILED,
                TrainingFailureClassifier.forThrowable(
                        new IllegalStateException("non-finite validation loss"), false));
        assertEquals(TrainingFailureClass.TRAINING_FAILED,
                TrainingFailureClassifier.forThrowable(new RuntimeException("engine failure"), false));
        assertEquals(TrainingFailureClass.TIMEOUT,
                TrainingFailureClassifier.forThrowable(new RuntimeException(
                        new TimeoutException("timed out")), false));
        assertEquals(TrainingFailureClass.CANCELLED,
                TrainingFailureClassifier.forThrowable(
                        new RuntimeException("cancelled by user"), false));

        CandidateConfig candidate = new CandidateConfig(INCIDENT_VOCAB, 128, 2, 2, 512,
                256, 3, 1e-3f, 8, 4, 0.01f, 4.0f, "classification");
        SuccessiveHalvingSearch.CandidateMetrics insufficient =
                new SuccessiveHalvingSearch.CandidateMetrics(Double.NaN, Double.NaN, 1, 0, 0,
                        false, false, "insufficient vram", 1L,
                        TrainingFailureClass.INSUFFICIENT_VRAM, false);
        SuccessiveHalvingSearch.CandidateMetrics validation =
                new SuccessiveHalvingSearch.CandidateMetrics(Double.NaN, Double.NaN, 1, 2, 10,
                        false, false, "non-finite validation loss", 2L,
                        TrainingFailureClass.VALIDATION_FAILED, true);
        SuccessiveHalvingSearch.CandidateMetrics success =
                new SuccessiveHalvingSearch.CandidateMetrics(3.0, 3.1, 1, 2, 10,
                        false, false, null, 3L, TrainingFailureClass.SUCCESS, true);
        SuccessiveHalvingSearch.SearchResult result = new SuccessiveHalvingSearch(1, 2, 2)
                .search(List.of(candidate), (cfg, epochs) -> {
                    if (epochs == 1) return insufficient;
                    throw new AssertionError("resource-blocked candidate must not be refined");
                });
        assertNull(result.winner);
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, result.classifications.get(candidate.signature()));
        assertFalse(validation.usable());
        assertTrue(success.usable());
        assertEquals(TrainingFailureClass.SUCCESS, success.failureClass);
        assertTrue(TrainingFailureClass.INSUFFICIENT_VRAM.isResourceBlocked());
        assertTrue(TrainingFailureClass.RESOURCE_UNAVAILABLE.isResourceBlocked());
        assertFalse(TrainingFailureClass.NUMERICAL_DIVERGENCE.isResourceBlocked());
    }

    // ------------------------------------------------------------------
    // Scenario 9: real GPU integration, or BLOCKED with measured reason if occupied
    // ------------------------------------------------------------------
    @Test
    public void scenario9_realGpuIntegrationOrBlockedWithMeasuredReason() {
        GpuVramInspector inspector = new FallbackGpuVramInspector(
                new NvidiaSmiGpuVramInspector(), new CudaDeviceGpuVramInspector());
        GpuVramSnapshot measured = inspector.inspect();
        System.out.println("[FORGE-GPU-INTEGRATION] measured " + measured.occupancySummary());
        Assume.assumeTrue("BLOCKED: GPU not measurable: " + measured.occupancySummary(),
                measured != null && measured.isMeasured());

        TrainingMemoryRequest tiny = request(64, 32, 1, 4, 64, 32, 1, 1, "real-gpu-integration");
        GpuAdmissionResult admission = new GpuAdmissionService(inspector).preflight(tiny);
        System.out.println("[FORGE-GPU-INTEGRATION] admission " + admission.diagnosticSummary());

        // Same live inspection for the production-scale workload: when the GPU is occupied
        // it must be cleanly classified as INSUFFICIENT_VRAM (never bypassed/forced).
        TrainingMemoryRequest production = request(INCIDENT_VOCAB, INCIDENT_DMODEL,
                INCIDENT_LAYERS, INCIDENT_HEADS, INCIDENT_DFF, 256, 4, 2,
                "production-scale-real-gpu-check");
        GpuAdmissionResult productionAdmission = new GpuAdmissionService(inspector).preflight(production);
        System.out.println("[FORGE-GPU-INTEGRATION] production-scale state="
                + productionAdmission.state + " classification=" + productionAdmission.failureClass()
                + " " + productionAdmission.diagnosticSummary());
        if (!productionAdmission.admittedForGpu()) {
            assertEquals(GpuAdmissionState.INSUFFICIENT_VRAM, productionAdmission.state);
            assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, productionAdmission.failureClass());
        }

        Assume.assumeTrue("BLOCKED: insufficient free VRAM for real GPU integration: "
                        + admission.diagnosticSummary(),
                admission.admittedForGpu());

        List<TrainingSample> samples = new ArrayList<>();
        for (int s = 0; s < 2; s++) {
            int len = 16;
            int[] ids = new int[len], labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                ids[i] = (s * 7 + i * 3) % 64;
                labels[i] = (i + 1 < len) ? ids[i + 1] : (ids[i] + 1) % 64;
                mask[i] = true;
                att[i] = 1.0f;
            }
            samples.add(new TrainingSample(ids, labels, mask, att));
        }

        EvoLlmModel model = new EvoLlmModel(64, 32, 4, 1, 64, 32, "rope");
        GpuTrainingAdapter gpu = new GpuTrainingAdapter(model);
        gpu.setMicroBatchSize(1);
        gpu.setAccumulationSteps(1);
        gpu.setValidationSplitRatio(0.0f);
        gpu.setInitialLearningRate(1e-3f);
        gpu.setEarlyStoppingEnabled(false);
        float[] before = gpu.flattenWeights().clone();
        gpu.train(samples, 1);
        float[] after = gpu.flattenWeights();
        assertTrue("real GPU training must execute optimizer steps", gpu.getOptimizerStepsExecuted() > 0);
        double diff = 0.0;
        for (int i = 0; i < before.length; i++) {
            diff = Math.max(diff, Math.abs(before[i] - after[i]));
        }
        assertTrue("real GPU training must update weights (delta=" + diff + ")", diff > 0.0);
        assertFalse("loss history must be non-empty", gpu.getLossHistory().isEmpty());
        assertTrue("loss must be finite",
                Double.isFinite(gpu.getLossHistory().get(gpu.getLossHistory().size() - 1)));
        GpuVramSnapshot afterSnapshot = inspector.inspect();
        JSONObject enrAfter = GpuMemoryDiagnostics.enrRuntimeJson();
        System.out.println("[FORGE-GPU-INTEGRATION] after " + afterSnapshot.occupancySummary()
                + " enr=" + enrAfter);
        if (enrAfter.optBoolean("available", false)) {
            assertEquals("session allocations must be released after training",
                    0L, enrAfter.optLong("allocatedBytes", -1L));
            assertEquals(0L, enrAfter.optLong("activeAllocationCount", -1L));
        }
    }

    // ------------------------------------------------------------------
    // Scenario 10: deterministic reproduction of the original incident
    // ------------------------------------------------------------------
    @Test
    public void scenario10_deterministicReproductionOfOriginalIncident() {
        // Exact arithmetic from the production log: old estimator under-counted canonical
        // parameters (110,362,624 vs 143,934,464) and activation scratch, producing
        // required=2,602,146,202 and deficit=1,248,434,586 bytes at free=1,353,711,616.
        long oldParams = (long) INCIDENT_VOCAB * INCIDENT_DMODEL
                + (long) INCIDENT_LAYERS * (4L * INCIDENT_DMODEL * INCIDENT_DMODEL
                        + 2L * INCIDENT_DMODEL * INCIDENT_DFF)
                + (long) INCIDENT_DMODEL * INCIDENT_VOCAB;
        assertEquals(110_362_624L, oldParams);
        long oldActivations = 8L * 256L * INCIDENT_DMODEL * INCIDENT_LAYERS * 2L * 4L;
        long oldBase = oldParams * 16L + oldActivations + 256L * 1024L * 1024L;
        long oldRequiredWithMargin = oldBase + Math.round(oldBase * 0.2);
        assertEquals("must reproduce production required bytes", 2_602_146_202L, oldRequiredWithMargin);
        assertEquals("must reproduce production deficit", 1_248_434_586L,
                oldRequiredWithMargin - INCIDENT_FREE);

        TrainingMemoryRequest incidentScreening = request(INCIDENT_VOCAB, INCIDENT_DMODEL,
                INCIDENT_LAYERS, INCIDENT_HEADS, INCIDENT_DFF, 256, 4, 2, "candidate-screening");
        TrainingMemoryEstimate newEstimate = new TrainingMemoryEstimator().estimate(incidentScreening);
        assertNotNull(newEstimate);
        assertTrue(newEstimate.complete);
        assertEquals("new estimator uses canonical parameter count",
                INCIDENT_PARAMS * 4L, newEstimate.components.get("weights").longValue());
        assertTrue("new estimator accounts for decay mask",
                newEstimate.components.get("decayMask") == INCIDENT_PARAMS * 4L);
        assertTrue("new required base must exceed the legacy under-estimate",
                newEstimate.requiredBytes > oldBase);

        GpuAdmissionService occupiedService = new GpuAdmissionService(
                new StubInspector(snapshot(INCIDENT_FREE)));
        GpuAdmissionResult incidentResult = occupiedService.preflight(incidentScreening);
        assertEquals("incident screening candidate must be rejected on occupied GPU",
                GpuAdmissionState.INSUFFICIENT_VRAM, incidentResult.state);
        assertEquals(TrainingFailureClass.INSUFFICIENT_VRAM, incidentResult.failureClass());

        DatasetProfile p = profile(80_000_000L);
        long idleBudget = GpuAdmissionService.usableBudgetBytes(INCIDENT_TOTAL, INCIDENT_TOTAL);
        TrainingConfiguration idle = AutoSizingService.selectBest(p,
                new HardwareProfile(true, idleBudget, 16L * GIB, 3000.0, 0), INCIDENT_VOCAB);
        assertNotNull(idle);
        assertTrue("idle GPU must select a balanced, data-proportionate architecture instead of the "
                        + "over-sized incident model (" + idle.paramCount + " vs " + INCIDENT_PARAMS + ")",
                idle.paramCount < INCIDENT_PARAMS && idle.paramCount >= 1_000_000L);
        assertEquals("AUTO sizing must preserve the canonical parameter formula",
                ForgeAutoConfigurator.countParameters(idle.vocabSize, idle.dModel, idle.numHeads,
                        idle.numBlocks, idle.dff), idle.paramCount);
        assertTrue("balanced sizing rationale must expose measured target and fragmentation",
                idle.rationale.contains("targetParams=") && idle.rationale.contains("fragmentation="));
        assertTrue("resource-aware sizing reduces sequence length instead of admitting an infeasible workload",
                idle.maxSeqLen < 4096);
        assertTrue(idle.estimatedVramBytes <= idleBudget);

        long occupiedBudget = GpuAdmissionService.usableBudgetBytes(INCIDENT_TOTAL, INCIDENT_FREE);
        TrainingConfiguration adjusted = AutoSizingService.selectBest(p,
                new HardwareProfile(true, occupiedBudget, 16L * GIB, 3000.0, 0), INCIDENT_VOCAB);
        assertNotNull(adjusted);
        assertTrue("on the occupied GPU, AUTO selects a smaller feasible architecture",
                adjusted.paramCount < INCIDENT_PARAMS);
        GpuAdmissionResult adjustedResult = occupiedService.preflight(
                requestFor(adjusted, "final-refinement"));
        assertEquals("resource-adjusted AUTO must be admissible on the same occupied snapshot",
                GpuAdmissionState.READY_GPU, adjustedResult.state);
    }
    // ------------------------------------------------------------------
    // Additional bounded production-path verification (real DARWIN/Forge flow)
    // ------------------------------------------------------------------
    @Test
    public void scenario11_boundedProductionDarwinForgeCpuPathUsesProvenanceAndCompletes() throws Exception {
        String oldHome = System.getProperty("user.home");
        String oldDevice = System.getProperty("evo.forge.device");
        Path oldStateDir = ForgeSessionManager.getForgeStateDirectory();
        Path tempHome = tempFolder.newFolder("e2e-home").toPath();
        Path projectDir = tempFolder.newFolder("e2e-project").toPath();
        Path stateDir = tempFolder.newFolder("e2e-state").toPath();
        String sessionId = "forge-remediation-e2e-" + System.nanoTime();
        SessionContainer session = null;
        try {
            System.setProperty("user.home", tempHome.toString());
            System.setProperty("evo.forge.device", "CPU");
            ForgeSessionManager.setForgeStateDirectory(stateDir);

            Path dataset = tempFolder.newFile("bounded-corpus.txt").toPath();
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < 60; i++) {
                text.append("EVO Forge learning record ").append(i)
                        .append(": transformer models learn patterns from structured text; ")
                        .append("dataset preparation, tokenizer fitting, training, validation and export ")
                        .append("are executed in an isolated bounded test instance.\\n");
            }
            Files.writeString(dataset, text.toString(), StandardCharsets.UTF_8);

            Orchestrator orchestrator = OrchestrationFactory.eINSTANCE.createOrchestrator();
            orchestrator.setId(sessionId);
            Ollama ollama = OrchestrationFactory.eINSTANCE.createOllama();
            ollama.setUrl("http://127.0.0.1:1"); // unreachable in test: no external Ollama changes
            orchestrator.setOllama(ollama);
            AiChat aiChat = OrchestrationFactory.eINSTANCE.createAiChat();
            PromptInstructions instructions = OrchestrationFactory.eINSTANCE.createPromptInstructions();
            instructions.setPreferredMaxIterations(1);
            aiChat.setPromptInstructions(instructions);
            orchestrator.setAiChat(aiChat);

            TaskContext context = new TaskContext(orchestrator, projectDir.toFile());
            context.setSessionId(sessionId);
            context.setAutoApprove(true);
            context.getMetadata().put("testMode", true);
            context.setAiService(new AiService() {
                @Override
                public String sendRequest(Orchestrator orch, String prompt, float temperature,
                                           String proxyUrl, TaskContext ctx, String forcedModel) {
                    return "{\"category\": \"TASK\", \"confidence\": 0.95, \"reasoning\": \"test\"}";
                }

                @Override
                public eu.kalafatic.evolution.controller.orchestration.llm.LlmResponse sendLlmRequest(
                        Orchestrator orch, String prompt, float temperature, String proxyUrl,
                        TaskContext ctx, String forcedModel) {
                    return eu.kalafatic.evolution.controller.orchestration.llm.LlmResponse.finalOnly("Test");
                }
            });

            ForgeSessionManager fsm = ForgeSessionManager.getInstance();
            fsm.initialize(orchestrator);
            JSONObject datasets = new JSONObject();
            // DatasetItem JSON shape used by the Forge Settings dialog.
            org.json.JSONArray arr = new org.json.JSONArray();
            JSONObject item = new JSONObject();
            item.put("checked", true);
            item.put("path", dataset.toString());
            item.put("type", "FILE");
            arr.put(item);
            fsm.updateUiState(sessionId, "datasets", arr.toString());
            fsm.updateUiState(sessionId, "modelSize", "NANO");
            fsm.updateUiState(sessionId, "epochs", 1);
            fsm.updateUiState(sessionId, "epochsExplicitlySet", true);
            fsm.updateUiState(sessionId, "epochsSource", "ui-user-edit");
            fsm.updateUiState(sessionId, "generations", 1);
            fsm.updateUiState(sessionId, "datasetAllowQualifiedWithWarnings", true);

            session = SessionManager.getInstance().getOrCreateSession(sessionId);
            LLMDarwinEngine engine = new LLMDarwinEngine(context,
                    new IterationMemoryService(projectDir.toFile()),
                    new SystemStateSignalProvider(projectDir.toFile(), context));
            IterationManager manager = KernelFactory.create(engine, context, session, context.getAiService());
            session.setIterationManager(manager);

            OrchestratorResponse response = engine.orchestrateEvolution(
                    new TaskRequest("Train forge model", projectDir.toFile()), manager);
            assertNotNull(response);
            Path forgeOutput = tempHome.resolve("workspace").resolve("forge-output");
            assertTrue("production DARWIN/Forge path must create its isolated output under temp home",
                    Files.isDirectory(forgeOutput));
            boolean foundReport = false;
            boolean foundEvo = false;
            try (Stream<Path> walk = Files.walk(forgeOutput)) {
                List<Path> paths = walk.collect(java.util.stream.Collectors.toList());
                for (Path p : paths) {
                    if (p.getFileName().toString().equals("training-report.json")) {
                        foundReport = true;
                        JSONObject report = new JSONObject(Files.readString(p));
                        assertEquals("EXPLICIT_PRESET", report.optString("architectureSource"));
                        assertEquals("ui-user-edit", report.optString("epochsOverrideSource"));
                        assertEquals(1, report.optInt("effectiveEpochs", -1));
                    }
                    if (p.getFileName().toString().endsWith(".evo")) {
                        foundEvo = true;
                    }
                }
            }
            assertTrue("production path must produce training-report.json", foundReport);
            assertTrue("production path must produce the exported .evo artifact", foundEvo);
        } finally {
            try {
                if (session != null) {
                    SessionManager.getInstance().shutdownSession(sessionId);
                }
            } catch (Exception ignored) {
            }
            ForgeSessionManager.setForgeStateDirectory(oldStateDir);
            if (oldDevice == null) System.clearProperty("evo.forge.device");
            else System.setProperty("evo.forge.device", oldDevice);
            if (oldHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", oldHome);
        }
    }

}
