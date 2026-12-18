package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetQualificationEvaluator;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * End-to-end audit coverage for the simplified universal data preparation pipeline:
 * conservative cleaning/repair, official source split preservation, formula/code
 * preservation, deduplication distinctions, conversation structure and Forge admission.
 */
public class UniversalDataPreparationAuditTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static JSONObject row(String id, String text) {
        JSONObject r = new JSONObject();
        r.put("id", id);
        r.put("text", text);
        return r;
    }

    @Test
    public void officialSplitsCorruptionRepairAndQualificationAdmission() throws Exception {
        File dir = tempFolder.newFolder("official_split_dataset");
        StringBuilder train = new StringBuilder();
        List<String> goodTexts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String text = "Training document number " + i + " explains practical software architecture, "
                    + "clear modular design, careful verification and reliable data preparation in detail for study " + (i * 7919) + ".";
            goodTexts.add(text);
            train.append(row("train-" + i, text)).append('\n');
        }
        // Repairable record: low-density control character + replacement character embedded in
        // otherwise meaningful text (previously escalated into a dataset-wide review block).
        String repairable = "Repairable training record discusses secure parsing and validation of \u0008 text "
                + "with one broken \uFFFD character while retaining its full technical meaning and useful structure.";
        goodTexts.add(repairable);
        train.append(row("train-repairable", repairable)).append('\n');
        // Legitimate mathematics, programming and scientific notation must survive untouched.
        String technical = "Technical note: the expression $E = mc^2$, x^2 + y^2 = z^2, 1.23e-4, "
                + "the inequality a <= b and a >= c, and Java generics List<T> with @Override must survive.";
        goodTexts.add(technical);
        train.append(row("train-technical", technical)).append('\n');
        // Genuine corruption: pathological repeated-character run must be excluded, not block.
        train.append(row("train-corrupt-repeat", "r".repeat(2500))).append('\n');
        train.append(row("train-corrupt-flood", "\uFFFD".repeat(80) + " damaged")).append('\n');
        Files.writeString(new File(dir, "train.jsonl").toPath(), train.toString(), StandardCharsets.UTF_8);

        StringBuilder val = new StringBuilder();
        Set<String> validationIds = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            String id = "val-" + i;
            validationIds.add(id);
            String text = "Validation document number " + i + " describes independent evaluation, measured validation "
                    + "behavior and reproducible dataset integrity checking for model assessment " + (i * 104729) + ".";
            goodTexts.add(text);
            val.append(row(id, text)).append('\n');
        }
        Files.writeString(new File(dir, "validation.jsonl").toPath(), val.toString(), StandardCharsets.UTF_8);

        File outDir = tempFolder.newFolder("official_split_out");
        File cacheDir = tempFolder.newFolder("official_split_cache");
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setValidationSplitRatio(0.5); // official split must not be randomly repartitioned
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")), ctx, cacheDir);
        assertEquals("preparation must succeed despite individual defective records: " + result.getErrors(),
                DatasetPreparationResult.Status.SUCCESS, result.getStatus());

        // Use explicit target output directory artifact from the service output.
        File artifactFile = new File(result.getOutputPath());
        assertTrue(artifactFile.isFile());
        EvoDatasetArtifact artifact = EvoDatasetArtifact.load(artifactFile);
        assertNotNull(artifact);
        assertEquals(10, artifact.getReportedTrainSampleCount());
        assertEquals(3, artifact.getReportedValSampleCount());
        assertEquals(2, result.getRecordsRejected());
        assertEquals("genuine corruption reasons must be reported",
                2, artifact.getPreparationDiagnostics().getJSONObject("qualityRejectionReasons").length());
        assertTrue(artifact.getPreparationDiagnostics().getLong("recordsRepaired") >= 1);
        assertEquals(13, artifact.getPreparationDiagnostics().getJSONObject("partitioning")
                .getLong("officialSplitSamples"));
        assertEquals(0, artifact.getPreparationDiagnostics().getJSONObject("leakageReport")
                .getJSONObject("verification").getLong("crossPartitionGroupOverlap"));

        Set<String> trainIds = new HashSet<>();
        Set<String> valIds = new HashSet<>();
        boolean foundTechnical = false;
        for (NormalizedSample s : artifact.getTrainSamples()) {
            trainIds.add(s.getId());
            assertFalse("replacement/control artifacts must be cleaned from accepted records: "
                    + s.toFullText(), s.toFullText().contains("\uFFFD") || s.toFullText().contains("\u0008"));
            if ("train-technical".equals(s.getId())) {
                foundTechnical = true;
                String t = s.toFullText();
                assertTrue(t.contains("$E = mc^2$"));
                assertTrue(t.contains("x^2 + y^2 = z^2"));
                assertTrue(t.contains("List<T>"));
                assertTrue(t.contains("1.23e-4"));
            }
        }
        for (NormalizedSample s : artifact.getValSamples()) {
            valIds.add(s.getId());
            assertTrue("validation partition must contain only official validation records",
                    validationIds.contains(s.getId()));
        }
        assertTrue("legitimate technical/mathematical content must survive", foundTechnical);
        assertTrue("official validation records must remain isolated from training", trainIds.stream()
                .noneMatch(validationIds::contains));
        assertTrue("official validation count must be preserved", valIds.size() == 3);

        // Build/evaluate tokenizer and verify default admission policy admits the clean dataset.
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(String.join("\n", goodTexts), 512);
        DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(artifactFile, tokenizer,
                "SimpleBPETokenizer", "2.0", List.of("<unk>", "<s>", "</s>", "<pad>"), 128);
        DatasetAdmissionGate.Result admission = DatasetAdmissionGate.evaluate(artifactFile, false);
        assertTrue("clean repaired dataset must be admitted without manual policy: " + admission.summary(),
                admission.isAdmitted());
        assertEquals(eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification.Verdict.QUALIFIED,
                admission.getVerdict());

        // Re-preparing the canonical artifact must preserve its official partitions.
        File reprepOut = tempFolder.newFolder("official_split_reprepare");
        DatasetPreparationContext ctx2 = new DatasetPreparationContext(0, null);
        ctx2.setValidationSplitRatio(0.0);
        DatasetPreparationResult reparsed = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, artifactFile.getAbsolutePath(), "FILE")), ctx2, reprepOut);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, reparsed.getStatus());
        EvoDatasetArtifact reparsedArtifact = EvoDatasetArtifact.load(new File(reparsed.getOutputPath()));
        assertEquals(10, reparsedArtifact.getReportedTrainSampleCount());
        assertEquals(3, reparsedArtifact.getReportedValSampleCount());
    }

    @Test
    public void formulasAreNotMergedByNormalizedDedupWhileProsePunctuationVariantsAre() throws Exception {
        File dir = tempFolder.newFolder("formula_dedup");
        Files.writeString(new File(dir, "formula_add.txt").toPath(),
                "Equation: x+y=10 defines the sum of the two values.", StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "formula_sub.txt").toPath(),
                "Equation: x-y=10 defines the difference of the two values.", StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "prose_a.txt").toPath(),
                "This repeated prose document explains ordinary wording without special notation.", StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "prose_b.txt").toPath(),
                "THIS REPEATED PROSE DOCUMENT EXPLAINS ORDINARY WORDING WITHOUT SPECIAL NOTATION!!!", StandardCharsets.UTF_8);

        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("formula_out"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertEquals(3, result.getRecordsAccepted());
        assertEquals(1, result.getDuplicateCount());
        Set<String> texts = new HashSet<>();
        for (NormalizedSample s : result.getSamples()) texts.add(s.toFullText());
        assertTrue(texts.stream().anyMatch(t -> t.contains("x+y=10")));
        assertTrue(texts.stream().anyMatch(t -> t.contains("x-y=10")));
    }

    @Test
    public void conversationIdentityRolesOrderingAndParentsSurvivePreparation() throws Exception {
        File dir = tempFolder.newFolder("conversation_structure");
        JSONObject record = new JSONObject();
        record.put("id", "conv-1");
        record.put("type", "CONVERSATION");
        record.put("conversationId", "tree-7:leaf-2");
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "user").put("text", "How do parent and child messages work?")
                .put("messageId", "m1").put("parentMessageId", JSONObject.NULL));
        messages.put(new JSONObject().put("role", "assistant").put("text", "Each message keeps its parent relationship and ordering.")
                .put("messageId", "m2").put("parentMessageId", "m1"));
        record.put("messages", messages);
        Files.writeString(new File(dir, "chat.jsonl").toPath(), record.toString() + "\n", StandardCharsets.UTF_8);

        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("conversation_out"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        NormalizedSample sample = result.getSamples().get(0);
        assertEquals("tree-7:leaf-2", sample.getConversationId());
        assertEquals(2, sample.getConversationMessages().size());
        assertEquals("m1", sample.getConversationMessages().get(0).getMessageId());
        assertEquals("m2", sample.getConversationMessages().get(1).getMessageId());
        assertEquals("m1", sample.getConversationMessages().get(1).getParentMessageId());
    }
}
