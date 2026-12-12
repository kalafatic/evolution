package eu.kalafatic.evolution.controller.adaptation.detect;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.json.JSONArray;
import org.json.JSONObject;

import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;
import eu.kalafatic.evolution.forge.controller.service.gpu.NvidiaSmiGpuVramInspector;

/**
 * Inspects a local pretrained model from its actual artifacts. It never derives
 * compatibility from a display name alone.
 *
 * <p>The Java inspection is intentionally safe: it reads JSON and safetensors headers,
 * never model-supplied Python. Tokenizer/template/backend verification is performed by
 * the isolated adaptation worker and is reflected in the capability statuses.</p>
 */
public final class PretrainedModelInspector {

    private static final long MAX_HEADER_BYTES = 100L * 1024 * 1024;

    public ModelCompatibilityReport inspect(Path modelPath) {
        ModelCompatibilityReport r = new ModelCompatibilityReport();
        if (modelPath == null) {
            r.summary = "No model path supplied.";
            return r;
        }
        r.modelPath = modelPath.toAbsolutePath().toString();
        try {
            if (!Files.exists(modelPath)) {
                r.summary = "Model path does not exist: " + modelPath;
                return r;
            }
            if (Files.isDirectory(modelPath)) {
                inspectDirectory(modelPath, r);
            } else {
                inspectFile(modelPath, r);
            }
        } catch (Exception e) {
            r.overallCompatibility = Compatibility.INCOMPATIBLE;
            r.summary = "Inspection failed: " + e.getMessage();
            r.limitations.add(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return r;
    }

    private void inspectFile(Path path, ModelCompatibilityReport r) throws Exception {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        r.modelId = path.getFileName().toString();
        r.license = findLicense(path.getParent());
        r.hardware = estimateHardware(r, 0, 2);
        if (name.endsWith(".gguf")) {
            r.modelFormat = ModelFormat.GGUF;
            r.architecture = "GGUF";
            r.precision = "quantized";
            r.quantization = "GGUF";
            r.overallCompatibility = Compatibility.INCOMPATIBLE;
            r.objectives.replaceAll((k, v) -> CapabilityStatus.UNSUPPORTED);
            r.limitations.add("GGUF is an inference/quantization container; it does not provide trainable pretrained parameters or optimizer state. A matching Hugging Face checkpoint is required.");
            r.summary = "GGUF inference artifact. Gradient-based adaptation is not supported.";
            r.hardware.recommendedStrategy = "inference-only";
            return;
        }
        if (name.endsWith(".evo")) {
            r.modelFormat = ModelFormat.EVO_NATIVE;
            r.architecture = "EVO-native";
            r.overallCompatibility = Compatibility.INCOMPATIBLE;
            r.objectives.replaceAll((k, v) -> CapabilityStatus.UNSUPPORTED);
            r.limitations.add("EVO-native .evo models may be continued by the existing scratch/EVO Forge path, but they are not Hugging Face pretrained models.");
            r.summary = "EVO-native model. Use the existing scratch/EVO continuation path, not general pretrained adaptation.";
            return;
        }
        r.modelFormat = ModelFormat.UNKNOWN;
        r.overallCompatibility = Compatibility.INCOMPATIBLE;
        r.summary = "Unsupported model file type: " + path.getFileName();
    }

    private void inspectDirectory(Path dir, ModelCompatibilityReport r) throws Exception {
        Path configPath = dir.resolve("config.json");
        if (!Files.isRegularFile(configPath)) {
            r.overallCompatibility = Compatibility.INCOMPATIBLE;
            r.summary = "Not a Hugging Face model directory: config.json is missing.";
            return;
        }
        JSONObject config = new JSONObject(Files.readString(configPath, StandardCharsets.UTF_8));
        r.configHash = "sha256:" + sha256(configPath);
        r.modelId = firstNonBlank(config.optString("_name_or_path", ""), dir.getFileName().toString());
        r.architecture = firstArchitecture(config);
        r.architectureType = detectArchitectureType(config);
        r.hiddenSize = config.optInt("hidden_size", config.optInt("d_model", 0));
        r.numLayers = config.optInt("num_hidden_layers", config.optInt("num_layers", config.optInt("layers", 0)));
        r.numHeads = config.optInt("num_attention_heads", config.optInt("num_heads", config.optInt("heads", 0)));
        r.vocabSize = config.optInt("vocab_size", 0);
        r.parameterCount = 0;
        r.shardCount = 0;
        r.precision = config.optString("torch_dtype", "");
        r.quantization = config.has("quantization_config") ? "HF quantization_config" : "";
        r.license = findLicense(dir);

        List<Path> shards = findWeightShards(dir);
        Set<String> dtypes = new LinkedHashSet<>();
        long params = 0;
        long bytes = 0;
        for (Path shard : shards) {
            bytes += Files.size(shard);
            SafetensorsInfo info = readSafetensorsInfo(shard);
            params += info.parameterCount;
            dtypes.addAll(info.dtypes);
        }
        r.parameterCount = params;
        r.shardCount = shards.size();
        if (!dtypes.isEmpty()) {
            r.precision = dtypes.size() == 1 ? dtypes.iterator().next() : String.join("/", dtypes);
        }
        if (shards.isEmpty()) {
            // A config-only cache or an incomplete download.
            r.modelFormat = ModelFormat.HF_SAFETENSORS;
            r.overallCompatibility = Compatibility.INCOMPATIBLE;
            r.objectives.replaceAll((k, v) -> CapabilityStatus.UNSUPPORTED);
            r.summary = "Model directory has no safetensors/PyTorch weight shards.";
            r.limitations.add("Weight shards missing or incomplete. The model cannot be loaded.");
            r.hardware = estimateHardware(r, 0, 2);
            return;
        }
        r.modelFormat = shards.get(0).getFileName().toString().endsWith(".safetensors")
                ? ModelFormat.HF_SAFETENSORS : ModelFormat.HF_PYTORCH_BIN;
        r.weightsChecksumNote = "Safetensors headers and shard sizes verified; full shard SHA-256 is recorded during job validation.";

        inspectTokenizer(dir, config, r);
        inspectRemoteCode(dir, config, r);
        detectFamily(dir, config, r);
        r.hardware = estimateHardware(r, r.parameterCount, dtypeBytes(r.precision, config));

        applyCompatibility(r);
    }

    private void inspectTokenizer(Path dir, JSONObject config, ModelCompatibilityReport r) throws Exception {
        TokenizerIdentity t = new TokenizerIdentity();
        t.family = r.modelFamily;
        t.modelId = r.modelId;
        t.vocabSize = config.optInt("vocab_size", 0);

        Path tokCfg = dir.resolve("tokenizer_config.json");
        JSONObject tok = null;
        if (Files.isRegularFile(tokCfg)) {
            tok = new JSONObject(Files.readString(tokCfg, StandardCharsets.UTF_8));
            t.type = tok.optString("tokenizer_class", "");
            t.chatTemplatePresent = tok.has("chat_template") && !tok.isNull("chat_template");
            if (t.chatTemplatePresent) {
                Object ct = tok.opt("chat_template");
                t.chatTemplateHash = "sha256:" + sha256(ct.toString().getBytes(StandardCharsets.UTF_8));
            }
            addSpecialToken(t, tok, "bos_token");
            addSpecialToken(t, tok, "eos_token");
            addSpecialToken(t, tok, "pad_token");
            addSpecialToken(t, tok, "unk_token");
        }
        Path chatJinja = dir.resolve("chat_template.jinja");
        if (!t.chatTemplatePresent && Files.isRegularFile(chatJinja)) {
            t.chatTemplatePresent = true;
            t.chatTemplateHash = "sha256:" + sha256(chatJinja);
        }
        Path tokenizerJson = dir.resolve("tokenizer.json");
        if (Files.isRegularFile(tokenizerJson)) {
            t.tokenizerHash = "sha256:" + sha256(tokenizerJson);
            try {
                JSONObject tj = new JSONObject(Files.readString(tokenizerJson, StandardCharsets.UTF_8));
                JSONObject model = tj.optJSONObject("model");
                if (model != null && model.optJSONObject("vocab") != null) {
                    // Model config vocab may be padded above the tokenizer vocabulary.
                    // Keep the model vocab as the authoritative embedding dimension.
                    int tokenizerVocab = model.optJSONObject("vocab").length();
                    if (t.vocabSize <= 0) t.vocabSize = tokenizerVocab;
                }
            } catch (Exception ignored) {
            }
        } else if (Files.isRegularFile(dir.resolve("tokenizer.model"))) {
            t.tokenizerHash = "sha256:" + sha256(dir.resolve("tokenizer.model"));
        }
        if (t.type.isEmpty()) {
            t.type = t.tokenizerHash.isEmpty() ? "unknown" : "unknown (tokenizer files present)";
        }
        t.family = r.modelFamily;
        r.tokenizer = t;
    }

    private static void addSpecialToken(TokenizerIdentity t, JSONObject tok, String key) {
        Object v = tok.opt(key);
        if (v == null || JSONObject.NULL.equals(v)) return;
        String s = v instanceof JSONObject ? ((JSONObject) v).optString("content", "") : String.valueOf(v);
        if (!s.isEmpty() && !t.specialTokens.contains(s)) t.specialTokens.add(s);
    }

    private void inspectRemoteCode(Path dir, JSONObject config, ModelCompatibilityReport r) throws Exception {
        List<Path> remote = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            remote = s.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return (n.startsWith("modeling_") || n.startsWith("configuration_")
                                || n.startsWith("tokenization_")) && n.endsWith(".py");
                    })
                    .sorted()
                    .collect(Collectors.toList());
        }
        r.remoteCodeRequired = !remote.isEmpty();
        if (r.remoteCodeRequired) {
            Path main = remote.stream().filter(p -> p.getFileName().toString().startsWith("modeling_")).findFirst()
                    .orElse(remote.get(0));
            r.remoteCodeHash = "sha256:" + sha256(main);
            r.securityWarnings.add("Model directory contains model-supplied Python (" + main.getFileName()
                    + "). Loading it requires trust_remote_code and must be explicitly approved.");
            r.limitations.add("trust_remote_code is required for this architecture; review and pin the remote code before training.");
        }
        JSONObject autoMap = config.optJSONObject("auto_map");
        if (autoMap != null && autoMap.length() > 0) {
            r.securityWarnings.add("config.json declares auto_map remote classes; standard Transformers support is not assumed.");
        }
    }

    private void detectFamily(Path dir, JSONObject config, ModelCompatibilityReport r) {
        String modelType = config.optString("model_type", "").toLowerCase(Locale.ROOT);
        String archs = firstArchitecture(config).toLowerCase(Locale.ROOT);
        String fingerprint = (modelType + " " + archs).toLowerCase(Locale.ROOT);
        try {
            Path readme = dir.resolve("README.md");
            if (Files.isRegularFile(readme)) {
                String text = Files.readString(readme, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                if (text.contains("deepseek")) fingerprint += " deepseek";
            }
            Path tokCfg = dir.resolve("tokenizer_config.json");
            if (Files.isRegularFile(tokCfg)) {
                String text = Files.readString(tokCfg, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                if (text.contains("deepseek")) fingerprint += " deepseek";
            }
        } catch (Exception ignored) {
        }
        r.modelFamily = fingerprint.contains("deepseek") ? "DeepSeek" : (fingerprint.contains("llama") ? "Llama" : "Unknown");
    }

    private static String firstArchitecture(JSONObject config) {
        JSONArray arr = config.optJSONArray("architectures");
        if (arr != null && arr.length() > 0) return arr.optString(0, "");
        return config.optString("model_type", "unknown");
    }

    private static ArchitectureType detectArchitectureType(JSONObject config) {
        if (config.optInt("n_routed_experts", 0) > 1 || config.optInt("num_experts", 0) > 1
                || config.optInt("num_local_experts", 0) > 1) {
            return ArchitectureType.MIXTURE_OF_EXPERTS;
        }
        String arch = firstArchitecture(config).toLowerCase(Locale.ROOT);
        if (arch.contains("deepseekv2") || arch.contains("deepseekv3")) return ArchitectureType.MIXTURE_OF_EXPERTS;
        return ArchitectureType.DENSE;
    }

    private static void applyCompatibility(ModelCompatibilityReport r) {
        if (r.modelFormat != ModelFormat.HF_SAFETENSORS && r.modelFormat != ModelFormat.HF_PYTORCH_BIN) {
            r.objectives.replaceAll((k, v) -> CapabilityStatus.UNSUPPORTED);
            r.overallCompatibility = Compatibility.INCOMPATIBLE;
            return;
        }
        if (r.parameterCount <= 0 || r.tokenizer.vocabSize <= 0) {
            r.objectives.replaceAll((k, v) -> CapabilityStatus.UNSUPPORTED);
            r.overallCompatibility = Compatibility.INCOMPATIBLE;
            r.summary = "Model is missing weight tensors or tokenizer vocabulary.";
            return;
        }

        boolean moe = r.architectureType == ArchitectureType.MIXTURE_OF_EXPERTS;
        boolean remote = r.remoteCodeRequired;

        // Dense Llama/DeepSeek: standard Transformers + PEFT path.
        r.objectives.put("CPT", remote ? CapabilityStatus.REQUIRES_CONFIGURATION : CapabilityStatus.SUPPORTED);
        r.objectives.put("LoRA", remote ? CapabilityStatus.NOT_VERIFIED : CapabilityStatus.SUPPORTED);
        r.objectives.put("SFT", r.tokenizer.chatTemplatePresent
                ? (remote ? CapabilityStatus.REQUIRES_CONFIGURATION : CapabilityStatus.SUPPORTED)
                : CapabilityStatus.REQUIRES_CONFIGURATION);
        r.objectives.put("QLoRA", CapabilityStatus.NOT_VERIFIED);
        r.objectives.put("FULL_FINE_TUNE", CapabilityStatus.UNSUPPORTED);

        if (!r.tokenizer.chatTemplatePresent) {
            r.limitations.add("No native chat template. SFT requires an explicitly configured, user-approved training format.");
        }
        if (moe) {
            r.objectives.put("LoRA", CapabilityStatus.NOT_VERIFIED);
            r.objectives.put("CPT", CapabilityStatus.REQUIRES_CONFIGURATION);
            r.summary = "Mixture-of-Experts architecture. Dense-model assumptions do not apply; LoRA/QLoRA require explicit verification.";
        } else {
            r.summary = "Dense transformer with a loadable Hugging Face checkpoint. CPT and LoRA are structurally supported; SFT requires a configured format.";
        }

        long freeVram = r.hardware.availableVramBytes;
        if (freeVram > 0) {
            long loraNeed = r.hardware.estimatedWeightsBytes + 3L * 1024 * 1024 * 1024;
            if (loraNeed > freeVram) {
                r.objectives.put("LoRA", moe ? CapabilityStatus.NOT_VERIFIED : CapabilityStatus.REQUIRES_CONFIGURATION);
                r.limitations.add("Estimated LoRA working set (" + mb(loraNeed) + ") exceeds currently free VRAM ("
                        + mb(freeVram) + "). QLoRA or offload may be required.");
            }
            long qloraNeed = (long) (r.hardware.estimatedWeightsBytes * 0.30) + 3L * 1024 * 1024 * 1024;
            if (qloraNeed < freeVram) {
                r.hardware.recommendedStrategy = "LoRA bf16 if it fits, otherwise QLoRA after backend verification";
            } else {
                r.hardware.recommendedStrategy = "LoRA with reduced sequence/offload; QLoRA not yet verified";
            }
        } else {
            r.hardware.recommendedStrategy = "GPU unavailable for inspection; backend must verify CUDA/sm_120";
        }

        boolean cptOk = r.objectives.get("CPT") == CapabilityStatus.SUPPORTED;
        boolean loraOk = r.objectives.get("LoRA") == CapabilityStatus.SUPPORTED;
        if (cptOk && loraOk && !moe) {
            r.overallCompatibility = Compatibility.COMPATIBLE;
        } else if (cptOk || loraOk || r.objectives.get("CPT") == CapabilityStatus.REQUIRES_CONFIGURATION) {
            r.overallCompatibility = Compatibility.PARTIALLY_COMPATIBLE;
        } else {
            r.overallCompatibility = Compatibility.INCOMPATIBLE;
        }
    }

    private HardwareEstimate estimateHardware(ModelCompatibilityReport r, long params, int bytesPerParam) {
        HardwareEstimate h = new HardwareEstimate();
        h.modelBytes = params * Math.max(1, bytesPerParam);
        h.estimatedWeightsBytes = h.modelBytes;
        h.availableVramBytes = -1;
        try {
            GpuVramSnapshot snap = new NvidiaSmiGpuVramInspector(5000L).inspect();
            if (snap != null && snap.isMeasured()) {
                h.availableVramBytes = snap.freeBytes;
            }
        } catch (Throwable ignored) {
        }
        h.availableRamBytes = systemAvailableRam();
        long seqActivation = 2L * 1024 * 1024 * 1024;
        h.estimatedVramBytes = h.modelBytes + seqActivation;
        h.estimatedRamBytes = h.modelBytes + 2L * 1024 * 1024 * 1024;
        h.confidence = "LOW";
        h.note = "Weights from actual safetensors headers; optimizer/activation terms are conservative estimates.";
        return h;
    }

    private static long systemAvailableRam() {
        try {
            OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
            if (bean instanceof com.sun.management.OperatingSystemMXBean os) {
                return Math.max(0, os.getTotalMemorySize() - os.getCommittedVirtualMemorySize() + os.getFreeMemorySize());
            }
        } catch (Throwable ignored) {
        }
        return Runtime.getRuntime().maxMemory();
    }

    private static int dtypeBytes(String precision, JSONObject config) {
        String p = precision == null ? "" : precision.toUpperCase(Locale.ROOT);
        if (p.contains("BF16") || p.contains("F16") || p.contains("FLOAT16") || p.contains("HALF")) return 2;
        if (p.contains("F32") || p.contains("FLOAT32")) return 4;
        if (p.contains("INT8") || p.contains("UINT8")) return 1;
        if (p.contains("INT4") || p.contains("4BIT")) return 1;
        String dtype = config.optString("torch_dtype", "").toLowerCase(Locale.ROOT);
        if (dtype.contains("bfloat16") || dtype.contains("float16")) return 2;
        return 2;
    }

    private static List<Path> findWeightShards(Path dir) throws Exception {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            out = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".safetensors"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .collect(Collectors.toList());
        }
        if (!out.isEmpty()) return out;
        try (Stream<Path> s = Files.list(dir)) {
            out = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".bin"))
                    .filter(p -> !p.getFileName().toString().endsWith(".index.bin"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .collect(Collectors.toList());
        }
        return out;
    }

    private static final class SafetensorsInfo {
        long parameterCount;
        final Set<String> dtypes = new LinkedHashSet<>();
    }

    private static SafetensorsInfo readSafetensorsInfo(Path file) throws Exception {
        SafetensorsInfo info = new SafetensorsInfo();
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            byte[] lenBuf = in.readNBytes(8);
            if (lenBuf.length != 8) throw new java.io.IOException("truncated safetensors header: " + file);
            long len = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).getLong();
            if (len <= 0 || len > MAX_HEADER_BYTES) throw new java.io.IOException("invalid safetensors header length " + len + ": " + file);
            byte[] header = in.readNBytes((int) len);
            if (header.length != (int) len) throw new java.io.IOException("truncated safetensors header: " + file);
            JSONObject obj = new JSONObject(new String(header, StandardCharsets.UTF_8));
            for (Object keyObj : obj.keySet()) {
                String key = String.valueOf(keyObj);
                if ("__metadata__".equals(key)) continue;
                JSONObject t = obj.optJSONObject(key);
                if (t == null) continue;
                String dtype = t.optString("dtype", "");
                if (!dtype.isEmpty()) info.dtypes.add(dtype);
                JSONArray shape = t.optJSONArray("shape");
                if (shape == null) continue;
                long count = 1;
                for (int i = 0; i < shape.length(); i++) count *= shape.optLong(i, 1);
                info.parameterCount += count;
            }
        }
        return info;
    }

    private static String findLicense(Path dir) {
        if (dir == null) return "";
        String[] names = {"LICENSE", "LICENSE.md", "LICENSE.txt", "LICENCE", "LICENCE.md", "LICENCE.txt"};
        for (String n : names) {
            if (Files.isRegularFile(dir.resolve(n))) return n;
        }
        return "";
    }

    public static String sha256(Path path) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(Files.newInputStream(path))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    private static String sha256(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return hex(md.digest(bytes));
    }

    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
