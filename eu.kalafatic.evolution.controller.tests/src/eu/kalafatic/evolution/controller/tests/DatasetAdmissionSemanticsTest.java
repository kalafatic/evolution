package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetQualificationEvaluator;
import eu.kalafatic.evolution.forge.data.impl.service.PreparationDiagnostics;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for the corrected Forge dataset admission semantics: technically
 * usable datasets with advisory warnings are admitted without a global warning bypass,
 * while fundamental integrity problems, stale artifacts and unusable data remain blocked.
 * Also proves that the pre-tokenizer and full admission gates agree and that a stale cached
 * artifact is detected and rebuilt while a valid one is reused.
 */
public class DatasetAdmissionSemanticsTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    // ------------------------------------------------------------------
    // 1. Advisory warnings do not block; pre-tokenizer and full gates agree.
    // ------------------------------------------------------------------
    @Test
    public void advisoryWarningsAdmitAndPreTokenizerAgrees() throws Exception {
        File artifactFile = prepareEvaluatedArtifact("advisory_src");
        JSONObject base = EvoDatasetArtifact.loadMetadataOnly(artifactFile).getQualificationReport();

        JSONObject report = new JSONObject(base.toString());
        report.put("verdict", "QUALIFIED_WITH_WARNINGS");
        JSONArray warnings = new JSONArray();
        warnings.put("LANGUAGE_DECLARATION_MISMATCH: 57 record(s) have declared language differing from detected language");
        warnings.put("QUALITY_WARNING_RECORDS: 4 record(s) have minor content warnings");
        warnings.put("REVIEW_RECORDS: 1 record(s) flagged for review");
        report.put("warnings", warnings);
        JSONArray details = new JSONArray();
        details.put(detail("LANGUAGE_DECLARATION_MISMATCH", "LANGUAGE", "WARNING", "57 record(s) have declared language differing from detected language"));
        details.put(detail("QUALITY_WARNING_RECORDS", "CONTENT_QUALITY", "WARNING", "4 record(s) have minor content warnings"));
        details.put(detail("REVIEW_RECORDS", "CONTENT_REVIEW", "REVIEW", "1 record(s) flagged for review"));
        report.put("warningDetails", details);
        rewriteReport(artifactFile, report);

        DatasetAdmissionGate.Result full = DatasetAdmissionGate.evaluate(artifactFile, false);
        assertTrue("usable dataset with advisory warnings must be admitted: " + full.summary(),
                full.isAdmitted());
        assertEquals(DatasetQualification.Verdict.QUALIFIED_WITH_WARNINGS, full.getVerdict());
        assertTrue(full.getWarningCategories().contains("LANGUAGE"));
        assertTrue(full.getWarningCategories().contains("CONTENT_QUALITY"));
        assertTrue(full.getWarningCategories().contains("CONTENT_REVIEW"));
        assertTrue("advisory warnings must not be recorded as blocking",
                full.getBlockedWarningCategories().isEmpty());

        // Pre-tokenizer basic admission and full admission must agree on usability.
        DatasetAdmissionGate.Result pre = DatasetAdmissionGate.evaluatePreTokenizer(artifactFile,
                DatasetAdmissionGate.WarningPolicy.strict("strict-default"));
        assertTrue("pre-tokenizer admission must agree with full admission", pre.isAdmitted());

        // The global warning bypass remains non-required and has no negative effect.
        DatasetAdmissionGate.Result explicit = DatasetAdmissionGate.evaluate(artifactFile, true);
        assertTrue(explicit.isAdmitted());
    }

    // ------------------------------------------------------------------
    // 3. Fundamental integrity problems still block.
    // ------------------------------------------------------------------
    @Test
    public void fundamentalIntegrityAndUnusableDataRemainBlocked() throws Exception {
        File artifactFile = prepareEvaluatedArtifact("block_src");
        JSONObject base = EvoDatasetArtifact.loadMetadataOnly(artifactFile).getQualificationReport();

        // Leakage-unverified is a fundamental integrity problem even with advisory verdict.
        JSONObject integrity = new JSONObject(base.toString());
        integrity.put("verdict", "QUALIFIED_WITH_WARNINGS");
        integrity.put("warnings", new JSONArray().put("LEAKAGE_UNVERIFIED: leakage report missing or not verified"));
        integrity.put("warningDetails", new JSONArray().put(
                detail("LEAKAGE_UNVERIFIED", "INTEGRITY", "ERROR", "leakage report missing or not verified")));
        rewriteReport(artifactFile, integrity);
        DatasetAdmissionGate.Result integrityBlocked = DatasetAdmissionGate.evaluate(artifactFile, false);
        assertFalse("leakage-unverified must block", integrityBlocked.isAdmitted());
        assertTrue(integrityBlocked.getBlockedWarningCategories().contains("INTEGRITY"));
        assertFalse("pre-tokenizer admission must also block integrity problems",
                DatasetAdmissionGate.evaluatePreTokenizer(artifactFile,
                        DatasetAdmissionGate.WarningPolicy.strict("strict-default")).isAdmitted());

        // REJECTED and REQUIRES_REVIEW verdicts remain blocked.
        JSONObject rejected = new JSONObject(base.toString());
        rejected.put("verdict", "REJECTED");
        rewriteReport(artifactFile, rejected);
        assertFalse(DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());

        JSONObject review = new JSONObject(base.toString());
        review.put("verdict", "REQUIRES_REVIEW");
        rewriteReport(artifactFile, review);
        assertFalse(DatasetAdmissionGate.evaluate(artifactFile, true).isAdmitted());
    }

    // ------------------------------------------------------------------
    // 2. Genuinely corrupted records are repaired or excluded locally.
    // ------------------------------------------------------------------
    @Test
    public void corruptedRecordsAreRepairedOrExcludedWithoutBlocking() throws Exception {
        File dir = tempFolder.newFolder("corrupt_src");
        Files.writeString(new File(dir, "good.txt").toPath(),
                "A perfectly ordinary training document with enough distinct words to be useful for model learning and evaluation purposes.", StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "corrupt.txt").toPath(),
                "r".repeat(2500), StandardCharsets.UTF_8); // pathological repeated-character run
        Files.writeString(new File(dir, "repairable.txt").toPath(),
                "Repairable record with one broken \u0008 control and one \uFFFD replacement character while retaining meaning.", StandardCharsets.UTF_8);

        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("corrupt_out"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertTrue("pathological corruption must be excluded", result.getRecordsRejected() >= 1);
        assertTrue("repairable + good records must be accepted", result.getRecordsAccepted() >= 2);
        EvoDatasetArtifact artifact = EvoDatasetArtifact.load(new File(result.getOutputPath()));
        boolean sawRepaired = false;
        for (NormalizedSample s : artifact.getSamples()) {
            String t = s.toFullText();
            assertFalse("accepted records must not retain control/replacement artifacts",
                    t.contains("\u0008") || t.contains("\uFFFD"));
            if (t.contains("Repairable record")) sawRepaired = true;
        }
        assertTrue("repairable record must survive cleaning", sawRepaired);
        assertTrue("repair must be recorded in diagnostics",
                artifact.getPreparationDiagnostics().getLong("recordsRepaired") >= 1);
    }

    // ------------------------------------------------------------------
    // 4/5. Cache: valid artifact reused; stale artifact detected and rebuilt.
    // ------------------------------------------------------------------
    @Test
    public void validCacheReusedAndStaleCacheRebuilt() throws Exception {
        File dir = tempFolder.newFolder("cache_src");
        for (int i = 0; i < 8; i++) {
            Files.writeString(new File(dir, "doc_" + i + ".txt").toPath(),
                    "Cache verification document number " + i + " with enough distinct wording to pass preparation.",
                    StandardCharsets.UTF_8);
        }
        File outDir = tempFolder.newFolder("cache_out");

        List<String> firstLog = new ArrayList<>();
        DatasetPreparationResult first = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, firstLog::add), outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, first.getStatus());

        // Find the cache file produced (name embeds the cleaning pipeline version).
        File cacheFile = findCacheFile(outDir);
        assertNotNull("cache file must be produced", cacheFile);

        // Second identical preparation must reuse the valid cached artifact.
        List<String> secondLog = new ArrayList<>();
        DatasetPreparationResult second = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, secondLog::add), outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, second.getStatus());
        assertTrue("valid cached artifact must be reused", logContains(secondLog, "Reusing cached"));

        // Tamper the cached artifact to look like an older cleaning pipeline; the next
        // preparation must detect staleness and rebuild instead of reusing.
        setStaleCleaningVersion(cacheFile);
        List<String> thirdLog = new ArrayList<>();
        DatasetPreparationResult third = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, thirdLog::add), outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, third.getStatus());
        assertTrue("stale cached artifact must trigger rebuild", logContains(thirdLog, "rebuilding"));
        EvoDatasetArtifact rebuilt = EvoDatasetArtifact.loadMetadataOnly(cacheFile);
        String rebuiltVersion = rebuilt.getPreparationDiagnostics()
                .optJSONObject("cleaning").optString("version", "");
        assertEquals("rebuilt artifact must carry the current cleaning version",
                PreparationDiagnostics.CLEANING_PIPELINE_VERSION, rebuiltVersion);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------
    private File prepareEvaluatedArtifact(String name) throws Exception {
        File dir = tempFolder.newFolder(name);
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String text = "Admission semantics test document number " + i
                    + " contains enough natural language words to pass the deterministic quality checks. "
                    + "Unique value " + (i * 3571 + 11) + " keeps the samples distinct.";
            Files.writeString(new File(dir, String.format("d_%02d.txt", i)).toPath(), text, StandardCharsets.UTF_8);
            texts.add(text);
        }
        File outDir = tempFolder.newFolder(name + "_out");
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        File artifact = new File(result.getOutputPath());
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(String.join(" ", texts), 256);
        assertNotNull(DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(
                artifact, tokenizer, "SimpleBPETokenizer", "2.0",
                List.of("<unk>", "<s>", "</s>", "<pad>"), 128));
        return artifact;
    }

    private static JSONObject detail(String code, String category, String severity, String message) {
        return new JSONObject().put("code", code).put("category", category)
                .put("severity", severity).put("provenance", "DatasetQualificationEvaluator")
                .put("message", message);
    }

    private static void rewriteReport(File artifactFile, JSONObject report) throws Exception {
        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(artifactFile);
        meta.rewriteMetadataWithTokenizerIdentityAndQualification(
                meta.getTokenizerType(), meta.getTokenizerVersion(), meta.getTokenizerVocabSize(),
                meta.getTokenizerSpecialTokens(), report);
    }

    private static File findCacheFile(File outDir) {
        File[] files = outDir.listFiles((d, n) -> n.startsWith("prepared_") && n.endsWith(".evodata"));
        return (files != null && files.length > 0) ? files[0] : null;
    }

    private static boolean logContains(List<String> logs, String needle) {
        for (String l : logs) {
            if (l != null && l.toLowerCase(java.util.Locale.ROOT).contains(needle.toLowerCase(java.util.Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static void setStaleCleaningVersion(File evodata) throws Exception {
        File tmp = new File(evodata.getParentFile(), evodata.getName() + ".tmp");
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(evodata), StandardCharsets.UTF_8);
             ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                ZipEntry out = new ZipEntry(e.getName());
                out.setTime(e.getTime());
                zos.putNextEntry(out);
                if ("metadata.json".equals(e.getName())) {
                    JSONObject meta = new JSONObject(new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                    JSONObject prep = meta.optJSONObject("preparation");
                    if (prep != null) {
                        JSONObject cleaning = prep.optJSONObject("cleaning");
                        if (cleaning == null) cleaning = new JSONObject();
                        cleaning.put("version", "stale-clean-0");
                        prep.put("cleaning", cleaning);
                        meta.put("preparation", prep);
                    }
                    zos.write(meta.toString().getBytes(StandardCharsets.UTF_8));
                } else {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zis.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
            }
        }
        Files.move(tmp.toPath(), evodata.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }
}
