package eu.kalafatic.evolution.controller.quality;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Independent, deterministic evaluator of generated language quality.
 *
 * <p>It exists because the previous quality gate only checked that output was non-empty and
 * free of control characters, surrogates and simple repetitions. A well-formed word salad
 * ("Since in to this traer, that that the oric way ...") passed that gate while carrying no
 * meaning. This evaluator is deliberately <b>not</b> derived from the training loss: it
 * measures properties of the produced TEXT against an independent reference continuation of
 * the same prompt.</p>
 *
 * <p>Checks (all must pass; thresholds are explicit constants below and are exercised by
 * positive and negative examples in {@code SemanticQualityEvaluatorTest}):</p>
 *
 * <ol>
 *   <li><b>Length</b>: enough tokens to be language at all.</li>
 *   <li><b>Word shape</b>: the generated tokens are real word-like units, not byte fragments.</li>
 *   <li><b>Function-word rate</b>: sentence structure rather than a keyword list.</li>
 *   <li><b>Repetition</b>: no degenerate loop of repeated n-grams.</li>
 *   <li><b>Continuation relevance</b>: BOTH content-word and bigram overlap with the
 *       reference continuation of the same prompt are required. This is what separates
 *       "plausible-looking" text from text that continues the topic it was given: a word
 *       salad can reuse one or two common words, but not the reference's word pairs.</li>
 *   <li><b>Sentence termination</b>: the continuation reaches a sentence boundary.</li>
 * </ol>
 *
 * <p>Scope: this is a lexical/syntactic continuity oracle for base-model continuations. It
 * is not a factual-accuracy or instruction-following evaluator, and a PASS must never be
 * presented as general chat capability. When no reference continuation is available the
 * evaluator returns {@link Status#NOT_VERIFIED} — absence of evidence is not evidence of
 * quality.</p>
 */
public final class SemanticQualityEvaluator {

    /** Evaluator version stamped into authoritative re-evaluation records (B3). */
    public static final String EVALUATOR_VERSION = "semantic-quality-evaluator-v2.1";

    /** Outcome of an evaluation; {@link #NOT_VERIFIED} must never be treated as a pass. */
    public enum Status {
        VERIFIED,
        NOT_VERIFIED,
        FAILED
    }

    /** Minimum number of word tokens for a continuation to be evaluable. */
    static final int MIN_TOKENS = 6;
    /** Minimum fraction of tokens that must be word-like (letters, no pathological repeats). */
    static final double MIN_VALID_WORD_RATIO = 0.85;
    /** Coherent English prose is roughly 30-55% function words; accept a wide band. */
    static final double MIN_FUNCTION_WORD_RATE = 0.15;
    static final double MAX_FUNCTION_WORD_RATE = 0.75;
    /** Maximum fraction of repeated trigrams (degenerate looping). */
    static final double MAX_REPETITION_RATIO = 0.35;
    /** Minimum content-word overlap with the reference continuation. */
    static final double MIN_CONTENT_OVERLAP = 0.10;
    /** Minimum fraction of the reference's bigrams that the continuation reproduces. */
    static final double MIN_BIGRAM_OVERLAP = 0.10;
    /** A reference shorter than this (in bigrams) is too short to judge continuation quality. */
    static final int MIN_REFERENCE_BIGRAMS = 4;

    private static final Set<String> FUNCTION_WORDS = new HashSet<>(Arrays.asList(
            "the", "a", "an", "and", "or", "but", "if", "then", "than", "that", "this", "these",
            "those", "is", "are", "was", "were", "be", "been", "being", "am", "do", "does", "did",
            "have", "has", "had", "will", "would", "can", "could", "may", "might", "must", "shall",
            "should", "of", "in", "on", "at", "to", "for", "with", "by", "from", "as", "into",
            "about", "over", "under", "between", "through", "during", "before", "after", "above",
            "below", "up", "down", "out", "off", "again", "further", "once", "here", "there",
            "when", "where", "why", "how", "all", "any", "both", "each", "few", "more", "most",
            "other", "some", "such", "no", "nor", "not", "only", "own", "same", "so", "too",
            "very", "it", "its", "it's", "i", "you", "he", "she", "we", "they", "them", "his",
            "her", "their", "our", "your", "my", "me", "us", "him", "who", "whom", "which",
            "what", "while", "because", "although", "though", "since", "until", "unless"));

    private SemanticQualityEvaluator() {
    }

    /** Result of evaluating one generated continuation against one reference continuation. */
    public static final class Report {
        public final Status status;
        public final double contentOverlap;
        public final double bigramOverlap;
        public final double functionWordRate;
        public final double repetitionRatio;
        public final double validWordRatio;
        public final int tokens;
        public final List<String> reasons;

        Report(Status status, double contentOverlap, double bigramOverlap, double functionWordRate,
               double repetitionRatio, double validWordRatio, int tokens, List<String> reasons) {
            this.status = status;
            this.contentOverlap = contentOverlap;
            this.bigramOverlap = bigramOverlap;
            this.functionWordRate = functionWordRate;
            this.repetitionRatio = repetitionRatio;
            this.validWordRatio = validWordRatio;
            this.tokens = tokens;
            this.reasons = reasons;
        }

        public boolean passed() {
            return status == Status.VERIFIED;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT,
                    "SemanticQuality[%s tokens=%d contentOverlap=%.3f bigramOverlap=%.3f "
                            + "functionWords=%.3f repetition=%.3f validWords=%.3f reasons=%s]",
                    status, tokens, contentOverlap, bigramOverlap, functionWordRate,
                    repetitionRatio, validWordRatio, reasons);
        }
    }

    /** Aggregate result over several independently evaluated continuations. */
    public static final class SetReport {
        public final List<Report> reports;
        public final Status status;
        public final List<String> reasons;

        SetReport(List<Report> reports, Status status, List<String> reasons) {
            this.reports = reports;
            this.status = status;
            this.reasons = reasons;
        }

        public boolean passed() {
            return status == Status.VERIFIED;
        }

        @Override
        public String toString() {
            return "SemanticQualitySet[" + status + " n=" + reports.size() + " reasons=" + reasons + "]";
        }
    }

    /**
     * Evaluates a single generated continuation against its reference continuation.
     * Both texts are expected to be continuations of the SAME prompt; the reference must
     * come from held-out data, never from the training text that produced the model.
     */
    public static Report evaluate(String generated, String reference) {
        return evaluate(generated, reference, false);
    }

    /**
     * Evaluates a single generated continuation, optionally allowing the continuation to be
     * cut off by a generation token cap ({@code truncatedEnding=true}).
     *
     * <p>A fixed-cap generation cannot always reach a sentence boundary (math/LaTeX or long
     * sentences routinely exceed the cap); penalising that as a semantic failure measures the
     * evaluator's cap, not the model. When the caller knows generation stopped at the cap,
     * pass {@code truncatedEnding=true} so the sentence-boundary criterion is not treated as
     * a failure. All other checks (word shape, function-word rate, repetition, topical
     * overlap with the reference) remain mandatory.</p>
     */
    public static Report evaluate(String generated, String reference, boolean truncatedEnding) {
        List<String> reasons = new ArrayList<>();
        List<String> genTokens = tokens(generated);
        List<String> refTokens = tokens(reference);

        int tokens = genTokens.size();
        double functionWordRate = rate(genTokens, FUNCTION_WORDS);
        double validWordRatio = validWordRatio(genTokens);
        double repetition = trigramRepetition(genTokens);
        double contentOverlap = contentOverlap(genTokens, refTokens);
        double bigramOverlap = bigramOverlap(genTokens, refTokens);
        int refBigrams = Math.max(0, refTokens.size() - 1);

        if (tokens < MIN_TOKENS) {
            reasons.add("continuation is too short to evaluate (" + tokens + " word tokens, need "
                    + MIN_TOKENS + ")");
            return new Report(Status.FAILED, contentOverlap, bigramOverlap, functionWordRate,
                    repetition, validWordRatio, tokens, reasons);
        }
        if (validWordRatio < MIN_VALID_WORD_RATIO) {
            reasons.add(String.format(Locale.ROOT,
                    "only %.0f%% of tokens are word-like (need %.0f%%) — token/byte corruption",
                    validWordRatio * 100.0, MIN_VALID_WORD_RATIO * 100.0));
        }
        if (functionWordRate < MIN_FUNCTION_WORD_RATE || functionWordRate > MAX_FUNCTION_WORD_RATE) {
            reasons.add(String.format(Locale.ROOT,
                    "function-word rate %.0f%% outside the grammatical band %.0f%%-%.0f%%",
                    functionWordRate * 100.0, MIN_FUNCTION_WORD_RATE * 100.0, MAX_FUNCTION_WORD_RATE * 100.0));
        }
        if (repetition > MAX_REPETITION_RATIO) {
            reasons.add(String.format(Locale.ROOT,
                    "repetitive output: %.0f%% of trigrams repeat (max %.0f%%)",
                    repetition * 100.0, MAX_REPETITION_RATIO * 100.0));
        }
        if (!truncatedEnding && !endsWithSentencePunctuation(generated)) {
            reasons.add("continuation does not reach a sentence boundary");
        }

        // Continuation relevance is only meaningful with a reference long enough to judge.
        boolean referenceUsable = refBigrams >= MIN_REFERENCE_BIGRAMS;
        if (referenceUsable) {
            // BOTH signals are required. Content-word overlap alone can be produced by a
            // word salad that happens to reuse two common words (the Dec-11 output reused
            // "model" and "sequence" while saying nothing); a real continuation of the same
            // prompt also reuses at least some word bigrams.
            if (contentOverlap < MIN_CONTENT_OVERLAP || bigramOverlap < MIN_BIGRAM_OVERLAP) {
                reasons.add(String.format(Locale.ROOT,
                        "continuation is not about the reference topic "
                                + "(content overlap %.0f%% of %.0f%%, bigram overlap %.0f%% of %.0f%%)",
                        contentOverlap * 100.0, MIN_CONTENT_OVERLAP * 100.0,
                        bigramOverlap * 100.0, MIN_BIGRAM_OVERLAP * 100.0));
            }
        }

        if (!reasons.isEmpty()) {
            return new Report(Status.FAILED, contentOverlap, bigramOverlap, functionWordRate,
                    repetition, validWordRatio, tokens, reasons);
        }
        if (!referenceUsable) {
            reasons.add("no usable reference continuation: semantic quality cannot be verified");
            return new Report(Status.NOT_VERIFIED, contentOverlap, bigramOverlap, functionWordRate,
                    repetition, validWordRatio, tokens, reasons);
        }
        return new Report(Status.VERIFIED, contentOverlap, bigramOverlap, functionWordRate,
                repetition, validWordRatio, tokens, reasons);
    }

    /**
     * Evaluates a set of (generated, reference) continuation pairs.
     *
     * <p>VERIFIED only when every pair is VERIFIED; FAILED if any pair fails; NOT_VERIFIED
     * otherwise (e.g. too few pairs or unusable references). A single pair is never enough
     * evidence for acceptance.</p>
     */
    public static SetReport evaluateSet(List<String> generated, List<String> references) {
        return evaluateSet(generated, references, null);
    }

    /**
     * Set evaluation with per-case truncation flags ({@code null} = no case was truncated).
     * See {@link #evaluate(String, String, boolean)}.
     */
    public static SetReport evaluateSet(List<String> generated, List<String> references,
                                        List<Boolean> truncatedEndingFlags) {
        List<String> reasons = new ArrayList<>();
        List<Report> reports = new ArrayList<>();
        if (generated == null || references == null || generated.size() != references.size()
                || generated.isEmpty()
                || (truncatedEndingFlags != null && truncatedEndingFlags.size() != generated.size())) {
            reasons.add("generated/reference sets are missing or mismatched");
            return new SetReport(reports, Status.NOT_VERIFIED, reasons);
        }
        boolean anyFailed = false;
        int verified = 0;
        for (int i = 0; i < generated.size(); i++) {
            boolean truncated = truncatedEndingFlags != null && Boolean.TRUE.equals(truncatedEndingFlags.get(i));
            Report r = evaluate(generated.get(i), references.get(i), truncated);
            reports.add(r);
            if (r.status == Status.FAILED) {
                anyFailed = true;
                for (String reason : r.reasons) {
                    reasons.add("case " + (i + 1) + ": " + reason);
                }
            } else if (r.status == Status.VERIFIED) {
                verified++;
            }
        }
        if (anyFailed) {
            return new SetReport(reports, Status.FAILED, reasons);
        }
        // Set-level integrity checks: a model that emits the same generic continuation for
        // every prompt (template collapse) or that merely copies every held-out reference
        // verbatim (leakage/memorisation) must not obtain a false PASS.
        if (generated.size() >= 4) {
            java.util.Map<String, Integer> frequencies = new java.util.HashMap<>();
            int maxFreq = 0;
            int exactCopies = 0;
            for (int i = 0; i < generated.size(); i++) {
                String norm = generated.get(i).replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
                int f = frequencies.merge(norm, 1, Integer::sum);
                maxFreq = Math.max(maxFreq, f);
                String refNorm = references.get(i).replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
                if (!norm.isEmpty() && norm.equals(refNorm)) {
                    exactCopies++;
                }
            }
            if (maxFreq * 2 > generated.size() || frequencies.size() < 2) {
                reasons.add("template collapse: the same continuation is repeated in "
                        + maxFreq + "/" + generated.size() + " cases");
                return new SetReport(reports, Status.FAILED, reasons);
            }
            if (exactCopies == generated.size()) {
                reasons.add("all " + generated.size()
                        + " continuations are verbatim copies of the held-out references "
                        + "(no generalisation evidence)");
                return new SetReport(reports, Status.FAILED, reasons);
            }
        }
        if (verified < 2) {
            reasons.add("at least two independently verified continuations are required");
            return new SetReport(reports, Status.NOT_VERIFIED, reasons);
        }
        return new SetReport(reports, Status.VERIFIED, reasons);
    }

    // ------------------------------------------------------------------
    // Metrics
    // ------------------------------------------------------------------

    /** Word tokens: letters/digits/apostrophes; everything else is a separator. */
    static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (Character.isLetterOrDigit(cp) || cp == '\'') {
                cur.appendCodePoint(cp);
            } else if (cur.length() > 0) {
                out.add(cur.toString().toLowerCase(Locale.ROOT));
                cur.setLength(0);
            }
            i += Character.charCount(cp);
        }
        if (cur.length() > 0) {
            out.add(cur.toString().toLowerCase(Locale.ROOT));
        }
        return out;
    }

    private static double rate(List<String> tokens, Set<String> dictionary) {
        if (tokens.isEmpty()) {
            return 0.0;
        }
        int hits = 0;
        for (String t : tokens) {
            if (dictionary.contains(t)) {
                hits++;
            }
        }
        return (double) hits / (double) tokens.size();
    }

    /** A token is word-like if it is alphabetic (or numeric) and has no 4+ identical repeats. */
    private static double validWordRatio(List<String> tokens) {
        if (tokens.isEmpty()) {
            return 0.0;
        }
        int valid = 0;
        for (String t : tokens) {
            if (isWordLike(t)) {
                valid++;
            }
        }
        return (double) valid / (double) tokens.size();
    }

    private static boolean isWordLike(String token) {
        if (token.isEmpty() || token.length() > 30) {
            return false;
        }
        boolean allLettersOrDigits = true;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '\'') {
                allLettersOrDigits = false;
                break;
            }
        }
        if (!allLettersOrDigits) {
            return false;
        }
        int run = 1;
        for (int i = 1; i < token.length(); i++) {
            run = token.charAt(i) == token.charAt(i - 1) ? run + 1 : 1;
            if (run >= 4) {
                return false;
            }
        }
        return true;
    }

    /** Fraction of trigrams that occur more than once (degenerate looping detector). */
    private static double trigramRepetition(List<String> tokens) {
        if (tokens.size() < 3) {
            return 0.0;
        }
        List<String> trigrams = new ArrayList<>(tokens.size() - 2);
        for (int i = 0; i + 2 < tokens.size(); i++) {
            trigrams.add(tokens.get(i) + " " + tokens.get(i + 1) + " " + tokens.get(i + 2));
        }
        Set<String> distinct = new HashSet<>(trigrams);
        return 1.0 - ((double) distinct.size() / (double) trigrams.size());
    }

    /** Jaccard overlap of content words (function words excluded). */
    private static double contentOverlap(List<String> generated, List<String> reference) {
        Set<String> gen = contentWords(generated);
        Set<String> ref = contentWords(reference);
        if (ref.isEmpty() || gen.isEmpty()) {
            return 0.0;
        }
        Set<String> inter = new HashSet<>(gen);
        inter.retainAll(ref);
        Set<String> union = new HashSet<>(gen);
        union.addAll(ref);
        return (double) inter.size() / (double) union.size();
    }

    private static Set<String> contentWords(List<String> tokens) {
        Set<String> out = new HashSet<>();
        for (String t : tokens) {
            if (!FUNCTION_WORDS.contains(t) && t.length() > 1) {
                out.add(t);
            }
        }
        return out;
    }

    /** Fraction of the reference's bigrams that also appear in the generated text. */
    private static double bigramOverlap(List<String> generated, List<String> reference) {
        if (reference.size() < 2) {
            return 0.0;
        }
        Set<String> genBigrams = new HashSet<>();
        for (int i = 0; i + 1 < generated.size(); i++) {
            genBigrams.add(generated.get(i) + " " + generated.get(i + 1));
        }
        int hits = 0;
        int total = 0;
        for (int i = 0; i + 1 < reference.size(); i++) {
            total++;
            if (genBigrams.contains(reference.get(i) + " " + reference.get(i + 1))) {
                hits++;
            }
        }
        return total == 0 ? 0.0 : (double) hits / (double) total;
    }

    private static boolean endsWithSentencePunctuation(String text) {
        if (text == null) {
            return false;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        char last = trimmed.charAt(trimmed.length() - 1);
        return last == '.' || last == '!' || last == '?' || last == '"' || last == '\'';
    }
}
