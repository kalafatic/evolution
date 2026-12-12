package eu.kalafatic.evolution.controller.adaptation.detect;

/**
 * Training mode for Forge. AUTO is only a proposal; the resolved mode is one of the
 * concrete modes.
 */
public enum TrainingMode {
    AUTO,
    TRAIN_FROM_SCRATCH,
    PRETRAINED_ADAPTATION
}
