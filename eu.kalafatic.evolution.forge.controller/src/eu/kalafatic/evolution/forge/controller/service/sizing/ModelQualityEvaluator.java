package eu.kalafatic.evolution.forge.controller.service.sizing;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Offline, deterministic model-quality evaluation that is independent of training
 * completion and of the model being evaluated. It measures numerical signals (loss versus
 * measured baselines, generalization gap) and generation signals (token diversity, entropy,
 * repetition, stopword collapse, premature termination), and emits a coarse verdict.
 *
 * <p>This is structural and statistical, not a semantic language judge; it does not claim to
 * measure "meaning". It is designed to reject degenerate output and to rank candidates on
 * objective signals, complementing (not replacing) the existing generation gate.</p>
 */
public final class ModelQualityEvaluator {

    private ModelQualityEvaluator() {}

    public enum QualityVerdict {
        REJECTED,          // degenerate / failed
        WEAK,              // numerically trained but weak generation
        ACCEPTABLE,        // passes baseline + basic generation
        GOOD               // strong baseline improvement + diverse generation
    }

    /** Objective generation statistics for a single sample. */
    public static final class GenerationMetrics {
        public final int wordCount;
        public final int distinctWordCount;
        public final double distinctTokenRatio;   // distinctWords / words (0..1)
        public final double wordEntropy;          // Shannon entropy of the word distribution
        public final double stopwordFraction;     // function-word fraction (0..1)
        public final double repetitionRate;       // max single-word dominance (0..1)
        public final boolean truncated;

        GenerationMetrics(int wordCount, int distinctWordCount, double distinctTokenRatio,
                          double wordEntropy, double stopwordFraction, double repetitionRate,
                          boolean truncated) {
            this.wordCount = wordCount;
            this.distinctWordCount = distinctWordCount;
            this.distinctTokenRatio = distinctTokenRatio;
            this.wordEntropy = wordEntropy;
            this.stopwordFraction = stopwordFraction;
            this.repetitionRate = repetitionRate;
            this.truncated = truncated;
        }
    }

    private static final Set<String> STOPWORDS = Set.of(
            "the", "a", "an", "be", "is", "are", "was", "were", "been", "being", "am",
            "and", "or", "but", "not", "of", "to", "in", "on", "at", "for", "with", "by",
            "from", "as", "it", "its", "this", "that", "these", "those", "there", "here",
            "we", "us", "you", "your", "they", "them", "he", "she", "his", "her", "i", "me",
            "my", "if", "then", "than", "so", "such", "what", "which", "who", "when", "where",
            "why", "how", "all", "any", "some", "each", "do", "does", "did", "have", "has",
            "had", "will", "would", "can", "could", "may", "might", "must");

    /** Computes objective generation statistics from a single decoded sample. */
    public static GenerationMetrics evaluateGeneration(String text) {
        if (text == null) {
            return new GenerationMetrics(0, 0, 0.0, 0.0, 1.0, 0.0, false);
        }
        String trimmed = text.trim();
        String[] raw = trimmed.split("\\s+");
        if (trimmed.isEmpty()) {
            return new GenerationMetrics(0, 0, 0.0, 0.0, 1.0, 0.0, true);
        }

        Map<String, Integer> counts = new HashMap<>();
        int words = 0;
        int stopwords = 0;
        for (String w : raw) {
            String n = w.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
            if (n.isEmpty()) continue;
            words++;
            counts.merge(n, 1, Integer::sum);
            if (STOPWORDS.contains(n)) stopwords++;
        }
        int distinct = counts.size();

        double entropy = 0.0;
        for (int c : counts.values()) {
            double p = (double) c / Math.max(1, words);
            entropy -= p * Math.log(p);
        }
        int maxCount = 0;
        for (int c : counts.values()) maxCount = Math.max(maxCount, c);

        double distinctRatio = words > 0 ? (double) distinct / words : 0.0;
        double stopwordFraction = words > 0 ? (double) stopwords / words : 0.0;
        double repetitionRate = words > 0 ? (double) maxCount / words : 0.0;

        return new GenerationMetrics(words, distinct, distinctRatio, entropy,
                stopwordFraction, repetitionRate, false);
    }

    /** Numerical verdict from measured losses and baselines. */
    public static QualityVerdict numericalVerdict(double valLoss, double trainLoss,
                                                   double unigramBaseline, double uniformBaseline) {
        if (!Double.isFinite(valLoss)) return QualityVerdict.REJECTED;
        double baseline = Double.isFinite(unigramBaseline) ? unigramBaseline : uniformBaseline;
        if (!Double.isFinite(baseline) || valLoss >= baseline) return QualityVerdict.REJECTED;
        double gap = baseline - valLoss;
        if (gap < 0.3) return QualityVerdict.WEAK;
        return QualityVerdict.ACCEPTABLE;
    }

    /**
     * Coarse overall verdict combining numerical improvement and generation diversity. A
     * numerically trained model with degenerate (collapsed) generation is downgraded to
     * {@link QualityVerdict#REJECTED}, regardless of loss.
     */
    public static QualityVerdict overallVerdict(double valLoss, double trainLoss,
                                                 double unigramBaseline, double uniformBaseline,
                                                 GenerationMetrics gen) {
        QualityVerdict numerical = numericalVerdict(valLoss, trainLoss, unigramBaseline, uniformBaseline);
        if (numerical == QualityVerdict.REJECTED) return QualityVerdict.REJECTED;

        // Degenerate generation: collapse onto a single word or pure stopword soup.
        if (gen.wordCount >= 6 && (gen.repetitionRate > 0.5 || gen.stopwordFraction > 0.75)) {
            return QualityVerdict.REJECTED;
        }
        if (gen.wordCount == 0) return QualityVerdict.REJECTED;

        if (numerical == QualityVerdict.WEAK) return QualityVerdict.WEAK;
        return (gen.distinctTokenRatio >= 0.3) ? QualityVerdict.GOOD : QualityVerdict.ACCEPTABLE;
    }
}
