package eu.kalafatic.evolution.forge.model.inference;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import java.util.Arrays;

public class InferenceResult {
    public enum TerminationReason {
        /** Model emitted the EOS token. */
        EOS_REACHED,
        /** Generation stopped because the requested maximum number of new tokens was produced. */
        MAX_NEW_TOKENS,
        /** Generation stopped because the model context window was exhausted (legacy name). */
        MAX_TOKENS_REACHED,
        /** Generation stopped because a caller-specified stop token was produced. */
        STOP_SEQUENCE,
        /** Generation was cancelled by the caller. */
        CANCELLED,
        /** Generation exceeded its configured time budget. */
        TIMEOUT,
        /** Generation failed with an error; partial output is not valid model evidence. */
        ERROR
    }

    private final int[] generatedTokenIds;
    private final String generatedText;
    private final Tensor lastLogits;
    private final int generatedTokenCount;
    private final long executionTimeMs;
    private final TerminationReason terminationReason;

    public InferenceResult(int[] generatedTokenIds, String generatedText, Tensor lastLogits,
                           int generatedTokenCount, long executionTimeMs, TerminationReason terminationReason) {
        this.generatedTokenIds = generatedTokenIds != null ? generatedTokenIds.clone() : new int[0];
        this.generatedText = generatedText != null ? generatedText : "";
        this.lastLogits = lastLogits;
        this.generatedTokenCount = generatedTokenCount;
        this.executionTimeMs = executionTimeMs;
        this.terminationReason = terminationReason != null ? terminationReason : TerminationReason.MAX_NEW_TOKENS;
    }

    public int[] getGeneratedTokenIds() {
        return generatedTokenIds.clone();
    }

    public String getGeneratedText() {
        return generatedText;
    }

    public Tensor getLastLogits() {
        return lastLogits;
    }

    public int getGeneratedTokenCount() {
        return generatedTokenCount;
    }

    public long getExecutionTimeMs() {
        return executionTimeMs;
    }

    public TerminationReason getTerminationReason() {
        return terminationReason;
    }

    /**
     * True ONLY for genuine maximum-token truncation (requested new-token cap or the model
     * context limit). Only these terminations may be exempted from the evaluator's
     * sentence-boundary requirement. EOS, stop-sequence, cancellation, timeout and error are
     * NOT truncation.
     */
    public boolean isTruncation() {
        return terminationReason == TerminationReason.MAX_NEW_TOKENS
                || terminationReason == TerminationReason.MAX_TOKENS_REACHED;
    }

    /**
     * True when the result may be used as semantic-quality evidence. Cancelled, timed-out
     * and errored generations must never be accepted as evidence about model quality.
     */
    public boolean isSemanticEvidenceEligible() {
        return terminationReason != TerminationReason.CANCELLED
                && terminationReason != TerminationReason.TIMEOUT
                && terminationReason != TerminationReason.ERROR;
    }

    @Override
    public String toString() {
        return String.format("InferenceResult[tokens=%d, text='%s', reason=%s, timeMs=%d]",
                generatedTokenCount, generatedText, terminationReason, executionTimeMs);
    }
}
