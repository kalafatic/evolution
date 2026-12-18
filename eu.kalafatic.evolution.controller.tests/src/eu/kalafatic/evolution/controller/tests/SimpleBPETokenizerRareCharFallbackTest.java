package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for the single-character-inventory fix: rare code points must fall
 * back to the per-byte {@code <0xXX>} tokens instead of each consuming a vocabulary slot,
 * so the BPE merge pass keeps enough budget to build common English subwords. This is what
 * makes a small vocabulary actually functional on small corpora.
 */
public class SimpleBPETokenizerRareCharFallbackTest {

    private static Set<String> vocabSet(SimpleBPETokenizer tok) {
        Set<String> set = new HashSet<>();
        for (int id = 0; ; id++) {
            String token = tok.getToken(id);
            if (token == null) break;
            set.add(token);
        }
        return set;
    }

    @Test
    public void rareCodePointsFallBackToBytesAndEnglishSubwordsStillMerge() {
        StringBuilder sb = new StringBuilder();
        String english = "the transformer model learns to predict the next token by attending "
                + "to every earlier token in the sequence using self attention and position embeddings ";
        for (int i = 0; i < 2000; i++) {
            sb.append(english);
        }
        // Rare, single-occurrence non-ASCII symbols that must NOT each earn a token.
        sb.append("\uD83E\uDD56"); // 🥖 BAGUETTE BREAD (supplementary plane)
        sb.append('\u96C1');       // 雁 CJK UNIFIED IDEOGRAPH
        sb.append('\u2202');       // ∂ PARTIAL DIFFERENTIAL
        // A genuinely frequent non-ASCII character that SHOULD earn its own token.
        for (int i = 0; i < 500; i++) {
            sb.append('\u00E9');   // é LATIN SMALL LETTER E WITH ACUTE
        }

        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train(sb.toString(), 1600);

        Set<String> vocab = vocabSet(tok);

        // The ASCII backbone is always present.
        assertTrue("ASCII letter 't' must always have a token", vocab.contains("t"));
        assertTrue("ASCII letter 'a' must always have a token", vocab.contains("a"));

        // Rare one-off non-ASCII symbols must not consume single-character tokens.
        assertFalse("rare emoji must fall back to byte tokens", vocab.contains("\uD83E\uDD56"));
        assertFalse("rare CJK must fall back to byte tokens", vocab.contains("\u96C1"));
        assertFalse("rare math symbol must fall back to byte tokens", vocab.contains("\u2202"));

        // A frequent non-ASCII character earns its own token.
        assertTrue("frequent non-ASCII char must earn a single-char token", vocab.contains("\u00E9"));

        // The freed budget goes to English subword merges (a valid model needs these).
        assertTrue("common English suffix merge 'ing' must be learned", vocab.contains("ing"));
        assertTrue("common English suffix merge 'er' must be learned", vocab.contains("er"));

        // Byte fallback must still round-trip the rare symbols losslessly.
        assertEquals("\uD83E\uDD56", tok.decode(tok.encode("\uD83E\uDD56")));
        assertEquals("\u96C1", tok.decode(tok.encode("\u96C1")));
        assertEquals("\u2202", tok.decode(tok.encode("\u2202")));
    }
}
