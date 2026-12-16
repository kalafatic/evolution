package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.SourceAdapterRegistry;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.LanguageDetector;
import eu.kalafatic.evolution.forge.data.impl.service.PreparationDiagnostics;
import eu.kalafatic.evolution.forge.data.impl.service.StreamingPreparationPipeline;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 2 tests: streaming bounded-memory preparation, duplicate-group-safe partitioning,
 * filesystem symlink safety, language identification separate from script detection,
 * RTF/EPUB adapters and legacy-office explicit unsupported handling.
 */
public class UniversalDataPreparationPhase2Test {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private SourceAdapterRegistry registry() {
        return SourceAdapterRegistry.createDefaultRegistry();
    }

    private List<NormalizedSample> convert(File f, String type) throws Exception {
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        DatasetItem item = new DatasetItem(true, f.getAbsolutePath(), type);
        DatasetSourceAdapter adapter = registry().findAdapter(item);
        assertNotNull("no adapter for " + f.getName(), adapter);
        return adapter.convert(item, ctx);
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
    public void folderTraversalSkipsSymlinksEscapingSourceRoot() throws Exception {
        File root = tempFolder.newFolder("root");
        File outsideDir = tempFolder.newFolder("outside");
        File outsideFile = new File(outsideDir, "secret.txt");
        Files.writeString(outsideFile.toPath(), "SECRET_OUTSIDE_CONTENT should never be read.", StandardCharsets.UTF_8);
        Files.writeString(new File(root, "inside.txt").toPath(), "Legitimate inside content.", StandardCharsets.UTF_8);
        Path linkFile = new File(root, "escape.txt").toPath();
        Path linkDir = new File(root, "escapeDir").toPath();
        try {
            Files.createSymbolicLink(linkFile, outsideFile.toPath());
            Files.createSymbolicLink(linkDir, outsideDir.toPath());
        } catch (UnsupportedOperationException | java.io.IOException ignored) {
            return; // filesystem without symlink support
        }
        SourceAdapterRegistry reg = registry();
        DatasetItem folder = new DatasetItem(true, root.getAbsolutePath(), "FOLDER");
        DatasetSourceAdapter adapter = reg.findAdapter(folder);
        assertNotNull(adapter);
        List<NormalizedSample> samples = adapter.convert(folder, new DatasetPreparationContext(0, null));
        assertEquals(1, samples.size());
        assertTrue(samples.get(0).toFullText().contains("Legitimate inside content"));
        assertFalse(samples.stream().anyMatch(s -> s.toFullText().contains("SECRET_OUTSIDE_CONTENT")));
    }

    @Test
    public void streamingAdapterIsUsedWithoutConvertAndCountsAreExact() throws Exception {
        final int count = 250;
        final int payloadChars = 8000;

        final int[] convertCalls = new int[1];
        final int[] streamCalls = new int[1];
        StreamingDatasetSourceAdapter adapter = new StreamingDatasetSourceAdapter() {
            @Override
            public boolean supports(DatasetItem item) {
                return item != null && "STREAMTEST".equalsIgnoreCase(item.getType());
            }
            @Override
            public DatasetInspection inspect(DatasetItem item) {
                return new DatasetInspection(item, "StreamTest", true, 0, "text", true, "synthetic stream");
            }
            @Override
            public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) {
                convertCalls[0]++;
                throw new AssertionError("convert() must not be used for a streaming adapter");
            }
            @Override
            public void stream(DatasetItem item, DatasetPreparationContext context, Consumer<NormalizedSample> sink) {
                streamCalls[0]++;
                for (int i = 0; i < count; i++) {
                    StringBuilder sb = new StringBuilder(payloadChars + 64);
                    sb.append("DOC").append(i).append(" unique marker ");
                    for (int j = 0; sb.length() < payloadChars; j++) {
                        sb.append("doc").append(i).append("tok").append(j).append(' ');
                    }
                    sink.accept(NormalizedSample.createTextSample(sb.toString(), "synthetic"));
                }
            }
        };
        SourceAdapterRegistry reg = new SourceAdapterRegistry();
        reg.registerAdapter(adapter);
        DatasetPreparationService service = new DatasetPreparationService(reg);
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        File outDir = tempFolder.newFolder("out_stream");
        Runtime rt = Runtime.getRuntime();
        System.gc();
        long before = rt.totalMemory() - rt.freeMemory();
        DatasetPreparationResult result = service.prepareDatasets(
                List.of(new DatasetItem(true, "virtual://stream", "STREAMTEST")), ctx, outDir);
        System.gc();
        long after = rt.totalMemory() - rt.freeMemory();
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertEquals(1, streamCalls[0]);
        assertEquals(0, convertCalls[0]);
        assertEquals(count, result.getRecordsAccepted());
        assertEquals(count, result.getTrainSamplesCount() + result.getValSamplesCount());
        assertEquals(count, result.getArtifact().getStats().getAcceptedRecords());
        assertTrue("artifact must exist", new File(result.getOutputPath()).isFile());
        System.out.println("[PHASE2-STREAM] accepted=" + result.getRecordsAccepted()
                + " payloadBytesPerDoc~" + payloadChars + " heapUsedBefore=" + before
                + " heapUsedAfter=" + after);
        // Lazy sample access must load the canonical artifact on demand.
        assertEquals(count, result.getSamples().size());
    }

    @Test
    public void languageDetectionSeparatesScriptAndLanguageWithConfidenceAndUnknown() {
        assertEquals("en", LanguageDetector.detect("The cat is in the house and it is not on the table with the dog.").language);
        assertEquals("de", LanguageDetector.detect("Der Hund ist nicht in dem Haus und das ist auch nicht für die Katze.").language);
        assertEquals("fr", LanguageDetector.detect("Le chat est dans la maison et il est très content pour la journée.").language);
        assertEquals("es", LanguageDetector.detect("El gato está en la casa y el perro es de la familia, pero no tiene una cama.").language);
        assertEquals("cs", LanguageDetector.detect("Je to není problém, který je pro nás důležitý, ale jako při práci.").language);
        assertEquals("pl", LanguageDetector.detect("To jest nie tylko dla nas, ale także dla nich i dla was, którzy są tutaj.").language);
        assertEquals("ru", LanguageDetector.detect("Это простой текст, который находится в доме и это не проблема для нас.").language);
        assertEquals("uk", LanguageDetector.detect("Це простий текст, що знаходиться в домі і це не проблема для нас, але вони можуть допомогти.").language);
        assertEquals("ar", LanguageDetector.detect("هذا نص عربي بسيط للتحقق من اكتشاف اللغة.").language);
        assertEquals("zh", LanguageDetector.detect("这是一个用于语言检测的简单中文句子。").language);
        assertEquals("ja", LanguageDetector.detect("これは言語検出のための簡単な日本語の文です。").language);
        assertEquals("ko", LanguageDetector.detect("이것은 언어 감지를 위한 간단한 한국어 문장입니다.").language);
        LanguageDetector.Result unknown = LanguageDetector.detect("xqzv plumb flurb zzz");
        assertEquals(LanguageDetector.UNKNOWN, unknown.language);
        assertTrue(unknown.confidence < 0.5);
        LanguageDetector.Result mixed = LanguageDetector.detect(
                "This is the English sentence and it is in the file with the words. Das ist ein deutscher Satz und der Hund ist nicht im Haus.");
        assertTrue("mixed-language document must be flagged: " + mixed, mixed.mixed);
        assertTrue(mixed.language.equals("en") || mixed.language.equals("de"));
        assertTrue(!mixed.alternatives.isEmpty());
        LanguageDetector.Result r = LanguageDetector.detect("Der Hund ist nicht in dem Haus und das ist auch nicht für die Katze.");
        assertTrue(r.confidence > 0.5);
        assertEquals("latin", r.script);
    }

    @Test
    public void legacyOfficeIsExplicitlyUnsupportedNotReadAsText() throws Exception {
        File doc = tempFolder.newFile("legacy.doc");
        Files.write(doc.toPath(), new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, 0x00, 0x01, 0x02, 0x03});
        DatasetSourceAdapter adapter = registry().findAdapter(new DatasetItem(true, doc.getAbsolutePath(), "FILE"));
        assertNotNull(adapter);
        assertEquals("LegacyOfficeAdapter", adapter.getClass().getSimpleName());
        assertFalse(adapter.inspect(new DatasetItem(true, doc.getAbsolutePath(), "FILE")).isSupported());
        assertTrue(convert(doc, "FILE").isEmpty());
    }

    @Test
    public void rtfAndEpubAdaptersPreserveParagraphsAndChapterBoundaries() throws Exception {
        File rtf = tempFolder.newFile("doc.rtf");
        Files.writeString(rtf.toPath(), "{\\rtf1\\ansi{\\fonttbl{\\f0 Arial;}}\\f0 Hello \\b bold\\b0  world.\\par Second paragraph.}",
                StandardCharsets.UTF_8);
        List<NormalizedSample> rs = convert(rtf, "FILE");
        assertEquals(1, rs.size());
        String rtfText = rs.get(0).toFullText();
        assertTrue(rtfText.contains("Hello bold world."));
        assertTrue(rtfText.contains("Second paragraph."));
        assertFalse("font table must be skipped", rtfText.contains("Arial"));
        assertEquals("rtf", rs.get(0).getMetadata().get(eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SOURCE_FORMAT));

        File epub = tempFolder.newFile("book.epub");
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("META-INF/container.xml",
                "<?xml version=\"1.0\"?><container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                        + "<rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>");
        entries.put("OEBPS/content.opf",
                "<?xml version=\"1.0\"?><package xmlns=\"http://www.idpf.org/2007/opf\" unique-identifier=\"id\">"
                        + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>Test Book</dc:title></metadata>"
                        + "<manifest><item id=\"c1\" href=\"chap1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                        + "<item id=\"c2\" href=\"chap2.xhtml\" media-type=\"application/xhtml+xml\"/></manifest>"
                        + "<spine><itemref idref=\"c1\"/><itemref idref=\"c2\"/></spine></package>");
        entries.put("OEBPS/chap1.xhtml",
                "<?xml version=\"1.0\"?><html xmlns=\"http://www.w3.org/1999/xhtml\"><body>"
                        + "<h1>Chapter One</h1><p>First chapter body text.</p></body></html>");
        entries.put("OEBPS/chap2.xhtml",
                "<?xml version=\"1.0\"?><html xmlns=\"http://www.w3.org/1999/xhtml\"><body>"
                        + "<h1>Chapter Two</h1><ul><li>Item A</li><li>Item B</li></ul></body></html>");
        writeZip(epub, entries);
        List<NormalizedSample> es = convert(epub, "FILE");
        assertEquals(2, es.size());
        assertTrue(es.get(0).toFullText().contains("# Chapter One"));
        assertTrue(es.get(0).toFullText().contains("First chapter body text."));
        assertTrue(es.get(1).toFullText().contains("# Chapter Two"));
        assertTrue(es.get(1).toFullText().contains("- Item A"));
        assertEquals("epub", es.get(0).getMetadata().get(eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SOURCE_FORMAT));
        assertTrue(String.valueOf(es.get(0).getMetadata().get(eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata.SOURCE_LOCATION))
                .contains("chapter:1"));
    }

    private static String groupKeyForValidation(double valSplit) {
        for (int i = 0; i < 10000; i++) {
            String key = "leak-test-group-" + i;
            if (StreamingPreparationPipeline.partitionIsValidation("group:" + key, valSplit)) return key;
        }
        throw new IllegalStateException("no group key maps to validation bucket");
    }

    @Test
    public void duplicateAndDerivedGroupsAreNeverSplitAcrossPartitions() throws Exception {
        double valSplit = 0.5;
        String valGroup = groupKeyForValidation(valSplit);
        assertTrue(StreamingPreparationPipeline.partitionIsValidation("group:" + valGroup, valSplit));
        // Deterministic across calls and identical for every member of the group.
        for (int i = 0; i < 3; i++) {
            assertTrue(StreamingPreparationPipeline.partitionIsValidation("group:" + valGroup, valSplit));
        }
        // A different group could map to train or validation; the same key always maps same.
        String other = "another-group-key";
        boolean first = StreamingPreparationPipeline.partitionIsValidation(other, valSplit);
        assertEquals(first, StreamingPreparationPipeline.partitionIsValidation(other, valSplit));

        // Build JSONL records sharing partitionGroupKey metadata; both must land in validation.
        File dir = tempFolder.newFolder("group_test");
        String trainGroup = null;
        for (int i = 0; i < 10000; i++) {
            String k = "leak-test-train-" + i;
            if (!StreamingPreparationPipeline.partitionIsValidation("group:" + k, valSplit)) {
                trainGroup = k;
                break;
            }
        }
        assertNotNull(trainGroup);
        StringBuilder jsonl = new StringBuilder();
        for (int i = 0; i < 2; i++) {
            JSONObject meta = new JSONObject();
            meta.put("partitionGroupKey", valGroup);
            JSONObject rec = new JSONObject();
            rec.put("id", "g" + i);
            rec.put("text", "Derived variant number " + i + " sharing the same document group with distinct text content "
                    + i + " enough words to be a valid sample for partitioning verification.");
            rec.put("metadata", meta);
            jsonl.append(rec.toString()).append('\n');
        }
        JSONObject trainMeta = new JSONObject();
        trainMeta.put("partitionGroupKey", trainGroup);
        JSONObject trainRec = new JSONObject();
        trainRec.put("id", "t0");
        trainRec.put("text", "Independent training document text with its own group key for the train partition in this test.");
        trainRec.put("metadata", trainMeta);
        jsonl.append(trainRec.toString()).append('\n');
        Files.writeString(new File(dir, "group.jsonl").toPath(), jsonl.toString(), StandardCharsets.UTF_8);

        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setValidationSplitRatio(valSplit);
        DatasetPreparationService service = new DatasetPreparationService();
        DatasetPreparationResult result = service.prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")), ctx, tempFolder.newFolder("out_group"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        EvoDatasetArtifact artifact = result.getArtifact();
        JSONObject diag = artifact.getPreparationDiagnostics();
        assertTrue(diag.has("partitioning"));
        assertEquals("deterministic-group-hash", diag.getJSONObject("partitioning").optString("method"));
        assertEquals("both derived variants must be in validation",
                2, artifact.getValSamples().size());
        assertEquals("independent document must be in training", 1, artifact.getTrainSamples().size());
    }

    @Test
    public void nearDuplicatePairIsDetectedByStreamingDiskIndex() throws Exception {
        StringBuilder base = new StringBuilder();
        for (int i = 0; i < 500; i++) base.append("alpha beta gamma delta epsilon ").append(i).append(' ');
        String a = base.toString();
        String b = a.replaceFirst("alpha beta", "omega beta");
        long ha = PreparationDiagnostics.simhash(a);
        long hb = PreparationDiagnostics.simhash(b);
        System.out.println("[PHASE2-DEDUP] simhash hamming=" + Long.bitCount(ha ^ hb));
        File dir = tempFolder.newFolder("near_dup");
        Files.writeString(new File(dir, "a.txt").toPath(), a, StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "b.txt").toPath(), b, StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "unique.txt").toPath(),
                "Completely separate document discussing ocean currents, coral reefs and deep sea biology in detail with many unique words.",
                StandardCharsets.UTF_8);
        DatasetPreparationService service = new DatasetPreparationService();
        DatasetPreparationResult result = service.prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_near"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        JSONObject diag = result.getArtifact().getPreparationDiagnostics();
        assertTrue("near-duplicate pair must be detected and excluded: " + diag,
                diag.optInt("nearDuplicates", 0) >= 1);
        assertEquals(2, result.getRecordsAccepted());
        assertTrue(diag.has("deduplication"));
    }

    @Test
    public void jsonAdapterStreamsTopLevelArrayAndWrapperArray() throws Exception {
        StringBuilder arr = new StringBuilder("[");
        for (int i = 0; i < 60; i++) {
            if (i > 0) arr.append(',');
            arr.append("{\"id\":\"j").append(i).append("\",\"text\":\"JSON streaming record number ")
                    .append(i).append(" with unique words topic").append(i).append(" alpha beta gamma\"}");
        }
        arr.append(']');
        File jsonArray = tempFolder.newFile("array.json");
        Files.writeString(jsonArray.toPath(), arr.toString(), StandardCharsets.UTF_8);
        SourceAdapterRegistry reg = registry();
        DatasetSourceAdapter arrayAdapter = reg.findAdapter(new DatasetItem(true, jsonArray.getAbsolutePath(), "FILE"));
        assertTrue(arrayAdapter instanceof StreamingDatasetSourceAdapter);
        List<NormalizedSample> arraySamples = arrayAdapter.convert(
                new DatasetItem(true, jsonArray.getAbsolutePath(), "FILE"), new DatasetPreparationContext(0, null));
        assertEquals(60, arraySamples.size());
        assertTrue(arraySamples.get(59).toFullText().contains("record number 59"));

        // Wrapper object with metadata object before the data array and a nested array value
        // inside metadata to exercise skip logic.
        File wrapper = tempFolder.newFile("wrapper.json");
        Files.writeString(wrapper.toPath(),
                "{\"meta\":{\"tags\":[\"a\",\"b\"],\"nested\":{\"x\":1}},"
                        + "\"data\":[{\"id\":\"w0\",\"text\":\"Wrapper record zero about astronomy and stars.\"},"
                        + "{\"id\":\"w1\",\"text\":\"Wrapper record one about chemistry and molecules.\"}]}",
                StandardCharsets.UTF_8);
        DatasetSourceAdapter wrapperAdapter = reg.findAdapter(new DatasetItem(true, wrapper.getAbsolutePath(), "FILE"));
        List<NormalizedSample> wrapperSamples = wrapperAdapter.convert(
                new DatasetItem(true, wrapper.getAbsolutePath(), "FILE"), new DatasetPreparationContext(0, null));
        assertEquals(2, wrapperSamples.size());
        assertTrue(wrapperSamples.get(0).toFullText().contains("Wrapper record zero"));
        assertTrue(wrapperSamples.get(1).toFullText().contains("Wrapper record one"));

        // Single root object without a record array must still parse as one record.
        File single = tempFolder.newFile("single.json");
        Files.writeString(single.toPath(), "{\"id\":\"s1\",\"text\":\"Single root JSON record with content.\"}",
                StandardCharsets.UTF_8);
        List<NormalizedSample> singleSamples = reg.findAdapter(new DatasetItem(true, single.getAbsolutePath(), "FILE"))
                .convert(new DatasetItem(true, single.getAbsolutePath(), "FILE"), new DatasetPreparationContext(0, null));
        assertTrue(singleSamples.size() == 1 && singleSamples.get(0).toFullText().contains("Single root JSON"));
    }

    @Test
    public void preparationIsDeterministicAndCacheReuseMatchesFreshBuild() throws Exception {
        File sources = tempFolder.newFolder("determinism_sources");
        for (int i = 0; i < 20; i++) {
            Files.writeString(new File(sources, String.format("doc_%02d.txt", i)).toPath(),
                    "Deterministic document " + i + " exploring history, architecture, science and literature with unique words w"
                            + i + " and additional content for several records in the corpus.",
                    StandardCharsets.UTF_8);
        }
        DatasetItem folder = new DatasetItem(true, sources.getAbsolutePath(), "FOLDER");
        DatasetPreparationContext ctx1 = new DatasetPreparationContext(0, null);
        ctx1.setValidationSplitRatio(0.25);
        DatasetPreparationResult r1 = new DatasetPreparationService().prepareDatasets(
                List.of(folder), ctx1, tempFolder.newFolder("det_run1"));
        DatasetPreparationContext ctx2 = new DatasetPreparationContext(0, null);
        ctx2.setValidationSplitRatio(0.25);
        DatasetPreparationResult r2 = new DatasetPreparationService().prepareDatasets(
                List.of(folder), ctx2, tempFolder.newFolder("det_run2"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, r1.getStatus());
        assertEquals(DatasetPreparationResult.Status.SUCCESS, r2.getStatus());
        assertEquals("same recorded records", r1.getRecordsRead(), r2.getRecordsRead());
        assertEquals("same accepted records", r1.getRecordsAccepted(), r2.getRecordsAccepted());
        assertEquals("same train/val split counts", r1.getTrainSamplesCount(), r2.getTrainSamplesCount());
        assertEquals(r1.getValSamplesCount(), r2.getValSamplesCount());
        EvoDatasetArtifact a1 = EvoDatasetArtifact.load(new File(r1.getOutputPath()));
        EvoDatasetArtifact a2 = EvoDatasetArtifact.load(new File(r2.getOutputPath()));
        assertNotNull(a1);
        assertNotNull(a2);
        assertEquals("train data must be bit-identical across independent runs",
                a1.getDataSha256(), a2.getDataSha256());
        assertEquals("validation data must be bit-identical across independent runs",
                a1.getValSha256(), a2.getValSha256());

        // Second call in the same output directory hits the content cache; cached artifact
        // must match the fresh artifact's data/val hashes and record counts.
        DatasetPreparationContext ctx3 = new DatasetPreparationContext(0, null);
        ctx3.setValidationSplitRatio(0.25);
        File reuseDir = tempFolder.newFolder("det_reuse");
        DatasetPreparationResult first = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, sources.getAbsolutePath(), "FOLDER")), ctx3, reuseDir);
        DatasetPreparationContext ctx4 = new DatasetPreparationContext(0, null);
        ctx4.setValidationSplitRatio(0.25);
        DatasetPreparationResult cached = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, sources.getAbsolutePath(), "FOLDER")), ctx4, reuseDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, cached.getStatus());
        EvoDatasetArtifact cachedArtifact = EvoDatasetArtifact.load(new File(cached.getOutputPath()));
        assertEquals(first.getRecordsAccepted(), cached.getRecordsAccepted());
        assertEquals(a1.getDataSha256(), cachedArtifact.getDataSha256());
        assertEquals(a1.getValSha256(), cachedArtifact.getValSha256());
    }

    @Test
    public void cancelledOrFailedPreparationPreservesPreviousValidArtifact() throws Exception {
        File goodSource = tempFolder.newFile("good_source.txt");
        Files.writeString(goodSource.toPath(),
                "Previous valid dataset document with enough distinct words for preparation testing.", StandardCharsets.UTF_8);
        File outDir = tempFolder.newFolder("preserve_out");
        DatasetPreparationResult initial = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, goodSource.getAbsolutePath(), "FILE")),
                new DatasetPreparationContext(0, null), outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, initial.getStatus());
        File artifactFile = new File(initial.getOutputPath());
        byte[] originalBytes = Files.readAllBytes(artifactFile.toPath());

        // Failure path: unsupported/empty source targeting the same artifact must fail
        // without overwriting the previously valid .evodata.
        File emptyDir = tempFolder.newFolder("empty_source_dir");
        DatasetPreparationContext failCtx = new DatasetPreparationContext(0, null);
        failCtx.setTargetOutputFile(artifactFile);
        DatasetPreparationResult failed = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, emptyDir.getAbsolutePath(), "FOLDER")), failCtx, outDir);
        assertEquals(DatasetPreparationResult.Status.FAILED, failed.getStatus());
        assertTrue("previous valid artifact must remain byte-identical after failure",
                java.util.Arrays.equals(originalBytes, Files.readAllBytes(artifactFile.toPath())));

        // Cancellation path: cancelled before any work begins, previous artifact untouched.
        DatasetPreparationContext cancelCtx = new DatasetPreparationContext(0, null);
        cancelCtx.setTargetOutputFile(artifactFile);
        cancelCtx.setCancellationSupplier(() -> true);
        DatasetPreparationResult cancelled = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, goodSource.getAbsolutePath(), "FILE")), cancelCtx, outDir);
        assertEquals(DatasetPreparationResult.Status.CANCELLED, cancelled.getStatus());
        assertTrue("previous valid artifact must remain byte-identical after cancellation",
                java.util.Arrays.equals(originalBytes, Files.readAllBytes(artifactFile.toPath())));
        assertEquals("artifact must still load cleanly", EvoDatasetArtifact.Status.READY,
                EvoDatasetArtifact.load(artifactFile).getStatus());
    }
}
