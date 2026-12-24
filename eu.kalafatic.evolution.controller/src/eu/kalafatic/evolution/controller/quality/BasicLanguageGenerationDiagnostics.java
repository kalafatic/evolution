package eu.kalafatic.evolution.controller.quality;

import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Small deterministic language-generation diagnostic suite for datasets that contain
 * natural language. It is deliberately separate from the primary dataset-learning score:
 * a model trained on code or structured records must not be rejected because it cannot
 * produce conversational English. Each prompt records the generated text, token count,
 * duration/tokens-per-second, repetition and degeneration metrics, EOS/premature-EOS
 * behavior, structural validity and a clearly-labelled heuristic semantic assessment.
 */
public final class BasicLanguageGenerationDiagnostics {

    /** One fixed diagnostic prompt. */
    public static final class Prompt {
        public final String id;
        public final String prompt;
        public final String expectedBehavior;

        public Prompt(String id, String prompt, String expectedBehavior) {
            this.id = id;
            this.prompt = prompt;
            this.expectedBehavior = expectedBehavior;
        }
    }

    /** Runtime decoding settings; no repetition penalty is required for greedy mode. */
    public static final class Settings {
        public final float temperature;
        public final float topP;
        public final int topK;
        public final float repeatPenalty;
        public final int maxTokens;
        public final long seed;

        public Settings(float temperature, float topP, int topK, float repeatPenalty,
                        int maxTokens, long seed) {
            this.temperature = temperature;
            this.topP = topP;
            this.topK = topK;
            this.repeatPenalty = repeatPenalty;
            this.maxTokens = Math.max(1, maxTokens);
            this.seed = seed;
        }

        public static Settings greedy(int maxTokens) {
            return new Settings(0.0f, 1.0f, 0, 1.0f, maxTokens, 42L);
        }
    }

    /** Result for one prompt. */
    public static final class CaseResult {
        public final String id;
        public final String prompt;
        public final String expectedBehavior;
        public final String generatedText;
        public final int tokenCount;
        public final long durationMs;
        public final double tokensPerSecond;
        public final String termination;
        public final boolean eosReached;
        public final boolean prematureEos;
        public final double repeatedTokenFraction;
        public final double bigramRepetitionRatio;
        public final double trigramRepetitionRatio;
        public final double maxRepeatedTokenRunFraction;
        public final boolean structuralValidity;
        public final boolean degenerateLoop;
        public final String semanticAssessment;
        public final boolean semanticHeuristicPass;

        CaseResult(String id, String prompt, String expectedBehavior, String generatedText,
                   int tokenCount, long durationMs, double tokensPerSecond, String termination,
                   boolean eosReached, boolean prematureEos, double repeatedTokenFraction,
                   double bigramRepetitionRatio, double trigramRepetitionRatio,
                   double maxRepeatedTokenRunFraction, boolean structuralValidity,
                   boolean degenerateLoop, String semanticAssessment, boolean semanticHeuristicPass) {
            this.id = id;
            this.prompt = prompt;
            this.expectedBehavior = expectedBehavior;
            this.generatedText = generatedText;
            this.tokenCount = tokenCount;
            this.durationMs = durationMs;
            this.tokensPerSecond = tokensPerSecond;
            this.termination = termination;
            this.eosReached = eosReached;
            this.prematureEos = prematureEos;
            this.repeatedTokenFraction = repeatedTokenFraction;
            this.bigramRepetitionRatio = bigramRepetitionRatio;
            this.trigramRepetitionRatio = trigramRepetitionRatio;
            this.maxRepeatedTokenRunFraction = maxRepeatedTokenRunFraction;
            this.structuralValidity = structuralValidity;
            this.degenerateLoop = degenerateLoop;
            this.semanticAssessment = semanticAssessment;
            this.semanticHeuristicPass = semanticHeuristicPass;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("prompt", prompt);
            o.put("expectedBehavior", expectedBehavior);
            o.put("generatedText", generatedText);
            o.put("tokenCount", tokenCount);
            o.put("durationMs", durationMs);
            o.put("tokensPerSecond", tokensPerSecond);
            o.put("termination", termination);
            o.put("eosReached", eosReached);
            o.put("prematureEos", prematureEos);
            o.put("repeatedTokenFraction", repeatedTokenFraction);
            o.put("bigramRepetitionRatio", bigramRepetitionRatio);
            o.put("trigramRepetitionRatio", trigramRepetitionRatio);
            o.put("maxRepeatedTokenRunFraction", maxRepeatedTokenRunFraction);
            o.put("structuralValidity", structuralValidity);
            o.put("degenerateLoop", degenerateLoop);
            o.put("semanticAssessment", semanticAssessment);
            o.put("semanticHeuristicPass", semanticHeuristicPass);
            return o;
        }
    }

    /** Complete deterministic suite report. */
    public static final class Report {
        public final List<CaseResult> cases;
        public final Settings settings;

        Report(List<CaseResult> cases, Settings settings) {
            this.cases = Collections.unmodifiableList(cases);
            this.settings = settings;
        }

        public JSONArray toJsonArray() {
            JSONArray arr = new JSONArray();
            for (CaseResult c : cases) arr.put(c.toJson());
            return arr;
        }
    }

    private static final List<Prompt> DEFAULT_PROMPTS = Collections.unmodifiableList(Arrays.asList(
            new Prompt("A_greeting", "Hi!", "short coherent greeting"),
            new Prompt("B_simple_question", "How are you?", "grammatically plausible, contextually relevant answer"),
            new Prompt("C_continuation", "Today is a beautiful day.", "reasonably coherent continuation"),
            new Prompt("D_fact_capital", "The capital of France is", "plausible completion consistent with learned data if represented"),
            new Prompt("E_repetition", "Tell me something about computers.", "non-degenerate informative continuation; measure repetition"),
            new Prompt("F_context_consistency", "A dog is an animal. A cat is an animal. What is a dog?", "preserve basic context and relationships")
    ));

    private static final Set<String> FUNCTION_WORDS = new HashSet<>(Arrays.asList(
            "the", "a", "an", "and", "or", "but", "if", "then", "than", "that", "this", "these", "those",
            "is", "are", "was", "were", "be", "been", "being", "am", "do", "does", "did", "have", "has",
            "had", "will", "would", "can", "could", "may", "might", "must", "shall", "should", "of", "in",
            "on", "at", "to", "for", "with", "by", "from", "as", "into", "about", "over", "under", "between",
            "through", "during", "before", "after", "above", "below", "up", "down", "out", "off", "again",
            "further", "once", "here", "there", "when", "where", "why", "how", "all", "any", "both", "each",
            "few", "more", "most", "other", "some", "such", "no", "nor", "not", "only", "own", "same", "so",
            "too", "very", "it", "its", "i", "you", "he", "she", "we", "they", "them", "his", "her", "their",
            "our", "your", "my", "me", "us", "him", "who", "whom", "which", "what", "while", "because",
            "although", "though", "since", "until", "unless"));

    private BasicLanguageGenerationDiagnostics() {}

    public static List<Prompt> defaultPrompts() {
        return DEFAULT_PROMPTS;
    }

    public static Report run(EvoLlmModel model, SimpleBPETokenizer tokenizer, Settings settings) {
        if (model == null) throw new IllegalArgumentException("model cannot be null");
        if (tokenizer == null) throw new IllegalArgumentException("tokenizer cannot be null");
        Settings s = settings != null ? settings : Settings.greedy(64);
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        List<CaseResult> results = new ArrayList<>();
        for (Prompt p : DEFAULT_PROMPTS) {
            List<Integer> encoded = tokenizer.encode(p.prompt);
            int[] promptIds = encoded.stream().mapToInt(Integer::intValue).toArray();
            long started = System.currentTimeMillis();
            InferenceRequest request = InferenceRequest.builder()
                    .inputIds(promptIds).maxTokens(s.maxTokens)
                    .temperature(s.temperature).topP(s.topP).topK(s.topK)
                    .repeatPenalty(s.repeatPenalty).frequencyPenalty(0f).presencePenalty(0f)
                    .seed(s.seed).build();
            InferenceResult result = engine.generate(model, request, tokenizer);
            long durationMs = Math.max(0L, System.currentTimeMillis() - started);
            String text = result == null || result.getGeneratedText() == null
                    ? "" : result.getGeneratedText();
            int[] ids = result == null || result.getGeneratedTokenIds() == null
                    ? new int[0] : result.getGeneratedTokenIds();
            List<String> tokens = new ArrayList<>();
            for (int id : ids) {
                String piece = tokenizer.getToken(id);
                tokens.add(piece == null ? "?" : piece);
            }
            List<String> words = words(text);
            String low = text.toLowerCase(Locale.ROOT);
            double repeatedTokenFraction = tokens.isEmpty() ? 0.0
                    : 1.0 - (double) new HashSet<>(tokens).size() / tokens.size();
            double bigramRepeat = repetitionRatio(words, 2);
            double trigramRepeat = repetitionRatio(words, 3);
            double maxRun = maxRepeatedTokenRunFraction(tokens);
            boolean control = text.chars().anyMatch(c -> (c < 32 && c != '\n' && c != '\t' && c != '\r'));
            boolean structural = ids.length >= 2 && !control && validWordRatio(words) >= 0.8;
            boolean degenerate = !structural || trigramRepeat > 0.35
                    || repeatedTokenFraction > 0.60 || maxRun > 0.50;
            boolean semanticHeuristic = semanticHeuristic(p.id, low, words, structural, degenerate);
            String assessment = semanticHeuristic ? "PASS_HEURISTIC"
                    : (degenerate ? "FAIL_DEGENERATION" : "FAIL_CONTENT");
            boolean eosReached = result != null && result.getTerminationReason() != null
                    && result.getTerminationReason().name().contains("EOS");
            boolean prematureEos = eosReached && ids.length < Math.max(1, s.maxTokens / 4);
            results.add(new CaseResult(p.id, p.prompt, p.expectedBehavior, text, ids.length, durationMs,
                    durationMs > 0 ? ids.length * 1000.0 / durationMs : 0.0,
                    result != null && result.getTerminationReason() != null
                            ? result.getTerminationReason().name() : "UNKNOWN",
                    eosReached, prematureEos, repeatedTokenFraction, bigramRepeat, trigramRepeat,
                    maxRun, structural, degenerate, assessment, semanticHeuristic));
        }
        return new Report(results, s);
    }

    private static boolean semanticHeuristic(String id, String low, List<String> words,
                                              boolean structural, boolean degenerate) {
        if (!structural || degenerate) return false;
        switch (id) {
            case "A_greeting":
                return containsAny(low, "hi", "hello", "hey", "good", "glad", "help", "assist", "fine");
            case "B_simple_question":
                return containsAny(low, "fine", "good", "well", "thank", "doing", "great", "okay", "help", "assist");
            case "C_continuation":
                return containsAny(low, "today", "day", "beautiful", "sun", "weather", "outside", "walk", "park", "happy");
            case "D_fact_capital":
                return containsAny(low, "paris", "france", "french");
            case "E_repetition":
                return words.size() >= 8 && containsAny(low, "computer", "computers", "machine", "software", "hardware");
            case "F_context_consistency":
                return containsAny(low, "dog", "animal", "pet", "mammal", "canine");
            default:
                return !words.isEmpty();
        }
    }

    private static boolean containsAny(String text, String... needles) {
        for (String n : needles) if (text.contains(n)) return true;
        return false;
    }

    private static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            if (Character.isLetterOrDigit(cp) || cp == '\'') {
                cur.appendCodePoint(cp);
            } else if (cur.length() > 0) {
                out.add(cur.toString().toLowerCase(Locale.ROOT));
                cur.setLength(0);
            }
            i += Character.charCount(cp);
        }
        if (cur.length() > 0) out.add(cur.toString().toLowerCase(Locale.ROOT));
        return out;
    }

    private static double validWordRatio(List<String> words) {
        if (words.isEmpty()) return 0.0;
        int good = 0;
        for (String w : words) {
            if (w.length() <= 32 && w.chars().anyMatch(Character::isLetter)
                    && !w.chars().anyMatch(Character::isISOControl)) {
                good++;
            }
        }
        return (double) good / words.size();
    }

    private static double repetitionRatio(List<String> words, int n) {
        if (words.size() < n) return 0.0;
        Map<String, Integer> counts = new HashMap<>();
        int total = 0;
        int repeated = 0;
        for (int i = 0; i + n <= words.size(); i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < n; j++) {
                if (j > 0) sb.append(' ');
                sb.append(words.get(i + j));
            }
            String key = sb.toString();
            int c = counts.merge(key, 1, Integer::sum);
            if (c > 1) repeated++;
            total++;
        }
        return total == 0 ? 0.0 : (double) repeated / total;
    }

    private static double maxRepeatedTokenRunFraction(List<String> tokens) {
        if (tokens.isEmpty()) return 0.0;
        Map<String, Integer> run = new HashMap<>();
        int best = 1;
        for (String t : tokens) {
            int c = run.merge(t, 1, Integer::sum);
            if (c > best) best = c;
        }
        return (double) best / tokens.size();
    }
}
