package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 canonical .evodata integrity verification: schema compatibility, metadata,
 * language and provenance preservation, partition counts, data/validation SHA-256 values,
 * deterministic output, artifact loading and Forge streaming consumption contract.
 */
public class CanonicalArtifactIntegrityTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static Map<String, byte[]> readZipEntries(File zip) throws Exception {
        Map<String, byte[]> map = new HashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (!e.isDirectory()) map.put(e.getName(), zis.readAllBytes());
                zis.closeEntry();
            }
        }
        return map;
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static int lineCount(byte[] data) {
        int c = 0;
        for (byte b : data) if (b == '\n') c++;
        return c;
    }

    @Test
    public void canonicalArtifactPreservesMetadataLanguageProvenanceAndChecksums() throws Exception {
        File dir = tempFolder.newFolder("integrity_sources");
        // JSONL with explicit language/category/custom metadata/quality
        File jsonl = new File(dir, "records.jsonl");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            JSONObject meta = new JSONObject();
            meta.put("customKey", "customValue" + i);
            JSONObject rec = new JSONObject();
            rec.put("id", "rec-" + i);
            rec.put("text", "Tento dokument číslo " + i + " popisuje architekturu systému a ukládání dat na disk s jedinečným obsahem marker" + i + ".");
            rec.put("language", "cs");
            rec.put("category", "technical");
            rec.put("qualityScore", 0.9);
            rec.put("metadata", meta);
            sb.append(rec).append('\n');
        }
        Files.writeString(jsonl.toPath(), sb.toString(), StandardCharsets.UTF_8);
        File md = new File(dir, "guide.md");
        Files.writeString(md.toPath(), "# Guide\n\nUnicode café naïve résumé — markdown structure preserved.\n\n- item one\n- item two\n",
                StandardCharsets.UTF_8);

        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setValidationSplitRatio(0.25);
        File out1 = tempFolder.newFolder("integrity_out1");
        File out2 = tempFolder.newFolder("integrity_out2");
        DatasetPreparationResult r1 = new DatasetPreparationService().prepareDatasets(
                java.util.List.of(new DatasetItem(true, jsonl.getAbsolutePath(), "FILE"),
                        new DatasetItem(true, md.getAbsolutePath(), "FILE")), ctx, out1);
        DatasetPreparationResult r2 = new DatasetPreparationService().prepareDatasets(
                java.util.List.of(new DatasetItem(true, jsonl.getAbsolutePath(), "FILE"),
                        new DatasetItem(true, md.getAbsolutePath(), "FILE")), new DatasetPreparationContext(0, null), out2);
        // Second context defaults valSplit .02; set same before use? recreate with same split
        DatasetPreparationContext ctx2 = new DatasetPreparationContext(0, null);
        ctx2.setValidationSplitRatio(0.25);
        DatasetPreparationResult r2b = new DatasetPreparationService().prepareDatasets(
                java.util.List.of(new DatasetItem(true, jsonl.getAbsolutePath(), "FILE"),
                        new DatasetItem(true, md.getAbsolutePath(), "FILE")), ctx2, out2);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, r1.getStatus());
        assertEquals(DatasetPreparationResult.Status.SUCCESS, r2b.getStatus());

        File artifactFile = new File(r1.getOutputPath());
        Map<String, byte[]> entries = readZipEntries(artifactFile);
        assertTrue(entries.containsKey("metadata.json"));
        assertTrue(entries.containsKey("data.jsonl"));
        assertTrue(entries.containsKey("val_data.jsonl"));
        assertTrue(entries.containsKey("report.txt"));
        JSONObject meta = new JSONObject(new String(entries.get("metadata.json"), StandardCharsets.UTF_8));
        assertEquals("1.1", meta.getString("formatVersion"));
        assertEquals("READY", meta.getString("status"));

        // Checksum verification: data/val metadata SHA-256 values must match archived bytes and artifact accessors.
        String dataSha = sha256(entries.get("data.jsonl"));
        String valSha = sha256(entries.get("val_data.jsonl"));
        assertEquals(dataSha, meta.getJSONObject("files").getJSONObject("data.jsonl").getString("sha256"));
        assertEquals(valSha, meta.getJSONObject("files").getJSONObject("val_data.jsonl").getString("sha256"));
        assertEquals(entries.get("data.jsonl").length, meta.getJSONObject("files").getJSONObject("data.jsonl").getLong("bytes"));
        assertEquals(entries.get("val_data.jsonl").length, meta.getJSONObject("files").getJSONObject("val_data.jsonl").getLong("bytes"));
        EvoDatasetArtifact loaded = EvoDatasetArtifact.load(artifactFile);
        assertNotNull(loaded);
        assertEquals(EvoDatasetArtifact.Status.READY, loaded.getStatus());
        assertEquals(dataSha, loaded.getDataSha256());
        assertEquals(valSha, loaded.getValSha256());
        assertTrue(loaded.getDatasetFingerprint().startsWith("sha256:"));
        String expectedFp = "sha256:" + sha256((dataSha + "|" + valSha).getBytes(StandardCharsets.UTF_8));
        assertEquals("dataset fingerprint must cover both train and validation checksums",
                expectedFp, loaded.getDatasetFingerprint());

        // Partition counts: metadata counts, report counts and actual JSONL line counts must agree.
        long trainCount = meta.optLong("trainSamples", -1);
        long valCount = meta.optLong("valSamples", -1);
        assertTrue(trainCount > 0);
        assertTrue(valCount > 0);
        assertEquals(trainCount + valCount, r1.getRecordsAccepted());
        assertEquals(trainCount, lineCount(entries.get("data.jsonl")));
        assertEquals(valCount, lineCount(entries.get("val_data.jsonl")));
        assertEquals(trainCount, loaded.getReportedTrainSampleCount());
        assertEquals(valCount, loaded.getReportedValSampleCount());
        EvoDatasetArtifact metadataOnly = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        assertTrue("metadata-only load must keep samples lazy", metadataOnly.isLazySamplesPending());
        assertFalse("metadata-only load must not materialize samples", metadataOnly.hasMaterializedSamples());
        assertEquals(trainCount, metadataOnly.getReportedTrainSampleCount());
        assertEquals(valCount, metadataOnly.getReportedValSampleCount());
        assertEquals(dataSha, metadataOnly.getDataSha256());
        assertEquals(loaded.getTrainSamples().size(), lineCount(entries.get("data.jsonl")));
        assertEquals(loaded.getValSamples().size(), lineCount(entries.get("val_data.jsonl")));

        // Metadata/language/provenance preservation on loaded samples.
        int jsonlSamples = 0, mdSamples = 0;
        for (NormalizedSample s : loaded.getSamples()) {
            Object fmt = s.getMetadata().get(CanonicalSampleMetadata.SOURCE_FORMAT);
            if ("jsonl".equals(fmt)) {
                jsonlSamples++;
                assertEquals("cs", s.getLanguage());
                assertEquals("technical", s.getCategory());
                assertTrue(s.getQualityScore() >= 0.9);
                assertTrue(s.getMetadata().containsKey("customKey"));
                assertEquals("cs", s.getMetadata().get("detectedLanguage"));
                assertTrue(s.getMetadata().get("languageConfidence") instanceof Number);
                assertEquals("latin", s.getMetadata().get("detectedScript"));
                assertNotNull(s.getMetadata().get(CanonicalSampleMetadata.SOURCE_PATH));
                assertTrue(s.getMetadata().get(CanonicalSampleMetadata.TRANSFORMATIONS).toString().contains("jsonl"));
                assertNotNull(s.getMetadata().get("partition"));
                assertTrue(String.valueOf(s.getMetadata().get("partitionGroupKey")).startsWith("doc:"));
            } else if ("markdown".equals(fmt)) {
                mdSamples++;
                assertTrue(s.toFullText().contains("café naïve"));
                assertTrue(s.toFullText().contains("# Guide"));
                assertNotNull(s.getMetadata().get(CanonicalSampleMetadata.EXTRACTION_CONFIDENCE));
            }
        }
        assertEquals("all JSONL records must be preserved", 12, jsonlSamples);
        assertEquals("markdown record preserved", 1, mdSamples);
        JSONObject prep = meta.getJSONObject("preparation");
        assertTrue(prep.getJSONObject("leakageReport").getBoolean("verified"));
        assertTrue(prep.has("performance"));
        assertTrue(prep.has("languageDistribution"));
        assertTrue(prep.optBoolean("streaming"));

        // Deterministic output across independent runs (same split/config).
        Map<String, byte[]> entries2 = readZipEntries(new File(r2b.getOutputPath()));
        assertEquals("data.jsonl must be deterministic", dataSha, sha256(entries2.get("data.jsonl")));
        assertEquals("val_data.jsonl must be deterministic", valSha, sha256(entries2.get("val_data.jsonl")));
        assertEquals(entries.get("metadata.json").length > 0, true);

        // Forge streaming contract: StreamingNormalizedData can consume both partitions without load().
        int streamed = 0;
        for (NormalizedSample ignored : new StreamingNormalizedData(artifactFile, "data.jsonl", "val_data.jsonl")) {
            streamed++;
        }
        assertEquals((int) (trainCount + valCount), streamed);
        // Loaded artifact list count matches streamed count.
        assertFalse(loaded.getSamples().isEmpty());
    }
}
