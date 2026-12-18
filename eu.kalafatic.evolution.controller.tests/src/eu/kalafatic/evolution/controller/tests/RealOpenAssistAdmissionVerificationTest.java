package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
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
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Real-data verification against the actual OASST/OpenAssist source (the corpus from the
 * 20261217-0547_task incident). Proves that the resulting canonical .evodata passes Forge
 * admission without any manual warning-policy configuration, and that the official
 * validation partition remains isolated from training.
 */
public class RealOpenAssistAdmissionVerificationTest {

    private static final File TRAIN = new File(
            "/home/petr/workspace/forge-input/OpenAssist/oasst1/train-00000-of-00001-b42a775f407cee45.parquet");
    private static final File VALIDATION = new File(
            "/home/petr/workspace/forge-input/OpenAssist/oasst1/validation-00000-of-00001-134b8fd0c89408b6.parquet");

    @Test
    public void openAssistAdmitsWithoutWarningBypassAndValidationStaysIsolated() throws Exception {
        Assume.assumeTrue("OpenAssist source is unavailable", TRAIN.isFile() && VALIDATION.isFile());
        long trainSizeBefore = TRAIN.length();
        long valSizeBefore = VALIDATION.length();

        File outDir = new File("/tmp/opencode/openassist-verification-" + System.currentTimeMillis());
        assertTrue(outDir.mkdirs());

        // Preserve official partitions: request no deterministic split.
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, msg -> {});
        ctx.setValidationSplitRatio(0.0);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, TRAIN.getAbsolutePath(), "FILE"),
                        new DatasetItem(true, VALIDATION.getAbsolutePath(), "FILE")),
                ctx, outDir);
        assertEquals("OpenAssist preparation must succeed: " + result.getErrors(),
                DatasetPreparationResult.Status.SUCCESS, result.getStatus());

        File artifactFile = new File(result.getOutputPath());
        assertTrue(artifactFile.isFile());
        EvoDatasetArtifact artifact = EvoDatasetArtifact.load(artifactFile);
        assertNotNull(artifact);
        long trainCount = artifact.getReportedTrainSampleCount();
        long valCount = artifact.getReportedValSampleCount();
        System.out.println("[OPENASSIST-REAL] accepted=" + result.getRecordsAccepted()
                + " rejected=" + result.getRecordsRejected()
                + " duplicates=" + result.getDuplicateCount()
                + " train=" + trainCount + " val=" + valCount);

        assertTrue("OpenAssist training partition must be non-empty", trainCount > 0);
        assertTrue("OpenAssist official validation partition must be non-empty", valCount > 0);

        // Every validation record must originate from the official validation partition.
        int validationRecords = 0;
        for (NormalizedSample s : new StreamingNormalizedData(artifactFile, "val_data.jsonl")) {
            validationRecords++;
            String split = String.valueOf(s.getMetadata().get("sourceSplit"));
            String path = String.valueOf(s.getMetadata().get("sourcePath"));
            assertTrue("official validation records must be labelled validation: split=" + split + " path=" + path,
                    "validation".equals(split)
                            || path.toLowerCase(Locale.ROOT).contains("validation"));
        }
        assertEquals(valCount, validationRecords);

        // Qualification + tokenizer evaluation over the training partition only.
        StringBuilder sample = new StringBuilder();
        for (NormalizedSample s : new StreamingNormalizedData(artifactFile, "data.jsonl")) {
            String t = s.toFullText();
            if (t != null && !t.isBlank()) sample.append(t).append("\n\n");
            if (sample.length() >= 2_000_000) break;
        }
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(sample.toString(), 1728);
        JSONObject updated = DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(
                artifactFile, tokenizer, "SimpleBPETokenizer", "2.0",
                List.of("<unk>", "<s>", "</s>", "<pad>", "<eos>", "<bos>", "<|endoftext|>"), 512);
        assertNotNull(updated);

        EvoDatasetArtifact after = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        JSONObject qual = after.getQualificationReport();
        System.out.println("[OPENASSIST-REAL] verdict=" + qual.optString("verdict")
                + " warnings=" + qual.optJSONArray("warnings")
                + " tokenizer=" + qual.optJSONObject("tokenizerCompatibility"));

        // Admission without any warning-policy configuration must succeed.
        DatasetAdmissionGate.Result admission = DatasetAdmissionGate.evaluate(artifactFile, false);
        System.out.println("[OPENASSIST-REAL] admission=" + admission.summary());
        assertTrue("OpenAssist must be admitted without a global warning bypass: " + admission.summary(),
                admission.isAdmitted());

        // Pre-tokenizer basic admission must agree.
        DatasetAdmissionGate.Result pre = DatasetAdmissionGate.evaluatePreTokenizer(artifactFile,
                DatasetAdmissionGate.WarningPolicy.strict("strict-default"));
        assertTrue("pre-tokenizer admission must agree", pre.isAdmitted());

        // Originals untouched.
        assertEquals("train parquet unchanged", trainSizeBefore, TRAIN.length());
        assertEquals("validation parquet unchanged", valSizeBefore, VALIDATION.length());
    }
}
