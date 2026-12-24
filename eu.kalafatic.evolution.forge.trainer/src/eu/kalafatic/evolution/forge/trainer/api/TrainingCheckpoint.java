package eu.kalafatic.evolution.forge.trainer.api;

import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.math.api.Tensor;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * Encapsulates complete, deterministic, and corruption-resistant training resumption state:
 * - Model weights and architecture descriptor
 * - Optimizer state: AdamW first moment (m), second moment (v), and step counter
 * - Training progression: 1-based completed epoch count, last training loss, validation loss, learning rate
 * - Run/session identity, random base seed, dataset fingerprint, and tokenizer vocabulary
 *
 * Employs atomic write-to-temp and atomic rename to guarantee integrity.
 */
public class TrainingCheckpoint implements Serializable {

    private static final long serialVersionUID = 2L;

    public static final String CHECKPOINT_MAGIC = "EVO_CHK_V2";
    private static final String CHECKPOINT_TRAILER_TAG = "EVO_CHK_TOK";
    private static final String CONTROLLER_TRAILER_TAG = "EVO_CHK_CTRL";
    private static final int CONTROLLER_FORMAT_VERSION = 1;
    private static final String RESUME_TRAILER_TAG = "EVO_CHK_RESUME";
    private static final int RESUME_FORMAT_VERSION = 1;
    private static final byte[] ZERO_TENSOR_BYTES = new byte[64 * 1024];

    /**
     * Streaming payload source for checkpoint serialization. Implementations expose the
     * live model/optimizer arrays directly to the writer, so persisting a checkpoint does
     * not require cloning the full model/optimizer state into heap. Each write method
     * writes its own tensor count, per-tensor lengths and float values in the established
     * EVO_CHK_V2 field order.
     */
    public interface PayloadSource {
        void writeWeights(DataOutputStream out) throws IOException;
        void writeMoments(DataOutputStream out) throws IOException;
        void writeVariances(DataOutputStream out) throws IOException;
        int bestValidationWeightsLength();
        void writeBestValidationWeights(DataOutputStream out) throws IOException;
    }

    /** Writes a tensor length + float values without allocating an intermediate array. */
    public static void writeTensorData(DataOutputStream out, float[] data) throws IOException {
        if (data == null) {
            out.writeInt(0);
            return;
        }
        out.writeInt(data.length);
        writeRawFloatSlice(out, data, 0, data.length);
    }

    /** Writes a tensor length + slice values, or len zero floats when the slice is null. */
    public static void writeFloatSlice(DataOutputStream out, float[] data, int offset, int length)
            throws IOException {
        out.writeInt(length);
        if (data == null || offset < 0 || offset + length > data.length) {
            writeZeroFloats(out, length);
            return;
        }
        for (int i = 0; i < length; i++) {
            out.writeFloat(data[offset + i]);
        }
    }

    /** Writes raw float values (no length prefix) from a slice, or zeros when unavailable. */
    public static void writeRawFloatSlice(DataOutputStream out, float[] data, int offset, int length)
            throws IOException {
        if (data == null || offset < 0 || offset + length > data.length) {
            writeZeroFloats(out, length);
            return;
        }
        for (int i = 0; i < length; i++) {
            out.writeFloat(data[offset + i]);
        }
    }

    /** Writes {@code length} big-endian IEEE-754 +0.0f values using a bounded zero buffer. */
    public static void writeZeroFloats(DataOutputStream out, int length) throws IOException {
        int remainingBytes = Math.max(0, length) * 4;
        while (remainingBytes > 0) {
            int chunk = Math.min(remainingBytes, ZERO_TENSOR_BYTES.length);
            out.write(ZERO_TENSOR_BYTES, 0, chunk);
            remainingBytes -= chunk;
        }
    }

    /** Writes a complete tensor sequence section (count + per-tensor length/data). */
    public static void writeTensorList(DataOutputStream out, List<float[]> tensors) throws IOException {
        int count = tensors == null ? 0 : tensors.size();
        out.writeInt(count);
        for (int i = 0; i < count; i++) {
            writeTensorData(out, tensors.get(i));
        }
    }

    private String runId;
    private String modelName;
    private int completedEpochs;
    private long totalOptimizerSteps;
    private float lastTrainLoss;
    private float lastValLoss;
    private float currentLr;
    private long baseSeed;
    private String datasetFingerprint;
    private long timestamp;

    // Exact processed-token counter at capture time (masked training tokens).
    // 0 = unavailable (older checkpoints); resume then falls back to the
    // completed-epochs approximation.
    private long processedTokens = 0;

    // Architecture parameters
    private int vocabSize;
    private int dModel;
    private int numHeads;
    private int numBlocks;
    private int dff;
    private int maxSeqLen;

    // Model weight payloads (canonical order matching model.parameters())
    private List<float[]> modelWeights = new ArrayList<>();

    // Optimizer AdamW state: moment vectors per parameter tensor
    private List<float[]> adamWMoments = new ArrayList<>();
    private List<float[]> adamWVariances = new ArrayList<>();

    // Tokenizer vocabulary mapping
    private Map<String, Integer> tokenizerVocab = new LinkedHashMap<>();

    // Durable experiment/candidate identity. Empty for legacy checkpoints captured
    // without an experiment store; the durable store always populates these so a
    // checkpoint can be proven to belong to a specific experiment + candidate.
    private String experimentId = "";
    private String candidateId = "";

    // Shared TrainingController accumulated decision state (captured so that a resumed
    // run continues the candidate's control trajectory: best criterion, stagnation /
    // overfit counters, LR multiplier, recovery counters). Absent in legacy checkpoints.
    private boolean hasControllerState = false;
    private double controllerBestCriterion = Double.POSITIVE_INFINITY;
    private double controllerBestValLoss = Double.POSITIVE_INFINITY;
    private double controllerBestTrainLoss = Double.POSITIVE_INFINITY;
    private int controllerStagnantEpochs = 0;
    private int controllerOverfitEpochs = 0;
    private float controllerLrMultiplier = 1.0f;
    private int controllerReducedLrCount = 0;
    private int controllerRecoveryCount = 0;
    private int controllerBestEpoch = -1;
    private double controllerBestLoss = Double.POSITIVE_INFINITY;

    // ------------------------------------------------------------------
    // Complete training execution state (resume trailer; absent in legacy files)
    // ------------------------------------------------------------------
    /** Learning-rate schedule horizon (total optimizer steps). -1 = not captured (legacy). */
    private int schedulerTotalSteps = -1;
    /** Warmup steps used by the schedule (0 for streaming schedule). */
    private int schedulerWarmupSteps = 0;
    /** Planned total processed tokens for telemetry/ETA, -1 = unknown. */
    private long plannedTotalTokens = -1L;
    /** Cumulative per-epoch training loss history (preserved across resume). */
    private List<Double> lossHistory = new ArrayList<>();
    /** Best-validation weights captured by the controller, if any. */
    private float[] bestValidationWeights;
    /** True while the large numeric payload arrays are resident in heap. */
    private boolean payloadLoaded = true;
    /** Length (in floats) of best-validation weights when metadata-only read skipped payload. */
    private int bestValidationWeightsLength = 0;
    /** Mid-epoch interruption state: 0-based epoch index, -1 when not mid-epoch. */
    private int partialEpochIndex = -1;
    /** Number of source samples/windows already consumed in the partial epoch. */
    private long partialSamplesConsumed = 0L;
    /** Batch/window index already completed in the partial epoch (CPU batch path). */
    private int partialBatchIndex = 0;
    /** Accumulated valid loss tokens and raw loss sum already processed in the partial epoch. */
    private double partialEpochValidTokens = 0.0;
    private double partialEpochLossSum = 0.0;

    public TrainingCheckpoint() {
        this.timestamp = System.currentTimeMillis();
    }

    public static TrainingCheckpoint capture(
            String runId,
            String modelName,
            EvoLlmModel model,
            int completedEpochs,
            long optimizerSteps,
            float lastTrainLoss,
            float lastValLoss,
            float currentLr,
            long baseSeed,
            String datasetFingerprint,
            Map<String, float[]> optimizerM,
            Map<String, float[]> optimizerV,
            Map<String, Integer> vocab) {
        return capture(runId, modelName, model, completedEpochs, optimizerSteps, lastTrainLoss, lastValLoss,
                currentLr, baseSeed, datasetFingerprint, optimizerM, optimizerV, vocab, 0L);
    }

    public static TrainingCheckpoint capture(
            String runId,
            String modelName,
            EvoLlmModel model,
            int completedEpochs,
            long optimizerSteps,
            float lastTrainLoss,
            float lastValLoss,
            float currentLr,
            long baseSeed,
            String datasetFingerprint,
            Map<String, float[]> optimizerM,
            Map<String, float[]> optimizerV,
            Map<String, Integer> vocab,
            long processedTokens) {

        Objects.requireNonNull(model, "EvoLlmModel cannot be null");
        TrainingCheckpoint chk = new TrainingCheckpoint();
        chk.runId = runId != null ? runId : UUID.randomUUID().toString();
        chk.modelName = modelName != null ? modelName : "evo_model";
        chk.completedEpochs = completedEpochs;
        chk.totalOptimizerSteps = optimizerSteps;
        chk.lastTrainLoss = lastTrainLoss;
        chk.lastValLoss = lastValLoss;
        chk.currentLr = currentLr;
        chk.baseSeed = baseSeed;
        chk.datasetFingerprint = datasetFingerprint != null ? datasetFingerprint : "";
        chk.timestamp = System.currentTimeMillis();
        chk.processedTokens = processedTokens > 0 ? processedTokens : 0L;

        chk.vocabSize = model.getVocabSize();
        chk.dModel = model.getDModel();
        chk.numHeads = model.getNumHeads();
        chk.numBlocks = model.getNumBlocks();
        chk.dff = model.getDff();
        chk.maxSeqLen = model.getMaxSeqLen();

        List<Tensor> params = model.parameters();
        for (int i = 0; i < params.size(); i++) {
            Tensor p = params.get(i);
            chk.modelWeights.add(p.getData().clone());

            // Moment lookup: prefer canonical tensor names ("n_<name>"), fall back to
            // legacy positional keys ("p_<i>") for old-style capture callers.
            String canonicalKey = canonicalKeyFor(model, p, i);
            String momentKey = (optimizerM != null && canonicalKey != null && optimizerM.containsKey(canonicalKey))
                    ? canonicalKey : "p_" + i;
            String varianceKey = (optimizerV != null && canonicalKey != null && optimizerV.containsKey(canonicalKey))
                    ? canonicalKey : "p_" + i;

            float[] savedM = optimizerM != null ? optimizerM.get(momentKey) : null;
            float[] savedV = optimizerV != null ? optimizerV.get(varianceKey) : null;
            // Ignore partial/legacy caller maps whose vector length does not match the
            // parameter tensor; store exact-length zero moments instead of a corrupt state.
            chk.adamWMoments.add(savedM != null && savedM.length == p.getData().length
                    ? savedM.clone() : new float[p.getData().length]);
            chk.adamWVariances.add(savedV != null && savedV.length == p.getData().length
                    ? savedV.clone() : new float[p.getData().length]);
        }

        if (vocab != null) {
            chk.tokenizerVocab.putAll(vocab);
        }

        return chk;
    }

    /**
     * Captures a checkpoint from flat optimizer moment arrays without building intermediate
     * per-tensor moment maps (reduces peak heap copies during persistence). The checkpoint
     * owns its own per-tensor arrays; caller's flat arrays may be released after return.
     */
    public static TrainingCheckpoint captureFlat(
            String runId,
            String modelName,
            EvoLlmModel model,
            int completedEpochs,
            long optimizerSteps,
            float lastTrainLoss,
            float lastValLoss,
            float currentLr,
            long baseSeed,
            String datasetFingerprint,
            float[] flatMomentsM,
            float[] flatMomentsV,
            Map<String, Integer> vocab,
            long processedTokens) {
        Objects.requireNonNull(model, "EvoLlmModel cannot be null");
        TrainingCheckpoint chk = new TrainingCheckpoint();
        chk.runId = runId != null ? runId : UUID.randomUUID().toString();
        chk.modelName = modelName != null ? modelName : "evo_model";
        chk.completedEpochs = completedEpochs;
        chk.totalOptimizerSteps = optimizerSteps;
        chk.lastTrainLoss = lastTrainLoss;
        chk.lastValLoss = lastValLoss;
        chk.currentLr = currentLr;
        chk.baseSeed = baseSeed;
        chk.datasetFingerprint = datasetFingerprint != null ? datasetFingerprint : "";
        chk.timestamp = System.currentTimeMillis();
        chk.processedTokens = processedTokens > 0 ? processedTokens : 0L;

        chk.vocabSize = model.getVocabSize();
        chk.dModel = model.getDModel();
        chk.numHeads = model.getNumHeads();
        chk.numBlocks = model.getNumBlocks();
        chk.dff = model.getDff();
        chk.maxSeqLen = model.getMaxSeqLen();

        List<Tensor> params = model.parameters();
        int offset = 0;
        for (int i = 0; i < params.size(); i++) {
            Tensor p = params.get(i);
            int len = p.getData().length;
            chk.modelWeights.add(p.getData().clone());
            if (flatMomentsM != null && flatMomentsM.length >= offset + len) {
                chk.adamWMoments.add(Arrays.copyOfRange(flatMomentsM, offset, offset + len));
            } else {
                chk.adamWMoments.add(new float[len]);
            }
            if (flatMomentsV != null && flatMomentsV.length >= offset + len) {
                chk.adamWVariances.add(Arrays.copyOfRange(flatMomentsV, offset, offset + len));
            } else {
                chk.adamWVariances.add(new float[len]);
            }
            offset += len;
        }
        if (vocab != null) chk.tokenizerVocab.putAll(vocab);
        chk.payloadLoaded = true;
        return chk;
    }

    /**
     * Creates checkpoint metadata/header state without materializing weight/moment arrays.
     * Use with {@link #saveAtomic(Path, PayloadSource)} to stream the live arrays directly
     * to disk. The established binary format is identical to {@link #captureFlat}.
     */
    public static TrainingCheckpoint captureMetadata(
            String runId,
            String modelName,
            EvoLlmModel model,
            int completedEpochs,
            long optimizerSteps,
            float lastTrainLoss,
            float lastValLoss,
            float currentLr,
            long baseSeed,
            String datasetFingerprint,
            Map<String, Integer> vocab,
            long processedTokens) {
        Objects.requireNonNull(model, "EvoLlmModel cannot be null");
        TrainingCheckpoint chk = new TrainingCheckpoint();
        chk.runId = runId != null ? runId : UUID.randomUUID().toString();
        chk.modelName = modelName != null ? modelName : "evo_model";
        chk.completedEpochs = completedEpochs;
        chk.totalOptimizerSteps = optimizerSteps;
        chk.lastTrainLoss = lastTrainLoss;
        chk.lastValLoss = lastValLoss;
        chk.currentLr = currentLr;
        chk.baseSeed = baseSeed;
        chk.datasetFingerprint = datasetFingerprint != null ? datasetFingerprint : "";
        chk.timestamp = System.currentTimeMillis();
        chk.processedTokens = processedTokens > 0 ? processedTokens : 0L;
        chk.vocabSize = model.getVocabSize();
        chk.dModel = model.getDModel();
        chk.numHeads = model.getNumHeads();
        chk.numBlocks = model.getNumBlocks();
        chk.dff = model.getDff();
        chk.maxSeqLen = model.getMaxSeqLen();
        if (vocab != null) chk.tokenizerVocab.putAll(vocab);
        chk.payloadLoaded = false;
        return chk;
    }

    private static String canonicalKeyFor(EvoLlmModel model, Tensor param, int index) {
        try {
            eu.kalafatic.evolution.forge.model.llm.ModelParameters registry = model.getModelParameters();
            for (String name : registry.names()) {
                if (registry.get(name).getData() == param.getData()) {
                    return "n_" + name;
                }
            }
        } catch (Exception ignored) {
            // registry unavailable; caller will fall back to positional keys
        }
        return null;
    }

    public void restoreInto(EvoLlmModel targetModel, Map<String, float[]> outM, Map<String, float[]> outV) {
        validateCompatibility(targetModel);

        List<Tensor> params = targetModel.parameters();
        for (int i = 0; i < params.size(); i++) {
            Tensor p = params.get(i);
            float[] savedData = modelWeights.get(i);
            if (savedData.length != p.getData().length) {
                throw new IllegalStateException(String.format(
                        "Checkpoint weight size mismatch for parameter %d: saved %d, target %d",
                        i, savedData.length, p.getData().length));
            }
            System.arraycopy(savedData, 0, p.getData(), 0, savedData.length);

            String canonicalKey = canonicalKeyFor(targetModel, p, i);
            if (outM != null && i < adamWMoments.size()) {
                // Use one copy for both canonical and legacy keys: previously two clones per
                // tensor doubled the transient optimizer-state heap during resume.
                float[] mCopy = adamWMoments.get(i).clone();
                if (canonicalKey != null) {
                    outM.put(canonicalKey, mCopy);
                }
                outM.put("p_" + i, mCopy);
            }
            if (outV != null && i < adamWVariances.size()) {
                float[] vCopy = adamWVariances.get(i).clone();
                if (canonicalKey != null) {
                    outV.put(canonicalKey, vCopy);
                }
                outV.put("p_" + i, vCopy);
            }
        }

        targetModel.getTrainingState().setEpoch(completedEpochs);
        targetModel.getTrainingState().setStep(totalOptimizerSteps);
        targetModel.getTrainingState().setLastLoss(lastTrainLoss);
        targetModel.getTrainingState().setLearningRate(currentLr);
    }

    public void validateCompatibility(EvoLlmModel targetModel) {
        Objects.requireNonNull(targetModel, "Target model cannot be null");
        if (targetModel.getVocabSize() != vocabSize ||
            targetModel.getDModel() != dModel ||
            targetModel.getNumHeads() != numHeads ||
            targetModel.getNumBlocks() != numBlocks ||
            targetModel.getDff() != dff ||
            targetModel.getMaxSeqLen() != maxSeqLen) {
            throw new IllegalStateException(String.format(
                    "Incompatible checkpoint architecture: expected [vocab=%d, dModel=%d, heads=%d, blocks=%d, dff=%d, maxSeqLen=%d], " +
                    "but target model has [vocab=%d, dModel=%d, heads=%d, blocks=%d, dff=%d, maxSeqLen=%d]",
                    vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen,
                    targetModel.getVocabSize(), targetModel.getDModel(),
                    targetModel.getNumHeads(), targetModel.getNumBlocks(), targetModel.getDff(),
                    targetModel.getMaxSeqLen()));
        }
        if (modelWeights.size() != targetModel.parameters().size()) {
            throw new IllegalStateException(String.format(
                    "Checkpoint parameter count mismatch: saved %d tensors, target model has %d tensors",
                    modelWeights.size(), targetModel.parameters().size()));
        }
        if (adamWMoments.size() != modelWeights.size() || adamWVariances.size() != modelWeights.size()) {
            throw new IllegalStateException(String.format(
                    "Incomplete checkpoint: optimizer state tensor count mismatch (weights=%d, m=%d, v=%d)",
                    modelWeights.size(), adamWMoments.size(), adamWVariances.size()));
        }
        for (int i = 0; i < modelWeights.size(); i++) {
            if (adamWMoments.get(i).length != modelWeights.get(i).length
                    || adamWVariances.get(i).length != modelWeights.get(i).length) {
                throw new IllegalStateException("Incomplete checkpoint: optimizer moment length mismatch at tensor " + i);
            }
        }
    }

    /**
     * Extended resume compatibility validation: architecture + optimizer state, plus optional
     * dataset fingerprint and tokenizer identity binding. Empty/unknown values are treated as
     * legacy-unbound; non-empty mismatches fail explicitly.
     */
    public void validateCompatibility(EvoLlmModel targetModel, String expectedDatasetFingerprint,
                                      Map<String, Integer> expectedTokenizerVocab) {
        validateCompatibility(targetModel);
        if (expectedDatasetFingerprint != null && !expectedDatasetFingerprint.isBlank()
                && datasetFingerprint != null && !datasetFingerprint.isBlank()
                && !expectedDatasetFingerprint.equals(datasetFingerprint)) {
            throw new IllegalStateException("Incompatible checkpoint dataset fingerprint: expected "
                    + expectedDatasetFingerprint + ", saved " + datasetFingerprint);
        }
        if (expectedTokenizerVocab != null && !expectedTokenizerVocab.isEmpty()
                && tokenizerVocab != null && !tokenizerVocab.isEmpty()
                && !tokenizerVocab.equals(expectedTokenizerVocab)) {
            throw new IllegalStateException("Incompatible checkpoint tokenizer vocabulary: saved "
                    + tokenizerVocab.size() + " entries, expected " + expectedTokenizerVocab.size() + " entries");
        }
    }

    public void saveAtomic(Path targetPath) throws IOException {
        PayloadSource source = inMemorySource(modelWeights, adamWMoments, adamWVariances,
                bestValidationWeights);
        saveAtomic(targetPath, source);
    }

    /**
     * Atomically writes this checkpoint using a streaming payload source. The header,
     * vocabulary and trailers come from this metadata object; the large weight/moment /
     * variance/best payload is streamed directly from the live source without cloning it
     * into the checkpoint object. Binary format (EVO_CHK_V2) is unchanged.
     */
    public void saveAtomic(Path targetPath, PayloadSource source) throws IOException {
        Objects.requireNonNull(targetPath, "targetPath cannot be null");
        Objects.requireNonNull(source, "payload source cannot be null");
        if (targetPath.getParent() != null) {
            Files.createDirectories(targetPath.getParent());
        }

        Path tempPath = targetPath.resolveSibling(targetPath.getFileName().toString() + ".tmp." + System.nanoTime());

        try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tempPath.toFile())))) {
            dos.writeUTF(CHECKPOINT_MAGIC);
            dos.writeUTF(runId);
            dos.writeUTF(modelName);
            dos.writeInt(completedEpochs);
            dos.writeLong(totalOptimizerSteps);
            dos.writeFloat(lastTrainLoss);
            dos.writeFloat(lastValLoss);
            dos.writeFloat(currentLr);
            dos.writeLong(baseSeed);
            dos.writeUTF(datasetFingerprint);
            dos.writeLong(timestamp);

            dos.writeInt(vocabSize);
            dos.writeInt(dModel);
            dos.writeInt(numHeads);
            dos.writeInt(numBlocks);
            dos.writeInt(dff);
            dos.writeInt(maxSeqLen);

            source.writeWeights(dos);
            source.writeMoments(dos);
            source.writeVariances(dos);

            // Vocab
            dos.writeInt(tokenizerVocab.size());
            for (Map.Entry<String, Integer> entry : tokenizerVocab.entrySet()) {
                dos.writeUTF(entry.getKey());
                dos.writeInt(entry.getValue());
            }

            dos.writeUTF(CHECKPOINT_TRAILER_TAG);
            dos.writeLong(processedTokens);

            dos.writeUTF(CONTROLLER_TRAILER_TAG);
            dos.writeInt(CONTROLLER_FORMAT_VERSION);
            dos.writeUTF(experimentId != null ? experimentId : "");
            dos.writeUTF(candidateId != null ? candidateId : "");
            dos.writeBoolean(hasControllerState);
            if (hasControllerState) {
                dos.writeDouble(controllerBestCriterion);
                dos.writeDouble(controllerBestValLoss);
                dos.writeDouble(controllerBestTrainLoss);
                dos.writeInt(controllerStagnantEpochs);
                dos.writeInt(controllerOverfitEpochs);
                dos.writeFloat(controllerLrMultiplier);
                dos.writeInt(controllerReducedLrCount);
                dos.writeInt(controllerRecoveryCount);
                dos.writeInt(controllerBestEpoch);
                dos.writeDouble(controllerBestLoss);
            }

            dos.writeUTF(RESUME_TRAILER_TAG);
            dos.writeInt(RESUME_FORMAT_VERSION);
            dos.writeInt(schedulerTotalSteps);
            dos.writeInt(schedulerWarmupSteps);
            dos.writeLong(plannedTotalTokens);
            dos.writeInt(lossHistory.size());
            for (Double v : lossHistory) dos.writeDouble(v != null ? v : Double.NaN);
            int bestLength = source.bestValidationWeightsLength();
            if (bestLength > 0) {
                dos.writeBoolean(true);
                dos.writeInt(bestLength);
                source.writeBestValidationWeights(dos);
            } else {
                // Preserve legacy in-memory best array behavior when a source is not exposing one.
                dos.writeBoolean(bestValidationWeights != null);
                if (bestValidationWeights != null) {
                    dos.writeInt(bestValidationWeights.length);
                    // Length was written immediately above; use the raw writer so the
                    // loader reads exactly one length prefix (writeFloatSlice adds its own).
                    writeRawFloatSlice(dos, bestValidationWeights, 0, bestValidationWeights.length);
                }
            }
            dos.writeInt(partialEpochIndex);
            dos.writeLong(partialSamplesConsumed);
            dos.writeInt(partialBatchIndex);
            dos.writeDouble(partialEpochValidTokens);
            dos.writeDouble(partialEpochLossSum);

            dos.flush();
        }

        try {
            Files.move(tempPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** In-memory payload source used by the established saveAtomic(Path) API. */
    public static PayloadSource inMemorySource(List<float[]> weights, List<float[]> moments,
                                               List<float[]> variances, float[] best) {
        return new PayloadSource() {
            @Override
            public void writeWeights(DataOutputStream out) throws IOException {
                writeTensorList(out, weights);
            }

            @Override
            public void writeMoments(DataOutputStream out) throws IOException {
                writeTensorList(out, moments);
            }

            @Override
            public void writeVariances(DataOutputStream out) throws IOException {
                writeTensorList(out, variances);
            }

            @Override
            public int bestValidationWeightsLength() {
                return 0; // legacy fallback in saveAtomic writes the in-memory array
            }

            @Override
            public void writeBestValidationWeights(DataOutputStream out) throws IOException {
                // not used because bestValidationWeightsLength() returns 0
            }
        };
    }

    public static TrainingCheckpoint load(Path checkpointPath) throws IOException {
        Objects.requireNonNull(checkpointPath, "checkpointPath cannot be null");
        if (!Files.exists(checkpointPath)) {
            throw new FileNotFoundException("Checkpoint file does not exist: " + checkpointPath);
        }

        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(checkpointPath.toFile())))) {
            String magic = dis.readUTF();
            if (!CHECKPOINT_MAGIC.equals(magic)) {
                throw new IOException("Invalid checkpoint file header: expected " + CHECKPOINT_MAGIC + ", found " + magic);
            }

            TrainingCheckpoint chk = new TrainingCheckpoint();
            chk.runId = dis.readUTF();
            chk.modelName = dis.readUTF();
            chk.completedEpochs = dis.readInt();
            chk.totalOptimizerSteps = dis.readLong();
            chk.lastTrainLoss = dis.readFloat();
            chk.lastValLoss = dis.readFloat();
            chk.currentLr = dis.readFloat();
            chk.baseSeed = dis.readLong();
            chk.datasetFingerprint = dis.readUTF();
            chk.timestamp = dis.readLong();

            chk.vocabSize = dis.readInt();
            chk.dModel = dis.readInt();
            chk.numHeads = dis.readInt();
            chk.numBlocks = dis.readInt();
            chk.dff = dis.readInt();
            chk.maxSeqLen = dis.readInt();

            int weightsCount = dis.readInt();
            chk.modelWeights = new ArrayList<>(weightsCount);
            for (int i = 0; i < weightsCount; i++) {
                int len = dis.readInt();
                float[] data = new float[len];
                for (int j = 0; j < len; j++) data[j] = dis.readFloat();
                chk.modelWeights.add(data);
            }

            int mCount = dis.readInt();
            chk.adamWMoments = new ArrayList<>(mCount);
            for (int i = 0; i < mCount; i++) {
                int len = dis.readInt();
                float[] data = new float[len];
                for (int j = 0; j < len; j++) data[j] = dis.readFloat();
                chk.adamWMoments.add(data);
            }

            int vCount = dis.readInt();
            chk.adamWVariances = new ArrayList<>(vCount);
            for (int i = 0; i < vCount; i++) {
                int len = dis.readInt();
                float[] data = new float[len];
                for (int j = 0; j < len; j++) data[j] = dis.readFloat();
                chk.adamWVariances.add(data);
            }

            int vocabCount = dis.readInt();
            chk.tokenizerVocab = new LinkedHashMap<>(vocabCount);
            for (int i = 0; i < vocabCount; i++) {
                String token = dis.readUTF();
                int id = dis.readInt();
                chk.tokenizerVocab.put(token, id);
            }

            // Optional extension trailer; absent in pre-trailer checkpoint files
            // (EOFException -> processedTokens stays 0).
            try {
                String trailer = dis.readUTF();
                if (CHECKPOINT_TRAILER_TAG.equals(trailer)) {
                    chk.processedTokens = dis.readLong();
                }
            } catch (EOFException legacyFormat) {
                chk.processedTokens = 0L;
            }

            // Optional second extension trailer: experiment/candidate identity + shared
            // TrainingController state. Absent in legacy checkpoints (EOFException ->
            // identity stays empty, controller state absent).
            try {
                String ctrlTag = dis.readUTF();
                if (CONTROLLER_TRAILER_TAG.equals(ctrlTag)) {
                    int fmtVersion = dis.readInt();
                    chk.experimentId = dis.readUTF();
                    chk.candidateId = dis.readUTF();
                    chk.hasControllerState = dis.readBoolean();
                    if (chk.hasControllerState) {
                        chk.controllerBestCriterion = dis.readDouble();
                        chk.controllerBestValLoss = dis.readDouble();
                        chk.controllerBestTrainLoss = dis.readDouble();
                        chk.controllerStagnantEpochs = dis.readInt();
                        chk.controllerOverfitEpochs = dis.readInt();
                        chk.controllerLrMultiplier = dis.readFloat();
                        chk.controllerReducedLrCount = dis.readInt();
                        chk.controllerRecoveryCount = dis.readInt();
                        chk.controllerBestEpoch = dis.readInt();
                        chk.controllerBestLoss = dis.readDouble();
                    }
                }
            } catch (EOFException legacyFormat) {
                // legacy checkpoint without controller trailer
            }

            // Optional third trailer: complete scheduler/loss/resume state.
            try {
                String resumeTag = dis.readUTF();
                if (RESUME_TRAILER_TAG.equals(resumeTag)) {
                    int fmt = dis.readInt();
                    if (fmt == RESUME_FORMAT_VERSION) {
                        chk.schedulerTotalSteps = dis.readInt();
                        chk.schedulerWarmupSteps = dis.readInt();
                        chk.plannedTotalTokens = dis.readLong();
                        int historySize = dis.readInt();
                        chk.lossHistory = new ArrayList<>(Math.max(0, historySize));
                        for (int i = 0; i < historySize; i++) chk.lossHistory.add(dis.readDouble());
                        if (dis.readBoolean()) {
                            int len = dis.readInt();
                            chk.bestValidationWeightsLength = len;
                            chk.bestValidationWeights = new float[len];
                            for (int i = 0; i < len; i++) chk.bestValidationWeights[i] = dis.readFloat();
                        }
                        chk.partialEpochIndex = dis.readInt();
                        chk.partialSamplesConsumed = dis.readLong();
                        chk.partialBatchIndex = dis.readInt();
                        chk.partialEpochValidTokens = dis.readDouble();
                        chk.partialEpochLossSum = dis.readDouble();
                    }
                }
            } catch (EOFException legacyFormat) {
                // legacy checkpoint without complete resume trailer
            }

            return chk;
        }
    }

    /**
     * Read-only metadata/header/trailer reader that does NOT materialize the large
     * weight/moment/variance arrays. Used for recovery inventories and compatibility
     * validation without allocating a multi-gigabyte payload. The returned object has
     * empty payload lists and {@code isPayloadLoaded()==false}; it must never be passed
     * to {@link #restoreInto}.
     */
    public static TrainingCheckpoint loadMetadataOnly(Path checkpointPath) throws IOException {
        Objects.requireNonNull(checkpointPath, "checkpointPath cannot be null");
        if (!Files.exists(checkpointPath)) {
            throw new FileNotFoundException("Checkpoint file does not exist: " + checkpointPath);
        }
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(checkpointPath.toFile())))) {
            String magic = dis.readUTF();
            if (!CHECKPOINT_MAGIC.equals(magic)) {
                throw new IOException("Invalid checkpoint file header: expected " + CHECKPOINT_MAGIC + ", found " + magic);
            }
            TrainingCheckpoint chk = new TrainingCheckpoint();
            chk.payloadLoaded = false;
            chk.runId = dis.readUTF();
            chk.modelName = dis.readUTF();
            chk.completedEpochs = dis.readInt();
            chk.totalOptimizerSteps = dis.readLong();
            chk.lastTrainLoss = dis.readFloat();
            chk.lastValLoss = dis.readFloat();
            chk.currentLr = dis.readFloat();
            chk.baseSeed = dis.readLong();
            chk.datasetFingerprint = dis.readUTF();
            chk.timestamp = dis.readLong();

            chk.vocabSize = dis.readInt();
            chk.dModel = dis.readInt();
            chk.numHeads = dis.readInt();
            chk.numBlocks = dis.readInt();
            chk.dff = dis.readInt();
            chk.maxSeqLen = dis.readInt();

            int weightsCount = dis.readInt();
            long payloadBytes = 0L;
            for (int i = 0; i < weightsCount; i++) {
                int len = dis.readInt();
                payloadBytes += (long) len * 4L;
                skipFully(dis, (long) len * 4L);
            }
            int mCount = dis.readInt();
            for (int i = 0; i < mCount; i++) {
                int len = dis.readInt();
                payloadBytes += (long) len * 4L;
                skipFully(dis, (long) len * 4L);
            }
            int vCount = dis.readInt();
            for (int i = 0; i < vCount; i++) {
                int len = dis.readInt();
                payloadBytes += (long) len * 4L;
                skipFully(dis, (long) len * 4L);
            }
            int vocabCount = dis.readInt();
            chk.tokenizerVocab = new LinkedHashMap<>(vocabCount);
            for (int i = 0; i < vocabCount; i++) {
                String token = dis.readUTF();
                int id = dis.readInt();
                chk.tokenizerVocab.put(token, id);
            }
            try {
                String trailer = dis.readUTF();
                if (CHECKPOINT_TRAILER_TAG.equals(trailer)) {
                    chk.processedTokens = dis.readLong();
                }
            } catch (EOFException legacyFormat) {
                chk.processedTokens = 0L;
            }
            try {
                String ctrlTag = dis.readUTF();
                if (CONTROLLER_TRAILER_TAG.equals(ctrlTag)) {
                    int fmtVersion = dis.readInt();
                    chk.experimentId = dis.readUTF();
                    chk.candidateId = dis.readUTF();
                    chk.hasControllerState = dis.readBoolean();
                    if (chk.hasControllerState) {
                        chk.controllerBestCriterion = dis.readDouble();
                        chk.controllerBestValLoss = dis.readDouble();
                        chk.controllerBestTrainLoss = dis.readDouble();
                        chk.controllerStagnantEpochs = dis.readInt();
                        chk.controllerOverfitEpochs = dis.readInt();
                        chk.controllerLrMultiplier = dis.readFloat();
                        chk.controllerReducedLrCount = dis.readInt();
                        chk.controllerRecoveryCount = dis.readInt();
                        chk.controllerBestEpoch = dis.readInt();
                        chk.controllerBestLoss = dis.readDouble();
                    }
                }
            } catch (EOFException legacyFormat) {
                // legacy checkpoint without controller trailer
            }
            try {
                String resumeTag = dis.readUTF();
                if (RESUME_TRAILER_TAG.equals(resumeTag)) {
                    int fmt = dis.readInt();
                    if (fmt == RESUME_FORMAT_VERSION) {
                        chk.schedulerTotalSteps = dis.readInt();
                        chk.schedulerWarmupSteps = dis.readInt();
                        chk.plannedTotalTokens = dis.readLong();
                        int historySize = dis.readInt();
                        chk.lossHistory = new ArrayList<>(Math.max(0, historySize));
                        for (int i = 0; i < historySize; i++) chk.lossHistory.add(dis.readDouble());
                        boolean hasBest = dis.readBoolean();
                        if (hasBest) {
                            chk.bestValidationWeightsLength = dis.readInt();
                            payloadBytes += (long) chk.bestValidationWeightsLength * 4L;
                            skipFully(dis, (long) chk.bestValidationWeightsLength * 4L);
                        }
                        chk.partialEpochIndex = dis.readInt();
                        chk.partialSamplesConsumed = dis.readLong();
                        chk.partialBatchIndex = dis.readInt();
                        chk.partialEpochValidTokens = dis.readDouble();
                        chk.partialEpochLossSum = dis.readDouble();
                    }
                }
            } catch (EOFException legacyFormat) {
                // legacy checkpoint without complete resume trailer
            }
            return chk;
        }
    }

    /** Weights-only summary used to restore a selected candidate without loading optimizer state. */
    public static final class WeightsOnly {
        public final List<float[]> weights;
        public final int vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen;
        public final String datasetFingerprint, runId, experimentId, candidateId;
        WeightsOnly(List<float[]> weights, int vocabSize, int dModel, int numHeads, int numBlocks,
                    int dff, int maxSeqLen, String datasetFingerprint, String runId,
                    String experimentId, String candidateId) {
            this.weights = weights;
            this.vocabSize = vocabSize;
            this.dModel = dModel;
            this.numHeads = numHeads;
            this.numBlocks = numBlocks;
            this.dff = dff;
            this.maxSeqLen = maxSeqLen;
            this.datasetFingerprint = datasetFingerprint;
            this.runId = runId;
            this.experimentId = experimentId;
            this.candidateId = candidateId;
        }
    }

    /**
     * Loads ONLY model weights plus identity/architecture metadata, skipping moments,
     * variances, tokenizer vocab and resume payload. Used when promoting the search winner
     * so optimizer history is not duplicated in heap.
     */
    public static WeightsOnly loadWeightsOnly(Path checkpointPath) throws IOException {
        Objects.requireNonNull(checkpointPath, "checkpointPath cannot be null");
        if (!Files.exists(checkpointPath)) {
            throw new FileNotFoundException("Checkpoint file does not exist: " + checkpointPath);
        }
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(checkpointPath.toFile())))) {
            String magic = dis.readUTF();
            if (!CHECKPOINT_MAGIC.equals(magic)) {
                throw new IOException("Invalid checkpoint file header: expected " + CHECKPOINT_MAGIC + ", found " + magic);
            }
            String runId = dis.readUTF();
            dis.readUTF(); // modelName
            dis.readInt(); // completedEpochs
            dis.readLong(); // totalOptimizerSteps
            dis.readFloat(); dis.readFloat(); dis.readFloat();
            dis.readLong(); // baseSeed
            String datasetFingerprint = dis.readUTF();
            dis.readLong(); // timestamp
            int vocabSize = dis.readInt();
            int dModel = dis.readInt();
            int numHeads = dis.readInt();
            int numBlocks = dis.readInt();
            int dff = dis.readInt();
            int maxSeqLen = dis.readInt();

            int weightsCount = dis.readInt();
            List<float[]> weights = new ArrayList<>(weightsCount);
            for (int i = 0; i < weightsCount; i++) {
                int len = dis.readInt();
                float[] data = new float[len];
                for (int j = 0; j < len; j++) data[j] = dis.readFloat();
                weights.add(data);
            }
            int mCount = dis.readInt();
            for (int i = 0; i < mCount; i++) {
                int len = dis.readInt();
                skipFully(dis, (long) len * 4L);
            }
            int vCount = dis.readInt();
            for (int i = 0; i < vCount; i++) {
                int len = dis.readInt();
                skipFully(dis, (long) len * 4L);
            }
            int vocabCount = dis.readInt();
            for (int i = 0; i < vocabCount; i++) {
                dis.readUTF();
                dis.readInt();
            }
            String experimentId = "";
            String candidateId = "";
            try {
                String tokenTag = dis.readUTF();
                if (CHECKPOINT_TRAILER_TAG.equals(tokenTag)) {
                    dis.readLong();
                }
            } catch (EOFException ignored) {
            }
            try {
                String ctrlTag = dis.readUTF();
                if (CONTROLLER_TRAILER_TAG.equals(ctrlTag)) {
                    dis.readInt();
                    experimentId = dis.readUTF();
                    candidateId = dis.readUTF();
                }
            } catch (EOFException ignored) {
            }
            return new WeightsOnly(weights, vocabSize, dModel, numHeads, numBlocks, dff, maxSeqLen,
                    datasetFingerprint, runId, experimentId, candidateId);
        }
    }

    private static void skipFully(DataInputStream dis, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = dis.skip(remaining);
            if (skipped <= 0) {
                if (dis.read() == -1) {
                    throw new EOFException("Truncated checkpoint payload");
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    /** True while large numeric payload arrays are loaded in heap. */
    public boolean isPayloadLoaded() {
        return payloadLoaded;
    }

    /** Approximate resident byte size of currently loaded numeric payload arrays. */
    public long getRetainedPayloadBytes() {
        long total = 0L;
        if (modelWeights != null) for (float[] w : modelWeights) total += (long) w.length * 4L;
        if (adamWMoments != null) for (float[] w : adamWMoments) total += (long) w.length * 4L;
        if (adamWVariances != null) for (float[] w : adamWVariances) total += (long) w.length * 4L;
        if (bestValidationWeights != null) total += (long) bestValidationWeights.length * 4L;
        return total;
    }

    // Getters
    public String getRunId() { return runId; }
    public String getModelName() { return modelName; }
    public int getCompletedEpochs() { return completedEpochs; }
    public long getTotalOptimizerSteps() { return totalOptimizerSteps; }
    public float getLastTrainLoss() { return lastTrainLoss; }
    public float getLastValLoss() { return lastValLoss; }
    public float getCurrentLr() { return currentLr; }
    public long getBaseSeed() { return baseSeed; }
    public String getDatasetFingerprint() { return datasetFingerprint; }
    public long getTimestamp() { return timestamp; }
    public long getProcessedTokens() { return processedTokens; }
    public void setProcessedTokens(long processedTokens) { this.processedTokens = processedTokens > 0 ? processedTokens : 0L; }

    // ---- Complete execution-state accessors ----
    public void setSchedulerState(int totalSteps, int warmupSteps, long plannedTokens) {
        this.schedulerTotalSteps = totalSteps;
        this.schedulerWarmupSteps = Math.max(0, warmupSteps);
        this.plannedTotalTokens = plannedTokens;
    }
    public boolean hasSchedulerState() { return schedulerTotalSteps >= 0; }
    public int getSchedulerTotalSteps() { return schedulerTotalSteps; }
    public int getSchedulerWarmupSteps() { return schedulerWarmupSteps; }
    public long getPlannedTotalTokens() { return plannedTotalTokens; }

    public void setLossHistory(List<Double> history) {
        this.lossHistory = new ArrayList<>();
        if (history != null) {
            for (Double v : history) if (v != null && Double.isFinite(v)) this.lossHistory.add(v);
        }
    }
    public List<Double> getLossHistory() { return new ArrayList<>(lossHistory); }
    public boolean hasLossHistory() { return !lossHistory.isEmpty(); }

    public void setBestValidationWeights(float[] weights) {
        this.bestValidationWeights = weights != null ? weights.clone() : null;
        this.bestValidationWeightsLength = this.bestValidationWeights != null ? this.bestValidationWeights.length : 0;
        if (weights != null) this.payloadLoaded = true;
    }

    /** Sets metadata-only best-validation weight length for streaming sources. */
    public void setBestValidationWeightsLength(int length) {
        this.bestValidationWeightsLength = Math.max(0, length);
    }
    public boolean hasBestValidationWeights() {
        return bestValidationWeights != null || bestValidationWeightsLength > 0;
    }
    public int getBestValidationWeightsLength() {
        return bestValidationWeights != null ? bestValidationWeights.length : bestValidationWeightsLength;
    }
    public float[] getBestValidationWeights() {
        return bestValidationWeights != null ? bestValidationWeights.clone() : null;
    }

    public void setPartialEpochState(int epochIndex, long samplesConsumed, int batchIndex,
                                     double validTokens, double lossSum) {
        this.partialEpochIndex = epochIndex;
        this.partialSamplesConsumed = Math.max(0L, samplesConsumed);
        this.partialBatchIndex = Math.max(0, batchIndex);
        this.partialEpochValidTokens = validTokens;
        this.partialEpochLossSum = lossSum;
    }
    public void clearPartialEpochState() {
        this.partialEpochIndex = -1;
        this.partialSamplesConsumed = 0L;
        this.partialBatchIndex = 0;
        this.partialEpochValidTokens = 0.0;
        this.partialEpochLossSum = 0.0;
    }
    public boolean hasPartialEpochState() { return partialEpochIndex >= 0; }
    public int getPartialEpochIndex() { return partialEpochIndex; }
    public long getPartialSamplesConsumed() { return partialSamplesConsumed; }
    public int getPartialBatchIndex() { return partialBatchIndex; }
    public double getPartialEpochValidTokens() { return partialEpochValidTokens; }
    public double getPartialEpochLossSum() { return partialEpochLossSum; }

    public int getVocabSize() { return vocabSize; }
    public int getDModel() { return dModel; }
    public int getNumHeads() { return numHeads; }
    public int getNumBlocks() { return numBlocks; }
    public int getDff() { return dff; }
    public int getMaxSeqLen() { return maxSeqLen; }

    public List<float[]> getModelWeights() { return modelWeights; }
    public List<float[]> getAdamWMoments() { return adamWMoments; }
    public List<float[]> getAdamWVariances() { return adamWVariances; }
    public Map<String, Integer> getTokenizerVocab() { return tokenizerVocab; }

    // ------------------------------------------------------------------
    // Experiment / candidate identity
    // ------------------------------------------------------------------

    /** Binds this checkpoint to a specific experiment and candidate for durable identity validation. */
    public void setExperimentIdentity(String experimentId, String candidateId) {
        this.experimentId = experimentId != null ? experimentId : "";
        this.candidateId = candidateId != null ? candidateId : "";
    }

    public String getExperimentId() { return experimentId; }
    public String getCandidateId() { return candidateId; }

    // ------------------------------------------------------------------
    // Shared TrainingController state
    // ------------------------------------------------------------------

    /**
     * Snapshots the accumulated decision state of a {@link TrainingController}. The
     * controller's static policy (min-delta, divergence/overfit ratios, patience, LR
     * floor, adaptive/early-stop flags) is NOT stored here — it is re-applied from the
     * trainer's configuration on resume; only the accumulated trajectory is persisted.
     */
    public void setControllerState(TrainingController controller) {
        if (controller == null) {
            this.hasControllerState = false;
            return;
        }
        this.hasControllerState = true;
        this.controllerBestCriterion = controller.getBestCriterion();
        this.controllerBestValLoss = controller.getBestValLoss();
        this.controllerBestTrainLoss = controller.getBestTrainLoss();
        this.controllerStagnantEpochs = controller.getStagnantEpochs();
        this.controllerOverfitEpochs = controller.getOverfitEpochs();
        this.controllerLrMultiplier = controller.getLrMultiplier();
        this.controllerReducedLrCount = controller.getReducedLrCount();
        this.controllerRecoveryCount = controller.getRecoveryCount();
        this.controllerBestEpoch = controller.getBestEpoch();
        this.controllerBestLoss = controller.getBestLoss();
    }

    public boolean hasControllerState() { return hasControllerState; }

    /** Applies the persisted controller trajectory to the given controller (no-op when absent). */
    public void restoreControllerState(TrainingController controller) {
        if (controller == null || !hasControllerState) {
            return;
        }
        controller.restoreState(controllerBestCriterion, controllerBestValLoss, controllerBestTrainLoss,
                controllerStagnantEpochs, controllerOverfitEpochs, controllerLrMultiplier,
                controllerReducedLrCount, controllerRecoveryCount, controllerBestEpoch, controllerBestLoss);
    }
}
