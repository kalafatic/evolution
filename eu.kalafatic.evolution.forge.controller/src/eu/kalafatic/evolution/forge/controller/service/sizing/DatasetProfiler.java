package eu.kalafatic.evolution.forge.controller.service.sizing;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic dataset-intelligence analyzer. Produces a {@link DatasetProfile} from a
 * tokenized corpus by measuring token-type diversity, empirical entropy, type-level
 * repetition, content-level exact-duplicate sequences, and a lower-bound effective-token
 * estimate. This is the input that lets AUTO sizing distinguish "many tokens" from "many
 * <em>informative</em> tokens".
 *
 * <p>Content-level duplication is measured by exact sequence equality (hash-encoded); the
 * effective-token estimate scales raw tokens by the fraction of non-duplicate sequences.
 * Near-duplicate (fuzzy) content is a documented limitation, not measured here.</p>
 */
public final class DatasetProfiler {

    private DatasetProfiler() {}

    /**
     * Profiles a corpus of token sequences. Each {@code int[]} is one sequence (document or
     * window). Exact duplicate sequences are detected and reduce the effective-token count.
     */
    public static DatasetProfile profile(long totalBytes, long totalDocuments, long totalCharacters,
                                         Iterable<int[]> sequences, int topK) {
        Map<Integer, Long> counts = new HashMap<>();
        Set<String> uniqueSequences = new HashSet<>();
        long rawTokens = 0;
        long totalSequences = 0;

        for (int[] seq : sequences) {
            if (seq == null) continue;
            totalSequences++;
            uniqueSequences.add(Arrays.toString(seq));
            for (int t : seq) {
                counts.merge(t, 1L, Long::sum);
                rawTokens++;
            }
        }

        long uniqueTokens = counts.size();
        double entropy = 0.0;
        double n = Math.max(1.0, (double) rawTokens);
        for (long c : counts.values()) {
            double p = c / n;
            entropy -= p * Math.log(p);
        }

        long topSum = 0;
        for (long c : counts.values().stream()
                .sorted((a, b) -> Long.compare(b, a))
                .limit(Math.max(1, topK))
                .toList()) {
            topSum += c;
        }
        double topKConcentration = topSum / n;

        // Type-level repetition (informational).
        double typeDuplication = rawTokens > 0 ? 1.0 - (double) uniqueTokens / (double) rawTokens : 0.0;

        // Content-level duplication: the fraction of sequences that are exact duplicates.
        double sequenceDuplication = totalSequences > 0
                ? 1.0 - (double) uniqueSequences.size() / (double) totalSequences : 0.0;

        // Effective tokens: raw tokens scaled by the non-duplicate-sequence fraction. This
        // distinguishes a corpus of many distinct documents from one that repeats the same
        // content, without penalising the normal token-type frequency of natural text.
        long effectiveTokens = Math.max(1, (long) ((double) rawTokens * (1.0 - sequenceDuplication)));

        double contentDiversity = totalSequences > 0
                ? (double) uniqueSequences.size() / (double) totalSequences : 1.0;
        double fragmentation = totalCharacters > 0
                ? (double) rawTokens / (double) totalCharacters : 0.0;

        String profileId = Long.toHexString(
                (rawTokens * 31 + uniqueTokens * 131 + uniqueSequences.size() * 11
                        + Double.doubleToLongBits(entropy) * 17 + totalBytes));

        return new DatasetProfile(totalBytes, totalDocuments, totalCharacters, rawTokens,
                uniqueTokens, entropy, typeDuplication, effectiveTokens, topKConcentration,
                profileId, contentDiversity, fragmentation);
    }

    /** Convenience: profiles a single concatenated token stream (no sequence duplication). */
    public static DatasetProfile profile(long totalBytes, long totalDocuments, long totalCharacters,
                                         int[] tokens, int topK) {
        return profile(totalBytes, totalDocuments, totalCharacters, java.util.List.of(tokens), topK);
    }

    /**
     * Preliminary profile of a raw corpus string before the BPE tokenizer is trained. It
     * samples words (bounded) to measure unique-word count, empirical entropy and type-level
     * repetition, and uses the supplied {@code rawTokens} (a pre-tokenization estimate) as the
     * token count. Content-level near-duplicate analysis is NOT performed here (no document
     * boundaries / tokenizer); {@code effectiveTokens} therefore equals {@code rawTokens} at
     * this stage. This is an informational input to preliminary AUTO sizing, not a claim of
     * measured learnable information.
     */
    public static DatasetProfile profileCorpus(String corpus, long rawTokens, long totalDocuments,
                                               long totalBytes, int sampleCap) {
        long raw = Math.max(1, rawTokens);
        if (corpus == null || corpus.trim().isEmpty()) {
            String id = Long.toHexString(raw * 31 + totalBytes);
            double fragmentation = totalBytes > 0 ? (double) raw / (double) totalBytes : 0.0;
            return new DatasetProfile(totalBytes, Math.max(1, totalDocuments), 0, raw, raw,
                    Math.log(Math.max(2, raw)), 0.0, raw, 1.0, id, 1.0, fragmentation);
        }
        // Bounded word sampling: iterate the corpus character-wise and stop after
        // sampleCap words, so profiling never materializes a full split of a large corpus.
        Map<String, Long> counts = new HashMap<>();
        int n = 0;
        int start = 0;
        for (int i = 0; i < corpus.length() && n < sampleCap; i++) {
            if (Character.isWhitespace(corpus.charAt(i))) {
                if (i > start) {
                    counts.merge(corpus.substring(start, i), 1L, Long::sum);
                    n++;
                }
                start = i + 1;
            }
        }
        if (n < sampleCap && start < corpus.length()) {
            counts.merge(corpus.substring(start), 1L, Long::sum);
            n++;
        }
        long unique = counts.size();
        double entropy = 0.0;
        for (long c : counts.values()) {
            double p = (double) c / n;
            entropy -= p * Math.log(p);
        }
        double typeDuplication = n > 0 ? 1.0 - (double) unique / n : 0.0;
        long topSum = 0;
        for (long c : counts.values().stream()
                .sorted((a, b) -> Long.compare(b, a))
                .limit(Math.max(1, 1000))
                .toList()) {
            topSum += c;
        }
        double topKConcentration = topSum / Math.max(1, n);
        // Preliminary: no content-level duplication measured yet.
        long effectiveTokens = raw;
        double contentDiversity = n > 0 ? (double) unique / (double) n : 1.0;
        double fragmentation = totalBytes > 0 ? (double) raw / (double) totalBytes : 0.0;
        String id = Long.toHexString(raw * 31 + unique * 131 + Double.doubleToLongBits(entropy) * 17 + totalBytes);
        return new DatasetProfile(totalBytes, Math.max(1, totalDocuments), corpus.length(), raw,
                unique, entropy, typeDuplication, effectiveTokens, topKConcentration, id,
                contentDiversity, fragmentation);
    }
}
