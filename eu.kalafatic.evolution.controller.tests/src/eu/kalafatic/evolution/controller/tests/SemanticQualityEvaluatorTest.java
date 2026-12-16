package eu.kalafatic.evolution.controller.tests;

import java.util.Arrays;
import java.util.List;

import eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Self-validation of the independent semantic evaluator (defect R2).
 *
 * <p>The evaluator must accept coherent continuations and reject the exact failure mode of
 * the Dec-11 run: well-formed, varied, non-repetitive text that is semantically empty. The
 * negative controls prove that plausible length, punctuation and vocabulary alone cannot
 * produce a pass.</p>
 */
public class SemanticQualityEvaluatorTest {

    private static final String REFERENCE =
            "A transformer model learns patterns from text by using attention over the input sequence.";

    @Test
    public void coherentContinuationIsVerified() {
        String generated = "A transformer model predicts the next token by attending to earlier tokens in the sequence.";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals("coherent continuation must verify: " + report,
                SemanticQualityEvaluator.Status.VERIFIED, report.status);
        assertTrue(report.contentOverlap > 0.0);
    }

    @Test
    public void incoherentButWellFormedTextFails() {
        // Word salad in the exact style of the failed production run: valid Unicode, varied
        // words, no repetition, ends with a period — but it says nothing about the reference.
        String generated = "Since in to this traer, that that the oric way of the model which in to a sequence.";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals("semantically empty text must fail: " + report,
                SemanticQualityEvaluator.Status.FAILED, report.status);
    }

    @Test
    public void correctLengthAndPunctuationAloneDoNotPass() {
        String generated = "Zebras quietly juggle porcelain lanterns beneath violet thunderstorms today.";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals("unrelated but well-formed text must not pass: " + report,
                SemanticQualityEvaluator.Status.FAILED, report.status);
    }

    @Test
    public void repetitiveLoopFails() {
        String generated = "the model the model the model the model the model the model the model.";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals(SemanticQualityEvaluator.Status.FAILED, report.status);
        assertTrue("repetition must be reported: " + report,
                report.reasons.toString().toLowerCase().contains("repetitive"));
    }

    @Test
    public void emptyOrFragmentOutputFails() {
        assertEquals(SemanticQualityEvaluator.Status.FAILED,
                SemanticQualityEvaluator.evaluate("", REFERENCE).status);
        assertEquals(SemanticQualityEvaluator.Status.FAILED,
                SemanticQualityEvaluator.evaluate("?? ?? ?? ?? ?? ?? ??", REFERENCE).status);
    }

    @Test
    public void missingReferenceYieldsNotVerifiedRatherThanPass() {
        // Plausible text with no usable reference: must be NOT_VERIFIED, never PASS.
        String generated = "A transformer model learns patterns from text by using attention.";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, "Too short.");
        assertEquals("no reference means no verification, not a pass: " + report,
                SemanticQualityEvaluator.Status.NOT_VERIFIED, report.status);
        assertFalse(report.passed());
    }

    @Test
    public void scrambledReferenceWordsFailDespiteHighVocabularyOverlap() {
        // Adversarial: the SAME content words as the reference, in a meaningless order, with
        // plausible punctuation. Lexical overlap alone must not approve it.
        String generated = "sequence the attention text model over input learns using transformer a patterns from.";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals("scrambled reference words must not pass: " + report,
                SemanticQualityEvaluator.Status.FAILED, report.status);
        assertTrue("content overlap alone must not be the deciding signal: " + report,
                report.bigramOverlap < 0.10);
    }

    @Test
    public void promptEchoWithoutContinuationFails() {
        String prompt = "A transformer model learns patterns from text";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(prompt, REFERENCE);
        assertEquals("echoing the prompt is not a continuation: " + report,
                SemanticQualityEvaluator.Status.FAILED, report.status);
    }

    @Test
    public void endlesslyRepeatedReferenceSentencesFail() {
        String generated = (REFERENCE + " " + REFERENCE + " " + REFERENCE).trim();
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals("a repeated reference is degenerate output: " + report,
                SemanticQualityEvaluator.Status.FAILED, report.status);
    }

    @Test
    public void whitespaceAndPunctuationPaddingDoNotRescueASalad() {
        String generated = "   . , ; .  Since in to this traer, that that the oric way of the model which in to a sequence.  !  ? ";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals("padding with punctuation must not change the verdict: " + report,
                SemanticQualityEvaluator.Status.FAILED, report.status);
    }

    @Test
    public void aRewrittenContinuationThatKeepsSomeReferencePhrasingIsAccepted() {
        // Paraphrase tolerance: the continuation is reworded but reuses part of the
        // reference's phrasing ("a transformer model", "the input sequence"), so it must not
        // be rejected merely for not matching the reference verbatim.
        String generated = "A transformer model can learn patterns by attention over the input sequence.";
        SemanticQualityEvaluator.Report report = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals("a reworded but on-topic continuation must be accepted: " + report,
                SemanticQualityEvaluator.Status.VERIFIED, report.status);
    }

    @Test
    public void truncatedCoherentContinuationIsAcceptedOnlyWhenCallerFlagsTruncation() {
        // A continuation cut off by a fixed token cap cannot always reach a sentence boundary
        // (math/LaTeX sentences routinely exceed the cap). It must fail WITHOUT the flag and
        // pass WITH the flag when all other criteria (topical overlap, structure) hold.
        String generated = "A transformer model predicts the next token by attending to earlier tokens in the sequence";
        SemanticQualityEvaluator.Report strict = SemanticQualityEvaluator.evaluate(generated, REFERENCE);
        assertEquals("without truncation flag a missing sentence boundary must fail: " + strict,
                SemanticQualityEvaluator.Status.FAILED, strict.status);
        SemanticQualityEvaluator.Report truncated = SemanticQualityEvaluator.evaluate(generated, REFERENCE, true);
        assertEquals("a coherent, on-topic continuation truncated by the token cap must verify: " + truncated,
                SemanticQualityEvaluator.Status.VERIFIED, truncated.status);

        // Relevance and structure checks still apply when truncated.
        String salad = "Since in to this traer, that that the oric way of the model which in to a";
        SemanticQualityEvaluator.Report saladReport = SemanticQualityEvaluator.evaluate(salad, REFERENCE, true);
        assertEquals("truncation flag must not excuse a semantically unrelated continuation: " + saladReport,
                SemanticQualityEvaluator.Status.FAILED, saladReport.status);
    }

    @Test
    public void setEvaluationRejectsTemplateCollapseAcrossCases() {
        String reference = "A transformer model learns patterns from text by using attention over the input sequence.";
        String generated = "A transformer model predicts the next token by attending to earlier tokens in the sequence.";
        List<String> refs = Arrays.asList(reference, reference, reference, reference);
        List<String> gens = Arrays.asList(generated, generated, generated, generated);
        SemanticQualityEvaluator.SetReport report = SemanticQualityEvaluator.evaluateSet(gens, refs);
        assertEquals("identical generic continuation across cases must not pass: " + report,
                SemanticQualityEvaluator.Status.FAILED, report.status);
        assertTrue("reason must report template collapse: " + report,
                report.reasons.toString().toLowerCase().contains("template collapse"));
    }

    @Test
    public void setEvaluationRejectsVerbatimCopyOfEveryHeldOutReference() {
        String r1 = "A transformer model learns patterns from text by using attention over the input sequence.";
        String r2 = "A transformer model predicts the next token by attending to earlier tokens in the sequence.";
        String r3 = "Attention lets the model weigh earlier tokens when it predicts the next token.";
        String r4 = "The model calculates attention scores for every earlier token in the sequence.";
        List<String> refs = Arrays.asList(r1, r2, r3, r4);
        // Generated text is a verbatim copy of each held-out reference: memorisation/copying
        // must not be treated as generalisation evidence.
        SemanticQualityEvaluator.SetReport report =
                SemanticQualityEvaluator.evaluateSet(new java.util.ArrayList<>(refs), refs);
        assertEquals("verbatim copies of all references must not pass: " + report,
                SemanticQualityEvaluator.Status.FAILED, report.status);
        assertTrue("reason must report verbatim copy: " + report,
                report.reasons.toString().toLowerCase().contains("verbatim"));
    }

    @Test
    public void setEvaluationRequiresMultipleVerifiedCases() {
        List<String> references = Arrays.asList(
                REFERENCE,
                "Attention lets the model weigh earlier tokens when it predicts the next token.");
        List<String> goodGenerations = Arrays.asList(
                "A transformer model predicts the next token by attending to earlier tokens in the sequence.",
                "Attention lets the model weigh earlier tokens when it predicts the next token.");
        assertEquals(SemanticQualityEvaluator.Status.VERIFIED,
                SemanticQualityEvaluator.evaluateSet(goodGenerations, references).status);

        List<String> oneGoodOneBad = Arrays.asList(
                goodGenerations.get(0),
                "Since in to this traer, that that the oric way of the model which in to a sequence.");
        assertEquals("one failing case must fail the whole set",
                SemanticQualityEvaluator.Status.FAILED,
                SemanticQualityEvaluator.evaluateSet(oneGoodOneBad, references).status);

        assertEquals("a single case is not enough evidence",
                SemanticQualityEvaluator.Status.NOT_VERIFIED,
                SemanticQualityEvaluator.evaluateSet(Arrays.asList(goodGenerations.get(0)),
                        Arrays.asList(references.get(0))).status);
    }
}
