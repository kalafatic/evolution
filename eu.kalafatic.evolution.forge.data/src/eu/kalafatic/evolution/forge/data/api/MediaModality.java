package eu.kalafatic.evolution.forge.data.api;

/**
 * Modality of a source asset or media reference. Multimodal support is an explicit contract:
 * extraction/understanding capabilities for a modality must be implemented and verified
 * independently before any content from that modality is used as training text.
 */
public enum MediaModality {
    TEXT,
    IMAGE,
    AUDIO,
    VIDEO,
    DOCUMENT,
    STRUCTURED,
    MIXED,
    UNKNOWN
}
