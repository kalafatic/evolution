package eu.kalafatic.evolution.gpu.adapter;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Effective execution plan produced from actual hardware capabilities and live
 * available memory. It records selected devices/kernels/precision and any
 * explicit alternatives when a request does not fit.
 */
public final class GpuExecutionPlan {

    private final String adapterId;
    private final String backendName;
    private final GpuDeviceInfo device;
    private final GpuCapabilities capabilities;
    private final TrainingRequirements requirements;
    private final GpuMemoryInfo memoryInfo;
    private final GpuMemoryRequirements memoryRequirements;
    private final boolean fits;
    private final int effectiveMicroBatchSize;
    private final int effectiveGradientAccumulationSteps;
    private final int effectiveSequenceLength;
    private final String precisionPolicy;
    private final Map<GpuOperationKind, String> selectedKernels;
    private final List<String> warnings;
    private final List<String> alternatives;

    GpuExecutionPlan(String adapterId, String backendName, GpuDeviceInfo device,
                     GpuCapabilities capabilities, TrainingRequirements requirements,
                     GpuMemoryInfo memoryInfo, GpuMemoryRequirements memoryRequirements,
                     boolean fits, int effectiveMicroBatchSize,
                     int effectiveGradientAccumulationSteps, int effectiveSequenceLength,
                     String precisionPolicy, Map<GpuOperationKind, String> selectedKernels,
                     List<String> warnings, List<String> alternatives) {
        this.adapterId = adapterId;
        this.backendName = backendName;
        this.device = device;
        this.capabilities = capabilities;
        this.requirements = requirements;
        this.memoryInfo = memoryInfo;
        this.memoryRequirements = memoryRequirements;
        this.fits = fits;
        this.effectiveMicroBatchSize = effectiveMicroBatchSize;
        this.effectiveGradientAccumulationSteps = effectiveGradientAccumulationSteps;
        this.effectiveSequenceLength = effectiveSequenceLength;
        this.precisionPolicy = precisionPolicy;
        this.selectedKernels = selectedKernels == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(selectedKernels));
        this.warnings = warnings == null ? List.of() : List.copyOf(warnings);
        this.alternatives = alternatives == null ? List.of() : List.copyOf(alternatives);
    }

    public String adapterId() { return adapterId; }
    public String backendName() { return backendName; }
    public GpuDeviceInfo device() { return device; }
    public GpuCapabilities capabilities() { return capabilities; }
    public TrainingRequirements requirements() { return requirements; }
    public GpuMemoryInfo memoryInfo() { return memoryInfo; }
    public GpuMemoryRequirements memoryRequirements() { return memoryRequirements; }
    public boolean fits() { return fits; }
    public int effectiveMicroBatchSize() { return effectiveMicroBatchSize; }
    public int effectiveGradientAccumulationSteps() { return effectiveGradientAccumulationSteps; }
    public int effectiveSequenceLength() { return effectiveSequenceLength; }
    public String precisionPolicy() { return precisionPolicy; }
    public Map<GpuOperationKind, String> selectedKernels() { return selectedKernels; }
    public List<String> warnings() { return warnings; }
    public List<String> alternatives() { return alternatives; }

    public String diagnosticSummary() {
        return "adapter=" + adapterId + " backend=" + backendName
                + " device=" + (device == null ? "none" : device.deviceModel())
                + " cc=" + (device == null ? "unknown" : device.computeCapability())
                + " profile=" + (capabilities == null ? "unknown" : capabilities.profileName())
                + " fits=" + fits
                + " microBatch=" + effectiveMicroBatchSize
                + " accumulation=" + effectiveGradientAccumulationSteps
                + " seqLen=" + effectiveSequenceLength
                + " precision=" + precisionPolicy
                + " memory={" + (memoryRequirements == null ? "none" : memoryRequirements.breakdown()) + "}"
                + " kernels=" + selectedKernels
                + (warnings.isEmpty() ? "" : " warnings=" + warnings)
                + (alternatives.isEmpty() ? "" : " alternatives=" + alternatives);
    }
}
