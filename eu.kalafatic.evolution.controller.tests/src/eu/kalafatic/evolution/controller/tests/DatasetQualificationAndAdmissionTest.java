package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetQualificationEvaluator;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 4 dataset qualification contract + Forge admission gate verification.
 */
public class DatasetQualificationAndAdmissionTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void qualificationReportPersistedAndTokenizerEvaluationUpdatesAtomically() throws Exception {
        File sourceDir = tempFolder.newFolder("qualification_source");
        String[] bank = {"system", "module", "pipeline", "record", "data", "sample", "quality", "report",
                "engine", "process", "storage", "memory", "index", "archive", "stream", "checksum",
                "analysis", "design", "service", "client", "network", "monitor", "status", "result",
                "method", "object", "signal", "schedule", "vector", "matrix", "parser", "format",
                "structure", "content", "document", "language", "review", "verify", "collect", "measure",
                "the", "and", "of", "to", "in", "is", "for", "with", "that", "on", "as", "by", "from",
                "this", "are", "be", "or", "it", "we", "can", "when", "each", "every", "after", "while"};
        List<String> corpusParts = new ArrayList<>();
        java.util.Random rnd = new java.util.Random(424242L);
        for (int i = 0; i < 160; i++) {
            StringBuilder sb = new StringBuilder();
            for (int s = 0; s < 6; s++) {
                sb.append(Character.toUpperCase(bank[rnd.nextInt(bank.length - 24)].charAt(0)))
                        .append(bank[rnd.nextInt(bank.length - 24)].substring(1));
                for (int w = 0; w < 8; w++) {
                    sb.append(' ').append(bank[rnd.nextInt(bank.length)]);
                }
                sb.append(s == 5 ? ". Token" + Long.toHexString(i * 2654435761L) + "."
                        : ". ");
            }
            String text = "Document " + i + ": " + sb;
            File f = new File(sourceDir, String.format("doc_%03d.txt", i));
            Files.writeString(f.toPath(), text, StandardCharsets.UTF_8);
            corpusParts.add(text);
        }
        File outDir = tempFolder.newFolder("qualification_out");
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, sourceDir.getAbsolutePath(), "FOLDER")), ctx, outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        File artifactFile = new File(result.getOutputPath());
        assertTrue(artifactFile.isFile());
        assertEquals(160, result.getRecordsAccepted());

        EvoDatasetArtifact metadata = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        JSONObject report = metadata.getQualificationReport();
        assertNotNull("qualification report must be persisted inside .evodata", report);
        assertEquals(DatasetQualification.SCHEMA_VERSION, report.optString("schemaVersion"));
        assertTrue(report.has("contentQuality"));
        assertTrue(report.has("naturalLanguage"));
        assertTrue(report.has("trainValidation"));
        assertTrue(report.has("leakage"));
        assertTrue(report.has("tokenizerCompatibility"));
        assertTrue(report.optJSONObject("naturalLanguage").optLong("sampleRecords") > 0);
        assertEquals("NOT_EVALUATED",
                report.optJSONObject("tokenizerCompatibility").optString("status"));
        assertTrue(report.optLong("acceptedRecords") == 160);
        String fingerprintBefore = metadata.getDatasetFingerprint();
        assertEquals(fingerprintBefore, report.optString("datasetFingerprint"));
        String dataShaBefore = metadata.getDataSha256();
        String valShaBefore = metadata.getValSha256();

        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(String.join(" ", corpusParts), 256);
        JSONObject updated = DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(
                artifactFile, tokenizer, "SimpleBPETokenizer", "2.0",
                List.of("<unk>", "<s>", "</s>", "<pad>"), 128);
        assertNotNull(updated);
        assertEquals("EVALUATED", updated.optJSONObject("tokenizerCompatibility").optString("status"));
        assertTrue(updated.optJSONObject("tokenizerCompatibility").optLong("sampledDocuments") > 0);
        assertTrue(updated.has("verdict"));
        // warningDetails must be refreshed with the warnings array after tokenizer evaluation.
        org.json.JSONArray updatedWarningDetails = updated.optJSONArray("warningDetails");
        assertNotNull("structured warning details must be persisted", updatedWarningDetails);
        for (int i = 0; i < updatedWarningDetails.length(); i++) {
            assertFalse("evaluated tokenizer warning must not remain stale in warningDetails",
                    "TOKENIZER_NOT_EVALUATED".equals(updatedWarningDetails.getJSONObject(i).optString("code")));
        }

        EvoDatasetArtifact reloaded = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        assertEquals("SimpleBPETokenizer", reloaded.getTokenizerType());
        assertEquals(tokenizer.getVocabSize(), reloaded.getTokenizerVocabSize());
        assertEquals(fingerprintBefore, reloaded.getDatasetFingerprint());
        assertEquals(dataShaBefore, reloaded.getDataSha256());
        assertEquals(valShaBefore, reloaded.getValSha256());
        JSONObject reloadedReport = reloaded.getQualificationReport();
        assertEquals("EVALUATED", reloadedReport.optJSONObject("tokenizerCompatibility").optString("status"));
        assertEquals(fingerprintBefore, reloadedReport.optString("datasetFingerprint"));
        // Tokenizer identity/metadata rewrite must preserve the canonical fingerprint and data entries.
        EvoDatasetArtifact full = EvoDatasetArtifact.load(artifactFile);
        assertEquals(160, full.getReportedTrainSampleCount() + full.getReportedValSampleCount());
    }

    @Test
    public void admissionGateAdmitsUsableDatasetsAndBlocksFundamentalProblems() throws Exception {
        File artifactFile = prepareTinyArtifact("admission_gate");
        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        JSONObject baseReport = meta.getQualificationReport();
        assertNotNull(baseReport);

        rewriteVerdict(artifactFile, baseReport, "QUALIFIED", baseReport.optString("datasetFingerprint"));
        DatasetAdmissionGate.Result qualified = DatasetAdmissionGate.evaluate(artifactFile, false);
        assertTrue(qualified.isAdmitted());
        assertEquals(DatasetQualification.Verdict.QUALIFIED, qualified.getVerdict());

        // Advisory warnings no longer block a technically usable dataset.
        rewriteVerdict(artifactFile, baseReport, "QUALIFIED_WITH_WARNINGS", baseReport.optString("datasetFingerprint"));
        DatasetAdmissionGate.Result warningsAdmitted = DatasetAdmissionGate.evaluate(artifactFile, false);
        assertTrue("QUALIFIED_WITH_WARNINGS must be admitted without a global warning bypass",
                warningsAdmitted.isAdmitted());
        assertEquals(DatasetQualification.Verdict.QUALIFIED_WITH_WARNINGS, warningsAdmitted.getVerdict());
        DatasetAdmissionGate.Result warningsExplicit = DatasetAdmissionGate.evaluate(artifactFile, true);
        assertTrue("explicit warning policy also admits QUALIFIED_WITH_WARNINGS", warningsExplicit.isAdmitted());

        rewriteVerdict(artifactFile, baseReport, "REQUIRES_REVIEW", baseReport.optString("datasetFingerprint"));
        assertFalse(DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());

        rewriteVerdict(artifactFile, baseReport, "REJECTED", baseReport.optString("datasetFingerprint"));
        assertFalse(DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());

        rewriteVerdict(artifactFile, baseReport, "NOT_EVALUATED", baseReport.optString("datasetFingerprint"));
        assertFalse(DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());

        rewriteVerdict(artifactFile, baseReport, "QUALIFIED", "sha256:different-fingerprint");
        assertFalse("stale/mismatched qualification must be blocked",
                DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());

        // Malformed schema version.
        rewriteRawReport(artifactFile, new JSONObject().put("schemaVersion", "wrong-schema")
                .put("datasetFingerprint", baseReport.optString("datasetFingerprint"))
                .put("verdict", "QUALIFIED"));
        assertFalse(DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());

        // Missing/NOT_EVALUATED tokenizer compatibility cannot be bypassed by warning policy.
        JSONObject noTok = new JSONObject(baseReport.toString());
        noTok.put("verdict", "QUALIFIED");
        noTok.put("tokenizerCompatibility", new JSONObject().put("status", "NOT_EVALUATED"));
        rewriteRawReport(artifactFile, noTok);
        assertFalse("tokenizer NOT_EVALUATED must block even with warning policy",
                DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());

        // Tokenizer report not bound to artifact identity is blocked.
        JSONObject wrongTok = new JSONObject(baseReport.toString());
        wrongTok.put("verdict", "QUALIFIED");
        JSONObject tokObj = new JSONObject(wrongTok.getJSONObject("tokenizerCompatibility").toString());
        tokObj.put("tokenizerType", "DifferentTokenizer");
        wrongTok.put("tokenizerCompatibility", tokObj);
        rewriteRawReport(artifactFile, wrongTok);
        assertFalse("tokenizer identity mismatch must block",
                DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());

        // Missing qualification report (legacy artifact).
        rewriteRawReport(artifactFile, new JSONObject());
        EvoDatasetArtifact legacy = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        assertEquals(DatasetQualification.Verdict.NOT_EVALUATED, legacy.getQualificationVerdict());
        DatasetAdmissionGate.Result missing = DatasetAdmissionGate.evaluate(artifactFile, true);
        assertFalse("missing qualification must be blocked", missing.isAdmitted());
        assertEquals(DatasetQualification.Verdict.NOT_EVALUATED, missing.getVerdict());
    }


    @Test
    public void forgeOrchestratorBlocksUnusableDatasetBeforeTokenizer() throws Exception {
        // A metadata-only source yields no usable training records: preparation fails, and
        // Forge must block at basic admission BEFORE any tokenizer construction or training.
        File dataDir = tempFolder.newFolder("forge_block_data");
        Files.writeString(new File(dataDir, "README.md").toPath(),
                "# Metadata only\nNo training content here.", StandardCharsets.UTF_8);
        File projectDir = tempFolder.newFolder("forge_block_project");
        eu.kalafatic.evolution.forge.controller.api.ForgeJob job =
                new eu.kalafatic.evolution.forge.controller.api.ForgeJob("admission-block-test");
        job.setSourcePaths(List.of(dataDir.getAbsolutePath()));
        job.getModelConfig().setHiddenSize(64);
        job.getModelConfig().setLayers(1);
        job.getModelConfig().setHeads(2);
        job.getModelConfig().setDff(128);
        job.getModelConfig().setMaxSeqLen(64);
        job.getTrainingConfig().setEpochs(1);
        // No warning bypass is configured; the dataset is simply unusable (no records).
        eu.kalafatic.evolution.forge.controller.api.ForgeJob result =
                new eu.kalafatic.evolution.forge.controller.service.impl.ForgeOrchestratorImpl()
                        .executeJob(job, projectDir.toPath());
        assertEquals(eu.kalafatic.evolution.forge.controller.api.ForgeJob.JobState.FAILED, result.getState());
        assertNotNull(result.getFailureReason());
        assertTrue("blocked failure must explain basic admission: " + result.getFailureReason(),
                result.getFailureReason().contains("qualification admission")
                        || result.getFailureReason().contains("artifact file is missing")
                        || result.getFailureReason().contains("no valid training data"));
        assertTrue("training must not have run after a failed basic admission", result.getTrainingResult() == null);
    }

    private void rewriteVerdict(File artifactFile, JSONObject baseReport, String verdict, String fingerprint)
            throws Exception {
        JSONObject report = new JSONObject(baseReport.toString());
        report.put("verdict", verdict);
        report.put("datasetFingerprint", fingerprint);
        rewriteRawReport(artifactFile, report);
    }

    private void rewriteRawReport(File artifactFile, JSONObject report) throws Exception {
        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        meta.rewriteMetadataWithTokenizerIdentityAndQualification(
                meta.getTokenizerType(), meta.getTokenizerVersion(), meta.getTokenizerVocabSize(),
                meta.getTokenizerSpecialTokens(), report);
    }

    private File prepareTinyArtifact(String name) throws Exception {
        File dir = tempFolder.newFolder("tiny_" + name);
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String text = "Tiny test document number " + i + " contains enough natural language words "
                    + "to pass the deterministic quality checks and create a valid training record. "
                    + "Unique value " + (i * 3571 + 11) + " keeps the samples distinct from each other.";
            Files.writeString(new File(dir, String.format("d_%02d.txt", i)).toPath(), text, StandardCharsets.UTF_8);
            texts.add(text);
        }
        File outDir = tempFolder.newFolder("tiny_out_" + name);
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")), ctx, outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        File artifact = new File(result.getOutputPath());
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(String.join(" ", texts), 256);
        assertNotNull(DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(
                artifact, tokenizer, "SimpleBPETokenizer", "2.0",
                List.of("<unk>", "<s>", "</s>", "<pad>"), 128));
        return artifact;
    }
}
