package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.*;

/** F6 regression: every physical JSONL input line has an auditable outcome, including corruption. */
public class JsonlSourceAccountingRegressionTest {
    @Rule public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void allPhysicalLinesAccountedAndMissingFieldIsNotRecoveredFromId() throws Exception {
        File dir = tempFolder.newFolder("f6");
        File src = new File(dir, "corrupt.jsonl");
        List<String> lines = List.of(
            "{\"id\":\"l1\",\"type\":\"TEXT\",\"text\":\"A clean valid machine learning record about amber forests and quiet rivers in the northern valley.\"}",
            "{\"id\":\"l2\",\"type\":\"TEXT\",\"text\":\"A clean valid machine learning record about amber forests and quiet rivers in the northern valley.\"}",
            "{\"id\":\"l3\",\"type\":\"TEXT\",\"text\":\"A CLEAN VALID MACHINE LEARNING RECORD ABOUT AMBER FORESTS AND QUIET RIVERS IN THE NORTHERN VALLEY!!!\"}",
            "",
            "   \t ",
            "{not valid json",
            "{\"id\":\"l7-missing-field\",\"type\":\"TEXT\"}",
            "{\"id\":\"l8-null-text\",\"type\":\"TEXT\",\"text\":null}",
            "{\"id\":\"l9-invalid-meta\",\"type\":\"TEXT\",\"text\":\"A record with invalid metadata according to the schema requirements.\",\"metadata\":\"bad\"}",
            "{\"id\":\"l10-unsupported\",\"type\":\"MYSTERY_TYPE\",\"text\":\"A record with an unsupported type must be accounted explicitly.\"}",
            "{\"id\":\"l11-unicode\",\"type\":\"TEXT\",\"text\":\"Unicode record: 日本語 Ελληνικά Кириллица العربية mixed text coverage 12345.\"}",
            "{\"id\":\"l12-accented\",\"type\":\"TEXT\",\"text\":\"Accented record: Café naïve résumé façade jalapeño über Straße 67890.\"}",
            "{\"id\":\"l13-emoji\",\"type\":\"TEXT\",\"text\":\"Emoji record: 🚀 🔬 ✅ 🧪 🌍 symbols with explanatory words and numbers 24680.\"}",
            "{\"id\":\"l14-corrupt-encoding\",\"type\":\"TEXT\",\"text\":\"Corrupted encoding sample \uFFFD\uFFFD\uFFFD with replacement characters.\"}",
            "{\"id\":\"l15-short\",\"type\":\"TEXT\",\"text\":\"Short valid note about a blue kite and a green box.\"}"
        );
        Files.writeString(src.toPath(), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setValidationSplitRatio(0.0); ctx.setMinQualityScore(0.0);
        ctx.setTargetOutputFile(new File(dir, "corrupt.evodata"));
        DatasetPreparationResult res = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, src.getAbsolutePath(), "FILE")), ctx, dir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, res.getStatus());
        assertEquals("13 non-empty physical records", 13, res.getRecordsRead());
        assertEquals("accepted 5 + duplicate 2 + rejected 6 = 13", 13,
                res.getRecordsAccepted() + res.getDuplicateCount() + res.getRecordsRejected());
        assertEquals(6, res.getRecordsRejected());
        assertEquals(2, res.getDuplicateCount());
        assertTrue(res.getWarnings().toString().contains("SOURCE_LINES_SKIPPED"));

        JSONObject accounting = res.getSourceAccounting();
        assertEquals(15, accounting.getLong("totalPhysicalLines"));
        assertEquals(2, accounting.getLong("totalEmptyLines"));
        assertEquals(6, accounting.getLong("totalSkippedRecords"));
        JSONObject sources = accounting.getJSONObject("sources");
        JSONObject source = sources.optJSONObject(src.getAbsolutePath());
        assertNotNull("source line accounting must be keyed by source path", source);
        assertEquals(15, source.getLong("physicalLines"));
        JSONArray detail = source.getJSONArray("lines");
        assertEquals("every physical line must have a detailed outcome", 15, detail.length());
        assertEquals("MISSING_REQUIRED_FIELD", detail.getJSONObject(6).getString("outcome"));
        assertEquals("missing text must not be recovered from id", "MISSING_REQUIRED_FIELD", detail.getJSONObject(6).getString("outcome"));
        assertEquals("NULL_TEXT", detail.getJSONObject(7).getString("reason"));
        assertEquals("INVALID_METADATA", detail.getJSONObject(8).getString("outcome"));
        assertEquals("UNSUPPORTED_RECORD", detail.getJSONObject(9).getString("outcome"));
        assertEquals("INVALID_ENCODING", detail.getJSONObject(13).getString("outcome"));
        assertEquals("EMPTY_LINE", detail.getJSONObject(3).getString("outcome"));
        assertEquals("EMPTY_LINE", detail.getJSONObject(4).getString("outcome"));
        assertEquals("MALFORMED_JSON", detail.getJSONObject(5).getString("outcome"));
        assertEquals("ACCEPTED", detail.getJSONObject(0).getString("outcome"));
        assertEquals("DUPLICATE_EXACT", detail.getJSONObject(1).getString("outcome"));
        assertEquals("DUPLICATE_NORMALIZED", detail.getJSONObject(2).getString("outcome"));
        // Source accounting persisted in the artifact preparation diagnostics.
        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(new File(res.getOutputPath()));
        assertTrue(meta.getPreparationDiagnostics().has("sourceAccounting"));
    }

    @Test
    public void malformedOnlySourceFailsWithNoArtifactAndCountsSkippedLines() throws Exception {
        File dir = tempFolder.newFolder("f6bad");
        File src = new File(dir, "malformed.jsonl");
        Files.writeString(src.toPath(), "{bad json\nnot json\n", StandardCharsets.UTF_8);
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setValidationSplitRatio(0.0); ctx.setMinQualityScore(0.0);
        File out = new File(dir, "malformed.evodata");
        ctx.setTargetOutputFile(out);
        DatasetPreparationResult res = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, src.getAbsolutePath(), "FILE")), ctx, dir);
        assertEquals(DatasetPreparationResult.Status.FAILED, res.getStatus());
        assertFalse("no artifact may be created for an unusable source", out.exists());
        assertEquals(2, res.getRecordsRead());
        assertEquals(2, res.getRecordsRejected());
        assertEquals(2, res.getSourceAccounting().getLong("totalSkippedRecords"));
        assertEquals(2, res.getSourceAccounting().getLong("totalPhysicalLines"));
    }
}
