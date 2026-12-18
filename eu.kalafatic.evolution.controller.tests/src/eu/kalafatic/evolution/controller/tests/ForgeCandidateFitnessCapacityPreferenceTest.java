package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;

import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for the screening-fitness capacity preference. Screening trains only
 * 1-2 epochs, so raw loss differences are mostly noise and previously let the smallest
 * candidate win. The capacity factor must break those near-ties toward the larger model
 * while a genuinely lower loss still wins outright, and fitness must stay positive.
 */
public class ForgeCandidateFitnessCapacityPreferenceTest {

    @Test
    public void largerCandidateWinsScreeningNearTie() {
        // Mirrors the failed run: 3-layer (1,196,928 params) vs 4-layer (1,459,328), where
        // the 4-layer had a slightly higher (worse) screening loss but 22% more capacity.
        double fitness3 = LLMDarwinEngine.computeCandidateFitness(6.0, 6.0, 1_196_928L);
        double fitness4 = LLMDarwinEngine.computeCandidateFitness(6.08, 6.08, 1_459_328L);
        assertTrue("larger candidate with comparable loss must win a near-tie (f3="
                        + fitness3 + " f4=" + fitness4 + ")",
                fitness4 < fitness3);
    }

    @Test
    public void clearLossWinnerStillWinsRegardlessOfSize() {
        double smallBetter = LLMDarwinEngine.computeCandidateFitness(5.0, 5.0, 1_000_000L);
        double largeWorse = LLMDarwinEngine.computeCandidateFitness(6.0, 6.0, 2_000_000L);
        assertTrue("a materially lower loss must still win outright (small="
                        + smallBetter + " large=" + largeWorse + ")",
                smallBetter < largeWorse);
    }

    @Test
    public void fitnessStaysPositiveForVeryLargeModels() {
        double huge = LLMDarwinEngine.computeCandidateFitness(3.5, 3.5, 110_000_000L);
        assertTrue("fitness must remain positive and finite, got " + huge,
                huge > 0.0 && Double.isFinite(huge));
        // No validation split: fitness degrades honestly to the training loss.
        double noVal = LLMDarwinEngine.computeCandidateFitness(Double.NaN, 4.0, 1_000_000L);
        assertTrue(noVal > 0.0 && noVal < 4.0);
    }
}
