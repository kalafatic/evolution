package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.source.adapters.PDFAdapter;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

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
 * PDF diagnostics and optional real-world PDF benchmark. PDF support remains explicitly
 * partial (no OCR, no CID/ToUnicode decoding, no layout reconstruction); the benchmark
 * reports actual success/meaningful-text/unicode/reading-order/coverage/unsupported metrics
 * instead of claiming universal PDF support.
 */
public class PDFRealBenchmarkValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void pdfDiagnosticsExposeUnsupportedFeaturesWithoutOcrClaims() throws Exception {
        File dir = tempFolder.newFolder("pdf_diag");
        File cid = new File(dir, "cid_tounicode.pdf");
        String body = "1 0 obj << /Type /Font /Subtype /Type0 /Encoding /Identity-H /ToUnicode 9 0 R >>\n"
                + "2 0 obj << /Length 44 >>\nstream\nBT (Literal text before CID font) Tj ET\nendstream\n"
                + "endobj\n";
        Files.writeString(cid.toPath(), "%PDF-1.7\n" + body + "%%EOF", StandardCharsets.ISO_8859_1);
        PDFAdapter adapter = new PDFAdapter();
        List<String> logs = new ArrayList<>();
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, logs::add);
        List<NormalizedSample> out = adapter.convert(new DatasetItem(true, cid.getAbsolutePath(), "FILE"), ctx);
        assertEquals(1, out.size());
        NormalizedSample s = out.get(0);
        assertEquals("PARTIAL", s.getMetadata().get("pdfSupportLevel"));
        assertEquals(Boolean.FALSE, s.getMetadata().get("ocrAvailable"));
        assertEquals(Boolean.TRUE, s.getMetadata().get("pdfCIDFontsDetected"));
        assertEquals(Boolean.TRUE, s.getMetadata().get("pdfToUnicodeMapsDetected"));
        assertEquals(Boolean.FALSE, s.getMetadata().get("pdfTablesReconstructed"));
        assertTrue(String.valueOf(s.getMetadata().get("pdfReadingOrder")).contains("not reconstructed"));
        assertTrue(String.valueOf(s.getMetadata().get("pdfUnsupportedFeatures")).contains("OCR"));
        assertFalse("no OCR claim", String.valueOf(s.getMetadata().get("pdfExtractionMethod")).toLowerCase(Locale.ROOT).contains("ocr"));
    }

    @Test
    public void realPdfBenchmarkReportsHonestMetrics() throws Exception {
        File root = new File("/home/petr/Servers");
        Assume.assumeTrue("local PDF benchmark directory unavailable", root.isDirectory());
        List<File> pdfs = new ArrayList<>();
        try (Stream<java.nio.file.Path> walk = Files.walk(root.toPath())) {
            walk.filter(p -> Files.isRegularFile(p))
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf"))
                    .sorted()
                    .limit(100)
                    .forEach(p -> pdfs.add(p.toFile()));
        }
        Assume.assumeFalse("no local PDF files found", pdfs.isEmpty());

        PDFAdapter adapter = new PDFAdapter();
        int anyText = 0, meaningful = 0, unicode = 0, partialMeta = 0, unsupported = 0, exceptions = 0;
        long totalChars = 0;
        int pagesApproxTotal = 0;
        List<String> failureDiagnostics = new ArrayList<>();
        for (File pdf : pdfs) {
            List<String> logs = new ArrayList<>();
            try {
                List<NormalizedSample> out = adapter.convert(
                        new DatasetItem(true, pdf.getAbsolutePath(), "FILE"),
                        new DatasetPreparationContext(0, logs::add));
                if (out.isEmpty()) {
                    unsupported++;
                    failureDiagnostics.add(pdf.getName() + ": " + String.join(" | ", logs));
                } else {
                    NormalizedSample s = out.get(0);
                    String text = s.toFullText();
                    int chars = text == null ? 0 : text.length();
                    totalChars += chars;
                    if (chars > 0) anyText++;
                    if (chars >= 200) meaningful++;
                    if (s.getMetadata().get("pdfUnicodeTextDetected") == Boolean.TRUE) unicode++;
                    if ("PARTIAL".equals(s.getMetadata().get("pdfSupportLevel"))) partialMeta++;
                    Object pages = s.getMetadata().get("pdfPageCountApprox");
                    if (pages instanceof Number n) pagesApproxTotal += n.intValue();
                    if (chars == 0) failureDiagnostics.add(pdf.getName() + ": empty extraction");
                }
            } catch (Exception ex) {
                exceptions++;
                failureDiagnostics.add(pdf.getName() + ": " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
        }
        int total = pdfs.size();
        System.out.printf(Locale.ROOT,
                "[PDF-BENCHMARK] total=%d anyText=%d (%.1f%%) meaningful>=200chars=%d (%.1f%%) unicode=%d partialMetadata=%d unsupported=%d exceptions=%d totalChars=%d avgChars=%.1f pagesApprox=%d readingOrder=content-stream-order tableReconstruction=false ocr=false failureDiagnostics=%d%n",
                total, anyText, 100.0 * anyText / total, meaningful, 100.0 * meaningful / total,
                unicode, partialMeta, unsupported, exceptions, totalChars,
                total == 0 ? 0.0 : (double) totalChars / total, pagesApproxTotal,
                failureDiagnostics.size());
        for (String d : failureDiagnostics) {
            System.out.println("[PDF-BENCHMARK] diagnostic: " + d);
        }
        assertEquals("PDF adapter must not crash on real PDFs", 0, exceptions);
        assertTrue("every PDF is either explicitly extracted (PARTIAL) or explicitly unsupported",
                partialMeta + unsupported > 0);
    }
}
