package eu.kalafatic.evolution.controller.tests;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Optimizer-step accounting for the streaming production path (defect R3 in the forensic
 * report: the Dec-11 run reported {@code EstTotalSteps=15,132} while executing 45,822 steps).
 *
 * <p>The accounting chain that must agree exactly:</p>
 * <ol>
 *   <li>{@link StreamingTrainingData#countWindows()} — the windows the iterator will emit
 *       (including the sliding-window overlap);</li>
 *   <li>optimizer steps per epoch = {@code ceil(windows / (microBatch * accumulation))},
 *       total = perEpoch * epochs;</li>
 *   <li>the trainer's executed optimizer steps and its calibrated absolute horizon.</li>
 * </ol>
 *
 * <p>Any disagreement means the workload report the orchestrator shows (and any ETA derived
 * from it) is describing a different amount of work than the trainer performs.</p>
 */
public class StreamingStepAccountingTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File buildEvodata(int docCount, int approxCharsPerDoc) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        for (int i = 0; i < docCount; i++) {
            NormalizedSample s = new NormalizedSample();
            s.setId("doc-" + i);
            s.setType(TrainingSampleType.TEXT);
            StringBuilder sb = new StringBuilder();
            sb.append("Document ").append(i).append(" describes a river ecosystem. ");
            while (sb.length() < approxCharsPerDoc) {
                sb.append("Water flows through the soil and plants use the nutrients. ");
            }
            s.setText(sb.toString());
            samples.add(s);
        }
        File f = new File(tempFolder.getRoot(), "accounting.evodata");
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(f);
        DatasetSourceConfig config = new DatasetSourceConfig();
        config.setSourceType("SYNTHETIC");
        DatasetSourceStats stats = new DatasetSourceStats();
        stats.setAcceptedRecords(docCount);
        artifact.save(samples, config, stats, 0.0);
        return f;
    }

    @Test
    public void countedWindowsExecutedStepsAndCalibratedHorizonAllAgree() throws Exception {
        final int seqLen = 64;
        final int microBatch = 4;
        final int accumulation = 2;
        final int epochs = 3;
        final int effectiveBatch = microBatch * accumulation;

        File evodata = buildEvodata(24, 400);
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train("Water flows through the soil and plants use the nutrients. "
                + "Document describes a river ecosystem. ", 512);
        StreamingTrainingData source = new StreamingTrainingData(evodata, "data.jsonl", tok, seqLen);

        long windows = source.countWindows();
        assertTrue("archive must produce sliding windows", windows > 0);

        // countWindows must equal what the iterator actually emits (the Dec-11 estimate
        // came from a different formula and under-counted the workload 3x).
        long iterated = 0;
        long validTokens = 0;
        for (TrainingSample s : source) {
            iterated++;
            for (boolean m : s.lossMask) {
                if (m) validTokens++;
            }
        }
        assertEquals("countWindows() must exactly match the iterator", windows, iterated);

        int stepsPerEpoch = (int) ((iterated + effectiveBatch - 1) / effectiveBatch);
        int expectedTotalSteps = stepsPerEpoch * epochs;

        EvoLlmModel model = new EvoLlmModel(tok.getVocabSize(), 32, 2, 2, 64, seqLen, "rope");
        EvoLlmTrainer trainer = new EvoLlmTrainer(model);
        trainer.setMicroBatchSize(microBatch);
        trainer.setAccumulationSteps(accumulation);
        trainer.setValidationSplitRatio(0.0f);
        trainer.setEarlyStoppingEnabled(false);
        trainer.setTrainingController(TrainingController.fixed());

        TrainingResult result = trainer.train(source, (Iterable<TrainingSample>) null, epochs);

        assertEquals("executed optimizer steps must equal the derived total",
                expectedTotalSteps, result.getCompletedSteps());
        assertEquals("the calibrated absolute horizon must equal the derived total",
                expectedTotalSteps, result.getPlannedSteps());
        assertEquals("every epoch must be reported", epochs, result.getCompletedEpochs());
        Object processed = result.getMetadata().get("processedTokens");
        assertTrue("streaming result must report processed tokens", processed instanceof Number);
        assertEquals("processed tokens must equal the sum of valid loss positions over the epochs",
                validTokens * epochs, ((Number) processed).longValue());

        System.out.println("[STEP-ACCOUNTING] windows=" + windows + " stepsPerEpoch=" + stepsPerEpoch
                + " epochs=" + epochs + " executed=" + result.getCompletedSteps()
                + " planned=" + result.getPlannedSteps() + " processedTokens=" + processed);
    }
}
