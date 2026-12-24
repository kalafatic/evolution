package eu.kalafatic.evolution.forge.data.impl;

import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Streaming training-data source: reads the canonical {@code .evodata} archive's
 * {@code data.jsonl} entry one JSON record at a time (bounded memory), tokenizes each
 * document, and yields next-token-shifted {@link TrainingSample} sequences incrementally
 * via a sliding window.
 *
 * <p>This is the authoritative streaming replacement for the previous whole-corpus
 * materialization: no single Java {@code String}, no full token list, and no full sequence
 * collection is ever retained in JVM heap. Only one document's tokenized content and one
 * in-flight sequence are held at a time, so total memory is bounded independently of
 * corpus size. Document boundaries are preserved (windows never cross documents), and the
 * iterator is exhaustible — {@code hasNext()==false} only after the complete entry has been
 * consumed, which is the definition of a completed pass.</p>
 *
 * <p>Each call to {@link #iterator()} re-opens the archive, so the source can be iterated
 * multiple times (e.g. once per epoch) with bounded memory.</p>
 */
public final class StreamingTrainingData implements Iterable<TrainingSample> {

    private final java.io.File archiveFile;
    private final String entryName;
    private final SimpleBPETokenizer tokenizer;
    private final int seqLen;
    private final int eosTokenId;

    public StreamingTrainingData(java.io.File archiveFile, String entryName,
                                 SimpleBPETokenizer tokenizer, int seqLen) {
        this.archiveFile = archiveFile;
        this.entryName = entryName;
        this.tokenizer = tokenizer;
        this.seqLen = Math.max(2, seqLen);
        this.eosTokenId = tokenizer.getEosTokenId();
    }

    /** Opens a fresh iterator over the training records (natural, deterministic order). */
    @Override
    public Iterator<TrainingSample> iterator() {
        return new SequenceIterator();
    }

    /** Counts documents (records) and tokens in the streamed entry without materializing samples. */
    public long[] countRecordsAndTokens() throws Exception {
        long records = 0;
        long tokens = 0;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(archiveFile), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entryName.equals(new java.io.File(entry.getName()).getName())) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        records++;
                        try {
                            NormalizedSample s = parseLine(line, archiveFile.getName());
                            tokens += tokenizeDocument(s).tokens.length;
                        } catch (Exception ignored) {
                            // malformed line is counted as a record but contributes no tokens
                        }
                    }
                    break;
                }
                zis.closeEntry();
            }
        }
        return new long[]{records, tokens};
    }

    /** Tokenized document with the first loss-eligible predictor position (INSTRUCTION masking). */
    private static final class TokenizedDocument {
        final int[] tokens;
        final boolean instruction;
        final int firstLossPosition;
        TokenizedDocument(int[] tokens, boolean instruction, int firstLossPosition) {
            this.tokens = tokens;
            this.instruction = instruction;
            this.firstLossPosition = firstLossPosition;
        }
    }

    /**
     * Tokenizes one document with the exact same layout used by the iterator and counters.
     * For INSTRUCTION records the prompt/header is separate from the response so prompt
     * positions can be excluded from the loss: the last prompt token remains loss-eligible
     * because its next-token label is the first response token (matching DatasetBuilder).
     * TEXT/CONVERSATION records retain full next-token supervision on every position.
     */
    private TokenizedDocument tokenizeDocument(NormalizedSample doc) {
        if (doc.getType() == TrainingSampleType.INSTRUCTION) {
            String prompt = doc.getInstruction() != null ? doc.getInstruction().trim() : "";
            String response = doc.getResponse() != null ? doc.getResponse().trim() : "";
            String promptText = "### Instruction:\n" + prompt + "\n\n### Response:\n";
            int[] promptIds = tokenizer.encodeToIntArray(promptText);
            int[] responseIds = tokenizer.encodeToIntArray(response);
            int[] all = new int[promptIds.length + responseIds.length + 1];
            System.arraycopy(promptIds, 0, all, 0, promptIds.length);
            System.arraycopy(responseIds, 0, all, promptIds.length, responseIds.length);
            all[all.length - 1] = eosTokenId;
            int firstLoss = Math.max(0, promptIds.length - 1);
            return new TokenizedDocument(all, true, firstLoss);
        }
        String text = doc.toFullText();
        if (text == null || text.trim().isEmpty()) {
            return new TokenizedDocument(new int[0], false, 0);
        }
        int[] base = tokenizer.encodeToIntArray(text);
        if (base.length == 0) return new TokenizedDocument(base, false, 0);
        int[] ids = java.util.Arrays.copyOf(base, base.length + 1);
        ids[ids.length - 1] = eosTokenId;
        return new TokenizedDocument(ids, false, 0);
    }

    /**
     * Counts the actual token POSITIONS the sliding-window iterator will process, without
     * materializing samples. The iterator advances by {@code seqLen/2} per window (overlap),
     * so the raw document token count is not the training workload: each token appears in
     * ~2 windows and the true workload is ~1.6–1.75× the raw count depending on document
     * length distribution. The December-9 run estimated 14283 steps but actually executed
     * 33474 because the ETA/step estimate used the raw count instead of this value.
     */
    public long countWindowTokens() throws Exception {
        long total = 0;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(archiveFile), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entryName.equals(new java.io.File(entry.getName()).getName())) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        try {
                            NormalizedSample s = parseLine(line, archiveFile.getName());
                            TokenizedDocument td = tokenizeDocument(s);
                            if (td.tokens.length > 0) {
                                total += windowTokensForDocument(td.tokens.length);
                            }
                        } catch (Exception ignored) {
                            // malformed line contributes no tokens
                        }
                    }
                    break;
                }
                zis.closeEntry();
            }
        }
        return total;
    }

    /** Mirrors {@code ArrayDequeLike.nextWindow()} to sum the emitted window lengths. */
    private int windowTokensForDocument(int n) {
        int stride = Math.max(1, seqLen / 2);
        int count = 0;
        int pos = 0;
        while (pos < n) {
            int end = Math.min(pos + seqLen, n);
            int len = end - pos;
            if (len < 2) {
                break;
            }
            count += len;
            pos += stride;
        }
        return count;
    }

    /**
     * Counts the exact number of sliding windows the iterator will emit, without
     * materializing samples. The refinement planner previously estimated steps as
     * {@code tokens / seqLen}, which ignored the overlapping window stride and under-counted
     * the real workload by ~3x (a 3-epoch run reported EstTotalSteps=15132 but executed
     * 45822 optimizer steps).
     */
    public long countWindows() throws Exception {
        long total = 0;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(archiveFile), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entryName.equals(new java.io.File(entry.getName()).getName())) {
                    BufferedReader r = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        try {
                            NormalizedSample s = parseLine(line, archiveFile.getName());
                            TokenizedDocument td = tokenizeDocument(s);
                            if (td.tokens.length > 0) {
                                total += windowCountForDocument(td.tokens.length);
                            }
                        } catch (Exception ignored) {
                            // malformed line contributes no windows
                        }
                    }
                    break;
                }
                zis.closeEntry();
            }
        }
        return total;
    }

    /** Number of windows emitted for a document with {@code n} token positions. */
    private int windowCountForDocument(int n) {
        int stride = Math.max(1, seqLen / 2);
        int count = 0;
        int pos = 0;
        while (pos < n) {
            int end = Math.min(pos + seqLen, n);
            if (end - pos < 2) {
                break;
            }
            count++;
            pos += stride;
        }
        return count;
    }

    private final class SequenceIterator implements Iterator<TrainingSample> {
        private ZipInputStream zis;
        private BufferedReader reader;
        private final ArrayDequeLike pending = new ArrayDequeLike();
        private TrainingSample next;

        SequenceIterator() {
            try {
                zis = new ZipInputStream(new FileInputStream(archiveFile), StandardCharsets.UTF_8);
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entryName.equals(new java.io.File(entry.getName()).getName())) {
                        reader = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
                        break;
                    }
                    zis.closeEntry();
                }
            } catch (Exception e) {
                reader = null;
            }
            advance();
        }

        @Override
        public boolean hasNext() {
            return next != null;
        }

        @Override
        public TrainingSample next() {
            if (next == null) {
                throw new NoSuchElementException();
            }
            TrainingSample result = next;
            advance();
            return result;
        }

        private void advance() {
            next = null;
            while (next == null) {
                if (pending.hasRemaining()) {
                    next = pending.nextWindow();
                } else {
                    NormalizedSample doc = readNextDocument();
                    if (doc == null) {
                        close();
                        return;
                    }
                    pending.loadDocument(doc);
                }
            }
        }

        private NormalizedSample readNextDocument() {
            try {
                while (reader != null) {
                    String line = reader.readLine();
                    if (line == null) {
                        reader = null;
                        return null;
                    }
                    if (line.trim().isEmpty()) continue;
                    return parseLine(line, archiveFile.getName());
                }
                return null;
            } catch (Exception e) {
                return null;
            }
        }

        private void close() {
            try { if (zis != null) zis.close(); } catch (Exception ignored) {}
        }

        /** Tokenizes one document and generates its sliding windows (document-local). */
        private final class ArrayDequeLike {
            private int[] tokens = new int[0];
            private int pos = 0;
            private boolean instructionMasked = false;
            private int firstLossPosition = 0;

            void loadDocument(NormalizedSample doc) {
                pos = 0;
                instructionMasked = false;
                firstLossPosition = 0;
                TokenizedDocument td = tokenizeDocument(doc);
                tokens = td.tokens;
                instructionMasked = td.instruction;
                firstLossPosition = td.firstLossPosition;
            }

            boolean hasRemaining() {
                return pos < tokens.length;
            }

            TrainingSample nextWindow() {
                int end = Math.min(pos + seqLen, tokens.length);
                int len = end - pos;
                if (len < 2) {
                    pos = tokens.length; // exhausted
                    return null;
                }
                int[] inputIds = new int[len];
                int[] labels = new int[len];
                boolean[] lossMask = new boolean[len];
                float[] attMask = new float[len];
                for (int j = 0; j < len; j++) {
                    int globalPos = pos + j;
                    inputIds[j] = tokens[globalPos];
                    labels[j] = (globalPos + 1 < tokens.length) ? tokens[globalPos + 1] : eosTokenId;
                    // The final EOS-input position has no real following token; its
                    // placeholder label (EOS again) must not be supervised. For INSTRUCTION
                    // documents the prompt/header tokens before firstLossPosition are also
                    // context-only; the last prompt token stays supervised because it
                    // predicts the first response token.
                    lossMask[j] = globalPos >= firstLossPosition && globalPos < tokens.length - 1;
                    attMask[j] = 1.0f;
                }
                // Advance by half the window (overlap), but ensure progress.
                pos += Math.max(1, seqLen / 2);
                return new TrainingSample(inputIds, labels, lossMask, attMask);
            }
        }
    }

    private static String instructionText(NormalizedSample doc) {
        String prompt = doc.getInstruction() != null ? doc.getInstruction().trim() : "";
        String resp = doc.getResponse() != null ? doc.getResponse().trim() : "";
        return "### Instruction:\n" + prompt + "\n\n### Response:\n" + resp + "\n";
    }

    public static NormalizedSample parseLine(String line, String sourceName) {
        JSONObject json = new JSONObject(line.trim());
        NormalizedSample sample = new NormalizedSample();
        if (json.has("id") && !json.isNull("id")) {
            sample.setId(json.optString("id"));
        }
        String typeStr = json.optString("type", json.optString("sampleType", "TEXT"));
        sample.setType(TrainingSampleType.fromString(typeStr));
        String inst = null;
        if (json.has("instruction") && !json.isNull("instruction")) {
            inst = json.optString("instruction");
        } else if (json.has("prompt") && !json.isNull("prompt")) {
            inst = json.optString("prompt");
        }
        String resp = json.has("response") && !json.isNull("response") ? json.optString("response") : null;
        if (inst != null || resp != null) {
            sample.setInstruction(inst);
            sample.setResponse(resp);
        } else {
            sample.setText(json.optString("text", ""));
        }
        if (json.has("conversationId") && !json.isNull("conversationId")) {
            sample.setConversationId(json.optString("conversationId"));
        }
        JSONArray msgArray = json.optJSONArray("messages");
        if (msgArray == null) msgArray = json.optJSONArray("conversationMessages");
        if (msgArray != null && msgArray.length() > 0) {
            List<NormalizedMessage> msgs = new ArrayList<>();
            for (int i = 0; i < msgArray.length(); i++) {
                JSONObject m = msgArray.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", m.optString("from", "user"));
                String text = m.optString("text", m.optString("content", m.optString("value", "")));
                String mid = m.has("messageId") && !m.isNull("messageId") ? m.optString("messageId") : null;
                String pid = m.has("parentMessageId") && !m.isNull("parentMessageId") ? m.optString("parentMessageId") : null;
                NormalizedMessage nm = new NormalizedMessage(role, text, mid, pid);
                if (m.has("name") && !m.isNull("name")) nm.setName(m.optString("name"));
                if (m.has("tool_call_id") && !m.isNull("tool_call_id")) nm.setToolCallId(m.optString("tool_call_id"));
                if (m.has("tool_calls") && !m.isNull("tool_calls")) nm.setToolCallsJson(m.opt("tool_calls").toString());
                msgs.add(nm);
            }
            if (!msgs.isEmpty()) {
                sample.setConversationMessages(msgs);
                // Keep the structured form authoritative; toFullText() renders the same
                // role-delimited text the archive previously stored flattened.
                if (sample.getText() == null || sample.getText().isBlank()) {
                    sample.setText(sample.toFullText());
                }
            }
        }
        if (json.has("language")) sample.setLanguage(json.optString("language", "en"));
        if (json.has("category")) sample.setCategory(json.optString("category", ""));
        if (json.has("qualityScore")) sample.setQualityScore(json.optDouble("qualityScore", 1.0));
        JSONObject meta = json.optJSONObject("metadata");
        if (meta != null) {
            for (Object k : meta.keySet()) sample.getMetadata().put(String.valueOf(k), meta.opt(String.valueOf(k)));
        }
        sample.setSource(json.optString("source", sourceName));
        sample.recalculateCountsAndHash();
        return sample;
    }
}
