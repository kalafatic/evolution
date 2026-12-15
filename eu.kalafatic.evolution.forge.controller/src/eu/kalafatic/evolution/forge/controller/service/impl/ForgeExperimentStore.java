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
        PENDING, SCREENING, SCREENED, PROMOTED, REFINING, REFINED, ELIMINATED, FAILED, SELECTED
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
