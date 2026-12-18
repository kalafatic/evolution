package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import javax.swing.text.MutableAttributeSet;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.parser.ParserDelegator;
import java.io.File;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Secure HTML document adapter. Extracts readable text while preserving document structure
 * (headings as Markdown hashes, lists as bullets, table cells separated by '|', paragraph
 * and block boundaries). Scripts, styles and embedded content are not included and external
 * resources are never loaded.
 */
public class HTMLAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        if (f.exists() && f.isDirectory()) return false;
        String lower = f.getName().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".xhtml")) return true;
        if ("HTML".equals(type)) return true;
        // Content sniff for extensionless HTML files
        if (f.isFile() && f.length() > 0 && f.length() < 5_000_000L && AdapterSupport.ext(f).isEmpty()) {
            try {
                String head = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)
                        .trim().toLowerCase(Locale.ROOT);
                return head.startsWith("<!doctype html") || head.startsWith("<html");
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        return AdapterSupport.inspect(item, "HTMLAdapter", "html", "text/html", true, "HTML document");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        File file = new File(item.getPath());
        if (!file.isFile()) {
            context.log("[forge.dataset] [HTMLAdapter] File not found: " + item.getPath());
            return samples;
        }
        if (file.length() > LargeDocumentChunker.maxSafeInMemoryBytes()) {
            throw new AdapterSupport.ResourceLimitException("HTMLAdapter: convert() cannot materialize a document of "
                    + file.length() + " bytes safely in heap; use the streaming adapter path");
        }
        HtmlBuffer out = new HtmlBuffer();
        final int[] counts = new int[5]; // headings, paragraphs, lists, tableRows, scriptsSkipped
        final int[] skip = new int[1];
        parseFile(file, out, counts, skip);
        String text = decodeEntities(out.toString())
                .replaceAll("[ \\t]+", " ")
                .replaceAll(" *\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
        if (text.isEmpty()) {
            context.log("[forge.dataset] [HTMLAdapter] No readable text extracted from " + file.getName());
            return samples;
        }
        NormalizedSample sample = AdapterSupport.textSample(text, file, "html", "text/html", 0.95, null,
                AdapterSupport.map("structure", Map.of(
                        "headings", counts[0], "paragraphs", counts[1],
                        "listItems", counts[2], "tableRows", counts[3])));
        CanonicalSampleMetadata.addTransformation(sample, "html-to-structured-text");
        if (counts[4] > 0) {
            CanonicalSampleMetadata.addWarning(sample,
                    counts[4] + " script element(s) stripped during HTML extraction");
        }
        samples.add(sample);
        context.log("[forge.dataset] [HTMLAdapter] Parsed " + file.getName() + ": " + text.length()
                + " chars, headings=" + counts[0] + " tableRows=" + counts[3]);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       Consumer<NormalizedSample> sink) throws Exception {
        File file = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        if (file == null || !file.isFile()) return;
        if (file.length() <= LargeDocumentChunker.chunkChars()) {
            for (NormalizedSample s : convert(item, context)) sink.accept(s);
            return;
        }
        final int[] counts = new int[5];
        final int[] skip = new int[1];
        final int[] chunkIndex = new int[]{0};
        final int chunkLimit = LargeDocumentChunker.chunkChars();
        HtmlBuffer out = new HtmlBuffer();
        out.chunkLimit = chunkLimit;
        out.onChunk = raw -> {
            String text = decodeEntities(raw)
                    .replaceAll("[ \\t]+", " ")
                    .replaceAll(" *\\n *", "\n")
                    .replaceAll("\\n{3,}", "\n\n")
                    .trim();
            if (text.isEmpty()) return;
            int headings = 0, listItems = 0, tableRows = 0;
            for (String line : text.split("\\n")) {
                String t = line.trim();
                if (t.startsWith("#")) headings++;
                else if (t.startsWith("- ")) listItems++;
                else if (t.startsWith("|") && t.endsWith("|")) tableRows++;
            }
            NormalizedSample sample = AdapterSupport.textSample(text, file, "html", "text/html", 0.95, null,
                    AdapterSupport.map("structure", Map.of("headings", headings, "listItems", listItems,
                            "tableRows", tableRows), "chunkStructureCounts", true));
            CanonicalSampleMetadata.addTransformation(sample, "html-to-structured-text");
            CanonicalSampleMetadata.addTransformation(sample, "large-document-chunking");
            sample.getMetadata().put("largeDocumentChunking", true);
            sample.getMetadata().put("sourceDocumentId", file.getName());
            sample.getMetadata().put("chunkIndex", chunkIndex[0]++);
            if (counts[4] > 0) {
                CanonicalSampleMetadata.addWarning(sample,
                        counts[4] + " script element(s) stripped during HTML extraction (document total)");
            }
            sink.accept(sample);
        };
        parseFile(file, out, counts, skip);
        out.flush(true);
        if (context != null) {
            context.log("[forge.dataset] [HTMLAdapter] Streamed large HTML " + file.getName()
                    + ": chunks=" + chunkIndex[0] + " headings=" + counts[0] + " tableRows=" + counts[3]);
        }
    }

    private void parseFile(File file, HtmlBuffer out, int[] counts, int[] skip) throws Exception {
        try (Reader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            ParserDelegator parser = new ParserDelegator();
            HTMLEditorKit.ParserCallback callback = new HTMLEditorKit.ParserCallback() {
                @Override
                public void handleStartTag(HTML.Tag t, MutableAttributeSet a, int pos) {
                    String name = t.toString().toLowerCase(Locale.ROOT);
                    if (name.equals("script") || name.equals("style") || name.equals("noscript")) {
                        skip[0]++;
                        if (name.equals("script")) counts[4]++;
                        return;
                    }
                    if (skip[0] > 0) return;
                    if (name.matches("h[1-6]")) {
                        int level = name.charAt(1) - '0';
                        ensureNewline(out);
                        out.append("#".repeat(level)).append(' ');
                        counts[0]++;
                    } else if (name.equals("li")) {
                        ensureNewline(out);
                        out.append("- ");
                        counts[2]++;
                    } else if (name.equals("p") || name.equals("div") || name.equals("section")
                            || name.equals("article") || name.equals("header") || name.equals("footer")
                            || name.equals("blockquote") || name.equals("pre")) {
                        ensureNewline(out);
                        counts[1]++;
                    } else if (name.equals("tr")) {
                        ensureNewline(out);
                        counts[3]++;
                    } else if (name.equals("td") || name.equals("th")) {
                        if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append(" | ");
                    } else if (name.equals("br")) {
                        out.append('\n');
                    }
                }

                @Override
                public void handleEndTag(HTML.Tag t, int pos) {
                    String name = t.toString().toLowerCase(Locale.ROOT);
                    if (name.equals("script") || name.equals("style") || name.equals("noscript")) {
                        if (skip[0] > 0) skip[0]--;
                        return;
                    }
                    if (skip[0] > 0) return;
                    if (name.matches("h[1-6]") || name.equals("p") || name.equals("li")
                            || name.equals("tr") || name.equals("div") || name.equals("pre")) {
                        ensureNewline(out);
                    }
                }

                @Override
                public void handleText(char[] data, int pos) {
                    if (skip[0] > 0) return;
                    String s = new String(data).replace('&', '&');
                    s = s.replaceAll("\\s+", " ");
                    if (!s.isBlank()) out.append(s);
                }

                @Override
                public void handleSimpleTag(HTML.Tag t, MutableAttributeSet a, int pos) {
                    if ("br".equalsIgnoreCase(t.toString())) out.append('\n');
                }
            };
            parser.parse(reader, callback, true);
        }
    }

    private static final class HtmlBuffer {
        final StringBuilder sb = new StringBuilder();
        int chunkLimit = 0;
        Consumer<String> onChunk;

        HtmlBuffer append(CharSequence s) {
            sb.append(s);
            maybeFlush();
            return this;
        }

        HtmlBuffer append(char c) {
            sb.append(c);
            maybeFlush();
            return this;
        }

        int length() { return sb.length(); }
        char charAt(int i) { return sb.charAt(i); }
        public String toString() { return sb.toString(); }

        void maybeFlush() {
            if (onChunk != null && chunkLimit > 0 && sb.length() >= chunkLimit) flush(false);
        }

        void flush(boolean end) {
            if (sb.length() == 0) return;
            if (onChunk == null) return;
            int split = sb.length();
            if (!end) {
                int min = Math.max(0, sb.length() - Math.max(4096, sb.length() / 10));
                for (int i = sb.length() - 1; i >= min; i--) {
                    if (sb.charAt(i) == '\n') { split = i + 1; break; }
                }
            }
            String raw = sb.substring(0, split);
            sb.delete(0, split);
            if (!raw.isEmpty()) onChunk.accept(raw);
        }
    }

    private static void ensureNewline(HtmlBuffer sb) {
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
    }

    private static String decodeEntities(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        String out = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&#39;", "'").replace("&mdash;", "\u2014").replace("&ndash;", "\u2013")
                .replace("&hellip;", "\u2026").replace("&copy;", "\u00A9").replace("&reg;", "\u00AE")
                .replace("&trade;", "\u2122").replace("&euro;", "\u20AC").replace("&pound;", "\u00A3")
                .replace("&eacute;", "\u00E9").replace("&egrave;", "\u00E8").replace("&agrave;", "\u00E0")
                .replace("&ccedil;", "\u00E7").replace("&uuml;", "\u00FC").replace("&ouml;", "\u00F6")
                .replace("&auml;", "\u00E4").replace("&szlig;", "\u00DF").replace("&ntilde;", "\u00F1")
                .replace("&laquo;", "\u00AB").replace("&raquo;", "\u00BB");
        if (out.indexOf("&#") < 0) return out;
        StringBuilder sb = new StringBuilder(out.length());
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (c == '&' && i + 2 < out.length() && out.charAt(i + 1) == '#') {
                int semi = out.indexOf(';', i + 2);
                if (semi > i + 2 && semi - i <= 10) {
                    String code = out.substring(i + 2, semi);
                    try {
                        int cp = (code.startsWith("x") || code.startsWith("X"))
                                ? Integer.parseInt(code.substring(1), 16)
                                : Integer.parseInt(code, 10);
                        if (Character.isValidCodePoint(cp)) {
                            sb.appendCodePoint(cp);
                            i = semi;
                            continue;
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
