package eu.kalafatic.evolution.controller.adaptation.backend;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.json.JSONObject;

/** Managed process implementation of the adaptation backend. */
public final class ProcessAdaptationBackend implements AdaptationBackend {

    private final Path python;
    private final Path worker;
    private Process process;
    private Path jobDir;

    public ProcessAdaptationBackend() {
        this.python = AdaptationBackendLocator.python();
        this.worker = AdaptationBackendLocator.worker();
    }

    @Override
    public boolean isAvailable() {
        return python != null && worker != null;
    }

    @Override
    public BackendCapabilities capabilities() {
        BackendCapabilities b = new BackendCapabilities();
        if (!isAvailable()) {
            b.diagnostic = "Adaptation runtime not found. Expected " + AdaptationBackendLocator.SYS_PYTHON
                    + " or EVO_FORGE_ADAPTATION_PYTHON, and the worker resource.";
            return b;
        }
        Path dir = null;
        try {
            dir = Files.createTempDirectory("evo-adapt-caps-");
            Process p = start("capabilities", dir);
            p.waitFor(90, TimeUnit.SECONDS);
            if (p.isAlive()) {
                p.destroyForcibly();
                b.diagnostic = "Capability probe timed out.";
                return b;
            }
            Path out = dir.resolve("capabilities.json");
            if (Files.isRegularFile(out)) {
                b = BackendCapabilities.fromJson(new JSONObject(Files.readString(out)));
            } else {
                b.diagnostic = "Capability probe produced no capabilities.json.";
            }
        } catch (Exception e) {
            b.diagnostic = "Capability probe failed: " + e.getMessage();
        } finally {
            if (dir != null) deleteOwnedTemp(dir);
        }
        return b;
    }

    @Override
    public Process start(String operation, Path jobDir) throws Exception {
        if (!isAvailable()) throw new IllegalStateException("Adaptation runtime unavailable");
        this.jobDir = jobDir;
        Files.createDirectories(jobDir);
        List<String> cmd = new ArrayList<>();
        cmd.add(python.toString());
        cmd.add(worker.toString());
        cmd.add("--job-dir");
        cmd.add(jobDir.toAbsolutePath().toString());
        cmd.add("--operation");
        cmd.add(operation);
        cmd.add("--request");
        cmd.add(jobDir.resolve("request.json").toAbsolutePath().toString());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(jobDir.toFile());
        Map<String, String> env = pb.environment();
        sanitizeEnvironment(env);
        env.put("PYTHONUNBUFFERED", "1");
        env.put("TOKENIZERS_PARALLELISM", "false");
        env.put("HF_HUB_OFFLINE", "1");
        env.put("TRANSFORMERS_OFFLINE", "1");
        Path stdout = jobDir.resolve("worker.stdout.log");
        Path stderr = jobDir.resolve("worker.stderr.log");
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(stdout.toFile()));
        pb.redirectError(ProcessBuilder.Redirect.appendTo(stderr.toFile()));
        this.process = pb.start();
        return process;
    }

    @Override
    public boolean isAlive() {
        return process != null && process.isAlive();
    }

    @Override
    public long pid() {
        return process != null ? process.pid() : -1;
    }

    @Override
    public int waitFor(long timeoutMs) throws InterruptedException {
        if (process == null) return -1;
        boolean done = process.waitFor(Math.max(0, timeoutMs), TimeUnit.MILLISECONDS);
        return done ? process.exitValue() : Integer.MIN_VALUE;
    }

    @Override
    public void requestPause() {
        try {
            if (jobDir != null) Files.writeString(jobDir.resolve("pause.request"), "pause", java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ignored) {}
        if (process != null && process.isAlive()) {
            // Worker installs a SIGTERM handler that checkpoints and writes PAUSED.
            process.destroy();
        }
    }

    @Override
    public void cancel(long graceMs) {
        try {
            if (jobDir != null) Files.writeString(jobDir.resolve("cancel.request"), "cancel", java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception ignored) {}
        if (process == null) return;
        try {
            if (process.isAlive()) {
                process.destroy();
                if (!process.waitFor(Math.max(1, graceMs), TimeUnit.MILLISECONDS)) {
                    killTree(process);
                }
            }
        } catch (Exception e) {
            killTree(process);
        }
    }

    private static void killTree(Process p) {
        try {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {}
        try { p.destroyForcibly(); } catch (Exception ignored) {}
    }

    private static void sanitizeEnvironment(Map<String, String> env) {
        String[] keep = {"PATH", "HOME", "USER", "LOGNAME", "LANG", "LC_ALL", "LC_CTYPE",
                "TMPDIR", "TMP", "TEMP", "XDG_CACHE_HOME", "XDG_DATA_HOME", "HF_HOME",
                "HF_HUB_CACHE", "TRANSFORMERS_CACHE", "CUDA_VISIBLE_DEVICES", "CUDA_HOME",
                "LD_LIBRARY_PATH"};
        Map<String, String> copy = new java.util.HashMap<>(env);
        env.clear();
        for (String k : keep) {
            if (copy.containsKey(k)) env.put(k, copy.get(k));
        }
        if (!env.containsKey("PATH")) env.put("PATH", "/usr/local/bin:/usr/bin:/bin");
        if (!env.containsKey("HOME")) env.put("HOME", System.getProperty("user.home", "/tmp"));
    }

    private static void deleteOwnedTemp(Path dir) {
        try (java.util.stream.Stream<Path> s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }
}
