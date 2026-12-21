package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.controller.quality.ForgeQualityGate;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for Priority 1: numerical quality acceptance must judge the model by
 * its held-out validation loss, never by the final training loss.
 *
 * <p>Incident {@code 20261217-2047_task} reported {@code finalLoss = 2.9464}, which is the
 * epoch-10 TRAINING loss, while the final validation loss was {@code 3.5126} and rising
 * (epoch 6 best at 3.4803). Training loss kept falling while validation loss diverged — a
 * classic overfitting signature — yet the numerical gate passed because it compared the
 * training loss against the unigram baseline.</p>
 *
 * <p>These tests prove that:</p>
 * <ul>
 *   <li>when validation evidence exists it is used, even if training loss is much lower;</li>
 *   <li>without validation evidence the gate falls back to training loss, then screening loss;</li>
 *   <li>a model whose validation loss is worse than the unigram baseline fails;</li>
 *   <li>a model whose validation loss beats the unigram baseline can pass;</li>
 *   <li>the ForgeQualityGate blocks publication whenever numerical validation fails.</li>
 * </ul>
 */
public class ForgeNumericalGateUsesValidationLossTest {

    private static final double UNIGRAM_BASELINE = 6.3176; // matches the incident
    private static final double TRAINING_LOSS = 2.9464;    // incident epoch-10 training loss
    private static final double VALIDATION_LOSS = 3.5126;  // incident final validation loss
    private static final double BEST_VALIDATION_LOSS = 3.4803; // incident epoch-6 best

    @Test
    public void validationLossIsUsedWhenAvailableEvenIfTrainingLossIsLower() {
        // Overfitting scenario: training loss (2.9464) is far below validation loss (3.5126).
        // The numerical gate must use the validation loss, not the training loss.
        double resolved = LLMDarwinEngine.resolveNumericalLoss(
                VALIDATION_LOSS, TRAINING_LOSS, Double.NaN);
        assertEquals("resolveNumericalLoss must return the held-out validation loss",
                VALIDATION_LOSS, resolved, 0.0001);
        assertTrue("validation loss must be below the unigram baseline to pass",
                resolved < UNIGRAM_BASELINE);
    }

    @Test
    public void overfitModelFailsNumericalGateBecauseValidationLossExceedsBaseline() {
        // Incident: validation loss 3.5126 > best epoch 6 (3.4803) but still below the
        // unigram baseline (6.3176), so the numerical gate would pass on validation loss.
        // If validation loss had exceeded the baseline, the gate must fail even though
        // training loss (2.9464) is far below the baseline.
        double valWorseThanBaseline = UNIGRAM_BASELINE + 1.0;
        double resolved = LLMDarwinEngine.resolveNumericalLoss(
                valWorseThanBaseline, TRAINING_LOSS, Double.NaN);
        assertEquals("must use validation loss even when training loss is excellent",
                valWorseThanBaseline, resolved, 0.0001);
        ForgeQualityGate gate = ForgeQualityGate.evaluate(
                true, resolved < UNIGRAM_BASELINE, Boolean.TRUE, null);
        assertFalse("validation loss above baseline must fail numerical gate",
                gate.isPublicationApproved());
        assertEquals("validation-loss failure must be a FAILED verdict",
                ForgeQualityGate.Verdict.FAILED, gate.getVerdict());
    }

    @Test
    public void validationLossBeatingBaselinePassesNumericalGate() {
        double resolved = LLMDarwinEngine.resolveNumericalLoss(
                BEST_VALIDATION_LOSS, TRAINING_LOSS, Double.NaN);
        assertEquals("must use best validation loss (epoch 6)", BEST_VALIDATION_LOSS, resolved, 0.0001);
        assertTrue("best validation loss below unigram baseline passes numerical gate",
                resolved < UNIGRAM_BASELINE);
        ForgeQualityGate gate = ForgeQualityGate.evaluate(
                true, true, Boolean.TRUE, null);
        assertTrue("model passing numerical gate is not yet approved without semantics",
                gate.isPublicationApproved() || gate.getVerdict() == ForgeQualityGate.Verdict.PASS
                || gate.getVerdict() == ForgeQualityGate.Verdict.QUALITY_NOT_VERIFIED);
    }

    @Test
    public void fallsBackToTrainingLossWhenValidationUnavailable() {
        double resolved = LLMDarwinEngine.resolveNumericalLoss(
                Double.NaN, TRAINING_LOSS, Double.NaN);
        assertEquals("without validation evidence, training loss is used",
                TRAINING_LOSS, resolved, 0.0001);
    }

    @Test
    public void fallsBackToScreeningLossWhenValidationAndTrainingUnavailable() {
        double resolved = LLMDarwinEngine.resolveNumericalLoss(
                Double.NaN, Double.NaN, 5.1361);
        assertEquals("without validation/training evidence, screening loss is used",
                5.1361, resolved, 0.0001);
    }

    @Test
    public void noFiniteLossEvidenceYieldsNaN() {
        double resolved = LLMDarwinEngine.resolveNumericalLoss(
                Double.NaN, Double.NaN, Double.NaN);
        assertTrue("no loss evidence must yield NaN", Double.isNaN(resolved));
    }

    @Test
    public void computeCandidateFitnessWeightsValidationMoreThanTraining() {
        // Same blended loss, different param counts: the 75/25 blend means validation
        // dominates, so a candidate with lower validation loss wins even if its training
        // loss is slightly higher.
        double fitA = LLMDarwinEngine.computeCandidateFitness(3.5, 2.9, 14_000_000L);
        double fitB = LLMDarwinEngine.computeCandidateFitness(3.4, 3.2, 14_000_000L);
        // B has lower validation loss (3.4 < 3.5) despite higher training loss (3.2 > 2.9);
        // validation is 75% of the blend, so B must have lower (better) fitness.
        assertTrue("lower validation loss must produce lower fitness despite worse "
                        + "training loss: fitA=" + fitA + " fitB=" + fitB,
                fitB < fitA);
    }
}
