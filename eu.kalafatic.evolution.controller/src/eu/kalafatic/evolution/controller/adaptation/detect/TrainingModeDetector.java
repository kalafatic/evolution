package eu.kalafatic.evolution.controller.adaptation.detect;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Single detection authority for Forge training mode. It never infers a model from a
 * display name alone: a pretrained model requires an explicit path whose artifacts are
 * inspected.
 */
public final class TrainingModeDetector {

    private final PretrainedModelInspector inspector;

    public TrainingModeDetector() {
        this(new PretrainedModelInspector());
    }

    public TrainingModeDetector(PretrainedModelInspector inspector) {
        this.inspector = inspector != null ? inspector : new PretrainedModelInspector();
    }

    public DetectionResult detect(String modelPath, List<String> datasetPaths, TrainingMode requested) {
        DetectionResult result = new DetectionResult();
        result.requested = requested != null ? requested : TrainingMode.AUTO;
        result.modelPath = modelPath != null ? modelPath.trim() : "";

        if (result.modelPath.isEmpty()) {
            result.resolved = TrainingMode.TRAIN_FROM_SCRATCH;
            result.reason = "No pretrained model path supplied; using the existing scratch/EVO path.";
            return result;
        }

        Path path = Path.of(result.modelPath);
        if (!Files.exists(path)) {
            result.resolved = TrainingMode.PRETRAINED_ADAPTATION;
            result.reason = "Model path does not exist: " + result.modelPath;
            result.confirmationRequired = false;
            result.report = inspector.inspect(path);
            return result;
        }

        String lower = path.getFileName() != null ? path.getFileName().toString().toLowerCase(java.util.Locale.ROOT) : "";
        if (lower.endsWith(".evo")) {
            result.resolved = TrainingMode.TRAIN_FROM_SCRATCH;
            result.reason = "EVO .evo model selected: use the existing EVO continuation/scratch path.";
            result.report = inspector.inspect(path);
            return result;
        }
        if (Files.isDirectory(path) && isEvoWorkspace(path)) {
            result.resolved = TrainingMode.TRAIN_FROM_SCRATCH;
            result.reason = "EVO workspace selected: use the existing EVO continuation/scratch path.";
            result.report = inspector.inspect(path);
            return result;
        }

        result.report = inspector.inspect(path);
        result.resolved = TrainingMode.PRETRAINED_ADAPTATION;
        result.reason = result.report.overallCompatibility == Compatibility.INCOMPATIBLE
                ? "Pretrained input inspected; adaptation is currently incompatible. See report."
                : "Pretrained input inspected; adaptation path selected.";
        // AUTO never silently starts an expensive adaptation job.
        result.confirmationRequired = result.requested == TrainingMode.AUTO;
        return result;
    }

    private static boolean isEvoWorkspace(Path dir) {
        return Files.isRegularFile(dir.resolve("weights.bin"))
                && (Files.isRegularFile(dir.resolve("config.json"))
                    || Files.isRegularFile(dir.resolve("model.json")));
    }
}
