package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.sizing.ArchitectureSearch;
import eu.kalafatic.evolution.forge.controller.service.sizing.ArchitectureSearch.Budget;
import eu.kalafatic.evolution.forge.controller.service.sizing.ArchitectureSearch.SearchResult;
import eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Bounded end-to-end architecture search: trains genuinely different architectures using the
 * verified training engine, evaluates real generated text, and produces an explicit
 * selection. Uses a small deterministic conditional dataset (A B -> C, A D -> E, F B -> E,
 * F D -> C) so a model that learns context is distinguishable from one that collapses.
 */
public class ArchitectureSearchTest {

    private static final int A = 3, B = 4, C = 5, D = 6, E = 7, F = 8;

    private SimpleBPETokenizer charTokenizer() {
        Map<String, Integer> vocab = new LinkedHashMap<>();
        vocab.put("<unk>", 0);
        vocab.put("<s>", 1);
        vocab.put("</s>", 2);
        String[] chars = { "A", "B", "C", "D", "E", "F", "G", "H", " ", "I", "J", "K", "L" };
        for (int i = 0; i < chars.length; i++) vocab.put(chars[i], 3 + i);
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.setVocabulary(vocab);
        return tok;
    }

    private List<TrainingSample> conditionalSamples() {
        int[][] seqs = { { A, B, C }, { A, D, E }, { F, B, E }, { F, D, C } };
        List<TrainingSample> out = new ArrayList<>();
        for (int[] seq : seqs) {
            int len = seq.length;
            int[] input = new int[len];
            int[] labels = new int[len];
            boolean[] mask = new boolean[len];
            float[] att = new float[len];
            for (int i = 0; i < len; i++) {
                input[i] = seq[i];
                labels[i] = (i + 1 < len) ? seq[i + 1] : 0;
                mask[i] = (i + 1 < len);
                att[i] = 1.0f;
            }
            out.add(new TrainingSample(input, labels, mask, att));
        }
        return out;
    }

    private TrainingConfiguration config(String id, int dModel, int heads, int blocks, int dff) {
        long params = eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator
                .countParameters(16, dModel, heads, blocks, dff);
        return TrainingConfiguration.builder()
                .vocabSize(16).dModel(dModel).numHeads(heads).numBlocks(blocks).dff(dff)
                .maxSeqLen(8).paramCount(params).epochs(200)
                .learningRate(0.05f).batchSize(4).accumulationSteps(1)
                .rationale(id).seed(42).build();
    }

    @Test
    public void testSearchTrainsAndSelectsAcrossArchitectures() {
        List<TrainingConfiguration> candidates = new ArrayList<>();
        candidates.add(config("baseline-d16-l1", 16, 2, 1, 64));
        candidates.add(config("wide-d32-l2", 32, 4, 2, 128));
        candidates.add(config("tiny-d4-l1", 4, 1, 1, 16));

        List<String> prompts = List.of("A B", "A D");
        Budget budget = new Budget(3, 150, 8, 42);

        SearchResult result = ArchitectureSearch.search(
                candidates, charTokenizer(), conditionalSamples(), conditionalSamples(), prompts, budget);

        assertNotNull(result);
        assertEquals("all three candidates must be evaluated", 3, result.outcomes.size());
        assertNotNull("selection must be produced", result.selectedConfigId);
        assertFalse("selection id must be non-empty", result.selectedConfigId.isEmpty());

        // The selected configuration must be a trained candidate (not a fabricated id).
        java.util.Set<String> configIds = new java.util.HashSet<>();
        for (ArchitectureSearch.CandidateOutcome o : result.outcomes) {
            configIds.add(o.configId);
            assertTrue("trained candidate must have finite loss", Double.isFinite(o.valLoss));
            System.out.println("[ARCH-SEARCH] cfg=" + o.configId + " dModel=" + o.config.dModel
                    + " valLoss=" + String.format("%.4f", o.valLoss) + " verdict=" + o.overallVerdict
                    + " gen='" + o.generatedText + "'");
        }
        assertTrue("selected candidate must be one of the evaluated candidates",
                configIds.contains(result.selectedConfigId));
        System.out.println("[ARCH-SEARCH] selected=" + result.selectedConfigId
                + " retainedBaseline=" + result.retainedBaseline + " rationale=" + result.rationale);
    }

    @Test
    public void testSearchIsDeterministic() {
        List<TrainingConfiguration> candidates = new ArrayList<>();
        candidates.add(config("a", 16, 2, 1, 64));
        candidates.add(config("b", 32, 4, 2, 128));
        List<String> prompts = List.of("A B");
        Budget budget = new Budget(2, 100, 8, 7);

        SearchResult r1 = ArchitectureSearch.search(candidates, charTokenizer(),
                conditionalSamples(), conditionalSamples(), prompts, budget);
        SearchResult r2 = ArchitectureSearch.search(candidates, charTokenizer(),
                conditionalSamples(), conditionalSamples(), prompts, budget);

        assertEquals("search must be reproducible", r1.selectedConfigId, r2.selectedConfigId);
        assertEquals(r1.retainedBaseline, r2.retainedBaseline);
    }

    @Test
    public void testBaselineRetainedWhenNoAdvantage() {
        // Only the baseline is admitted; the selection must retain it.
        TrainingConfiguration baseline = config("baseline", 16, 2, 1, 64);
        List<TrainingConfiguration> candidates = new ArrayList<>();
        candidates.add(baseline);
        Budget budget = new Budget(1, 100, 8, 42);
        SearchResult result = ArchitectureSearch.search(candidates, charTokenizer(),
                conditionalSamples(), conditionalSamples(), List.of("A B"), budget);
        assertTrue("single-candidate search must retain the baseline", result.retainedBaseline);
        assertEquals("selected id must be the baseline configuration id",
                baseline.configurationId(), result.selectedConfigId);
    }
}
