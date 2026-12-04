package eu.kalafatic.evolution.forge.controller.service.gpu;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Inspects GPU VRAM via {@code nvidia-smi} in machine-readable CSV form (no localized,
 * human-readable parsing). Each invocation applies a hard timeout and distinguishes
 * GPU-unavailable (command missing) from inspection-failure (command present but failed).
 * <p>On the NVIDIA runtime this reports the true device-wide memory (including memory held
 * by other processes such as Ollama/ENR), unlike an in-JVM CUDA-context query.</p>
 */
public final class NvidiaSmiGpuVramInspector implements GpuVramInspector {

    private final long timeoutMs;

    public NvidiaSmiGpuVramInspector() {
        this(10_000L);
    }

    public NvidiaSmiGpuVramInspector(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    @Override
    public GpuVramSnapshot inspect() {
        long now = System.currentTimeMillis();
        try {
            List<String> gpuLines = run("--query-gpu=index,name,memory.total,memory.used,memory.free,"
                    + "utilization.gpu,utilization.memory,driver_version", "--format=csv,noheader,nounits");
            if (gpuLines == null) {
                return new GpuVramSnapshot(GpuInspectionStatus.GPU_UNAVAILABLE, "", -1, -1, -1, -1,
                        -1, -1, "", false, List.of(), "nvidia-smi", "nvidia-smi is not available (driver/tools missing)", now);
            }
            if (gpuLines.isEmpty()) {
                return new GpuVramSnapshot(GpuInspectionStatus.INSPECTION_FAILED, "", -1, -1, -1, -1,
                        -1, -1, "", false, List.of(), "nvidia-smi", "nvidia-smi returned no GPU rows", now);
            }

            // Use the first enumerated GPU (device 0). Parse the machine-readable CSV row.
            String[] f = splitCsv(gpuLines.get(0));
            if (f.length < 8) {
                return new GpuVramSnapshot(GpuInspectionStatus.INSPECTION_FAILED, "", -1, -1, -1, -1,
                        -1, -1, "", false, List.of(), "nvidia-smi", "unexpected nvidia-smi row: " + gpuLines.get(0), now);
            }
            long deviceId = parseLong(f[0], -1);
            String name = f[1].trim();
            long totalMiB = parseLong(f[2], -1);
            long usedMiB = parseLong(f[3], -1);
            long freeMiB = parseLong(f[4], -1);
            int gpuPct = (int) parseLong(f[5], -1);
            int memPct = (int) parseLong(f[6], -1);
            String driver = f.length > 7 ? f[7].trim() : "";

            long total = totalMiB >= 0 ? totalMiB * 1024L * 1024L : -1;
            long used = usedMiB >= 0 ? usedMiB * 1024L * 1024L : -1;
            long free = freeMiB >= 0 ? freeMiB * 1024L * 1024L : -1;

            List<GpuProcessInfo> processes = new ArrayList<>();
            List<String> procLines = run("--query-compute-apps=pid,process_name,used_memory",
                    "--format=csv,noheader,nounits");
            if (procLines != null) {
                for (String line : procLines) {
                    String[] pf = splitCsv(line);
                    if (pf.length < 2) continue;
                    long pid = parseLong(pf[0], -1);
                    String pname = pf[1].trim();
                    long pused = pf.length > 2 ? parseLong(pf[2], -1) : -1;
                    long pusedBytes = pused >= 0 ? pused * 1024L * 1024L : -1;
                    String lname = pname.toLowerCase();
                    processes.add(new GpuProcessInfo(pid, pname, pusedBytes,
                            lname.contains("ollama") || lname.contains("llama-server"),
                            lname.contains("enr") || lname.contains("evo")));
                }
            }

            return new GpuVramSnapshot(GpuInspectionStatus.GPU_AVAILABLE, name, deviceId,
                    total, used, free, gpuPct, memPct, driver, true, processes,
                    "nvidia-smi", "", now);
        } catch (Exception e) {
            return new GpuVramSnapshot(GpuInspectionStatus.INSPECTION_FAILED, "", -1, -1, -1, -1,
                    -1, -1, "", false, List.of(), "nvidia-smi", e.getMessage(), now);
        }
    }

    /** Runs nvidia-smi; returns the output lines, or {@code null} when the tool is absent. */
    private List<String> run(String queryArgs, String formatArgs) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("nvidia-smi", queryArgs, formatArgs);
        pb.redirectErrorStream(true);
        Process process;
        try {
            process = pb.start();
        } catch (java.io.IOException e) {
            return null; // binary not found -> GPU_UNAVAILABLE
        }
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) lines.add(line);
            }
        }
        boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IllegalStateException("nvidia-smi timed out after " + timeoutMs + " ms");
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("nvidia-smi exited with code " + process.exitValue());
        }
        return lines;
    }

    private static String[] splitCsv(String line) {
        // nounits CSV with no quoted fields in practice; tolerate simple quotes.
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') { inQuote = !inQuote; continue; }
            if (c == ',' && !inQuote) { out.add(cur.toString()); cur.setLength(0); continue; }
            cur.append(c);
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    private static long parseLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }
}
