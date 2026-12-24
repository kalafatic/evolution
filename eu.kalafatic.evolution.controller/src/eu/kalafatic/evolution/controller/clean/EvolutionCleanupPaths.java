package eu.kalafatic.evolution.controller.clean;

import java.nio.file.Path;
import java.nio.file.Paths;

import eu.kalafatic.evolution.controller.manager.ProjectModelManager;
import eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager;
import eu.kalafatic.evolution.controller.resource.EvoPath;
import eu.kalafatic.evolution.controller.resource.ResourceManager;

/**
 * Filesystem locations inspected by the Evolution-owned CLEAN service. All paths
 * are normalized and resolved through the existing Evolution path conventions;
 * tests may construct an explicit set pointing only at isolated temp folders.
 */
public final class EvolutionCleanupPaths {

    private final Path databaseFile;
    private final Path workspaceRoot;
    private final Path sharedRoot;
    private final Path forgeStateDir;
    private final Path evoHome;
    private final Path evolutionRepository;
    private final Path modelsRoot;
    private final Path manifestsDir;

    public EvolutionCleanupPaths(Path databaseFile, Path workspaceRoot, Path forgeStateDir,
            Path evoHome, Path evolutionRepository, Path modelsRoot, Path manifestsDir) {
        this.databaseFile = normalize(databaseFile);
        this.workspaceRoot = normalize(workspaceRoot);
        this.sharedRoot = this.workspaceRoot.resolve("shared");
        this.forgeStateDir = normalize(forgeStateDir);
        this.evoHome = normalize(evoHome);
        this.evolutionRepository = normalize(evolutionRepository);
        this.modelsRoot = normalize(modelsRoot);
        this.manifestsDir = normalize(manifestsDir);
    }

    private static Path normalize(Path path) {
        return path == null ? null : path.toAbsolutePath().normalize();
    }

    public static EvolutionCleanupPaths defaults() {
        Path userHome = Paths.get(System.getProperty("user.home", ".")).toAbsolutePath()
                .normalize();
        Path workspace = userHome.resolve("workspace");
        try {
            Path resolved = ResourceManager.getInstance().getPath(EvoPath.WORKSPACE);
            if (resolved != null) {
                workspace = resolved;
            }
        } catch (Throwable ignored) {
            // fall back to the conventional workspace location
        }
        Path repository = userHome.resolve("git").resolve("evolution");
        try {
            String configured = ProjectModelManager.getCodebasePath();
            if (configured != null && !configured.isBlank()) {
                repository = Paths.get(configured);
            }
        } catch (Throwable ignored) {
            // fall back to the conventional repository location
        }
        Path db = Paths.get(System.getProperty("evo.clean.db", "data/evolution.db"))
                .toAbsolutePath().normalize();
        Path forgeState;
        try {
            forgeState = ForgeSessionManager.getForgeStateDirectory();
        } catch (Throwable t) {
            forgeState = workspace.resolve("forge-state");
        }
        Path models = workspace.resolve("models");
        Path manifests = workspace.resolve("shared").resolve("evolution-clean")
                .resolve("manifests");
        return new EvolutionCleanupPaths(db, workspace, forgeState,
                userHome.resolve(".evo"), repository, models, manifests);
    }

    public Path databaseFile() {
        return databaseFile;
    }

    public Path workspaceRoot() {
        return workspaceRoot;
    }

    public Path sharedRoot() {
        return sharedRoot;
    }

    public Path forgeStateDir() {
        return forgeStateDir;
    }

    public Path evoHome() {
        return evoHome;
    }

    public Path evolutionRepository() {
        return evolutionRepository;
    }

    public Path modelsRoot() {
        return modelsRoot;
    }

    public Path manifestsDir() {
        return manifestsDir;
    }

    public Path modelStateFile() {
        if (modelsRoot == null) {
            return null;
        }
        return modelsRoot.resolve("model-state.properties");
    }

    public Path connectedApplicationsFile() {
        if (evolutionRepository == null) {
            return null;
        }
        return evolutionRepository.resolve("data").resolve("connected-applications.json");
    }

    public Path orchestratorXmlFile() {
        if (evolutionRepository == null) {
            return null;
        }
        Path data = evolutionRepository.resolve("data").resolve("orchestrator.xml");
        return java.nio.file.Files.isRegularFile(data) ? data
                : evolutionRepository.resolve("orchestrator.xml");
    }
}
