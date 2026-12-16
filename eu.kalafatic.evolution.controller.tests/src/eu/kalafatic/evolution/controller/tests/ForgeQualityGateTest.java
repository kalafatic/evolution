package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.quality.ForgeQualityGate;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for the publication gate (defect R2).
 *
 * <p>The Dec-11 run passed the numerical gate (loss 3.4151 &lt; unigram 7.1782) and a purely
 * structural generation check, then published under the {@code evo} alias while generating
 * incoherent text. Publication now requires an independent semantic verification stage in
 * addition to numerical and structural validation.</p>
 */
public class ForgeQualityGateTest {

    @Test
    public void numericalAndStructuralPassWithoutSemanticVerificationBlocksPublication() {
        ForgeQualityGate gate = ForgeQualityGate.evaluate(true, true, Boolean.TRUE, null);

        assertEquals("a structurally valid model without semantic evidence is NOT approved",
                ForgeQualityGate.Verdict.QUALITY_NOT_VERIFIED, gate.getVerdict());
        assertFalse("publication must be blocked", gate.isPublicationApproved());
        assertTrue(gate.passed(ForgeQualityGate.State.TRAINING_COMPLETED));
        assertTrue(gate.passed(ForgeQualityGate.State.NUMERIC_VALIDATION_PASSED));
        assertTrue(gate.passed(ForgeQualityGate.State.GENERATION_INTEGRITY_PASSED));
        assertFalse(gate.passed(ForgeQualityGate.State.SEMANTIC_QUALITY_VERIFIED));
        assertTrue(gate.passed(ForgeQualityGate.State.QUALITY_NOT_VERIFIED));
    }

    @Test
    public void numericFailureIsAFailureEvenWithStructuralAndSemanticPasses() {
        ForgeQualityGate gate = ForgeQualityGate.evaluate(true, false, Boolean.TRUE, null);
        assertEquals(ForgeQualityGate.Verdict.FAILED, gate.getVerdict());
        assertFalse(gate.isPublicationApproved());
    }

    @Test
    public void structuralGenerationFailureIsAFailure() {
        ForgeQualityGate gate = ForgeQualityGate.evaluate(true, true, Boolean.FALSE, null);
        assertEquals(ForgeQualityGate.Verdict.FAILED, gate.getVerdict());
        assertFalse(gate.isPublicationApproved());
        assertTrue(gate.getReasons().toString().contains("generation integrity"));
    }

    @Test
    public void generationValidationNotPerformedIsNotValidatedAndNeverPublished() {
        ForgeQualityGate gate = ForgeQualityGate.evaluate(true, true, null, null);
        assertEquals(ForgeQualityGate.Verdict.NOT_VALIDATED, gate.getVerdict());
        assertFalse(gate.isPublicationApproved());
    }

    @Test
    public void trainingNotCompletedIsAnError() {
        ForgeQualityGate gate = ForgeQualityGate.evaluate(false, true, Boolean.TRUE, null);
        assertEquals(ForgeQualityGate.Verdict.ERROR, gate.getVerdict());
        assertFalse(gate.isPublicationApproved());
    }

    @Test
    public void verifiedHeldOutSemanticsEnablesPublicationApproval() {
        java.util.List<String> generated = java.util.Arrays.asList(
                "A transformer model predicts the next token by attending to earlier tokens in the sequence.",
                "Attention lets the model weigh earlier tokens when it predicts the next token.");
        java.util.List<String> references = java.util.Arrays.asList(
                "A transformer model learns patterns from text by using attention over the input sequence.",
                "Attention lets the model weigh earlier tokens when it predicts the next token.");
        eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.SetReport verified =
                eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.evaluateSet(generated, references);
        assertEquals(eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.Status.VERIFIED,
                verified.status);

        ForgeQualityGate gate = ForgeQualityGate.evaluateFull(true, true, Boolean.TRUE, Boolean.TRUE,
                Boolean.TRUE, verified, Boolean.TRUE);
        assertEquals("all stages verified must approve publication",
                ForgeQualityGate.Verdict.PASS, gate.getVerdict());
        assertEquals("QUALITY_VERIFIED", gate.qualityStatus());
        assertTrue(gate.isPublicationApproved());
        assertTrue(gate.passed(ForgeQualityGate.State.SEMANTIC_QUALITY_VERIFIED));
        assertTrue(gate.passed(ForgeQualityGate.State.PUBLICATION_APPROVED));
    }

    @Test
    public void failedHeldOutSemanticsIsAFailureRegardlessOfStructure() {
        java.util.List<String> generated = java.util.Arrays.asList(
                "A transformer model predicts the next token by attending to earlier tokens in the sequence.",
                "Since in to this traer, that that the oric way of the model which in to a sequence.");
        java.util.List<String> references = java.util.Arrays.asList(
                "A transformer model learns patterns from text by using attention over the input sequence.",
                "Attention lets the model weigh earlier tokens when it predicts the next token.");
        eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.SetReport failed =
                eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.evaluateSet(generated, references);
        assertEquals(eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.Status.FAILED,
                failed.status);

        ForgeQualityGate gate = ForgeQualityGate.evaluateSet(true, true, Boolean.TRUE, failed);
        assertEquals(ForgeQualityGate.Verdict.FAILED, gate.getVerdict());
        assertTrue("demonstrated semantic failure must be QUALITY_FAILED", gate.isQualityFailed());
        assertFalse(gate.isPublicationApproved());
    }

    @Test
    public void unverifiedHeldOutSemanticsBlocksPublication() {
        eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.SetReport unverified =
                eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.evaluateSet(
                        java.util.Collections.emptyList(), java.util.Collections.emptyList());
        ForgeQualityGate gate = ForgeQualityGate.evaluateSet(true, true, Boolean.TRUE, unverified);
        assertEquals(ForgeQualityGate.Verdict.QUALITY_NOT_VERIFIED, gate.getVerdict());
        assertFalse("missing evidence is not a demonstrated failure", gate.isQualityFailed());
        assertFalse(gate.isPublicationApproved());
        assertTrue(gate.passed(ForgeQualityGate.State.QUALITY_NOT_VERIFIED));
    }

    @Test
    public void summaryLabelDistinguishesVerifiedFailedAndUnverified() {
        ForgeQualityGate unverified = ForgeQualityGate.evaluate(true, true, Boolean.TRUE, null);
        assertEquals("NOT_VERIFIED", unverified.summaryLabel());

        eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.SetReport failedSet =
                eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.evaluateSet(
                        java.util.Arrays.asList(
                                "A transformer model predicts the next token by attending to earlier tokens in the sequence.",
                                "Since in to this traer, that that the oric way of the model which in to a sequence."),
                        java.util.Arrays.asList(
                                "A transformer model learns patterns from text by using attention over the input sequence.",
                                "Attention lets the model weigh earlier tokens when it predicts the next token."));
        ForgeQualityGate failed = ForgeQualityGate.evaluateSet(true, true, Boolean.TRUE, failedSet);
        assertEquals("FAILED", failed.summaryLabel());

        eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.SetReport verifiedSet =
                eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.evaluateSet(
                        java.util.Arrays.asList(
                                "A transformer model predicts the next token by attending to earlier tokens in the sequence.",
                                "Attention lets the model weigh earlier tokens when it predicts the next token."),
                        java.util.Arrays.asList(
                                "A transformer model learns patterns from text by using attention over the input sequence.",
                                "Attention lets the model weigh earlier tokens when it predicts the next token."));
        ForgeQualityGate verified = ForgeQualityGate.evaluateFull(true, true, Boolean.TRUE, Boolean.TRUE,
                Boolean.TRUE, verifiedSet, Boolean.TRUE);
        assertEquals("VERIFIED", verified.summaryLabel());
    }

    @Test
    public void missingCheckpointOrContextualEvidenceBlocksPublication() {
        java.util.List<String> generated = java.util.Arrays.asList(
                "A transformer model predicts the next token by attending to earlier tokens in the sequence.",
                "Attention lets the model weigh earlier tokens when it predicts the next token.");
        java.util.List<String> references = java.util.Arrays.asList(
                "A transformer model learns patterns from text by using attention over the input sequence.",
                "Attention lets the model weigh earlier tokens when it predicts the next token.");
        eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.SetReport verified =
                eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.evaluateSet(generated, references);

        ForgeQualityGate missingCheckpoint = ForgeQualityGate.evaluateFull(true, true, null, Boolean.TRUE,
                Boolean.TRUE, verified, Boolean.TRUE);
        assertEquals(ForgeQualityGate.Verdict.QUALITY_NOT_VERIFIED, missingCheckpoint.getVerdict());
        assertEquals("QUALITY_NOT_VERIFIED", missingCheckpoint.qualityStatus());
        assertFalse(missingCheckpoint.isPublicationApproved());
        assertTrue(missingCheckpoint.passed(ForgeQualityGate.State.QUALITY_NOT_VERIFIED));
        assertFalse(missingCheckpoint.passed(ForgeQualityGate.State.CHECKPOINT_RESTORE_VERIFIED));

        ForgeQualityGate missingContextual = ForgeQualityGate.evaluateFull(true, true, Boolean.TRUE, Boolean.TRUE,
                Boolean.TRUE, verified, null);
        assertEquals(ForgeQualityGate.Verdict.QUALITY_NOT_VERIFIED, missingContextual.getVerdict());
        assertFalse(missingContextual.isPublicationApproved());

        ForgeQualityGate failedContextual = ForgeQualityGate.evaluateFull(true, true, Boolean.TRUE, Boolean.TRUE,
                Boolean.TRUE, verified, Boolean.FALSE);
        assertEquals(ForgeQualityGate.Verdict.FAILED, failedContextual.getVerdict());
        assertEquals("QUALITY_FAILED", failedContextual.qualityStatus());
        assertFalse(failedContextual.isPublicationApproved());
    }

    @Test
    public void describeListsEveryStageExplicitly() {
        ForgeQualityGate gate = ForgeQualityGate.evaluate(true, true, Boolean.TRUE, null);
        String description = gate.describe();
        for (ForgeQualityGate.State state : ForgeQualityGate.State.values()) {
            assertTrue("gate description must name stage " + state, description.contains(state.name()));
        }
        assertTrue("gate description must state the verdict", description.contains("QUALITY_NOT_VERIFIED"));
    }
}
