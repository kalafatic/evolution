package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetDiskGuard;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Phase 4 bounded-memory large-document and failure/recovery validation. Intended to run
 * under constrained heaps (-Xmx128m/256m/512m) as well as the default test heap.
 */
public class Phase4MemoryAndRecoveryValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void largeSingleTextDocumentIsChunkedExplicitlyAndPreserved() throws Exception {
        File srcDir = tempFolder.newFolder("large_doc_src");
        File big = new File(srcDir, "huge_document.txt");
        long targetBytes = 24L * 1024L * 1024L;
        long written = 0;
        long lineNo = 0;
        String[] bank = {"the", "and", "system", "record", "stream", "quality", "memory", "chunk",
                "data", "index", "archive", "report", "engine", "module", "parser", "format",
                "content", "document", "verify", "checksum", "process", "service", "network", "sample",
                "vector", "matrix", "client", "server", "monitor", "status", "result", "method",
                "design", "structure", "language", "review", "collect", "measure", "schedule", "node",
                "with", "that", "from", "this", "while", "after", "each", "every", "under", "between"};
        java.util.Random rnd = new java.util.Random(20261215L);
        try (BufferedWriter w = Files.newBufferedWriter(big.toPath(), StandardCharsets.UTF_8)) {
            String first = "START-MARKER the system preserves content while streaming bounded chunks ";
            w.write(first);
            written += first.length();
            while (written < targetBytes) {
                lineNo++;
                StringBuilder line = new StringBuilder("line ").append(lineNo).append(' ');
                for (int k = 0; k < 24; k++) {
                    line.append(bank[rnd.nextInt(bank.length)]).append(' ');
                }
                line.append(Long.toHexString(lineNo * 7919L));
                w.write(line.toString());
                written += line.length();
                if (written < targetBytes) {
                    w.write('\n');
                    written++;
                }
            }
            String end = " END-MARKER final segment of the large document.";
            w.write(end);
            written += end.length();
        }
        long fileChars = big.length(); // ASCII content: bytes == chars
        assertTrue("test document must exceed one chunk budget", fileChars > 2_000_000L);

        File outDir = tempFolder.newFolder("large_doc_out");
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, big.getAbsolutePath(), "FILE")), ctx, outDir);
        assertEquals("large document source must prepare successfully", DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertTrue("large document must be split into multiple bounded chunks", result.getRecordsAccepted() > 1);
        File artifactFile = new File(result.getOutputPath());
        assertTrue(artifactFile.isFile());

        // Bounded-memory verification: stream the canonical artifact instead of
        // materializing all 24 MB of chunk text in heap under constrained -Xmx.
        List<long[]> chunkMeta = new ArrayList<>();
        long sumChars = 0;
        int chunkCount = -1;
        boolean firstOk = false, lastOk = false;
        int streamed = 0;
        eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData stream =
                new eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData(
                        artifactFile, "data.jsonl", "val_data.jsonl");
        for (NormalizedSample s : stream) {
            streamed++;
            String text = s.toFullText();
            assertNotNull(text);
            int idx = Integer.parseInt(String.valueOf(s.getMetadata().get("chunkIndex")));
            int count = Integer.parseInt(String.valueOf(s.getMetadata().get("chunkCount")));
            if (chunkCount < 0) chunkCount = count;
            assertEquals("consistent chunk count", chunkCount, count);
            assertTrue("chunk explicitly marked", Boolean.TRUE.equals(s.getMetadata().get("largeDocumentChunking")));
            assertTrue("chunk transformation provenance",
                    String.valueOf(s.getMetadata().get("transformations")).contains("large-document-chunking"));
            long start = Long.parseLong(String.valueOf(s.getMetadata().get("chunkCharStart")));
            long end = Long.parseLong(String.valueOf(s.getMetadata().get("chunkCharEnd")));
            assertEquals("offset span matches chunk content", text.length(), end - start);
            chunkMeta.add(new long[]{idx, start, end, text.length()});
            sumChars += text.length();
            if (start == 0) {
                firstOk = text.startsWith("START-MARKER");
            }
            if (idx == count - 1) {
                lastOk = text.endsWith("END-MARKER final segment of the large document.");
            }
        }
        assertEquals("all chunks preserved without silent truncation", result.getRecordsAccepted(), streamed);
        assertEquals("all chunk metadata entries present", streamed, chunkMeta.size());
        chunkMeta.sort((a, b) -> Long.compare(a[0], b[0]));
        long expectedOffset = 0;
        for (int i = 0; i < chunkMeta.size(); i++) {
            assertEquals("chunk index sequential", i, chunkMeta.get(i)[0]);
            assertEquals("contiguous character offsets", expectedOffset, chunkMeta.get(i)[1]);
            assertEquals("chunk end offset", chunkMeta.get(i)[2], chunkMeta.get(i)[1] + chunkMeta.get(i)[3]);
            expectedOffset = chunkMeta.get(i)[2];
        }
        assertEquals("chunk offsets cover complete source document", fileChars, sumChars);
        assertEquals("complete source span covered", fileChars, expectedOffset);
        assertTrue("first chunk preserves document start", firstOk);
        assertTrue("last chunk preserves document end", lastOk);
        EvoDatasetArtifact artifact = EvoDatasetArtifact.loadMetadataOnly(artifactFile);

        JSONObject diagnostics = artifact.getPreparationDiagnostics();
        JSONObject perf = diagnostics.optJSONObject("performance");
        assertNotNull(perf);
        assertTrue(perf.has("spoolDiskBytes"));
        assertTrue(perf.has("indexDiskBytes"));
        assertTrue(perf.has("tempDiskBytes"));
        assertTrue(perf.has("deduplicationMs"));
        assertTrue(perf.has("partitioningMs"));
        JSONObject runtime = diagnostics.optJSONObject("runtimeMetrics");
        assertNotNull(runtime);
        assertTrue(runtime.optLong("heapMaxBytes") > 0);
        assertTrue(runtime.has("gcCollectionCount"));
        assertTrue(runtime.has("rssBytes"));
        assertNotNull(artifact.getQualificationReport());
    }

    @Test
    public void largeSingleMarkdownAndHtmlDocumentsAreStreamedInChunks() throws Exception {
        File srcDir = tempFolder.newFolder("large_md_html_src");
        File md = new File(srcDir, "huge.md");
        try (BufferedWriter w = Files.newBufferedWriter(md.toPath(), StandardCharsets.UTF_8)) {
            w.write("# Large markdown heading\n\n");
            for (int i = 0; i < 120_000; i++) {
                w.write("- list item " + i + " with markdown content for bounded streaming chunk validation\n");
            }
        }
        assertTrue(md.length() > 1_500_000L);
        File outDir = tempFolder.newFolder("large_md_out");
        DatasetPreparationResult mdResult = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, md.getAbsolutePath(), "FILE")),
                new DatasetPreparationContext(0, null), outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, mdResult.getStatus());
        assertTrue(mdResult.getRecordsAccepted() > 1);
        EvoDatasetArtifact mdArtifact = EvoDatasetArtifact.loadMetadataOnly(new File(mdResult.getOutputPath()));
        JSONObject mdDiag = mdArtifact.getPreparationDiagnostics();
        assertTrue(mdDiag.toString().contains("large-document-chunking"));
        assertEquals(mdResult.getRecordsAccepted(),
                mdArtifact.getReportedTrainSampleCount() + mdArtifact.getReportedValSampleCount());

        File html = new File(srcDir, "huge.html");
        try (BufferedWriter w = Files.newBufferedWriter(html.toPath(), StandardCharsets.UTF_8)) {
            w.write("<html><body>");
            for (int i = 0; i < 60_000; i++) {
                w.write("<p>paragraph " + i + " contains readable structured html text for streaming chunk validation.</p>");
            }
            w.write("</body></html>");
        }
        assertTrue(html.length() > 1_500_000L);
        File htmlOut = tempFolder.newFolder("large_html_out");
        DatasetPreparationResult htmlResult = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, html.getAbsolutePath(), "FILE")),
                new DatasetPreparationContext(0, null), htmlOut);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, htmlResult.getStatus());
        assertTrue("large HTML must emit multiple streamed chunks", htmlResult.getRecordsAccepted() > 1);
        EvoDatasetArtifact htmlArtifact = EvoDatasetArtifact.loadMetadataOnly(new File(htmlResult.getOutputPath()));
        assertTrue(htmlArtifact.getPreparationDiagnostics().toString().contains("large-document-chunking"));
    }

    @Test
    public void officeXmlRtfDocumentsChunkWithExactContentAndProvenance() throws Exception {
        File dir = tempFolder.newFolder("chunk_formats");
        // DOCX with many paragraphs.
        File docx = new File(dir, "chunked.docx");
        StringBuilder docXml = new StringBuilder();
        docXml.append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>");
        docXml.append("<w:p><w:r><w:t>OFFICE-START-MARKER content preservation check.</w:t></w:r></w:p>");
        for (int i = 0; i < 60; i++) {
            docXml.append("<w:p><w:r><w:t>Office paragraph ").append(i)
                    .append(" contains deterministic natural language words for chunk boundary validation.</w:t></w:r></w:p>");
        }
        docXml.append("<w:p><w:r><w:t>OFFICE-END-MARKER final paragraph.</w:t></w:r></w:p>");
        docXml.append("</w:body></w:document>");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(docx), StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("word/document.xml"));
            zos.write(docXml.toString().getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        // RTF with many paragraphs.
        File rtf = new File(dir, "chunked.rtf");
        StringBuilder rtfText = new StringBuilder("{\\rtf1\\ansi\\f0 RTF-START-MARKER content preservation check.\\par ");
        for (int i = 0; i < 60; i++) {
            rtfText.append("Rtf paragraph ").append(i)
                    .append(" contains deterministic natural language words for chunk boundary validation.\\par ");
        }
        rtfText.append("RTF-END-MARKER final paragraph.}");
        Files.writeString(rtf.toPath(), rtfText.toString(), StandardCharsets.ISO_8859_1);
        // XML with many elements.
        File xml = new File(dir, "chunked.xml");
        StringBuilder xmlText = new StringBuilder("<root><item>XML-START-MARKER content preservation check.</item>");
        for (int i = 0; i < 60; i++) {
            xmlText.append("<item>Xml element ").append(i)
                    .append(" contains deterministic natural language words for chunk boundary validation.</item>");
        }
        xmlText.append("<item>XML-END-MARKER final element.</item></root>");
        Files.writeString(xml.toPath(), xmlText.toString(), StandardCharsets.UTF_8);

        String previous = System.getProperty("evolution.dataset.largeDocumentChunkChars");
        try {
            SourceAdapterRegistry registry = SourceAdapterRegistry.createDefaultRegistry();
            for (File doc : List.of(docx, rtf, xml)) {
                String format = doc.getName().substring(doc.getName().lastIndexOf('.') + 1);
                String markerPrefix = format.equals("docx") ? "OFFICE" : format.toUpperCase(Locale.ROOT);
                String startMarker = markerPrefix + "-START-MARKER";
                String endMarker = markerPrefix + "-END-MARKER";
                DatasetItem item = new DatasetItem(true, doc.getAbsolutePath(), "FILE");
                DatasetSourceAdapter adapter = registry.findAdapter(item);
                assertNotNull("adapter missing for " + format, adapter);
                System.setProperty("evolution.dataset.largeDocumentChunkChars", "10000000");
                List<NormalizedSample> unsplit = adapter.convert(item, new DatasetPreparationContext(0, null));
                assertEquals("single unsplit sample expected for " + format, 1, unsplit.size());
                String original = unsplit.get(0).toFullText();
                assertTrue(format + " original must contain start marker",
                        original.contains(startMarker));
                assertTrue(format + " original must contain end marker",
                        original.contains(endMarker));

                System.setProperty("evolution.dataset.largeDocumentChunkChars", "512");
                List<NormalizedSample> chunks = new ArrayList<>();
                assertTrue(format + " adapter must support streaming",
                        adapter instanceof StreamingDatasetSourceAdapter);
                ((StreamingDatasetSourceAdapter) adapter).stream(
                        item, new DatasetPreparationContext(0, null), chunks::add);
                assertTrue(format + " must emit multiple chunks (got " + chunks.size() + ")",
                        chunks.size() > 1);
                int chunkCount = Integer.parseInt(String.valueOf(chunks.get(0).getMetadata().get("chunkCount")));
                assertEquals("chunkCount metadata must match emitted chunks for " + format, chunks.size(), chunkCount);
                StringBuilder reconstructed = new StringBuilder();
                long expectedStart = 0;
                for (int i = 0; i < chunks.size(); i++) {
                    NormalizedSample c = chunks.get(i);
                    assertEquals(format + " chunk index sequential", i,
                            Integer.parseInt(String.valueOf(c.getMetadata().get("chunkIndex"))));
                    assertEquals(format + " chunk marked", Boolean.TRUE,
                            c.getMetadata().get("largeDocumentChunking"));
                    assertEquals(format + " chunk transformation provenance", true,
                            String.valueOf(c.getMetadata().get("transformations")).contains("large-document-chunking"));
                    long start = Long.parseLong(String.valueOf(c.getMetadata().get("chunkCharStart")));
                    long end = Long.parseLong(String.valueOf(c.getMetadata().get("chunkCharEnd")));
                    String text = c.toFullText();
                    assertEquals(format + " offsets contiguous", expectedStart, start);
                    assertEquals(format + " offset span matches chunk text", text.length(), end - start);
                    expectedStart = end;
                    reconstructed.append(text);
                    assertTrue(format + " chunk must not exceed configured budget", text.length() <= 1000);
                }
                assertEquals(format + " concatenated chunks must reproduce complete unsplit content without loss",
                        original.strip(), reconstructed.toString());
                assertTrue(format + " reconstructed content must contain end marker",
                        reconstructed.toString().contains(endMarker));
            }
        } finally {
            if (previous == null) System.clearProperty("evolution.dataset.largeDocumentChunkChars");
            else System.setProperty("evolution.dataset.largeDocumentChunkChars", previous);
        }
    }

    @Test
    public void readOnlyOutputDirectoryFailsExplicitlyAndPreservesPreviousArtifact() throws Exception {
        File srcDir = tempFolder.newFolder("readonly_src");
        for (int i = 0; i < 24; i++) {
            Files.writeString(new File(srcDir, "d" + i + ".txt").toPath(),
                    "Read only output recovery document " + i + " with natural language prose "
                            + "and unique value " + (i * 9176 + 5) + " for the canonical pipeline.",
                    StandardCharsets.UTF_8);
        }
        File outDir = tempFolder.newFolder("readonly_out");
        File target = new File(outDir, "fixed_target.evodata");
        DatasetPreparationContext c1 = new DatasetPreparationContext(0, null);
        c1.setTargetOutputFile(target);
        DatasetPreparationResult r1 = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, srcDir.getAbsolutePath(), "FOLDER")), c1, outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, r1.getStatus());
        assertTrue(target.isFile());
        byte[] previous = Files.readAllBytes(target.toPath());

        try {
            // Change source content so cache-key differs and a real write to the read-only
            // output directory is attempted (cache reuse must not hide the write failure).
            Files.writeString(new File(srcDir, "added_after_cache.txt").toPath(),
                    "New source document added after the cached artifact was built.", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(outDir.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"));
            DatasetPreparationContext c2 = new DatasetPreparationContext(0, null);
            c2.setTargetOutputFile(target);
            DatasetPreparationResult r2 = new DatasetPreparationService().prepareDatasets(
                    List.of(new DatasetItem(true, srcDir.getAbsolutePath(), "FOLDER")), c2, outDir);
            assertEquals(DatasetPreparationResult.Status.FAILED, r2.getStatus());
            assertTrue("failure must be explicit and traceable",
                    !r2.getErrors().isEmpty());
            assertTrue("previous artifact must remain byte-identical",
                    java.util.Arrays.equals(previous, Files.readAllBytes(target.toPath())));
        } finally {
            Files.setPosixFilePermissions(outDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    public void permissionDeniedSourceIsIsolatedWithExplicitError() throws Exception {
        File srcDir = tempFolder.newFolder("permission_denied_src");
        File denied = new File(srcDir, "denied.txt");
        Files.writeString(denied.toPath(),
                "Permission denied source content with natural language words.", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(denied.toPath(), PosixFilePermissions.fromString("---------"));
            File outDir = tempFolder.newFolder("permission_denied_out");
            DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                    List.of(new DatasetItem(true, denied.getAbsolutePath(), "FILE")),
                    new DatasetPreparationContext(0, null), outDir);
            assertEquals(DatasetPreparationResult.Status.FAILED, result.getStatus());
            assertTrue(result.getFailedSources().contains(denied.getAbsolutePath()));
            String errors = String.join(" | ", result.getErrors());
            assertTrue("explicit permission failure expected: " + errors,
                    errors.toLowerCase().contains("denied") || errors.toLowerCase().contains("permission")
                            || errors.toLowerCase().contains("no usable"));
            assertFalse(new File(outDir, "fixed_target.evodata").exists());
        } finally {
            Files.setPosixFilePermissions(denied.toPath(), PosixFilePermissions.fromString("rw-r--r--"));
        }
    }

    @Test
    public void staleTempFilesAreRecoveredAndCorruptOrMissingMetadataArtifactsAreBlocked() throws Exception {
        File srcDir = tempFolder.newFolder("stale_src");
        for (int i = 0; i < 16; i++) {
            Files.writeString(new File(srcDir, "s" + i + ".txt").toPath(),
                    "Stale temporary file recovery document " + i + " has natural language content "
                            + "with unique token " + (i * 31337 + 9) + " for the canonical pipeline.",
                    StandardCharsets.UTF_8);
        }
        File outDir = tempFolder.newFolder("stale_out");
        File target = new File(outDir, "target.evodata");
        File staleTmp = new File(outDir, "target.evodata.tmp");
        Files.writeString(staleTmp.toPath(), "STALE-GARBAGE-TEMP", StandardCharsets.UTF_8);
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setTargetOutputFile(target);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, srcDir.getAbsolutePath(), "FOLDER")), ctx, outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertTrue(target.isFile());
        assertFalse("stale temp file must be replaced/removed", staleTmp.exists());
        EvoDatasetArtifact valid = EvoDatasetArtifact.load(target);
        assertEquals(result.getRecordsAccepted(), valid.getReportedTrainSampleCount() + valid.getReportedValSampleCount());
        byte[] validBytes = Files.readAllBytes(target.toPath());

        // Corrupt payload checksum (metadata unchanged): load diagnostics must report it and
        // Forge admission gate must refuse the artifact.
        File checksumCorrupt = new File(outDir, "checksum_corrupt.evodata");
        corruptZipEntry(target, checksumCorrupt);
        EvoDatasetArtifact bad = EvoDatasetArtifact.loadMetadataOnly(checksumCorrupt);
        assertNotNull(bad);
        assertTrue("checksum corruption must be detected: " + bad.getLoadDiagnostics(),
                bad.getLoadDiagnostics().contains("Integrity verification failed")
                        || "CORRUPTED".equals(String.valueOf(bad.getStatus())));
        assertFalse(eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate
                .evaluate(checksumCorrupt, true).isAdmitted());

        // Completely corrupt bytes.
        File garbage = new File(outDir, "garbage.evodata");
        Files.writeString(garbage.toPath(), "not a zip archive at all", StandardCharsets.UTF_8);
        assertFalse(eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate
                .evaluate(garbage, true).isAdmitted());

        // Missing metadata.json.
        File missingMeta = new File(outDir, "missing_meta.evodata");
        writeZipWithoutMetadata(target, missingMeta);
        EvoDatasetArtifact missing = EvoDatasetArtifact.loadMetadataOnly(missingMeta);
        assertTrue(missing.getLoadDiagnostics().contains("No metadata.json"));
        assertFalse(eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate
                .evaluate(missingMeta, true).isAdmitted());

        // Cancellation during artifact writing preserves previous valid artifact and removes temp.
        File cspool = tempFolder.newFile("cancel_train.jsonl");
        Files.writeString(cspool.toPath(), NormalizedSample.createTextSample(
                "Cancellation test record with enough words for a valid canonical sample.", "cancel-1").toJsonLine()
                + "\n", StandardCharsets.UTF_8);
        File vspool = tempFolder.newFile("cancel_val.jsonl");
        EvoDatasetArtifact cancelled = new EvoDatasetArtifact(target);
        cancelled.setCancellationSupplier(() -> true);
        try {
            cancelled.saveStreamingSpools(cspool, vspool, 1, 0, 1, 0,
                    new DatasetSourceConfig("TEST", "cancel-test"), new DatasetSourceStats());
            fail("expected cancellation exception");
        } catch (CancellationException expected) {
            assertTrue(expected.getMessage().contains("cancelled"));
        }
        assertTrue("previous valid artifact preserved after cancelled write",
                java.util.Arrays.equals(validBytes, Files.readAllBytes(target.toPath())));
        assertFalse("cancelled write must not leave .tmp", new File(target.getAbsolutePath() + ".tmp").exists());

        // Proactive disk-space guard reports explicit exhaustion.
        long usable = DatasetDiskGuard.usableSpace(outDir);
        assertTrue(usable > 0);
        try {
            DatasetDiskGuard.requireUsableSpace(outDir, Long.MAX_VALUE);
            fail("expected insufficient disk space error");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Insufficient disk space"));
        }
    }

    @Test
    public void excessiveInMemoryDocumentFailsExplicitlyInsteadOfOOM() throws Exception {
        String prop = "evolution.dataset.maxInMemoryDocumentBytes";
        String old = System.getProperty(prop);
        File srcDir = tempFolder.newFolder("resource_limit_src");
        File pdf = new File(srcDir, "oversized.pdf");
        Files.writeString(pdf.toPath(), "%PDF-1.4\n" + "x".repeat(128) + "\n%%EOF", StandardCharsets.ISO_8859_1);
        try {
            System.setProperty(prop, "32");
            File outDir = tempFolder.newFolder("resource_limit_out");
            DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                    List.of(new DatasetItem(true, pdf.getAbsolutePath(), "FILE")),
                    new DatasetPreparationContext(0, null), outDir);
            assertEquals(DatasetPreparationResult.Status.FAILED, result.getStatus());
            assertTrue(result.getFailedSources().contains(pdf.getAbsolutePath()));
            String errors = String.join(" | ", result.getErrors());
            assertTrue("explicit resource-limit diagnostic expected: " + errors,
                    errors.contains("safe in-memory extraction limit") || errors.contains("exceeds"));
        } finally {
            if (old == null) System.clearProperty(prop);
            else System.setProperty(prop, old);
        }
    }

    private static void corruptZipEntry(File source, File target) throws Exception {
        try (ZipInputStream zis = new ZipInputStream(new java.io.FileInputStream(source), StandardCharsets.UTF_8);
             ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(target), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                byte[] bytes = zis.readAllBytes();
                if ("data.jsonl".equals(e.getName())) {
                    String s = new String(bytes, StandardCharsets.UTF_8);
                    s = s.replaceFirst("\"text\":\"", "\"text\":\"CORRUPTED-");
                    bytes = s.getBytes(StandardCharsets.UTF_8);
                }
                ZipEntry out = new ZipEntry(e.getName());
                zos.putNextEntry(out);
                zos.write(bytes);
                zos.closeEntry();
            }
        }
    }

    private static void writeZipWithoutMetadata(File source, File target) throws Exception {
        try (ZipInputStream zis = new ZipInputStream(new java.io.FileInputStream(source), StandardCharsets.UTF_8);
             ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(target), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if ("metadata.json".equals(e.getName())) continue;
                ZipEntry out = new ZipEntry(e.getName());
                zos.putNextEntry(out);
                zos.write(zis.readAllBytes());
                zos.closeEntry();
            }
        }
    }
}
