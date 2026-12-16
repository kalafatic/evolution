package eu.kalafatic.evolution.forge.data.api;

import java.util.ArrayList;
import java.util.List;

/**
 * Canonical metadata contract attached to every prepared {@link NormalizedSample}.
 *
 * <p>The metadata map is serialized in {@code data.jsonl} and preserved across a
 * {@code .evodata} save/load round trip. It records provenance, original format, extraction
 * confidence/warnings and transformation history without destroying the source content.
 * All keys are optional; old artifacts without them remain valid (backward compatible).</p>
 */
public final class CanonicalSampleMetadata {

    private CanonicalSampleMetadata() {}

    public static final String SCHEMA_VERSION = "evodata-canonical-1";

    /** Original source file/archive path this sample was extracted from. */
    public static final String SOURCE_PATH = "sourcePath";
    /** Secondary location inside an archive / document (entry name, slide, sheet, page). */
    public static final String SOURCE_LOCATION = "sourceLocation";
    /** Format identifier: text, markdown, html, xml, json, jsonl, csv, tsv, yaml, toml,
     *  docx, pptx, xlsx, odt, ods, odp, zip, tar, gzip, evodata, etc. */
    public static final String SOURCE_FORMAT = "sourceFormat";
    /** Detected/assigned MIME type. */
    public static final String MIME_TYPE = "mimeType";
    /** Extraction confidence in [0,1]; 1.0 for lossless text adapters, lower for heuristic ones. */
    public static final String EXTRACTION_CONFIDENCE = "extractionConfidence";
    /** JSON array of explicit extraction warnings/limitations. */
    public static final String EXTRACTION_WARNINGS = "extractionWarnings";
    /** JSON object describing preserved structure (headings, tables, slides, sheets, ...). */
    public static final String STRUCTURE = "structure";
    /** JSON array of transformations applied (e.g. "unicode-nfc", "html-to-text"). */
    public static final String TRANSFORMATIONS = "transformations";
    /** Canonical metadata schema version. */
    public static final String SCHEMA = "canonicalSchema";
    /** Modality of the sample's primary content (see {@link MediaModality}). */
    public static final String MEDIA_MODALITY = "mediaModality";
    /** Structured list of {@link MediaAssetReference} maps associated with the sample. */
    public static final String MEDIA_REFERENCES = "mediaReferences";
    /** Extraction capability status for non-text media (e.g. METADATA_ONLY/UNSUPPORTED). */
    public static final String MEDIA_PROCESSING_STATUS = "mediaProcessingStatus";

    /** Ensures the canonical schema marker is present. */
    public static void ensureSchema(NormalizedSample sample) {
        if (sample != null) {
            sample.getMetadata().putIfAbsent(SCHEMA, SCHEMA_VERSION);
        }
    }

    /** Applies standard provenance fields, preserving values already set by a specialized adapter. */
    public static void applyProvenance(NormalizedSample sample, String format, String mimeType,
                                       String sourcePath, String sourceLocation) {
        if (sample == null) return;
        ensureSchema(sample);
        if (format != null) {
            sample.getMetadata().putIfAbsent(SOURCE_FORMAT, format);
            sample.getMetadata().putIfAbsent(MIME_TYPE, mimeType != null ? mimeType : guessMime(format));
        }
        if (sourcePath != null) sample.getMetadata().putIfAbsent(SOURCE_PATH, sourcePath);
        if (sourceLocation != null) sample.getMetadata().putIfAbsent(SOURCE_LOCATION, sourceLocation);
        sample.getMetadata().putIfAbsent(EXTRACTION_CONFIDENCE, 1.0);
        sample.getMetadata().putIfAbsent(EXTRACTION_WARNINGS, new ArrayList<String>());
    }

    /** Records an extraction warning without failing the sample. */
    @SuppressWarnings("unchecked")
    public static void addWarning(NormalizedSample sample, String warning) {
        if (sample == null || warning == null) return;
        Object existing = sample.getMetadata().get(EXTRACTION_WARNINGS);
        List<String> warnings = toStringList(existing);
        if (warnings == null) {
            warnings = new ArrayList<>();
        }
        sample.getMetadata().put(EXTRACTION_WARNINGS, warnings);
        warnings.add(warning);
    }

    /** Appends transformation identifiers to the sample's transformation history. */
    @SuppressWarnings("unchecked")
    public static void addTransformation(NormalizedSample sample, String transformation) {
        if (sample == null || transformation == null) return;
        Object existing = sample.getMetadata().get(TRANSFORMATIONS);
        List<String> transforms = toStringList(existing);
        if (transforms == null) {
            transforms = new ArrayList<>();
        }
        sample.getMetadata().put(TRANSFORMATIONS, transforms);
        if (!transforms.contains(transformation)) {
            transforms.add(transformation);
        }
    }

    private static List<String> toStringList(Object existing) {
        if (existing instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object v : list) if (v != null) out.add(String.valueOf(v));
            return out;
        }
        if (existing instanceof org.json.JSONArray arr) {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i));
            return out;
        }
        return null;
    }

    public static String guessMime(String format) {
        if (format == null) return "application/octet-stream";
        switch (format.toLowerCase(java.util.Locale.ROOT)) {
            case "text": case "txt": return "text/plain";
            case "markdown": case "md": return "text/markdown";
            case "html": return "text/html";
            case "xml": return "application/xml";
            case "json": return "application/json";
            case "jsonl": return "application/x-ndjson";
            case "csv": return "text/csv";
            case "tsv": return "text/tab-separated-values";
            case "yaml": case "yml": return "application/yaml";
            case "toml": return "application/toml";
            case "docx": return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "pptx": return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "xlsx": return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "odt": return "application/vnd.oasis.opendocument.text";
            case "ods": return "application/vnd.oasis.opendocument.spreadsheet";
            case "odp": return "application/vnd.oasis.opendocument.presentation";
            case "zip": return "application/zip";
            case "tar": return "application/x-tar";
            case "gzip": return "application/gzip";
            case "epub": return "application/epub+zip";
            case "pdf": return "application/pdf";
            case "evodata": return "application/vnd.evo.evodata+zip";
            case "parquet": return "application/vnd.apache.parquet";
            default: return "application/octet-stream";
        }
    }
}
