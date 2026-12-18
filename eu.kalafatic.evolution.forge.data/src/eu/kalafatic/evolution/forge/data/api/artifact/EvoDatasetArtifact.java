package eu.kalafatic.evolution.forge.data.api.artifact;

import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Reusable, persistent EVO Training Dataset Artifact (.evodata).
 * Zip-based container containing data.jsonl, metadata.json, profile.json, and report.txt.
 */
public class EvoDatasetArtifact {

    public static final String FORMAT_VERSION = "1.1";

    public enum Status {
        CREATING,
        PREPARING,
        VALIDATING,
        FINALIZING,
        READY,
        INSUFFICIENT_SOURCE_DATA,
        CANCELLED,
        FAILED,
        CORRUPTED
    }

    private File artifactFile;
    private String name;
    private Status status = Status.PREPARING;
    private DatasetSourceConfig sourceConfig;
    private DatasetSourceStats stats;
    private double validationSplitRatio = 0.02;
    private long totalTrainTokens = 0;
    private long totalValTokens = 0;
    private List<NormalizedSample> trainSamples = new ArrayList<>();
    private List<NormalizedSample> valSamples = new ArrayList<>();

    private String tokenizerType;
    private String tokenizerVersion;
    private int tokenizerVocabSize;
    private String dataSha256 = null;
    private String valSha256 = null;
    private String semanticReportSha256 = null;
    private transient File semanticReportFile = null;
    private transient java.util.function.BooleanSupplier cancellationSupplier = null;
    private final List<String> tokenizerSpecialTokens = new ArrayList<>();
    private String loadDiagnostics = "";
    /**
     * Optional adaptation metadata. It is written as a top-level "adaptation" object.
     * Existing scratch code ignores it; old artifacts simply have no such object.
     */
    private JSONObject adaptationMetadata = null;
    /** Optional universal preparation diagnostics (format/language/dedup/template/verdict). */
    private JSONObject preparationDiagnostics = null;
    /** Optional machine-readable dataset qualification report (quality/suitability/admission). */
    private JSONObject qualificationReport = null;
    /** Streaming-save sample/token counts (used when samples were never materialized in heap). */
    private long streamedTrainCount = -1;
    private long streamedValCount = -1;
    /** True when the artifact was written from disk spools and lists can be loaded lazily. */
    private boolean lazySamplesFromStorage = false;
    private boolean samplesReleased = false;

    private static File uniqueTempFile(File target) {
        // Remove legacy fixed-name stale temp from older interrupted writes; our concurrent
        // writes use unique temp names and never share the legacy path.
        try {
            File legacy = new File(target.getAbsolutePath() + ".tmp");
            if (legacy.isFile()) java.nio.file.Files.deleteIfExists(legacy.toPath());
        } catch (Exception ignored) {}
        File parent = target.getParentFile();
        String base = target.getName() + ".tmp." + java.util.UUID.randomUUID().toString();
        return parent != null ? new File(parent, base) : new File(base);
    }

    public EvoDatasetArtifact(File artifactFile) {
        this.artifactFile = artifactFile;
        if (artifactFile != null) {
            this.name = artifactFile.getName();
        }
    }

    public void setTokenizerIdentity(String type, String version, int vocabSize, List<String> specialTokens) {
        this.tokenizerType = type;
        this.tokenizerVersion = version;
        this.tokenizerVocabSize = vocabSize;
        this.tokenizerSpecialTokens.clear();
        if (specialTokens != null) {
            this.tokenizerSpecialTokens.addAll(specialTokens);
        }
    }

    public String getTokenizerType() { return tokenizerType; }
    public String getTokenizerVersion() { return tokenizerVersion; }
    public int getTokenizerVocabSize() { return tokenizerVocabSize; }
    public List<String> getTokenizerSpecialTokens() { return new ArrayList<>(tokenizerSpecialTokens); }

    public JSONObject getPreparationDiagnostics() {
        return preparationDiagnostics != null ? new JSONObject(preparationDiagnostics.toString()) : null;
    }

    public void setPreparationDiagnostics(JSONObject diagnostics) {
        this.preparationDiagnostics = diagnostics != null ? new JSONObject(diagnostics.toString()) : null;
    }

    /** Machine-readable dataset qualification report, or null when absent. */
    public JSONObject getQualificationReport() {
        return qualificationReport != null ? new JSONObject(qualificationReport.toString()) : null;
    }

    public void setQualificationReport(JSONObject report) {
        this.qualificationReport = report != null ? new JSONObject(report.toString()) : null;
    }

    /** Qualification verdict. Missing/invalid reports yield NOT_EVALUATED. */
    public DatasetQualification.Verdict getQualificationVerdict() {
        return DatasetQualification.verdictOf(qualificationReport);
    }

    public JSONObject getAdaptationMetadata() {
        return adaptationMetadata != null ? new JSONObject(adaptationMetadata.toString()) : new JSONObject();
    }

    public void setAdaptationMetadata(JSONObject metadata) {
        this.adaptationMetadata = metadata != null ? new JSONObject(metadata.toString()) : null;
    }

    /**
     * Non-empty when loading produced integrity/format warnings or the artifact
     * was detected as corrupted.
     */
    public String getLoadDiagnostics() { return loadDiagnostics; }

    /**
     * Validates that a training tokenizer is compatible with the tokenizer
     * identity declared by this dataset (when one is declared). A dataset without
     * a declared tokenizer is treated as raw text (tokenizer-agnostic) and passes.
     *
     * @throws IllegalStateException when the declared tokenizer mismatches
     */
    public void validateTokenizerCompatibility(String tokenizerType, int vocabSize) {
        if (this.tokenizerType == null || this.tokenizerType.isEmpty()) {
            return; // no declared identity: dataset is raw text
        }
        if (!this.tokenizerType.equals(tokenizerType)) {
            throw new IllegalStateException(String.format(
                    "Tokenizer mismatch: dataset '%s' was prepared with tokenizer '%s' but training uses '%s'.",
                    name != null ? name : artifactFile.getName(), this.tokenizerType, tokenizerType));
        }
        if (this.tokenizerVocabSize > 0 && vocabSize != this.tokenizerVocabSize) {
            // A dataset stamped with a different vocab size than the training tokenizer is a
            // real integrity problem: the model embedding/output dimensions would not match
            // the prepared corpus. Fail loudly rather than silently train a mismatched model.
            throw new IllegalStateException(String.format(
                    "Tokenizer vocab-size mismatch: dataset '%s' was prepared with vocab size %d but training uses %d.",
                    name != null ? name : artifactFile.getName(), this.tokenizerVocabSize, vocabSize));
        }
    }

    public void save(List<NormalizedSample> allSamples, DatasetSourceConfig config, DatasetSourceStats stats, double valSplit) throws Exception {
        // Preserve terminal statuses set explicitly by the caller (e.g. CANCELLED
        // after an interrupted acquisition); only default the status when unset.
        if (this.status == null || this.status == Status.CREATING) {
            this.status = Status.PREPARING;
        }
        this.sourceConfig = config;
        this.stats = stats;
        this.validationSplitRatio = valSplit;

        if (artifactFile.getParentFile() != null) {
            artifactFile.getParentFile().mkdirs();
        }

        // Split samples after deduplication & prevent Train/Validation Leakage
        trainSamples.clear();
        valSamples.clear();
        streamedTrainCount = -1;
        streamedValCount = -1;
        lazySamplesFromStorage = false;
        samplesReleased = false;
        totalTrainTokens = 0;
        totalValTokens = 0;

        List<NormalizedSample> samplesToSplit = new ArrayList<>(allSamples);

        // TREE-LEVEL isolation: group messages by conversation tree, then split whole
        // trees (never individual messages). A parent message and its child replies from
        // the same OASST tree can therefore never leak across the train/validation
        // boundary. Samples without a conversation id are each their own atomic unit.
        java.util.Map<String, java.util.List<NormalizedSample>> treeGroups = new java.util.LinkedHashMap<>();
        java.util.List<NormalizedSample> ungrouped = new java.util.ArrayList<>();
        for (NormalizedSample s : samplesToSplit) {
            String treeId = treeIdentity(s);
            if (treeId != null) {
                treeGroups.computeIfAbsent(treeId, k -> new java.util.ArrayList<>()).add(s);
            } else {
                ungrouped.add(s);
            }
        }

        java.util.List<java.util.List<NormalizedSample>> units = new java.util.ArrayList<>(treeGroups.values());
        for (NormalizedSample s : ungrouped) {
            java.util.List<NormalizedSample> unit = new java.util.ArrayList<>(1);
            unit.add(s);
            units.add(unit);
        }
        java.util.Collections.shuffle(units, new java.util.Random(42));

        int valCount = (int) Math.round(samplesToSplit.size() * valSplit);
        if (samplesToSplit.size() >= 2 && valSplit > 0.0 && valCount == 0) {
            valCount = 1;
        }
        if (valCount >= samplesToSplit.size()) {
            valCount = Math.max(0, samplesToSplit.size() - 1);
        }

        // Greedily mark whole trees for the validation partition until the target sample
        // count is reached. A tree is atomic: it is never split across partitions.
        boolean[] unitToVal = new boolean[units.size()];
        int valAssigned = 0;
        for (int u = 0; u < units.size(); u++) {
            unitToVal[u] = valAssigned < valCount;
            if (unitToVal[u]) {
                valAssigned += units.get(u).size();
            }
        }

        java.util.Set<String> trainHashes = new java.util.HashSet<>();
        java.util.Set<String> trainNormHashes = new java.util.HashSet<>();

        // Pass 1: assign all training trees and collect the complete train hash set.
        for (int u = 0; u < units.size(); u++) {
            if (unitToVal[u]) continue;
            for (NormalizedSample sample : units.get(u)) {
                trainSamples.add(sample);
                if (sample.getHash() != null) {
                    trainHashes.add(sample.getHash());
                }
                String normText = sample.toFullText().toLowerCase().replaceAll("[^a-z0-9]", "");
                if (!normText.isEmpty()) {
                    trainNormHashes.add(normText);
                }
                totalTrainTokens += sample.getTokenCount() > 0 ? sample.getTokenCount() : (sample.getCharCount() / 4);
            }
        }

        // Pass 2: assign validation trees, excluding any sample whose exact or normalized
        // text duplicates a training sample (a cross-tree near-duplicate safety net).
        for (int u = 0; u < units.size(); u++) {
            if (!unitToVal[u]) continue;
            for (NormalizedSample sample : units.get(u)) {
                String sampleHash = sample.getHash();
                String normText = sample.toFullText().toLowerCase().replaceAll("[^a-z0-9]", "");
                boolean isLeaking = (sampleHash != null && trainHashes.contains(sampleHash)) ||
                        (!normText.isEmpty() && trainNormHashes.contains(normText));
                if (isLeaking) {
                    if (stats != null) {
                        stats.incrementTrainValLeakage();
                    }
                    continue;
                }
                valSamples.add(sample);
                totalValTokens += sample.getTokenCount() > 0 ? sample.getTokenCount() : (sample.getCharCount() / 4);
            }
        }

        // Determine final status before serializing metadata and report
        if (this.status != Status.CANCELLED && this.status != Status.FAILED) {
            if (stats != null && stats.getRequestedUsableBytes() > 0 && stats.getAcceptedBytes() < stats.getRequestedUsableBytes()) {
                this.status = Status.INSUFFICIENT_SOURCE_DATA;
            } else {
                this.status = Status.READY;
            }
        }

        // Write to temporary archive first (transactional semantics)
        File tempFile = uniqueTempFile(artifactFile);
        long fixedTimestamp = 1704067200000L; // Deterministic zip entry timestamp

        // Incremental serialization (A4): the data.jsonl / val_data.jsonl entries are
        // streamed sample-by-sample into the archive while the SHA-256 digest and byte
        // count are accumulated on the fly. No complete serialized payload (byte[]) is
        // ever retained in JVM heap, so archive write memory is bounded independently of
        // dataset size.
        long actualTrainingBytes;
        long actualValidationBytes;
        String trainSha256;
        String valSha256;
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tempFile), StandardCharsets.UTF_8)) {
            // 1. data.jsonl (streamed)
            ZipEntry zeData = new ZipEntry("data.jsonl");
            zeData.setTime(fixedTimestamp);
            zos.putNextEntry(zeData);
            java.security.MessageDigest trainMd = java.security.MessageDigest.getInstance("SHA-256");
            actualTrainingBytes = writeJsonlStreamed(zos, trainSamples, trainMd);
            zos.closeEntry();
            trainSha256 = digestHex(trainMd);
            // Record the canonical content-derived fingerprint so a freshly-saved artifact
            // reports the same identity as a re-loaded one (no re-hash on read).
            this.dataSha256 = trainSha256;

            // 2. val_data.jsonl (streamed)
            ZipEntry zeVal = new ZipEntry("val_data.jsonl");
            zeVal.setTime(fixedTimestamp);
            zos.putNextEntry(zeVal);
            java.security.MessageDigest valMd = java.security.MessageDigest.getInstance("SHA-256");
            actualValidationBytes = writeJsonlStreamed(zos, valSamples, valMd);
            zos.closeEntry();
            valSha256 = digestHex(valMd);
            this.valSha256 = valSha256;

            // Stats must be finalized before the report/metadata text is built, so the
            // measured byte counts are reflected in both documents.
            if (stats != null) {
                stats.setTrainingBytes(actualTrainingBytes);
                stats.setValidationBytes(actualValidationBytes);
            }
            byte[] reportEntryBytes = buildReportText().getBytes(StandardCharsets.UTF_8);
            String reportSha256 = sha256Hex(reportEntryBytes);
            byte[] metaEntryBytes = buildMetadataJson(trainSha256, valSha256, reportSha256,
                    actualTrainingBytes, actualValidationBytes).getBytes(StandardCharsets.UTF_8);

            // 3. metadata.json
            ZipEntry zeMeta = new ZipEntry("metadata.json");
            zeMeta.setTime(fixedTimestamp);
            zos.putNextEntry(zeMeta);
            zos.write(metaEntryBytes);
            zos.closeEntry();

            // 4. report.txt
            ZipEntry zeReport = new ZipEntry("report.txt");
            zeReport.setTime(fixedTimestamp);
            zos.putNextEntry(zeReport);
            zos.write(reportEntryBytes);
            zos.closeEntry();
        } catch (Exception ex) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw ex;
        }

        // Validate the temporary archive BEFORE atomic publication so a failed write never
        // replaces the previous valid artifact. Unique temp names keep concurrent writers
        // from corrupting each other's in-progress archive.
        try {
            validateArtifact(tempFile);
        } catch (Exception ex) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw ex;
        }
        try {
            try {
                java.nio.file.Files.move(tempFile.toPath(), artifactFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                java.nio.file.Files.move(tempFile.toPath(), artifactFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception moveError) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw moveError;
        }
    }

    /**
     * Streams one JSONL entry (one sample per line) into the archive output stream,
     * feeding every byte into the provided SHA-256 digest and returning the total byte
     * count. Memory is bounded: only the current sample's serialized line is held at a
     * time — never the complete entry.
     */
    private static long writeJsonlStreamed(ZipOutputStream zos, List<NormalizedSample> samples,
                                           java.security.MessageDigest digest) throws java.io.IOException {
        long total = 0L;
        for (NormalizedSample s : samples) {
            byte[] lineBytes = (s.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8);
            zos.write(lineBytes);
            digest.update(lineBytes);
            total += lineBytes.length;
        }
        return total;
    }

    private static String digestHex(java.security.MessageDigest md) {
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Bounded-memory validation: verifies archive integrity and content requirements by
     * streaming entries (checksum verification, record counting, placeholder scan) without
     * materializing the complete sample list. This keeps both the write path ({@link #save})
     * and the metadata-rewrite path ({@link #rewriteMetadataWithTokenizerIdentity}) bounded.
     */
    private void validateArtifact(File file) throws Exception {
        if (!file.exists() || file.length() == 0) {
            this.status = Status.FAILED;
            throw new IllegalStateException("Dataset artifact file is missing or 0 bytes.");
        }

        // Pass 1: load metadata.json (small) to obtain the recorded entry checksums.
        Map<String, String> entrySha256 = new HashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(file), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name != null && !name.contains("..") && "metadata.json".equals(new File(name).getName())) {
                    byte[] metaBytes = zis.readAllBytes(); // metadata.json is small (bounded)
                    JSONObject metaJson = new JSONObject(new String(metaBytes, StandardCharsets.UTF_8));
                    JSONObject filesObj = metaJson.optJSONObject("files");
                    if (filesObj != null) {
                        for (Object keyObj : filesObj.keySet()) {
                            String key = (String) keyObj;
                            JSONObject fObj = filesObj.optJSONObject(key);
                            if (fObj != null) {
                                String sha = fObj.optString("sha256", "");
                                if (!sha.isEmpty()) {
                                    entrySha256.put(key, sha);
                                }
                            }
                        }
                    }
                }
                zis.closeEntry();
            }
        }

        // Pass 2: stream data entries, verifying checksums (exact raw bytes) and scanning
        // for placeholders. The DigestInputStream hashes the exact decompressed entry bytes
        // as they pass through, so no reconstructed-line assumption is required.
        long trainRecords = 0;
        java.util.List<String> integrityFailures = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(file), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name == null || name.contains("..") || name.startsWith("/") || name.contains("\\..") || name.contains("../")) {
                    zis.closeEntry();
                    continue;
                }
                String normalizedName = new File(name).getName();
                if ("data.jsonl".equals(normalizedName) || "val_data.jsonl".equals(normalizedName)) {
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                    java.io.InputStream digestStream = new java.security.DigestInputStream(zis, md);
                    BufferedReader r = new BufferedReader(new InputStreamReader(digestStream, StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        if ("data.jsonl".equals(normalizedName)) {
                            trainRecords++;
                            if (line.contains("Sample #") && line.contains("Normalized sample content")) {
                                this.status = Status.FAILED;
                                throw new IllegalStateException("Validation failed: Artifact contains synthetic placeholder records.");
                            }
                        }
                    }
                    String storedSha = entrySha256.get(normalizedName);
                    String computedSha = digestHex(md);
                    if (storedSha != null && !storedSha.isEmpty() && !storedSha.equals(computedSha)) {
                        integrityFailures.add(normalizedName + " checksum mismatch");
                    }
                } else if ("semantic_report.jsonl".equals(normalizedName)) {
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                    java.io.InputStream digestStream = new java.security.DigestInputStream(zis, md);
                    byte[] sink = new byte[8192];
                    while (digestStream.read(sink) >= 0) { /* stream */ }
                    String storedSha = entrySha256.get(normalizedName);
                    String computedSha = digestHex(md);
                    if (storedSha != null && !storedSha.isEmpty() && !storedSha.equals(computedSha)) {
                        integrityFailures.add("semantic_report.jsonl checksum mismatch");
                    }
                }
                zis.closeEntry();
            }
        }

        if (!integrityFailures.isEmpty()) {
            this.status = Status.FAILED;
            throw new IllegalStateException("Validation failed: dataset artifact integrity check failed: " + String.join("; ", integrityFailures));
        }
        if (trainRecords == 0) {
            this.status = Status.FAILED;
            throw new IllegalStateException("Validation failed: Dataset artifact contains 0 training samples.");
        }
    }

    public static EvoDatasetArtifact load(File file) throws Exception {
        return load(file, true);
    }

    /**
     * Loads artifact metadata, statistics, integrity checksums and validation status while
     * leaving sample lists lazy on disk. Sample lists are materialized only when a caller
     * invokes getSamples/getTrainSamples/getValSamples. Used by cache reuse and other
     * bounded-memory consumers that must not load the complete corpus into heap.
     */
    public static EvoDatasetArtifact loadMetadataOnly(File file) throws Exception {
        return load(file, false);
    }

    private static EvoDatasetArtifact load(File file, boolean materializeSamples) throws Exception {
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(file);
        artifact.trainSamples.clear();
        artifact.valSamples.clear();
        artifact.loadDiagnostics = "";
        long metaTrainSamples = -1;
        long metaValSamples = -1;
        Status loadedStatus = null;

        // Pass 1: metadata.json (integrity manifest, tokenizer identity, format version)
        Map<String, String> entrySha256 = new HashMap<>();
        String formatVersion = null;
        JSONObject metaJson = null;

        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(file), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name == null || name.contains("..") || name.startsWith("/") || name.contains("\\..") || name.contains("../")) {
                    zis.closeEntry();
                    continue;
                }
                if ("metadata.json".equals(new File(name).getName())) {
                    byte[] entryBytes = zis.readAllBytes();
                    metaJson = new JSONObject(new String(entryBytes, StandardCharsets.UTF_8));
                }
                zis.closeEntry();
            }
        }

        if (metaJson != null) {
            try {
                formatVersion = metaJson.optString("formatVersion", null);
                String statusStr = metaJson.optString("status", null);
                if (statusStr != null) {
                    try {
                        loadedStatus = Status.valueOf(statusStr);
                    } catch (Exception ignored) {}
                }

                if (formatVersion != null && !formatVersion.isEmpty()) {
                    String major = formatVersion.contains(".") ? formatVersion.substring(0, formatVersion.indexOf('.')) : formatVersion;
                    if (!"1".equals(major)) {
                        artifact.status = Status.CORRUPTED;
                        artifact.loadDiagnostics = "Unsupported .evodata format version: " + formatVersion;
                    }
                }

                JSONObject filesObj = metaJson.optJSONObject("files");
                if (filesObj != null) {
                    for (Object keyObj : filesObj.keySet()) {
                        String key = (String) keyObj;
                        JSONObject fObj = filesObj.optJSONObject(key);
                        if (fObj != null) {
                            String sha = fObj.optString("sha256", "");
                            if (!sha.isEmpty()) {
                                entrySha256.put(key, sha);
                            }
                        }
                    }
                }
                // Expose the content-derived training-entry checksum as the canonical
                // dataset fingerprint (deterministic, full-corpus identity without
                // requiring the complete corpus String in heap).
                artifact.dataSha256 = entrySha256.get("data.jsonl");
                artifact.valSha256 = entrySha256.get("val_data.jsonl");
                artifact.semanticReportSha256 = entrySha256.get("semantic_report.jsonl");

                JSONObject tokenizerObj = metaJson.optJSONObject("tokenizer");
                if (tokenizerObj != null) {
                    artifact.tokenizerType = tokenizerObj.optString("type", null);
                    artifact.tokenizerVersion = tokenizerObj.optString("version", null);
                    artifact.tokenizerVocabSize = tokenizerObj.optInt("vocabSize", 0);
                    JSONArray specialArr = tokenizerObj.optJSONArray("specialTokens");
                    if (specialArr != null) {
                        for (int i = 0; i < specialArr.length(); i++) {
                            artifact.tokenizerSpecialTokens.add(specialArr.optString(i));
                        }
                    }
                }
                JSONObject adaptationObj = metaJson.optJSONObject("adaptation");
                if (adaptationObj != null) {
                    artifact.adaptationMetadata = new JSONObject(adaptationObj.toString());
                }
                JSONObject prepObj = metaJson.optJSONObject("preparation");
                if (prepObj != null) {
                    artifact.preparationDiagnostics = new JSONObject(prepObj.toString());
                }
                JSONObject qualObj = metaJson.optJSONObject("qualification");
                if (qualObj != null) {
                    artifact.qualificationReport = new JSONObject(qualObj.toString());
                }

                artifact.stats = new DatasetSourceStats();
                JSONObject statsObj = metaJson.optJSONObject("statistics");

                long req = metaJson.optLong("requestedUsableBytes", statsObj != null ? statsObj.optLong("requestedUsableBytes", 0) : 0);
                long actual = metaJson.optLong("actualUsableBytes", metaJson.optLong("acceptedBytes", statsObj != null ? statsObj.optLong("acceptedBytes", 0) : 0));
                long dl = metaJson.optLong("downloadedBytes", 0);

                JSONArray sourcesArray = metaJson.optJSONArray("sources");
                if (sourcesArray != null && sourcesArray.length() > 0) {
                    JSONObject srcObj = sourcesArray.optJSONObject(0);
                    if (srcObj != null) {
                        if (dl == 0) dl = srcObj.optLong("downloadedBytes", 0);
                        if (actual == 0) actual = srcObj.optLong("acceptedBytes", 0);
                    }
                }

                artifact.stats.setRequestedUsableBytes(req);
                artifact.stats.setAcceptedBytes(actual);
                artifact.stats.setDownloadedBytes(dl);
                artifact.stats.setExtractedBytes(metaJson.optLong("extractedBytes", actual));
                artifact.stats.setRawContentBytes(metaJson.optLong("rawContentBytes", dl));
                artifact.stats.setRejectedBytes(metaJson.optLong("rejectedBytes", 0));
                artifact.stats.setDuplicateBytes(metaJson.optLong("duplicateBytes", 0));
                artifact.stats.setTrainingBytes(metaJson.optLong("trainingBytes", statsObj != null ? statsObj.optLong("totalTrainingBytes", 0) : 0));
                artifact.stats.setValidationBytes(metaJson.optLong("validationBytes", 0));

                long accRecs = metaJson.optLong("acceptedRecords", statsObj != null ? statsObj.optLong("acceptedRecords", 0) : 0);
                long rejRecs = metaJson.optLong("rejectedRecords", statsObj != null ? statsObj.optLong("rejectedRecords", 0) : 0);
                long dupRecs = metaJson.optLong("duplicateRecords", statsObj != null ? statsObj.optLong("duplicateRecords", 0) : 0);
                artifact.stats.setAcceptedRecords(accRecs);
                artifact.stats.setRejectedRecords(rejRecs);
                artifact.stats.setDuplicateRecords(dupRecs);
                metaTrainSamples = metaJson.optLong("trainSamples", -1);
                metaValSamples = metaJson.optLong("valSamples", -1);

                if (statsObj != null) {
                    artifact.stats.setExactDuplicates(statsObj.optLong("exactDuplicates", 0));
                    artifact.stats.setNormalizedDuplicates(statsObj.optLong("normalizedDuplicates", 0));
                    artifact.stats.setNearDuplicates(statsObj.optLong("nearDuplicates", 0));
                    artifact.stats.setMalformedJsonCount(statsObj.optLong("malformedJsonCount", 0));
                    artifact.stats.setEmptyMeaninglessCount(statsObj.optLong("emptyMeaninglessCount", 0));
                    artifact.stats.setCorruptedTextCount(statsObj.optLong("corruptedTextCount", 0));
                    artifact.stats.setInvalidQaCount(statsObj.optLong("invalidQaCount", 0));
                    artifact.stats.setTrainValLeakageCount(statsObj.optLong("trainValLeakageCount", 0));
                }
            } catch (Exception e) {
                artifact.status = Status.CORRUPTED;
                artifact.loadDiagnostics = "Metadata parsing failed: " + e.getMessage();
            }
        } else {
            // Legacy artifacts without metadata.json remain loadable.
            if (artifact.loadDiagnostics.isEmpty()) {
                artifact.loadDiagnostics = "No metadata.json entry found; integrity checks skipped.";
            }
        }

        // Pass 2: data entries with checksum verification. Stream-parse each entry line by
        // line (DigestInputStream hashes the exact raw bytes) instead of readAllBytes +
        // split("\n"), which transiently tripled memory (byte[] + UTF-16 String + String[]).
        // The resulting trainSamples/valSamples lists are still materialized — that is
        // load()'s contract — but the transient archive-wide copies are eliminated.
        List<String> integrityFailures = new ArrayList<>();
        boolean semanticReportSeen = false;
        long trainLines = 0, valLines = 0;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(file), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                // Security check against Zip Slip path traversal
                if (name == null || name.contains("..") || name.startsWith("/") || name.contains("\\..") || name.contains("../")) {
                    zis.closeEntry();
                    continue;
                }
                String normalizedName = new File(name).getName();
                if ("data.jsonl".equals(normalizedName) || "val_data.jsonl".equals(normalizedName)) {
                    boolean isVal = "val_data.jsonl".equals(normalizedName);
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                    java.io.InputStream digestStream = new java.security.DigestInputStream(zis, md);
                    BufferedReader r = new BufferedReader(new InputStreamReader(digestStream, StandardCharsets.UTF_8));

                    String line;
                    while ((line = r.readLine()) != null) {
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) continue;
                        if (isVal) valLines++; else trainLines++;
                        if (!materializeSamples) continue;
                        if (!trimmed.isEmpty()) {
                            try {
                                JSONObject json = new JSONObject(trimmed);
                                NormalizedSample sample = new NormalizedSample();
                                if (json.has("id") && !json.isNull("id")) {
                                    sample.setId(json.optString("id"));
                                }
                                String typeStr = json.optString("type", json.optString("sampleType", "TEXT"));
                                sample.setType(TrainingSampleType.fromString(typeStr));
                                String inst = null;
                                if (json.has("instruction") && !json.isNull("instruction")) {
                                    inst = json.optString("instruction");
                                } else if (json.has("prompt") && !json.isNull("prompt")) {
                                    inst = json.optString("prompt");
                                }
                                String resp = json.has("response") && !json.isNull("response") ? json.optString("response") : null;
                                if (inst != null || resp != null) {
                                    sample.setInstruction(inst);
                                    sample.setResponse(resp);
                                } else {
                                    sample.setText(json.optString("text", ""));
                                }
                                if (json.has("conversationId") && !json.isNull("conversationId")) {
                                    sample.setConversationId(json.optString("conversationId"));
                                }
                                if (json.has("messages")) {
                                    JSONArray msgArray = json.optJSONArray("messages");
                                    if (msgArray != null) {
                                        List<NormalizedMessage> normMsgs = new ArrayList<>();
                                        for (int i = 0; i < msgArray.length(); i++) {
                                            JSONObject mObj = msgArray.optJSONObject(i);
                                            if (mObj != null) {
                                                NormalizedMessage m = new NormalizedMessage();
                                                m.setRole(mObj.optString("role", "user"));
                                                m.setText(mObj.optString("text", mObj.optString("content", "")));
                                                m.setMessageId(mObj.has("messageId") && !mObj.isNull("messageId") ? mObj.optString("messageId") : null);
                                                m.setParentMessageId(mObj.has("parentMessageId") && !mObj.isNull("parentMessageId") ? mObj.optString("parentMessageId") : null);
                                                if (mObj.has("name") && !mObj.isNull("name")) m.setName(mObj.optString("name"));
                                                if (mObj.has("tool_call_id") && !mObj.isNull("tool_call_id")) m.setToolCallId(mObj.optString("tool_call_id"));
                                                if (mObj.has("tool_calls") && !mObj.isNull("tool_calls")) m.setToolCallsJson(mObj.opt("tool_calls").toString());
                                                normMsgs.add(m);
                                            }
                                        }
                                        sample.setConversationMessages(normMsgs);
                                    }
                                }
                                sample.setSource(json.optString("source", file.getName()));
                                sample.setQualityScore(json.optDouble("qualityScore", 1.0));
                                if (json.has("language")) sample.setLanguage(json.optString("language", "en"));
                                if (json.has("category")) sample.setCategory(json.optString("category", ""));
                                JSONObject metaObj = json.optJSONObject("metadata");
                                if (metaObj != null) {
                                    for (Object mk : metaObj.keySet()) {
                                        sample.getMetadata().put(String.valueOf(mk), metaObj.opt(String.valueOf(mk)));
                                    }
                                }
                                sample.setTokenCount(json.optInt("tokenCount", 0));
                                sample.setHash(json.optString("hash", null));
                                sample.recalculateCountsAndHash();

                                if (isVal) {
                                    artifact.valSamples.add(sample);
                                    artifact.totalValTokens += sample.getTokenCount();
                                } else {
                                    artifact.trainSamples.add(sample);
                                    artifact.totalTrainTokens += sample.getTokenCount();
                                }
                            } catch (Exception ex) {
                                // Do NOT silently convert malformed JSON records into synthetic training samples
                                if (artifact.stats != null) {
                                    artifact.stats.incrementRejected();
                                    artifact.stats.addRejectedBytes(trimmed.getBytes(StandardCharsets.UTF_8).length);
                                }
                            }
                        }
                    }

                    String storedSha = entrySha256.get(normalizedName);
                    String computedSha = digestHex(md);
                    if (storedSha != null && !storedSha.isEmpty() && !storedSha.equals(computedSha)) {
                        integrityFailures.add(normalizedName + " checksum mismatch (stored " + storedSha + ", computed " + computedSha + ")");
                    }
                } else if ("semantic_report.jsonl".equals(normalizedName)) {
                    semanticReportSeen = true;
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                    java.io.InputStream digestStream = new java.security.DigestInputStream(zis, md);
                    byte[] sink = new byte[8192];
                    while (digestStream.read(sink) >= 0) { /* stream only */ }
                    String storedSha = entrySha256.get(normalizedName);
                    String computedSha = digestHex(md);
                    if (storedSha != null && !storedSha.isEmpty() && !storedSha.equals(computedSha)) {
                        integrityFailures.add("semantic_report.jsonl checksum mismatch (stored " + storedSha + ", computed " + computedSha + ")");
                    }
                }
                zis.closeEntry();
            }
        }

        String expectedSemanticSha = entrySha256.get("semantic_report.jsonl");
        if (expectedSemanticSha != null && !expectedSemanticSha.isEmpty() && !semanticReportSeen) {
            integrityFailures.add("semantic_report.jsonl listed in metadata but entry is missing");
        }
        if (!integrityFailures.isEmpty()) {
            artifact.status = Status.CORRUPTED;
            artifact.loadDiagnostics = "Integrity verification failed: " + String.join("; ", integrityFailures);
        }

        if (loadedStatus != null && artifact.status != Status.CORRUPTED) {
            artifact.status = loadedStatus;
        } else if (loadedStatus == null && artifact.status != Status.CORRUPTED) {
            artifact.status = Status.READY;
        }
        if (!materializeSamples) {
            artifact.streamedTrainCount = metaTrainSamples >= 0 ? metaTrainSamples : trainLines;
            artifact.streamedValCount = metaValSamples >= 0 ? metaValSamples : valLines;
            artifact.lazySamplesFromStorage = true;
            artifact.samplesReleased = false;
            artifact.trainSamples.clear();
            artifact.valSamples.clear();
        }
        return artifact;
    }

    private long trainCount() { return streamedTrainCount >= 0 ? streamedTrainCount : trainSamples.size(); }
    private long valCount() { return streamedValCount >= 0 ? streamedValCount : valSamples.size(); }

    private static long streamFileEntry(ZipOutputStream zos, File spool, java.security.MessageDigest digest) throws java.io.IOException {
        long total = 0L;
        if (spool == null || !spool.isFile()) return 0L;
        try (java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(spool))) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) {
                zos.write(buf, 0, r);
                digest.update(buf, 0, r);
                total += r;
            }
        }
        return total;
    }

    /**
     * Bounded-memory artifact writer: streams pre-partitioned JSONL spool files directly
     * into the archive without materializing NormalizedSample lists. Used by the streaming
     * preparation pipeline; partitions are assigned upstream with duplicate-group-safe
     * deterministic partitioning. Existing {@link #save(List, ...)} remains unchanged for
     * backward compatibility.
     */
    public void saveStreamingSpools(File trainSpool, File valSpool, long trainSampleCount, long valSampleCount,
                                    long trainTokens, long valTokens, DatasetSourceConfig config,
                                    DatasetSourceStats stats) throws Exception {
        if (this.status == null || this.status == Status.CREATING) this.status = Status.PREPARING;
        this.sourceConfig = config;
        this.stats = stats;
        this.streamedTrainCount = trainSampleCount;
        this.streamedValCount = valSampleCount;
        this.totalTrainTokens = trainTokens;
        this.totalValTokens = valTokens;
        this.trainSamples.clear();
        this.valSamples.clear();
        this.lazySamplesFromStorage = false;
        this.samplesReleased = false;
        if (artifactFile.getParentFile() != null) artifactFile.getParentFile().mkdirs();

        if (this.status != Status.CANCELLED && this.status != Status.FAILED) {
            if (stats != null && stats.getRequestedUsableBytes() > 0
                    && stats.getAcceptedBytes() < stats.getRequestedUsableBytes()) {
                this.status = Status.INSUFFICIENT_SOURCE_DATA;
            } else {
                this.status = Status.READY;
            }
        }
        File tempFile = uniqueTempFile(artifactFile);
        long fixedTimestamp = 1704067200000L;
        long actualTrainingBytes, actualValidationBytes;
        String trainSha256, valSha256;
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tempFile), StandardCharsets.UTF_8)) {
            java.security.MessageDigest trainMd = java.security.MessageDigest.getInstance("SHA-256");
            ZipEntry zeData = new ZipEntry("data.jsonl");
            zeData.setTime(fixedTimestamp);
            zos.putNextEntry(zeData);
            actualTrainingBytes = streamFileEntry(zos, trainSpool, trainMd);
            zos.closeEntry();
            trainSha256 = digestHex(trainMd);
            this.dataSha256 = trainSha256;

            java.security.MessageDigest valMd = java.security.MessageDigest.getInstance("SHA-256");
            ZipEntry zeVal = new ZipEntry("val_data.jsonl");
            zeVal.setTime(fixedTimestamp);
            zos.putNextEntry(zeVal);
            actualValidationBytes = streamFileEntry(zos, valSpool, valMd);
            zos.closeEntry();
            valSha256 = digestHex(valMd);
            this.valSha256 = valSha256;

            if (stats != null) {
                stats.setTrainingBytes(actualTrainingBytes);
                stats.setValidationBytes(actualValidationBytes);
            }
            byte[] reportEntryBytes = buildReportText().getBytes(StandardCharsets.UTF_8);
            String reportSha256 = sha256Hex(reportEntryBytes);
            boolean hasSemantic = semanticReportFile != null && semanticReportFile.isFile();
            if (hasSemantic) {
                java.security.MessageDigest smd = java.security.MessageDigest.getInstance("SHA-256");
                try (java.io.InputStream in = new java.io.BufferedInputStream(
                        new FileInputStream(semanticReportFile))) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) smd.update(buf, 0, n);
                }
                this.semanticReportSha256 = digestHex(smd);
            }
            byte[] metaEntryBytes = buildMetadataJson(trainSha256, valSha256, reportSha256,
                    actualTrainingBytes, actualValidationBytes).getBytes(StandardCharsets.UTF_8);
            ZipEntry zeMeta = new ZipEntry("metadata.json");
            zeMeta.setTime(fixedTimestamp);
            zos.putNextEntry(zeMeta);
            zos.write(metaEntryBytes);
            zos.closeEntry();
            ZipEntry zeReport = new ZipEntry("report.txt");
            zeReport.setTime(fixedTimestamp);
            zos.putNextEntry(zeReport);
            zos.write(reportEntryBytes);
            zos.closeEntry();
            if (hasSemantic) {
                ZipEntry zeSemantic = new ZipEntry("semantic_report.jsonl");
                zeSemantic.setTime(fixedTimestamp);
                zos.putNextEntry(zeSemantic);
                try (java.io.InputStream in = new java.io.BufferedInputStream(
                        new FileInputStream(semanticReportFile))) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        } catch (Exception ex) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw ex;
        }
        // Cooperative cancellation during artifact writing: never replace the previous
        // valid artifact and never leave the temporary archive behind.
        if (cancellationSupplier != null && cancellationSupplier.getAsBoolean()) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            this.status = Status.CANCELLED;
            throw new java.util.concurrent.CancellationException("Canonical artifact write cancelled: " + artifactFile);
        }
        try {
            validateArtifact(tempFile);
        } catch (Exception ex) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw ex;
        }
        try {
            try {
                java.nio.file.Files.move(tempFile.toPath(), artifactFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                java.nio.file.Files.move(tempFile.toPath(), artifactFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception moveError) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw moveError;
        }
        this.lazySamplesFromStorage = true;
        this.trainSamples.clear();
        this.valSamples.clear();
    }

    private void materializeLazySamples() {
        if (!lazySamplesFromStorage || samplesReleased) return;
        if (!trainSamples.isEmpty() || !valSamples.isEmpty()) return;
        if (artifactFile == null || !artifactFile.isFile()) return;
        lazySamplesFromStorage = false;
        try {
            EvoDatasetArtifact loaded = EvoDatasetArtifact.load(artifactFile);
            trainSamples.addAll(loaded.getTrainSamples());
            valSamples.addAll(loaded.getValSamples());
        } catch (Exception ignored) {
            lazySamplesFromStorage = true;
        }
    }

    private String buildMetadataJson(String trainSha256, String valSha256, String reportSha256, long trainBytes, long valBytes) {
        // Deterministic timestamp keeps byte-level reproducibility of the archive.
        long deterministicTimestamp = 1704067200000L;
        long acceptedRecs = stats != null ? stats.getAcceptedRecords() : (trainCount() + valCount());
        long rejectedRecs = stats != null ? stats.getRejectedRecords() : 0;
        long duplicateRecs = stats != null ? stats.getDuplicateRecords() : 0;
        long acceptedB = stats != null ? stats.getAcceptedBytes() : 0;
        long downloadedB = stats != null ? stats.getDownloadedBytes() : 0;
        long estTokens = stats != null && stats.getEstimatedTokens() > 0 ? stats.getEstimatedTokens() : (totalTrainTokens + totalValTokens);

        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"formatVersion\": \"").append(FORMAT_VERSION).append("\",\n");
        sb.append("  \"datasetId\": \"").append(name != null ? name : "evodata").append("\",\n");
        sb.append("  \"name\": \"").append(name != null ? name : "evodata").append("\",\n");
        sb.append("  \"createdTimestamp\": ").append(deterministicTimestamp).append(",\n");
        sb.append("  \"timestamp\": ").append(deterministicTimestamp).append(",\n");
        sb.append("  \"status\": \"").append(status.name()).append("\",\n");
        sb.append("  \"source\": \"").append(sourceConfig != null ? sourceConfig.getSourceType() : "UNKNOWN").append("\",\n");
        sb.append("  \"repository\": \"").append(sourceConfig != null ? sourceConfig.getRepository() : "").append("\",\n");
        sb.append("  \"sources\": [\n");
        sb.append("    {\n");
        sb.append("      \"sourceType\": \"").append(sourceConfig != null ? sourceConfig.getSourceType() : "UNKNOWN").append("\",\n");
        sb.append("      \"repository\": \"").append(sourceConfig != null ? sourceConfig.getRepository() : "").append("\",\n");
        if (sourceConfig != null && sourceConfig.getRevision() != null && !sourceConfig.getRevision().isEmpty()) {
            sb.append("      \"revision\": \"").append(sourceConfig.getRevision()).append("\",\n");
        }
        if (sourceConfig != null && sourceConfig.getConfiguration() != null && !sourceConfig.getConfiguration().isEmpty()) {
            sb.append("      \"configuration\": \"").append(sourceConfig.getConfiguration()).append("\",\n");
        }
        if (sourceConfig != null && sourceConfig.getSplit() != null) {
            sb.append("      \"split\": \"").append(sourceConfig.getSplit()).append("\",\n");
        }
        sb.append("      \"downloadedBytes\": ").append(downloadedB).append(",\n");
        sb.append("      \"acceptedBytes\": ").append(acceptedB).append("\n");
        sb.append("    }\n");
        sb.append("  ],\n");
        sb.append("  \"files\": {\n");
        sb.append("    \"data.jsonl\": { \"sha256\": \"").append(trainSha256).append("\", \"bytes\": ").append(trainBytes).append(" },\n");
        if (semanticReportSha256 != null && !semanticReportSha256.isEmpty()) {
            sb.append("    \"val_data.jsonl\": { \"sha256\": \"").append(valSha256).append("\", \"bytes\": ").append(valBytes).append(" },\n");
            sb.append("    \"semantic_report.jsonl\": { \"sha256\": \"").append(semanticReportSha256).append("\" }\n");
        } else {
            sb.append("    \"val_data.jsonl\": { \"sha256\": \"").append(valSha256).append("\", \"bytes\": ").append(valBytes).append(" }\n");
        }
        sb.append("  },\n");
        if (tokenizerType != null && !tokenizerType.isEmpty()) {
            sb.append("  \"tokenizer\": {\n");
            sb.append("    \"type\": \"").append(tokenizerType).append("\",\n");
            sb.append("    \"version\": \"").append(tokenizerVersion != null ? tokenizerVersion : "unknown").append("\",\n");
            sb.append("    \"vocabSize\": ").append(tokenizerVocabSize).append(",\n");
            sb.append("    \"specialTokens\": [");
            for (int i = 0; i < tokenizerSpecialTokens.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append("\"").append(tokenizerSpecialTokens.get(i).replace("\"", "\\\"")).append("\"");
            }
            sb.append("]\n");
            sb.append("  },\n");
        }
        if (preparationDiagnostics != null && preparationDiagnostics.length() > 0) {
            sb.append("  \"preparation\": ").append(indentJson(preparationDiagnostics.toString(2), "  ")).append(",\n");
            sb.append("  \"preparationVerdict\": \"").append(preparationDiagnostics.optString("verdict", "PREPARATION_NOT_VERIFIED")).append("\",\n");
        }
        if (qualificationReport != null && qualificationReport.length() > 0) {
            sb.append("  \"qualification\": ").append(indentJson(qualificationReport.toString(2), "  ")).append(",\n");
            sb.append("  \"qualificationVerdict\": \"").append(DatasetQualification.verdictOf(qualificationReport).name()).append("\",\n");
        }
        if (adaptationMetadata != null && adaptationMetadata.length() > 0) {
            // Optional, backward-compatible adaptation block. Existing scratch code
            // ignores it; old artifacts simply do not contain it.
            sb.append("  \"adaptation\": ").append(indentJson(adaptationMetadata.toString(2), "  ")).append(",\n");
        }
        sb.append("  \"statistics\": {\n");
        sb.append("    \"totalSamples\": ").append(trainCount() + valCount()).append(",\n");
        sb.append("    \"trainSamples\": ").append(trainCount()).append(",\n");
        sb.append("    \"valSamples\": ").append(valCount()).append(",\n");
        sb.append("    \"acceptedRecords\": ").append(acceptedRecs).append(",\n");
        sb.append("    \"rejectedRecords\": ").append(rejectedRecs).append(",\n");
        sb.append("    \"duplicateRecords\": ").append(duplicateRecs).append(",\n");
        if (stats != null) {
            sb.append("    \"exactDuplicates\": ").append(stats.getExactDuplicates()).append(",\n");
            sb.append("    \"normalizedDuplicates\": ").append(stats.getNormalizedDuplicates()).append(",\n");
            sb.append("    \"nearDuplicates\": ").append(stats.getNearDuplicates()).append(",\n");
            sb.append("    \"malformedJsonCount\": ").append(stats.getMalformedJsonCount()).append(",\n");
            sb.append("    \"emptyMeaninglessCount\": ").append(stats.getEmptyMeaninglessCount()).append(",\n");
            sb.append("    \"corruptedTextCount\": ").append(stats.getCorruptedTextCount()).append(",\n");
            sb.append("    \"invalidQaCount\": ").append(stats.getInvalidQaCount()).append(",\n");
            sb.append("    \"trainValLeakageCount\": ").append(stats.getTrainValLeakageCount()).append(",\n");
        }
        sb.append("    \"totalTrainingBytes\": ").append(stats != null ? stats.getTrainingBytes() + stats.getValidationBytes() : acceptedB).append(",\n");
        sb.append("    \"estimatedTokens\": ").append(estTokens).append("\n");
        sb.append("  },\n");
        sb.append("  \"estimatedTokens\": ").append(estTokens).append(",\n");
        sb.append("  \"schema\": {\n");
        sb.append("    \"sampleTypes\": [\"TEXT\", \"INSTRUCTION\", \"CODE\", \"CHAT\", \"CONVERSATION\"],\n");
        sb.append("    \"columns\": [\"id\", \"type\", \"prompt\", \"response\", \"qualityScore\"]\n");
        sb.append("  },\n");
        if (stats != null) {
            sb.append("  \"requestedUsableBytes\": ").append(stats.getRequestedUsableBytes()).append(",\n");
            sb.append("  \"actualUsableBytes\": ").append(stats.getAcceptedBytes()).append(",\n");
            sb.append("  \"downloadedBytes\": ").append(stats.getDownloadedBytes()).append(",\n");
            sb.append("  \"extractedBytes\": ").append(stats.getExtractedBytes()).append(",\n");
            sb.append("  \"rawContentBytes\": ").append(stats.getRawContentBytes()).append(",\n");
            sb.append("  \"acceptedBytes\": ").append(stats.getAcceptedBytes()).append(",\n");
            sb.append("  \"rejectedBytes\": ").append(stats.getRejectedBytes()).append(",\n");
            sb.append("  \"duplicateBytes\": ").append(stats.getDuplicateBytes()).append(",\n");
            sb.append("  \"trainingBytes\": ").append(stats.getTrainingBytes()).append(",\n");
            sb.append("  \"validationBytes\": ").append(stats.getValidationBytes()).append(",\n");
            sb.append("  \"acceptedRecords\": ").append(stats.getAcceptedRecords()).append(",\n");
            sb.append("  \"rejectedRecords\": ").append(stats.getRejectedRecords()).append(",\n");
            sb.append("  \"duplicateRecords\": ").append(stats.getDuplicateRecords()).append(",\n");
        }
        sb.append("  \"trainSamples\": ").append(trainCount()).append(",\n");
        sb.append("  \"valSamples\": ").append(valCount()).append(",\n");
        sb.append("  \"trainTokens\": ").append(totalTrainTokens).append(",\n");
        sb.append("  \"valTokens\": ").append(totalValTokens).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String indentJson(String json, String prefix) {
        if (json == null || json.isEmpty()) return "{}";
        return json.replace("\n", "\n" + prefix);
    }

    public String buildReportText() {
        StringBuilder sb = new StringBuilder();
        sb.append("EVO DATA PREPARATION RESULT REPORT\n");
        sb.append("------------------------------------------\n");
        sb.append("Artifact: ").append(name).append("\n");
        sb.append("Source: ").append(sourceConfig != null ? sourceConfig.getSourceType() + " (" + sourceConfig.getRepository() + ")" : "N/A").append("\n");
        if (stats != null && stats.getRequestedUsableBytes() > 0) {
            sb.append("Requested Usable Data: ").append(stats.getRequestedUsableBytes() / (1024 * 1024)).append(" MB (").append(stats.getRequestedUsableBytes()).append(" bytes)\n");
        }
        if (stats != null) {
            sb.append("Downloaded Bytes: ").append(stats.getDownloadedBytes()).append("\n");
            sb.append("Actual Usable Bytes: ").append(stats.getAcceptedBytes()).append(" (").append(String.format("%.2f", stats.getAcceptedBytes() / (1024.0 * 1024.0))).append(" MB)\n");
            sb.append("Training Bytes: ").append(stats.getTrainingBytes()).append(" (").append(String.format("%.2f", stats.getTrainingBytes() / (1024.0 * 1024.0))).append(" MB)\n");
            sb.append("Validation Bytes: ").append(stats.getValidationBytes()).append(" (").append(String.format("%.2f", stats.getValidationBytes() / (1024.0 * 1024.0))).append(" MB)\n");
            sb.append("Estimated Tokens: ").append(String.format("%.1fM", (totalTrainTokens + totalValTokens) / 1000000.0)).append(" (").append(totalTrainTokens + totalValTokens).append(" tokens)\n");
            sb.append("Input/Read Records: ").append(stats.getTotalSamplesRead() > 0 ? stats.getTotalSamplesRead() : (stats.getAcceptedRecords() + stats.getRejectedRecords() + stats.getDuplicateRecords())).append("\n");
            sb.append("Accepted Records: ").append(stats.getAcceptedRecords()).append("\n");
            sb.append("Rejected Records: ").append(stats.getRejectedRecords()).append(" (").append(stats.getRejectedBytes()).append(" bytes)\n");
            if (stats.getMalformedJsonCount() > 0 || stats.getEmptyMeaninglessCount() > 0 || stats.getCorruptedTextCount() > 0 || stats.getInvalidQaCount() > 0) {
                sb.append("  - Malformed JSON: ").append(stats.getMalformedJsonCount()).append("\n");
                sb.append("  - Empty/Meaningless: ").append(stats.getEmptyMeaninglessCount()).append("\n");
                sb.append("  - Corrupted Text: ").append(stats.getCorruptedTextCount()).append("\n");
                sb.append("  - Invalid Q&A Pairs: ").append(stats.getInvalidQaCount()).append("\n");
            }
            sb.append("Duplicate Records: ").append(stats.getDuplicateRecords()).append(" (").append(stats.getDuplicateBytes()).append(" bytes)\n");
            if (stats.getExactDuplicates() > 0 || stats.getNormalizedDuplicates() > 0 || stats.getNearDuplicates() > 0) {
                sb.append("  - Exact Duplicates: ").append(stats.getExactDuplicates()).append("\n");
                sb.append("  - Normalized Duplicates: ").append(stats.getNormalizedDuplicates()).append("\n");
                sb.append("  - Near-Duplicates: ").append(stats.getNearDuplicates()).append("\n");
            }
            sb.append("Train/Val Leakage Filtered: ").append(stats.getTrainValLeakageCount()).append("\n");
            if (stats.getRequestedUsableBytes() > 0) {
                double coverage = (stats.getAcceptedBytes() * 100.0) / Math.max(1, stats.getRequestedUsableBytes());
                sb.append("Source Coverage: ").append(String.format("%.1f%%", Math.min(100.0, coverage))).append("\n");
                if (coverage < 100.0) {
                    sb.append("Note: Source dataset exhausted before target size was reached.\n");
                }
            }
        } else {
            sb.append("Total Processed Samples: ").append(trainCount() + valCount()).append("\n");
            sb.append("Accepted Samples: ").append(trainCount() + valCount()).append("\n");
        }
        sb.append("Train Samples: ").append(trainCount()).append(" (").append(totalTrainTokens).append(" estimated tokens)\n");
        sb.append("Validation Samples: ").append(valCount()).append(" (").append(totalValTokens).append(" estimated tokens)\n");
        sb.append("Status: ").append(status.name()).append("\n");
        if (qualificationReport != null) {
            sb.append("Dataset Qualification Verdict: ").append(DatasetQualification.verdictOf(qualificationReport).name()).append("\n");
            JSONArray qr = qualificationReport.optJSONArray("qualificationReasons");
            if (qr != null && qr.length() > 0) {
                sb.append("Dataset Qualification Reasons: ").append(qr).append("\n");
            }
        } else {
            sb.append("Dataset Qualification Verdict: NOT_EVALUATED\n");
        }
        if (preparationDiagnostics != null) {
            sb.append("Preparation Verdict: ").append(preparationDiagnostics.optString("verdict", "PREPARATION_NOT_VERIFIED")).append("\n");
            sb.append("Preparation Diagnostics:\n");
            sb.append("  - Format Distribution: ").append(preparationDiagnostics.optJSONObject("formatDistribution")).append("\n");
            sb.append("  - Language/Script Distribution: ").append(preparationDiagnostics.optJSONObject("languageScriptDistribution")).append("\n");
            sb.append("  - Template Families (>=2 docs, REVIEW only): ").append(preparationDiagnostics.optInt("templateFamiliesCount", 0))
                    .append(" families covering ").append(preparationDiagnostics.optInt("templateFamilyDocuments", 0)).append(" docs\n");
            sb.append("  - Extraction Warnings: ").append(preparationDiagnostics.optInt("extractionWarningsTotal", 0)).append("\n");
            JSONArray qr = preparationDiagnostics.optJSONObject("qualityRejectionReasons") != null
                    ? new JSONArray() : new JSONArray();
            sb.append("  - Quality Rejections: ").append(preparationDiagnostics.optJSONObject("qualityRejectionReasons")).append("\n");
            JSONArray warns = preparationDiagnostics.optJSONArray("warnings");
            if (warns != null && warns.length() > 0) {
                sb.append("  - Warnings:\n");
                for (int i = 0; i < warns.length(); i++) sb.append("      * ").append(warns.optString(i)).append("\n");
            }
        }
        sb.append("QUALITY LIMITATIONS & VERIFICATION SUMMARY:\n");
        sb.append("  - Exact & Normalized Deduplication: APPLIED\n");
        sb.append("  - Near-Duplicate (SimHash/LSH) Deduplication: APPLIED\n");
        sb.append("  - Train/Val Leakage Prevention: APPLIED\n");
        if (stats != null && (stats.getCorruptedTextCount() > 0 || stats.getInvalidQaCount() > 0
                || stats.getEmptyMeaninglessCount() > 0)) {
            sb.append("  - Noise, Corrupted Text & Invalid Q&A Filtering: APPLIED\n");
        } else {
            sb.append("  - Noise, Corrupted Text & Invalid Q&A Filtering: NOT APPLIED IN THIS PIPELINE\n");
        }
        if (preparationDiagnostics != null) {
            sb.append("  - Integrity/Quality Screening (empty/binary/replacement/null): APPLIED\n");
            sb.append("  - Template Family Detection (REVIEW only, no deletion): APPLIED\n");
            sb.append("  - Canonical Metadata (provenance/format/structure/warnings): APPLIED\n");
        }
        sb.append("  - Integrity: per-entry SHA-256 checksums recorded in metadata.json (format ").append(FORMAT_VERSION).append(")\n");
        if (tokenizerType != null && !tokenizerType.isEmpty()) {
            sb.append("  - Tokenizer: ").append(tokenizerType).append(" ").append(tokenizerVersion != null ? tokenizerVersion : "")
                    .append(" (vocab ").append(tokenizerVocabSize).append(")\n");
        }
        sb.append("  - Remaining Limitations: High-level semantic overlap or specialized domain nuances may persist.\n");
        sb.append("------------------------------------------\n");
        return sb.toString();
    }

    public File getArtifactFile() { return artifactFile; }
    public String getName() { return name; }
    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }
    public List<NormalizedSample> getTrainSamples() { materializeLazySamples(); return trainSamples; }

    /** Returns the dataset statistics (record/duplicate/leakage counts, byte totals). */
    public DatasetSourceStats getStats() { return stats; }

    /** SHA-256 of the archived training data entry ({@code data.jsonl}), if known. */
    public String getDataSha256() { return dataSha256; }
    public String getSemanticReportSha256() { return semanticReportSha256; }
    public void setSemanticReportFile(File semanticReportFile) { this.semanticReportFile = semanticReportFile; }
    public void setCancellationSupplier(java.util.function.BooleanSupplier supplier) { this.cancellationSupplier = supplier; }
    public File getSemanticReportFile() { return semanticReportFile; }

    /** SHA-256 of the archived validation data entry ({@code val_data.jsonl}), if known. */
    public String getValSha256() { return valSha256; }

    /** True when samples have been materialized into heap lists (false after streaming save). */
    public boolean hasMaterializedSamples() {
        return !trainSamples.isEmpty() || !valSamples.isEmpty();
    }

    /** True when the artifact was written from spools and samples are still only on disk. */
    public boolean isLazySamplesPending() {
        return lazySamplesFromStorage && !samplesReleased;
    }

    /** Reported train sample count without materializing samples. */
    public long getReportedTrainSampleCount() { return trainCount(); }

    /** Reported validation sample count without materializing samples. */
    public long getReportedValSampleCount() { return valCount(); }

    /**
     * Resolves the conversation-tree identity of a sample for tree-level train/val
     * splitting. OASST {@code conversationId} values are either a bare tree id or
     * {@code "treeId:messageId"}; the tree id is the prefix before the first colon.
     * Returns {@code null} when no conversation id is present (caller treats the sample
     * as its own atomic unit).
     */
    private static String treeIdentity(NormalizedSample sample) {
        String convId = sample != null ? sample.getConversationId() : null;
        if (convId == null || convId.isEmpty()) {
            return null;
        }
        int colon = convId.indexOf(':');
        return colon >= 0 ? convId.substring(0, colon) : convId;
    }

    /**
     * Rewrites only the metadata.json entry of an existing archive to record the
     * tokenizer identity (type/version/vocab/special tokens). Data entries remain
     * byte-identical, so payload checksums and reproducibility are preserved.
     */
    public void rewriteMetadataWithTokenizerIdentity(String type, String version, int vocabSize, List<String> specialTokens) throws Exception {
        rewriteMetadataWithTokenizerIdentityAndQualification(type, version, vocabSize, specialTokens, qualificationReport);
    }

    /**
     * Atomically rewrites metadata with the tokenizer identity and an updated qualification
     * report while preserving data/validation entries byte-for-byte (and therefore the
     * dataset fingerprint). A failed rewrite leaves the previous archive untouched.
     */
    public void rewriteMetadataWithTokenizerIdentityAndQualification(String type, String version, int vocabSize,
                                                                      List<String> specialTokens,
                                                                      JSONObject updatedQualification) throws Exception {
        if (artifactFile == null || !artifactFile.exists()) {
            throw new IllegalStateException("Artifact file does not exist: " + artifactFile);
        }
        setTokenizerIdentity(type, version, vocabSize, specialTokens);
        if (updatedQualification != null) {
            this.qualificationReport = new JSONObject(updatedQualification.toString());
        }

        // Bounded-memory rewrite (A4): stream each entry from the source archive to a
        // temporary archive with a fixed 8 KiB copy buffer, computing SHA-256 and byte
        // counts incrementally. data.jsonl / val_data.jsonl are copied byte-for-byte, so
        // their checksums (and therefore the dataset fingerprint) are preserved without
        // ever materializing the complete archive in heap. Only the small metadata.json
        // and report.txt documents are held in memory.
        File tempFile = uniqueTempFile(artifactFile);
        long fixedTimestamp = 1704067200000L;

        String trainSha256 = null;
        String valSha256 = null;
        String reportSha256 = null;
        long trainBytes = 0;
        long valBytes = 0;
        byte[] reportBytes = null;

        try {
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(artifactFile), StandardCharsets.UTF_8);
             ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tempFile), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name == null || name.contains("..") || name.startsWith("/") || name.contains("\\..") || name.contains("../")) {
                    zis.closeEntry();
                    continue;
                }
                String normalized = new File(name).getName();
                if ("metadata.json".equals(normalized)) {
                    // Metadata is regenerated (tokenizer identity changed); skip source copy.
                    zis.closeEntry();
                    continue;
                }
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                if ("data.jsonl".equals(normalized)) {
                    ZipEntry out = new ZipEntry(normalized);
                    out.setTime(fixedTimestamp);
                    zos.putNextEntry(out);
                    trainBytes = streamCopyEntry(zis, zos, md);
                    zos.closeEntry();
                    trainSha256 = digestHex(md);
                    this.dataSha256 = trainSha256;
                } else if ("val_data.jsonl".equals(normalized)) {
                    ZipEntry out = new ZipEntry(normalized);
                    out.setTime(fixedTimestamp);
                    zos.putNextEntry(out);
                    valBytes = streamCopyEntry(zis, zos, md);
                    zos.closeEntry();
                    valSha256 = digestHex(md);
                    this.valSha256 = valSha256;
                } else if ("report.txt".equals(normalized)) {
                    // report.txt is a small text document; capture it to preserve provenance,
                    // and stream-copy it unchanged.
                    java.io.ByteArrayOutputStream reportBos = new java.io.ByteArrayOutputStream(4096);
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        reportBos.write(buf, 0, n);
                        md.update(buf, 0, n);
                    }
                    reportBytes = reportBos.toByteArray();
                    reportSha256 = digestHex(md);
                    ZipEntry out = new ZipEntry(normalized);
                    out.setTime(fixedTimestamp);
                    zos.putNextEntry(out);
                    zos.write(reportBytes);
                    zos.closeEntry();
                } else {
                    // Preserve any other archive entry (provenance) byte-for-byte.
                    ZipEntry out = new ZipEntry(normalized);
                    out.setTime(fixedTimestamp);
                    zos.putNextEntry(out);
                    streamCopyEntry(zis, zos, md);
                    zos.closeEntry();
                }
                zis.closeEntry();
            }

            if (trainSha256 == null) {
                throw new IllegalStateException("Artifact has no data.jsonl entry");
            }
            if (reportSha256 == null) {
                reportBytes = buildReportText().getBytes(StandardCharsets.UTF_8);
                reportSha256 = sha256Hex(reportBytes);
            }

            byte[] metaBytes = buildMetadataJson(
                    trainSha256,
                    valSha256 != null ? valSha256 : sha256Hex(new byte[0]),
                    reportSha256,
                    trainBytes,
                    valBytes
            ).getBytes(StandardCharsets.UTF_8);
            writeEntry(zos, "metadata.json", metaBytes, fixedTimestamp);
        }
        } catch (Exception ex) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw ex;
        }

        // Validate the rewritten archive before atomically replacing the original. A failed
        // rewrite must never destroy the last valid archive (the original is untouched until
        // the temporary archive passes integrity validation).
        try {
            validateArtifact(tempFile);
        } catch (Exception ex) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw ex;
        }
        try {
            try {
                java.nio.file.Files.move(tempFile.toPath(), artifactFile.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                java.nio.file.Files.move(tempFile.toPath(), artifactFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception moveError) {
            try { java.nio.file.Files.deleteIfExists(tempFile.toPath()); } catch (Exception ignored) {}
            throw moveError;
        }
    }

    /**
     * Streams one archive entry from {@code zis} to {@code zos} through a fixed buffer,
     * feeding every byte into {@code md} (may be null) and returning the byte count. Bounded
     * memory: only the fixed buffer is retained, never the complete entry.
     */
    private static long streamCopyEntry(ZipInputStream zis, ZipOutputStream zos, java.security.MessageDigest md) throws java.io.IOException {
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = zis.read(buf)) > 0) {
            zos.write(buf, 0, n);
            if (md != null) {
                md.update(buf, 0, n);
            }
            total += n;
        }
        return total;
    }

    private static void writeEntry(ZipOutputStream zos, String name, byte[] bytes, long timestamp) throws java.io.IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(timestamp);
        zos.putNextEntry(entry);
        zos.write(bytes);
        zos.closeEntry();
    }
    public List<NormalizedSample> getValSamples() { materializeLazySamples(); return valSamples; }
    public List<NormalizedSample> getSamples() {
        materializeLazySamples();
        List<NormalizedSample> all = new ArrayList<>(trainSamples);
        all.addAll(valSamples);
        return all;
    }
    public long getTotalTrainTokens() { return totalTrainTokens; }
    public long getTotalValTokens() { return totalValTokens; }

    /**
     * Returns the canonical content-derived dataset fingerprint: the SHA-256 over the
     * concatenation of the recorded {@code data.jsonl} and {@code val_data.jsonl} entry
     * checksums, so the fingerprint covers the complete canonical dataset (training and
     * validation partitions) consistently. It is deterministic (independent of archive
     * filename/timestamps), is preserved byte-for-byte across save, reload and tokenizer
     * metadata rewrite, and is derived without materializing the complete corpus in heap.
     *
     * @return {@code "sha256:<hex>"} when the training-entry checksum is available,
     *         otherwise {@code null}
     */
    /**
     * Reads only the metadata.json entry and recomputes the canonical dataset fingerprint
     * (SHA-256 over data/val entry checksums). Used for fast admission/publish race checks
     * without re-reading the complete dataset payload.
     */
    public static String readDatasetFingerprintMetadataOnly(File file) {
        if (file == null || !file.isFile()) return null;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(file), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName();
                if (name != null && !name.contains("..") && "metadata.json".equals(new File(name).getName())) {
                    byte[] bytes = zis.readAllBytes();
                    JSONObject meta = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    JSONObject files = meta.optJSONObject("files");
                    if (files == null) return null;
                    JSONObject data = files.optJSONObject("data.jsonl");
                    if (data == null) return null;
                    String dSha = data.optString("sha256", "");
                    if (dSha.isEmpty()) return null;
                    JSONObject val = files.optJSONObject("val_data.jsonl");
                    String vSha = val != null ? val.optString("sha256", "") : "";
                    return "sha256:" + sha256Hex((dSha + "|" + vSha).getBytes(StandardCharsets.UTF_8));
                }
                zis.closeEntry();
            }
        } catch (Exception ignored) {}
        return null;
    }

    public String getDatasetFingerprint() {
        if (dataSha256 == null || dataSha256.isEmpty()) {
            return null;
        }
        // Combine both partition checksums so a change to either partition changes the
        // fingerprint (train/validation entries are included consistently).
        String combined = dataSha256 + "|" + (valSha256 != null ? valSha256 : "");
        return "sha256:" + sha256Hex(combined.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Releases the in-memory normalized-sample lists (train and validation) after the
     * archive has been written and validated. The archive remains the canonical source of
     * truth and can be re-read via {@link #load(File)} or streamed. This lets the
     * production AUTO path drop the dataset-size-proportional heap list (A2) once the
     * bounded tokenizer sample and screening subset have been extracted.
     */
    public void releaseInMemorySamples() {
        samplesReleased = true;
        lazySamplesFromStorage = false;
        trainSamples.clear();
        valSamples.clear();
    }
}
