package eu.kalafatic.evolution.controller.adaptation.registry;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Converts a merged Hugging Face model to GGUF using llama.cpp's official converter.
 * The converter is an optional external tool; absence is reported, never faked.
 */
public final class AdaptationGgufExporter {

    public static final String SYS_CONVERTER = "evo.forge.adaptation.converter";
    public static final String ENV_CONVERTER = "EVO_FORGE_ADAPTATION_CONVERTER";

    public Path converter() {
        String p = System.getProperty(SYS_CONVERTER);
        if (p != null && Files.isRegularFile(Path.of(p))) return Path.of(p);
        p = System.getenv(ENV_CONVERTER);
        if (p != null && Files.isRegularFile(Path.of(p))) return Path.of(p);
        List<String> candidates = List.of(
                System.getProperty("user.home") + "/git/llama.cpp/convert_hf_to_gguf.py",
                "/home/petr/git/llama.cpp/convert_hf_to_gguf.py"
        );
        for (String c : candidates) if (Files.isRegularFile(Path.of(c))) return Path.of(c);
        return null;
    }

    public Path python() {
        return eu.kalafatic.evolution.controller.adaptation.backend.AdaptationBackendLocator.python();
    }

    /**
     * Converts {@code mergedDir} to {@code jobDir/gguf/model.gguf}. Returns the GGUF path
     * on success, or null with a diagnostic in {@code log}.
     */
    public Path convert(Path mergedDir, Path jobDir, StringBuilder log) {
        try {
            Path conv = converter();
            Path py = python();
            if (conv == null || py == null) {
                log.append("GGUF conversion unavailable: converter=").append(conv).append(", python=").append(py);
                return null;
            }
            Path ggufDir = jobDir.resolve("gguf");
            Files.createDirectories(ggufDir);
            Path out = ggufDir.resolve("model.gguf");
            List<String> cmd = new ArrayList<>();
            cmd.add(py.toString());
            cmd.add(conv.toString());
            cmd.add(mergedDir.toAbsolutePath().toString());
            cmd.add("--outfile");
            cmd.add(out.toAbsolutePath().toString());
            cmd.add("--outtype");
            cmd.add("bf16");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(jobDir.toFile());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder outLog = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    outLog.append(line).append('\n');
                    if (outLog.length() > 200_000) outLog.delete(0, outLog.length() - 150_000);
                }
            }
            boolean done = p.waitFor(45, TimeUnit.MINUTES);
            if (!done) {
                p.destroyForcibly();
                log.append("GGUF conversion timed out.\n").append(outLog);
                return null;
            }
            if (p.exitValue() != 0 || !Files.isRegularFile(out)) {
                log.append("GGUF conversion failed (exit ").append(p.exitValue()).append(").\n").append(outLog);
                return null;
            }
            log.append("GGUF conversion complete: ").append(out).append('\n');
            return out;
        } catch (Exception e) {
            log.append("GGUF conversion error: ").append(e).append('\n');
            return null;
        }
    }
}
