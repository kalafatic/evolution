package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.controller.orchestration.selfdev.LLMDarwinEngine;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for the 2026-12-22 Forge production-run remediation:
 * representative screening sample sizing, refinement learning rate propagation
 * and complete bounded streaming sample retrieval.
 */
public class ForgeLatestRunRemediationTest {

    @Test
    public void screeningSampleCapIsDerivedFromMeasuredRecordsNotAFixedRecordCount() {
        // Production-like corpus: 18,857 records / ~30M chars (~1590 chars/record).
        int production = LLMDarwinEngine.resolveScreeningSampleCap(18_857L, 30_000_000L);
        assertTrue("production screening cap must exceed the old 500-record cap, got " + production,
                production > 500);
        assertTrue("production screening cap must remain bounded, got " + production,
                production <= 2000);

        // Tiny corpus: every record is used (cap never exceeds available records).
        assertEquals(120, LLMDarwinEngine.resolveScreeningSampleCap(120L, 10_000L));

        // Huge corpus of short records: bounded by the compute/memory ceiling.
        assertEquals(2000, LLMDarwinEngine.resolveScreeningSampleCap(1_000_000L, 5_000_000L));

        // Missing metadata degrades to the minimum bounded sample.
        assertEquals(500, LLMDarwinEngine.resolveScreeningSampleCap(0L, 0L));
    }

    @Test
    public void refinementUsesTheLearningRateSelectedByCandidateSearch() {
        ForgeAutoConfigurator.Config auto = ForgeAutoConfigurator.suggest(7_200_000L,
                16L * 1024 * 1024 * 1024);
        LLMDarwinEngine.LlmConfig selected = new LLMDarwinEngine.LlmConfig(auto.vocabSize,
                auto.dModel, auto.numBlocks, auto.numHeads, auto.dff, auto.maxSeqLen, auto.epochs);
        selected.learningRate = 0.0005f;
        assertEquals("AUTO refinement must honor the search winner's selected learning rate",
                0.0005f,
                LLMDarwinEngine.resolveRefinementLearningRate(auto, selected, auto.paramCount),
                0.0f);
        // No selected config falls back to the model-size suggestion (never zero/NaN).
        float fallback = LLMDarwinEngine.resolveRefinementLearningRate(auto, null, auto.paramCount);
        assertEquals(ForgeAutoConfigurator.suggestLearningRate(auto.paramCount), fallback, 0.0f);
    }

    @Test
    public void sampleBoundedReturnsEveryRecordWhenCapExceedsArchiveSize() throws Exception {
        File archive = File.createTempFile("bounded-all-", ".evodata");
        archive.deleteOnExit();
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(archive))) {
            zos.putNextEntry(new ZipEntry("data.jsonl"));
            for (int i = 0; i < 7; i++) {
                NormalizedSample s = NormalizedSample.createTextSample(
                        "record " + i + " alpha beta gamma", "test");
                s.setId("rec-" + i);
                zos.write((s.toJsonLine() + "\n").getBytes(StandardCharsets.UTF_8));
            }
            zos.closeEntry();
        }
        StreamingNormalizedData stream = new StreamingNormalizedData(archive, "data.jsonl");
        List<NormalizedSample> all = stream.sampleBounded(100);
        assertEquals("cap larger than archive must return all records", 7, all.size());
        List<String> ids = new ArrayList<>();
        for (NormalizedSample s : all) ids.add(s.getId());
        for (int i = 0; i < 7; i++) {
            assertTrue("record rec-" + i + " must be present, got " + ids, ids.contains("rec-" + i));
        }
    }
}
