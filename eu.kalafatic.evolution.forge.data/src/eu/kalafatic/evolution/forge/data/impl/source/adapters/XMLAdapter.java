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

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Secure XML adapter (XXE / DOCTYPE disabled). Preserves the element hierarchy as
 * indented {@code path: value} / attribute lines rather than flattening the document.
 */
public class XMLAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        String ext = AdapterSupport.ext(f);
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        return ext.equals("xml") || ext.equals("xsd") || ext.equals("xsl") || "XML".equals(type);
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        return AdapterSupport.inspect(item, "XMLAdapter", "xml", "application/xml", true, "XML document");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        File file = new File(item.getPath());
        if (!file.isFile()) {
            context.log("[forge.dataset] [XMLAdapter] File not found: " + item.getPath());
            return samples;
        }
        LargeDocumentChunker.requireWithinSafeInMemory(file, "XMLAdapter");
        Document doc;
        try {
            doc = AdapterSupport.parseXml(java.nio.file.Files.newInputStream(file.toPath()));
        } catch (Exception ex) {
            context.log("[forge.dataset] [XMLAdapter] Rejected unsafe or malformed XML " + file.getName()
                    + ": " + ex.getMessage());
            return samples;
        }
        StringBuilder out = new StringBuilder();
        int[] counts = new int[2]; // elements, leafValues
        Element root = doc.getDocumentElement();
        if (root == null) return samples;
        walk(root, local(root), 0, out, counts);
        String text = out.toString().trim();
        if (text.isEmpty()) {
            context.log("[forge.dataset] [XMLAdapter] No text content extracted from " + file.getName());
            return samples;
        }
        NormalizedSample sample = AdapterSupport.textSample(text, file, "xml", "application/xml", 0.95, null,
                AdapterSupport.map("structure", Map.of("root", local(root), "elements", counts[0],
                        "leafValues", counts[1])));
        CanonicalSampleMetadata.addTransformation(sample, "xml-secure-parse");
        samples.add(sample);
        context.log("[forge.dataset] [XMLAdapter] Parsed " + file.getName() + ": elements=" + counts[0]);
        return samples;
    }

    private static String local(Node n) {
        String l = n.getLocalName();
        return l != null ? l : (n.getNodeName() != null ? n.getNodeName() : "");
    }

    private static void walk(Element el, String fullPath, int depth, StringBuilder out, int[] counts) {
        if (depth > 64) return; // excessive nesting guard
        counts[0]++;
        StringBuilder ownText = new StringBuilder();
        Element childEl = null;
        int childCount = 0;
        NodeList kids = el.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() == Node.TEXT_NODE || n.getNodeType() == Node.CDATA_SECTION_NODE) {
                String t = n.getNodeValue() != null ? n.getNodeValue().trim() : "";
                if (!t.isEmpty()) {
                    if (ownText.length() > 0) ownText.append(' ');
                    ownText.append(t);
                }
            } else if (n.getNodeType() == Node.ELEMENT_NODE) {
                childCount++;
                if (childEl == null) childEl = (Element) n;
            }
        }
        NamedNodeMap attrs = el.getAttributes();
        boolean hasAttrs = attrs != null && attrs.getLength() > 0;
        if (ownText.length() > 0 || childCount == 0 || hasAttrs) {
            if (ownText.length() > 0) {
                out.append(fullPath).append(": ").append(ownText).append('\n');
                counts[1]++;
            }
            if (hasAttrs) {
                for (int i = 0; i < attrs.getLength(); i++) {
                    Node a = attrs.item(i);
                    out.append(fullPath).append("@").append(local(a)).append(": ")
                            .append(a.getNodeValue() != null ? a.getNodeValue().trim() : "").append('\n');
                }
            }
        }
        if (childCount > 0) {
            List<Element> children = new ArrayList<>();
            for (int i = 0; i < kids.getLength(); i++) {
                if (kids.item(i).getNodeType() == Node.ELEMENT_NODE) children.add((Element) kids.item(i));
            }
            // repeated sibling elements are rendered with an index to preserve record boundaries
            boolean repeated = childCount > 1 && allSameName(children);
            int idx = 0;
            for (Element c : children) {
                idx++;
                String childPath = fullPath + "." + local(c) + (repeated ? "[" + idx + "]" : "");
                walk(c, childPath, depth + 1, out, counts);
            }
        }
    }

    private static boolean allSameName(List<Element> els) {
        String first = local(els.get(0));
        for (Element e : els) if (!local(e).equals(first)) return false;
        return true;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       java.util.function.Consumer<NormalizedSample> sink) throws Exception {
        for (NormalizedSample s : convert(item, context)) {
            if (s != null) LargeDocumentChunker.splitAndEmit(s, sink);
        }
    }
}
