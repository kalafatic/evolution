package eu.kalafatic.evolution.forge.model.inference;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.math.core.SimpleTensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.model.llm.ModelParameters;
import eu.kalafatic.evolution.forge.model.llm.ModelSnapshot;
import eu.kalafatic.evolution.forge.tokenizer.api.Tokenizer;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Single-class complete Native Inference Engine for EVO LLMs.
 * Direct, zero-dependency native JVM runtime operating directly on canonical EvoLlmModel, ModelSnapshot, or *.evo file paths.
 */
public class ReferenceEvoInferenceEngine implements EvoInferenceEngine {

    public interface TokenStreamListener {
        void onTokenGenerated(int tokenId, String tokenText);
    }

    @Override
    public void validateModel(EvoLlmModel model) {
        EvoModelValidator.validate(model);
    }

    @Override
    public Tensor forward(EvoLlmModel model, int[] inputIds) {
        validateModel(model);
        if (inputIds == null || inputIds.length == 0) {
            throw new IllegalArgumentException("Input token IDs cannot be null or empty");
        }
        return model.forward(inputIds);
    }

    public Tensor forwardSnapshotLast(ModelSnapshot snapshot, int[] inputIds) {
        EvoModelValidator.validateSnapshot(snapshot);
        if (inputIds == null || inputIds.length == 0) {
            throw new IllegalArgumentException("Input token IDs cannot be null or empty");
        }

        EvoLlmModel model = new EvoLlmModel(snapshot.getArchitecture());
        ModelParameters snapParams = snapshot.getParameters();
        ModelParameters modelParams = model.getModelParameters();
        for (String name : snapParams.names()) {
            Tensor src = snapParams.get(name);
            Tensor dst = modelParams.get(name);
            if (src != null && dst != null) {
                System.arraycopy(src.getData(), 0, dst.getData(), 0, src.getData().length);
            }
        }
        if (snapshot.getVocabulary() != null) {
            model.getIdToToken().putAll(snapshot.getVocabulary());
        }
        return model.forwardLast(inputIds);
    }

    @Override
    public Tensor forwardSnapshot(ModelSnapshot snapshot, int[] inputIds) {
        EvoModelValidator.validateSnapshot(snapshot);
        if (inputIds == null || inputIds.length == 0) {
            throw new IllegalArgumentException("Input token IDs cannot be null or empty");
        }

        EvoLlmModel model = new EvoLlmModel(snapshot.getArchitecture());
        ModelParameters snapParams = snapshot.getParameters();
        ModelParameters modelParams = model.getModelParameters();
        for (String name : snapParams.names()) {
            Tensor src = snapParams.get(name);
            Tensor dst = modelParams.get(name);
            if (src != null && dst != null) {
                System.arraycopy(src.getData(), 0, dst.getData(), 0, src.getData().length);
            }
        }
        if (snapshot.getVocabulary() != null) {
            model.getIdToToken().putAll(snapshot.getVocabulary());
        }
        return model.forward(inputIds);
    }

    public InferenceResult generateFromEvoFile(Path evoPath, InferenceRequest request) throws IOException {
        EvoModelArtifact artifact = EvoModelArtifact.load(evoPath);
        return generateFromArtifact(artifact, request, null);
    }

    public InferenceResult generateFromArtifact(EvoModelArtifact artifact, InferenceRequest request, TokenStreamListener streamListener) {
        if (artifact == null) {
            throw new IllegalArgumentException("EvoModelArtifact cannot be null");
        }
        EvoLlmModel model = artifact.createModel();

        eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer artifactTokenizer = new eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer();
        Map<String, Integer> vocab = artifact.getTokenizerVocab();
        if (vocab != null && !vocab.isEmpty()) {
            artifactTokenizer.setVocabulary(vocab);
        } else if (artifact.getIdToToken() != null && !artifact.getIdToToken().isEmpty()) {
            Map<String, Integer> revVocab = new java.util.LinkedHashMap<>();
            for (Map.Entry<Integer, String> entry : artifact.getIdToToken().entrySet()) {
                revVocab.put(entry.getValue(), entry.getKey());
            }
            artifactTokenizer.setVocabulary(revVocab);
        }

        return generateWithListener(model, request, artifactTokenizer, streamListener);
    }

    @Override
    public InferenceResult generate(EvoLlmModel model, InferenceRequest request, Tokenizer tokenizer) {
        return generateWithListener(model, request, tokenizer, null);
    }

    private int sampleNextTokenWithVocabulary(Tensor logits, List<Integer> tokenHistory, InferenceRequest request, Random rng, Map<Integer, String> idToToken, Set<Integer> forbiddenTokenIds) {
        float[] data = logits.getData();
        int seqLen = (int) logits.getShape()[0];
        int vocabSize = (int) logits.getShape()[1];
        int offset = (seqLen - 1) * vocabSize;

        float[] rawLogits = new float[vocabSize];
        System.arraycopy(data, offset, rawLogits, 0, vocabSize);

        return sampleNextTokenFromLogits(rawLogits, vocabSize, tokenHistory, request, rng, forbiddenTokenIds);
    }

    @Override
    public InferenceResult generateFromSnapshot(ModelSnapshot snapshot, InferenceRequest request, Tokenizer tokenizer) {
        EvoModelValidator.validateSnapshot(snapshot);
        if (request == null) {
            throw new IllegalArgumentException("InferenceRequest cannot be null");
        }

        EvoLlmModel model = new EvoLlmModel(snapshot.getArchitecture());
        ModelParameters snapParams = snapshot.getParameters();
        ModelParameters modelParams = model.getModelParameters();
        for (String name : snapParams.names()) {
            Tensor src = snapParams.get(name);
            Tensor dst = modelParams.get(name);
            if (src != null && dst != null) {
                System.arraycopy(src.getData(), 0, dst.getData(), 0, src.getData().length);
            }
        }
        if (snapshot.getVocabulary() != null) {
            model.getIdToToken().putAll(snapshot.getVocabulary());
        }

        return generateWithListener(model, request, tokenizer, null);
    }

    public InferenceResult generateWithListener(EvoLlmModel model, InferenceRequest request, Tokenizer tokenizer, TokenStreamListener streamListener) {
        validateModel(model);
        if (request == null) {
            throw new IllegalArgumentException("InferenceRequest cannot be null");
        }

        long startTime = System.currentTimeMillis();

        List<Integer> currentTokens = new ArrayList<>();
        int[] initialIds = request.getInputIds();

        if (initialIds != null && initialIds.length > 0) {
            for (int id : initialIds) {
                currentTokens.add(id);
            }
        } else if (request.getPrompt() != null && !request.getPrompt().isEmpty()) {
            if (tokenizer != null) {
                List<Integer> encoded = tokenizer.encode(request.getPrompt());
                if (encoded != null) {
                    currentTokens.addAll(encoded);
                }
            }
        }

        if (currentTokens.isEmpty()) {
            currentTokens.add(1);
        }

        int maxSeqLen = model.getMaxSeqLen();
        int maxTokensToGenerate = request.getMaxTokens();
        Set<Integer> stopTokens = request.getStopTokenIds();
        Random rng = request.getSeed() != null ? new Random(request.getSeed()) : new Random();

        List<Integer> generatedTokens = new ArrayList<>();
        InferenceResult.TerminationReason terminationReason = InferenceResult.TerminationReason.MAX_NEW_TOKENS;
        Tensor lastLogits = null;

        int eosTokenId = 2;
        int bosTokenId = 1;
        int unkTokenId = 0;
        int padTokenId = 0;

        if (tokenizer instanceof eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer) {
            eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer sbt = (eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer) tokenizer;
            eosTokenId = sbt.getEosTokenId();
            bosTokenId = sbt.getBosTokenId();
            unkTokenId = sbt.getUnkTokenId();
            padTokenId = sbt.getPadTokenId();
        }

        System.out.printf("[EVO-NATIVE] Vocabulary size: %d%n", tokenizer != null ? tokenizer.getVocabSize() : model.getVocabSize());
        System.out.println("[EVO-NATIVE] Tokenizer type/version: SimpleBPETokenizer 2.0");
        System.out.printf("[EVO-NATIVE] BOS token ID: %d%n", bosTokenId);
        System.out.printf("[EVO-NATIVE] EOS token ID: %d%n", eosTokenId);
        System.out.printf("[EVO-NATIVE] PAD token ID: %d%n", padTokenId);
        System.out.printf("[EVO-NATIVE] UNK token ID: %d%n", unkTokenId);
        System.out.println("[EVO-NATIVE] Byte fallback enabled: true");

        System.out.printf("[EvoInferenceEngine] Starting native generation (promptTokens=%d, maxTokens=%d)%n",
                currentTokens.size(), maxTokensToGenerate);

        KVCache kvCache = new KVCache(model.getNumBlocks());

        // Prefill Phase
        int[] promptIds = currentTokens.stream().mapToInt(Integer::intValue).toArray();
        lastLogits = model.forwardWithCache(promptIds, kvCache);

        eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer.IncrementalDecoder incrementalDecoder = null;
        if (tokenizer instanceof eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer) {
            incrementalDecoder = ((eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer) tokenizer).createIncrementalDecoder();
        }

        // Sampling restrictions, computed once per generation:
        //  - synthetic <pad_N> placeholder tokens (vocabulary padding artifacts) are
        //    never trained and must never be sampled;
        //  - BOS markers (<s>/<bos>/<|im_start|>) are only valid for prompt
        //    initialization and must not be emitted during decoding.
        // Both are excluded before softmax so the probability mass is renormalized
        // over the real vocabulary only.
        Set<Integer> forbiddenTokenIds = collectForbiddenTokenIds(model.getIdToToken(), tokenizer);
        if (forbiddenTokenIds.size() >= model.getVocabSize()) {
            throw new IllegalStateException("EVO sampling vocabulary exhausted: all "
                    + model.getVocabSize() + " token IDs are forbidden for generation");
        }

        for (int step = 0; step < maxTokensToGenerate; step++) {
            if (request.isCancellationRequested() || Thread.currentThread().isInterrupted()) {
                terminationReason = InferenceResult.TerminationReason.CANCELLED;
                System.out.printf("[EvoInferenceEngine] Generation cancelled at step %d/%d.%n", step, maxTokensToGenerate);
                break;
            }
            if (request.getTimeoutMs() > 0 && (System.currentTimeMillis() - startTime) >= request.getTimeoutMs()) {
                terminationReason = InferenceResult.TerminationReason.TIMEOUT;
                System.out.printf("[EvoInferenceEngine] Generation timed out after %d ms at step %d/%d.%n",
                        request.getTimeoutMs(), step, maxTokensToGenerate);
                break;
            }

            if (step > 0) {
                int lastToken = currentTokens.get(currentTokens.size() - 1);
                lastLogits = model.forwardWithCache(new int[]{lastToken}, kvCache);
            }

            int nextToken = sampleNextTokenWithVocabulary(lastLogits, currentTokens, request, rng, model.getIdToToken(), forbiddenTokenIds);

            currentTokens.add(nextToken);
            generatedTokens.add(nextToken);

            String piece = model.getIdToToken().getOrDefault(nextToken, "");
            String decodedChunk = incrementalDecoder != null ? incrementalDecoder.accept(nextToken) : piece;
            String cumulativeDecoded = incrementalDecoder != null ? incrementalDecoder.getCumulativeText() : (tokenizer != null ? tokenizer.decode(generatedTokens) : "");

            if (streamListener != null) {
                streamListener.onTokenGenerated(nextToken, decodedChunk);
            }

            if (step < 30 || (step + 1) % 10 == 0 || step == maxTokensToGenerate - 1) {
                long elapsed = System.currentTimeMillis() - startTime;
                double tokPerSec = (step + 1) * 1000.0 / Math.max(1, elapsed);
                System.out.printf("[EvoInferenceEngine] tokenId=%d piece='%s' decodedChunk='%s' cumulative='%s' | Step %d/%d (%.2f tok/s)%n",
                        nextToken, piece.replace("\n", "\\n"), decodedChunk.replace("\n", "\\n"), cumulativeDecoded.replace("\n", "\\n"), step + 1, maxTokensToGenerate, tokPerSec);
            }

            // Termination is a distinct concept from token classification. EOS and explicit
            // stop tokens are distinct reasons; <unk>, <bos> and other special tokens must NOT
            // stop generation (a model emitting <unk> must keep decoding, not halt early).
            if (eosTokenId != -1 && nextToken == eosTokenId) {
                terminationReason = InferenceResult.TerminationReason.EOS_REACHED;
                System.out.printf("[EvoInferenceEngine] Generation stopped. Reason: EOS_REACHED (tokenId=%d, eosTokenId=%d, piece='%s', step=%d)%n",
                        nextToken, eosTokenId, piece, step + 1);
                break;
            }
            if (stopTokens != null && stopTokens.contains(nextToken)) {
                terminationReason = InferenceResult.TerminationReason.STOP_SEQUENCE;
                System.out.printf("[EvoInferenceEngine] Generation stopped. Reason: STOP_SEQUENCE (tokenId=%d, piece='%s', step=%d)%n",
                        nextToken, piece, step + 1);
                break;
            }

            if (currentTokens.size() >= maxSeqLen) {
                terminationReason = InferenceResult.TerminationReason.MAX_NEW_TOKENS;
                System.out.printf("[EvoInferenceEngine] Generation stopped. Reason: MAX_NEW_TOKENS (context limit seqLen=%d, maxSeqLen=%d)%n",
                        currentTokens.size(), maxSeqLen);
                break;
            }
        }

        if (incrementalDecoder != null) {
            incrementalDecoder.flush();
        }

        int[] genTokenIds = generatedTokens.stream().mapToInt(Integer::intValue).toArray();
        String generatedText = incrementalDecoder != null ? incrementalDecoder.getCumulativeText() : (tokenizer != null ? tokenizer.decode(generatedTokens) : "");

        long executionTimeMs = System.currentTimeMillis() - startTime;

        return new InferenceResult(
                genTokenIds,
                generatedText,
                lastLogits,
                generatedTokens.size(),
                executionTimeMs,
                terminationReason
        );
    }

    private int sampleNextTokenFromLogits(float[] rawLogits, int vocabSize, List<Integer> tokenHistory, InferenceRequest request, Random rng, Set<Integer> forbiddenTokenIds) {
        // Exclude forbidden token IDs (synthetic <pad_N> placeholders and BOS markers)
        // from the sampling distribution BEFORE any temperature/softmax normalization.
        // Setting their logits to -Infinity makes their post-softmax probability exactly
        // zero, so they can never be selected by greedy, temperature, top-k or top-p.
        if (forbiddenTokenIds != null) {
            for (int forbiddenId : forbiddenTokenIds) {
                if (forbiddenId >= 0 && forbiddenId < vocabSize) {
                    rawLogits[forbiddenId] = Float.NEGATIVE_INFINITY;
                }
            }
        }

        float repeatPenalty = request.getRepeatPenalty();
        float freqPenalty = request.getFrequencyPenalty();
        float presPenalty = request.getPresencePenalty();

        if (tokenHistory != null && !tokenHistory.isEmpty()) {
            int[] counts = new int[vocabSize];
            for (int token : tokenHistory) {
                if (token >= 0 && token < vocabSize) {
                    counts[token]++;
                }
            }

            for (int i = 0; i < vocabSize; i++) {
                if (counts[i] > 0) {
                    if (repeatPenalty > 1.0f) {
                        if (rawLogits[i] < 0) rawLogits[i] *= repeatPenalty;
                        else rawLogits[i] /= repeatPenalty;
                    }
                    rawLogits[i] -= counts[i] * freqPenalty + presPenalty;
                }
            }
        }

        float temp = request.getTemperature();

        if (temp <= 0.0f) {
            int argmax = 0;
            float maxVal = rawLogits[0];
            for (int i = 1; i < vocabSize; i++) {
                if (rawLogits[i] > maxVal) {
                    maxVal = rawLogits[i];
                    argmax = i;
                }
            }
            return argmax;
        }

        float maxLogit = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < vocabSize; i++) {
            rawLogits[i] /= temp;
            if (rawLogits[i] > maxLogit) {
                maxLogit = rawLogits[i];
            }
        }

        float[] probs = new float[vocabSize];
        float sumExp = 0.0f;
        for (int i = 0; i < vocabSize; i++) {
            probs[i] = (float) Math.exp(rawLogits[i] - maxLogit);
            sumExp += probs[i];
        }
        for (int i = 0; i < vocabSize; i++) {
            probs[i] /= sumExp;
        }

        int topK = request.getTopK();
        if (topK > 0 && topK < vocabSize) {
            float[] sortedProbs = probs.clone();
            Arrays.sort(sortedProbs);
            float cutoff = sortedProbs[vocabSize - topK];
            float newSum = 0.0f;
            for (int i = 0; i < vocabSize; i++) {
                if (probs[i] < cutoff) {
                    probs[i] = 0.0f;
                } else {
                    newSum += probs[i];
                }
            }
            if (newSum > 0) {
                for (int i = 0; i < vocabSize; i++) {
                    probs[i] /= newSum;
                }
            }
        }

        float topP = request.getTopP();
        if (topP < 1.0f && topP > 0.0f) {
            Integer[] indices = new Integer[vocabSize];
            for (int i = 0; i < vocabSize; i++) indices[i] = i;
            Arrays.sort(indices, (a, b) -> Float.compare(probs[b], probs[a]));

            float cumulative = 0.0f;
            boolean cutoffReached = false;
            float newSum = 0.0f;
            for (int idx : indices) {
                if (cutoffReached) {
                    probs[idx] = 0.0f;
                } else {
                    cumulative += probs[idx];
                    newSum += probs[idx];
                    if (cumulative >= topP) {
                        cutoffReached = true;
                    }
                }
            }
            if (newSum > 0) {
                for (int i = 0; i < vocabSize; i++) {
                    probs[i] /= newSum;
                }
            }
        }

        float r = rng.nextFloat();
        float accum = 0.0f;
        for (int i = 0; i < vocabSize; i++) {
            accum += probs[i];
            if (r <= accum) {
                return i;
            }
        }

        return vocabSize - 1;
    }

    /**
     * Returns true when {@code token} is a synthetic {@code <pad_N>} placeholder token
     * introduced by {@code SimpleBPETokenizer.train} to pad the vocabulary to its
     * requested target size. Such tokens never occur in training data.
     */
    private static boolean isPadPlaceholderToken(String token) {
        if (token == null || token.length() < 7 || !token.startsWith("<pad_") || !token.endsWith(">")) {
            return false;
        }
        for (int i = 5; i < token.length() - 1; i++) {
            char c = token.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns true when {@code token} is a BOS (beginning-of-sequence) marker. BOS is
     * valid only for prompt initialization and must not be emitted during decoding.
     */
    private static boolean isBosToken(String token) {
        return "<s>".equals(token) || "<bos>".equals(token) || "<|im_start|>".equals(token);
    }

    /**
     * Collects the token IDs that must be excluded from sampling: synthetic
     * {@code <pad_N>} placeholders (never trained) and BOS markers (not valid during
     * decoding). Reads from the model's id-to-token map and, when available, the
     * tokenizer's vocabulary, so the mask is correct even when only one is populated.
     */
    private static Set<Integer> collectForbiddenTokenIds(Map<Integer, String> idToToken, Tokenizer tokenizer) {
        Set<Integer> forbidden = new HashSet<>();
        if (idToToken != null) {
            for (Map.Entry<Integer, String> entry : idToToken.entrySet()) {
                if (isPadPlaceholderToken(entry.getValue()) || isBosToken(entry.getValue())) {
                    forbidden.add(entry.getKey());
                }
            }
        }
        if (tokenizer instanceof eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer) {
            Map<String, Integer> vocab = ((eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer) tokenizer).getVocab();
            if (vocab != null) {
                for (Map.Entry<String, Integer> entry : vocab.entrySet()) {
                    if (isPadPlaceholderToken(entry.getKey()) || isBosToken(entry.getKey())) {
                        forbidden.add(entry.getValue());
                    }
                }
            }
        }
        return forbidden;
    }
}
