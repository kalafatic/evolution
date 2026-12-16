package eu.kalafatic.evolution.forge.data.api.service;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Embedding provider that reuses the existing local ENR HTTP API
 * ({@code /api/embed}, falling back to {@code /v1/embeddings}). No new runtime, model
 * registry or cloud endpoint is introduced.
 */
public class EnrHttpEmbeddingProvider implements SemanticEmbeddingProvider {

    private final SemanticSimilarityConfig config;
    private volatile String activeMethod = "enr-http:/api/embed";

    public EnrHttpEmbeddingProvider(SemanticSimilarityConfig config) {
        this.config = config;
    }

    @Override
    public String method() {
        return activeMethod;
    }

    @Override
    public String modelId() {
        return config.getModelId();
    }

    @Override
    public List<float[]> embed(List<String> texts) throws Exception {
        if (texts == null || texts.isEmpty()) return List.of();
        if (config.getModelId() == null || config.getModelId().isBlank()) {
            throw new IllegalStateException("No ENR embedding model configured "
                    + "(set evolution.dataset.semantic.model or evo.enr.embedding.model)");
        }
        JSONObject request = new JSONObject();
        request.put("model", config.getModelId());
        JSONArray input = new JSONArray();
        for (String t : texts) input.put(t == null ? "" : t);
        request.put("input", input);
        byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);

        String base = config.getBaseUrl();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        try {
            activeMethod = "enr-http:/api/embed";
            return parseOllamaResponse(post(base + "/api/embed", body, config.getTimeoutMs()), texts.size());
        } catch (HttpStatusException e) {
            if (e.status != 404 && e.status != 405 && e.status != 501) throw e;
            // Fall back to the OpenAI-compatible route exposed by the same ENR server.
            activeMethod = "enr-http:/v1/embeddings";
            return parseOpenAiResponse(post(base + "/v1/embeddings", body, config.getTimeoutMs()), texts.size());
        }
    }

    private byte[] post(String url, byte[] body, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        if (config.getAuthToken() != null && !config.getAuthToken().isBlank()) {
            conn.setRequestProperty("Authorization", "Bearer " + config.getAuthToken());
        }
        try (OutputStream out = conn.getOutputStream()) {
            out.write(body);
        }
        int status = conn.getResponseCode();
        InputStream stream = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
        String responseBody = stream == null ? "" : readAll(stream);
        if (status < 200 || status >= 300) {
            throw new HttpStatusException(status, "ENR embedding HTTP " + status + ": "
                    + truncate(responseBody));
        }
        return responseBody.getBytes(StandardCharsets.UTF_8);
    }

    private static String readAll(InputStream in) throws Exception {
        try (InputStream s = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = s.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString(StandardCharsets.UTF_8);
        }
    }

    private static List<float[]> parseOllamaResponse(byte[] body, int expected) {
        try {
            JSONObject obj = new JSONObject(new String(body, StandardCharsets.UTF_8));
            JSONArray arr = obj.optJSONArray("embeddings");
            return toVectors(arr, expected, "embeddings");
        } catch (Exception e) {
            throw new IllegalStateException("Invalid ENR /api/embed response: " + e.getMessage(), e);
        }
    }

    private static List<float[]> parseOpenAiResponse(byte[] body, int expected) {
        try {
            JSONObject obj = new JSONObject(new String(body, StandardCharsets.UTF_8));
            JSONArray data = obj.optJSONArray("data");
            if (data == null) throw new IllegalStateException("missing 'data' array");
            List<float[]> out = new ArrayList<>();
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.optJSONObject(i);
                if (item == null) throw new IllegalStateException("non-object data[" + i + "]");
                JSONArray vec = item.optJSONArray("embedding");
                out.add(toVector(vec, i));
            }
            if (out.size() != expected) {
                throw new IllegalStateException("expected " + expected + " embeddings but received " + out.size());
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("Invalid ENR /v1/embeddings response: " + e.getMessage(), e);
        }
    }

    private static List<float[]> toVectors(JSONArray arr, int expected, String field) {
        if (arr == null) throw new IllegalStateException("missing '" + field + "' array");
        if (arr.length() != expected) {
            throw new IllegalStateException("expected " + expected + " embeddings but received " + arr.length());
        }
        List<float[]> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONArray vec = arr.optJSONArray(i);
            out.add(toVector(vec, i));
        }
        return out;
    }

    private static float[] toVector(JSONArray vec, int index) {
        if (vec == null || vec.length() == 0) {
            throw new IllegalStateException("empty embedding at index " + index);
        }
        float[] v = new float[vec.length()];
        for (int j = 0; j < vec.length(); j++) {
            double d = vec.optDouble(j, Double.NaN);
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalStateException("non-finite embedding value at index " + index + ", dimension " + j);
            }
            v[j] = (float) d;
        }
        return v;
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() <= 500 ? s : s.substring(0, 500) + "...";
    }

    private static final class HttpStatusException extends RuntimeException {
        final int status;
        HttpStatusException(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
