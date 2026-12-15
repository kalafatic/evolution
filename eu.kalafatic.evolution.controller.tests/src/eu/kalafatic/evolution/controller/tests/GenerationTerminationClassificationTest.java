package eu.kalafatic.evolution.controller.tests;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * B1 regression tests: generation termination classification.
 *
 * <p>Every explicit termination reason must be produced by the inference engine and
 * propagated correctly; only genuine maximum-token truncation (MAX_NEW_TOKENS /
 * legacy context-limit MAX_TOKENS_REACHED) may be treated as a truncation exemption, and
 * cancelled/timed-out/errored generations must never count as valid semantic evidence.</p>
 */
public class GenerationTerminationClassificationTest {

    private final ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();

    private SimpleBPETokenizer tokenizer() {
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train("The quick brown fox jumps over the lazy dog. Evolution is a native inference platform.", 256);
        return tok;
    }

    private static EvoLlmModel smallModel(SimpleBPETokenizer tok) {
        EvoLlmModel model = new EvoLlmModel(tok.getVocabSize(), 8, 2, 1, 16, 16, EvoLlmArchitecture.POSITIONAL_ROPE);
        model.getIdToToken().putAll(tok.getInvVocab());
        return model;
    }

    /** Forces greedy argmax to a chosen token id (single-block passthrough construction). */
    private static void forceGreedyArgmax(EvoLlmModel model, int targetId) {
        List<Tensor> params = model.parameters();
        int dModel = model.getDModel();
        Arrays.fill(params.get(0).getData(), 1.0f);
        for (int i = 2; i <= 5; i++) Arrays.fill(params.get(i).getData(), 0.0f);
        for (int i = 7; i <= 9; i++) Arrays.fill(params.get(i).getData(), 0.0f);
        float[] lmHead = params.get(params.size() - 1).getData();
        Arrays.fill(lmHead, 0.0f);
        int vocab = model.getVocabSize();
        for (int d = 0; d < dModel; d++) {
            lmHead[d * vocab + targetId] = 1000.0f;
        }
    }

    @Test
    public void everyTerminationReasonIsClassifiedCorrectly() {
        for (InferenceResult.TerminationReason reason : InferenceResult.TerminationReason.values()) {
            InferenceResult r = new InferenceResult(new int[0], "", null, 0, 0, reason);
            boolean expectedTruncation = reason == InferenceResult.TerminationReason.MAX_NEW_TOKENS
                    || reason == InferenceResult.TerminationReason.MAX_TOKENS_REACHED;
            assertEquals("isTruncation for " + reason, expectedTruncation, r.isTruncation());
            boolean expectedEligible = reason != InferenceResult.TerminationReason.CANCELLED
                    && reason != InferenceResult.TerminationReason.TIMEOUT
                    && reason != InferenceResult.TerminationReason.ERROR;
            assertEquals("isSemanticEvidenceEligible for " + reason, expectedEligible,
                    r.isSemanticEvidenceEligible());
        }
    }

    @Test
    public void eosTokenStopsGenerationWithEosReason() {
        SimpleBPETokenizer tok = tokenizer();
        EvoLlmModel model = smallModel(tok);
        forceGreedyArgmax(model, tok.getEosTokenId());
        InferenceResult r = engine.generate(model, InferenceRequest.builder()
                .inputIds(new int[]{1}).maxTokens(8).temperature(0.0f).build(), tok);
        assertEquals(InferenceResult.TerminationReason.EOS_REACHED, r.getTerminationReason());
        assertTrue(r.isSemanticEvidenceEligible());
        assertFalse(r.isTruncation());
    }

    @Test
    public void maxTokensCapStopsGenerationWithMaxNewTokensReason() {
        SimpleBPETokenizer tok = tokenizer();
        EvoLlmModel model = smallModel(tok);
        forceGreedyArgmax(model, tok.getUnkTokenId());
        InferenceResult r = engine.generate(model, InferenceRequest.builder()
                .inputIds(new int[]{1}).maxTokens(5).temperature(0.0f).build(), tok);
        assertEquals(InferenceResult.TerminationReason.MAX_NEW_TOKENS, r.getTerminationReason());
        assertEquals(5, r.getGeneratedTokenCount());
        assertTrue(r.isTruncation());
        assertTrue(r.isSemanticEvidenceEligible());
    }

    @Test
    public void configuredStopTokenProducesStopSequenceReason() {
        SimpleBPETokenizer tok = tokenizer();
        EvoLlmModel model = smallModel(tok);
        // Pick an ordinary token id that is not EOS and not forbidden for sampling.
        int stopId = 10;
        forceGreedyArgmax(model, stopId);
        InferenceResult r = engine.generate(model, InferenceRequest.builder()
                .inputIds(new int[]{1}).maxTokens(8).temperature(0.0f)
                .addStopTokenId(stopId).build(), tok);
        assertEquals(InferenceResult.TerminationReason.STOP_SEQUENCE, r.getTerminationReason());
        assertFalse("stop-sequence termination is not maximum-token truncation", r.isTruncation());
        assertTrue(r.isSemanticEvidenceEligible());
    }

    @Test
    public void preCancelledRequestProducesCancelledReasonAndIsNotEvidence() {
        SimpleBPETokenizer tok = tokenizer();
        EvoLlmModel model = smallModel(tok);
        AtomicBoolean cancelled = new AtomicBoolean(true);
        InferenceResult r = engine.generate(model, InferenceRequest.builder()
                .inputIds(new int[]{1}).maxTokens(8).temperature(0.0f)
                .cancellationFlag(cancelled).build(), tok);
        assertEquals(InferenceResult.TerminationReason.CANCELLED, r.getTerminationReason());
        assertFalse(r.isSemanticEvidenceEligible());
        assertFalse(r.isTruncation());
    }

    @Test
    public void expiredTimeoutProducesTimeoutReasonAndIsNotEvidence() {
        SimpleBPETokenizer tok = tokenizer();
        EvoLlmModel model = new EvoLlmModel(tok.getVocabSize(), 128, 4, 2, 256, 64, EvoLlmArchitecture.POSITIONAL_ROPE);
        int[] prompt = new int[64];
        Arrays.fill(prompt, 3);
        InferenceResult r = engine.generate(model, InferenceRequest.builder()
                .inputIds(prompt).maxTokens(16).temperature(0.0f).timeoutMs(1).build(), tok);
        assertEquals(InferenceResult.TerminationReason.TIMEOUT, r.getTerminationReason());
        assertFalse("timed-out generation must not count as semantic evidence", r.isSemanticEvidenceEligible());
        assertFalse("timeout is not a maximum-token truncation", r.isTruncation());
    }

    @Test
    public void errorTerminationIsNeverSemanticEvidence() {
        InferenceResult r = new InferenceResult(new int[]{3}, "", null, 1, 0,
                InferenceResult.TerminationReason.ERROR);
        assertFalse(r.isSemanticEvidenceEligible());
        assertFalse(r.isTruncation());
    }
}
