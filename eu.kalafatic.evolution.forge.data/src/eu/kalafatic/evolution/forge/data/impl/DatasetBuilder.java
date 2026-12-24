package eu.kalafatic.evolution.forge.data.impl;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import java.util.ArrayList;
import java.util.List;

public class DatasetBuilder {
    public static class Sample {
        public List<Integer> input;
        public Integer target;

        public Sample(List<Integer> input, Integer target) {
            this.input = input;
            this.target = target;
        }
    }

    public List<Sample> buildSlidingWindow(List<Integer> tokens, int windowSize, int stride) {
        return buildSlidingWindow(tokens, windowSize, stride, Integer.MAX_VALUE);
    }

    public List<Sample> buildSlidingWindow(List<Integer> tokens, int windowSize, int stride, int maxSamples) {
        List<Sample> samples = new ArrayList<>();
        if (tokens == null || tokens.size() <= windowSize) {
            return samples;
        }
        for (int i = 0; i < tokens.size() - windowSize; i += stride) {
            if (samples.size() >= maxSamples) {
                break;
            }
            List<Integer> input = new ArrayList<>(tokens.subList(i, i + windowSize));
            Integer target = tokens.get(i + windowSize);
            samples.add(new Sample(input, target));
        }
        return samples;
    }

    public List<eu.kalafatic.evolution.forge.data.api.TrainingSample> buildTrainingSamples(List<NormalizedSample> normSamples, SimpleBPETokenizer tokenizer, int maxSeqLen) {
        return buildTrainingSamples(normSamples, tokenizer, maxSeqLen, Integer.MAX_VALUE);
    }

    public List<eu.kalafatic.evolution.forge.data.api.TrainingSample> buildTrainingSamples(List<NormalizedSample> normSamples, SimpleBPETokenizer tokenizer, int maxSeqLen, int maxSamples) {
        List<eu.kalafatic.evolution.forge.data.api.TrainingSample> trainingSamples = new ArrayList<>();
        if (normSamples == null || normSamples.isEmpty() || tokenizer == null || maxSamples <= 0) {
            return trainingSamples;
        }

        // If normSamples exceeds maxSamples, sample with uniform striding to ensure deterministic and representative coverage
        List<NormalizedSample> targetNormSamples = normSamples;
        if (normSamples.size() > maxSamples && maxSamples > 0) {
            targetNormSamples = new ArrayList<>(maxSamples);
            double stride = (double) normSamples.size() / maxSamples;
            for (int i = 0; i < maxSamples; i++) {
                int idx = (int) (i * stride);
                if (idx < normSamples.size()) {
                    targetNormSamples.add(normSamples.get(idx));
                }
            }
        }

        int eosTokenId = tokenizer.getEosTokenId();

        for (NormalizedSample norm : targetNormSamples) {
            if (norm == null) continue;

            if (norm.getType() == eu.kalafatic.evolution.forge.data.api.TrainingSampleType.INSTRUCTION && norm.getInstruction() != null) {
                String promptStr = "### Instruction:\n" + norm.getInstruction().trim() + "\n\n### Response:\n";
                String respStr = (norm.getResponse() != null ? norm.getResponse().trim() : "") + "\n";

                int[] promptTokens = tokenizer.encodeToIntArray(promptStr);
                int[] respTokens = tokenizer.encodeToIntArray(respStr);

                if (promptTokens.length == 0 || respTokens.length == 0) continue;

                int promptLen = promptTokens.length;
                int fullLen = promptLen + respTokens.length + 1;
                int[] fullTokens = new int[fullLen];
                System.arraycopy(promptTokens, 0, fullTokens, 0, promptLen);
                System.arraycopy(respTokens, 0, fullTokens, promptLen, respTokens.length);
                fullTokens[fullLen - 1] = eosTokenId;

                int seqLen = Math.min(fullLen, maxSeqLen);
                int[] inputIds = new int[seqLen];
                int[] labels = new int[seqLen];
                boolean[] lossMask = new boolean[seqLen];
                float[] attMask = new float[seqLen];

                for (int i = 0; i < seqLen; i++) {
                    inputIds[i] = fullTokens[i];
                    labels[i] = (i + 1 < fullLen) ? fullTokens[i + 1] : eosTokenId;
                    // Mask prompt tokens so loss is computed ONLY on response tokens.
                    // labels are next-token shifted: position (promptLen - 1) — the last
                    // prompt token — predicts the FIRST response token, so it must be
                    // included in the loss; otherwise the model is never trained to
                    // start the response (and collapses to emitting EOS immediately).
                    // The terminal EOS-input position has no real next token and is
                    // excluded from supervision (matches StreamingTrainingData).
                    lossMask[i] = (i >= promptLen - 1 && i < fullLen - 1);
                    attMask[i] = 1.0f;
                }
                trainingSamples.add(new eu.kalafatic.evolution.forge.data.api.TrainingSample(inputIds, labels, lossMask, attMask));

            } else {
                // Continuous text or other sample types
                String fullText = norm.toFullText();
                if (fullText == null || fullText.trim().isEmpty()) continue;

                int[] baseTokens = tokenizer.encodeToIntArray(fullText);
                if (baseTokens.length == 0) continue;
                int[] tokens = java.util.Arrays.copyOf(baseTokens, baseTokens.length + 1);
                tokens[tokens.length - 1] = eosTokenId;

                if (tokens.length <= maxSeqLen) {
                    int seqLen = tokens.length;
                    int[] inputIds = new int[seqLen];
                    int[] labels = new int[seqLen];
                    boolean[] lossMask = new boolean[seqLen];
                    float[] attMask = new float[seqLen];

                    for (int i = 0; i < seqLen; i++) {
                        inputIds[i] = tokens[i];
                        labels[i] = (i + 1 < seqLen) ? tokens[i + 1] : eosTokenId;
                        // The terminal EOS-input position has no following token; mask it
                        // consistently with StreamingTrainingData.
                        lossMask[i] = i < seqLen - 1;
                        attMask[i] = 1.0f;
                    }
                    trainingSamples.add(new eu.kalafatic.evolution.forge.data.api.TrainingSample(inputIds, labels, lossMask, attMask));
                } else {
                    int stride = Math.max(1, maxSeqLen / 2);
                    for (int i = 0; i < tokens.length - 1; i += stride) {
                        int end = Math.min(i + maxSeqLen, tokens.length);
                        int seqLen = end - i;
                        if (seqLen < 2) break;

                        int[] inputIds = new int[seqLen];
                        int[] labels = new int[seqLen];
                        boolean[] lossMask = new boolean[seqLen];
                        float[] attMask = new float[seqLen];

                        for (int j = 0; j < seqLen; j++) {
                            inputIds[j] = tokens[i + j];
                            labels[j] = (i + j + 1 < tokens.length) ? tokens[i + j + 1] : eosTokenId;
                            // Only the document-final EOS-input position lacks a real next token.
                            lossMask[j] = (i + j) < tokens.length - 1;
                            attMask[j] = 1.0f;
                        }
                        trainingSamples.add(new eu.kalafatic.evolution.forge.data.api.TrainingSample(inputIds, labels, lossMask, attMask));
                        if (end == tokens.length) break;
                    }
                }
            }
        }
        return trainingSamples;
    }
}
