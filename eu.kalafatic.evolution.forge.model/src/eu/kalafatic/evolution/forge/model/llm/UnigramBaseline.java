package eu.kalafatic.evolution.forge.model.llm;

/**
 * Empirical unigram language-model baseline.
 *
 * <p>The uniform baseline {@code ln(vocabSize)} is only a sanity check: it assumes every
 * token is equally likely. A stronger, still-trivial baseline predicts the empirical
 * token frequency distribution (no context). A model that only learns token frequencies
 * achieves the unigram cross-entropy, which is typically several nats below
 * {@code ln(vocabSize)} for natural-language corpora. Requiring a candidate to beat
 * <em>this</em> baseline (by a margin) is a much more meaningful "it actually learned
 * something" test than merely clearing the uniform bar.</p>
 *
 * <p>Frequencies MUST be fitted exclusively on the training partition; validation data
 * must never contribute to the distribution. Add-alpha (Laplace) smoothing keeps unseen
 * validation tokens finite.</p>
 */
public final class UnigramBaseline {

    private UnigramBaseline() {}

    /** Default Laplace smoothing weight (add-1). */
    public static final double DEFAULT_ALPHA = 1.0;

    /**
     * Counts token-id occurrences across training sequences (train partition only).
     * Tokens outside {@code [0, vocabSize)} are ignored.
     */
    public static long[] countTokens(int[][] trainSequences, int vocabSize) {
        if (vocabSize <= 0) throw new IllegalArgumentException("vocabSize must be positive: " + vocabSize);
        long[] counts = new long[vocabSize];
        if (trainSequences == null) return counts;
        for (int[] seq : trainSequences) {
            if (seq == null) continue;
            for (int t : seq) {
                if (t >= 0 && t < vocabSize) counts[t]++;
            }
        }
        return counts;
    }

    /**
     * Applies add-{@code alpha} (Laplace) smoothing to a count vector, returning a
     * probability distribution that assigns non-zero mass to every token id (so unseen
     * validation tokens never produce {@code -ln(0) = Infinity}).
     */
    public static double[] smooth(long[] counts, double alpha) {
        if (counts == null || counts.length == 0) throw new IllegalArgumentException("counts must be non-empty");
        if (alpha <= 0) alpha = DEFAULT_ALPHA;
        long total = 0;
        for (long c : counts) total += c;
        double denom = (double) total + alpha * counts.length;
        double[] probs = new double[counts.length];
        for (int i = 0; i < counts.length; i++) {
            probs[i] = (counts[i] + alpha) / denom;
        }
        return probs;
    }

    /**
     * Mean cross-entropy (nats/token) of {@code probs} over validation target token ids.
     * Returns {@link Double#NaN} when no in-range target tokens are present.
     */
    public static double crossEntropy(double[] probs, int[] validationTargets) {
        if (probs == null || validationTargets == null || validationTargets.length == 0) {
            return Double.NaN;
        }
        double sum = 0.0;
        long n = 0;
        for (int t : validationTargets) {
            if (t >= 0 && t < probs.length) {
                sum += -Math.log(probs[t]);
                n++;
            }
        }
        return n > 0 ? sum / n : Double.NaN;
    }

    /**
     * Convenience one-shot: fits the empirical unigram distribution on the training
     * sequences, applies add-1 smoothing, and returns the mean cross-entropy over the
     * validation targets.
     */
    public static double evaluate(int[][] trainSequences, int[] validationTargets, int vocabSize) {
        return crossEntropy(smooth(countTokens(trainSequences, vocabSize), DEFAULT_ALPHA), validationTargets);
    }
}
