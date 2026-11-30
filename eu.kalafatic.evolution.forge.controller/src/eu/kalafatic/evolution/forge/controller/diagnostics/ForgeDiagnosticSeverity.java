package eu.kalafatic.evolution.forge.controller.diagnostics;

/**
 * Severity of a Forge diagnostic, controlling how prominently it is surfaced.
 */
public enum ForgeDiagnosticSeverity {

    /** Informational only; training can proceed unchanged. */
    INFO,
    /** A recoverable condition requiring the user's awareness. */
    WARNING,
    /** A blocking condition; training cannot proceed without intervention or a strategy change. */
    ERROR
}
