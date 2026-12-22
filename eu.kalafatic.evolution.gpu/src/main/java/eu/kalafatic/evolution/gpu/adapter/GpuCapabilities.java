package eu.kalafatic.evolution.gpu.adapter;

import ai.enr.compute.cuda.GpuProfile;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Capability snapshot exposed by a hardware adapter. Hardware, driver/toolkit
 * support, numeric formats, kernel features and execution capabilities are
 * kept distinct so callers never infer an operation from the model name.
 *
 * <p>The CUDA capability values are populated from ENR's verified driver-only
 * detector ({@code ai.enr.compute.cuda.GpuDetector}); the training-specific
 * format/feature view is derived from those verified attributes.</p>
 */
public final class GpuCapabilities {

    private final boolean hardwareSupported;
    private final boolean toolkitSupported;
    private final String driverReason;
    private final String toolkitReason;
    private final String computeCapability;
    private final String architectureGeneration;
    private final String architectureFamily;
    private final String profileName;
    private final long totalMemoryBytes;
    private final int smCount;
    private final int warpSize;
    private final int maxThreadsPerBlock;
    private final int maxThreadsPerMultiProcessor;
    private final int maxBlocksPerMultiProcessor;
    private final int maxSharedMemoryPerBlock;
    private final int maxSharedMemoryPerBlockOptin;
    private final int maxSharedMemoryPerMultiProcessor;
    private final int maxRegistersPerBlock;
    private final int maxRegistersPerMultiProcessor;
    private final int l2CacheSizeBytes;
    private final int driverCudaVersion;
    private final int asyncEngineCount;
    private final boolean fp16;
    private final boolean bf16;
    private final boolean fp16TensorCores;
    private final boolean int8TensorCores;
    private final boolean dp4a;
    private final boolean cudaGraphs;
    private final boolean tensorCores;
    private final Set<String> supportedNumericFormats;
    private final Set<String> supportedKernelFeatures;
    private final Set<String> executionCapabilities;
    private final ai.enr.compute.cuda.GpuCapabilities sourceCapabilities;

    private GpuCapabilities(ai.enr.compute.cuda.GpuCapabilities source) {
        this.sourceCapabilities = source;
        this.hardwareSupported = source.available();
        this.toolkitSupported = source.toolkitSupported();
        this.driverReason = source.hardwareReason();
        this.toolkitReason = source.toolkitReason();
        this.computeCapability = source.computeCapabilityMajor() + "."
                + source.computeCapabilityMinor();
        GpuProfile profile = source.profile();
        this.profileName = profile.name();
        this.architectureGeneration = profile.family();
        this.architectureFamily = source.available() ? source.family() : "unknown";
        this.totalMemoryBytes = source.totalMemoryBytes();
        this.smCount = source.smCount();
        this.warpSize = source.warpSize();
        this.maxThreadsPerBlock = source.maxThreadsPerBlock();
        this.maxThreadsPerMultiProcessor = source.maxThreadsPerMultiProcessor();
        this.maxBlocksPerMultiProcessor = source.maxBlocksPerMultiProcessor();
        this.maxSharedMemoryPerBlock = source.maxSharedMemoryPerBlock();
        this.maxSharedMemoryPerBlockOptin = source.maxSharedMemoryPerBlockOptin();
        this.maxSharedMemoryPerMultiProcessor = source.maxSharedMemoryPerMultiProcessor();
        this.maxRegistersPerBlock = source.maxRegistersPerBlock();
        this.maxRegistersPerMultiProcessor = source.maxRegistersPerMultiProcessor();
        this.l2CacheSizeBytes = source.l2CacheSizeBytes();
        this.driverCudaVersion = source.driverCudaVersion();
        this.asyncEngineCount = source.asyncEngineCount();
        this.fp16 = source.supportsFp16();
        this.bf16 = source.supportsBf16();
        this.fp16TensorCores = source.supportsFp16TensorCores();
        this.int8TensorCores = source.supportsInt8TensorCores();
        this.dp4a = source.supportsDp4a();
        this.cudaGraphs = source.supportsCudaGraphs();
        this.tensorCores = source.supportsTensorCores();

        Set<String> formats = new LinkedHashSet<>();
        formats.add("FP32");
        if (fp16) formats.add("FP16");
        if (bf16) formats.add("BF16");
        if (int8TensorCores) formats.add("INT8");
        this.supportedNumericFormats = Collections.unmodifiableSet(formats);

        Set<String> features = new LinkedHashSet<>();
        features.add("FP32_FMA");
        if (fp16) features.add("FP16_STORAGE");
        if (bf16) features.add("BF16_STORAGE");
        if (tensorCores) features.add("TENSOR_CORES");
        if (fp16TensorCores) features.add("FP16_TENSOR_CORES");
        if (int8TensorCores) features.add("INT8_TENSOR_CORES");
        if (dp4a) features.add("DP4A");
        if (cudaGraphs) features.add("CUDA_GRAPHS");
        if (source.maxSharedMemoryPerBlockOptin() > source.maxSharedMemoryPerBlock()) {
            features.add("OPTIN_SHARED_MEMORY");
        }
        this.supportedKernelFeatures = Collections.unmodifiableSet(features);

        Set<String> execution = new LinkedHashSet<>();
        execution.add("TRAINING_FORWARD");
        execution.add("TRAINING_BACKWARD");
        execution.add("GRADIENT_ACCUMULATION");
        execution.add("OPTIMIZER_UPDATE");
        if (fp16) execution.add("FP16");
        if (bf16) execution.add("BF16");
        if (tensorCores) execution.add("TENSOR_CORE_ACCELERATION");
        if (cudaGraphs) execution.add("CUDA_GRAPH_REPLAY");
        this.executionCapabilities = Collections.unmodifiableSet(execution);
    }

    public static GpuCapabilities from(ai.enr.compute.cuda.GpuCapabilities source) {
        return new GpuCapabilities(source == null
                ? ai.enr.compute.cuda.GpuCapabilities.unavailable("no capability snapshot")
                : source);
    }

    public static GpuCapabilities unavailable(String reason) {
        return new GpuCapabilities(ai.enr.compute.cuda.GpuCapabilities.unavailable(reason));
    }

    public boolean hardwareSupported() { return hardwareSupported; }
    public boolean toolkitSupported() { return toolkitSupported; }
    public boolean driverRuntimeSupported() { return hardwareSupported && toolkitSupported; }
    public String driverReason() { return driverReason == null ? "" : driverReason; }
    public String toolkitReason() { return toolkitReason == null ? "" : toolkitReason; }
    public String computeCapability() { return computeCapability; }
    public String architectureGeneration() { return architectureGeneration; }
    public String architectureFamily() { return architectureFamily; }
    public String profileName() { return profileName; }
    public long totalMemoryBytes() { return totalMemoryBytes; }
    public int smCount() { return smCount; }
    public int warpSize() { return warpSize; }
    public int maxThreadsPerBlock() { return maxThreadsPerBlock; }
    public int maxThreadsPerMultiProcessor() { return maxThreadsPerMultiProcessor; }
    public int maxBlocksPerMultiProcessor() { return maxBlocksPerMultiProcessor; }
    public int maxSharedMemoryPerBlock() { return maxSharedMemoryPerBlock; }
    public int maxSharedMemoryPerBlockOptin() { return maxSharedMemoryPerBlockOptin; }
    public int maxSharedMemoryPerMultiProcessor() { return maxSharedMemoryPerMultiProcessor; }
    public int maxRegistersPerBlock() { return maxRegistersPerBlock; }
    public int maxRegistersPerMultiProcessor() { return maxRegistersPerMultiProcessor; }
    public int l2CacheSizeBytes() { return l2CacheSizeBytes; }
    public int driverCudaVersion() { return driverCudaVersion; }
    public int asyncEngineCount() { return asyncEngineCount; }
    public boolean supportsFp16() { return fp16; }
    public boolean supportsBf16() { return bf16; }
    public boolean supportsFp16TensorCores() { return fp16TensorCores; }
    public boolean supportsInt8TensorCores() { return int8TensorCores; }
    public boolean supportsDp4a() { return dp4a; }
    public boolean supportsCudaGraphs() { return cudaGraphs; }
    public boolean supportsTensorCores() { return tensorCores; }
    public Set<String> supportedNumericFormats() { return supportedNumericFormats; }
    public Set<String> supportedKernelFeatures() { return supportedKernelFeatures; }
    public Set<String> executionCapabilities() { return executionCapabilities; }
    public ai.enr.compute.cuda.GpuCapabilities sourceCapabilities() { return sourceCapabilities; }

    public String driverVersionString() {
        return driverCudaVersion > 0
                ? (driverCudaVersion / 1000) + "." + ((driverCudaVersion % 1000) / 10)
                : "unknown";
    }

    public String diagnosticSummary() {
        return "hardware=" + hardwareSupported + " toolkit=" + toolkitSupported
                + " cc=" + computeCapability + " profile=" + profileName
                + " formats=" + supportedNumericFormats + " features=" + supportedKernelFeatures
                + " driverCUDA=" + driverVersionString()
                + (toolkitReason.isBlank() ? "" : " toolkitReason=" + toolkitReason)
                + (driverReason.isBlank() ? "" : " hardwareReason=" + driverReason);
    }
}
