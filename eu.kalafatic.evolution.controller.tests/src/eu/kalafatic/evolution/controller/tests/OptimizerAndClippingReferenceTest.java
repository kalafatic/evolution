package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Independent numerical reference for the embedded AdamW optimizer and its gradient clipping.
 *
 * <p>The production {@link EvoLlmTrainer.EmbeddedAdamW} implements decoupled AdamW:</p>
 * <pre>
 *   g'     = g * clipScale
 *   (decay) w -= lr * weightDecay * w            // decoupled, applied first
 *   m      = beta1*m + (1-beta1)*g'
 *   v      = beta2*v + (1-beta2)*g'^2
 *   mHat   = m / (1 - beta1^t) ; vHat = v / (1 - beta2^t)
 *   w      -= lr * mHat / (sqrt(vHat) + eps)
 * </pre>
 *
 * <p>This test recomputes the update from that specification (not by calling the optimizer) and
 * verifies the production update matches, then verifies gradient clipping behaviour.</p>
 */
public class OptimizerAndClippingReferenceTest {

    private static double adamwReference(double data, double grad, double clipScale, boolean decay,
                                         double lr, double b1, double b2, double eps, double wd) {
        double g = grad * clipScale;
        double m = (1.0 - b1) * g;          // step 1, m_prev = 0
        double v = (1.0 - b2) * g * g;      // step 1, v_prev = 0
        double bc1 = 1.0 - Math.pow(b1, 1);
        double bc2 = 1.0 - Math.pow(b2, 1);
        double mHat = m / bc1;
        double vHat = v / bc2;
        double out = data;
        if (decay && wd > 0.0) out -= lr * wd * data;
        out -= lr * mHat / (Math.sqrt(vHat) + eps);
        return out;
    }

    @Test
    public void testAdamWUpdateMatchesIndependentReference() {
        float lr = 0.01f, b1 = 0.9f, b2 = 0.999f, eps = 1e-8f;

        // --- No-decay path (rank-1 norm weight) ---
        {
            float wd = 0.0f;
            EvoLlmModel model = new EvoLlmModel(16, 8, 2, 1, 16, 8);
            Tensor normW = model.getModelParameters().get("output_norm.weight");
            float[] data = normW.getData();
            Arrays.fill(data, 1.0f);
            float[] before = data.clone();

            EvoLlmTrainer.ModelParameterGroups groups = EvoLlmTrainer.ModelParameterGroups.fromModel(model);
            groups.zeroGradAll();
            float[] grad = normW.getGrad();
            Arrays.fill(grad, 0.5f);

            EvoLlmTrainer.EmbeddedAdamW opt = new EvoLlmTrainer.EmbeddedAdamW(lr, b1, b2, eps, wd);
            opt.step(groups, Float.MAX_VALUE);

            for (int i = 0; i < data.length; i++) {
                double expected = adamwReference(before[i], 0.5, 1.0, false, lr, b1, b2, eps, wd);
                assertEquals("no-decay AdamW update mismatch at " + i, expected, data[i], 1e-4);
            }
            assertTrue("norm param must be in noDecay group", groups.noDecayParameters.contains(normW));
        }

        // --- Decay path (rank-2 lm head) with decoupled weight decay ---
        {
            float wd = 0.01f;
            EvoLlmModel model = new EvoLlmModel(16, 8, 2, 1, 16, 8);
            Tensor head = model.getModelParameters().get("output.weight");
            float[] data = head.getData();
            Arrays.fill(data, 2.0f);
            float[] before = data.clone();

            EvoLlmTrainer.ModelParameterGroups groups = EvoLlmTrainer.ModelParameterGroups.fromModel(model);
            groups.zeroGradAll();
            float[] grad = head.getGrad();
            Arrays.fill(grad, 0.5f);

            EvoLlmTrainer.EmbeddedAdamW opt = new EvoLlmTrainer.EmbeddedAdamW(lr, b1, b2, eps, wd);
            opt.step(groups, Float.MAX_VALUE);

            for (int i = 0; i < data.length; i++) {
                double expected = adamwReference(before[i], 0.5, 1.0, true, lr, b1, b2, eps, wd);
                assertEquals("decay AdamW update mismatch at " + i, expected, data[i], 1e-4);
            }
            assertTrue("lm head must be in decay group", groups.decayParameters.contains(head));
        }
        System.out.println("[OPT-REF] AdamW update matches independent reference (decay and no-decay paths)");
    }

    @Test
    public void testGradientClipping() {
        float lr = 0.01f, b1 = 0.9f, b2 = 0.999f, eps = 1e-8f, wd = 0.0f;

        // Below threshold: no clipping.
        {
            EvoLlmModel model = new EvoLlmModel(16, 8, 2, 1, 16, 8);
            Tensor normW = model.getModelParameters().get("output_norm.weight");
            Arrays.fill(normW.getData(), 1.0f);
            float[] before = normW.getData().clone();
            EvoLlmTrainer.ModelParameterGroups groups = EvoLlmTrainer.ModelParameterGroups.fromModel(model);
            groups.zeroGradAll();
            Arrays.fill(normW.getGrad(), 0.1f); // norm = 0.1*sqrt(8) = 0.2828

            EvoLlmTrainer.EmbeddedAdamW opt = new EvoLlmTrainer.EmbeddedAdamW(lr, b1, b2, eps, wd);
            opt.step(groups, 10.0f); // far above norm -> no clip

            assertTrue("gradient norm below threshold must not clip", !opt.isLastClipped());
            assertEquals(0, opt.getClippedSteps());
            double expected = adamwReference(before[0], 0.1, 1.0, false, lr, b1, b2, eps, wd);
            assertEquals(expected, normW.getData()[0], 1e-4);
        }

        // Above threshold: clipped to maxGradNorm (clipScale < 1).
        {
            EvoLlmModel model = new EvoLlmModel(16, 8, 2, 1, 16, 8);
            Tensor normW = model.getModelParameters().get("output_norm.weight");
            Arrays.fill(normW.getData(), 1.0f);
            float[] before = normW.getData().clone();
            EvoLlmTrainer.ModelParameterGroups groups = EvoLlmTrainer.ModelParameterGroups.fromModel(model);
            groups.zeroGradAll();
            Arrays.fill(normW.getGrad(), 1.0f); // norm = sqrt(8) = 2.828

            EvoLlmTrainer.EmbeddedAdamW opt = new EvoLlmTrainer.EmbeddedAdamW(lr, b1, b2, eps, wd);
            float maxGradNorm = 1.0f;
            opt.step(groups, maxGradNorm); // norm > 1 -> clip

            assertTrue("gradient norm above threshold must clip", opt.isLastClipped());
            assertEquals(1, opt.getClippedSteps());
            double globalNorm = Math.sqrt(8.0); // 8 grads of 1.0
            assertEquals("pre-clip gradient norm", globalNorm, opt.getLastGradNorm(), 1e-3);
            double clipScale = maxGradNorm / globalNorm;
            double expected = adamwReference(before[0], 1.0, clipScale, false, lr, b1, b2, eps, wd);
            assertEquals("clipped update must scale gradients", expected, normW.getData()[0], 1e-4);
        }

        // Zero gradients: no NaN, no change, no clip.
        {
            EvoLlmModel model = new EvoLlmModel(16, 8, 2, 1, 16, 8);
            Tensor normW = model.getModelParameters().get("output_norm.weight");
            Arrays.fill(normW.getData(), 1.0f);
            float[] before = normW.getData().clone();
            EvoLlmTrainer.ModelParameterGroups groups = EvoLlmTrainer.ModelParameterGroups.fromModel(model);
            groups.zeroGradAll(); // all grads zero

            EvoLlmTrainer.EmbeddedAdamW opt = new EvoLlmTrainer.EmbeddedAdamW(lr, b1, b2, eps, wd);
            opt.step(groups, 1.0f);

            assertEquals("zero-gradient step must have zero grad norm", 0.0f, opt.getLastGradNorm(), 1e-6);
            assertTrue("zero-gradient step must not clip", !opt.isLastClipped());
            for (int i = 0; i < before.length; i++) {
                assertTrue("zero-gradient step produced NaN", Float.isFinite(normW.getData()[i]));
                assertEquals("zero-gradient step must not change params", before[i], normW.getData()[i], 1e-7);
            }
        }
        System.out.println("[OPT-CLIP] gradient clipping verified: below-threshold no clip, above-threshold clipped, zero-grad stable");
    }
}
