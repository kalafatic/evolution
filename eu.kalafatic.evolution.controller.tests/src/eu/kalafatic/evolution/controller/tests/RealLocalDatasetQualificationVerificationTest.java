package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate;
import eu.kalafatic.evolution.forge.data.api.artifact.DatasetQualification;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Real local-dataset qualification run (skipped when the local workspace corpora are not
 * present). It prepares heterogeneous local sources into a NEW canonical .evodata artifact,
 * runs qualification + tokenizer evaluation + admission, and inspects both partitions.
 * Originals are never modified; no training/publication occurs.
 */
public class RealLocalDatasetQualificationVerificationTest {

    @Test
    public void prepareQualifyAndInspectRealHeterogeneousLocalDataset() throws Exception {
        File realParquet = new File("/home/petr/workspace/forge-input/no_robots/0000.parquet");
        File testsDir = new File("/home/petr/workspace/TESTS/111226");
        Assume.assumeTrue("local workspace datasets are unavailable",
                realParquet.isFile() && testsDir.isDirectory());

        List<String> sourcePaths = new ArrayList<>();
        sourcePaths.add(realParquet.getAbsolutePath());
        sourcePaths.add(testsDir.getAbsolutePath());
        Map<String, String> beforeHashes = new LinkedHashMap<>();
        Map<String, Long> beforeSizes = new LinkedHashMap<>();
        for (String p : sourcePaths) {
            snapshot(new File(p), beforeHashes, beforeSizes);
        }

        File outDir = new File("/home/petr/workspace/phase4_qualification");
        assertTrue(outDir.isDirectory() || outDir.mkdirs());
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date());
        File target = new File(outDir, "phase4_qualified_" + stamp + ".evodata");
        int suffix = 1;
        while (target.exists()) {
            target = new File(outDir, "phase4_qualified_" + stamp + "_" + suffix++ + ".evodata");
        }

        List<DatasetItem> items = new ArrayList<>();
        for (String p : sourcePaths) {
            File f = new File(p);
            items.add(new DatasetItem(true, p, f.isDirectory() ? "FOLDER" : "FILE"));
        }
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, msg -> {
            if (msg != null && (msg.contains("[FORGE-QUALITY]") || msg.contains("[FORGE-PERF]")
                    || msg.contains("[FORGE-PROCESS]") || msg.contains("[FORGE-IO]"))) {
                System.out.println(msg);
            }
        });
        ctx.setTargetOutputFile(target);
        ctx.setValidationSplitRatio(0.10);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(items, ctx, outDir);
        System.out.printf(Locale.ROOT,
                "[REAL-QUALIFICATION] status=%s output=%s read=%d accepted=%d rejected=%d duplicates=%d failedSources=%d%n",
                result.getStatus(), result.getOutputPath(), result.getRecordsRead(), result.getRecordsAccepted(),
                result.getRecordsRejected(), result.getDuplicateCount(), result.getFailedSources().size());
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        assertTrue("new artifact must exist", target.isFile());
        assertTrue("accepted records must be present", result.getRecordsAccepted() > 0);

        EvoDatasetArtifact meta = EvoDatasetArtifact.loadMetadataOnly(target);
        JSONObject qual = meta.getQualificationReport();
        assertNotNull("qualification report must be persisted", qual);
        assertEquals(DatasetQualification.SCHEMA_VERSION, qual.optString("schemaVersion"));
        System.out.printf(Locale.ROOT,
                "[REAL-QUALIFICATION] fingerprint=%s verdictBeforeTokenizer=%s accepted=%d warnings=%s reasons=%s%n",
                meta.getDatasetFingerprint(), qual.optString("verdict"), qual.optLong("acceptedRecords"),
                qual.optJSONArray("warnings"), qual.optJSONArray("qualificationReasons"));
        System.out.println("[REAL-QUALIFICATION] contentQuality=" + qual.optJSONObject("contentQuality"));
        System.out.println("[REAL-QUALIFICATION] naturalLanguage=" + qual.optJSONObject("naturalLanguage"));
        System.out.println("[REAL-QUALIFICATION] trainValidation=" + qual.optJSONObject("trainValidation"));
        System.out.println("[REAL-QUALIFICATION] leakage=" + qual.optJSONObject("leakage"));
        System.out.println("[REAL-QUALIFICATION] contentDistribution=" + qual.optJSONObject("contentDistribution"));
        System.out.println("[REAL-QUALIFICATION] languageDistribution=" + qual.optJSONObject("languageDistribution"));
        String fingerprintBefore = meta.getDatasetFingerprint();
        String dataShaBefore = meta.getDataSha256();
        String valShaBefore = meta.getValSha256();

        // Build a bounded tokenizer-training sample from the training partition only.
        StringBuilder tokenizerSample = new StringBuilder();
        StreamingNormalizedData trainStream = new StreamingNormalizedData(target, "data.jsonl");
        for (NormalizedSample s : trainStream) {
            String t = s.toFullText();
            if (t != null) tokenizerSample.append(t).append("\n\n");
            if (tokenizerSample.length() >= 2_000_000) break;
        }
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(tokenizerSample.toString(), 512);
        JSONObject updated = DatasetQualificationEvaluator.evaluateTokenizerAndUpdateArtifact(
                target, tokenizer, "SimpleBPETokenizer", "2.0",
                List.of("<unk>", "<s>", "</s>", "<pad>", "<eos>", "<bos>", "<|endoftext|>"), 2048);
        assertNotNull(updated);
        EvoDatasetArtifact after = EvoDatasetArtifact.loadMetadataOnly(target);
        assertEquals("fingerprint must survive qualification metadata update", fingerprintBefore, after.getDatasetFingerprint());
        assertEquals(dataShaBefore, after.getDataSha256());
        assertEquals(valShaBefore, after.getValSha256());
        assertEquals("SimpleBPETokenizer", after.getTokenizerType());
        JSONObject finalQual = after.getQualificationReport();
        System.out.printf(Locale.ROOT,
                "[REAL-QUALIFICATION] verdictAfterTokenizer=%s tokenizerCompatibility=%s warnings=%s%n",
                finalQual.optString("verdict"), finalQual.optJSONObject("tokenizerCompatibility"),
                finalQual.optJSONArray("warnings"));
        DatasetAdmissionGate.Result strict = DatasetAdmissionGate.evaluate(target, false);
        DatasetAdmissionGate.Result warningsAllowed = DatasetAdmissionGate.evaluate(target, true);
        System.out.printf(Locale.ROOT, "[REAL-QUALIFICATION] admissionStrict=%s admissionWarningsPolicy=%s%n",
                strict.summary(), warningsAllowed.summary());
        assertFalse("NOT_EVALUATED/REJECTED must never be admitted",
                finalQual.optString("verdict").equals("NOT_EVALUATED")
                        && warningsAllowed.isAdmitted());
        assertTrue("admission must at least succeed under explicit warning policy unless rejected/review",
                warningsAllowed.isAdmitted() || "REQUIRES_REVIEW".equals(finalQual.optString("verdict"))
                        || "REJECTED".equals(finalQual.optString("verdict")));

        // Inspect both partitions by streaming the canonical artifact (bounded memory).
        long train = 0, val = 0, trainChars = 0, valChars = 0;
        Map<String, Integer> trainFormats = new LinkedHashMap<>();
        Map<String, Integer> valFormats = new LinkedHashMap<>();
        String trainFirst = null;
        String valFirst = null;
        for (NormalizedSample s : new StreamingNormalizedData(target, "data.jsonl", "val_data.jsonl")) {
            String part = String.valueOf(s.getMetadata().get("partition"));
            String fmt = String.valueOf(s.getMetadata().get("sourceFormat"));
            String text = s.toFullText();
            if ("validation".equals(part)) {
                val++; valChars += text == null ? 0 : text.length();
                valFormats.merge(fmt, 1, Integer::sum);
                if (valFirst == null && text != null && !text.isBlank()) valFirst = text.substring(0, Math.min(160, text.length()));
            } else {
                train++; trainChars += text == null ? 0 : text.length();
                trainFormats.merge(fmt, 1, Integer::sum);
                if (trainFirst == null && text != null && !text.isBlank()) trainFirst = text.substring(0, Math.min(160, text.length()));
            }
        }
        System.out.printf(Locale.ROOT,
                "[REAL-QUALIFICATION] partitions train=%d (chars=%d, formats=%s) validation=%d (chars=%d, formats=%s)%n",
                train, trainChars, trainFormats, val, valChars, valFormats);
        System.out.println("[REAL-QUALIFICATION] trainSamplePreview=" + trainFirst);
        System.out.println("[REAL-QUALIFICATION] validationSamplePreview=" + valFirst);
        assertEquals("canonical artifact total records", result.getRecordsAccepted(), train + val);
        assertTrue("training partition must be non-empty", train > 0);
        assertTrue("validation partition must be non-empty with 10% split", val > 0);
        assertTrue("heterogeneous formats must be present in training",
                trainFormats.keySet().stream().distinct().count() >= 2);

        // Originals unchanged.
        for (String p : sourcePaths) {
            assertUnchanged(new File(p), beforeHashes, beforeSizes);
        }
        System.out.printf(Locale.ROOT, "[REAL-QUALIFICATION] artifactPath=%s bytes=%d%n",
                target.getAbsolutePath(), target.length());
    }

    private static void snapshot(File f, Map<String, String> hashes, Map<String, Long> sizes) throws Exception {
        if (f.isFile()) {
            sizes.put(f.getAbsolutePath(), f.length());
            hashes.put(f.getAbsolutePath(), sha256(f));
            return;
        }
        File[] children = f.listFiles();
        if (children == null) return;
        java.util.Arrays.sort(children, java.util.Comparator.comparing(File::getName));
        for (File c : children) {
            if (c.isFile()) {
                sizes.put(c.getAbsolutePath(), c.length());
                hashes.put(c.getAbsolutePath(), sha256(c));
            }
        }
    }

    private static void assertUnchanged(File f, Map<String, String> hashes, Map<String, Long> sizes) throws Exception {
        if (f.isFile()) {
            assertEquals("original size unchanged: " + f, (long) sizes.get(f.getAbsolutePath()), f.length());
            assertEquals("original hash unchanged: " + f, hashes.get(f.getAbsolutePath()), sha256(f));
            return;
        }
        File[] children = f.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.isFile()) {
                assertEquals("original file still present with size: " + c,
                        (long) sizes.get(c.getAbsolutePath()), c.length());
                assertEquals("original file hash unchanged: " + c,
                        hashes.get(c.getAbsolutePath()), sha256(c));
            }
        }
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream in = new java.io.BufferedInputStream(new java.io.FileInputStream(f))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
