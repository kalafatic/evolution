package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.impl.source.DatasetMetadataFilter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Universal source adapter for plain text, Markdown, code, XML, HTML, and document files.
 * Ignores metadata and documentation files (README, LICENSE, NOTICE, etc.).
 */
public class TextAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        String type = item.getType() != null ? item.getType().trim().toUpperCase() : "";
        String path = item.getPath().trim().toLowerCase();

        // Structured/container formats are handled by their dedicated adapters; never let the
        // generic text adapter claim them as raw UTF-8 blobs.
        if (path.endsWith(".json") || path.endsWith(".jsonl") || path.endsWith(".parquet") ||
            path.endsWith(".csv") || path.endsWith(".tsv") || path.endsWith(".evodata") ||
            path.endsWith(".html") || path.endsWith(".htm") || path.endsWith(".xhtml") ||
            path.endsWith(".xml") || path.endsWith(".xsd") || path.endsWith(".xsl") ||
            path.endsWith(".md") || path.endsWith(".markdown") || path.endsWith(".mdx") ||
            path.endsWith(".yaml") || path.endsWith(".yml") || path.endsWith(".toml") ||
            path.endsWith(".ini") || path.endsWith(".properties") ||
            path.endsWith(".docx") || path.endsWith(".pptx") || path.endsWith(".xlsx") ||
            path.endsWith(".odt") || path.endsWith(".ods") || path.endsWith(".odp") ||
            path.endsWith(".pdf") || path.endsWith(".doc") || path.endsWith(".rtf") ||
            path.endsWith(".epub") || path.endsWith(".ppt") || path.endsWith(".xls") ||
            path.endsWith(".zip") || path.endsWith(".tar") || path.endsWith(".gz") ||
            path.endsWith(".tgz")) {
            return false;
        }

        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory() && !"FILE".equals(type)) {
            return false;
        }
        if (f.exists() && DatasetMetadataFilter.isMetadataFile(f)) {
            return false;
        }

        boolean knownText = path.endsWith(".txt") || path.endsWith(".text") || path.endsWith(".log")
                || path.endsWith(".java") || path.endsWith(".py") || path.endsWith(".cpp")
                || path.endsWith(".c") || path.endsWith(".h") || path.endsWith(".cs")
                || path.endsWith(".js") || path.endsWith(".ts") || path.endsWith(".go")
                || path.endsWith(".rs") || path.endsWith(".rb") || path.endsWith(".sh")
                || path.endsWith(".sql") || path.endsWith(".adoc") || path.endsWith(".rst")
                || path.endsWith(".tex") || path.endsWith(".bib");
        if (knownText) return true;
        if ("TEXT".equals(type) || "DOCUMENT".equals(type)) return true;
        if ("FILE".equals(type) && f.exists() && f.isFile()) {
            // Unknown extension: accept only if the content is plausibly UTF-8 text (not
            // binary). This makes format detection content-aware instead of blindly decoding
            // arbitrary binaries as text.
            return AdapterSupport.looksLikeText(f);
        }
        return false;
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        if (item == null || item.getPath() == null) {
            return new DatasetInspection(item, "TextAdapter", false, 0, "text", false, "Path is null");
        }
        File file = new File(item.getPath());
        boolean exists = file.exists() && file.isFile();
        boolean isMetadata = exists && DatasetMetadataFilter.isMetadataFile(file);
        boolean supported = exists && !isMetadata;
        long size = supported ? file.length() : 0;
        String details = isMetadata ? "Ignored metadata file" : (exists ? "Text File Source" : "File does not exist");

        return new DatasetInspection(item, "TextAdapter", exists, size, "text", supported, details);
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        if (item == null || item.getPath() == null) return samples;

        File file = new File(item.getPath());
        if (!file.exists() || !file.isFile() || DatasetMetadataFilter.isMetadataFile(file)) {
            context.log("[forge.dataset] [TextAdapter] Ignored or missing file: " + item.getPath());
            return samples;
        }

        context.log("[forge.dataset] Preparing source Text: " + file.getName());
        if (file.length() > LargeDocumentChunker.maxSafeInMemoryBytes()) {
            throw new AdapterSupport.ResourceLimitException("TextAdapter: convert() cannot materialize a document of "
                    + file.length() + " bytes safely in heap; use the streaming adapter path");
        }
        String text = Files.readString(file.toPath(), StandardCharsets.UTF_8).trim();
        if (!text.isEmpty()) {
            NormalizedSample sample = NormalizedSample.createTextSample(text, file.getName());
            AdapterSupport.applyCommon(sample, file, AdapterSupport.ext(file), "text/plain", 1.0, null);
            eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.addTransformation(sample, "text-read-trim");
            samples.add(sample);
        }

        context.log("[forge.dataset] Text Parsed 1 sample (" + text.length() + " chars)");
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       Consumer<NormalizedSample> sink) throws Exception {
        if (item == null || item.getPath() == null) return;
        File file = new File(item.getPath());
        if (!file.exists() || !file.isFile() || DatasetMetadataFilter.isMetadataFile(file)) {
            if (context != null) context.log("[forge.dataset] [TextAdapter] Ignored or missing file: " + item.getPath());
            return;
        }
        if (file.length() <= LargeDocumentChunker.chunkChars()) {
            for (NormalizedSample s : convert(item, context)) sink.accept(s);
            return;
        }
        if (context != null) context.log("[forge.dataset] Preparing large source Text (streaming chunks): " + file.getName());
        LargeDocumentChunker.streamPlainText(file, context, sink, false);
    }
}
