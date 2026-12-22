package eu.kalafatic.evolution.gpu.adapter;

/**
 * Explicit VRAM requirement breakdown for one training plan. Values cover
 * persistent device state, activation/intermediate scratch, runtime overhead,
 * checkpoint buffers, configured accounting reservation and the unavailable
 * reserve for concurrent ENR inference.
 */
public record GpuMemoryRequirements(
        long parametersBytes,
        long gradientsBytes,
        long optimizerStateBytes,
        long decayMaskBytes,
        long activationBytes,
        long runtimeOverheadBytes,
        long checkpointBytes,
        long enrReserveBytes,
        long safetyReserveBytes,
        long totalBytes) {

    public long persistentBytes() {
        return parametersBytes + gradientsBytes + optimizerStateBytes + decayMaskBytes;
    }

    /** GPU bytes actually required by the training working set, excluding accounting reserves. */
    public long requiredBytes() {
        return parametersBytes + gradientsBytes + optimizerStateBytes + decayMaskBytes
                + activationBytes + runtimeOverheadBytes + checkpointBytes;
    }

    /** Required working set plus configured safety/ENR headroom reserves. */
    public long totalWithReserves() {
        return requiredBytes() + enrReserveBytes + safetyReserveBytes;
    }

    public String breakdown() {
        return "parameters=" + parametersBytes
                + " gradients=" + gradientsBytes
                + " optimizer=" + optimizerStateBytes
                + " decayMask=" + decayMaskBytes
                + " activations=" + activationBytes
                + " runtimeOverhead=" + runtimeOverheadBytes
                + " checkpoint=" + checkpointBytes
                + " enrReserve=" + enrReserveBytes
                + " safetyReserve=" + safetyReserveBytes
                + " total=" + totalBytes;
    }
}
