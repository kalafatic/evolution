package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Universal source adapter for Git repositories and local git working trees.
 */
public class GitAdapter implements StreamingDatasetSourceAdapter {

    private final SourceAdapterRegistry registry;

    public GitAdapter() {
        this(null);
    }

    public GitAdapter(SourceAdapterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        String type = item.getType() != null ? item.getType().trim().toUpperCase() : "";
        String path = item.getPath().trim();

        if ("GIT".equals(type) || "GIT_REPOSITORY".equals(type)) {
            return true;
        }

        if (path.endsWith(".git") || path.startsWith("git@") || (path.startsWith("http") && path.contains("git"))) {
            return true;
        }

        File f = new File(path);
        if (f.exists() && f.isDirectory() && new File(f, ".git").exists()) {
            return true;
        }

        return false;
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        if (item == null || item.getPath() == null) {
            return new DatasetInspection(item, "GitAdapter", false, 0, "git", false, "Path is null");
        }
        File file = new File(item.getPath());
        boolean exists = file.exists() && file.isDirectory();
        long size = exists ? file.length() : 0;
        return new DatasetInspection(item, "GitAdapter", exists, size, "git", exists, exists ? "Git Repository Source" : "Directory does not exist");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        stream(item, context, samples::add);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       java.util.function.Consumer<NormalizedSample> sink) throws Exception {
        if (item == null || item.getPath() == null) return;
        File dir = new File(item.getPath());
        if (!dir.exists() || !dir.isDirectory()) {
            context.log("[forge.dataset] [GitAdapter] Directory not found: " + item.getPath());
            return;
        }
        context.log("[forge.dataset] Preparing Git repository source: " + dir.getName());
        SourceAdapterRegistry activeRegistry = registry != null ? registry : SourceAdapterRegistry.createDefaultRegistry();
        long[] emitted = new long[]{0};
        try (Stream<Path> stream = Files.walk(dir.toPath())) {
            List<Path> files = stream.filter(p -> !Files.isSymbolicLink(p))
                    .filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> !p.toString().contains("/.git/") && !p.toString().contains("\\.git\\")
                              && !p.toString().contains("/target/") && !p.toString().contains("\\target\\"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                if (context.isCancelled()) break;
                DatasetItem childItem = new DatasetItem(true, file.toAbsolutePath().toString(), "FILE");
                DatasetSourceAdapter childAdapter = activeRegistry.findAdapter(childItem);
                if (childAdapter != null && !(childAdapter instanceof GitAdapter)) {
                    java.util.function.Consumer<NormalizedSample> countingSink = s -> { emitted[0]++; sink.accept(s); };
                    if (childAdapter instanceof StreamingDatasetSourceAdapter) {
                        ((StreamingDatasetSourceAdapter) childAdapter).stream(childItem, context, countingSink);
                    } else {
                        List<NormalizedSample> childSamples = childAdapter.convert(childItem, context);
                        if (childSamples != null) for (NormalizedSample s : childSamples) countingSink.accept(s);
                    }
                } else if (file.toString().endsWith(".txt") || file.toString().endsWith(".md") || file.toString().endsWith(".java")) {
                    String content = Files.readString(file, StandardCharsets.UTF_8).trim();
                    if (!content.isEmpty()) {
                        emitted[0]++;
                        sink.accept(NormalizedSample.createTextSample(content, file.getFileName().toString()));
                    }
                }
            }
        }
        context.log("[forge.dataset] Git Repository Parsed " + emitted[0] + " samples from " + dir.getName());
    }
}
