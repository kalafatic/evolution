package eu.kalafatic.evolution.controller.adaptation.registry;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.json.JSONObject;

import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationJob;

/**
 * Durable model/experiment lineage for adaptation. It is separate from the scratch
 * Forge experiment store because HF/PEFT checkpoints and evaluation records differ.
 */
public final class AdaptationExperimentStore {

    private final Path root;

    public AdaptationExperimentStore(Path root) {
        this.root = root;
        try { Files.createDirectories(root); } catch (Exception ignored) {}
    }

    public Path root() { return root; }

    public void record(AdaptationJob job) {
        if (job == null || job.jobId == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("experimentId", job.jobId);
            o.put("name", job.name);
            o.put("createdAt", job.createdAt);
            o.put("updatedAt", System.currentTimeMillis());
            o.put("state", job.state.name());
            o.put("modelPath", job.modelPath);
            o.put("modelId", job.modelId);
            o.put("modelFamily", job.modelFamily);
            o.put("architecture", job.architecture);
            o.put("parameterCount", job.parameterCount);
            o.put("precision", job.precision);
            o.put("modelConfigHash", job.modelConfigHash);
            o.put("tokenizerHash", job.tokenizerHash);
            o.put("datasetPath", job.datasetPath);
            o.put("datasetFingerprint", job.datasetFingerprint);
            o.put("datasetType", job.datasetType);
            o.put("objective", job.objective);
            o.put("method", job.method);
            o.put("maxSeqLen", job.maxSeqLen);
            o.put("batchSize", job.batchSize);
            o.put("gradientAccumulation", job.gradientAccumulation);
            o.put("epochs", job.epochs);
            o.put("maxSteps", job.maxSteps);
            o.put("learningRate", job.learningRate);
            o.put("loraRank", job.loraRank);
            o.put("loraAlpha", job.loraAlpha);
            o.put("loraDropout", job.loraDropout);
            o.put("targetModules", job.targetModules);
            o.put("trainingFormat", job.trainingFormat);
            o.put("backendVersion", job.backendVersion);
            o.put("torchVersion", job.torchVersion);
            o.put("cudaVersion", job.cudaVersion);
            o.put("gpuName", job.gpuName);
            o.put("checkpoint", job.latestCheckpoint);
            o.put("checkpoints", new org.json.JSONArray(job.checkpoints));
            o.put("adapterPath", job.adapterPath);
            o.put("mergedPath", job.mergedPath);
            o.put("exportPath", job.exportPath);
            o.put("evaluationBaselinePath", job.evaluationBaselinePath);
            o.put("evaluationAdaptedPath", job.evaluationAdaptedPath);
            o.put("comparisonPath", job.comparisonPath);
            o.put("promotionDecision", job.promotionDecision);
            o.put("deploymentStatus", job.deploymentStatus);
            o.put("securityWarnings", new org.json.JSONArray(job.securityWarnings));
            o.put("warnings", new org.json.JSONArray(job.warnings));
            o.put("errors", new org.json.JSONArray(job.errors));
            writeAtomic(root.resolve(job.jobId + ".json"), o.toString(2));
            if (job.jobDir != null && !job.jobDir.isBlank()) {
                writeAtomic(Path.of(job.jobDir).resolve("lineage.json"), o.toString(2));
            }
        } catch (Exception ignored) {
        }
    }

    public List<String> list() {
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (Stream<Path> s = Files.list(root)) {
            out = s.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .map(p -> p.getFileName().toString().replace(".json", ""))
                    .sorted()
                    .collect(Collectors.toList());
        } catch (Exception ignored) {}
        return out;
    }

    private static void writeAtomic(Path target, String content) throws Exception {
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
