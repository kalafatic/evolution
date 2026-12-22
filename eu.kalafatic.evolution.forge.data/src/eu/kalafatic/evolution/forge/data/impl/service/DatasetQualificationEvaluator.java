package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification.Verdict;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
import eu.kalafatic.evolution.forge.tokenizer.api.Tokenizer;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Streams prepared canonical training/validation data and produces a machine-readable
 * dataset qualification report. Preparation success is not equated with qualification:
 * the report measures record quality, natural-language statistics, train/validation
 * distribution compatibility, tokenizer compatibility and leakage evidence, and persists
 * explicit verdict decisions.
 */
public final class DatasetQualificationEvaluator {

    private DatasetQualificationEvaluator() {}

    private static final int SAMPLE_TARGET_RECORDS = Math.max(1,
            Integer.getInteger("evolution.dataset.qualification.sampleRecords", 200));
    private static final int EXCERPT_CHARS = Math.max(256,
            Integer.getInteger("evolution.dataset.qualification.excerptChars", 2048));
    private static final int SKETCH_BUCKETS = 1 << 16;

    private static final class Dist {
        final Map<String, Long> counts = new LinkedHashMap<>();
        long total;
        void add(String key) { counts.merge(key == null ? "unknown" : key, 1L, Long::sum); total++; }
    }

    private static final class QualityState {
        long accept, warning, review, reject;
        final Map<String, Long> reasonCounts = new LinkedHashMap<>();
        long replacementChars, controlChars, invalidSurrogate, htmlResidue, repeatedChars,
                repeatedSentences, repeatedParagraphs, brokenEncoding, malformedConversation,
                metadataOverhead, languageMismatch, requestedLanguageMismatch, extremelyShort,
                extremelyLong, truncated, metadataOnly, binary;
        void flag(String reason, int severity) {
            reasonCounts.merge(reason, 1L, Long::sum);
            if (severity >= 3) reject++;
            else if (severity == 2) review++;
            else warning++;
        }
    }

    public static JSONObject evaluateSpools(File trainSpool, File valSpool, JSONObject prepDiagnostics,
                                            long trainCount, long valCount, long rejectedPrep,
                                            long duplicates, DatasetSourceStats stats,
                                            List<String> failedSources, String requestedLanguage,
                                            String sourceType) {
        JSONObject report = baseReport();
        JSONArray recordDiagnostics = new JSONArray();
        long totalKnown = trainCount + valCount;
        int stride = (int) Math.max(1L, (totalKnown + SAMPLE_TARGET_RECORDS - 1) / SAMPLE_TARGET_RECORDS);
        QualityState q = new QualityState();
        Dist languages = new Dist();
        Dist contentClasses = new Dist();
        Dist formats = new Dist();
        Dist scripts = new Dist();
        Dist trainLanguages = new Dist();
        Dist valLanguages = new Dist();
        Dist trainContent = new Dist();
        Dist valContent = new Dist();
        Map<String, Long> docLengthBuckets = new LinkedHashMap<>();
        Map<String, Long> trainLengthBuckets = new LinkedHashMap<>();
        Map<String, Long> valLengthBuckets = new LinkedHashMap<>();
        Map<String, Long> sentenceBuckets = new LinkedHashMap<>();
        long totalRecords = 0, trainRecords = 0, valRecords = 0;
        long totalChars = 0, trainChars = 0, valChars = 0;
        long totalWords = 0, totalSentences = 0, totalSentenceWords = 0;
        long conversations = 0, documents = 0, codeDocuments = 0, proseDocuments = 0;
        long metadataStripped = 0;

        // Natural-language statistics accumulators over deterministic strided excerpts.
        Map<String, Integer> wordFreq = new HashMap<>();
        long sampleRecords = 0, sampleChars = 0, sampleWords = 0, sampleUnknownLang = 0;
        int[] charTrigramSketch = new int[SKETCH_BUCKETS];
        int[] wordBigramSketch = new int[SKETCH_BUCKETS];
        long charTrigramTotal = 0, wordBigramTotal = 0;
        long trainSampleLengths = 0, valSampleLengths = 0;
        NaturalStats ns = new NaturalStats();

        List<PartitionReader> readers = new ArrayList<>();
        readers.add(new PartitionReader("training", trainSpool));
        readers.add(new PartitionReader("validation", valSpool));
        long globalIndex = 0;
        for (PartitionReader pr : readers) {
            if (pr.file == null || !pr.file.isFile()) continue;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(pr.file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isBlank()) continue;
                    NormalizedSample sample;
                    try {
                        sample = StreamingTrainingData.parseLine(line, pr.partition + ".jsonl");
                    } catch (Exception ex) {
                        q.flag("unparseable_accepted_record", 3);
                        continue;
                    }
                    boolean isVal = "validation".equals(pr.partition);
                    totalRecords++;
                    if (isVal) { valRecords++; } else { trainRecords++; }
                    String text = sample.toFullText();
                    if (text == null) text = "";
                    String trimmed = text.trim();
                    int len = text.length();
                    totalChars += len;
                    if (isVal) valChars += len; else trainChars += len;
                    String lenBucket = lengthBucket(len);
                    docLengthBuckets.merge(lenBucket, 1L, Long::sum);
                    (isVal ? valLengthBuckets : trainLengthBuckets).merge(lenBucket, 1L, Long::sum);

                    int words = countWords(trimmed);
                    totalWords += words;
                    sentencesAccumulate(trimmed, sentenceBuckets);
                    for (int si = 0; si < countSentences(trimmed); si++) totalSentences++;
                    totalSentenceWords += countSentenceWords(trimmed);

                    String lang = str(sample.getMetadata().get("detectedLanguage"), sample.getLanguage());
                    String cls = str(sample.getMetadata().get(ContentClassifier.METADATA_KEY), ContentClassifier.UNKNOWN);
                    String fmt = str(sample.getMetadata().get("sourceFormat"), "unknown");
                    String script = str(sample.getMetadata().get("detectedScript"), "unknown");
                    languages.add(lang); contentClasses.add(cls); formats.add(fmt); scripts.add(script);
                    if (isVal) { valLanguages.add(lang); valContent.add(cls); }
                    else { trainLanguages.add(lang); trainContent.add(cls); }
                    if (cls.equals(ContentClassifier.CONVERSATION)
                            || sample.getType() == TrainingSampleType.CONVERSATION
                            || sample.getType() == TrainingSampleType.CHAT) conversations++;
                    else documents++;
                    if (cls.equals(ContentClassifier.SOURCE_CODE)) codeDocuments++;
                    if (cls.equals(ContentClassifier.NATURAL_LANGUAGE_PROSE)
                            || cls.equals(ContentClassifier.TECHNICAL_DOCUMENTATION)) proseDocuments++;
                    if (cls.equals(ContentClassifier.METADATA_ONLY)) q.metadataOnly++;

                    String declaredLang = sample.getLanguage();
                    String detectedLang = str(sample.getMetadata().get("detectedLanguage"), "");
                    double detectedConfidence = toDouble(sample.getMetadata().get("languageConfidence"), 0.0);
                    if (declaredLang != null && !declaredLang.isBlank() && !detectedLang.isBlank()
                            && !"unknown".equals(detectedLang) && detectedConfidence >= 0.55
                            && !declaredLang.equalsIgnoreCase(detectedLang)) {
                        q.languageMismatch++;
                    }
                    if (requestedLanguage != null && !requestedLanguage.isBlank()
                            && !detectedLang.isBlank() && !"unknown".equals(detectedLang)
                            && !requestedLanguage.equalsIgnoreCase(detectedLang)) {
                        q.requestedLanguageMismatch++;
                    }
                    List<String> recordFlags = new ArrayList<>();
                    int recordSeverity = inspectRecordQuality(sample, trimmed, q, recordFlags);
                    if (!recordFlags.isEmpty()) {
                        JSONObject rd = new JSONObject();
                        rd.put("recordIndex", totalRecords - 1);
                        rd.put("partition", isVal ? "validation" : "training");
                        rd.put("hash", sample.getHash());
                        rd.put("severity", recordSeverity);
                        rd.put("decision", recordSeverity >= 3 ? "REJECT" : recordSeverity == 2 ? "REVIEW" : "WARNING");
                        JSONArray reasonArr = new JSONArray();
                        for (String rf : recordFlags) reasonArr.put(rf);
                        rd.put("reasons", reasonArr);
                        rd.put("detectedLanguage", detectedLang);
                        if (declaredLang != null && !declaredLang.isBlank()) rd.put("declaredLanguage", declaredLang);
                        rd.put("contentClass", cls);
                        rd.put("length", len);
                        recordDiagnostics.put(rd);
                    }

                    if (globalIndex % stride == 0) {
                        sampleRecords++;
                        String excerpt = excerpt(trimmed, EXCERPT_CHARS);
                        sampleChars += excerpt.length();
                        if (isVal) valSampleLengths += len; else trainSampleLengths += len;
                        sampleNaturalStats(excerpt, wordFreq, charTrigramSketch, wordBigramSketch, ns);
                    }
                    globalIndex++;
                }
            } catch (Exception ex) {
                q.flag("partition_read_error:" + ex.getMessage(), 3);
            }
        }
        long sampleWordsFinal = ns.words;
        long repetitionSum = ns.repetitionSum;
        long repetitionCount = ns.repetitionCount;
        charTrigramTotal = ns.charTrigramTotal;
        wordBigramTotal = ns.wordBigramTotal;

        JSONObject contentQuality = new JSONObject();
        contentQuality.put("recordsEvaluated", totalRecords);
        contentQuality.put("decisions", new JSONObject()
                .put("ACCEPT", q.accept).put("WARNING", q.warning)
                .put("REVIEW", q.review).put("REJECT", q.reject));
        JSONObject reasons = new JSONObject();
        for (Map.Entry<String, Long> e : q.reasonCounts.entrySet()) reasons.put(e.getKey(), e.getValue());
        contentQuality.put("reasonCounts", reasons);
        contentQuality.put("severeIndicators", new JSONObject()
                .put("replacementChars", q.replacementChars)
                .put("controlChars", q.controlChars)
                .put("invalidSurrogate", q.invalidSurrogate)
                .put("binary", q.binary)
                .put("htmlResidue", q.htmlResidue)
                .put("repeatedCharacters", q.repeatedChars)
                .put("repeatedSentences", q.repeatedSentences)
                .put("repeatedParagraphs", q.repeatedParagraphs)
                .put("brokenEncoding", q.brokenEncoding)
                .put("malformedConversation", q.malformedConversation)
                .put("metadataOverhead", q.metadataOverhead)
                .put("languageMismatch", q.languageMismatch)
                .put("requestedLanguageMismatch", q.requestedLanguageMismatch)
                .put("extremelyShort", q.extremelyShort)
                .put("extremelyLong", q.extremelyLong)
                .put("truncated", q.truncated)
                .put("metadataOnly", q.metadataOnly));
        report.put("contentQuality", contentQuality);
        report.put("recordDiagnostics", recordDiagnostics);
        report.put("evaluatorVersion", DatasetQualification.QUALITY_POLICY_VERSION);

        report.put("acceptedRecords", totalRecords);
        report.put("preparationRejectedRecords", rejectedPrep);
        report.put("preparationDuplicateRecords", duplicates);
        report.put("languageDistribution", distJson(languages));
        report.put("contentDistribution", distJson(contentClasses));
        report.put("formatDistribution", distJson(formats));
        report.put("scriptDistribution", distJson(scripts));
        report.put("counts", new JSONObject()
                .put("trainRecords", trainRecords).put("validationRecords", valRecords)
                .put("conversationRecords", conversations).put("documentRecords", documents)
                .put("codeRecords", codeDocuments).put("proseOrTechnicalRecords", proseDocuments)
                .put("codeToProseRatio", proseDocuments == 0 ? codeDocuments : (double) codeDocuments / proseDocuments)
                .put("conversationToDocumentRatio", documents == 0 ? conversations : (double) conversations / documents));
        report.put("lengthDistribution", new JSONObject()
                .put("documentLengthBuckets", mapToJson(docLengthBuckets))
                .put("sentenceLengthBucketCounts", mapToJson(sentenceBuckets))
                .put("totalChars", totalChars).put("totalWords", totalWords)
                .put("meanSentenceWords", totalSentences == 0 ? 0.0 : (double) totalSentenceWords / totalSentences));

        JSONObject natural = new JSONObject();
        natural.put("method", "deterministic strided records with start/middle/end excerpts");
        natural.put("sampleTargetRecords", SAMPLE_TARGET_RECORDS);
        natural.put("sampleStride", stride);
        natural.put("sampleRecords", sampleRecords);
        natural.put("sampleCoverageFraction", totalRecords == 0 ? 0.0 : Math.min(1.0, (double) sampleRecords * stride / totalRecords));
        natural.put("sampleChars", sampleChars);
        natural.put("sampleWords", sampleWordsFinal);
        natural.put("vocabularySizeSampled", wordFreq.size());
        natural.put("typeTokenRatioSampled", sampleWordsFinal == 0 ? 0.0 : (double) wordFreq.size() / sampleWordsFinal);
        long hapax = 0;
        for (Integer v : wordFreq.values()) if (v != null && v == 1) hapax++;
        natural.put("hapaxLegomenaSampled", hapax);
        natural.put("hapaxRatioSampled", wordFreq.isEmpty() ? 0.0 : (double) hapax / wordFreq.size());
        natural.put("topTokenFrequencies", topTokens(wordFreq, 20));
        natural.put("tokenSequenceDiversityBigramSketch", wordBigramTotal == 0 ? 0.0 : (double) occupied(wordBigramSketch) / WORD_BIGRAM_BUCKETS);
        natural.put("charTrigramSketchOccupancy", charTrigramTotal == 0 ? 0.0 : (double) occupied(charTrigramSketch) / SKETCH_BUCKETS);
        natural.put("charTrigramSketchMaxConcentration", maxBucketFraction(charTrigramSketch, charTrigramTotal));
        natural.put("wordBigramSketchMaxConcentration", maxBucketFraction(wordBigramSketch, wordBigramTotal));
        natural.put("meanWithinDocumentTokenRepetition", repetitionCount == 0 ? 0.0 : (double) repetitionSum / repetitionCount);
        natural.put("note", "Sampled statistics do not by themselves prove that a model will learn language.");
        report.put("naturalLanguage", natural);

        JSONObject tv = new JSONObject();
        tv.put("trainRecords", trainRecords);
        tv.put("validationRecords", valRecords);
        tv.put("validationFraction", totalRecords == 0 ? 0.0 : (double) valRecords / totalRecords);
        tv.put("languageTotalVariationDistance", tvd(trainLanguages, valLanguages));
        tv.put("contentClassTotalVariationDistance", tvd(trainContent, valContent));
        tv.put("trainMeanCharsSampled", sampleRecords == 0 ? 0.0 : (double) (trainChars) / Math.max(1, trainRecords));
        tv.put("validationMeanCharsSampled", valRecords == 0 ? 0.0 : (double) valChars / Math.max(1, valRecords));
        tv.put("languageDistribution", new JSONObject()
                .put("train", distJson(trainLanguages)).put("validation", distJson(valLanguages)));
        tv.put("contentDistribution", new JSONObject()
                .put("train", distJson(trainContent)).put("validation", distJson(valContent)));
        tv.put("lengthBuckets", new JSONObject()
                .put("train", mapToJson(trainLengthBuckets)).put("validation", mapToJson(valLengthBuckets)));
        report.put("trainValidation", tv);

        JSONObject leakage = new JSONObject();
        JSONObject leaked = prepDiagnostics != null ? prepDiagnostics.optJSONObject("leakageReport") : null;
        boolean leakageVerified = leaked != null && leaked.optBoolean("verified", false)
                && leaked.optJSONObject("verification") != null
                && leaked.optJSONObject("verification").optLong("crossPartitionGroupOverlap", -1) == 0;
        leakage.put("verified", leakageVerified);
        leakage.put("crossPartitionGroupOverlap", leaked != null && leaked.optJSONObject("verification") != null
                ? leaked.optJSONObject("verification").optLong("crossPartitionGroupOverlap", -1) : -1);
        leakage.put("source", leaked != null ? leaked.optString("schemaVersion", "") : "missing");
        leakage.put("duplicateConcentration", rejectedPrep + duplicates + totalRecords == 0 ? 0.0
                : (double) duplicates / (rejectedPrep + duplicates + totalRecords));
        report.put("leakage", leakage);

        JSONObject tokenizer = new JSONObject();
        tokenizer.put("status", "NOT_EVALUATED");
        tokenizer.put("reason", "Tokenizer compatibility is evaluated against the selected tokenizer before Forge training admission.");
        report.put("tokenizerCompatibility", tokenizer);

        JSONArray warnings = new JSONArray();
        JSONObject semantic = prepDiagnostics != null ? prepDiagnostics.optJSONObject("semanticSimilarity") : null;
        if (semantic != null) {
            report.put("semanticSimilarity", new JSONObject(semantic.toString()));
            if ("UNAVAILABLE".equals(semantic.optString("status"))) {
                warnings.put("SEMANTIC_SIMILARITY_UNAVAILABLE: " + semantic.optString("reason", "unavailable"));
            }
        } else {
            report.put("semanticSimilarity", new JSONObject().put("status", "NOT_RUN")
                    .put("reason", "semantic similarity stage diagnostics absent"));
        }
        if (prepDiagnostics != null) {
            JSONArray pw = prepDiagnostics.optJSONArray("warnings");
            if (pw != null) for (int i = 0; i < pw.length(); i++) warnings.put("PREPARATION: " + pw.optString(i));
            long extWarnings = prepDiagnostics.optLong("extractionWarningsTotal", 0);
            // Extraction limitations are recorded as diagnostics, not dataset blockers.
            report.put("extractionWarningsTotal", extWarnings);
            report.put("recordsRepairedDuringPreparation", prepDiagnostics.optLong("recordsRepaired", 0));
        }
        if (!leakageVerified) warnings.put("LEAKAGE_UNVERIFIED: leakage report missing or not verified");
        if (valRecords == 0 && trainRecords > 0) warnings.put("VALIDATION_EMPTY: validation partition contains no records");
        else if (totalRecords > 0 && (double) valRecords / totalRecords < 0.005) {
            warnings.put("VALIDATION_SMALL: validation partition fraction below 0.5%");
        }
        double langTvd = televisionDistanceSafe(trainLanguages, valLanguages);
        double classTvd = televisionDistanceSafe(trainContent, valContent);
        if (valRecords > 0 && trainRecords > 0 && (langTvd > 0.5 || classTvd > 0.5)) {
            warnings.put("TRAIN_VALIDATION_DISTRIBUTION_DIVERGENCE: languageTVD="
                    + round(langTvd) + ", contentTVD=" + round(classTvd));
        }
        if (failedSources != null && !failedSources.isEmpty()) {
            warnings.put("FAILED_SOURCES: " + failedSources.size() + " source(s) failed/unsupported during preparation");
        }
        if (q.requestedLanguageMismatch > 0 && totalRecords > 0
                && (double) q.requestedLanguageMismatch / totalRecords > 0.25) {
            warnings.put("LANGUAGE_MISMATCH: " + q.requestedLanguageMismatch + " record(s) differ from requested language '"
                    + requestedLanguage + "'");
        }
        if (q.languageMismatch > 0) {
            warnings.put("LANGUAGE_DECLARATION_MISMATCH: " + q.languageMismatch
                    + " record(s) have declared language differing from detected language");
        }
        // Isolated defective records are reported in contentQuality decisions/reasons and
        // recordDiagnostics, but only a material share of warnings/review records is escalated
        // into dataset-level warning/block categories. This prevents a handful of defective
        // records from invalidating an otherwise useful dataset.
        double warningShare = totalRecords == 0 ? 0.0 : (double) q.warning / totalRecords;
        double reviewShare = totalRecords == 0 ? 0.0 : (double) q.review / totalRecords;
        boolean materialWarning = q.warning > 0 && (warningShare > 0.05 || q.warning >= 25);
        boolean materialReview = q.review > 0 && reviewShare > 0.05;
        boolean materialReject = q.reject > 0 && (double) q.reject / Math.max(1, totalRecords) > 0.05;
        if (materialWarning) warnings.put("QUALITY_WARNING_RECORDS: " + q.warning + " record(s) have minor content warnings");
        if (materialReview) warnings.put("REVIEW_RECORDS: " + q.review + " record(s) flagged for review");
        if (materialReject) warnings.put("REJECT_RECORDS: " + q.reject + " record(s) exhibit severe quality defects");
        boolean materialMetadata = q.metadataOverhead > 0 && (double) q.metadataOverhead / Math.max(1, totalRecords) > 0.05;
        if (materialMetadata) warnings.put("METADATA_OVERHEAD: " + q.metadataOverhead + " record(s)");
        boolean materialMetadataOnly = q.metadataOnly > 0 && (double) q.metadataOnly / Math.max(1, totalRecords) > 0.05;
        if (materialMetadataOnly) warnings.put("METADATA_ONLY: " + q.metadataOnly + " metadata-only record(s)");
        report.put("isolatedRecordFindings", new JSONObject()
                .put("warningRecords", q.warning)
                .put("reviewRecords", q.review)
                .put("rejectRecords", q.reject)
                .put("warningShare", round(warningShare))
                .put("reviewShare", round(reviewShare)));
        warnings.put("TOKENIZER_NOT_EVALUATED: tokenizer compatibility has not been evaluated yet");
        report.put("warnings", warnings);
        report.put("warningDetails", buildWarningDetails(warnings));
        JSONArray diagnosticLimitations = new JSONArray();
        if (prepDiagnostics != null && prepDiagnostics.optJSONArray("diagnosticLimitations") != null) {
            diagnosticLimitations = prepDiagnostics.optJSONArray("diagnosticLimitations");
        }
        report.put("diagnosticLimitations", diagnosticLimitations);
        report.put("unsupportedContent", new JSONObject()
                .put("failedSources", new JSONArray(failedSources == null ? List.of() : failedSources))
                .put("preparationWarnings", prepDiagnostics != null && prepDiagnostics.optJSONArray("warnings") != null
                        ? prepDiagnostics.optJSONArray("warnings") : new JSONArray()));
        if (sourceType != null) report.put("sourceType", sourceType);
        rebuildVerdict(report);
        return report;
    }

    private static final int WORD_BIGRAM_BUCKETS = SKETCH_BUCKETS;
    private static final class NaturalStats {
        long words, repetitionSum, repetitionCount, charTrigramTotal, wordBigramTotal;
    }

    private static void sampleNaturalStats(String excerpt, Map<String, Integer> wordFreq,
                                           int[] charSketch, int[] wordSketch, NaturalStats ns) {
        List<String> toks = tokenizeWords(excerpt);
        int n = toks.size();
        ns.words += n;
        Map<String, Integer> local = new HashMap<>();
        for (String t : toks) {
            wordFreq.merge(t, 1, Integer::sum);
            local.merge(t, 1, Integer::sum);
        }
        ns.repetitionSum += n == 0 ? 0 : (n - local.size());
        ns.repetitionCount += 1;
        for (int i = 0; i + 1 < n; i++) {
            long h = hash64(toks.get(i) + "\u0001" + toks.get(i + 1));
            wordSketch[(int) (h & (SKETCH_BUCKETS - 1))]++;
            ns.wordBigramTotal++;
        }
        String compact = excerpt.toLowerCase(Locale.ROOT);
        for (int i = 0; i + 2 < compact.length(); i++) {
            long h = hash64(compact.substring(i, i + 3));
            charSketch[(int) (h & (SKETCH_BUCKETS - 1))]++;
            ns.charTrigramTotal++;
        }
    }

    private static int inspectRecordQuality(NormalizedSample sample, String text, QualityState q, List<String> flags) {
        int severity = 0;
        int len = text.length();
        if (text.trim().isEmpty()) {
            flags.add("empty_or_near_empty"); severity = Math.max(severity, 3); q.extremelyShort++;
        } else if (len < 20 || countWords(text) < 3) {
            // Short conversational turns and concise answers are legitimate content; only
            // genuinely empty records are severe. Count for diagnostics without flagging.
            q.extremelyShort++;
        }
        int replacement = 0, control = 0, invalidSurrogate = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\uFFFD') replacement++;
            else if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') control++;
            else if (Character.isHighSurrogate(c) && (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1)))) invalidSurrogate++;
            else if (c == '\0') control++;
        }
        if (replacement > 0) q.replacementChars++;
        if (control > 0) q.controlChars++;
        if (invalidSurrogate > 0) q.invalidSurrogate++;
        if ((replacement + control) * 100 > Math.max(1, len) * 2 || invalidSurrogate > 0) {
            flags.add("corrupted_or_binary_text"); severity = Math.max(severity, 3); q.binary++;
        } else if (replacement > 0 || control > 0) {
            // Source corruption can be a real data defect. Up to ~1% is a warning;
            // more than 1% is review-worthy; over 2% is severe (handled above).
            boolean minor = (replacement + control) * 1000L <= Math.max(1L, (long) len) * 10L;
            flags.add("minor_control_or_replacement_chars"); severity = Math.max(severity, minor ? 1 : 2);
        }
        if (longestRepeatRun(text) > Math.max(40, Math.min(2000, len / 2)) && len > 40) {
            flags.add("repeated_characters"); severity = Math.max(severity, 2); q.repeatedChars++;
        }
        Object classObj = sample.getMetadata().get(ContentClassifier.METADATA_KEY);
        String contentClass = classObj == null ? ContentClassifier.UNKNOWN : String.valueOf(classObj);
        boolean conversational = ContentClassifier.CONVERSATION.equals(contentClass)
                || sample.getType() == TrainingSampleType.CONVERSATION
                || sample.getType() == TrainingSampleType.CHAT;
        if (hasRepeatedSentences(text)) {
            // Instruction-following conversations legitimately quote/rewrite source text;
            // only flag degenerate repetition where nearly all content is identical.
            if (!conversational || isDegenerateRepetition(text)) {
                flags.add("repeated_sentences_or_paragraphs"); severity = Math.max(severity, 2); q.repeatedSentences++;
            }
        }
        if (hasRepeatedParagraphs(text)) {
            if (!conversational || isDegenerateRepetition(text)) {
                flags.add("repeated_paragraphs"); severity = Math.max(severity, 2); q.repeatedParagraphs++;
            }
        }
        String lower = text.toLowerCase(Locale.ROOT);
        int html = countOccurrences(lower, "<div") + countOccurrences(lower, "<span") + countOccurrences(lower, "</p>")
                + countOccurrences(lower, "&nbsp;") + countOccurrences(lower, "javascript:");
        // Code/JSX/HTML examples inside conversations or code documents are legitimate content,
        // not extraction residue.
        boolean codeLikeContext = ContentClassifier.CONVERSATION.equals(contentClass)
                || ContentClassifier.SOURCE_CODE.equals(contentClass)
                || ContentClassifier.CONFIGURATION.equals(contentClass)
                || ContentClassifier.STRUCTURED_TABLE.equals(contentClass)
                || ContentClassifier.TECHNICAL_DOCUMENTATION.equals(contentClass);
        if (html >= 2 && !codeLikeContext) {
            boolean markupExample = text.indexOf('`') >= 0 || text.contains("&lt;")
                    || lower.contains("example") || lower.contains("markup");
            flags.add("html_residue"); severity = Math.max(severity, markupExample ? 1 : 2); q.htmlResidue++;
        }
        int mojibake = countMojibakeSequences(text);
        if (mojibake >= 2) { flags.add("broken_encoding"); severity = Math.max(severity, 2); q.brokenEncoding++; }
        if (len > 200_000) { q.extremelyLong++; } // diagnostic count only; long useful documents are preserved
        String meta = String.valueOf(sample.getMetadata());
        if (meta.length() > Math.max(2048, len * 2)) { flags.add("metadata_overhead"); severity = Math.max(severity, 1); q.metadataOverhead++; }
        if (sample.getType() == TrainingSampleType.CONVERSATION || sample.getType() == TrainingSampleType.CHAT) {
            List<?> msgs = sample.getConversationMessages() != null && !sample.getConversationMessages().isEmpty()
                    ? sample.getConversationMessages()
                    : (sample.getMessages() != null ? sample.getMessages() : List.of());
            if (msgs.isEmpty()) {
                flags.add("malformed_conversation"); severity = Math.max(severity, 2); q.malformedConversation++;
            } else {
                for (Object m : msgs) {
                    if (m instanceof NormalizedMessage nm && (nm.getText() == null || nm.getText().trim().isEmpty())) {
                        flags.add("malformed_conversation"); severity = Math.max(severity, 2); q.malformedConversation++;
                        break;
                    }
                }
            }
        }
        if (ContentClassifier.METADATA_ONLY.equals(sample.getMetadata().get(ContentClassifier.METADATA_KEY))) {
            flags.add("metadata_only_record"); severity = Math.max(severity, 1);
        }
        // Bracket imbalance is only weak evidence of truncation in plain prose.
        // Technical/mathematical documents legitimately contain asymmetric notation
        // (LaTeX, intervals, code snippets, matrices), so do not classify those as
        // possible truncation.
        boolean mathOrCodeText = ContentClassifier.TECHNICAL_DOCUMENTATION.equals(contentClass)
                || text.indexOf('$') >= 0 || text.indexOf('`') >= 0 || text.indexOf('\\') >= 0
                || text.indexOf('=') >= 0 || text.indexOf('^') >= 0 || text.indexOf('_') >= 0
                || text.indexOf('|') >= 0 || text.indexOf('∫') >= 0 || text.indexOf('∑') >= 0
                || text.indexOf('√') >= 0 || text.indexOf('π') >= 0
                || text.indexOf('≤') >= 0 || text.indexOf('≥') >= 0;
        if (!codeLikeContext && !mathOrCodeText && len > 120 && hasMeaningfulBracketImbalance(text)) {
            flags.add("unbalanced_brackets_possible_truncation"); severity = Math.max(severity, 1); q.truncated++;
        }
        if (flags.isEmpty()) {
            q.accept++;
            return 0;
        }
        for (String f : flags) q.reasonCounts.merge(f, 1L, Long::sum);
        if (severity >= 3) q.reject++;
        else if (severity == 2) q.review++;
        else q.warning++;
        return severity;
    }

    /** Counts only real mojibake byte-sequence patterns; standalone Â/Ã accents in
     * mathematical notation (e.g. operator Â, unit vectors) are not broken encoding. */
    private static int countMojibakeSequences(String text) {
        if (text == null || text.isEmpty()) return 0;
        int count = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == 'Ã' && i + 1 < len && text.charAt(i + 1) >= 0x80 && text.charAt(i + 1) <= 0xBF) {
                count++; i++;
            } else if (c == 'Â' && i + 1 < len && text.charAt(i + 1) >= 0x80 && text.charAt(i + 1) <= 0xBF) {
                count++; i++;
            } else if (c == 'â' && i + 1 < len && text.charAt(i + 1) == '€') {
                count++; i++;
            } else if (c == 'ï' && i + 2 < len && text.charAt(i + 1) == '¿' && text.charAt(i + 2) == '½') {
                count++; i += 2;
            }
        }
        return count;
    }

    private static int countWords(String s) {
        if (s == null || s.isBlank()) return 0;
        int c = 0; boolean in = false;
        for (int i = 0; i < s.length(); i++) {
            boolean ws = Character.isWhitespace(s.charAt(i));
            if (!ws && !in) { c++; in = true; } else if (ws) in = false;
        }
        return c;
    }

    private static int countSentences(String s) {
        if (s == null || s.isBlank()) return 0;
        int c = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '.' || ch == '!' || ch == '?') c++;
        }
        return Math.max(1, c);
    }

    private static int countSentenceWords(String s) {
        return countWords(s);
    }

    private static void sentencesAccumulate(String text, Map<String, Long> buckets) {
        for (String part : text.split("[.!?]+")) {
            int w = countWords(part);
            if (w <= 0) continue;
            String b = w <= 5 ? "1-5" : w <= 12 ? "6-12" : w <= 25 ? "13-25" : w <= 50 ? "26-50" : "50+";
            buckets.merge(b, 1L, Long::sum);
        }
    }

    private static String lengthBucket(long chars) {
        if (chars < 32) return "0-31";
        if (chars < 128) return "32-127";
        if (chars < 512) return "128-511";
        if (chars < 2048) return "512-2047";
        if (chars < 8192) return "2048-8191";
        if (chars < 32768) return "8192-32767";
        if (chars < 131072) return "32768-131071";
        return "131072+";
    }

    private static String excerpt(String text, int budget) {
        if (text.length() <= budget) return text;
        int part = Math.max(1, budget / 3);
        String head = text.substring(0, part);
        int mid = Math.max(0, text.length() / 2 - part / 2);
        String middle = text.substring(Math.min(text.length(), mid), Math.min(text.length(), mid + part));
        String tail = text.substring(Math.max(0, text.length() - part));
        return head + "\n" + middle + "\n" + tail;
    }

    private static List<String> tokenizeWords(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '\'') sb.append(Character.toLowerCase(c));
            else if (sb.length() > 0) { out.add(sb.toString()); sb.setLength(0); }
        }
        if (sb.length() > 0) out.add(sb.toString());
        return out;
    }

    private static long hash64(String s) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        return h;
    }

    private static int occupied(long[] sketch) {
        int c = 0;
        for (long v : sketch) if (v != 0) c++;
        return c;
    }

    private static int occupied(int[] sketch) {
        int c = 0;
        for (int v : sketch) if (v != 0) c++;
        return c;
    }

    private static double maxBucketFraction(long[] sketch, long total) {
        if (total == 0) return 0;
        long max = 0;
        for (long v : sketch) if (v > max) max = v;
        return (double) max / total;
    }

    private static double maxBucketFraction(int[] sketch, long total) {
        if (total == 0) return 0;
        int max = 0;
        for (int v : sketch) if (v > max) max = v;
        return (double) max / total;
    }

    private static JSONArray topTokens(Map<String, Integer> freq, int n) {
        List<Map.Entry<String, Integer>> list = new ArrayList<>(freq.entrySet());
        list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        JSONArray arr = new JSONArray();
        for (int i = 0; i < Math.min(n, list.size()); i++) {
            arr.put(new JSONObject().put("token", list.get(i).getKey()).put("count", list.get(i).getValue()));
        }
        return arr;
    }

    private static long longestRepeatRun(String text) {
        long best = 0; int run = 1;
        for (int i = 1; i < text.length(); i++) {
            if (text.charAt(i) == text.charAt(i - 1)) { run++; if (run > best) best = run; }
            else run = 1;
        }
        return best;
    }

    private static boolean hasRepeatedSentences(String text) {
        String[] parts = text.split("[.!?]+\\s+|\\r?\\n{2,}");
        if (parts.length < 4) return false;
        Map<String, Integer> counts = new HashMap<>();
        int total = 0;
        for (String p : parts) {
            String t = p.trim().toLowerCase(Locale.ROOT);
            if (t.length() < 15) continue;
            total++;
            counts.merge(t, 1, Integer::sum);
        }
        if (total < 4) return false;
        int repeats = 0, maxCount = 0;
        for (Integer c : counts.values()) {
            if (c >= 2) repeats += c;
            if (c > maxCount) maxCount = c;
        }
        // Creative writing, songs and poems legitimately repeat choruses/refrains.
        // Flag only degenerate repetition that dominates the document.
        return repeats >= Math.max(4, (int) Math.ceil(total * 0.70))
                || (maxCount >= 4 && repeats >= (int) Math.ceil(total * 0.55));
    }

    private static boolean hasRepeatedParagraphs(String text) {
        String[] parts = text.split("\\r?\\n\\s*\\r?\\n");
        if (parts.length < 3) return false;
        Map<String, Integer> counts = new HashMap<>();
        int total = 0;
        for (String p : parts) {
            String t = p.trim().toLowerCase(Locale.ROOT);
            if (t.length() < 25) continue;
            total++;
            counts.merge(t, 1, Integer::sum);
        }
        if (total < 3) return false;
        int repeats = 0, maxCount = 0;
        for (Integer c : counts.values()) {
            if (c >= 2) repeats += c;
            if (c > maxCount) maxCount = c;
        }
        return (repeats >= (int) Math.ceil(total * 0.70) && maxCount >= 2)
                || (maxCount >= 4 && repeats >= (int) Math.ceil(total * 0.55));
    }

    private static boolean isDegenerateRepetition(String text) {
        String[] parts = text.split("[.!?]+\\s+|\\r?\\n{2,}");
        if (parts.length < 4) return false;
        Map<String, Integer> counts = new HashMap<>();
        int total = 0, max = 0;
        for (String p : parts) {
            String t = p.trim().toLowerCase(Locale.ROOT);
            if (t.length() < 15) continue;
            total++;
            int c = counts.merge(t, 1, Integer::sum);
            if (c > max) max = c;
        }
        return total >= 4 && max >= 6 && counts.size() * 5 <= total;
    }

    private static boolean hasMeaningfulBracketImbalance(String text) {
        // Remove numbered/lettered list markers only at line starts: "1)", "2.", "A)"
        // are punctuation, not unmatched grouping brackets. Do not treat parenthetical
        // tokens such as "(call them X)" as list markers.
        String sanitized = text.replaceAll("(?m)^\\s*(?:\\d{1,4}|[A-Za-z])[.)](?=\\s|$)", " ");
        int balanced = imbalance(sanitized, '{', '}') + imbalance(sanitized, '(', ')');
        if (balanced <= 0) return false;
        // Prose commonly includes unmatched math/emoticon parentheses; only flag when
        // imbalance is more than a single stray symbol in a very long document.
        int opens = 0, closes = 0;
        for (int i = 0; i < sanitized.length(); i++) {
            char c = sanitized.charAt(i);
            if (c == '(' || c == '{') opens++;
            else if (c == ')' || c == '}') closes++;
        }
        return balanced >= 2 && balanced * 20 >= Math.max(1, Math.min(opens, closes));
    }

    private static int countOccurrences(String text, String needle) {
        int c = 0, idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) { c++; idx += needle.length(); }
        return c;
    }

    private static int imbalance(String text, char open, char close) {
        int depth = 0, bad = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == open) depth++;
            else if (c == close) { if (depth == 0) bad++; else depth--; }
        }
        return Math.abs(depth) + bad;
    }

    private static double toDouble(Object obj, double fallback) {
        if (obj instanceof Number n) return n.doubleValue();
        if (obj != null) {
            try { return Double.parseDouble(String.valueOf(obj)); } catch (Exception ignored) {}
        }
        return fallback;
    }

    private static String str(Object obj, String fallback) {
        if (obj == null) return fallback == null ? "" : fallback;
        String s = String.valueOf(obj);
        return s.isBlank() ? (fallback == null ? s : fallback) : s;
    }

    private static JSONObject distJson(Dist d) {
        JSONObject o = new JSONObject();
        for (Map.Entry<String, Long> e : d.counts.entrySet()) o.put(e.getKey(), e.getValue());
        return o;
    }

    private static JSONObject mapToJson(Map<String, Long> map) {
        JSONObject o = new JSONObject();
        for (Map.Entry<String, Long> e : map.entrySet()) o.put(e.getKey(), e.getValue());
        return o;
    }

    private static double tvd(Dist a, Dist b) {
        if (a.total == 0 || b.total == 0) return 1.0;
        Set<String> keys = new HashSet<>();
        keys.addAll(a.counts.keySet()); keys.addAll(b.counts.keySet());
        double sum = 0;
        for (String k : keys) {
            double pa = (double) a.counts.getOrDefault(k, 0L) / a.total;
            double pb = (double) b.counts.getOrDefault(k, 0L) / b.total;
            sum += Math.abs(pa - pb);
        }
        return sum / 2.0;
    }

    private static double televisionDistanceSafe(Dist a, Dist b) {
        if (a.total == 0 && b.total == 0) return 0.0;
        if (a.total == 0 || b.total == 0) return 1.0;
        return tvd(a, b);
    }

    private static double round(double d) {
        return Math.round(d * 10000.0) / 10000.0;
    }

    private static JSONObject baseReport() {
        JSONObject r = new JSONObject();
        r.put("schemaVersion", DatasetQualification.SCHEMA_VERSION);
        r.put("preparationVersion", DatasetQualification.PREPARATION_VERSION);
        r.put("qualityPolicyVersion", DatasetQualification.QUALITY_POLICY_VERSION);
        r.put("generatedAt", java.time.Instant.now().toString());
        r.put("verdict", Verdict.NOT_EVALUATED.name());
        return r;
    }

    public static JSONObject finalizeReport(JSONObject report, String fingerprint) {
        if (report == null) return report;
        if (fingerprint != null) report.put("datasetFingerprint", fingerprint);
        rebuildVerdict(report);
        return report;
    }

    @SuppressWarnings("unchecked")
    public static void rebuildVerdict(JSONObject report) {
        List<String> reasons = new ArrayList<>();
        JSONObject cq = report.optJSONObject("contentQuality");
        JSONObject decisions = cq != null ? cq.optJSONObject("decisions") : null;
        long total = report.optLong("acceptedRecords", 0);
        long accept = decisions != null ? decisions.optLong("ACCEPT", 0) : 0;
        long warning = decisions != null ? decisions.optLong("WARNING", 0) : 0;
        long review = decisions != null ? decisions.optLong("REVIEW", 0) : 0;
        long reject = decisions != null ? decisions.optLong("REJECT", 0) : 0;
        double rejectRatio = total == 0 ? 1.0 : (double) reject / total;
        double reviewRatio = total == 0 ? 1.0 : (double) review / total;
        JSONObject leakage = report.optJSONObject("leakage");
        boolean leakageOk = leakage != null && leakage.optBoolean("verified", false)
                && leakage.optLong("crossPartitionGroupOverlap", -1) == 0;
        JSONObject sem = report.optJSONObject("semanticSimilarity");
        boolean semanticLeak = sem != null && "COMPLETED".equals(sem.optString("status"))
                && sem.optBoolean("semanticGroupingRequired", false)
                && !sem.optBoolean("repartitioned", false);
        Verdict verdict;
        if (semanticLeak) {
            verdict = Verdict.REJECTED; reasons.add("semantic candidates required grouping but were not made partition-atomic");
        } else if (total <= 0) {
            verdict = Verdict.REJECTED; reasons.add("no accepted records");
        } else if (!leakageOk) {
            verdict = Verdict.REJECTED; reasons.add("leakage verification missing or failed");
        } else if (rejectRatio > 0.05) {
            verdict = Verdict.REJECTED; reasons.add("severe content-quality rejection ratio " + round(rejectRatio));
        } else if (reviewRatio > 0.30) {
            verdict = Verdict.REQUIRES_REVIEW; reasons.add("content-quality review ratio " + round(reviewRatio));
        } else if (hasAnyWarning(report)) {
            verdict = Verdict.QUALIFIED_WITH_WARNINGS;
        } else {
            verdict = Verdict.QUALIFIED;
        }
        if (verdict == Verdict.QUALIFIED && hasAnyWarning(report)) {
            verdict = Verdict.QUALIFIED_WITH_WARNINGS;
        }
        JSONObject tok = report.optJSONObject("tokenizerCompatibility");
        if (tok == null || "NOT_EVALUATED".equals(tok.optString("status", "NOT_EVALUATED"))) {
            if (verdict == Verdict.QUALIFIED) verdict = Verdict.QUALIFIED_WITH_WARNINGS;
            reasons.add("tokenizer compatibility not evaluated");
        } else if ("EVALUATED".equals(tok.optString("status")) && !tok.optBoolean("suitable", true)) {
            if (verdict == Verdict.QUALIFIED) verdict = Verdict.QUALIFIED_WITH_WARNINGS;
            reasons.add("tokenizer suitability issues reported");
        }
        report.put("verdict", verdict.name());
        JSONArray arr = new JSONArray();
        for (String r : reasons) arr.put(r);
        report.put("qualificationReasons", arr);
    }

    private static JSONArray buildWarningDetails(JSONArray warnings) {
        JSONArray details = new JSONArray();
        if (warnings == null) return details;
        for (int wi = 0; wi < warnings.length(); wi++) {
            String w = warnings.optString(wi);
            String code = DatasetQualification.warningCode(w);
            int colon = w.indexOf(':');
            String message = colon >= 0 ? w.substring(colon + 1).trim() : w;
            JSONObject detail = new JSONObject();
            detail.put("code", code);
            detail.put("category", DatasetQualification.warningCategory(code));
            detail.put("severity", DatasetQualification.warningSeverity(code));
            detail.put("provenance", "DatasetQualificationEvaluator");
            detail.put("message", message);
            detail.put("warning", w);
            details.put(detail);
        }
        return details;
    }

    private static boolean hasAnyWarning(JSONObject report) {
        JSONArray w = report.optJSONArray("warnings");
        return w != null && w.length() > 0;
    }

    /**
     * Evaluates the selected tokenizer against the canonical artifact and atomically updates
     * the artifact qualification report (and tokenizer identity) without touching data entries.
     */
    public static JSONObject evaluateTokenizerAndUpdateArtifact(File artifactFile, Tokenizer tokenizer,
                                                                String tokenizerType, String tokenizerVersion,
                                                                List<String> specialTokens, int seqLen) throws Exception {
        EvoDatasetArtifact artifact = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        JSONObject report = artifact.getQualificationReport();
        if (report == null) {
            return null; // missing qualification report must never be fabricated as qualified by admission
        }
        JSONObject tok = evaluateTokenizer(artifactFile, tokenizer, seqLen);
        report.put("tokenizerCompatibility", tok);
        // Refresh tokenizer warning entries while preserving other warnings.
        JSONArray oldWarn = report.optJSONArray("warnings");
        JSONArray newWarn = new JSONArray();
        if (oldWarn != null) {
            for (int i = 0; i < oldWarn.length(); i++) {
                String w = oldWarn.optString(i);
                if (!w.startsWith("TOKENIZER_")) newWarn.put(w);
            }
        }
        if ("NOT_EVALUATED".equals(tok.optString("status"))) {
            newWarn.put("TOKENIZER_NOT_EVALUATED: " + tok.optString("reason", "tokenizer not evaluated"));
        } else if (!tok.optBoolean("suitable", true)) {
            newWarn.put("TOKENIZER_SUITABILITY: " + tok.optString("suitabilityReason", "tokenizer suitability issues"));
        }
        report.put("warnings", newWarn);
        report.put("warningDetails", buildWarningDetails(newWarn));
        String fp = artifact.getDatasetFingerprint();
        if (fp != null) report.put("datasetFingerprint", fp);
        rebuildVerdict(report);
        artifact.rewriteMetadataWithTokenizerIdentityAndQualification(
                tokenizerType, tokenizerVersion, tokenizer != null ? tokenizer.getVocabSize() : 0,
                specialTokens, report);
        return report;
    }

    public static JSONObject evaluateTokenizer(File artifactFile, Tokenizer tokenizer, int seqLen) throws Exception {
        JSONObject tok = new JSONObject();
        if (tokenizer == null) {
            tok.put("status", "NOT_EVALUATED");
            tok.put("reason", "no tokenizer supplied");
            return tok;
        }
        tok.put("status", "EVALUATED");
        tok.put("tokenizerType", tokenizer.getClass().getSimpleName());
        tok.put("vocabSize", tokenizer.getVocabSize());
        if (tokenizer instanceof SimpleBPETokenizer bpe) {
            tok.put("realVocabSize", bpe.getRealVocabSize());
            tok.put("paddingTokenCount", bpe.getPaddingTokenCount());
        }
        int sampleTarget = Math.max(1, Integer.getInteger("evolution.dataset.qualification.tokenizerSampleRecords", 200));
        long totalKnown = 0;
        try {
            totalKnown = new StreamingNormalizedData(artifactFile, "data.jsonl", "val_data.jsonl").countRecords();
        } catch (Exception ignored) {}
        int stride = (int) Math.max(1L, (totalKnown + sampleTarget - 1) / sampleTarget);
        long sampled = 0, totalTokens = 0, totalChars = 0, totalBytes = 0, totalWords = 0;
        long emptyTokenized = 0, unknownTokens = 0, truncated = 0;
        long minTokens = Long.MAX_VALUE, maxTokens = 0;
        Map<String, Long> seqBuckets = new LinkedHashMap<>();
        Set<Integer> usedTokenIds = new HashSet<>();
        Map<Integer, Long> tokenFreq = new HashMap<>();
        Map<String, JSONObject> perLang = new LinkedHashMap<>();
        boolean unkKnown = tokenizer instanceof SimpleBPETokenizer;
        int unkId = unkKnown ? ((SimpleBPETokenizer) tokenizer).getUnkTokenId() : -1;
        long index = 0;
        Iterable<NormalizedSample> stream = new StreamingNormalizedData(artifactFile, "data.jsonl", "val_data.jsonl");
        for (NormalizedSample s : stream) {
            if (index++ % stride != 0) continue;
            sampled++;
            String text = s.toFullText();
            if (text == null) text = "";
            totalChars += text.length();
            totalBytes += text.getBytes(StandardCharsets.UTF_8).length;
            totalWords += countWords(text);
            String tokenizerText = excerpt(text, EXCERPT_CHARS);
            List<Integer> ids = tokenizer.encode(tokenizerText);
            int count = ids == null ? 0 : ids.size();
            if (count == 0) emptyTokenized++;
            totalTokens += count;
            minTokens = Math.min(minTokens, count);
            maxTokens = Math.max(maxTokens, count);
            if (seqLen > 0 && count > seqLen) truncated++;
            String bucket = count == 0 ? "0" : count <= 32 ? "1-32" : count <= 128 ? "33-128"
                    : count <= 512 ? "129-512" : count <= 2048 ? "513-2048" : "2048+";
            seqBuckets.merge(bucket, 1L, Long::sum);
            for (Integer id : ids) {
                usedTokenIds.add(id);
                tokenFreq.merge(id, 1L, Long::sum);
                if (unkKnown && id != null && id == unkId) unknownTokens++;
            }
            String lang = str(s.getMetadata().get("detectedLanguage"), "unknown");
            JSONObject l = perLang.computeIfAbsent(lang, k -> new JSONObject()
                    .put("documents", 0).put("tokens", 0).put("chars", 0).put("unknownTokens", 0));
            l.put("documents", l.optLong("documents") + 1);
            l.put("tokens", l.optLong("tokens") + count);
            l.put("chars", l.optLong("chars") + text.length());
            if (unkKnown) l.put("unknownTokens", l.optLong("unknownTokens") + countUnk(ids, unkId));
        }
        tok.put("sampleTargetRecords", sampleTarget);
        tok.put("sampleStride", stride);
        tok.put("sampledExcerptChars", EXCERPT_CHARS);
        tok.put("note", "Tokenization diagnostics use deterministic head/middle/tail excerpts of sampled records; full records are not truncated in the artifact.");
        tok.put("sampledDocuments", sampled);
        tok.put("sampledChars", totalChars);
        tok.put("sampledBytes", totalBytes);
        tok.put("totalTokens", totalTokens);
        tok.put("emptyTokenizedRecords", emptyTokenized);
        tok.put("emptyTokenizedRate", sampled == 0 ? 0.0 : round((double) emptyTokenized / sampled));
        tok.put("averageTokensPerDocument", sampled == 0 ? 0.0 : round((double) totalTokens / sampled));
        tok.put("minTokensPerDocument", sampled == 0 ? 0 : minTokens);
        tok.put("maxTokensPerDocument", sampled == 0 ? 0 : maxTokens);
        tok.put("tokensPerChar", totalChars == 0 ? 0.0 : round((double) totalTokens / totalChars));
        tok.put("bytesPerToken", totalTokens == 0 ? 0.0 : round((double) totalBytes / totalTokens));
        tok.put("tokensPerWord", totalWords == 0 ? 0.0 : round((double) totalTokens / totalWords));
        tok.put("sequenceLengthBuckets", mapToJson(seqBuckets));
        tok.put("sequenceLengthLimit", seqLen);
        tok.put("truncationFrequency", sampled == 0 ? 0.0 : round((double) truncated / sampled));
        tok.put("unkTokenId", unkId);
        if (unkKnown) {
            double unkRate = totalTokens == 0 ? 0.0 : (double) unknownTokens / totalTokens;
            tok.put("unknownTokenRate", round(unkRate));
            tok.put("vocabularyCoverage", round(1.0 - unkRate));
        } else {
            tok.put("unknownTokenRate", JSONObject.NULL);
            tok.put("vocabularyCoverage", tokenizer.getVocabSize() == 0 ? 0.0
                    : round((double) usedTokenIds.size() / tokenizer.getVocabSize()));
            tok.put("unknownMethod", "tokenizer does not expose an UNK id; coverage is distinct-used-id ratio");
        }
        tok.put("usedDistinctTokenIds", usedTokenIds.size());
        // Vocabulary-utilization and fallback metrics. "Real" vocabulary excludes synthetic
        // <pad_N> placeholders; byte tokens and special tokens are counted separately because
        // a byte-fallback inventory is legitimately unused on clean ASCII text and must not
        // be misread as vocabulary underutilization.
        int usedDistinct = usedTokenIds.size();
        int realVocab = tokenizer instanceof SimpleBPETokenizer
                ? ((SimpleBPETokenizer) tokenizer).getRealVocabSize() : tokenizer.getVocabSize();
        int activeVocab = 0, byteVocab = 0, specialVocab = 0, placeholderVocab = 0;
        if (tokenizer instanceof SimpleBPETokenizer bpe2) {
            for (String token : bpe2.getVocab().keySet()) {
                if (token.startsWith("<pad_")) { placeholderVocab++; continue; }
                if (SimpleBPETokenizer.isByteToken(token)) { byteVocab++; continue; }
                if (SimpleBPETokenizer.isSpecialToken(token)) { specialVocab++; continue; }
                activeVocab++;
            }
        } else {
            activeVocab = Math.max(0, realVocab);
        }
        long usedActiveIds = 0, usedByteIds = 0, usedSpecialIds = 0;
        long byteTokenOccurrences = 0, charTokenOccurrences = 0;
        long activeTokenOccurrences = 0, specialTokenOccurrences = 0;
        long singletonIds = 0;
        double tokenEntropy = 0.0;
        if (tokenizer instanceof SimpleBPETokenizer bpe3 && totalTokens > 0) {
            for (Map.Entry<Integer, Long> e : tokenFreq.entrySet()) {
                long c = e.getValue();
                if (c == 1L) singletonIds++;
                double p = (double) c / totalTokens;
                tokenEntropy -= p * Math.log(p);
                String token = bpe3.getToken(e.getKey());
                if (token == null) continue;
                if (SimpleBPETokenizer.isByteToken(token)) {
                    usedByteIds++;
                    byteTokenOccurrences += c;
                } else if (SimpleBPETokenizer.isSpecialToken(token)) {
                    usedSpecialIds++;
                    specialTokenOccurrences += c;
                } else {
                    usedActiveIds++;
                    activeTokenOccurrences += c;
                    if (token.codePointCount(0, token.length()) == 1
                            && !SimpleBPETokenizer.METASPACE.equals(token)) {
                        charTokenOccurrences += c;
                    }
                }
            }
        }
        tok.put("configuredVocabSize", tokenizer.getVocabSize());
        tok.put("realVocabSize", realVocab);
        tok.put("paddingPlaceholderCount", placeholderVocab);
        tok.put("byteTokenVocabularyCount", byteVocab);
        tok.put("specialTokenVocabularyCount", specialVocab);
        tok.put("activeVocabularySize", activeVocab);
        tok.put("usedRealTokenIds", usedDistinct);
        tok.put("unusedRealTokenIds", Math.max(0, realVocab - usedDistinct));
        tok.put("unusedActiveTokenIds", Math.max(0, activeVocab - (int) usedActiveIds));
        tok.put("usedActiveTokenIds", usedActiveIds);
        tok.put("usedByteTokenIds", usedByteIds);
        tok.put("usedSpecialTokenIds", usedSpecialIds);
        tok.put("vocabularyUtilization", realVocab == 0 ? 0.0 : round((double) usedDistinct / realVocab));
        tok.put("activeVocabularyUtilization", activeVocab == 0 ? 0.0 : round((double) usedActiveIds / activeVocab));
        tok.put("singletonTokenIdCount", singletonIds);
        tok.put("tokenEntropyNats", round(tokenEntropy));
        tok.put("byteFallbackTokenCount", byteTokenOccurrences);
        tok.put("byteFallbackTokenRate", totalTokens == 0 ? 0.0 : round((double) byteTokenOccurrences / totalTokens));
        tok.put("characterTokenCount", charTokenOccurrences);
        tok.put("characterTokenRate", totalTokens == 0 ? 0.0 : round((double) charTokenOccurrences / totalTokens));
        tok.put("activeTokenRate", totalTokens == 0 ? 0.0 : round((double) activeTokenOccurrences / totalTokens));
        tok.put("specialTokenRate", totalTokens == 0 ? 0.0 : round((double) specialTokenOccurrences / totalTokens));
        JSONObject langOut = new JSONObject();
        for (Map.Entry<String, JSONObject> e : perLang.entrySet()) {
            JSONObject l = e.getValue();
            long chars = l.optLong("chars"), tokens = l.optLong("tokens"), docs = l.optLong("documents");
            l.put("tokensPerChar", chars == 0 ? 0.0 : round((double) tokens / chars));
            if (unkKnown) l.put("unknownTokenRate", tokens == 0 ? 0.0 : round((double) l.optLong("unknownTokens") / tokens));
            l.put("averageTokensPerDocument", docs == 0 ? 0.0 : round((double) tokens / docs));
            langOut.put(e.getKey(), l);
        }
        tok.put("languageSpecific", langOut);
        List<String> issues = new ArrayList<>();
        double emptyRate = sampled == 0 ? 0.0 : (double) emptyTokenized / sampled;
        double unkRate = tok.optDouble("unknownTokenRate", Double.NaN);
        if (sampled == 0) issues.add("no sampled documents");
        if (emptyRate > 0.05) issues.add("empty tokenization rate " + round(emptyRate));
        if (!Double.isNaN(unkRate) && unkRate > 0.15) issues.add("unknown-token rate " + round(unkRate));
        double bytesPerToken = tok.optDouble("bytesPerToken", 0.0);
        double byteFallbackRate = tok.optDouble("byteFallbackTokenRate", 0.0);
        double activeUtil = tok.optDouble("activeVocabularyUtilization", 1.0);
        // Suitability is based on whether the tokenizer actually represents the corpus
        // efficiently, not on the configured vocabulary size alone. A tiny tokenizer whose
        // active vocabulary is exhausted falls back to per-byte tokens and produces near
        // character-level tokenization (bytes/token ~= 1). The thresholds only apply to
        // non-trivial corpora and are accompanied by explicit metrics so small legitimate
        // datasets are not rejected merely for having a small vocabulary.
        if (totalChars >= 512 && bytesPerToken > 0 && bytesPerToken < 1.25) {
            issues.add("low compression: bytes/token " + round(bytesPerToken) + " (<1.25)");
        }
        if (totalChars >= 512 && totalTokens > 0 && byteFallbackRate > 0.50) {
            issues.add("excessive byte-fallback token rate " + round(byteFallbackRate));
        }
        if (totalChars >= 512 && activeVocab >= 16 && activeUtil < 0.10) {
            issues.add("very low active-vocabulary utilization " + round(activeUtil));
        }
        if (totalChars >= 512 && usedDistinct < 8) {
            issues.add("insufficient distinct token diversity (" + usedDistinct + " used ids)");
        }
        boolean suitable = issues.isEmpty();
        tok.put("suitable", suitable);
        tok.put("suitabilityReason", suitable ? "coverage/tokenization metrics within configured suitability bounds"
                : String.join("; ", issues));
        return tok;
    }

    private static int countUnk(List<Integer> ids, int unkId) {
        int c = 0;
        if (ids == null) return 0;
        for (Integer id : ids) if (id != null && id == unkId) c++;
        return c;
    }

    private static final class PartitionReader {
        final String partition;
        final File file;
        PartitionReader(String partition, File file) { this.partition = partition; this.file = file; }
    }
}
