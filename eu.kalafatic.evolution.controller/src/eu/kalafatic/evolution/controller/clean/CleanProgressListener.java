package eu.kalafatic.evolution.controller.clean;

/**
 * Detailed progress sink for unified CLEAN preview/execution. Used by the RCP
 * progress monitor and by job/API logs so slow stages (local database scan,
 * remote application timeouts, manifest persistence) are visible while running.
 */
@FunctionalInterface
public interface CleanProgressListener {

    /**
     * @param step  cumulative work units completed (0-based, incremented per stage)
     * @param total total work units for the current operation; {@code <= 0} if unknown
     * @param stage short stage label, e.g. EVOLUTION, DCODE, DSTUDIO, ENR, MANIFEST
     * @param detail human-readable stage detail including timing/target information
     */
    void onProgress(int step, int total, String stage, String detail);

    CleanProgressListener NOOP = (step, total, stage, detail) -> { };
}
