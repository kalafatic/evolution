package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.writer.EvoDataWriter;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Proves tree-level train/validation isolation: messages from the same OASST conversation
 * tree (sharing a {@code conversationId} root) must never be split across the training and
 * validation partitions, otherwise a parent message and its child replies leak.
 */
public class TreeLevelSplitIsolationTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testConversationTreesAreNeverSplitAcrossTrainValidation() throws Exception {
        File targetEvodata = tempFolder.newFile("tree_split_test.evodata");
        List<NormalizedSample> samples = new ArrayList<>();

        // 20 trees, each with 3 messages (root + 2 children). Every tree must stay whole.
        for (int t = 0; t < 20; t++) {
            for (int m = 0; m < 3; m++) {
                List<NormalizedMessage> messages = new ArrayList<>();
                messages.add(new NormalizedMessage("prompter",
                        "Tree " + t + " root question variant " + m + "?", "t" + t + "_0", null));
                messages.add(new NormalizedMessage("assistant",
                        "Tree " + t + " answer variant " + m + ".", "t" + t + "_1", "t" + t + "_0"));
                samples.add(NormalizedSample.createConversationSample("tree-" + t + ":" + m, messages, "src"));
            }
        }

        EvoDataWriter writer = new EvoDataWriter();
        DatasetSourceConfig config = new DatasetSourceConfig("LOCAL", targetEvodata.getAbsolutePath());
        DatasetSourceStats stats = new DatasetSourceStats();
        EvoDatasetArtifact artifact = writer.write(targetEvodata, samples, config, stats, 0.2);

        assertTrue("validation partition must be non-empty", !artifact.getValSamples().isEmpty());
        assertTrue("training partition must be non-empty", !artifact.getTrainSamples().isEmpty());

        Set<String> trainTrees = treeIds(artifact.getTrainSamples());
        Set<String> valTrees = treeIds(artifact.getValSamples());

        for (String tree : trainTrees) {
            assertFalse("Tree " + tree + " leaked into BOTH train and validation", valTrees.contains(tree));
        }
        // Every tree must be fully accounted for in exactly one partition.
        int totalMessages = artifact.getTrainSamples().size() + artifact.getValSamples().size();
        assertTrue("all messages must be retained across the two partitions", totalMessages == 20 * 3);
    }

    private static Set<String> treeIds(List<NormalizedSample> samples) {
        Set<String> ids = new HashSet<>();
        for (NormalizedSample s : samples) {
            String convId = s.getConversationId();
            String treeId = (convId != null && convId.contains(":"))
                    ? convId.substring(0, convId.indexOf(':'))
                    : convId;
            if (treeId != null) {
                ids.add(treeId);
            }
        }
        return ids;
    }
}
