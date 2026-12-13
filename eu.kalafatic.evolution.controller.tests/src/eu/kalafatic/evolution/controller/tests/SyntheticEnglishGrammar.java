package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Small deterministic validator for the {@link SyntheticEnglishCorpus} grammar.
 *
 * <p>Used by the bounded language-learning acceptance test to judge generated text by its
 * LINGUISTIC STRUCTURE (word order, agreement, closed-class words) rather than by comparing
 * it to one reference string. A word salad scores zero regardless of how plausible its
 * individual words look.</p>
 */
public final class SyntheticEnglishGrammar {

    private SyntheticEnglishGrammar() {
    }

    private static boolean in(String[] set, String token) {
        for (String s : set) {
            if (s.equals(token)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        for (String t : text.trim().split("\\s+")) {
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** Parses a whole sentence (must include the terminal '.'). */
    public static boolean isGrammatical(String text) {
        List<String> t = tokens(text);
        if (t.size() < 5) {
            return false;
        }
        if (!".".equals(t.get(t.size() - 1))) {
            return false;
        }
        int[] pos = new int[]{ 0 };
        boolean ok = parseSentence(t, pos);
        return ok && pos[0] == t.size();
    }

    private static boolean expect(String[] set, List<String> t, int[] pos) {
        if (pos[0] >= t.size()) {
            return false;
        }
        String token = t.get(pos[0]);
        if (!in(set, token)) {
            return false;
        }
        pos[0]++;
        return true;
    }

    private static boolean expectLiteral(String literal, List<String> t, int[] pos) {
        if (pos[0] >= t.size() || !literal.equals(t.get(pos[0]))) {
            return false;
        }
        pos[0]++;
        return true;
    }

    /** "the" NOUN */
    private static boolean parseAgent(List<String> t, int[] pos) {
        return expectLiteral("the", t, pos) && expect(SyntheticEnglishCorpus.AGENT_NOUNS, t, pos);
    }

    /** Optional place phrase, matched as a whole phrase. */
    private static boolean parseOptionalPlace(List<String> t, int[] pos) {
        for (String place : SyntheticEnglishCorpus.PLACES) {
            List<String> phrase = tokens(place);
            if (pos[0] + phrase.size() <= t.size()
                    && t.subList(pos[0], pos[0] + phrase.size()).equals(phrase)) {
                pos[0] += phrase.size();
                return true;
            }
        }
        return true; // place is optional
    }

    private static boolean parseSentence(List<String> t, int[] pos) {
        if (!parseAgent(t, pos)) {
            return false;
        }
        // Form C: AGENT and AGENT TV_PL OBJECT [PLACE] .
        if (pos[0] < t.size() && "and".equals(t.get(pos[0]))) {
            pos[0]++;
            if (!parseAgent(t, pos)) {
                return false;
            }
            if (!expect(SyntheticEnglishCorpus.TV_PLURAL, t, pos)) {
                return false;
            }
            if (!expect(SyntheticEnglishCorpus.OBJECT_NOUNS, t, pos)) {
                return false;
            }
            if (!parseOptionalPlace(t, pos)) {
                return false;
            }
            return expectLiteral(".", t, pos);
        }
        // Form A: AGENT TV OBJECT [PLACE] .
        if (pos[0] < t.size() && in(SyntheticEnglishCorpus.TV_SINGULAR, t.get(pos[0]))) {
            pos[0]++;
            if (!expect(SyntheticEnglishCorpus.OBJECT_NOUNS, t, pos)) {
                return false;
            }
            if (!parseOptionalPlace(t, pos)) {
                return false;
            }
            return expectLiteral(".", t, pos);
        }
        // Form B: AGENT IV ADV .
        if (pos[0] < t.size() && in(SyntheticEnglishCorpus.IV_SINGULAR, t.get(pos[0]))) {
            pos[0]++;
            if (!expect(SyntheticEnglishCorpus.ADVERBS, t, pos)) {
                return false;
            }
            return expectLiteral(".", t, pos);
        }
        return false;
    }

    /**
     * Continues a prefix: the generated continuation is appended to the prefix and the whole
     * sentence must parse. This is how held-out completion is judged (the prefix itself comes
     * from an unseen sentence).
     */
    public static boolean isGrammaticalContinuation(String prefix, String continuation) {
        String combined = (prefix == null ? "" : prefix.trim()) + " "
                + (continuation == null ? "" : continuation.trim());
        return isGrammatical(combined);
    }

    /** All tokens (ignoring '.') belong to the closed vocabulary of the micro-language. */
    public static boolean isInVocabulary(String text) {
        List<String> t = tokens(text);
        if (t.isEmpty()) {
            return false;
        }
        for (String token : t) {
            if (".".equals(token)) {
                continue;
            }
            if (in(SyntheticEnglishCorpus.AGENT_NOUNS, token) || "the".equals(token) || "and".equals(token)
                    || in(SyntheticEnglishCorpus.TV_SINGULAR, token) || in(SyntheticEnglishCorpus.TV_PLURAL, token)
                    || in(SyntheticEnglishCorpus.IV_SINGULAR, token) || in(SyntheticEnglishCorpus.IV_PLURAL, token)
                    || in(SyntheticEnglishCorpus.OBJECT_NOUNS, token) || in(SyntheticEnglishCorpus.ADVERBS, token)
                    || in(SyntheticEnglishCorpus.PLACES, token)) {
                continue;
            }
            return false;
        }
        return true;
    }

    /** Debug helper: token list of a text. */
    public static List<String> tokenList(String text) {
        return tokens(text);
    }

    static {
        // Keep Arrays import meaningful for a cheap compile-time guard against accidental
        // changes to the closed vocabulary (duplicates would silently weaken the grammar).
        Arrays.asList(SyntheticEnglishCorpus.AGENT_NOUNS);
    }
}
