package eu.kalafatic.evolution.controller.adaptation.backend;

import java.io.File;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.eclipse.core.runtime.FileLocator;
import org.eclipse.core.runtime.Platform;
import org.osgi.framework.Bundle;

/** Locates the isolated Python runtime and worker script. */
public final class AdaptationBackendLocator {

    public static final String SYS_PYTHON = "evo.forge.adaptation.python";
    public static final String ENV_PYTHON = "EVO_FORGE_ADAPTATION_PYTHON";
    public static final String SYS_WORKER = "evo.forge.adaptation.worker";

    private AdaptationBackendLocator() {}

    public static Path python() {
        String prop = System.getProperty(SYS_PYTHON);
        if (isExecutable(prop)) return Path.of(prop.trim());
        String env = System.getenv(ENV_PYTHON);
        if (isExecutable(env)) return Path.of(env.trim());
        String home = System.getProperty("user.home", ".");
        List<String> candidates = List.of(
                home + "/.evo/forge-adaptation/venv/bin/python",
                home + "/.evo/forge-adaptation/venv/bin/python3",
                home + "/.evo/forge-adaptation/venv/Scripts/python.exe"
        );
        for (String c : candidates) if (isExecutable(c)) return Path.of(c);
        return null;
    }

    public static Path worker() {
        String prop = System.getProperty(SYS_WORKER);
        if (prop != null && Files.isRegularFile(Path.of(prop.trim()))) return Path.of(prop.trim());

        try {
            Bundle bundle = Platform.getBundle("eu.kalafatic.evolution.controller");
            if (bundle != null) {
                URL url = bundle.getEntry("eu/kalafatic/evolution/controller/orchestration/adaptation/evo_forge_adaptation_worker.py");
                if (url != null) {
                    URL fileUrl = FileLocator.toFileURL(url);
                    Path p = Path.of(fileUrl.toURI());
                    if (Files.isRegularFile(p)) return p;
                }
            }
        } catch (Throwable ignored) {
        }

        // Development/test fallback: locate the source tree relative to the working
        // directory or the known repository root. This is a fallback only; the bundle
        // resource is authoritative in the product.
        List<Path> candidates = new ArrayList<>();
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
        for (Path base : new Path[]{cwd, cwd.resolve("..").normalize(), Path.of("/home/petr/git/evolution-221126")}) {
            candidates.add(base.resolve("eu.kalafatic.evolution.controller/src/eu/kalafatic/evolution/controller/orchestration/adaptation/evo_forge_adaptation_worker.py"));
        }
        for (Path p : candidates) {
            try {
                if (Files.isRegularFile(p)) return p.toAbsolutePath().normalize();
            } catch (Exception ignored) {}
        }
        return null;
    }

    public static boolean isExecutable(String path) {
        if (path == null || path.isBlank()) return false;
        try {
            Path p = Path.of(path.trim());
            return Files.isRegularFile(p) && Files.isExecutable(p);
        } catch (Exception e) {
            return false;
        }
    }
}
