package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.nio.file.Path;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the shared {@link TrainingController} accumulated decision state is persisted
 * into and restored from a {@link TrainingCheckpoint} (backward-compatible controller
 * trailer), and that legacy checkpoints without the trailer load with no controller state.
 */
public class TrainingCheckpointControllerStateTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testControllerStateRoundTrip() throws Exception {
        // Accumulate non-trivial controller state: improvements, then a divergence
        // (halves LR + increments recovery), then a stagnation step.
        TrainingController c = TrainingController.defaultAuto();
        c.observe(1, 6.0, 5.8);
        c.observe(2, 5.6, 5.4);
        assertEquals(TrainingController.Action.RECOVER_DIVERGED, c.observe(3, 20.0, 19.0));
        c.observe(4, 5.0, 5.2);

        EvoLlmModel model = new EvoLlmModel(50, 32, 2, 1, 64, 16);
        TrainingCheckpoint chk = TrainingCheckpoint.capture(
                "run-ctrl", "m", model, 4, 40, 5.0f, 5.2f, 0.001f, 42L, "fp",
                Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
        chk.setControllerState(c);
        chk.setExperimentIdentity("exp-1", "cand-A");
        assertTrue(chk.hasControllerState());

        Path file = tempFolder.newFolder("ctrl").toPath().resolve("c.chk");
        chk.saveAtomic(file);

        TrainingCheckpoint loaded = TrainingCheckpoint.load(file);
        assertTrue(loaded.hasControllerState());
        assertEquals("exp-1", loaded.getExperimentId());
        assertEquals("cand-A", loaded.getCandidateId());

        TrainingController restored = TrainingController.defaultAuto();
        loaded.restoreControllerState(restored);

        assertEquals(c.getBestCriterion(), restored.getBestCriterion(), 1e-9);
        assertEquals(c.getBestValLoss(), restored.getBestValLoss(), 1e-9);
        assertEquals(c.getBestTrainLoss(), restored.getBestTrainLoss(), 1e-9);
        assertEquals(c.getLrMultiplier(), restored.getLrMultiplier(), 1e-6);
        assertEquals(c.getRecoveryCount(), restored.getRecoveryCount());
        assertEquals(c.getReducedLrCount(), restored.getReducedLrCount());
        assertEquals(c.getStagnantEpochs(), restored.getStagnantEpochs());
        assertEquals(c.getOverfitEpochs(), restored.getOverfitEpochs());
        assertEquals(c.getBestEpoch(), restored.getBestEpoch());
        assertEquals(c.getBestLoss(), restored.getBestLoss(), 1e-9);
    }


    @Test
    public void testBestValidationWeightsRoundTripThroughInMemorySaveAtomic() throws Exception {
        EvoLlmModel model = new EvoLlmModel(50, 32, 2, 1, 64, 16);
        TrainingCheckpoint chk = TrainingCheckpoint.capture(
                "run-best", "m", model, 2, 20, 4.0f, 4.2f, 0.001f, 42L, "fp",
                Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
        float[] best = new float[chk.getBestValidationWeightsLength() == 0 ? 1 : 1];
        // Build a best array matching the model parameter payload length.
        int total = 0;
        for (eu.kalafatic.evolution.forge.math.api.Tensor t : model.parameters()) total += t.getData().length;
        best = new float[total];
        int pos = 0;
        for (eu.kalafatic.evolution.forge.math.api.Tensor t : model.parameters()) {
            for (int i = 0; i < t.getData().length; i++) best[pos++] = t.getData()[i] + 0.125f;
        }
        chk.setBestValidationWeights(best);
        assertEquals(best.length, chk.getBestValidationWeightsLength());

        Path file = tempFolder.newFolder("best").toPath().resolve("best.chk");
        chk.saveAtomic(file);
        TrainingCheckpoint loaded = TrainingCheckpoint.load(file);
        float[] roundTrip = loaded.getBestValidationWeights();
        assertEquals("best-validation weights length must survive saveAtomic(Path)",
                best.length, roundTrip == null ? -1 : roundTrip.length);
        for (int i = 0; i < best.length; i++) {
            assertEquals("best-validation weight[" + i + "] must survive without offset corruption",
                    best[i], roundTrip[i], 0.0f);
        }
    }

    @Test
    public void testLegacyCheckpointWithoutControllerTrailerLoadsWithNoControllerState() throws Exception {
        // Hand-craft a legacy-format checkpoint: identical field order to
        // TrainingCheckpoint.saveAtomic including the processed-token trailer, but WITHOUT
        // the controller trailer (i.e. what the pre-extension writer produced).
        Path file = tempFolder.newFolder("legacy-ctrl").toPath().resolve("legacy.chk");
        try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file.toFile())))) {
            dos.writeUTF("EVO_CHK_V2");
            dos.writeUTF("run-legacy");
            dos.writeUTF("legacy-model");
            dos.writeInt(1);
            dos.writeLong(9);
            dos.writeFloat(5.5f);
            dos.writeFloat(6.5f);
            dos.writeFloat(0.01f);
            dos.writeLong(42L);
            dos.writeUTF("legacy-fp");
            dos.writeLong(System.currentTimeMillis());
            dos.writeInt(50);
            dos.writeInt(32);
            dos.writeInt(2);
            dos.writeInt(1);
            dos.writeInt(64);
            dos.writeInt(16);
            dos.writeInt(0); // weights count
            dos.writeInt(0); // moments count
            dos.writeInt(0); // variances count
            dos.writeInt(0); // vocab count
            dos.writeUTF("EVO_CHK_TOK"); // processed-token trailer present
            dos.writeLong(1234L);
            // No EVO_CHK_CTRL trailer.
            dos.flush();
        }

        TrainingCheckpoint loaded = TrainingCheckpoint.load(file);
        assertEquals(1234L, loaded.getProcessedTokens());
        assertFalse("legacy checkpoint must have no controller state", loaded.hasControllerState());
        assertEquals("", loaded.getExperimentId());
        assertEquals("", loaded.getCandidateId());
    }
}
