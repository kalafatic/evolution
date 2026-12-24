package eu.kalafatic.evolution.forge.controller.service.sizing;

import org.json.JSONObject;

/**
 * Immutable, deterministic description of a training dataset's measured information
 * characteristics. This is the input to AUTO sizing: it separates the <em>raw</em> size of
 * a corpus from its <em>learnable information content</em>, so a large-but-repetitive corpus
 * is not mistaken for a large-and-diverse one.
 */
public final class DatasetProfile {

    /** Total raw bytes of the source corpus. */
    public final long totalBytes;
    /** Total documents / records. */
    public final long totalDocuments;
    /** Total raw characters. */
    public final long totalCharacters;
    /** Raw token count (as produced by the tokenizer, including window overlap if applied). */
    public final long rawTokens;
    /** Number of distinct token types observed. */
    public final long uniqueTokens;
    /** Shannon entropy (nats) of the empirical token distribution. */
    public final double tokenEntropy;
    /** Type-level repetition ratio in [0,1): 1 - uniqueTokens/rawTokens. */
    public final double duplicationRatio;
    /** Lower-bound estimate of unique learnable token information. */
    public final long effectiveTokens;
    /** Fraction of raw tokens accounted for by the top-1k token types (concentration). */
    public final double topKConcentration;
    /** Stable identity for provenance (deterministic over identical input). */
    public final String profileId;
    /**
     * Measured content diversity in (0,1]: for sequence profiles this is the fraction of
     * distinct document/window sequences (unique sequences / total sequences); for
     * preliminary word-sampled corpus profiles it is the fraction of distinct sampled words.
     */
    public final double contentDiversity;
    /**
     * Measured tokenizer fragmentation: raw token count per character of source text.
     * Higher values mean the tokenizer fragments text into more (shorter) units; zero when
     * character count is unknown.
     */
    public final double tokenFragmentation;

    DatasetProfile(long totalBytes, long totalDocuments, long totalCharacters, long rawTokens,
                   long uniqueTokens, double tokenEntropy, double duplicationRatio,
                   long effectiveTokens, double topKConcentration, String profileId) {
        this(totalBytes, totalDocuments, totalCharacters, rawTokens, uniqueTokens, tokenEntropy,
                duplicationRatio, effectiveTokens, topKConcentration, profileId,
                Math.max(0.0, 1.0 - duplicationRatio),
                totalCharacters > 0 ? (double) rawTokens / (double) totalCharacters : 0.0);
    }

    DatasetProfile(long totalBytes, long totalDocuments, long totalCharacters, long rawTokens,
                   long uniqueTokens, double tokenEntropy, double duplicationRatio,
                   long effectiveTokens, double topKConcentration, String profileId,
                   double contentDiversity, double tokenFragmentation) {
        this.totalBytes = totalBytes;
        this.totalDocuments = totalDocuments;
        this.totalCharacters = totalCharacters;
        this.rawTokens = rawTokens;
        this.uniqueTokens = uniqueTokens;
        this.tokenEntropy = tokenEntropy;
        this.duplicationRatio = duplicationRatio;
        this.effectiveTokens = effectiveTokens;
        this.topKConcentration = topKConcentration;
        this.profileId = profileId;
        this.contentDiversity = contentDiversity;
        this.tokenFragmentation = tokenFragmentation;
    }

    public JSONObject toJson() {
        JSONObject json = new JSONObject();
        json.put("totalBytes", totalBytes);
        json.put("totalDocuments", totalDocuments);
        json.put("totalCharacters", totalCharacters);
        json.put("rawTokens", rawTokens);
        json.put("uniqueTokens", uniqueTokens);
        json.put("tokenEntropy", tokenEntropy);
        json.put("duplicationRatio", duplicationRatio);
        json.put("effectiveTokens", effectiveTokens);
        json.put("topKConcentration", topKConcentration);
        json.put("profileId", profileId);
        json.put("contentDiversity", contentDiversity);
        json.put("tokenFragmentation", tokenFragmentation);
        return json;
    }

    @Override
    public String toString() {
        return String.format(
                "DatasetProfile{raw=%d unique=%d entropy=%.2f dup=%.3f effective=%d profileId=%s}",
                rawTokens, uniqueTokens, tokenEntropy, duplicationRatio, effectiveTokens, profileId);
    }
}
