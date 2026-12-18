package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Shared helpers for format adapters: signatures, canonical metadata, secure XML parsing. */
final class AdapterSupport {

    private AdapterSupport() {}

    /** Explicit failure when a document cannot be safely materialized in the current heap. */
    static final class ResourceLimitException extends RuntimeException {
        ResourceLimitException(String message) { super(message); }
    }

    /** Explicit failure for documents that cannot be extracted with the available capability. */
    static final class UnsupportedDocumentException extends RuntimeException {
        UnsupportedDocumentException(String message) { super(message); }
    }

    static String ext(File f) {
        if (f == null) return "";
        String n = f.getName().toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        return dot >= 0 ? n.substring(dot + 1) : "";
    }

    static String lower(File f) {
        return f == null ? "" : f.getName().toLowerCase(Locale.ROOT);
    }

    static boolean hasMagic(File f, int... bytes) {
        try (InputStream in = Files.newInputStream(f.toPath())) {
            for (int b : bytes) {
                int r = in.read();
                if (r < 0 || r != (b & 0xFF)) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isZip(File f) {
        return hasMagic(f, 'P', 'K', 3, 4) || hasMagic(f, 'P', 'K', 5, 6);
    }

    static boolean isGzip(File f) {
        return hasMagic(f, 0x1F, 0x8B);
    }

    static NormalizedSample textSample(String text, File source, String format, String mime,
                                       double confidence, String location, Map<String, Object> extraMetadata) {
        NormalizedSample sample = NormalizedSample.createTextSample(text, source != null ? source.getName() : format);
        CanonicalSampleMetadata.applyProvenance(sample, format, mime,
                source != null ? source.getAbsolutePath() : null, location);
        sample.getMetadata().put(CanonicalSampleMetadata.EXTRACTION_CONFIDENCE, confidence);
        if (extraMetadata != null) {
            for (Map.Entry<String, Object> e : extraMetadata.entrySet()) {
                if (e.getValue() != null) sample.getMetadata().put(e.getKey(), e.getValue());
            }
        }
        return sample;
    }

    static void applyCommon(NormalizedSample sample, File source, String format, String mime,
                            double confidence, String location) {
        if (sample == null) return;
        CanonicalSampleMetadata.applyProvenance(sample, format, mime,
                source != null ? source.getAbsolutePath() : null, location);
        sample.getMetadata().put(CanonicalSampleMetadata.EXTRACTION_CONFIDENCE, confidence);
    }

    static DatasetInspection inspect(DatasetItem item, String adapterName, String format, String mime, boolean supported, String details) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        boolean exists = f != null && f.exists() && f.isFile();
        return new DatasetInspection(item, adapterName, exists, exists ? f.length() : 0,
                mime != null ? mime : CanonicalSampleMetadata.guessMime(format),
                exists && supported, details);
    }

    /**
     * Creates a hardened XML DocumentBuilder: DOCTYPE declarations and external entities are
     * disabled (XXE / billion-laughs protection), no external resource loading, no XInclude.
     */
    static DocumentBuilder secureXmlBuilder() throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        dbf.setXIncludeAware(false);
        dbf.setExpandEntityReferences(false);
        dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        return dbf.newDocumentBuilder();
    }

    static Document parseXml(byte[] xml) throws Exception {
        DocumentBuilder builder = secureXmlBuilder();
        builder.setErrorHandler(null);
        return builder.parse(new InputSource(new ByteArrayInputStream(xml)));
    }

    static Document parseXml(InputStream in) throws Exception {
        DocumentBuilder builder = secureXmlBuilder();
        builder.setErrorHandler(null);
        return builder.parse(new InputSource(in));
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    static List<String> warnings() {
        return new ArrayList<>();
    }

    /** Text-file sniff used when extension is unknown: no NUL bytes and valid UTF-8 printable. */
    static boolean looksLikeText(File f) {
        try (InputStream in = Files.newInputStream(f.toPath())) {
            byte[] buf = in.readNBytes(1024);
            if (buf.length == 0) return false;
            for (byte b : buf) if (b == 0) return false;
            String s = new String(buf, StandardCharsets.UTF_8);
            int bad = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '\uFFFD' || (c < 32 && c != '\n' && c != '\r' && c != '\t')) bad++;
            }
            return bad * 100 < s.length() * 10; // <10% control/replacement
        } catch (Exception e) {
            return false;
        }
    }
}
