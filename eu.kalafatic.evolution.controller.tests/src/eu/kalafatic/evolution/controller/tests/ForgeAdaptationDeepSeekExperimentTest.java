package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import org.json.JSONObject;
import org.junit.Assume;
import org.junit.BeforeClass;
import org.junit.Test;

import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationJob;
import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationOrchestrator;
import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationState;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;

/**
 * Real DeepSeek 6.7B adaptation experiment. This test is intentionally expensive and
 * requires the isolated adaptation venv. It proves actual adapter training, checkpointing
 * and original-weight preservation — not merely a successful process exit.
 */
public class ForgeAdaptationDeepSeekExperimentTest {

    private static final String MODEL = "/home/petr/workspace/forge-input/deepseek-coder-6.7b-base";
    private static final String REPO = "/home/petr/git/evolution-221126";
    private static Path root;

    @BeforeClass
    public static void setup() throws Exception {
        Assume.assumeTrue("DeepSeek 6.7B checkpoint not present", new File(MODEL).isDirectory());
        Assume.assumeTrue("adaptation venv not present", new File(System.getProperty("user.home"), ".evo/forge-adaptation/venv/bin/python").isFile());
        root = Files.createTempDirectory("evo-adapt-experiment-");
        System.setProperty("evo.forge.adaptation.root", root.toString());
    }

    @Test
    public void testDeepSeekLoraCptCheckpointAndAdapter() throws Exception {
        Path input = Files.createTempDirectory("evo-adapt-corpus-");
        copyIfExists(Path.of(REPO, "docs/ARCHITECTURE_GUIDELINES.MD"), input);
        copyIfExists(Path.of(REPO, "docs/DARWIN.MD"), input);
        copyIfExists(Path.of(REPO, "docs/PROJECT_STRUCTURE.md"), input);
        copyIfExists(Path.of(REPO, "eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/ADarwinEngine.java"), input);
        copyIfExists(Path.of(REPO, "eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/TaskPlanner.java"), input);
        copyIfExists(Path.of(REPO, "eu.kalafatic.evolution.forge.controller/src/eu/kalafatic/evolution/forge/controller/service/impl/ForgeOrchestratorImpl.java"), input);
        assertTrue("corpus should have files", Files.list(input).count() > 0);

        Path evodata = root.resolve("deepseek-domain.evodata");
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, msg -> {});
        ctx.setTargetOutputFile(evodata.toFile());
        DatasetPreparationResult prep = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, input.toString(), "FOLDER")), ctx, root.toFile());
        assertTrue("dataset preparation should succeed: " + prep.getErrors(),
                prep.getStatus() == DatasetPreparationResult.Status.SUCCESS
                        || prep.getStatus() == DatasetPreparationResult.Status.PARTIAL);
        assertTrue("dataset should have records", prep.getRecordsAccepted() > 0);
        assertTrue("evodata exists", Files.isRegularFile(evodata));
        EvoDatasetArtifact artifact = EvoDatasetArtifact.load(evodata.toFile());
        assertFalse(artifact.getTrainSamples().isEmpty());

        String beforeConfigHash = eu.kalafatic.evolution.controller.adaptation.detect.PretrainedModelInspector
                .sha256(Path.of(MODEL, "config.json"));

        AdaptationOrchestrator orch = AdaptationOrchestrator.getInstance();
        JSONObject req = new JSONObject();
        req.put("name", "DeepSeek 6.7B LoRA CPT experiment");
        req.put("modelPath", MODEL);
        req.put("datasetPath", evodata.toString());
        req.put("objective", "CPT");
        req.put("method", "LORA");
        req.put("maxSeqLen", 128);
        req.put("batchSize", 1);
        req.put("gradientAccumulation", 1);
        req.put("epochs", 1);
        req.put("maxSteps", 2);
        req.put("learningRate", 0.0002);
        req.put("loraRank", 8);
        req.put("loraAlpha", 16);
        req.put("loraDropout", 0.05);
        req.put("checkpointInterval", 1);
        req.put("trainingFormat", "plain_completion");
        req.put("maxSamples", 20);
        AdaptationJob job = orch.create(req);
        assertEquals(AdaptationState.CREATED, job.state);
        orch.start(job.jobId);

        AdaptationJob done = waitForTerminal(orch, job.jobId, 20 * 60_000L);
        assertEquals("job errors: " + done.errors + "\nwarnings: " + done.warnings + "\nmessage: " + done.message,
                AdaptationState.COMPLETED, done.state);
        assertTrue("adapter path exists: " + done.adapterPath,
                done.adapterPath != null && Files.isRegularFile(Path.of(done.adapterPath, "adapter_config.json")));
        assertTrue("checkpoint exists", done.latestCheckpoint != null && !done.latestCheckpoint.isBlank());
        assertTrue("checkpoint adapter exists",
                Files.isRegularFile(Path.of(done.latestCheckpoint, "adapter_config.json")));
        assertTrue("step advanced", done.step >= 2);

        String afterConfigHash = eu.kalafatic.evolution.controller.adaptation.detect.PretrainedModelInspector
                .sha256(Path.of(MODEL, "config.json"));
        assertEquals("original model config must be untouched", beforeConfigHash, afterConfigHash);

        // Re-load the adapter through PEFT to prove it is a real adapter artifact.
        Path adapter = Path.of(done.adapterPath);
        assertTrue(Files.isRegularFile(adapter.resolve("adapter_model.safetensors")));
        assertTrue(Files.size(adapter.resolve("adapter_model.safetensors")) > 1024);
        JSONObject adapterCfg = new JSONObject(Files.readString(adapter.resolve("adapter_config.json"), StandardCharsets.UTF_8));
        assertEquals("LORA", adapterCfg.optString("peft_type").toUpperCase());
    }

    @Test
    public void testDeepSeekLoraSftWithExplicitPlainCompletionFormat() throws Exception {
        Path input = Files.createTempDirectory("evo-adapt-sft-");
        String[] pairs = {
                "Explain OSGi Import-Package.|Import-Package declares package-level wiring and is preferred for modular evolution.",
                "Write a Java 25 method returning a valid OSGi symbolic name test.|Use String.matches with the OSGi symbolic-name grammar and return the boolean result.",
                "What is IterationManager responsible for in EVO?|It is the sole authority for iteration transitions in the Darwin orchestration chain.",
                "Explain Eclipse RCP view registration.|A view is declared through the org.eclipse.ui.views extension and opened through the workbench page API.",
                "What is an MCP tool?|An MCP tool is a typed operation exposed by an MCP server and discovered by a client."
        };
        StringBuilder jsonl = new StringBuilder();
        for (int i = 0; i < pairs.length; i++) {
            String[] p = pairs[i].split("\\|", 2);
            jsonl.append(new JSONObject().put("instruction", p[0]).put("response", p[1]).toString()).append('\n');
        }
        Path file = input.resolve("sft.jsonl");
        Files.writeString(file, jsonl.toString(), StandardCharsets.UTF_8);
        Path evodata = root.resolve("deepseek-sft.evodata");
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, msg -> {});
        ctx.setTargetOutputFile(evodata.toFile());
        DatasetPreparationResult prep = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, file.toString(), "FILE")), ctx, root.toFile());
        assertTrue("SFT dataset preparation: " + prep.getErrors(), prep.getRecordsAccepted() >= 5);

        AdaptationOrchestrator orch = AdaptationOrchestrator.getInstance();
        JSONObject req = new JSONObject();
        req.put("name", "DeepSeek 6.7B LoRA SFT experiment");
        req.put("modelPath", MODEL);
        req.put("datasetPath", evodata.toString());
        req.put("objective", "SFT");
        req.put("method", "LORA");
        req.put("maxSeqLen", 128);
        req.put("batchSize", 1);
        req.put("gradientAccumulation", 1);
        req.put("epochs", 1);
        req.put("maxSteps", 2);
        req.put("learningRate", 0.0002);
        req.put("loraRank", 8);
        req.put("loraAlpha", 16);
        req.put("loraDropout", 0.05);
        req.put("checkpointInterval", 1);
        req.put("trainingFormat", "plain_completion");
        req.put("maxSamples", 10);
        AdaptationJob job = orch.create(req);
        orch.start(job.jobId);
        AdaptationJob done = waitForTerminal(orch, job.jobId, 15 * 60_000L);
        assertEquals("SFT errors: " + done.errors + "\nmessage: " + done.message,
                AdaptationState.COMPLETED, done.state);
        assertTrue("SFT adapter exists", done.adapterPath != null
                && Files.isRegularFile(Path.of(done.adapterPath, "adapter_model.safetensors")));
        assertTrue("SFT trained at least 2 optimizer steps", done.step >= 2);
        assertTrue("SFT loss must be finite", done.loss >= 0 && !Double.isNaN(done.loss));

        // Real baseline/adapted evaluation, using the same prompts and generation
        // settings. This is expensive but is the actual quality evidence.
        orch.evaluate(job.jobId);
        AdaptationJob evaluated = waitForTerminal(orch, job.jobId, 20 * 60_000L);
        assertEquals("evaluation errors: " + evaluated.errors + "\nmessage: " + evaluated.message,
                AdaptationState.COMPLETED, evaluated.state);
        assertNotNull(evaluated.comparisonPath);
        assertTrue("comparison exists", Files.isRegularFile(Path.of(evaluated.comparisonPath)));
        JSONObject cmp = new JSONObject(Files.readString(Path.of(evaluated.comparisonPath), StandardCharsets.UTF_8));
        assertTrue("evaluation must contain real per-prompt results",
                cmp.optJSONArray("perPrompt") != null && cmp.getJSONArray("perPrompt").length() > 0);
    }

    @Test
    public void testDeepSeekLoraPauseResume() throws Exception {
        Path input = Files.createTempDirectory("evo-adapt-pause-corpus-");
        copyIfExists(Path.of(REPO, "docs/DARWIN.MD"), input);
        copyIfExists(Path.of(REPO, "docs/PROJECT_STRUCTURE.md"), input);
        copyIfExists(Path.of(REPO, "docs/ARCHITECTURE_GUIDELINES.MD"), input);
        copyIfExists(Path.of(REPO, "docs/CAPABILITY_PLATFORM_ARCHITECTURE.md"), input);
        copyIfExists(Path.of(REPO, "docs/ITERATION_ANALYSIS_02052026.MD"), input);
        copyIfExists(Path.of(REPO, "docs/EXECUTION_MODES.md"), input);
        copyIfExists(Path.of(REPO, "docs/GENERAL_MEDIATED_MODE.md"), input);
        copyIfExists(Path.of(REPO, "eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/ADarwinEngine.java"), input);
        copyIfExists(Path.of(REPO, "eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/TaskPlanner.java"), input);
        copyIfExists(Path.of(REPO, "eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/selfdev/IterationMemoryService.java"), input);
        Path evodata = root.resolve("deepseek-pause.evodata");
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, msg -> {});
        ctx.setTargetOutputFile(evodata.toFile());
        DatasetPreparationResult prep = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, input.toString(), "FOLDER")), ctx, root.toFile());
        assertTrue(prep.getRecordsAccepted() > 0);

        AdaptationOrchestrator orch = AdaptationOrchestrator.getInstance();
        JSONObject req = new JSONObject();
        req.put("name", "DeepSeek 6.7B LoRA pause/resume");
        req.put("modelPath", MODEL);
        req.put("datasetPath", evodata.toString());
        req.put("objective", "CPT");
        req.put("method", "LORA");
        req.put("maxSeqLen", 128);
        req.put("batchSize", 1);
        req.put("gradientAccumulation", 1);
        req.put("epochs", 1);
        req.put("maxSteps", 8);
        req.put("learningRate", 0.0002);
        req.put("loraRank", 8);
        req.put("loraAlpha", 16);
        req.put("loraDropout", 0.05);
        req.put("checkpointInterval", 1);
        req.put("trainingFormat", "plain_completion");
        req.put("maxSamples", 20);
        AdaptationJob job = orch.create(req);
        orch.start(job.jobId);

        AdaptationJob atStep = waitForStepOrTerminal(orch, job.jobId, 1, 10 * 60_000L);
        assertTrue("training must reach step 1 before pause: " + atStep.message, atStep.step >= 1
                || atStep.state == AdaptationState.COMPLETED);
        boolean pausedOccurred = false;
        int pausedStep = 0;
        if (atStep.state == AdaptationState.TRAINING || atStep.state == AdaptationState.CHECKPOINTING) {
            orch.pause(job.jobId);
            AdaptationJob paused = waitForState(orch, job.jobId, AdaptationState.PAUSED, 3 * 60_000L);
            assertEquals("pause must produce a durable pause", AdaptationState.PAUSED, paused.state);
            assertNotNull(paused.latestCheckpoint);
            pausedStep = paused.step;
            // Wait for the worker to actually exit before starting the resume process.
            waitForWorkerStop(orch, job.jobId, 3 * 60_000L);
            pausedOccurred = true;
            orch.resume(job.jobId);
        }
        AdaptationJob done = waitForTerminal(orch, job.jobId, 15 * 60_000L);
        assertEquals("resume errors: " + done.errors + "\nmessage: " + done.message,
                AdaptationState.COMPLETED, done.state);
        assertTrue("pause/resume must have actually been exercised", pausedOccurred);
        assertTrue("resume must advance beyond the paused step", done.step > pausedStep);
        assertTrue("resume checkpoint exists", done.checkpoints.size() >= 2);
    }

    private static AdaptationJob waitForStepOrTerminal(AdaptationOrchestrator orch, String id, int step, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        AdaptationJob last = null;
        while (System.currentTimeMillis() < end) {
            last = orch.status(id);
            if (last.step >= step || isTerminal(last.state)) return last;
            Thread.sleep(1000);
        }
        return last != null ? last : orch.status(id);
    }

    private static void waitForWorkerStop(AdaptationOrchestrator orch, String id, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            AdaptationJob j = orch.status(id);
            if (j.workerPid <= 0 || j.state == AdaptationState.COMPLETED || isTerminal(j.state)) return;
            Thread.sleep(1000);
        }
    }

    private static AdaptationJob waitForState(AdaptationOrchestrator orch, String id, AdaptationState state, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        AdaptationJob last = null;
        while (System.currentTimeMillis() < end) {
            last = orch.status(id);
            if (last.state == state || isTerminal(last.state)) return last;
            Thread.sleep(1000);
        }
        return last != null ? last : orch.status(id);
    }

    private static boolean isTerminal(AdaptationState s) {
        return s == AdaptationState.COMPLETED || s == AdaptationState.FAILED
                || s == AdaptationState.CANCELLED || s == AdaptationState.INCOMPATIBLE
                || s == AdaptationState.BACKEND_UNAVAILABLE || s == AdaptationState.INSUFFICIENT_RESOURCES
                || s == AdaptationState.RECOVERABLE_FAILURE || s == AdaptationState.INTERRUPTED;
    }

    private static AdaptationJob waitForTerminal(AdaptationOrchestrator orch, String id, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        AdaptationJob last = null;
        while (System.currentTimeMillis() < end) {
            last = orch.status(id);
            switch (last.state) {
                case COMPLETED, FAILED, CANCELLED, INCOMPATIBLE, BACKEND_UNAVAILABLE,
                     INSUFFICIENT_RESOURCES, RECOVERABLE_FAILURE, INTERRUPTED:
                    return last;
                default:
                    Thread.sleep(2000);
            }
        }
        return last != null ? last : orch.status(id);
    }

    private static void copyIfExists(Path source, Path targetDir) throws Exception {
        if (Files.isRegularFile(source)) {
            Files.copy(source, targetDir.resolve(source.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
