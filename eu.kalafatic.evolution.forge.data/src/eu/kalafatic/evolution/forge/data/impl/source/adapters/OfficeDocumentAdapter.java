package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Adapter for ZIP-based office documents: DOCX, PPTX, XLSX (OOXML) and ODT/ODS/ODP (ODF).
 *
 * <p>Extraction preserves document structure: DOCX headings/paragraphs/tables; PPTX slide
 * boundaries and paragraphs; XLSX sheet names, header rows and cells (as pipe tables);
 * ODF headings, paragraphs, tables and pages/slides. XML parsing is hardened (no DOCTYPE,
 * no external entities) and embedded macros/objects are never executed or extracted. This
 * is a structural text extractor, not a layout/format renderer.</p>
 */
public class OfficeDocumentAdapter implements StreamingDatasetSourceAdapter {

    private static final Pattern SLIDE = Pattern.compile("ppt/slides/slide(\\d+)\\.xml");
    private static final int MAX_XML_ENTRY_BYTES = 128 * 1024 * 1024;
    private static long xmlEntryLimit() { return Math.min(MAX_XML_ENTRY_BYTES, LargeDocumentChunker.maxSafeInMemoryBytes()); }

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        String ext = AdapterSupport.ext(f);
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        return ext.equals("docx") || ext.equals("pptx") || ext.equals("xlsx")
                || ext.equals("odt") || ext.equals("ods") || ext.equals("odp")
                || "DOCX".equals(type) || "PPTX".equals(type) || "XLSX".equals(type);
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        String ext = f != null ? AdapterSupport.ext(f) : "";
        boolean zip = f != null && f.isFile() && AdapterSupport.isZip(f);
        return AdapterSupport.inspect(item, "OfficeDocumentAdapter", ext,
                CanonicalSampleMetadata.guessMime(ext), zip,
                zip ? "Office document (" + ext + ")" : "Not a valid ZIP-based office document");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        File file = new File(item.getPath());
        if (!file.isFile()) return samples;
        String ext = AdapterSupport.ext(file);
        if (!AdapterSupport.isZip(file)) {
            context.log("[forge.dataset] [OfficeDocumentAdapter] Rejected non-ZIP office file: " + file.getName());
            return samples;
        }
        try (ZipFile zf = new ZipFile(file)) {
            switch (ext) {
                case "docx": extractDocx(zf, file, samples, context); break;
                case "pptx": extractPptx(zf, file, samples, context); break;
                case "xlsx": extractXlsx(zf, file, samples, context); break;
                case "odt": case "ods": case "odp": extractOdf(zf, file, ext, samples, context); break;
                default:
                    context.log("[forge.dataset] [OfficeDocumentAdapter] Unsupported extension: " + ext);
            }
        } catch (AdapterSupport.ResourceLimitException ex) {
            throw ex;
        } catch (Exception ex) {
            context.log("[forge.dataset] [OfficeDocumentAdapter] Extraction failed for " + file.getName()
                    + ": " + ex.getMessage());
        }
        return samples;
    }

    // ------------------------------------------------------------------
    // DOCX
    // ------------------------------------------------------------------
    private void extractDocx(ZipFile zf, File file, List<NormalizedSample> samples, DatasetPreparationContext context) throws Exception {
        byte[] xml = readEntry(zf, "word/document.xml");
        if (xml == null) return;
        Document doc = AdapterSupport.parseXml(xml);
        Element body = firstElement(doc.getDocumentElement(), "body");
        if (body == null) body = doc.getDocumentElement();
        StringBuilder out = new StringBuilder();
        int[] counts = new int[3]; // paragraphs, headings, tableRows
        walkDocx(body, out, counts);
        String text = out.toString().trim();
        if (text.isEmpty()) return;
        NormalizedSample sample = AdapterSupport.textSample(text, file, "docx",
                CanonicalSampleMetadata.guessMime("docx"), 0.95, null,
                AdapterSupport.map("structure", Map.of("paragraphs", counts[0], "headings", counts[1],
                        "tableRows", counts[2])));
        CanonicalSampleMetadata.addTransformation(sample, "ooxml-docx-extract");
        samples.add(sample);
        context.log("[forge.dataset] [OfficeDocumentAdapter] DOCX " + file.getName() + ": paragraphs="
                + counts[0] + " headings=" + counts[1] + " tableRows=" + counts[2]);
    }

    private void walkDocx(Element el, StringBuilder out, int[] counts) {
        NodeList kids = el.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            Element e = (Element) n;
            String name = local(e);
            if ("p".equals(name)) {
                String text = collectText(e, "t");
                if (!text.isBlank()) {
                    String style = descendantAttr(e, "pStyle", "val");
                    if (style != null && (style.toLowerCase(Locale.ROOT).contains("heading")
                            || style.toLowerCase(Locale.ROOT).contains("title"))) {
                        int level = 1;
                        Matcher m = Pattern.compile("(\\d+)").matcher(style);
                        if (m.find()) level = Math.max(1, Math.min(6, Integer.parseInt(m.group(1))));
                        out.append("#".repeat(level)).append(' ').append(text.trim()).append('\n');
                        counts[1]++;
                    } else {
                        out.append(text.trim()).append('\n');
                        counts[0]++;
                    }
                }
            } else if ("tbl".equals(name)) {
                NodeList rows = e.getElementsByTagNameNS("*", "tr");
                for (int r = 0; r < rows.getLength(); r++) {
                    Element tr = (Element) rows.item(r);
                    NodeList cells = tr.getElementsByTagNameNS("*", "tc");
                    List<String> vals = new ArrayList<>();
                    for (int c = 0; c < cells.getLength(); c++) {
                        String cell = collectText((Element) cells.item(c), "t").replaceAll("\\s+", " ").trim();
                        vals.add(cell);
                    }
                    if (!vals.isEmpty()) {
                        out.append(String.join(" | ", vals)).append('\n');
                        counts[2]++;
                    }
                }
                out.append('\n');
            } else if ("sdt".equals(name) || "tc".equals(name) || "sectPr".equals(name)) {
                walkDocx(e, out, counts);
            }
        }
    }

    // ------------------------------------------------------------------
    // PPTX
    // ------------------------------------------------------------------
    private void extractPptx(ZipFile zf, File file, List<NormalizedSample> samples, DatasetPreparationContext context) throws Exception {
        List<ZipEntry> slides = new ArrayList<>();
        Map<Integer, String> slideNames = new LinkedHashMap<>();
        for (ZipEntry ze : java.util.Collections.list(zf.entries())) {
            Matcher m = SLIDE.matcher(ze.getName());
            if (m.matches()) {
                slideNames.put(Integer.parseInt(m.group(1)), ze.getName());
            }
        }
        List<Integer> order = new ArrayList<>(slideNames.keySet());
        order.sort(Comparator.naturalOrder());
        StringBuilder out = new StringBuilder();
        int slideCount = 0, paragraphs = 0;
        for (int idx : order) {
            byte[] xml = readEntry(zf, slideNames.get(idx));
            if (xml == null) continue;
            Document doc = AdapterSupport.parseXml(xml);
            List<String> lines = new ArrayList<>();
            NodeList ps = doc.getElementsByTagNameNS("*", "p");
            for (int i = 0; i < ps.getLength(); i++) {
                String text = collectText((Element) ps.item(i), "t").replaceAll("\\s+", " ").trim();
                if (!text.isEmpty()) lines.add(text);
            }
            if (lines.isEmpty()) continue;
            slideCount++;
            out.append("[Slide ").append(slideCount).append("]\n");
            for (String l : lines) {
                out.append(l).append('\n');
                paragraphs++;
            }
            out.append('\n');
        }
        String text = out.toString().trim();
        if (text.isEmpty()) return;
        NormalizedSample sample = AdapterSupport.textSample(text, file, "pptx",
                CanonicalSampleMetadata.guessMime("pptx"), 0.95, null,
                AdapterSupport.map("structure", Map.of("slides", slideCount, "paragraphs", paragraphs)));
        CanonicalSampleMetadata.addTransformation(sample, "ooxml-pptx-extract");
        samples.add(sample);
        context.log("[forge.dataset] [OfficeDocumentAdapter] PPTX " + file.getName() + ": slides=" + slideCount);
    }

    // ------------------------------------------------------------------
    // XLSX
    // ------------------------------------------------------------------
    private void extractXlsx(ZipFile zf, File file, List<NormalizedSample> samples, DatasetPreparationContext context) throws Exception {
        List<String> shared = new ArrayList<>();
        byte[] sharedXml = readEntry(zf, "xl/sharedStrings.xml");
        if (sharedXml != null) {
            Document sd = AdapterSupport.parseXml(sharedXml);
            NodeList sis = sd.getElementsByTagNameNS("*", "si");
            for (int i = 0; i < sis.getLength(); i++) {
                shared.add(collectText((Element) sis.item(i), "t"));
            }
        }
        Map<String, String> rels = new LinkedHashMap<>();
        byte[] relXml = readEntry(zf, "xl/_rels/workbook.xml.rels");
        if (relXml != null) {
            Document rd = AdapterSupport.parseXml(relXml);
            NodeList rs = rd.getElementsByTagNameNS("*", "Relationship");
            for (int i = 0; i < rs.getLength(); i++) {
                Element r = (Element) rs.item(i);
                rels.put(attr(r, "Id"), attr(r, "Target"));
            }
        }
        List<String[]> sheets = new ArrayList<>(); // [name, entryName]
        byte[] wbXml = readEntry(zf, "xl/workbook.xml");
        if (wbXml != null) {
            Document wd = AdapterSupport.parseXml(wbXml);
            NodeList shs = wd.getElementsByTagNameNS("*", "sheet");
            int fallback = 0;
            for (int i = 0; i < shs.getLength(); i++) {
                Element s = (Element) shs.item(i);
                String name = attr(s, "name");
                String rid = attrLocal(s, "id");
                String target = rid != null ? rels.get(rid) : null;
                if (target == null) {
                    fallback++;
                    target = "worksheets/sheet" + fallback + ".xml";
                }
                if (!target.startsWith("xl/")) {
                    target = target.startsWith("/") ? target.substring(1) : "xl/" + target.replace("../", "");
                }
                sheets.add(new String[]{name == null ? ("Sheet" + (i + 1)) : name, target});
            }
        }
        String used = shared.isEmpty() ? "not used" : shared.size() + " shared strings";
        StringBuilder out = new StringBuilder();
        int sheetCount = 0, totalRows = 0, totalCols = 0;
        for (String[] sheet : sheets) {
            byte[] xml = readEntry(zf, sheet[1]);
            if (xml == null) continue;
            Document doc = AdapterSupport.parseXml(xml);
            NodeList rows = doc.getElementsByTagNameNS("*", "row");
            List<List<String>> grid = new ArrayList<>();
            int maxCols = 0;
            for (int r = 0; r < rows.getLength(); r++) {
                Element row = (Element) rows.item(r);
                NodeList cells = row.getElementsByTagNameNS("*", "c");
                List<String> vals = new ArrayList<>();
                for (int c = 0; c < cells.getLength(); c++) {
                    Element cell = (Element) cells.item(c);
                    String ref = attr(cell, "r");
                    int col = columnIndex(ref);
                    while (vals.size() <= col) vals.add("");
                    String type = attr(cell, "t");
                    String val;
                    if ("s".equals(type)) {
                        String v = collectText(cell, "v").trim();
                        int idx = -1;
                        try { idx = Integer.parseInt(v); } catch (Exception ignored) {}
                        val = idx >= 0 && idx < shared.size() ? shared.get(idx) : v;
                    } else if ("inlineStr".equals(type)) {
                        val = collectText(cell, "t");
                    } else {
                        val = collectText(cell, "v");
                    }
                    vals.set(col, val == null ? "" : val.trim());
                }
                if (!vals.isEmpty()) {
                    grid.add(vals);
                    maxCols = Math.max(maxCols, vals.size());
                }
            }
            if (grid.isEmpty()) continue;
            sheetCount++;
            out.append("[Sheet: ").append(sheet[0]).append("]\n");
            for (List<String> rowVals : grid) {
                StringBuilder line = new StringBuilder();
                for (int c = 0; c < maxCols; c++) {
                    if (c > 0) line.append(" | ");
                    line.append(c < rowVals.size() ? rowVals.get(c) : "");
                }
                out.append(line.toString().trim()).append('\n');
                totalRows++;
            }
            out.append('\n');
            totalCols = Math.max(totalCols, maxCols);
        }
        String text = out.toString().trim();
        if (text.isEmpty()) return;
        NormalizedSample sample = AdapterSupport.textSample(text, file, "xlsx",
                CanonicalSampleMetadata.guessMime("xlsx"), 0.95, null,
                AdapterSupport.map("structure", Map.of("sheets", sheetCount, "rows", totalRows,
                        "maxColumns", totalCols)));
        CanonicalSampleMetadata.addTransformation(sample, "ooxml-xlsx-extract");
        samples.add(sample);
        context.log("[forge.dataset] [OfficeDocumentAdapter] XLSX " + file.getName() + ": sheets="
                + sheetCount + " rows=" + totalRows + " (" + used + ")");
    }

    private static int columnIndex(String ref) {
        if (ref == null || ref.isEmpty()) return 0;
        int col = 0;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') col = col * 26 + (ch - 'A' + 1);
            else if (ch >= 'a' && ch <= 'z') col = col * 26 + (ch - 'a' + 1);
            else break;
        }
        return Math.max(0, col - 1);
    }

    // ------------------------------------------------------------------
    // ODF (odt/ods/odp)
    // ------------------------------------------------------------------
    private void extractOdf(ZipFile zf, File file, String ext, List<NormalizedSample> samples, DatasetPreparationContext context) throws Exception {
        byte[] xml = readEntry(zf, "content.xml");
        if (xml == null) return;
        Document doc = AdapterSupport.parseXml(xml);
        StringBuilder out = new StringBuilder();
        int[] counts = new int[4]; // headings, paragraphs, tables, pages
        Element root = doc.getDocumentElement();
        if (root != null) renderOdf(root, out, counts);
        String text = out.toString().replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n").trim();
        if (text.isEmpty()) return;
        NormalizedSample sample = AdapterSupport.textSample(text, file, ext,
                CanonicalSampleMetadata.guessMime(ext), 0.9, null,
                AdapterSupport.map("structure", Map.of("headings", counts[0], "paragraphs", counts[1],
                        "tables", counts[2], "pages", counts[3])));
        CanonicalSampleMetadata.addTransformation(sample, "odf-content-extract");
        samples.add(sample);
        context.log("[forge.dataset] [OfficeDocumentAdapter] ODF " + file.getName() + ": paragraphs="
                + counts[1] + " tables=" + counts[2] + " pages=" + counts[3]);
    }

    private void renderOdf(Element el, StringBuilder out, int[] counts) {
        String name = local(el);
        if ("h".equals(name)) {
            String text = collectText(el, null).replaceAll("\\s+", " ").trim();
            if (!text.isEmpty()) {
                int level = 1;
                String lvl = attr(el, "outline-level");
                if (lvl != null) try { level = Math.max(1, Math.min(6, Integer.parseInt(lvl))); } catch (Exception ignored) {}
                out.append("#".repeat(level)).append(' ').append(text).append('\n');
                counts[0]++;
            }
            return;
        }
        if ("p".equals(name)) {
            String text = collectText(el, null).replaceAll("\\s+", " ").trim();
            if (!text.isEmpty()) {
                out.append(text).append('\n');
                counts[1]++;
            }
            return;
        }
        if ("table".equals(name)) {
            counts[2]++;
            NodeList rows = el.getElementsByTagNameNS("*", "table-row");
            for (int r = 0; r < rows.getLength(); r++) {
                Element row = (Element) rows.item(r);
                NodeList cells = row.getElementsByTagNameNS("*", "table-cell");
                List<String> vals = new ArrayList<>();
                for (int c = 0; c < cells.getLength(); c++) {
                    vals.add(collectText((Element) cells.item(c), null).replaceAll("\\s+", " ").trim());
                }
                if (!vals.isEmpty()) out.append(String.join(" | ", vals)).append('\n');
            }
            out.append('\n');
            return;
        }
        if ("page".equals(name)) {
            counts[3]++;
            out.append("[Slide ").append(counts[3]).append("]\n");
            NodeList kids = el.getChildNodes();
            for (int i = 0; i < kids.getLength(); i++) {
                if (kids.item(i).getNodeType() == Node.ELEMENT_NODE) renderOdf((Element) kids.item(i), out, counts);
            }
            out.append('\n');
            return;
        }
        NodeList kids = el.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            if (kids.item(i).getNodeType() == Node.ELEMENT_NODE) renderOdf((Element) kids.item(i), out, counts);
        }
    }

    // ------------------------------------------------------------------
    // DOM helpers
    // ------------------------------------------------------------------
    private static byte[] readEntry(ZipFile zf, String name) throws Exception {
        ZipEntry ze = zf.getEntry(name);
        if (ze == null || ze.isDirectory()) return null;
        long limit = xmlEntryLimit();
        if (ze.getSize() > limit) {
            throw new AdapterSupport.ResourceLimitException("OfficeDocumentAdapter: entry '" + name
                    + "' (" + ze.getSize() + " bytes) exceeds safe in-memory limit " + limit);
        }
        try (InputStream in = zf.getInputStream(ze);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int read; long total = 0;
            while ((read = in.read(buf)) > 0) {
                total += read;
                if (total > limit) {
                    throw new AdapterSupport.ResourceLimitException("OfficeDocumentAdapter: entry '" + name
                            + "' exceeds safe in-memory limit " + limit);
                }
                bos.write(buf, 0, read);
            }
            return bos.toByteArray();
        }
    }

    private static String local(Node n) {
        String l = n.getLocalName();
        if (l != null) return l;
        String nme = n.getNodeName();
        int c = nme != null ? nme.indexOf(':') : -1;
        return c >= 0 ? nme.substring(c + 1) : nme;
    }

    private static Element firstElement(Element root, String localName) {
        if (root == null) return null;
        NodeList list = root.getElementsByTagNameNS("*", localName);
        if (list.getLength() > 0) return (Element) list.item(0);
        NodeList kids = root.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            if (kids.item(i).getNodeType() == Node.ELEMENT_NODE) {
                Element found = firstElement((Element) kids.item(i), localName);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String collectText(Element el, String localNameFilter) {
        StringBuilder sb = new StringBuilder();
        collectTextRec(el, localNameFilter, sb);
        return sb.toString();
    }

    private static void collectTextRec(Node node, String filter, StringBuilder sb) {
        NodeList kids = node.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() == Node.TEXT_NODE || n.getNodeType() == Node.CDATA_SECTION_NODE) {
                if (filter == null || (node.getNodeType() == Node.ELEMENT_NODE && local(node).equals(filter))) {
                    sb.append(n.getNodeValue());
                }
            } else if (n.getNodeType() == Node.ELEMENT_NODE) {
                Element e = (Element) n;
                if (filter == null || local(e).equals(filter)) {
                    if (filter != null) sb.append(collectText(e, null));
                    else collectTextRec(e, null, sb);
                } else {
                    collectTextRec(e, filter, sb);
                }
            }
        }
    }

    private static String attr(Element el, String name) {
        if (!el.hasAttributes()) return null;
        NamedNodeMap attrs = el.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Node a = attrs.item(i);
            if (name.equals(local(a))) return a.getNodeValue();
        }
        return null;
    }

    private static String attrLocal(Element el, String localName) {
        return attr(el, localName);
    }

    private static String descendantAttr(Element el, String elementLocal, String attrLocal) {
        NodeList list = el.getElementsByTagNameNS("*", elementLocal);
        if (list.getLength() > 0) return attr((Element) list.item(0), attrLocal);
        return null;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       java.util.function.Consumer<NormalizedSample> sink) throws Exception {
        for (NormalizedSample s : convert(item, context)) {
            if (s != null) LargeDocumentChunker.splitAndEmit(s, sink);
        }
    }
}
