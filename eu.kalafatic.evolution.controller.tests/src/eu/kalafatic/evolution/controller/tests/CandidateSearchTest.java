package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.impl.CandidateConfig;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.controller.service.impl.SuccessiveHalvingSearch;

import org.junit.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the autonomous multi-candidate search: candidate generation/dedup,
 * successive-halving promotion/elimination, and validation-based final selection.
 */
public class CandidateSearchTest {

    private static final long VRAM = 16L * 1024 * 1024 * 1024;

    private ForgeAutoConfigurator.Config base() {
        return ForgeAutoConfigurator.suggest(7_200_000L, VRAM);
    }

    @Test
    public void testCandidateGenerationProducesMultipleUniqueConfigs() {
        List<CandidateConfig> candidates = CandidateConfig.generate(base(), 6);
        assertTrue("must generate multiple candidates", candidates.size() >= 2);
        assertTrue("must respect the cap", candidates.size() <= 6);
        Set<String> sigs = new HashSet<>();
        for (CandidateConfig c : candidates) {
            assertTrue("candidate signatures must be unique, got duplicate " + c.signature(), sigs.add(c.signature()));
        }
    }

    @Test
    public void testCandidateGenerationVariesArchitectureNotJustHyperparameters() {
        List<CandidateConfig> candidates = CandidateConfig.generate(base(), 4);
        Set<Integer> dModels = new HashSet<>();
        Set<Integer> blocks = new HashSet<>();
        for (CandidateConfig c : candidates) {
            dModels.add(c.dModel);
            blocks.add(c.numBlocks);
        }
        assertTrue("candidates must vary dModel (got " + dModels + ")",
                dModels.size() >= 2 || blocks.size() >= 2);

        // The first candidate is the baseline architecture (always retained).
        ForgeAutoConfigurator.Config b = base();
        assertEquals("first candidate must be the baseline dModel", b.dModel, candidates.get(0).dModel);
        assertEquals("first candidate must be the baseline block count", b.numBlocks, candidates.get(0).numBlocks);

        // A four-candidate search must explore width, depth and learning rate instead of
        // filling the cap with same-width variants only.
        Set<Float> lrs = new HashSet<>();
        for (CandidateConfig c : candidates) lrs.add(c.learningRate);
        assertTrue("candidates must vary width (got dModels=" + dModels + ")", dModels.size() >= 2);
        assertTrue("candidates must vary depth (got blocks=" + blocks + ")", blocks.size() >= 2);
        assertTrue("candidates must vary learning rate (got " + lrs + ")", lrs.size() >= 2);
    }

    @Test
    public void testSuccessiveHalvingPromotesAndSelectsBest() {
        List<CandidateConfig> candidates = CandidateConfig.generate(base(), 6);

        // Mock runner: validation loss is a deterministic function of the LR (lower LR wins).
        SuccessiveHalvingSearch.CandidateRunner runner = (config, epochs) -> {
            double val = 5.0 + config.learningRate * 500.0;
            return new SuccessiveHalvingSearch.CandidateMetrics(
                    val - 0.2, val, epochs, 100L, 1000L, false, false, null);
        };

        SuccessiveHalvingSearch search = new SuccessiveHalvingSearch(1, 2, 2);
        SuccessiveHalvingSearch.SearchResult result = search.search(candidates, runner);

        assertNotNull("must select a winner", result.winner);
        assertEquals("three stages (screen/promote/refine)", 3, result.stages.size());
        assertEquals("SCREEN", result.stages.get(0).name);
        assertEquals("PROMOTE", result.stages.get(1).name);
        assertEquals("REFINE", result.stages.get(2).name);
        // The winner must be the lowest-LR candidate (lowest validation loss).
        double winnerLr = result.winner.learningRate;
        for (CandidateConfig c : candidates) {
            assertTrue("winner must have the lowest LR (best val loss)", winnerLr <= c.learningRate);
        }
    }

    @Test
    public void testDivergedCandidateIsEliminated() {
        List<CandidateConfig> candidates = CandidateConfig.generate(base(), 6);
        Map<String, Boolean> diverged = new HashMap<>();
        // Mark the highest-LR candidate as diverging.
        float maxLr = 0;
        for (CandidateConfig c : candidates) maxLr = Math.max(maxLr, c.learningRate);
        for (CandidateConfig c : candidates) diverged.put(c.signature(), c.learningRate == maxLr);

        SuccessiveHalvingSearch.CandidateRunner runner = (config, epochs) -> {
            boolean div = diverged.get(config.signature());
            return new SuccessiveHalvingSearch.CandidateMetrics(
                    5.0, div ? Double.NaN : 4.9, epochs, 100L, 1000L, div, false, div ? "diverged" : null);
        };

        SuccessiveHalvingSearch search = new SuccessiveHalvingSearch(1, 2, 6);
        SuccessiveHalvingSearch.SearchResult result = search.search(candidates, runner);
        assertNotNull("a non-diverged winner must be found", result.winner);
        assertTrue("diverged candidate must not win", !diverged.get(result.winner.signature()));
    }

    @Test
    public void testSelectionPrefersValidationOverTrainingLoss() {
        // Two candidates: A has lower train loss but higher val loss (overfit); B is better
        // on validation. Selection must prefer B.
        CandidateConfig a = new CandidateConfig(1600, 64, 2, 6, 256, 256, 4, 1e-3f, 16, 4, 0.01f, 4.0f, "A");
        CandidateConfig b = new CandidateConfig(1600, 64, 2, 6, 256, 256, 4, 1e-3f, 16, 4, 0.01f, 4.0f, "B");
        List<CandidateConfig> candidates = List.of(a, b);

        SuccessiveHalvingSearch.CandidateRunner runner = (config, epochs) -> {
            if (config.rationale.equals("A")) {
                return new SuccessiveHalvingSearch.CandidateMetrics(3.0, 5.5, epochs, 100L, 1000L, false, true, null);
            }
            return new SuccessiveHalvingSearch.CandidateMetrics(4.0, 4.5, epochs, 100L, 1000L, false, false, null);
        };

        SuccessiveHalvingSearch search = new SuccessiveHalvingSearch(1, 1, 2);
        SuccessiveHalvingSearch.SearchResult result = search.search(candidates, runner);
        assertNotNull(result.winner);
        assertEquals("must prefer the lower validation loss, not the lower training loss", "B", result.winner.rationale);
    }

    @Test
    public void testAllDivergedReturnsNoWinner() {
        CandidateConfig a = new CandidateConfig(1600, 64, 2, 6, 256, 256, 4, 1e-3f, 16, 4, 0.01f, 4.0f, "A");
        SuccessiveHalvingSearch.CandidateRunner runner = (config, epochs) ->
                new SuccessiveHalvingSearch.CandidateMetrics(9.0, 9.5, epochs, 100L, 1000L, true, false, "diverged");
        SuccessiveHalvingSearch search = new SuccessiveHalvingSearch(1, 2, 1);
        SuccessiveHalvingSearch.SearchResult result = search.search(List.of(a), runner);
        assertNull("no winner when all candidates diverge", result.winner);
    }
}
