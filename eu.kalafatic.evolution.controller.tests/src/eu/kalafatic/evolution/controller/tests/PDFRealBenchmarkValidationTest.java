package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.source.adapters.PDFAdapter;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * PDF diagnostics and real-world PDF benchmark using the PDFBox-backed adapter. The
 * benchmark reports actual success/meaningful-text/unicode/page-coverage/unsupported
 * metrics and never claims universal PDF support or OCR.
 */
public class PDFRealBenchmarkValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static byte[] buildPdf(List<byte[]> streams) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        out.write("%PDF-1.7\n".getBytes(StandardCharsets.ISO_8859_1));
        int objectCount = 2 + streams.size() * 2;
        offsets.add(out.size());
        out.write("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
        offsets.add(out.size());
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < streams.size(); i++) { if (i > 0) kids.append(' '); kids.append(3 + i * 2).append(" 0 R"); }
        out.write(("2 0 obj\n<< /Type /Pages /Kids [" + kids + "] /Count " + streams.size() + " >>\nendobj\n").getBytes(StandardCharsets.ISO_8859_1));
        for (int i = 0; i < streams.size(); i++) {
            int pageObj = 3 + i * 2, contentObj = 4 + i * 2;
            offsets.add(out.size());
            out.write((pageObj + " 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                    + "/Resources << /Font << /F1 << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> >> >> "
                    + "/Contents " + contentObj + " 0 R >>\nendobj\n").getBytes(StandardCharsets.ISO_8859_1));
            byte[] stream = streams.get(i);
            offsets.add(out.size());
            out.write((contentObj + " 0 obj\n<< /Length " + stream.length + " >>\nstream\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(stream);
            out.write("\nendstream\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        offsets.add(out.size());
        out.write("90 0 obj\n<< /Type /Font /Subtype /Type0 /Encoding /Identity-H /ToUnicode 91 0 R >>\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
        offsets.add(out.size());
        out.write("91 0 obj\n<< /Length 0 >>\nstream\nendstream\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
        int xrefPos = out.size();
        StringBuilder xref = new StringBuilder();
        xref.append("xref\n0 ").append(objectCount + 3).append("\n0000000000 65535 f \n");
        for (int i = 0; i < offsets.size(); i++) xref.append(String.format("%010d 00000 n \n", offsets.get(i)));
        String trailer = "trailer\n<< /Size " + (objectCount + 3) + " /Root 1 0 R >>\nstartxref\n" + xrefPos + "\n%%EOF\n";
        out.write(xref.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(trailer.getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    @Test
    public void pdfDiagnosticsExposeCapabilitiesAndBoundariesWithoutOcrClaims() throws Exception {
        File dir = tempFolder.newFolder("pdf_diag");
        File cid = new File(dir, "cid_tounicode.pdf");
        String body = "BT /F1 12 Tf (Literal text before CID font) Tj ET";
        Files.write(cid.toPath(), buildPdf(List.of(body.getBytes(StandardCharsets.ISO_8859_1))));
        PDFAdapter adapter = new PDFAdapter();
        List<String> logs = new ArrayList<>();
        List<NormalizedSample> out = adapter.convert(new DatasetItem(true, cid.getAbsolutePath(), "FILE"),
                new DatasetPreparationContext(0, logs::add));
        assertEquals(1, out.size());
        NormalizedSample s = out.get(0);
        assertEquals("PARTIAL", s.getMetadata().get("pdfSupportLevel"));
        assertEquals(Boolean.FALSE, s.getMetadata().get("ocrAvailable"));
        assertEquals(Boolean.TRUE, s.getMetadata().get("pdfCIDFontsDetected"));
        assertEquals(Boolean.TRUE, s.getMetadata().get("pdfToUnicodeMapsDetected"));
        assertEquals(Boolean.FALSE, s.getMetadata().get("pdfTablesReconstructed"));
        assertTrue(String.valueOf(s.getMetadata().get("pdfReadingOrder")).contains("pdfbox"));
        assertTrue(String.valueOf(s.getMetadata().get("pdfUnsupportedFeatures")).contains("OCR"));
        assertTrue("PDFBox must decode literal text", s.toFullText().contains("Literal text before CID font"));
        assertFalse("no OCR claim", String.valueOf(s.getMetadata().get("pdfExtractionMethod"))
                .toLowerCase(Locale.ROOT).contains("ocr"));
    }

    @Test
    public void realPdfBenchmarkReportsActualPdfBoxMetrics() throws Exception {
        File root = new File("/home/petr/Servers");
        Assume.assumeTrue("local PDF benchmark directory unavailable", root.isDirectory());
        List<File> pdfs = new ArrayList<>();
        try (Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
            walk.filter(p -> Files.isRegularFile(p))
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf"))
                    .sorted().limit(100).forEach(p -> pdfs.add(p.toFile()));
        }
        Assume.assumeFalse("no local PDF files found", pdfs.isEmpty());

        PDFAdapter adapter = new PDFAdapter();
        int anyText = 0, meaningful = 0, unicode = 0, partialMeta = 0, unsupported = 0, unexpectedExceptions = 0;
        int encrypted = 0, embeddedFonts = 0, compressedObjStm = 0, toUnicode = 0, cidFonts = 0;
        int pagesRequiringOcrDocs = 0, pageErrorDocs = 0, mixedDocs = 0;
        long totalChars = 0;
        long pagesTotal = 0, textPagesTotal = 0;
        int chunksTotal = 0;
        List<String> failureDiagnostics = new ArrayList<>();
        for (File pdf : pdfs) {
            List<String> logs = new ArrayList<>();
            try {
                List<NormalizedSample> out = adapter.convert(
                        new DatasetItem(true, pdf.getAbsolutePath(), "FILE"),
                        new DatasetPreparationContext(0, logs::add));
                if (out.isEmpty()) {
                    unsupported++;
                    failureDiagnostics.add(pdf.getName() + ": empty output (explicit failure expected)");
                    continue;
                }
                chunksTotal += out.size();
                long chars = 0;
                boolean anyUnicode = false;
                boolean anyPartial = false;
                NormalizedSample first = out.get(0);
                for (NormalizedSample s : out) {
                    String text = s.toFullText();
                    chars += text == null ? 0 : text.length();
                    if (text != null && text.codePoints().anyMatch(cp -> cp > 0x7F)) anyUnicode = true;
                    if ("PARTIAL".equals(s.getMetadata().get("pdfSupportLevel"))) anyPartial = true;
                }
                totalChars += chars;
                if (chars > 0) anyText++;
                if (chars >= 200) meaningful++;
                if (anyUnicode) unicode++;
                if (anyPartial) partialMeta++;
                Object pc = first.getMetadata().get("pdfPageCount");
                if (pc instanceof Number n) {
                    pagesTotal += n.intValue();
                    Object tp = first.getMetadata().get("pdfTextPages");
                    if (tp instanceof Number tn) textPagesTotal += tn.intValue();
                }
                if (first.getMetadata().get("pdfEncrypted") == Boolean.TRUE) encrypted++;
                if (first.getMetadata().get("pdfEmbeddedFontsDetected") == Boolean.TRUE) embeddedFonts++;
                if (first.getMetadata().get("pdfCompressedObjectStreamsDetected") == Boolean.TRUE) compressedObjStm++;
                if (first.getMetadata().get("pdfToUnicodeMapsDetected") == Boolean.TRUE) toUnicode++;
                if (first.getMetadata().get("pdfCIDFontsDetected") == Boolean.TRUE) cidFonts++;
                if (first.getMetadata().get("pdfMixedTextAndScannedPages") == Boolean.TRUE) mixedDocs++;
                Object ocr = first.getMetadata().get("pdfPagesRequiringOcr");
                if (ocr != null && ocr.toString().length() > 2) pagesRequiringOcrDocs++;
                Object errs = first.getMetadata().get("pdfPageErrors");
                if (errs != null && errs.toString().length() > 2) pageErrorDocs++;
                if (chars == 0) failureDiagnostics.add(pdf.getName() + ": empty extracted text");
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                if (msg.startsWith("PDFAdapter:") || ex.getClass().getSimpleName().equals("ResourceLimitException")) {
                    unsupported++;
                    failureDiagnostics.add(pdf.getName() + ": " + msg);
                } else {
                    unexpectedExceptions++;
                    failureDiagnostics.add(pdf.getName() + ": UNEXPECTED " + ex.getClass().getSimpleName() + ": " + msg);
                }
            }
        }
        int total = pdfs.size();
        double pageCoverage = pagesTotal == 0 ? 0.0 : (double) textPagesTotal / pagesTotal;
        System.out.printf(Locale.ROOT,
                "[PDF-BENCHMARK] total=%d anyText=%d (%.1f%%) meaningful>=200chars=%d (%.1f%%) unicode=%d partialMetadata=%d unsupported=%d unexpectedExceptions=%d totalChars=%d avgChars=%.1f chunks=%d pages=%d textPages=%d pageCoverage=%.4f encrypted=%d embeddedFonts=%d compressedObjStm=%d toUnicode=%d cidFonts=%d docsWithOcrPages=%d docsWithPageErrors=%d mixedDocs=%d readingOrder=pdfbox-position-sorted tableReconstruction=false ocr=false failureDiagnostics=%d%n",
                total, anyText, total == 0 ? 0.0 : 100.0 * anyText / total, meaningful,
                total == 0 ? 0.0 : 100.0 * meaningful / total, unicode, partialMeta, unsupported,
                unexpectedExceptions, totalChars, total == 0 ? 0.0 : (double) totalChars / total, chunksTotal,
                pagesTotal, textPagesTotal, pageCoverage, encrypted, embeddedFonts, compressedObjStm,
                toUnicode, cidFonts, pagesRequiringOcrDocs, pageErrorDocs, mixedDocs, failureDiagnostics.size());
        for (String d : failureDiagnostics) System.out.println("[PDF-BENCHMARK] diagnostic: " + d);
        assertEquals("PDF adapter must not crash on real PDFs", 0, unexpectedExceptions);
        assertTrue("every PDF must be explicitly extracted or explicitly rejected as unsupported",
                anyText + unsupported == total);
    }
}
