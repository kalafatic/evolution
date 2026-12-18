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
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Embedding provider reusing the existing local ENR HTTP API.
 *
 * <p>Authoritative endpoint: {@code POST /api/embed} (Ollama-compatible batch embeddings,
 * used by the current ENR server). Compatibility fallbacks on 404/405/501: OpenAI-compatible
 * {@code POST /v1/embeddings} (batch) and legacy Ollama {@code POST /api/embeddings}
 * (single {@code prompt}). No new runtime, model registry or cloud endpoint is introduced.
 * Responses are strictly validated (count, dimension, finite numeric values); failures are
 * explicit and counted, never treated as zero similarity.</p>
 */
public class EnrHttpEmbeddingProvider implements SemanticEmbeddingProvider {

    private final SemanticSimilarityConfig config;
    private volatile String activeMethod = "enr-http:/api/embed";
    private volatile String lastResponseModel = "";
    private volatile int observedDimension = -1;
    private volatile String lastError = "";
    private volatile long lastSuccessRequests = 0;
    private final AtomicLong batchRequests = new AtomicLong();
    private final AtomicLong textRequests = new AtomicLong();
    private final AtomicLong failedRequests = new AtomicLong();
    private final AtomicLong retries = new AtomicLong();
    private final AtomicLong endpointFallbacks = new AtomicLong();
    private final AtomicLong timeouts = new AtomicLong();
    private final AtomicLong restartsDetected = new AtomicLong();
    private volatile boolean connectionPreviouslyFailed = false;

    public EnrHttpEmbeddingProvider(SemanticSimilarityConfig config) {
        this.config = config;
    }

    @Override public String method() { return activeMethod; }
    @Override public String modelId() { return config.getModelId(); }

    @Override
    public JSONObject provenance() {
        JSONObject o = new JSONObject();
        o.put("endpoint", activeMethod);
        o.put("modelConfigured", config.getModelId());
        o.put("modelReturned", lastResponseModel);
        o.put("baseUrl", config.getBaseUrl());
        o.put("vectorDimension", observedDimension);
        o.put("batchRequests", batchRequests.get());
        o.put("textRequests", textRequests.get());
        o.put("failedRequests", failedRequests.get());
        o.put("retries", retries.get());
        o.put("endpointFallbacks", endpointFallbacks.get());
        o.put("timeouts", timeouts.get());
        o.put("serverRestartRecoveries", restartsDetected.get());
        o.put("lastError", lastError);
        o.put("timeoutMs", config.getTimeoutMs());
        o.put("batchSize", config.getBatchSize());
        o.put("maxRetries", config.getMaxRetries());
        o.put("retryDelayMs", config.getRetryDelayMs());
        return o;
    }

    public int getObservedDimension() { return observedDimension; }
    public String getEndpoint() { return activeMethod; }

    @Override
    public List<float[]> embed(List<String> texts) throws Exception {
        if (texts == null || texts.isEmpty()) return List.of();
        if (config.getModelId() == null || config.getModelId().isBlank()) {
            String msg = "No ENR embedding model configured "
                    + "(set evolution.dataset.semantic.model or evo.enr.embedding.model)";
            lastError = msg;
            failedRequests.incrementAndGet();
            throw new IllegalStateException(msg);
        }
        batchRequests.incrementAndGet();
        textRequests.addAndGet(texts.size());
        String base = config.getBaseUrl();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        JSONObject request = new JSONObject();
        request.put("model", config.getModelId());
        JSONArray input = new JSONArray();
        for (String t : texts) input.put(t == null ? "" : t);
        request.put("input", input);
        byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);
        try {
            try {
                activeMethod = "enr-http:/api/embed";
                List<float[]> result = parseOllamaResponse(
                        executeWithRetry(base + "/api/embed", body, false, config.getTimeoutMs()), texts.size());
                validate(result, texts.size());
                return result;
            } catch (EndpointUnsupportedException first) {
                endpointFallbacks.incrementAndGet();
                // Fallback 1: OpenAI-compatible batch endpoint on the same ENR server.
                try {
                    activeMethod = "enr-http:/v1/embeddings";
                    List<float[]> result = parseOpenAiResponse(
                            executeWithRetry(base + "/v1/embeddings", body, false, config.getTimeoutMs()), texts.size());
                    validate(result, texts.size());
                    return result;
                } catch (EndpointUnsupportedException second) {
                    endpointFallbacks.incrementAndGet();
                    // Fallback 2: legacy Ollama /api/embeddings single prompt endpoint.
                    activeMethod = "enr-http:/api/embeddings";
                    List<float[]> result = new ArrayList<>(texts.size());
                    for (String t : texts) {
                        JSONObject legacy = new JSONObject();
                        legacy.put("model", config.getModelId());
                        legacy.put("prompt", t == null ? "" : t);
                        byte[] legacyBody = legacy.toString().getBytes(StandardCharsets.UTF_8);
                        byte[] resp = executeWithRetry(base + "/api/embeddings", legacyBody, false, config.getTimeoutMs());
                        result.add(parseLegacySingleResponse(resp));
                    }
                    validate(result, texts.size());
                    return result;
                }
            }
        } catch (Exception ex) {
            failedRequests.incrementAndGet();
            lastError = ex.getClass().getSimpleName() + ": " + (ex.getMessage() == null ? "" : ex.getMessage());
            throw ex;
        }
    }

    private List<float[]> parseOllamaResponse(byte[] body, int expected) {
        try {
            JSONObject obj = new JSONObject(new String(body, StandardCharsets.UTF_8));
            captureReturnedModel(obj);
            JSONArray arr = obj.optJSONArray("embeddings");
            List<float[]> out = toVectors(arr, expected, "embeddings");
            observeDimension(out);
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("Invalid ENR /api/embed response: " + e.getMessage(), e);
        }
    }

    private List<float[]> parseOpenAiResponse(byte[] body, int expected) {
        try {
            JSONObject obj = new JSONObject(new String(body, StandardCharsets.UTF_8));
            captureReturnedModel(obj);
            JSONArray data = obj.optJSONArray("data");
            if (data == null) throw new IllegalStateException("missing 'data' array");
            if (data.length() != expected) {
                throw new IllegalStateException("expected " + expected + " embeddings but received " + data.length());
            }
            List<float[]> out = new ArrayList<>();
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.optJSONObject(i);
                if (item == null) throw new IllegalStateException("non-object data[" + i + "]");
                JSONArray vec = item.optJSONArray("embedding");
                out.add(toVector(vec, i));
            }
            observeDimension(out);
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("Invalid ENR /v1/embeddings response: " + e.getMessage(), e);
        }
    }

    private float[] parseLegacySingleResponse(byte[] body) {
        try {
            JSONObject obj = new JSONObject(new String(body, StandardCharsets.UTF_8));
            captureReturnedModel(obj);
            JSONArray vec = obj.optJSONArray("embedding");
            float[] v = toVector(vec, 0);
            if (observedDimension < 0) observedDimension = v.length;
            else if (observedDimension != v.length) {
                throw new IllegalStateException("inconsistent embedding dimension: expected "
                        + observedDimension + " got " + v.length);
            }
            return v;
        } catch (Exception e) {
            throw new IllegalStateException("Invalid ENR /api/embeddings response: " + e.getMessage(), e);
        }
    }

    private void captureReturnedModel(JSONObject obj) {
        if (obj != null && obj.has("model") && !obj.isNull("model")) {
            lastResponseModel = obj.optString("model", "");
        }
    }

    private void observeDimension(List<float[]> out) {
        if (out.isEmpty()) return;
        int dim = out.get(0).length;
        for (float[] v : out) {
            if (v.length != dim) throw new IllegalStateException("inconsistent embedding dimensions in response: "
                    + dim + " vs " + v.length);
        }
        if (observedDimension < 0) observedDimension = dim;
        else if (observedDimension != dim) {
            throw new IllegalStateException("embedding dimension changed across requests: expected "
                    + observedDimension + " got " + dim);
        }
    }

    private void validate(List<float[]> vectors, int expected) {
        if (vectors == null || vectors.size() != expected) {
            throw new IllegalStateException("expected " + expected + " vectors but received "
                    + (vectors == null ? "null" : vectors.size()));
        }
        for (int i = 0; i < vectors.size(); i++) {
            float[] v = vectors.get(i);
            if (v == null || v.length == 0) throw new IllegalStateException("empty embedding at index " + i);
            for (float x : v) if (Float.isNaN(x) || Float.isInfinite(x)) {
                throw new IllegalStateException("non-finite embedding value at index " + i);
            }
        }
    }

    private byte[] executeWithRetry(String url, byte[] body, boolean unused, int timeoutMs) throws Exception {
        int attempts = 1 + config.getMaxRetries();
        Exception last = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                byte[] result = post(url, body, timeoutMs);
                lastSuccessRequests++;
                if (connectionPreviouslyFailed) {
                    restartsDetected.incrementAndGet();
                    connectionPreviouslyFailed = false;
                }
                return result;
            } catch (HttpStatusException statusEx) {
                boolean endpointMissing = statusEx.status == 404 || statusEx.status == 405 || statusEx.status == 501;
                boolean transientStatus = statusEx.status == 502 || statusEx.status == 503 || statusEx.status == 504;
                if (endpointMissing && statusEx.endpointStyle) throw new EndpointUnsupportedException(statusEx.getMessage());
                last = statusEx;
                if (!transientStatus || attempt >= attempts) {
                    connectionPreviouslyFailed = true;
                    throw statusEx;
                }
                connectionPreviouslyFailed = true;
                retries.incrementAndGet();
                pauseBeforeRetry(attempt);
            } catch (java.net.SocketTimeoutException timeout) {
                timeouts.incrementAndGet();
                last = timeout;
                connectionPreviouslyFailed = true;
                if (attempt >= attempts) throw timeout;
                retries.incrementAndGet();
                pauseBeforeRetry(attempt);
            } catch (java.io.IOException io) {
                connectionPreviouslyFailed = true;
                last = io;
                if (attempt >= attempts) throw io;
                retries.incrementAndGet();
                pauseBeforeRetry(attempt);
            }
        }
        throw last == null ? new IllegalStateException("ENR embedding request failed") : last;
    }

    private void pauseBeforeRetry(int attempt) {
        int delay = config.getRetryDelayMs();
        if (delay <= 0) return;
        try { Thread.sleep(Math.min(5000L, (long) delay * attempt)); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); throw new java.util.concurrent.CancellationException("Embedding retry interrupted"); }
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
            boolean endpointStyle = status == 404 || status == 405 || status == 501;
            throw new HttpStatusException(status, "ENR embedding HTTP " + status + ": " + truncate(responseBody), endpointStyle);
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

    private static List<float[]> toVectors(JSONArray arr, int expected, String field) {
        if (arr == null) throw new IllegalStateException("missing '" + field + "' array");
        if (arr.length() != expected) {
            throw new IllegalStateException("expected " + expected + " embeddings but received " + arr.length());
        }
        List<float[]> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) out.add(toVector(arr.optJSONArray(i), i));
        return out;
    }

    private static float[] toVector(JSONArray vec, int index) {
        if (vec == null || vec.length() == 0) throw new IllegalStateException("empty embedding at index " + index);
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
        final boolean endpointStyle;
        HttpStatusException(int status, String message, boolean endpointStyle) {
            super(message);
            this.status = status;
            this.endpointStyle = endpointStyle;
        }
    }

    private static final class EndpointUnsupportedException extends RuntimeException {
        EndpointUnsupportedException(String message) { super(message); }
    }
}
