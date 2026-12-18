package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 real-world format validation across the 22 supported extension families plus
 * explicit PDF feature coverage (multi-page, multi-column, embedded fonts, Unicode, tables,
 * compressed object streams, scanned pages, encrypted PDFs) and explicit legacy Office
 * unsupported diagnostics. Every format row records extraction status, preservation and
 * diagnostics in the test output.
 */
public class FormatValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private final SourceAdapterRegistry registry = SourceAdapterRegistry.createDefaultRegistry();

    private static final class FormatOutcome {
        String format;
        String status;
        String adapter;
        int samples;
        long chars;
        boolean unicodePreserved;
        boolean metadataPreserved;
        boolean boundariesPreserved;
        String confidence;
        int warnings;
        String diagnostics;
        String text;
        JSONObject metadata;
    }

    private FormatOutcome convertAndAudit(String format, File file, String type, String expectedText,
                                          String[] expectedParts, boolean expectUnicode, String expectedFormatId) throws Exception {
        List<String> logs = new ArrayList<>();
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, logs::add);
        DatasetItem item = new DatasetItem(true, file.getAbsolutePath(), type);
        DatasetSourceAdapter adapter = registry.findAdapter(item);
        assertNotNull("no adapter for " + format, adapter);
        List<NormalizedSample> samples = adapter.convert(item, ctx);
        FormatOutcome o = new FormatOutcome();
        o.format = format;
        o.adapter = adapter.getClass().getSimpleName();
        o.samples = samples.size();
        o.status = samples.isEmpty() ? "UNSUPPORTED" : "SUPPORTED";
        StringBuilder all = new StringBuilder();
        for (NormalizedSample s : samples) all.append(s.toFullText()).append('\n');
        o.text = all.toString();
        o.chars = o.text.length();
        if (!samples.isEmpty()) {
            NormalizedSample first = samples.get(0);
            o.metadata = new JSONObject(first.getMetadata());
            Object fmtObj = first.getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT);
            o.metadataPreserved = fmtObj != null && (expectedFormatId == null || expectedFormatId.equals(String.valueOf(fmtObj)));
            Object conf = first.getMetadata().get(CanonicalSampleMetadata.EXTRACTION_CONFIDENCE);
            o.confidence = conf != null ? String.valueOf(conf) : "unset";
            Object w = first.getMetadata().get(CanonicalSampleMetadata.EXTRACTION_WARNINGS);
            o.warnings = w instanceof List ? ((List<?>) w).size() : 0;
            o.unicodePreserved = !expectUnicode || o.text.contains("café") || o.text.contains("naïve")
                    || o.text.contains("日本語") || o.text.contains("中文") || o.text.contains("привет")
                    || o.text.contains("字") || o.text.contains("český") || containsNonAscii(o.text);
            boolean boundaries = expectedText == null || o.text.contains(expectedText);
            if (expectedParts != null) {
                for (String p : expectedParts) boundaries &= o.text.contains(p);
            }
            o.boundariesPreserved = boundaries;
            assertTrue(format + " expected text/boundary missing: expected=" + expectedText
                    + " parts=" + (expectedParts == null ? "[]" : java.util.Arrays.toString(expectedParts))
                    + " actual=" + abbreviate(o.text), boundaries);
            assertTrue(format + " canonical metadata/provenance missing: " + o.metadata, o.metadataPreserved);
            assertTrue(format + " extraction confidence missing", conf != null);
        }
        o.diagnostics = logs.isEmpty() ? "" : logs.get(logs.size() - 1);
        System.out.printf(Locale.ROOT,
                "[FORMAT-AUDIT] format=%-8s status=%-11s adapter=%-24s samples=%d chars=%d unicodePreserved=%s "
                        + "metadataPreserved=%s boundariesPreserved=%s confidence=%s warnings=%d diagnostics=%s%n",
                o.format, o.status, o.adapter, o.samples, o.chars, o.unicodePreserved, o.metadataPreserved,
                o.boundariesPreserved, o.confidence, o.warnings, abbreviate(o.diagnostics));
        return o;
    }

    private static boolean containsNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) return true;
        return false;
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        String one = s.replace('\n', ' ');
        return one.length() > 100 ? one.substring(0, 97) + "..." : one;
    }

    private static void writeZip(File target, Map<String, String> entries) throws Exception {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(target))) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
    }

    private static byte[] tarEntry(String name, String content) throws Exception {
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        byte[] header = new byte[512];
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, Math.min(100, nameBytes.length));
        System.arraycopy("0000644\0".getBytes(StandardCharsets.US_ASCII), 0, header, 100, 8);
        System.arraycopy("0000000\0".getBytes(StandardCharsets.US_ASCII), 0, header, 108, 8);
        System.arraycopy("0000000\0".getBytes(StandardCharsets.US_ASCII), 0, header, 116, 8);
        byte[] size = String.format("%011o\0", data.length).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(size, 0, header, 124, 12);
        System.arraycopy("00000000000\0".getBytes(StandardCharsets.US_ASCII), 0, header, 136, 12);
        for (int i = 148; i < 156; i++) header[i] = ' ';
        header[156] = '0';
        int sum = 0;
        for (byte b : header) sum += (b & 0xFF);
        byte[] ck = String.format("%06o\0 ", sum).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ck, 0, header, 148, 8);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(header);
        bos.write(data);
        int pad = (512 - (data.length % 512)) % 512;
        bos.write(new byte[pad]);
        return bos.toByteArray();
    }

    private static byte[] buildPdf(List<byte[]> streams, boolean flate, String extraObjects) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        out.write("%PDF-1.4\n".getBytes(StandardCharsets.ISO_8859_1));
        int objectCount = 2 + streams.size() * 2;
        writeObj(out, offsets, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < streams.size(); i++) {
            if (i > 0) kids.append(' ');
            kids.append(3 + i * 2).append(" 0 R");
        }
        writeObj(out, offsets, "2 0 obj\n<< /Type /Pages /Kids [" + kids + "] /Count " + streams.size() + " >>\nendobj\n");
        for (int i = 0; i < streams.size(); i++) {
            int pageObj = 3 + i * 2;
            int contentObj = 4 + i * 2;
            writeObj(out, offsets, pageObj + " 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                    + "/Resources << /Font << /F1 << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> >> >> "
                    + "/Contents " + contentObj + " 0 R >>\nendobj\n");
            byte[] stream = streams.get(i);
            byte[] stored = flate ? deflate(stream) : stream;
            String dict = "<< /Length " + stored.length + (flate ? " /Filter /FlateDecode" : "") + " >>";
            ByteArrayOutputStream obj = new ByteArrayOutputStream();
            obj.write((contentObj + " 0 obj\n" + dict + "\nstream\n").getBytes(StandardCharsets.ISO_8859_1));
            obj.write(stored);
            obj.write("\nendstream\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
            writeObj(out, offsets, obj.toByteArray());
        }
        if (extraObjects != null) writeObj(out, offsets, extraObjects);
        int xrefPos = out.size();
        StringBuilder xref = new StringBuilder();
        xref.append("xref\n0 ").append(objectCount + 1).append("\n0000000000 65535 f \n");
        for (int i = 0; i < objectCount; i++) xref.append(String.format("%010d 00000 n \n", offsets.get(i)));
        String trailer = "trailer\n<< /Size " + (objectCount + 1) + " /Root 1 0 R >>\nstartxref\n" + xrefPos + "\n%%EOF\n";
        out.write(xref.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(trailer.getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static void writeObj(ByteArrayOutputStream out, List<Integer> offsets, String s) throws Exception {
        writeObj(out, offsets, s.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void writeObj(ByteArrayOutputStream out, List<Integer> offsets, byte[] b) throws Exception {
        offsets.add(out.size());
        out.write(b);
    }

    private static byte[] deflate(byte[] data) {
        Deflater d = new Deflater();
        d.setInput(data);
        d.finish();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (!d.finished()) {
            int n = d.deflate(buf);
            if (n > 0) bos.write(buf, 0, n);
        }
        d.end();
        return bos.toByteArray();
    }

    @Test
    public void allSupportedFormatsExtractPreservingUnicodeStructureAndMetadata() throws Exception {
        // TXT
        File txt = tempFolder.newFile("sample.txt");
        Files.writeString(txt.toPath(), "Plain text document with Unicode café naïve 日本語 and paragraphs.\nSecond line.",
                StandardCharsets.UTF_8);
        FormatOutcome oTxt = convertAndAudit("txt", txt, "FILE", "Plain text document", new String[]{"café naïve 日本語"}, true, "txt");
        assertEquals(1, oTxt.samples);

        // CSV
        File csv = tempFolder.newFile("sample.csv");
        Files.writeString(csv.toPath(), "name,note\nAlice,\"Unicode café, line one\nline two\"\nBob,plain naïve text\n",
                StandardCharsets.UTF_8);
        FormatOutcome oCsv = convertAndAudit("csv", csv, "FILE", "café", new String[]{"name: Alice", "Bob", "plain naïve text"}, true, "csv");
        assertEquals(2, oCsv.samples);

        // TSV
        File tsv = tempFolder.newFile("sample.tsv");
        Files.writeString(tsv.toPath(), "instruction\tresponse\nPřelož prosím\tČeský text café\n", StandardCharsets.UTF_8);
        FormatOutcome oTsv = convertAndAudit("tsv", tsv, "FILE", "Přelož", new String[]{"Český text café"}, true, "tsv");
        assertEquals(1, oTsv.samples);

        // JSON
        File json = tempFolder.newFile("sample.json");
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject().put("id", "1").put("text", "JSON record one café naïve 中文"));
        arr.put(new JSONObject().put("id", "2").put("text", "JSON record two unique content"));
        Files.writeString(json.toPath(), arr.toString(), StandardCharsets.UTF_8);
        FormatOutcome oJson = convertAndAudit("json", json, "FILE", "JSON record one", new String[]{"café naïve 中文", "JSON record two"}, true, "json");
        assertEquals(2, oJson.samples);

        // JSONL
        File jsonl = tempFolder.newFile("sample.jsonl");
        Files.writeString(jsonl.toPath(),
                "{\"id\":\"1\",\"text\":\"JSONL record one café naïve\"}\n"
                        + "{\"id\":\"2\",\"text\":\"JSONL record two 日本語\"}\n", StandardCharsets.UTF_8);
        FormatOutcome oJsonl = convertAndAudit("jsonl", jsonl, "FILE", "JSONL record one", new String[]{"café naïve", "日本語"}, true, "jsonl");
        assertEquals(2, oJsonl.samples);

        // XML
        File xml = tempFolder.newFile("sample.xml");
        Files.writeString(xml.toPath(), "<?xml version=\"1.0\"?><catalog><book id=\"b1\"><title>Café guide</title>"
                + "<author>Český autor</author></book><book id=\"b2\"><title>Second book</title></book></catalog>", StandardCharsets.UTF_8);
        FormatOutcome oXml = convertAndAudit("xml", xml, "FILE", "catalog.book[1].title: Café guide",
                new String[]{"catalog.book[2].title: Second book", "catalog.book[1]@id: b1"}, true, "xml");
        assertEquals(1, oXml.samples);

        // HTML
        File html = tempFolder.newFile("sample.html");
        Files.writeString(html.toPath(), "<html><head><script>alert('void')</script></head><body>"
                + "<h1>Hlavní nadpis</h1><p>Unicode café naïve paragraph.</p>"
                + "<ul><li>Item one</li><li>Item two</li></ul><table><tr><th>Name</th><th>Value</th></tr>"
                + "<tr><td>Český</td><td>42</td></tr></table></body></html>", StandardCharsets.UTF_8);
        FormatOutcome oHtml = convertAndAudit("html", html, "FILE", "# Hlavní nadpis",
                new String[]{"- Item one", "Name | Value", "Český | 42"}, true, "html");
        assertFalse("script content must be stripped", oHtml.text.contains("alert"));

        // Markdown
        File md = tempFolder.newFile("sample.md");
        Files.writeString(md.toPath(), "# Title\n\nUnicode café naïve paragraph.\n\n```text\ncode block line\n```\n\n- bullet one\n- bullet two\n",
                StandardCharsets.UTF_8);
        FormatOutcome oMd = convertAndAudit("markdown", md, "FILE", "# Title",
                new String[]{"Unicode café naïve paragraph.", "code block line", "- bullet one"}, true, "markdown");

        // YAML
        File yaml = tempFolder.newFile("sample.yaml");
        Files.writeString(yaml.toPath(), "server:\n  host: localhost\n  note: café naïve\nfeatures:\n  - alpha\n  - beta\n",
                StandardCharsets.UTF_8);
        FormatOutcome oYaml = convertAndAudit("yaml", yaml, "FILE", "server.host: localhost",
                new String[]{"server.note: café naïve", "features.[]: alpha"}, true, "yaml");

        // TOML
        File toml = tempFolder.newFile("sample.toml");
        Files.writeString(toml.toPath(), "[db]\nhost = \"localhost\"\nnote = \"café naïve\"\nport = 5432\n", StandardCharsets.UTF_8);
        FormatOutcome oToml = convertAndAudit("toml", toml, "FILE", "db.host: \"localhost\"",
                new String[]{"db.note: \"café naïve\"", "db.port: 5432"}, true, "toml");

        // ZIP
        File zip = tempFolder.newFile("sample.zip");
        Map<String, String> zipEntries = new LinkedHashMap<>();
        zipEntries.put("docs/note.txt", "ZIP entry text with café naïve and unique content for format validation.");
        zipEntries.put("docs/extra.md", "# Extra\n\nMarkdown inside archive.");
        writeZip(zip, zipEntries);
        FormatOutcome oZip = convertAndAudit("zip", zip, "FILE", "ZIP entry text", new String[]{"Markdown inside archive."}, true, "txt");
        assertEquals(2, oZip.samples);

        // TAR
        File tar = tempFolder.newFile("sample.tar");
        ByteArrayOutputStream tarBytes = new ByteArrayOutputStream();
        tarBytes.write(tarEntry("folder/note.txt", "TAR entry text with café naïve and unique content for validation."));
        tarBytes.write(new byte[1024]);
        Files.write(tar.toPath(), tarBytes.toByteArray());
        FormatOutcome oTar = convertAndAudit("tar", tar, "FILE", "TAR entry text", new String[]{"café naïve"}, true, "txt");
        assertEquals(1, oTar.samples);

        // GZIP
        File gz = tempFolder.newFile("sample.txt.gz");
        try (GZIPOutputStream gos = new GZIPOutputStream(new FileOutputStream(gz))) {
            gos.write("GZIP entry text with café naïve and unique content for validation.".getBytes(StandardCharsets.UTF_8));
        }
        FormatOutcome oGz = convertAndAudit("gzip", gz, "FILE", "GZIP entry text", new String[]{"café naïve"}, true, "txt");
        assertEquals(1, oGz.samples);

        // DOCX
        File docx = tempFolder.newFile("sample.docx");
        Map<String, String> docxEntries = new LinkedHashMap<>();
        docxEntries.put("word/document.xml", "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:body><w:p><w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr><w:r><w:t>Report Title</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>Unicode café naïve body sentence.</w:t></w:r></w:p>"
                + "<w:tbl><w:tr><w:tc><w:p><w:r><w:t>ColA</w:t></w:r></w:p></w:tc>"
                + "<w:tc><w:p><w:r><w:t>ColB</w:t></w:r></w:p></w:tc></w:tr></w:tbl></w:body></w:document>");
        writeZip(docx, docxEntries);
        FormatOutcome oDocx = convertAndAudit("docx", docx, "FILE", "# Report Title", new String[]{"café naïve body sentence.", "ColA | ColB"}, true, "docx");

        // PPTX
        File pptx = tempFolder.newFile("sample.pptx");
        Map<String, String> pptxEntries = new LinkedHashMap<>();
        pptxEntries.put("ppt/slides/slide1.xml", "<p:sld xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" "
                + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"><p:cSld><p:spTree><p:sp><p:txBody>"
                + "<a:p><a:r><a:t>Slide One café</a:t></a:r></a:p><a:p><a:r><a:t>Bullet text naïve</a:t></a:r></a:p>"
                + "</p:txBody></p:sp></p:spTree></p:cSld></p:sld>");
        pptxEntries.put("ppt/slides/slide2.xml", "<p:sld xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" "
                + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"><p:cSld><p:spTree><p:sp><p:txBody>"
                + "<a:p><a:r><a:t>Second slide 日本語</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>");
        writeZip(pptx, pptxEntries);
        FormatOutcome oPptx = convertAndAudit("pptx", pptx, "FILE", "[Slide 1]", new String[]{"Slide One café", "[Slide 2]", "Second slide 日本語"}, true, "pptx");

        // XLSX
        File xlsx = tempFolder.newFile("sample.xlsx");
        Map<String, String> xlsxEntries = new LinkedHashMap<>();
        xlsxEntries.put("xl/workbook.xml", "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                + "<sheets><sheet name=\"Scores\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
        xlsxEntries.put("xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/></Relationships>");
        xlsxEntries.put("xl/sharedStrings.xml", "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<si><t>Name</t></si><si><t>Score</t></si><si><t>Český</t></si></sst>");
        xlsxEntries.put("xl/worksheets/sheet1.xml", "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<sheetData><row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row>"
                + "<row r=\"2\"><c r=\"A2\" t=\"s\"><v>2</v></c><c r=\"B2\"><v>99</v></c></row></sheetData></worksheet>");
        writeZip(xlsx, xlsxEntries);
        FormatOutcome oXlsx = convertAndAudit("xlsx", xlsx, "FILE", "[Sheet: Scores]", new String[]{"Name | Score", "Český | 99"}, true, "xlsx");

        // ODT / ODS / ODP
        File odt = tempFolder.newFile("sample.odt");
        writeZip(odt, Map.of("content.xml", odtContent("text")));
        FormatOutcome oOdt = convertAndAudit("odt", odt, "FILE", "# ODF Title", new String[]{"café naïve", "Cell A | Cell B"}, true, "odt");
        File ods = tempFolder.newFile("sample.ods");
        writeZip(ods, Map.of("content.xml", odtContent("spreadsheet")));
        FormatOutcome oOds = convertAndAudit("ods", ods, "FILE", "# ODF Title", new String[]{"Cell A | Cell B"}, true, "ods");
        File odp = tempFolder.newFile("sample.odp");
        Map<String, String> odpEntries = new LinkedHashMap<>();
        odpEntries.put("content.xml", "<office:document-content xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\" "
                + "xmlns:text=\"urn:oasis:names:tc:opendocument:xmlns:text:1.0\" xmlns:draw=\"urn:oasis:names:tc:opendocument:xmlns:drawing:1.0\">"
                + "<office:body><office:presentation><draw:page draw:name=\"Slide1\"><text:p>Slide ODP café</text:p></draw:page>"
                + "<draw:page draw:name=\"Slide2\"><text:p>Second ODP slide</text:p></draw:page></office:presentation></office:body></office:document-content>");
        writeZip(odp, odpEntries);
        FormatOutcome oOdp = convertAndAudit("odp", odp, "FILE", "[Slide 1]", new String[]{"Slide ODP café", "[Slide 2]", "Second ODP slide"}, true, "odp");

        // RTF
        File rtf = tempFolder.newFile("sample.rtf");
        Files.writeString(rtf.toPath(), "{\\rtf1\\ansi{\\fonttbl{\\f0 Arial;}}\\f0 Unicode \\u23383? and caf\\'e9 text.\\par Second paragraph.}",
                StandardCharsets.ISO_8859_1);
        FormatOutcome oRtf = convertAndAudit("rtf", rtf, "FILE", "Unicode", new String[]{"Second paragraph."}, true, "rtf");
        assertFalse("RTF font table must not leak into text", oRtf.text.contains("Arial"));

        // EPUB
        File epub = tempFolder.newFile("sample.epub");
        Map<String, String> epubEntries = new LinkedHashMap<>();
        epubEntries.put("META-INF/container.xml", "<?xml version=\"1.0\"?><container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>");
        epubEntries.put("OEBPS/content.opf", "<?xml version=\"1.0\"?><package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"id\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>Test Book</dc:title></metadata>"
                + "<manifest><item id=\"c1\" href=\"chap1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "<item id=\"c2\" href=\"chap2.xhtml\" media-type=\"application/xhtml+xml\"/></manifest>"
                + "<spine><itemref idref=\"c1\"/><itemref idref=\"c2\"/></spine></package>");
        epubEntries.put("OEBPS/chap1.xhtml", "<?xml version=\"1.0\"?><html xmlns=\"http://www.w3.org/1999/xhtml\"><body>"
                + "<h1>Chapter One</h1><p>First chapter café naïve.</p></body></html>");
        epubEntries.put("OEBPS/chap2.xhtml", "<?xml version=\"1.0\"?><html xmlns=\"http://www.w3.org/1999/xhtml\"><body>"
                + "<h1>Chapter Two</h1><ul><li>Item A</li></ul></body></html>");
        writeZip(epub, epubEntries);
        FormatOutcome oEpub = convertAndAudit("epub", epub, "FILE", "# Chapter One",
                new String[]{"First chapter café naïve.", "# Chapter Two", "- Item A"}, true, "epub");
        assertEquals(2, oEpub.samples);

        // Legacy binary Office formats must be explicitly unsupported (never decoded as UTF-8 text).
        for (String ext : new String[]{"doc", "ppt", "xls"}) {
            File legacy = tempFolder.newFile("legacy." + ext);
            Files.write(legacy.toPath(), new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, 0, 1, 2, 3});
            List<String> logs = new ArrayList<>();
            DatasetItem item = new DatasetItem(true, legacy.getAbsolutePath(), "FILE");
            DatasetSourceAdapter adapter = registry.findAdapter(item);
            assertNotNull(adapter);
            boolean supported = adapter.inspect(item).isSupported();
            List<NormalizedSample> out = adapter.convert(item, new DatasetPreparationContext(0, logs::add));
            assertFalse("legacy ." + ext + " must be marked unsupported", supported);
            assertTrue("legacy ." + ext + " must yield no fabricated text", out.isEmpty());
            System.out.printf(Locale.ROOT, "[FORMAT-AUDIT] format=%-8s status=UNSUPPORTED adapter=%-24s samples=0 diagnostics=%s%n",
                    ext, adapter.getClass().getSimpleName(), abbreviate(logs.isEmpty() ? "unsupported" : logs.get(0)));
        }
    }

    private static String odtContent(String body) {
        String content = "<text:h text:outline-level=\"1\">ODF Title</text:h><text:p>Unicode café naïve paragraph</text:p>"
                + "<table:table><table:table-row><table:table-cell><text:p>Cell A</text:p></table:table-cell>"
                + "<table:table-cell><text:p>Cell B</text:p></table:table-cell></table:table-row></table:table>";
        return "<office:document-content xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\" "
                + "xmlns:text=\"urn:oasis:names:tc:opendocument:xmlns:text:1.0\" "
                + "xmlns:table=\"urn:oasis:names:tc:opendocument:xmlns:table:1.0\">"
                + "<office:body><office:" + body + ">" + content + "</office:" + body + "></office:body></office:document-content>";
    }

    @Test
    public void pdfFeatureAuditSupportedPartialUnsupportedAndNoOcrClaims() throws Exception {
        // Multi-page + multi-column + tables + FlateDecode (partial layout reconstruction).
        String p1 = "BT /F1 11 Tf 1 0 0 1 50 720 Tm (Page one left column alpha) Tj "
                + "1 0 0 1 50 704 Tm (Page one left column beta) Tj "
                + "1 0 0 1 320 720 Tm (Page one right column gamma) Tj "
                + "1 0 0 1 320 704 Tm (Page one right column delta) Tj ET";
        String p2 = "BT /F1 11 Tf 1 0 0 1 50 720 Tm (Page two table cell A1) Tj "
                + "1 0 0 1 200 720 Tm (Page two table cell B1) Tj "
                + "1 0 0 1 50 700 Tm (Page two table cell A2) Tj "
                + "1 0 0 1 200 700 Tm (Page two table cell B2) Tj ET";
        File multi = tempFolder.newFile("pdf_multi_layout.pdf");
        Files.write(multi.toPath(), buildPdf(List.of(p1.getBytes(StandardCharsets.ISO_8859_1),
                p2.getBytes(StandardCharsets.ISO_8859_1)), true, null));
        FormatOutcome oMulti = convertAndAudit("pdf", multi, "FILE", "Page one left column alpha",
                new String[]{"Page one right column gamma", "Page two table cell A1", "Page two table cell B2"}, false, "pdf");
        assertEquals("PARTIAL", oMulti.metadata.getString("pdfSupportLevel"));
        assertEquals(Boolean.FALSE, oMulti.metadata.getBoolean("ocrAvailable"));
        assertTrue(oMulti.metadata.getJSONObject("structure").getInt("pagesApprox") >= 2);

        // Embedded fonts + compressed object streams markers detected and documented.
        File fonts = tempFolder.newFile("pdf_embedded_fonts_objstm.pdf");
        String fontStream = "BT /F1 12 Tf (Embedded subset font text café) Tj ET";
        String extra = "5 0 obj\n<< /Type /ObjStm /N 1 /First 10 /Filter /FlateDecode >>\nstream\nxx\nendstream\nendobj\n"
                + "6 0 obj\n<< /Type /FontDescriptor /FontName /ABCDEF+Helvetica /FontFile2 7 0 R >>\nendobj\n";
        Files.write(fonts.toPath(), buildPdf(List.of(fontStream.getBytes(StandardCharsets.ISO_8859_1)), false, extra));
        FormatOutcome oFonts = convertAndAudit("pdf-fonts", fonts, "FILE", "Embedded subset font text", null, true, "pdf");
        assertTrue(oFonts.metadata.getBoolean("pdfEmbeddedFontsDetected"));
        assertTrue(oFonts.metadata.getBoolean("pdfCompressedObjectStreamsDetected"));
        assertTrue("embedded-font limitation must be warned: " + oFonts.metadata,
                oFonts.metadata.get(CanonicalSampleMetadata.EXTRACTION_WARNINGS).toString().toLowerCase().contains("embedded"));

        // Unicode decoding through Type0/Identity-H font + ToUnicode CMap (PDFBox).
        String unicodeText = "Hello café привет";
        File unicodePdf = tempFolder.newFile("pdf_unicode.pdf");
        Files.write(unicodePdf.toPath(), buildCidUnicodePdf(unicodeText));
        FormatOutcome oUnicode = convertAndAudit("pdf-unicode", unicodePdf, "FILE", unicodeText, null, true, "pdf");
        assertTrue(oUnicode.text.contains(unicodeText));
        assertTrue("CID/ToUnicode diagnostics recorded",
                Boolean.TRUE.equals(oUnicode.metadata.get("pdfCIDFontsDetected"))
                        && Boolean.TRUE.equals(oUnicode.metadata.get("pdfToUnicodeMapsDetected")));

        // Scanned/image-only PDF: unsupported, no OCR claim, explicit diagnostic.
        File scanned = tempFolder.newFile("pdf_scanned_image.pdf");
        Files.write(scanned.toPath(), PDFFixtures.imageOnlyScanned());
        List<String> scanLogs = new ArrayList<>();
        DatasetItem scanItem = new DatasetItem(true, scanned.getAbsolutePath(), "FILE");
        boolean scanRejected = false;
        try {
            registry.findAdapter(scanItem).convert(scanItem, new DatasetPreparationContext(0, scanLogs::add));
        } catch (Exception ex) {
            scanRejected = true;
            scanLogs.add(ex.getMessage());
        }
        assertTrue("scanned/corrupt PDF must fail explicitly, never become empty success", scanRejected);
        assertTrue("scanned PDF diagnostic must mention OCR: " + scanLogs,
                scanLogs.stream().anyMatch(l -> l.toLowerCase(Locale.ROOT).contains("ocr")));
        System.out.printf(Locale.ROOT, "[FORMAT-AUDIT] format=pdf-scanned status=UNSUPPORTED samples=0 diagnostics=%s%n",
                abbreviate(String.join(" | ", scanLogs)));

        // Encrypted password-protected PDF: explicit failure without password.
        File encrypted = tempFolder.newFile("pdf_encrypted.pdf");
        Files.write(encrypted.toPath(), PDFFixtures.encryptedSecretUserPassword());
        List<String> encLogs = new ArrayList<>();
        DatasetItem encItem = new DatasetItem(true, encrypted.getAbsolutePath(), "FILE");
        boolean encRejected = false;
        try {
            registry.findAdapter(encItem).convert(encItem, new DatasetPreparationContext(0, encLogs::add));
        } catch (Exception ex) {
            encRejected = true;
            encLogs.add(ex.getMessage());
        }
        assertTrue("encrypted PDF must be rejected/fail explicitly without fabricated text", encRejected);
        assertTrue("encrypted diagnostic missing: " + encLogs,
                encLogs.stream().anyMatch(l -> {
                    String low = l.toLowerCase(Locale.ROOT);
                    return low.contains("encrypted") || low.contains("password") || low.contains("corrupt");
                }));
        System.out.printf(Locale.ROOT, "[FORMAT-AUDIT] format=pdf-encrypted status=UNSUPPORTED samples=0 diagnostics=%s%n",
                abbreviate(String.join(" | ", encLogs)));
    }

    private static byte[] buildCidUnicodePdf(String unicodeText) throws Exception {
        StringBuilder hexDest = new StringBuilder();
        for (char ch : unicodeText.toCharArray()) hexDest.append(String.format("%04X", (int) ch));
        String cmap = "/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n"
                + "/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n"
                + "/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n"
                + "1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n"
                + "1 beginbfchar\n<0001> <" + hexDest + ">\nendbfchar\n"
                + "endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        out.write("%PDF-1.7\n".getBytes(StandardCharsets.ISO_8859_1));
        writeObj(out, offsets, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        writeObj(out, offsets, "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n");
        writeObj(out, offsets, "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                + "/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>\nendobj\n");
        writeObj(out, offsets, "4 0 obj\n<< /Type /Font /Subtype /Type0 /BaseFont /Helvetica /Encoding /Identity-H "
                + "/DescendantFonts [6 0 R] /ToUnicode 7 0 R >>\nendobj\n");
        String content = "BT /F1 12 Tf 50 700 Td <0001> Tj ET";
        writeObj(out, offsets, "5 0 obj\n<< /Length " + content.length() + " >>\nstream\n" + content
                + "\nendstream\nendobj\n");
        writeObj(out, offsets, "6 0 obj\n<< /Type /Font /Subtype /CIDFontType2 /BaseFont /Helvetica "
                + "/CIDSystemInfo << /Registry (Adobe) /Ordering (Identity) /Supplement 0 >> "
                + "/FontDescriptor 8 0 R /DW 1000 >>\nendobj\n");
        writeObj(out, offsets, "7 0 obj\n<< /Length " + cmap.length() + " >>\nstream\n" + cmap
                + "endstream\nendobj\n");
        writeObj(out, offsets, "8 0 obj\n<< /Type /FontDescriptor /FontName /Helvetica /Flags 4 "
                + "/FontBBox [0 0 1000 1000] /ItalicAngle 0 /Ascent 800 /Descent -200 /CapHeight 700 /StemV 80 >>\nendobj\n");
        int xrefPos = out.size();
        StringBuilder xref = new StringBuilder();
        xref.append("xref\n0 9\n0000000000 65535 f \n");
        for (int off : offsets) xref.append(String.format("%010d 00000 n \n", off));
        out.write(xref.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(("trailer\n<< /Size 9 /Root 1 0 R >>\nstartxref\n" + xrefPos + "\n%%EOF\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static byte[] encryptedPdfBytes(String extra) throws Exception {
        byte[] pdf = buildPdf(List.of("BT (secret text should not be extracted) Tj ET".getBytes(StandardCharsets.ISO_8859_1)), false, extra);
        String s = new String(pdf, StandardCharsets.ISO_8859_1);
        s = s.replace("/Root 1 0 R >>", "/Root 1 0 R /Encrypt 9 0 R >>");
        return s.getBytes(StandardCharsets.ISO_8859_1);
    }
}
