package eu.kalafatic.evolution.forge.data.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Canonical reference to a non-text medium associated with a document/sample (image, audio,
 * video or OCR/transcript derivative). It preserves provenance, modality, source URI/location,
 * timing and processing status instead of converting multimodal data into meaningless text.
 * A reference with status {@code UNSUPPORTED}/{@code METADATA_ONLY} documents that the modality
 * was detected but no extraction/understanding was performed.
 */
public final class MediaAssetReference {
    public final MediaModality modality;
    public final String sourceUri;
    public final String sourceLocation;
    public final Long timestampStartMs;
    public final Long timestampEndMs;
    /** "EXTRACTED", "OCR_AVAILABLE", "TRANSCRIBED", "METADATA_ONLY", "UNSUPPORTED". */
    public final String processingStatus;
    public final Map<String, Object> metadata;

    public MediaAssetReference(MediaModality modality, String sourceUri, String sourceLocation,
                               Long timestampStartMs, Long timestampEndMs, String processingStatus,
                               Map<String, Object> metadata) {
        this.modality = modality != null ? modality : MediaModality.UNKNOWN;
        this.sourceUri = sourceUri;
        this.sourceLocation = sourceLocation;
        this.timestampStartMs = timestampStartMs;
        this.timestampEndMs = timestampEndMs;
        this.processingStatus = processingStatus != null ? processingStatus : "UNSUPPORTED";
        this.metadata = metadata != null ? new LinkedHashMap<>(metadata) : new LinkedHashMap<>();
    }

    public Map<String, Object> toMetadataMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("modality", modality.name());
        if (sourceUri != null) m.put("sourceUri", sourceUri);
        if (sourceLocation != null) m.put("sourceLocation", sourceLocation);
        if (timestampStartMs != null) m.put("timestampStartMs", timestampStartMs);
        if (timestampEndMs != null) m.put("timestampEndMs", timestampEndMs);
        m.put("processingStatus", processingStatus);
        if (!metadata.isEmpty()) m.put("metadata", new LinkedHashMap<>(metadata));
        return m;
    }
}
