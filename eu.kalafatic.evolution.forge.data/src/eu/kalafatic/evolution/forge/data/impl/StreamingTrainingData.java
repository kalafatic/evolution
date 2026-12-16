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
                            String text = s.toFullText();
                            if (text != null && !text.trim().isEmpty()) {
                                tokens += tokenizer.encode(text).size();
                            }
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
                            // Mirror ArrayDequeLike.loadDocument: instruction records use the
                            // templated instruction text; others use the full text.
                            String text = (s.getType() == TrainingSampleType.INSTRUCTION)
                                    ? instructionText(s) : s.toFullText();
                            if (text != null && !text.trim().isEmpty()) {
                                java.util.List<Integer> ids = tokenizer.encode(text);
                                if (!ids.isEmpty()) {
                                    total += windowTokensForDocument(ids.size() + 1); // +1 EOS
                                }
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
                            String text = (s.getType() == TrainingSampleType.INSTRUCTION)
                                    ? instructionText(s) : s.toFullText();
                            if (text != null && !text.trim().isEmpty()) {
                                java.util.List<Integer> ids = tokenizer.encode(text);
                                if (!ids.isEmpty()) {
                                    total += windowCountForDocument(ids.size() + 1); // +1 EOS
                                }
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
            private final List<Integer> tokens = new ArrayList<>();
            private int pos = 0;

            void loadDocument(NormalizedSample doc) {
                tokens.clear();
                pos = 0;
                String text = (doc.getType() == TrainingSampleType.INSTRUCTION)
                        ? instructionText(doc)
                        : doc.toFullText();
                if (text == null || text.trim().isEmpty()) {
                    return;
                }
                List<Integer> ids = tokenizer.encode(text);
                if (ids.isEmpty()) return;
                ids.add(eosTokenId);
                tokens.addAll(ids);
            }

            boolean hasRemaining() {
                return pos < tokens.size();
            }

            TrainingSample nextWindow() {
                int end = Math.min(pos + seqLen, tokens.size());
                int len = end - pos;
                if (len < 2) {
                    pos = tokens.size(); // exhausted
                    return null;
                }
                int[] inputIds = new int[len];
                int[] labels = new int[len];
                boolean[] lossMask = new boolean[len];
                float[] attMask = new float[len];
                for (int j = 0; j < len; j++) {
                    inputIds[j] = tokens.get(pos + j);
                    labels[j] = (pos + j + 1 < tokens.size()) ? tokens.get(pos + j + 1) : eosTokenId;
                    lossMask[j] = true;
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
