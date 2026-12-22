package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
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
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** F3 regression: low-utilization tiny tokenizers must report metrics and be rejected as unsuitable. */
public class TokenizerVocabularyUtilizationRegressionTest {
    @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void tinyTokenizerIsUnsuitableAndNormalTokenizerIsSuitable() throws Exception {
        File dir = tempFolder.newFolder("f3_src");
        List<String> texts = new ArrayList<>();
        String[] bank = {"system","module","pipeline","record","data","sample","quality","report","engine","process",
                "storage","memory","index","archive","stream","checksum","analysis","design","service","client",
                "network","monitor","status","result","method","object","signal","schedule","vector","matrix"};
        java.util.Random rnd = new java.util.Random(20261222L);
        for (int i = 0; i < 80; i++) {
            StringBuilder sb = new StringBuilder("Document " + i + ": ");
            for (int w = 0; w < 14; w++) {
                sb.append(bank[rnd.nextInt(bank.length)]).append(' ');
                if (w % 5 == 4) sb.append(". ");
            }
            sb.append("Unique").append(i).append('.');
            String t = sb.toString();
            texts.add(t);
            Files.writeString(new File(dir, String.format("d_%03d.txt", i)).toPath(), t, StandardCharsets.UTF_8);
        }
        DatasetPreparationResult res = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("f3_out"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, res.getStatus());
        File base = new File(res.getOutputPath());
        List<String> specials = Arrays.asList("<unk>","<s>","</s>","<pad>","<eos>","<bos>","<|im_start|>","<|im_end|>","<|endoftext|>");

        // Tiny tokenizer trained on an 8-word corpus, applied to the normal English dataset.
        File tinyEvo = copy(base, "tiny.evodata");
        SimpleBPETokenizer tiny = new SimpleBPETokenizer();
        tiny.train("alpha alpha alpha beta beta beta gamma gamma", 320);
        int tinyReal = tiny.compactToRealVocabulary();
        JSONObject tinyReport = DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(
                tinyEvo, tiny, "SimpleBPETokenizer", "2.0", specials, 128);
        JSONObject tok = tinyReport.getJSONObject("tokenizerCompatibility");
        assertFalse("tiny tokenizer with byte/character-level encoding must not be declared suitable",
                tok.optBoolean("suitable", true));
        String reason = tok.optString("suitabilityReason", "").toLowerCase();
        assertTrue("suitability reason must explain compression/fallback/utilization issue: " + reason,
                reason.contains("compression") || reason.contains("byte-fallback") || reason.contains("utilization"));
        assertTrue("utilization metrics must be reported", tok.has("vocabularyUtilization")
                && tok.has("activeVocabularyUtilization") && tok.has("byteFallbackTokenRate")
                && tok.has("usedDistinctTokenIds") && tok.has("unusedRealTokenIds")
                && tok.has("singletonTokenIdCount") && tok.has("characterTokenRate"));
        assertTrue(tok.getLong("usedDistinctTokenIds") <= 64);
        assertEquals(tinyReal, tok.getInt("realVocabSize"));
        DatasetAdmissionGate.Result tinyAdmission = DatasetAdmissionGate.evaluate(tinyEvo, DatasetAdmissionGate.WarningPolicy.strict("test"));
        assertFalse("unsuitable tokenizer must block admission", tinyAdmission.isAdmitted());
        assertTrue(tinyAdmission.getReasons().toString().toLowerCase().contains("suitability"));

        // Normal tokenizer trained on the dataset itself remains suitable and admitted.
        File normalEvo = copy(base, "normal.evodata");
        SimpleBPETokenizer normal = new SimpleBPETokenizer();
        normal.train(String.join("\n\n", texts), 320);
        normal.compactToRealVocabulary();
        JSONObject normalReport = DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(
                normalEvo, normal, "SimpleBPETokenizer", "2.0", specials, 128);
        JSONObject ntok = normalReport.getJSONObject("tokenizerCompatibility");
        assertTrue("normal tokenizer must remain suitable: " + ntok.optString("suitabilityReason"),
                ntok.optBoolean("suitable", true));
        DatasetAdmissionGate.Result normalAdmission = DatasetAdmissionGate.evaluate(normalEvo, DatasetAdmissionGate.WarningPolicy.strict("test"));
        assertTrue("normal dataset/tokenizer must be admitted: " + normalAdmission.getReasons(), normalAdmission.isAdmitted());

        // Persistence and deterministic retrain checks.
        SimpleBPETokenizer restored = new SimpleBPETokenizer();
        restored.setVocabulary(new java.util.LinkedHashMap<>(normal.getVocab()));
        assertEquals(normal.encode("The pipeline stores the data sample."), restored.encode("The pipeline stores the data sample."));
        SimpleBPETokenizer retrain = new SimpleBPETokenizer();
        retrain.train(String.join("\n\n", texts), 320);
        retrain.compactToRealVocabulary();
        assertEquals(normal.getVocab(), retrain.getVocab());
        assertEquals(normal.getVocabSize(), restored.getVocabSize());
        // Round trip including Unicode/emoji/code/math.
        String[] probes = {"Café naïve — Unicode.", "Emoji 🚀 🔬 ✅", "∑ ∫ √ x² = y²", "if (x > 0) { return x * 2; }"};
        for (String p : probes) assertEquals(p, normal.decode(normal.encode(p)));
    }

    private File copy(File src, String name) throws Exception {
        File dst = new File(tempFolder.getRoot(), name);
        Files.copy(src.toPath(), dst.toPath());
        return dst;
    }
}
