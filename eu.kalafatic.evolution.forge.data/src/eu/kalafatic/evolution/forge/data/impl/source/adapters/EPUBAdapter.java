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
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * EPUB adapter: follows META-INF/container.xml → OPF package → spine order and extracts
 * each chapter from XHTML using the hardened XML parser. Chapter boundaries are preserved
 * (one sample per spine item with sourceLocation). Layout/CSS rendering, images and DRM
 * protected content are not supported (reported in metadata warnings).
 */
public class EPUBAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        return AdapterSupport.ext(f).equals("epub") || "EPUB".equalsIgnoreCase(item.getType());
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        boolean zip = f != null && f.isFile() && AdapterSupport.isZip(f);
        return AdapterSupport.inspect(item, "EPUBAdapter", "epub", "application/epub+zip", zip,
                zip ? "EPUB document" : "Not a valid EPUB/ZIP file");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        stream(item, context, samples::add);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context, Consumer<NormalizedSample> sink) throws Exception {
        File file = new File(item.getPath());
        if (!file.isFile() || !AdapterSupport.isZip(file)) {
            context.log("[forge.dataset] [EPUBAdapter] Invalid or missing EPUB: " + item.getPath());
            return;
        }
        try (ZipFile zf = new ZipFile(file)) {
            byte[] container = read(zf, "META-INF/container.xml");
            if (container == null) {
                context.log("[forge.dataset] [EPUBAdapter] Missing META-INF/container.xml in " + file.getName());
                return;
            }
            Documentation containerDoc = new Documentation(container);
            Element rootfile = firstByLocal(containerDoc.doc, "rootfile");
            if (rootfile == null) return;
            String opfPath = attr(rootfile, "full-path");
            if (opfPath == null) return;
            byte[] opfBytes = read(zf, opfPath);
            if (opfBytes == null) return;
            Documentation opf = new Documentation(opfBytes);
            String baseDir = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";

            Map<String, String> manifest = new LinkedHashMap<>();
            NodeList items = opf.doc.getElementsByTagNameNS("*", "item");
            for (int i = 0; i < items.getLength(); i++) {
                Element it = (Element) items.item(i);
                manifest.put(attr(it, "id"), attr(it, "href"));
            }
            String title = null;
            NodeList titles = opf.doc.getElementsByTagNameNS("*", "title");
            if (titles.getLength() > 0) title = titles.item(0).getTextContent();

            int chapter = 0;
            NodeList spineRefs = opf.doc.getElementsByTagNameNS("*", "itemref");
            for (int i = 0; i < spineRefs.getLength(); i++) {
                if (context.isCancelled()) break;
                Element ref = (Element) spineRefs.item(i);
                String idref = attr(ref, "idref");
                String href = manifest.get(idref);
                if (href == null) continue;
                String entryName = resolve(baseDir, href);
                byte[] chapterBytes = read(zf, entryName);
                if (chapterBytes == null) continue;
                chapter++;
                String text;
                try {
                    Documentation xhtml = new Documentation(chapterBytes);
                    StringBuilder sb = new StringBuilder();
                    Element body = firstByLocal(xhtml.doc, "body");
                    if (body == null) body = xhtml.doc.getDocumentElement();
                    render(body, sb);
                    text = sb.toString().replaceAll("[ \\t]+", " ")
                            .replaceAll(" *\\n *", "\n").replaceAll("\\n{3,}", "\n\n").trim();
                } catch (Exception parseEx) {
                    context.log("[forge.dataset] [EPUBAdapter] Skipping unparseable chapter " + entryName
                            + ": " + parseEx.getMessage());
                    continue;
                }
                if (text.isEmpty()) continue;
                NormalizedSample sample = AdapterSupport.textSample(text, file, "epub",
                        CanonicalSampleMetadata.guessMime("epub"), 0.85, "chapter:" + chapter + ":" + entryName,
                        AdapterSupport.map("structure", Map.of("chapter", chapter, "href", entryName,
                                "bookTitle", title != null ? title : "")));
                CanonicalSampleMetadata.addTransformation(sample, "epub-spine-xhtml-extract");
                CanonicalSampleMetadata.addWarning(sample,
                        "EPUB extraction preserves chapter text/headings/basic lists; CSS layout, images and tables rendering are simplified.");
                sink.accept(sample);
            }
            context.log("[forge.dataset] [EPUBAdapter] Parsed " + file.getName() + ": chapters=" + chapter);
        }
    }

    private static final class Documentation {
        final Document doc;
        Documentation(byte[] bytes) throws Exception {
            this.doc = AdapterSupport.parseXml(bytes);
        }
    }

    private static byte[] read(ZipFile zf, String name) throws Exception {
        ZipEntry ze = zf.getEntry(name);
        long limit = LargeDocumentChunker.maxSafeInMemoryBytes();
        if (ze == null || ze.isDirectory()) return null;
        if (ze.getSize() > limit) {
            throw new AdapterSupport.ResourceLimitException("EPUBAdapter: entry '" + name + "' ("
                    + ze.getSize() + " bytes) exceeds safe in-memory limit " + limit);
        }
        try (InputStream in = zf.getInputStream(ze); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r; long total = 0;
            while ((r = in.read(buf)) > 0) {
                total += r;
                if (total > limit) {
                    throw new AdapterSupport.ResourceLimitException("EPUBAdapter: entry '" + name
                            + "' exceeds safe in-memory limit " + limit);
                }
                bos.write(buf, 0, r);
            }
            return bos.toByteArray();
        }
    }

    private static String resolve(String baseDir, String href) {
        String h = href.split("#")[0];
        if (h.startsWith("/")) h = h.substring(1);
        String combined = baseDir + h;
        try {
            java.nio.file.Path p = java.nio.file.Paths.get(combined).normalize();
            return p.toString().replace('\\', '/');
        } catch (Exception e) {
            return combined;
        }
    }

    private static String local(Node n) {
        String l = n.getLocalName();
        if (l != null) return l;
        String nm = n.getNodeName();
        int c = nm != null ? nm.indexOf(':') : -1;
        return c >= 0 ? nm.substring(c + 1) : nm;
    }

    private static Element firstByLocal(Document doc, String name) {
        NodeList list = doc.getElementsByTagNameNS("*", name);
        return list.getLength() > 0 ? (Element) list.item(0) : null;
    }

    private static String attr(Element el, String name) {
        if (!el.hasAttributes()) return null;
        org.w3c.dom.NamedNodeMap attrs = el.getAttributes();
        for (int i = 0; i < attrs.getLength(); i++) {
            Node a = attrs.item(i);
            if (name.equals(local(a))) return a.getNodeValue();
        }
        return null;
    }

    private static void render(Element el, StringBuilder out) {
        String name = local(el).toLowerCase(Locale.ROOT);
        if ("script".equals(name) || "style".equals(name) || "head".equals(name)) return;
        if (name.matches("h[1-6]")) {
            String text = el.getTextContent().replaceAll("\\s+", " ").trim();
            if (!text.isEmpty()) {
                int level = name.charAt(1) - '0';
                ensureNl(out);
                out.append("#".repeat(level)).append(' ').append(text).append('\n');
            }
            return;
        }
        if ("p".equals(name) || "blockquote".equals(name) || "pre".equals(name)) {
            String text = el.getTextContent().replaceAll("\\s+", " ").trim();
            if (!text.isEmpty()) { ensureNl(out); out.append(text).append('\n'); }
            return;
        }
        if ("li".equals(name)) {
            String text = el.getTextContent().replaceAll("\\s+", " ").trim();
            if (!text.isEmpty()) { ensureNl(out); out.append("- ").append(text).append('\n'); }
            return;
        }
        if ("table".equals(name)) {
            NodeList rows = el.getElementsByTagNameNS("*", "tr");
            for (int r = 0; r < rows.getLength(); r++) {
                Element tr = (Element) rows.item(r);
                NodeList cells = tr.getElementsByTagNameNS("*", "td");
                if (cells.getLength() == 0) cells = tr.getElementsByTagNameNS("*", "th");
                List<String> vals = new ArrayList<>();
                for (int c = 0; c < cells.getLength(); c++) {
                    vals.add(((Element) cells.item(c)).getTextContent().replaceAll("\\s+", " ").trim());
                }
                if (!vals.isEmpty()) out.append(String.join(" | ", vals)).append('\n');
            }
            out.append('\n');
            return;
        }
        if ("br".equals(name)) { out.append('\n'); return; }
        NodeList kids = el.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() == Node.TEXT_NODE) {
                String t = n.getNodeValue();
                if (t != null && !t.trim().isEmpty()) out.append(t.trim()).append(' ');
            } else if (n.getNodeType() == Node.ELEMENT_NODE) {
                render((Element) n, out);
            }
        }
        ensureNl(out);
    }

    private static void ensureNl(StringBuilder sb) {
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
    }
}
