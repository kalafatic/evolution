package eu.kalafatic.evolution.forge.data.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Data-driven dataset profile computed from the prepared {@link NormalizedSample}s before
 * any training decision is made.
 *
 * <p>The profile captures information content — record/token counts, character- and
 * sample-level diversity, duplicate pressure, sequence-length distribution, and
 * conversation/document structure — so the architecture, vocabulary and training
 * decisions are driven by measured data properties, never by raw file size. A large but
 * highly redundant corpus reports high duplicate ratios and low diversity, and is
 * therefore not over-valued relative to a smaller, diverse corpus.</p>
 *
 * <p>This is a pure, deterministic function of the sample list and is intended to be
 * persisted in the canonical {@code .evodata} artifact metadata.</p>
 */
public final class DatasetProfile {

    public final long totalRecords;
    public final long totalChars;
    public final long totalTokens;
    public final int conversationCount;
    public final int documentCount;
    public final long uniqueNormalizedSamples;
    public final long duplicateSamples;
    public final int minChars;
    public final int maxChars;
    public final double meanChars;
    public final double medianChars;
    /** Distinct characters / total characters — a diversity proxy in [0, 1]. */
    public final double uniqueCharRatio;
    /** Unique normalized samples / total samples — higher means less redundancy. */
    public final double uniqueSampleRatio;

    private DatasetProfile(long totalRecords, long totalChars, long totalTokens,
                           int conversationCount, int documentCount, long uniqueNormalizedSamples,
                           long duplicateSamples, int minChars, int maxChars, double meanChars,
                           double medianChars, double uniqueCharRatio, double uniqueSampleRatio) {
        this.totalRecords = totalRecords;
        this.totalChars = totalChars;
        this.totalTokens = totalTokens;
        this.conversationCount = conversationCount;
        this.documentCount = documentCount;
        this.uniqueNormalizedSamples = uniqueNormalizedSamples;
        this.duplicateSamples = duplicateSamples;
        this.minChars = minChars;
        this.maxChars = maxChars;
        this.meanChars = meanChars;
        this.medianChars = medianChars;
        this.uniqueCharRatio = uniqueCharRatio;
        this.uniqueSampleRatio = uniqueSampleRatio;
    }

    /** Computes the profile for the given prepared samples (null/empty-safe). */
    public static DatasetProfile compute(List<NormalizedSample> samples) {
        long records = 0, chars = 0, tokens = 0;
        int conversations = 0;
        int minChars = Integer.MAX_VALUE, maxChars = Integer.MIN_VALUE;
        List<Integer> lengths = new ArrayList<>();
        Set<Character> distinctChars = new HashSet<>();
        Set<String> distinctNormalized = new HashSet<>();

        if (samples != null) {
            for (NormalizedSample s : samples) {
                if (s == null) continue;
                records++;
                String full = s.toFullText();
                int len = full != null ? full.length() : 0;
                chars += len;
                tokens += s.getTokenCount() > 0 ? s.getTokenCount() : (len / 4);
                if (s.getConversationId() != null || s.getType() == TrainingSampleType.CONVERSATION) {
                    conversations++;
                }
                lengths.add(len);
                minChars = Math.min(minChars, len);
                maxChars = Math.max(maxChars, len);
                if (full != null) {
                    for (int i = 0; i < full.length(); i++) {
                        distinctChars.add(full.charAt(i));
                    }
                    String norm = full.toLowerCase().replaceAll("[^a-z0-9]", "");
                    if (!norm.isEmpty()) {
                        distinctNormalized.add(norm);
                    }
                }
            }
        }

        if (records == 0) {
            return new DatasetProfile(0, 0, 0, 0, 0, 0, 0, 0, 0, 0.0, 0.0, 0.0, 0.0);
        }

        Collections.sort(lengths);
        double mean = chars / (double) records;
        double median = lengths.get(lengths.size() / 2);
        double uniqueCharRatio = chars > 0 ? (double) distinctChars.size() / chars : 0.0;
        double uniqueSampleRatio = records > 0 ? (double) distinctNormalized.size() / records : 0.0;
        long duplicates = Math.max(0, records - distinctNormalized.size());
        int documents = (int) (records - conversations);

        return new DatasetProfile(records, chars, tokens, conversations, documents,
                distinctNormalized.size(), duplicates,
                minChars == Integer.MAX_VALUE ? 0 : minChars,
                maxChars == Integer.MIN_VALUE ? 0 : maxChars,
                mean, median, uniqueCharRatio, uniqueSampleRatio);
    }

    /** Human-readable summary of the profile (also suitable for logs/reports). */
    public String summarize() {
        return String.format(
                "records=%d chars=%d tokens=%d conversations=%d documents=%d "
                        + "uniqueSamples=%d duplicates=%d charLen[min=%d max=%d mean=%.1f median=%d] "
                        + "uniqueCharRatio=%.3f uniqueSampleRatio=%.3f",
                totalRecords, totalChars, totalTokens, conversationCount, documentCount,
                uniqueNormalizedSamples, duplicateSamples, minChars, maxChars, meanChars,
                (int) medianChars, uniqueCharRatio, uniqueSampleRatio);
    }
}
