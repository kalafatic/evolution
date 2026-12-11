package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.sizing.ModelQualityEvaluator;
import eu.kalafatic.evolution.forge.controller.service.sizing.ModelQualityEvaluator.GenerationMetrics;
import eu.kalafatic.evolution.forge.controller.service.sizing.ModelQualityEvaluator.QualityVerdict;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the offline model-quality evaluator: it must reject degenerate generation
 * (single-token collapse and stopword soup) regardless of numerical loss, and recognise
 * coherent, diverse text.
 */
public class ModelQualityEvaluatorTest {

    @Test
    public void testSingleTokenCollapseIsRejected() {
        String collapsed = "the the the the the the the the the the the the the the the the";
        GenerationMetrics m = ModelQualityEvaluator.evaluateGeneration(collapsed);
        assertTrue("single-token collapse must have repetitionRate > 0.5", m.repetitionRate > 0.5);
        assertEquals("single-token collapse must be REJECTED", QualityVerdict.REJECTED,
                ModelQualityEvaluator.overallVerdict(4.5, 4.4, 7.0, 8.0, m));
    }

    @Test
    public void testStopwordSoupIsRejected() {
        String soup = "we a the be a the the a the a it this the a and of to the";
        GenerationMetrics m = ModelQualityEvaluator.evaluateGeneration(soup);
        assertTrue("stopword soup must have stopwordFraction > 0.75", m.stopwordFraction > 0.75);
        assertEquals("stopword soup must be REJECTED", QualityVerdict.REJECTED,
                ModelQualityEvaluator.overallVerdict(4.5, 4.4, 7.0, 8.0, m));
    }

    @Test
    public void testCoherentDiverseTextIsAccepted() {
        String text = "A transformer model processes sequences using multi-head self attention "
                + "and feed-forward layers to learn contextual representations of language.";
        GenerationMetrics m = ModelQualityEvaluator.evaluateGeneration(text);
        assertTrue("coherent text must have distinct-token ratio >= 0.3", m.distinctTokenRatio >= 0.3);
        assertTrue("coherent text must not be stopword soup", m.stopwordFraction <= 0.75);
        QualityVerdict v = ModelQualityEvaluator.overallVerdict(3.2, 3.0, 7.0, 8.0, m);
        assertTrue("coherent text with good loss must be GOOD or ACCEPTABLE (got " + v + ")",
                v == QualityVerdict.GOOD || v == QualityVerdict.ACCEPTABLE);
    }

    @Test
    public void testNumericalVerdictRequiresBeatingBaseline() {
        // Loss above the unigram baseline → REJECTED even with coherent generation.
        assertEquals(QualityVerdict.REJECTED,
                ModelQualityEvaluator.numericalVerdict(7.5, 7.4, 7.0, 8.0));
        // Loss clearly below baseline → ACCEPTABLE.
        assertEquals(QualityVerdict.ACCEPTABLE,
                ModelQualityEvaluator.numericalVerdict(4.5, 4.4, 7.0, 8.0));
    }

    @Test
    public void testLowerLossButDegenerateGenerationIsNotPromoted() {
        // A model with excellent loss but collapsed generation must not be promoted.
        GenerationMetrics collapsed = ModelQualityEvaluator.evaluateGeneration(
                "the the the the the the the the the the");
        assertEquals("degenerate generation must downgrade even excellent loss", QualityVerdict.REJECTED,
                ModelQualityEvaluator.overallVerdict(2.0, 1.9, 7.0, 8.0, collapsed));
    }

    @Test
    public void testEmptyOutputIsRejected() {
        GenerationMetrics empty = ModelQualityEvaluator.evaluateGeneration("");
        assertEquals(QualityVerdict.REJECTED,
                ModelQualityEvaluator.overallVerdict(4.5, 4.4, 7.0, 8.0, empty));
    }
}
