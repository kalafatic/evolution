package eu.kalafatic.evolution.supervisor.selfdev;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import eu.kalafatic.evolution.supervisor.DevelopmentTask;

/**
 * TEIP-backed EVO planner.
 *
 * <p>Reuses the existing {@link TeipDelivery} transport: it submits a read-only
 * analysis instruction to the EVO TEIP endpoint, polls the execution and parses
 * the structured proposal from the execution result. It never assigns write
 * scope and never approves its own output.</p>
 */
public final class TeipEvoPlanner implements EvoPlanner {

    private static final long POLL_INTERVAL_MS = 1_000L;
    private static final int MAX_EVIDENCE_ITEMS = 40;
    private static final int MAX_DETAIL = 600;

    private final TeipDelivery delivery;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public TeipEvoPlanner(TeipDelivery delivery) {
        this.delivery = delivery;
    }

    @Override
    public DevelopmentProposal propose(File workspace, File sourceRepository,
                                       DevelopmentTask task, EvidenceReport evidence,
                                       String correlationId, long timeoutSeconds) throws Exception {
        cancelled.set(false);
        String instruction = buildInstruction(task, evidence);
        if (delivery == null) {
            throw new PlanningFailureException(PlanningFailureException.Category.EXECUTION_FAILED,
                    "No TEIP transport is configured for EVO planning", null,
                    instruction, null, false);
        }
        TeipDelivery.Submission submission;
        try {
            submission = delivery.submitAnalysis(workspace, sourceRepository, instruction,
                    correlationId);
        } catch (UnsupportedOperationException e) {
            throw new PlanningFailureException(PlanningFailureException.Category.EXECUTION_FAILED,
                    "The configured TEIP transport does not support analysis submissions: "
                            + e.getMessage(), e, instruction, null, false);
        } catch (Exception e) {
            boolean retryable = !looksLikeModelUnavailable(String.valueOf(e.getMessage()));
            throw new PlanningFailureException(
                    retryable ? PlanningFailureException.Category.EXECUTION_FAILED
                            : PlanningFailureException.Category.MODEL_UNAVAILABLE,
                    "EVO analysis submission failed: " + e.getMessage(), e,
                    instruction, null, retryable);
        }
        String executionId = submission.executionId();
        long deadline = System.currentTimeMillis() + Math.max(1L, timeoutSeconds) * 1000L;
        while (true) {
            if (cancelled.get()) {
                cancelQuietly(executionId, "planning cancelled");
                throw new PlanningFailureException(PlanningFailureException.Category.CANCELLED,
                        "EVO planning was cancelled", null, instruction, null, false);
            }
            if (System.currentTimeMillis() >= deadline) {
                cancelQuietly(executionId, "planning timed out");
                throw new PlanningFailureException(PlanningFailureException.Category.TIMED_OUT,
                        "EVO planning timed out after " + timeoutSeconds + "s", null,
                        instruction, null, true);
            }
            TeipDelivery.State state;
            try {
                state = delivery.poll(executionId);
            } catch (Exception e) {
                throw new PlanningFailureException(
                        PlanningFailureException.Category.EXECUTION_FAILED,
                        "EVO planning status request failed: " + e.getMessage(), e,
                        instruction, null, true);
            }
            if (state != null && state.isTerminal()) {
                if (!state.isCompleted()) {
                    String message = "EVO planning reported " + state.status()
                            + (state.message() == null || state.message().isBlank()
                            ? "" : ": " + state.message());
                    boolean retryable = !looksLikeModelUnavailable(state.message());
                    throw new PlanningFailureException(
                            retryable ? PlanningFailureException.Category.EXECUTION_FAILED
                                    : PlanningFailureException.Category.MODEL_UNAVAILABLE,
                            message, null, instruction, state.message(), retryable);
                }
                String result;
                try {
                    result = delivery.result(executionId);
                } catch (Exception e) {
                    throw new PlanningFailureException(
                            PlanningFailureException.Category.EXECUTION_FAILED,
                            "EVO planning result request failed: " + e.getMessage(), e,
                            instruction, null, true);
                }
                try {
                    return DevelopmentProposal.parseDetailed(result);
                } catch (PlanningFailureException e) {
                    throw e.withInstruction(instruction);
                }
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelQuietly(executionId, "planning interrupted");
                throw new PlanningFailureException(PlanningFailureException.Category.CANCELLED,
                        "EVO planning was interrupted", e, instruction, null, false);
            }
        }
    }

    private static boolean looksLikeModelUnavailable(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("api key") || lower.contains("api token")
                || lower.contains("token is not configured") || lower.contains("access token")
                || lower.contains("requires api") || lower.contains("model not found")
                || lower.contains("model is not available")
                || lower.contains("authentication failed")
                || lower.contains("unauthorized");
    }

    @Override
    public void cancel() {
        cancelled.set(true);
    }

    private void cancelQuietly(String executionId, String reason) {
        try {
            delivery.cancel(executionId, reason);
        } catch (Exception ignored) {
        }
    }

    String buildInstruction(DevelopmentTask task, EvidenceReport evidence) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are the EVO analysis agent for a Supervisor-owned SELF-DEV session.\n");
        sb.append("Analyse the evidence and produce a development proposal. DO NOT modify files.\n");
        sb.append("Respond ONLY with one JSON object; no prose and no markdown fences.\n\n");
        sb.append("JSON schema:\n");
        sb.append("{\"taskId\":\"...\",\"fingerprint\":\"...\",\"solution\":\"...\",");
        sb.append("\"components\":[\"relative/path\"],\"risks\":[\"...\"],");
        sb.append("\"dependencies\":[\"task-id or external prerequisite\"],");
        sb.append("\"implementationSteps\":[\"...\"],");
        sb.append("\"acceptanceCriteria\":[\"...\"],");
        sb.append("\"machineAcceptance\":{\"requiredPaths\":[],\"forbiddenPaths\":[],\"requiredText\":[]},");
        sb.append("\"expectedImprovement\":\"...\",\"verificationStrategy\":\"...\",");
        sb.append("\"measurementPlan\":\"...\",\"behaviourPreservationPlan\":\"...\",");
        sb.append("\"regressionTestPlan\":\"...\",");
        sb.append("\"additionalProblems\":[{\"description\":\"...\",\"category\":\"CORRECTNESS\",");
        sb.append("\"severity\":\"HIGH\",\"components\":[],\"evidenceSummary\":\"...\"}]}\n\n");
        sb.append("The Supervisor validates and decides; do not include approval fields.\n\n");

        sb.append("TASK\n");
        sb.append("- id: ").append(value(task.getId())).append('\n');
        sb.append("- category: ").append(task.categoryOrFallback().name()).append('\n');
        sb.append("- severity: ").append(value(task.getSeverity())).append('\n');
        sb.append("- description: ").append(value(task.effectiveDescription())).append('\n');
        sb.append("- fingerprint: ").append(value(task.getFingerprint())).append('\n');
        sb.append("- components: ").append(task.getComponents()).append('\n');
        sb.append("- scope: ").append(task.getScope()).append('\n');
        sb.append("- verificationStrategy: ").append(value(task.getVerificationStrategy())).append('\n');
        if (task.categoryOrFallback().requiresMeasurement()) {
            sb.append("- constraint: provide before/after measurements for the same workload.\n");
        }
        if (task.categoryOrFallback().requiresBehaviourPreservation()) {
            sb.append("- constraint: explain why observable behaviour is preserved.\n");
        }
        if (task.categoryOrFallback().requiresRegressionTest()) {
            sb.append("- constraint: include a regression test for the defect.\n");
        }
        sb.append('\n');

        String rejection = RejectionDiagnostics.format(task);
        if (!rejection.isBlank()) {
            sb.append(rejection).append('\n');
        }

        if (evidence != null) {
            sb.append("EVIDENCE SUMMARY\n");
            sb.append("- reportId: ").append(value(evidence.getReportId())).append('\n');
            sb.append("- workspace: ").append(value(evidence.getWorkspace())).append('\n');
            sb.append("- sourceHead: ").append(value(evidence.getSourceHead())).append('\n');
            sb.append("- evidenceCount: ").append(evidence.getItems().size()).append('\n');
            sb.append("- countsByType: ").append(evidence.getCountsByType()).append('\n');
            sb.append("- missingSources: ").append(evidence.getMissingSources()).append('\n');
            sb.append("\nEVIDENCE ITEMS (bounded)\n");
            List<EvidenceItem> items = evidence.getItems();
            int emitted = 0;
            for (EvidenceItem item : items) {
                if (emitted++ >= MAX_EVIDENCE_ITEMS) {
                    break;
                }
                sb.append("- [").append(item.getType()).append('/').append(item.getSeverity())
                        .append("] ").append(value(item.getSummary()))
                        .append(" @ ").append(value(item.getLocation()))
                        .append(" :: ").append(trim(item.getDetail())).append('\n');
            }
            if (items.size() > MAX_EVIDENCE_ITEMS) {
                sb.append("- ... ").append(items.size() - MAX_EVIDENCE_ITEMS)
                        .append(" additional evidence items omitted\n");
            }
        }
        return sb.toString();
    }

    private static String value(Object value) {
        return value == null ? "null" : String.valueOf(value);
    }

    private static String trim(String value) {
        if (value == null) {
            return "";
        }
        String single = value.replace('\n', ' ').replace('\r', ' ').trim();
        return single.length() <= MAX_DETAIL ? single : single.substring(0, MAX_DETAIL);
    }
}
