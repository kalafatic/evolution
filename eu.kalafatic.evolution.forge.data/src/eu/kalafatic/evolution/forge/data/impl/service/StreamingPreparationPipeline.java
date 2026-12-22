package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Bounded-memory streaming preparation pipeline:
 * Source → streaming adapter → canonical sample → quality screening → disk-backed
 * deduplication (exact/normalized hash tables + SimHash LSH) → duplicate-group-safe
 * deterministic partitioning → disk spool → streaming .evodata writer.
 *
 * <p>The per-sample processing, deduplication, partitioning, leakage verification and
 * artifact finalization are implemented once in {@link StreamingPreparationSession} and
 * shared with the acquisition integration. No complete dataset is retained in JVM heap.</p>
 */
public final class StreamingPreparationPipeline {

    private StreamingPreparationPipeline() {}

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[d.length * 2];
            for (int i = 0; i < d.length; i++) {
                int v = d[i] & 0xFF;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0xF];
            }
            return new String(out);
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /**
     * Deterministic duplicate-group-safe partition assignment: all samples sharing the same
     * group key hash to the same bucket, so related/derived/duplicate-group documents can
     * never be split across train and validation.
     */
    public static boolean partitionIsValidation(String groupKey, double valSplitRatio) {
        if (valSplitRatio <= 0.0) return false;
        if (valSplitRatio >= 1.0) return true;
        String h = sha256Hex(groupKey == null ? "" : groupKey);
        long bucket = Long.parseUnsignedLong(h.substring(0, 8), 16) % 1000L;
        long threshold = Math.round(valSplitRatio * 1000.0);
        return bucket < threshold;
    }

    private static void log(DatasetPreparationContext ctx, String msg) {
        ctx.log(msg);
    }

    private static String formatFromAdapter(DatasetSourceAdapter adapter, DatasetItem item) {
        String name = adapter.getClass().getSimpleName();
        if (name.endsWith("Adapter")) name = name.substring(0, name.length() - "Adapter".length());
        String normalized = name.toLowerCase(Locale.ROOT);
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        if (f != null && f.isFile()) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            int dot = n.lastIndexOf('.');
            if (dot >= 0) return n.substring(dot + 1);
        }
        return normalized;
    }

    public static void prepare(File evodataFile, File cacheFile, List<DatasetItem> checkedItems,
                               DatasetPreparationContext context, DatasetPreparationResult result,
                               SourceAdapterRegistry registry, DatasetSourceConfig sourceConfig,
                               DatasetSourceStats stats, long targetBytes, double valSplit,
                               double minQualityScore) throws Exception {
        Path work = Files.createTempDirectory("evo-prep-");
        log(context, "[FORGE-TEMP] workDir=" + work.toAbsolutePath());
        List<String> warnings = new ArrayList<>();
        boolean cancelled = false;
        StreamingPreparationSession.Options options = new StreamingPreparationSession.Options();
        options.targetBytes = targetBytes;
        options.valSplit = valSplit;
        options.minQualityScore = minQualityScore;
        options.stopBeforeTargetOvershoot = true;
        options.semanticConfig = context.getSemanticSimilarityConfig();
        options.semanticProvider = context.getSemanticEmbeddingProvider();

        context.resetSourceAccounting();
        try (StreamingPreparationSession session = new StreamingPreparationSession(work, context, options)) {
            int sourceIndex = 0;
            for (DatasetItem item : checkedItems) {
                if (context.isCancelled()) { cancelled = true; break; }
                sourceIndex++;
                DatasetSourceAdapter adapter = registry.findAdapter(item);
                String adapterName = adapter != null ? adapter.getClass().getSimpleName() : "NONE";
                log(context, String.format("[FORGE-SOURCE] source=%s type=%s format=%s",
                        item.getPath(), item.getType(), adapterName));
                if (adapter == null) {
                    log(context, String.format("[FORGE-ANALYSIS] source=%s adapter=NONE estimatedBytes=0 status=SKIPPED", item.getPath()));
                    result.getSkippedSources().add(item.getPath());
                    continue;
                }
                DatasetInspection inspection = adapter.inspect(item);
                log(context, String.format("[FORGE-ANALYSIS] source=%s adapter=%s estimatedBytes=%d status=%s",
                        item.getPath(), adapterName, inspection.getEstimatedBytes(),
                        inspection.isSupported() ? "VALID" : "INVALID"));
                if (!inspection.isSupported() || !inspection.isExists()) {
                    log(context, String.format("[FORGE-ADAPTER] source=%s adapter=%s status=FAILED error=%s",
                            item.getPath(), adapterName, inspection.getDetails()));
                    result.getFailedSources().add(item.getPath());
                    result.getErrors().add("Source inaccessible or unsupported: " + item.getPath()
                            + " (" + inspection.getDetails() + ")");
                    continue;
                }

                // Stage one source on disk first: adapter failure mid-stream discards only
                // this source's staged records (failure isolation preserved).
                File sourceSpool = work.resolve("source-" + sourceIndex + ".spool.jsonl").toFile();
                long[] sourceRecords = new long[]{0};
                String detectedFormat = formatFromAdapter(adapter, item);
                boolean sourceFailed = false;
                long skippedBefore = context.getSourceSkippedRecordCount();
                long emptyBefore = context.getEmptySourceLineCount();
                long stageStart = System.nanoTime();
                try (BufferedWriter srcOut = new BufferedWriter(new OutputStreamWriter(
                        new BufferedOutputStream(new FileOutputStream(sourceSpool)), StandardCharsets.UTF_8))) {
                    Consumer<NormalizedSample> stage = s -> {
                        if (s == null) return;
                        try {
                            CanonicalSampleMetadata.ensureSchema(s);
                            if (!s.getMetadata().containsKey(CanonicalSampleMetadata.SOURCE_FORMAT)) {
                                CanonicalSampleMetadata.applyProvenance(s, detectedFormat, null, item.getPath(), null);
                            }
                            CanonicalSampleMetadata.addTransformation(s, "adapter:" + adapterName);
                            srcOut.write(s.toJsonLine());
                            srcOut.write('\n');
                            sourceRecords[0]++;
                        } catch (Exception ex) {
                            throw new RuntimeException(ex);
                        }
                    };
                    if (adapter instanceof StreamingDatasetSourceAdapter) {
                        ((StreamingDatasetSourceAdapter) adapter).stream(item, context, stage);
                    } else {
                        List<NormalizedSample> converted = adapter.convert(item, context);
                        if (converted != null) for (NormalizedSample s : converted) stage.accept(s);
                    }
                } catch (Exception ex) {
                    sourceFailed = true;
                    session.noteDiscardedStaged(sourceRecords[0]);
                    log(context, String.format("[FORGE-ADAPTER] source=%s adapter=%s status=FAILED error=%s",
                            item.getPath(), adapterName, ex.getMessage()));
                    result.getFailedSources().add(item.getPath());
                    result.getErrors().add("Adapter error on " + item.getPath() + ": " + ex.getMessage());
                }
                long skippedDelta = context.getSourceSkippedRecordCount() - skippedBefore;
                long emptyDelta = context.getEmptySourceLineCount() - emptyBefore;
                session.noteAdapterSkipped(skippedDelta, emptyDelta);
                if (skippedDelta > 0) {
                    log(context, String.format("[FORGE-ADAPTER] source=%s skippedRecords=%d emptyLines=%d (see sourceAccounting)",
                            item.getPath(), skippedDelta, emptyDelta));
                }
                long stagingNs = System.nanoTime() - stageStart;
                long sourceSpoolBytes = sourceSpool.isFile() ? sourceSpool.length() : 0L;

                if (!sourceFailed) {
                    if (sourceRecords[0] == 0) {
                        session.addStaging(0, sourceSpoolBytes, stagingNs);
                        log(context, String.format("[FORGE-PROCESS] source=%s recordsRead=0 status=EMPTY (source produced no usable records)", item.getPath()));
                        result.getFailedSources().add(item.getPath());
                        result.getErrors().add("Source produced no records: " + item.getPath());
                    } else {
                        session.addStaging(sourceRecords[0], sourceSpoolBytes, stagingNs);
                        // Merge staged source through quality/dedup/partition spool.
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                                new BufferedInputStream(new FileInputStream(sourceSpool)), StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null && !cancelled) {
                                if (context.isCancelled()) { cancelled = true; break; }
                                if (line.isBlank()) continue;
                                NormalizedSample sample;
                                long parseStart = System.nanoTime();
                                try {
                                    sample = StreamingTrainingData.parseLine(line, item.getPath());
                                } catch (Exception ex) {
                                    session.noteUnparseable(line.getBytes(StandardCharsets.UTF_8).length);
                                    session.addParseTime(System.nanoTime() - parseStart);
                                    continue;
                                }
                                session.addParseTime(System.nanoTime() - parseStart);
                                StreamingPreparationSession.IngestResult ir = session.ingest(sample, null, null, null);
                                recordIngestOutcome(context, sample, ir);
                                if (ir == StreamingPreparationSession.IngestResult.CANCELLED) {
                                    cancelled = true;
                                    break;
                                }
                                if (ir == StreamingPreparationSession.IngestResult.TARGET_STOPPED
                                        || ir == StreamingPreparationSession.IngestResult.ACCEPTED_TARGET_REACHED) {
                                    break;
                                }
                            }
                        }
                        log(context, String.format("[FORGE-PROCESS] source=%s recordsRead=%d status=READ",
                                item.getPath(), sourceRecords[0]));
                        result.getSuccessfulSources().add(item.getPath());
                    }
                }
                Files.deleteIfExists(sourceSpool.toPath());
                if (cancelled || session.isTargetReached()) break;
            }

            try {
                session.finalizePartitions(sourceConfig != null ? sourceConfig.getSourceType() : "MULTI_SOURCE");
            } catch (java.util.concurrent.CancellationException cex) {
                result.setStatus(DatasetPreparationResult.Status.CANCELLED);
                log(context, "[FORGE-PROCESS] Dataset preparation cancelled: " + cex.getMessage()
                        + "; previous datasets untouched.");
                return;
            }

            if (cancelled || context.isCancelled()) {
                result.setStatus(DatasetPreparationResult.Status.CANCELLED);
                log(context, "[FORGE-PROCESS] Dataset preparation cancelled; previous datasets untouched.");
                return;
            }

            result.setRecordsRead(session.recordsRead());
            result.setRecordsAccepted(session.acceptedCount());
            result.setRecordsRejected(session.rejectedCount());
            result.setDuplicateCount(session.duplicateCount());
            result.setDuplicateBytes(session.duplicateBytes());
            result.setSourceAccounting(context.getSourceAccountingJson());
            List<String> accountingWarnings = collectSourceAccountingWarnings(context.getSourceAccountingJson());
            result.getWarnings().addAll(accountingWarnings);

            log(context, String.format("[FORGE-DEDUPE] inputRecords=%d duplicates=%d (exact=%d normalized=%d near=%d) rejected=%d uniqueRecords=%d",
                    session.recordsRead(), session.duplicateCount(), session.exactDuplicates(),
                    session.normalizedDuplicates(), session.nearDuplicates(), session.rejectedCount(),
                    session.acceptedCount()));

            if (session.acceptedCount() == 0) {
                log(context, "[FORGE-COMPILER] Error: No usable normalized samples generated from sources.");
                result.setStatus(DatasetPreparationResult.Status.FAILED);
                result.getErrors().add("No usable normalized samples generated from checked sources.");
                return;
            }

            JSONObject templateSummary = session.templateFamilySummary();
            int familyCount = templateSummary.optInt("templateFamiliesCount", 0);
            long familyDocs = templateSummary.optLong("templateFamilyDocuments", 0);
            log(context, String.format("[FORGE-QUALITY] qualityRejections=%s templateFamilies=%d templateDocuments=%d templatesObserved=%d templatesTrackedExactly=%d templatesEstimated=%d templatesNotClassified=%d",
                    session.qualityRejectReasons(), familyCount, familyDocs,
                    templateSummary.optLong("templateKeysObserved", 0),
                    templateSummary.optLong("templateKeysTrackedExactly", 0),
                    templateSummary.optLong("templateKeysEstimated", 0),
                    templateSummary.optLong("templateKeysNotClassified", 0)));

            session.populateStats(stats);
            boolean partial = !result.getFailedSources().isEmpty() && !result.getSuccessfulSources().isEmpty();
            List<String> prepWarnings = new ArrayList<>(result.getErrors());
            warnings.addAll(prepWarnings);

            EvoDatasetArtifact artifact = new EvoDatasetArtifact(evodataFile);
            StreamingPreparationSession.ArtifactWriteResult writeResult;
            try {
                writeResult = session.writeArtifacts(
                        evodataFile, cacheFile, true, true, sourceConfig, stats, partial, warnings, false,
                        new ArrayList<>(result.getFailedSources()));
            } catch (java.util.concurrent.CancellationException cex) {
                result.setStatus(DatasetPreparationResult.Status.CANCELLED);
                log(context, "[FORGE-PROCESS] Artifact write cancelled; previous artifact preserved: " + cex.getMessage());
                return;
            }
            artifact = writeResult.artifact;
            JSONObject diagnostics = writeResult.diagnostics;
            log(context, "[FORGE-QUALITY] preparationVerdict=" + diagnostics.optString("verdict")
                    + " diagnostics=" + diagnostics.opt("formatDistribution")
                    + " languages=" + diagnostics.opt("languageDistribution"));

            result.setArtifact(artifact);
            result.setOutputPath(evodataFile.getAbsolutePath());
            result.setSamplesSupplier(artifact::getSamples);
            result.setAcceptedBytes(session.acceptedBytes());
            result.setEstimatedTokens(session.totalTokens());
            result.setConversationsCount((int) Math.min(Integer.MAX_VALUE, session.conversations()));
            result.setMessagesCount((int) Math.min(Integer.MAX_VALUE, session.messages()));
            result.setTrainSamplesCount((int) session.trainCount());
            result.setValSamplesCount((int) session.valCount());
            result.setSourcesProcessed(checkedItems.size());

            if (!result.getFailedSources().isEmpty() && !result.getSuccessfulSources().isEmpty()) {
                result.setStatus(DatasetPreparationResult.Status.PARTIAL);
            } else if (artifact.getStatus() == EvoDatasetArtifact.Status.INSUFFICIENT_SOURCE_DATA) {
                result.setStatus(DatasetPreparationResult.Status.INSUFFICIENT_DATA);
            } else {
                result.setStatus(DatasetPreparationResult.Status.SUCCESS);
            }
            log(context, "[FORGE-PERF] " + diagnostics.optJSONObject("performance"));
            log(context, String.format("[FORGE-COMPILER] output=%s usableBytes=%d status=%s",
                    evodataFile.getName(), result.getAcceptedBytes(), result.getStatus()));
        } finally {
            boolean cleaned = deleteRecursively(work);
            log(context, "[FORGE-TEMP] cleanup workDir=" + work.toAbsolutePath() + " status=" + (cleaned ? "CLEANED" : "FAILED"));
            if (!cleaned && result != null) {
                result.getWarnings().add("Temporary preparation directory could not be fully cleaned: " + work);
            }
        }
    }

    private static void recordIngestOutcome(DatasetPreparationContext context, NormalizedSample sample,
                                            StreamingPreparationSession.IngestResult ir) {
        if (context == null || sample == null) return;
        Object sourceObj = sample.getMetadata().get(CanonicalSampleMetadata.SOURCE_PATH);
        Object lineObj = sample.getMetadata().get("sourceLine");
        if (sourceObj == null || !(lineObj instanceof Number)) return;
        long line = ((Number) lineObj).longValue();
        String outcome;
        String reason = null;
        switch (ir) {
            case ACCEPTED:
            case ACCEPTED_TARGET_REACHED:
                outcome = "ACCEPTED"; break;
            case DUPLICATE_EXACT:
                outcome = "DUPLICATE_EXACT"; break;
            case DUPLICATE_NORMALIZED:
                outcome = "DUPLICATE_NORMALIZED"; break;
            case DUPLICATE_NEAR:
                outcome = "DUPLICATE_NEAR"; break;
            case CLEANER_REJECTED:
                outcome = "REJECTED"; reason = "cleaner_rejected"; break;
            case FILTER_REJECTED:
                outcome = "REJECTED"; reason = "filter_rejected"; break;
            case QUALITY_REJECTED:
                outcome = "REJECTED"; reason = "quality_or_partition_rejected"; break;
            case TARGET_STOPPED:
                outcome = "TARGET_STOPPED"; reason = "target_byte_limit_reached"; break;
            case CANCELLED:
                outcome = "CANCELLED"; break;
            default:
                outcome = ir.name();
        }
        context.updateSourceLineOutcome(String.valueOf(sourceObj), line, outcome, reason);
    }

    private static List<String> collectSourceAccountingWarnings(JSONObject accounting) {
        List<String> warnings = new ArrayList<>();
        if (accounting == null) return warnings;
        long skipped = accounting.optLong("totalSkippedRecords", 0L);
        long empty = accounting.optLong("totalEmptyLines", 0L);
        if (skipped > 0) {
            warnings.add("SOURCE_LINES_SKIPPED: " + skipped
                    + " non-empty physical source line(s) were malformed/unsupported and recorded as rejected");
        }
        if (empty > 0) {
            warnings.add("SOURCE_LINES_EMPTY: " + empty + " blank physical source line(s) were ignored");
        }
        return warnings;
    }

    private static boolean deleteRecursively(Path root) {
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {
            return false;
        }
        return !Files.exists(root);
    }
}
