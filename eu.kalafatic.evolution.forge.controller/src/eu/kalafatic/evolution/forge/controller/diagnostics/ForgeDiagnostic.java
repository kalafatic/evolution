package eu.kalafatic.evolution.forge.controller.diagnostics;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Unified diagnostic model for Forge training/resource failures.
 *
 * <p>A single structure that can be rendered as a chat bubble, a notification, a Training
 * Monitor diagnostic entry, or a persisted audit record. It carries both the human-readable
 * explanation and the technical detail, plus the recovery actions that are actually
 * executable for the reported condition. This class is intentionally free of any JSON
 * library dependency (the caller serializes it using its own JSON implementation, with
 * non-finite numeric handling applied at that boundary).</p>
 */
public final class ForgeDiagnostic {

    public String diagnosticId = UUID.randomUUID().toString();
    public String globalSessionId = "";
    public String trainingRunId = "";
    public long timestampMs = System.currentTimeMillis();
    public ForgeDiagnosticSeverity severity = ForgeDiagnosticSeverity.WARNING;
    public String component = "forge.training";
    public String executionPhase = "";
    public ForgeDiagnosticCategory category = ForgeDiagnosticCategory.UNKNOWN_EXECUTION_FAILURE;

    public String title = "";
    public String explanation = "";
    public String technicalDetails = "";

    public String affectedResource = "";
    public long requiredAmount = -1;   // -1 = unknown
    public long availableAmount = -1;  // -1 = unknown

    public boolean recoverable;
    public final List<ForgeRecoveryAction> recoveryActions = new ArrayList<>();
    public ForgeRecoveryAction recommendedAction;
    public boolean requiresConfirmation = true;

    public ForgeDiagnostic() {}

    public ForgeDiagnostic(ForgeDiagnosticCategory category, ForgeDiagnosticSeverity severity,
                           String title, String explanation) {
        this.category = category;
        this.severity = severity;
        this.title = title;
        this.explanation = explanation;
        this.recoverable = category.isRecoverable();
    }

    /** Adds a recovery action (idempotent). */
    public ForgeDiagnostic withAction(ForgeRecoveryAction action) {
        if (action != null && !recoveryActions.contains(action)) {
            recoveryActions.add(action);
        }
        return this;
    }

    /** Human-readable multi-line message suitable for a chat bubble or notification. */
    public String toUserMessage() {
        StringBuilder sb = new StringBuilder();
        if (title != null && !title.isEmpty()) {
            sb.append(title).append("\n\n");
        }
        if (explanation != null && !explanation.isEmpty()) {
            sb.append(explanation).append("\n\n");
        }
        if (requiredAmount >= 0 || availableAmount >= 0) {
            sb.append("Required: ").append(amount(requiredAmount))
              .append("  |  Available: ").append(amount(availableAmount)).append("\n\n");
        }
        if (!recoveryActions.isEmpty()) {
            sb.append("Available options:\n");
            int i = 1;
            for (ForgeRecoveryAction a : recoveryActions) {
                sb.append(i++).append(". ").append(a.getLabel()).append("\n   ")
                  .append(a.getExplanation()).append("\n");
            }
            if (recommendedAction != null) {
                sb.append("\nRecommended: ").append(recommendedAction.getLabel()).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private static String amount(long v) {
        return v < 0 ? "unknown" : (v + " bytes");
    }
}

