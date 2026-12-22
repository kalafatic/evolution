package eu.kalafatic.evolution.gpu.adapter;

/**
 * Training operation kinds understood by the Forge GPU hardware adapter layer.
 * These names describe capabilities required by the training algorithm; the
 * hardware adapter maps them onto backend kernels without leaking vendor
 * specifics into Forge training code.
 */
public enum GpuOperationKind {
    MATRIX_MULTIPLY,
    LINEAR_LAYER,
    EMBEDDING_LOOKUP,
    EMBEDDING_GRADIENT,
    ATTENTION_FORWARD,
    ATTENTION_BACKWARD,
    FEED_FORWARD_FORWARD,
    FEED_FORWARD_BACKWARD,
    LAYER_NORMALIZATION,
    RMS_NORMALIZATION,
    ACTIVATION,
    RESIDUAL,
    LOSS,
    GRADIENT_ACCUMULATION,
    GRADIENT_CLIPPING,
    OPTIMIZER_UPDATE,
    WEIGHT_UPDATE,
    TENSOR_CONVERSION,
    MEMORY_TRANSFER,
    FORWARD_PASS,
    BACKWARD_PASS,
    TRAINING_STEP
}
