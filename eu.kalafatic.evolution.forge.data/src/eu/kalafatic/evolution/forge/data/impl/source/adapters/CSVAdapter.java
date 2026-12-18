package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Universal delimited-text adapter for CSV and TSV files.
 *
 * <p>Implements RFC 4180-style quoted fields (commas/tabs and newlines inside quotes, doubled
 * quotes), preserves column names and row semantics: prompt/response column pairs become
 * INSTRUCTION samples, a text column becomes TEXT samples, and arbitrary tabular data is
 * rendered as explicit {@code column: value} records instead of being flattened into
 * unordered text. Column names are recorded in canonical metadata.</p>
 */
public class CSVAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        String ext = AdapterSupport.ext(f);
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        return ext.equals("csv") || ext.equals("tsv") || "CSV".equals(type) || "TSV".equals(type);
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        String ext = f != null ? AdapterSupport.ext(f) : "csv";
        boolean tsv = ext.equals("tsv");
        return AdapterSupport.inspect(item, "CSVAdapter", tsv ? "tsv" : "csv",
                tsv ? "text/tab-separated-values" : "text/csv", true, "Delimited text dataset");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        stream(item, context, samples::add);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       java.util.function.Consumer<NormalizedSample> sink) throws Exception {
        int sampleCount = 0;
        File file = new File(item.getPath());
        if (!file.isFile()) {
            context.log("[forge.dataset] [CSVAdapter] File not found: " + item.getPath());
            return;
        }
        String ext = AdapterSupport.ext(file);
        byte delimiter = (byte) ((ext.equals("tsv") || "TSV".equalsIgnoreCase(item.getType())) ? '\t' : ',');
        String format = delimiter == '\t' ? "tsv" : "csv";
        context.log("[forge.dataset] Preparing source " + format.toUpperCase(Locale.ROOT) + ": " + file.getName());

        try (Reader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            CsvRecordReader cr = new CsvRecordReader(reader, (char) delimiter);
            List<String> headers = cr.nextRecord();
            if (headers == null || headers.isEmpty()) return;
            for (int i = 0; i < headers.size(); i++) headers.set(i, headers.get(i).trim());

            Map<String, Integer> colIndexMap = new HashMap<>();
            for (int i = 0; i < headers.size(); i++) {
                colIndexMap.put(headers.get(i).toLowerCase(Locale.ROOT), i);
            }
            int promptCol = findIndex(colIndexMap, "instruction", "prompt", "input", "question");
            int responseCol = findIndex(colIndexMap, "response", "output", "answer", "completion");
            int textCol = findIndex(colIndexMap, "text", "content", "body", "article", "document");
            int splitCol = findIndex(colIndexMap, "sourcesplit", "split", "partition", "source_split");

            List<String> row;
            int rowIndex = 0;
            while ((row = cr.nextRecord()) != null) {
                if (context.isCancelled()) break;
                rowIndex++;
                boolean allEmpty = true;
                for (String v : row) {
                    if (v != null && !v.trim().isEmpty()) { allEmpty = false; break; }
                }
                if (allEmpty) continue;

                NormalizedSample sample = null;
                if (promptCol >= 0 && responseCol >= 0 && promptCol < row.size() && responseCol < row.size()) {
                    String p = row.get(promptCol).trim();
                    String r = row.get(responseCol).trim();
                    if (!p.isEmpty() && !r.isEmpty()) {
                        sample = NormalizedSample.createInstructionSample(p, r, file.getName());
                    }
                }
                if (sample == null && textCol >= 0 && textCol < row.size()) {
                    String txt = row.get(textCol).trim();
                    if (!txt.isEmpty()) {
                        sample = NormalizedSample.createTextSample(txt, file.getName());
                    }
                }
                if (sample == null) {
                    // Preserve column names and row semantics rather than flattening values.
                    StringBuilder structured = new StringBuilder();
                    for (int i = 0; i < headers.size(); i++) {
                        String name = headers.get(i).isEmpty() ? ("col" + (i + 1)) : headers.get(i);
                        String val = i < row.size() ? row.get(i).trim() : "";
                        if (!val.isEmpty()) {
                            if (structured.length() > 0) structured.append('\n');
                            structured.append(name).append(": ").append(val);
                        }
                    }
                    if (structured.length() > 0) {
                        sample = NormalizedSample.createTextSample(structured.toString(), file.getName());
                    }
                }
                if (sample != null) {
                    AdapterSupport.applyCommon(sample, file, format, null, 1.0, "row " + (rowIndex + 1));
                    sample.getMetadata().put("columns", new ArrayList<>(headers));
                    sample.getMetadata().put("rowIndex", rowIndex);
                    if (splitCol >= 0 && splitCol < row.size()) {
                        CanonicalSampleMetadata.applySourceSplit(sample, row.get(splitCol));
                    }
                    CanonicalSampleMetadata.addTransformation(sample, "delimited-parse");
                    sampleCount++;
                    sink.accept(sample);
                }
            }
        }
        context.log("[forge.dataset] " + format.toUpperCase(Locale.ROOT) + " Parsed samples: " + sampleCount);
    }

    private int findIndex(Map<String, Integer> map, String... keys) {
        for (String k : keys) {
            if (map.containsKey(k)) return map.get(k);
        }
        return -1;
    }

    /** Streaming RFC 4180 record reader supporting quoted fields and embedded newlines. */
    static final class CsvRecordReader {
        private final Reader in;
        private final char delimiter;
        private int pushback = -2;

        CsvRecordReader(Reader in, char delimiter) {
            this.in = in;
            this.delimiter = delimiter;
        }

        private int read() throws IOException {
            if (pushback != -2) {
                int c = pushback;
                pushback = -2;
                return c;
            }
            return in.read();
        }

        private void unread(int c) {
            pushback = c;
        }

        List<String> nextRecord() throws IOException {
            int c = read();
            while (c == '\n' || c == '\r') {
                c = read();
            }
            if (c == -1) return null;
            List<String> fields = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            boolean inQuotes = false;
            boolean fieldStarted = false;
            while (true) {
                if (c == -1) {
                    if (inQuotes) {
                        // unterminated quote: return what we have (warning handled by caller via metadata?)
                    }
                    fields.add(cur.toString());
                    return fields;
                }
                char ch = (char) c;
                if (inQuotes) {
                    if (ch == '"') {
                        int n = read();
                        if (n == '"') {
                            cur.append('"');
                        } else {
                            inQuotes = false;
                            unread(n);
                        }
                    } else {
                        cur.append(ch);
                    }
                } else if (ch == '"' && cur.length() == 0 && !fieldStarted) {
                    inQuotes = true;
                    fieldStarted = true;
                } else if (ch == delimiter) {
                    fields.add(cur.toString());
                    cur.setLength(0);
                    fieldStarted = false;
                } else if (ch == '\n' || ch == '\r') {
                    if (ch == '\r') {
                        int n = read();
                        if (n != '\n') unread(n);
                    }
                    fields.add(cur.toString());
                    return fields;
                } else {
                    cur.append(ch);
                    fieldStarted = true;
                }
                c = read();
            }
        }
    }
}
