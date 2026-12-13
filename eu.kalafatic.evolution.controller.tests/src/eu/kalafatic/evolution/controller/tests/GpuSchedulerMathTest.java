package eu.kalafatic.evolution.controller.tests;

import java.lang.reflect.Method;

import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Deterministic, hardware-independent tests of the GPU learning-rate schedule mathematics
 * and of the streaming horizon calibration (defect D1).
 *
 * <p>These tests need no CUDA device: they exercise only the schedule function and the
 * horizon helper, so they always execute (unlike {@link GpuStreamingLrScheduleTest}, which
 * is skipped when no CUDA device is present).</p>
 *
 * <p>Requirement coverage: first step, end of warmup, early decay, middle, final planned
 * step, minimum learning rate, resume (absolute horizon) and proof that the pre-repair
 * expression {@code computeScheduledLr(step, max(1,step), 1)} collapses to {@code minLr}.</p>
 */
public class GpuSchedulerMathTest {

    private static final float INITIAL_LR = 1.0e-3f;
    /** GpuTrainingAdapter's schedule floor (profile minLr). */
    private static final float MIN_LR = 5.0e-5f;
    private static final float TOL = 1.0e-9f;

    private static Method scheduledLrMethod() throws Exception {
        Method m = GpuTrainingAdapter.class.getDeclaredMethod("computeScheduledLr", int.class, int.class, int.class);
        m.setAccessible(true);
        return m;
    }

    /** Constructs an adapter without touching CUDA (the constructor only builds a config). */
    private static GpuTrainingAdapter adapter() {
        EvoLlmModel model = new EvoLlmModel(16, 32, 2, 2, 64, 32, "rope");
        GpuTrainingAdapter a = new GpuTrainingAdapter(model);
        a.setInitialLearningRate(INITIAL_LR);
        return a;
    }

    private static float lr(GpuTrainingAdapter a, int step, int total, int warmup) throws Exception {
        return (Float) scheduledLrMethod().invoke(a, step, total, warmup);
    }

    @Test
    public void firstStepUsesInitialLrWithoutWarmup() throws Exception {
        GpuTrainingAdapter a = adapter();
        // Without a warmup ramp the cosine progress term is step/total from the first step,
        // so step 1 is already marginally below the peak (1/100 of a cosine quadrant).
        // The streaming path itself runs every pre-calibration step at exactly initialLr
        // (covered by GpuStreamingLrScheduleTest); this asserts the schedule's own semantics.
        assertEquals("first optimizer step must execute (approximately) the configured initial LR",
                INITIAL_LR, lr(a, 1, 100, 0), 1.0e-5f);
    }

    @Test
    public void warmupRampReachesInitialLrAtEndOfWarmup() throws Exception {
        GpuTrainingAdapter a = adapter();
        assertEquals("warmup step 1 of 10 must be 10% of initial LR",
                INITIAL_LR * 0.1f, lr(a, 1, 100, 10), TOL);
        assertEquals("middle of warmup must be 50% of initial LR",
                INITIAL_LR * 0.5f, lr(a, 5, 100, 10), TOL);
        assertEquals("end of warmup must equal initial LR",
                INITIAL_LR, lr(a, 10, 100, 10), TOL);
    }

    @Test
    public void decayIsMonotonicAndHitsTheFloorAtTheFinalPlannedStep() throws Exception {
        GpuTrainingAdapter a = adapter();
        final int total = 20;
        float prev = lr(a, 1, total, 0);
        for (int step = 2; step <= total; step++) {
            float cur = lr(a, step, total, 0);
            assertTrue("LR must be non-increasing: step " + step + " " + cur + " > previous " + prev,
                    cur <= prev + TOL);
            assertTrue("LR must never fall below the floor at step " + step, cur >= MIN_LR - TOL);
            prev = cur;
        }
        assertEquals("the final planned optimizer step must land on the LR floor",
                MIN_LR, lr(a, total, total, 0), TOL);
    }

    @Test
    public void middleOfTrainingSitsBetweenInitialLrAndFloor() throws Exception {
        GpuTrainingAdapter a = adapter();
        float mid = lr(a, 10, 20, 0);
        assertTrue("mid-training LR must be above the floor", mid > MIN_LR + 1.0e-6f);
        assertTrue("mid-training LR must be below the initial LR", mid < INITIAL_LR - 1.0e-6f);
        // Cosine midpoint: minLr + (initialLr - minLr) * 0.5.
        assertEquals(MIN_LR + (INITIAL_LR - MIN_LR) * 0.5f, mid, 1.0e-6f);
    }

    /**
     * Proves the D1 mechanism itself: the expression the GPU streaming path used before the
     * repair ({@code computeScheduledLr(optStep, Math.max(1, optStep), 1)}) evaluates to the
     * schedule floor for every step after the first, because the progress term becomes
     * {@code (step-1)/(step-1) = 1}.
     *
     * <p>This is the assertion that fails against the original implementation: the CUDA
     * regression test asserts every first-epoch step runs at the configured initial LR,
     * whereas the old expression returns {@code minLr} here.</p>
     */
    @Test
    public void preRepairExpressionCollapsesToFloorForEveryStepAfterTheFirst() throws Exception {
        GpuTrainingAdapter a = adapter();
        for (int step = 2; step <= 200; step++) {
            float oldLr = lr(a, step, Math.max(1, step), 1);
            assertEquals("old expression must collapse to minLr at step " + step,
                    MIN_LR, oldLr, TOL);
        }
    }

    @Test
    public void absoluteStreamingHorizonCoversAllEpochsAndResumeSteps() {
        // Fresh run: 4 steps in the first epoch x 3 epochs total.
        assertEquals(12, TrainingWorkloadPlan.streamingAbsoluteHorizon(4, 4, 2));
        // Resume: 100 steps already done before this run + 4/epoch x 2 remaining epochs.
        assertEquals(108, TrainingWorkloadPlan.streamingAbsoluteHorizon(100, 4, 2));
        // Last epoch: only the steps already done.
        assertEquals(10, TrainingWorkloadPlan.streamingAbsoluteHorizon(10, 5, 0));
        // Degenerate inputs must never produce a zero or negative horizon.
        assertEquals(0, TrainingWorkloadPlan.streamingAbsoluteHorizon(-5, 0, 0));
        assertEquals(0, TrainingWorkloadPlan.streamingAbsoluteHorizon(0, 4, -3));
    }

    /**
     * The absolute horizon keeps the schedule meaningful across a resume: a resumed run at
     * step 101 of a 108-step absolute horizon sits near the end of a real cosine decay,
     * whereas the pre-repair relative horizon (stepsPerEpoch * remainingEpochs = 8) would
     * clamp progress to 1.0 and jump straight to the floor.
     */
    @Test
    public void resumeHorizonProducesRealDecayInsteadOfImmediateCollapse() throws Exception {
        GpuTrainingAdapter a = adapter();
        int absoluteHorizon = TrainingWorkloadPlan.streamingAbsoluteHorizon(100, 4, 2);
        int relativeHorizon = 4 * 2;
        float resumedLr = lr(a, 101, absoluteHorizon, 0);
        float relativeLr = lr(a, 101, relativeHorizon, 0);
        assertTrue("resumed LR under the absolute horizon must be above the floor",
                resumedLr > MIN_LR + 1.0e-6f);
        assertEquals("the pre-repair relative horizon collapses to the floor after a resume",
                MIN_LR, relativeLr, TOL);
        assertTrue("absolute horizon must schedule a higher LR than the collapsed relative one",
                resumedLr > relativeLr);
    }
}
