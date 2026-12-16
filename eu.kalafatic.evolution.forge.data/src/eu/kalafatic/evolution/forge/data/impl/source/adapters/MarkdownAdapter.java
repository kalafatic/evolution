package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Markdown adapter preserving headings, lists, code fences and tables as structured text.
 * Markdown content is not stripped to plain text: structural markers are retained so
 * downstream training sees document organization.
 */
public class MarkdownAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        String ext = AdapterSupport.ext(f);
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        return ext.equals("md") || ext.equals("markdown") || ext.equals("mdx") || "MARKDOWN".equals(type);
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        return AdapterSupport.inspect(item, "MarkdownAdapter", "markdown", "text/markdown", true, "Markdown document");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        File file = new File(item.getPath());
        if (!file.isFile()) return samples;
        if (file.length() > LargeDocumentChunker.maxSafeInMemoryBytes()) {
            throw new AdapterSupport.ResourceLimitException("MarkdownAdapter: convert() cannot materialize a document of "
                    + file.length() + " bytes safely in heap; use the streaming adapter path");
        }
        String text = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        text = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (text.isEmpty()) return samples;
        int headings = 0, codeFences = 0, listItems = 0, tableRows = 0;
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.startsWith("#")) headings++;
            else if (t.startsWith("```") || t.startsWith("~~~")) codeFences++;
            else if (t.startsWith("- ") || t.startsWith("* ") || t.matches("\\d+\\.\\s+.*")) listItems++;
            else if (t.startsWith("|") && t.endsWith("|")) tableRows++;
        }
        NormalizedSample sample = AdapterSupport.textSample(text, file, "markdown", "text/markdown", 1.0, null,
                AdapterSupport.map("structure", Map.of("headings", headings,
                        "codeFences", codeFences / 2, "listItems", listItems, "tableRows", tableRows)));
        CanonicalSampleMetadata.addTransformation(sample, "line-ending-normalization");
        samples.add(sample);
        context.log("[forge.dataset] [MarkdownAdapter] Parsed " + file.getName() + ": " + text.length() + " chars");
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       Consumer<NormalizedSample> sink) throws Exception {
        if (item == null || item.getPath() == null) return;
        File file = new File(item.getPath());
        if (!file.isFile()) return;
        if (file.length() <= LargeDocumentChunker.chunkChars()) {
            for (NormalizedSample s : convert(item, context)) sink.accept(s);
            return;
        }
        if (context != null) context.log("[forge.dataset] [MarkdownAdapter] Streaming large document in chunks: " + file.getName());
        LargeDocumentChunker.streamPlainText(file, context, sink, true);
    }
}
