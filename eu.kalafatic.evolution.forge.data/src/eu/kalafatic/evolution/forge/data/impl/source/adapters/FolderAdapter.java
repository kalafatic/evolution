package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.impl.source.DatasetMetadataFilter;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Universal source adapter for directory / folder targets.
 *
 * <p>Security: folder traversal never follows symbolic links and rejects any entry whose
 * normalized real location escapes the selected root (symlink-escape protection). File
 * entries that are symlinks are ignored rather than read from outside the source root.
 * Conversion streams each file through the registry adapters; no complete folder contents
 * are retained in memory.</p>
 */
public class FolderAdapter implements StreamingDatasetSourceAdapter {

    private final SourceAdapterRegistry registry;

    public FolderAdapter(SourceAdapterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File file = new File(item.getPath());
        return (file.exists() && file.isDirectory()) || "FOLDER".equalsIgnoreCase(item.getType());
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        if (item == null || item.getPath() == null) {
            return new DatasetInspection(item, "FolderAdapter", false, 0, "folder", false, "Path is null");
        }
        File folder = new File(item.getPath());
        if (!folder.exists() || !folder.isDirectory()) {
            return new DatasetInspection(item, "FolderAdapter", false, 0, "folder", false, "Folder does not exist");
        }
        List<Path> allFiles = scanFolderFiles(folder);
        long totalDataBytes = 0;
        int dataFilesCount = 0, metadataFilesCount = 0;
        for (Path path : allFiles) {
            if (DatasetMetadataFilter.isMetadataFile(path)) {
                metadataFilesCount++;
                continue;
            }
            File file = path.toFile();
            DatasetItem fileItem = new DatasetItem(true, file.getAbsolutePath(), "FILE");
            DatasetSourceAdapter adapter = registry != null ? registry.findAdapter(fileItem) : null;
            if (adapter != null && !(adapter instanceof FolderAdapter)
                    && adapter.inspect(fileItem).isSupported()) {
                dataFilesCount++;
                totalDataBytes += file.length();
            } else {
                metadataFilesCount++;
            }
        }
        boolean supported = dataFilesCount > 0;
        String details = supported
                ? String.format("Folder Dataset Source (%d data files, %d unsupported/metadata files)", dataFilesCount, metadataFilesCount)
                : String.format("Folder contains no supported data files (%d data files, %d unsupported/metadata files)", dataFilesCount, metadataFilesCount);
        return new DatasetInspection(item, "FolderAdapter", true, totalDataBytes, "folder", supported, details);
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        stream(item, context, samples::add);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context, Consumer<NormalizedSample> sink) throws Exception {
        if (item == null || item.getPath() == null) return;
        File folder = new File(item.getPath());
        if (!folder.exists() || !folder.isDirectory()) {
            context.log("[forge.dataset] [FolderAdapter] Folder not found: " + item.getPath());
            return;
        }
        List<Path> allFiles = scanFolderFiles(folder);
        List<Path> dataFiles = new ArrayList<>();
        int metadataCount = 0;
        for (Path path : allFiles) {
            if (DatasetMetadataFilter.isMetadataFile(path)) { metadataCount++; continue; }
            File file = path.toFile();
            DatasetItem probe = new DatasetItem(true, file.getAbsolutePath(), "FILE");
            DatasetSourceAdapter adapter = registry != null ? registry.findAdapter(probe) : null;
            boolean supported = false;
            if (adapter != null && !(adapter instanceof FolderAdapter)) {
                try {
                    supported = adapter.inspect(probe).isSupported();
                } catch (Exception ex) {
                    context.log("[forge.dataset] [FolderAdapter] Inspection failed for " + file.getAbsolutePath()
                            + ": " + ex.getMessage());
                }
            }
            if (supported) {
                dataFiles.add(path);
            } else {
                if (adapter != null && adapter.getClass().getSimpleName().equals("LegacyOfficeAdapter")) {
                    context.log("[forge.dataset] [FolderAdapter] Skipping unsupported legacy Office file: " + path);
                }
                metadataCount++;
            }
        }
        // Determine whether this folder actually contains a validation partition
        // counterpart. A single file named train.txt in an otherwise mixed corpus is not
        // enough to suppress deterministic validation holdout; an explicit validation-tagged
        // file/folder (with optional matching training partition) is always preserved.
        final boolean[] folderHasOfficialValidation = new boolean[]{false};
        for (Path p : dataFiles) {
            try {
                String rel = folder.toPath().toAbsolutePath().normalize()
                        .relativize(p.toAbsolutePath().normalize()).toString();
                if ("validation".equals(eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata
                        .inferSplitFromPath(rel))) {
                    folderHasOfficialValidation[0] = true;
                    break;
                }
            } catch (Exception ignored) {}
        }
        context.log(String.format("[FORGE-DISCOVERY] source=%s detectedStructure=DATASET_CONTAINER files=%d dataFiles=%d unsupportedOrMetadata=%d officialValidationPartition=%b",
                folder.getAbsolutePath(), allFiles.size(), dataFiles.size(), metadataCount, folderHasOfficialValidation[0]));
        for (Path filePath : dataFiles) {
            if (context.isCancelled()) break;
            File file = filePath.toFile();
            DatasetItem fileItem = new DatasetItem(true, file.getAbsolutePath(), "FILE");
            DatasetSourceAdapter adapter = registry != null ? registry.findAdapter(fileItem) : null;
            if (adapter == null || adapter instanceof FolderAdapter) continue;
            boolean supportedFile;
            try {
                supportedFile = adapter.inspect(fileItem).isSupported();
            } catch (Exception ex) {
                context.log("[forge.dataset] [FolderAdapter] Inspection failed for "
                        + file.getAbsolutePath() + ": " + ex.getMessage());
                continue;
            }
            if (!supportedFile) continue;
            java.util.function.Consumer<NormalizedSample> childSink = sample -> {
                if (sample != null && !sample.getMetadata().containsKey(
                        eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SOURCE_FORMAT)) {
                    String ext = AdapterSupport.ext(file);
                    eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.applyProvenance(
                            sample, ext.isEmpty() ? "unknown" : ext, null, file.getAbsolutePath(), null);
                }
                if (sample != null && !sample.getMetadata().containsKey(
                        eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SOURCE_SPLIT)) {
                    try {
                        String relative = folder.toPath().toAbsolutePath().normalize()
                                .relativize(filePath.toAbsolutePath().normalize()).toString();
                        String inferred = eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata
                                .inferSplitFromPath(relative);
                        if (inferred != null && ("validation".equals(inferred) || folderHasOfficialValidation[0])) {
                            sample.getMetadata().put(
                                    eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SOURCE_SPLIT, inferred);
                        } else if ("training".equals(inferred)) {
                            sample.getMetadata().put(
                                    eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SPLIT_INFERENCE_SUPPRESSED,
                                    true);
                        }
                    } catch (Exception ignored) {}
                }
                sink.accept(sample);
            };
            try {
                if (adapter instanceof StreamingDatasetSourceAdapter) {
                    ((StreamingDatasetSourceAdapter) adapter).stream(fileItem, context, childSink);
                } else {
                    List<NormalizedSample> converted = adapter.convert(fileItem, context);
                    if (converted != null) for (NormalizedSample s : converted) childSink.accept(s);
                }
            } catch (AdapterSupport.ResourceLimitException | AdapterSupport.UnsupportedDocumentException ex) {
                // A single unextractable or oversized child file must not discard the rest of
                // the folder; log the explicit limitation and continue with other files.
                context.log("[forge.dataset] [FolderAdapter] Skipping child file " + file.getAbsolutePath()
                        + ": " + ex.getMessage());
            } catch (Exception ex) {
                context.log("[forge.dataset] [FolderAdapter] Child file extraction failed "
                        + file.getAbsolutePath() + ": " + ex.getMessage());
            }
        }
    }

    /**
     * Safe recursive scan: symlinks are excluded (never traversed or read) and every
     * accepted path must be lexically within the root and not resolve outside it.
     */
    private List<Path> scanFolderFiles(File folder) {
        Path root;
        Path realRoot;
        try {
            root = folder.toPath().toAbsolutePath().normalize();
            realRoot = root.toRealPath();
        } catch (Exception e) {
            return new ArrayList<>();
        }
        try (Stream<Path> walk = Files.walk(root)) {
            return walk
                    .filter(p -> !Files.isSymbolicLink(p))
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> {
                        try {
                            Path real = p.toRealPath();
                            return real.startsWith(realRoot);
                        } catch (Exception e) {
                            return false;
                        }
                    })
                    .sorted()
                    .collect(Collectors.toList());
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }
}
