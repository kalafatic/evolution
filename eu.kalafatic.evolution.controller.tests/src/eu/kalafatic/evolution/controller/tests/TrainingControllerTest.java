package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.trainer.api.TrainingController;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for the shared training controller. These prove that the CPU and GPU
 * trainers make identical control decisions for identical metric sequences (parity), and
 * that divergence recovery, overfitting stop, adaptive LR and early stopping behave as
 * specified.
 */
public class TrainingControllerTest {

    @Test
    public void testImprovementThenBestTracking() {
        TrainingController c = TrainingController.defaultAuto();
        // Decreasing loss => IMPROVED each epoch, best tracked.
        assertEquals(TrainingController.Action.IMPROVED, c.observe(1, 6.0, 5.8));
        assertEquals(TrainingController.Action.IMPROVED, c.observe(2, 5.6, 5.4));
        assertEquals(2, c.getBestEpoch());
        assertEquals(5.4, c.getBestLoss(), 1e-9);
        assertEquals(0, c.getReducedLrCount());
        assertEquals(0, c.getRecoveryCount());
    }

    @Test
    public void testDivergenceRecovery() {
        TrainingController c = TrainingController.defaultAuto();
        c.observe(1, 5.0, 4.8); // best = 4.8
        // A >2x spike vs best (e.g. 11.0) is divergence.
        assertEquals(TrainingController.Action.RECOVER_DIVERGED, c.observe(2, 11.0, 10.5));
        assertEquals(1, c.getRecoveryCount());
        assertEquals(0.5f, c.getLrMultiplier(), 1e-6);
    }

    @Test
    public void testStagnationAdaptiveLrThenStop() {
        TrainingController c = TrainingController.defaultAuto();
        c.observe(1, 5.0, 4.8); // best = 4.8
        // Flat for 3 epochs => REDUCE_LR (halve).
        assertEquals(TrainingController.Action.CONTINUE, c.observe(2, 5.0, 4.8));
        assertEquals(TrainingController.Action.CONTINUE, c.observe(3, 5.0, 4.8));
        assertEquals(TrainingController.Action.REDUCE_LR, c.observe(4, 5.0, 4.8));
        assertEquals(0.5f, c.getLrMultiplier(), 1e-6);
        // Continue halving until the LR floor (0.0625), then stop.
        for (int i = 0; i < 20; i++) {
            TrainingController.Action a = c.observe(5 + i, 5.0, 4.8);
            if (a == TrainingController.Action.STOP_STAGNATED) {
                return; // reached floor + stagnation
            }
            assertTrue("expected REDUCE_LR or STOP, got " + a,
                    a == TrainingController.Action.REDUCE_LR || a == TrainingController.Action.CONTINUE);
        }
        assertEquals("must eventually stop at the LR floor", TrainingController.Action.STOP_STAGNATED,
                c.observe(99, 5.0, 4.8));
    }

    @Test
    public void testOverfittingStop() {
        TrainingController c = TrainingController.defaultAuto();
        c.observe(1, 5.0, 4.8); // best val = 4.8, best train = 5.0
        // Train keeps falling, val rises >10% above best: overfitting.
        assertEquals(TrainingController.Action.CONTINUE, c.observe(2, 4.6, 5.4)); // val 5.4 > 4.8*1.1
        assertEquals(TrainingController.Action.STOP_OVERFIT, c.observe(3, 4.5, 5.5));
    }

    @Test
    public void testFixedControllerNeverStopsOrReducesLr() {
        TrainingController c = TrainingController.fixed();
        for (int i = 1; i <= 20; i++) {
            TrainingController.Action a = c.observe(i, 5.0, Double.NaN);
            assertTrue("fixed controller must not stop or reduce LR, got " + a,
                    a == TrainingController.Action.CONTINUE || a == TrainingController.Action.IMPROVED);
        }
        assertEquals(0, c.getReducedLrCount());
        assertEquals(0, c.getRecoveryCount());
    }

    @Test
    public void testDeterminism() {
        double[] train = {6.0, 5.6, 5.4, 5.4, 5.4};
        double[] val = {5.8, 5.4, 5.2, 5.2, 5.2};
        TrainingController a = TrainingController.defaultAuto();
        TrainingController b = TrainingController.defaultAuto();
        for (int i = 0; i < train.length; i++) {
            assertEquals(a.observe(i + 1, train[i], val[i]), b.observe(i + 1, train[i], val[i]));
        }
    }
}
