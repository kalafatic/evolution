package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.impl.MarkdownCleaner;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unicode / control-character hygiene tests for the corpus cleaner and tokenizer audit.
 *
 * <p>The previous run produced a vocabulary containing a literal control-character token
 * (U+0006) that originated from un-cleaned source data. These tests verify that (1) the
 * cleaner strips C0/C1 controls, DEL and unpaired surrogates while preserving valid
 * surrogate pairs and structural whitespace, and (2) the tokenizer audit reports any
 * control-character / invalid-Unicode tokens that would otherwise be emitted.</p>
 */
public class MarkdownCleanerAndTokenizerAuditTest {

    @Test
    public void testCleanerStripsControlCharactersButPreservesStructure() {
        MarkdownCleaner cleaner = new MarkdownCleaner();
        String input = "hello\u0006world\u0001\nnext\tline\u007f";
        String cleaned = cleaner.clean(input);
        assertFalse("C0 control U+0006 must be stripped", cleaned.contains("\u0006"));
        assertFalse("C0 control U+0001 must be stripped", cleaned.contains("\u0001"));
        assertFalse("DEL U+007F must be stripped", cleaned.contains("\u007f"));
        assertTrue("Newline must be preserved", cleaned.contains("\n"));
        assertTrue("Tab must be preserved", cleaned.contains("\t"));
    }

    @Test
    public void testCleanerPreservesValidSurrogatePairsAndDropsUnpaired() {
        MarkdownCleaner cleaner = new MarkdownCleaner();
        String emoji = "\uD83D\uDE00"; // U+1F600 grinning face (valid surrogate pair)
        String unpairedHigh = "a\uD83Db"; // unpaired high surrogate between 'a' and 'b'
        String cleaned = cleaner.clean("x" + emoji + "y" + unpairedHigh + "z");
        // The valid pair must be preserved verbatim and the unpaired surrogate dropped.
        assertEquals("x" + emoji + "y" + "ab" + "z", cleaned);
    }

    @Test
    public void testTokenizerAuditReportsControlCharacterTokens() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        // A corpus containing a literal control character forces a control-char token
        // into the vocabulary (mirroring the previous U+0006 defect).
        tokenizer.train("hello\u0006world hello world", 64);
        String audit = tokenizer.auditVocabulary();
        assertTrue("Audit must report at least one control-character token:\n" + audit,
                audit.contains("Control-character tokens:"));
        // The literal control token must be present in the vocabulary.
        boolean foundControlToken = false;
        for (String token : tokenizer.getVocab().keySet()) {
            if (token.contains("\u0006")) {
                foundControlToken = true;
                break;
            }
        }
        assertTrue("The control-character token must be present in the vocabulary", foundControlToken);
    }

    @Test
    public void testTokenizerAuditReportsZeroControlCharactersForCleanCorpus() {
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train("the quick brown fox jumps over the lazy dog", 64);
        String audit = tokenizer.auditVocabulary();
        // The audit reports counts; a clean corpus must produce zero control-char tokens.
        assertTrue("Clean corpus must produce zero control-character tokens:\n" + audit,
                audit.contains("Control-character tokens: 0"));
    }
}
