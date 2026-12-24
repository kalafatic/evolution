package eu.kalafatic.evolution.controller.clean;

import java.util.Locale;

/**
 * Unified CLEAN scopes (family contract). GLOBAL applies the complete policy;
 * contextual scopes limit cleanup to their own categories so a context action
 * never deletes unrelated data.
 */
public enum CleanScope {
    GLOBAL,
    SETTINGS,
    SESSIONS_CHATS,
    PROJECTS,
    REPOSITORIES,
    EVO_MODELS;

    public boolean includes(CleanCategory category) {
        if (category == null) {
            return false;
        }
        return switch (this) {
            case GLOBAL -> true;
            case SETTINGS -> category == CleanCategory.SETTINGS;
            case SESSIONS_CHATS -> category == CleanCategory.SESSIONS
                    || category == CleanCategory.CHATS;
            case PROJECTS -> category == CleanCategory.PROJECTS;
            case REPOSITORIES -> category == CleanCategory.REPOSITORY_REGISTRATIONS;
            case EVO_MODELS -> category == CleanCategory.EVO_MODEL_REGISTRATIONS
                    || category == CleanCategory.EVO_MODEL_ARTIFACTS;
        };
    }

    /** Parses a scope name; blank means GLOBAL, unknown values are rejected. */
    public static CleanScope parse(String value) {
        if (value == null || value.isBlank()) {
            return GLOBAL;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if ("SESSIONS".equals(normalized) || "CHATS".equals(normalized)
                || "SESSIONS_CHAT".equals(normalized)) {
            return SESSIONS_CHATS;
        }
        if ("PROJECT".equals(normalized)) {
            return PROJECTS;
        }
        if ("REPOSITORY".equals(normalized)
                || "REPOSITORY_REGISTRATIONS".equals(normalized)) {
            return REPOSITORIES;
        }
        if ("EVO_MODEL".equals(normalized) || "MODELS".equals(normalized)) {
            return EVO_MODELS;
        }
        for (CleanScope scope : values()) {
            if (scope.name().equals(normalized)) {
                return scope;
            }
        }
        throw new IllegalArgumentException("Unknown CLEAN scope: " + value);
    }
}
