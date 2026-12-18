package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Universal data-quality diagnostics used by the preparation pipeline:
 * content integrity checks, language-script distribution, deterministic SimHash
 * near-duplicate detection with LSH buckets, and structural template-family detection.
 *
 * <p>Template families are REPORTED (REVIEW), never silently deleted: repetition can be
 * legitimate in textbooks/specifications. Only exact/normalized duplicates and high-similarity
 * near-duplicates are excluded by policy.</p>
 */
public final class PreparationDiagnostics {

    private PreparationDiagnostics() {}

    /**
     * Version of the conservative meaning-preserving cleaning pipeline. Persisted in the
     * preparation diagnostics ({@code cleaning.version}) and included in the preparation
     * cache key so artifacts produced by an older pipeline are never silently reused.
     */
    public static final String CLEANING_PIPELINE_VERSION = "conservative-clean-1";

    /** Function words used to form structural template skeletons. */
    private static final Set<String> TEMPLATE_ANCHORS = new HashSet<>(Arrays.asList(
            "a", "an", "the", "this", "that", "these", "those", "is", "are", "was", "were",
            "to", "of", "in", "on", "at", "for", "with", "and", "or", "but", "let", "lets", "let's",
            "we", "you", "our", "your", "it", "its", "will", "can", "have", "has", "be", "by",
            "from", "as", "about", "called", "today", "hello", "welcome", "example", "step"));

    /** Low-quality detection result (genuine defects only; short useful content is preserved). */
    public static String lowQualityReason(String text) {
        if (text == null || text.trim().isEmpty()) return "empty text";
        String trimmed = text.trim();
        int replacement = 0, control = 0;
        int len = trimmed.length();
        for (int i = 0; i < len; i++) {
            char c = trimmed.charAt(i);
            if (c == '\uFFFD') replacement++;
            else if (c < 32 && c != '\n' && c != '\r' && c != '\t') control++;
        }
        if (replacement * 100 > len * 2) return "replacement-character flood";
        if (control * 100 > len * 2) return "binary/control-character content";
        String repeat = pathologicalRepeatReason(trimmed);
        if (repeat != null) return repeat;
        return null;
    }

    /**
     * Detects extreme accidental single-character runs. Small runs (under 200 characters)
     * are always preserved because they are common in legitimate text, tables, markup and
     * source code. A run is treated as corruption only when it is both long and dominant
     * in the record, or pathologically long regardless of document length.
     */
    public static String pathologicalRepeatReason(String text) {
        if (text == null || text.length() < 200) return null;
        int len = text.length();
        int run = 1;
        char prev = text.charAt(0);
        for (int i = 1; i < len; i++) {
            char c = text.charAt(i);
            if (c == prev) {
                run++;
            } else {
                if (isPathologicalRun(prev, run, len)) return "repeated-character corruption";
                prev = c;
                run = 1;
            }
        }
        if (isPathologicalRun(prev, run, len)) return "repeated-character corruption";
        return null;
    }

    private static boolean isPathologicalRun(char c, int run, int textLen) {
        if (run < 200 || Character.isWhitespace(c)) return false;
        return run >= 2000 || run * 4L >= (long) textLen;
    }

    /** Result of conservative record cleaning: repaired text or an explicit rejection reason. */
    public static final class CleanResult {
        public final boolean changed;
        public final String rejectReason;

        CleanResult(boolean changed, String rejectReason) {
            this.changed = changed;
            this.rejectReason = rejectReason;
        }
    }

    /**
     * Conservatively cleans a record in place without destroying meaningful content:
     * normalizes line endings, strips non-printable control characters (except newline/tab),
     * removes low-density U+FFFD replacement characters, preserves punctuation, accents,
     * Unicode, math, code and markup, and rejects records whose corruption ratio exceeds the
     * safe threshold or that contain pathological repeated-character corruption.
     */
    public static CleanResult cleanSample(NormalizedSample sample) {
        if (sample == null) return new CleanResult(false, "empty sample");
        boolean[] changed = new boolean[]{false};

        String instruction = sample.getInstruction();
        if (instruction != null) {
            CleanedField cf = cleanField(instruction);
            if (cf.rejectReason != null) return new CleanResult(changed[0], cf.rejectReason);
            if (cf.changed) { sample.setInstruction(cf.text); changed[0] = true; }
        }
        String response = sample.getResponse();
        if (response != null) {
            CleanedField cf = cleanField(response);
            if (cf.rejectReason != null) return new CleanResult(changed[0], cf.rejectReason);
            if (cf.changed) { sample.setResponse(cf.text); changed[0] = true; }
        }
        String text = sample.getText();
        if (text != null) {
            CleanedField cf = cleanField(text);
            if (cf.rejectReason != null) return new CleanResult(changed[0], cf.rejectReason);
            if (cf.changed) { sample.setText(cf.text); changed[0] = true; }
        }
        if (sample.getConversationMessages() != null && !sample.getConversationMessages().isEmpty()) {
            for (NormalizedMessage msg : sample.getConversationMessages()) {
                if (msg == null || msg.getText() == null) continue;
                CleanedField cf = cleanField(msg.getText());
                if (cf.rejectReason != null) return new CleanResult(changed[0], cf.rejectReason);
                if (cf.changed) { msg.setText(cf.text); changed[0] = true; }
                if (cf.text.trim().isEmpty()) {
                    return new CleanResult(changed[0], "malformed conversation (empty message after cleaning)");
                }
            }
        }
        if (sample.getMessages() != null && !sample.getMessages().isEmpty()) {
            for (NormalizedSample.Message msg : sample.getMessages()) {
                if (msg == null || msg.getContent() == null) continue;
                CleanedField cf = cleanField(msg.getContent());
                if (cf.rejectReason != null) return new CleanResult(changed[0], cf.rejectReason);
                if (cf.changed) { msg.setContent(cf.text); changed[0] = true; }
                if (cf.text.trim().isEmpty()) {
                    return new CleanResult(changed[0], "malformed conversation (empty message after cleaning)");
                }
            }
        }
        if (changed[0]) {
            sample.recalculateCountsAndHash();
            eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.addTransformation(
                    sample, "conservative-cleaning");
        }
        String full = sample.toFullText();
        String repeat = pathologicalRepeatReason(full);
        if (repeat != null) return new CleanResult(changed[0], repeat);
        if (full == null || full.trim().isEmpty()) {
            return new CleanResult(changed[0], "empty text");
        }
        return new CleanResult(changed[0], null);
    }

    private static final class CleanedField {
        final String text;
        final boolean changed;
        final String rejectReason;

        CleanedField(String text, boolean changed, String rejectReason) {
            this.text = text;
            this.changed = changed;
            this.rejectReason = rejectReason;
        }
    }

    private static CleanedField cleanField(String raw) {
        if (raw == null) return new CleanedField(null, false, null);
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
        String nfc = java.text.Normalizer.normalize(normalized, java.text.Normalizer.Form.NFC);
        boolean unicodeChanged = !nfc.equals(normalized);
        normalized = nfc;
        int len = normalized.length();
        int replacement = 0, control = 0;
        for (int i = 0; i < len; i++) {
            char c = normalized.charAt(i);
            if (c == '\uFFFD') replacement++;
            else if (Character.isISOControl(c) && c != '\n' && c != '\t') control++;
        }
        if (len > 0 && (replacement + control) * 100L > (long) len * 2L) {
            if (replacement * 100L > (long) len * 2L) {
                return new CleanedField(raw, false, "replacement-character flood");
            }
            return new CleanedField(raw, false, "binary/control-character content");
        }
        boolean changed = unicodeChanged;
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = normalized.charAt(i);
            if (c == '\uFFFD' || (Character.isISOControl(c) && c != '\n' && c != '\t')) {
                changed = true;
                continue;
            }
            sb.append(c);
        }
        if (!changed && normalized.equals(raw)) {
            return new CleanedField(raw, false, null);
        }
        return new CleanedField(sb.toString(), true, null);
    }

    /**
     * Resolves the official source split label for a sample without guessing from arbitrary
     * absolute directories. Explicit metadata labels take precedence; otherwise the filename
     * (and archive-relative location when present) is inspected for recognized split tokens.
     */
    public static String sourceSplitOf(NormalizedSample sample) {
        if (sample == null) return null;
        Map<String, Object> meta = sample.getMetadata();
        for (String key : new String[]{"sourceSplit", "split"}) {
            Object v = meta.get(key);
            if (v != null) {
                String normalized = eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata
                        .normalizeSplitLabel(String.valueOf(v));
                if (normalized != null) return normalized;
            }
        }
        if (Boolean.TRUE.equals(meta.get(
                eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SPLIT_INFERENCE_SUPPRESSED))) {
            return null;
        }
        Object location = meta.get("sourceLocation");
        if (location != null) {
            String inferred = eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata
                    .inferSplitFromPath(String.valueOf(location));
            if (inferred != null) return inferred;
        }
        Object sourcePath = meta.get("sourcePath");
        if (sourcePath != null) {
            String p = String.valueOf(sourcePath);
            int slash = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
            String fileName = slash >= 0 ? p.substring(slash + 1) : p;
            String inferred = eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata
                    .inferSplitFromPath(fileName);
            if (inferred != null) return inferred;
        }
        if (sample.getSource() != null) {
            String inferred = eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata
                    .inferSplitFromPath(sample.getSource());
            if (inferred != null) return inferred;
        }
        return null;
    }

    /** Deterministic 64-bit SimHash over word 3-shingles (documents shorter than 3 words hash exact). */
    public static long simhash(String text) {
        if (text == null) return 0L;
        long[] vector = new long[64];
        String[] firstFour = new String[4];
        int totalWords = 0;
        String prev2 = null, prev1 = null;
        StringBuilder word = new StringBuilder();
        int len = text.length();
        for (int i = 0; i <= len; i++) {
            char c = i < len ? text.charAt(i) : ' ';
            boolean alnum = i < len && (Character.isLetter(c) || Character.isDigit(c));
            if (alnum) {
                word.append(Character.toLowerCase(c));
            } else if (word.length() > 0) {
                String w = word.toString();
                word.setLength(0);
                totalWords++;
                if (totalWords <= 4) firstFour[totalWords - 1] = w;
                if (totalWords >= 3) {
                    String shingle = prev2 + " " + prev1 + " " + w;
                    long h = mix64(shingle.hashCode() * 0x9E3779B97F4A7C15L + 0xD1B54A32D192ED03L);
                    for (int b = 0; b < 64; b++) {
                        vector[b] += ((h >>> b) & 1L) == 1L ? 1 : -1;
                    }
                }
                prev2 = prev1;
                prev1 = w;
            }
        }
        if (totalWords < 3) {
            StringBuilder joined = new StringBuilder();
            for (int i = 0; i < totalWords; i++) {
                if (i > 0) joined.append(' ');
                joined.append(firstFour[i]);
            }
            long h = mix64(joined.toString().hashCode() * 0x9E3779B97F4A7C15L + 0xD1B54A32D192ED03L);
            for (int b = 0; b < 64; b++) {
                vector[b] += ((h >>> b) & 1L) == 1L ? 1 : -1;
            }
        }
        long hash = 0L;
        for (int b = 0; b < 64; b++) if (vector[b] > 0) hash |= (1L << b);
        return hash;
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** LSH-bucketed near-duplicate index (8 x 8-bit band keys, bounded false-positive check Hamming). */
    public static final class NearDuplicateIndex {
        private final Map<Long, List<Long>> buckets = new HashMap<>();
        private final int maxHamming;

        public NearDuplicateIndex(int maxHamming) {
            this.maxHamming = Math.max(0, maxHamming);
        }

        public boolean mightContainNear(long hash) {
            for (int band = 0; band < 8; band++) {
                long key = ((hash >>> (band * 8)) & 0xFFL) | (band << 8);
                List<Long> candidates = buckets.get(key);
                if (candidates == null) continue;
                for (long other : candidates) {
                    int hamming = Long.bitCount(hash ^ other);
                    if (hamming <= maxHamming) return true;
                }
            }
            return false;
        }

        public void add(long hash) {
            for (int band = 0; band < 8; band++) {
                long key = ((hash >>> (band * 8)) & 0xFFL) | (band << 8);
                buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(hash);
            }
        }
    }

    /**
     * Structural template key: normalizes the opening (first ~12 words) and closing (last ~8
     * words) sentences by replacing content words with {@code w}, digits with {@code #}.
     * Documents sharing boilerplate structure collapse to the same key even when their
     * substituted topics/entities differ.
     */
    public static String templateKey(String text) {
        if (text == null) return "";
        String[] first = new String[12];
        String[] last = new String[8];
        int total = 0;
        StringBuilder word = new StringBuilder();
        int len = text.length();
        boolean started = false;
        for (int i = 0; i <= len; i++) {
            char c = i < len ? text.charAt(i) : ' ';
            boolean ws = Character.isWhitespace(c);
            if (!ws) {
                word.append(c);
                started = true;
            } else if (word.length() > 0) {
                String w = word.toString();
                word.setLength(0);
                total++;
                if (total <= 12) first[total - 1] = w;
                last[(total - 1) % 8] = w;
            }
        }
        if (total == 0) return "";
        int open = Math.min(12, total);
        int closeCount = Math.min(8, Math.max(0, total - open));
        String[] openWords = new String[open];
        System.arraycopy(first, 0, openWords, 0, open);
        String[] closeWords = new String[closeCount];
        if (closeCount > 0) {
            int startIdx = total - closeCount;
            for (int i = 0; i < closeCount; i++) {
                closeWords[i] = last[(startIdx + i) % 8];
            }
        }
        return skeleton(openWords) + " || " + skeleton(closeWords);
    }

    private static String skeleton(String[] words) {
        StringBuilder sb = new StringBuilder();
        for (String raw : words) {
            StringBuilder wb = new StringBuilder();
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                if (Character.isLetterOrDigit(c) || c == '\'') wb.append(Character.toLowerCase(c));
            }
            String w = wb.toString();
            if (w.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            if (TEMPLATE_ANCHORS.contains(w)) sb.append(w);
            else if (isNumeric(w)) sb.append('#');
            else sb.append('w');
        }
        return sb.toString();
    }

    private static boolean isNumeric(String w) {
        boolean dot = false;
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (c == '.') { if (dot) return false; dot = true; }
            else if (!Character.isDigit(c)) return false;
        }
        return w.length() > 0;
    }

    /** Very lightweight script detector (no external language model). */
    public static String detectScript(String text) {
        if (text == null) return "unknown";
        int latin = 0, cyrillic = 0, greek = 0, arabic = 0, hebrew = 0, han = 0, kana = 0, hangul = 0, devanagari = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) continue;
            Character.UnicodeScript sc = Character.UnicodeScript.of(cp);
            switch (sc) {
                case LATIN: latin++; break;
                case CYRILLIC: cyrillic++; break;
                case GREEK: greek++; break;
                case ARABIC: arabic++; break;
                case HEBREW: hebrew++; break;
                case HAN: han++; break;
                case HIRAGANA: case KATAKANA: kana++; break;
                case HANGUL: hangul++; break;
                case DEVANAGARI: devanagari++; break;
                default: break;
            }
        }
        int max = Math.max(Math.max(latin, cyrillic), Math.max(Math.max(greek, arabic), Math.max(hebrew, han)));
        max = Math.max(max, Math.max(Math.max(kana, hangul), devanagari));
        if (max == 0) return "unknown";
        if (max == latin) return "latin";
        if (max == cyrillic) return "cyrillic";
        if (max == greek) return "greek";
        if (max == arabic) return "arabic";
        if (max == hebrew) return "hebrew";
        if (max == han) return "han";
        if (max == kana) return "kana";
        if (max == hangul) return "hangul";
        return "devanagari";
    }

    /** Counts raw JSON array of warnings across all samples (for report summary). */
    public static int warningCount(NormalizedSample s) {
        Object w = s.getMetadata().get("extractionWarnings");
        if (w instanceof List<?> list) return list.size();
        if (w instanceof org.json.JSONArray arr) return arr.length();
        return 0;
    }

    public static JSONObject buildDiagnostics(List<NormalizedSample> accepted,
                                              long recordsRead, long rejected, long exactDup,
                                              long normalizedDup, long nearDup,
                                              Map<String, Integer> templateFamilies,
                                              Map<String, Long> qualityRejectReasons,
                                              List<String> warnings, boolean partial, boolean failed) {
        Map<String, Integer> formats = new LinkedHashMap<>();
        Map<String, Integer> scripts = new LinkedHashMap<>();
        Map<String, Integer> transformations = new LinkedHashMap<>();
        long minChars = Long.MAX_VALUE, maxChars = 0, totalChars = 0;
        int extractionWarnings = 0;
        for (NormalizedSample s : accepted) {
            Object fmt = s.getMetadata().get("sourceFormat");
            formats.merge(fmt != null ? String.valueOf(fmt) : "unknown", 1, Integer::sum);
            scripts.merge(detectScript(s.toFullText()), 1, Integer::sum);
            Object tr = s.getMetadata().get("transformations");
            if (tr instanceof List) {
                for (Object t : (List<?>) tr) transformations.merge(String.valueOf(t), 1, Integer::sum);
            }
            long len = s.toFullText().length();
            minChars = Math.min(minChars, len);
            maxChars = Math.max(maxChars, len);
            totalChars += len;
            extractionWarnings += warningCount(s);
        }
        return buildDiagnosticsFromAggregates(accepted.size(), recordsRead, rejected, exactDup,
                normalizedDup, nearDup, formats, scripts, transformations, extractionWarnings,
                accepted.isEmpty() ? 0 : minChars, maxChars, totalChars, templateFamilies,
                qualityRejectReasons, warnings, partial, failed);
    }

    /** Bounded-memory diagnostics builder used by the streaming preparation pipeline. */
    public static JSONObject buildDiagnosticsFromAggregates(
            long acceptedCount, long recordsRead, long rejected, long exactDup,
            long normalizedDup, long nearDup,
            Map<String, Integer> formats, Map<String, Integer> scripts,
            Map<String, Integer> transformations, int extractionWarnings,
            long minChars, long maxChars, long totalChars,
            Map<String, Integer> templateFamilies, Map<String, Long> qualityRejectReasons,
            List<String> warnings, boolean partial, boolean failed) {
        JSONObject d = new JSONObject();
        d.put("schemaVersion", "evodata-preparation-diagnostics-1");
        d.put("recordsRead", recordsRead);
        d.put("recordsAccepted", acceptedCount);
        d.put("recordsRejected", rejected);
        d.put("exactDuplicates", exactDup);
        d.put("normalizedDuplicates", normalizedDup);
        d.put("nearDuplicates", nearDup);

        JSONObject fmtJson = new JSONObject();
        for (Map.Entry<String, Integer> e : formats.entrySet()) fmtJson.put(e.getKey(), e.getValue());
        JSONObject scriptJson = new JSONObject();
        for (Map.Entry<String, Integer> e : scripts.entrySet()) scriptJson.put(e.getKey(), e.getValue());
        JSONObject trJson = new JSONObject();
        for (Map.Entry<String, Integer> e : transformations.entrySet()) trJson.put(e.getKey(), e.getValue());
        d.put("formatDistribution", fmtJson);
        d.put("languageScriptDistribution", scriptJson);
        d.put("transformationDistribution", trJson);
        d.put("extractionWarningsTotal", extractionWarnings);
        d.put("minChars", minChars);
        d.put("maxChars", maxChars);
        d.put("meanChars", acceptedCount == 0 ? 0.0 : (double) totalChars / acceptedCount);

        JSONArray families = new JSONArray();
        int familyCount = 0, familyDocs = 0;
        List<Map.Entry<String, Integer>> sorted = new ArrayList<>(templateFamilies.entrySet());
        sorted.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        for (Map.Entry<String, Integer> e : sorted) {
            if (e.getValue() < 2) continue;
            familyCount++;
            familyDocs += e.getValue();
            if (families.length() < 25) {
                JSONObject fam = new JSONObject();
                fam.put("template", e.getKey());
                fam.put("documents", e.getValue());
                fam.put("decision", "REVIEW");
                families.put(fam);
            }
        }
        d.put("templateFamiliesCount", familyCount);
        d.put("templateFamilyDocuments", familyDocs);
        d.put("templateFamilies", families);

        JSONObject qr = new JSONObject();
        for (Map.Entry<String, Long> e : qualityRejectReasons.entrySet()) qr.put(e.getKey(), e.getValue());
        d.put("qualityRejectionReasons", qr);

        JSONArray warnArr = new JSONArray();
        for (String w : warnings) warnArr.put(w);
        d.put("warnings", warnArr);

        String verdict;
        if (failed) verdict = "PREPARATION_FAILED";
        else if (partial || !warnings.isEmpty() || extractionWarnings > 0 || !qualityRejectReasons.isEmpty()
                || nearDup > 0 || familyCount > 0) verdict = "PREPARATION_WITH_WARNINGS";
        else verdict = "PREPARATION_VERIFIED";
        d.put("verdict", verdict);
        return d;
    }
}
