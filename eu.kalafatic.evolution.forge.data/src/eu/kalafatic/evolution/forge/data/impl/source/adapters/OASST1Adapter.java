package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/**
 * Source-specific streaming adapter for OASST1 dataset files and structures.
 *
 * <p>Nested tree JSONL lines and plain text records are emitted immediately. Flat message
 * shards (JSONL or Parquet message_id/parent_id rows) are externally sorted/grouped by
 * message_tree_id on disk in bounded heap chunks; one tree at a time is reconstructed into
 * conversation samples. Individual oversized tree groups or lines fail explicitly with a
 * resource-limit exception instead of exhausting heap or silently truncating.</p>
 */
public class OASST1Adapter implements StreamingDatasetSourceAdapter {

    private static final Set<String> ALLOWED_ROLES = Set.of("user", "assistant", "system", "tool");

    private static int maxTreeMessages() {
        return Math.max(1, Integer.getInteger("evolution.dataset.oasst.maxTreeMessages", 100_000));
    }

    private static long maxTreeChars() {
        long configured = Long.getLong("evolution.dataset.oasst.maxTreeChars", -1L);
        if (configured > 0) return configured;
        return Math.max(8L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 16L);
    }

    private static int maxLineChars() {
        int configured = Integer.getInteger("evolution.dataset.oasst.maxLineChars", -1);
        if (configured > 0) return configured;
        long adaptive = Math.max(4L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 16L);
        return (int) Math.min(Integer.MAX_VALUE - 8, adaptive);
    }

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        String pathLower = item.getPath().trim().toLowerCase();
        if (pathLower.endsWith(".csv") || pathLower.endsWith(".evodata")) return false;
        File file = new File(item.getPath());
        if ("OASST1".equalsIgnoreCase(item.getType())) return true;
        if (pathLower.contains("oasst") || pathLower.contains("openassistant")) {
            if (file.isDirectory() || pathLower.endsWith(".jsonl") || pathLower.endsWith(".jsonl.gz")
                    || pathLower.endsWith(".json") || pathLower.endsWith(".parquet")) return true;
        }
        if (pathLower.endsWith(".parquet")) return OasstParquetReader.isOasstParquet(file);
        if (pathLower.endsWith(".jsonl") || pathLower.endsWith(".jsonl.gz") || pathLower.endsWith(".json")) {
            return isOasstContent(file);
        }
        return false;
    }

    private boolean isOasstContent(File file) {
        if (!file.exists() || !file.isFile()) return false;
        try (InputStream fis = file.getName().endsWith(".gz") ? new GZIPInputStream(new FileInputStream(file)) : new FileInputStream(file);
             BufferedReader reader = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (line != null && !line.trim().isEmpty()) {
                JSONObject obj = new JSONObject(line.trim());
                if (obj.has("tree_id") || obj.has("message_tree_id") || obj.has("prompter") || obj.has("replies")
                        || (obj.has("role") && "prompter".equalsIgnoreCase(obj.optString("role")))
                        || (obj.has("parent_id") && obj.has("message_id") && obj.has("text"))) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        if (item == null || item.getPath() == null) {
            return new DatasetInspection(item, "OASST1Adapter", false, 0, "OASST1", false, "Item or path is null");
        }
        File file = new File(item.getPath());
        if (!file.exists()) {
            return new DatasetInspection(item, "OASST1Adapter", false, 0, "OASST1", false, "File/Folder does not exist");
        }
        List<File> dataFiles = collectSourceFiles(file);
        long size = 0;
        int parquet = 0, jsonl = 0;
        for (File f : dataFiles) {
            size += f.length();
            if (f.getName().endsWith(".parquet")) parquet++;
            else jsonl++;
        }
        boolean supported = !dataFiles.isEmpty();
        String details = supported
                ? "OASST1 Dataset Source (" + dataFiles.size() + " file(s), " + parquet + " parquet, " + jsonl + " jsonl/json)"
                : "OASST1 source contains no supported data files (expected .parquet / .jsonl / .json)";
        return new DatasetInspection(item, "OASST1Adapter", true, size, "OASST1", supported, details);
    }

    private List<File> collectSourceFiles(File path) {
        List<File> files = new ArrayList<>();
        if (path == null || !path.exists()) return files;
        if (path.isDirectory()) {
            File[] children = path.listFiles((dir, name) -> name.contains("oasst")
                    || name.endsWith(".jsonl") || name.endsWith(".jsonl.gz")
                    || name.endsWith(".json") || name.endsWith(".parquet"));
            if (children != null) {
                java.util.Arrays.sort(children, Comparator.comparing(File::getName));
                for (File c : children) if (c.isFile()) files.add(c);
            }
        } else if (path.isFile()) {
            files.add(path);
        }
        return files;
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        stream(item, context, samples::add);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       Consumer<NormalizedSample> sink) throws Exception {
        if (item == null || item.getPath() == null) return;
        File file = new File(item.getPath());
        if (!file.exists()) {
            if (context != null) context.log("[forge.dataset] [OASST1Adapter] Path does not exist: " + item.getPath());
            return;
        }
        if (context != null) {
            context.log("[forge.dataset] Preparing source OASST1: " + file.getName());
            context.log("[forge.dataset] Format: OASST1");
        }
        List<File> filesToProcess = collectSourceFiles(file);
        Path workDir = Files.createTempDirectory("evo-oasst-");
        ExternalFlatMessageStore flatStore = null;
        long[] counters = new long[6]; // lines, malformed, trees, parquetRows, convs, messages
        boolean sawTree = false;
        try {
            flatStore = new ExternalFlatMessageStore(workDir);
            final boolean[] treeSeen = {false};
            final ExternalFlatMessageStore store = flatStore;
            for (File targetFile : filesToProcess) {
                if (context != null && context.isCancelled()) return;
                if (targetFile.getName().endsWith(".parquet")) {
                    final long[] rows = {0};
                    try {
                        OasstParquetReader.forEachMessage(targetFile, obj -> {
                            if (context != null && context.isCancelled()) return;
                            rows[0]++;
                            processFlatOrTree(obj, treeSeen, store, context, sink, counters, targetFile.getName());
                        });
                    } catch (Exception ex) {
                        if (ex instanceof AdapterSupport.ResourceLimitException) throw ex;
                        if (context != null) context.log("[forge.dataset] [OASST1Adapter] Parquet read failed for "
                                + targetFile.getName() + ": " + ex.getMessage());
                    }
                    counters[3] += rows[0];
                    continue;
                }
                InputStream fis = new FileInputStream(targetFile);
                if (targetFile.getName().endsWith(".gz")) fis = new GZIPInputStream(fis);
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8), 65536)) {
                    String line;
                    while ((line = readBoundedLine(reader, maxLineChars(), targetFile.getName())) != null) {
                        if (context != null && context.isCancelled()) return;
                        counters[0]++;
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) continue;
                        try {
                            JSONObject obj = new JSONObject(trimmed);
                            processFlatOrTree(obj, treeSeen, store, context, sink, counters, targetFile.getName());
                        } catch (Exception ex) {
                            counters[1]++;
                        }
                    }
                }
            }
            sawTree = treeSeen[0];
            if (!sawTree && store.hasRecords()) {
                store.streamGroups((groupMessages) -> {
                    if (context != null && context.isCancelled()) return;
                    List<NormalizedSample> convs = convertFlatMessages(groupMessages, file.getName(), context);
                    for (NormalizedSample s : convs) {
                        counters[4]++;
                        if (s.getConversationMessages() != null) counters[5] += s.getConversationMessages().size();
                        sink.accept(s);
                    }
                });
            }
            if (context != null) {
                context.log("[forge.dataset] Trees read: " + counters[2]);
                context.log("[forge.dataset] Messages read: " + (counters[3] + counters[2]));
                if (counters[3] > 0) context.log("[forge.dataset] Parquet rows read: " + counters[3]);
                context.log("[forge.dataset] Conversations generated: " + counters[4]);
                context.log("[forge.dataset] Messages accepted: " + counters[5]);
                context.log("[forge.dataset] Messages rejected: " + counters[1]);
            }
        } finally {
            deleteRecursively(workDir);
        }
    }

    private static String readBoundedLine(BufferedReader reader, int maxChars, String fileName) throws Exception {
        StringBuilder sb = new StringBuilder();
        int c;
        boolean any = false;
        while ((c = reader.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c == '\r') {
                reader.mark(1);
                int next = reader.read();
                if (next >= 0 && next != '\n') reader.reset();
                break;
            }
            sb.append((char) c);
            if (sb.length() > maxChars) {
                throw new AdapterSupport.ResourceLimitException("OASST1Adapter: line exceeds explicit limit "
                        + maxChars + " chars in " + fileName + " (no silent truncation)");
            }
        }
        return any ? sb.toString() : null;
    }

    private static void processFlatOrTree(JSONObject obj, boolean[] treeSeen,
                                          ExternalFlatMessageStore store,
                                          DatasetPreparationContext context,
                                          Consumer<NormalizedSample> sink, long[] counters,
                                          String fileName) {
        if (obj.has("replies") || obj.has("prompt")) {
            treeSeen[0] = true;
            counters[2]++;
            List<NormalizedSample> convs = convertTreeObject(obj, fileName, context);
            for (NormalizedSample s : convs) {
                counters[4]++;
                if (s.getConversationMessages() != null) counters[5] += s.getConversationMessages().size();
                sink.accept(s);
            }
        } else if (obj.has("role") || obj.has("message_id")) {
            // Preserve legacy behavior: flat messages are only converted when no nested trees exist.
            if (!treeSeen[0]) store.add(obj);
        } else if (obj.has("text")) {
            NormalizedSample sample = JSONLAdapter.parseJsonObject(obj, fileName);
            if (sample != null) {
                counters[4]++;
                sink.accept(sample);
            } else {
                counters[1]++;
            }
        }
    }

    public static List<NormalizedSample> convertFlatMessages(List<JSONObject> rawMessages, String sourceName, DatasetPreparationContext context) {
        List<NormalizedSample> samples = new ArrayList<>();
        if (rawMessages == null || rawMessages.isEmpty()) return samples;
        Map<String, JSONObject> idToMsg = new HashMap<>();
        Map<String, List<JSONObject>> parentToChildren = new HashMap<>();
        Set<String> rootIds = new HashSet<>();
        for (JSONObject obj : rawMessages) {
            if (obj.optBoolean("deleted", false)) continue;
            String text = obj.optString("text", obj.optString("content", ""));
            if (text == null || text.trim().isEmpty()) continue;
            if (context != null && context.getLanguage() != null && obj.has("lang")) {
                String lang = obj.optString("lang", "");
                if (!lang.isEmpty() && !lang.equalsIgnoreCase(context.getLanguage())) continue;
            }
            String msgId = obj.optString("message_id", obj.optString("id", null));
            if (msgId == null || msgId.trim().isEmpty()) continue;
            idToMsg.put(msgId, obj);
            String parentId = obj.optString("parent_id", null);
            if (parentId == null || parentId.trim().isEmpty() || "null".equalsIgnoreCase(parentId)) {
                rootIds.add(msgId);
            } else {
                parentToChildren.computeIfAbsent(parentId, k -> new ArrayList<>()).add(obj);
            }
        }
        for (String msgId : idToMsg.keySet()) {
            JSONObject obj = idToMsg.get(msgId);
            String parentId = obj.optString("parent_id", null);
            if (parentId != null && !parentId.trim().isEmpty() && !"null".equalsIgnoreCase(parentId)) {
                if (!idToMsg.containsKey(parentId)) rootIds.add(msgId);
            }
        }
        for (String rootId : rootIds) {
            JSONObject root = idToMsg.get(rootId);
            if (root != null) {
                String treeId = root.optString("message_tree_id", root.optString("tree_id", rootId));
                traverseFlatTree(root, idToMsg, parentToChildren, new ArrayList<>(), samples, treeId, sourceName);
            }
        }
        for (NormalizedSample s : samples) {
            AdapterSupport.applyCommon(s, null, "oasst1", "application/x-oasst1", 1.0, null);
            CanonicalSampleMetadata.addTransformation(s, "oasst1-flat-tree-reconstruction");
        }
        return samples;
    }

    private static void traverseFlatTree(JSONObject current, Map<String, JSONObject> idToMsg,
                                         Map<String, List<JSONObject>> parentToChildren,
                                         List<NormalizedMessage> currentPath,
                                         List<NormalizedSample> samples, String treeId, String sourceName) {
        String rawRole = current.optString("role", current.optString("from", null));
        String text = current.optString("text", current.optString("content", ""));
        String msgId = current.optString("message_id", current.optString("id", null));
        String parentId = current.optString("parent_id", null);
        String normalizedRole = NormalizedMessage.normalizeRole(rawRole);
        if (normalizedRole == null || !ALLOWED_ROLES.contains(normalizedRole) || text == null || text.trim().isEmpty()) return;
        NormalizedMessage normMsg = new NormalizedMessage(normalizedRole, text.trim(), msgId, parentId);
        currentPath.add(normMsg);
        String sourceLang = current.optString("lang", "");
        if (!sourceLang.isBlank() && currentPath.size() == 1) {
            // handled on sample creation below
        }
        List<JSONObject> children = parentToChildren.get(msgId);
        if (children == null || children.isEmpty()) {
            if (isValidConversationPath(currentPath)) {
                String convoId = (msgId != null && !msgId.equals(treeId)) ? (treeId + ":" + msgId) : treeId;
                NormalizedSample sample = NormalizedSample.createConversationSample(convoId, new ArrayList<>(currentPath), sourceName);
                String lang = rootLanguage(current);
                if (lang != null && !lang.isBlank()) sample.setLanguage(lang);
                samples.add(sample);
            }
        } else {
            for (JSONObject child : children) {
                traverseFlatTree(child, idToMsg, parentToChildren, currentPath, samples, treeId, sourceName);
            }
        }
        currentPath.remove(currentPath.size() - 1);
    }

    private static String rootLanguage(JSONObject current) {
        String lang = current != null ? current.optString("lang", "") : "";
        return lang == null ? "" : lang;
    }

    public static List<NormalizedSample> convertTreeObject(JSONObject treeObj, String sourceName, DatasetPreparationContext context) {
        List<NormalizedSample> samples = new ArrayList<>();
        if (treeObj == null) return samples;
        JSONObject root = treeObj;
        if (treeObj.has("prompt") && treeObj.optJSONObject("prompt") != null) root = treeObj.optJSONObject("prompt");
        String treeId = treeObj.optString("message_tree_id", treeObj.optString("message_id", treeObj.optString("tree_id", "oasst-tree")));
        traverseNestedTree(root, new ArrayList<>(), samples, treeId, sourceName, context);
        for (NormalizedSample s : samples) {
            AdapterSupport.applyCommon(s, null, "oasst1", "application/x-oasst1", 1.0, null);
            CanonicalSampleMetadata.addTransformation(s, "oasst1-nested-tree-extraction");
        }
        return samples;
    }

    private static void traverseNestedTree(JSONObject current, List<NormalizedMessage> currentPath,
                                           List<NormalizedSample> samples, String treeId,
                                           String sourceName, DatasetPreparationContext context) {
        if (current == null) return;
        if (current.optBoolean("deleted", false)) return;
        String text = current.optString("text", current.optString("content", ""));
        if (text == null || text.trim().isEmpty()) return;
        if (context != null && context.getLanguage() != null && current.has("lang")) {
            String lang = current.optString("lang", "");
            if (!lang.isEmpty() && !lang.equalsIgnoreCase(context.getLanguage())) return;
        }
        String rawRole = current.optString("role", current.optString("from", null));
        String msgId = current.optString("message_id", current.optString("id", null));
        String parentId = current.optString("parent_id", null);
        String normalizedRole = NormalizedMessage.normalizeRole(rawRole);
        if (normalizedRole == null || !ALLOWED_ROLES.contains(normalizedRole)) return;
        NormalizedMessage normMsg = new NormalizedMessage(normalizedRole, text.trim(), msgId, parentId);
        currentPath.add(normMsg);
        JSONArray replies = current.optJSONArray("replies");
        if (replies == null || replies.length() == 0) {
            if (isValidConversationPath(currentPath)) {
                String convoId = (msgId != null && !msgId.equals(treeId)) ? (treeId + ":" + msgId) : treeId;
                NormalizedSample sample = NormalizedSample.createConversationSample(convoId, new ArrayList<>(currentPath), sourceName);
                String lang = current.optString("lang", "");
                if (lang != null && !lang.isBlank()) sample.setLanguage(lang);
                samples.add(sample);
            }
        } else {
            for (int i = 0; i < replies.length(); i++) {
                JSONObject child = replies.optJSONObject(i);
                if (child != null) traverseNestedTree(child, currentPath, samples, treeId, sourceName, context);
            }
        }
        currentPath.remove(currentPath.size() - 1);
    }

    private static boolean isValidConversationPath(List<NormalizedMessage> path) {
        if (path == null || path.isEmpty()) return false;
        boolean hasUser = false, hasAssistant = false;
        for (NormalizedMessage msg : path) {
            if (msg == null || msg.getRole() == null || !ALLOWED_ROLES.contains(msg.getRole())) return false;
            if ("user".equals(msg.getRole())) hasUser = true;
            else if ("assistant".equals(msg.getRole())) hasAssistant = true;
        }
        // A conversation ending on a user message has no assistant response to learn;
        // training with EOS appended after that prompt teaches the model to terminate
        // instead of answering. Only instructor paths whose final turn is an assistant
        // response are valid supervised conversation samples.
        String lastRole = path.get(path.size() - 1).getRole();
        return hasUser && hasAssistant && "assistant".equals(lastRole);
    }

    private static boolean deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return true;
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
            return !Files.exists(root);
        } catch (Exception e) { return false; }
    }

    /**
     * Disk-backed external sorter for flat OASST1 messages keyed by message_tree_id.
     * Uses bounded in-memory chunks and a k-way merge over temporary sorted files so heap
     * does not grow with corpus size. One tree group is reconstructed at a time, guarded by
     * explicit tree message/character limits.
     */
    private static final class ExternalFlatMessageStore {
        private static final int CHUNK_RECORDS = Math.max(128,
                Integer.getInteger("evolution.dataset.oasst.sortChunkRecords", 4096));
        private static final long CHUNK_CHARS = Math.max(256L * 1024L,
                Long.getLong("evolution.dataset.oasst.sortChunkChars", 4L * 1024L * 1024L));
        private final Path dir;
        private final List<Path> chunkFiles = new ArrayList<>();
        private final List<FlatRec> buffer = new ArrayList<>();
        private long bufferedChars = 0;
        private long seq = 0;
        private long total = 0;
        private int chunkNo = 0;

        ExternalFlatMessageStore(Path dir) { this.dir = dir; }

        boolean hasRecords() { return total > 0 || !buffer.isEmpty(); }

        void add(JSONObject msg) {
            String key = msg.optString("message_tree_id", "");
            if (key == null || key.isBlank()) key = msg.optString("tree_id", "");
            if (key == null || key.isBlank()) key = msg.optString("conversation_id", "");
            if (key == null || key.isBlank()) key = "__no_tree__";
            String json = msg.toString();
            buffer.add(new FlatRec(key, seq++, json));
            bufferedChars += json.length() + 16;
            total++;
            if (buffer.size() >= CHUNK_RECORDS || bufferedChars >= CHUNK_CHARS) {
                try { flushChunk(); } catch (Exception e) { throw new RuntimeException("OASST1 external sort write failed: " + e.getMessage(), e); }
            }
        }

        private void flushChunk() throws Exception {
            if (buffer.isEmpty()) return;
            buffer.sort(Comparator.comparing((FlatRec r) -> r.key).thenComparingLong(r -> r.seq));
            Path chunk = dir.resolve("chunk-" + (chunkNo++) + ".sort");
            try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(chunk.toFile()), StandardCharsets.UTF_8))) {
                for (FlatRec r : buffer) {
                    w.write(Base64.getEncoder().encodeToString(r.key.getBytes(StandardCharsets.UTF_8)));
                    w.write('\t');
                    w.write(Long.toString(r.seq));
                    w.write('\t');
                    w.write(r.json);
                    w.write('\n');
                }
            }
            chunkFiles.add(chunk);
            buffer.clear();
            bufferedChars = 0;
        }

        void streamGroups(Consumer<List<JSONObject>> groupConsumer) throws Exception {
            flushChunk();
            if (chunkFiles.isEmpty()) return;
            PriorityQueue<Cursor> pq = new PriorityQueue<>(Comparator
                    .comparing((Cursor c) -> c.key)
                    .thenComparingLong(c -> c.seq));
            List<Cursor> cursors = new ArrayList<>();
            try {
                for (Path p : chunkFiles) {
                    Cursor c = new Cursor(p);
                    cursors.add(c);
                    if (c.key != null) pq.add(c);
                }
                List<JSONObject> group = new ArrayList<>();
                String groupKey = null;
                long groupChars = 0;
                while (!pq.isEmpty()) {
                    Cursor c = pq.poll();
                    if (groupKey == null) groupKey = c.key;
                    if (!groupKey.equals(c.key)) {
                        groupConsumer.accept(group);
                        group.clear();
                        groupChars = 0;
                        groupKey = c.key;
                    }
                    group.add(new JSONObject(c.json));
                    groupChars += c.json.length();
                    if (group.size() > maxTreeMessages() || groupChars > maxTreeChars()) {
                        throw new AdapterSupport.ResourceLimitException(
                                "OASST1Adapter: message tree '" + groupKey + "' exceeds explicit resource limit ("
                                        + group.size() + " messages, " + groupChars + " chars; limits="
                                        + maxTreeMessages() + " messages, " + maxTreeChars() + " chars)");
                    }
                    c.advance();
                    if (c.key != null) pq.add(c);
                }
                if (!group.isEmpty()) groupConsumer.accept(group);
            } finally {
                for (Cursor c : cursors) { try { c.close(); } catch (Exception ignored) {} }
            }
        }

        private static final class FlatRec {
            final String key; final long seq; final String json;
            FlatRec(String key, long seq, String json) { this.key = key; this.seq = seq; this.json = json; }
        }

        private static final class Cursor {
            final BufferedReader reader;
            String key; long seq; String json;
            Cursor(Path p) throws Exception {
                reader = new BufferedReader(new InputStreamReader(new FileInputStream(p.toFile()), StandardCharsets.UTF_8), 65536);
                advance();
            }
            void advance() throws Exception {
                String line = reader.readLine();
                if (line == null) { key = null; seq = 0; json = null; return; }
                int t1 = line.indexOf('\t');
                int t2 = t1 >= 0 ? line.indexOf('\t', t1 + 1) : -1;
                if (t1 < 0 || t2 < 0) { key = null; seq = 0; json = null; return; }
                key = new String(Base64.getDecoder().decode(line.substring(0, t1)), StandardCharsets.UTF_8);
                seq = Long.parseLong(line.substring(t1 + 1, t2));
                json = line.substring(t2 + 1);
            }
            void close() throws Exception { reader.close(); }
        }
    }
}
