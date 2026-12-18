package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.downloader.DownloadRequest;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.downloader.HuggingFaceDownloader;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Production hardening verification: real ENOSPC on an isolated small tmpfs, concurrent
 * preparation, permission changes during processing, corrupted cache, rename failure,
 * cancellation/incomplete download, semantic-report integrity binding.
 */
public class ProductionHardeningValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static void createDocs(File dir, int count, String prefix) throws Exception {
        for (int i = 0; i < count; i++) {
            String text = prefix + " document " + i + " contains natural language prose for pipeline validation "
                    + "with unique identifier " + Long.toHexString((i + 1) * 2654435761L) + " and repeated distinct words "
                    + "architecture record stream memory quality checksum.";
            Files.writeString(new File(dir, String.format("d_%03d.txt", i)).toPath(), text, StandardCharsets.UTF_8);
        }
    }

    @Test
    public void concurrentPreparationSameAndDifferentTargetsProduceCompleteArtifacts() throws Exception {
        File srcA = tempFolder.newFolder("concurrent_src_a");
        File srcB = tempFolder.newFolder("concurrent_src_b");
        createDocs(srcA, 120, "Concurrent source alpha");
        createDocs(srcB, 120, "Concurrent source beta");
        File outDir = tempFolder.newFolder("concurrent_out");
        File sameTarget = new File(outDir, "shared_target.evodata");

        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<DatasetPreparationResult> r1 = new AtomicReference<>();
        AtomicReference<DatasetPreparationResult> r2 = new AtomicReference<>();
        AtomicReference<Throwable> err1 = new AtomicReference<>();
        AtomicReference<Throwable> err2 = new AtomicReference<>();
        Thread t1 = new Thread(() -> {
            try {
                start.await();
                DatasetPreparationContext c = new DatasetPreparationContext(0, null);
                c.setTargetOutputFile(sameTarget);
                r1.set(new DatasetPreparationService().prepareDatasets(
                        List.of(new DatasetItem(true, srcA.getAbsolutePath(), "FOLDER")), c, outDir));
            } catch (Throwable t) { err1.set(t); }
        });
        Thread t2 = new Thread(() -> {
            try {
                start.await();
                DatasetPreparationContext c = new DatasetPreparationContext(0, null);
                c.setTargetOutputFile(sameTarget);
                r2.set(new DatasetPreparationService().prepareDatasets(
                        List.of(new DatasetItem(true, srcB.getAbsolutePath(), "FOLDER")), c, outDir));
            } catch (Throwable t) { err2.set(t); }
        });
        t1.start(); t2.start();
        start.countDown();
        t1.join(120000); t2.join(120000);
        assertTrue("thread 1 failed: " + err1.get(), err1.get() == null);
        assertTrue("thread 2 failed: " + err2.get(), err2.get() == null);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, r1.get().getStatus());
        assertEquals(DatasetPreparationResult.Status.SUCCESS, r2.get().getStatus());
        EvoDatasetArtifact finalArtifact = EvoDatasetArtifact.load(sameTarget);
        assertNotNull(finalArtifact);
        int finalCount = (int) (finalArtifact.getReportedTrainSampleCount() + finalArtifact.getReportedValSampleCount());
        int expectedA = (int) r1.get().getRecordsAccepted();
        int expectedB = (int) r2.get().getRecordsAccepted();
        assertTrue("shared target must equal one complete successful preparation result (got " + finalCount
                        + ", expected " + expectedA + " or " + expectedB + ")",
                finalCount == expectedA || finalCount == expectedB);
        assertTrue("final artifact status valid", finalArtifact.getStatus() == EvoDatasetArtifact.Status.READY
                || finalArtifact.getStatus() == EvoDatasetArtifact.Status.INSUFFICIENT_SOURCE_DATA);
        assertFalse("no temp archives should remain", hasTempArtifact(outDir, sameTarget.getName()));

        // Concurrent different targets: both complete independently.
        File targetA = new File(outDir, "alpha.evodata");
        File targetB = new File(outDir, "beta.evodata");
        CountDownLatch start2 = new CountDownLatch(1);
        AtomicReference<Throwable> eA = new AtomicReference<>(), eB = new AtomicReference<>();
        AtomicReference<DatasetPreparationResult> resA = new AtomicReference<>(), resB = new AtomicReference<>();
        Thread ta = new Thread(() -> {
            try {
                start2.await();
                DatasetPreparationContext c = new DatasetPreparationContext(0, null);
                c.setTargetOutputFile(targetA);
                resA.set(new DatasetPreparationService().prepareDatasets(
                        List.of(new DatasetItem(true, srcA.getAbsolutePath(), "FOLDER")), c, outDir));
            } catch (Throwable t) { eA.set(t); }
        });
        Thread tb = new Thread(() -> {
            try {
                start2.await();
                DatasetPreparationContext c = new DatasetPreparationContext(0, null);
                c.setTargetOutputFile(targetB);
                resB.set(new DatasetPreparationService().prepareDatasets(
                        List.of(new DatasetItem(true, srcB.getAbsolutePath(), "FOLDER")), c, outDir));
            } catch (Throwable t) { eB.set(t); }
        });
        ta.start(); tb.start(); start2.countDown();
        ta.join(120000); tb.join(120000);
        assertTrue(eA.get() == null ? "" : eA.get().toString(), eA.get() == null);
        assertTrue(eB.get() == null ? "" : eB.get().toString(), eB.get() == null);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, resA.get().getStatus());
        assertEquals(DatasetPreparationResult.Status.SUCCESS, resB.get().getStatus());
        EvoDatasetArtifact artA = EvoDatasetArtifact.load(targetA);
        EvoDatasetArtifact artB = EvoDatasetArtifact.load(targetB);
        long countA = artA.getReportedTrainSampleCount() + artA.getReportedValSampleCount();
        long countB = artB.getReportedTrainSampleCount() + artB.getReportedValSampleCount();
        assertEquals("target A must contain exactly its accepted records", resA.get().getRecordsAccepted(), countA);
        assertEquals("target B must contain exactly its accepted records", resB.get().getRecordsAccepted(), countB);
        assertFalse("different targets must have different fingerprints",
                java.util.Objects.equals(artA.getDatasetFingerprint(), artB.getDatasetFingerprint()));
        assertFalse(hasTempArtifact(outDir, targetA.getName()));
        assertFalse(hasTempArtifact(outDir, targetB.getName()));
    }

    private static boolean hasTempArtifact(File dir, String targetName) {
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            String n = f.getName();
            if (n.equals(targetName + ".tmp") || n.startsWith(targetName + ".tmp.")) return true;
        }
        return false;
    }

    @Test
    public void permissionChangeDuringProcessingFailsExplicitlyAndPreservesPreviousArtifact() throws Exception {
        File src = tempFolder.newFolder("perm_change_src");
        createDocs(src, 40, "Permission change source");
        File outDir = tempFolder.newFolder("perm_change_out");
        File target = new File(outDir, "target.evodata");
        DatasetPreparationContext c1 = new DatasetPreparationContext(0, null);
        c1.setTargetOutputFile(target);
        assertEquals(DatasetPreparationResult.Status.SUCCESS,
                new DatasetPreparationService().prepareDatasets(
                        List.of(new DatasetItem(true, src.getAbsolutePath(), "FOLDER")), c1, outDir).getStatus());
        byte[] previous = Files.readAllBytes(target.toPath());
        // Change source content so cache is not reused.
        Files.writeString(new File(src, "zzz_new.txt").toPath(),
                "New source file after previous artifact for permission-change test.", StandardCharsets.UTF_8);
        AtomicInteger sourceLogCount = new AtomicInteger();
        try {
            DatasetPreparationContext c2 = new DatasetPreparationContext(0, msg -> {
                if (msg != null && msg.contains("[FORGE-SOURCE]") && sourceLogCount.incrementAndGet() == 1) {
                    try {
                        Files.setPosixFilePermissions(outDir.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"));
                    } catch (Exception ignored) {}
                }
            });
            c2.setTargetOutputFile(target);
            DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                    List.of(new DatasetItem(true, src.getAbsolutePath(), "FOLDER")), c2, outDir);
            assertEquals(DatasetPreparationResult.Status.FAILED, result.getStatus());
            assertFalse(result.getErrors().isEmpty());
            assertTrue("previous artifact must remain byte-identical",
                    Arrays.equals(previous, Files.readAllBytes(target.toPath())));
            assertFalse(hasTempArtifact(outDir, target.getName()));
        } finally {
            Files.setPosixFilePermissions(outDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    public void corruptedCacheIsRebuiltAndRenameFailurePreservesPreviousArtifact() throws Exception {
        File src = tempFolder.newFolder("cache_src");
        createDocs(src, 30, "Cache recovery source");
        File outDir = tempFolder.newFolder("cache_out");
        File target = new File(outDir, "target.evodata");
        DatasetPreparationContext c1 = new DatasetPreparationContext(0, null);
        c1.setTargetOutputFile(target);
        assertEquals(DatasetPreparationResult.Status.SUCCESS,
                new DatasetPreparationService().prepareDatasets(
                        List.of(new DatasetItem(true, src.getAbsolutePath(), "FOLDER")), c1, outDir).getStatus());
        File cache = null;
        for (File f : outDir.listFiles()) if (f.getName().startsWith("prepared_") && f.getName().endsWith(".evodata")) cache = f;
        assertNotNull("cache artifact must exist", cache);
        // Corrupt cache file.
        Files.write(cache.toPath(), "CORRUPTED CACHE".getBytes(StandardCharsets.UTF_8));
        DatasetPreparationContext c2 = new DatasetPreparationContext(0, null);
        c2.setTargetOutputFile(target);
        DatasetPreparationResult rebuilt = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, src.getAbsolutePath(), "FOLDER")), c2, outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, rebuilt.getStatus());
        assertNotNull(EvoDatasetArtifact.load(target));
        assertNotNull(EvoDatasetArtifact.load(cache));

        // Rename failure: target is an existing non-empty directory; previous directory
        // contents must be preserved and temp archive cleaned.
        File dirTarget = new File(outDir, "directory_target.evodata");
        assertTrue(dirTarget.mkdirs());
        File keep = new File(dirTarget, "keep.txt");
        Files.writeString(keep.toPath(), "do not delete", StandardCharsets.UTF_8);
        DatasetPreparationContext c3 = new DatasetPreparationContext(0, null);
        c3.setTargetOutputFile(dirTarget);
        DatasetPreparationResult renameFailed = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, src.getAbsolutePath(), "FOLDER")), c3, outDir);
        assertEquals(DatasetPreparationResult.Status.FAILED, renameFailed.getStatus());
        assertTrue(keep.isFile());
        assertEquals("do not delete", Files.readString(keep.toPath(), StandardCharsets.UTF_8));
        assertFalse("failed rename must clean its temp archive", hasTempArtifact(outDir, dirTarget.getName()));
    }

    @Test
    public void actualEnospcOnSmallTmpfsPreservesPreviousArtifactAndCleansTemp() throws Exception {
        Path lockDir = Path.of("/run/lock");
        Assume.assumeTrue("/run/lock tmpfs not available for isolated ENOSPC test",
                Files.isDirectory(lockDir) && Files.isWritable(lockDir));
        long fsSize = Files.getFileStore(lockDir).getTotalSpace();
        Assume.assumeTrue("skip ENOSPC test on non-small filesystem", fsSize > 0 && fsSize <= 32L * 1024 * 1024);
        Path testRoot = Files.createTempDirectory(lockDir, "evo-enospc-");
        File blocker = new File(testRoot.toFile(), "blocker.bin");
        File outDir = new File(testRoot.toFile(), "out");
        outDir.mkdirs();
        File target = new File(outDir, "target.evodata");
        File sourceDir = tempFolder.newFolder("enospc_source");
        Files.writeString(new File(sourceDir, "doc.txt").toPath(),
                "ENOSPC source document natural language content for disk-space guard test. ".repeat(1500),
                StandardCharsets.UTF_8);
        try {
            // Valid previous artifact (small).
            EvoDatasetArtifact prev = new EvoDatasetArtifact(target);
            prev.save(List.of(NormalizedSample.createTextSample(
                    "Previous valid artifact content for ENOSPC protection test with enough words.", "prev")),
                    new DatasetSourceConfig("TEST", "enospc"), new DatasetSourceStats(), 0.0);
            byte[] previousBytes = Files.readAllBytes(target.toPath());

            // Fill tmpfs leaving ~64 KiB free.
            long usable = outDir.getUsableSpace();
            long leave = 64L * 1024L;
            long toWrite = Math.max(0, usable - leave);
            byte[] zeros = new byte[64 * 1024];
            try (OutputStream os = new FileOutputStream(blocker)) {
                long written = 0;
                while (written < toWrite) {
                    int n = (int) Math.min(zeros.length, toWrite - written);
                    os.write(zeros, 0, n);
                    written += n;
                }
            } catch (IOException full) {
                // reached full while filling: still valid low-space condition
            }
            long remaining = outDir.getUsableSpace();

            // 1) Preparation guard must fail explicitly before writing and preserve previous target.
            DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
            ctx.setTargetOutputFile(target);
            DatasetPreparationResult prep = new DatasetPreparationService().prepareDatasets(
                    List.of(new DatasetItem(true, sourceDir.getAbsolutePath(), "FOLDER")), ctx, outDir);
            assertEquals(DatasetPreparationResult.Status.FAILED, prep.getStatus());
            assertTrue("explicit disk space failure expected: " + prep.getErrors(),
                    String.join(" ", prep.getErrors()).toLowerCase().contains("space"));
            assertTrue("previous artifact must remain intact under low disk",
                    Arrays.equals(previousBytes, Files.readAllBytes(target.toPath())));
            assertFalse(hasTempArtifact(outDir, target.getName()));

            // 2) Direct artifact writer (bypassing guard) must surface real ENOSPC IOException,
            // clean its temp archive and preserve the previous valid artifact.
            EvoDatasetArtifact direct = new EvoDatasetArtifact(target);
            List<NormalizedSample> large = new ArrayList<>();
            java.util.Random rnd = new java.util.Random(987654321L);
            String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
            for (int i = 0; i < 240; i++) {
                StringBuilder sb = new StringBuilder(4096);
                for (int k = 0; k < 4096; k++) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
                large.add(NormalizedSample.createTextSample(sb.toString(), "large-" + i));
            }
            File tr = writeTempSpool("enospc_train.jsonl", large);
            File va = writeTempSpool("enospc_val.jsonl", List.of());
            boolean enospcObserved = false;
            try {
                direct.saveStreamingSpools(tr, va, large.size(), 0, 1000, 0,
                        new DatasetSourceConfig("TEST", "enospc"), new DatasetSourceStats());
                fail("expected ENOSPC IOException writing artifact to filled tmpfs");
            } catch (Exception ex) {
                String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage().toLowerCase();
                if (msg.contains("space") || msg.contains("no space left") || ex instanceof IOException) {
                    enospcObserved = true;
                }
            } finally {
                try { Files.deleteIfExists(tr.toPath()); Files.deleteIfExists(va.toPath()); } catch (Exception ignored) {}
            }
            assertTrue("actual ENOSPC/write failure must be observed (remaining=" + remaining + ")", enospcObserved);
            assertTrue("previous valid artifact must remain byte-identical after ENOSPC",
                    Arrays.equals(previousBytes, Files.readAllBytes(target.toPath())));
            assertFalse("failed ENOSPC write must clean temp archive", hasTempArtifact(outDir, target.getName()));
        } finally {
            try { Files.deleteIfExists(blocker.toPath()); } catch (Exception ignored) {}
            deleteRecursively(testRoot);
        }
    }

    private static File writeTempSpool(String name, List<NormalizedSample> samples) throws Exception {
        File f = File.createTempFile("evo-enospc-" + name + "-", ".jsonl");
        f.deleteOnExit();
        try (BufferedWriter w = Files.newBufferedWriter(f.toPath(), StandardCharsets.UTF_8)) {
            for (NormalizedSample s : samples) {
                w.write(s.toJsonLine());
                w.write('\n');
            }
        }
        return f;
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    @Test
    public void incompleteAndCancelledDownloadPreserveExistingFileAndCleanPartials() throws Exception {
        File outDir = tempFolder.newFolder("download_out");
        File target = new File(outDir, "downloaded.parquet");
        Files.writeString(target.toPath(), "PREVIOUS_VALID_CONTENT", StandardCharsets.UTF_8);
        byte[] previous = Files.readAllBytes(target.toPath());

        // Incomplete download: server advertises 10000 bytes, sends 100 then closes.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                try (Socket s = server.accept()) {
                    java.io.InputStream hs = s.getInputStream();
                    int b, matched = 0;
                    while ((b = hs.read()) >= 0) {
                        if ((matched == 0 || matched == 2) && b == '\r') matched++;
                        else if ((matched == 1 || matched == 3) && b == '\n') matched++;
                        else matched = 0;
                        if (matched == 4) break;
                    }
                    OutputStream os = s.getOutputStream();
                    os.write(("HTTP/1.1 200 OK\r\nContent-Length: 10000\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    os.write(new byte[100]);
                    os.flush();
                } catch (Exception ignored) {}
            }, "incomplete-download-server");
            responder.setDaemon(true);
            responder.start();
            int port = server.getLocalPort();
            try {
                new HuggingFaceDownloader().downloadToFile(
                        new DownloadRequest("http://127.0.0.1:" + port + "/incomplete.parquet"), target);
                fail("incomplete download must fail");
            } catch (IOException expected) {
                assertTrue("incomplete detection expected: " + expected.getMessage(),
                        expected.getMessage().toLowerCase().contains("incomplete")
                                || expected.getMessage().toLowerCase().contains("eof")
                                || expected.getMessage().toLowerCase().contains("unexpected"));
            }
            assertTrue("existing file must remain intact after incomplete download",
                    Arrays.equals(previous, Files.readAllBytes(target.toPath())));
            assertFalse("partial file must be cleaned", hasPartFile(outDir));
        }

        // Cancellation during download after first chunk: preserves existing target, cleans partial.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread responder = new Thread(() -> {
                try (Socket s = server.accept()) {
                    java.io.InputStream hs = s.getInputStream();
                    int b, matched = 0;
                    while ((b = hs.read()) >= 0) {
                        if ((matched == 0 || matched == 2) && b == '\r') matched++;
                        else if ((matched == 1 || matched == 3) && b == '\n') matched++;
                        else matched = 0;
                        if (matched == 4) break;
                    }
                    OutputStream os = s.getOutputStream();
                    os.write(("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    byte[] chunk = new byte[8192];
                    for (int i = 0; i < 100; i++) {
                        try {
                            os.write(chunk);
                            os.flush();
                            Thread.sleep(10);
                        } catch (Exception stop) { break; }
                    }
                } catch (Exception ignored) {}
            }, "cancellable-download-server");
            responder.setDaemon(true);
            responder.start();
            int port = server.getLocalPort();
            AtomicInteger checks = new AtomicInteger();
            DownloadRequest req = new DownloadRequest("http://127.0.0.1:" + port + "/slow.parquet");
            req.setCancellationSupplier(() -> checks.incrementAndGet() > 1);
            try {
                new HuggingFaceDownloader().downloadToFile(req, target);
                fail("cancelled download must fail");
            } catch (Exception expected) {
                boolean cancellation = expected instanceof java.util.concurrent.CancellationException
                        || (expected.getMessage() != null && expected.getMessage().toLowerCase().contains("cancel"));
                assertTrue("cancellation must be distinguishable: " + expected, cancellation);
            }
            assertTrue("existing file must remain intact after cancelled download",
                    Arrays.equals(previous, Files.readAllBytes(target.toPath())));
            assertFalse("partial file must be cleaned after cancellation", hasPartFile(outDir));
        }
    }

    private static boolean hasPartFile(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return false;
        for (File f : files) if (f.getName().contains(".part.")) return true;
        return false;
    }

    @Test
    public void semanticReportChecksumIsBoundToArtifactAndTamperingIsBlocked() throws Exception {
        File src = tempFolder.newFolder("semantic_integrity_src");
        for (int i = 0; i < 10; i++) {
            Files.writeString(new File(src, "d" + i + ".txt").toPath(),
                    "Semantic artifact integrity document " + i + " with enough natural language content "
                            + "for semantic similarity provenance binding test unique " + (i * 73 + 5) + ".",
                    StandardCharsets.UTF_8);
        }
        File out = tempFolder.newFolder("semantic_integrity_out");
        eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig cfg =
                new eu.kalafatic.evolution.forge.data.api.service.SemanticSimilarityConfig();
        cfg.setEnabled(true);
        cfg.setModelId("integrity-extract-model");
        cfg.setExhaustiveComparison(true);
        cfg.setDuplicateThreshold(0.99);
        cfg.setRelatedThreshold(0.85);
        cfg.setReviewThreshold(0.70);
        eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider provider =
                new eu.kalafatic.evolution.forge.data.api.service.SemanticEmbeddingProvider() {
                    @Override public String method() { return "integrity-provider"; }
                    @Override public String modelId() { return "integrity-extract-model"; }
                    @Override public List<float[]> embed(List<String> texts) {
                        List<float[]> out = new ArrayList<>();
                        for (int i = 0; i < texts.size(); i++) {
                            float[] v = new float[4];
                            v[i % 4] = 1f;
                            out.add(v);
                        }
                        return out;
                    }
                };
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setSemanticSimilarityConfig(cfg);
        ctx.setSemanticEmbeddingProvider(provider);
        DatasetPreparationResult prep = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, src.getAbsolutePath(), "FOLDER")), ctx, out);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, prep.getStatus());
        File artifact = new File(prep.getOutputPath());
        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(artifact);
        assertNotNull(meta.getSemanticReportSha256());
        assertNotNull(meta.getQualificationReport());
        assertEquals(meta.getDatasetFingerprint(),
                meta.getQualificationReport().optJSONObject("semanticSimilarity").optString("datasetFingerprint"));

        // Tamper with semantic_report.jsonl without updating metadata checksum.
        File tampered = new File(out, "tampered.evodata");
        tamperEntry(artifact, tampered, "semantic_report.jsonl", "{\"tampered\":true}\n");
        EvoDatasetArtifact bad = EvoDatasetArtifact.loadMetadataOnly(tampered);
        assertTrue("semantic report checksum mismatch must be detected: " + bad.getLoadDiagnostics(),
                bad.getLoadDiagnostics().contains("semantic_report.jsonl checksum mismatch"));
        assertFalse("tampered semantic artifact must not be admitted",
                DatasetAdmissionGate.evaluate(tampered, true).isAdmitted());
    }

    private static void tamperEntry(File source, File target, String entryName, String newContent) throws Exception {
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(source), StandardCharsets.UTF_8);
             ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(target), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                byte[] data = zis.readAllBytes();
                if (entryName.equals(e.getName())) data = newContent.getBytes(StandardCharsets.UTF_8);
                ZipEntry out = new ZipEntry(e.getName());
                zos.putNextEntry(out);
                zos.write(data);
                zos.closeEntry();
            }
        }
    }
}
