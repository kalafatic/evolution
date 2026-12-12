package eu.kalafatic.evolution.controller.adaptation.registry;

import org.json.JSONObject;

import eu.kalafatic.evolution.controller.manager.OllamaManager;
import eu.kalafatic.evolution.controller.manager.OllamaModel;
import eu.kalafatic.evolution.controller.manager.OllamaService;

/**
 * Live Ollama inference smoke test used before activating or rolling back a deployment.
 * Presence of a GGUF file is never sufficient: the model must load and answer a prompt.
 */
public final class OllamaSmokeTester implements DeploymentService.SmokeTester {

    public static final String DEFAULT_URL = "http://localhost:11434";
    public static final String PROMPT = "Reply with the single word OK.";

    private final String baseUrl;

    public OllamaSmokeTester() {
        this(DEFAULT_URL);
    }

    public OllamaSmokeTester(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    @Override
    public JSONObject test(String modelName) {
        JSONObject result = new JSONObject();
        long started = System.currentTimeMillis();
        try {
            OllamaService service = OllamaManager.getInstance().getService(baseUrl);
            service.setModel(modelName);
            service.setTemperature(0f);
            service.setNumPredict(16);
            result.put("ping", service.ping());
            boolean present = false;
            try {
                for (OllamaModel m : service.loadModels()) {
                    String name = m.getName();
                    if (name.equalsIgnoreCase(modelName) || name.startsWith(modelName + ":")) {
                        present = true;
                    }
                }
            } catch (Exception ignored) {
                // Reported separately; the generate call is authoritative.
            }
            result.put("present", present);
            String output = service.generate(PROMPT);
            result.put("output", output);
            boolean passed = result.optBoolean("ping") && present && output != null;
            result.put("passed", passed);
            if (!passed) result.put("error", "Inference smoke test did not produce a response.");
        } catch (Exception e) {
            result.put("passed", false);
            result.put("error", e.toString());
        }
        result.put("latencyMs", System.currentTimeMillis() - started);
        return result;
    }
}
