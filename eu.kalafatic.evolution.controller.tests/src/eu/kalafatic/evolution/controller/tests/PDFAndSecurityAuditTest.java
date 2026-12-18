package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 2 reliability/security audit: PDF support classification (supported / partial /
 * unsupported, no OCR claim) and filesystem/archive traversal/symlink safety with real
 * symbolic links and crafted archive entries.
 */
public class PDFAndSecurityAuditTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private SourceAdapterRegistry registry() {
        return SourceAdapterRegistry.createDefaultRegistry();
    }

    private List<NormalizedSample> convert(File f, DatasetPreparationContext ctx) throws Exception {
        DatasetItem item = new DatasetItem(true, f.getAbsolutePath(), "FILE");
        DatasetSourceAdapter adapter = registry().findAdapter(item);
        assertNotNull("no adapter for " + f.getName(), adapter);
        return adapter.convert(item, ctx);
    }

    // ------------------------------------------------------------------
    // PDF audit
    // ------------------------------------------------------------------

    /** Builds a structurally valid single/multi-page PDF with real xref offsets. */
    private static byte[] buildPdf(List<byte[]> contentStreams, boolean flate, boolean encrypted) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        out.write("%PDF-1.4\n".getBytes(StandardCharsets.ISO_8859_1));
        int objectCount = 2 + contentStreams.size() * 2;
        // 1: Catalog, 2: Pages, then each page/content pair
        writeObj(out, offsets, "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n");
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < contentStreams.size(); i++) {
            if (i > 0) kids.append(' ');
            kids.append(3 + i * 2).append(" 0 R");
        }
        writeObj(out, offsets, "2 0 obj\n<< /Type /Pages /Kids [" + kids + "] /Count " + contentStreams.size() + " >>\nendobj\n");
        for (int i = 0; i < contentStreams.size(); i++) {
            int pageObj = 3 + i * 2;
            int contentObj = 4 + i * 2;
            writeObj(out, offsets, pageObj + " 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                    + "/Resources << /Font << /F1 << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> >> >> "
                    + "/Contents " + contentObj + " 0 R >>\nendobj\n");
            byte[] stream = contentStreams.get(i);
            byte[] stored = flate ? deflate(stream) : stream;
            String dict = "<< /Length " + stored.length + (flate ? " /Filter /FlateDecode" : "") + " >>";
            ByteArrayOutputStream obj = new ByteArrayOutputStream();
            obj.write((contentObj + " 0 obj\n" + dict + "\nstream\n").getBytes(StandardCharsets.ISO_8859_1));
            obj.write(stored);
            obj.write("\nendstream\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
            writeObj(out, offsets, obj.toByteArray());
        }
        int xrefPos = out.size();
        StringBuilder xref = new StringBuilder();
        xref.append("xref\n0 ").append(objectCount + 1).append("\n");
        xref.append("0000000000 65535 f \n");
        for (int i = 0; i < objectCount; i++) {
            xref.append(String.format("%010d 00000 n \n", offsets.get(i)));
        }
        String trailer = "trailer\n<< /Size " + (objectCount + 1) + " /Root 1 0 R"
                + (encrypted ? " /Encrypt 99 0 R" : "") + " >>\nstartxref\n" + xrefPos + "\n%%EOF\n";
        out.write(xref.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(trailer.getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static void writeObj(ByteArrayOutputStream out, List<Integer> offsets, String obj) throws Exception {
        writeObj(out, offsets, obj.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void writeObj(ByteArrayOutputStream out, List<Integer> offsets, byte[] obj) throws Exception {
        offsets.add(out.size());
        out.write(obj);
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
    public void pdfAuditSeparatesSupportedPartialAndUnsupported() throws Exception {
        // 1) Structurally valid multi-page PDF with FlateDecode streams (supported extraction path,
        //    classified PARTIAL because layout/font encodings are not reconstructed).
        String s1 = "BT /F1 12 Tf (Page one compressed text about renewable energy systems) Tj ET";
        String s2 = "BT /F1 12 Tf (Page two text about solar panel efficiency measurements) Tj ET";
        byte[] flatePdf = buildPdf(List.of(s1.getBytes(StandardCharsets.ISO_8859_1),
                s2.getBytes(StandardCharsets.ISO_8859_1)), true, false);
        File good = tempFolder.newFile("flate_multipage.pdf");
        Files.write(good.toPath(), flatePdf);
        List<NormalizedSample> samples = convert(good, new DatasetPreparationContext(0, null));
        assertEquals(1, samples.size());
        String text = samples.get(0).toFullText();
        assertTrue(text.contains("Page one compressed text"));
        assertTrue(text.contains("Page two text"));
        assertEquals("PARTIAL", samples.get(0).getMetadata().get("pdfSupportLevel"));
        assertEquals(Boolean.FALSE, samples.get(0).getMetadata().get("ocrAvailable"));
        assertTrue(samples.get(0).getMetadata().get(CanonicalSampleMetadata.EXTRACTION_WARNINGS).toString()
                .toLowerCase().contains("ocr"));

        // 2) Image-only PDF (valid PDFBox-generated scanned page): unsupported without OCR.
        File scanned = tempFolder.newFile("scanned_image_only.pdf");
        Files.write(scanned.toPath(), PDFFixtures.imageOnlyScanned());
        List<String> logs = new ArrayList<>();
        boolean scannedRejected = false;
        try {
            convert(scanned, new DatasetPreparationContext(0, logs::add));
        } catch (Exception ex) {
            scannedRejected = true;
            logs.add(ex.getMessage());
        }
        assertTrue("image-only PDF must fail explicitly without OCR", scannedRejected);
        assertTrue("diagnostic must state OCR_REQUIRED and page references: " + logs,
                logs.stream().anyMatch(l -> {
                    String low = l.toLowerCase();
                    return low.contains("ocr_required") || low.contains("ocr_required") || low.contains("pagesrequiringocr");
                }));

        // 2b) Mixed PDF (text page + image-only page): text preserved, OCR page diagnosed.
        File mixedFile = tempFolder.newFile("mixed_text_image.pdf");
        Files.write(mixedFile.toPath(), PDFFixtures.mixedTextAndScannedPages());
        List<NormalizedSample> mixedOut = convert(mixedFile,
                new DatasetPreparationContext(0, null));
        assertEquals("mixed PDF with at least one text page must yield a sample", 1, mixedOut.size());
        NormalizedSample mixedSample = mixedOut.get(0);
        assertTrue("text page content must be preserved", mixedSample.toFullText()
                .contains("Mixed PDF text page content preserved"));
        assertEquals(Boolean.TRUE, mixedSample.getMetadata().get("pdfMixedTextAndScannedPages"));
        assertEquals(1, mixedSample.getMetadata().get("pdfTextPages"));
        assertEquals(2, mixedSample.getMetadata().get("pdfPageCount"));
        assertEquals(0.5, (Double) mixedSample.getMetadata().get("pdfPageCoverage"), 0.0001);
        assertTrue("OCR-required page reference missing: " + mixedSample.getMetadata().get("pdfPagesRequiringOcr"),
                String.valueOf(mixedSample.getMetadata().get("pdfPagesRequiringOcr")).contains("2"));
        assertTrue("mixed PDF warning must identify OCR pages: "
                        + mixedSample.getMetadata().get(CanonicalSampleMetadata.EXTRACTION_WARNINGS),
                String.valueOf(mixedSample.getMetadata().get(CanonicalSampleMetadata.EXTRACTION_WARNINGS))
                        .toLowerCase().contains("ocr"));
        assertEquals(Boolean.FALSE, mixedSample.getMetadata().get("ocrAvailable"));

        // 3) Encrypted password-protected PDF: requires configured password, never extracts garbage.
        File encrypted = tempFolder.newFile("encrypted_secret.pdf");
        Files.write(encrypted.toPath(), PDFFixtures.encryptedSecretUserPassword());
        List<String> encLogs = new ArrayList<>();
        boolean encRejected = false;
        try {
            convert(encrypted, new DatasetPreparationContext(0, encLogs::add));
        } catch (Exception ex) {
            encRejected = true;
            encLogs.add(ex.getMessage());
        }
        assertTrue("password-protected PDF must fail explicitly without password", encRejected);
        assertTrue("password/encrypted diagnostic missing: " + encLogs,
                encLogs.stream().anyMatch(l -> {
                    String low = l.toLowerCase();
                    return low.contains("password") || low.contains("encrypted") || low.contains("corrupt");
                }));
        String oldPw = System.getProperty("evolution.dataset.pdf.password");
        try {
            System.setProperty("evolution.dataset.pdf.password", "secret");
            List<NormalizedSample> decrypted = convert(encrypted, new DatasetPreparationContext(0, null));
            assertEquals(1, decrypted.size());
            assertTrue(decrypted.get(0).toFullText().contains("Password protected secret text"));
            assertEquals(Boolean.TRUE, decrypted.get(0).getMetadata().get("pdfEncrypted"));
            assertEquals(Boolean.TRUE, decrypted.get(0).getMetadata().get("pdfPasswordSupplied"));
        } finally {
            if (oldPw == null) System.clearProperty("evolution.dataset.pdf.password");
            else System.setProperty("evolution.dataset.pdf.password", oldPw);
        }

        // 3b) Encrypted PDF with empty user password is readable without configured password.
        File emptyPw = tempFolder.newFile("encrypted_empty_user.pdf");
        Files.write(emptyPw.toPath(), PDFFixtures.encryptedEmptyUserPassword());
        List<NormalizedSample> emptyPwOut = convert(emptyPw, new DatasetPreparationContext(0, null));
        assertEquals(1, emptyPwOut.size());
        assertTrue(emptyPwOut.get(0).toFullText().contains("Encrypted with empty user password text"));
        assertEquals(Boolean.TRUE, emptyPwOut.get(0).getMetadata().get("pdfEncrypted"));

        // 4) Standard PDF hex string with Helvetica single-byte encoding decodes via PDFBox.
        String hex = "BT /F1 12 Tf <48656C6C6F20576F726C64> Tj ET";
        File hexPdf = tempFolder.newFile("hex_strings.pdf");
        Files.write(hexPdf.toPath(), buildPdf(List.of(hex.getBytes(StandardCharsets.ISO_8859_1)), false, false));
        List<NormalizedSample> hexOut = convert(hexPdf, new DatasetPreparationContext(0, null));
        assertEquals(1, hexOut.size());
        assertTrue("PDFBox must decode standard PDF hex text", hexOut.get(0).toFullText().contains("Hello World"));
    }

    // ------------------------------------------------------------------
    // Archive security
    // ------------------------------------------------------------------

    private static byte[] tarHeader(String name, long size, char type) {
        byte[] h = new byte[512];
        put(h, 0, name, 100);
        put(h, 100, "0000644\0", 8);
        put(h, 108, "0000000\0", 8);
        put(h, 116, "0000000\0", 8);
        put(h, 124, String.format("%011o\0", size), 12);
        put(h, 136, String.format("%011o\0", 0L), 12);
        h[156] = (byte) type;
        put(h, 257, "ustar\0", 6);
        put(h, 263, "00", 2);
        for (int i = 148; i < 156; i++) h[i] = ' ';
        long sum = 0;
        for (byte b : h) sum += (b & 0xFF);
        put(h, 148, String.format("%06o\0 ", sum), 8);
        return h;
    }

    private static void put(byte[] target, int off, String s, int len) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        int n = Math.min(b.length, len);
        System.arraycopy(b, 0, target, off, n);
    }

    private static byte[] tarEntry(String name, String content, char type) throws Exception {
        byte[] data = content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8);
        byte[] header = tarHeader(name, data.length, type);
        int padded = (data.length + 511) / 512 * 512;
        byte[] result = new byte[512 + padded];
        System.arraycopy(header, 0, result, 0, 512);
        System.arraycopy(data, 0, result, 512, data.length);
        return result;
    }

    @Test
    public void archiveRejectsTraversalAbsoluteAndSymlinkEntries() throws Exception {
        // ZIP with absolute path and Windows-style traversal entry alongside safe content.
        File zip = tempFolder.newFile("unsafe.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip))) {
            Map<String, String> entries = new LinkedHashMap<>();
            entries.put("safe/ok.txt", "Safe archive document about hydrology and river basins.");
            entries.put("/tmp/evo_abs_escape.txt", "ABSOLUTE_ESCAPE_CONTENT");
            entries.put("..\\..\\evo_win_escape.txt", "WINDOWS_ESCAPE_CONTENT");
            entries.put("sub/../../evo_deep_escape.txt", "DEEP_ESCAPE_CONTENT");
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        List<NormalizedSample> zs = convert(zip, new DatasetPreparationContext(0, null));
        assertEquals(1, zs.size());
        assertTrue(zs.get(0).toFullText().contains("Safe archive document"));
        assertFalse(zs.get(0).toFullText().contains("ESCAPE_CONTENT"));
        assertFalse(new File("/tmp/evo_abs_escape.txt").exists());
        assertFalse(new File(tempFolder.getRoot().getParentFile(), "evo_win_escape.txt").exists());
        assertFalse(new File(tempFolder.getRoot().getParentFile().getParentFile(), "evo_deep_escape.txt").exists());

        // TAR with regular safe entry, traversal entry, symlink entry and hardlink entry.
        // Link entries must never be materialized or followed.
        File tar = tempFolder.newFile("links.tar");
        ByteArrayOutputStream tarBytes = new ByteArrayOutputStream();
        tarBytes.write(tarEntry("docs/notes.txt", "Tar safe text discussing cartography and map projections.", '0'));
        tarBytes.write(tarEntry("../outside.txt", "TAR_TRAVERSAL_CONTENT", '0'));
        byte[] symlink = tarHeader("docs/link_to_passwd", 0, '2');
        put(symlink, 157, "/etc/passwd", 100);
        tarBytes.write(symlink);
        byte[] hardlink = tarHeader("docs/hard_link", 0, '1');
        put(hardlink, 157, "docs/notes.txt", 100);
        tarBytes.write(hardlink);
        // Symlink target content that must not be read
        tarBytes.write(tarEntry("docs/after_links.txt", "Another safe tar document about oceanography and tides.", '0'));
        tarBytes.write(new byte[1024]);
        Files.write(tar.toPath(), tarBytes.toByteArray());
        List<NormalizedSample> ts = convert(tar, new DatasetPreparationContext(0, null));
        assertEquals(2, ts.size());
        assertTrue(ts.stream().anyMatch(s -> s.toFullText().contains("Tar safe text")));
        assertTrue(ts.stream().anyMatch(s -> s.toFullText().contains("Another safe tar")));
        assertFalse(ts.stream().anyMatch(s -> s.toFullText().contains("TAR_TRAVERSAL_CONTENT")));
        assertFalse(ts.stream().anyMatch(s -> s.toFullText().contains("root:x:0:0")));
        assertFalse(new File(tempFolder.getRoot().getParentFile(), "outside.txt").exists());
    }

    @Test
    public void preparationDoesNotIngestOrCacheHashSymlinkEscapes() throws Exception {
        File root = tempFolder.newFolder("prep_root");
        File outside = tempFolder.newFolder("prep_outside");
        File secret = new File(outside, "secret.txt");
        Files.writeString(secret.toPath(), "TOP_SECRET_OUTSIDE_DATA unique marker 994411", StandardCharsets.UTF_8);
        Files.writeString(new File(root, "inside.txt").toPath(),
                "Inside document with unique legitimate content about geology and tectonic plates.", StandardCharsets.UTF_8);
        Path link = new File(root, "escape.txt").toPath();
        try {
            Files.createSymbolicLink(link, secret.toPath());
        } catch (UnsupportedOperationException | java.io.IOException e) {
            return;
        }
        DatasetPreparationService service = new DatasetPreparationService();
        DatasetPreparationResult result = service.prepareDatasets(
                List.of(new DatasetItem(true, root.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_prep_symlink"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertEquals(1, result.getRecordsAccepted());
        assertEquals(1, result.getSamples().size());
        assertFalse(result.getSamples().get(0).toFullText().contains("TOP_SECRET_OUTSIDE_DATA"));
    }

    @Test
    public void multimodalContractsRecordModalityWithoutExtractionClaims() {
        eu.kalafatic.evolution.forge.data.api.MediaAssetReference ref =
                new eu.kalafatic.evolution.forge.data.api.MediaAssetReference(
                        eu.kalafatic.evolution.forge.data.api.MediaModality.IMAGE,
                        "file:///data/page.png", "page:1", null, null, "METADATA_ONLY",
                        Map.of("width", 640, "height", 480));
        Map<String, Object> map = ref.toMetadataMap();
        assertEquals("IMAGE", map.get("modality"));
        assertEquals("METADATA_ONLY", map.get("processingStatus"));
        assertEquals("file:///data/page.png", map.get("sourceUri"));
        assertTrue(map.containsKey("metadata"));
        // Audio/video timing contract keeps start/end offsets instead of fabricating text.
        eu.kalafatic.evolution.forge.data.api.MediaAssetReference audio =
                new eu.kalafatic.evolution.forge.data.api.MediaAssetReference(
                        eu.kalafatic.evolution.forge.data.api.MediaModality.AUDIO,
                        "file:///data/talk.mp3", "segment:3", 1500L, 4200L, "UNSUPPORTED", null);
        Map<String, Object> am = audio.toMetadataMap();
        assertEquals("AUDIO", am.get("modality"));
        assertEquals("UNSUPPORTED", am.get("processingStatus"));
        assertEquals(1500L, am.get("timestampStartMs"));
        assertEquals(4200L, am.get("timestampEndMs"));
    }
}
