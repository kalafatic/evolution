package eu.kalafatic.evolution.gpu.trainer;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Persistent store for {@link GpuCalibrationResult} records.
 *
 * <p>Results are keyed by their hardware+workload fingerprint; a compatible cached result
 * can be reused while any change in GPU, CUDA backend, model architecture, sequence length,
 * batch size, accumulation, precision or optimizer produces a different fingerprint and
 * therefore invalidates the previous result. Storage is a single JSON file under
 * {@code ~/.evo-forge}, reusing the same storage convention as the existing
 * {@code ForgeTrainingEstimationAgent} throughput store.</p>
 */
public final class GpuCalibrationStore {

    private static final String FILE_NAME = "gpu-calibrations.json";
    private static final int MAX_ENTRIES = 200;

    private final Path storeDir;

    public GpuCalibrationStore(Path storeDir) {
        this.storeDir = storeDir;
    }

    /** Returns the default store ({@code ~/.evo-forge}). */
    public static GpuCalibrationStore defaultStore() {
        return new GpuCalibrationStore(Path.of(System.getProperty("user.home"), ".evo-forge"));
    }

    private Path file() {
        return storeDir.resolve(FILE_NAME);
    }

    /** Loads all stored results (empty when none exist or on error). */
    public synchronized List<GpuCalibrationResult> loadAll() {
        Path f = file();
        if (!Files.isRegularFile(f)) return new ArrayList<>();
        try {
            ObjectMapper mapper = new ObjectMapper();
            return mapper.readValue(f.toFile(),
                    mapper.getTypeFactory().constructCollectionType(List.class, GpuCalibrationResult.class));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /**
     * Returns the most recent compatible result for the given fingerprint, or {@code null}.
     * Only exact-fingerprint matches are returned; anything else is treated as incompatible.
     */
    public synchronized GpuCalibrationResult findCompatible(String fingerprint) {
        GpuCalibrationResult best = null;
        for (GpuCalibrationResult r : loadAll()) {
            if (r != null && r.finite && r.fingerprint().equals(fingerprint)) {
                if (best == null || r.timestampMs > best.timestampMs) {
                    best = r;
                }
            }
        }
        return best;
    }

    /** Persists a calibration result (replacing any older same-fingerprint entry). */
    public synchronized void save(GpuCalibrationResult result) {
        if (result == null || !result.finite) return;
        List<GpuCalibrationResult> all = loadAll();
        all.removeIf(r -> r != null && r.fingerprint().equals(result.fingerprint()));
        all.add(result);
        // Bound the store; keep the most recent.
        all.sort((a, b) -> Long.compare(b.timestampMs, a.timestampMs));
        while (all.size() > MAX_ENTRIES) {
            all.remove(all.size() - 1);
        }
        try {
            Files.createDirectories(storeDir);
            ObjectMapper mapper = new ObjectMapper();
            String json = mapper.writeValueAsString(all);
            Path target = file();
            Path tmp = target.resolveSibling(FILE_NAME + ".tmp");
            Files.writeString(tmp, json);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.err.println("[EVO-CUDA][CALIB] Could not persist calibration result: " + e.getMessage());
        }
    }
}
