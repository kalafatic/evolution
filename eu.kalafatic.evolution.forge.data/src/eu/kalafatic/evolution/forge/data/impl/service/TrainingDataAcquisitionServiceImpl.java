package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.discovery.DataSourceCandidate;
import eu.kalafatic.evolution.forge.data.api.discovery.TrainingDataSourceDiscovery;
import eu.kalafatic.evolution.forge.data.api.evaluation.TrainingDataPreferenceEvaluation;
import eu.kalafatic.evolution.forge.data.api.evaluation.TrainingDataPreferenceEvaluator;
import eu.kalafatic.evolution.forge.data.api.preference.TrainingDataPreferences;
import eu.kalafatic.evolution.forge.data.api.processor.DataDeduplicator;
import eu.kalafatic.evolution.forge.data.api.processor.DataFilter;
import eu.kalafatic.evolution.forge.data.api.processor.DataNormalizer;
import eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionRequest;
import eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionResult;
import eu.kalafatic.evolution.forge.data.api.service.TrainingDataAcquisitionService;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSource;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
import eu.kalafatic.evolution.forge.data.impl.discovery.HuggingFaceSourceDiscovery;
import eu.kalafatic.evolution.forge.data.impl.evaluation.DefaultPreferenceEvaluator;
import eu.kalafatic.evolution.forge.data.impl.pipeline.DataCleaner;
import eu.kalafatic.evolution.forge.data.impl.pipeline.DatasetDeduplicator;
import eu.kalafatic.evolution.forge.data.impl.pipeline.TrainingSampleQualityScorer;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Concrete TrainingDataAcquisitionService implementation orchestrating target-driven
 * source discovery, streaming ingestion through the canonical
 * {@link StreamingPreparationSession} (shared with {@link StreamingPreparationPipeline}),
 * preference evaluation and optional canonical .evodata artifact publication.
 *
 * <p>Record consumption is streaming and bounded-memory: source samples are processed one at
 * a time into disk spools and disk-backed dedup/index structures; the returned
 * {@link TrainingDataAcquisitionResult} supplies accepted samples lazily from the canonical
 * artifact or spools only if a caller explicitly requests the legacy list view.</p>
 *
 * <p>Invariant: Status READY is granted IF AND ONLY IF validatedUsableBytes &gt;=
 * minimumTargetBytes.</p>
 */
public class TrainingDataAcquisitionServiceImpl implements TrainingDataAcquisitionService {

    private final DataNormalizer normalizer;
    private final DataFilter filter;
    @SuppressWarnings("unused")
    private final DataDeduplicator deduplicator; // retained for constructor compatibility; canonical dedup lives in StreamingPreparationSession
    private final TrainingDataPreferenceEvaluator preferenceEvaluator;
    private final TrainingDataSourceDiscovery discovery;
    private final boolean canonicalDedupMode;
    private final boolean customDiscoverySupplied;

    public TrainingDataAcquisitionServiceImpl() {
        this(true, new DataCleaner(), new TrainingSampleQualityScorer(0.5), new DatasetDeduplicator(true),
                new DefaultPreferenceEvaluator(), new HuggingFaceSourceDiscovery(), false);
    }

    public TrainingDataAcquisitionServiceImpl(DataNormalizer normalizer, DataFilter filter, DataDeduplicator deduplicator) {
        this(false, normalizer, filter, deduplicator, new DefaultPreferenceEvaluator(),
                new HuggingFaceSourceDiscovery(), false);
    }

    public TrainingDataAcquisitionServiceImpl(DataNormalizer normalizer, DataFilter filter, DataDeduplicator deduplicator, TrainingDataPreferenceEvaluator preferenceEvaluator) {
        this(false, normalizer, filter, deduplicator, preferenceEvaluator,
                new HuggingFaceSourceDiscovery(), false);
    }

    public TrainingDataAcquisitionServiceImpl(DataNormalizer normalizer, DataFilter filter, DataDeduplicator deduplicator, TrainingDataPreferenceEvaluator preferenceEvaluator, TrainingDataSourceDiscovery discovery) {
        this(false, normalizer, filter, deduplicator, preferenceEvaluator, discovery, discovery != null);
    }

    private TrainingDataAcquisitionServiceImpl(boolean canonicalDedupMode,
                                               DataNormalizer normalizer, DataFilter filter,
                                               DataDeduplicator deduplicator,
                                               TrainingDataPreferenceEvaluator preferenceEvaluator,
                                               TrainingDataSourceDiscovery discovery,
                                               boolean customDiscoverySupplied) {
        this.canonicalDedupMode = canonicalDedupMode;
        this.customDiscoverySupplied = customDiscoverySupplied;
        this.normalizer = normalizer != null ? normalizer : new DataCleaner();
        this.filter = filter != null ? filter : new TrainingSampleQualityScorer(0.5);
        this.deduplicator = deduplicator;
        this.preferenceEvaluator = preferenceEvaluator != null ? preferenceEvaluator : new DefaultPreferenceEvaluator();
        this.discovery = discovery != null ? discovery : new HuggingFaceSourceDiscovery();
    }

    private static void log(String s) {
        System.out.println(s);
    }

    @Override
    public TrainingDataAcquisitionResult acquireDataset(TrainingDataAcquisitionRequest request) throws Exception {
        if (request == null) {
            throw new IllegalArgumentException("Acquisition request cannot be null.");
        }

        List<DatasetSource> sources = new ArrayList<>(request.getSources());
        if (request.getPlan() != null) {
            request.getPlan().getPrimaryCandidates().forEach(c -> {
                if (c.getSource() != null && !sources.contains(c.getSource())) sources.add(c.getSource());
            });
            request.getPlan().getFallbackCandidates().forEach(c -> {
                if (c.getSource() != null && !sources.contains(c.getSource())) sources.add(c.getSource());
            });
        }

        long targetUsableBytes = request.getMinimumUsableBytes();
        double valSplitRatio = request.getValidationSplitRatio();
        TrainingDataPreferences prefs = request.getPreferences();
        if (prefs == null) {
            prefs = TrainingDataPreferences.builder().minimumUsableBytes(targetUsableBytes).build();
        }

        DataFilter requestFilter = filter;
        if (filter instanceof TrainingSampleQualityScorer) {
            TrainingSampleQualityScorer scorer = (TrainingSampleQualityScorer) filter;
            double requestedMin = prefs != null ? prefs.getMinQualityThreshold() : scorer.getMinQualityScore();
            double clamped = Math.max(0.0, Math.min(1.0, requestedMin));
            if (Math.abs(clamped - scorer.getMinQualityScore()) > 1e-9) {
                requestFilter = scorer.copyWithMinQuality(clamped);
            }
        }

        if (sources.isEmpty()) {
            List<DataSourceCandidate> discovered = discovery.discover(prefs);
            for (DataSourceCandidate cand : discovered) {
                if (cand.getSource() != null) sources.add(cand.getSource());
            }
        }
        if (sources.isEmpty()) {
            throw new IllegalArgumentException("Acquisition request must contain at least one training data source or matching preferences.");
        }

        final String runId = request.getRunId();
        log(String.format("[HF-ACQ][run=%s][START] requestedUsableBytes=%d requestedUsableMB=%.2f sourceCount=%d",
                runId, targetUsableBytes, targetUsableBytes / (1024.0 * 1024.0), sources.size()));
        for (DatasetSource src : sources) {
            if (src != null && src.getConfig() != null) {
                if (src.getConfig().getRunId() == null) src.getConfig().setRunId(runId);
                DatasetSourceConfig cfg = src.getConfig();
                log(String.format("[HF-ACQ][run=%s][SOURCES] source=%s type=%s repository=%s config=%s split=%s revision=%s origin=%s",
                        runId, src.getSourceName(), cfg.getSourceType(), cfg.getRepository(),
                        cfg.getConfiguration() != null ? cfg.getConfiguration() : "default",
                        cfg.getSplit() != null ? cfg.getSplit() : "train",
                        cfg.getRevision() != null ? cfg.getRevision() : "main",
                        cfg.getOrigin() != null ? cfg.getOrigin() : "REQUEST"));
            }
        }

        Path work = Files.createTempDirectory("evo-acq-");
        boolean keepWorkForLazySamples = false;
        File targetArtifact = request.getTargetArtifactFile();
        File publicArtifactFile = null;
        Supplier<List<NormalizedSample>> acceptedSamplesSupplier = null;
        DatasetSourceConfig artifactConfig = cloneConfig(sources.get(0).getConfig());
        DatasetPreparationContextBridge prepState = new DatasetPreparationContextBridge(request);

        boolean hasExplicitSources = request.getSources() != null && !request.getSources().isEmpty();
        boolean cancellationRequested = false;
        Set<String> attemptedSourceNames = new HashSet<>();
        Set<String> successfullyReadSourceNames = new HashSet<>();
        Set<String> exhaustedSourceNames = new HashSet<>();
        Set<String> failedSourceNames = new HashSet<>();
        int sourceIndex = 0;
        int searchRound = 1;
        int maxSearchRounds = 10;
        int consecutiveEmptyExpansions = 0;

        StreamingPreparationSession.Options opts = new StreamingPreparationSession.Options();
        opts.targetBytes = targetUsableBytes;
        opts.valSplit = valSplitRatio;
        opts.minQualityScore = 0.0;
        opts.normalizer = normalizer;
        opts.filter = requestFilter;
        opts.stopBeforeTargetOvershoot = false; // legacy acquisition accepts overshoot
        if (prepState != null && prepState.context != null) {
            opts.semanticConfig = prepState.context.getSemanticSimilarityConfig();
            opts.semanticProvider = prepState.context.getSemanticEmbeddingProvider();
        } else {
            opts.semanticConfig = eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig.fromSystemProperties();
        }
        // Backward compatibility: explicit legacy DataDeduplicator callers preserve their
        // historical strict near-duplicate behavior (threshold 0); the production default
        // uses the canonical SimHash threshold (6). Exact/normalized dedup always use the
        // canonical disk indexes in both modes.
        opts.hammingThreshold = canonicalDedupMode ? Integer.getInteger("evolution.dataset.dedup.hammingThreshold", 6) : 0;

        try (StreamingPreparationSession session = new StreamingPreparationSession(work, prepState.context, opts)) {
            while ((targetUsableBytes <= 0 || session.acceptedBytes() < targetUsableBytes)) {
                if (request.isCancellationRequested()) {
                    log("[ACQUISITION LOG] Acquisition cancelled before processing sources.");
                    cancellationRequested = true;
                    session.noteCancellation();
                    break;
                }
                while (sourceIndex < sources.size() && (targetUsableBytes <= 0 || session.acceptedBytes() < targetUsableBytes)) {
                    if (request.isCancellationRequested()) {
                        log("[ACQUISITION LOG] Acquisition cancelled between sources.");
                        cancellationRequested = true;
                        session.noteCancellation();
                        break;
                    }
                    DatasetSource source = sources.get(sourceIndex++);
                    if (source == null || !attemptedSourceNames.add(source.getSourceName())) continue;
                    if (source instanceof eu.kalafatic.evolution.forge.data.impl.source.HuggingFaceDatasetSource hfSource) {
                        hfSource.setCancellationSupplier(request::isCancellationRequested);
                    }
                    DatasetSourceConfig cfg = source.getConfig();
                    String srcRepo = cfg != null ? cfg.getRepository() : source.getSourceName();
                    String srcCfg = cfg != null && cfg.getConfiguration() != null ? cfg.getConfiguration() : "default";
                    String srcSplit = cfg != null && cfg.getSplit() != null ? cfg.getSplit() : "train";
                    String srcRev = cfg != null && cfg.getRevision() != null ? cfg.getRevision() : "main";
                    long targetRemainingBytes = targetUsableBytes > 0 ? Math.max(0, targetUsableBytes - session.acceptedBytes()) : 0;
                    log(String.format("[HF-ACQ][run=%s][SOURCE-START] source=%s repository=%s config=%s split=%s revision=%s targetRemainingBytes=%d",
                            runId, source.getSourceName(), srcRepo, srcCfg, srcSplit, srcRev, targetRemainingBytes));

                    var res = source.preflight();
                    if (!res.isAccessible() || !res.isAvailable()) {
                        String reason = res.getFailureReason() != null ? res.getFailureReason() : "Inaccessible";
                        failedSourceNames.add(source.getSourceName() + " (Preflight: " + reason + ")");
                        log(String.format("[HF-ACQ][run=%s][INITIALIZE] source=%s status=FAILED reason=%s", runId, source.getSourceName(), reason));
                        continue;
                    }
                    try {
                        source.initialize();
                        log(String.format("[HF-ACQ][run=%s][INITIALIZE] source=%s status=SUCCESS", runId, source.getSourceName()));
                    } catch (Exception initEx) {
                        failedSourceNames.add(source.getSourceName() + " (Init error: " + initEx.getMessage() + ")");
                        log(String.format("[HF-ACQ][run=%s][INITIALIZE] source=%s status=FAILED reason=%s", runId, source.getSourceName(), initEx.getMessage()));
                        continue;
                    }

                    long sourceStartUsable = session.acceptedBytes();
                    boolean sourceReadError = false;
                    String sourceFormat = formatForSource(source);
                    String sourcePath = cfg != null ? cfg.getRepository() : source.getSourceName();
                    String transformation = "acquisition:" + source.getSourceName();
                    try (source) {
                        while ((targetUsableBytes <= 0 || session.acceptedBytes() < targetUsableBytes) && source.hasNext()) {
                            if (request.isCancellationRequested()) {
                                log("[ACQUISITION LOG] Acquisition cancelled during source read.");
                                cancellationRequested = true;
                                session.noteCancellation();
                                break;
                            }
                            NormalizedSample s = source.next();
                            if (s == null) continue;
                            // Preserve official validation/dev/test split provenance from
                            // dataset sources without forcing the default "train" label onto
                            // sources that have no predefined validation partition.
                            if (!s.getMetadata().containsKey(
                                    eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SOURCE_SPLIT)) {
                                String srcType = cfg != null && cfg.getSourceType() != null
                                        ? cfg.getSourceType().toLowerCase(java.util.Locale.ROOT) : "";
                                if (srcType.contains("hugging") || srcType.contains("oasst")) {
                                    String splitNorm = eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata
                                            .normalizeSplitLabel(cfg != null ? cfg.getSplit() : null);
                                    if ("validation".equals(splitNorm)) {
                                        s.getMetadata().put(
                                                eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SOURCE_SPLIT,
                                                "validation");
                                    }
                                }
                            }
                            StreamingPreparationSession.IngestResult ir = session.ingest(s, sourceFormat, sourcePath, transformation);
                            if (ir == StreamingPreparationSession.IngestResult.CANCELLED) {
                                cancellationRequested = true;
                                break;
                            }
                            if (session.isTargetReached()) break;
                        }
                    } catch (Exception ex) {
                        sourceReadError = true;
                        failedSourceNames.add(source.getSourceName() + " (Read error: " + ex.getMessage() + ")");
                        System.err.println("[ACQUISITION LOG] Error reading source " + source.getSourceName() + ": " + ex.getMessage());
                    }
                    successfullyReadSourceNames.add(source.getSourceName());
                    if (!sourceReadError) exhaustedSourceNames.add(source.getSourceName());
                    long sourceYield = session.acceptedBytes() - sourceStartUsable;
                    long remaining = targetUsableBytes > 0 ? Math.max(0, targetUsableBytes - session.acceptedBytes()) : 0;
                    log(String.format("[HF-ACQ][run=%s][SOURCE-END] source=%s yieldBytes=%d yieldMB=%.2f totalUsableBytes=%d totalUsableMB=%.2f targetRemainingBytes=%d targetRemainingMB=%.2f",
                            runId, source.getSourceName(), sourceYield, sourceYield / (1024.0 * 1024.0),
                            session.acceptedBytes(), session.acceptedBytes() / (1024.0 * 1024.0),
                            remaining, remaining / (1024.0 * 1024.0)));
                }
                if (cancellationRequested) break;
                if (hasExplicitSources && !customDiscoverySupplied) {
                    log("[ACQUISITION LOG] Explicit sources were provided in request. Disabling multi-domain search expansion to prevent mixing unrelated datasets.");
                    break;
                }
                if (targetUsableBytes > 0 && session.acceptedBytes() < targetUsableBytes) {
                    if (searchRound >= maxSearchRounds || consecutiveEmptyExpansions >= 3) {
                        log("[ACQUISITION LOG] Search strategy exhausted after " + searchRound + " rounds. No more candidates available.");
                        break;
                    }
                    log(String.format("[ACQUISITION SEARCH EXPANSION] Search Round %d: Usable bytes: %d / %d (Shortfall: %d bytes). Triggering progressive query expansion...",
                            searchRound, session.acceptedBytes(), targetUsableBytes, targetUsableBytes - session.acceptedBytes()));
                    List<DataSourceCandidate> expandedCandidates = discovery.discover(prefs);
                    int newlyAddedCount = 0;
                    for (DataSourceCandidate cand : expandedCandidates) {
                        if (cand.getSource() != null && !attemptedSourceNames.contains(cand.getSource().getSourceName())) {
                            if (cand.getSource().getConfig() != null) cand.getSource().getConfig().setRunId(runId);
                            sources.add(cand.getSource());
                            newlyAddedCount++;
                        }
                    }
                    if (newlyAddedCount == 0) {
                        log("[ACQUISITION LOG] Search expansion yielded 0 new candidate sources. Short-circuiting expansion loop.");
                        break;
                    } else {
                        consecutiveEmptyExpansions = 0;
                    }
                    searchRound++;
                }
            }

            if (request.isCancellationRequested() && !cancellationRequested) {
                cancellationRequested = true;
                session.noteCancellation();
            }
            if (!cancellationRequested && request.isAllowAmplification() && hasExplicitSources) {
                int amp = session.amplifyIfNeeded(true, request.getAmplificationMinCoveragePercent());
                if (amp > 0 && session.isTargetReached()) {
                    log(String.format("[ACQUISITION LOG] Coverage-gated amplification: firstPass=%d bytes, amplified=%d bytes, total=%d bytes.",
                            session.acceptedCount() > 0 ? session.acceptedBytes() - session.amplifiedBytes() : 0,
                            session.amplifiedBytes(), session.acceptedBytes()));
                }
            }
            try {
                session.finalizePartitions(artifactConfig != null ? artifactConfig.getSourceType() : "ACQUISITION");
            } catch (java.util.concurrent.CancellationException cex) {
                cancellationRequested = true;
                log("[ACQUISITION LOG] Cancelled during semantic analysis: " + cex.getMessage()
                        + "; previous artifacts untouched.");
            }
            if (request.isCancellationRequested()) {
                cancellationRequested = true;
                session.noteCancellation();
            }

            DatasetSourceStats stats = new DatasetSourceStats();
            session.populateStats(stats);
            long acceptedBytes = stats.getAcceptedBytes();
            double ratio = Math.max(0.0, Math.min(1.0, valSplitRatio));
            long valBytesRatio = (long) (acceptedBytes * ratio);
            stats.setTrainingBytes(acceptedBytes - valBytesRatio);
            stats.setValidationBytes(valBytesRatio);

            TrainingDataPreferenceEvaluation eval = preferenceEvaluator.evaluate(prefs, stats);
            boolean targetReached = !cancellationRequested && (targetUsableBytes <= 0 || acceptedBytes >= targetUsableBytes);
            boolean sourceExhausted = !targetReached;
            long shortfall = targetReached ? 0 : Math.max(0, targetUsableBytes - acceptedBytes);
            double coveragePercent = targetUsableBytes > 0 ? ((acceptedBytes * 100.0) / targetUsableBytes) : 100.0;
            TrainingDataAcquisitionResult.Status status;
            if (cancellationRequested) {
                status = TrainingDataAcquisitionResult.Status.CANCELLED;
            } else {
                status = (targetReached && eval.isAllHardRequirementsSatisfied())
                        ? TrainingDataAcquisitionResult.Status.READY
                        : TrainingDataAcquisitionResult.Status.INSUFFICIENT_SOURCE_DATA;
            }

            List<String> sourcesUsedNames = new ArrayList<>(successfullyReadSourceNames);
            List<String> sourcesExhaustedNamesList = sourceExhausted ? new ArrayList<>(exhaustedSourceNames) : List.of();
            List<String> errorMessages = new ArrayList<>(failedSourceNames);
            long cleanerRejections = session.cleanerRejections();
            long filterRejections = session.filterRejections() + session.qualityRejections();
            long duplicateRejections = session.duplicateCount();
            String failureReason = null;
            if (cancellationRequested) {
                failureReason = "CANCELLED: Acquisition stopped by user request. Acquired usable: "
                        + acceptedBytes + " bytes of " + targetUsableBytes + " requested.";
                log("[ACQ-TRACE] ACQUISITION CANCELLED! " + failureReason);
            } else if (!targetReached) {
                failureReason = "INSUFFICIENT_SOURCE_DATA: Source universe exhausted before satisfying minimum usable bytes requirement. Requested: "
                        + targetUsableBytes + " bytes (" + (targetUsableBytes / (1024 * 1024)) + " MB), Acquired Usable: "
                        + acceptedBytes + " bytes (" + (acceptedBytes / (1024 * 1024)) + " MB), Max Download: "
                        + prefs.getMaximumDownloadBytes() + " bytes (" + (prefs.getMaximumDownloadBytes() / (1024 * 1024)) + " MB), Shortfall: "
                        + shortfall + " bytes (" + (shortfall / (1024 * 1024)) + " MB), Coverage: " + String.format("%.2f", coveragePercent) + "%, Sources used: " + sourcesUsedNames;
                if (!failedSourceNames.isEmpty()) failureReason += ", Failed sources: " + failedSourceNames;
                failureReason += ". Rejections breakdown: Cleaner=" + cleanerRejections + ", QualityFilter=" + filterRejections + ", Duplicates=" + duplicateRejections + ".";
                System.err.println("[ACQ-TRACE] TARGET NOT REACHED! " + failureReason);
            } else {
                System.out.printf("[ACQ-TRACE] TARGET REACHED! Requested: %d bytes, Acquired Usable: %d bytes (%.2f%% coverage).%n",
                        targetUsableBytes, acceptedBytes, coveragePercent);
            }
            List<String> hardFailures = cancellationRequested
                    ? List.of("CancelledByUser")
                    : ((targetReached && eval.isAllHardRequirementsSatisfied()) ? List.of() : List.of("MinimumUsableBytesNotSatisfied"));

            final long acceptedCount = session.acceptedCount();
            final File trainSpool = session.trainSpoolFile();
            final File valSpool = session.valSpoolFile();
            final Path workDir = session.workDirectory();
            final Path workDirFinal = work;
            boolean partial = !successfullyReadSourceNames.isEmpty() && !failedSourceNames.isEmpty();

            if (acceptedCount > 0 && !cancellationRequested && targetArtifact != null) {
                // Publish canonical .evodata atomically at the requested target path.
                DatasetSourceStats artifactStats = copyStats(stats);
                List<String> diagWarnings = new ArrayList<>(errorMessages);
                if (!errorMessages.isEmpty()) {
                    diagWarnings = new ArrayList<>(errorMessages);
                }
                StreamingPreparationSession.ArtifactWriteResult wr;
                try {
                    wr = session.writeArtifacts(
                            targetArtifact, null, true, false, artifactConfig, artifactStats,
                            partial, diagWarnings, false, errorMessages);
                } catch (java.util.concurrent.CancellationException cex) {
                    cancellationRequested = true;
                    log("[ACQUISITION LOG] Artifact write cancelled; previous artifact preserved: " + cex.getMessage());
                    wr = null;
                }
                if (wr == null) {
                    keepWorkForLazySamples = true;
                    registerDeleteOnExit(work.toFile());
                    registerDeleteOnExit(trainSpool);
                    registerDeleteOnExit(valSpool);
                    acceptedSamplesSupplier = () -> {
                        List<NormalizedSample> list = new ArrayList<>();
                        loadSpool(trainSpool, list);
                        loadSpool(valSpool, list);
                        deleteRecursively(workDirFinal);
                        return list;
                    };
                } else {
                publicArtifactFile = targetArtifact;
                final File finalArtifact = targetArtifact;
                acceptedSamplesSupplier = () -> {
                    try {
                        return eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact.load(finalArtifact).getSamples();
                    } catch (Exception ex) {
                        throw new RuntimeException("Failed to load accepted samples from artifact " + finalArtifact + ": " + ex.getMessage(), ex);
                    }
                };
                if (wr != null && wr.diagnostics != null) {
                    log("[FORGE-PERF] " + wr.diagnostics.optJSONObject("performance"));
                }
                }
            } else if (acceptedCount > 0) {
                // Lazy accepted-sample view backed by canonical disk spools; no full-corpus heap list.
                keepWorkForLazySamples = true;
                registerDeleteOnExit(work.toFile());
                registerDeleteOnExit(trainSpool);
                registerDeleteOnExit(valSpool);
                acceptedSamplesSupplier = () -> {
                    List<NormalizedSample> list = new ArrayList<>();
                    loadSpool(trainSpool, list);
                    loadSpool(valSpool, list);
                    deleteRecursively(workDirFinal);
                    return list;
                };
            }
            if (!keepWorkForLazySamples && publicArtifactFile == null) {
                // Nothing to retain for lazy samples.
            }

            log(String.format("[HF-ACQ][run=%s][FINAL-RESULT] status=%s targetReached=%b requestedUsableBytes=%d accumulatedUsableBytes=%d shortfallBytes=%d coveragePercent=%.2f%% acceptedSamples=%d cleanerRejections=%d filterRejections=%d duplicateRejections=%d sourcesUsed=%s",
                    runId, status, targetReached, targetUsableBytes, acceptedBytes, shortfall, coveragePercent,
                    acceptedCount, cleanerRejections, filterRejections, duplicateRejections, sourcesUsedNames));

            List<NormalizedSample> eager = acceptedSamplesSupplier == null ? List.of() : List.of();
            TrainingDataAcquisitionResult result = new TrainingDataAcquisitionResult(
                    eager,
                    stats,
                    targetReached,
                    sourceExhausted,
                    coveragePercent,
                    targetUsableBytes,
                    acceptedBytes,
                    shortfall,
                    status,
                    failureReason,
                    eval,
                    stats.getDownloadedBytes(),
                    stats.getExtractedBytes(),
                    stats.getRawContentBytes(),
                    acceptedBytes,
                    stats.getRejectedBytes(),
                    stats.getDuplicateBytes(),
                    stats.getTrainingBytes(),
                    stats.getValidationBytes(),
                    stats.getEstimatedTokens(),
                    sourcesUsedNames,
                    sourcesExhaustedNamesList,
                    hardFailures,
                    List.of(),
                    errorMessages,
                    "EVO_TARGET_DRIVEN_MULTI_SOURCE_STREAMING_PIPELINE",
                    publicArtifactFile,
                    acceptedSamplesSupplier
            );
            return result;
        } finally {
            if (!keepWorkForLazySamples) {
                deleteRecursively(work);
                log("[FORGE-TEMP] cleanup workDir=" + work.toAbsolutePath() + " status="
                        + (Files.exists(work) ? "FAILED" : "CLEANED"));
            } else {
                log("[FORGE-TEMP] cleanup deferred workDir=" + work.toAbsolutePath() + " reason=lazy-samples");
            }
        }
    }

    private static final class DatasetPreparationContextBridge {
        final eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext context;
        DatasetPreparationContextBridge(TrainingDataAcquisitionRequest request) {
            this.context = new eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext();
            this.context.setLogger(msg -> System.out.println(msg));
            this.context.setCancellationSupplier(request::isCancellationRequested);
        }
    }

    private static String formatForSource(DatasetSource source) {
        DatasetSourceConfig cfg = source.getConfig();
        String type = cfg != null && cfg.getSourceType() != null ? cfg.getSourceType().toLowerCase(java.util.Locale.ROOT) : "unknown";
        if (type.contains("hugging")) return "huggingface";
        if (type.contains("local")) return "local";
        if (type.contains("evodata")) return "evodata";
        if (type.contains("oasst")) return "oasst1";
        return type;
    }

    private static DatasetSourceConfig cloneConfig(DatasetSourceConfig src) {
        if (src == null) return new DatasetSourceConfig("ACQUISITION", "unknown");
        DatasetSourceConfig c = new DatasetSourceConfig(src.getSourceType(), src.getRepository());
        c.setConfiguration(src.getConfiguration());
        c.setSplit(src.getSplit());
        c.setRevision(src.getRevision());
        c.setMaxBytes(src.getMaxBytes());
        c.setMaxTokens(src.getMaxTokens());
        c.setMaxSamples(src.getMaxSamples());
        c.setStreaming(src.isStreaming());
        c.setRunId(src.getRunId());
        c.setOrigin(src.getOrigin());
        c.setOutputDir(src.getOutputDir());
        return c;
    }

    private static DatasetSourceStats copyStats(DatasetSourceStats src) {
        DatasetSourceStats copy = new DatasetSourceStats();
        if (src == null) return copy;
        copy.setRequestedUsableBytes(src.getRequestedUsableBytes());
        copy.setDownloadedBytes(src.getDownloadedBytes());
        copy.setExtractedBytes(src.getExtractedBytes());
        copy.setRawContentBytes(src.getRawContentBytes());
        copy.setAcceptedBytes(src.getAcceptedBytes());
        copy.setRejectedBytes(src.getRejectedBytes());
        copy.setDuplicateBytes(src.getDuplicateBytes());
        copy.setTrainingBytes(src.getTrainingBytes());
        copy.setValidationBytes(src.getValidationBytes());
        copy.setTotalSamplesRead(src.getTotalSamplesRead());
        copy.setTotalBytesRead(src.getTotalBytesRead());
        copy.setAcceptedSamples(src.getAcceptedSamples());
        copy.setRejectedSamples(src.getRejectedSamples());
        copy.setExactDuplicates(src.getExactDuplicates());
        copy.setNormalizedDuplicates(src.getNormalizedDuplicates());
        copy.setNearDuplicates(src.getNearDuplicates());
        copy.setEstimatedTokens(src.getEstimatedTokens());
        copy.setTrainingTokens(src.getTrainingTokens());
        copy.setValidationTokens(src.getValidationTokens());
        return copy;
    }

    private static void loadSpool(File spool, List<NormalizedSample> out) {
        if (spool == null || !spool.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream(spool), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    out.add(StreamingTrainingData.parseLine(line, spool.getName()));
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private static void registerDeleteOnExit(File f) {
        if (f != null) f.deleteOnExit();
    }

    private static void deleteRecursively(Path root) {
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
