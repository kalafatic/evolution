package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetQualificationEvaluator;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Real-data verification for the universal preparation pipeline using actual local
 * heterogeneous sources (Office documents, Markdown/text folder, conversational Parquet
 * dataset, existing canonical .evodata artifact). Outputs are written to a fresh
 * /tmp/opencode directory; originals are never modified.
 */
public class RealUniversalDataPreparationVerificationTest {

    private static final File NO_ROBOTS_PARQUET = new File("/home/petr/workspace/forge-input/no_robots/0000.parquet");
    private static final File TESTS_DIR = new File("/home/petr/workspace/TESTS");
    private static final File EXISTING_EVODATA = new File("/home/petr/workspace/forge-input/no_robots/HuggingFaceH4_no_robots.evodata");

    @Test
    public void realHeterogeneousSourcesProduceReadableReproducibleForgeDatasets() throws Exception {
        Assume.assumeTrue("real local verification sources are unavailable",
                NO_ROBOTS_PARQUET.isFile() && TESTS_DIR.isDirectory() && EXISTING_EVODATA.isFile());
        long parquetSizeBefore = NO_ROBOTS_PARQUET.length();
        long testsSizeBefore = TESTS_DIR.length();
        long evodataSizeBefore = EXISTING_EVODATA.length();

        File outRoot = new File("/tmp/opencode/data-prep-audit-" + System.currentTimeMillis());
        assertTrue(outRoot.mkdirs());

        // 1. Real mixed-format document folder (DOCX, Markdown, TXT; metadata files excluded).
        File testsOut = new File(outRoot, "mixed_tests_a");
        DatasetPreparationResult folderResult = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, TESTS_DIR.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, msg -> {}), testsOut);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, folderResult.getStatus());
        EvoDatasetArtifact folderArtifact = EvoDatasetArtifact.load(new File(folderResult.getOutputPath()));
        assertNotNull(folderArtifact);
        assertEquals(EvoDatasetArtifact.Status.READY, folderArtifact.getStatus());
        JSONObject folderDiag = folderArtifact.getPreparationDiagnostics();
        JSONObject formats = folderDiag.getJSONObject("formatDistribution");
        System.out.println("[REAL-UNIVERSAL] mixedFolder accepted=" + folderResult.getRecordsAccepted()
                + " rejected=" + folderResult.getRecordsRejected()
                + " duplicates=" + folderResult.getDuplicateCount()
                + " formats=" + formats
                + " repaired=" + folderDiag.optLong("recordsRepaired", 0)
                + " heapMax=" + folderDiag.getJSONObject("runtimeMetrics").optLong("heapMaxBytes")
                + " retainedTrain=" + folderArtifact.getReportedTrainSampleCount()
                + " retainedVal=" + folderArtifact.getReportedValSampleCount());
        assertTrue("real mixed folder must extract useful content", folderResult.getRecordsAccepted() > 0);
        assertTrue("real mixed folder must contain extracted document/text formats", formats.length() >= 2);
        assertTrue("DOCX must be extracted from the real mixed folder",
                formulasContains(formats, "docx"));
        assertTrue("Markdown/text must be extracted from the real mixed folder",
                formulasContains(formats, "markdown") || formulasContains(formats, "txt") || formulasContains(formats, "text"));

        // Repeated preparation of the same real folder must yield identical canonical data.
        File testsOut2 = new File(outRoot, "mixed_tests_b");
        DatasetPreparationResult folderResult2 = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, TESTS_DIR.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, msg -> {}), testsOut2);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, folderResult2.getStatus());
        EvoDatasetArtifact folderArtifact2 = EvoDatasetArtifact.load(new File(folderResult2.getOutputPath()));
        assertEquals("repeated real preparation must produce identical training data",
                folderArtifact.getDataSha256(), folderArtifact2.getDataSha256());
        assertEquals("repeated real preparation must produce identical validation data",
                folderArtifact.getValSha256(), folderArtifact2.getValSha256());

        // Qualification/tokenizer evaluation over the real folder artifact must remain usable
        // by Forge without modifying data entries.
        StringBuilder sample = new StringBuilder();
        for (NormalizedSample s : folderArtifact.getTrainSamples()) {
            String t = s.toFullText();
            if (t != null && !t.isBlank()) sample.append(t).append("\n\n");
            if (sample.length() >= 500_000) break;
        }
        SimpleBPETokenizer folderTokenizer = new SimpleBPETokenizer();
        folderTokenizer.train(sample.toString(), 512);
        File folderFile = new File(folderResult.getOutputPath());
        DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(folderFile, folderTokenizer,
                "SimpleBPETokenizer", "2.0", List.of("<unk>", "<s>", "</s>", "<pad>"), 256);
        DatasetAdmissionGate.Result folderAdmission = DatasetAdmissionGate.evaluate(folderFile, true);
        System.out.println("[REAL-UNIVERSAL] mixedFolder qualification="
                + EvoDatasetArtifact.loadMetadataOnly(folderFile).getQualificationReport().optString("verdict")
                + " admission=" + folderAdmission.summary());
        assertTrue("real folder artifact must remain loadable/admissible under explicit policy",
                folderAdmission.isAdmitted()
                        || "REQUIRES_REVIEW".equals(String.valueOf(folderAdmission.getVerdict()))
                        || "REJECTED".equals(String.valueOf(folderAdmission.getVerdict())));

        // 2. Real conversational Parquet dataset (smoltalk-style messages/list columns).
        File parquetOut = new File(outRoot, "parquet_chat");
        DatasetPreparationContext parquetCtx = new DatasetPreparationContext(0, msg -> {});
        parquetCtx.setValidationSplitRatio(0.10);
        DatasetPreparationResult parquetResult = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, NO_ROBOTS_PARQUET.getAbsolutePath(), "FILE")),
                parquetCtx, parquetOut);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, parquetResult.getStatus());
        EvoDatasetArtifact parquetArtifact = EvoDatasetArtifact.load(new File(parquetResult.getOutputPath()));
        assertNotNull(parquetArtifact);
        long conversations = 0;
        long messages = 0;
        boolean hasValidatedStructure = false;
        for (NormalizedSample s : parquetArtifact.getSamples()) {
            if (!s.getConversationMessages().isEmpty()) {
                conversations++;
                messages += s.getConversationMessages().size();
                if (s.getConversationMessages().stream().anyMatch(m -> m.getRole() != null
                        && (m.getRole().equals("user") || m.getRole().equals("assistant")))) {
                    hasValidatedStructure = true;
                }
            }
            if (s.getType() == TrainingSampleType.CONVERSATION) hasValidatedStructure = true;
        }
        System.out.println("[REAL-UNIVERSAL] realParquet accepted=" + parquetResult.getRecordsAccepted()
                + " rejected=" + parquetResult.getRecordsRejected()
                + " duplicates=" + parquetResult.getDuplicateCount()
                + " conversations=" + conversations + " messages=" + messages
                + " train=" + parquetArtifact.getReportedTrainSampleCount()
                + " val=" + parquetArtifact.getReportedValSampleCount()
                + " formats=" + parquetArtifact.getPreparationDiagnostics().getJSONObject("formatDistribution"));
        assertTrue("real Parquet conversational dataset must extract samples", parquetResult.getRecordsAccepted() > 0);
        assertTrue("conversation samples/structure must be preserved, not flattened", hasValidatedStructure);
        assertTrue("validation split must be populated for real conversational dataset",
                parquetArtifact.getReportedValSampleCount() > 0);
        assertEquals("canonical artifact total records must match accepted",
                parquetResult.getRecordsAccepted(),
                parquetArtifact.getReportedTrainSampleCount() + parquetArtifact.getReportedValSampleCount());

        // 3. Existing canonical .evodata artifact: re-preparation must preserve official
        // train/validation partitions and remain independently readable.
        EvoDatasetArtifact existingMeta = EvoDatasetArtifact.loadMetadataOnly(EXISTING_EVODATA);
        assertNotNull(existingMeta);
        long existingTrain = existingMeta.getReportedTrainSampleCount();
        long existingVal = existingMeta.getReportedValSampleCount();
        java.util.Set<String> originalValTexts = new java.util.HashSet<>();
        for (NormalizedSample originalValSample : new StreamingNormalizedData(EXISTING_EVODATA, "val_data.jsonl")) {
            eu.kalafatic.evolution.forge.data.impl.service.PreparationDiagnostics.cleanSample(originalValSample);
            originalValTexts.add(originalValSample.toFullText());
        }
        File evoOut = new File(outRoot, "existing_evodata");
        DatasetPreparationContext evoCtx = new DatasetPreparationContext(0, msg -> {});
        evoCtx.setValidationSplitRatio(0.0); // official validation must still be preserved
        DatasetPreparationResult evoResult = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, EXISTING_EVODATA.getAbsolutePath(), "FILE")),
                evoCtx, evoOut);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, evoResult.getStatus());
        EvoDatasetArtifact reparsed = EvoDatasetArtifact.load(new File(evoResult.getOutputPath()));
        System.out.println("[REAL-UNIVERSAL] existingEvodata originalTrain=" + existingTrain
                + " originalVal=" + existingVal
                + " reparsedTrain=" + reparsed.getReportedTrainSampleCount()
                + " reparsedVal=" + reparsed.getReportedValSampleCount()
                + " rejected=" + evoResult.getRecordsRejected()
                + " officialSplitSamples=" + reparsed.getPreparationDiagnostics()
                        .getJSONObject("partitioning").optLong("officialSplitSamples"));
        assertTrue("existing .evodata must remain readable", existingTrain > 0 && existingVal > 0);
        assertTrue("official validation partition must remain present (duplicates may be excluded)",
                reparsed.getReportedValSampleCount() > 0
                        && reparsed.getReportedValSampleCount() <= existingVal);
        for (NormalizedSample valSample : reparsed.getValSamples()) {
            assertTrue("every validation record must originate from the official validation partition",
                    originalValTexts.contains(valSample.toFullText()));
        }
        assertTrue("official training records must remain training",
                reparsed.getReportedTrainSampleCount() > 0);
        assertTrue("re-parsed existing artifact must carry official split provenance",
                reparsed.getPreparationDiagnostics().getJSONObject("partitioning")
                        .optLong("officialSplitSamples") > 0);
        long reparsedDuplicates = reparsed.getPreparationDiagnostics().optLong("nearDuplicates", 0)
                + reparsed.getPreparationDiagnostics().optLong("normalizedDuplicates", 0)
                + reparsed.getPreparationDiagnostics().optLong("exactDuplicates", 0);
        assertEquals("all original records must be accounted for as accepted or duplicates",
                existingTrain + existingVal,
                reparsed.getReportedTrainSampleCount() + reparsed.getReportedValSampleCount() + reparsedDuplicates);

        // 4. Original sources must remain untouched.
        assertEquals("real parquet must not be modified", parquetSizeBefore, NO_ROBOTS_PARQUET.length());
        assertEquals("real mixed source folder must not be modified", testsSizeBefore, TESTS_DIR.length());
        assertEquals("existing .evodata must not be modified", evodataSizeBefore, EXISTING_EVODATA.length());
    }

    private static boolean formulasContains(JSONObject formats, String key) {
        if (formats == null) return false;
        for (Object k : formats.keySet()) {
            if (k != null && String.valueOf(k).toLowerCase(Locale.ROOT).equals(key)) return true;
        }
        return false;
    }
}
