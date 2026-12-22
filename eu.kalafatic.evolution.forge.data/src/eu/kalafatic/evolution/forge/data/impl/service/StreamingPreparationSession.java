package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.processor.DataFilter;
import eu.kalafatic.evolution.forge.data.api.processor.DataNormalizer;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import org.json.JSONArray;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shared bounded-memory streaming preparation session used by both the universal
 * {@link StreamingPreparationPipeline} and the Hugging Face / local acquisition path.
 *
 * <p>One canonical implementation owns quality screening, disk-backed exact/normalized/near
 * deduplication, language/script metadata, duplicate-group-safe partitioning, leakage
 * verification, performance accounting and streaming artifact finalization. No second
 * deduplication, partitioning or artifact-writing implementation exists.</p>
 */
final class StreamingPreparationSession implements Closeable {

    static final class Options {
        long targetBytes = 0;
        double valSplit = 0.02;
        double minQualityScore = 0.0;
        int hammingThreshold = Integer.getInteger("evolution.dataset.dedup.hammingThreshold", 6);
        /** When true, a sample that would cross the target is not accepted (dataset preparation semantics). */
        boolean stopBeforeTargetOvershoot = true;
        /** Optional legacy acquisition normalization/filter stages (reused, not duplicated). */
        DataNormalizer normalizer;
        DataFilter filter;
        /** Optional local semantic similarity stage configuration/provider. */
        eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig semanticConfig;
        eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider semanticProvider;
    }

    enum IngestResult {
        ACCEPTED,
        ACCEPTED_TARGET_REACHED,
        TARGET_STOPPED,
        CLEANER_REJECTED,
        FILTER_REJECTED,
        QUALITY_REJECTED,
        DUPLICATE_EXACT,
        DUPLICATE_NORMALIZED,
        DUPLICATE_NEAR,
        CANCELLED
    }

    private final Path work;
    private final File trainSpool;
    private final File valSpool;
    private final DatasetPreparationContext context;
    private final Options options;

    private final BufferedWriter trainOut;
    private final BufferedWriter valOut;
    private final eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig semanticConfig;
    private final eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider semanticProvider;
    private JSONObject semanticReport;
    private String semReportFingerprint;
    private File semanticPairReportFile;
    private File semanticGroupFile;
    private boolean spoolWritersClosed;
    private final DiskHashSet exactSet;
    private final DiskHashSet normSet;
    private final DiskSimHashIndex nearIndex;
    private final DiskHashSet trainGroups;
    private final DiskHashSet valGroups;

    private final DiskTemplateFamilyCounter templateCounter;
    private final Map<String, Long> qualityRejectReasons = new LinkedHashMap<>();
    private final Map<String, Integer> formats = new LinkedHashMap<>();
    private final Map<String, Integer> scripts = new LinkedHashMap<>();
    private final Map<String, Integer> languages = new LinkedHashMap<>();
    private final Map<String, Integer> transformations = new LinkedHashMap<>();
    private final Map<String, Integer> contentClasses = new LinkedHashMap<>();

    private long recordsRead;
    private long rejected; // cleaner + filter + quality
    private long cleanerRejections;
    private long filterRejections;
    private long qualityRejections;
    private long exactDup, normDup, nearDup;
    private long duplicateBytes, rejectedBytes;
    private long rawBytes;
    private long acceptedCount, acceptedBytes, totalTokens;
    private long trainCount, valCount, trainTokens, valTokens;
    private long trainContentBytes, valContentBytes;
    private long conversations, messages;
    private long minChars = Long.MAX_VALUE, maxChars, totalChars;
    private long extractionWarnings;
    private long languageUnknownCount, mixedLanguageCount;

    private long stagedRecords, stagedSpoolBytes, discardedStagedRecords;
    private long adapterSkippedRecords, adapterEmptySourceLines;
    private long explicitGroupSamples, conversationGroupSamples, contentGroupSamples;
    private long checkedGroupKeys, crossPartitionGroupOverlap;
    private long repairedRecords;
    private long officialSplitSamples, officialTrainSamples, officialValidationSamples;
    private long crossPartitionLeakageExcluded;
    private JSONObject templateSummaryCache;
    private boolean targetReached;

    private long stagingNs, parsingNs, normalizationNs, qualityNs, dedupNs, partitioningNs, spoolWriteNs;
    private long workStartNs;
    private boolean writersClosed;

    // Amplification summary (canonical pipeline handles marked amplification copies).
    private boolean amplificationEngaged;
    private long amplifiedBytes, amplifiedRecords, amplificationFirstPassBytes, amplificationCapBytes;
    private double amplificationCoveragePercent, amplificationGatePercent;
    private long augmentedTrainCount, augmentedValCount;

    StreamingPreparationSession(Path work, DatasetPreparationContext context, Options opts) throws Exception {
        this.work = work;
        this.context = context;
        this.options = opts != null ? opts : new Options();
        this.trainSpool = work.resolve("train.spool.jsonl").toFile();
        this.valSpool = work.resolve("val.spool.jsonl").toFile();
        this.trainOut = new BufferedWriter(new OutputStreamWriter(
                new BufferedOutputStream(new FileOutputStream(trainSpool)), StandardCharsets.UTF_8));
        this.valOut = new BufferedWriter(new OutputStreamWriter(
                new BufferedOutputStream(new FileOutputStream(valSpool)), StandardCharsets.UTF_8));
        this.exactSet = new DiskHashSet(work, "exact.idx");
        this.normSet = new DiskHashSet(work, "norm.idx");
        this.nearIndex = new DiskSimHashIndex(work, "simhash.idx", this.options.hammingThreshold);
        this.trainGroups = new DiskHashSet(work, "train-groups.idx");
        this.valGroups = new DiskHashSet(work, "val-groups.idx");
        this.templateCounter = new DiskTemplateFamilyCounter(work, "templates");
        this.semanticConfig = this.options.semanticConfig != null
                ? this.options.semanticConfig : context.getSemanticSimilarityConfig();
        this.semanticProvider = this.options.semanticProvider != null
                ? this.options.semanticProvider
                : (context.getSemanticEmbeddingProvider() != null
                    ? context.getSemanticEmbeddingProvider()
                    : new eu.kalafatic.evolution.forge.data.api.service.EnrHttpEmbeddingProvider(this.semanticConfig));
        this.workStartNs = System.nanoTime();
    }

    private static long now() { return System.nanoTime(); }

    private static long countWords(String text) {
        if (text == null) return 0;
        long count = 0;
        boolean in = false;
        for (int i = 0; i < text.length(); i++) {
            boolean ws = Character.isWhitespace(text.charAt(i));
            if (!ws && !in) { count++; in = true; }
            else if (ws) { in = false; }
        }
        return count;
    }

    private static final String NORM_OPERATORS = "+-*/=<>^%$#&|~";

    /**
     * Normalized dedup key. Prose normalization collapses case/whitespace/punctuation while
     * preserving operator/math symbols that occur between alphanumeric characters so that
     * distinct formulas or code snippets (x+y vs x-y) are not merged. Structured/code
     * content preserves punctuation entirely and only normalizes case and whitespace.
     */
    private static String normKey(NormalizedSample sample, String text) {
        Object clsObj = sample.getMetadata().get(ContentClassifier.METADATA_KEY);
        String cls = clsObj != null ? String.valueOf(clsObj) : "";
        boolean structured = sample.getType() == TrainingSampleType.CODE
                || ContentClassifier.SOURCE_CODE.equals(cls)
                || ContentClassifier.CONFIGURATION.equals(cls)
                || ContentClassifier.STRUCTURED_TABLE.equals(cls);
        String nfc = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC);
        StringBuilder sb = new StringBuilder(nfc.length());
        boolean lastSpace = true;
        for (int i = 0; i < nfc.length(); i++) {
            char c = nfc.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
                lastSpace = false;
            } else if (structured) {
                if (Character.isWhitespace(c)) {
                    if (!lastSpace) { sb.append(' '); lastSpace = true; }
                } else {
                    sb.append(Character.toLowerCase(c));
                    lastSpace = false;
                }
            } else {
                boolean operatorBetweenAlnum = NORM_OPERATORS.indexOf(c) >= 0
                        && i > 0 && i + 1 < nfc.length()
                        && Character.isLetterOrDigit(nfc.charAt(i - 1))
                        && Character.isLetterOrDigit(nfc.charAt(i + 1));
                if (operatorBetweenAlnum) {
                    sb.append(c);
                    lastSpace = false;
                } else if (!lastSpace) {
                    sb.append(' ');
                    lastSpace = true;
                }
            }
        }
        String key = sb.toString().trim();
        return StreamingPreparationPipeline.sha256Hex(key);
    }

    private static String formatStringList(Object o) { return o == null ? null : String.valueOf(o); }

    void addParseTime(long ns) { if (ns > 0) parsingNs += ns; }
    void addStaging(long records, long spoolBytes, long ns) {
        stagedRecords += records;
        stagedSpoolBytes += Math.max(0, spoolBytes);
        if (ns > 0) stagingNs += ns;
    }
    void noteDiscardedStaged(long records) { discardedStagedRecords += records; }

    IngestResult ingest(NormalizedSample input, String defaultFormat, String sourcePath, String transformation) throws Exception {
        if (context.isCancelled()) return IngestResult.CANCELLED;
        if (input == null) return IngestResult.QUALITY_REJECTED;

        long tStart = now();
        recordsRead++;
        CanonicalSampleMetadata.ensureSchema(input);
        if (defaultFormat != null && !input.getMetadata().containsKey(CanonicalSampleMetadata.SOURCE_FORMAT)) {
            CanonicalSampleMetadata.applyProvenance(input, defaultFormat, null, sourcePath, null);
        }
        if (transformation != null) CanonicalSampleMetadata.addTransformation(input, transformation);

        String rawText = input.toFullText();
        if (rawText == null) rawText = "";
        byte[] rawBytesArr = rawText.getBytes(StandardCharsets.UTF_8);
        long rawLen = rawBytesArr.length;
        rawBytes += rawLen;

        NormalizedSample sample = input;
        if (options.normalizer != null) {
            long tNorm = now();
            try {
                sample = options.normalizer.normalize(input);
            } finally {
                normalizationNs += now() - tNorm;
            }
            if (sample == null) {
                cleanerRejections++;
                rejected++;
                rejectedBytes += rawLen;
                return IngestResult.CLEANER_REJECTED;
            }
            CanonicalSampleMetadata.ensureSchema(sample);
        }

        // Conservative, meaning-preserving cleaning is always applied by the canonical
        // preparation pipeline: normalize line endings, strip non-printable controls and
        // low-density replacement chars, and reject genuine corruption extremes. This
        // repairs individual defective records instead of escalating them into dataset-wide
        // review blocks.
        long tClean = now();
        try {
            PreparationDiagnostics.CleanResult clean = PreparationDiagnostics.cleanSample(sample);
            if (clean.rejectReason != null) {
                qualityRejections++;
                rejected++;
                rejectedBytes += rawLen;
                qualityRejectReasons.merge(clean.rejectReason, 1L, Long::sum);
                return IngestResult.QUALITY_REJECTED;
            }
            if (clean.changed) repairedRecords++;
        } finally {
            normalizationNs += now() - tClean;
        }

        long tQuality = now();
        try {
            if (options.filter != null && !options.filter.accept(sample)) {
                filterRejections++;
                rejected++;
                rejectedBytes += rawLen;
                return IngestResult.FILTER_REJECTED;
            }
            String full = sample.toFullText();
            if (full == null) full = "";
            String lowQuality = PreparationDiagnostics.lowQualityReason(full);
            if (lowQuality != null) {
                qualityRejections++;
                rejected++;
                rejectedBytes += rawLen;
                qualityRejectReasons.merge(lowQuality, 1L, Long::sum);
                return IngestResult.QUALITY_REJECTED;
            }
            if (options.minQualityScore > 0.0 && sample.getQualityScore() < options.minQualityScore) {
                qualityRejections++;
                rejected++;
                rejectedBytes += rawLen;
                qualityRejectReasons.merge("below-min-quality-score", 1L, Long::sum);
                return IngestResult.QUALITY_REJECTED;
            }
        } finally {
            qualityNs += now() - tQuality;
        }

        // Classify before deduplication so structure-aware normalized keys can distinguish
        // code/configuration punctuation from prose punctuation variants.
        ContentClassifier.annotate(sample);

        String full = sample.toFullText();
        if (full == null) full = "";
        byte[] sampleBytes = full.getBytes(StandardCharsets.UTF_8);
        long sampleLen = sampleBytes.length;

        long tDedup = now();
        String hash;
        boolean nearDuplicate = false;
        long simhash = 0L;
        try {
            hash = sample.getHash();
            if (hash == null || hash.isEmpty()) hash = StreamingPreparationPipeline.sha256Hex(full);
            if (!exactSet.add(hash)) {
                exactDup++;
                duplicateBytes += rawLen;
                return IngestResult.DUPLICATE_EXACT;
            }
            String nkey = normKey(sample, full);
            if (!normSet.add(nkey)) {
                normDup++;
                duplicateBytes += rawLen;
                return IngestResult.DUPLICATE_NORMALIZED;
            }
            boolean longEnough = countWords(full) >= 25;
            if (longEnough) {
                simhash = PreparationDiagnostics.simhash(full);
                if (nearIndex.mightContainNear(simhash)) nearDuplicate = true;
            }
            if (nearDuplicate) {
                nearDup++;
                duplicateBytes += rawLen;
                return IngestResult.DUPLICATE_NEAR;
            }
            if (longEnough) nearIndex.add(simhash);
        } finally {
            dedupNs += now() - tDedup;
        }

        if (options.targetBytes > 0 && options.stopBeforeTargetOvershoot
                && acceptedBytes + sampleLen > options.targetBytes && acceptedCount > 0) {
            targetReached = true;
            return IngestResult.TARGET_STOPPED;
        }

        long tPartition = now();
        String groupKey;
        boolean isVal;
        try {
            String tkey = PreparationDiagnostics.templateKey(full);
            if (!tkey.isBlank()) {
                templateCounter.observe(tkey);
            }

            Object groupObj = sample.getMetadata().get("partitionGroupKey");
            if (groupObj == null) groupObj = sample.getMetadata().get("documentGroup");
            if (groupObj == null) groupObj = sample.getMetadata().get("documentFamily");
            if (groupObj == null) groupObj = sample.getMetadata().get("derivedFrom");
            if (groupObj == null) groupObj = sample.getMetadata().get("sourceDocumentId");
            if (groupObj != null && !String.valueOf(groupObj).isBlank()) {
                groupKey = "group:" + groupObj;
                explicitGroupSamples++;
            } else if (sample.getConversationId() != null && !sample.getConversationId().isBlank()) {
                String cid = sample.getConversationId();
                int colon = cid.indexOf(':');
                groupKey = "conversation:" + (colon >= 0 ? cid.substring(0, colon) : cid);
                conversationGroupSamples++;
            } else {
                groupKey = "doc:" + hash;
                contentGroupSamples++;
            }
            String officialSplit = PreparationDiagnostics.sourceSplitOf(sample);
            boolean official = officialSplit != null;
            if (official) {
                isVal = "validation".equals(officialSplit);
            } else {
                isVal = StreamingPreparationPipeline.partitionIsValidation(groupKey, options.valSplit);
            }
            boolean groupConflict = isVal ? trainGroups.contains(groupKey) : valGroups.contains(groupKey);
            if (groupConflict) {
                // Preserve strict isolation: exclude the conflicting record instead of
                // moving it into the opposite partition. Official validation is never moved
                // into training.
                crossPartitionLeakageExcluded++;
                rejected++;
                rejectedBytes += rawLen;
                qualityRejectReasons.merge("cross-partition leakage excluded", 1L, Long::sum);
                return IngestResult.QUALITY_REJECTED;
            }
            if (official) {
                sample.getMetadata().put(CanonicalSampleMetadata.SOURCE_SPLIT, officialSplit);
                officialSplitSamples++;
                if (isVal) officialValidationSamples++; else officialTrainSamples++;
            }
            if (isVal) {
                if (valGroups.add(groupKey)) checkedGroupKeys++;
            } else {
                if (trainGroups.add(groupKey)) checkedGroupKeys++;
            }
            sample.getMetadata().put("partitionGroupKey", groupKey);
            sample.getMetadata().put("partition", isVal ? "validation" : "training");
            LanguageDetector.Result lang = LanguageDetector.detect(full);
            sample.getMetadata().put("detectedScript", lang.script);
            sample.getMetadata().put("detectedLanguage", lang.language);
            sample.getMetadata().put("languageConfidence", lang.confidence);
            sample.getMetadata().put("mixedLanguage", lang.mixed);
            if (!lang.alternatives.isEmpty()) sample.getMetadata().put("languageAlternatives", lang.alternatives);
            languages.merge(lang.language, 1, Integer::sum);
            if (LanguageDetector.UNKNOWN.equals(lang.language)) languageUnknownCount++;
            if (lang.mixed) mixedLanguageCount++;
        } finally {
            partitioningNs += now() - tPartition;
        }

        // Metadata-driven content classification (recorded, never destructive).
        contentClasses.merge(String.valueOf(sample.getMetadata().get(ContentClassifier.METADATA_KEY)), 1, Integer::sum);

        long tWrite = now();
        try {
            BufferedWriter out = isVal ? valOut : trainOut;
            out.write(sample.toJsonLine());
            out.write('\n');
        } finally {
            spoolWriteNs += now() - tWrite;
        }

        long len = full.length();
        long toks = sample.getTokenCount() > 0 ? sample.getTokenCount() : sampleLen / 4L;
        acceptedCount++;
        acceptedBytes += sampleLen;
        totalTokens += toks;
        if (isVal) {
            valCount++;
            valTokens += toks;
            valContentBytes += sampleLen;
        } else {
            trainCount++;
            trainTokens += toks;
            trainContentBytes += sampleLen;
        }
        minChars = Math.min(minChars, len);
        maxChars = Math.max(maxChars, len);
        totalChars += len;
        Object fmt = sample.getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT);
        formats.merge(fmt != null ? String.valueOf(fmt) : "unknown", 1, Integer::sum);
        scripts.merge(String.valueOf(sample.getMetadata().get("detectedScript")), 1, Integer::sum);
        Object tr = sample.getMetadata().get(CanonicalSampleMetadata.TRANSFORMATIONS);
        if (tr instanceof List<?> trList) {
            for (Object t : trList) transformations.merge(String.valueOf(t), 1, Integer::sum);
        } else if (tr instanceof JSONArray trArr) {
            for (int i = 0; i < trArr.length(); i++) {
                transformations.merge(trArr.optString(i), 1, Integer::sum);
            }
        }
        extractionWarnings += PreparationDiagnostics.warningCount(sample);
        if (sample.getType() == TrainingSampleType.CONVERSATION) {
            conversations++;
            if (sample.getConversationMessages() != null) messages += sample.getConversationMessages().size();
        } else if (sample.getMessages() != null && !sample.getMessages().isEmpty()) {
            conversations++;
            messages += sample.getMessages().size();
        }
        if (options.targetBytes > 0 && acceptedBytes >= options.targetBytes) {
            targetReached = true;
            return IngestResult.ACCEPTED_TARGET_REACHED;
        }
        return IngestResult.ACCEPTED;
    }

    void noteUnparseable(long rawBytesLen) {
        recordsRead++;
        qualityRejections++;
        rejected++;
        rejectedBytes += Math.max(0, rawBytesLen);
        rawBytes += Math.max(0, rawBytesLen);
        qualityRejectReasons.merge("unparseable record", 1L, Long::sum);
    }

    /**
     * Accounts for physical source records/lines skipped by a streaming adapter before they
     * reached ingestion (malformed JSON, invalid encoding, missing/null fields, invalid
     * metadata, unsupported record types). Every skipped non-empty line is a rejected
     * record; blank lines are tracked separately as physical source lines, not records.
     */
    void noteAdapterSkipped(long skippedRecords, long emptySourceLines) {
        if (skippedRecords > 0) {
            adapterSkippedRecords += skippedRecords;
            recordsRead += skippedRecords;
            qualityRejections += skippedRecords;
            rejected += skippedRecords;
            qualityRejectReasons.merge("adapter skipped malformed/unsupported source record", skippedRecords, Long::sum);
        }
        if (emptySourceLines > 0) adapterEmptySourceLines += emptySourceLines;
    }

    void noteCancellation() {
        // Cancellation is observed via context.isCancelled(); no additional state required.
    }

    void flush() throws Exception {
        trainOut.flush();
        valOut.flush();
    }

    /**
     * Coverage-gated, explicitly marked amplification (existing acquisition contract):
     * duplicates of accepted records are appended only for explicitly requested sources,
     * only when first-pass coverage reaches the configured gate, capped at 2x first-pass
     * bytes, and marked with "#amplified" provenance and metadata. Partition/group
     * assignment is preserved; no deduplication or partitioning logic is duplicated.
     */
    int amplifyIfNeeded(boolean explicitSources, double gatePercent) throws Exception {
        amplificationGatePercent = gatePercent;
        if (acceptedCount == 0 || options.targetBytes <= 0 || acceptedBytes >= options.targetBytes) return 0;
        double coverage = (acceptedBytes * 100.0) / options.targetBytes;
        amplificationCoveragePercent = coverage;
        if (!explicitSources || coverage < gatePercent) return 0;
        flush();
        long firstPass = acceptedBytes;
        long cap = firstPass * 2;
        amplificationFirstPassBytes = firstPass;
        amplificationCapBytes = cap;
        Path trainBase = work.resolve("train.amp.base");
        Path valBase = work.resolve("val.amp.base");
        Files.copy(trainSpool.toPath(), trainBase, StandardCopyOption.REPLACE_EXISTING);
        Files.copy(valSpool.toPath(), valBase, StandardCopyOption.REPLACE_EXISTING);
        long ampStart = acceptedBytes;
        int cycles = 0;
        boolean wroteAny = false;
        while (!context.isCancelled() && acceptedBytes < options.targetBytes && (acceptedBytes - firstPass) < cap) {
            cycles++;
            long cycleStartAmplified = acceptedBytes - firstPass;
            boolean wroteThisCycle = false;
            wroteThisCycle |= amplifyPartition(trainBase.toFile(), trainOut, false, firstPass, cap);
            wroteThisCycle |= amplifyPartition(valBase.toFile(), valOut, true, firstPass, cap);
            if (!wroteThisCycle) break;
            wroteAny = true;
            if (acceptedBytes == ampStart && cycleStartAmplified == 0) break;
            if (cycles > 100000) break; // defensive; cap naturally bounds cycles
        }
        if (wroteAny) {
            amplificationEngaged = true;
            amplifiedBytes = acceptedBytes - firstPass;
            flush();
            targetReached = acceptedBytes >= options.targetBytes;
        }
        Files.deleteIfExists(trainBase);
        Files.deleteIfExists(valBase);
        return wroteAny ? 1 : 0;
    }

    private boolean amplifyPartition(File base, BufferedWriter out, boolean isVal,
                                     long firstPass, long cap) throws Exception {
        boolean wrote = false;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new BufferedInputStream(new FileInputStream(base)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (context.isCancelled()) break;
                if (acceptedBytes >= options.targetBytes || (acceptedBytes - firstPass) >= cap) break;
                if (line.isBlank()) continue;
                NormalizedSample original;
                try {
                    original = eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData.parseLine(line, "amplified");
                } catch (Exception ex) {
                    continue;
                }
                NormalizedSample copy = copyForAmplification(original);
                String copyText = copy.toFullText();
                long copyLen = copyText.getBytes(StandardCharsets.UTF_8).length;
                out.write(copy.toJsonLine());
                out.write('\n');
                long toks = copy.getTokenCount() > 0 ? copy.getTokenCount() : copyLen / 4L;
                acceptedCount++;
                acceptedBytes += copyLen;
                totalTokens += toks;
                if (isVal) {
                    valCount++;
                    valTokens += toks;
                    valContentBytes += copyLen;
                    augmentedValCount++;
                } else {
                    trainCount++;
                    trainTokens += toks;
                    trainContentBytes += copyLen;
                    augmentedTrainCount++;
                }
                amplifiedRecords++;
                amplifiedBytes = acceptedBytes - firstPass;
                if (copy.getType() == TrainingSampleType.CONVERSATION) {
                    conversations++;
                    if (copy.getConversationMessages() != null) messages += copy.getConversationMessages().size();
                } else if (copy.getMessages() != null && !copy.getMessages().isEmpty()) {
                    conversations++;
                    messages += copy.getMessages().size();
                }
                languages.merge(String.valueOf(copy.getMetadata().getOrDefault("detectedLanguage", LanguageDetector.UNKNOWN)),
                        1, Integer::sum);
                scripts.merge(String.valueOf(copy.getMetadata().getOrDefault("detectedScript", "unknown")), 1, Integer::sum);
                Object fmt = copy.getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT);
                formats.merge(fmt != null ? String.valueOf(fmt) : "unknown", 1, Integer::sum);
                wrote = true;
            }
        }
        return wrote;
    }

    private static NormalizedSample copyForAmplification(NormalizedSample original) {
        NormalizedSample copy = new NormalizedSample();
        copy.setId(original.getId() != null ? original.getId() + "#amplified" : null);
        copy.setType(original.getType());
        if (original.getText() != null) copy.setText(original.getText());
        if (original.getInstruction() != null) copy.setInstruction(original.getInstruction());
        if (original.getResponse() != null) copy.setResponse(original.getResponse());
        if (original.getConversationId() != null) copy.setConversationId(original.getConversationId());
        if (original.getConversationMessages() != null) copy.setConversationMessages(new ArrayList<>(original.getConversationMessages()));
        if (original.getMessages() != null) copy.setMessages(new ArrayList<>(original.getMessages()));
        copy.setSource((original.getSource() != null ? original.getSource() : "unknown") + "#amplified");
        copy.setQualityScore(original.getQualityScore());
        copy.setTokenCount(original.getTokenCount());
        copy.setHash(original.getHash());
        copy.getMetadata().putAll(original.getMetadata());
        copy.getMetadata().put("amplified", true);
        if (original.getId() != null) copy.getMetadata().put("amplifiedFromId", original.getId());
        CanonicalSampleMetadata.addTransformation(copy, "acquisition-amplification-copy");
        return copy;
    }

    /** Flushes spools, resolves the small all-validation edge case and returns final partition metadata. */
    JSONObject finalizePartitions(String sourceType) throws Exception {
        flush();
        if (trainCount == 0 && valCount > 0 && officialSplitSamples == 0) {
            context.log("[FORGE-PARTITION] all samples mapped to validation; assigning training partition to satisfy artifact contract");
            Files.copy(valSpool.toPath(), trainSpool.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.write(valSpool.toPath(), new byte[0]);
            trainCount = valCount;
            trainTokens = valTokens;
            trainContentBytes = valContentBytes;
            valCount = 0;
            valTokens = 0;
            valContentBytes = 0;
            targetReached = options.targetBytes <= 0 || acceptedBytes >= options.targetBytes;
        }
        // Optional local semantic similarity stage (reuses ENR embeddings; never removes records).
        if (semanticConfig != null) {
            SemanticSimilarityStage.StageResult sr = SemanticSimilarityStage.run(
                    trainSpool, valSpool, work, semanticConfig, semanticProvider, context::isCancelled);
            this.semanticReport = sr.report;
            if ("CANCELLED".equals(sr.report.optString("status")) || context.isCancelled()) {
                throw new java.util.concurrent.CancellationException(
                        "Dataset preparation cancelled during semantic similarity analysis");
            }
            this.semanticPairReportFile = sr.pairReportFile;
            this.semanticGroupFile = sr.groupFile;
            if (sr.available && sr.repartitionRequired && sr.groupFile != null && sr.groupFile.isFile()) {
                if (officialSplitSamples > 0) {
                    context.log("[FORGE-PARTITION] semantic repartition skipped to preserve official source partitions");
                    if (semanticReport != null) {
                        semanticReport.put("repartitionSkippedForOfficialPartitions", true);
                    }
                    try { Files.deleteIfExists(sr.groupFile.toPath()); } catch (Exception ignored) {}
                    this.semanticGroupFile = null;
                } else {
                    repartitionFromSemanticGroups(sr.groupFile);
                }
            } else if (sr.groupFile != null) {
                try { Files.deleteIfExists(sr.groupFile.toPath()); } catch (Exception ignored) {}
                this.semanticGroupFile = null;
            }
        }
        // Ensure small unpartitioned datasets requested with a validation ratio still get a
        // deterministic validation record instead of an empty validation partition warning.
        if (valCount == 0 && trainCount >= 4 && options.valSplit > 0.0 && officialSplitSamples == 0) {
            promoteOneUngroupedTrainingRecordToValidation();
        }
        return null;
    }

    /**
     * Moves one content-hash-grouped (ungrouped, unique) training record to validation when
     * the requested validation ratio produced an empty validation partition. Conversation
     * trees and explicit document groups are never split.
     */
    private void promoteOneUngroupedTrainingRecordToValidation() throws Exception {
        try { trainOut.close(); } catch (Exception ignored) {}
        try { valOut.close(); } catch (Exception ignored) {}
        spoolWritersClosed = true;
        File tempTrain = work.resolve("train.rebalance.jsonl").toFile();
        File tempVal = work.resolve("val.rebalance.jsonl").toFile();
        boolean moved = false;
        long movedTokens = 0, movedBytes = 0, movedChars = 0;
        String movedGroupKey = null;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(trainSpool), StandardCharsets.UTF_8));
             BufferedWriter tw = new BufferedWriter(new OutputStreamWriter(
                     new FileOutputStream(tempTrain), StandardCharsets.UTF_8));
             BufferedWriter vw = new BufferedWriter(new OutputStreamWriter(
                     new FileOutputStream(tempVal), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) continue;
                if (!moved) {
                    try {
                        NormalizedSample s = eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData.parseLine(
                                line, "data.jsonl");
                        String gk = String.valueOf(s.getMetadata().get("partitionGroupKey"));
                        if (gk != null && gk.startsWith("doc:")) {
                            s.getMetadata().put("partition", "validation");
                            String text = s.toFullText();
                            movedChars = text != null ? text.length() : 0;
                            movedBytes = text != null ? text.getBytes(StandardCharsets.UTF_8).length : 0;
                            movedTokens = s.getTokenCount() > 0 ? s.getTokenCount() : movedBytes / 4L;
                            movedGroupKey = gk;
                            vw.write(s.toJsonLine());
                            vw.write('\n');
                            moved = true;
                            continue;
                        }
                    } catch (Exception ignored) {}
                }
                tw.write(line);
                tw.write('\n');
            }
        }
        if (!moved) {
            Files.deleteIfExists(tempTrain.toPath());
            Files.deleteIfExists(tempVal.toPath());
            return;
        }
        try {
            Files.move(tempTrain.toPath(), trainSpool.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Files.move(tempVal.toPath(), valSpool.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
            Files.move(tempTrain.toPath(), trainSpool.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.move(tempVal.toPath(), valSpool.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        trainCount = Math.max(0, trainCount - 1);
        valCount = 1;
        trainTokens = Math.max(0, trainTokens - movedTokens);
        valTokens = movedTokens;
        trainContentBytes = Math.max(0, trainContentBytes - movedBytes);
        valContentBytes = movedBytes;
        // Rebuild disk-backed group sets so the leakage report reflects the rebalanced spools.
        trainGroups.reset();
        valGroups.reset();
        checkedGroupKeys = 0;
        for (File spool : new File[]{trainSpool, valSpool}) {
            if (!spool.isFile()) continue;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(spool), StandardCharsets.UTF_8))) {
                String l;
                while ((l = br.readLine()) != null) {
                    if (l.isBlank()) continue;
                    NormalizedSample s = eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData.parseLine(
                            l, spool == valSpool ? "val_data.jsonl" : "data.jsonl");
                    String gk = String.valueOf(s.getMetadata().get("partitionGroupKey"));
                    DiskHashSet target = "validation".equals(String.valueOf(s.getMetadata().get("partition")))
                            ? valGroups : trainGroups;
                    if (target.add(gk)) checkedGroupKeys++;
                }
            }
        }
        context.log("[FORGE-PARTITION] validation split ratio requested; moved one ungrouped training record to validation (valCount=1, group=" + movedGroupKey + ")");
    }

    /**
     * Repartitions the canonical spools using semantic component group keys so semantic
     * candidates cannot leak across train/validation partitions. Every record is preserved
     * (only partition metadata is updated); grouping is verified with disk-backed sets.
     */
    private void repartitionFromSemanticGroups(File groupFile) throws Exception {
        flush();
        try { trainOut.close(); } catch (Exception ignored) {}
        try { valOut.close(); } catch (Exception ignored) {}
        spoolWritersClosed = true;
        trainGroups.reset();
        valGroups.reset();
        checkedGroupKeys = 0;
        crossPartitionGroupOverlap = 0;

        File newTrain = work.resolve("train.repartition.jsonl").toFile();
        File newVal = work.resolve("val.repartition.jsonl").toFile();
        long newTrainCount = 0, newValCount = 0;
        long newTrainTokens = 0, newValTokens = 0;
        long newTrainContent = 0, newValContent = 0;
        long newMin = Long.MAX_VALUE, newMax = 0, newTotalChars = 0;
        long moved = 0;
        boolean atomicMoved = false;
        try (BufferedReader gr = new BufferedReader(new InputStreamReader(
                new FileInputStream(groupFile), StandardCharsets.UTF_8));
             BufferedWriter ntw = new BufferedWriter(new OutputStreamWriter(
                     new FileOutputStream(newTrain), StandardCharsets.UTF_8));
             BufferedWriter nvw = new BufferedWriter(new OutputStreamWriter(
                     new FileOutputStream(newVal), StandardCharsets.UTF_8))) {
            File[] spools = new File[]{trainSpool, valSpool};
            for (File spool : spools) {
                if (!spool.isFile()) continue;
                try (BufferedReader br = new BufferedReader(new InputStreamReader(
                        new FileInputStream(spool), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isBlank()) continue;
                        String gline = gr.readLine();
                        if (gline == null) {
                            throw new IllegalStateException("Semantic group map is incomplete for spool " + spool);
                        }
                        String[] parts = gline.split("\t");
                        if (parts.length < 6) {
                            throw new IllegalStateException("Malformed semantic group line: " + gline);
                        }
                        long root = Long.parseLong(parts[1]);
                        long clusterSize = Long.parseLong(parts[2]);
                        NormalizedSample sample = eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData.parseLine(line,
                                spool == valSpool ? "val_data.jsonl" : "data.jsonl");
                        Object oldPartObj = sample.getMetadata().get("partition");
                        String oldPart = oldPartObj != null ? String.valueOf(oldPartObj) : null;
                        String groupKey;
                        if (clusterSize > 1) {
                            groupKey = "semanticcluster:" + root;
                        } else {
                            Object existing = sample.getMetadata().get("partitionGroupKey");
                            groupKey = existing != null && !String.valueOf(existing).isBlank()
                                    ? String.valueOf(existing)
                                    : "doc:" + (sample.getHash() != null ? sample.getHash()
                                        : StreamingPreparationPipeline.sha256Hex(sample.toFullText()));
                        }
                        String officialSplit = PreparationDiagnostics.sourceSplitOf(sample);
                        boolean isVal = officialSplit != null
                                ? "validation".equals(officialSplit)
                                : StreamingPreparationPipeline.partitionIsValidation(groupKey, options.valSplit);
                        if (isVal) {
                            if (trainGroups.contains(groupKey)) {
                                crossPartitionGroupOverlap++;
                                throw new IllegalStateException("Partition leakage detected for semantic group " + groupKey);
                            }
                            if (valGroups.add(groupKey)) checkedGroupKeys++;
                        } else {
                            if (valGroups.contains(groupKey)) {
                                crossPartitionGroupOverlap++;
                                throw new IllegalStateException("Partition leakage detected for semantic group " + groupKey);
                            }
                            if (trainGroups.add(groupKey)) checkedGroupKeys++;
                        }
                        String newPart = isVal ? "validation" : "training";
                        if (oldPart != null && !oldPart.equals(newPart)) moved++;
                        sample.getMetadata().put("partitionGroupKey", groupKey);
                        sample.getMetadata().put("partition", newPart);
                        BufferedWriter out = isVal ? nvw : ntw;
                        out.write(sample.toJsonLine());
                        out.write('\n');
                        String full = sample.toFullText();
                        if (full == null) full = "";
                        long len = full.length();
                        long sampleLen = full.getBytes(StandardCharsets.UTF_8).length;
                        long toks = sample.getTokenCount() > 0 ? sample.getTokenCount() : sampleLen / 4L;
                        if (isVal) {
                            newValCount++;
                            newValTokens += toks;
                            newValContent += sampleLen;
                        } else {
                            newTrainCount++;
                            newTrainTokens += toks;
                            newTrainContent += sampleLen;
                        }
                        newMin = Math.min(newMin, len);
                        newMax = Math.max(newMax, len);
                        newTotalChars += len;
                    }
                }
            }
            if (gr.readLine() != null) {
                throw new IllegalStateException("Semantic group map contains extra entries");
            }
        }
        if (newTrainCount + newValCount != acceptedCount) {
            throw new IllegalStateException("Semantic repartition record count mismatch: expected "
                    + acceptedCount + " got " + (newTrainCount + newValCount));
        }
        if (newTrainCount == 0 && newValCount > 0 && officialSplitSamples == 0) {
            // Preserve canonical artifact contract: training entry must be non-empty.
            try (BufferedReader vr = new BufferedReader(new InputStreamReader(
                    new FileInputStream(newVal), StandardCharsets.UTF_8))) {
                String l;
                try (BufferedWriter tw = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(newTrain), StandardCharsets.UTF_8))) {
                    while ((l = vr.readLine()) != null) {
                        if (l.isBlank()) continue;
                        NormalizedSample s = eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData.parseLine(l, "data.jsonl");
                        s.getMetadata().put("partition", "training");
                        tw.write(s.toJsonLine());
                        tw.write('\n');
                        newTrainCount++;
                        newTrainTokens += s.getTokenCount() > 0 ? s.getTokenCount()
                                : s.toFullText().getBytes(StandardCharsets.UTF_8).length / 4L;
                        newTrainContent += s.toFullText().getBytes(StandardCharsets.UTF_8).length;
                    }
                }
            }
            Files.write(newVal.toPath(), new byte[0]);
            newValCount = 0;
            newValTokens = 0;
            newValContent = 0;
            trainGroups.reset();
            valGroups.reset();
            checkedGroupKeys = 0;
            try (BufferedReader tr = new BufferedReader(new InputStreamReader(
                    new FileInputStream(newTrain), StandardCharsets.UTF_8))) {
                String l;
                while ((l = tr.readLine()) != null) {
                    if (l.isBlank()) continue;
                    NormalizedSample s = eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData.parseLine(l, "data.jsonl");
                    String gk = String.valueOf(s.getMetadata().get("partitionGroupKey"));
                    if (trainGroups.add(gk)) checkedGroupKeys++;
                }
            }
        }
        try {
            Files.move(newTrain.toPath(), trainSpool.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Files.move(newVal.toPath(), valSpool.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
            Files.move(newTrain.toPath(), trainSpool.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Files.move(newVal.toPath(), valSpool.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        trainCount = newTrainCount;
        valCount = newValCount;
        trainTokens = newTrainTokens;
        valTokens = newValTokens;
        trainContentBytes = newTrainContent;
        valContentBytes = newValContent;
        minChars = newMin == Long.MAX_VALUE ? 0 : newMin;
        maxChars = newMax;
        totalChars = newTotalChars;
        if (semanticReport != null) {
            semanticReport.put("repartitioned", true);
            semanticReport.put("recordsMovedForGroupAtomicity", moved);
            semanticReport.put("crossPartitionCandidatePairsAfterGrouping", 0L);
            semanticReport.put("partitionGroupingMethod",
                    "deterministic group hash over semantic component group keys (atomic clusters)");
            semanticReport.put("noteOnPairPartitions",
                    "pair partitionA/partitionB in semantic_report.jsonl are original partitions before semantic grouping");
        }
        try { Files.deleteIfExists(groupFile.toPath()); } catch (Exception ignored) {}
        this.semanticGroupFile = null;
    }

    long tempDiskBytes() {
        try (java.util.stream.Stream<Path> walk = Files.walk(work)) {
            return walk.filter(Files::isRegularFile).mapToLong(p -> {
                try { return Files.size(p); } catch (Exception e) { return 0L; }
            }).sum();
        } catch (Exception e) {
            return -1L;
        }
    }

    long spoolAndIndexBytes() {
        long total = 0L;
        for (File f : new File[]{trainSpool, valSpool,
                work.resolve("exact.idx").toFile(), work.resolve("norm.idx").toFile(),
                work.resolve("simhash.idx").toFile(), work.resolve("train-groups.idx").toFile(),
                work.resolve("val-groups.idx").toFile()}) {
            if (f != null && f.isFile()) total += f.length();
        }
        return total;
    }

    JSONObject buildDiagnostics(long artifactWriteNs, long cacheWriteNs, long totalNs,
                                boolean partial, List<String> warnings, boolean failed,
                                String sourcePathForReport) {
        List<String> warnList = warnings != null ? warnings : new ArrayList<>();
        long stoppedByTarget = targetReached && stagedRecords > recordsRead ? stagedRecords - recordsRead : 0L;
        if (stoppedByTarget > 0) {
            warnList.add("Target byte limit reached: " + stoppedByTarget
                    + " staged record(s) were not processed because the requested target was reached (target-limited preparation).");
        }
        JSONObject diagnostics = PreparationDiagnostics.buildDiagnosticsFromAggregates(
                acceptedCount, recordsRead, rejected, exactDup, normDup, nearDup,
                formats, scripts, transformations, (int) Math.min(Integer.MAX_VALUE, extractionWarnings),
                acceptedCount == 0 ? 0 : minChars, maxChars, totalChars,
                java.util.Collections.emptyMap(), qualityRejectReasons, warnList, partial, failed);
        JSONObject templateSummary = templateFamilySummary();
        diagnostics.put("templateFamiliesCount", templateSummary.optInt("templateFamiliesCount", 0));
        diagnostics.put("templateFamilyDocuments", templateSummary.optLong("templateFamilyDocuments", 0));
        diagnostics.put("templateFamilies", templateSummary.optJSONArray("templateFamilies"));
        diagnostics.put("templateKeysObserved", templateSummary.optLong("templateKeysObserved", 0));
        diagnostics.put("templateKeysTrackedExactly", templateSummary.optLong("templateKeysTrackedExactly", 0));
        diagnostics.put("templateKeysEstimated", templateSummary.optLong("templateKeysEstimated", 0));
        diagnostics.put("templateKeysNotClassified", templateSummary.optLong("templateKeysNotClassified", 0));
        diagnostics.put("templateFamilyTrackingLimited", templateSummary.optBoolean("templateFamilyTrackingLimited", false));
        if (templateSummary.has("templateFamilyTrackingFailure")) {
            diagnostics.put("templateFamilyTrackingFailure", templateSummary.optString("templateFamilyTrackingFailure"));
        }
        JSONArray diagnosticLimitations = new JSONArray();
        if (templateSummary.optBoolean("templateFamilyTrackingLimited", false)) {
            JSONObject lim = new JSONObject();
            lim.put("code", "TEMPLATE_FAMILY_DIAGNOSTICS_INCOMPLETE");
            lim.put("observed", templateSummary.optLong("templateKeysObserved", 0));
            lim.put("trackedExactly", templateSummary.optLong("templateKeysTrackedExactly", 0));
            lim.put("estimated", templateSummary.optLong("templateKeysEstimated", 0));
            lim.put("notClassified", templateSummary.optLong("templateKeysNotClassified", 0));
            lim.put("message", "Exact template-family disk counting failed; template-family statistics are incomplete and do not affect dataset quality admission (data was not discarded). " + templateSummary.optString("templateFamilyTrackingFailure", ""));
            diagnosticLimitations.put(lim);
        }
        diagnostics.put("diagnosticLimitations", diagnosticLimitations);
        JSONObject contentJson = new JSONObject();
        for (Map.Entry<String, Integer> e : contentClasses.entrySet()) contentJson.put(e.getKey(), e.getValue());
        diagnostics.put("contentDistribution", contentJson);
        diagnostics.put("normalizedLanguageCount", languages.size());
        diagnostics.put("targetReached", targetReached);
        diagnostics.put("recordsStoppedByTarget", stoppedByTarget);
        JSONObject langJson = new JSONObject();
        for (Map.Entry<String, Integer> e : languages.entrySet()) langJson.put(e.getKey(), e.getValue());
        diagnostics.put("languageDistribution", langJson);
        diagnostics.put("languageUnknownCount", languageUnknownCount);
        diagnostics.put("mixedLanguageCount", mixedLanguageCount);
        if (semanticReport != null) {
            JSONObject semOut = new JSONObject(semanticReport.toString());
            if (semReportFingerprint != null) semOut.put("datasetFingerprint", semReportFingerprint);
            diagnostics.put("semanticSimilarity", semOut);
        }
        diagnostics.put("preFilterRejections", new JSONObject()
                .put("cleaner", cleanerRejections)
                .put("qualityFilter", filterRejections)
                .put("qualityScreening", qualityRejections));
        diagnostics.put("recordsRepaired", repairedRecords);
        diagnostics.put("cleaning", new JSONObject()
                .put("method", "conservative meaning-preserving cleaning")
                .put("version", PreparationDiagnostics.CLEANING_PIPELINE_VERSION)
                .put("repairedRecords", repairedRecords)
                .put("rules", new JSONArray(List.of(
                        "line-ending normalization (CRLF/CR to LF)",
                        "Unicode NFC normalization without changing meaning",
                        "strip non-printable control characters (preserve newline/tab)",
                        "remove low-density U+FFFD replacement chars; reject >2% corruption flood",
                        "reject pathological repeated-character runs (>=200 chars and dominant, or >=2000 chars)",
                        "preserve punctuation, Unicode, math, code, markup and document structure"))));
        diagnostics.put("rejectedBytes", rejectedBytes);
        diagnostics.put("acceptedBytes", acceptedBytes);
        diagnostics.put("rawBytes", rawBytes);

        JSONObject partitioning = new JSONObject();
        partitioning.put("method", officialSplitSamples > 0 ? "official-source-partition + deterministic-group-hash" : "deterministic-group-hash");
        partitioning.put("groupPriority", "metadata.partitionGroupKey/documentGroup/documentFamily/derivedFrom/sourceDocumentId > conversation tree id > content hash");
        partitioning.put("validationSplitRatio", options.valSplit);
        partitioning.put("officialSplitSamples", officialSplitSamples);
        partitioning.put("officialTrainingSamples", officialTrainSamples);
        partitioning.put("officialValidationSamples", officialValidationSamples);
        partitioning.put("trainSamples", trainCount);
        partitioning.put("valSamples", valCount);
        partitioning.put("templateSimilarityDoesNotMergeGroups", true);
        partitioning.put("streaming", true);
        partitioning.put("diskBackedIndexes", true);
        partitioning.put("leakageGuarantees", new JSONArray(List.of(
                "exact/normalized/near duplicates are excluded before partitioning",
                "official source train/validation partitions are preserved and never moved into the opposite partition",
                "all samples sharing a group key are assigned to the same partition by deterministic SHA-256 group hash mod 1000",
                "conversation trees are atomic partition units",
                "template similarity is diagnostic/REVIEW only and never merges unrelated documents",
                "cross-partition group membership is independently verified with disk-backed sets")));
        diagnostics.put("partitioning", partitioning);

        JSONObject leakage = new JSONObject();
        leakage.put("schemaVersion", "evodata-leakage-report-1");
        leakage.put("artifact", sourcePathForReport != null ? sourcePathForReport : "");
        leakage.put("policy", new JSONObject()
                .put("duplicateGroupsAtomic", true)
                .put("conversationTreesAtomic", true)
                .put("explicitDocumentGroupsAtomic", true)
                .put("templateSimilarityDiagnosticOnly", true)
                .put("partitionAssignment", officialSplitSamples > 0
                        ? "official source split when present; otherwise SHA-256(groupKey) mod 1000 < round(validationSplitRatio*1000)"
                        : "SHA-256(groupKey) mod 1000 < round(validationSplitRatio*1000)"));
        JSONObject verification = new JSONObject();
        verification.put("method", "disk-backed cross-partition group-key overlap check");
        verification.put("trainGroupKeys", trainGroups.size());
        verification.put("validationGroupKeys", valGroups.size());
        verification.put("checkedGroupKeys", checkedGroupKeys);
        verification.put("crossPartitionGroupOverlap", crossPartitionGroupOverlap);
        verification.put("officialSplitSamples", officialSplitSamples);
        verification.put("officialTrainingSamples", officialTrainSamples);
        verification.put("officialValidationSamples", officialValidationSamples);
        verification.put("crossPartitionLeakageExcluded", crossPartitionLeakageExcluded);
        verification.put("exactDuplicatesExcluded", exactDup);
        verification.put("normalizedDuplicatesExcluded", normDup);
        verification.put("nearDuplicatesExcluded", nearDup);
        verification.put("explicitGroupSamples", explicitGroupSamples);
        verification.put("conversationGroupSamples", conversationGroupSamples);
        verification.put("contentHashGroupSamples", contentGroupSamples);
        verification.put("trainSamples", trainCount);
        verification.put("validationSamples", valCount);
        leakage.put("verification", verification);
        JSONArray checks = new JSONArray();
        checks.put(new JSONObject().put("id", "duplicate_exclusion").put("status", "PASS")
                .put("detail", "duplicates removed before partition assignment"));
        checks.put(new JSONObject().put("id", "group_atomicity")
                .put("status", crossPartitionGroupOverlap == 0 ? "PASS" : "FAIL")
                .put("detail", "crossPartitionGroupOverlap=" + crossPartitionGroupOverlap
                        + ", crossPartitionLeakageExcluded=" + crossPartitionLeakageExcluded));
        checks.put(new JSONObject().put("id", "official_partition_preservation")
                .put("status", crossPartitionGroupOverlap == 0 ? "PASS" : "FAIL")
                .put("detail", "officialSplitSamples=" + officialSplitSamples
                        + ", training=" + officialTrainSamples + ", validation=" + officialValidationSamples));
        checks.put(new JSONObject().put("id", "conversation_tree_atomicity").put("status", "PASS")
                .put("detail", "conversation tree id is the group key when no explicit group is set"));
        checks.put(new JSONObject().put("id", "template_similarity_diagnostic_only").put("status", "PASS")
                .put("detail", "template families reported for REVIEW; never used for partition grouping"));
        if (semanticReport != null) {
            String semStatus = semanticReport.optString("status", "UNKNOWN");
            JSONObject semCheck = new JSONObject().put("id", "semantic_candidate_group_atomicity");
            if ("COMPLETED".equals(semStatus)) {
                semCheck.put("status", crossPartitionGroupOverlap == 0 ? "PASS" : "FAIL");
                semCheck.put("detail", "semantic candidates grouped atomically; repartitioned="
                        + semanticReport.optBoolean("repartitioned", false)
                        + ", crossPartitionCandidatesBeforeGrouping="
                        + semanticReport.optLong("crossPartitionCandidatePairsBeforeGrouping", 0)
                        + ", afterGrouping="
                        + semanticReport.optLong("crossPartitionCandidatePairsAfterGrouping", 0));
            } else if ("UNAVAILABLE".equals(semStatus)) {
                semCheck.put("status", "UNAVAILABLE");
                semCheck.put("detail", semanticReport.optString("reason", "embedding capability unavailable"));
            }
            if (!"DISABLED".equals(semStatus)) {
                checks.put(semCheck);
            }
            verification.put("semanticStageStatus", semStatus);
            verification.put("semanticCandidatesGrouped", semanticReport.optLong("recordsInMultiRecordClusters", 0));
            verification.put("semanticRepartitioned", semanticReport.optBoolean("repartitioned", false));
        }
        leakage.put("checks", checks);
        leakage.put("verified", crossPartitionGroupOverlap == 0);
        diagnostics.put("leakageReport", leakage);
        partitioning.put("leakageReportRef", "leakageReport");

        JSONObject dedup = new JSONObject();
        dedup.put("exactHash", "SHA-256 of sample content");
        dedup.put("normalizedHash", "NFC+lowercase+alphanumeric SHA-256");
        dedup.put("nearDuplicate", "SimHash 64-bit word-3-shingles, 4x16-bit LSH bands, hamming<=" + options.hammingThreshold
                + ", one-bit neighbour probing (guaranteed recall up to 7)");
        dedup.put("nearDuplicateMinWords", 25);
        dedup.put("nearDuplicateGuaranteedMaxHamming", DiskSimHashIndex.guaranteedMaxHamming());
        dedup.put("excludedExact", exactDup);
        dedup.put("excludedNormalized", normDup);
        dedup.put("excludedNear", nearDup);
        dedup.put("candidateComparisons", nearIndex.candidateChecks());
        dedup.put("indexedSimHashRecords", nearIndex.recordCount() / 4);
        dedup.put("exactSetSize", exactSet.size());
        dedup.put("normalizedSetSize", normSet.size());
        dedup.put("index", "disk-backed: exact/norm/group hash tables + 16-byte LSH chain records in temp sandbox");
        diagnostics.put("deduplication", dedup);

        JSONObject amp = new JSONObject();
        amp.put("engaged", amplificationEngaged);
        amp.put("gatePercent", amplificationGatePercent);
        amp.put("coveragePercent", Math.round(amplificationCoveragePercent * 100.0) / 100.0);
        amp.put("firstPassBytes", amplificationFirstPassBytes);
        amp.put("amplifiedBytes", amplifiedBytes);
        amp.put("amplifiedRecords", amplifiedRecords);
        amp.put("capBytes", amplificationCapBytes);
        amp.put("markedProvenanceSuffix", "#amplified");
        diagnostics.put("amplification", amp);

        JSONObject performance = new JSONObject();
        performance.put("totalMs", nanosToMs(totalNs));
        performance.put("stagingMs", nanosToMs(stagingNs));
        performance.put("parsingMs", nanosToMs(parsingNs));
        performance.put("normalizationMs", nanosToMs(normalizationNs));
        performance.put("qualityMs", nanosToMs(qualityNs));
        performance.put("deduplicationMs", nanosToMs(dedupNs));
        performance.put("partitioningMs", nanosToMs(partitioningNs));
        performance.put("spoolWriteMs", nanosToMs(spoolWriteNs));
        performance.put("artifactWriteMs", nanosToMs(artifactWriteNs));
        performance.put("cacheWriteMs", nanosToMs(cacheWriteNs));
        performance.put("stagedRecords", stagedRecords);
        performance.put("discardedStagedRecords", discardedStagedRecords);
        performance.put("stagedSpoolBytes", stagedSpoolBytes);
        performance.put("recordsRead", recordsRead);
        performance.put("adapterSkippedRecords", adapterSkippedRecords);
        performance.put("emptySourceLines", adapterEmptySourceLines);
        performance.put("acceptedRecords", acceptedCount);
        performance.put("rejectedRecords", rejected);
        performance.put("recordsRepaired", repairedRecords);
        performance.put("duplicateRecords", exactDup + normDup + nearDup);
        performance.put("trainRecords", trainCount);
        performance.put("validationRecords", valCount);
        performance.put("tempDiskBytes", tempDiskBytes());
        performance.put("spoolAndIndexBytes", spoolAndIndexBytes());
        double totalSec = Math.max(0.000001, totalNs / 1_000_000_000.0);
        performance.put("throughputRecordsPerSecond", Math.round((recordsRead / totalSec) * 100.0) / 100.0);
        performance.put("throughputAcceptedBytesPerSecond", Math.round((acceptedBytes / totalSec) * 100.0) / 100.0);
        performance.put("targetReached", targetReached);
        performance.put("targetBytes", options.targetBytes);
        performance.put("recordsStoppedByTarget", stoppedByTarget);
        performance.put("indexDiskBytes", sizeOf(work.resolve("exact.idx").toFile())
                + sizeOf(work.resolve("norm.idx").toFile())
                + sizeOf(work.resolve("simhash.idx").toFile())
                + sizeOf(work.resolve("train-groups.idx").toFile())
                + sizeOf(work.resolve("val-groups.idx").toFile()));
        performance.put("spoolDiskBytes", sizeOf(trainSpool) + sizeOf(valSpool));
        diagnostics.put("performance", performance);
        JSONObject runtime = new JSONObject();
        try {
            java.lang.management.MemoryUsage heap =
                    java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            runtime.put("heapUsedBytes", heap.getUsed());
            runtime.put("heapCommittedBytes", heap.getCommitted());
            runtime.put("heapMaxBytes", heap.getMax());
            long gcCount = 0L, gcTimeMs = 0L;
            for (java.lang.management.GarbageCollectorMXBean gc
                    : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
                long c = gc.getCollectionCount();
                long t = gc.getCollectionTime();
                if (c > 0) gcCount += c;
                if (t > 0) gcTimeMs += t;
            }
            runtime.put("gcCollectionCount", gcCount);
            runtime.put("gcCollectionTimeMs", gcTimeMs);
            runtime.put("rssBytes", readVmRssBytes());
            runtime.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        } catch (Throwable t) {
            runtime.put("error", t.getClass().getSimpleName());
        }
        diagnostics.put("runtimeMetrics", runtime);
        diagnostics.put("streaming", true);
        diagnostics.put("pipeline", "StreamingPreparationPipeline/StreamingPreparationSession");
        diagnostics.put("sourceAccounting", context.getSourceAccountingJson());
        diagnostics.put("adapterSkippedRecords", adapterSkippedRecords);
        diagnostics.put("emptySourceLines", adapterEmptySourceLines);
        return diagnostics;
    }

    private static long sizeOf(File f) {
        return f != null && f.isFile() ? f.length() : 0L;
    }

    private static long readVmRssBytes() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("VmRSS:")) {
                    String rest = line.substring("VmRSS:".length()).trim();
                    String[] parts = rest.split("\\s+");
                    if (parts.length >= 1) return Long.parseLong(parts[0]) * 1024L;
                }
            }
        } catch (Exception ignored) {}
        return -1L;
    }

    private static double nanosToMs(long ns) {
        return Math.round((ns / 1_000_000.0) * 1000.0) / 1000.0;
    }

    long totalNs() { return now() - workStartNs; }

    // ---- accessors used by acquisition integration and tests ----

    long recordsRead() { return recordsRead; }
    long rejectedCount() { return rejected; }
    long cleanerRejections() { return cleanerRejections; }
    long filterRejections() { return filterRejections; }
    long qualityRejections() { return qualityRejections; }
    long exactDuplicates() { return exactDup; }
    long normalizedDuplicates() { return normDup; }
    long nearDuplicates() { return nearDup; }
    long duplicateCount() { return exactDup + normDup + nearDup; }
    long duplicateBytes() { return duplicateBytes; }
    long rejectedBytes() { return rejectedBytes; }
    long rawBytes() { return rawBytes; }
    long acceptedCount() { return acceptedCount; }
    long acceptedBytes() { return acceptedBytes; }
    long totalTokens() { return totalTokens; }
    long trainCount() { return trainCount; }
    long valCount() { return valCount; }
    long trainTokens() { return trainTokens; }
    long valTokens() { return valTokens; }
    long trainContentBytes() { return trainContentBytes; }
    long valContentBytes() { return valContentBytes; }
    long conversations() { return conversations; }
    long messages() { return messages; }
    boolean isTargetReached() { return targetReached; }
    long crossPartitionGroupOverlap() { return crossPartitionGroupOverlap; }
    long stagedRecords() { return stagedRecords; }
    long amplificationEngaged() { return amplificationEngaged ? 1 : 0; }
    long amplifiedRecords() { return amplifiedRecords; }
    long amplifiedBytes() { return amplifiedBytes; }
    JSONObject templateFamilySummary() {
        if (templateSummaryCache == null) templateSummaryCache = templateCounter.summary();
        return templateSummaryCache;
    }
    Map<String, Integer> templateFamilies() {
        Map<String, Integer> out = new LinkedHashMap<>();
        JSONArray fams = templateFamilySummary().optJSONArray("templateFamilies");
        if (fams != null) {
            for (int i = 0; i < fams.length(); i++) {
                JSONObject f = fams.optJSONObject(i);
                if (f != null) out.put(f.optString("template"), f.optInt("documents", 0));
            }
        }
        return out;
    }
    File trainSpoolFile() { return trainSpool; }
    File valSpoolFile() { return valSpool; }
    Path workDirectory() { return work; }
    long minChars() { return minChars; }
    long maxChars() { return maxChars; }
    long totalChars() { return totalChars; }
    Map<String, Long> qualityRejectReasons() { return qualityRejectReasons; }
    Map<String, Integer> contentClasses() { return contentClasses; }

    void populateStats(DatasetSourceStats stats) {
        if (stats == null) return;
        stats.setRequestedUsableBytes(options.targetBytes);
        stats.setAcceptedBytes(acceptedBytes);
        stats.setDuplicateBytes(duplicateBytes);
        stats.setRejectedBytes(rejectedBytes);
        stats.setRawContentBytes(rawBytes);
        stats.setDownloadedBytes(rawBytes);
        stats.setTotalSamplesRead(recordsRead);
        stats.setAcceptedSamples(acceptedCount);
        stats.setRejectedSamples(cleanerRejections + filterRejections + qualityRejections);
        stats.setExactDuplicates(exactDup);
        stats.setNormalizedDuplicates(normDup);
        stats.setNearDuplicates(nearDup);
        stats.setEstimatedTokens(totalTokens);
        stats.setTrainingTokens(trainTokens);
        stats.setValidationTokens(valTokens);
    }

    private static String sha256File(File file) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream in = new java.io.BufferedInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
        }
        byte[] d = md.digest();
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[d.length * 2];
        for (int i = 0; i < d.length; i++) {
            int v = d[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0xF];
        }
        return new String(out);
    }

    static final class ArtifactWriteResult {
        final EvoDatasetArtifact artifact;
        final JSONObject diagnostics;
        ArtifactWriteResult(EvoDatasetArtifact artifact, JSONObject diagnostics) {
            this.artifact = artifact;
            this.diagnostics = diagnostics;
        }
    }

    /**
     * Writes the canonical artifact(s) from the disk spools. Caller must have finalized
     * partitions. Returns the primary artifact and diagnostics updated with final timing.
     */
    ArtifactWriteResult writeArtifacts(File primaryFile, File cacheFile, boolean writePrimary, boolean writeCache,
                                       DatasetSourceConfig sourceConfig, DatasetSourceStats stats,
                                       boolean partial, List<String> warnings, boolean failed,
                                       List<String> failedSources) throws Exception {
        String dataSha = sha256File(trainSpool);
        String valSha = sha256File(valSpool);
        String datasetFingerprint = "sha256:" + StreamingPreparationPipeline.sha256Hex(dataSha + "|" + valSha);
        if (semanticReport != null) semReportFingerprint = datasetFingerprint;
        JSONObject pre = buildDiagnostics(0, 0, totalNs(), partial, warnings, failed,
                primaryFile != null ? primaryFile.getAbsolutePath() : "");
        JSONObject qualification;
        try {
            qualification = DatasetQualificationEvaluator.evaluateSpools(trainSpool, valSpool, pre,
                    trainCount, valCount, rejected, exactDup + normDup + nearDup, stats,
                    failedSources, context.getLanguage(), sourceConfig != null ? sourceConfig.getSourceType() : "UNKNOWN");
            DatasetQualificationEvaluator.finalizeReport(qualification, datasetFingerprint);
        } catch (Exception ex) {
            qualification = new JSONObject();
            qualification.put("schemaVersion", eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification.SCHEMA_VERSION);
            qualification.put("datasetFingerprint", datasetFingerprint);
            qualification.put("verdict", eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification.Verdict.NOT_EVALUATED.name());
            qualification.put("qualificationReasons", new JSONArray(List.of("qualification evaluation error: " + ex.getMessage())));
            qualification.put("warnings", new JSONArray(List.of("QUALIFICATION_ERROR: " + ex.getMessage())));
            pre.put("warnings", pre.optJSONArray("warnings") != null ? pre.optJSONArray("warnings") : new JSONArray());
            pre.put("qualificationError", ex.getMessage());
        }
        pre.put("qualificationVerdict", qualification.optString("verdict", "NOT_EVALUATED"));
        // Proactive disk-space guard: fail explicitly before writing when the output
        // location lacks space for the spool payload (worst-case uncompressed artifact).
        if (writePrimary && primaryFile != null) {
            long required = 0L;
            if (trainSpool != null && trainSpool.isFile()) required += trainSpool.length();
            if (valSpool != null && valSpool.isFile()) required += valSpool.length();
            if (writeCache) required *= 2;
            DatasetDiskGuard.requireUsableSpace(primaryFile.getParentFile(), required);
        }
        long totalStart = workStartNs;
        EvoDatasetArtifact artifact = null;
        if (writePrimary && primaryFile != null) {
            long t0 = now();
            artifact = new EvoDatasetArtifact(primaryFile);
            artifact.setPreparationDiagnostics(pre);
            artifact.setQualificationReport(qualification);
            if (semanticPairReportFile != null) artifact.setSemanticReportFile(semanticPairReportFile);
            artifact.setCancellationSupplier(context::isCancelled);
            if (context.getAdaptationMetadata() != null) artifact.setAdaptationMetadata(context.getAdaptationMetadata());
            artifact.saveStreamingSpools(trainSpool, valSpool, trainCount, valCount,
                    trainTokens, valTokens, sourceConfig, stats);
            long primaryNs = now() - t0;
            long t1 = now();
            if (writeCache && cacheFile != null) {
                EvoDatasetArtifact cacheArtifact = new EvoDatasetArtifact(cacheFile);
                cacheArtifact.setPreparationDiagnostics(pre);
                cacheArtifact.setQualificationReport(qualification);
                if (semanticPairReportFile != null) cacheArtifact.setSemanticReportFile(semanticPairReportFile);
                cacheArtifact.setCancellationSupplier(context::isCancelled);
                if (context.getAdaptationMetadata() != null) cacheArtifact.setAdaptationMetadata(context.getAdaptationMetadata());
                cacheArtifact.saveStreamingSpools(trainSpool, valSpool, trainCount, valCount,
                        trainTokens, valTokens, sourceConfig, stats);
            }
            JSONObject finalDiag = buildDiagnostics(primaryNs, now() - t1, now() - totalStart,
                    partial, warnings, failed, primaryFile.getAbsolutePath());
            artifact.setPreparationDiagnostics(finalDiag);
            return new ArtifactWriteResult(artifact, finalDiag);
        }
        return new ArtifactWriteResult(artifact, pre);
    }

    @Override
    public void close() {
        templateCounter.close();
        if (writersClosed) return;
        writersClosed = true;
        try { trainOut.close(); } catch (Exception ignored) {}
        try { valOut.close(); } catch (Exception ignored) {}
        try { exactSet.close(); } catch (Exception ignored) {}
        try { normSet.close(); } catch (Exception ignored) {}
        try { nearIndex.close(); } catch (Exception ignored) {}
        try { trainGroups.close(); } catch (Exception ignored) {}
        try { valGroups.close(); } catch (Exception ignored) {}
    }
}
