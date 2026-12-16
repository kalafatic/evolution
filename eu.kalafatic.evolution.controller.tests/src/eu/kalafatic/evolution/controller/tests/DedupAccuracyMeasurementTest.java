package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService;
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
import static org.junit.Assert.assertTrue;

/**
 * Deduplication quality measurement on a labeled representative corpus: exact, normalized
 * and near-duplicate variants plus difficult negatives (technical documents sharing common
 * terminology, template-shaped boilerplate with distinct content, unrelated texts, short
 * legitimate records). Reports TP/FP/FN, candidate comparison count, throughput and heap.
 */
public class DedupAccuracyMeasurementTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static String baseDoc(int i) {
        StringBuilder sb = new StringBuilder();
        sb.append("unique document ").append(i).append(' ');
        for (int j = 0; j < 120; j++) {
            sb.append("topic").append(i).append("token").append(j).append(' ');
        }
        return sb.toString();
    }

    @Test
    public void measurePrecisionRecallAndCostOnDifficultCorpus() throws Exception {
        File dir = tempFolder.newFolder("dedup_corpus");
        List<String> base = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            String text = baseDoc(i);
            base.add(text);
            Files.writeString(new File(dir, String.format("base_%02d.txt", i)).toPath(), text, StandardCharsets.UTF_8);
        }
        int expectedNear = 0;
        for (int i = 0; i < 10; i++) {
            // Slightly modified copy: one token changed (not equal after normalization).
            String variant = base.get(i).replaceFirst("topic" + i + "token1 ", "changedtoken ");
            Files.writeString(new File(dir, String.format("near_%02d.txt", i)).toPath(), variant, StandardCharsets.UTF_8);
            expectedNear++;
        }
        int expectedExact = 0;
        for (int i = 20; i < 23; i++) {
            Files.writeString(new File(dir, String.format("exact_%02d.txt", i)).toPath(), base.get(i), StandardCharsets.UTF_8);
            expectedExact++;
        }
        int expectedNormalized = 0;
        for (int i = 23; i < 26; i++) {
            Files.writeString(new File(dir, String.format("norm_%02d.txt", i)).toPath(),
                    base.get(i).toUpperCase().replace(' ', '\t'), StandardCharsets.UTF_8);
            expectedNormalized++;
        }
        int expectedAcceptedExtra = 0;
        for (int i = 0; i < 5; i++) {
            Files.writeString(new File(dir, "unrelated_" + i + ".txt").toPath(),
                    "Completely separate subject number " + i + " about oceanography, coral reefs, deep trenches, "
                            + "marine mammals, navigation charts, salinity gradients, currents and polar research vessels " + i,
                    StandardCharsets.UTF_8);
            expectedAcceptedExtra++;
        }
        for (int i = 0; i < 10; i++) {
            Files.writeString(new File(dir, String.format("short_%02d.txt", i)).toPath(),
                    "Short legitimate definition number " + i + " has a few words.", StandardCharsets.UTF_8);
            expectedAcceptedExtra++;
        }
        // Hard negatives: technical documents sharing terminology and boilerplate openings,
        // but materially different content (must NOT be deduplicated).
        String boiler = "technical report overview introduction context methodology results discussion conclusion ";
        Files.writeString(new File(dir, "tech_a.txt").toPath(), boiler
                + "compiler optimization loop vectorization register allocation instruction scheduling cache locality "
                + "branch prediction speculative execution pipeline hazard memory ordering atomic operations "
                + "lock contention thread pool latency throughput profiling benchmark workload throughput analysis "
                + "low level architecture assembly microarchitecture out of order superscalar execution engine end",
                StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "tech_b.txt").toPath(), boiler
                + "coral reef ecology tropical fish species biodiversity ocean acidification temperature bleaching "
                + "symbiotic algae plankton currents migration nursery habitat conservation marine protected area "
                + "salinity dissolved oxygen coastal zone fishing pressure climate adaptation reef restoration project "
                + "field survey underwater photography research team findings summary report end",
                StandardCharsets.UTF_8);
        expectedAcceptedExtra += 2;
        // Two template-shaped documents (same opening/closing skeleton, different topics)
        String open = "Hello young learners! Today, let's talk about a fun concept called ";
        String close = " In this lesson we learned something new and hope you enjoyed the activity.";
        Files.writeString(new File(dir, "template_a.txt").toPath(),
                open + "photosynthesis. chlorophyll sunlight chloroplast leaf stomata carbon dioxide oxygen glucose plant "
                        + "biology botany garden flower root stem classroom demonstration activity." + close, StandardCharsets.UTF_8);
        Files.writeString(new File(dir, "template_b.txt").toPath(),
                open + "recursion. algorithm function stack queue binary tree sorting graph vertex edge complexity memory "
                        + "compiler bytecode virtual machine runtime threads scheduler caching distributed database transaction."
                        + close, StandardCharsets.UTF_8);
        expectedAcceptedExtra += 2;

        int expectedAccepted = 30 + expectedAcceptedExtra;
        int expectedDuplicates = expectedNear + expectedExact + expectedNormalized;
        int total = expectedAccepted + expectedDuplicates;

        Runtime rt = Runtime.getRuntime();
        System.gc();
        long heapBefore = rt.totalMemory() - rt.freeMemory();
        long start = System.nanoTime();
        DatasetPreparationService service = new DatasetPreparationService();
        DatasetPreparationResult result = service.prepareDatasets(
                List.of(new DatasetItem(true, dir.getAbsolutePath(), "FOLDER")),
                new DatasetPreparationContext(0, null), tempFolder.newFolder("out_dedup"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        System.gc();
        long heapAfter = rt.totalMemory() - rt.freeMemory();

        assertEquals(DatasetPreparationResult.Status.SUCCESS, result.getStatus());
        JSONObject diag = result.getArtifact().getPreparationDiagnostics();
        int exactDup = diag.optInt("exactDuplicates", 0);
        int normDup = diag.optInt("normalizedDuplicates", 0);
        int nearDup = diag.optInt("nearDuplicates", 0);
        int tpNear = Math.min(nearDup, expectedNear);
        int fpNear = Math.max(0, nearDup - expectedNear);
        int fnNear = expectedNear - tpNear;
        JSONObject dedup = diag.optJSONObject("deduplication");
        long comparisons = dedup != null ? dedup.optLong("candidateComparisons", -1) : -1;
        double throughput = total * 1000.0 / Math.max(1, elapsedMs);
        System.out.printf(java.util.Locale.ROOT,
                "[DEDUP-QUALITY] docs=%d accepted=%d duplicates=%d (exact=%d/%d norm=%d/%d near=%d/%d) "
                        + "nearTP=%d nearFP=%d nearFN=%d candidateComparisons=%d elapsedMs=%d throughput=%.1f docs/s "
                        + "heapBefore=%d heapAfter=%d%n",
                total, result.getRecordsAccepted(), result.getDuplicateCount(),
                exactDup, expectedExact, normDup, expectedNormalized, nearDup, expectedNear,
                tpNear, fpNear, fnNear, comparisons, elapsedMs, throughput, heapBefore, heapAfter);

        assertEquals("all exact duplicates must be detected", expectedExact, exactDup);
        assertEquals("all normalized duplicates must be detected", expectedNormalized, normDup);
        assertEquals("all near-duplicate variants must be detected", expectedNear, nearDup);
        assertEquals("no false positives among difficult negatives/short records", 0, fpNear);
        assertEquals("accepted count must match labeled corpus", expectedAccepted, result.getRecordsAccepted());
        assertEquals("total accounting", total, result.getRecordsRead());
        assertTrue("candidate comparisons must stay far below all-pairs", comparisons < (long) total * total / 4);
    }
}
