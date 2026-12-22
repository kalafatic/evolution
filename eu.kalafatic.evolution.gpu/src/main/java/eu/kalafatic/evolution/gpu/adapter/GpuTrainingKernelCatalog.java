package eu.kalafatic.evolution.gpu.adapter;

import ai.enr.compute.cuda.ExecutionMode;
import ai.enr.compute.cuda.GpuCapabilities;
import ai.enr.compute.cuda.GpuProfile;
import ai.enr.compute.cuda.KernelDescriptor;
import ai.enr.compute.cuda.KernelOp;
import ai.enr.compute.cuda.KernelQuery;
import ai.enr.compute.cuda.KernelRegistry;
import ai.enr.compute.cuda.KernelSelection;
import ai.enr.compute.cuda.KernelTier;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Declarative Forge training kernel catalog registered with ENR's existing
 * capability-driven {@link KernelRegistry}. Each entry names a real kernel in
 * the existing NVRTC-compiled {@code GpuTrainingEngine} source (plus the
 * optional Blackwell/Ray-Tracing-architecture-tuned GEMM specialization) and
 * records its capability requirements. Kernel selection uses the existing ENR
 * fallback hierarchy; no silent CPU substitution is performed here.
 */
public final class GpuTrainingKernelCatalog {

    public static final String MODULE_RESOURCE = "nvrtc:evo_transformer";

    private static final List<KernelDescriptor> DESCRIPTORS = buildDescriptors();
    private static final KernelRegistry REGISTRY = new KernelRegistry(DESCRIPTORS);

    private GpuTrainingKernelCatalog() {
    }

    public static KernelRegistry registry() {
        return REGISTRY;
    }

    public static List<KernelDescriptor> descriptors() {
        return DESCRIPTORS;
    }

    /**
     * Plans training kernels for the supplied capability snapshot. Every
     * operation kind in the training contract is resolved explicitly; a
     * missing kernel yields an explicit fallback selection/reason.
     */
    public static Map<GpuOperationKind, KernelSelection> plan(GpuCapabilities capabilities,
                                                               boolean runtimeReady) {
        Map<GpuOperationKind, KernelSelection> plan = new EnumMap<>(GpuOperationKind.class);
        for (Map.Entry<GpuOperationKind, KernelOp> entry : opMap().entrySet()) {
            KernelQuery query = KernelQuery.builder(entry.getValue())
                    .inDim(128).outDim(128).seqLen(1)
                    .mode(ExecutionMode.GENERIC).build();
            plan.put(entry.getKey(), REGISTRY.select(capabilities, query,
                    d -> d.moduleResource() == null || !MODULE_RESOURCE.equals(d.moduleResource())
                            || runtimeReady));
        }
        return Collections.unmodifiableMap(plan);
    }

    public static Map<GpuOperationKind, String> selectedKernelNames(
            Map<GpuOperationKind, KernelSelection> plan) {
        Map<GpuOperationKind, String> names = new EnumMap<>(GpuOperationKind.class);
        for (Map.Entry<GpuOperationKind, KernelSelection> e : plan.entrySet()) {
            KernelSelection s = e.getValue();
            names.put(e.getKey(), s.available() ? s.kernel().functionName()
                    : "UNAVAILABLE(" + s.reason() + ")");
        }
        return Collections.unmodifiableMap(names);
    }

    public static Map<KernelOp, KernelDescriptor> descriptorsByOp(KernelOp op) {
        Map<KernelOp, KernelDescriptor> out = new LinkedHashMap<>();
        for (KernelDescriptor d : DESCRIPTORS) {
            out.putIfAbsent(d.op(), d);
        }
        return out;
    }

    public static Map<GpuOperationKind, KernelOp> opMap() {
        Map<GpuOperationKind, KernelOp> m = new EnumMap<>(GpuOperationKind.class);
        m.put(GpuOperationKind.MATRIX_MULTIPLY, KernelOp.TRAINING_MATMUL);
        m.put(GpuOperationKind.LINEAR_LAYER, KernelOp.TRAINING_MATMUL);
        m.put(GpuOperationKind.EMBEDDING_LOOKUP, KernelOp.TRAINING_EMBEDDING_FWD);
        m.put(GpuOperationKind.EMBEDDING_GRADIENT, KernelOp.TRAINING_EMBEDDING_BWD);
        m.put(GpuOperationKind.ATTENTION_FORWARD, KernelOp.TRAINING_ATTENTION_FWD);
        m.put(GpuOperationKind.ATTENTION_BACKWARD, KernelOp.TRAINING_ATTENTION_BWD);
        m.put(GpuOperationKind.FEED_FORWARD_FORWARD, KernelOp.TRAINING_FFN_FWD);
        m.put(GpuOperationKind.FEED_FORWARD_BACKWARD, KernelOp.TRAINING_FFN_BWD);
        m.put(GpuOperationKind.LAYER_NORMALIZATION, KernelOp.TRAINING_LAYERNORM_FWD);
        m.put(GpuOperationKind.RMS_NORMALIZATION, KernelOp.TRAINING_RMSNORM_FWD);
        m.put(GpuOperationKind.ACTIVATION, KernelOp.TRAINING_ACTIVATION);
        m.put(GpuOperationKind.RESIDUAL, KernelOp.TRAINING_RESIDUAL);
        m.put(GpuOperationKind.LOSS, KernelOp.TRAINING_LOSS);
        m.put(GpuOperationKind.GRADIENT_ACCUMULATION, KernelOp.TRAINING_GRAD_ACCUM);
        m.put(GpuOperationKind.GRADIENT_CLIPPING, KernelOp.TRAINING_GRAD_CLIP);
        m.put(GpuOperationKind.OPTIMIZER_UPDATE, KernelOp.TRAINING_OPTIMIZER);
        m.put(GpuOperationKind.WEIGHT_UPDATE, KernelOp.TRAINING_OPTIMIZER);
        m.put(GpuOperationKind.TENSOR_CONVERSION, KernelOp.TRAINING_TENSOR_CONVERT);
        m.put(GpuOperationKind.MEMORY_TRANSFER, KernelOp.TRAINING_MEMORY_TRANSFER);
        m.put(GpuOperationKind.FORWARD_PASS, KernelOp.TRAINING_MATMUL);
        m.put(GpuOperationKind.BACKWARD_PASS, KernelOp.TRAINING_BACKWARD);
        m.put(GpuOperationKind.TRAINING_STEP, KernelOp.TRAINING_OPTIMIZER);
        return Collections.unmodifiableMap(m);
    }

    private static KernelDescriptor generic(String id, KernelOp op, String function, int priority) {
        return KernelDescriptor.builder(id, op, KernelTier.GENERIC_CUDA,
                        MODULE_RESOURCE, function)
                .minComputeCapability(7, 0)
                .modes(ExecutionMode.GENERIC)
                .priority(priority)
                .build();
    }

    private static List<KernelDescriptor> buildDescriptors() {
        List<KernelDescriptor> ds = new ArrayList<>();
        // Exact Blackwell SM120 specialization for the dominant FP32 training GEMM.
        ds.add(KernelDescriptor.builder("training.gemm.sm120_tiled32", KernelOp.TRAINING_MATMUL,
                        KernelTier.EXACT_ARCH, MODULE_RESOURCE, "gemm_tiled32")
                .targetProfile(GpuProfile.BLACKWELL_SM120)
                .minComputeCapability(12, 0)
                .modes(ExecutionMode.GENERIC)
                .priority(100)
                .build());
        ds.add(generic("training.gemm.generic", KernelOp.TRAINING_MATMUL, "gemm", 10));
        ds.add(generic("training.embed.fwd", KernelOp.TRAINING_EMBEDDING_FWD, "embed_fwd", 10));
        ds.add(generic("training.embed.bwd", KernelOp.TRAINING_EMBEDDING_BWD, "embed_bwd", 10));
        ds.add(generic("training.attention.fwd", KernelOp.TRAINING_ATTENTION_FWD, "attn_fwd", 10));
        ds.add(generic("training.attention.bwd.dq", KernelOp.TRAINING_ATTENTION_BWD, "attn_bwd_dq", 10));
        ds.add(generic("training.attention.bwd.dk", KernelOp.TRAINING_ATTENTION_BWD, "attn_bwd_dk", 10));
        ds.add(generic("training.attention.bwd.dv", KernelOp.TRAINING_ATTENTION_BWD, "attn_bwd_dv", 9));
        ds.add(generic("training.ffn.fwd", KernelOp.TRAINING_FFN_FWD, "swiglu_fwd", 10));
        ds.add(generic("training.ffn.bwd", KernelOp.TRAINING_FFN_BWD, "swiglu_bwd", 10));
        ds.add(generic("training.rmsnorm.fwd", KernelOp.TRAINING_RMSNORM_FWD, "rmsnorm_fwd", 10));
        ds.add(generic("training.rmsnorm.bwd", KernelOp.TRAINING_RMSNORM_BWD, "rmsnorm_bwd", 10));
        ds.add(generic("training.layernorm.fwd", KernelOp.TRAINING_LAYERNORM_FWD, "layernorm_fwd", 10));
        ds.add(generic("training.layernorm.bwd", KernelOp.TRAINING_LAYERNORM_BWD, "layernorm_bwd", 10));
        ds.add(generic("training.activation.swiglu", KernelOp.TRAINING_ACTIVATION, "swiglu_fwd", 10));
        ds.add(generic("training.residual.add", KernelOp.TRAINING_RESIDUAL, "addv", 10));
        ds.add(generic("training.loss.softmax_ce", KernelOp.TRAINING_LOSS, "softmax_ce", 10));
        ds.add(generic("training.grad.accumulate", KernelOp.TRAINING_GRAD_ACCUM, "add_into", 10));
        ds.add(generic("training.grad.norm", KernelOp.TRAINING_GRAD_CLIP, "grad_norm_sq", 10));
        ds.add(generic("training.optimizer.adamw", KernelOp.TRAINING_OPTIMIZER, "adamw", 10));
        ds.add(generic("training.tensor.convert", KernelOp.TRAINING_TENSOR_CONVERT, "copy_f32", 10));
        ds.add(KernelDescriptor.builder("training.memory.transfer", KernelOp.TRAINING_MEMORY_TRANSFER,
                        KernelTier.GENERIC_CUDA, "cuda-runtime", "host_device_memcpy")
                .minComputeCapability(7, 0)
                .modes(ExecutionMode.GENERIC)
                .priority(10)
                .build());
        ds.add(generic("training.backward.pipeline", KernelOp.TRAINING_BACKWARD, "gemm", 10));
        return ds;
    }
}
