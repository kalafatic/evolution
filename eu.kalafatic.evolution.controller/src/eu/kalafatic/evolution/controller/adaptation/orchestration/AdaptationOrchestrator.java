package eu.kalafatic.evolution.controller.adaptation.orchestration;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.controller.adaptation.backend.AdaptationBackend;
import eu.kalafatic.evolution.controller.adaptation.backend.BackendCapabilities;
import eu.kalafatic.evolution.controller.adaptation.backend.ProcessAdaptationBackend;
import eu.kalafatic.evolution.controller.adaptation.data.AdaptationDatasetInfo;
import eu.kalafatic.evolution.controller.adaptation.data.AdaptationDatasetReader;
import eu.kalafatic.evolution.controller.adaptation.detect.AdaptationMemoryEstimator;
import eu.kalafatic.evolution.controller.adaptation.detect.CapabilityStatus;
import eu.kalafatic.evolution.controller.adaptation.detect.Compatibility;
import eu.kalafatic.evolution.controller.adaptation.detect.DetectionResult;
import eu.kalafatic.evolution.controller.adaptation.detect.ModelCompatibilityReport;
import eu.kalafatic.evolution.controller.adaptation.detect.PretrainedModelInspector;
import eu.kalafatic.evolution.controller.adaptation.detect.TrainingMode;
import eu.kalafatic.evolution.controller.adaptation.detect.TrainingModeDetector;
import eu.kalafatic.evolution.controller.adaptation.registry.DeploymentRegistry;
import eu.kalafatic.evolution.controller.adaptation.registry.DeploymentService;
import eu.kalafatic.evolution.controller.adaptation.registry.OllamaSmokeTester;

/**
 * Owns adaptation jobs, worker lifecycle, persistence, telemetry and transitions.
 * It is the only Java entry point the UI/server uses.
 */
public final class AdaptationOrchestrator {

    private static final AdaptationOrchestrator INSTANCE = new AdaptationOrchestrator();

    private final AdaptationJobStore store;
    private final eu.kalafatic.evolution.controller.adaptation.registry.AdaptationExperimentStore experiments;
    private final PretrainedModelInspector inspector;
    private final TrainingModeDetector detector;
    private final AdaptationDatasetReader datasetReader;
    private final AdaptationMemoryEstimator memoryEstimator;
    private final DeploymentRegistry deploymentRegistry;
    private final DeploymentService deploymentService;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "forge-adaptation");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, ProcessAdaptationBackend> active = new ConcurrentHashMap<>();

    private AdaptationOrchestrator() {
        this.store = new AdaptationJobStore();
        this.experiments = new eu.kalafatic.evolution.controller.adaptation.registry.AdaptationExperimentStore(
                store.root().resolve("experiments"));
        this.inspector = new PretrainedModelInspector();
        this.detector = new TrainingModeDetector(inspector);
        this.datasetReader = new AdaptationDatasetReader();
        this.memoryEstimator = new AdaptationMemoryEstimator();
        this.deploymentRegistry = new DeploymentRegistry(store.root().resolve("deployments"));
        this.deploymentService = new DeploymentService(deploymentRegistry, new OllamaSmokeTester());
        recoverAfterRestart();
    }

    public static AdaptationOrchestrator getInstance() { return INSTANCE; }

    public AdaptationJobStore store() { return store; }
    public AdaptationDatasetReader datasetReader() { return datasetReader; }
    public PretrainedModelInspector inspector() { return inspector; }
    public TrainingModeDetector detector() { return detector; }

    public DetectionResult detect(String modelPath, String datasetPath, TrainingMode requested) {
        return detector.detect(modelPath, datasetPath == null ? List.of() : List.of(datasetPath), requested);
    }

    public AdaptationJob create(JSONObject req) throws Exception {
        AdaptationJob job = new AdaptationJob();
        job.jobId = req.optString("jobId", UUID.randomUUID().toString());
        job.sessionId = req.optString("sessionId", "");
        job.name = req.optString("name", "DeepSeek adaptation");
        job.createdAt = System.currentTimeMillis();
        job.modelPath = req.optString("modelPath", "");
        job.datasetPath = req.optString("datasetPath", "");
        job.datasetType = req.optString("datasetType", "");
        job.objective = req.optString("objective", "CPT").toUpperCase();
        job.method = req.optString("method", "LORA").toUpperCase();
        job.maxSeqLen = req.optInt("maxSeqLen", 512);
        job.batchSize = Math.max(1, req.optInt("batchSize", 1));
        job.gradientAccumulation = Math.max(1, req.optInt("gradientAccumulation", 8));
        job.epochs = Math.max(1, req.optInt("epochs", 1));
        job.maxSteps = Math.max(1, req.optInt("maxSteps", 20));
        job.learningRate = req.optDouble("learningRate", 0.0002);
        job.loraRank = req.optInt("loraRank", 16);
        job.loraAlpha = req.optInt("loraAlpha", 32);
        job.loraDropout = req.optDouble("loraDropout", 0.05);
        job.targetModules = req.optString("targetModules", "");
        job.trainingFormat = req.optString("trainingFormat", "");
        job.precisionMode = req.optString("precision", "bf16");
        job.checkpointInterval = Math.max(1, req.optInt("checkpointInterval", 10));
        job.remoteCodeApproved = req.optBoolean("remoteCodeApproved", false);
        job.state = AdaptationState.CREATED;
        job.message = "Job created.";

        // Inspect the actual model.
        job.state = AdaptationState.INSPECTING_MODEL;
        ModelCompatibilityReport report = inspector.inspect(job.modelPath.isBlank() ? null : Path.of(job.modelPath));
        applyReport(job, report);
        if (report.overallCompatibility == Compatibility.INCOMPATIBLE) {
            job.state = AdaptationState.INCOMPATIBLE;
            job.message = report.summary;
        }

        // Inspect the dataset (bounded; no full materialization).
        if (!job.datasetPath.isBlank()) {
            File ds = new File(job.datasetPath);
            if (ds.isFile()) {
                AdaptationDatasetInfo dsInfo = datasetReader.inspect(ds);
                job.datasetType = dsInfo.adaptationMetadata.optString("datasetType", job.datasetType);
                job.datasetFingerprint = !dsInfo.datasetFingerprint.isBlank()
                        ? dsInfo.datasetFingerprint : req.optString("datasetFingerprint", "");
                if (dsInfo.tokenizerType != null && !dsInfo.tokenizerType.isBlank()
                        && dsInfo.tokenizerType.toLowerCase(java.util.Locale.ROOT).contains("simplebpe")) {
                    job.warnings.add("Dataset was prepared with SimpleBPETokenizer. Adaptation re-tokenizes the stored raw text with the selected model tokenizer and never reuses SimpleBPE token IDs.");
                }
                JSONObject declaredTok = dsInfo.adaptationMetadata.optJSONObject("tokenizer");
                if (declaredTok != null) {
                    String declaredHash = declaredTok.optString("tokenizerHash", "");
                    if (!declaredHash.isBlank() && !job.tokenizerHash.isBlank()
                            && !declaredHash.equalsIgnoreCase(job.tokenizerHash)) {
                        job.warnings.add("Dataset declares tokenizer hash " + declaredHash
                                + " but the selected model tokenizer hash is " + job.tokenizerHash
                                + ". Adaptation will re-tokenize raw text; verify the dataset was not stored as foreign token IDs.");
                    }
                }
                if (dsInfo.trainRecords == 0) job.warnings.add("Dataset contains no training records.");
            } else {
                job.warnings.add("Dataset path is not a readable .evodata file.");
            }
        }

        // Resource estimate.
        AdaptationMemoryEstimator.Estimate est = memoryEstimator.estimate(report, job.method, job.maxSeqLen, job.batchSize, job.gradientAccumulation);
        job.warnings.add("Memory estimate: " + est.toJson().optString("strategy", "") + " ~ " + gb(est.totalBytes)
                + " (VRAM free " + (est.availableVramBytes > 0 ? gb(est.availableVramBytes) : "unknown") + ")");

        if (job.state != AdaptationState.INCOMPATIBLE) {
            job.state = AdaptationState.CREATED;
            job.message = "Job created and inputs inspected.";
        }
        // Directory is created at start, not at creation.
        store.save(job);
        return job;
    }

    private void applyReport(AdaptationJob job, ModelCompatibilityReport report) {
        if (report == null) return;
        job.modelId = report.modelId;
        job.modelConfigHash = report.configHash;
        job.tokenizerHash = report.tokenizer != null ? report.tokenizer.tokenizerHash : "";
        job.modelFamily = report.modelFamily;
        job.architecture = report.architecture;
        job.parameterCount = report.parameterCount;
        job.precision = report.precision;
        job.securityWarnings.clear();
        job.securityWarnings.addAll(report.securityWarnings);
        job.warnings.clear();
        job.warnings.addAll(report.limitations);
        CapabilityStatus cpt = report.objectives.get("CPT");
        CapabilityStatus lora = report.objectives.get("LoRA");
        CapabilityStatus sft = report.objectives.get("SFT");
        if (job.objective.contains("SFT") && sft == CapabilityStatus.UNSUPPORTED) {
            job.state = AdaptationState.INCOMPATIBLE;
            job.message = "SFT is unsupported for this model.";
        }
        if (job.method.contains("LORA") && lora == CapabilityStatus.UNSUPPORTED) {
            job.state = AdaptationState.INCOMPATIBLE;
            job.message = "LoRA is unsupported for this model.";
        }
        if (job.objective.contains("CPT") && cpt == CapabilityStatus.UNSUPPORTED) {
            job.state = AdaptationState.INCOMPATIBLE;
            job.message = "CPT is unsupported for this model.";
        }
    }

    public void start(String jobId) throws Exception {
        AdaptationJob job = require(jobId);
        if (job.state == AdaptationState.INCOMPATIBLE || job.state == AdaptationState.BACKEND_UNAVAILABLE) {
            throw new IllegalStateException("Job is not startable: " + job.state + " (" + job.message + ")");
        }
        if (job.remoteCodeApproved == false && !job.securityWarnings.isEmpty()) {
            // Remote code is only relevant for models that actually declare it. The
            // inspector adds a warning in that case.
            boolean requiresRemote = job.securityWarnings.stream().anyMatch(w -> w.contains("trust_remote_code"));
            if (requiresRemote) {
                job.state = AdaptationState.INCOMPATIBLE;
                job.message = "Model requires trust_remote_code; explicit approval is required.";
                store.save(job);
                throw new IllegalStateException(job.message);
            }
        }
        ProcessAdaptationBackend backend = new ProcessAdaptationBackend();
        if (!backend.isAvailable()) {
            job.state = AdaptationState.BACKEND_UNAVAILABLE;
            job.message = "Adaptation backend unavailable. Configure " + System.getProperty("evo.forge.adaptation.python", "EVO_FORGE_ADAPTATION_PYTHON") + " or install ~/.evo/forge-adaptation/venv.";
            store.save(job);
            throw new IllegalStateException(job.message);
        }
        BackendCapabilities caps = backend.capabilities();
        job.backendCapabilities.clear();
        if (caps != null) {
            job.backendVersion = caps.python;
            job.torchVersion = caps.torch;
            job.cudaVersion = caps.cuda;
            job.gpuName = caps.gpuName;
            job.backendCapabilities.put("torch", caps.torch);
            job.backendCapabilities.put("cuda", caps.cuda);
            job.backendCapabilities.put("transformers", caps.transformers);
            job.backendCapabilities.put("peft", caps.peft);
            job.backendCapabilities.put("trl", caps.trl);
            job.backendCapabilities.put("bitsandbytes", caps.bitsandbytes);
            job.backendCapabilities.put("qlora", String.valueOf(caps.qlora));
            if (!caps.available) {
                job.state = AdaptationState.BACKEND_UNAVAILABLE;
                job.message = caps.diagnostic;
                store.save(job);
                throw new IllegalStateException(job.message);
            }
        }
        Path dir = store.jobDir(job.jobId);
        Files.createDirectories(dir);
        Files.createDirectories(dir.resolve("checkpoints"));
        Files.createDirectories(dir.resolve("adapter"));
        Files.createDirectories(dir.resolve("merged"));
        Files.createDirectories(dir.resolve("evaluation"));
        job.jobDir = dir.toAbsolutePath().toString();
        job.state = AdaptationState.INITIALIZING_BACKEND;
        job.phase = "STARTING";
        job.progressPercent = 1;
        job.message = "Starting isolated adaptation worker.";
        writeRequest(job, dir, "train");
        store.save(job);
        active.put(job.jobId, backend);
        updateTelemetry(job, "RUNNING", false);
        executor.submit(() -> runWorker(job.jobId, backend, dir, "train"));
    }

    public void pause(String jobId) {
        AdaptationJob job = require(jobId);
        ProcessAdaptationBackend backend = active.get(jobId);
        if (backend == null) {
            job.state = AdaptationState.PAUSED;
            job.message = "No active worker; job marked paused.";
            try { store.save(job); } catch (Exception e) { job.errors.add("Could not persist pause state: " + e.getMessage()); }
            return;
        }
        backend.requestPause();
        job.state = AdaptationState.PAUSED;
        job.message = "Pause requested; worker is checkpointing and exiting.";
        try { store.save(job); } catch (Exception e) { job.errors.add("Could not persist pause state: " + e.getMessage()); }
        updateTelemetry(job, "PAUSED", false);
    }

    public void resume(String jobId) throws Exception {
        AdaptationJob job = require(jobId);
        if (job.state != AdaptationState.PAUSED && job.state != AdaptationState.INTERRUPTED
                && job.state != AdaptationState.RECOVERABLE_FAILURE) {
            throw new IllegalStateException("Job cannot resume from " + job.state);
        }
        ProcessAdaptationBackend backend = new ProcessAdaptationBackend();
        if (!backend.isAvailable()) {
            job.state = AdaptationState.BACKEND_UNAVAILABLE;
            store.save(job);
            throw new IllegalStateException("Adaptation backend unavailable.");
        }
        Path dir = job.jobDir != null && !job.jobDir.isBlank() ? Path.of(job.jobDir) : store.jobDir(job.jobId);
        Files.createDirectories(dir);
        Path latest = latestCheckpoint(dir);
        if (latest == null) {
            job.state = AdaptationState.RECOVERABLE_FAILURE;
            job.message = "Resume requested but no checkpoint exists.";
            store.save(job);
            throw new IllegalStateException(job.message);
        }
        if (job.method != null && job.method.contains("LORA")
                && !Files.isRegularFile(latest.resolve("adapter_config.json"))) {
            job.state = AdaptationState.RECOVERABLE_FAILURE;
            job.message = "Resume checkpoint is missing adapter_config.json: " + latest;
            store.save(job);
            throw new IllegalStateException(job.message);
        }
        writeRequest(job, dir, "resume");
        job.state = AdaptationState.TRAINING;
        job.message = "Resuming from latest verified checkpoint.";
        store.save(job);
        active.put(job.jobId, backend);
        updateTelemetry(job, "RUNNING", false);
        executor.submit(() -> runWorker(job.jobId, backend, dir, "resume"));
    }

    public void cancel(String jobId) {
        AdaptationJob job = require(jobId);
        ProcessAdaptationBackend backend = active.remove(jobId);
        if (backend != null) backend.cancel(20000);
        job.state = AdaptationState.CANCELLED;
        job.message = "Cancelled by user.";
        job.updatedAt = System.currentTimeMillis();
        try { store.save(job); } catch (Exception e) { job.errors.add("Could not persist cancel state: " + e.getMessage()); }
        updateTelemetry(job, "CANCELLED", false);
    }

    public void evaluate(String jobId) throws Exception {
        AdaptationJob job = require(jobId);
        Path dir = job.jobDir != null && !job.jobDir.isBlank() ? Path.of(job.jobDir) : store.jobDir(job.jobId);
        Files.createDirectories(dir.resolve("evaluation"));
        ProcessAdaptationBackend backend = new ProcessAdaptationBackend();
        if (!backend.isAvailable()) throw new IllegalStateException("Adaptation backend unavailable.");
        writeRequest(job, dir, "evaluate");
        job.state = AdaptationState.EVALUATING;
        job.message = "Running baseline/adapted evaluation.";
        store.save(job);
        active.put(job.jobId, backend);
        executor.submit(() -> runWorker(job.jobId, backend, dir, "evaluate"));
    }

    public void export(String jobId) throws Exception {
        AdaptationJob job = require(jobId);
        Path dir = job.jobDir != null && !job.jobDir.isBlank() ? Path.of(job.jobDir) : store.jobDir(job.jobId);
        Files.createDirectories(dir);
        ProcessAdaptationBackend backend = new ProcessAdaptationBackend();
        if (!backend.isAvailable()) throw new IllegalStateException("Adaptation backend unavailable.");
        writeRequest(job, dir, "export");
        job.state = AdaptationState.EXPORTING;
        job.message = "Exporting adapter/merged model.";
        store.save(job);
        active.put(job.jobId, backend);
        executor.submit(() -> runWorker(job.jobId, backend, dir, "export"));
    }

    public AdaptationJob promote(String jobId, String decision, String actor, String reason) throws Exception {
        AdaptationJob job = require(jobId);
        String d = decision == null ? "" : decision.trim().toUpperCase();
        if (!d.equals("APPROVE") && !d.equals("REJECT") && !d.equals("DEFER")) {
            throw new IllegalArgumentException("decision must be APPROVE, REJECT or DEFER");
        }
        if (d.equals("APPROVE")) {
            if (job.comparisonPath == null || job.comparisonPath.isBlank()) {
                throw new IllegalStateException("Cannot approve without an evaluation comparison.");
            }
            JSONObject cmp = new JSONObject(Files.readString(Path.of(job.comparisonPath)));
            if (cmp.optBoolean("criticalRegression", false)) {
                throw new IllegalStateException("Cannot approve: critical regression detected.");
            }
        }
        job.promotionDecision = d;
        job.message = "Promotion decision: " + d + (actor != null ? " by " + actor : "") + (reason != null ? " — " + reason : "");
        store.save(job);
        experiments.record(job);
        return job;
    }

    public AdaptationJob status(String jobId) throws Exception {
        AdaptationJob job = require(jobId);
        refreshFromStatusFile(job);
        return job;
    }

    /**
     * Registers an exported GGUF with Ollama/ENR. Adapter-only or merged-HF models
     * cannot be registered directly; the job reports the exact limitation instead of
     * pretending deployment succeeded.
     */
    public AdaptationJob register(String jobId) throws Exception {
        AdaptationJob job = require(jobId);
        String gguf = job.exportPath;
        if (gguf == null || gguf.isBlank()) {
            Path dir = job.jobDir != null && !job.jobDir.isBlank() ? Path.of(job.jobDir) : store.jobDir(jobId);
            Path candidate = dir.resolve("gguf").resolve("model.gguf");
            if (Files.isRegularFile(candidate)) gguf = candidate.toString();
        }
        if (gguf == null || gguf.isBlank() || !Files.isRegularFile(Path.of(gguf))) {
            job.deploymentStatus = "NOT_REGISTERED";
            job.message = "No GGUF export is available. Adapter-only and merged-HF models must be converted to GGUF before Ollama/ENR registration.";
            store.save(job);
            return job;
        }
        String modelName = (job.modelId != null && !job.modelId.isBlank() ? job.modelId : "evo-adapted-" + job.jobId)
                .replaceAll("[^A-Za-z0-9._-]", "_") + "-adapted";
        String modelfile = "FROM " + Path.of(gguf).toAbsolutePath().toString().replace("\\", "/") + "\n"
                + "PARAMETER temperature 0.7\n"
                + "PARAMETER top_p 0.9\n"
                + "PARAMETER repeat_penalty 1.15\n"
                + "PARAMETER num_ctx " + job.maxSeqLen + "\n";
        try {
            eu.kalafatic.evolution.controller.manager.OllamaService service =
                    eu.kalafatic.evolution.controller.manager.OllamaManager.getInstance().getService("http://localhost:11434");
            service.createModel(modelName, modelfile);
            job.exportPath = gguf;
            job.deploymentStatus = "REGISTERED:" + modelName;
            job.message = "Registered GGUF as Ollama model " + modelName + ". Run a real inference smoke test before promotion.";
        } catch (Exception e) {
            job.deploymentStatus = "REGISTRATION_FAILED";
            job.message = "GGUF exists but Ollama registration failed: " + e.getMessage();
            job.errors.add(e.toString());
        }
        store.save(job);
        experiments.record(job);
        return job;
    }

    public List<AdaptationJob> list() {
        return store.list();
    }

    /** Current/previous active model and the persistent deployment history. */
    public JSONObject deploymentStatus() {
        return deploymentService.status();
    }

    public DeploymentService deploymentService() {
        return deploymentService;
    }

    /**
     * Explicit, health-gated activation. Activation requires an APPROVE promotion decision
     * and a registered model; the model must pass a real inference smoke test. A failure is
     * recorded and the currently active deployment is left untouched.
     */
    public AdaptationJob activate(String jobId, String actor, String reason) throws Exception {
        AdaptationJob job = require(jobId);
        if (!"APPROVE".equalsIgnoreCase(job.promotionDecision)) {
            job.deploymentStatus = "ACTIVATION_BLOCKED";
            job.message = "Activation requires an explicit APPROVE promotion decision.";
            store.save(job);
            return job;
        }
        String status = job.deploymentStatus == null ? "" : job.deploymentStatus;
        if (!status.startsWith("REGISTERED:")) {
            job.deploymentStatus = "ACTIVATION_BLOCKED";
            job.message = "Register the GGUF as an Ollama/ENR model before activation.";
            store.save(job);
            return job;
        }
        String modelName = status.substring("REGISTERED:".length()).trim();
        JSONObject candidate = new JSONObject();
        candidate.put("kind", "OLLAMA");
        candidate.put("modelName", modelName);
        candidate.put("jobId", job.jobId);
        candidate.put("baseModelPath", job.modelPath);
        candidate.put("actor", actor == null ? "" : actor);
        candidate.put("reason", reason == null ? "" : reason);

        Path gguf = resolveGguf(job);
        candidate.put("ggufPath", gguf == null ? "" : gguf.toString());
        if (gguf == null) {
            String error = "GGUF artifact is missing for " + modelName + "; activation refused.";
            deploymentService.registry().recordFailure(candidate, error);
            return applyActivationFailure(job, error);
        }

        JSONObject baseRef = new JSONObject();
        baseRef.put("kind", "BASE");
        baseRef.put("modelName", job.modelId);
        baseRef.put("modelPath", job.modelPath);
        baseRef.put("state", "PREVIOUS");

        JSONObject result = deploymentService.activate(candidate, baseRef);
        if (!result.optBoolean("activated", false)) {
            return applyActivationFailure(job, result.optString("error", "Activation failed."));
        }
        job.deploymentStatus = "ACTIVE:" + modelName;
        job.message = "Activated " + modelName + " after a real inference smoke test.";
        store.save(job);
        experiments.record(job);
        return job;
    }

    /** Rolls back to the previously active deployment, re-verifying it first. */
    public JSONObject rollback(String actor, String reason) {
        return deploymentService.rollback(actor, reason);
    }

    private AdaptationJob applyActivationFailure(AdaptationJob job, String error) throws Exception {
        job.deploymentStatus = "ACTIVATION_FAILED";
        job.message = error;
        if (error != null && !job.errors.contains(error)) job.errors.add(error);
        store.save(job);
        experiments.record(job);
        return job;
    }

    private Path resolveGguf(AdaptationJob job) {
        if (job.exportPath != null && !job.exportPath.isBlank() && Files.isRegularFile(Path.of(job.exportPath))) {
            return Path.of(job.exportPath);
        }
        if (job.jobDir != null && !job.jobDir.isBlank()) {
            Path candidate = Path.of(job.jobDir).resolve("gguf").resolve("model.gguf");
            if (Files.isRegularFile(candidate)) return candidate;
        }
        Path candidate = store.jobDir(job.jobId).resolve("gguf").resolve("model.gguf");
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    public void recoverAfterRestart() {
        for (AdaptationJob job : store.list()) {
            switch (job.state) {
                case TRAINING, CHECKPOINTING, INITIALIZING_BACKEND, EVALUATING, EXPORTING, REGISTERING -> {
                    job.state = AdaptationState.INTERRUPTED;
                    job.message = "Application restarted while the worker was not verified; checkpoint may be preserved.";
                    try { store.save(job); } catch (Exception ignored) {}
                }
                default -> {}
            }
        }
    }

    private AdaptationJob require(String jobId) {
        try {
            AdaptationJob job = store.load(jobId);
            if (job == null) throw new IllegalArgumentException("Unknown adaptation job: " + jobId);
            return job;
        } catch (Exception e) {
            throw new IllegalArgumentException("Unknown adaptation job: " + jobId, e);
        }
    }

    private void runWorker(String jobId, ProcessAdaptationBackend backend, Path dir, String operation) {
        AdaptationJob job = null;
        try {
            job = store.load(jobId);
            Process p = backend.start(operation, dir);
            if (job != null) {
                job.workerPid = backend.pid();
                job.workerStartedAt = System.currentTimeMillis();
                job.state = operation.equals("evaluate") ? AdaptationState.EVALUATING
                        : operation.equals("export") ? AdaptationState.EXPORTING : AdaptationState.TRAINING;
                job.message = "Worker started (" + operation + ").";
                store.save(job);
            }
            long started = System.currentTimeMillis();
            while (backend.isAlive()) {
                Thread.sleep(1000);
                job = store.load(jobId);
                if (job != null) {
                    refreshFromStatusFile(job);
                    job.elapsedMs = System.currentTimeMillis() - started;
                    store.save(job);
                    updateTelemetry(job, job.state == AdaptationState.PAUSED ? "PAUSED" : "RUNNING", true);
                }
            }
            int exit = p.exitValue();
            job = store.load(jobId);
            if (job == null) return;
            JSONObject result = readJson(dir.resolve("result.json"));
            if (result != null && "PAUSED".equalsIgnoreCase(result.optString("state"))) {
                job.state = AdaptationState.PAUSED;
                job.message = result.optString("message", "Paused.");
                captureResult(job, result);
            } else if (result != null && "CANCELLED".equalsIgnoreCase(result.optString("state"))) {
                job.state = AdaptationState.CANCELLED;
                job.message = result.optString("message", "Cancelled.");
            } else if (exit == 0 && result != null && "COMPLETED".equalsIgnoreCase(result.optString("state"))) {
                captureResult(job, result);
                if (operation.equals("evaluate")) {
                    try {
                        JSONObject enhanced = new eu.kalafatic.evolution.controller.adaptation.evaluation.AdaptationEvaluationService().enhance(dir);
                        job.comparisonPath = dir.resolve("evaluation").resolve("comparison.json").toString();
                        job.message = enhanced.optBoolean("criticalRegression", false)
                                ? "Evaluation complete; critical regression detected."
                                : "Evaluation complete; no critical regression flagged.";
                    } catch (Exception ee) {
                        job.warnings.add("Evaluation enrichment failed: " + ee.getMessage());
                        job.message = "Evaluation complete; Java comparison enrichment failed.";
                    }
                    job.state = AdaptationState.COMPLETED;
                } else if (operation.equals("export")) {
                    if (job.mergedPath != null && !job.mergedPath.isBlank() && Files.isDirectory(Path.of(job.mergedPath))) {
                        StringBuilder glog = new StringBuilder();
                        Path gguf = new eu.kalafatic.evolution.controller.adaptation.registry.AdaptationGgufExporter()
                                .convert(Path.of(job.mergedPath), dir, glog);
                        if (gguf != null) {
                            job.exportPath = gguf.toString();
                            job.message = "Export complete; GGUF created.";
                        } else {
                            job.message = "Export complete; merged model ready, GGUF conversion unavailable (see logs).";
                            job.warnings.add(glog.toString());
                        }
                        try { Files.writeString(dir.resolve("export-gguf.log"), glog.toString(), StandardCharsets.UTF_8); } catch (Exception ignored) {}
                    }
                    job.state = AdaptationState.COMPLETED;
                } else {
                    job.state = AdaptationState.COMPLETED;
                    job.message = "Adaptation complete.";
                }
            } else {
                job.state = AdaptationState.FAILED;
                job.message = result != null ? result.optString("message", "Worker failed.")
                        : "Worker exited with code " + exit + " and no result.json.";
                if (result != null) captureResult(job, result);
                if (result == null) {
                    Path stderr = dir.resolve("worker.stderr.log");
                    if (Files.isRegularFile(stderr)) {
                        String tail = tail(stderr, 4000);
                        if (!tail.isBlank()) job.errors.add(tail);
                    }
                }
            }
            job.workerPid = -1;
            store.save(job);
            experiments.record(job);
            updateTelemetry(job, job.state == AdaptationState.COMPLETED ? "COMPLETED"
                    : job.state == AdaptationState.PAUSED ? "PAUSED"
                    : job.state == AdaptationState.CANCELLED ? "CANCELLED" : "FAILED", false);
        } catch (Exception e) {
            try {
                job = store.load(jobId);
                if (job != null) {
                    job.state = AdaptationState.FAILED;
                    job.message = "Orchestrator error: " + e.getMessage();
                    job.errors.add(e.toString());
                    store.save(job);
                    updateTelemetry(job, "FAILED", false);
                }
            } catch (Exception ignored) {}
        } finally {
            active.remove(jobId);
        }
    }

    private void captureResult(AdaptationJob job, JSONObject result) {
        if (result == null) return;
        job.step = result.optInt("step", job.step);
        job.totalSteps = result.optInt("totalSteps", job.totalSteps);
        job.loss = result.optDouble("loss", job.loss);
        job.valLoss = result.optDouble("valLoss", job.valLoss);
        job.tokensPerSec = result.optDouble("tokensPerSec", job.tokensPerSec);
        job.latestCheckpoint = result.optString("checkpoint", job.latestCheckpoint);
        job.adapterPath = result.optString("adapterPath", job.adapterPath);
        job.mergedPath = result.optString("mergedPath", job.mergedPath);
        job.exportPath = result.optString("exportPath", job.exportPath);
        job.evaluationBaselinePath = result.optString("baselinePath", job.evaluationBaselinePath);
        job.evaluationAdaptedPath = result.optString("adaptedPath", job.evaluationAdaptedPath);
        job.comparisonPath = result.optString("comparisonPath", job.comparisonPath);
        JSONArray cp = result.optJSONArray("checkpoints");
        if (cp != null) {
            job.checkpoints.clear();
            for (int i = 0; i < cp.length(); i++) job.checkpoints.add(cp.optString(i));
        }
        JSONArray err = result.optJSONArray("errors");
        if (err != null) for (int i = 0; i < err.length(); i++) job.errors.add(err.optString(i));
        JSONArray warn = result.optJSONArray("warnings");
        if (warn != null) for (int i = 0; i < warn.length(); i++) job.warnings.add(warn.optString(i));
    }

    private void refreshFromStatusFile(AdaptationJob job) {
        if (job == null || job.jobDir == null || job.jobDir.isBlank()) return;
        JSONObject s = readJson(Path.of(job.jobDir).resolve("status.json"));
        if (s == null) return;
        job.backendState = s.optString("state", job.backendState);
        String phase = s.optString("phase", job.phase);
        if (!phase.isBlank()) job.phase = phase;
        job.step = s.optInt("step", job.step);
        job.totalSteps = s.optInt("totalSteps", job.totalSteps);
        double ep = s.optDouble("epoch", -1);
        if (ep > 0) job.epoch = ep;
        double loss = s.optDouble("loss", -1);
        if (loss >= 0) job.loss = loss;
        double val = s.optDouble("valLoss", -1);
        if (val >= 0) job.valLoss = val;
        double lr = s.optDouble("learningRate", -1);
        if (lr >= 0) job.learningRateCurrent = lr;
        double gn = s.optDouble("gradNorm", -1);
        if (gn >= 0) job.gradNorm = gn;
        double tps = s.optDouble("tokensPerSec", -1);
        if (tps >= 0) job.tokensPerSec = tps;
        long vram = s.optLong("vramUsedBytes", -1);
        if (vram >= 0) job.vramUsedBytes = vram;
        long ram = s.optLong("ramUsedBytes", -1);
        if (ram >= 0) job.ramUsedBytes = ram;
        double eta = s.optDouble("etaSeconds", -1);
        if (eta >= 0) job.etaSeconds = eta;
        String cp = s.optString("checkpoint", "");
        if (!cp.isBlank()) {
            job.latestCheckpoint = cp;
            if (!job.checkpoints.contains(cp)) job.checkpoints.add(cp);
        }
        if (job.totalSteps > 0) {
            job.progressPercent = (int) Math.max(1, Math.min(99, 100L * job.step / job.totalSteps));
        }
        String st = s.optString("state", "");
        if (job.phase != null && job.phase.toUpperCase().startsWith("EVALUATING")) {
            job.state = AdaptationState.EVALUATING;
        } else if (job.phase != null && (job.phase.toUpperCase().startsWith("EXPORT") || job.phase.toUpperCase().startsWith("MERG"))) {
            job.state = AdaptationState.EXPORTING;
        } else if ("PAUSED".equalsIgnoreCase(st)) job.state = AdaptationState.PAUSED;
        else if ("RUNNING".equalsIgnoreCase(st)) job.state = AdaptationState.TRAINING;
        else if ("CHECKPOINTING".equalsIgnoreCase(st)) job.state = AdaptationState.CHECKPOINTING;
        job.message = s.optString("message", job.message);
    }

    private void writeRequest(AdaptationJob job, Path dir, String operation) throws Exception {
        JSONObject o = job.toJson();
        o.put("operation", operation);
        o.put("modelPath", job.modelPath);
        o.put("datasetPath", job.datasetPath);
        o.put("jobDir", dir.toAbsolutePath().toString());
        o.put("adapterPath", dir.resolve("adapter").toAbsolutePath().toString());
        o.put("mergedPath", dir.resolve("merged").toAbsolutePath().toString());
        Files.writeString(dir.resolve("request.json"), o.toString(2), StandardCharsets.UTF_8);
    }

    private static Path latestCheckpoint(Path dir) {
        Path root = dir.resolve("checkpoints");
        if (!Files.isDirectory(root)) return null;
        try (java.util.stream.Stream<Path> s = Files.list(root)) {
            return s.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("checkpoint-"))
                    .sorted((a, b) -> {
                        int ai = Integer.parseInt(a.getFileName().toString().replaceAll("\\D", ""));
                        int bi = Integer.parseInt(b.getFileName().toString().replaceAll("\\D", ""));
                        return Integer.compare(bi, ai);
                    })
                    .findFirst().orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject readJson(Path p) {
        try {
            if (!Files.isRegularFile(p)) return null;
            return new JSONObject(Files.readString(p, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private static String tail(Path file, int max) {
        try {
            String s = Files.readString(file, StandardCharsets.UTF_8);
            return s.length() <= max ? s : s.substring(s.length() - max);
        } catch (Exception e) {
            return "";
        }
    }

    private void updateTelemetry(AdaptationJob job, String status, boolean live) {
        try {
            ForgeSessionManager fsm = ForgeSessionManager.getInstance();
            if (job.sessionId != null && !job.sessionId.isBlank()) {
                fsm.getOrCreateForgeSession(job.sessionId);
                ForgeSessionManager.TrainingTelemetry t = fsm.getTelemetry(job.sessionId);
                if (t != null) {
                    t.setStatus(status, job.message);
                    t.currentEpoch = (int) Math.floor(job.epoch);
                    t.totalEpochs = job.epochs;
                    t.currentStep = job.step;
                    t.totalSteps = job.totalSteps;
                    t.currentLoss = job.loss;
                    t.valLoss = job.valLoss;
                    t.learningRate = job.learningRateCurrent;
                    t.tokensPerSec = job.tokensPerSec;
                    t.estimatedRemainingSeconds = job.etaSeconds;
                    if (live && job.step > 0) {
                        ForgeSessionManager.MetricSample s = new ForgeSessionManager.MetricSample();
                        s.timestamp = System.currentTimeMillis();
                        s.epoch = (int) Math.floor(job.epoch);
                        s.step = job.step;
                        s.loss = job.loss;
                        s.valLoss = job.valLoss;
                        s.tokensPerSec = job.tokensPerSec;
                        s.learningRate = job.learningRateCurrent;
                        t.addSample(s);
                    }
                }
                fsm.updateWorkflowStatus(job.sessionId, "ADAPTATION_" + job.state.name());
            }
        } catch (Throwable ignored) {
        }
    }

    private static String gb(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
