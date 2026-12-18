package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * RTF adapter: extracts text, paragraphs and basic formatting structure from Rich Text
 * Format files without executing embedded objects. Font/color/style tables and pictures are
 * skipped. Layout fidelity (columns, tables, exact fonts) is limited and reported in
 * metadata as an explicit limitation.
 */
public class RTFAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        String ext = AdapterSupport.ext(f);
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        if (ext.equals("rtf") || "RTF".equals(type)) return true;
        if (f.isFile() && ext.isEmpty()) {
            try {
                byte[] b = Files.readAllBytes(f.toPath());
                return b.length > 4 && new String(b, 0, 5, StandardCharsets.ISO_8859_1).equals("{\\rtf");
            } catch (Exception ignored) { return false; }
        }
        return false;
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        boolean magic = f != null && f.isFile() && f.length() >= 5;
        return AdapterSupport.inspect(item, "RTFAdapter", "rtf", "application/rtf", magic,
                magic ? "RTF document" : "Missing/invalid RTF");
    }

    private static final Set<String> SKIP_GROUPS = new HashSet<>(Arrays.asList(
            "fonttbl", "colortbl", "stylesheet", "info", "pict", "object", "header", "footer",
            "headerl", "headerr", "footerl", "footerr", "listtable", "listoverridetable",
            "revtbl", "rsidtbl", "generator", "xmlnstbl", "themedata", "colorschememapping"));

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        File file = new File(item.getPath());
        if (!file.isFile()) return samples;
        LargeDocumentChunker.requireWithinSafeInMemory(file, "RTFAdapter");
        String rtf = Files.readString(file.toPath(), StandardCharsets.ISO_8859_1);
        if (!rtf.trim().startsWith("{\\rtf")) {
            context.log("[forge.dataset] [RTFAdapter] Missing RTF header: " + file.getName());
            return samples;
        }
        String text = extract(rtf);
        text = text.replaceAll("[ \\t]+", " ").replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n").trim();
        if (text.isEmpty()) return samples;
        NormalizedSample sample = AdapterSupport.textSample(text, file, "rtf", "application/rtf", 0.75, null,
                AdapterSupport.map("structure", java.util.Map.of("paragraphs", text.split("\\n").length)));
        CanonicalSampleMetadata.addTransformation(sample, "rtf-text-extract");
        CanonicalSampleMetadata.addWarning(sample,
                "RTF extraction preserves text/paragraph breaks only; complex tables, columns and exact layout are not reconstructed.");
        samples.add(sample);
        context.log("[forge.dataset] [RTFAdapter] Parsed " + file.getName() + ": " + text.length() + " chars");
        return samples;
    }

    private static String extract(String rtf) {
        StringBuilder out = new StringBuilder();
        int len = rtf.length();
        int i = 0;
        int groupDepth = 0;
        int skipDepth = -1; // depth at which ignorable group started
        boolean skipBinary = false;
        while (i < len) {
            char c = rtf.charAt(i);
            if (c == '{') {
                groupDepth++;
                i++;
                // detect ignorable group destination: {\*\word ... or {\fonttbl ...}
                if (i < len && rtf.charAt(i) == '\\') {
                    int j = i + 1;
                    boolean star = false;
                    if (j < len && rtf.charAt(j) == '*') { star = true; j++; }
                    int k = j;
                    while (k < len && Character.isLetter(rtf.charAt(k))) k++;
                    String word = rtf.substring(j, k).toLowerCase(Locale.ROOT);
                    if (skipDepth < 0 && (star || SKIP_GROUPS.contains(word))) {
                        skipDepth = groupDepth;
                    }
                }
                continue;
            }
            if (c == '}') {
                if (skipDepth == groupDepth) skipDepth = -1;
                if (groupDepth > 0) groupDepth--;
                i++;
                continue;
            }
            if (skipDepth >= 0) { i++; continue; }
            if (c == '\\') {
                i++;
                if (i >= len) break;
                char n = rtf.charAt(i);
                if (n == '\\' || n == '{' || n == '}') { out.append(n); i++; continue; }
                if (n == '\'') {
                    if (i + 2 < len) {
                        try {
                            int b = Integer.parseInt(rtf.substring(i + 1, i + 3), 16);
                            out.append((char) (b & 0xFF));
                        } catch (Exception ignored) {}
                        i += 3;
                        continue;
                    }
                    i++;
                    continue;
                }
                if (n == '*') { i++; continue; }
                if (Character.isLetter(n)) {
                    int j = i;
                    while (j < len && Character.isLetter(rtf.charAt(j))) j++;
                    String word = rtf.substring(i, j).toLowerCase(Locale.ROOT);
                    int k = j;
                    String numeric = "";
                    if (k < len && (rtf.charAt(k) == '-' || Character.isDigit(rtf.charAt(k)))) {
                        int ns = k;
                        if (rtf.charAt(k) == '-') k++;
                        while (k < len && Character.isDigit(rtf.charAt(k))) k++;
                        numeric = rtf.substring(ns, k);
                    }
                    if (k < len && rtf.charAt(k) == ' ') k++;
                    i = k;
                    if ("par".equals(word) || "line".equals(word)) out.append('\n');
                    else if ("tab".equals(word)) out.append('\t');
                    else if ("u".equals(word) && !numeric.isEmpty()) {
                        try {
                            int cp = Integer.parseInt(numeric);
                            if (cp < 0) cp += 65536;
                            out.appendCodePoint(cp);
                            // skip replacement character if present
                            if (i < len && rtf.charAt(i) == '?') i++;
                        } catch (Exception ignored) {}
                    }
                    continue;
                }
                // symbol escape: ~ nonbreaking space, _ hyphen, - soft hyphen
                if (n == '~') out.append(' ');
                else if (n == '_' || n == '-') { /* soft hyphen */ }
                i++;
                continue;
            }
            if (c == '\r' || c == '\n') { i++; continue; }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       java.util.function.Consumer<NormalizedSample> sink) throws Exception {
        for (NormalizedSample s : convert(item, context)) {
            if (s != null) LargeDocumentChunker.splitAndEmit(s, sink);
        }
    }
}
