package eu.kalafatic.evolution.gpu.trainer;

import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * Non-GPU regression guard for the attention-backward softmax-normalisation defect.
 *
 * <p>The GPU {@code attn_fwd} kernel must persist the <em>normalized</em> softmax
 * probability ({@code exp(score - max) / sum}) into the {@code probs} buffer reused by
 * the backward kernels. The historical defect persisted the unnormalized numerator,
 * which made {@code attn_bwd_dv} / {@code attn_bwd_dqdk} omit the {@code 1/sum} softmax
 * denominator — corrupting the attention gradient by a factor that grows with sequence
 * length and preventing the model from learning at real sequence lengths (loss stuck at
 * the uniform baseline {@code ln(vocab)}).</p>
 *
 * <p>This static source-level assertion runs without a GPU so the regression is caught
 * even in CPU-only CI; {@link GpuSyntheticLearningTest} provides the corresponding
 * behavioural proof on a real device.</p>
 */
public class GpuBugSeverityDiagnostic {

    @Test
    public void attentionKernelPersistsNormalizedSoftmaxProbabilities() {
        String src = GpuTrainingEngine.cudaSourceForTest();
        // The forward kernel must divide the persisted probability by the row softmax sum.
        assertTrue("attn_fwd must persist normalized softmax probabilities (p / sum)",
                src.contains("scores[c] / sum"));
    }
}
