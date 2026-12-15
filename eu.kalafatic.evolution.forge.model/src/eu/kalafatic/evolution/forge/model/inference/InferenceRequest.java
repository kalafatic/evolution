package eu.kalafatic.evolution.forge.model.inference;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class InferenceRequest {
    private final String prompt;
    private final int[] inputIds;
    private final int maxTokens;
    private final float temperature;
    private final float topP;
    private final int topK;
    private final float repeatPenalty;
    private final float frequencyPenalty;
    private final float presencePenalty;
    private final Set<Integer> stopTokenIds;
    private final java.util.concurrent.atomic.AtomicBoolean cancellationFlag;
    /** Optional RNG seed for reproducible sampling; {@code null} keeps the default RNG. */
    private final Long seed;
    /** Optional wall-clock budget for generation in milliseconds; 0 disables the timeout. */
    private final long timeoutMs;

    private InferenceRequest(Builder builder) {
        this.prompt = builder.prompt;
        this.inputIds = builder.inputIds != null ? builder.inputIds.clone() : new int[0];
        this.maxTokens = builder.maxTokens;
        this.temperature = builder.temperature;
        this.topP = builder.topP;
        this.topK = builder.topK;
        this.repeatPenalty = builder.repeatPenalty;
        this.frequencyPenalty = builder.frequencyPenalty;
        this.presencePenalty = builder.presencePenalty;
        this.stopTokenIds = Collections.unmodifiableSet(new HashSet<>(builder.stopTokenIds));
        this.cancellationFlag = builder.cancellationFlag != null ? builder.cancellationFlag : new java.util.concurrent.atomic.AtomicBoolean(false);
        this.seed = builder.seed;
        this.timeoutMs = Math.max(0L, builder.timeoutMs);
    }

    public String getPrompt() {
        return prompt;
    }

    public int[] getInputIds() {
        return inputIds.clone();
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public float getTemperature() {
        return temperature;
    }

    public float getTopP() {
        return topP;
    }

    public int getTopK() {
        return topK;
    }

    public float getRepeatPenalty() {
        return repeatPenalty;
    }

    public float getFrequencyPenalty() {
        return frequencyPenalty;
    }

    public float getPresencePenalty() {
        return presencePenalty;
    }

    public Set<Integer> getStopTokenIds() {
        return stopTokenIds;
    }

    /**
     * Shared cancellation flag: the generation loop stops promptly when this
     * flag is set (and also honors thread interruption).
     */
    public java.util.concurrent.atomic.AtomicBoolean getCancellationFlag() {
        return cancellationFlag;
    }

    public boolean isCancellationRequested() {
        return cancellationFlag.get();
    }

    /** Optional sampling seed; {@code null} means nondeterministic sampling. */
    public Long getSeed() {
        return seed;
    }

    /** Generation wall-clock budget in milliseconds; 0 disables it. */
    public long getTimeoutMs() {
        return timeoutMs;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private String prompt = "";
        private int[] inputIds = new int[0];
        private int maxTokens = 64;
        private float temperature = 0.0f; // Deterministic default
        private float topP = 0.9f;
        private int topK = 40;
        private float repeatPenalty = 1.1f;
        private float frequencyPenalty = 0.0f;
        private float presencePenalty = 0.0f;
        private Set<Integer> stopTokenIds = new HashSet<>();
        private java.util.concurrent.atomic.AtomicBoolean cancellationFlag;
        private Long seed;
        private long timeoutMs = 0L;

        public Builder prompt(String prompt) {
            this.prompt = prompt != null ? prompt : "";
            return this;
        }

        public Builder inputIds(int[] inputIds) {
            this.inputIds = inputIds != null ? inputIds : new int[0];
            return this;
        }

        /** Fixed sampling seed for reproducible sampled generation. */
        public Builder seed(long seed) {
            this.seed = seed;
            return this;
        }

        /** Wall-clock generation budget in milliseconds; 0 disables it. */
        public Builder timeoutMs(long timeoutMs) {
            this.timeoutMs = timeoutMs;
            return this;
        }

        public Builder maxTokens(int maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public Builder temperature(float temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder topP(float topP) {
            this.topP = topP;
            return this;
        }

        public Builder topK(int topK) {
            this.topK = topK;
            return this;
        }

        public Builder repeatPenalty(float repeatPenalty) {
            this.repeatPenalty = repeatPenalty;
            return this;
        }

        public Builder frequencyPenalty(float frequencyPenalty) {
            this.frequencyPenalty = frequencyPenalty;
            return this;
        }

        public Builder presencePenalty(float presencePenalty) {
            this.presencePenalty = presencePenalty;
            return this;
        }

        public Builder addStopTokenId(int tokenId) {
            this.stopTokenIds.add(tokenId);
            return this;
        }

        public Builder stopTokenIds(Set<Integer> stopTokenIds) {
            if (stopTokenIds != null) {
                this.stopTokenIds.addAll(stopTokenIds);
            }
            return this;
        }

        public Builder cancellationFlag(java.util.concurrent.atomic.AtomicBoolean flag) {
            this.cancellationFlag = flag;
            return this;
        }

        public InferenceRequest build() {
            return new InferenceRequest(this);
        }
    }
}
