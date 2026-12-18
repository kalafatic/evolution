package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.forge.controller.api.ForgeJob;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.service.ContentClassifier;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetQualificationEvaluator;
import eu.kalafatic.evolution.forge.data.impl.service.DiskTemplateFamilyCounter;
import eu.kalafatic.evolution.forge.data.impl.service.LanguageDetector;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression coverage for Cosmopedia run 20261216-0749_task: accurate qualification
 * warning categories, exact bounded template diagnostics, language declaration/detection
 * separation, and category-limited admission policy semantics.
 */
public class DatasetQualificationDiagnosticsRegressionTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static String uniqueProse(int sentences, String domain) {
        String[] adjectives = {"careful", "structured", "practical", "reliable", "modular",
                "clear", "measured", "stable", "focused", "adaptive", "compact", "verified"};
        String[] nouns = {"pipeline", "record", "module", "report", "archive", "stream",
                "dataset", "service", "engine", "document", "format", "process"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sentences; i++) {
            sb.append("The ").append(adjectives[i % adjectives.length]).append(' ')
                    .append(nouns[(i * 3 + 1) % nouns.length]).append(" in ")
                    .append(domain).append(" step ").append(i)
                    .append(" describes a distinct procedure with enough ordinary words for validation. ");
        }
        return sb.toString().trim();
    }

    private static NormalizedSample prose(String id, String text, String contentClass) {
        NormalizedSample s = NormalizedSample.createTextSample(text, id);
        s.getMetadata().put(ContentClassifier.METADATA_KEY, contentClass);
        s.getMetadata().put("sourceFormat", "parquet");
        s.getMetadata().put("detectedLanguage", "en");
        s.getMetadata().put("languageConfidence", 0.95);
        return s;
    }

    private static void writeSpool(File file, List<NormalizedSample> samples) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (NormalizedSample s : samples) sb.append(s.toJsonLine()).append('\n');
        Files.writeString(file.toPath(), sb.toString(), StandardCharsets.UTF_8);
    }

    private static JSONObject prepDiagnostics() {
        JSONObject prep = new JSONObject();
        prep.put("leakageReport", new JSONObject()
                .put("verified", true)
                .put("schemaVersion", "evodata-leakage-report-1")
                .put("verification", new JSONObject().put("crossPartitionGroupOverlap", 0)));
        prep.put("semanticSimilarity", new JSONObject()
                .put("status", "DISABLED").put("reason", "semantic similarity stage disabled"));
        prep.put("warnings", new JSONArray());
        prep.put("extractionWarningsTotal", 0);
        return prep;
    }

    private JSONObject evaluate(List<NormalizedSample> train, List<NormalizedSample> val,
                                JSONObject prep) throws Exception {
        File dir = tempFolder.newFolder("qual-reg-" + System.nanoTime());
        File trainSpool = new File(dir, "train.jsonl");
        File valSpool = new File(dir, "val.jsonl");
        writeSpool(trainSpool, train);
        writeSpool(valSpool, val);
        return DatasetQualificationEvaluator.evaluateSpools(trainSpool, valSpool,
                prep != null ? prep : prepDiagnostics(), train.size(), val.size(), 0, 0,
                new DatasetSourceStats(), List.of(), null, "UNKNOWN");
    }

    @Test
    public void qualificationReasonsClassifyGenuineDefectsAndIgnoreMathFalsePositives() throws Exception {
        List<NormalizedSample> train = new ArrayList<>();
        train.add(prose("clean", uniqueProse(8, "clean"), ContentClassifier.NATURAL_LANGUAGE_PROSE));

        String minorBase = uniqueProse(4, "minor");
        NormalizedSample minorWarn = prose("minor-warning",
                minorBase.substring(0, minorBase.length() / 2) + "\u0008" + minorBase.substring(minorBase.length() / 2),
                ContentClassifier.NATURAL_LANGUAGE_PROSE);
        train.add(minorWarn);
        NormalizedSample minorReview = prose("minor-review",
                minorBase.substring(0, minorBase.length() / 2) + "\uFFFD".repeat(8)
                        + minorBase.substring(minorBase.length() / 2),
                ContentClassifier.NATURAL_LANGUAGE_PROSE);
        train.add(minorReview);
        NormalizedSample binaryReject = prose("binary-reject",
                minorBase + "\uFFFD".repeat(40), ContentClassifier.NATURAL_LANGUAGE_PROSE);
        train.add(binaryReject);

        String truncated = "This ordinary prose paragraph was cut off before completion (it contains an unclosed "
                + "group and another (nested group that never closes and continues with ordinary readable words "
                + "without terminating punctuation or any mathematical notation at the end";
        train.add(prose("truncated-prose", truncated, ContentClassifier.NATURAL_LANGUAGE_PROSE));

        // Technical/mathematical documents legitimately contain asymmetric LaTeX/math notation.
        String math = uniqueProse(5, "math") + " Consider $f(x) = \\frac{1}{2 and the vector Âx plus sin(x) "
                + "and sin(y) and the interval (-pi, pi] with an unbalanced { brace in a formula.";
        train.add(prose("technical-math", math, ContentClassifier.TECHNICAL_DOCUMENTATION));

        String html = uniqueProse(4, "html") + " <div>example markup</div> <span>second tag</span>";
        train.add(prose("html-prose", html, ContentClassifier.NATURAL_LANGUAGE_PROSE));
        train.add(prose("html-technical", html, ContentClassifier.TECHNICAL_DOCUMENTATION));

        String mojibake = uniqueProse(4, "encoding") + " The corrupted sequence Ã© and Ã¨ appears here.";
        train.add(prose("mojibake", mojibake, ContentClassifier.NATURAL_LANGUAGE_PROSE));
        String mathHats = uniqueProse(4, "hats") + " Operators Âx, Ây, and Âz are unit vectors.";
        train.add(prose("math-hats", mathHats, ContentClassifier.NATURAL_LANGUAGE_PROSE));

        train.add(prose("repeated-chars", uniqueProse(3, "repeat") + " " + "-".repeat(500),
                ContentClassifier.NATURAL_LANGUAGE_PROSE));

        String repeatedParagraph = "This paragraph is a valid formula description that is quoted again inside a longer explanation.";
        String paragraphs = repeatedParagraph + "\n\n" + uniqueProse(2, "para-a") + "\n\n"
                + uniqueProse(2, "para-b") + "\n\n" + repeatedParagraph + "\n\n" + uniqueProse(2, "para-c");
        train.add(prose("repeated-paragraph-not-dominant", paragraphs, ContentClassifier.NATURAL_LANGUAGE_PROSE));
        String degenerate = (repeatedParagraph + "\n\n").repeat(6).trim();
        train.add(prose("degenerate-paragraph", degenerate, ContentClassifier.NATURAL_LANGUAGE_PROSE));

        List<NormalizedSample> val = List.of(prose("val-clean", uniqueProse(4, "validation"),
                ContentClassifier.NATURAL_LANGUAGE_PROSE));
        JSONObject report = evaluate(train, val, null);
        JSONObject cq = report.getJSONObject("contentQuality");
        JSONObject reasons = cq.getJSONObject("reasonCounts");
        JSONObject decisions = cq.getJSONObject("decisions");

        assertEquals(2, reasons.optLong("minor_control_or_replacement_chars")); // one review + one warning record
        assertEquals(1, reasons.optLong("corrupted_or_binary_text"));
        assertEquals(1, reasons.optLong("unbalanced_brackets_possible_truncation"));
        assertEquals(1, reasons.optLong("html_residue"));
        assertEquals(1, reasons.optLong("broken_encoding"));
        assertEquals(1, reasons.optLong("repeated_characters"));
        assertEquals(1, reasons.optLong("repeated_paragraphs"));
        assertEquals(1, reasons.optLong("repeated_sentences_or_paragraphs")); // degenerate paragraph repetition also has repeated sentences

        // recordDiagnostics persists reproducible per-record provenance for every non-ACCEPT item.
        JSONArray rds = report.getJSONArray("recordDiagnostics");
        assertNotNull(rds);
        assertTrue("record diagnostics must include every flagged record", rds.length() >= 8);
        JSONObject first = rds.getJSONObject(0);
        assertTrue(first.has("recordIndex"));
        assertTrue(first.has("partition"));
        assertTrue(first.has("hash"));
        assertTrue(first.has("severity"));
        assertTrue(first.has("reasons"));
        assertTrue(decisions.getInt("WARNING") >= 2);
        assertTrue(decisions.getInt("REVIEW") >= 4);
        assertEquals(1, decisions.getInt("REJECT"));

        // Structured warning details are complete and accurate.
        JSONArray wd = report.getJSONArray("warningDetails");
        assertTrue(wd.length() >= 2);
        boolean sawQualityWarning = false, sawReview = false;
        for (int i = 0; i < wd.length(); i++) {
            JSONObject d = wd.getJSONObject(i);
            assertNotNull(d.optString("code"));
            assertNotNull(d.optString("category"));
            assertNotNull(d.optString("severity"));
            assertEquals("DatasetQualificationEvaluator", d.optString("provenance"));
            assertNotNull(d.optString("message"));
            if ("QUALITY_WARNING_RECORDS".equals(d.optString("code"))) {
                sawQualityWarning = true;
                assertEquals("CONTENT_QUALITY", d.optString("category"));
                assertEquals("WARNING", d.optString("severity"));
            }
            if ("REVIEW_RECORDS".equals(d.optString("code"))) {
                sawReview = true;
                assertEquals("CONTENT_REVIEW", d.optString("category"));
                assertEquals("REVIEW", d.optString("severity"));
            }
        }
        assertTrue("QUALITY_WARNING_RECORDS detail missing", sawQualityWarning);
        assertTrue("REVIEW_RECORDS detail missing", sawReview);
    }

    @Test
    public void qualificationDiagnosticsAreDeterministicAndLimitationsDoNotBecomeWarnings() throws Exception {
        List<NormalizedSample> train = List.of(prose("a", uniqueProse(12, "determinism"),
                ContentClassifier.NATURAL_LANGUAGE_PROSE));
        List<NormalizedSample> val = List.of(prose("b", uniqueProse(4, "determinism-val"),
                ContentClassifier.NATURAL_LANGUAGE_PROSE));
        JSONObject prep = prepDiagnostics();
        JSONArray limitations = new JSONArray().put(new JSONObject()
                .put("code", "TEMPLATE_FAMILY_DIAGNOSTICS_INCOMPLETE")
                .put("observed", 150000L).put("trackedExactly", 140000L)
                .put("estimated", 0L).put("notClassified", 10000L)
                .put("message", "Simulated diagnostic reporting limitation only; data not discarded"));
        prep.put("diagnosticLimitations", limitations);

        JSONObject r1 = evaluate(train, val, prep);
        JSONObject r2 = evaluate(train, val, prep);
        assertEquals(r1.getJSONObject("contentQuality").toString(), r2.getJSONObject("contentQuality").toString());
        assertEquals(r1.getJSONArray("warnings").toString(), r2.getJSONArray("warnings").toString());
        assertEquals(r1.getJSONArray("warningDetails").toString(), r2.getJSONArray("warningDetails").toString());
        assertEquals(r1.getJSONArray("recordDiagnostics").toString(), r2.getJSONArray("recordDiagnostics").toString());
        assertEquals(DatasetQualification.PREPARATION_VERSION, r1.getString("preparationVersion"));
        assertEquals(DatasetQualification.QUALITY_POLICY_VERSION, r1.getString("qualityPolicyVersion"));

        // Diagnostic limitations are preserved separately and never become quality warnings.
        assertTrue(r1.has("diagnosticLimitations"));
        assertEquals("TEMPLATE_FAMILY_DIAGNOSTICS_INCOMPLETE",
                r1.getJSONArray("diagnosticLimitations").getJSONObject(0).getString("code"));
        JSONArray warnings = r1.getJSONArray("warnings");
        for (int i = 0; i < warnings.length(); i++) {
            String w = warnings.optString(i).toLowerCase(Locale.ROOT);
            assertFalse("diagnostic limitation must not become a quality warning: " + w,
                    w.contains("diagnostic reporting limitation") || w.contains("template-family diagnostics"));
        }
        // Same clean data without the limitation yields the same qualification verdict/warnings.
        JSONObject baseline = evaluate(train, val, prepDiagnostics());
        assertEquals(baseline.optString("verdict"), r1.optString("verdict"));
        assertEquals(baseline.getJSONArray("warnings").toString(), r1.getJSONArray("warnings").toString());
    }

    @Test
    public void exactTemplateFamilyCounterHandlesMoreThanOneHundredThousandDistinctKeys() throws Exception {
        Path work = tempFolder.newFolder("template_counter_work").toPath();
        int distinct = 100_010;
        DiskTemplateFamilyCounter counter = new DiskTemplateFamilyCounter(work, "templates", 1024);
        for (int i = 0; i < distinct; i++) {
            counter.observe("template key document " + i + " varying");
        }
        for (int i = 0; i < 4; i++) {
            counter.observe("template key document 0 varying");
        }
        counter.observe("   ");
        JSONObject s = counter.summary();
        assertEquals(distinct, s.getLong("templateKeysObserved"));
        assertEquals(distinct + 4L, s.getLong("templateKeyOccurrencesObserved"));
        assertEquals(distinct, s.getLong("templateKeysTrackedExactly"));
        assertEquals(0L, s.getLong("templateKeysEstimated"));
        assertEquals(0L, s.getLong("templateKeysNotClassified"));
        assertFalse(s.getBoolean("templateFamilyTrackingLimited"));
        assertEquals(1, s.getInt("templateFamiliesCount"));
        assertEquals(5L, s.getLong("templateFamilyDocuments"));
        assertEquals("template key document 0 varying",
                s.getJSONArray("templateFamilies").getJSONObject(0).getString("template"));
        assertEquals(5, s.getJSONArray("templateFamilies").getJSONObject(0).getInt("documents"));
        counter.close();

        // Failure to persist exact diagnostics is reported explicitly and does not fabricate totals.
        Path missing = tempFolder.getRoot().toPath().resolve("missing-dir").resolve("templates");
        DiskTemplateFamilyCounter failed = new DiskTemplateFamilyCounter(missing, "templates", 256);
        for (int i = 0; i < 300; i++) failed.observe("key " + i);
        JSONObject fs = failed.summary();
        assertTrue(fs.getBoolean("templateFamilyTrackingLimited"));
        assertEquals(300L, fs.getLong("templateKeysObserved"));
        assertEquals(300L, fs.getLong("templateKeyOccurrencesObserved"));
        assertEquals(0L, fs.getLong("templateKeysTrackedExactly"));
        assertEquals(0L, fs.getLong("templateKeysEstimated"));
        assertEquals(300L, fs.getLong("templateKeysNotClassified"));
        failed.close();
    }

    @Test
    public void warningCategoriesAreStructuredAndAdmissionBlocksOnlyIntegrityProblemsAndStaleArtifacts() throws Exception {
        File artifact = prepareTinyArtifact("warning_policy");
        EvoDatasetArtifact baseMeta = EvoDatasetArtifact.loadMetadataOnly(artifact);
        JSONObject base = baseMeta.getQualificationReport();
        JSONObject report = new JSONObject(base.toString());
        report.put("verdict", "QUALIFIED_WITH_WARNINGS");
        JSONArray warnings = new JSONArray();
        warnings.put("QUALITY_WARNING_RECORDS: 2 record(s) have minor content warnings");
        warnings.put("REVIEW_RECORDS: 1 record(s) flagged for review");
        report.put("warnings", warnings);
        JSONArray details = new JSONArray();
        details.put(new JSONObject().put("code", "QUALITY_WARNING_RECORDS")
                .put("category", "CONTENT_QUALITY").put("severity", "WARNING")
                .put("provenance", "DatasetQualificationEvaluator")
                .put("message", "2 record(s) have minor content warnings"));
        details.put(new JSONObject().put("code", "REVIEW_RECORDS")
                .put("category", "CONTENT_REVIEW").put("severity", "REVIEW")
                .put("provenance", "DatasetQualificationEvaluator")
                .put("message", "1 record(s) flagged for review"));
        report.put("warningDetails", details);
        rewriteReport(artifact, baseMeta, report);

        // Advisory warnings (CONTENT_QUALITY + CONTENT_REVIEW) no longer block admission.
        DatasetAdmissionGate.Result advisory = DatasetAdmissionGate.evaluate(artifact, false);
        assertTrue("advisory warnings must be admitted without a warning bypass", advisory.isAdmitted());
        assertEquals(2, advisory.getWarningCategories().size());
        assertTrue(advisory.getReasons().toString().contains("CONTENT_QUALITY"));

        DatasetAdmissionGate.Result all = DatasetAdmissionGate.evaluate(artifact,
                DatasetAdmissionGate.WarningPolicy.explicitAll("test-all"));
        assertTrue(all.isAdmitted());

        DatasetAdmissionGate.Result limited = DatasetAdmissionGate.evaluate(artifact,
                DatasetAdmissionGate.WarningPolicy.explicit("test-limited", List.of("CONTENT_QUALITY")));
        assertTrue("category-limited policy no longer blocks advisory review records", limited.isAdmitted());
        assertTrue("advisory CONTENT_REVIEW is not a blocking category",
                limited.getBlockedWarningCategories().isEmpty());
        assertEquals("test-limited", limited.getPolicyProvenance());

        DatasetAdmissionGate.Result both = DatasetAdmissionGate.evaluate(artifact,
                DatasetAdmissionGate.WarningPolicy.explicit("test-both", List.of("CONTENT_QUALITY", "CONTENT_REVIEW")));
        assertTrue("policy allowing both present categories may admit", both.isAdmitted());

        // Legacy artifact without warningDetails derives categories from warning codes.
        JSONObject legacy = new JSONObject(report.toString());
        legacy.remove("warningDetails");
        rewriteReport(artifact, baseMeta, legacy);
        assertTrue("advisory categories derived from legacy warning codes are admitted",
                DatasetAdmissionGate.evaluate(artifact,
                        DatasetAdmissionGate.WarningPolicy.explicit("legacy-limited", List.of("CONTENT_QUALITY"))).isAdmitted());
        assertTrue(DatasetAdmissionGate.evaluate(artifact,
                DatasetAdmissionGate.WarningPolicy.explicit("legacy-both",
                        List.of("CONTENT_QUALITY", "CONTENT_REVIEW"))).isAdmitted());

        // Fundamental integrity warnings still block a QUALIFIED_WITH_WARNINGS report.
        JSONObject integrityWarn = new JSONObject(report.toString());
        integrityWarn.put("verdict", "QUALIFIED_WITH_WARNINGS");
        integrityWarn.put("warnings", new JSONArray().put("LEAKAGE_UNVERIFIED: leakage report missing or not verified"));
        integrityWarn.put("warningDetails", new JSONArray().put(new JSONObject()
                .put("code", "LEAKAGE_UNVERIFIED").put("category", "INTEGRITY").put("severity", "ERROR")
                .put("provenance", "DatasetQualificationEvaluator").put("message", "leakage report missing")));
        rewriteReport(artifact, baseMeta, integrityWarn);
        DatasetAdmissionGate.Result integrityBlocked = DatasetAdmissionGate.evaluate(artifact, false);
        assertFalse("leakage-unverified integrity warning must block", integrityBlocked.isAdmitted());
        assertTrue(integrityBlocked.getBlockedWarningCategories().contains("INTEGRITY"));

        // Stale policy/preparation versions and fingerprint mismatches remain blocked even with opt-in.
        JSONObject stale = new JSONObject(base.toString());
        stale.put("verdict", "QUALIFIED");
        stale.put("preparationVersion", "phase-old");
        rewriteReport(artifact, baseMeta, stale);
        DatasetAdmissionGate.Result staleResult = DatasetAdmissionGate.evaluate(artifact, true);
        assertFalse("stale qualification report must be blocked", staleResult.isAdmitted());
        assertTrue(staleResult.getReasons().toString().contains("stale"));

        JSONObject stalePolicy = new JSONObject(base.toString());
        stalePolicy.put("verdict", "QUALIFIED");
        stalePolicy.put("qualityPolicyVersion", "old-policy");
        rewriteReport(artifact, baseMeta, stalePolicy);
        assertFalse(DatasetAdmissionGate.evaluate(artifact, true).isAdmitted());

        JSONObject badFp = new JSONObject(base.toString());
        badFp.put("verdict", "QUALIFIED");
        badFp.put("datasetFingerprint", "sha256:stale-fingerprint");
        rewriteReport(artifact, baseMeta, badFp);
        assertFalse(DatasetAdmissionGate.evaluate(artifact, true).isAdmitted());
    }

    @Test
    public void languageDeclarationPreservedAndTechnicalEnglishNotMisclassified() {
        String technicalEnglish = "To begin, let's review the definitions of the beta function and gamma function. "
                + "The beta function is defined as follows: B(a, b) = integral from 0 to 1 t^(a-1)(1-t)^(b-1) dt, "
                + "where a and b are positive. The gamma function uses sin(x), cos(y), and variables i, w, and y. "
                + "These functions are closely related through the identity, which allows us to simplify expressions "
                + "and prove the result for all positive parameters in the usual mathematical setting.";
        LanguageDetector.Result r = LanguageDetector.detect(technicalEnglish);
        assertEquals("technical English with math tokens must not be misdetected", "en", r.language);
        assertFalse("math variables/functions must not create false mixed-language evidence", r.mixed);

        String french = "Le système stocke les données sur le disque et ne conserve pas tous les enregistrements "
                + "en mémoire pendant le traitement. Les ingénieurs vérifient le comportement avec des tests "
                + "automatisés et des diagnostics clairs pour chaque composant du pipeline.";
        LanguageDetector.Result fr = LanguageDetector.detect(french);
        assertEquals("fr", fr.language);

        String mixed = "The development team reviewed the architecture and decided that the pipeline must be tested "
                + "before deployment. Das Entwicklungsteam hat die Architektur geprüft und entschieden, dass die "
                + "Pipeline vor dem Einsatz getestet werden muss.";
        LanguageDetector.Result mr = LanguageDetector.detect(mixed);
        assertTrue("balanced mixed-language document must retain mixed detection", mr.mixed);
        assertFalse(mr.alternatives.isEmpty());
    }

    @Test
    public void bothForgeAdmissionPathsShareWarningPolicySemantics() {
        JSONObject ui = new JSONObject();
        ui.put("datasetAllowQualifiedWithWarnings", true);
        ui.put("datasetAllowedWarningCategories", "CONTENT_QUALITY, CONTENT_REVIEW");
        DatasetAdmissionGate.WarningPolicy enginePolicy = LLMDarwinEngine.resolveForgeWarningPolicy(ui);

        ForgeJob job = new ForgeJob("policy-test");
        job.setAllowQualifiedWithWarnings(true);
        job.setAllowedQualifiedWarningCategories("CONTENT_QUALITY, CONTENT_REVIEW");
        DatasetAdmissionGate.WarningPolicy jobPolicy = job.admissionWarningPolicy();

        assertTrue(enginePolicy.isAllowWarnings());
        assertTrue(jobPolicy.isAllowWarnings());
        assertEquals(enginePolicy.getAllowedCategories(), jobPolicy.getAllowedCategories());
        assertTrue(enginePolicy.allowsCategory("CONTENT_QUALITY"));
        assertTrue(jobPolicy.allowsCategory("CONTENT_REVIEW"));
        assertFalse(enginePolicy.allowsCategory("LANGUAGE"));
        assertFalse(jobPolicy.allowsCategory("LANGUAGE"));

        JSONObject strictUi = new JSONObject();
        assertFalse(LLMDarwinEngine.resolveForgeWarningPolicy(strictUi).isAllowWarnings());
        ForgeJob strictJob = new ForgeJob("strict-policy-test");
        assertFalse(strictJob.admissionWarningPolicy().isAllowWarnings());
    }

    @Test
    public void declaredLanguageMismatchWarningIsPreservedWhenSourceDeclaresWrongLanguage() throws Exception {
        File dir = tempFolder.newFolder("declared_language_source");
        String french = "Le système stocke les données sur le disque et ne conserve pas tous les enregistrements "
                + "en mémoire pendant le traitement. Les ingénieurs vérifient le comportement avec des tests "
                + "automatisés et des diagnostics clairs pour chaque composant du pipeline. "
                + "Rapport " + 17;
        StringBuilder jsonl = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            JSONObject rec = new JSONObject();
            rec.put("id", "fr-declared-en-" + i);
            rec.put("text", french + " identifiant " + (i * 7919));
            rec.put("language", "en"); // explicit source declaration must be preserved
            jsonl.append(rec).append('\n');
        }
        File file = new File(dir, "records.jsonl");
        Files.writeString(file.toPath(), jsonl.toString(), StandardCharsets.UTF_8);
        File outDir = tempFolder.newFolder("declared_language_out");
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, file.getAbsolutePath(), "FILE")),
                new DatasetPreparationContext(0, null), outDir);
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        EvoDatasetArtifact artifact = EvoDatasetArtifact.loadMetadataOnly(new File(result.getOutputPath()));
        assertNotNull(artifact.getQualificationReport());
        JSONObject qual = artifact.getQualificationReport();
        boolean foundMismatch = false;
        JSONArray warnings = qual.optJSONArray("warnings");
        for (int i = 0; warnings != null && i < warnings.length(); i++) {
            if (warnings.getString(i).startsWith("LANGUAGE_DECLARATION_MISMATCH")) foundMismatch = true;
        }
        assertTrue("explicit declared language mismatch must be reported, not silently overwritten: "
                + warnings, foundMismatch || (qual.optJSONObject("contentQuality") != null
                && qual.optJSONObject("contentQuality").optJSONObject("severeIndicators") != null
                && qual.optJSONObject("contentQuality").optJSONObject("severeIndicators")
                    .optLong("languageMismatch") > 0));
        // Verify stored sample still carries the explicit declaration and separate detected language.
        boolean inspected = false;
        try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                Files.newInputStream(new File(result.getOutputPath()).toPath()), StandardCharsets.UTF_8)) {
            java.util.zip.ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if ("data.jsonl".equals(e.getName())) {
                    String line = new String(zis.readAllBytes(), StandardCharsets.UTF_8).split("\n")[0];
                    JSONObject o = new JSONObject(line);
                    assertEquals("en", o.optString("language"));
                    assertEquals("fr", o.getJSONObject("metadata").optString("detectedLanguage"));
                    inspected = true;
                    break;
                }
            }
        }
        assertTrue("data.jsonl entry must be inspectable", inspected);
    }

    private void rewriteReport(File artifact, EvoDatasetArtifact meta, JSONObject report) throws Exception {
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
}
