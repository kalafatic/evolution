package eu.kalafatic.evolution.controller.adaptation.evaluation;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.tools.JavaCompiler;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import eu.kalafatic.evolution.forge.controller.service.sizing.ModelQualityEvaluator;

/**
 * Independent Java-side evaluation enrichment. The worker produces real baseline and
 * adapted generations; this class adds executable Java checks, degeneration signals and
 * category summaries. It does not invent semantic scores.
 */
public final class AdaptationEvaluationService {

    public JSONObject enhance(Path jobDir) throws Exception {
        Path basePath = jobDir.resolve("evaluation").resolve("baseline.json");
        Path adaptedPath = jobDir.resolve("evaluation").resolve("adapted.json");
        if (!Files.isRegularFile(basePath) || !Files.isRegularFile(adaptedPath)) {
            throw new IllegalStateException("Baseline/adapted evaluation files are missing.");
        }
        JSONObject base = new JSONObject(Files.readString(basePath, StandardCharsets.UTF_8));
        JSONObject adapted = new JSONObject(Files.readString(adaptedPath, StandardCharsets.UTF_8));
        JSONArray b = base.optJSONArray("results");
        JSONArray a = adapted.optJSONArray("results");
        if (b == null || a == null) throw new IllegalStateException("Evaluation results arrays are missing.");

        boolean critical = false;
        List<JSONObject> per = new ArrayList<>();
        int n = Math.min(b.length(), a.length());
        for (int i = 0; i < n; i++) {
            JSONObject br = b.optJSONObject(i);
            JSONObject ar = a.optJSONObject(i);
            if (br == null || ar == null) continue;
            String prompt = br.optString("prompt", "");
            String bo = br.optString("output", "");
            String ao = ar.optString("output", "");
            ModelQualityEvaluator.GenerationMetrics bm = ModelQualityEvaluator.evaluateGeneration(bo);
            ModelQualityEvaluator.GenerationMetrics am = ModelQualityEvaluator.evaluateGeneration(ao);
            boolean bDegenerate = isDegenerate(bm);
            boolean aDegenerate = isDegenerate(am);
            Boolean bCompile = null, aCompile = null;
            if (isJavaPrompt(prompt)) {
                bCompile = compileJava(extractJava(bo), "Baseline");
                aCompile = compileJava(extractJava(ao), "Adapted");
                if (Boolean.TRUE.equals(bCompile) && Boolean.FALSE.equals(aCompile)) critical = true;
            }
            if (!bDegenerate && aDegenerate) critical = true;
            JSONObject row = new JSONObject();
            row.put("id", br.optString("id", "test-" + i));
            row.put("category", br.optString("category", "General"));
            row.put("prompt", prompt);
            row.put("baseline", bo);
            row.put("adapted", ao);
            row.put("baselineLatencyMs", br.optInt("latencyMs", 0));
            row.put("adaptedLatencyMs", ar.optInt("latencyMs", 0));
            row.put("baselineDistinctRatio", bm.distinctTokenRatio);
            row.put("adaptedDistinctRatio", am.distinctTokenRatio);
            row.put("baselineRepetition", bm.repetitionRate);
            row.put("adaptedRepetition", am.repetitionRate);
            row.put("baselineDegenerate", bDegenerate);
            row.put("adaptedDegenerate", aDegenerate);
            if (bCompile != null) row.put("baselineJavaCompiles", bCompile);
            if (aCompile != null) row.put("adaptedJavaCompiles", aCompile);
            row.put("regression", (!bDegenerate && aDegenerate)
                    || (Boolean.TRUE.equals(bCompile) && Boolean.FALSE.equals(aCompile)));
            row.put("improved", (bDegenerate && !aDegenerate)
                    || (Boolean.FALSE.equals(bCompile) && Boolean.TRUE.equals(aCompile)));
            per.add(row);
        }

        JSONObject out = new JSONObject();
        out.put("criticalRegression", critical);
        JSONArray rows = new JSONArray();
        for (JSONObject r : per) rows.put(r);
        out.put("perPrompt", rows);
        out.put("baselinePath", basePath.toString());
        out.put("adaptedPath", adaptedPath.toString());
        out.put("evaluatorVersion", "adaptation-eval-java-1");
        out.put("note", "Real generated outputs; executable Java compilation where applicable; structural degeneration and latency comparison. No fabricated semantic score.");
        Path comparison = jobDir.resolve("evaluation").resolve("comparison.json");
        Files.writeString(comparison, out.toString(2), StandardCharsets.UTF_8);
        return out;
    }

    private static boolean isJavaPrompt(String prompt) {
        String p = prompt == null ? "" : prompt.toLowerCase(Locale.ROOT);
        return p.contains("java") && (p.contains("write") || p.contains("method") || p.contains("class"));
    }

    private static boolean isDegenerate(ModelQualityEvaluator.GenerationMetrics m) {
        if (m.wordCount == 0) return true;
        return m.wordCount >= 6 && (m.repetitionRate > 0.5 || m.stopwordFraction > 0.75);
    }

    private static String extractJava(String text) {
        if (text == null) return "";
        String t = text;
        int fence = t.indexOf("```");
        if (fence >= 0) {
            int start = t.indexOf('\n', fence);
            int end = t.indexOf("```", start + 1);
            if (start > 0 && end > start) {
                t = t.substring(start + 1, end);
            }
        }
        int classIdx = t.indexOf("class ");
        int open = t.indexOf('{');
        if (classIdx >= 0 && open > classIdx) {
            // Keep the complete text; the compiler will report a clear error if malformed.
            return t.trim();
        }
        return t.trim();
    }

    private static boolean compileJava(String source, String className) {
        if (source == null || source.trim().isEmpty()) return false;
        try {
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            if (compiler == null) return false;
            String name = "EvoEval" + className.replaceAll("[^A-Za-z0-9]", "");
            final String src = source.contains("class ") ? source
                    : "public class " + name + " { " + source + " }";
            SimpleJavaFileObject file = new SimpleJavaFileObject(
                    java.net.URI.create("string:///" + name + ".java"),
                    javax.tools.JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return src;
                }
            };
            Path out = Files.createTempDirectory("evo-eval-classes-");
            try (StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
                List<String> options = List.of("-d", out.toString(), "-proc:none");
                Boolean ok = compiler.getTask(null, fm, null, options, null, List.of(file)).call();
                return Boolean.TRUE.equals(ok);
            } finally {
                try (java.util.stream.Stream<Path> s = Files.walk(out)) {
                    s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                    });
                } catch (Exception ignored) {}
            }
        } catch (Throwable t) {
            return false;
        }
    }
}
