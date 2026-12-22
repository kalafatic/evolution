package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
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
import java.util.*;

import static org.junit.Assert.*;

/** Streaming instruction prompt masking semantics + missing-validation advisory policy (F4). */
public class StreamingInstructionMaskAndValidationPolicyTest {
    @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void streamingInstructionMasksPromptAndSupervisesResponseTokens() throws Exception {
        String prompt = "What color is the sky?";
        String response = "Blue.";
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train("What color is the sky? Blue. The sky is blue. Instruction Response", 256);
        tok.compactToRealVocabulary();

        NormalizedSample s = NormalizedSample.createInstructionSample(prompt, response, "test");
        s.setId("instr-1");
        File evo = tempFolder.newFile("instr.evodata");
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(evo);
        DatasetSourceConfig cfg = new DatasetSourceConfig(); cfg.setSourceType("TEST");
        DatasetSourceStats stats = new DatasetSourceStats(); stats.setAcceptedRecords(1);
        artifact.save(List.of(s), cfg, stats, 0.0);

        StreamingTrainingData data = new StreamingTrainingData(evo, "data.jsonl", tok, 128);
        Iterator<TrainingSample> it = data.iterator();
        assertTrue(it.hasNext());
        TrainingSample tr = it.next();
        String promptText = "### Instruction:\n" + prompt + "\n\n### Response:\n";
        List<Integer> promptIds = tok.encode(promptText);
        List<Integer> responseIds = tok.encode(response);
        int expectedFirstValid = promptIds.size() - 1;
        int firstValid = -1;
        for (int i = 0; i < tr.lossMask.length; i++) if (tr.lossMask[i]) { firstValid = i; break; }
        assertEquals("first supervised predictor must be last prompt token", expectedFirstValid, firstValid);
        for (int i = 0; i < expectedFirstValid; i++) {
            assertFalse("prompt token " + i + " must be masked", tr.lossMask[i]);
        }
        assertTrue("response predictors must be supervised", tr.lossMask[expectedFirstValid]);
        int responseStart = promptIds.size();
        for (int i = 0; i < responseIds.size(); i++) {
            assertEquals("response token " + i + " must match", (int) responseIds.get(i), tr.inputIds[responseStart + i]);
            if (responseStart + i < tr.lossMask.length - 1) {
                assertTrue("response position must be supervised", tr.lossMask[responseStart + i]);
            }
        }
        int last = tr.inputIds.length - 1;
        assertEquals("final token is EOS", (int) tok.getEosTokenId(), tr.inputIds[last]);
        assertFalse("EOS-input self-target position is masked", tr.lossMask[last]);
    }

    @Test
    public void missingValidationIsAdmittedWithPartitionAdvisoryWarning() throws Exception {
        File dir = tempFolder.newFolder("f4_src");
        StringBuilder corpus = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            String text = "Training-only document " + i + " explains a clean pipeline record with enough natural language words "
                    + "to pass the deterministic quality checks and remain unique value " + (i * 7919 + 17) + ".";
            Files.writeString(new File(dir, String.format("d_%02d.txt", i)).toPath(), text, StandardCharsets.UTF_8);
            corpus.append(text).append("\n\n");
        }
        File out = tempFolder.newFolder("f4_out");
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setValidationSplitRatio(0.0); // no validation split, train-only source
        ctx.setMinQualityScore(0.0);
        File artifactFile = new File(out, "train_only.evodata");
        ctx.setTargetOutputFile(artifactFile);
        DatasetPreparationResult res = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")), ctx, out);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, res.getStatus());
        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        JSONObject report = meta.getQualificationReport();
        assertNotNull(report);
        assertTrue("missing validation must be recorded as VALIDATION_EMPTY: " + report.optJSONArray("warnings"),
                report.optJSONArray("warnings").toString().contains("VALIDATION_EMPTY"));
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train(corpus.toString(), 320);
        tok.compactToRealVocabulary();
        JSONObject updated = DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(
                artifactFile, tok, "SimpleBPETokenizer", "2.0",
                Arrays.asList("<unk>","<s>","</s>","<pad>","<eos>","<bos>","<|im_start|>","<|im_end|>","<|endoftext|>"), 128);
        assertNotNull(updated);
        assertEquals("QUALIFIED_WITH_WARNINGS", updated.optString("verdict"));
        DatasetAdmissionGate.Result admission = DatasetAdmissionGate.evaluate(artifactFile, DatasetAdmissionGate.WarningPolicy.strict("test"));
        assertTrue("train-only dataset policy is advisory admission with explicit PARTITION warning",
                admission.isAdmitted());
        assertTrue(admission.getWarnings().toString().contains("VALIDATION_EMPTY"));
        assertTrue(admission.getWarningCategories().contains("PARTITION"));
    }
}
