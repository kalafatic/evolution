package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Universal source adapter for structured JSON dataset files.
 *
 * <p>Streaming support: top-level JSON arrays and wrapper objects containing a
 * {@code data}/{@code samples}/{@code rows}/{@code items} array are parsed element by
 * element from a bounded buffered reader. Only one record is materialized at a time.
 * A root JSON object that is a single record falls back to whole-object parsing (one
 * document).</p>
 */
public class JSONAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        String path = item.getPath().trim().toLowerCase();
        return path.endsWith(".json") && !path.endsWith(".jsonl") && !path.endsWith(".jsonl.gz") || "JSON".equalsIgnoreCase(item.getType());
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        if (item == null || item.getPath() == null) {
            return new DatasetInspection(item, "JSONAdapter", false, 0, "json", false, "Path is null");
        }
        File file = new File(item.getPath());
        boolean exists = file.exists() && file.isFile();
        long size = exists ? file.length() : 0;
        return new DatasetInspection(item, "JSONAdapter", exists, size, "json", exists, exists ? "JSON Dataset File" : "File does not exist");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        stream(item, context, samples::add);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context, Consumer<NormalizedSample> sink) throws Exception {
        if (item == null || item.getPath() == null) return;
        File file = new File(item.getPath());
        if (!file.exists() || !file.isFile()) {
            if (context != null) context.log("[forge.dataset] [JSONAdapter] File not found: " + item.getPath());
            return;
        }
        if (context != null) context.log("[forge.dataset] Preparing source JSON: " + file.getName());

        long[] parsed = new long[]{0};
        try (PushbackReader reader = new PushbackReader(
                new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8), 16384), 2)) {
            int first = nextNonWs(reader);
            if (first == '[') {
                streamArray(reader, file, context, sink, parsed);
            } else if (first == '{') {
                boolean handled = streamRootObject(reader, file, context, sink, parsed);
                if (!handled) {
                    // Root object without a recognisable record array: treat as a single
                    // JSON record (document-scoped parse, same as legacy behaviour).
                    String content = Files.readString(file.toPath(), StandardCharsets.UTF_8).trim();
                    if (content.startsWith("{")) {
                        JSONObject root = new JSONObject(content);
                        NormalizedSample s = JSONLAdapter.parseJsonObject(root, file.getName());
                        if (s != null) {
                            AdapterSupport.applyCommon(s, file, "json", "application/json", 1.0, null);
                            eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.addTransformation(s, "json-parse");
                            parsed[0]++;
                            sink.accept(s);
                        }
                    }
                }
            }
        }
        if (context != null) {
            context.log("[forge.dataset] [JSONAdapter] Parsed valid samples: " + parsed[0] + " from " + file.getName());
        }
    }

    private boolean streamRootObject(PushbackReader in, File file, DatasetPreparationContext context,
                                     Consumer<NormalizedSample> sink, long[] parsed) throws Exception {
        while (true) {
            int c = nextNonWs(in);
            if (c == -1 || c == '}') return false;
            if (c == ',') continue;
            if (c != '"') return false;
            String key = readString(in);
            int colon = nextNonWs(in);
            if (colon != ':') return false;
            int value = nextNonWs(in);
            if (value == -1) return true;
            if (value == '[') {
                if ("data".equals(key) || "samples".equals(key) || "rows".equals(key) || "items".equals(key)) {
                    streamArray(in, file, context, sink, parsed);
                    return true;
                }
                skipCompound(in, '[', ']');
            } else if (value == '{') {
                skipCompound(in, '{', '}');
            } else {
                unread(in, value);
                skipPrimitive(in);
            }
        }
    }

    private void streamArray(PushbackReader in, File file, DatasetPreparationContext context,
                             Consumer<NormalizedSample> sink, long[] parsed) throws Exception {
        long index = 0;
        while (true) {
            if (context != null && context.isCancelled()) return;
            int c = nextNonWs(in);
            if (c == -1 || c == ']') return;
            if (c == ',') continue;
            if (c == '{' || c == '[') {
                String raw = readCompoundRaw(in, c);
                index++;
                if (c == '{') {
                    try {
                        JSONObject obj = new JSONObject(raw);
                        NormalizedSample sample = JSONLAdapter.parseJsonObject(obj, file.getName(), index);
                        if (sample != null) {
                            AdapterSupport.applyCommon(sample, file, "json", "application/json", 1.0, "record:" + index);
                            eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.addTransformation(sample, "json-parse");
                            parsed[0]++;
                            sink.accept(sample);
                        }
                    } catch (Exception ignored) {
                        // A malformed element is skipped without aborting the stream.
                    }
                }
            } else {
                unread(in, c);
                skipPrimitive(in);
                index++;
            }
        }
    }

    /** Reads a complete JSON object/array element starting with the already-consumed opener. */
    private static String readCompoundRaw(PushbackReader in, int opener) throws IOException {
        char open = (char) opener;
        char close = open == '{' ? '}' : ']';
        StringBuilder sb = new StringBuilder(256);
        sb.append(open);
        int depth = 1;
        boolean inString = false, escape = false;
        int c;
        while (depth > 0 && (c = in.read()) != -1) {
            char ch = (char) c;
            sb.append(ch);
            if (inString) {
                if (escape) escape = false;
                else if (ch == '\\') escape = true;
                else if (ch == '"') inString = false;
            } else {
                if (ch == '"') inString = true;
                else if (ch == open) depth++;
                else if (ch == close) depth--;
            }
        }
        return sb.toString();
    }

    private static void skipCompound(PushbackReader in, char open, char close) throws IOException {
        int depth = 1;
        boolean inString = false, escape = false;
        int c;
        while (depth > 0 && (c = in.read()) != -1) {
            char ch = (char) c;
            if (inString) {
                if (escape) escape = false;
                else if (ch == '\\') escape = true;
                else if (ch == '"') inString = false;
            } else {
                if (ch == '"') inString = true;
                else if (ch == open) depth++;
                else if (ch == close) depth--;
            }
        }
    }

    private static void skipPrimitive(PushbackReader in) throws IOException {
        while (true) {
            int c = in.read();
            if (c == -1) return;
            if (c == ',' || c == '}' || c == ']') {
                unread(in, c);
                return;
            }
        }
    }

    private static String readString(PushbackReader in) throws IOException {
        StringBuilder sb = new StringBuilder();
        boolean escape = false;
        while (true) {
            int c = in.read();
            if (c == -1) return sb.toString();
            char ch = (char) c;
            if (escape) {
                sb.append(ch);
                escape = false;
            } else if (ch == '\\') {
                escape = true;
            } else if (ch == '"') {
                return sb.toString();
            } else {
                sb.append(ch);
            }
        }
    }

    private static int nextNonWs(PushbackReader in) throws IOException {
        while (true) {
            int c = in.read();
            if (c == -1) return -1;
            if (!Character.isWhitespace((char) c)) return c;
        }
    }

    private static void unread(PushbackReader in, int c) throws IOException {
        if (c != -1) in.unread(c);
    }
}
