package eu.kalafatic.evolution.forge.tokenizer.impl;

import eu.kalafatic.evolution.forge.tokenizer.api.Tokenizer;
import java.util.*;

/**
 * A simplified SentencePiece-style tokenizer.
 *
 * <p>The tokenization algorithm mirrors llama.cpp's {@code llm_tokenizer_spm_session}
 * exactly: the text is split into UTF-8 character symbols, every space is escaped
 * to the metaspace symbol (U+2581) with a leading metaspace added, and adjacent
 * symbol pairs whose concatenation exists in the vocabulary are merged greedily
 * (all token scores equal, ties broken by larger left index). Unknown symbols
 * fall back to per-byte tokens. This makes native EVO tokenization bit-identical
 * to llama.cpp / Ollama for {@code tokenizer.ggml.model=llama} GGUFs.</p>
 */
public class SimpleBPETokenizer implements Tokenizer {

    /** SentencePiece-style metaspace character (replaces ' '). */
    public static final String METASPACE = "\u2581";

    private Map<String, Integer> vocab = new LinkedHashMap<>();
    private Map<Integer, String> invVocab = new HashMap<>();

    /**
     * Maximum number of corpus characters used for BPE frequency statistics during
     * {@link #train}. A value of {@link Integer#MAX_VALUE} uses the whole corpus.
     * The previous hard-coded value (100_000) sampled only a tiny leading slice of
     * large corpora, which starved the vocabulary of rare subword merges.
     */
    private int maxSamplingChars = 1_000_000;

    /** Observability: characters actually used for BPE statistics by the last {@link #train}. */
    private int lastSampledChars;
    /** Observability: number of corpus regions that contributed to the last {@link #train}. */
    private int lastSampleSlices;

    /** Sets the corpus sampling budget used by {@link #train}. */
    public void setMaxSamplingChars(int maxSamplingChars) {
        this.maxSamplingChars = maxSamplingChars > 0 ? maxSamplingChars : Integer.MAX_VALUE;
    }

    public int getMaxSamplingChars() {
        return maxSamplingChars;
    }

    /** Characters used for BPE statistics by the most recent {@link #train} (observability). */
    public int getLastSampledChars() {
        return lastSampledChars;
    }

    /** Number of corpus regions that contributed to the most recent {@link #train}. */
    public int getLastSampleSlices() {
        return lastSampleSlices;
    }

    /**
     * Number of strata the corpus is divided into for BPE statistics. The sampling budget is
     * split evenly across the strata, so every region of the corpus contributes regardless
     * of where it appears in the stream.
     */
    static final int SAMPLING_STRATA = 8;

    /**
     * Returns deterministic, word-aligned slices covering the whole corpus.
     *
     * <p>The corpus is divided into {@link #SAMPLING_STRATA} contiguous segments of equal
     * length; from the centre of each segment a word-aligned slice of
     * {@code budget / SAMPLING_STRATA} characters is taken. Consequences:</p>
     *
     * <ul>
     *   <li>every corpus region (beginning, middle, end) contributes to the vocabulary;</li>
     *   <li>the result is a pure function of the corpus, budget and strata — no RNG, so
     *       repeated runs are bit-identical;</li>
     *   <li>memory stays bounded by {@code budget} characters of slices plus the corpus
     *       string the caller already holds (no additional full-corpus copy);</li>
     *   <li>slices never overlap (each segment contributes at most its own length), and
     *       they are aligned to metaspace boundaries so no word is cut in half.</li>
     * </ul>
     *
     * <p>For corpora at or below the budget the whole corpus is returned unchanged, which
     * preserves the exact historical behaviour for small inputs.</p>
     */
    static List<String> sampleCorpusSlices(String escaped, int budget) {
        if (escaped == null || escaped.isEmpty()) {
            return Collections.emptyList();
        }
        int usableBudget = budget <= 0 ? Integer.MAX_VALUE : budget;
        if (escaped.length() <= usableBudget) {
            return Collections.singletonList(escaped);
        }
        int perSlice = Math.max(1, usableBudget / SAMPLING_STRATA);
        int segment = Math.max(1, escaped.length() / SAMPLING_STRATA);
        List<String> slices = new ArrayList<>(SAMPLING_STRATA);
        for (int s = 0; s < SAMPLING_STRATA; s++) {
            int segStart = s * segment;
            int segEnd = Math.min(escaped.length(), segStart + segment);
            int length = Math.min(perSlice, segEnd - segStart);
            if (length <= 1) {
                continue;
            }
            int start = segStart + (segEnd - segStart - length) / 2;
            int end = Math.min(escaped.length(), start + length);
            // Extend to complete-word boundaries: start at the previous metaspace (that
            // character belongs to the preceding word, so cut *after* it) and end at the
            // next metaspace (exclusive).
            if (start > 0) {
                int prevMeta = escaped.lastIndexOf(METASPACE, start - 1);
                start = prevMeta < 0 ? 0 : prevMeta;
            }
            if (end < escaped.length()) {
                int nextMeta = escaped.indexOf(METASPACE, end);
                end = nextMeta < 0 ? escaped.length() : nextMeta;
            }
            if (end > start) {
                slices.add(escaped.substring(start, end));
            }
        }
        return slices;
    }

    public void train(String corpus, int targetVocabSize) {
        vocab.clear();
        vocab.put("<unk>", 0);
        vocab.put("<s>", 1);
        vocab.put("</s>", 2);
        vocab.put(METASPACE, 3);

        int id = 4;
        if (targetVocabSize >= 260) {
            for (int b = 0; b < 256; b++) {
                String byteToken = String.format("<0x%02X>", b);
                vocab.put(byteToken, id++);
            }
        }

        if (corpus != null && !corpus.isEmpty()) {
            String escaped = corpus.replace(" ", METASPACE);

            // Statistics are accumulated from deterministic, word-aligned slices spread
            // uniformly across the WHOLE corpus (see sampleCorpusSlices). The previous
            // implementation walked the corpus in order and stopped after maxSamplingChars,
            // so only the corpus prefix influenced the vocabulary — later regions (and any
            // document after the budget was consumed) could never contribute a merge.
            List<String> slices = sampleCorpusSlices(escaped, maxSamplingChars);
            lastSampleSlices = slices.size();
            int sampled = 0;
            for (String slice : slices) {
                sampled += slice.length();
            }
            lastSampledChars = sampled;

            // 1. Initial symbols: a FREQUENCY-GATED, BUDGET-CAPPED single-character
            //    inventory instead of one token per distinct code point. ASCII printable
            //    characters and common whitespace are always included (they are the backbone
            //    of the text the model must reproduce); every other code point only gets a
            //    token when it occurs frequently enough to justify it. Rare code points
            //    (emoji, one-off CJK / math symbols, etc.) fall back to the per-byte <0xXX>
            //    tokens, so they stop consuming slots the BPE merge pass needs to build
            //    common English subwords. This is what keeps a small vocabulary actually
            //    functional on small corpora. Iteration is by Unicode code point so
            //    supplementary-plane characters are never split into unpaired UTF-16
            //    surrogates.
            final int corpusLength = escaped.length();
            final int minSingleCharFreq = Math.max(3, corpusLength / 1_000_000);
            final int nonByteSlots = Math.max(0, targetVocabSize - vocab.size());
            final int singleCharBudget = Math.max(64, nonByteSlots / 4);

            // Count per-code-point frequencies over the whole corpus.
            Map<Integer, Integer> charFreqs = new LinkedHashMap<>();
            for (int i = 0; i < corpusLength; ) {
                int cp = escaped.codePointAt(i);
                charFreqs.merge(cp, 1, Integer::sum);
                i += Character.charCount(cp);
            }
            final int metaspaceCp = METASPACE.codePointAt(0);

            int[] idRef = new int[]{id};
            // Always-included ASCII printable + common whitespace: any such character that
            // occurs in the corpus at all gets a token regardless of frequency (cheap, and
            // it guarantees the model can spell any English text it saw). Gated by
            // occurrence so a tiny corpus does not consume the whole vocabulary and still
            // produces padding placeholders.
            for (int c = 0x20; c <= 0x7E && vocab.size() < targetVocabSize; c++) {
                if (!charFreqs.containsKey(c)) continue;
                String s = new String(Character.toChars(c));
                if (!vocab.containsKey(s)) {
                    vocab.put(s, idRef[0]++);
                }
            }
            for (int c : new int[]{'\n', '\t', '\r'}) {
                if (vocab.size() >= targetVocabSize) break;
                if (!charFreqs.containsKey(c)) continue;
                String s = new String(Character.toChars(c));
                if (!vocab.containsKey(s)) {
                    vocab.put(s, idRef[0]++);
                }
            }

            // Other code points: keep the most frequent ones (frequency-gated) up to the
            // single-character budget; everything rarer falls back to byte tokens.
            List<Integer> frequent = new ArrayList<>();
            for (Map.Entry<Integer, Integer> e : charFreqs.entrySet()) {
                int cp = e.getKey();
                if (cp == metaspaceCp) continue;
                boolean asciiAlways = (cp >= 0x20 && cp <= 0x7E) || cp == '\n' || cp == '\t' || cp == '\r';
                if (asciiAlways) continue;
                if (e.getValue() < minSingleCharFreq) continue;
                frequent.add(cp);
            }
            frequent.sort((a, b) -> {
                int cmp = Integer.compare(charFreqs.get(b), charFreqs.get(a));
                if (cmp != 0) return cmp;
                return Integer.compare(a, b);
            });
            int budgetUsed = 0;
            for (int cp : frequent) {
                if (vocab.size() >= targetVocabSize) break;
                if (budgetUsed >= singleCharBudget) break;
                String s = new String(Character.toChars(cp));
                if (!vocab.containsKey(s)) {
                    vocab.put(s, idRef[0]++);
                    budgetUsed++;
                }
            }
            id = idRef[0];

            // 2. Extract metaspace-prefixed words from the sampled slices and count
            //    frequencies. Every slice is complete-word aligned, so no partial word at a
            //    slice boundary distorts the statistics.
            Map<String, Integer> wordCounts = new HashMap<>();
            for (String slice : slices) {
                for (String w : slice.split(METASPACE)) {
                    if (w.isEmpty()) continue;
                    String pw = METASPACE + w;
                    wordCounts.put(pw, wordCounts.getOrDefault(pw, 0) + 1);
                }
            }

            class WordSpec {
                List<String> syms;
                int count;
                WordSpec(String word, int count) {
                    this.count = count;
                    this.syms = new ArrayList<>(word.length());
                    // Split by Unicode code point, never by UTF-16 char, so a
                    // surrogate pair (emoji etc.) stays a single mergeable symbol.
                    for (int i = 0; i < word.length(); ) {
                        int cp = word.codePointAt(i);
                        this.syms.add(new String(Character.toChars(cp)));
                        i += Character.charCount(cp);
                    }
                }
            }

            List<WordSpec> wordSpecs = new ArrayList<>(wordCounts.size());
            for (Map.Entry<String, Integer> entry : wordCounts.entrySet()) {
                wordSpecs.add(new WordSpec(entry.getKey(), entry.getValue()));
            }

            // Perform iterative BPE pair merges over unique word specifications
            while (vocab.size() < targetVocabSize) {
                Map<String, Integer> pairFreqs = new HashMap<>();
                for (WordSpec ws : wordSpecs) {
                    List<String> syms = ws.syms;
                    int count = ws.count;
                    for (int i = 0; i < syms.size() - 1; i++) {
                        String pair = syms.get(i) + syms.get(i + 1);
                        pairFreqs.put(pair, pairFreqs.getOrDefault(pair, 0) + count);
                    }
                }

                if (pairFreqs.isEmpty()) break;

                String bestPair = null;
                int maxFreq = 0;
                for (Map.Entry<String, Integer> entry : pairFreqs.entrySet()) {
                    if (entry.getValue() > maxFreq && !vocab.containsKey(entry.getKey())) {
                        maxFreq = entry.getValue();
                        bestPair = entry.getKey();
                    }
                }

                if (bestPair == null || maxFreq < 2) break;

                vocab.put(bestPair, id++);

                for (WordSpec ws : wordSpecs) {
                    List<String> syms = ws.syms;
                    int i = 0;
                    while (i < syms.size() - 1) {
                        if ((syms.get(i) + syms.get(i + 1)).equals(bestPair)) {
                            syms.set(i, bestPair);
                            syms.remove(i + 1);
                        } else {
                            i++;
                        }
                    }
                }
            }

            // 3. Add whole words (from the same representative slices) if target vocabulary
            //    capacity remains. Using the sampled words keeps whole-word tokens
            //    representative of the corpus rather than of its prefix.
            outer:
            for (String slice : slices) {
                for (String w : slice.split(METASPACE)) {
                    if (vocab.size() >= targetVocabSize) break outer;
                    if (w.isEmpty()) continue;
                    String pw = METASPACE + w;
                    if (!vocab.containsKey(pw)) {
                        vocab.put(pw, id++);
                    }
                }
            }
        }

        // Common fallback words (metaspace-prefixed, matching llama.cpp SPM semantics)
        String[] commonWords = {"the", "and", "in", "is", "of", "to", "evolution", "ai", "model", "java", "code", "hi", "hello"};
        for (String word : commonWords) {
            if (vocab.size() < targetVocabSize && !vocab.containsKey(word)) {
                vocab.put(word, id++);
            }
        }

        // Pad the vocabulary to the requested target size with never-occurring placeholder
        // tokens. This makes the produced vocabulary size deterministic and consistent
        // with the model architecture dimensions derived from the training target.
        while (vocab.size() < targetVocabSize) {
            vocab.put("<pad_" + id + ">", id++);
        }

        updateInvVocab();
    }

    private void updateInvVocab() {
        invVocab.clear();
        vocab.forEach((k, v) -> invVocab.put(v, k));
    }

    /** Primitive growable token-id buffer used to avoid Integer boxing during encoding. */
    private static final class IntTokenBuffer {
        private int[] data;
        private int size;
        IntTokenBuffer(int initialCapacity) {
            this.data = new int[Math.max(16, initialCapacity)];
        }
        void add(int value) {
            if (size == data.length) {
                data = java.util.Arrays.copyOf(data, data.length + (data.length >> 1) + 16);
            }
            data[size++] = value;
        }
        int size() { return size; }
        int get(int index) { return data[index]; }
        int[] toArray() { return java.util.Arrays.copyOf(data, size); }
    }

    @Override
    public List<Integer> encode(String text) {
        IntTokenBuffer encoded = encodeToBuffer(text);
        List<Integer> tokens = new ArrayList<>(encoded.size());
        for (int i = 0; i < encoded.size(); i++) {
            tokens.add(encoded.get(i));
        }
        return tokens;
    }

    /**
     * Encodes text into a primitive {@code int[]} without allocating boxed
     * {@code Integer} objects for every token. Token IDs are identical to
     * {@link #encode(String)}.
     */
    public int[] encodeToIntArray(String text) {
        return encodeToBuffer(text).toArray();
    }

    private IntTokenBuffer encodeToBuffer(String text) {
        IntTokenBuffer tokens = new IntTokenBuffer(text != null ? Math.max(16, text.length() / 4) : 16);
        if (text == null || text.isEmpty()) {
            return tokens;
        }

        // llama.cpp SPM tokenize(): add_space_prefix=true — a metaspace is
        // prepended, and every ' ' is escaped to the metaspace symbol.
        String escaped = METASPACE + text.replace(" ", METASPACE);

        // Split into UTF-8 character symbols
        List<String> symbols = new ArrayList<>();
        int i = 0;
        while (i < escaped.length()) {
            int cp = escaped.codePointAt(i);
            int charCount = Character.charCount(cp);
            symbols.add(escaped.substring(i, i + charCount));
            i += charCount;
        }
        int n = symbols.size();

        int[] prev = new int[n];
        int[] next = new int[n];
        for (int k = 0; k < n; k++) {
            prev[k] = k - 1;
            next[k] = (k < n - 1) ? k + 1 : -1;
        }

        boolean[] mergedAway = new boolean[n];
        Map<String, int[]> revMerge = new HashMap<>();

        // Priority queue ordered by score desc, then left index ASC — identical
        // tie-breaking to llama.cpp's llm_bigram_spm comparator with all scores 0
        // (its operator() returns true when the left candidate is "less", i.e.
        // higher score wins and, on ties, the SMALLER left index is popped first).
        PriorityQueue<int[]> workQueue = new PriorityQueue<>((a, b) -> {
            if (a[0] != b[0]) return Integer.compare(b[0], a[0]); // higher score first (always 0 here)
            return Integer.compare(a[1], b[1]); // smaller left index first
        });

        java.util.function.BiConsumer<Integer, Integer> tryAdd = (left, right) -> {
            if (left == -1 || right == -1) return;
            String pair = symbols.get(left) + symbols.get(right);
            Integer tokenId = vocab.get(pair);
            if (tokenId == null) return;
            revMerge.put(pair, new int[]{left, right});
            workQueue.add(new int[]{0, left, right, pair.length()});
        };

        for (int k = 1; k < n; k++) {
            tryAdd.accept(k - 1, k);
        }

        while (!workQueue.isEmpty()) {
            int[] bigram = workQueue.poll();
            int left = bigram[1];
            int right = bigram[2];
            int size = bigram[3];

            if (mergedAway[left] || mergedAway[right]) continue;
            if (symbols.get(left).length() + symbols.get(right).length() != size) continue;

            // merge the right sym into the left one
            symbols.set(left, symbols.get(left) + symbols.get(right));
            symbols.set(right, "");
            mergedAway[right] = true;

            int leftNext = (next[left] != right) ? next[left] : next[right];
            next[left] = leftNext;
            if (leftNext != -1) prev[leftNext] = left;

            tryAdd.accept(prev[left], left);
            tryAdd.accept(left, leftNext);
        }

        java.util.function.Consumer<String> resegment = new java.util.function.Consumer<String>() {
            @Override
            public void accept(String symText) {
                Integer tokenId = vocab.get(symText);
                if (tokenId != null) {
                    tokens.add(tokenId);
                    return;
                }
                int[] pair = revMerge.get(symText);
                if (pair != null) {
                    accept(symbols.get(pair[0]));
                    accept(symbols.get(pair[1]));
                    return;
                }
                // Output symbols that did not form tokens as UTF-8 bytes.
                byte[] bytes = symText.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                for (byte b : bytes) {
                    String byteTok = String.format("<0x%02X>", b & 0xFF);
                    Integer byteId = vocab.get(byteTok);
                    tokens.add(byteId != null ? byteId : getUnkTokenId());
                }
            }
        };

        int k = 0;
        while (k != -1) {
            if (!mergedAway[k]) {
                resegment.accept(symbols.get(k));
            }
            k = next[k];
        }
        return tokens;
    }

    public static class IncrementalDecoder {
        private final Map<Integer, String> invVocab;
        private final StringBuilder cumulativeText = new StringBuilder();
        private final java.io.ByteArrayOutputStream byteBuffer = new java.io.ByteArrayOutputStream();
        private final java.nio.charset.CharsetDecoder utf8Decoder = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE);
        // SentencePiece add_space_prefix inserts a leading metaspace at the start of
        // an encoded sequence. Its space equivalent must be stripped exactly once so
        // decode(encode(text)) round-trips, without dropping real internal spaces.
        private boolean leadingSpaceHandled = false;

        public IncrementalDecoder(Map<Integer, String> invVocab) {
            this.invVocab = invVocab != null ? invVocab : Collections.emptyMap();
        }

        /**
         * Accepts a single token ID and returns any newly decoded text snippet.
         */
        public String accept(int tokenId) {
            String tokStr = invVocab.getOrDefault(tokenId, "");
            if (tokStr == null || tokStr.isEmpty()) {
                return "";
            }

            if (isSpecialToken(tokStr)) {
                return "";
            }

            if (isByteToken(tokStr)) {
                byteBuffer.write(parseByteToken(tokStr));
                String newlyDecoded = decodePendingBytes(false);
                cumulativeText.append(newlyDecoded);
                return newlyDecoded;
            } else {
                // Non-byte subword token encountered.
                // Flush any pending accumulated bytes first.
                String flushedBytes = decodePendingBytes(true);
                cumulativeText.append(flushedBytes);
                String piece = tokStr.replace(METASPACE, " ");
                if (!leadingSpaceHandled) {
                    leadingSpaceHandled = true;
                    if (piece.startsWith(" ")) {
                        piece = piece.substring(1);
                    }
                }
                cumulativeText.append(piece);
                return flushedBytes + piece;
            }
        }

        /**
         * Flushes remaining pending bytes at the end of generation.
         */
        public String flush() {
            String remaining = decodePendingBytes(true);
            cumulativeText.append(remaining);
            return remaining;
        }

        public String getCumulativeText() {
            return cumulativeText.toString();
        }

        private String decodePendingBytes(boolean endOfInput) {
            if (byteBuffer.size() == 0) {
                return "";
            }

            byte[] rawBytes = byteBuffer.toByteArray();
            java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(rawBytes);
            java.nio.CharBuffer out = java.nio.CharBuffer.allocate(rawBytes.length * 2 + 10);

            utf8Decoder.reset();
            java.nio.charset.CoderResult result = utf8Decoder.decode(in, out, endOfInput);
            if (endOfInput) {
                utf8Decoder.flush(out);
            }

            out.flip();
            String decodedChunk = out.toString();

            int unconsumed = in.remaining();
            if (unconsumed > 0 && !endOfInput) {
                byte[] remainingBytes = new byte[unconsumed];
                System.arraycopy(rawBytes, in.position(), remainingBytes, 0, unconsumed);
                byteBuffer.reset();
                byteBuffer.write(remainingBytes, 0, unconsumed);
            } else {
                byteBuffer.reset();
            }

            return decodedChunk;
        }
    }

    public IncrementalDecoder createIncrementalDecoder() {
        return new IncrementalDecoder(invVocab);
    }

    @Override
    public String decode(List<Integer> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return "";
        }
        IncrementalDecoder decoder = createIncrementalDecoder();
        for (Integer token : tokens) {
            if (token != null) {
                decoder.accept(token);
            }
        }
        decoder.flush();
        return decoder.getCumulativeText();
    }

    public static boolean isByteToken(String tok) {
        if (tok != null && tok.length() == 6 && (tok.startsWith("<0x") || tok.startsWith("<0X")) && tok.endsWith(">")) {
            try {
                int val = Integer.parseInt(tok.substring(3, 5), 16);
                return val >= 0 && val <= 255;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    public static byte parseByteToken(String tok) {
        return (byte) Integer.parseInt(tok.substring(3, 5), 16);
    }

    public static boolean isSpecialToken(String tokStr) {
        if (tokStr == null || tokStr.isEmpty()) return false;
        if (tokStr.equals("<s>") || tokStr.equals("</s>") || tokStr.equals("<unk>")
                || tokStr.equals("<pad>") || tokStr.equals("<eos>") || tokStr.equals("<bos>")
                || tokStr.equals("<|im_end|>") || tokStr.equals("<|im_start|>") || tokStr.equals("<|endoftext|>")) {
            return true;
        }
        // Synthetic vocabulary-padding placeholders (<pad_N>) are never valid language
        // output and must be treated as reserved/special rather than emitted as text.
        if (tokStr.startsWith("<pad_") && tokStr.endsWith(">")) {
            return true;
        }
        return false;
    }

    public int getBosTokenId() {
        if (vocab.containsKey("<s>")) return vocab.get("<s>");
        if (vocab.containsKey("<bos>")) return vocab.get("<bos>");
        if (vocab.containsKey("<|im_start|>")) return vocab.get("<|im_start|>");
        return -1;
    }

    public int getEosTokenId() {
        if (vocab.containsKey("</s>")) return vocab.get("</s>");
        if (vocab.containsKey("<eos>")) return vocab.get("<eos>");
        if (vocab.containsKey("<|im_end|>")) return vocab.get("<|im_end|>");
        if (vocab.containsKey("<|endoftext|>")) return vocab.get("<|endoftext|>");
        return -1;
    }

    public int getUnkTokenId() {
        if (vocab.containsKey("<unk>")) return vocab.get("<unk>");
        return -1;
    }

    public int getPadTokenId() {
        if (vocab.containsKey("<pad>")) return vocab.get("<pad>");
        if (vocab.containsKey("<unk>")) return vocab.get("<unk>");
        return -1;
    }

    public String validateVocabulary() {
        StringBuilder sb = new StringBuilder();
        int size = vocab.size();
        sb.append(String.format("Vocabulary size: %d%n", size));

        int minId = Integer.MAX_VALUE;
        int maxId = Integer.MIN_VALUE;
        Set<Integer> uniqueIds = new HashSet<>();
        List<Integer> duplicateIds = new ArrayList<>();

        for (Map.Entry<String, Integer> entry : vocab.entrySet()) {
            int id = entry.getValue();
            if (id < minId) minId = id;
            if (id > maxId) maxId = id;
            if (!uniqueIds.add(id)) {
                duplicateIds.add(id);
            }
        }

        sb.append(String.format("ID range: %d - %d%n", minId == Integer.MAX_VALUE ? 0 : minId, maxId == Integer.MIN_VALUE ? 0 : maxId));
        sb.append(String.format("Duplicate IDs: %d%n", duplicateIds.size()));

        int missingCount = 0;
        if (minId != Integer.MAX_VALUE && maxId != Integer.MIN_VALUE) {
            for (int i = minId; i <= maxId; i++) {
                if (!uniqueIds.contains(i)) {
                    missingCount++;
                }
            }
        }
        sb.append(String.format("Missing IDs in range: %d%n", missingCount));

        int byteTokenCount = 0;
        int malformedByteTokens = 0;
        int specialTokenCount = 0;

        for (Map.Entry<String, Integer> entry : vocab.entrySet()) {
            String token = entry.getKey();
            if (isByteToken(token)) {
                byteTokenCount++;
            } else if (token.startsWith("<0x") || token.startsWith("<0X")) {
                malformedByteTokens++;
            }
            if (isSpecialToken(token)) {
                specialTokenCount++;
            }
        }

        sb.append(String.format("Byte tokens: %d%n", byteTokenCount));
        sb.append(String.format("Malformed byte tokens: %d%n", malformedByteTokens));
        sb.append(String.format("Special tokens: %d%n", specialTokenCount));
        sb.append(String.format("BOS ID: %d, EOS ID: %d, PAD ID: %d, UNK ID: %d%n",
                getBosTokenId(), getEosTokenId(), getPadTokenId(), getUnkTokenId()));

        return sb.toString();
    }

    /**
     * Returns a detailed tokenizer-integrity audit as a human-readable report. In
     * addition to {@link #validateVocabulary()} this reports Unicode hygiene: control
     * characters, invalid Unicode (unpaired surrogates), replacement characters
     * ({@code U+FFFD}) and synthetic placeholder tokens. A vocabulary that contains
     * control-character tokens (e.g. {@code U+0006} from un-cleaned source data) is a
     * data-quality defect: the model can emit them and the capacity is wasted.
     */
    public String auditVocabulary() {
        StringBuilder sb = new StringBuilder(validateVocabulary());

        int controlCharTokens = 0;
        int invalidUnicodeTokens = 0;
        int replacementCharTokens = 0;
        int placeholderTokens = 0;
        StringBuilder controlExamples = new StringBuilder();

        for (String token : vocab.keySet()) {
            boolean hasControl = false;
            boolean hasInvalidUnicode = false;
            boolean hasReplacement = false;
            for (int i = 0; i < token.length(); ) {
                int cp = token.codePointAt(i);
                i += Character.charCount(cp);
                if (Character.isISOControl(cp)) {
                    hasControl = true;
                }
                if (cp == 0xFFFD) {
                    hasReplacement = true;
                }
            }
            for (int i = 0; i < token.length(); i++) {
                char c = token.charAt(i);
                if (Character.isHighSurrogate(c)
                        && (i + 1 >= token.length() || !Character.isLowSurrogate(token.charAt(i + 1)))) {
                    hasInvalidUnicode = true;
                }
                if (Character.isLowSurrogate(c)
                        && (i == 0 || !Character.isHighSurrogate(token.charAt(i - 1)))) {
                    hasInvalidUnicode = true;
                }
            }
            if (token.startsWith("<pad_")) {
                placeholderTokens++;
            }
            if (hasControl) {
                controlCharTokens++;
                if (controlExamples.length() < 200) {
                    if (controlExamples.length() > 0) controlExamples.append(", ");
                    controlExamples.append('"').append(token).append('"');
                }
            }
            if (hasInvalidUnicode) invalidUnicodeTokens++;
            if (hasReplacement) replacementCharTokens++;
        }

        sb.append(String.format("Control-character tokens: %d%n", controlCharTokens));
        sb.append(String.format("Invalid-Unicode tokens (unpaired surrogates): %d%n", invalidUnicodeTokens));
        sb.append(String.format("Replacement-character tokens: %d%n", replacementCharTokens));
        sb.append(String.format("Synthetic placeholder tokens (<pad_N>): %d%n", placeholderTokens));
        sb.append(String.format("Control-character token examples: %s%n",
                controlExamples.length() > 0 ? controlExamples.toString() : "(none)"));

        return sb.toString();
    }

    /** The token string for {@code id}, or {@code null} if the id is not in the vocabulary. */
    public String getToken(int id) {
        return invVocab.get(id);
    }

    @Override
    public int getVocabSize() {
        return vocab.size();
    }

    /**
     * Returns the number of real (non-placeholder) vocabulary entries, i.e. the
     * total vocabulary size minus any synthetic {@code <pad_N>} padding tokens.
     * This is the vocabulary utilization metric used to detect an under-trained
     * tokenizer that filled most of its capacity with placeholders.
     */
    public int getRealVocabSize() {
        int real = 0;
        for (String token : vocab.keySet()) {
            if (!token.startsWith("<pad_")) {
                real++;
            }
        }
        return real;
    }

    /** Returns the number of synthetic {@code <pad_N>} placeholder tokens. */
    public int getPaddingTokenCount() {
        int pad = 0;
        for (String token : vocab.keySet()) {
            if (token.startsWith("<pad_")) {
                pad++;
            }
        }
        return pad;
    }

    /**
     * Removes all synthetic {@code <pad_N>} placeholder tokens and returns the effective
     * (real) vocabulary size. The placeholders are assigned only the highest IDs, so the
     * remaining tokens keep contiguous IDs and encoding/decoding is unaffected.
     *
     * <p>A vocabulary must not be artificially filled with placeholders merely to satisfy
     * a configured size. Callers that train on a small corpus must use the effective size
     * returned here for the model's embedding/output dimensions.
     */
    public int compactToRealVocabulary() {
        vocab.entrySet().removeIf(e -> e.getKey().startsWith("<pad_"));
        updateInvVocab();
        return vocab.size();
    }

    public Map<String, Integer> getVocab() {
        return vocab;
    }

    public Map<Integer, String> getInvVocab() {
        return invVocab;
    }

    public void setVocabulary(Map<String, Integer> vocab) {
        this.vocab = vocab;
        updateInvVocab();
    }
}
