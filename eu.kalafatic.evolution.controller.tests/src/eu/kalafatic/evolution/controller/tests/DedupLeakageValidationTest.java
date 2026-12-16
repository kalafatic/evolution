package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
import eu.kalafatic.evolution.forge.data.impl.service.DiskSimHashIndex;
import eu.kalafatic.evolution.forge.data.impl.service.PreparationDiagnostics;
import eu.kalafatic.evolution.forge.data.impl.service.StreamingPreparationPipeline;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 deduplication and partition-leakage validation:
 * per-class TP/FP/FN/precision/recall/F1 on a larger labeled corpus, exhaustive LSH
 * verification against brute-force Hamming distance, and duplicate/derived-group partition
 * isolation with a machine-readable per-artifact leakage report.
 */
public class DedupLeakageValidationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static String baseDoc(int id, int words) {
        StringBuilder sb = new StringBuilder();
        sb.append("unique base document ").append(id).append(" marker ").append(id * 9973L).append(' ');
        int j = 0;
        while (wordCount(sb) < words) {
            sb.append("topic").append(id).append("word").append(j).append(' ');
            j++;
        }
        return sb.toString();
    }

    private static int wordCount(CharSequence s) {
        int c = 0; boolean in = false;
        for (int i = 0; i < s.length(); i++) {
            boolean ws = Character.isWhitespace(s.charAt(i));
            if (!ws && !in) { c++; in = true; }
            else if (ws) in = false;
        }
        return c;
    }

    private static List<String> hardNegatives() {
        List<String> negs = new ArrayList<>();
        // Legitimate documents sharing boilerplate (template similarity must NOT merge/dedup)
        String open = "Hello young learners! Today let us explore a fun concept called ";
        String close = " In this lesson we learned something new and hope you enjoyed the activity.";
        negs.add(open + "photosynthesis and chlorophyll in green plants absorb sunlight to make glucose and oxygen in leaves stems roots gardens classrooms laboratories. "
                + "Botany students measure leaf surface area, stomata density, carbon dioxide uptake and water transport through xylem vessels." + close);
        negs.add(open + "recursion and algorithms in software engineering solve problems with functions, stacks, queues, binary trees, sorting networks, graph traversal, hashing and dynamic programming. "
                + "Programmers analyze time complexity, memory locality, compiler optimization and parallel scheduling on modern processors." + close);
        negs.add(open + "plate tectonics explains earthquakes, volcanic eruptions, mountain building, subduction zones, continental drift, ocean trenches and seismic wave propagation across geological eras. "
                + "Geologists map fault lines, measure crustal deformation, date rock strata and interpret magnetic anomalies along mid-ocean ridges." + close);
        negs.add(open + "marine biology studies coral reefs, plankton blooms, deep sea hydrothermal vents, fish migration, whale communication, ocean acidification and coastal mangrove ecosystems. "
                + "Researchers sample salinity, temperature, dissolved oxygen and nutrient levels from research vessels and autonomous underwater vehicles." + close);
        negs.add(open + "sustainable agriculture combines crop rotation, soil microbiology, irrigation scheduling, integrated pest management, seed genetics and post-harvest storage logistics. "
                + "Farmers monitor weather forecasts, soil moisture sensors, nitrogen balance and biodiversity hedgerows to improve yields while protecting watersheds." + close);
        // Technical documents sharing terminology but materially different (must NOT dedup)
        String techBoiler = "technical report overview introduction methods results discussion conclusion references appendix ";
        negs.add(techBoiler + "compiler optimization loop vectorization register allocation instruction scheduling cache locality branch prediction speculative execution pipeline hazard memory ordering atomic operations lock contention thread pool latency throughput profiling benchmark microarchitecture superscalar decoder reorder buffer.");
        negs.add(techBoiler + "coral reef ecology tropical fish biodiversity ocean acidification thermal bleaching symbiotic algae plankton currents larval migration nursery habitat conservation marine protected zones salinity gradients dissolved oxygen coastal fishing pressure climate adaptation restoration surveys underwater photography.");
        negs.add(techBoiler + "medieval trade routes silk road caravan cities merchant guilds spice markets harbor taxation currency exchange caravan insurance camel logistics oasis agriculture desert hydrology regional diplomacy chronicles travel diaries cartography navigation instruments.");
        negs.add(techBoiler + "jazz harmonic theory chord substitutions improvisation modal scales rhythm changes brass arrangements swing phrasing studio recording microphone placement analog mixing tape saturation mastering loudness perception audience dynamics live performance acoustics.");
        negs.add(techBoiler + "glacier dynamics ice sheet mass balance crevasse formation subglacial hydrology meltwater channels iceberg calving sea level projection satellite altimetry ice core isotopes paleoclimate reconstruction permafrost thaw polar ocean circulation.");
        // Short legitimate documents
        negs.add("Short definition: an axiom is a self-evident logical principle.");
        negs.add("Short note: water boils at one hundred degrees Celsius at sea level.");
        negs.add("Short reminder: back up important datasets before migration.");
        negs.add("Short glossary: cache memory stores frequently used data.");
        negs.add("Short statement: the meeting is scheduled for Tuesday morning.");
        // Multilingual negative documents
        negs.add("Tento dokument popisuje architekturu systému a způsob ukládání dat na disk bez načtení celého korpusu do paměti.");
        negs.add("Dieses Dokument beschreibt die Systemarchitektur und die Speicherung der Daten auf der Festplatte ohne den gesamten Korpus im Speicher zu halten.");
        negs.add("Ce document décrit l'architecture du système et le stockage des données sur le disque sans conserver tout le corpus en mémoire.");
        negs.add("Este documento describe la arquitectura del sistema y el almacenamiento de los datos en disco sin mantener todo el corpus en memoria.");
        negs.add("Этот документ описывает архитектуру системы и хранение данных на диске без удержания всего корпуса в памяти.");
        return negs;
    }

    private static final class ClassResult {
        String className;
        int totalDocs;
        int expected;
        int exactDup, normDup, nearDup;
        int tp, fp, fn;
        double precision, recall, f1;
        long candidateComparisons, exactSetSize, normSetSize, indexedSimHash;
    }

    private ClassResult measureClass(String className, int baseCount, int expectedDuplicates, String variantKind,
                                     int variantsPerBase, int unicodeBaseCount) throws Exception {
        File dir = tempFolder.newFolder("dedup_" + className.replaceAll("[^a-z0-9]", "_"));
        List<String> bases = new ArrayList<>();
        List<String> unicodeBases = new ArrayList<>();
        int total = 0;
        for (int i = 0; i < baseCount; i++) {
            String b;
            if (unicodeBaseCount > 0 && i < unicodeBaseCount) {
                b = "Café résumé naïve " + baseDoc(i, 120) + " — déjà vu, façade, coöperate, señor, über.";
                unicodeBases.add(b);
            } else {
                b = baseDoc(i, 130);
            }
            bases.add(b);
            Files.writeString(new File(dir, String.format("a_base_%03d.txt", i)).toPath(), b, StandardCharsets.UTF_8);
            total++;
        }
        int variantBaseLimit = unicodeBaseCount > 0 ? unicodeBaseCount : baseCount;
        for (int i = 0; i < variantBaseLimit; i++) {
            String b = bases.get(i);
            for (int k = 0; k < variantsPerBase; k++) {
                String v;
                switch (variantKind) {
                    case "exact":
                        v = b;
                        break;
                    case "unicode":
                        v = k % 2 == 0
                                ? Normalizer.normalize(b, Normalizer.Form.NFD).toUpperCase(Locale.ROOT)
                                : Normalizer.normalize(b, Normalizer.Form.NFC).toUpperCase(Locale.ROOT) + " !!!";
                        break;
                    case "whitespace":
                        v = k % 2 == 0 ? b.replace(" ", "   ") + " !!!" : b.toLowerCase(Locale.ROOT).replace(" ", "\t") + " ...";
                        break;
                    case "near": {
                        String[] words = b.split(" ");
                        int pos = words.length / 2 + k;
                        words[pos] = "altered" + i + "v" + k;
                        v = String.join(" ", words);
                        break;
                    }
                    case "derived": {
                        // derived from the same source document: two local substitutions / deletion
                        String[] words = b.split(" ");
                        int p1 = words.length / 3;
                        int p2 = Math.max(p1 + 2, words.length / 2 + k);
                        words[p1] = "derived" + i + "a" + k;
                        if (p2 < words.length) words[p2] = "derived" + i + "b" + k;
                        v = String.join(" ", words);
                        break;
                    }
                    case "paraphrase": {
                        // semantic paraphrase: systematic lexical substitution across the document
                        v = b.replace("unique", "distinct").replace("base", "foundation").replace("document", "record")
                                .replace("marker", "identifier").replaceAll("word(\\d+)", "term$1")
                                .replaceAll("topic(\\d+)", "subject$1");
                        break;
                    }
                    default:
                        throw new IllegalArgumentException(variantKind);
                }
                Files.writeString(new File(dir, String.format("b_var_%03d_%d.txt", i, k)).toPath(), v, StandardCharsets.UTF_8);
                total++;
            }
        }
        List<String> negs = hardNegatives();
        for (int i = 0; i < negs.size(); i++) {
            Files.writeString(new File(dir, String.format("z_neg_%03d.txt", i)).toPath(), negs.get(i), StandardCharsets.UTF_8);
            total++;
        }

        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")), ctx, tempFolder.newFolder("out_" + className.replaceAll("[^a-z0-9]", "_")));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        JSONObject diag = result.getArtifact().getPreparationDiagnostics();
        JSONObject dedup = diag.getJSONObject("deduplication");
        ClassResult cr = new ClassResult();
        cr.className = className;
        cr.totalDocs = total;
        cr.expected = expectedDuplicates;
        cr.exactDup = diag.optInt("exactDuplicates", 0);
        cr.normDup = diag.optInt("normalizedDuplicates", 0);
        cr.nearDup = diag.optInt("nearDuplicates", 0);
        int detectedBucket;
        if ("exact".equals(variantKind)) detectedBucket = cr.exactDup;
        else if ("unicode".equals(variantKind) || "whitespace".equals(variantKind)) detectedBucket = cr.normDup;
        else detectedBucket = cr.nearDup;
        cr.tp = Math.min(detectedBucket, expectedDuplicates);
        cr.fp = Math.max(0, detectedBucket - expectedDuplicates);
        cr.fn = Math.max(0, expectedDuplicates - detectedBucket);
        cr.precision = cr.tp + cr.fp == 0 ? 1.0 : (double) cr.tp / (cr.tp + cr.fp);
        cr.recall = cr.tp + cr.fn == 0 ? 1.0 : (double) cr.tp / (cr.tp + cr.fn);
        cr.f1 = (cr.precision + cr.recall) == 0 ? 0.0 : 2.0 * cr.precision * cr.recall / (cr.precision + cr.recall);
        cr.candidateComparisons = dedup.optLong("candidateComparisons", -1);
        cr.exactSetSize = dedup.optLong("exactSetSize", -1);
        cr.normSetSize = dedup.optLong("normalizedSetSize", -1);
        cr.indexedSimHash = dedup.optLong("indexedSimHashRecords", -1);
        System.out.printf(Locale.ROOT,
                "[DEDUP-CLASS] class=%s totalDocs=%d expected=%d detected(exact=%d norm=%d near=%d) bucket=%d TP=%d FP=%d FN=%d "
                        + "precision=%.4f recall=%.4f F1=%.4f candidateComparisons=%d exactSetSize=%d normSetSize=%d indexedSimHash=%d%n",
                cr.className, cr.totalDocs, cr.expected, cr.exactDup, cr.normDup, cr.nearDup, detectedBucket,
                cr.tp, cr.fp, cr.fn, cr.precision, cr.recall, cr.f1, cr.candidateComparisons,
                cr.exactSetSize, cr.normSetSize, cr.indexedSimHash);
        assertEquals("accounting invariant", total,
                result.getRecordsAccepted() + result.getRecordsRejected() + result.getDuplicateCount());
        assertTrue("candidate comparisons must be measured", cr.candidateComparisons >= 0);
        assertTrue("candidate comparisons must stay far below all-pairs",
                cr.candidateComparisons < (long) total * total / 2);
        assertTrue("exact index growth must be observed", cr.exactSetSize > 0);
        assertTrue("normalized index growth must be observed", cr.normSetSize > 0);
        assertTrue("simhash index growth must be observed", cr.indexedSimHash > 0);
        return cr;
    }

    @Test
    public void perClassDedupMetricsOnLabeledCorpus() throws Exception {
        int base = 30;
        ClassResult exact = measureClass("exact", base, base * 2, "exact", 2, 0);
        assertEquals("exact duplicates: precision", 1.0, exact.precision, 1e-9);
        assertEquals("exact duplicates: recall", 1.0, exact.recall, 1e-9);
        assertEquals("exact duplicates must not misclassify", 0, exact.fp);

        // Unicode duplicates on 10 accented bases (two variants each)
        ClassResult unicode = measureClass("unicode-normalized", 20, 10 * 2, "unicode", 2, 10);
        assertTrue("unicode-normalized precision", unicode.precision >= 0.95);
        assertTrue("unicode-normalized recall", unicode.recall >= 0.95);
        assertEquals("unicode duplicates should be detected in normalized bucket", 0, unicode.exactDup);

        ClassResult whitespace = measureClass("whitespace-punctuation", base, base * 2, "whitespace", 2, 0);
        assertTrue("whitespace/punctuation normalized precision", whitespace.precision >= 0.95);
        assertTrue("whitespace/punctuation normalized recall", whitespace.recall >= 0.95);

        ClassResult near = measureClass("near", base, base * 2, "near", 2, 0);
        assertTrue("near-duplicate precision must stay high", near.precision >= 0.95);
        assertTrue("near-duplicate recall measured too low: " + near.recall, near.recall >= 0.80);

        ClassResult derived = measureClass("derived-family", base, base * 2, "derived", 2, 0);
        System.out.printf(Locale.ROOT, "[DEDUP-CLASS] derived-family measured recall=%.4f precision=%.4f F1=%.4f%n",
                derived.recall, derived.precision, derived.f1);
        assertTrue("derived-family precision must stay high", derived.precision >= 0.95);

        ClassResult paraphrase = measureClass("paraphrase", 25, 25, "paraphrase", 1, 0);
        System.out.printf(Locale.ROOT, "[DEDUP-CLASS] paraphrase measured recall=%.4f precision=%.4f F1=%.4f (honest measurement)%n",
                paraphrase.recall, paraphrase.precision, paraphrase.f1);
        assertTrue("paraphrase measurement must not introduce false positives", paraphrase.precision >= 0.95);
    }

    @Test
    public void exhaustiveLshVerificationAndHammingRecallGuarantee() throws Exception {
        Path dir = Files.createTempDirectory("lsh-verify-");
        try {
            int indexed = 1200;
            long[] values = new long[indexed];
            Random rnd = new Random(123456789L);
            try (DiskSimHashIndex idx = new DiskSimHashIndex(dir, "sim6.idx", 6)) {
                for (int i = 0; i < indexed; i++) {
                    values[i] = rnd.nextLong();
                    idx.add(values[i]);
                }
                assertEquals("4 LSH records per indexed document", indexed * 4L, idx.recordCount());
                int queries = 400;
                int mismatches = 0;
                int truePositives = 0;
                for (int q = 0; q < queries; q++) {
                    long query;
                    if (q < 300) {
                        long base = values[rnd.nextInt(indexed)];
                        int flips = q % 11; // 0..10 bit flips
                        long mask = 0L;
                        while (Long.bitCount(mask) < flips) mask |= (1L << rnd.nextInt(64));
                        query = base ^ mask;
                    } else {
                        query = rnd.nextLong();
                    }
                    boolean expected = false;
                    for (long v : values) {
                        if (Long.bitCount(query ^ v) <= 6) { expected = true; break; }
                    }
                    boolean actual = idx.mightContainNear(query);
                    if (actual != expected) mismatches++;
                    if (expected) truePositives++;
                }
                System.out.printf(Locale.ROOT,
                        "[LSH-VERIFY] threshold=6 indexed=%d queries=%d mismatches=%d truePositives=%d candidateComparisons=%d guaranteedMaxHamming=%d%n",
                        indexed, queries, mismatches, truePositives, idx.candidateChecks(), DiskSimHashIndex.guaranteedMaxHamming());
                assertEquals("LSH 4x16-bit + 1-bit neighbour probing must match exhaustive Hamming search", 0, mismatches);
                assertEquals(7, DiskSimHashIndex.guaranteedMaxHamming());
                assertTrue("candidate comparisons must be recorded", idx.candidateChecks() > 0);
            }
            // Explicit distance-7 recall guarantee with threshold 7.
            try (DiskSimHashIndex idx7 = new DiskSimHashIndex(dir, "sim7.idx", 7)) {
                long base = new Random(77L).nextLong();
                idx7.add(base);
                long mask7 = 0L;
                for (int b = 0; b < 7; b++) mask7 |= (1L << (b * 9));
                assertTrue("distance-7 neighbour must be found under threshold 7", idx7.mightContainNear(base ^ mask7));
                long far = base ^ 0x7F7F7F7F7F7F7F7FL;
                assertFalse("clearly distant hash must not match", idx7.mightContainNear(far));
            }
        } finally {
            try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static String findGroupKey(boolean wantVal, double split, String prefix) {
        for (int i = 0; i < 20000; i++) {
            String key = prefix + i;
            if (StreamingPreparationPipeline.partitionIsValidation("group:" + key, split) == wantVal) return key;
        }
        throw new IllegalStateException("no group key for wantVal=" + wantVal);
    }

    private static String findConversationTree(boolean wantVal, double split) {
        for (int i = 0; i < 20000; i++) {
            String tree = "tree" + i;
            if (StreamingPreparationPipeline.partitionIsValidation("conversation:" + tree, split) == wantVal) return tree;
        }
        throw new IllegalStateException("no conversation tree for wantVal=" + wantVal);
    }

    private static void appendRecord(StringBuilder jsonl, JSONObject rec) {
        jsonl.append(rec.toString()).append('\n');
    }

    private static JSONObject record(String id, String text, JSONObject metadata) {
        JSONObject rec = new JSONObject();
        rec.put("id", id);
        rec.put("text", text);
        if (metadata != null) rec.put("metadata", metadata);
        return rec;
    }

    private static String readZipEntry(File zip, String name) throws Exception {
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zip), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (name.equals(e.getName())) {
                    return new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                }
                zis.closeEntry();
            }
        }
        return null;
    }

    @Test
    public void partitionIsolationAndMachineReadableLeakageReport() throws Exception {
        File dir = tempFolder.newFolder("partition_leakage");
        double split = 0.5;
        String valGroup = findGroupKey(true, split, "explicitValGroup-");
        String trainGroup = findGroupKey(false, split, "explicitTrainGroup-");
        String valFamily = findGroupKey(true, split, "documentFamilyVal-");
        String trainFamily = findGroupKey(false, split, "documentFamilyTrain-");
        String valConversation = findConversationTree(true, split);

        StringBuilder jsonl = new StringBuilder();
        // Exact duplicate pair (only one accepted; none can leak)
        String exactText = "Exact duplicate sample with unique marker EXACT-LEAK-CHECK and enough words for validation.";
        appendRecord(jsonl, record("exact1", exactText, null));
        appendRecord(jsonl, record("exact2", exactText, null));
        // Normalized duplicate pair (case/whitespace/punctuation)
        String normBase = "Normalized duplicate sample with unique marker NORM-LEAK-CHECK and enough words for validation.";
        appendRecord(jsonl, record("norm1", normBase, null));
        appendRecord(jsonl, record("norm2", normBase.toUpperCase(Locale.ROOT).replace(" ", "   ") + " !!!", null));
        // Near duplicate pair (one changed token)
        StringBuilder near = new StringBuilder("Near duplicate long document marker NEAR-LEAK-CHECK ");
        for (int i = 0; i < 120; i++) near.append("nearbase").append(i).append(' ');
        String nearA = near.toString();
        String nearB = nearA.replace("nearbase60", "neardifferent60");
        appendRecord(jsonl, record("near1", nearA, null));
        appendRecord(jsonl, record("near2", nearB, null));

        // Explicit document groups: three distinct content variants sharing group key, via aliases.
        appendRecord(jsonl, record("gv1", "Explicit validation group variant one unique text alpha beta gamma.",
                new JSONObject().put("partitionGroupKey", valGroup)));
        appendRecord(jsonl, record("gv2", "Explicit validation group variant two unique text delta epsilon zeta.",
                new JSONObject().put("documentGroup", valGroup)));
        appendRecord(jsonl, record("gv3", "Explicit validation group variant three unique text eta theta iota.",
                new JSONObject().put("partitionGroupKey", valGroup)));
        appendRecord(jsonl, record("gt1", "Explicit training group variant one unique text kappa lambda mu.",
                new JSONObject().put("partitionGroupKey", trainGroup)));
        appendRecord(jsonl, record("gt2", "Explicit training group variant two unique text nu xi omicron.",
                new JSONObject().put("documentGroup", trainGroup)));

        // Known derived-document families via documentFamily / derivedFrom / sourceDocumentId aliases.
        appendRecord(jsonl, record("fv1", "Derived family validation variant one unique text pi rho sigma.",
                new JSONObject().put("documentFamily", valFamily)));
        appendRecord(jsonl, record("fv2", "Derived family validation variant two unique text tau upsilon phi.",
                new JSONObject().put("derivedFrom", valFamily)));
        appendRecord(jsonl, record("fv3", "Derived family validation variant three unique text chi psi omega.",
                new JSONObject().put("sourceDocumentId", valFamily)));
        appendRecord(jsonl, record("ft1", "Derived family training variant one unique text red green blue.",
                new JSONObject().put("documentFamily", trainFamily)));
        appendRecord(jsonl, record("ft2", "Derived family training variant two unique text cyan magenta yellow.",
                new JSONObject().put("derivedFrom", trainFamily)));

        // Conversation tree records (same tree id prefix, multiple messages) -> atomic group.
        for (int i = 0; i < 4; i++) {
            JSONObject rec = new JSONObject();
            rec.put("id", "conv" + i);
            rec.put("type", "CONVERSATION");
            rec.put("conversationId", valConversation + ":msg" + i);
            rec.put("text", "Conversation tree message variant " + i + " with distinct wording number " + (i * 37));
            rec.put("messages", new org.json.JSONArray()
                    .put(new JSONObject().put("role", "user").put("text", "User turn " + i + " for tree " + valConversation))
                    .put(new JSONObject().put("role", "assistant").put("text", "Assistant answer " + i + " unique content " + (i * 13))));
            appendRecord(jsonl, rec);
        }

        // Template-shaped unrelated documents (same opening/closing skeleton, distinct content).
        String open = "Hello young learners! Today, let's talk about a fun concept called ";
        String close = " In this lesson we learned something new and hope you enjoyed the activity.";
        appendRecord(jsonl, record("tplA", open + "photosynthesis chlorophyll sunlight chloroplast leaf stomata carbon dioxide oxygen glucose plant biology botany garden flower root stem classroom demonstration activity." + close, null));
        appendRecord(jsonl, record("tplB", open + "recursion algorithm function stack queue binary tree sorting graph vertex edge complexity memory compiler bytecode virtual machine runtime threads scheduler caching distributed database transaction." + close, null));

        Files.writeString(new File(dir, "leakage.jsonl").toPath(), jsonl.toString(), StandardCharsets.UTF_8);
        DatasetPreparationContext ctx = new DatasetPreparationContext(0, null);
        ctx.setValidationSplitRatio(split);
        DatasetPreparationResult result = new DatasetPreparationService().prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")), ctx, tempFolder.newFolder("out_leakage"));
        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        EvoDatasetArtifact artifact = EvoDatasetArtifact.load(new File(result.getOutputPath()));
        JSONObject diag = artifact.getPreparationDiagnostics();
        JSONObject partitioning = diag.getJSONObject("partitioning");
        assertTrue(partitioning.getBoolean("templateSimilarityDoesNotMergeGroups"));
        JSONObject leakage = diag.getJSONObject("leakageReport");
        assertTrue("leakage report must be verified", leakage.getBoolean("verified"));
        assertEquals("evodata-leakage-report-1", leakage.getString("schemaVersion"));
        JSONObject verification = leakage.getJSONObject("verification");
        assertEquals(0, verification.getLong("crossPartitionGroupOverlap"));
        assertTrue(verification.getLong("trainGroupKeys") > 0);
        assertTrue(verification.getLong("validationGroupKeys") > 0);
        assertTrue(verification.getLong("exactDuplicatesExcluded") >= 1);
        assertTrue(verification.getLong("normalizedDuplicatesExcluded") >= 1);
        assertTrue(verification.getLong("nearDuplicatesExcluded") >= 1);
        assertEquals(4, verification.getLong("conversationGroupSamples"));
        assertTrue(verification.getLong("explicitGroupSamples") >= 5);
        assertTrue(verification.getLong("contentHashGroupSamples") >= 2);
        for (int i = 0; i < leakage.getJSONArray("checks").length(); i++) {
            assertEquals("PASS", leakage.getJSONArray("checks").getJSONObject(i).getString("status"));
        }
        // Ensure the machine-readable report is actually persisted inside artifact metadata.json.
        String metadata = readZipEntry(new File(result.getOutputPath()), "metadata.json");
        assertNotNull("metadata.json must be readable", metadata);
        JSONObject metaJson = new JSONObject(metadata);
        JSONObject persistedLeakage = metaJson.getJSONObject("preparation").getJSONObject("leakageReport");
        assertTrue("persisted metadata leakage report must be verified", persistedLeakage.getBoolean("verified"));
        assertEquals(0, persistedLeakage.getJSONObject("verification").getLong("crossPartitionGroupOverlap"));

        // Read all accepted samples and verify no group key appears in both partitions.
        Map<String, Set<String>> groupToPartitions = new HashMap<>();
        Map<String, String> groupToPartition = new HashMap<>();
        Map<String, NormalizedSample> byId = new LinkedHashMap<>();
        for (NormalizedSample s : artifact.getSamples()) {
            byId.putIfAbsent(s.getId(), s);
            String gk = String.valueOf(s.getMetadata().get("partitionGroupKey"));
            String part = String.valueOf(s.getMetadata().get("partition"));
            groupToPartitions.computeIfAbsent(gk, k -> new HashSet<>()).add(part);
            groupToPartition.put(gk, part);
        }
        for (Map.Entry<String, Set<String>> e : groupToPartitions.entrySet()) {
            assertEquals("group " + e.getKey() + " leaked across partitions: " + e.getValue(),
                    1, e.getValue().size());
        }
        assertEquals("validation", groupToPartition.get("group:" + valGroup));
        assertEquals("training", groupToPartition.get("group:" + trainGroup));
        assertEquals("validation", groupToPartition.get("group:" + valFamily));
        assertEquals("training", groupToPartition.get("group:" + trainFamily));
        assertEquals("validation", groupToPartition.get("conversation:" + valConversation));
        long convAccepted = artifact.getSamples().stream()
                .filter(s -> ("conversation:" + valConversation).equals(String.valueOf(s.getMetadata().get("partitionGroupKey"))))
                .count();
        assertEquals("conversation tree messages must all be accepted", 4, convAccepted);
        // Exact/normalized/near duplicates must be excluded (only first accepted).
        assertTrue(byId.containsKey("exact1"));
        assertFalse(byId.containsKey("exact2"));
        assertTrue(byId.containsKey("norm1"));
        assertFalse(byId.containsKey("norm2"));
        assertTrue(byId.containsKey("near1"));
        assertFalse(byId.containsKey("near2"));
        // Template-shaped unrelated docs both accepted and NOT merged by template key.
        assertTrue(byId.containsKey("tplA"));
        assertTrue(byId.containsKey("tplB"));
        String gA = String.valueOf(byId.get("tplA").getMetadata().get("partitionGroupKey"));
        String gB = String.valueOf(byId.get("tplB").getMetadata().get("partitionGroupKey"));
        assertFalse("template similarity must never merge unrelated groups", gA.equals(gB));
        assertTrue(gA.startsWith("doc:") && gB.startsWith("doc:"));
        assertTrue(diag.getInt("templateFamiliesCount") >= 1);
    }
}
