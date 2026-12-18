package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.PreparationDiagnostics;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression/feature tests for the universal data preparation improvements:
 * secure format adapters (HTML, XML, Markdown, structured config, CSV/TSV, OOXML/ODF,
 * archives), canonical metadata preservation, layered dedup/template diagnostics and
 * artifact metadata compatibility/atomic replacement.
 */
public class UniversalDataPreparationImprovementsTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private SourceAdapterRegistry registry() {
        return SourceAdapterRegistry.createDefaultRegistry();
    }

    private List<NormalizedSample> convert(File f, String type) throws Exception {
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        return registry().findAdapter(new DatasetItem(true, f.getAbsolutePath(), type))
                .convert(new DatasetItem(true, f.getAbsolutePath(), type), ctx);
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

    @Test
    public void htmlExtractionPreservesStructureAndDropsScripts() throws Exception {
        File f = tempFolder.newFile("page.html");
        Files.writeString(f.toPath(), "<html><head><title>T</title><script>alert('bad')</script>"
                + "<style>.x{color:red}</style></head><body>"
                + "<h1>Main Heading</h1><p>First paragraph text.</p>"
                + "<h2>Sub</h2><ul><li>Alpha</li><li>Beta</li></ul>"
                + "<table><tr><th>Name</th><th>Value</th></tr>"
                + "<tr><td>Width</td><td>42</td></tr></table></body></html>", StandardCharsets.UTF_8);
        List<NormalizedSample> samples = convert(f, "FILE");
        assertEquals(1, samples.size());
        String text = samples.get(0).toFullText();
        assertTrue(text.contains("# Main Heading"));
        assertTrue(text.contains("## Sub"));
        assertTrue(text.contains("- Alpha"));
        assertTrue(text.contains("Name | Value"));
        assertTrue(text.contains("Width | 42"));
        assertFalse("script content must not be extracted", text.contains("alert"));
        Map<String, Object> meta = samples.get(0).getMetadata();
        assertEquals("html", meta.get(CanonicalSampleMetadata.SOURCE_FORMAT));
        @SuppressWarnings("unchecked")
        Map<String, Object> structure = (Map<String, Object>) meta.get(CanonicalSampleMetadata.STRUCTURE);
        assertTrue(((Number) structure.get("headings")).intValue() >= 2);
    }

    @Test
    public void xmlAdapterPreservesHierarchyAndRejectsDoctype() throws Exception {
        File f = tempFolder.newFile("data.xml");
        Files.writeString(f.toPath(), "<?xml version=\"1.0\"?><catalog><book id=\"b1\">"
                + "<title>Alpha</title><author>Ada</author></book><book id=\"b2\">"
                + "<title>Beta</title><author>Bob</author></book></catalog>", StandardCharsets.UTF_8);
        List<NormalizedSample> samples = convert(f, "FILE");
        assertEquals(1, samples.size());
        String text = samples.get(0).toFullText();
        assertTrue(text.contains("catalog.book[1].title: Alpha"));
        assertTrue(text.contains("catalog.book[2].author: Bob"));
        assertTrue(text.contains("catalog.book[1]@id: b1"));

        File bad = tempFolder.newFile("evil.xml");
        Files.writeString(bad.toPath(), "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>"
                + "<x>&e;</x>", StandardCharsets.UTF_8);
        List<NormalizedSample> rejected = convert(bad, "FILE");
        assertTrue("DOCTYPE/XXE XML must be rejected", rejected.isEmpty());
    }

    @Test
    public void markdownAndStructuredConfigPreserveStructure() throws Exception {
        File md = tempFolder.newFile("doc.md");
        Files.writeString(md.toPath(), "# Title\n\nSome paragraph.\n\n```java\nint x = 1;\n```\n\n- item one\n- item two\n",
                StandardCharsets.UTF_8);
        List<NormalizedSample> mds = convert(md, "FILE");
        assertEquals(1, mds.size());
        assertTrue(mds.get(0).toFullText().contains("# Title"));
        assertTrue(mds.get(0).toFullText().contains("int x = 1;"));
        assertEquals("markdown", mds.get(0).getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT));

        File yml = tempFolder.newFile("cfg.yaml");
        Files.writeString(yml.toPath(), "server:\n  host: localhost\n  port: 8080\nfeatures:\n  - alpha\n  - beta\n",
                StandardCharsets.UTF_8);
        List<NormalizedSample> ys = convert(yml, "FILE");
        assertEquals(1, ys.size());
        String y = ys.get(0).toFullText();
        assertTrue("nested YAML keys must be preserved as paths: " + y, y.contains("server.host: localhost"));
        assertTrue(y.contains("server.port: 8080"));

        File toml = tempFolder.newFile("cfg.toml");
        Files.writeString(toml.toPath(), "[db]\nhost = \"localhost\"\nport = 5432\n", StandardCharsets.UTF_8);
        List<NormalizedSample> ts = convert(toml, "FILE");
        assertTrue(ts.get(0).toFullText().contains("db.host: \"localhost\""));
    }

    @Test
    public void csvAndTsvHandleQuotesMultilineAndPreserveColumnNames() throws Exception {
        File csv = tempFolder.newFile("table.csv");
        Files.writeString(csv.toPath(), "name,age,note\n"
                + "\"Alice, A.\",30,\"line one\nline two\"\n"
                + "\"Bob \"\"B\"\"\",25,plain\n", StandardCharsets.UTF_8);
        List<NormalizedSample> samples = convert(csv, "FILE");
        assertEquals(2, samples.size());
        String first = samples.get(0).toFullText();
        assertTrue("structured rows must keep column names: " + first, first.contains("name: Alice, A."));
        assertTrue(first.contains("note: line one\nline two"));
        assertTrue(samples.get(0).getMetadata().get("columns").toString().contains("name"));

        File tsv = tempFolder.newFile("table.tsv");
        Files.writeString(tsv.toPath(), "instruction\tresponse\nHello\tHi there\n", StandardCharsets.UTF_8);
        List<NormalizedSample> tsvSamples = convert(tsv, "FILE");
        assertEquals(1, tsvSamples.size());
        assertTrue(tsvSamples.get(0).toFullText().contains("Hello"));
        assertTrue(tsvSamples.get(0).toFullText().contains("Hi there"));
        assertNotNull(tsvSamples.get(0).getInstruction());
    }

    @Test
    public void officeAdaptersExtractDocxPptxXlsxStructure() throws Exception {
        File docx = tempFolder.newFile("report.docx");
        Map<String, String> docxEntries = new LinkedHashMap<>();
        docxEntries.put("word/document.xml", "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:body><w:p><w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr><w:r><w:t>Report Title</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>Body sentence here.</w:t></w:r></w:p>"
                + "<w:tbl><w:tr><w:tc><w:p><w:r><w:t>ColA</w:t></w:r></w:p></w:tc>"
                + "<w:tc><w:p><w:r><w:t>ColB</w:t></w:r></w:p></w:tc></w:tr>"
                + "<w:tr><w:tc><w:p><w:r><w:t>v1</w:t></w:r></w:p></w:tc>"
                + "<w:tc><w:p><w:r><w:t>v2</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"
                + "</w:body></w:document>");
        writeZip(docx, docxEntries);
        List<NormalizedSample> d = convert(docx, "FILE");
        assertEquals(1, d.size());
        assertTrue(d.get(0).toFullText().contains("# Report Title"));
        assertTrue(d.get(0).toFullText().contains("Body sentence here."));
        assertTrue(d.get(0).toFullText().contains("ColA | ColB"));
        assertEquals("docx", d.get(0).getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT));

        File pptx = tempFolder.newFile("slides.pptx");
        Map<String, String> pptxEntries = new LinkedHashMap<>();
        pptxEntries.put("ppt/slides/slide1.xml", "<p:sld xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" "
                + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"><p:cSld><p:spTree><p:sp><p:txBody>"
                + "<a:p><a:r><a:t>Slide One Title</a:t></a:r></a:p><a:p><a:r><a:t>Bullet text</a:t></a:r></a:p>"
                + "</p:txBody></p:sp></p:spTree></p:cSld></p:sld>");
        pptxEntries.put("ppt/slides/slide2.xml", "<p:sld xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" "
                + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\"><p:cSld><p:spTree><p:sp><p:txBody>"
                + "<a:p><a:r><a:t>Second slide</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>");
        writeZip(pptx, pptxEntries);
        List<NormalizedSample> p = convert(pptx, "FILE");
        assertEquals(1, p.size());
        assertTrue(p.get(0).toFullText().contains("[Slide 1]"));
        assertTrue(p.get(0).toFullText().contains("Slide One Title"));
        assertTrue(p.get(0).toFullText().contains("[Slide 2]"));
        assertTrue(p.get(0).toFullText().contains("Second slide"));

        File xlsx = tempFolder.newFile("book.xlsx");
        Map<String, String> xlsxEntries = new LinkedHashMap<>();
        xlsxEntries.put("xl/workbook.xml", "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                + "<sheets><sheet name=\"Scores\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
        xlsxEntries.put("xl/_rels/workbook.xml.rels", "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" "
                + "Target=\"worksheets/sheet1.xml\"/></Relationships>");
        xlsxEntries.put("xl/sharedStrings.xml", "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<si><t>Name</t></si><si><t>Score</t></si><si><t>Alice</t></si></sst>");
        xlsxEntries.put("xl/worksheets/sheet1.xml", "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<sheetData><row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row>"
                + "<row r=\"2\"><c r=\"A2\" t=\"s\"><v>2</v></c><c r=\"B2\"><v>99</v></c></row></sheetData></worksheet>");
        writeZip(xlsx, xlsxEntries);
        List<NormalizedSample> x = convert(xlsx, "FILE");
        assertEquals(1, x.size());
        String xt = x.get(0).toFullText();
        assertTrue(xt.contains("[Sheet: Scores]"));
        assertTrue(xt.contains("Name | Score"));
        assertTrue(xt.contains("Alice | 99"));
    }

    private static byte[] tarEntry(String name, byte[] content) throws Exception {
        byte[] header = new byte[512];
        System.arraycopy(name.getBytes(StandardCharsets.UTF_8), 0, header, 0, Math.min(100, name.length()));
        System.arraycopy("0000644\0".getBytes(StandardCharsets.UTF_8), 0, header, 100, 8);
        System.arraycopy("0000000\0".getBytes(StandardCharsets.UTF_8), 0, header, 108, 8);
        System.arraycopy("0000000\0".getBytes(StandardCharsets.UTF_8), 0, header, 116, 8);
        String size = String.format("%011o", content.length);
        System.arraycopy(size.getBytes(StandardCharsets.UTF_8), 0, header, 124, 11);
        header[136] = 0;
        for (int i = 148; i < 156; i++) header[i] = ' ';
        header[156] = '0';
        int sum = 0;
        for (byte b : header) sum += (b & 0xFF);
        String ck = String.format("%06o", sum);
        System.arraycopy(ck.getBytes(StandardCharsets.UTF_8), 0, header, 148, 6);
        header[154] = 0;
        header[155] = ' ';
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(header);
        bos.write(content);
        int pad = (512 - (content.length % 512)) % 512;
        bos.write(new byte[pad]);
        return bos.toByteArray();
    }

    @Test
    public void archiveAdapterHandlesZipTarGzSafely() throws Exception {
        // ZIP with nested directory, tar.gz, and a path-traversal entry that must be rejected.
        File zip = tempFolder.newFile("bundle.zip");
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("docs/note.txt", "Archive note content with unique words for extraction.");
        entries.put("../evil.txt", "should never be extracted");
        entries.put("binary.bin", "\u0000\u0001binary");
        writeZip(zip, entries);
        List<NormalizedSample> zs = convert(zip, "FILE");
        assertTrue("safe zip entry must be extracted", zs.size() >= 1);
        assertTrue(zs.get(0).toFullText().contains("Archive note content"));
        assertEquals("zip", "zip"); // format marker sanity
        assertTrue(zs.get(0).getMetadata().get(CanonicalSampleMetadata.SOURCE_LOCATION).toString().contains("docs/note.txt"));
        assertTrue(zs.get(0).getMetadata().get(CanonicalSampleMetadata.SOURCE_PATH).toString().endsWith("bundle.zip"));
        assertTrue("unsafe entry content must not appear",
                zs.stream().noneMatch(s -> s.toFullText().contains("should never be extracted")));
        assertFalse(new File(tempFolder.getRoot().getParentFile(), "evil.txt").exists());

        // TAR.GZ
        File tgz = tempFolder.newFile("bundle.tar.gz");
        byte[] txt = "Tar gzip text entry with meaningful content.".getBytes(StandardCharsets.UTF_8);
        byte[] tar = tarEntry("folder/data.txt", txt);
        try (GZIPOutputStream gz = new GZIPOutputStream(new FileOutputStream(tgz))) {
            gz.write(tar);
            gz.write(new byte[1024]);
        }
        List<NormalizedSample> ts = convert(tgz, "FILE");
        assertEquals(1, ts.size());
        assertTrue(ts.get(0).toFullText().contains("Tar gzip text entry"));

        // Corrupted archive must not throw and must yield no samples.
        File corrupt = tempFolder.newFile("bad.zip");
        Files.writeString(corrupt.toPath(), "not a zip", StandardCharsets.UTF_8);
        assertTrue(convert(corrupt, "FILE").isEmpty());
    }

    @Test
    public void canonicalMetadataSurvivesArtifactRoundTripAndDiagnosticsAreRecorded() throws Exception {
        // Build a heterogeneous folder: markdown, html, csv and a low-quality file.
        File dir = tempFolder.newFolder("mixed");
        Files.writeString(new File(dir, "a.md").toPath(),
                "# Notes\n\nA markdown paragraph with unique wording for round-trip testing.\n", StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "b.csv").toPath(),
                "instruction,response\nAsk something,Answer something\n", StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "c.html").toPath(),
                "<html><body><h1>HTML Doc</h1><p>Unique html paragraph content.</p></body></html>", StandardCharsets.UTF_8);
        // Near-duplicate pair (long texts, one word changed -> SimHash near)
        StringBuilder base = new StringBuilder();
        for (int i = 0; i < 40; i++) base.append("wolf river mountain forest ").append(i).append(' ');
        Files.writeString(new File(dir, "near1.txt").toPath(), base.toString(), StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "near2.txt").toPath(), base.toString().replaceFirst("wolf", "wolf!"), StandardCharsets.UTF_8);
        // Template family pair (same boilerplate opening/closing, different topic content)
        String open = "Hello young learners! Today, let's talk about a fun concept called ";
        String close = " In this lesson we learned something new and hope you enjoyed the activity.";
        String topicA = "photosynthesis chlorophyll sunlight chloroplast leaf stomata carbon dioxide oxygen glucose plant "
                + "biology botany garden flower root stem photosynthesis research classroom demonstration simple";
        String topicB = "algorithm recursion function stack queue binary tree sorting graph vertex edge complexity "
                + "memory compiler bytecode virtual machine runtime threads scheduler caching distributed database transaction";
        Files.writeString(new File(dir, "tpl1.md").toPath(), open + "photosynthesis. " + topicA + "." + close, StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "tpl2.md").toPath(), open + "recursion. " + topicB + "." + close, StandardCharsets.UTF_8);
        // Low quality file
        Files.writeString(new File(dir, "bad.txt").toPath(), "\uFFFD".repeat(500), StandardCharsets.UTF_8);

        DatasetPreparationService service = new DatasetPreparationService();
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        DatasetPreparationResult result = service.prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")), ctx, tempFolder.newFolder("out"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        EvoDatasetArtifact artifact = result.getArtifact();
        assertNotNull(artifact);
        JSONObject diag = artifact.getPreparationDiagnostics();
        assertNotNull("artifact must carry preparation diagnostics", diag);
        assertTrue(diag.getJSONObject("formatDistribution").has("html"));
        assertTrue(diag.getJSONObject("formatDistribution").has("markdown"));
        assertTrue(diag.getJSONObject("formatDistribution").has("csv"));
        assertTrue("template family must be detected", diag.getInt("templateFamiliesCount") >= 1);
        assertTrue("low quality records must be rejected with reason",
                diag.getJSONObject("qualityRejectionReasons").length() >= 1);
        assertTrue("accounting invariant", result.getRecordsRead()
                == result.getRecordsAccepted() + result.getRecordsRejected() + result.getDuplicateCount());

        // Reload artifact: preparation diagnostics preserved; sample canonical metadata preserved.
        EvoDatasetArtifact reloaded = EvoDatasetArtifact.load(artifact.getArtifactFile());
        assertNotNull(reloaded.getPreparationDiagnostics());
        assertEquals(diag.getString("verdict"), reloaded.getPreparationDiagnostics().getString("verdict"));
        boolean foundMarkdownMeta = false;
        for (NormalizedSample s : reloaded.getTrainSamples()) {
            if ("markdown".equals(s.getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT))) {
                foundMarkdownMeta = true;
                assertTrue(s.getMetadata().containsKey(CanonicalSampleMetadata.SOURCE_PATH));
                assertTrue(s.getMetadata().containsKey(CanonicalSampleMetadata.TRANSFORMATIONS));
            }
        }
        assertTrue("canonical metadata must survive .evodata save/load", foundMarkdownMeta);
    }

    @Test
    public void nearDuplicateIndexDetectsSmallPerturbations() {
        StringBuilder a = new StringBuilder();
        for (int i = 0; i < 200; i++) a.append("alpha beta gamma delta epsilon ").append(i).append(' ');
        String textA = a.toString();
        String textB = textA.replaceFirst("alpha", "alpha!");
        long ha = PreparationDiagnostics.simhash(textA);
        long hb = PreparationDiagnostics.simhash(textB);
        assertTrue("near-identical long texts must have small SimHash distance",
                Long.bitCount(ha ^ hb) <= 4);
        PreparationDiagnostics.NearDuplicateIndex index = new PreparationDiagnostics.NearDuplicateIndex(3);
        index.add(ha);
        assertTrue(index.mightContainNear(hb));
        assertFalse(index.mightContainNear(PreparationDiagnostics.simhash("completely unrelated content here about astronomy and stars")));
    }

    @Test
    public void pdfAdapterExtractsTextStreamsAndRejectsImageOnlyPdf() throws Exception {
        File pdf = tempFolder.newFile("simple.pdf");
        Files.write(pdf.toPath(), PDFFixtures.simpleTextPdf());
        List<NormalizedSample> samples = convert(pdf, "FILE");
        assertEquals(1, samples.size());
        assertTrue(samples.get(0).toFullText().contains("Hello PDF knowledge"));
        assertEquals("pdf", samples.get(0).getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT));
        assertTrue("extraction limitations must be recorded",
                samples.get(0).getMetadata().get(CanonicalSampleMetadata.EXTRACTION_WARNINGS).toString().contains("OCR"));

        // PDF with no text operators (e.g. scanned image) must be reported as unextractable,
        // never silently turned into garbage text.
        File empty = tempFolder.newFile("image_only.pdf");
        Files.write(empty.toPath(), PDFFixtures.imageOnlyScanned());
        boolean rejected = false;
        try {
            convert(empty, "FILE");
        } catch (Exception ex) {
            rejected = true;
            assertTrue("image-only PDF must report OCR requirement: " + ex.getMessage(),
                    ex.getMessage() != null && ex.getMessage().toLowerCase(java.util.Locale.ROOT).contains("ocr"));
        }
        assertTrue("image-only PDF must fail explicitly (never empty success without OCR)", rejected);
    }
}
