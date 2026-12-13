package eu.kalafatic.evolution.controller.tests;

import java.util.List;

import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Assume;
import org.junit.Test;

/**
 * Tokenizer and dataset diagnostics on a REAL natural-language corpus (TinyStories).
 *
 * <p>Purpose: establish whether the production tokenizer is a bottleneck for natural-language
 * learning before any model experiment is run. Reports vocabulary size, byte-fallback usage,
 * tokens per word, characters per token, round-trip reconstruction and document fragmentation
 * for two vocabulary sizes on the same real training text.</p>
 */
public class NaturalLanguageTokenizerDiagnosticTest {

    private static int byteFallbackTokens(SimpleBPETokenizer tok) {
        int count = 0;
        for (int id = 0; ; id++) {
            String token = tok.getToken(id);
            if (token == null) {
                break;
            }
            if (token.matches("<0x[0-9A-Fa-f]{2}>")) {
                count++;
            }
        }
        return count;
    }

    private static void report(String label, SimpleBPETokenizer tok, List<NaturalLanguageCorpus.Document> docs) {
        int vocab = tok.getVocabSize();
        int bytes = byteFallbackTokens(tok);
        long words = 0;
        long tokens = 0;
        long chars = 0;
        int roundTripFailures = 0;
        int fragmented = 0; // documents needing more than (seqLen=256) tokens
        int checked = 0;
        for (NaturalLanguageCorpus.Document d : docs) {
            List<Integer> ids = tok.encode(d.text);
            words += d.text.split("\\s+").length;
            chars += d.text.length();
            tokens += ids.size();
            if (ids.size() > 256) {
                fragmented++;
            }
            String decoded = tok.decode(ids);
            if (decoded == null || !decoded.replaceAll("\\s+", " ").trim()
                    .equals(d.text.replaceAll("\\s+", " ").trim())) {
                roundTripFailures++;
            }
            checked++;
            if (checked >= 60) {
                break;
            }
        }
        System.out.printf("[NL-TOKENIZER] %s: vocab=%d byteFallback=%d (%.1f%%) "
                        + "tokens/word=%.3f chars/token=%.2f docs>256tok=%.1f%% roundTripFailures=%d/%d%n",
                label, vocab, bytes, 100.0 * bytes / Math.max(1, vocab),
                (double) tokens / Math.max(1, words), (double) chars / Math.max(1, tokens),
                100.0 * fragmented / Math.max(1, checked), roundTripFailures, checked);
        List<Integer> sample = tok.encode("One day, a little girl named Lily found a needle in her room.");
        System.out.println("[NL-TOKENIZER] " + label + " sample tokens for a 14-word sentence: "
                + sample.size() + " -> decoded='"
                + tok.decode(sample).replaceAll("\\s+", " ").trim() + "'");
    }

    @Test
    public void realCorpusTokenizerStatistics() {
        Assume.assumeTrue("real corpus not available at " + NaturalLanguageCorpus.archiveFile(),
                NaturalLanguageCorpus.available());

        NaturalLanguageCorpus.Split split = NaturalLanguageCorpus.load(1500, 20260213L);
        System.out.println("[NL-DATASET] archive=" + NaturalLanguageCorpus.archiveFile());
        System.out.println("[NL-DATASET] documents seen=" + split.totalDocumentsSeen
                + " exactDuplicates=" + split.exactDuplicatesRemoved
                + " nearDuplicates=" + split.nearDuplicatesRemoved
                + " shortSkipped=" + split.shortDocumentsSkipped);
        System.out.println("[NL-DATASET] train docs=" + split.train.size()
                + " (" + split.words(split.train) + " words, " + split.chars(split.train) + " chars)"
                + " | val docs=" + split.validation.size()
                + " (" + split.words(split.validation) + " words)"
                + " | test docs=" + split.test.size()
                + " (" + split.words(split.test) + " words)");

        String trainingText = split.trainingText();

        for (int vocab : new int[]{ 2048, 4096 }) {
            long start = System.currentTimeMillis();
            SimpleBPETokenizer tok = new SimpleBPETokenizer();
            tok.train(trainingText, vocab);
            long elapsed = System.currentTimeMillis() - start;
            System.out.println("[NL-TOKENIZER] training vocab " + vocab + " took " + elapsed
                    + " ms (sampledChars=" + tok.getLastSampledChars()
                    + ", regions=" + tok.getLastSampleSlices() + ")");
            report("v" + vocab, tok, split.train);
        }
    }
}
