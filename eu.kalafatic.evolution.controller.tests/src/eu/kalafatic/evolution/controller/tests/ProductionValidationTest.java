package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 bounded-memory production validation. Runs progressively larger datasets
 * (small, medium, large individual documents, large JSONL/CSV, repeated corpora, mixed
 * archives) and records peak heap/RSS/temp-disk usage, stage timings and counts. Designed to
 * also run under a constrained JVM heap (-DextraJvmArgs=-Xmx...).
 */
public class ProductionValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class Sampler implements AutoCloseable {
        final MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        final Thread thread;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicReference<Path> workDir = new AtomicReference<>();
        volatile long peakHeapUsed;
        volatile long peakRss;
        volatile long peakTempDisk;

        Sampler() {
            thread = new Thread(() -> {
                while (running.get()) {
                    try {
                        MemoryUsage u = mem.getHeapMemoryUsage();
                        if (u.getUsed() > peakHeapUsed) peakHeapUsed = u.getUsed();
                        long rss = readRss();
                        if (rss > peakRss) peakRss = rss;
                        Path dir = workDir.get();
                        if (dir != null) {
                            long d = directoryBytes(dir);
                            if (d > peakTempDisk) peakTempDisk = d;
                        }
                    } catch (Throwable ignored) {}
                    try { Thread.sleep(15); } catch (InterruptedException e) { return; }
                }
            }, "production-validation-sampler");
            thread.setDaemon(true);
            thread.start();
        }

        @Override
        public void close() {
            running.set(false);
            thread.interrupt();
            try { thread.join(2000); } catch (InterruptedException ignored) {}
        }
    }

    private static long readRss() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) return Long.parseLong(parts[1]) * 1024L;
                }
            }
        } catch (Exception ignored) {}
        return 0L;
    }

    private static long directoryBytes(Path root) {
        if (root == null || !Files.exists(root)) return 0L;
        final long[] total = new long[]{0L};
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.forEach(p -> {
                try {
                    if (Files.isRegularFile(p)) total[0] += Files.size(p);
                } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
        return total[0];
    }

    private static final class MeasuredResult {
        DatasetPreparationResult result;
        JSONObject diagnostics;
        JSONObject performance;
        long peakHeap, peakRss, peakTempDisk, corpusBytes;
        Path workDir;
        boolean tempCleaned;
        List<String> logs;
    }

    private MeasuredResult prepareMeasured(String name, List<DatasetItem> items, DatasetPreparationContext ctx,
                                           File outDir, long corpusBytes) throws Exception {
        List<String> logs = Collections.synchronizedList(new ArrayList<>());
        MeasuredResult mr = new MeasuredResult();
        mr.logs = logs;
        mr.corpusBytes = corpusBytes;
        try (Sampler sampler = new Sampler()) {
            ctx.setLogger(msg -> {
                logs.add(msg);
                String marker = "[FORGE-TEMP] workDir=";
                int idx = msg.indexOf(marker);
                if (idx >= 0) {
                    String pathStr = msg.substring(idx + marker.length()).trim();
                    if (!pathStr.isEmpty() && !pathStr.contains(" ")) {
                        Path p = Path.of(pathStr);
                        sampler.workDir.set(p);
                    }
                }
            });
            DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(items, ctx, outDir);
            mr.result = result;
            mr.peakHeap = sampler.peakHeapUsed;
            mr.peakRss = sampler.peakRss;
            mr.peakTempDisk = sampler.peakTempDisk;
            mr.workDir = sampler.workDir.get();
        }
        mr.tempCleaned = mr.workDir != null && !Files.exists(mr.workDir);
        if (mr.result.getArtifact() != null) {
            mr.diagnostics = mr.result.getArtifact().getPreparationDiagnostics();
            if (mr.diagnostics != null) mr.performance = mr.diagnostics.optJSONObject("performance");
        }
        JSONObject perf = mr.performance != null ? mr.performance : new JSONObject();
        System.out.printf(Locale.ROOT,
                "[PROD-VALIDATION] name=%s maxHeapMB=%.1f corpusMB=%.2f records=%d accepted=%d rejected=%d duplicates=%d train=%d val=%d "
                        + "staged=%d peakHeapUsedMB=%.1f peakRssMB=%.1f peakTempDiskMB=%.1f tempDiskReportedMB=%.1f "
                        + "stagingMs=%s parsingMs=%s qualityMs=%s dedupMs=%s partitionMs=%s spoolWriteMs=%s artifactWriteMs=%s totalMs=%s "
                        + "throughputRecS=%.1f tempCleaned=%s status=%s%n",
                name, Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0), corpusBytes / (1024.0 * 1024.0),
                mr.result.getRecordsRead(), mr.result.getRecordsAccepted(), mr.result.getRecordsRejected(),
                mr.result.getDuplicateCount(), mr.result.getTrainSamplesCount(), mr.result.getValSamplesCount(),
                perf.optLong("stagedRecords", -1),
                mr.peakHeap / (1024.0 * 1024.0), mr.peakRss / (1024.0 * 1024.0),
                mr.peakTempDisk / (1024.0 * 1024.0), perf.optLong("tempDiskBytes", -1) / (1024.0 * 1024.0),
                perf.opt("stagingMs"), perf.opt("parsingMs"), perf.opt("qualityMs"), perf.opt("deduplicationMs"),
                perf.opt("partitioningMs"), perf.opt("spoolWriteMs"), perf.opt("artifactWriteMs"), perf.opt("totalMs"),
                perf.optDouble("throughputRecordsPerSecond", 0.0), mr.tempCleaned, mr.result.getStatus());
        return mr;
    }

    private void assertCommonInvariants(MeasuredResult mr, String name) {
        assertNotNull(name + " result", mr.result);
        assertEquals(name + " preparation must succeed", DatasetPreparationResult.Status.SUCCESS, mr.result.getStatus());
        assertNotNull(name + " artifact", mr.result.getArtifact());
        assertNotNull(name + " diagnostics", mr.diagnostics);
        assertNotNull(name + " performance diagnostics", mr.performance);
        assertTrue(name + " artifact must be produced", new File(mr.result.getOutputPath()).isFile());
        assertEquals(name + " accounting invariant: read == accepted + rejected + duplicates",
                mr.result.getRecordsRead(),
                mr.result.getRecordsAccepted() + mr.result.getRecordsRejected() + mr.result.getDuplicateCount());
        long staged = mr.performance.getLong("stagedRecords");
        assertEquals(name + " staged records must equal merged recordsRead", mr.result.getRecordsRead(), staged);
        assertTrue(name + " temp cleanup log missing", mr.logs.stream().anyMatch(l -> l.contains("[FORGE-TEMP] cleanup") && l.contains("CLEANED")));
        assertTrue(name + " temp work directory must be removed: " + mr.workDir, mr.workDir == null || !Files.exists(mr.workDir));
        assertTrue(name + " artifactWriteMs must be measured", mr.performance.optDouble("artifactWriteMs", -1) >= 0);
        assertTrue(name + " stagingMs must be measured", mr.performance.optDouble("stagingMs", -1) >= 0);
        assertTrue(name + " parsingMs must be measured", mr.performance.optDouble("parsingMs", -1) >= 0);
        assertTrue(name + " qualityMs must be measured", mr.performance.optDouble("qualityMs", -1) >= 0);
        assertTrue(name + " deduplicationMs must be measured", mr.performance.optDouble("deduplicationMs", -1) >= 0);
        assertTrue(name + " partitioningMs must be measured", mr.performance.optDouble("partitioningMs", -1) >= 0);
        assertTrue(name + " spoolWriteMs must be measured", mr.performance.optDouble("spoolWriteMs", -1) >= 0);
        JSONObject leakage = mr.diagnostics.optJSONObject("leakageReport");
        assertNotNull(name + " leakage report missing", leakage);
        assertTrue(name + " leakage report must be verified", leakage.optBoolean("verified", false));
        assertEquals(name + " cross partition group overlap", 0,
                leakage.optJSONObject("verification").optLong("crossPartitionGroupOverlap", -1));
        EvoDatasetArtifact artifact = mr.result.getArtifact();
        assertTrue(name + " artifact must remain lazily backed by disk spools after preparation", artifact.isLazySamplesPending());
        assertFalse(name + " samples must not be materialized in heap by preparation", artifact.hasMaterializedSamples());
        assertEquals(name + " reported train count", mr.result.getTrainSamplesCount(), artifact.getReportedTrainSampleCount());
        assertEquals(name + " reported val count", mr.result.getValSamplesCount(), artifact.getReportedValSampleCount());
    }

    private static String uniqueDoc(int id, int targetWords) {
        StringBuilder sb = new StringBuilder(targetWords * 12);
        sb.append("Document ").append(id).append(" unique corpus marker ").append(id * 7919L).append(' ');
        int j = 0;
        while (countWords(sb) < targetWords) {
            sb.append("token").append(id).append('x').append(j).append(' ');
            j++;
        }
        return sb.toString();
    }

    private static int countWords(CharSequence s) {
        int count = 0;
        boolean in = false;
        for (int i = 0; i < s.length(); i++) {
            boolean ws = Character.isWhitespace(s.charAt(i));
            if (!ws && !in) { count++; in = true; }
            else if (ws) in = false;
        }
        return count;
    }

    private static long writeZip(File target, java.util.Map<String, String> entries) throws Exception {
        long bytes = 0;
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(target), StandardCharsets.UTF_8)) {
            for (java.util.Map.Entry<String, String> e : entries.entrySet()) {
                byte[] data = e.getValue().getBytes(StandardCharsets.UTF_8);
                ZipEntry ze = new ZipEntry(e.getKey());
                zos.putNextEntry(ze);
                zos.write(data);
                zos.closeEntry();
                bytes += data.length;
            }
        }
        return bytes;
    }

    @Test
    public void mixedFormatArchiveValidation() throws Exception {
        File archive = tempFolder.newFile("mixed_formats.zip");
        StringBuilder csv = new StringBuilder("id,text\n");
        for (int i = 0; i < 200; i++) csv.append("c").append(i).append(",\"Archive CSV row ").append(i).append(" unique tokens alpha").append(i).append("\"\n");
        StringBuilder jsonl = new StringBuilder();
        for (int i = 0; i < 100; i++) jsonl.append("{\"id\":\"j").append(i).append("\",\"text\":\"Archive JSONL row ").append(i).append(" unique content beta").append(i).append("\"}\n");
        java.util.Map<String, String> entries = new java.util.LinkedHashMap<>();
        entries.put("data/table.csv", csv.toString());
        entries.put("data/records.jsonl", jsonl.toString());
        entries.put("docs/page.html", "<html><body><h1>Archive HTML</h1><p>Unicode café naïve archive content.</p></body></html>");
        entries.put("docs/guide.md", "# Archive Markdown\n\nMarkdown body inside a mixed-format archive.");
        entries.put("notes.txt", "Plain text entry inside mixed-format archive with unique content.");
        long bytes = writeZip(archive, entries);
        MeasuredResult mr = prepareMeasured("mixed-archive",
                List.of(new DatasetItem(true, archive.getAbsolutePath(), "FILE")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_mixed_archive"), bytes);
        assertCommonInvariants(mr, "mixed-archive");
        assertTrue("all archive records must be accepted", mr.result.getRecordsAccepted() >= 300);
        assertEquals(303, mr.result.getRecordsAccepted());
        assertEquals(303, mr.result.getRecordsRead());
    }

    @Test
    public void smallAndMediumMixedSourcesWithStageMetrics() throws Exception {
        // Small dataset: multiple TXT source files.
        File smallDir = tempFolder.newFolder("small_txt");
        long smallBytes = 0;
        List<DatasetItem> smallItems = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            File f = new File(smallDir, String.format("doc_%02d.txt", i));
            String text = "Small production validation document " + i + " with unique content words alpha beta gamma "
                    + "and additional meaningful sentences for quality screening and metadata extraction " + (i * 31) + ".";
            Files.writeString(f.toPath(), text, StandardCharsets.UTF_8);
            smallBytes += Files.size(f.toPath());
            smallItems.add(new DatasetItem(true, f.getAbsolutePath(), "FILE"));
        }
        MeasuredResult small = prepareMeasured("small-txt", smallItems,
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_small"), smallBytes);
        assertCommonInvariants(small, "small-txt");
        assertEquals(12, small.result.getRecordsAccepted());

        // Medium heterogeneous dataset: large CSV + JSONL + markdown/html files in one folder.
        File medium = tempFolder.newFolder("medium_mixed");
        long mediumBytes = 0;
        File csv = new File(medium, "records.csv");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(csv), StandardCharsets.UTF_8))) {
            w.write("id,text\n");
            for (int i = 0; i < 1500; i++) {
                w.write("c" + i + ",\"CSV row " + i + " unique record content tokens alpha beta gamma delta value " + (i * 17) + "\"\n");
            }
        }
        mediumBytes += Files.size(csv.toPath());
        File jsonl = new File(medium, "records.jsonl");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(jsonl), StandardCharsets.UTF_8))) {
            for (int i = 0; i < 1500; i++) {
                w.write("{\"id\":\"j" + i + "\",\"text\":\"JSONL row " + i + " unique record content tokens omega sigma tau value " + (i * 23) + "\"}\n");
            }
        }
        mediumBytes += Files.size(jsonl.toPath());
        for (int i = 0; i < 20; i++) {
            File md = new File(medium, String.format("note_%02d.md", i));
            Files.writeString(md.toPath(), "# Note " + i + "\n\nParagraph with Unicode café naïve " + i + " and distinct content.\n",
                    StandardCharsets.UTF_8);
            mediumBytes += Files.size(md.toPath());
        }
        MeasuredResult med = prepareMeasured("medium-mixed",
                List.of(new DatasetItem(true, medium.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_medium"), mediumBytes);
        assertCommonInvariants(med, "medium-mixed");
        assertTrue(med.result.getRecordsAccepted() >= 3000);
        assertTrue(med.result.getRecordsRead() == 3020);
        assertEquals(3020, med.result.getRecordsAccepted());
        // Lazy streaming verification: count via canonical stream without materializing artifact lists.
        int streamedCount = 0;
        for (Object ignored : new StreamingNormalizedData(new File(med.result.getOutputPath()), "data.jsonl", "val_data.jsonl")) {
            streamedCount++;
        }
        assertEquals(3020, streamedCount);
        assertTrue("streaming verification must not materialize artifact samples",
                med.result.getArtifact().isLazySamplesPending());
    }

    @Test
    public void largeIndividualDocumentsUnderBoundedMemory() throws Exception {
        long largeBytes = Long.getLong("evolution.validation.largeBytes", 6L * 1024 * 1024);
        int docChars = 32 * 1024;
        int docCount = (int) Math.max(8, largeBytes / docChars);
        File file = tempFolder.newFile("large_docs.jsonl");
        long bytes = 0;
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8), 64 * 1024)) {
            for (int i = 0; i < docCount; i++) {
                StringBuilder text = new StringBuilder(docChars + 128);
                text.append("largedocument").append(i).append(" uniquemarker").append(i * 104729L).append(' ');
                int seg = 0;
                while (text.length() < docChars) {
                    // Every token is document-specific, so SimHash sees genuinely distinct documents.
                    text.append('d').append(i).append('s').append(seg).append('t')
                            .append((seg * 7919 + i * 104729) % 1000003).append(' ');
                    seg++;
                }
                JSONObject obj = new JSONObject();
                obj.put("id", "large-" + i);
                obj.put("text", text.toString());
                String line = obj.toString();
                w.write(line);
                w.write('\n');
                bytes += line.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        MeasuredResult mr = prepareMeasured("large-individual-docs",
                List.of(new DatasetItem(true, file.getAbsolutePath(), "FILE")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_large"), bytes);
        assertCommonInvariants(mr, "large-individual-docs");
        assertEquals(docCount, mr.result.getRecordsAccepted());
        assertEquals(docCount, mr.result.getRecordsRead());
        // Verify canonical archive by streaming (without loading all samples into heap).
        File artifactFile = new File(mr.result.getOutputPath());
        int streamed = 0;
        for (Object ignored : new StreamingNormalizedData(artifactFile, "data.jsonl", "val_data.jsonl")) {
            streamed++;
        }
        assertEquals(docCount, streamed);
        assertTrue(mr.result.getArtifact().isLazySamplesPending());
        assertFalse(mr.result.getArtifact().hasMaterializedSamples());
    }

    @Test
    public void largeJsonlAndCsvInputs() throws Exception {
        File dir = tempFolder.newFolder("large_jsonl_csv");
        long bytes = 0;
        int rows = Integer.getInteger("evolution.validation.jsonlCsvRows", 12000);
        File csv = new File(dir, "big.csv");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(csv), StandardCharsets.UTF_8), 64 * 1024)) {
            w.write("id,text\n");
            for (int i = 0; i < rows; i++) {
                String line = "r" + i + ",\"CSV bulk record " + i + " unique tokens alpha" + i + " beta" + i + " gamma" + i + "\"\n";
                w.write(line);
                bytes += line.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        File jsonl = new File(dir, "big.jsonl");
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(jsonl), StandardCharsets.UTF_8), 64 * 1024)) {
            for (int i = 0; i < rows; i++) {
                String line = "{\"id\":\"j" + i + "\",\"text\":\"JSONL bulk record " + i + " unique tokens delta" + i + " epsilon" + i + " zeta" + i + "\"}\n";
                w.write(line);
                bytes += line.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        MeasuredResult mr = prepareMeasured("large-jsonl-csv",
                List.of(new DatasetItem(true, csv.getAbsolutePath(), "FILE"),
                        new DatasetItem(true, jsonl.getAbsolutePath(), "FILE")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_large_jsonl_csv"), bytes);
        assertCommonInvariants(mr, "large-jsonl-csv");
        assertEquals(rows * 2, mr.result.getRecordsAccepted());
        assertEquals(rows * 2, mr.result.getRecordsRead());
    }

    @Test
    public void repeatedHighlyDuplicatedCorpus() throws Exception {
        File dir = tempFolder.newFolder("duplicated_corpus");
        List<String> bases = new ArrayList<>();
        for (int i = 0; i < 20; i++) bases.add(uniqueDoc(i, 140));
        int total = 0;
        for (int i = 0; i < bases.size(); i++) {
            total++;
            Files.writeString(new File(dir, String.format("a_base_%02d.txt", i)).toPath(), bases.get(i), StandardCharsets.UTF_8);
            // 4 exact copies
            for (int k = 0; k < 4; k++) {
                Files.writeString(new File(dir, String.format("b_exact_%02d_%d.txt", i, k)).toPath(), bases.get(i), StandardCharsets.UTF_8);
                total++;
            }
            // 4 normalized variants (case/whitespace/punctuation)
            for (int k = 0; k < 4; k++) {
                String v = bases.get(i).toUpperCase(Locale.ROOT).replace(" ", k % 2 == 0 ? "   " : "\t") + (k % 2 == 0 ? " !!!" : " ...");
                Files.writeString(new File(dir, String.format("c_norm_%02d_%d.txt", i, k)).toPath(), v, StandardCharsets.UTF_8);
                total++;
            }
            // 4 near variants (single token replacement in the middle)
            for (int k = 0; k < 4; k++) {
                String[] words = bases.get(i).split(" ");
                int pos = words.length / 2 + k;
                words[pos] = "changed" + i + "x" + k;
                Files.writeString(new File(dir, String.format("d_near_%02d_%d.txt", i, k)).toPath(), String.join(" ", words), StandardCharsets.UTF_8);
                total++;
            }
        }
        MeasuredResult mr = prepareMeasured("repeated-duplicated",
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_duplicated"), 0);
        assertCommonInvariants(mr, "repeated-duplicated");
        assertEquals("all records must be accounted", total, mr.result.getRecordsRead());
        assertTrue("duplicates must be detected", mr.result.getDuplicateCount() > 0);
        assertTrue("duplicate count below expected conservative floor", mr.result.getDuplicateCount() >= 20 * 8);
        assertEquals("shared duplicates must not be split across partitions",
                0, mr.diagnostics.getJSONObject("leakageReport").getJSONObject("verification").optLong("crossPartitionGroupOverlap", -1));
    }

    @Test
    public void tempCleanupOnSuccessFailureCancellationAndIoError() throws Exception {
        File source = tempFolder.newFile("ok_source.txt");
        Files.writeString(source.toPath(), "Temporary cleanup validation source document with enough content for a sample.", StandardCharsets.UTF_8);
        File out = tempFolder.newFolder("cleanup_out");

        // Success path
        MeasuredResult success = prepareMeasured("cleanup-success",
                List.of(new DatasetItem(true, source.getAbsolutePath(), "FILE")),
                new DatasetPreparationContext(0, null), out, Files.size(source.toPath()));
        assertCommonInvariants(success, "cleanup-success");
        File validArtifact = new File(success.result.getOutputPath());
        byte[] validBytes = Files.readAllBytes(validArtifact.toPath());

        // Failure path (empty metadata-only folder)
        File empty = tempFolder.newFolder("empty_cleanup_dir");
        DatasetPreparationContext failCtx = new DatasetPreparationContext(0, null);
        failCtx.setTargetOutputFile(validArtifact);
        MeasuredResult failed = prepareMeasured("cleanup-failure",
                List.of(new DatasetItem(true, empty.getAbsolutePath(), "FOLDER")), failCtx, out, 0);
        assertEquals(DatasetPreparationResult.Status.FAILED, failed.result.getStatus());
        assertTrue("failure temp cleanup", failed.tempCleaned);
        assertTrue("previous valid artifact preserved on failure",
                java.util.Arrays.equals(validBytes, Files.readAllBytes(validArtifact.toPath())));

        // Cancellation path (during pipeline execution, after the temporary work directory exists)
        File cancelDir = tempFolder.newFolder("cancel_source_dir");
        for (int i = 0; i < 80; i++) {
            Files.writeString(new File(cancelDir, String.format("doc_%02d.txt", i)).toPath(),
                    "Cancellation source document " + i + " with enough words to be processed before cancellation trigger.",
                    StandardCharsets.UTF_8);
        }
        DatasetPreparationContext cancelCtx = new DatasetPreparationContext(0, null);
        cancelCtx.setTargetOutputFile(validArtifact);
        java.util.concurrent.atomic.AtomicInteger cancelChecks = new java.util.concurrent.atomic.AtomicInteger();
        cancelCtx.setCancellationSupplier(() -> cancelChecks.incrementAndGet() > 6);
        MeasuredResult cancelled = prepareMeasured("cleanup-cancel",
                List.of(new DatasetItem(true, cancelDir.getAbsolutePath(), "FOLDER")), cancelCtx, out, 0);
        assertEquals(DatasetPreparationResult.Status.CANCELLED, cancelled.result.getStatus());
        assertTrue("cancellation temp cleanup", cancelled.tempCleaned);
        assertTrue("previous valid artifact preserved on cancellation",
                java.util.Arrays.equals(validBytes, Files.readAllBytes(validArtifact.toPath())));

        // I/O error path: target artifact parent is a regular file -> explicit failure, temp cleaned.
        File blockingFile = tempFolder.newFile("not_a_directory.txt");
        File ioTarget = new File(blockingFile, "out.evodata");
        DatasetPreparationContext ioCtx = new DatasetPreparationContext(0, null);
        ioCtx.setTargetOutputFile(ioTarget);
        MeasuredResult ioFailed = prepareMeasured("cleanup-io-error",
                List.of(new DatasetItem(true, source.getAbsolutePath(), "FILE")), ioCtx, out, 0);
        assertEquals("I/O failure must return explicit FAILED status",
                DatasetPreparationResult.Status.FAILED, ioFailed.result.getStatus());
        assertTrue("I/O failure must include diagnostics", ioFailed.result.getErrors().stream()
                .anyMatch(e -> e.toLowerCase(Locale.ROOT).contains("i/o") || e.toLowerCase(Locale.ROOT).contains("preparation failed")));
        assertTrue("I/O failure temp cleanup", ioFailed.tempCleaned);
    }

    @Test
    public void lazyCacheReuseAndMetadataOnlyLoadDoNotMaterializeSamples() throws Exception {
        File dir = tempFolder.newFolder("lazy_cache_sources");
        for (int i = 0; i < 40; i++) {
            Files.writeString(new File(dir, String.format("doc_%02d.txt", i)).toPath(),
                    "Lazy cache document " + i + " with unique content marker " + (i * 53) + " and enough words for processing.",
                    StandardCharsets.UTF_8);
        }
        File out = tempFolder.newFolder("lazy_cache_out");
        DatasetPreparationResult first = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), out);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, first.getStatus());
        DatasetPreparationResult cached = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), out);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, cached.getStatus());
        EvoDatasetArtifact cachedArtifact = cached.getArtifact();
        assertNotNull(cachedArtifact);
        assertTrue("cache-reused artifact must not materialize samples during preparation",
                cachedArtifact.isLazySamplesPending());
        assertFalse("cache-reused artifact must not hold sample lists in heap",
                cachedArtifact.hasMaterializedSamples());
        assertEquals(first.getRecordsAccepted(), cached.getRecordsAccepted());
        assertEquals(first.getTrainSamplesCount(), cached.getTrainSamplesCount());
        assertEquals(first.getValSamplesCount(), cached.getValSamplesCount());
        // Metadata-only load must also remain lazy and expose counts from metadata.
        EvoDatasetArtifact metaOnly = EvoDatasetArtifact.loadMetadataOnly(new File(cached.getOutputPath()));
        assertTrue(metaOnly.isLazySamplesPending());
        assertFalse(metaOnly.hasMaterializedSamples());
        assertEquals(first.getTrainSamplesCount(), (int) metaOnly.getReportedTrainSampleCount());
        assertEquals(first.getValSamplesCount(), (int) metaOnly.getReportedValSampleCount());
        // Explicit list access works and materializes on demand.
        assertEquals(first.getRecordsAccepted(), cached.getSamples().size());
        assertFalse(cachedArtifact.isLazySamplesPending());
    }
}
