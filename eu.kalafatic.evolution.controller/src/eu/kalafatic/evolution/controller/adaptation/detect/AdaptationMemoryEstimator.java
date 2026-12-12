package eu.kalafatic.evolution.controller.adaptation.detect;

import java.util.Locale;
import org.json.JSONObject;

/**
 * Conservative memory planning for pretrained adaptation. It uses the actual parameter
 * count and precision from the model inspection, never the model's display name.
 */
public final class AdaptationMemoryEstimator {

    public static final class Estimate {
        public long weightsBytes;
        public long adapterBytes;
        public long optimizerBytes;
        public long activationBytes;
        public long totalBytes;
        public long availableVramBytes = -1;
        public long availableRamBytes = -1;
        public boolean fitsVram;
        public boolean fitsRam;
        public String strategy = "";
        public String confidence = "LOW";
        public String note = "";

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            o.put("weightsBytes", weightsBytes);
            o.put("adapterBytes", adapterBytes);
            o.put("optimizerBytes", optimizerBytes);
            o.put("activationBytes", activationBytes);
            o.put("totalBytes", totalBytes);
            o.put("availableVramBytes", availableVramBytes);
            o.put("availableRamBytes", availableRamBytes);
            o.put("fitsVram", fitsVram);
            o.put("fitsRam", fitsRam);
            o.put("strategy", strategy);
            o.put("confidence", confidence);
            o.put("note", note);
            return o;
        }
    }

    public Estimate estimate(ModelCompatibilityReport report, String method, int seqLen, int batch, int gradAccum) {
        Estimate e = new Estimate();
        if (report == null) {
            e.note = "No model report.";
            return e;
        }
        long params = report.parameterCount;
        int dtypeBytes = bytesPerParam(report.precision);
        e.weightsBytes = params * dtypeBytes;
        e.availableVramBytes = report.hardware.availableVramBytes;
        e.availableRamBytes = report.hardware.availableRamBytes;

        String m = method == null ? "" : method.toUpperCase(Locale.ROOT);
        int seq = Math.max(64, seqLen);
        int b = Math.max(1, batch);

        if (m.contains("QLORA") || m.contains("4BIT")) {
            e.weightsBytes = (long) (params * 0.30); // 4-bit + dequant constants, conservative
            e.adapterBytes = loraBytes(params, report, 16);
            e.optimizerBytes = e.adapterBytes * 2L;
            e.activationBytes = activationBytes(report, seq, b, gradAccum, true);
            e.strategy = "QLoRA";
            e.confidence = "LOW";
            e.note = "4-bit base and dequantization workspace are estimates; backend must verify bitsandbytes/sm_120.";
        } else if (m.contains("LORA")) {
            e.adapterBytes = loraBytes(params, report, 16);
            e.optimizerBytes = e.adapterBytes * 2L;
            e.activationBytes = activationBytes(report, seq, b, gradAccum, false);
            e.strategy = "LoRA";
            e.confidence = "MEDIUM";
            e.note = "Base weights in BF16; adapter/optimizer and checkpointing activations estimated.";
        } else {
            // Full fine-tuning: fp32 master weights + gradients + AdamW moments.
            e.weightsBytes = params * 4L;
            e.optimizerBytes = params * (4L + 8L); // gradients + m/v
            e.activationBytes = activationBytes(report, seq, b, gradAccum, false);
            e.strategy = "FULL_FINE_TUNE";
            e.confidence = "MEDIUM";
            e.note = "Full fine-tuning includes fp32 master weights, gradients and AdamW moments; not feasible on 16 GB for 6.7B.";
        }

        e.totalBytes = e.weightsBytes + e.adapterBytes + e.optimizerBytes + e.activationBytes;
        e.fitsVram = e.availableVramBytes > 0 && e.totalBytes <= e.availableVramBytes;
        e.fitsRam = e.availableRamBytes > 0 && e.totalBytes <= e.availableRamBytes;
        return e;
    }

    private static long loraBytes(long params, ModelCompatibilityReport report, int rank) {
        // Dense Llama approximation: adapter params are a small fraction of base params.
        // For 6.7B and rank 16 this is ~40M parameters (0.6%).
        long adapterParams = Math.max(1_000_000L, params / 160L);
        return adapterParams * 2L;
    }

    private static long activationBytes(ModelCompatibilityReport report, int seq, int batch, int accum, boolean quantized) {
        // Conservative per-token activation estimate using the actual hidden size/layers.
        int dModel = Math.max(512, report.hiddenSize > 0 ? report.hiddenSize : 4096);
        int layers = Math.max(1, report.numLayers > 0 ? report.numLayers : 32);
        long perToken = (long) dModel * layers * 4L * 2L; // forward+backward, fp32 scratch
        long bytes = (long) seq * Math.max(1, batch) * perToken;
        if (!quantized) bytes += (long) seq * Math.max(1, batch) * 512L * 1024L;
        return Math.min(bytes, 8L * 1024 * 1024 * 1024);
    }

    private static int bytesPerParam(String precision) {
        String p = precision == null ? "" : precision.toUpperCase(Locale.ROOT);
        if (p.contains("BF16") || p.contains("F16") || p.contains("FLOAT16")) return 2;
        if (p.contains("F32") || p.contains("FLOAT32")) return 4;
        return 2;
    }
}
