package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Automatic natural-language quality metrics used to compare Forge experiments.
 *
 * <p>These are deliberately independent of training loss. They measure properties of the
 * GENERATED text: prompt-entity retention, prompt topic overlap, repetition/looping,
 * vocabulary shape and heuristic sentence coherence. They are supporting evidence for a
 * human judgement, not a substitute for one.</p>
 */
public final class NaturalLanguageQualityMetrics {

    /** Very frequent English function words; excluded from content-word overlap. */
    private static final Set<String> STOPWORDS = new HashSet<>(Arrays.asList(
            "the", "a", "an", "and", "or", "but", "if", "then", "so", "because", "when", "while",
            "was", "were", "is", "are", "be", "been", "being", "am", "do", "does", "did", "have",
            "has", "had", "will", "would", "can", "could", "may", "might", "must", "should",
            "of", "in", "on", "at", "to", "for", "with", "by", "from", "as", "into", "about",
            "over", "under", "between", "through", "after", "before", "up", "down", "out", "off",
            "it", "its", "he", "she", "they", "them", "his", "her", "their", "we", "you", "i",
            "him", "us", "my", "your", "our", "this", "that", "these", "those", "there", "here",
            "one", "day", "once", "upon", "time", "very", "little", "big", "said", "saw", "went",
            "not", "no", "yes", "all", "some", "any", "more", "most", "much", "many", "too",
            "just", "also", "then", "now", "again", "still", "only", "like", "get", "got"));

    /** Story-world nouns whose presence is meaningful for TinyStories context retention. */
    private static final Set<String> STORY_ENTITIES = new HashSet<>(Arrays.asList(
            "girl", "boy", "cat", "dog", "bird", "queen", "king", "prince", "princess", "car",
            "boat", "kayak", "dragon", "rabbit", "bear", "fox", "tree", "house", "park", "school",
            "mom", "dad", "mother", "father", "friend", "castle", "garden", "flower", "ball",
            "toy", "robot", "train", "bike", "horse", "duck", "frog", "fish", "milk", "cake",
            "soup", "needle", "shirt", "window", "door", "lake", "river", "forest", "mountain"));

    /** Colour attributes tracked for attribute preservation. */
    public static final Set<String> COLORS = new HashSet<>(Arrays.asList(
            "red", "blue", "green", "brown", "black", "white", "yellow", "pink", "purple",
            "orange", "grey", "gray", "gold", "silver"));

    /** Size/quantity attributes tracked for attribute preservation. */
    public static final Set<String> SIZES = new HashSet<>(Arrays.asList(
            "big", "small", "little", "tiny", "large", "huge", "short", "tall", "long", "old",
            "young", "new", "two", "three", "four", "five", "many"));

    /** Common English verbs used to judge whether a continuation continues an action. */
    public static final Set<String> COMMON_VERBS = new HashSet<>(Arrays.asList(
            "go", "went", "goes", "play", "played", "see", "saw", "seen", "look", "looked",
            "want", "wanted", "find", "found", "make", "made", "take", "took", "get", "got",
            "run", "ran", "walk", "walked", "help", "helped", "smile", "smiled", "say", "said",
            "tell", "told", "give", "gave", "put", "eat", "ate", "drink", "drank", "sleep",
            "slept", "jump", "jumped", "fly", "flew", "swim", "swam", "open", "opened", "close",
            "closed", "carry", "carried", "share", "shared", "fix", "fixed", "build", "built",
            "write", "wrote", "read", "sing", "sang", "dance", "danced", "draw", "drew", "learn",
            "learned", "teach", "taught", "try", "tried", "start", "started", "stop", "stopped",
            "laugh", "laughed", "cry", "cried", "hug", "hugged", "love", "loved", "like", "liked"));

    private NaturalLanguageQualityMetrics() {
    }

    /** Attribute words (colour and size) present in the text. */
    public static Set<String> attributesIn(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String t : words(text)) {
            if (COLORS.contains(t) || SIZES.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    /** True when the continuation contains a common verb. */
    public static boolean containsVerb(String text) {
        for (String t : words(text)) {
            if (COMMON_VERBS.contains(t)) {
                return true;
            }
        }
        return false;
    }

    public static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        for (String w : text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9' ]", " ").trim().split("\\s+")) {
            if (!w.isEmpty()) {
                out.add(w);
            }
        }
        return out;
    }

    /** Capitalized tokens (likely names) plus story entity nouns present in the prompt. */
    public static Set<String> promptEntities(String prompt) {
        Set<String> entities = new LinkedHashSet<>();
        if (prompt == null) {
            return entities;
        }
        for (String token : prompt.split("\\s+")) {
            String cleaned = token.replaceAll("[^A-Za-z]", "");
            if (cleaned.isEmpty()) {
                continue;
            }
            if (Character.isUpperCase(cleaned.charAt(0)) && cleaned.length() > 1
                    && !cleaned.equals("Once") && !cleaned.equals("The") && !cleaned.equals("One")) {
                entities.add(cleaned.toLowerCase(Locale.ROOT));
            }
            if (STORY_ENTITIES.contains(cleaned.toLowerCase(Locale.ROOT))) {
                entities.add(cleaned.toLowerCase(Locale.ROOT));
            }
        }
        return entities;
    }

    /**
     * Name-aware match: exact, or a prefix relation in either direction (Tim / Timmy,
     * Lily / Lil). Prevents mis-scoring a legitimate diminutive as a context substitution.
     */
    public static boolean nameMatches(String entityLower, String tokenLower) {
        if (entityLower.equals(tokenLower)) {
            return true;
        }
        if (entityLower.length() >= 3 && tokenLower.startsWith(entityLower)) {
            return true;
        }
        return tokenLower.length() >= 3 && entityLower.startsWith(tokenLower);
    }

    /** True when at least one prompt entity occurs in the continuation. */
    public static boolean retainsPromptEntity(String prompt, String continuation) {
        Set<String> entities = promptEntities(prompt);
        if (entities.isEmpty() || continuation == null) {
            return false;
        }
        for (String token : words(continuation)) {
            for (String e : entities) {
                if (nameMatches(e, token)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * True when the continuation introduces a capitalized name that is not in the prompt
     * (e.g. prompt about Tim → continuation about Lily). Indicates context replacement by a
     * memorised template.
     */
    public static boolean introducesForeignName(String prompt, String continuation) {
        Set<String> promptLower = promptEntities(prompt);
        if (continuation == null) {
            return false;
        }
        for (String token : continuation.split("\\s+")) {
            String cleaned = token.replaceAll("[^A-Za-z]", "");
            if (cleaned.length() < 2 || !Character.isUpperCase(cleaned.charAt(0))) {
                continue;
            }
            String lower = cleaned.toLowerCase(Locale.ROOT);
            boolean known = STOPWORDS.contains(lower)
                    || Arrays.asList("the", "one", "once", "she", "he", "they", "it", "i", "yes", "no")
                    .contains(lower);
            if (!known) {
                boolean matchesPromptEntity = false;
                for (String e : promptLower) {
                    if (nameMatches(e, lower)) {
                        matchesPromptEntity = true;
                        break;
                    }
                }
                if (!matchesPromptEntity) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Jaccard overlap of content words between prompt and continuation. */
    public static double promptTopicOverlap(String prompt, String continuation) {
        Set<String> p = contentWords(words(prompt));
        Set<String> c = contentWords(words(continuation));
        if (p.isEmpty() || c.isEmpty()) {
            return 0.0;
        }
        Set<String> inter = new HashSet<>(p);
        inter.retainAll(c);
        Set<String> union = new HashSet<>(p);
        union.addAll(c);
        return (double) inter.size() / union.size();
    }

    private static Set<String> contentWords(List<String> tokens) {
        Set<String> out = new HashSet<>();
        for (String t : tokens) {
            if (!STOPWORDS.contains(t) && t.length() > 2) {
                out.add(t);
            }
        }
        return out;
    }

    /** distinct-n ratio over word n-grams. */
    public static double distinctN(String text, int n) {
        List<String> w = words(text);
        if (w.size() < n) {
            return w.isEmpty() ? 0.0 : 1.0;
        }
        Set<String> grams = new HashSet<>();
        int total = 0;
        for (int i = 0; i + n - 1 < w.size(); i++) {
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < n; k++) {
                sb.append(w.get(i + k)).append(' ');
            }
            grams.add(sb.toString());
            total++;
        }
        return total == 0 ? 0.0 : (double) grams.size() / total;
    }

    /** Highest repetition count of any word n-gram in the text (1 = no repetition). */
    public static int maxNgramRepeat(String text, int n) {
        List<String> w = words(text);
        if (w.size() < n) {
            return 0;
        }
        java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        int max = 0;
        for (int i = 0; i + n - 1 < w.size(); i++) {
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < n; k++) {
                sb.append(w.get(i + k)).append(' ');
            }
            int c = counts.merge(sb.toString(), 1, Integer::sum);
            max = Math.max(max, c);
        }
        return max;
    }

    /** Number of words before the first repeated n-gram (loop onset), or total words. */
    public static int wordsBeforeLoop(String text, int n) {
        List<String> w = words(text);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i + n - 1 < w.size(); i++) {
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < n; k++) {
                sb.append(w.get(i + k)).append(' ');
            }
            if (!seen.add(sb.toString())) {
                return i;
            }
        }
        return w.size();
    }

    /** Heuristic well-formedness of one sentence. */
    public static boolean sentenceLooksEnglish(String sentence) {
        List<String> w = words(sentence);
        if (w.size() < 3) {
            return false;
        }
        int functionWords = 0;
        for (String t : w) {
            if (STOPWORDS.contains(t)) {
                functionWords++;
            }
        }
        double rate = (double) functionWords / w.size();
        String trimmed = sentence.trim();
        char last = trimmed.charAt(trimmed.length() - 1);
        boolean terminated = last == '.' || last == '!' || last == '?' || last == '"';
        return terminated && rate >= 0.10 && rate <= 0.80 && maxNgramRepeat(sentence, 4) <= 2;
    }

    /**
     * Counts leading sentences of the generated text that look well formed before the first
     * ill-formed sentence appears. This is a conservative "coherent run length" measure.
     */
    public static int coherentSentenceRun(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        String[] sentences = text.trim().split("(?<=[.!?])\\s+");
        int run = 0;
        for (String s : sentences) {
            if (!sentenceLooksEnglish(s)) {
                break;
            }
            run++;
        }
        return run;
    }

    /** Word coverage of the continuation against a tokenizer vocabulary. */
    public static double wordCoverage(eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer tok, String text) {
        List<String> w = words(text);
        if (w.isEmpty()) {
            return 0.0;
        }
        int known = 0;
        for (String word : w) {
            if (tok.encode(word).size() == 1) {
                known++;
            }
        }
        return (double) known / w.size();
    }
}
