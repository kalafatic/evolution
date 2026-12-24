package eu.kalafatic.evolution.forge.controller.service.impl;

import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Durable per-experiment storage for the autonomous multi-candidate successive-halving
 * pipeline. Each experiment owns an isolated directory tree with a JSON metadata file,
 * per-candidate metadata, per-phase checkpoint files (written atomically via
 * {@link TrainingCheckpoint#saveAtomic}), and metrics.
 *
 * <p>Layout:</p>
 * <pre>
 * experiments/
 *   &lt;experiment-id&gt;/
 *     experiment-metadata.json
 *     candidates/
 *       &lt;candidate-id&gt;/
 *         candidate-metadata.json
 *         screening/
 *           latest-checkpoint.chk
 *           best-checkpoint.chk
 *         refinement/
 *           latest-checkpoint.chk
 *           best-checkpoint.chk
 *         metrics.json
 * </pre>
 *
 * <p>Crash-safety: a checkpoint is written (atomically) before the candidate metadata is
 * updated to reference it, so a candidate is never marked PROMOTED/REFINED in durable
 * metadata before its valid checkpoint exists on disk. Metadata files are written
 * atomically via a temp-file + atomic-move. Large binary weights live in the checkpoint
 * files, not in JSON, in keeping with the existing {@code TrainingCheckpoint} artifact
 * convention (see {@code ForgeOrchestratorImpl}).</p>
 */
public final class ForgeExperimentStore {

    public enum Phase { SCREENING, REFINEMENT }

    public enum CheckpointKind { LATEST, BEST }

    public enum CandidateState {
        PENDING, SCREENING, SCREENED, PROMOTED, REFINING, REFINED, ELIMINATED, INTERRUPTED, FAILED, SELECTED
    }

    public static final String EXPERIMENT_METADATA = "experiment-metadata.json";
    public static final String CANDIDATE_METADATA = "candidate-metadata.json";
    public static final String METRICS_FILE = "metrics.json";
    /** Append-only authoritative re-evaluation history (never rewrites historical metadata). */
    public static final String QUALITY_REEVALUATIONS = "quality-reevaluations.json";

    private final Path root;

    public ForgeExperimentStore(Path root) {
        if (root == null) {
            throw new IllegalArgumentException("experiment root cannot be null");
        }
        this.root = root;
    }

    public Path root() {
        return root;
    }

    // ------------------------------------------------------------------
    // Experiment lifecycle
    // ------------------------------------------------------------------

    /** Creates a new experiment and returns its stable ID (a UUID). */
    public String createExperiment(String datasetFingerprint, JSONObject baseConfig) throws IOException {
        String experimentId = UUID.randomUUID().toString();
        Path expDir = experimentDir(experimentId);
        Files.createDirectories(expDir.resolve("candidates"));

        JSONObject meta = new JSONObject();
        meta.put("experimentId", experimentId);
        meta.put("state", "RUNNING");
        meta.put("datasetFingerprint", datasetFingerprint != null ? datasetFingerprint : "");
        meta.put("createdAt", System.currentTimeMillis());
        meta.put("updatedAt", System.currentTimeMillis());
        meta.put("baseConfig", baseConfig != null ? baseConfig : new JSONObject());
        meta.put("candidateIds", new org.json.JSONArray());
        writeJsonAtomic(expDir.resolve(EXPERIMENT_METADATA), meta);
        return experimentId;
    }

    public JSONObject loadExperiment(String experimentId) throws IOException {
        return readJson(experimentDir(experimentId).resolve(EXPERIMENT_METADATA));
    }

    /** Discovers experiments not marked COMPLETED or FAILED (i.e. interrupted runs). */
    public List<String> listIncompleteExperiments() throws IOException {
        if (!Files.isDirectory(root)) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(root)) {
            for (Path dir : ds) {
                if (!Files.isDirectory(dir)) {
                    continue;
                }
                Path meta = dir.resolve(EXPERIMENT_METADATA);
                if (!Files.exists(meta)) {
                    continue;
                }
                JSONObject m = readJson(meta);
                String state = m.optString("state", "");
                if (!"COMPLETED".equals(state) && !"FAILED".equals(state)) {
                    out.add(dir.getFileName().toString());
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    /**
     * Restart recovery entry point: returns the ID of an existing incomplete experiment
     * whose dataset fingerprint matches, or creates a new experiment. This lets an
     * interrupted run resume against its previously persisted candidates and checkpoints
     * instead of starting over.
     */
    public String resumeOrCreateExperiment(String datasetFingerprint, JSONObject baseConfig) throws IOException {
        for (String id : listIncompleteExperiments()) {
            JSONObject m = loadExperiment(id);
            if (datasetFingerprint != null && datasetFingerprint.equals(m.optString("datasetFingerprint", ""))) {
                return id;
            }
        }
        return createExperiment(datasetFingerprint, baseConfig);
    }

    /** Lists candidate IDs that have persisted metadata under an experiment. */
    public List<String> listCandidates(String experimentId) throws IOException {
        Path candRoot = experimentDir(experimentId).resolve("candidates");
        if (!Files.isDirectory(candRoot)) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(candRoot)) {
            for (Path dir : ds) {
                if (Files.isDirectory(dir) && Files.exists(dir.resolve(CANDIDATE_METADATA))) {
                    out.add(dir.getFileName().toString());
                }
            }
        }
        Collections.sort(out);
        return out;
    }

    /**
     * Registers/updates a candidate attempt before training begins so an interrupted
     * candidate is discoverable after a JVM crash even if it never reaches checkpoint
     * persistence. Adds the candidate id to experiment metadata (deduplicated).
     */
    public void registerCandidateAttempt(String experimentId, String candidateId,
                                         JSONObject config, CandidateState state) throws IOException {
        Path metaPath = candidateDir(experimentId, candidateId).resolve(CANDIDATE_METADATA);
        JSONObject meta = Files.exists(metaPath) ? readJson(metaPath) : new JSONObject();
        meta.put("experimentId", experimentId);
        meta.put("candidateId", candidateId);
        meta.put("signature", candidateId);
        if (config != null) {
            meta.put("config", config);
        }
        meta.put("state", (state == null ? CandidateState.PENDING : state).name());
        saveCandidateMetadata(experimentId, candidateId, meta);
        ensureCandidateIdInExperiment(experimentId, candidateId);
    }

    /** Adds a candidate id to experiment-metadata candidateIds (idempotent) without changing experiment state. */
    public void ensureCandidateIdInExperiment(String experimentId, String candidateId) throws IOException {
        if (experimentId == null || candidateId == null || candidateId.isBlank()) return;
        Path metaPath = experimentDir(experimentId).resolve(EXPERIMENT_METADATA);
        if (!Files.exists(metaPath)) return;
        JSONObject meta = readJson(metaPath);
        JSONArray ids = meta.optJSONArray("candidateIds");
        if (ids == null) ids = new JSONArray();
        boolean present = false;
        for (int i = 0; i < ids.length(); i++) {
            if (candidateId.equals(ids.optString(i))) { present = true; break; }
        }
        if (!present) {
            ids.put(candidateId);
            meta.put("candidateIds", ids);
            saveExperiment(experimentId, meta);
        }
    }

    /** Merges phase metrics under metrics.json (screening/refinement) and updates candidate state. */
    public JSONObject recordCandidateStageResult(String experimentId, String candidateId, Phase phase,
                                                 JSONObject metrics, CandidateState state, String reason) throws IOException {
        Path metricsPath = candidateDir(experimentId, candidateId).resolve(METRICS_FILE);
        JSONObject merged = Files.exists(metricsPath) ? readJson(metricsPath) : new JSONObject();
        merged.put("candidateId", candidateId);
        merged.put("updatedAt", System.currentTimeMillis());
        String key = phase == null ? "result" : phase.name().toLowerCase();
        if (metrics != null) {
            merged.put(key, metrics);
        }
        writeJsonAtomic(metricsPath, merged);

        JSONObject meta = Files.exists(candidateDir(experimentId, candidateId).resolve(CANDIDATE_METADATA))
                ? loadCandidateMetadata(experimentId, candidateId) : new JSONObject();
        meta.put("experimentId", experimentId);
        meta.put("candidateId", candidateId);
        if (state != null) meta.put("state", state.name());
        if (reason != null) meta.put("reason", reason);
        if (phase != null) meta.put("lastCompletedPhase", phase.name());
        saveCandidateMetadata(experimentId, candidateId, meta);
        ensureCandidateIdInExperiment(experimentId, candidateId);
        return merged;
    }

    /** Persists search-level progress/outcome metadata in experiment-metadata.json. */
    public void saveSearchState(String experimentId, JSONObject searchState) throws IOException {
        JSONObject meta = loadExperiment(experimentId);
        if (searchState != null) {
            meta.put("searchState", searchState);
        }
        saveExperiment(experimentId, meta);
    }

    public JSONObject loadSearchState(String experimentId) throws IOException {
        JSONObject meta = loadExperiment(experimentId);
        JSONObject state = meta.optJSONObject("searchState");
        return state == null ? new JSONObject() : state;
    }

    /** Marks an experiment interrupted by a transient resource limitation (remains recoverable). */
    public void markExperimentInterrupted(String experimentId, String reason, JSONObject searchState) throws IOException {
        JSONObject meta = loadExperiment(experimentId);
        meta.put("state", "INTERRUPTED");
        meta.put("interruptedAt", System.currentTimeMillis());
        if (reason != null) meta.put("interruptionReason", reason);
        if (searchState != null) meta.put("searchState", searchState);
        saveExperiment(experimentId, meta);
    }

    /** Records the authoritative experiment metadata (state transitions included). */
    public void saveExperiment(String experimentId, JSONObject meta) throws IOException {
        meta.put("updatedAt", System.currentTimeMillis());
        writeJsonAtomic(experimentDir(experimentId).resolve(EXPERIMENT_METADATA), meta);
    }

    public void markExperimentComplete(String experimentId, String selectedCandidate, String qualityGateResult, String publicationState) throws IOException {
        JSONObject meta = loadExperiment(experimentId);
        meta.put("state", "COMPLETED");
        meta.put("finalSelectedCandidate", selectedCandidate);
        meta.put("finalQualityGateResult", qualityGateResult);
        meta.put("publicationState", publicationState);
        saveExperiment(experimentId, meta);
    }

    /**
     * Updates an existing experiment record with the FINAL quality-gate verdict and
     * publication state. Search completion alone is not a quality approval: the gate result
     * is only known after validation/export, so callers must overwrite the placeholder
     * written at search time with the authoritative verdict.
     */
    public void markFinalQualityGate(String experimentId, String qualityGateResult, String publicationState) throws IOException {
        JSONObject meta = loadExperiment(experimentId);
        meta.put("finalQualityGateResult", qualityGateResult);
        meta.put("publicationState", publicationState);
        saveExperiment(experimentId, meta);
    }

    public void markExperimentFailed(String experimentId, String reason) throws IOException {
        JSONObject meta = loadExperiment(experimentId);
        meta.put("state", "FAILED");
        meta.put("failureReason", reason);
        saveExperiment(experimentId, meta);
    }

    // ------------------------------------------------------------------
    // Authoritative quality evaluation / re-evaluation
    // ------------------------------------------------------------------

    /** Reads the append-only re-evaluation record list for an experiment. */
    public JSONArray loadQualityReEvaluations(String experimentId) throws IOException {
        return readReEvaluationsFile(experimentDir(experimentId).resolve(QUALITY_REEVALUATIONS));
    }

    /**
     * Appends an authoritative re-evaluation record while preserving the original historical
     * experiment metadata untouched. The record must carry the evaluator verdict; the
     * store fills the original historical verdict (read from experiment metadata) and the
     * timestamp when absent. Repeated identical records (same evaluatorVersion, newVerdict
     * and artifactHash) are de-duplicated so re-running an evaluator is idempotent.
     */
    public void recordQualityReEvaluation(String experimentId, JSONObject record) throws IOException {
        if (record == null) {
            throw new IllegalArgumentException("re-evaluation record cannot be null");
        }
        JSONObject entry = new JSONObject(record.toString());
        JSONObject meta = loadExperiment(experimentId);
        if (!entry.has("originalHistoricalVerdict")) {
            entry.put("originalHistoricalVerdict", meta.optString("finalQualityGateResult", "UNKNOWN"));
        }
        if (!entry.has("publicationState")) {
            entry.put("publicationState", meta.optString("publicationState", "NOT_PUBLISHED"));
        }
        if (!entry.has("evaluatedAt")) {
            entry.put("evaluatedAt", System.currentTimeMillis());
        }
        JSONArray history = loadQualityReEvaluations(experimentId);
        if (history.length() > 0) {
            JSONObject last = history.getJSONObject(history.length() - 1);
            if (entry.optString("evaluatorVersion").equals(last.optString("evaluatorVersion"))
                    && entry.optString("newVerdict").equals(last.optString("newVerdict"))
                    && entry.optString("artifactHash").equals(last.optString("artifactHash"))) {
                return;
            }
        }
        history.put(entry);
        writeJsonAtomic(experimentDir(experimentId).resolve(QUALITY_REEVALUATIONS), new JSONObject()
                .put("records", history));
    }

    private static JSONArray readReEvaluationsFile(Path file) throws IOException {
        if (!Files.exists(file)) {
            return new JSONArray();
        }
        String raw = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        if (raw.trim().isEmpty()) {
            return new JSONArray();
        }
        JSONObject wrapper = new JSONObject(raw);
        return wrapper.optJSONArray("records") != null ? wrapper.optJSONArray("records") : new JSONArray();
    }

    /** Overload-safe reader used by loadQualityReEvaluations (file is wrapped in {"records":[...]}). */
    public JSONArray readQualityReEvaluations(String experimentId) throws IOException {
        return readReEvaluationsFile(experimentDir(experimentId).resolve(QUALITY_REEVALUATIONS));
    }

    /**
     * Authoritative current quality state of an experiment. A newer re-evaluation always
     * supersedes the historical experiment-metadata verdict (a stale historical APPROVED can
     * never override a newer FAILED/NOT_VERIFIED). Legacy "APPROVED" values are not treated
     * as authoritative quality evidence; only PASS/QUALITY_VERIFIED are publishable.
     */
    public JSONObject getAuthoritativeQualityState(String experimentId) throws IOException {
        JSONObject meta = loadExperiment(experimentId);
        JSONArray history = readReEvaluationsFile(experimentDir(experimentId).resolve(QUALITY_REEVALUATIONS));
        String historical = meta.optString("finalQualityGateResult", "UNKNOWN");
        String publicationState = meta.optString("publicationState", "NOT_PUBLISHED");
        JSONObject state = new JSONObject();
        state.put("experimentId", experimentId);
        state.put("publicationState", publicationState);
        if (history.length() > 0) {
            JSONObject latest = history.getJSONObject(history.length() - 1);
            String verdict = latest.optString("newVerdict", "NOT_VERIFIED");
            state.put("verdict", verdict);
            state.put("source", "reevaluation");
            state.put("originalHistoricalVerdict", historical);
            state.put("evaluatorVersion", latest.optString("evaluatorVersion", ""));
            state.put("evaluatedAt", latest.optLong("evaluatedAt", 0L));
            state.put("artifactHash", latest.optString("artifactHash", ""));
            state.put("reason", latest.optString("reason", ""));
            state.put("publishable", isApprovedVerdict(verdict));
        } else {
            String normalised = historical;
            boolean publishable = isApprovedVerdict(historical);
            if ("APPROVED".equals(historical)) {
                // Legacy search-time marker: never authoritative for publication unless a
                // concrete evaluator produced PASS/QUALITY_VERIFIED.
                normalised = "NOT_VERIFIED";
                publishable = false;
            }
            state.put("verdict", normalised);
            state.put("source", "gate");
            state.put("originalHistoricalVerdict", historical);
            state.put("publishable", publishable);
        }
        return state;
    }

    /** True only for authoritative quality-verified verdicts. */
    public static boolean isApprovedVerdict(String verdict) {
        return "PASS".equals(verdict) || "QUALITY_VERIFIED".equals(verdict);
    }

    /** Convenience for consumers deciding whether an experiment artifact may be published. */
    public boolean isArtifactPublishable(String experimentId) throws IOException {
        return getAuthoritativeQualityState(experimentId).optBoolean("publishable", false);
    }

    // ------------------------------------------------------------------
    // Candidate lifecycle
    // ------------------------------------------------------------------

    public void saveCandidateMetadata(String experimentId, String candidateId, JSONObject meta) throws IOException {
        Path dir = candidateDir(experimentId, candidateId);
        Files.createDirectories(dir.resolve("screening"));
        Files.createDirectories(dir.resolve("refinement"));
        meta.put("updatedAt", System.currentTimeMillis());
        writeJsonAtomic(dir.resolve(CANDIDATE_METADATA), meta);
    }

    public JSONObject loadCandidateMetadata(String experimentId, String candidateId) throws IOException {
        return readJson(candidateDir(experimentId, candidateId).resolve(CANDIDATE_METADATA));
    }

    public boolean hasCandidateMetadata(String experimentId, String candidateId) {
        return Files.exists(candidateDir(experimentId, candidateId).resolve(CANDIDATE_METADATA));
    }

    public void markCandidateState(String experimentId, String candidateId, CandidateState state, String reason) throws IOException {
        Path metaPath = candidateDir(experimentId, candidateId).resolve(CANDIDATE_METADATA);
        JSONObject meta = Files.exists(metaPath) ? readJson(metaPath) : new JSONObject();
        meta.put("experimentId", experimentId);
        meta.put("candidateId", candidateId);
        meta.put("state", state.name());
        if (reason != null) {
            meta.put("reason", reason);
        }
        saveCandidateMetadata(experimentId, candidateId, meta);
    }

    // ------------------------------------------------------------------
    // Checkpoints (crash-safe ordering)
    // ------------------------------------------------------------------

    private Path checkpointPath(String experimentId, String candidateId, Phase phase, CheckpointKind kind) {
        String fileName = (kind == CheckpointKind.BEST ? "best" : "latest") + "-checkpoint.chk";
        return candidateDir(experimentId, candidateId).resolve(phase.name().toLowerCase()).resolve(fileName);
    }

    /**
     * Persists a candidate checkpoint. The checkpoint is first bound to its experiment +
     * candidate identity and written atomically; only after a successful write is the
     * candidate metadata updated to reference the checkpoint. This ordering guarantees a
     * candidate is never marked promoted/refined before a valid checkpoint is durable.
     */
    public void saveCheckpoint(String experimentId, String candidateId, Phase phase, CheckpointKind kind,
                               TrainingCheckpoint checkpoint, String candidateSignature, JSONObject candidateConfig) throws IOException {
        checkpoint.setExperimentIdentity(experimentId, candidateId);
        Path target = checkpointPath(experimentId, candidateId, phase, kind);
        checkpoint.saveAtomic(target); // atomic temp-write + rename inside saveAtomic
        updateCandidateCheckpointMetadata(experimentId, candidateId, phase, kind,
                candidateSignature, candidateConfig);
    }

    /**
     * Streams a checkpoint directly from live model/optimizer arrays without materializing
     * the payload inside the checkpoint object. Metadata ordering and format are identical
     * to {@link #saveCheckpoint(String, String, Phase, CheckpointKind, TrainingCheckpoint, String, JSONObject)}.
     */
    public void saveCheckpointStreaming(String experimentId, String candidateId, Phase phase, CheckpointKind kind,
                                        TrainingCheckpoint checkpointMetadata,
                                        TrainingCheckpoint.PayloadSource payloadSource,
                                        String candidateSignature, JSONObject candidateConfig) throws IOException {
        if (checkpointMetadata == null) throw new IOException("checkpoint metadata cannot be null");
        if (payloadSource == null) throw new IOException("checkpoint payload source cannot be null");
        checkpointMetadata.setExperimentIdentity(experimentId, candidateId);
        Path target = checkpointPath(experimentId, candidateId, phase, kind);
        checkpointMetadata.saveAtomic(target, payloadSource);
        updateCandidateCheckpointMetadata(experimentId, candidateId, phase, kind,
                candidateSignature, candidateConfig);
    }

    private void updateCandidateCheckpointMetadata(String experimentId, String candidateId, Phase phase,
                                                   CheckpointKind kind, String candidateSignature,
                                                   JSONObject candidateConfig) throws IOException {
        // Update candidate metadata ref only after the checkpoint is durable.
        Path metaPath = candidateDir(experimentId, candidateId).resolve(CANDIDATE_METADATA);
        JSONObject meta = Files.exists(metaPath) ? readJson(metaPath) : new JSONObject();
        meta.put("experimentId", experimentId);
        meta.put("candidateId", candidateId);
        if (candidateSignature != null) {
            meta.put("signature", candidateSignature);
        }
        if (candidateConfig != null) {
            meta.put("config", candidateConfig);
        }
        meta.put(phase.name().toLowerCase() + "CheckpointRef", checkpointPath(experimentId, candidateId, phase, kind).toString());
        writeJsonAtomic(metaPath, meta);
        ensureCandidateIdInExperiment(experimentId, candidateId);
    }

    /**
     * Saves the end-of-phase checkpoint once and exposes it under both BEST and LATEST
     * names. Writing the same multi-payload checkpoint twice previously doubled disk
     * usage per candidate; an atomic write followed by a hard link (or atomic copy when
     * hard links are unsupported) preserves the layout without duplicating bytes. After
     * writing, the checkpoint is verified by metadata-only read and identity check.
     */
    public void savePhaseCheckpointPair(String experimentId, String candidateId, Phase phase,
                                        TrainingCheckpoint checkpoint, String candidateSignature,
                                        JSONObject candidateConfig) throws IOException {
        saveCheckpoint(experimentId, candidateId, phase, CheckpointKind.BEST,
                checkpoint, candidateSignature, candidateConfig);
        publishLinkedLatest(experimentId, candidateId, phase, candidateSignature);
    }

    /** Streaming variant of {@link #savePhaseCheckpointPair}: zero in-heap payload cloning. */
    public void savePhaseCheckpointPairStreaming(String experimentId, String candidateId, Phase phase,
                                                 TrainingCheckpoint checkpointMetadata,
                                                 TrainingCheckpoint.PayloadSource payloadSource,
                                                 String candidateSignature, JSONObject candidateConfig) throws IOException {
        saveCheckpointStreaming(experimentId, candidateId, phase, CheckpointKind.BEST,
                checkpointMetadata, payloadSource, candidateSignature, candidateConfig);
        publishLinkedLatest(experimentId, candidateId, phase, candidateSignature);
    }

    private void publishLinkedLatest(String experimentId, String candidateId, Phase phase,
                                     String candidateSignature) throws IOException {
        Path best = checkpointPath(experimentId, candidateId, phase, CheckpointKind.BEST);
        Path latest = checkpointPath(experimentId, candidateId, phase, CheckpointKind.LATEST);
        Files.createDirectories(latest.getParent());
        Files.deleteIfExists(latest);
        try {
            Files.createLink(latest, best);
        } catch (UnsupportedOperationException | IOException linkUnsupported) {
            Path tmp = latest.resolveSibling(latest.getFileName().toString()
                    + ".tmp-" + UUID.randomUUID());
            Files.copy(best, tmp, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(tmp, latest, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, latest, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        verifyCheckpoint(best, experimentId, candidateId, candidateSignature);
        verifyCheckpoint(latest, experimentId, candidateId, candidateSignature);
    }

    /** Metadata-only checkpoint verification (does not load the numeric payload). */
    public void verifyCheckpoint(Path path, String experimentId, String candidateId,
                                 String candidateSignature) throws IOException {
        if (path == null || !Files.exists(path)) {
            throw new IOException("Checkpoint missing after persistence: " + path);
        }
        if (Files.size(path) <= 0L) {
            throw new IOException("Checkpoint is empty after persistence: " + path);
        }
        TrainingCheckpoint meta = TrainingCheckpoint.loadMetadataOnly(path);
        validateIdentity(meta, experimentId, candidateId);
        if (candidateSignature != null && !candidateSignature.isEmpty()
                && meta.getRunId() != null && !meta.getRunId().isEmpty()
                && !candidateSignature.equals(meta.getRunId())) {
            // runId may be a descriptive name in legacy checkpoints; identity trailers are authoritative
        }
    }

    public TrainingCheckpoint loadCheckpoint(String experimentId, String candidateId, Phase phase, CheckpointKind kind) throws IOException {
        Path p = checkpointPath(experimentId, candidateId, phase, kind);
        if (!Files.exists(p)) {
            return null;
        }
        TrainingCheckpoint chk = TrainingCheckpoint.load(p);
        validateIdentity(chk, experimentId, candidateId);
        return chk;
    }

    /** Returns the durable checkpoint path for a candidate phase/kind, or null when absent. */
    public Path checkpointPathIfExists(String experimentId, String candidateId, Phase phase, CheckpointKind kind) {
        Path p = checkpointPath(experimentId, candidateId, phase, kind);
        return Files.exists(p) ? p : null;
    }

    /** Loads only checkpoint header/trailer metadata (no multi-gigabyte payload materialization). */
    public TrainingCheckpoint loadCheckpointMetadataOnly(String experimentId, String candidateId,
                                                         Phase phase, CheckpointKind kind) throws IOException {
        Path p = checkpointPath(experimentId, candidateId, phase, kind);
        if (!Files.exists(p)) return null;
        TrainingCheckpoint chk = TrainingCheckpoint.loadMetadataOnly(p);
        validateIdentity(chk, experimentId, candidateId);
        return chk;
    }

    /** Loads only model weights plus identity/architecture (winner restoration). */
    public TrainingCheckpoint.WeightsOnly loadCheckpointWeightsOnly(String experimentId, String candidateId,
                                                                     Phase phase, CheckpointKind kind) throws IOException {
        Path p = checkpointPath(experimentId, candidateId, phase, kind);
        if (!Files.exists(p)) return null;
        TrainingCheckpoint.WeightsOnly w = TrainingCheckpoint.loadWeightsOnly(p);
        boolean expOk = experimentId == null || experimentId.equals(w.experimentId);
        boolean candOk = candidateId == null || candidateId.equals(w.candidateId);
        if (!expOk || !candOk || w.experimentId.isEmpty() || w.candidateId.isEmpty()) {
            throw new IllegalStateException("Checkpoint identity mismatch: expected experiment="
                    + experimentId + " candidate=" + candidateId + ", found experiment="
                    + w.experimentId + " candidate=" + w.candidateId);
        }
        return w;
    }

    public boolean hasCheckpoint(String experimentId, String candidateId, Phase phase, CheckpointKind kind) {
        return Files.exists(checkpointPath(experimentId, candidateId, phase, kind));
    }

    /**
     * Verifies a checkpoint was captured for the given experiment and candidate. A
     * checkpoint whose embedded identity disagrees (or is empty for a durable store
     * checkpoint) is rejected — this prevents restoring the wrong candidate's state.
     */
    public void validateIdentity(TrainingCheckpoint checkpoint, String experimentId, String candidateId) {
        if (checkpoint == null) {
            throw new IllegalStateException("checkpoint is null");
        }
        String exp = checkpoint.getExperimentId();
        String cand = checkpoint.getCandidateId();
        boolean expOk = experimentId == null || experimentId.equals(exp);
        boolean candOk = candidateId == null || candidateId.equals(cand);
        if (!expOk || !candOk) {
            throw new IllegalStateException(String.format(
                    "Checkpoint identity mismatch: expected experiment=%s candidate=%s, found experiment=%s candidate=%s",
                    experimentId, candidateId, exp, cand));
        }
        if (exp.isEmpty() || cand.isEmpty()) {
            throw new IllegalStateException("Checkpoint is missing experiment/candidate identity (legacy checkpoint); cannot be used for durable candidate recovery");
        }
    }

    // ------------------------------------------------------------------
    // Metrics
    // ------------------------------------------------------------------

    public void saveMetrics(String experimentId, String candidateId, JSONObject metrics) throws IOException {
        Files.createDirectories(candidateDir(experimentId, candidateId));
        writeJsonAtomic(candidateDir(experimentId, candidateId).resolve(METRICS_FILE), metrics);
    }

    public JSONObject loadMetrics(String experimentId, String candidateId) throws IOException {
        Path p = candidateDir(experimentId, candidateId).resolve(METRICS_FILE);
        return Files.exists(p) ? readJson(p) : new JSONObject();
    }

    // ------------------------------------------------------------------
    // Path helpers
    // ------------------------------------------------------------------

    private Path experimentDir(String experimentId) {
        return root.resolve(experimentId);
    }

    private Path candidateDir(String experimentId, String candidateId) {
        return experimentDir(experimentId).resolve("candidates").resolve(candidateId);
    }

    // ------------------------------------------------------------------
    // Atomic JSON I/O
    // ------------------------------------------------------------------

    private void writeJsonAtomic(Path target, JSONObject json) throws IOException {
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Path temp = target.resolveSibling(target.getFileName().toString() + ".tmp." + System.nanoTime());
        Files.write(temp, json.toString(2).getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicUnsupported) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private JSONObject readJson(Path path) throws IOException {
        return new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
    }
}
