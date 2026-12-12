package eu.kalafatic.evolution.controller.adaptation.orchestration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.json.JSONObject;

import eu.kalafatic.evolution.controller.resource.EvoPath;
import eu.kalafatic.evolution.controller.resource.ResourceManager;

/**
 * Durable, atomic job store. It is separate from the scratch Forge experiment store
 * because the adaptation lifecycle and checkpoint formats are different.
 */
public final class AdaptationJobStore {

    private static final String SYS_ROOT = "evo.forge.adaptation.root";
    private static final String ENV_ROOT = "EVO_FORGE_ADAPTATION_ROOT";
    private final Path root;

    public AdaptationJobStore() {
        this(resolveRoot());
    }

    public AdaptationJobStore(Path root) {
        this.root = root != null ? root : resolveRoot();
        try { Files.createDirectories(this.root); } catch (IOException ignored) {}
    }

    public Path root() { return root; }

    public Path jobDir(String jobId) { return root.resolve(jobId); }

    public void save(AdaptationJob job) throws IOException {
        if (job == null || job.jobId == null || job.jobId.isBlank()) throw new IllegalArgumentException("job/jobId is required");
        Files.createDirectories(root);
        job.updatedAt = System.currentTimeMillis();
        Path target = root.resolve(job.jobId + ".json");
        Path tmp = root.resolve(job.jobId + ".json.tmp");
        Files.writeString(tmp, job.toJson().toString(2), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public AdaptationJob load(String jobId) throws IOException {
        Path p = root.resolve(jobId + ".json");
        if (!Files.isRegularFile(p)) return null;
        return AdaptationJob.fromJson(new JSONObject(Files.readString(p, StandardCharsets.UTF_8)));
    }

    public List<AdaptationJob> list() {
        List<AdaptationJob> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (Stream<Path> s = Files.list(root)) {
            List<Path> files = s.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()))
                    .collect(Collectors.toList());
            for (Path p : files) {
                try { out.add(AdaptationJob.fromJson(new JSONObject(Files.readString(p, StandardCharsets.UTF_8)))); }
                catch (Exception ignored) {}
            }
        } catch (IOException ignored) {}
        return out;
    }

    public List<AdaptationJob> incomplete() {
        List<AdaptationJob> out = new ArrayList<>();
        for (AdaptationJob j : list()) {
            switch (j.state) {
                case CREATED, VALIDATING_INPUT, INSPECTING_MODEL, ASSESSING_COMPATIBILITY,
                     PREPARING_DATA, ASSESSING_RESOURCES, WAITING_FOR_RESOURCES,
                     INITIALIZING_BACKEND, TRAINING, CHECKPOINTING, PAUSED,
                     EVALUATING, EXPORTING, REGISTERING, RECOVERABLE_FAILURE, INTERRUPTED -> out.add(j);
                default -> {}
            }
        }
        return out;
    }

    private static Path resolveRoot() {
        String prop = System.getProperty(SYS_ROOT);
        if (prop != null && !prop.isBlank()) return Path.of(prop.trim());
        String env = System.getenv(ENV_ROOT);
        if (env != null && !env.isBlank()) return Path.of(env.trim());
        try {
            Path forgeOutput = ResourceManager.getInstance().getPath(EvoPath.FORGE_OUTPUT);
            if (forgeOutput != null) return forgeOutput.resolve("adaptation");
        } catch (Throwable ignored) {}
        return Path.of(System.getProperty("user.home"), ".evo", "forge-adaptation", "jobs");
    }
}
