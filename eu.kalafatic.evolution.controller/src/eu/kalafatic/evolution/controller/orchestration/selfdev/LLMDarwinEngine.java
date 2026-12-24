package eu.kalafatic.evolution.controller.orchestration.selfdev;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;

import org.json.JSONArray;
import org.json.JSONObject;

import eu.kalafatic.evolution.controller.manager.ModelSizePreset;
import eu.kalafatic.evolution.controller.manager.ProjectModelManager;
import eu.kalafatic.evolution.controller.orchestration.EvolutionProgressEvent;
import eu.kalafatic.evolution.controller.orchestration.EvolutionProgressPublisher;
import eu.kalafatic.evolution.controller.orchestration.EvolutionStage;
import eu.kalafatic.evolution.controller.orchestration.OrchestrationState;
import eu.kalafatic.evolution.controller.orchestration.OrchestratorResponse;
import eu.kalafatic.evolution.controller.orchestration.PlatformType;
import eu.kalafatic.evolution.controller.orchestration.ResultType;
import eu.kalafatic.evolution.controller.orchestration.SystemState;
import eu.kalafatic.evolution.controller.orchestration.TaskContext;
import eu.kalafatic.evolution.controller.orchestration.TaskRequest;
import eu.kalafatic.evolution.controller.orchestration.IterationManager;
import eu.kalafatic.evolution.controller.orchestration.FinalResponse;
import eu.kalafatic.evolution.controller.orchestration.FinalResponseAssembler;
import eu.kalafatic.evolution.controller.orchestration.ExecutionMetrics;
import eu.kalafatic.evolution.controller.orchestration.FileChangeTracker;
import eu.kalafatic.evolution.controller.orchestration.FileReference;
import eu.kalafatic.evolution.controller.orchestration.util.FileFilterUtil;
// GitManager intentionally not imported: Forge no longer stages Git automatically.
import eu.kalafatic.evolution.model.orchestration.ChatSession;

import eu.kalafatic.evolution.forge.data.impl.DatasetBuilder;
import eu.kalafatic.evolution.forge.data.impl.MarkdownCleaner;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.model.llm.ModelTimestamp;
import eu.kalafatic.evolution.forge.model.source.ForgeModelSource;
import eu.kalafatic.evolution.forge.model.source.ForgeModelSourceFactory;
import eu.kalafatic.evolution.forge.model.target.ForgeTarget;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.device.ForgeDeviceSelector;
import eu.kalafatic.evolution.forge.trainer.device.TrainingDevice;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionBlockedException;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionGate;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionLease;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionResult;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuAdmissionState;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuMemoryDiagnostics;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramMonitor;
import eu.kalafatic.evolution.forge.controller.service.gpu.GpuVramSnapshot;
import eu.kalafatic.evolution.forge.controller.service.gpu.NvidiaSmiGpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.CudaDeviceGpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.FallbackGpuVramInspector;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingFailureClass;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingFailureClassifier;
import eu.kalafatic.evolution.forge.controller.service.gpu.TrainingMemoryRequest;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator;
import eu.kalafatic.evolution.forge.controller.service.memory.MemoryAdmissionService;
import eu.kalafatic.evolution.forge.controller.service.sizing.AutoSizingService;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.DatasetProfiler;
import eu.kalafatic.evolution.forge.controller.service.sizing.HardwareProfile;
import eu.kalafatic.evolution.forge.controller.service.sizing.TrainingConfiguration;
import eu.kalafatic.evolution.forge.controller.service.impl.CandidateConfig;
import eu.kalafatic.evolution.forge.controller.service.impl.SuccessiveHalvingSearch;
import eu.kalafatic.evolution.forge.controller.service.impl.ForgeExperimentStore;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import eu.kalafatic.evolution.forge.trainer.api.TrainingResult;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlan;
import eu.kalafatic.evolution.forge.trainer.api.TrainingWorkloadPlanner;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCalibrationResult;
import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.agent.export.OllamaExporter;

// Sub-agents imports
import eu.kalafatic.evolution.forge.controller.service.impl.agents.*;

public class LLMDarwinEngine extends ADarwinEngine {

	// Centralized model capacity profiles
	public enum Profile {
		SMALL(128, 4, 4, 64, 4, 4000), DEFAULT(256, 6, 8, 128, 4, 8000), LARGE(384, 8, 8, 256, 10, 16000);

		public final int embeddingSize;
		public final int layers;
		public final int heads;
		public final int maxSeqLen;
		public final int epochs;
		public final int vocabSize;

		Profile(int embeddingSize, int layers, int heads, int maxSeqLen, int epochs, int vocabSize) {
			this.embeddingSize = embeddingSize;
			this.layers = layers;
			this.heads = heads;
			this.maxSeqLen = maxSeqLen;
			this.epochs = epochs;
			this.vocabSize = vocabSize;
		}
	}

	// Artificial corpus/sample/token/file caps were removed (Dec 2026 audit). The
	// previous 10M-char corpus cap and 5,000-sample cap silently discarded ~97% of
	// large datasets (e.g. Cosmopedia 299.5M chars), catastrophically under-training
	// the model (~0.85 tokens/param vs the ~20 tokens/param Chinchilla optimum) and
	// producing word-salad output. The complete eligible dataset is now consumed with
	// no truncation; bounded-memory streaming is provided by StreamingTrainingData.

	// Supported head counts divisor checking
	private static final int[] SUPPORTED_HEAD_COUNTS = { 2, 4, 8, 12, 16, 32 };

	// Shared HttpClient with 10s connect timeout
	private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
			.build();

	public static class LlmConfig {
		public int vocabSize;
		public int embeddingSize;
		public int layers;
		public int heads;
		public int dff;
		public int maxSeqLen;
		public int epochs;

		/** Learning rate selected by autonomous candidate search; NaN when unset. */
		public float learningRate = Float.NaN;

		// Evolved Ollama parameters
		public float temperature;
		public float topP;
		public int topK;
		public float repeatPenalty;

		public LlmConfig(int vocabSize, int embeddingSize, int layers, int heads, int dff, int maxSeqLen, int epochs) {
			this.vocabSize = vocabSize;
			this.embeddingSize = embeddingSize;
			this.layers = layers;
			this.heads = heads;
			this.dff = dff > embeddingSize ? dff : embeddingSize * 4;
			this.maxSeqLen = maxSeqLen;
			this.epochs = epochs;

			// Derive initial Ollama parameters based on core fields
			this.temperature = Math.max(0.1f, Math.min(1.5f, (float) vocabSize / 4000.0f));
			this.topP = Math.max(0.1f, Math.min(1.0f, (float) embeddingSize / 256.0f));
			this.topK = Math.max(10, heads * 10);
			this.repeatPenalty = Math.max(1.0f, Math.min(2.0f, 1.0f + (float) layers * 0.05f));
		}

		public LlmConfig(int vocabSize, int embeddingSize, int layers, int heads, int maxSeqLen, int epochs) {
			this(vocabSize, embeddingSize, layers, heads, embeddingSize * 4, maxSeqLen, epochs);
		}

		// Keep original constructor for compatibility
		public LlmConfig(int vocabSize, int embeddingSize, int layers, int heads) {
			this(vocabSize, embeddingSize, layers, heads, embeddingSize * 4, 128, 8);
		}

		public int getMaxSeqLen() {
			return maxSeqLen;
		}

		/** Returns a defensive copy of this configuration with a different sampling temperature. */
		public LlmConfig withTemperature(float newTemperature) {
			LlmConfig copy = copyConfig(this);
			copy.temperature = newTemperature;
			return copy;
		}

		@Override
		public String toString() {
			return String.format(
					"Vocab: %d, Embed: %d, Layers: %d, Heads: %d, DFF: %d, SeqLen: %d, Epochs: %d | Temp: %.2f, TopP: %.2f, TopK: %d, RepPen: %.2f",
					vocabSize, embeddingSize, layers, heads, dff, maxSeqLen, epochs, temperature, topP, topK,
					repeatPenalty);
		}
	}

	/**
	 * Defensive configuration copier to prevent Elite Configuration Aliasing.
	 */
	public static LlmConfig copyConfig(LlmConfig source) {
		if (source == null)
			return null;
		LlmConfig copy = new LlmConfig(source.vocabSize, source.embeddingSize, source.layers, source.heads, source.dff,
				source.maxSeqLen, source.epochs);
		copy.temperature = source.temperature;
		copy.topP = source.topP;
		copy.topK = source.topK;
		copy.repeatPenalty = source.repeatPenalty;
		copy.learningRate = source.learningRate;
		return copy;
	}

	public static class CandidateResult {
		public String name;
		public LlmConfig config;
		public double loss;
		public long paramCount;
		public long durationMs;
		public double fitness;
		public boolean failed;
		public String failureReason;
		public List<float[]> trainedWeights;
		public TrainingFailureClass failureClass;
		public boolean started;

		public CandidateResult(String name, LlmConfig config, double loss, long paramCount, long durationMs,
				double fitness, boolean failed, String failureReason, List<float[]> trainedWeights) {
			this(name, config, loss, paramCount, durationMs, fitness, failed, failureReason,
					trainedWeights, failed ? TrainingFailureClass.TRAINING_FAILED : TrainingFailureClass.SUCCESS,
					!failed);
		}

		public CandidateResult(String name, LlmConfig config, double loss, long paramCount, long durationMs,
				double fitness, boolean failed, String failureReason, List<float[]> trainedWeights,
				TrainingFailureClass failureClass, boolean started) {
			this.name = name;
			this.config = copyConfig(config);
			this.loss = loss;
			this.paramCount = paramCount;
			this.durationMs = durationMs;
			this.fitness = fitness;
			this.failed = failed;
			this.failureReason = failureReason;
			this.trainedWeights = trainedWeights;
			this.failureClass = failureClass != null ? failureClass
					: (failed ? TrainingFailureClass.TRAINING_FAILED : TrainingFailureClass.SUCCESS);
			this.started = started;
		}

		public CandidateResult(String name, LlmConfig config, double loss, long paramCount, long durationMs,
				double fitness, boolean failed, String failureReason) {
			this(name, config, loss, paramCount, durationMs, fitness, failed, failureReason, null);
		}

		// Keep old constructor for compatibility
		public CandidateResult(String name, LlmConfig config, double loss, long paramCount, long durationMs,
				double fitness) {
			this(name, config, loss, paramCount, durationMs, fitness, false, null, null);
		}
	}

	public static class CandidateTrainingResult {
		public double loss;
		public long paramCount;
		public double fitness;
		public List<float[]> trainedWeights;

		public CandidateTrainingResult(double loss, long paramCount, double fitness) {
			this(loss, paramCount, fitness, null);
		}

		public CandidateTrainingResult(double loss, long paramCount, double fitness, List<float[]> trainedWeights) {
			this.loss = loss;
			this.paramCount = paramCount;
			this.fitness = fitness;
			this.trainedWeights = trainedWeights;
		}
	}

	public LLMDarwinEngine(TaskContext context, IterationMemoryService memoryService,
			SystemStateSignalProvider stateProvider) {
		super(context, memoryService, stateProvider, PlatformType.FORGE);
	}

	protected String getTargetPath() {
		ChatSession chatSession = getChatSession();
		if (chatSession != null) {
			String path = chatSession.getTargetPath();
			if (path != null && !path.isEmpty()) {
				return path;
			}
		}
		return context.getProjectRoot().getAbsolutePath();
	}

	/**
	 * Centralized null-safe preview helper.
	 */
	private static final class SemanticValidationCase {
		final String root;
		final int[] promptIds;
		final String reference;
		SemanticValidationCase(String root, int[] promptIds, String reference) {
			this.root = root;
			this.promptIds = promptIds;
			this.reference = reference;
		}
	}

	/**
	 * Selects held-out semantic-validation cases from the archive validation partition
	 * with at most one case per conversation/document root, sampled deterministically across
	 * the root set. Previously the gate walked the streaming source directly and took its
	 * first 12 windows, which were overlapping windows of only a few validation roots and
	 * therefore not independent evidence.
	 */
	private java.util.List<SemanticValidationCase> collectIndependentSemanticCases(
			SimpleBPETokenizer tokenizer, int maxCases, int promptTokens, int genTokens) {
		java.util.List<SemanticValidationCase> out = new ArrayList<>();
		if (tokenizer == null) return out;
		int poolCap = Math.max(maxCases * 8, 512);
		java.util.List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> pool;
		if (activeEvodataFile != null && activeEvodataFile.isFile()) {
			try {
				pool = new eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData(
						activeEvodataFile, "val_data.jsonl").sampleBounded(poolCap);
			} catch (Exception ex) {
				context.log("[FORGE][SEMANTIC] validation archive sampling failed: " + ex.getMessage());
				pool = Collections.emptyList();
			}
		} else {
			pool = Collections.emptyList();
		}
		java.util.Map<String, java.util.List<eu.kalafatic.evolution.forge.data.api.NormalizedSample>> byRoot =
				new java.util.LinkedHashMap<>();
		for (eu.kalafatic.evolution.forge.data.api.NormalizedSample sample : pool) {
			if (sample == null) continue;
			String cid = sample.getConversationId();
			String root = (cid != null && !cid.isEmpty())
					? cid.split(":")[0]
					: (sample.getId() != null && !sample.getId().isEmpty()
							? sample.getId().split(":")[0] : sample.getHash());
			if (root == null || root.isEmpty()) root = Integer.toHexString(String.valueOf(sample.toFullText()).hashCode());
			byRoot.computeIfAbsent(root, k -> new ArrayList<>()).add(sample);
		}
		java.util.List<String> roots = new ArrayList<>(byRoot.keySet());
		roots.sort((a, b) -> {
			String ha = Integer.toHexString((a + "|semantic-v2").hashCode());
			String hb = Integer.toHexString((b + "|semantic-v2").hashCode());
			int c = ha.compareTo(hb);
			return c != 0 ? c : a.compareTo(b);
		});
		if (roots.isEmpty()) return out;
		double stride = roots.size() <= maxCases ? 1.0 : (double) roots.size() / maxCases;
		for (int pick = 0; pick < maxCases; pick++) {
			int idx = (int) Math.floor(pick * stride);
			if (idx < 0 || idx >= roots.size()) continue;
			String root = roots.get(idx);
			java.util.List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> candidates = byRoot.get(root);
			Collections.sort(candidates, (a, b) -> {
				String ha = a.getHash() == null ? "" : a.getHash();
				String hb = b.getHash() == null ? "" : b.getHash();
				return ha.compareTo(hb);
			});
			SemanticValidationCase chosen = null;
			for (eu.kalafatic.evolution.forge.data.api.NormalizedSample sample : candidates) {
				String text = sample.toFullText();
				if (text == null || text.trim().isEmpty()) continue;
				int[] ids = tokenizer.encodeToIntArray(text);
				if (ids.length < promptTokens + 8) continue;
				int[] withEos = java.util.Arrays.copyOf(ids, ids.length + 1);
				withEos[ids.length] = tokenizer.getEosTokenId();
				int cut = Math.min(promptTokens, Math.max(8, withEos.length - genTokens));
				if (cut <= 0 || cut >= withEos.length - 1) continue;
				int[] prompt = java.util.Arrays.copyOfRange(withEos, 0, cut);
				int refEnd = Math.min(withEos.length, cut + genTokens);
				java.util.List<Integer> refIds = new ArrayList<>();
				for (int i = cut; i < refEnd; i++) refIds.add(withEos[i]);
				String reference = tokenizer.decode(refIds);
				if (reference == null || reference.trim().isEmpty()) continue;
				chosen = new SemanticValidationCase(root, prompt, reference.trim());
				break;
			}
			if (chosen != null) out.add(chosen);
			if (out.size() >= maxCases) break;
		}
		return out;
	}

	/** Screening corpus sample target in characters (~0.75M tokens at ~2.7 chars/token). */
	private static final long SCREENING_TARGET_SAMPLE_CHARS = 2_000_000L;
	private static final int SCREENING_MIN_SAMPLE_RECORDS = 500;
	private static final int SCREENING_MAX_SAMPLE_RECORDS = 2000;

	/**
	 * Sizes the representative candidate-screening subset from the dataset's measured
	 * average record length. Small archives are sampled completely; large archives are
	 * strided uniformly across the whole record range toward a bounded screening compute
	 * budget. This is an explicit compute/memory budget, not a model-size tier.
	 */
	public static int resolveScreeningSampleCap(long totalRecords, long totalChars) {
		if (totalRecords <= 0L) {
			return SCREENING_MIN_SAMPLE_RECORDS;
		}
		double avgChars = totalChars > 0L ? (double) totalChars / (double) totalRecords : 1000.0;
		int desired = (int) Math.ceil(SCREENING_TARGET_SAMPLE_CHARS / Math.max(1.0, avgChars));
		int capped = Math.max(SCREENING_MIN_SAMPLE_RECORDS,
				Math.min(SCREENING_MAX_SAMPLE_RECORDS, desired));
		return (int) Math.min(totalRecords, capped);
	}

	private static String safePreview(String value, int maximumLength) {
		if (value == null || value.isEmpty() || maximumLength <= 0) {
			return "";
		}
		if (value.length() <= maximumLength) {
			return value;
		}
		return value.substring(0, maximumLength);
	}

	/**
	 * True when a generated response is degenerate: empty, whitespace-only, a single
	 * repeated character, or repetitive token salad (a handful of words repeated until
	 * they dominate the output). Such output is evidence of a collapsed/broken model
	 * and must fail validation.
	 */
	public static boolean isDegenerateOutput(String response) {
		if (response == null || response.trim().isEmpty()) {
			return true;
		}
		String t = response.trim();
		if (t.length() >= 4 && isSingleRepeatedChar(t)) {
			return true;
		}
		if (isRepetitiveTokenSalad(t)) {
			return true;
		}
		return isStopwordSoup(t);
	}

	private static boolean isSingleRepeatedChar(String t) {
		char first = t.charAt(0);
		for (int i = 1; i < t.length(); i++) {
			if (t.charAt(i) != first) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Detects a collapsed model that emits a tiny vocabulary of words repeated to
	 * dominate a non-trivial response (e.g. "the the the and the the of the ...").
	 * A single whitespace-delimited token accounting for more than half of the
	 * response is a reliable, low-false-positive signature of this failure mode.
	 */
	private static boolean isRepetitiveTokenSalad(String t) {
		String[] words = t.split("\\s+");
		if (words.length < 6) {
			return false;
		}
		java.util.Map<String, Integer> counts = new java.util.HashMap<>();
		for (String w : words) {
			counts.merge(w.toLowerCase(java.util.Locale.ROOT), 1, Integer::sum);
		}
		for (int c : counts.values()) {
			if (c * 2 > words.length) {
				return true;
			}
		}
		return false;
	}

	private static String describeDegenerateOutput(String response) {
		if (response == null || response.trim().isEmpty()) {
			return "empty response";
		}
		String t = response.trim();
		if (t.length() >= 4 && isSingleRepeatedChar(t)) {
			return "repeated character '" + t.charAt(0) + "' (" + t.length() + " occurrences)";
		}
		return "repetitive token salad (" + mostFrequentWord(t) + ")";
	}

	private static String mostFrequentWord(String t) {
		String[] words = t.split("\\s+");
		java.util.Map<String, Integer> counts = new java.util.HashMap<>();
		for (String w : words) {
			counts.merge(w.toLowerCase(java.util.Locale.ROOT), 1, Integer::sum);
		}
		String best = "";
		int bestCount = -1;
		for (java.util.Map.Entry<String, Integer> e : counts.entrySet()) {
			if (e.getValue() > bestCount) {
				bestCount = e.getValue();
				best = e.getKey();
			}
		}
		return "'" + best + "' " + bestCount + "/" + words.length + " words";
	}

	/**
	 * Common English function words. A collapsed or severely under-trained model often
	 * emits only these high-frequency tokens ("the the a be the ..."), which the existing
	 * single-token-dominance check misses because no ONE token exceeds 50% — the soup is
	 * spread across several function words.
	 */
	private static final java.util.Set<String> STOPWORDS = java.util.Set.of(
			"the", "a", "an", "be", "is", "are", "was", "were", "been", "being",
			"am", "do", "does", "did", "have", "has", "had", "will", "would", "shall",
			"should", "can", "could", "may", "might", "must", "and", "or", "but", "not",
			"no", "yes", "of", "to", "in", "on", "at", "for", "with", "by", "from",
			"as", "it", "its", "this", "that", "these", "those", "there", "here",
			"we", "us", "you", "your", "they", "them", "he", "she", "his", "her",
			"i", "me", "my", "if", "then", "than", "so", "such", "what", "which",
			"who", "whom", "when", "where", "why", "how", "all", "any", "some", "each");

	private static int stopwordFraction(String t) {
		String[] words = t.split("\\s+");
		if (words.length == 0) {
			return 0;
		}
		int stopwords = 0;
		for (String w : words) {
			String n = w.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z]", "");
			if (!n.isEmpty() && STOPWORDS.contains(n)) {
				stopwords++;
			}
		}
		return (int) Math.round(100.0 * stopwords / words.length);
	}

	/**
	 * Detects "stopword soup": a non-trivial response dominated by function words with no
	 * meaningful content words. This is the signature of a model that has collapsed onto
	 * token-frequency prediction (loss above ~4 nats on English text) rather than a
	 * functioning language model. Requires at least 8 whitespace-delimited tokens and
	 * &gt;75% function words, which a legitimate sentence never meets.
	 */
	public static boolean isStopwordSoup(String t) {
		String[] words = t.split("\\s+");
		if (words.length < 8) {
			return false;
		}
		return stopwordFraction(t) > 75;
	}

	/**
	 * Structural assessment of a generated response. This is <em>structural</em>
	 * validation only: it detects empty output, control characters, invalid Unicode
	 * (unpaired surrogates), collapsed single-character output and repetitive
	 * token salad. It deliberately makes <em>no</em> claim of linguistic or semantic
	 * quality — a coherent-looking but meaningless response is NOT detected here, and
	 * the numerical baseline gate is the authoritative defence against a model that
	 * has learned nothing.
	 */
	private static final class OutputAssessment {
		final boolean pass;
		final String reason;

		OutputAssessment(boolean pass, String reason) {
			this.pass = pass;
			this.reason = reason;
		}
	}

	/** Public, testable form of the semantic gate (structural, not a semantic score). */
	public static boolean isGenerationAcceptable(String text) {
		return assessOutput(text).pass;
	}

	/**
	 * Wraps a raw validation prompt in the conversation template the trainer feeds the
	 * model ({@code ### user:\n<msg>\n\n### assistant:\n}), so generation validation
	 * evaluates the model in-distribution instead of triggering an immediate EOS on a
	 * bare prompt.
	 */
	public static String buildConversationPrompt(String userMessage) {
		String msg = userMessage == null ? "" : userMessage;
		if (!msg.endsWith("\n")) {
			msg = msg + "\n";
		}
		return "### user:\n" + msg + "\n### assistant:\n";
	}

	private static OutputAssessment assessOutput(String response) {
		if (response == null || response.trim().isEmpty()) {
			return new OutputAssessment(false, "empty response");
		}
		String t = response.trim();

		// Control characters (excluding common whitespace) are a definitive signature of
		// a broken tokenizer/model — e.g. the U+0006 token observed in the previous
		// incoherent run. This rejects such output explicitly.
		for (int i = 0; i < t.length(); i++) {
			char c = t.charAt(i);
			if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') {
				return new OutputAssessment(false,
						"control character U+" + String.format("%04X", (int) c) + " at index " + i);
			}
		}

		// Invalid Unicode (unpaired surrogates) must never be accepted as model output.
		for (int i = 0; i < t.length(); i++) {
			char c = t.charAt(i);
			if (Character.isHighSurrogate(c)
					&& (i + 1 >= t.length() || !Character.isLowSurrogate(t.charAt(i + 1)))) {
				return new OutputAssessment(false, "unpaired high surrogate at index " + i);
			}
			if (Character.isLowSurrogate(c)
					&& (i == 0 || !Character.isHighSurrogate(t.charAt(i - 1)))) {
				return new OutputAssessment(false, "unpaired low surrogate at index " + i);
			}
		}

		if (t.length() >= 4 && isSingleRepeatedChar(t)) {
			return new OutputAssessment(false,
					"repeated character '" + t.charAt(0) + "' (" + t.length() + " occurrences)");
		}
		if (isRepetitiveTokenSalad(t)) {
			return new OutputAssessment(false, "repetitive token salad (" + mostFrequentWord(t) + ")");
		}
		if (isStopwordSoup(t)) {
			return new OutputAssessment(false,
					"stopword soup (" + stopwordFraction(t) + "% function words) — model predicts only common tokens");
		}
		if (isRepeatedNgramLoop(t, 4)) {
			return new OutputAssessment(false, "repeated 4-gram loop — generation collapsed to a phrase cycle");
		}
		return new OutputAssessment(true, "non-degenerate response");
	}

	/**
	 * Detects a generation collapse into a repeated phrase cycle (e.g. "of the same set of
	 * the same set of the same set ..."). Such text is not a single repeated character and
	 * is not necessarily stopword soup, so the earlier structural checks passed it while a
	 * human immediately sees it is not readable language. A 4-gram covering ≥15% of all
	 * 4-gram positions is a robust loop signal for any normal prose.
	 */
	private static boolean isRepeatedNgramLoop(String text, int n) {
		String[] w = text.trim().toLowerCase().split("\\s+");
		if (w.length < n * 4) return false;
		java.util.Map<String, Integer> counts = new java.util.HashMap<>();
		int total = w.length - n + 1;
		for (int i = 0; i < total; i++) {
			StringBuilder sb = new StringBuilder();
			for (int j = 0; j < n; j++) {
				if (j > 0) sb.append(' ');
				sb.append(w[i + j]);
			}
			counts.merge(sb.toString(), 1, Integer::sum);
		}
		int max = 0;
		for (int c : counts.values()) max = Math.max(max, c);
		return max >= 4 && (double) max / total >= 0.15;
	}

	/**
	 * Finite worst-case fitness/loss used when a candidate fails to train (no measurable
	 * loss). Lower fitness is better; this value is far above any real training loss, so a
	 * failed candidate can never outrank a trained one while remaining JSON-serializable
	 * (org.json rejects NaN/Infinity).
	 */
	private static final double FAILED_FITNESS = 1_000_000.0;

	/** Maps a non-finite (NaN/Infinity) fitness/loss to {@link #FAILED_FITNESS}. */
	private static double finiteOrWorst(double v) {
		return Double.isFinite(v) ? v : FAILED_FITNESS;
	}

	private static String safeReadString(Path path) throws Exception {
		if (path == null || !Files.exists(path)) {
			return "";
		}
		try {
			return Files.readString(path, java.nio.charset.StandardCharsets.UTF_8);
		} catch (java.nio.charset.CharacterCodingException ex) {
			byte[] bytes = Files.readAllBytes(path);
			java.nio.charset.CharsetDecoder decoder = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
					.onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
					.onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE);
			return decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString();
		}
	}

	/**
	 * Multiplicative capacity-preference coefficient for screening fitness. See
	 * {@link #computeCandidateFitness(double, double, long)}.
	 */
	private static final double CAPACITY_FACTOR_COEF = 1e-7;

	/**
	 * Screening fitness: a blend of validation (75%) and training (25%) loss, scaled by a
	 * mild multiplicative capacity preference. Screening trains only 1-2 epochs, so every
	 * candidate is still near-uniform and raw loss differences are mostly noise — which
	 * previously let the smallest candidate that converged a hair faster win (producing the
	 * sub-functional 1.2M-parameter model). A larger candidate with a comparable loss is
	 * preferred (factor &lt; 1), so capacity headroom breaks near-ties while a genuinely
	 * lower loss still decides outright. The factor is strictly positive, so fitness can
	 * never go negative regardless of model size.
	 */
	public static double computeCandidateFitness(double valLoss, double trainLoss, long paramCount) {
		double loss = Double.isNaN(valLoss) ? trainLoss : (valLoss * 0.75) + (trainLoss * 0.25);
		double capacityFactor = 1.0 / (1.0 + Math.max(0L, paramCount) * CAPACITY_FACTOR_COEF);
		return loss * capacityFactor;
	}

	/**
	 * Resolves the loss used for numerical quality acceptance. Prefer held-out validation
	 * loss (the exported model is restored to its best-validation weights); fall back to
	 * the final training loss, then to the screening loss. Training loss alone must never
	 * be used when validation evidence exists, because training loss can keep falling while
	 * validation loss diverges (overfitting), which would let an overfit model pass the
	 * numerical gate.
	 *
	 * @param valLoss        best held-out validation loss achieved during refinement,
	 *                       or NaN when no validation was measured
	 * @param trainLoss      final training loss, or NaN when unavailable
	 * @param screeningLoss  candidate-screening loss, or NaN when unavailable
	 * @return the loss to compare against the unigram/uniform baseline, or NaN when no
	 *         finite loss evidence exists
	 */
	public static double resolveNumericalLoss(double valLoss, double trainLoss,
	                                          double screeningLoss) {
		if (Double.isFinite(valLoss)) return valLoss;
		if (Double.isFinite(trainLoss)) return trainLoss;
		if (Double.isFinite(screeningLoss)) return screeningLoss;
		return Double.NaN;
	}

	/**
	 * Centralized candidate comparison method. Lower fitness is better. Successful
	 * candidates always rank above failed ones.
	 */
	private static int compareCandidates(CandidateResult c1, CandidateResult c2) {
		if (c1 == null && c2 == null)
			return 0;
		if (c1 == null)
			return 1;
		if (c2 == null)
			return -1;

		if (c1.failed && !c2.failed)
			return 1;
		if (!c1.failed && c2.failed)
			return -1;

		int cmp = Double.compare(c1.fitness, c2.fitness);
		if (cmp != 0)
			return cmp;

		int cmpLoss = Double.compare(c1.loss, c2.loss);
		if (cmpLoss != 0)
			return cmpLoss;

		return c1.name.compareTo(c2.name);
	}

	/**
	 * Validates and normalizes candidate configurations.
	 */
	private LlmConfig normalizeCandidateConfig(LlmConfig candidate) {
		int vocabSize = Math.max(500, Math.min(100000, candidate.vocabSize));
		int embeddingSize = Math.max(64, Math.min(16384, candidate.embeddingSize));
		int layers = Math.max(1, Math.min(128, candidate.layers));
		int maxSeqLen = Math.max(64, Math.min(65536, candidate.maxSeqLen));
		int epochs = Math.max(1, Math.min(100, candidate.epochs));
		int dff = candidate.dff > embeddingSize ? candidate.dff : embeddingSize * 4;

		// Find nearest supported head count that perfectly divides embeddingSize
		int bestHead = 8;
		double minDiff = Double.MAX_VALUE;
		for (int h : SUPPORTED_HEAD_COUNTS) {
			if (embeddingSize % h == 0) {
				int diff = Math.abs(h - candidate.heads);
				if (diff < minDiff) {
					minDiff = diff;
					bestHead = h;
				}
			}
		}

		// Fallback if none of the SUPPORTED_HEAD_COUNTS divide embeddingSize perfectly
		if (embeddingSize % bestHead != 0) {
			bestHead = 2;
			int minD = Integer.MAX_VALUE;
			for (int h = 2; h <= embeddingSize; h++) {
				if (embeddingSize % h == 0) {
					int d = Math.abs(h - candidate.heads);
					if (d < minD) {
						minD = d;
						bestHead = h;
					}
				}
			}
		}

		LlmConfig normalized = new LlmConfig(vocabSize, embeddingSize, layers, bestHead, dff, maxSeqLen, epochs);
		normalized.temperature = Math.max(0.1f, Math.min(1.5f, candidate.temperature));
		normalized.topP = Math.max(0.1f, Math.min(1.0f, candidate.topP));
		normalized.topK = Math.max(10, Math.min(100, candidate.topK));
		normalized.repeatPenalty = Math.max(1.0f, Math.min(2.0f, candidate.repeatPenalty));
		normalized.learningRate = candidate.learningRate;

		if (normalized.vocabSize != candidate.vocabSize || normalized.embeddingSize != candidate.embeddingSize
				|| normalized.layers != candidate.layers || normalized.heads != candidate.heads
				|| normalized.dff != candidate.dff || normalized.maxSeqLen != candidate.maxSeqLen
				|| normalized.epochs != candidate.epochs) {
			context.log(
					String.format("[FORGE] Normalized config: %s -> %s", candidate.toString(), normalized.toString()));
		}

		return normalized;
	}

	@Override
	public OrchestratorResponse orchestrateEvolution(TaskRequest taskRequest, IterationManager iterationManager)
			throws Exception {
		// Reset the OOM-containment latch and the pressure hysteresis state at the very start
		// of the run so a prior run's abort/pressure state can never leak into this run.
		forgeOomAborted.set(false);
		memoryAdmission.resetPressure();
		lastAutoSizingBudgetBytes = -1L;
		lastAutoSizingFailureClass = null;
		lastAutoSizingFailureMessage = null;
		lastSearchFailureClass = null;
		lastSearchFailureMessage = null;
		lastSearchCandidatesJson = null;
		lastLegacyFailureClass = null;
		lastLegacyFailureMessage = null;
		lastLegacyStarted = false;
		lastSearchInterrupted = false;
		long overallForgingStartTime = System.currentTimeMillis();
		context.setStartTime(Instant.now());
		OrchestrationState state = context.getOrchestrationState();
		iterationManager.transition(SystemState.INIT, context);

		context.log("[FORGE] Darwin LLM Evolution Instance Started.");
		logGpuLifecycle("run", "start");

		// Unify the session identity: the ONE global EVO session (UUID) is authoritative.
		// The task context may carry the legacy chat id; map it to the global UUID and bind
		// the Forge training state to that same id so telemetry, uiState and the active
		// trainer all observe the single session (no Forge-specific identity is created).
		eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager forgeSessionManager =
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance();
		String rawSid = context.getSessionId();
		String globalUuid = forgeSessionManager.resolveGlobalSessionId(rawSid);
		String sid = globalUuid != null ? globalUuid : rawSid;
		eu.kalafatic.evolution.model.orchestration.ForgeSession forgeSession =
				forgeSessionManager.getOrCreateForgeSession(sid);
		if (forgeSession != null) {
			forgeSessionManager.updateStatus(sid,
					eu.kalafatic.evolution.model.orchestration.ForgeStatus.TRAINING);
		}
		eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.TrainingTelemetry mainTelemetry =
				forgeSessionManager.getTelemetry(sid);
		if (mainTelemetry != null) {
			mainTelemetry.status = "RUNNING";
			mainTelemetry.startTimeMs = overallForgingStartTime;
			mainTelemetry.addLog("INFO", "Darwin LLM Evolution Pipeline Started.");
		}

		try {
		// Load target path files or fallback to docs/
		String targetPath = getTargetPath();
		context.log("[FORGE] Selected Training Target Folder: " + targetPath);

		ForgeModelSource modelSource = ForgeModelSourceFactory.createSource(targetPath);
		context.log("[FORGE] Target Detected - Type: " + modelSource.getType() + ", Mode: " + modelSource.getForgeMode() +
				(modelSource.getParentIdentifier() != null ? ", Parent: " + modelSource.getParentIdentifier() : ""));

		// Resolve Ollama baseUrl and baseModel using the managed service
		String ollamaUrl = "http://localhost:11434";
		if (context.getOrchestrator().getOllama() != null && context.getOrchestrator().getOllama().getUrl() != null
				&& !context.getOrchestrator().getOllama().getUrl().isEmpty()) {
			ollamaUrl = context.getOrchestrator().getOllama().getUrl();
		}

		String baseModel = "llama3.2:3b";
		try {
			eu.kalafatic.evolution.controller.manager.OllamaService service = eu.kalafatic.evolution.controller.manager.OllamaManager
					.getInstance().getService(ollamaUrl);
			List<eu.kalafatic.evolution.controller.manager.OllamaModel> available = service.loadModels();
			if (available != null && !available.isEmpty()) {
				boolean foundLlama = false;
				for (eu.kalafatic.evolution.controller.manager.OllamaModel m : available) {
					if (m.getName().contains("llama3.2:3b")) {
						baseModel = m.getName();
						foundLlama = true;
						break;
					}
				}
				if (!foundLlama) {
					for (eu.kalafatic.evolution.controller.manager.OllamaModel m : available) {
						String mName = m.getName();
						if (mName != null && !mName.toLowerCase().contains("evo")) {
							baseModel = mName;
							foundLlama = true;
							break;
						}
					}
				}
				if (!foundLlama) {
					baseModel = available.get(0).getName();
				}
			}
		} catch (Exception e) {
			context.log(
					"Failed to load available models from Ollama, defaulting base to llama3.2:3b: " + e.getMessage());
		}
		context.log("[FORGE] Using base model for reference evaluation assistance: " + baseModel);

		// Load dynamic configuration from ForgeSessionManager keyed by the global EVO session
		// UUID (the same id the Forge Settings dialog persisted the dataset folders under),
		// so the configured training dataset is read and the pipeline no longer silently
		// falls back to the chat target folder.
		JSONObject uiState = forgeSessionManager.getUiState(sid);

		// No artificial dataset limits: the complete eligible dataset is consumed.
		// (Legacy uiState cap keys are intentionally ignored; streaming bounds memory.)

		// Obtain selected datasetItems from Forge configuration as authoritative source of truth
		List<eu.kalafatic.evolution.forge.data.api.source.DatasetItem> datasetItems = new ArrayList<>();
		if (uiState.has("datasets")) {
			datasetItems = eu.kalafatic.evolution.forge.data.api.source.DatasetItem.parseJsonList(uiState.get("datasets"));
		}
		if (datasetItems.isEmpty()) {
			datasetItems.add(new eu.kalafatic.evolution.forge.data.api.source.DatasetItem(true, targetPath, "FOLDER"));
		}

		// The training path consumes ALL data the selected source provides. A value of 0
		// means "no explicit target" (unlimited) — the previous 524_288_000 (500 MB)
		// default was an *acquisition* target that leaked into the training path and made
		// a fixed ~30 MB source log "Target Bytes: 524288000 / INSUFFICIENT_DATA", a
		// false alarm that never actually gated training.
		long targetUsableBytes = uiState.optLong("targetUsableBytes", uiState.optLong("minimumUsableBytes", 0L));
		eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext prepContext =
				new eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext(targetUsableBytes, context::log);

		eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService prepService =
				new eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService();

		File datasetOutputDir = new File(System.getProperty("user.home"), "workspace/datasets");
		eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult prepResult =
				prepService.prepareDatasets(datasetItems, prepContext, datasetOutputDir);

		String defaultTimestampName = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date()) + ".evodata";
		String evodataFileName = (prepResult != null && prepResult.getOutputPath() != null && !prepResult.getOutputPath().isEmpty())
				? new File(prepResult.getOutputPath()).getName() : defaultTimestampName;
		context.log("[FORGE-TRAINING] input=" + evodataFileName);

		// A failed or cancelled dataset preparation must terminate FORGE before any
		// candidate generation. Fabricating a fallback corpus is forbidden: no valid data
		// means no training. INSUFFICIENT_DATA (usable data present but below the requested
		// target size) is a warning, not a hard failure.
		if (prepResult == null
				|| prepResult.getStatus() == eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult.Status.FAILED
				|| prepResult.getStatus() == eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult.Status.CANCELLED) {
			String statusName = prepResult != null ? prepResult.getStatus().name() : "NULL";
			String reason = (prepResult != null && prepResult.getErrors() != null && !prepResult.getErrors().isEmpty())
					? String.join("; ", prepResult.getErrors())
					: "dataset preparation did not produce usable training data";
			context.log("[FORGE] Dataset preparation failed (status=" + statusName + "): " + reason);
			context.log("[FORGE] Aborting FORGE execution: no valid training data is available.");
			iterationManager.transition(SystemState.FAILED, context);
			OrchestratorResponse failResponse = new OrchestratorResponse();
			failResponse.setResultType(ResultType.CHAT);
			failResponse.setSummary("FORGE failed: no valid training data");
			failResponse.setContent("FORGE aborted before training: " + reason
					+ ". No model was trained, exported, or registered in Ollama.");
			return failResponse;
		}
		if (prepResult.getStatus() == eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult.Status.INSUFFICIENT_DATA) {
			context.log("[FORGE] Dataset preparation produced usable data but below the requested target size; continuing with available data.");
		}

		// The compiled .evodata is the ONLY input required by the EVO LLM training process.
		// A2: stream normalized records from the archive — never materialize the complete
		// normalized-sample list in JVM heap.
		java.io.File evodataFile = resolveEvodataFile(prepResult);
		this.activeEvodataFile = evodataFile;

		// Resolve the canonical content-derived dataset fingerprint once, from the .evodata
		// metadata (deterministic, no full-corpus materialization).
		this.activeDatasetFingerprint = resolveDatasetFingerprint(prepResult);

		// Basic dataset integrity/qualification admission BEFORE streaming corpus samples,
		// tokenizer construction, candidate screening or model initialization. Missing,
		// corrupt, stale or policy-blocked artifacts must fail without expensive work.
		eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.WarningPolicy earlyWarningPolicy =
				resolveForgeWarningPolicy(uiState);
		eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.Result earlyAdmission =
				eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate
						.evaluatePreTokenizer(evodataFile, earlyWarningPolicy);
		if (!earlyAdmission.isAdmitted()) {
			String reason = "Dataset qualification admission blocked training: " + earlyAdmission.summary();
			context.log("[FORGE] " + reason);
			iterationManager.transition(SystemState.FAILED, context);
			OrchestratorResponse failResponse = new OrchestratorResponse();
			failResponse.setResultType(ResultType.CHAT);
			failResponse.setSummary("FORGE blocked: dataset not qualified");
			failResponse.setContent("FORGE aborted before tokenizer/training admission: " + reason
					+ ". No model was trained, exported, or registered in Ollama.");
			return failResponse;
		}

		// Bounded-memory ingestion: build a bounded, REPRESENTATIVE tokenizer-training sample
		// (5M chars) and a bounded strided screening subset (500 records) by streaming the
		// archive entries. The sample is drawn by uniform striding across the whole dataset
		// (not as a prefix), so early, middle and late documents all contribute; the
		// tokenizer then samples that corpus in word-aligned slices across all regions for
		// BPE statistics. No complete corpus String and no complete normalized-sample list is
		// ever retained.
		final int TOKENIZER_SAMPLE_CHARS = 5_000_000;
		String corpusSample = "";
		long totalCorpusChars = 0L;
		long totalCorpusRecords = 0L;
		eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData streamedData = null;
		if (evodataFile != null && evodataFile.exists()) {
			// LEAKAGE GUARD: the tokenizer is fitted and the screening subset is drawn from the
			// TRAINING entry only. The previous version sampled data.jsonl AND val_data.jsonl,
			// so validation text influenced the vocabulary and candidate screening — a direct
			// violation of the "validation must never enter tokenizer fitting" contract.
			streamedData = new eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData(
					evodataFile, "data.jsonl");
			eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData.TextSample textSample =
					streamedData.sampleTextBounded(TOKENIZER_SAMPLE_CHARS);
			if (textSample.totalRecords == 0) {
				// Fallback for archives that only carry a validation entry. Explicitly logged;
				// never silent.
				context.log("[FORGE][LEAKAGE] data.jsonl yielded no records; falling back to all entries "
						+ "for tokenizer/screening sampling (validation cannot be excluded).");
				streamedData = new eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData(
						evodataFile, "data.jsonl", "val_data.jsonl");
				textSample = streamedData.sampleTextBounded(TOKENIZER_SAMPLE_CHARS);
			}
			corpusSample = textSample.text;
			totalCorpusChars = textSample.totalChars;
			totalCorpusRecords = textSample.totalRecords;
			context.log("[FORGE-TOKENIZER] Corpus sample: " + corpusSample.length()
					+ " chars from " + textSample.totalRecords + " training records (uniform striding, validation excluded)");
		}

		MarkdownCleaner cleaner = new MarkdownCleaner();
		String cleanCorpus = cleaner.clean(corpusSample);
		corpusSample = null; // release the accumulated buffer
		// Capture the tokenizer sample size BEFORE cleanCorpus is released prior to
		// refinement; training-report.json used cleanCorpus.length() afterwards, which
		// threw a NullPointerException and silently lost the whole report.
		final int tokenizerSampleChars = cleanCorpus.length();
		final int cleanCorpusChars = (int) Math.min(Integer.MAX_VALUE, totalCorpusChars);

		// Representative strided screening subset (deterministic, bounded). The previous
		// fixed 500-record cap produced ~52 optimizer steps per candidate on a 30MB corpus,
		// so 0.17% differences in tiny validation loss decided the final architecture.
		// The subset is now sized from the archive's measured average record length toward
		// a fixed screening character budget (~2M chars ≈ 0.75M tokens), bounded by a
		// compute/memory ceiling and never exceeding the available record count.
		int screeningSampleCap = resolveScreeningSampleCap(totalCorpusRecords, totalCorpusChars);
		List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> normSamples =
				streamedData != null ? streamedData.sampleBounded(screeningSampleCap) : Collections.emptyList();
		context.log("[FORGE][SCREENING] Representative sample records=" + normSamples.size()
				+ " cap=" + screeningSampleCap + " totalRecords=" + totalCorpusRecords
				+ " totalChars=" + totalCorpusChars);

		if (normSamples.isEmpty() || cleanCorpusChars == 0) {
			// Defensive guard: preparation reported success but the archive yielded no records.
			context.log("[FORGE] Prepared dataset contains no normalized samples. Aborting.");
			iterationManager.transition(SystemState.FAILED, context);
			OrchestratorResponse failResponse = new OrchestratorResponse();
			failResponse.setResultType(ResultType.CHAT);
			failResponse.setSummary("FORGE failed: no training samples");
			failResponse.setContent("FORGE aborted before training: the prepared dataset contained no normalized samples.");
			return failResponse;
		}

		// Release the full in-memory normalized-sample lists now that the bounded tokenizer
		// sample and screening subset have been extracted; the archive is canonical (A2).
		if (prepResult != null) {
			prepResult.releaseInMemorySamples();
		}

		context.log("[FORGE] Tokenizer training sample built (" + cleanCorpus.length()
				+ " chars); full corpus " + cleanCorpusChars + " chars (streamed, no truncation).");
		logMemory("dataset-sampled");

		// Resolve generations count from prompt instructions (preferredMaxIterations)
		// or default to 5
		int generations = 5;
		if (context.getOrchestrator().getAiChat() != null
				&& context.getOrchestrator().getAiChat().getPromptInstructions() != null) {
			generations = context.getOrchestrator().getAiChat().getPromptInstructions().getPreferredMaxIterations();
		}
		if (generations <= 1) {
			generations = 5; // default to 5 generations
		}
		// The Forge Settings dialog writes an explicit generations value; honor it.
		if (uiState.has("generations") && uiState.optInt("generations", -1) > 0) {
			generations = uiState.optInt("generations");
			context.log("[FORGE] Generations configured from forge settings: " + generations);
		}

		boolean forceSolution = false;
		if (context.getOrchestrationState().getMetadata().containsKey("forceSolution")) {
			forceSolution = true;
		}
		if (taskRequest != null && taskRequest.getPrompt() != null) {
			String promptLower = taskRequest.getPrompt().toLowerCase().trim();
			if (promptLower.contains("force solution")) {
				forceSolution = true;
				context.getOrchestrationState().getMetadata().put("forceSolution", true);
			}
		}

		if (forceSolution) {
			generations = 1;
			context.log(
					"[FORGE] [STABILITY] Force Solution detected! Accelerating evolutionary search: generations set to 1, pruning candidate count, and reducing epochs to 1.");
		}

		context.log("[FORGE] Darwin LLM configured for " + generations + " evolution generations.");

		// Resolve model architecture. Forge AUTONOMOUSLY derives the vocabulary, architecture
		// and epochs from the measured dataset size and available memory (no fixed tiers, no
		// manual config). An explicit preset chosen in the Forge Settings dialog still works
		// as an override, but a size name in the prompt is a legacy template artifact and must
		// NOT force a fixed architecture.
		String modelSizeName = uiState.optString("modelSize", "").toUpperCase();

		// "SMALL" (and its display-name form "Small (50M)") is the legacy 48.9M preset
		// that predates autonomous sizing and is demonstrably inappropriate for a
		// data-driven choice on small corpora. Treat it as AUTO so a legacy persisted
		// "SMALL" default never forces a fixed architecture. A genuinely larger fixed
		// size (MEDIUM/LARGE/…) remains an explicit override.
		boolean isLegacySmall = "SMALL".equalsIgnoreCase(modelSizeName)
				|| modelSizeName.startsWith("SMALL");
		boolean explicitModelSize = !modelSizeName.isEmpty()
				&& !"AUTO".equalsIgnoreCase(modelSizeName)
				&& !isLegacySmall;

		// Measure the dataset size for autonomous sizing.
		long estimatedTokens = 0L;
		if (prepResult != null && prepResult.getEstimatedTokens() > 0) {
			estimatedTokens = prepResult.getEstimatedTokens();
		}
		if (estimatedTokens <= 0) {
			estimatedTokens = Math.max(1L, cleanCorpusChars / 4L);
		}
		long memoryBudgetBytes = Runtime.getRuntime().maxMemory();
		long autoSizingTokens = estimatedTokens;
		long measuredSampleTokens = 0L;
		long measuredCorpusTokensEstimate = 0L;
		String tokenCountMethod = "preparation-estimate (word-count * 1.3 heuristic)";

		ForgeAutoConfigurator.Config autoConfig = null;
		ModelSizePreset.Size selectedPreset = null;

		if (!explicitModelSize) {
			autoConfig = resolveAutoConfiguration(estimatedTokens, memoryBudgetBytes, cleanCorpus, cleanCorpusChars);
			// The preparation token count is a word-count heuristic. Once the provisional
			// tokenizer has been trained for the AUTO-proposed vocabulary, measure actual
			// tokenizer tokens on the representative uniform sample and rescale by total
			// corpus characters; re-size the architecture with the measured token estimate
			// while keeping the tokenizer identity fixed.
			if (autoConfig != null && !modelSource.isPretrained() && cleanCorpus != null
					&& !cleanCorpus.isEmpty() && cleanCorpusChars > 0 && autoConfig.vocabSize > 0) {
				try {
					SimpleBPETokenizer provisionalTokenizer =
							getOrCreateCachedTokenizer(cleanCorpus, autoConfig.vocabSize, modelSource);
					measuredSampleTokens = provisionalTokenizer.encodeToIntArray(cleanCorpus).length;
					if (measuredSampleTokens > 0) {
						measuredCorpusTokensEstimate = Math.max(1L, Math.round(
								(double) measuredSampleTokens * (double) cleanCorpusChars
										/ Math.max(1, cleanCorpus.length())));
						autoSizingTokens = measuredCorpusTokensEstimate;
						tokenCountMethod = "actual-tokenizer-sample-extrapolation ("
								+ measuredSampleTokens + " tokens / " + cleanCorpus.length()
								+ " cleaned sample chars -> " + cleanCorpusChars + " corpus chars)";
						ForgeAutoConfigurator.Config refined = resolveAutoConfiguration(
								measuredCorpusTokensEstimate, memoryBudgetBytes, cleanCorpus,
								cleanCorpusChars, autoConfig.vocabSize);
						if (refined != null) {
							autoConfig = refined;
							lastAutoSizingFailureClass = null;
							lastAutoSizingFailureMessage = null;
						} else {
							context.log("[FORGE][AUTO] Refined sizing found no candidate; retaining preliminary "
									+ "resource-feasible configuration " + autoConfig);
							lastAutoSizingFailureClass = null;
							lastAutoSizingFailureMessage = null;
						}
						context.log("[FORGE][AUTO] Token count refined: preparation-estimate=" + estimatedTokens
								+ ", measured-sample-tokens=" + measuredSampleTokens
								+ ", sample-chars=" + cleanCorpus.length()
								+ ", measured-corpus-estimate=" + measuredCorpusTokensEstimate
								+ " (actual tokenizer vocab=" + provisionalTokenizer.getVocabSize() + ")");
					}
				} catch (Exception measuredEx) {
					context.log("[FORGE][AUTO] Actual-tokenizer token measurement failed ("
							+ measuredEx.getMessage() + "); keeping preparation token estimate="
							+ estimatedTokens);
				}
			}
			if (autoConfig == null) {
				JSONObject autoDetails = new JSONObject();
				autoDetails.put("architectureSource", "AUTO");
				autoDetails.put("autoSizingTokens", autoSizingTokens);
				autoDetails.put("tokenCountMethod", tokenCountMethod);
				autoDetails.put("vramBudgetBytes", lastAutoSizingBudgetBytes);
				autoDetails.put("vramFreeBytes", memoryAdmission.snapshot().vramFree);
				autoDetails.put("failureClass", lastAutoSizingFailureClass != null
						? lastAutoSizingFailureClass.name() : TrainingFailureClass.RESOURCE_UNAVAILABLE.name());
				return abortForgeBeforeTraining(sid, iterationManager, "auto-sizing",
						lastAutoSizingFailureClass != null ? lastAutoSizingFailureClass
								: TrainingFailureClass.RESOURCE_UNAVAILABLE,
						lastAutoSizingFailureMessage != null ? lastAutoSizingFailureMessage
								: "No feasible AUTO configuration", autoDetails);
			}
			context.log("[FORGE][AUTO] Autonomous configuration derived from dataset (tokens=" + autoSizingTokens
					+ ", method=" + tokenCountMethod + "): " + autoConfig.rationale);
		} else {
			for (ModelSizePreset.Size s : ModelSizePreset.Size.values()) {
				if (s.name().equalsIgnoreCase(modelSizeName) || s.getDisplayName().toUpperCase().contains(modelSizeName)
						|| modelSizeName.contains(s.name())) {
					selectedPreset = s;
					break;
				}
			}
			if (selectedPreset == null) {
				selectedPreset = ModelSizePreset.Size.SMALL;
			}
		}

		int pVocabSize;
		int pEmbedSize;
		int pLayers;
		int pHeads;
		int pDff;
		int pMaxSeqLen;
		int defaultProfileEpochs;
		if (autoConfig != null) {
			pVocabSize = autoConfig.vocabSize;
			pEmbedSize = autoConfig.dModel;
			pLayers = autoConfig.numBlocks;
			pHeads = autoConfig.numHeads;
			pDff = autoConfig.dff;
			pMaxSeqLen = autoConfig.maxSeqLen;
			defaultProfileEpochs = autoConfig.epochs;
		} else {
			pVocabSize = selectedPreset.getVocabSize() > 0 ? selectedPreset.getVocabSize() : 8000;
			pEmbedSize = selectedPreset.getDModel() > 0 ? selectedPreset.getDModel() : 384;
			pLayers = selectedPreset.getNumBlocks() > 0 ? selectedPreset.getNumBlocks() : 6;
			pHeads = selectedPreset.getNumHeads() > 0 ? selectedPreset.getNumHeads() : 8;
			pDff = selectedPreset.getDff() > 0 ? selectedPreset.getDff() : 1024;
			pMaxSeqLen = selectedPreset.getMaxSeqLen() > 0 ? selectedPreset.getMaxSeqLen() : 128;

			// Deterministic epoch resolution for explicit presets (SMALL=4, DEFAULT=4,
			// LARGE=10). Do not silently inherit 64 from unconfigured uiState.
			if (selectedPreset == ModelSizePreset.Size.SMALL) {
				defaultProfileEpochs = Profile.SMALL.epochs; // 4
			} else if (selectedPreset == ModelSizePreset.Size.NANO || selectedPreset == ModelSizePreset.Size.MICRO) {
				defaultProfileEpochs = 2;
			} else if (selectedPreset == ModelSizePreset.Size.TINY) {
				defaultProfileEpochs = Profile.DEFAULT.epochs; // 4
			} else if (selectedPreset == ModelSizePreset.Size.MEDIUM) {
				defaultProfileEpochs = Profile.LARGE.epochs; // 10
			} else {
				defaultProfileEpochs = 6;
			}
		}

		EpochDecision epochDecision = resolveEpochDecision(defaultProfileEpochs, autoConfig != null, uiState);
		int pEpochs = epochDecision.effectiveEpochs;
		boolean userEpochOverride = epochDecision.overrideApplied;
		String epochOverrideSource = epochDecision.source;
		// Propagate an explicit user epoch override into the AUTO configuration with its
		// exact provenance (never a fabricated hardcoded source).
		if (autoConfig != null && userEpochOverride && autoConfig.epochs != pEpochs) {
			int autoEpochsBefore = autoConfig.autoEpochs > 0 ? autoConfig.autoEpochs : autoConfig.epochs;
			autoConfig = applyEpochOverride(autoConfig, true, pEpochs, epochOverrideSource);
			epochOverrideSource = autoConfig.epochOverrideSource;
			context.log("[FORGE][AUTO] Explicit epoch override applied: " + autoEpochsBefore
					+ " -> " + autoConfig.epochs + " epoch(s) (AUTO-selected=" + autoEpochsBefore
					+ ", requested=" + epochDecision.requestedEpochs
					+ ", effective=" + autoConfig.epochs + ", source=" + autoConfig.epochOverrideSource + ")");
		} else if (autoConfig != null) {
			context.log("[FORGE][AUTO] Epoch resolution: AUTO-selected=" + epochDecision.derivedEpochs
					+ ", requested=" + epochDecision.requestedEpochs
					+ ", effective=" + pEpochs
					+ ", overrideApplied=" + userEpochOverride
					+ ", source=" + epochOverrideSource);
		}

		if (autoConfig == null && taskRequest != null && taskRequest.getPrompt() != null) {
			java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)(?:epochs?|iterations?)\\s*[:=]\\s*(\\d+)").matcher(taskRequest.getPrompt());
			if (m.find()) {
				try {
					pEpochs = Integer.parseInt(m.group(1));
					userEpochOverride = true;
					epochOverrideSource = "prompt.epochs";
				} catch (Exception ignored) {}
			}
		}

		if (modelSource.isPretrained() && modelSource.getForgeTarget().getArtifact() != null) {
			EvoModelArtifact parentArtifact = modelSource.getForgeTarget().getArtifact();
			pVocabSize = parentArtifact.getVocabSize();
			pEmbedSize = parentArtifact.getEmbeddingSize();
			pLayers = parentArtifact.getLayers();
			pHeads = parentArtifact.getHeads();
			pDff = parentArtifact.getDff();
			pMaxSeqLen = parentArtifact.getMaxSeqLen();
			context.log(String.format("[FORGE] Using pretrained parent model architecture: Vocab: %d, Embed: %d, Layers: %d, Heads: %d, DFF: %d, MaxSeqLen: %d",
					pVocabSize, pEmbedSize, pLayers, pHeads, pDff, pMaxSeqLen));
		}

		context.log(String.format(
				"[FORGE] Model configuration: %s -> Vocab: %d, Embed: %d, Layers: %d, Heads: %d, DFF: %d, MaxSeqLen: %d | Effective Epochs: %d (Override: %b%s)",
				(autoConfig != null ? "AUTO (derived from dataset)" : selectedPreset.name() + " (" + selectedPreset.getDisplayName() + ")"),
				pVocabSize, pEmbedSize, pLayers, pHeads, pDff, pMaxSeqLen, pEpochs, userEpochOverride,
				", source=" + epochOverrideSource
						+ (autoConfig != null ? ", AUTO-selected epochs=" + autoConfig.autoEpochs
								+ ", overrideSource=" + autoConfig.epochOverrideSource : "")));

		// Publish the resolved (initial) architecture so the live monitor never shows a
		// preset default for a Model-Auto run. Updated again with the exact winner model.
		try {
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().updateModelInfo(
					context.getSessionId(), parameterCountFor(pVocabSize, pEmbedSize, pLayers, pDff),
					pVocabSize, pEmbedSize, pLayers, pHeads, pMaxSeqLen, -1);
		} catch (Exception ignored) {}

		// ------------------------------------------------------------------
		// Dataset qualification + tokenizer compatibility admission gate.
		// Preparation success is NOT training suitability: Forge may proceed only when
		// the canonical .evodata carries a valid QUALIFIED report (or an explicitly
		// configured policy allowing QUALIFIED_WITH_WARNINGS). Missing, malformed,
		// NOT_EVALUATED, REQUIRES_REVIEW and REJECTED reports are blocked.
		// ------------------------------------------------------------------
		String tokenizerQualificationFailure = null;
		try {
			SimpleBPETokenizer qualificationTokenizer = getOrCreateCachedTokenizer(cleanCorpus, pVocabSize, modelSource);
			if (prepResult != null && prepResult.getArtifact() != null) {
				// Equivalent tokenizer compatibility rule to ForgeOrchestratorImpl: a
				// pre-existing declared tokenizer mismatch must not be silently overwritten.
				prepResult.getArtifact().validateTokenizerCompatibility(
						"SimpleBPETokenizer", qualificationTokenizer.getVocabSize());
			}
			java.util.List<String> specialTokens = java.util.Arrays.asList(
					"<unk>", "<s>", "</s>", "<pad>", "<eos>", "<bos>",
					"<|im_start|>", "<|im_end|>", "<|endoftext|>");
			org.json.JSONObject updatedReport = evodataFile != null && evodataFile.exists()
					? eu.kalafatic.evolution.forge.data.impl.service.DatasetQualificationEvaluator
							.evaluateTokenizerAndUpdateArtifact(evodataFile, qualificationTokenizer,
									"SimpleBPETokenizer", "2.0", specialTokens, pMaxSeqLen)
					: null;
			if (prepResult != null && prepResult.getArtifact() != null) {
				if (updatedReport != null) {
					prepResult.getArtifact().setQualificationReport(updatedReport);
				}
				prepResult.getArtifact().setTokenizerIdentity("SimpleBPETokenizer", "2.0",
						qualificationTokenizer.getVocabSize(), specialTokens);
			}
			if (updatedReport == null
					|| updatedReport.optJSONObject("tokenizerCompatibility") == null
					|| !"EVALUATED".equals(updatedReport.optJSONObject("tokenizerCompatibility")
							.optString("status", ""))) {
				tokenizerQualificationFailure = "tokenizer compatibility evaluation was not performed or returned NOT_EVALUATED";
			}
		} catch (Exception qe) {
			tokenizerQualificationFailure = "tokenizer compatibility evaluation failed: " + qe.getMessage();
			context.log("[FORGE-QUALIFICATION] " + tokenizerQualificationFailure);
		}
		if (tokenizerQualificationFailure != null) {
			String reason = "Dataset qualification admission blocked training: " + tokenizerQualificationFailure;
			context.log("[FORGE] " + reason);
			iterationManager.transition(SystemState.FAILED, context);
			OrchestratorResponse failResponse = new OrchestratorResponse();
			failResponse.setResultType(ResultType.CHAT);
			failResponse.setSummary("FORGE blocked: tokenizer qualification not evaluated");
			failResponse.setContent("FORGE aborted before tokenizer/training admission: " + reason
					+ ". No model was trained, exported, or registered in Ollama.");
			return failResponse;
		}

		eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.WarningPolicy warningPolicy =
				resolveForgeWarningPolicy(uiState);
		eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.Result qualificationAdmission =
				eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.evaluate(evodataFile, warningPolicy);
		context.log("[FORGE-QUALIFICATION] " + qualificationAdmission.summary()
				+ " [warningPolicy=" + warningPolicy.getProvenance()
				+ ", explicit=" + warningPolicy.isAllowWarnings()
				+ ", allowedCategories=" + (warningPolicy.getAllowedCategories().isEmpty() ? "all-advisory" : warningPolicy.getAllowedCategories()) + "]");
		if (qualificationAdmission.getWarnings() != null && !qualificationAdmission.getWarnings().isEmpty()) {
			context.log("[FORGE-QUALIFICATION] warnings=" + qualificationAdmission.getWarnings());
		}
		if (!qualificationAdmission.isAdmitted()) {
			String reason = "Dataset qualification admission blocked training: " + qualificationAdmission.summary();
			context.log("[FORGE] " + reason);
			context.log("[FORGE] Aborting FORGE execution: dataset is not qualified for training.");
			iterationManager.transition(SystemState.FAILED, context);
			OrchestratorResponse failResponse = new OrchestratorResponse();
			failResponse.setResultType(ResultType.CHAT);
			failResponse.setSummary("FORGE blocked: dataset not qualified");
			failResponse.setContent("FORGE aborted before tokenizer/training admission: " + reason
					+ ". No model was trained, exported, or registered in Ollama.");
			return failResponse;
		}
		String plannedFingerprint = prepResult != null && prepResult.getArtifact() != null
				? prepResult.getArtifact().getDatasetFingerprint() : null;
		if (qualificationAdmission.getArtifactFingerprint() == null
				|| (plannedFingerprint != null && !plannedFingerprint.isEmpty()
					&& !qualificationAdmission.getArtifactFingerprint().equals(plannedFingerprint))) {
			String reason = "Dataset qualification admission fingerprint mismatch/race: admitted="
					+ qualificationAdmission.getArtifactFingerprint() + ", planned=" + plannedFingerprint;
			context.log("[FORGE] " + reason);
			iterationManager.transition(SystemState.FAILED, context);
			OrchestratorResponse failResponse = new OrchestratorResponse();
			failResponse.setResultType(ResultType.CHAT);
			failResponse.setSummary("FORGE blocked: artifact fingerprint race");
			failResponse.setContent("FORGE aborted before training: " + reason);
			return failResponse;
		}
		this.activeDatasetFingerprint = qualificationAdmission.getArtifactFingerprint();

		// Initial Candidates based on selected preset
		List<LlmConfig> candidates = new ArrayList<>();
		if (forceSolution) {
			LlmConfig fastConfig = new LlmConfig(pVocabSize, pEmbedSize, pLayers, pHeads, pDff, pMaxSeqLen, 1);
			candidates.add(fastConfig);
		} else {
			int expansionValue = getExpansionValue();
			int branchingLimit = uiState.optInt("candidatesPerGeneration", -1) >= 2 ? 2 : ((expansionValue > 5) ? 2 : 1);
			candidates.add(new LlmConfig(pVocabSize, pEmbedSize, pLayers, pHeads, pDff, pMaxSeqLen, pEpochs));
			if (branchingLimit >= 2) {
				candidates.add(new LlmConfig(pVocabSize, pEmbedSize, pLayers + 1, pHeads, pDff, pMaxSeqLen, pEpochs));
			}
		}

		for (int i = 0; i < candidates.size(); i++) {
			candidates.set(i, normalizeCandidateConfig(candidates.get(i)));
		}

		int estCandidateRuns = generations * candidates.size();
		int estWinnerRuns = 1;
		context.log(String.format("[FORGE-PIPELINE] Starting Evolution Search. Generations: %d | Candidates/Gen: %d | Total Candidate Evaluation Runs: %d | Winner Refinement Runs: %d",
				generations, candidates.size(), estCandidateRuns, estWinnerRuns));

		CandidateResult overallWinner = null;
		List<String> logs = new ArrayList<>();
		List<JSONObject> genReports = new ArrayList<>();
		int startGen = 1;

		if (context.getMetadata().containsKey("forge_resume_gen")) {
			startGen = (Integer) context.getMetadata().get("forge_resume_gen");
			overallWinner = (CandidateResult) context.getMetadata().get("forge_overall_winner");
			logs = (List<String>) context.getMetadata().get("forge_logs");
			genReports = (List<JSONObject>) context.getMetadata().get("forge_gen_reports");
			candidates = (List<LlmConfig>) context.getMetadata().get("forge_candidates");
		}

		// Re-check canonical artifact identity immediately before entering candidate training.
		{
			File fpCheck = evodataFile;
			String currentFp = eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact
					.readDatasetFingerprintMetadataOnly(fpCheck);
			if (currentFp == null || !currentFp.equals(this.activeDatasetFingerprint)) {
				String reason = "Canonical artifact changed after admission (fingerprint mismatch/race): expected="
						+ this.activeDatasetFingerprint + ", current=" + currentFp;
				context.log("[FORGE] " + reason);
				iterationManager.transition(SystemState.FAILED, context);
				OrchestratorResponse failResponse = new OrchestratorResponse();
				failResponse.setResultType(ResultType.CHAT);
				failResponse.setSummary("FORGE blocked: artifact fingerprint race");
				failResponse.setContent("FORGE aborted before training: " + reason);
				return failResponse;
			}
		}

		// AUTO mode runs the autonomous multi-candidate search (screening → promotion →
		// refinement → final selection) instead of the single-candidate evolution loop. The
		// search executes real training through the production GPU/CPU runners.
		boolean autoSearchDone = false;
		if (autoConfig != null && !forceSolution) {
			context.log("[FORGE-PIPELINE] AUTO mode: invoking autonomous multi-candidate search.");
			CandidateResult searchWinner = runAutonomousCandidateSearch(cleanCorpus, normSamples, autoConfig,
					modelSource, autoSizingTokens, cleanCorpusChars);
			if (searchWinner != null) {
				overallWinner = searchWinner;
				autoSearchDone = true;
				context.log("[FORGE][SEARCH] Autonomous search selected winner " + searchWinner.config
						+ " (loss " + String.format("%.4f", searchWinner.loss) + ")");
				// Release the in-memory normalized sample list (~300 MB for Cosmopedia); the
				// final refinement streams from the .evodata archive, not from this list.
				normSamples = null;
			} else {
				// Non-repeating, resource-aware fallback already ran inside the search; if it
				// still produced no usable candidate, terminate cleanly instead of repeating
				// the same unadmitted configuration in the single-candidate flow.
				TrainingFailureClass cls = lastSearchFailureClass != null
						? lastSearchFailureClass : TrainingFailureClass.TRAINING_FAILED;
				String reason = lastSearchFailureMessage != null
						? lastSearchFailureMessage
						: "autonomous candidate search produced no usable candidate";
				JSONObject details = new JSONObject();
				details.put("architectureSource", "AUTO");
				details.put("vramBudgetBytes", lastAutoSizingBudgetBytes);
				details.put("searchFailureClassification", cls.name());
				if (lastSearchCandidatesJson != null) {
					try {
						details.put("candidates", new JSONArray(lastSearchCandidatesJson));
					} catch (Exception ignored) {
					}
				}
				return abortForgeBeforeTraining(sid, iterationManager, "candidate-search", cls, reason, details);
			}
		}

		for (int gen = startGen; gen <= generations && !autoSearchDone; gen++) {
			long genStartTime = System.currentTimeMillis();
			context.log("[FORGE] --- GENERATION " + gen + " ---");
			if (mainTelemetry != null) {
				mainTelemetry.currentEpoch = gen;
				mainTelemetry.totalEpochs = generations;
				mainTelemetry.addLog("INFO", String.format("Generation %d/%d search initiated.", gen, generations));
			}
			logs.add("Generation " + gen + "\n");
			EvolutionProgressPublisher.startIteration(context, gen, gen, "forge-lineage", 1, generations, 1, 3);
			EvolutionProgressPublisher.updateStage(context, EvolutionStage.GENERATE_BRANCH);

			// Sync the initial active branch statuses
			List<EvolutionProgressEvent.BranchStatus> branchStatuses = new ArrayList<>();
			char bChar = 'A';
			for (LlmConfig config : candidates) {
				EvolutionProgressEvent.BranchStatus bs = new EvolutionProgressEvent.BranchStatus();
				bs.setId("gen_" + gen + "_candidate_" + bChar);
				bs.setStrategy("Candidate " + bChar + " (" + config + ")");
				bs.setStatus("active");
				bs.setScore(0.0);
				branchStatuses.add(bs);
				bChar++;
			}
			EvolutionProgressPublisher.syncBranches(context, branchStatuses);

			// Publish initial [DARWIN_BRANCHES] JSON payload to UI for real-time
			// visualization
			JSONObject branchesJson = new JSONObject();
			branchesJson.put("iteration", gen);
			branchesJson.put("minIterations", 1);
			branchesJson.put("maxIterations", generations);
			branchesJson.put("branchingLimit", candidates.size());
			branchesJson.put("minBranchingLimit", 1);
			JSONArray branchesArr = new JSONArray();
			bChar = 'A';
			for (LlmConfig config : candidates) {
				JSONObject bObj = new JSONObject();
				bObj.put("id", "gen_" + gen + "_candidate_" + bChar);
				bObj.put("strategy", "Candidate " + bChar + " (" + config + ")");
				bObj.put("status", "active");
				bObj.put("score", 0.0);
				branchesArr.put(bObj);
				bChar++;
			}
			branchesJson.put("branches", branchesArr);
			context.log("[DARWIN_BRANCHES] " + branchesJson.toString());

			List<CandidateResult> results = new ArrayList<>();
			boolean resumedResults = false;
			if (context.getMetadata().containsKey("forge_current_results")) {
				results = (List<CandidateResult>) context.getMetadata().remove("forge_current_results");
				resumedResults = true;
			}

			int candIndex = 0;

			if (!resumedResults) {
				for (LlmConfig config : candidates) {
					char candChar = (char) ('A' + candIndex);
					String candidateId = "gen_" + gen + "_candidate_" + candChar;
					String candidateName = "Candidate " + candChar;
					context.log("[FORGE] Evaluating " + candidateName + " (" + config + ")...");
					logs.add(candidateName + "\nEvaluating...\n");

					EvolutionProgressPublisher.updateActiveModel(context, "evo-candidate",
							"Evaluating " + candidateName);
					EvolutionProgressPublisher.updateBranchStatus(context, candidateId,
							candidateName + " (" + config + ")", "verifying", null);

					// Publish verifying status update to [DARWIN_BRANCHES] D3.js visualization
					// graph
					JSONObject verifyingBranchesJson = new JSONObject();
					verifyingBranchesJson.put("iteration", gen);
					JSONArray verifyingBranchesArr = new JSONArray();
					char bCharVerify = 'A';
					for (int i = 0; i < candidates.size(); i++) {
						JSONObject bObj = new JSONObject();
						String bId = "gen_" + gen + "_candidate_" + bCharVerify;
						bObj.put("id", bId);
						bObj.put("strategy", "Candidate " + bCharVerify + " (" + candidates.get(i) + ")");
						if (bId.equals(candidateId)) {
							bObj.put("status", "verifying");
							bObj.put("score", 0.0);
						} else if (i < candIndex) {
							double completedScore = Math.max(0.01, 1.0 / (1.0 + results.get(i).fitness));
							bObj.put("status", "completed");
							bObj.put("score", completedScore);
						} else {
							bObj.put("status", "active");
							bObj.put("score", 0.0);
						}
						verifyingBranchesArr.put(bObj);
						bCharVerify++;
					}
					verifyingBranchesJson.put("branches", verifyingBranchesArr);
					context.log("[DARWIN_BRANCHES] " + verifyingBranchesJson.toString());

					long startTime = System.currentTimeMillis();
					double nativeLoss = Double.NaN;
					long paramCount = 0;
					double nativeFitness = Double.NaN;
					double ollamaReferenceScore = 0.0;
					boolean candFailed = false;
					String candFailureReason = null;
					TrainingFailureClass candFailureClass = null;
					boolean candStarted = false;

					// Path A: EVERY candidate is trained and evaluated using its own native
					// EvoLlmModel.
					boolean nativeSuccess = false;
					List<float[]> candTrainedWeights = null;
					try {
						CandidateTrainingResult trainingResult = runOfflineTraining(cleanCorpus, normSamples, config, modelSource);
						nativeLoss = trainingResult.loss;
						paramCount = trainingResult.paramCount;
						nativeFitness = trainingResult.fitness;
						candTrainedWeights = trainingResult.trainedWeights;
						nativeSuccess = true;
						candStarted = true;
						candFailureClass = TrainingFailureClass.SUCCESS;
					} catch (Exception e) {
						// OOM containment: an abort during candidate screening stops the whole
						// search, not just this candidate (otherwise we would keep training new
						// candidates into a saturated heap).
						if (forgeOomAborted.get()) {
							throw new IllegalStateException(
									"[FORGE-OOM-CONTAINMENT] Aborting evolution due to CRITICAL heap pressure during candidate screening.", e);
						}
						candFailureClass = TrainingFailureClassifier.forThrowable(e, false);
						candStarted = e instanceof GpuAdmissionBlockedException ? false
								: !(e.getMessage() != null && e.getMessage().contains("Training has NOT started"));
						lastLegacyFailureClass = candFailureClass;
						lastLegacyFailureMessage = e.getMessage();
						lastLegacyStarted = candStarted;
						context.log("[FORGE] Candidate training FAILED for " + candidateName
								+ " classification=" + candFailureClass + " started=" + candStarted
								+ " (trainingStatus=FAILED, validationStatus=NOT_EXECUTED): " + e.getMessage());
						nativeLoss = Double.NaN;
						nativeFitness = Double.NaN;
						paramCount = 0;
						candFailed = true;
						candFailureReason = e.getMessage();
					}
					logCandidateReport(config.toString(), "legacy-candidate", candFailed ? "FAILED" : "COMPLETED",
							candFailureClass, candStarted, 0, nativeLoss, Double.NaN, candFailureReason, 0L);

					long durationMs = System.currentTimeMillis() - startTime;

					// Path B: Optional reference evaluation via Ollama is performed only if explicitly enabled
					// and candidateFitness strictly relies on native fitness
					boolean enableOllamaRef = uiState.optBoolean("enableOllamaRef", false) ||
							Boolean.TRUE.equals(context.getMetadata().get("enable_ollama_ref"));
					if (enableOllamaRef) {
						try {
							String validationPrompt = "Based on this project documentation:\n\n"
									+ safePreview(cleanCorpus, 1000)
									+ "\n\nSummarize the core architecture in exactly two concise sentences.";

							String responseText = queryOllama(ollamaUrl, baseModel, validationPrompt, config);

							// Calculate reference score purely for diagnostic logging and metadata reports
							double keywordMatchCount = 0;
							String[] keywords = { "evolution", "personal", "economical", "political", "orchestrator",
									"darwin", "genome", "model", "forge", "java", "task" };
							String lowerResponse = responseText.toLowerCase();
							for (String kw : keywords) {
								if (lowerResponse.contains(kw)) {
									keywordMatchCount += 1.0;
								}
							}
							double contentLoss = 5.0 / (1.0 + keywordMatchCount);
							if (responseText.trim().isEmpty()) {
								contentLoss = 10.0;
							}
							double lengthPenalty = 0.0;
							int len = responseText.length();
							if (len < 50) {
								lengthPenalty = 3.0;
							} else if (len > 800) {
								lengthPenalty = (len - 800) * 0.01;
							}
							ollamaReferenceScore = contentLoss + lengthPenalty;
						} catch (InterruptedException ex) {
							context.log("[FORGE] Ollama protocol query was interrupted. Restoring interrupt status.");
							Thread.currentThread().interrupt();
						} catch (Exception ex) {
							context.log("[FORGE] Optional Ollama reference query skipped: " + ex.getMessage());
						}
					}

					// Candidate Selection / Fitness MUST strictly equal nativeFitness (which
					// includes both train & validation losses)
					// Ollama score does NOT participate in evolutionary ranking.
					double candidateFitness = nativeFitness;

					// A failed candidate is excluded from ranking via its `failed` flag; its
					// fitness only surfaces in logs and JSON. Coerce non-finite values to a
					// finite worst-case score so a failed candidate never aborts the forge
					// loop with "JSON does not allow non-finite numbers".
					if (Double.isNaN(candidateFitness) || Double.isInfinite(candidateFitness))
						candidateFitness = FAILED_FITNESS;

					String ollamaRefDisplay = enableOllamaRef ? String.format("%.4f", ollamaReferenceScore) : "N/A (disabled)";
					context.log(String.format(
							"[FORGE] Completed %s. Native Val Loss: %.4f, Params: %d, Ollama Ref Loss: %s, Duration: %d ms, Candidate Fitness: %.4f",
							candidateName, nativeLoss, paramCount, ollamaRefDisplay, durationMs, candidateFitness));
					logs.add(String.format("Loss %.4f\n-----------------\n", nativeLoss));

					double uiScore = Math.max(0.01, 1.0 / (1.0 + candidateFitness));
					EvolutionProgressPublisher.updateBranchStatus(context, candidateId,
							candidateName + " (" + config + ")", "scoring", uiScore);

					// Publish scoring update to [DARWIN_BRANCHES] D3.js visualization graph
					JSONObject scoringBranchesJson = new JSONObject();
					scoringBranchesJson.put("iteration", gen);
					JSONArray scoringBranchesArr = new JSONArray();
					char bCharScoring = 'A';
					for (int i = 0; i < candidates.size(); i++) {
						JSONObject bObj = new JSONObject();
						String bId = "gen_" + gen + "_candidate_" + bCharScoring;
						bObj.put("id", bId);
						bObj.put("strategy", "Candidate " + bCharScoring + " (" + candidates.get(i) + ")");
						if (bId.equals(candidateId)) {
							bObj.put("status", "scoring");
							bObj.put("score", uiScore);
						} else if (i < candIndex) {
							double completedScore = Math.max(0.01, 1.0 / (1.0 + results.get(i).fitness));
							bObj.put("status", "completed");
							bObj.put("score", completedScore);
						} else {
							bObj.put("status", "active");
							bObj.put("score", 0.0);
						}
						scoringBranchesArr.put(bObj);
						bCharScoring++;
					}
					scoringBranchesJson.put("branches", scoringBranchesArr);
					context.log("[DARWIN_BRANCHES] " + scoringBranchesJson.toString());

					results.add(new CandidateResult(candidateName, config, nativeLoss, paramCount, durationMs,
							candidateFitness, candFailed, candFailureReason, candTrainedWeights,
							candFailureClass, candStarted));
					candIndex++;
					if (candFailureClass != null && candFailureClass.isResourceBlocked()) {
						context.log("[FORGE] Candidate " + candidateName + " blocked by "
								+ candFailureClass + "; not repeating identical resource-blocked candidate in this generation.");
						break;
					}
				}
			}

			// Stable deterministic sorting
			results.sort((c1, c2) -> compareCandidates(c1, c2));

			CandidateResult genWinner = results.get(0);

			// A candidate that did not successfully execute training must never be treated
			// as a valid winner. If every candidate in this generation failed, the generation
			// has no winner and the overall winner is NOT updated from it. Evolution must not
			// continue using an invalid candidate as the genetic parent: abort the search and
			// let the export gate below report the failure.
			if (genWinner.failed) {
				context.log("[FORGE] Generation " + gen + " FAILED: produced no successfully trained candidate "
						+ "(all " + results.size() + " candidate(s) failed). Aborting evolution — no valid genetic parent.");
				break;
			}

			String selectedId = null;
			List<eu.kalafatic.evolution.controller.orchestration.selfdev.BranchVariant> variants = new ArrayList<>();
			char bCharVar = 'A';
			for (CandidateResult r : results) {
				eu.kalafatic.evolution.controller.orchestration.selfdev.BranchVariant v = new eu.kalafatic.evolution.controller.orchestration.selfdev.BranchVariant();
				String bId = "gen_" + gen + "_candidate_" + bCharVar;
				v.setId(bId);
				v.setBranchId(bId);
				v.setStrategy(r.name + " (" + r.config + ")");
				v.setScore(Math.max(0.01, 1.0 / (1.0 + r.fitness)));
				v.setSurvivalArgument(String.format("Loss: %.4f, Parameters: %d, Duration: %d ms", r.loss, r.paramCount,
						r.durationMs));
				v.setTradeoffs("Zero-dependency local Transformer architecture");
				v.setActivationState(
						eu.kalafatic.evolution.controller.orchestration.selfdev.BranchVariant.ActivationState.ARCHIVED);
				variants.add(v);
				bCharVar++;
			}

			eu.kalafatic.evolution.controller.orchestration.selfdev.BranchVariant recommended = variants.stream()
					.max((v1, v2) -> Double.compare(v1.getScore(), v2.getScore())).orElse(null);

			if (context.getMetadata().containsKey("resume_manual_id")) {
				selectedId = (String) context.getMetadata().remove("resume_manual_id");
			} else {
				try {
					selectedId = awaitApproval(variants, iterationManager);
				} catch (DarwinWaitException dwe) {
					context.getMetadata().put("forge_resume_gen", gen);
					context.getMetadata().put("forge_overall_winner", overallWinner);
					context.getMetadata().put("forge_logs", logs);
					context.getMetadata().put("forge_gen_reports", genReports);
					context.getMetadata().put("forge_candidates", candidates);
					context.getMetadata().put("forge_current_results", results);

					OrchestratorResponse waitResponse = new OrchestratorResponse();
					waitResponse.setResultType(ResultType.CHAT);
					waitResponse.setSummary("Evolution paused. Waiting for user decision.");
					waitResponse.setContent("Evolution paused. Waiting for user decision.");
					return waitResponse;
				}
			}

			if (selectedId != null && !selectedId.isEmpty() && !"REGENERATE".equals(selectedId)
					&& !"REGENERATE_SAME_DIMENSION".equals(selectedId) && !"STOP".equals(selectedId)
					&& !"FAILED".equals(selectedId)) {
				char winnerSuffix = selectedId.charAt(selectedId.length() - 1);
				for (CandidateResult r : results) {
					if (r.name.endsWith(String.valueOf(winnerSuffix))) {
						genWinner = r;
						break;
					}
				}
			}

			long genDurationMs = System.currentTimeMillis() - genStartTime;
			context.log(String.format("[FORGE] Generation %d completed in %s. Winner: %s (%s)",
					gen, eu.kalafatic.utils.time.DateUtils.formatDuration(genDurationMs), genWinner.name, genWinner.config));
			logs.add(String.format("Generation %d Duration: %s | Winner: %s\n\n",
					gen, eu.kalafatic.utils.time.DateUtils.formatDuration(genDurationMs), genWinner.name));

			if (mainTelemetry != null && genWinner != null) {
				mainTelemetry.currentLoss = finiteOrWorst(genWinner.loss);
				if (genWinner.loss > 0 && (mainTelemetry.bestValLoss == 0 || genWinner.loss < mainTelemetry.bestValLoss)) {
					mainTelemetry.bestValLoss = genWinner.loss;
				}
				mainTelemetry.addLog("INFO", String.format("Generation %d/%d winner: %s | Loss: %.4f | Fitness: %.4f",
						gen, generations, genWinner.name, genWinner.loss, genWinner.fitness));
			}

			// Save generation report
			JSONObject genReport = new JSONObject();
			genReport.put("generation", gen);
			genReport.put("winner", genWinner.name);
			genReport.put("winnerConfig", genWinner.config.toString());
			genReport.put("winnerFitness", finiteOrWorst(genWinner.fitness));
			genReport.put("winnerLoss", finiteOrWorst(genWinner.loss));
			genReports.add(genReport);

			// Correct overall winner logic across ALL generations (not just replacing with
			// the final generation's winner). A failed candidate is never eligible to be the
			// overall winner.
			if (!genWinner.failed && (overallWinner == null || compareCandidates(genWinner, overallWinner) < 0)) {
				overallWinner = new CandidateResult(genWinner.name, genWinner.config, genWinner.loss,
						genWinner.paramCount, genWinner.durationMs, genWinner.fitness, genWinner.failed,
						genWinner.failureReason, genWinner.trainedWeights);
			}

			// Update the winner and rejected branch statuses for the UI
			String winnerBranchId = "gen_" + gen + "_candidate_"
					+ genWinner.name.substring(genWinner.name.length() - 1);
			EvolutionProgressPublisher.setWinnerId(context, winnerBranchId);

			List<EvolutionProgressEvent.BranchStatus> updatedStatuses = new ArrayList<>();
			for (CandidateResult r : results) {
				char charSuffix = r.name.substring(r.name.length() - 1).charAt(0);
				String bId = "gen_" + gen + "_candidate_" + charSuffix;
				EvolutionProgressEvent.BranchStatus bs = new EvolutionProgressEvent.BranchStatus();
				bs.setId(bId);
				bs.setStrategy(r.name + " (" + r.config + ")");
				double rUiScore = Math.max(0.01, 1.0 / (1.0 + r.fitness));
				bs.setScore(rUiScore);
				if (bId.equals(winnerBranchId)) {
					bs.setStatus("active");
				} else {
					bs.setStatus("rejected");
				}
				updatedStatuses.add(bs);
			}
			EvolutionProgressPublisher.syncBranches(context, updatedStatuses);
			EvolutionProgressPublisher.completeIteration(context);

			// Publish final [DARWIN_BRANCHES] JSON payload with APPROVED status stamp to UI
			// chat and workflow graphs
			JSONObject finalGenBranchesJson = new JSONObject();
			finalGenBranchesJson.put("iteration", gen);
			finalGenBranchesJson.put("minIterations", 1);
			finalGenBranchesJson.put("maxIterations", generations);
			finalGenBranchesJson.put("branchingLimit", candidates.size());
			finalGenBranchesJson.put("minBranchingLimit", 1);
			JSONArray finalGenBranchesArr = new JSONArray();
			char bCharFinal = 'A';
			for (int i = 0; i < candidates.size(); i++) {
				JSONObject bObj = new JSONObject();
				String bId = "gen_" + gen + "_candidate_" + bCharFinal;
				bObj.put("id", bId);
				bObj.put("strategy", "Candidate " + bCharFinal + " (" + candidates.get(i) + ")");
				double completedScore = Math.max(0.01, 1.0 / (1.0 + results.get(i).fitness));
				bObj.put("score", completedScore);
				if (bId.equals(winnerBranchId)) {
					bObj.put("status", "APPROVED");
					finalGenBranchesJson.put("winnerId", bId);
				} else {
					bObj.put("status", "REJECTED");
				}
				finalGenBranchesArr.put(bObj);
				bCharFinal++;
			}
			finalGenBranchesJson.put("branches", finalGenBranchesArr);

			StringBuilder outcomeBuilder = new StringBuilder();
			char bCharOutcome = 'A';
			for (int i = 0; i < candidates.size(); i++) {
				String bId = "gen_" + gen + "_candidate_" + bCharOutcome;
				String status = bId.equals(winnerBranchId) ? "APPROVED" : "REJECTED";
				outcomeBuilder.append("[").append(status).append(":").append(bId).append("] ");
				bCharOutcome++;
			}
			String decisionType = (selectedId != null) ? "MANUAL" : "AUTO";
			outcomeBuilder.append("[DECISION:").append(decisionType).append("] ");
			outcomeBuilder.append("[DARWIN_BRANCHES] ").append(finalGenBranchesJson.toString());
			context.log(outcomeBuilder.toString());

			// Generate candidates for the next generation via mutation using reproducible
			// configurations
			if (gen < generations) {
				candidates = new ArrayList<>();
				int expansionValue = getExpansionValue();
				boolean seriousReason = (overallWinner != null && overallWinner.failed);
				int currentBranchLimit = uiState.optInt("candidatesPerGeneration", -1) >= 2 ? 2
						: ((expansionValue > 5 || seriousReason) ? 2 : 1);

				if (currentBranchLimit == 1) {
					// Elite configuration is mutated directly to explore the space since we only
					// have 1 slot
					candidates.add(mutate(overallWinner != null ? overallWinner.config : genWinner.config, 1, gen));
				} else {
					candidates.add(copyConfig(genWinner.config)); // Elite survival config copy to avoid aliasing
					candidates.add(mutate(genWinner.config, 1, gen)); // Reproducible mutation type 1
				}
			}
		}

		// --- WINNER EXPORT ---
		context.getMetadata().remove("forge_resume_gen");
		context.getMetadata().remove("forge_overall_winner");
		context.getMetadata().remove("forge_logs");
		context.getMetadata().remove("forge_gen_reports");
		context.getMetadata().remove("forge_candidates");
		context.getMetadata().remove("forge_current_results");

		// A valid trained winner is required before any export or Ollama registration.
		// A failed candidate (no executed training, no loss history, no trained weights)
		// must never be exported or registered.
		if (overallWinner == null || overallWinner.failed
				|| overallWinner.trainedWeights == null || overallWinner.trainedWeights.isEmpty()) {
			if (lastLegacyFailureClass != null && lastLegacyFailureClass.isResourceBlocked()) {
				JSONObject details = new JSONObject();
				details.put("architectureSource", "EXPLICIT_PRESET");
				details.put("state", lastLegacyStarted ? "FAILED" : "NOT_STARTED");
				details.put("trainingStarted", lastLegacyStarted);
				details.put("failureClass", lastLegacyFailureClass.name());
				return abortForgeBeforeTraining(sid, iterationManager, "candidate-screening",
						lastLegacyFailureClass, lastLegacyFailureMessage, details);
			}
			String why = (overallWinner == null) ? "no candidate was selected"
					: (overallWinner.failed ? "the winning candidate did not successfully train"
							: "the winning candidate has no trained weights");
			context.log("[FORGE] No valid trained winner is available (" + why + "). Aborting before export.");
			iterationManager.transition(SystemState.FAILED, context);
			OrchestratorResponse failResponse = new OrchestratorResponse();
			failResponse.setResultType(ResultType.CHAT);
			failResponse.setSummary("FORGE failed: no valid trained winner");
			failResponse.setContent("FORGE aborted before export: " + why
					+ ". No model was exported or registered in Ollama.");
			return failResponse;
		}

		context.log("[FORGE] Evolution complete. Overall Winner across generations: " + overallWinner.config);

		// Generate Dynamic Model Name (based on context target folder, winning config,
		// and timestamp)
		String dynamicModelName = generateDynamicModelName(context, overallWinner.config, targetPath);
		context.log("[FORGE] Dynamically generated winning model ID: " + dynamicModelName);

		// Pipeline timing summary metrics
		long pipelineEndTime = System.currentTimeMillis();
		long totalPipelineDurationMs = context.getStartTime() != null ?
				java.time.Duration.between(context.getStartTime(), java.time.Instant.now()).toMillis() : 0;
		context.log(String.format("[FORGE-METRICS] Complete Evolutionary Pipeline Search Executed in %s. Clean Corpus Chars: %d",
				eu.kalafatic.utils.time.DateUtils.formatDuration(totalPipelineDurationMs), cleanCorpusChars));

		// Create new workspace output folder for the winning model
		File workspaceDir;
		String workspacePathStr = ProjectModelManager.getWorkspacePath();
		if (workspacePathStr != null && !workspacePathStr.isEmpty()) {
			workspaceDir = new File(workspacePathStr);
		} else {
			workspaceDir = context.getProjectRoot();
		}

		File forgeOutputDir = new File(workspaceDir, "forge-output/" + dynamicModelName);
		if (forgeOutputDir.exists()) {
			deleteDirectory(forgeOutputDir);
		}
		forgeOutputDir.mkdirs();

		// Reconstruct/retrain the winning candidate for final export
		context.log("[FORGE] Reconstructing selected global winner for final export.");
		// Reuse the tokenizer already prepared during candidate screening when corpus and
		// vocabulary configuration match (avoid retraining the BPE vocabulary a second time).
		SimpleBPETokenizer finalTokenizer = getOrCreateCachedTokenizer(cleanCorpus, overallWinner.config.vocabSize, modelSource);
		DatasetBuilder finalDatasetBuilder = new DatasetBuilder();

		// Bounded-memory: release the screening-phase corpus caches before the final
		// refinement. The tokenizer is retained (needed for the refinement stream), but the
		// full encoded corpus (List<Integer>, ~2 GB for Cosmopedia) and the retained corpus
		// String (~600 MB) are no longer required and must not occupy heap during
		// refinement/export. This was the December-6 OOM mechanism: refinement started with
		// 9.5 GB already retained from screening/tokenization.
		this.cachedEncodedCorpusTokens = null;
		this.cachedTokenizerCorpus = null;
		this.cachedCandidateDatasets.clear();
		cleanCorpus = null; // release the ~600 MB corpus String before refinement/export
		logMemory("corpus-caches-released");

		// CPU execution safeguards: prevent multi-day stalls on large Parquet files (e.g. 5,630 samples * 1,024 seqLen)
		boolean hasGpu = eu.kalafatic.evolution.forge.controller.service.impl.agents.ForgeTrainingEstimationAgent.getInstance().isGpuAvailable();
		int finalSeqLen = hasGpu ? overallWinner.config.maxSeqLen : Math.min(512, overallWinner.config.maxSeqLen);

		// Streaming final refinement: no complete training sample list is materialized.
		// The canonical .evodata archive already carries a deterministic train/validation
		// partition (data.jsonl = training, val_data.jsonl = validation). Both partitions
		// are consumed incrementally via StreamingTrainingData, which re-opens the archive
		// per iteration so the validation source supports repeated passes (one per epoch)
		// with bounded memory and without reducing validation coverage.
		eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData refineTrainSource = null;
		if (evodataFile != null && evodataFile.exists()) {
			refineTrainSource = new eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData(
					evodataFile, "data.jsonl", finalTokenizer, finalSeqLen);
		}
		eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData refineValSource = null;
		if (evodataFile != null && evodataFile.exists()) {
			refineValSource = new eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData(
					evodataFile, "val_data.jsonl", finalTokenizer, finalSeqLen);
		}

		// Authoritative token accounting: measure the actual streamed training tokens.
		long refineTrainTokens = 0L;
		if (refineTrainSource != null) {
			try {
				refineTrainTokens = refineTrainSource.countRecordsAndTokens()[1];
			} catch (Exception e) {
				context.log("[FORGE] Streaming training token count failed: " + e.getMessage());
			}
		}
		// The trainer consumes sliding windows with a seqLen/2 stride, so the actual
		// workload (optimizer steps, ETA) is ~1.6–1.75× the raw token count. Measure the
		// window token positions directly; the raw count remains the unigram-baseline input.
		long refineWindowTokens = 0L;
		if (refineTrainSource != null) {
			try {
				refineWindowTokens = refineTrainSource.countWindowTokens();
			} catch (Exception e) {
				context.log("[FORGE] Streaming window-token count failed: " + e.getMessage());
			}
		}
		// Effective tokens/positions actually processed (window count when measurable).
		long refineEffectiveTokens = refineWindowTokens > 0 ? refineWindowTokens : refineTrainTokens;

		// Bounded representative sample of the training partition, used ONLY to fit the
		// unigram baseline (a heuristic whose frequencies are stable on a sample). The
		// complete training data is streamed by the trainer — this list is NOT the training set.
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> refineTrainSamples = new ArrayList<>();
		if (refineTrainSource != null) {
			int baselineSampleCap = 10000;
			for (eu.kalafatic.evolution.forge.data.api.TrainingSample s : refineTrainSource) {
				refineTrainSamples.add(s);
				if (refineTrainSamples.size() >= baselineSampleCap) {
					break;
				}
			}
		}

		int finalEpochs = forceSolution ? 1 : (hasGpu ? overallWinner.config.epochs : Math.min(3, Math.max(1, overallWinner.config.epochs)));
		long finalEstimatedTokens = refineEffectiveTokens * finalEpochs;
		// In AUTO mode the effective batch size is derived from sequence length and VRAM
		// (shorter sequences allow a larger batch); an explicit preset uses the fixed 16.
		int effectiveBatch;
		int microBatchSize;
		int accumulationSteps;
		if (autoConfig != null) {
			// Preserve the AUTO-selected batch budget and accumulation decision instead of
			// silently recomputing a different batch in the final refinement stage.
			int autoBatch = Math.max(1, autoConfig.batchSize);
			int autoAcc = Math.max(1, Math.min(autoConfig.accumulationSteps, autoBatch));
			microBatchSize = Math.max(1, autoBatch / autoAcc);
			accumulationSteps = autoAcc;
			effectiveBatch = microBatchSize * accumulationSteps;
		} else {
			microBatchSize = 4;
			accumulationSteps = 4;
			effectiveBatch = microBatchSize * accumulationSteps;
		}
		// The .evodata partition is authoritative: the trainers must NOT re-split (0).
		float refineValRatio = 0.0f;
		// Count the ACTUAL windows the streaming source will emit. The old estimate
		// (tokens / seqLen) ignored the stride overlap and under-counted the workload,
		// so the monitor reported 15,132 total steps while 45,822 were executed.
		long refineWindowCount = 0L;
		try {
			if (refineTrainSource != null) {
				refineWindowCount = refineTrainSource.countWindows();
			}
		} catch (Exception e) {
			context.log("[FORGE] Streaming window count failed: " + e.getMessage());
		}
		int refineTrainCount = refineWindowCount > 0
				? (int) Math.min(Integer.MAX_VALUE, refineWindowCount)
				: (int) Math.max(1, refineEffectiveTokens / Math.max(1, finalSeqLen));
		// Validation is streamed; count records without materializing the val list.
		int refineValCount = 0;
		if (refineValSource != null) {
			try {
				refineValCount = (int) refineValSource.countRecordsAndTokens()[0];
			} catch (Exception e) {
				context.log("[FORGE] Streaming validation record count failed: " + e.getMessage());
			}
		}
		// Streaming: the optimizer-step count is MEASURED during training, not precomputed
		// from a materialized list. Report an honest token-derived estimate (the December-6
		// run reported TotalSteps=0 because the plan was built from an empty list).
		int refineEstStepsPerEpoch = Math.max(1, (refineTrainCount + effectiveBatch - 1) / effectiveBatch);
		long refineEstTotalSteps = (long) refineEstStepsPerEpoch * finalEpochs;

		context.log(String.format(
				"[FORGE-WORKLOAD-REPORT] Final Refinement Phase -> Streaming (Train tokens: %d, Windows: %d, Val samples: %d) | SeqLen: %d | Epochs: %d | MicroBatch: %d | Accumulation: %d | EffectiveBatch: %d | EstStepsPerEpoch: %d | EstTotalSteps: %d | EstTokenPositions: %d",
				refineTrainTokens, refineTrainCount, refineValCount,
				finalSeqLen, finalEpochs, microBatchSize, accumulationSteps, effectiveBatch,
				refineEstStepsPerEpoch, refineEstTotalSteps, finalEstimatedTokens));

		// Build final model and save configuration & tokenizer
		int dff = overallWinner.config.dff;
		int actualVocabSize = finalTokenizer.compactToRealVocabulary();
		overallWinner.config.vocabSize = actualVocabSize;
		EvoLlmModel winningModel = modelSource.createOrRestoreModel(actualVocabSize, overallWinner.config.embeddingSize,
				overallWinner.config.heads, overallWinner.config.layers, dff, finalSeqLen);
		long refineParamCount = winningModel.parameters().stream().mapToLong(Tensor::getSize).sum();
		context.log(String.format("[FORGE-VOCAB] Effective vocab=%d | Actual params=%d (refinement model)",
				actualVocabSize, refineParamCount));
		try {
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().updateModelInfo(
					context.getSessionId(), refineParamCount, actualVocabSize,
					overallWinner.config.embeddingSize, overallWinner.config.layers,
					overallWinner.config.heads, finalSeqLen, effectiveBatch);
		} catch (Exception ignored) {}

		// Restore winning candidate weights if available and compatible
		if (overallWinner.trainedWeights != null && !overallWinner.trainedWeights.isEmpty()) {
			List<Tensor> modelParams = winningModel.parameters();
			if (modelParams.size() == overallWinner.trainedWeights.size()) {
				for (int i = 0; i < modelParams.size(); i++) {
					Tensor t = modelParams.get(i);
					float[] wData = overallWinner.trainedWeights.get(i);
					if (wData != null) {
						int copyLen = Math.min(wData.length, t.getData().length);
						System.arraycopy(wData, 0, t.getData(), 0, copyLen);
					}
				}
				context.log(String.format("[FORGE] Successfully restored %d trained parameter tensors from winning candidate %s.",
						modelParams.size(), overallWinner.name));
			} else {
				context.log(String.format("[FORGE] Architecture tensor count mismatch (model: %d, candidate weights: %d); initializing fresh parameters.",
						modelParams.size(), overallWinner.trainedWeights.size()));
			}
			// The weights are now owned by winningModel; release the duplicate in-heap copy
			// so final refinement does not retain an extra full model-size payload.
			overallWinner.trainedWeights = null;
		}

		// ------------------------------------------------------------------
		// Incremental refinement checkpointing (R14/R15): the December-6 run lost ~2.5h of
		// refinement because no final-refinement checkpoint existed. A durable checkpoint
		// directory is resolved up-front; a compatible checkpoint (same dataset fingerprint +
		// architecture) is resumed, and the training progress listeners capture periodic
		// checkpoints (epoch-boundary + throttled mid-epoch) atomically so an interruption
		// can resume instead of restarting from the beginning.
		// ------------------------------------------------------------------
		Path refinementChkDir = Paths.get(workspaceDir.getAbsolutePath(), "forge-output", "checkpoint", dynamicModelName, "refinement");
		try {
			Files.createDirectories(refinementChkDir);
		} catch (Exception ex) {
			context.log("[FORGE][REFINE-RESUME][WARN] Could not prepare refinement checkpoint directory: " + ex.getMessage());
		}

		// Periodic-checkpoint throttle state shared by both CPU and GPU progress listeners.
		final long[] lastChkMillis = { System.currentTimeMillis() };
		final long CHECKPOINT_MIN_INTERVAL_MS = 5 * 60 * 1000L; // at most one checkpoint per 5 minutes
		// Heap-pressure log throttle shared by both refinement listeners (one line per 30s).
		final long[] lastPressureLogMillis = { 0L };

		// Central memory admission before the most expensive phase (R9/R16): request a JVM
		// heap budget for the refinement workspace. The demand is computed by the admission
		// authority's training working-set estimator, which accounts for weights + gradients
		// + AdamW moments + per-token activations (the dominant term) + streaming/checkpoint
		// overhead. The previous estimate (weights + 2× moments + 64 MB slack ≈ 110 MB for a
		// 233M-token-position run) ignored activations and therefore admitted a phase that
		// required gigabytes — the December-8 OOM root cause at the admission layer.
		long refineHeapDemand = MemoryAdmissionService.estimateTrainingWorkingSetBytes(
				refineParamCount, finalSeqLen, effectiveBatch,
				overallWinner.config.layers, overallWinner.config.embeddingSize, dff);
		MemoryAdmissionService.Admission refineAdmission = admitHeapPhase("final-refinement", refineHeapDemand);
		// Reserve the GRANTED budget (reduced when admission granted a reduced workspace) so any
		// concurrent expensive phase (export, validation, a second training job) is measured
		// against the remaining headroom, not the full heap. Released in the finally block.
		memoryAdmission.reserveAdmitted("final-refinement", MemoryAdmissionService.Domain.JVM_HEAP, refineAdmission);
		if (!refineAdmission.admitted()) {
			context.log("[FORGE-ADMISSION] WARNING: final-refinement heap budget rejected by the admission authority; "
					+ "proceeding with a reduced workspace and periodic checkpoints (training may be slower).");
		}

		// OOM containment latch: a progress-listener pressure check flips this when the heap
		// enters CRITICAL/RECOVERY_REQUIRED, commanding the training loop to stop (requestStop),
		// preserve the last checkpoint and mark the run FAILED instead of a false PASS.
		// (The latch itself is reset at the start of orchestrateEvolution.)

		String refinementWorkload = "final-refinement trainWindows=" + refineTrainCount
				+ " valSamples=" + refineValCount + " seqLen=" + finalSeqLen
				+ " epochs=" + finalEpochs + " microBatch=" + microBatchSize
				+ " accumulation=" + accumulationSteps + " effectiveBatch=" + effectiveBatch;
		TrainingDevice refineDevice;
		try {
			refineDevice = admitTrainingDevice("final-refinement",
					actualVocabSize, overallWinner.config.embeddingSize, overallWinner.config.layers,
					overallWinner.config.heads, dff, finalSeqLen, microBatchSize, accumulationSteps,
					refinementWorkload);
		} catch (GpuAdmissionBlockedException blocked) {
			JSONObject details = new JSONObject();
			details.put("architectureSource", "AUTO");
			details.put("autoConfiguration", autoConfig != null ? autoConfig.toJson() : JSONObject.NULL);
			details.put("searchFailureClassification", blocked.failureClass().name());
			details.put("admissionState", blocked.admissionState().name());
			details.put("admission", blocked.admissionResult() != null
					? GpuMemoryDiagnostics.admissionJson(blocked.admissionResult()) : JSONObject.NULL);
			return abortForgeBeforeTraining(sid, iterationManager, "final-refinement",
					blocked.failureClass(), blocked.getMessage(), details);
		}
		List<Double> lossHist = null;
		boolean cudaCompleted = false;
		RuntimeException refinementFailure = null;
		TrainingFailureClass refinementFailureClass = null;
		// Refinement telemetry (actual values, never estimates). The previous report wrote
		// durationMs from the SCREENING candidate record (0 ms for a 19-hour refinement) and
		// omitted optimizer-step and learning-rate accounting entirely.
		long refineDurationMs = 0L;
		int refineExecutedSteps = -1;
		int refinePlannedSteps = -1;
		long refineProcessedTokens = -1L;
		// Best held-out validation loss achieved during refinement. The exported model is
		// restored to its best-validation checkpoint (GPU path restores best weights at
		// end of train(); CPU path restores below), so the numerical gate must judge the
		// model by its validation performance, never by the final training loss which can
		// keep falling while validation diverges (overfitting).
		double finalRefinementValLoss = Double.NaN;
		final List<double[]> refineLrTrajectory =
				java.util.Collections.synchronizedList(new ArrayList<double[]>());
		final double[] refineLrLast = new double[]{Double.NaN};
		EvoLlmTrainer.ProgressListener refineLrRecorder = new EvoLlmTrainer.ProgressListener() {
			@Override
			public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {
				// legacy callback, not used by the training loops
			}

			@Override
			public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
					long processedTokens, long totalTokens, double tokensPerSec, double stepsPerSec,
					double estimatedRemainingSeconds, double currentLoss, double learningRate) {
				if (learningRate > 0.0) {
					refineLrLast[0] = learningRate;
				}
				// Bounded, deterministic sampling: first step plus every 50th step (<= 400).
				if (refineLrTrajectory.size() < 400 && (currentStep == 1 || currentStep % 50 == 0)) {
					refineLrTrajectory.add(new double[]{currentStep, learningRate});
				}
			}
		};
		if (refineDevice == TrainingDevice.CUDA) {
			try {
				// EVO-CUDA backend: train the winner on GPU; weights are restored into
				// winningModel in place, so the subsequent *.evo export preserves them.
				GpuTrainingAdapter gpu = new GpuTrainingAdapter(winningModel);
				TrainingCheckpoint refineResumeChk = loadRefinementResumeCheckpoint(refinementChkDir,
						winningModel, activeDatasetFingerprint != null ? activeDatasetFingerprint : "");
				// Align the adapter's effective batch and validation split with the workload plan
				// so the planned steps and the executed optimizer steps always agree.
				gpu.setMicroBatchSize(microBatchSize);
				gpu.setAccumulationSteps(accumulationSteps);
				gpu.setValidationSplitRatio(refineValRatio);
				// The canonical .evodata groups conversation-tree branches by root, so the
				// raw stream feeds nearly identical prefixes into a batch and repeats the same
				// order every epoch. Shuffle each epoch deterministically (bounded memory) to
				// match the list-path training semantics; validation order is untouched.
				gpu.setStreamingShuffleEnabled(true);
				// Capture optimizer moments so incremental refinement checkpoints preserve full
				// resumption state (R14).
				gpu.setCaptureCheckpointEnabled(true);
				gpu.addProgressListener(refineLrRecorder);
				if (refineResumeChk != null) {
					gpu.setResumeCheckpoint(refineResumeChk);
				}
				// In AUTO mode the initial learning rate is derived from the model size;
				// an explicit preset keeps the default 1e-3 schedule.
				if (autoConfig != null) {
					gpu.setInitialLearningRate(resolveRefinementLearningRate(
							autoConfig, overallWinner.config, refineParamCount));
				}
				// Provide the measured streaming horizon so the GPU streaming scheduler runs
				// the same 3% warmup + cosine schedule as list training from step 1.
				gpu.setStreamingHorizonHint(
						refineEstTotalSteps > 0 && refineEstTotalSteps <= Integer.MAX_VALUE
								? (int) refineEstTotalSteps : 0,
						finalEstimatedTokens);
				// Dynamic training controller applies only in AUTO mode: patience-based early
				// stopping, adaptive learning-rate reduction on stagnation, and divergence
				// recovery. An explicit preset keeps its fixed epoch count and fixed LR
				// schedule for backward compatibility.
				if (autoConfig != null) {
					gpu.setEarlyStoppingEnabled(true);
					gpu.setEarlyStoppingPatience(3);
					gpu.setEarlyStoppingMinDelta(0.0005);
					gpu.setAdaptiveLrEnabled(true);
					gpu.setDivergenceFactor(2.0);
				} else {
					gpu.setEarlyStoppingEnabled(false);
					gpu.setAdaptiveLrEnabled(false);
				}
				// Register GPU telemetry so the Forge page / Training Monitor receives the
				// same live metrics as a CPU run (the previous GPU path published nothing).
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager fsm =
						eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance();
				fsm.registerActiveGpuTrainer(context.getSessionId(), gpu, refineResumeChk == null);
				try {
					logCalibrationEta(gpu, refineDevice, finalSeqLen, effectiveBatch, accumulationSteps,
							finalEstimatedTokens, refineParamCount, "final-refinement");
					gpu.addProgressListener(new EvoLlmTrainer.ProgressListener() {
						@Override
						public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {}

						@Override
						public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
							// Runtime heap-pressure gate BEFORE any further work: on CRITICAL pressure
							// the loop is stopped and an emergency checkpoint is preserved.
							if (enforceRefinementHeapPressure("refinement-epoch-" + epoch, gpu::requestStop,
									forgeOomAborted, lastPressureLogMillis)) {
								persistGpuRefinementCheckpoint(gpu, dynamicModelName, epoch,
										(float) trainLoss, (float) valLoss, activeDatasetFingerprint,
										finalTokenizer.getVocab(), refinementChkDir, "oom-emergency-epoch-" + epoch);
								return;
							}
							context.log(String.format(
									"[EVO Training Progress] Global Winner Refinement - Epoch %d/%d completed in %s | Train Loss: %.4f | Val Loss: %s",
									epoch, totalEpochs, eu.kalafatic.utils.time.DateUtils.formatDuration(durationMs), trainLoss, fmtLoss(valLoss)));
							logMemory("refinement-epoch-" + epoch);
							checkGpuMemoryPressure("refinement-epoch-" + epoch);
							persistGpuRefinementCheckpoint(gpu, dynamicModelName, epoch,
									(float) trainLoss, (float) valLoss, activeDatasetFingerprint,
									finalTokenizer.getVocab(), refinementChkDir, "epoch-" + epoch);
						}

						@Override
						public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
								long processedTokens, long totalTokens, double tokensPerSec, double stepsPerSec,
								double estimatedRemainingSeconds, double currentLoss) {
							// Runtime heap-pressure gate: stop + emergency checkpoint on CRITICAL pressure.
							if (enforceRefinementHeapPressure("refinement-step-" + currentStep, gpu::requestStop,
									forgeOomAborted, lastPressureLogMillis)) {
								persistGpuRefinementCheckpoint(gpu, dynamicModelName, gpu.getEpochsTrained(),
										(float) currentLoss, Float.NaN, activeDatasetFingerprint,
										finalTokenizer.getVocab(), refinementChkDir, "oom-emergency-step-" + currentStep);
								return;
							}
							// Throttled mid-epoch checkpoint: persist at most once per interval.
							long now = System.currentTimeMillis();
							if (now - lastChkMillis[0] >= CHECKPOINT_MIN_INTERVAL_MS && currentStep > 0) {
								lastChkMillis[0] = now;
								persistGpuRefinementCheckpoint(gpu, dynamicModelName, gpu.getEpochsTrained(),
										(float) currentLoss, Float.NaN, activeDatasetFingerprint,
										finalTokenizer.getVocab(), refinementChkDir, "mid-step-" + currentStep);
							}
						}

						@Override
						public void onEarlyStopping(int epoch, int bestEpoch, double bestLoss, String reason) {
							context.log("[FORGE][EARLY-STOP] Refinement stopped at epoch " + epoch
									+ " (best epoch " + bestEpoch + ", loss " + String.format("%.4f", bestLoss) + "): " + reason);
						}
					});
					logMemory("refinement-start");
					long gpuRefineStart = System.currentTimeMillis();
					gpu.train(refineTrainSource, refineValSource, finalEpochs);
					refineDurationMs = System.currentTimeMillis() - gpuRefineStart;
					refineExecutedSteps = (int) gpu.getOptimizerStepsExecuted();
					refinePlannedSteps = gpu.getPlannedStreamingSteps();
					refineProcessedTokens = gpu.getProcessedTokens();
					finalRefinementValLoss = gpu.getBestValLoss();
					logMemory("refinement-end");
					if (gpu.getEarlyStopReason() != null) {
						context.log("[FORGE][EARLY-STOP] Dynamic training stopped: " + gpu.getEarlyStopReason()
								+ " (trained " + gpu.getEpochsTrained() + " epochs, best epoch " + gpu.getBestEpoch() + ")");
					}
					if (gpu.getReducedLrCount() > 0 || gpu.getRecoveryCount() > 0) {
						context.log("[FORGE][DYNAMIC-CONTROLLER] LR reductions=" + gpu.getReducedLrCount()
								+ " divergence recoveries=" + gpu.getRecoveryCount());
					}
				} finally {
					fsm.unregisterActiveTrainer(context.getSessionId());
				}
				context.log(String.format(
						"[FORGE-TRAINING] selectedDevice=%s actualDevice=%s backend=%s | params=%d | forward=%.1fms backward=%.1fms optimizer=%.1fms (steps=%d)",
						refineDevice.label(), gpu.getActualDevice().label(), gpu.getBackendName(), gpu.getParameterCount(),
						gpu.getForwardNanos() / 1e6, gpu.getBackwardNanos() / 1e6, gpu.getOptimizerNanos() / 1e6,
						gpu.getOptimizerStepsExecuted()));
				context.log(String.format(
						"[FORGE-TRAINING] Refinement completed in %s | executed steps=%d planned steps=%d processed tokens=%d",
						eu.kalafatic.utils.time.DateUtils.formatDuration(refineDurationMs),
						refineExecutedSteps, refinePlannedSteps, refineProcessedTokens));
				lossHist = new ArrayList<>(gpu.getLossHistory());
				cudaCompleted = true;
			} catch (RuntimeException gpuEx) {
				refinementFailure = gpuEx;
				refinementFailureClass = TrainingFailureClassifier.forThrowable(gpuEx, false);
				context.log("[FORGE] CUDA refinement training failed: " + gpuEx.getMessage()
						+ " classification=" + refinementFailureClass + " — no CPU fallback.");
			}
		}
		if (refinementFailure != null) {
			JSONObject details = new JSONObject();
			details.put("state", "FAILED");
			details.put("trainingStarted", true);
			details.put("checkpointCreated", Files.exists(refinementChkDir.resolve("latest-checkpoint.chk")));
			details.put("exportCreated", false);
			details.put("failureClass", refinementFailureClass != null
					? refinementFailureClass.name() : TrainingFailureClass.TRAINING_FAILED.name());
			return abortForgeBeforeTraining(sid, iterationManager, "final-refinement",
					refinementFailureClass != null ? refinementFailureClass
							: TrainingFailureClass.TRAINING_FAILED,
					refinementFailure.getMessage(), details);
		}
		if (refineDevice == TrainingDevice.CPU) {
			EvoLlmTrainer trainer = new EvoLlmTrainer(winningModel);
			TrainingCheckpoint refineResumeChk = loadRefinementResumeCheckpoint(refinementChkDir,
					winningModel, activeDatasetFingerprint != null ? activeDatasetFingerprint : "");
			// Align the CPU trainer's micro-batch/accumulation and validation split with the workload plan.
			configureCpuRefinementTraining(trainer, autoConfig, refineParamCount,
					overallWinner.config != null ? overallWinner.config.learningRate : Float.NaN);
			trainer.setStreamingHorizonHint(
					refineEstTotalSteps > 0 && refineEstTotalSteps <= Integer.MAX_VALUE
							? (int) refineEstTotalSteps : 0,
					finalEstimatedTokens);
			trainer.setMicroBatchSize(microBatchSize);
			trainer.setAccumulationSteps(accumulationSteps);
			trainer.setValidationSplitRatio(refineValRatio);
			// Deterministic bounded per-epoch shuffle: the raw .evodata stream is grouped
			// by conversation-tree root (correlated batches, identical order every epoch).
			trainer.setStreamingShuffleEnabled(true);
			if (refineResumeChk != null) {
				trainer.setResumeCheckpoint(refineResumeChk);
			}
			trainer.addProgressListener(refineLrRecorder);
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().registerActiveTrainer(context.getSessionId(), trainer, refineResumeChk == null);
			try {
				logCalibrationEta(null, refineDevice, finalSeqLen, effectiveBatch, accumulationSteps,
						finalEstimatedTokens, refineParamCount, "final-refinement");
				// NOTE: the trainer only invokes onProgressMetrics (per optimizer
				// step); the legacy onProgress callback is a bridge that is never
				// fired by the training loop, so progress must be consumed here.
				// Use addProgressListener (not set) so the telemetry listener attached
				// by registerActiveTrainer is preserved instead of being cleared.
				trainer.addProgressListener(new EvoLlmTrainer.ProgressListener() {
					@Override
					public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {}

					@Override
					public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
							long processedTokens, long totalTokens, double tokensPerSec, double stepsPerSec,
							double estimatedRemainingSeconds, double currentLoss) {
						// Runtime heap-pressure gate: stop + emergency checkpoint on CRITICAL pressure.
						if (enforceRefinementHeapPressure("refinement-step-" + currentStep, trainer::requestStop,
								forgeOomAborted, lastPressureLogMillis)) {
							persistCpuRefinementCheckpoint(trainer, dynamicModelName, epoch + 1,
									(float) currentLoss, Float.NaN, activeDatasetFingerprint,
									finalTokenizer.getVocab(), refinementChkDir, "oom-emergency-step-" + currentStep);
							return;
						}
						int logInterval = Math.max(1, Math.max(1, totalSteps / 10));
						if (currentStep % logInterval == 0 || currentStep == totalSteps) {
							double pct = totalSteps > 0 ? (double) currentStep / totalSteps * 100.0 : 0.0;
							context.log(String.format(
									"[EVO Training Progress] Global Winner Refinement - Epoch %d/%d | Progress: %d/%d (%.1f%%) | Loss: %.4f | %.1f tok/s",
									epoch + 1, totalEpochs, currentStep, totalSteps, pct, currentLoss, tokensPerSec));
						}
						// Throttled mid-epoch checkpoint: persist at most once per interval.
						long now = System.currentTimeMillis();
						if (now - lastChkMillis[0] >= CHECKPOINT_MIN_INTERVAL_MS && currentStep > 0) {
							lastChkMillis[0] = now;
							persistCpuRefinementCheckpoint(trainer, dynamicModelName, epoch + 1,
									(float) currentLoss, Float.NaN, activeDatasetFingerprint,
									finalTokenizer.getVocab(), refinementChkDir, "mid-step-" + currentStep);
						}
					}

					@Override
					public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
						// Runtime heap-pressure gate BEFORE any further work: on CRITICAL pressure
						// the loop is stopped and an emergency checkpoint is preserved.
						if (enforceRefinementHeapPressure("refinement-epoch-" + epoch, trainer::requestStop,
								forgeOomAborted, lastPressureLogMillis)) {
							persistCpuRefinementCheckpoint(trainer, dynamicModelName, epoch,
									(float) trainLoss, (float) valLoss, activeDatasetFingerprint,
									finalTokenizer.getVocab(), refinementChkDir, "oom-emergency-epoch-" + epoch);
							return;
						}
						context.log(String.format(
								"[EVO Training Progress] Global Winner Refinement - Epoch %d/%d completed in %s | Train Loss: %.4f | Val Loss: %s",
								epoch, totalEpochs, eu.kalafatic.utils.time.DateUtils.formatDuration(durationMs), trainLoss, fmtLoss(valLoss)));
						logMemory("refinement-epoch-" + epoch);
						persistCpuRefinementCheckpoint(trainer, dynamicModelName, epoch,
								(float) trainLoss, (float) valLoss, activeDatasetFingerprint,
								finalTokenizer.getVocab(), refinementChkDir, "epoch-" + epoch);
					}
				});
				long cpuRefineStart = System.currentTimeMillis();
				eu.kalafatic.evolution.forge.trainer.api.TrainingResult refineResult =
						trainer.train(refineTrainSource, refineValSource, finalEpochs);
				refineDurationMs = System.currentTimeMillis() - cpuRefineStart;
				refineExecutedSteps = refineResult.getCompletedSteps();
				refinePlannedSteps = refineResult.getPlannedSteps();
				Object processedMeta = refineResult.getMetadata().get("processedTokens");
				refineProcessedTokens = processedMeta instanceof Number
						? ((Number) processedMeta).longValue() : -1L;
				finalRefinementValLoss = trainer.getBestValLoss();
				context.log(String.format(
						"[FORGE-TRAINING] Refinement completed in %s | executed steps=%d planned steps=%d processed tokens=%d",
						eu.kalafatic.utils.time.DateUtils.formatDuration(refineDurationMs),
						refineExecutedSteps, refinePlannedSteps, refineProcessedTokens));
			} finally {
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().unregisterActiveTrainer(context.getSessionId());
			}
			context.log(String.format("[FORGE-TRAINING] selectedDevice=%s actualDevice=%s backend=%s",
					refineDevice.label(), trainer.getActualDevice(), trainer.getBackendName()));
			lossHist = new ArrayList<>(trainer.getLossHistory());

			// Restore best-validation weights before export so the exported model reflects
			// the epoch with the best held-out validation loss, not necessarily the final
			// epoch (which may have overfit). The GPU path restores best weights internally
			// at end of train(); the CPU path restores them here.
			if (trainer.hasBestCheckpoint()) {
				trainer.restoreBestCheckpoint();
				context.log("[FORGE][BEST-CKPT] Restored best-validation checkpoint before export "
						+ "(epoch " + trainer.getBestEpoch() + ", valLoss="
						+ String.format("%.4f", trainer.getBestValLoss()) + ").");
			}
		}

		// Release the refinement GPU lease and heap reservation now that training has
		// completed (whether normally or via an OOM stop): subsequent phases (validation,
		// export, registration) must not hold the GPU admission lease or a stale reservation.
		releaseGpuAdmissionLease();
		logGpuLifecycle("final-refinement", "training-complete");
		memoryAdmission.release("final-refinement");

		// OOM containment: if the runtime heap-pressure gate stopped the refinement loop,
		// mark the run FAILED and abort before any export so an incomplete model can never
		// be reported as a successful PASS. The last checkpoint is already preserved by the
		// gate's emergency persist.
		if (forgeOomAborted.get()) {
			context.log("[FORGE-OOM-CONTAINMENT] Refinement aborted due to CRITICAL heap pressure. "
					+ "Last checkpoint preserved; no *.evo export will be produced (no false PASS).");
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance()
					.updateSessionTerminalStatus(context.getSessionId(), "FAILED");
			iterationManager.transition(SystemState.FAILED, context);
			throw new IllegalStateException(
					"[FORGE-OOM-CONTAINMENT] Refinement aborted due to CRITICAL heap pressure (last checkpoint preserved).");
		}

		// Record the REAL measured throughput of the completed refinement so subsequent
		// preliminary estimates use measured history instead of the pessimistic analytical
		// baseline (the Darwin engine path previously never recorded measurements).
		try {
			if (refineDurationMs > 0 && refineProcessedTokens > 0) {
				double measuredTokPerSec = refineProcessedTokens * 1000.0 / refineDurationMs;
				double measuredStepsPerSec = refineExecutedSteps > 0
						? refineExecutedSteps * 1000.0 / refineDurationMs : 0.0;
				if (measuredTokPerSec > 0.0 && Double.isFinite(measuredTokPerSec)) {
					String measuredKey = uiState.optString("modelSize", "").trim().toUpperCase();
					if (measuredKey.isEmpty() || "AUTO".equals(measuredKey) || measuredKey.startsWith("SMALL")) {
						measuredKey = "AUTO";
					}
					eu.kalafatic.evolution.forge.controller.service.impl.agents.ForgeTrainingEstimationAgent.getInstance()
							.recordTrainingMeasurement(measuredKey, measuredTokPerSec, measuredStepsPerSec, refineDurationMs);
				}
			}
		} catch (Exception ignored) {}

		// Capture the true final (refinement) loss: the last finite train loss of the
		// refinement phase. This is what "finalLoss" must report — not the screening
		// candidate loss (overallWinner.loss), which reflects only the tiny screening
		// run and is frequently above the uniform baseline.
		double finalRefinementLoss = Double.NaN;
		if (lossHist != null) {
			for (int i = lossHist.size() - 1; i >= 0; i--) {
				Double l = lossHist.get(i);
				if (l != null && Double.isFinite(l)) {
					finalRefinementLoss = l;
					break;
				}
			}
		}

		if (lossHist != null && !lossHist.isEmpty()) {
			// NaN/Inf must never reach JSON serialization: skip non-finite entries
			// (never coerce them to zero) so a failed run cannot corrupt uiState.
			org.json.JSONArray lossArr = new org.json.JSONArray();
			for (Double l : lossHist) {
				if (l != null && Double.isFinite(l)) {
					lossArr.put(l);
				}
			}
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().updateUiState(context.getSessionId(), "lossHistory", lossArr.toString());
		}

		// CREATE NATIVE EVO MODEL ARTIFACT AND PERSIST (as a *.evo packaged file)
		context.log("[FORGE] Persisting final native EVO model artifact to *.evo package.");
		Path evoFilePath = Paths.get(workspaceDir.getAbsolutePath(), "forge-output", dynamicModelName + ".evo");

		// First, get the full vocabulary from the tokenizer
		Map<String, Integer> finalVocab = finalTokenizer.getVocab();
		// Log vocabulary size for debugging
		context.log("[FORGE] Final vocabulary size: " + finalVocab.size());
		context.log("[FORGE] Vocabulary utilization: " + finalTokenizer.getRealVocabSize() + " real entries, "
				+ finalTokenizer.getPaddingTokenCount() + " synthetic <pad_N> placeholders");

		EvoModelArtifact artifact = new EvoModelArtifact();

		artifact.initializeFromModel(dynamicModelName, winningModel, finalVocab); // ✅ Pass full vocab

		// Set inference parameters
		artifact.setTemperature(overallWinner.config.temperature);
		artifact.setTopP(overallWinner.config.topP);
		artifact.setTopK(overallWinner.config.topK);
		artifact.setRepeatPenalty(overallWinner.config.repeatPenalty);
		artifact.getMetadata().put("forge_mode", modelSource.getForgeMode());
		if (modelSource.getParentIdentifier() != null) {
			artifact.getMetadata().put("parent_model", modelSource.getParentIdentifier());
		}

		// P0-6 (crash-safe lifecycle): durably persist the trained weights, architecture,
		// tokenizer and metadata as a reloadable directory checkpoint BEFORE packaging the
		// .evo. If the .evo export (or any later registration step) fails, this checkpoint
		// survives so export can be retried without repeating the training computation.
		Path checkpointDir = Paths.get(workspaceDir.getAbsolutePath(), "forge-output", "checkpoint", dynamicModelName);
		try {
			artifact.saveToDirectory(checkpointDir);
			context.log("[FORGE] Training checkpoint persisted (reloadable): " + checkpointDir);
		} catch (Exception cpEx) {
			context.log("[FORGE] WARNING: checkpoint persistence failed (export continues): " + cpEx.getMessage());
		}

		artifact.save(evoFilePath);

		// Verify saved artifact loading and vocabulary
		EvoModelArtifact loadedArtifact = null;
		boolean artifactParityFailed = false;
		double artifactParityMaxDiff = 0.0;
		try {
			loadedArtifact = EvoModelArtifact.load(evoFilePath);
			context.log("[FORGE] Verified artifact contains " + loadedArtifact.getTokenizerVocab().size()
					+ " vocabulary entries");

			Map<Integer, String> sampleVocab = loadedArtifact.getIdToToken();
			int sampleCount = 0;
			for (Map.Entry<Integer, String> entry : sampleVocab.entrySet()) {
				if (sampleCount++ < 5) {
					context.log("[FORGE] Sample vocab: " + entry.getKey() + " -> \"" + entry.getValue() + "\"");
				}
			}

			// EXPORT-PARITY GATE: the reloaded artifact MUST be the model that was just
			// trained. Before this gate, the streaming GPU path never copied the refined
			// weights back to the host model, so a 19-hour refinement was exported as the
			// pre-refinement candidate. Comparing tensors here makes that impossible.
			EvoLlmModel loadedModel = loadedArtifact.createModel();
			List<Tensor> trainedParams = winningModel.parameters();
			List<Tensor> loadedParams = loadedModel.parameters();
			if (trainedParams.size() != loadedParams.size()) {
				artifactParityFailed = true;
				artifactParityMaxDiff = Double.POSITIVE_INFINITY;
			} else {
				for (int i = 0; i < trainedParams.size(); i++) {
					float[] a = trainedParams.get(i).getData();
					float[] b = loadedParams.get(i).getData();
					if (a.length != b.length) {
						artifactParityMaxDiff = Double.POSITIVE_INFINITY;
						break;
					}
					for (int j = 0; j < a.length; j++) {
						artifactParityMaxDiff = Math.max(artifactParityMaxDiff, Math.abs((double) a[j] - b[j]));
					}
				}
				artifactParityFailed = artifactParityMaxDiff > 1e-6;
			}
			context.log("[FORGE][EXPORT-PARITY] " + (artifactParityFailed ? "FAILED" : "PASS")
					+ " maxAbsDiff=" + artifactParityMaxDiff);
		} catch (Exception ex) {
			artifactParityFailed = true;
			context.log("[FORGE] Warning verifying saved artifact: " + ex.getMessage());
		}

		// Persist tokenizer.json and config.json — required export artifacts that the
		// export summary references. A successful export must produce them, not merely
		// link to them.
		try {
			org.json.JSONObject tokJson = new org.json.JSONObject();
			tokJson.put("vocab_size", finalTokenizer.getVocabSize());
			tokJson.put("eos_token", "</s>");
			tokJson.put("bos_token", "<s>");
			tokJson.put("unk_token", "<unk>");
			org.json.JSONObject vocabObj = new org.json.JSONObject();
			for (Map.Entry<String, Integer> e : finalTokenizer.getVocab().entrySet()) {
				vocabObj.put(e.getKey(), e.getValue());
			}
			tokJson.put("vocab", vocabObj);
			EvoModelArtifact.safeWriteString(forgeOutputDir.toPath().resolve("tokenizer.json"), tokJson.toString(4));
			context.log("[FORGE] Saved tokenizer.json (" + finalTokenizer.getVocabSize() + " entries).");
		} catch (Exception ex) {
			context.log("[FORGE] Warning saving tokenizer.json: " + ex.getMessage());
		}
		try {
			eu.kalafatic.evolution.forge.model.llm.EvoLlmArchitecture arch = winningModel.getArchitecture();
			org.json.JSONObject cfgJson = new org.json.JSONObject();
			cfgJson.put("architecture_family", "evo_llm");
			cfgJson.put("vocab_size", arch.getVocabSize());
			cfgJson.put("d_model", arch.getDModel());
			cfgJson.put("num_heads", arch.getNumHeads());
			cfgJson.put("num_blocks", arch.getNumBlocks());
			cfgJson.put("dff", arch.getDff());
			cfgJson.put("max_seq_len", arch.getMaxSeqLen());
			cfgJson.put("positional_encoding", arch.getPositionalEncoding());
			cfgJson.put("norm_type", "rms_norm");
			cfgJson.put("activation_type", "swiglu");
			EvoModelArtifact.safeWriteString(forgeOutputDir.toPath().resolve("config.json"), cfgJson.toString(4));
			context.log("[FORGE] Saved config.json (positional_encoding=" + arch.getPositionalEncoding() + ").");
		} catch (Exception ex) {
			context.log("[FORGE] Warning saving config.json: " + ex.getMessage());
		}

		context.log("[FORGE] Loading native EVO model artifact from *.evo file for subsequent target export.");

		// EXPORT TO OLLAMA/GGUF WITHOUT RETRAINING (Consumes the loaded artifact or fresh artifact)
		try {
			OllamaExporter exporter = new OllamaExporter();
			exporter.export(loadedArtifact != null ? loadedArtifact : artifact, forgeOutputDir.toPath());
		} catch (Exception ex) {
			context.log("[FORGE] Warning during Ollama/GGUF export: " + ex.getMessage());
		}

		// ------------------------------------------------------------------
		// Post-training quality gate. A candidate must pass BOTH numerical
		// validation (final loss demonstrably better than the empirical
		// unigram baseline) and generation validation (no empty/control/
		// invalid/repetitive output) before it may be published. Publication —
		// the production 'evo' alias and the models-dir copy — happens ONLY
		// after a full PASS, so a failed candidate can never replace the
		// active model.
		// ------------------------------------------------------------------
		String validationVerdict = "NOT_VALIDATED";
		String validationFailureReasons = "";
		// Explicit generation-integrity stage result: null = validation never ran.
		// Structural validity is NOT a semantic quality claim (see ForgeQualityGate).
		Boolean generationIntegrityPassed = null;

		// Numerical validation. The uniform baseline ln(vocab) is only a sanity check.
		// The meaningful baseline is the EMPIRICAL UNIGRAM predictor: predict token
		// frequencies with no context, fitted exclusively on the training partition and
		// evaluated on the same validation targets as the model. A candidate that does
		// not beat the unigram predictor has learned nothing beyond token statistics.
		int validationVocabSize = winningModel != null ? winningModel.getVocabSize() : overallWinner.config.vocabSize;
		double uniformBaseline = Math.log(Math.max(2, validationVocabSize));
		// Numerical validation judges the model by its held-out validation loss, never by
		// the final training loss. Training loss can keep falling while validation loss
		// rises (overfitting); such a model must not pass the numerical gate. Prefer the
		// best validation loss achieved during refinement (the model is exported with its
		// best-validation weights restored), fall back to the final training loss, then to
		// the screening loss only when nothing else is available.
		double reportedLoss = Double.isFinite(finalRefinementValLoss) ? finalRefinementValLoss
				: (Double.isFinite(finalRefinementLoss) ? finalRefinementLoss : overallWinner.loss);

		double unigramBaseline = Double.NaN;
		try {
			int[][] trainSeqIds = new int[refineTrainSamples.size()][];
			for (int i = 0; i < refineTrainSamples.size(); i++) {
				eu.kalafatic.evolution.forge.data.api.TrainingSample s = refineTrainSamples.get(i);
				trainSeqIds[i] = (s != null && s.inputIds != null) ? s.inputIds : new int[0];
			}
			java.util.List<Integer> valTargetList = new java.util.ArrayList<>();
			if (refineValSource != null) {
				for (eu.kalafatic.evolution.forge.data.api.TrainingSample s : refineValSource) {
					if (s == null || s.labels == null) continue;
					for (int i = 0; i < s.labels.length; i++) {
						if (s.lossMask == null || i >= s.lossMask.length || s.lossMask[i]) {
							valTargetList.add(s.labels[i]);
						}
					}
				}
			}
			if (!valTargetList.isEmpty()) {
				int[] targets = new int[valTargetList.size()];
				for (int i = 0; i < targets.length; i++) targets[i] = valTargetList.get(i);
				unigramBaseline = eu.kalafatic.evolution.forge.model.llm.UnigramBaseline.evaluate(
						trainSeqIds, targets, validationVocabSize);
			}
		} catch (Exception ex) {
			context.log("[FORGE][VALIDATION] Unigram baseline computation failed: " + ex.getMessage());
		}

		boolean numericalPass;
		if (!Double.isFinite(unigramBaseline)) {
			// Unigram baseline unavailable: fall back to the uniform sanity check.
			numericalPass = Double.isFinite(reportedLoss) && reportedLoss < uniformBaseline;
		} else {
			numericalPass = Double.isFinite(reportedLoss) && reportedLoss < unigramBaseline;
		}

		if (!Double.isFinite(reportedLoss)) {
			validationVerdict = "ERROR";
			validationFailureReasons = "non-finite final loss";
		} else if (!numericalPass) {
			validationVerdict = "FAILED";
			if (Double.isFinite(unigramBaseline)) {
				validationFailureReasons = String.format(
						"final loss %.4f is not below the empirical unigram baseline %.4f (model did not learn beyond token frequencies)",
						reportedLoss, unigramBaseline);
			} else {
				validationFailureReasons = String.format(
						"final loss %.4f is not below the uniform baseline ln(%d)=%.4f (model did not learn)",
						reportedLoss, validationVocabSize, uniformBaseline);
			}
		}
		context.log(String.format(
				"[FORGE][VALIDATION] Numerical gate: valLoss=%.4f trainLoss=%.4f uniform=ln(%d)=%.4f unigram=%s -> %s",
				reportedLoss, Double.isFinite(finalRefinementLoss) ? finalRefinementLoss : Double.NaN,
				validationVocabSize, uniformBaseline,
				Double.isFinite(unigramBaseline) ? String.format("%.4f", unigramBaseline) : "N/A",
				numericalPass ? "PASS" : "FAIL"));

		// A numerically-passing in-memory model is worthless if the EXPORTED artifact is
		// not that model. This gate is what the original 19-hour run lacked.
		if (artifactParityFailed) {
			validationVerdict = "FAILED";
			if (!validationFailureReasons.isEmpty()) validationFailureReasons += "; ";
			validationFailureReasons += String.format(
					"exported artifact does not match the trained model weights (maxAbsDiff=%.6g)",
					artifactParityMaxDiff);
			context.log("[FORGE][VALIDATION] FAILED — export/trained-model parity: "
					+ validationFailureReasons);
		}

		// Register the candidate under its UNIQUE dynamic name only (required to query it
		// for generation validation). The 'evo' production alias is NOT registered here.
		eu.kalafatic.evolution.controller.manager.OllamaService managedService = null;
		boolean registeredForValidation = false;
		try {
			managedService = eu.kalafatic.evolution.controller.manager.OllamaManager
					.getInstance().getService(ollamaUrl);
			Path finalModelfilePath = forgeOutputDir.toPath().resolve("Modelfile");
			if (Files.exists(finalModelfilePath)) {
				String finalModelfileContent = safeReadString(finalModelfilePath);
				context.log("[FORGE] Registering evolved model in Ollama via Ollama Protocol: " + dynamicModelName);
				managedService.createModel(dynamicModelName, finalModelfileContent);
				registeredForValidation = true;
				activeValidationRegistrationName = dynamicModelName;
				activeValidationOllamaUrl = ollamaUrl;
			}
		} catch (Exception ex) {
			context.log("[FORGE] Warning: Evolved Ollama model registration failed: " + ex.getMessage());
		}

		// Generation validation: several controlled prompts with a multi-signal
		// structural check. Structural validation only — not a semantic quality claim.
		if (registeredForValidation && numericalPass && !artifactParityFailed) {
			try {
				context.log("[FORGE] Initiating final validation on the generated custom EVO artifact: "
						+ dynamicModelName);
				String[] validationPrompts = {
						"Explain evolution genome data management in exactly one sentence.",
						"What is a transformer model?"
				};
				boolean generationPass = true;
				// Quality validation uses a low sampling temperature (matching the Modelfile
				// default) rather than the exploration temperature (1.18); high-temperature
				// sampling makes structural validation of a small base LM noisy and misleading.
				LlmConfig validationConfig = overallWinner.config.withTemperature(0.2f);
				for (String prompt : validationPrompts) {
					// The model was trained on conversation-formatted records
					// ("### user:\n...\n\n### assistant:\n..."). Presenting a raw prompt
					// (with no role markers) is out-of-distribution and biases the model
					// toward emitting EOS immediately, which previously produced the
					// misleading "empty response" validation failure. Wrap the prompt in the
					// exact training template so the structural generation check measures the
					// model, not a prompt-format mismatch.
					String validationResponse = queryOllama(ollamaUrl, dynamicModelName,
							buildConversationPrompt(prompt), validationConfig);
					context.log("[FORGE] Custom EVO Model Response: " + safePreview(validationResponse.trim(), 500));
					OutputAssessment assessment = assessOutput(validationResponse);
					if (!assessment.pass) {
						generationPass = false;
						if (!validationFailureReasons.isEmpty()) {
							validationFailureReasons += "; ";
						}
						validationFailureReasons += assessment.reason;
						break;
					}
				}
				if (generationPass) {
					generationIntegrityPassed = Boolean.TRUE;
					validationVerdict = "PASS";
					context.log("[FORGE][VALIDATION] Generation structural check passed (semantic quality NOT VERIFIED).");
				} else {
					generationIntegrityPassed = Boolean.FALSE;
					validationVerdict = "FAILED";
					context.log("[FORGE][VALIDATION] FAILED — " + validationFailureReasons
							+ ". The model is not a functional language model.");
				}
			} catch (Exception ex) {
				context.log("[FORGE] Warning: Querying the registered custom EVO model failed: " + ex.getMessage());
				String errMsg = ex.getMessage() != null ? ex.getMessage().toLowerCase() : "";
				// "token repeat limit reached" / "prediction aborted" is the signature of a
				// degenerate model stuck in a repetitive token loop — a real generation
				// defect, not merely an inability to run validation.
				if (errMsg.contains("repeat") || errMsg.contains("prediction aborted")) {
					generationIntegrityPassed = Boolean.FALSE;
					validationVerdict = "FAILED";
					if (!validationFailureReasons.isEmpty()) {
						validationFailureReasons += "; ";
					}
					validationFailureReasons += "repetitive output (generation aborted: token repeat limit reached)";
					context.log("[FORGE][VALIDATION] FAILED — " + validationFailureReasons
							+ ". The model is not a functional language model.");
				} else if ("PASS".equals(validationVerdict)) {
					validationVerdict = "NOT_VALIDATED";
				}
			}
		}

		// ------------------------------------------------------------------
		// Staged quality gate (ForgeQualityGate). Publication requires ALL of:
		// training completed, numerical validation passed, export/weights parity,
		// generation integrity passed AND independent SEMANTIC quality verified.
		// Semantic verification against held-out references is not available in this
		// path (the validation prompts have no reference continuations), so the gate
		// correctly yields QUALITY_NOT_VERIFIED and publication stays blocked: a
		// structurally valid but incoherent model must never become the 'evo' model.
		// ------------------------------------------------------------------
		// Independent semantic verification on HELD-OUT data. Earlier the gate could only
		// assert "semantic quality was not verified" because no reference continuations were
		// evaluated. Forge now generates a continuation for the prefix of held-out sequences
		// and compares it with the TRUE continuation using the independent evaluator. This is
		// the step that distinguishes structurally valid output from a model that has actually
		// learned to continue held-out language.
		eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.SetReport semanticSet = null;
		final java.util.List<String> semanticTerminationReasons = new ArrayList<>();
		try {
			if (winningModel != null && finalTokenizer != null
					&& (refineValSource != null || (activeEvodataFile != null && activeEvodataFile.isFile()))) {
				java.util.List<String> semanticGenerations = new ArrayList<>();
				java.util.List<String> semanticReferences = new ArrayList<>();
				java.util.List<Boolean> semanticTruncated = new ArrayList<>();
				int semanticCases = 0;
				final int SEMANTIC_PROMPT_TOKENS = 96;
				final int SEMANTIC_GEN_TOKENS = 32;
				java.util.List<SemanticValidationCase> independent =
						collectIndependentSemanticCases(finalTokenizer, 12,
								SEMANTIC_PROMPT_TOKENS, SEMANTIC_GEN_TOKENS);
				java.util.Set<String> semanticRoots = new java.util.LinkedHashSet<>();
				java.util.List<Object[]> fallbackCases = new ArrayList<>();
				if (independent.isEmpty() && refineValSource != null) {
					for (eu.kalafatic.evolution.forge.data.api.TrainingSample s : refineValSource) {
						if (fallbackCases.size() >= 12) break;
						if (s == null || s.inputIds == null || s.inputIds.length < 24 || s.labels == null) continue;
						int len = s.inputIds.length;
						int cut = Math.min(SEMANTIC_PROMPT_TOKENS, Math.max(8, len / 2));
						int[] promptIds = java.util.Arrays.copyOfRange(s.inputIds, 0, cut);
						java.util.List<Integer> refIds = new ArrayList<>();
						int refStart = cut - 1;
						for (int i = refStart; i < len && i < refStart + SEMANTIC_GEN_TOKENS; i++) {
							refIds.add(s.labels[i]);
						}
						String reference = finalTokenizer.decode(refIds);
						if (reference != null && !reference.trim().isEmpty()) {
							fallbackCases.add(new Object[]{promptIds, reference.trim()});
						}
					}
				}
				int totalAvailable = independent.isEmpty() ? fallbackCases.size() : independent.size();
				for (int caseIndex = 0; caseIndex < totalAvailable && semanticCases < 12; caseIndex++) {
					int[] promptIds;
					String reference;
					if (!independent.isEmpty()) {
						SemanticValidationCase sc = independent.get(caseIndex);
						promptIds = sc.promptIds;
						reference = sc.reference;
						semanticRoots.add(sc.root);
					} else {
						Object[] fc = fallbackCases.get(caseIndex);
						promptIds = (int[]) fc[0];
						reference = (String) fc[1];
					}
					eu.kalafatic.evolution.forge.model.inference.InferenceResult semanticResult =
							new eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine()
									.generate(winningModel,
											eu.kalafatic.evolution.forge.model.inference.InferenceRequest.builder()
													.inputIds(promptIds).maxTokens(SEMANTIC_GEN_TOKENS)
													.temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(),
											finalTokenizer);
					if (semanticResult == null) {
						context.log("[FORGE][SEMANTIC] case skipped: null generation result");
						continue;
					}
					if (!semanticResult.isSemanticEvidenceEligible()) {
						context.log("[FORGE][SEMANTIC] case skipped: ineligible termination reason "
								+ semanticResult.getTerminationReason());
						continue;
					}
					String generated = semanticResult.getGeneratedText() != null
							? semanticResult.getGeneratedText().trim() : "";
					if (generated.isEmpty() || reference == null || reference.trim().isEmpty()) continue;
					boolean truncated = semanticResult.isTruncation();
					semanticGenerations.add(generated);
					semanticReferences.add(reference.trim());
					semanticTruncated.add(truncated);
					semanticTerminationReasons.add(semanticResult.getTerminationReason().name());
					semanticCases++;
				}
				if (!semanticRoots.isEmpty()) {
					context.log("[FORGE][SEMANTIC] independent held-out roots=" + semanticRoots.size()
							+ " (one case per root; archive validation partition)");
				}
				// A handful of lucky completions must never approve a model: semantic
				// verification requires a minimum number of usable held-out cases. Too few
				// cases leave the stage NOT_VERIFIED (publication stays blocked).
				final int MIN_SEMANTIC_CASES = 6;
				if (semanticCases >= MIN_SEMANTIC_CASES) {
					semanticSet = eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator
							.evaluateSet(semanticGenerations, semanticReferences, semanticTruncated);
					context.log("[FORGE][SEMANTIC] " + semanticCases + " held-out continuations -> "
							+ semanticSet.status + " (terminations=" + semanticTerminationReasons
							+ ", " + semanticSet.reasons + ")");
					for (int i = 0; i < Math.min(3, semanticGenerations.size()); i++) {
						context.log("[FORGE][SEMANTIC] case " + (i + 1) + " generated: "
								+ safePreview(semanticGenerations.get(i), 200));
						context.log("[FORGE][SEMANTIC] case " + (i + 1) + " reference: "
								+ safePreview(semanticReferences.get(i), 200));
					}
				} else {
					context.log("[FORGE][SEMANTIC] only " + semanticCases
							+ " usable held-out continuation(s) (need " + MIN_SEMANTIC_CASES
							+ "); semantic quality NOT verified.");
				}
			}
		} catch (Exception ex) {
			context.log("[FORGE][SEMANTIC] held-out semantic verification failed: " + ex.getMessage());
		}
		// Stage evidence not produced by this pipeline path is passed as null (missing
		// evidence), never as true: checkpoint-restore verification and contextual-quality
		// verification require dedicated evaluation evidence; export/reload parity was
		// measured above and is passed explicitly.
		// CHECKPOINT-RESTORE VERIFICATION: reload the durable checkpoint directory and
		// confirm it holds the same weights as the trained host model. Previously this was
		// hardcoded null, which permanently blocked publication even for a good model.
		Boolean checkpointRestoreVerified = null;
		try {
			EvoModelArtifact checkpointArtifact = EvoModelArtifact.load(checkpointDir);
			EvoLlmModel checkpointModel = checkpointArtifact.createModel();
			double chkDiff = maxTensorAbsDiff(winningModel.parameters(), checkpointModel.parameters());
			checkpointRestoreVerified = chkDiff <= 1e-6;
			context.log("[FORGE][CHECKPOINT-RESTORE] " + (checkpointRestoreVerified ? "PASS" : "FAILED")
					+ " maxAbsDiff=" + chkDiff + " dir=" + checkpointDir);
		} catch (Exception ex) {
			checkpointRestoreVerified = Boolean.FALSE;
			context.log("[FORGE][CHECKPOINT-RESTORE] FAILED: " + ex.getMessage());
		}
		Boolean exportReloadParityVerified = !artifactParityFailed;
		// Contextual quality is established by the held-out continuation evidence: the
		// semantic evaluator already verifies the generated continuation is on-topic and
		// non-repetitive relative to the true reference (content + bigram overlap). Reuse
		// that verified evidence as the contextual stage rather than leaving it permanently
		// null (which previously blocked publication even for a semantically verified model).
		Boolean contextualQualityVerified =
				(semanticSet != null && semanticSet.status
						== eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.Status.VERIFIED)
								? Boolean.TRUE : null;
		eu.kalafatic.evolution.controller.quality.ForgeQualityGate qualityGate =
				eu.kalafatic.evolution.controller.quality.ForgeQualityGate.evaluateFull(
						true, numericalPass, checkpointRestoreVerified, exportReloadParityVerified,
						generationIntegrityPassed, semanticSet, contextualQualityVerified);
		validationVerdict = qualityGate.getVerdict().name();
		if ("PASS".equals(validationVerdict)) {
			context.log("[FORGE][VALIDATION] PASS — numeric, weights-parity and semantic quality verified.");
		}
		context.log("[FORGE][GATE] " + qualityGate.describe());

		// Publication gate: only a fully approved candidate may become the active
		// production model. QUALITY_NOT_VERIFIED / FAILED / NOT_VALIDATED / ERROR
		// candidates are retained for diagnostics but must not overwrite the 'evo'
		// alias or the models-dir GGUF.
		boolean published = false;
		if (forgeOomAborted.get()) {
			context.log("[FORGE] Publication skipped: OOM-containment abort is active.");
		} else if (qualityGate.isPublicationApproved()) {
			try {
				// Stage all file publications first; register the production 'evo' alias last
				// so a failure/OOM during file copy cannot leave a newly registered model.
				Path exportedGguf = forgeOutputDir.toPath().resolve("evo.gguf");
				if (Files.exists(exportedGguf)) {
					boolean copied = eu.kalafatic.evolution.controller.manager.LlamaService
							.copyToModelsDir(exportedGguf, dynamicModelName);
					if (!copied) {
						throw new java.io.IOException("copying forged GGUF/companion artifacts to model directories failed");
					}
					context.log("[FORGE] Copied forged GGUF and evo-native inference artifacts to controller lib/models directory.");
				}
				Path finalModelfilePath = forgeOutputDir.toPath().resolve("Modelfile");
				if (managedService != null && Files.exists(finalModelfilePath)) {
					context.log("[FORGE] Registering evolved model 'evo' alias via Ollama Protocol");
					managedService.createModel("evo", safeReadString(finalModelfilePath));
				}
				context.log("[FORGE] Evolved Ollama model registration complete!");
				published = true;
			} catch (Throwable ex) {
				if (ex instanceof OutOfMemoryError) {
					forgeOomAborted.set(true);
				}
				context.log("[FORGE] Warning publishing model: " + ex.getMessage()
						+ " (publication not marked approved)");
				if (ex instanceof OutOfMemoryError) {
					throw (OutOfMemoryError) ex;
				}
			}
		} else {
			context.log("[FORGE] Quality gate BLOCKED publication (verdict=" + validationVerdict
					+ (validationFailureReasons.isEmpty() ? "" : ", reason=" + validationFailureReasons)
					+ "). Artifacts retained for diagnostics; production 'evo' model left untouched.");
		}
		recordFinalQualityGate(activeExperimentId, qualityGate, published);

		long totalForgingDurationMs = System.currentTimeMillis() - overallForgingStartTime;
		context.log(String.format("[FORGE] Total sum time spent on forging: %s",
				eu.kalafatic.utils.time.DateUtils.formatDuration(totalForgingDurationMs)));

		// Save training-report.json safely
		try {
			JSONObject reportJson = new JSONObject();
			reportJson.put("modelName", dynamicModelName);
			reportJson.put("forgeMode", modelSource.getForgeMode());
			if (modelSource.getParentIdentifier() != null) {
				reportJson.put("parentModel", modelSource.getParentIdentifier());
			}
			reportJson.put("generationsTrained", generations);
			reportJson.put("cleanCorpusChars", cleanCorpusChars);
			reportJson.put("finalLoss", Double.isFinite(finalRefinementValLoss) ? finalRefinementValLoss
					: (Double.isFinite(finalRefinementLoss) ? finalRefinementLoss : overallWinner.loss));
			reportJson.put("finalTrainLoss", Double.isFinite(finalRefinementLoss) ? finalRefinementLoss : JSONObject.NULL);
			reportJson.put("finalValLoss", Double.isFinite(finalRefinementValLoss) ? finalRefinementValLoss : JSONObject.NULL);
			reportJson.put("screeningLoss", overallWinner.loss);
			reportJson.put("validation", validationVerdict);
			reportJson.put("uniformBaseline", uniformBaseline);
			reportJson.put("unigramBaseline", Double.isFinite(unigramBaseline) ? unigramBaseline : JSONObject.NULL);
			reportJson.put("numericalValidationPassed", numericalPass);
			if (!validationFailureReasons.isEmpty()) {
				reportJson.put("validationFailureReasons", validationFailureReasons);
			}
			reportJson.put("parameterCount", overallWinner.paramCount);
			// durationMs must describe the REFINEMENT that produced this model, not the
			// screening candidate record (which reported 0 ms after a 19-hour run).
			reportJson.put("durationMs", refineDurationMs);
			reportJson.put("refinementDurationMs", refineDurationMs);
			reportJson.put("winningCandidateTrainingDurationMs", overallWinner.durationMs);
			reportJson.put("totalForgingDurationMs", totalForgingDurationMs);
			// Screening fitness ranks candidates on the tiny screening subset. It is NOT the
			// refined model's loss and must never be presented as model quality.
			reportJson.put("fitnessScore", finiteOrWorst(overallWinner.fitness));
			reportJson.put("fitnessDefinition", "screening-subset loss used to rank candidates; not final model quality");

			// Actual optimizer-step and token accounting (streaming measures, it does not
			// precompute). plannedOptimizerSteps is the calibrated absolute horizon.
			reportJson.put("plannedOptimizerSteps", refinePlannedSteps);
			reportJson.put("executedOptimizerSteps", refineExecutedSteps);
			reportJson.put("processedTrainingTokens", refineProcessedTokens);
			reportJson.put("epochsTrained", finalEpochs);
			reportJson.put("effectiveEpochs", finalEpochs);
			reportJson.put("microBatchSize", microBatchSize);
			reportJson.put("accumulationSteps", accumulationSteps);
			reportJson.put("effectiveBatchSize", effectiveBatch);
			reportJson.put("epochsRequested", epochDecision.requestedEpochs);
			reportJson.put("epochsDerived", epochDecision.derivedEpochs);
			reportJson.put("epochsOverrideApplied", userEpochOverride);
			reportJson.put("epochsOverrideSource", epochOverrideSource);
			reportJson.put("autoSizingBudgetBytes", lastAutoSizingBudgetBytes);
			if (autoConfig != null) {
				reportJson.put("architectureSource", "AUTO");
				reportJson.put("autoConfiguration", autoConfig.toJson());
				reportJson.put("autoEpochs", autoConfig.autoEpochs);
				reportJson.put("epochOverrideApplied", autoConfig.epochOverrideApplied);
				reportJson.put("epochOverrideSource", autoConfig.epochOverrideSource);
				reportJson.put("autoArchitectureAlgorithmVersion", eu.kalafatic.evolution.forge.controller.service.sizing.AutoSizingService.ALGORITHM_VERSION);
				reportJson.put("autoTokensPerParam", (double) autoSizingTokens / Math.max(1, autoConfig.paramCount));
				reportJson.put("autoSizingTokens", autoSizingTokens);
				reportJson.put("tokenCountMethod", tokenCountMethod);
			} else {
				reportJson.put("architectureSource", "EXPLICIT_PRESET");
				reportJson.put("epochOverrideApplied", userEpochOverride);
				reportJson.put("epochOverrideSource", epochOverrideSource);
			}

			// Learning-rate trajectory (bounded sample of the ACTUAL LR used). The D1 defect
			// (whole refinement pinned to minLr) was invisible because this was never recorded.
			JSONObject lrJson = new JSONObject();
			lrJson.put("firstLr", refineLrTrajectory.isEmpty() ? JSONObject.NULL : refineLrTrajectory.get(0)[1]);
			lrJson.put("lastLr", Double.isFinite(refineLrLast[0]) ? refineLrLast[0] : JSONObject.NULL);
			lrJson.put("samples", refineLrTrajectory.size());
			JSONArray lrArr = new JSONArray();
			synchronized (refineLrTrajectory) {
				for (double[] sample : refineLrTrajectory) {
					JSONObject entry = new JSONObject();
					entry.put("step", (long) sample[0]);
					entry.put("lr", sample[1]);
					lrArr.put(entry);
				}
			}
			lrJson.put("trajectory", lrArr);
			reportJson.put("learningRate", lrJson);

			// Per-epoch training losses actually observed during refinement.
			JSONArray epochLosses = new JSONArray();
			if (lossHist != null) {
				for (Double l : lossHist) {
					if (l != null && Double.isFinite(l)) {
						epochLosses.put(l);
					}
				}
			}
			reportJson.put("epochTrainLosses", epochLosses);

			// Dataset identity + tokenizer provenance (sampling statistics are observable).
			JSONObject datasetJson = new JSONObject();
			datasetJson.put("fingerprint", activeDatasetFingerprint == null ? JSONObject.NULL : activeDatasetFingerprint);
			datasetJson.put("cleanCorpusChars", cleanCorpusChars);
			datasetJson.put("tokenizerSampleChars", tokenizerSampleChars);
			datasetJson.put("estimatedTokens", estimatedTokens);
			datasetJson.put("autoSizingTokens", autoSizingTokens);
			datasetJson.put("measuredSampleTokens", measuredSampleTokens);
			datasetJson.put("measuredCorpusTokensEstimate", measuredCorpusTokensEstimate);
			datasetJson.put("tokenCountMethod", tokenCountMethod);
			datasetJson.put("preparationEstimateMethod", "word-count * 1.3 heuristic");
			reportJson.put("dataset", datasetJson);

			JSONObject tokenizerJson = new JSONObject();
			tokenizerJson.put("vocabSize", finalTokenizer.getVocabSize());
			tokenizerJson.put("realVocabSize", finalTokenizer.getRealVocabSize());
			tokenizerJson.put("paddingTokens", finalTokenizer.getPaddingTokenCount());
			tokenizerJson.put("bpeSamplingBudgetChars", finalTokenizer.getMaxSamplingChars());
			tokenizerJson.put("bpeSampledChars", finalTokenizer.getLastSampledChars());
			tokenizerJson.put("bpeSampleRegions", finalTokenizer.getLastSampleSlices());
			reportJson.put("tokenizer", tokenizerJson);

			// Staged quality gate: training, numerical, generation-integrity, semantic,
			// publication. A model without semantic verification is NOT approved.
			JSONObject gateJson = new JSONObject();
			gateJson.put("verdict", qualityGate.getVerdict().name());
			gateJson.put("qualityStatus", qualityGate.qualityStatus());
			gateJson.put("publicationApproved", qualityGate.isPublicationApproved());
			JSONArray gateStates = new JSONArray();
			for (eu.kalafatic.evolution.controller.quality.ForgeQualityGate.State stage
					: eu.kalafatic.evolution.controller.quality.ForgeQualityGate.State.values()) {
				gateStates.put(stage.name() + "=" + (qualityGate.passed(stage) ? "YES" : "NO"));
			}
			gateJson.put("stages", gateStates);
			JSONArray gateReasons = new JSONArray();
			for (String reason : qualityGate.getReasons()) {
				gateReasons.put(reason);
			}
			gateJson.put("reasons", gateReasons);
			reportJson.put("qualityGate", gateJson);

			JSONObject semanticJson = new JSONObject();
			if (semanticSet != null) {
				semanticJson.put("status", semanticSet.status.name());
				semanticJson.put("cases", semanticSet.reports.size());
				JSONArray semanticReasons = new JSONArray();
				for (String reason : semanticSet.reasons) {
					semanticReasons.put(reason);
				}
				semanticJson.put("reasons", semanticReasons);
				JSONArray perCase = new JSONArray();
				for (int i = 0; i < semanticSet.reports.size(); i++) {
					eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.Report r =
							semanticSet.reports.get(i);
					JSONObject c = new JSONObject();
					c.put("status", r.status.name());
					if (i < semanticTerminationReasons.size()) {
						c.put("terminationReason", semanticTerminationReasons.get(i));
					}
					c.put("tokens", r.tokens);
					c.put("contentOverlap", r.contentOverlap);
					c.put("bigramOverlap", r.bigramOverlap);
					c.put("functionWordRate", r.functionWordRate);
					c.put("repetitionRatio", r.repetitionRatio);
					c.put("validWordRatio", r.validWordRatio);
					perCase.put(c);
				}
				semanticJson.put("perCase", perCase);
			} else {
				semanticJson.put("status", "NOT_VERIFIED");
				semanticJson.put("cases", 0);
			}
			reportJson.put("semanticVerification", semanticJson);

			JSONArray historyArr = new JSONArray();
			for (JSONObject gr : genReports) {
				historyArr.put(gr);
			}
			reportJson.put("generationHistory", historyArr);
			EvoModelArtifact.safeWriteString(forgeOutputDir.toPath().resolve("training-report.json"), reportJson.toString(4));
		} catch (Exception ex) {
			context.log("[FORGE] Warning saving training report: " + ex.getMessage());
		}

		context.log("[FORGE] Saved model artifacts to " + forgeOutputDir.getAbsolutePath()
				+ " (validation verdict: " + validationVerdict + ")");

		// Record all created artifacts in FileChangeTracker
		recordCreatedFile(evoFilePath.toFile());
		recordCreatedFile(forgeOutputDir);

		// Git staging is intentionally NOT performed here. The repository policy is that
		// Git is controlled exclusively by the user (Eclipse EGit); a Forge run must never
		// stage or commit unrelated working-tree changes. Earlier builds ran `git add .`
		// automatically, which staged the entire repository on every forged run.
		context.log("[FORGE] Git staging skipped: generated artifacts are left for explicit user review.");

		// Prepare Final Markdown Summary
		StringBuilder summaryBuilder = new StringBuilder();
		if ("PASS".equals(validationVerdict)) {
			summaryBuilder.append("# Generation completed — numerical validation, generation integrity and semantic quality PASSED.\n\n");
		} else {
			summaryBuilder.append("# Generation completed — model VALIDATION " + validationVerdict
					+ (qualityGate.isPublicationApproved() ? "" : " (publication blocked)")
					+ "\n\n");
		}
		summaryBuilder.append(String.join("\n", logs)).append("\n");
		summaryBuilder.append("### Winning Model: **" + dynamicModelName + "**\n\n");
		summaryBuilder.append("**Configuration:**\n");
		summaryBuilder.append(String.format("- **Vocabulary Size:** %d\n", overallWinner.config.vocabSize));
		summaryBuilder.append(String.format("- **Embedding Size:** %d\n", overallWinner.config.embeddingSize));
		summaryBuilder.append(String.format("- **Transformer Blocks:** %d\n", overallWinner.config.layers));
		summaryBuilder.append(String.format("- **Attention Heads:** %d\n\n", overallWinner.config.heads));

		summaryBuilder.append("**Training Statistics:**\n");
		summaryBuilder.append(String.format("- **Final Loss:** %.4f\n", reportedLoss));
		summaryBuilder.append(String.format("- **Uniform Baseline ln(%d):** %.4f\n", validationVocabSize, uniformBaseline));
		summaryBuilder.append(String.format("- **Unigram Baseline:** %s\n",
				Double.isFinite(unigramBaseline) ? String.format("%.4f", unigramBaseline) : "N/A"));
		summaryBuilder.append(String.format("- **Validation:** %s\n", validationVerdict));
		String semanticLabel = qualityGate.summaryLabel();
		summaryBuilder.append("- **Semantic Quality:** " + semanticLabel
				+ " — publication " + (qualityGate.isPublicationApproved() ? "approved" : "blocked") + "\n");
		if (!validationFailureReasons.isEmpty()) {
			summaryBuilder.append(String.format("- **Validation Failure:** %s\n", validationFailureReasons));
		}
		summaryBuilder.append(String.format("- **Parameter Count:** %d\n", overallWinner.paramCount));
		summaryBuilder.append(String.format("- **Winning Screening Candidate Training Duration:** %d ms (candidate search only)\n", overallWinner.durationMs));
		summaryBuilder.append(String.format("- **Refinement Training Duration:** %s\n",
				eu.kalafatic.utils.time.DateUtils.formatDuration(refineDurationMs)));
		summaryBuilder.append(String.format("- **Optimizer Steps (executed/planned):** %d / %s\n",
				refineExecutedSteps, refinePlannedSteps >= 0 ? String.valueOf(refinePlannedSteps) : "unknown"));
		summaryBuilder.append(String.format("- **Processed Training Tokens:** %d\n", refineProcessedTokens));
		summaryBuilder.append(String.format("- **Total Time Spent on Forging:** %s\n", eu.kalafatic.utils.time.DateUtils.formatDuration(totalForgingDurationMs)));
		summaryBuilder.append(String.format("- **Screening Fitness Score:** %.4f (candidate-search subset; see Final Loss for the refined model)\n\n", overallWinner.fitness));

		summaryBuilder.append("### Generated Artifacts & Export Location:\n");
		String uriPrefix = "file:///" + forgeOutputDir.getAbsolutePath().replace("\\", "/");
		String evoPrefix = "file:///" + forgeOutputDir.getParentFile().getAbsolutePath().replace("\\", "/");
		summaryBuilder.append(String.format("- **Portable Native Model File (*.evo):** [%s.evo](%s/%s.evo)\n",
				dynamicModelName, evoPrefix, dynamicModelName));
		summaryBuilder.append(
				String.format("- **Output Folder:** [%s/](%s/)\n", "forge-output/" + dynamicModelName, uriPrefix));
		summaryBuilder.append(String.format("- **Model GGUF:** [evo.gguf](%s/evo.gguf)\n", uriPrefix));
		summaryBuilder.append(String.format("- **Ollama Modelfile:** [Modelfile](%s/Modelfile)\n", uriPrefix));
		summaryBuilder.append(
				String.format("- **Vocabulary / Tokenizer:** [tokenizer.json](%s/tokenizer.json)\n", uriPrefix));
		summaryBuilder.append(String.format("- **Model Configuration:** [config.json](%s/config.json)\n", uriPrefix));
		summaryBuilder.append(String.format("- **Model Weights:** [weights.bin](%s/weights.bin)\n", uriPrefix));
		summaryBuilder.append(String.format("- **Checkpoint Directory:** [checkpoint/](%s/checkpoint/)\n", uriPrefix));
		summaryBuilder.append(
				String.format("- **Training Report:** [training-report.json](%s/training-report.json)\n", uriPrefix));

		FinalResponseAssembler assembler = new FinalResponseAssembler();
		FinalResponse finalResponse = assembler.assemble(context, summaryBuilder.toString(), true,
				context.getStartTime());

		OrchestratorResponse response = new OrchestratorResponse();
		response.setResultType(ResultType.CHAT);
		response.setFinalResponse(finalResponse);

		iterationManager.transition(SystemState.DONE, context);
		EvolutionProgressPublisher.completeIteration(context);

		if (mainTelemetry != null && overallWinner != null) {
			mainTelemetry.currentLoss = overallWinner.loss;
			mainTelemetry.addLog("INFO", String.format("Evolution pipeline complete. Overall winner loss: %.4f", overallWinner.loss));
		}
		activeValidationRegistrationName = null;
		activeValidationOllamaUrl = null;

		return response;
		} catch (OutOfMemoryError oom) {
			forgeOomAborted.set(true);
			String tempRegistration = activeValidationRegistrationName;
			if (tempRegistration != null && !tempRegistration.isBlank()) {
				try {
					String cleanupUrl = activeValidationOllamaUrl != null ? activeValidationOllamaUrl : "http://localhost:11434";
					eu.kalafatic.evolution.controller.manager.OllamaService svc =
							eu.kalafatic.evolution.controller.manager.OllamaManager.getInstance()
									.getService(cleanupUrl);
					if (svc != null) svc.deleteModel(tempRegistration);
				} catch (Throwable cleanupIgnored) {
					// best-effort cleanup of temporary validation registration on OOM
				}
			}
			context.log("[FORGE-OOM-CONTAINMENT] Uncaught OutOfMemoryError: run aborted before publication; "
					+ "temporary validation registration cleanup attempted.");
			throw oom;
		} finally {
			clearEngineRunCaches();
			releaseGpuAdmissionLease();
			// Safety net: release any refinement heap reservation still held if the run
			// aborted before the post-training release (release is idempotent).
			memoryAdmission.release("final-refinement");
			// On an OOM-containment abort the terminal status must stay FAILED; the default
			// unregister path would otherwise clobber it back to COMPLETED (a false PASS).
			if (forgeOomAborted.get()) {
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance()
						.unregisterActiveTrainer(sid, false);
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance()
						.updateSessionTerminalStatus(sid, "FAILED");
			} else {
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().unregisterActiveTrainer(sid, true);
			}
		}
	}

	private SimpleBPETokenizer cachedTokenizer = null;
	private String cachedTokenizerCorpus = null;
	private int cachedTokenizerVocabSize = -1;
	private List<Integer> cachedEncodedCorpusTokens = null;

	/** Immutable candidate dataset view shared by every candidate with the same sample key. */
	private static final class CandidateDatasetView {
		final String cacheKey;
		final List<eu.kalafatic.evolution.forge.data.api.TrainingSample> allSamples;
		final List<eu.kalafatic.evolution.forge.data.api.TrainingSample> trainSamples;
		final List<eu.kalafatic.evolution.forge.data.api.TrainingSample> valSamples;
		CandidateDatasetView(String cacheKey,
				List<eu.kalafatic.evolution.forge.data.api.TrainingSample> allSamples,
				List<eu.kalafatic.evolution.forge.data.api.TrainingSample> trainSamples,
				List<eu.kalafatic.evolution.forge.data.api.TrainingSample> valSamples) {
			this.cacheKey = cacheKey;
			this.allSamples = allSamples;
			this.trainSamples = trainSamples;
			this.valSamples = valSamples;
		}
	}
	private final java.util.Map<String, CandidateDatasetView> cachedCandidateDatasets = new java.util.HashMap<>();
	/**
	 * Canonical archive for the active run. When set, candidate screening/refinement
	 * validation is built from the archive's independent held-out {@code val_data.jsonl}
	 * partition instead of splitting train windows. Cleared with the other run caches.
	 */
	private java.io.File activeEvodataFile = null;

	/**
	 * Canonical content-derived dataset fingerprint for the current run. It is derived
	 * from the {@code .evodata} metadata (SHA-256 of {@code data.jsonl}), which is
	 * deterministic and independent of archive filenames/timestamps — unlike the previous
	 * {@code cleanCorpus.hashCode()}, which required materializing the complete corpus
	 * String and was unstable across preparation runs. Used for checkpoint/experiment
	 * resume identity.
	 */
	private String activeDatasetFingerprint = null;
	/** Durable experiment id of the most recent AUTO search (null when none ran). */
	private volatile String activeExperimentId = null;

	private synchronized SimpleBPETokenizer getOrCreateCachedTokenizer(String corpus, int targetVocabSize, ForgeModelSource modelSource) {
		if (cachedTokenizer != null && cachedTokenizerVocabSize == targetVocabSize && java.util.Objects.equals(cachedTokenizerCorpus, corpus)) {
			return cachedTokenizer;
		}
		SimpleBPETokenizer tok = modelSource != null ? modelSource.getTokenizer(corpus, targetVocabSize) : trainTokenizerWithFullVocab(corpus, targetVocabSize);
		this.cachedTokenizer = tok;
		this.cachedTokenizerCorpus = corpus;
		this.cachedTokenizerVocabSize = targetVocabSize;
		this.cachedEncodedCorpusTokens = null;
		this.cachedCandidateDatasets.clear();
		return tok;
	}

	/** Resolves the canonical {@code .evodata} archive file for the current run. */
	private java.io.File resolveEvodataFile(eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult prepResult) {
		if (prepResult != null && prepResult.getOutputPath() != null && !prepResult.getOutputPath().isEmpty()) {
			return new java.io.File(prepResult.getOutputPath());
		}
		if (prepResult != null && prepResult.getArtifact() != null) {
			return prepResult.getArtifact().getArtifactFile();
		}
		return null;
	}

	/**
	 * Resolves the canonical dataset fingerprint for checkpoint/experiment identity. It
	 * prefers the content-derived SHA-256 recorded in the {@code .evodata} metadata
	 * (deterministic, independent of archive filename/timestamp). When a legacy artifact
	 * has no recorded checksum, it falls back to a bounded SHA-256 over the training entry
	 * bytes of the archive file (read incrementally) — never the complete corpus String.
	 */
	private String resolveDatasetFingerprint(eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult prepResult) {
		if (prepResult != null && prepResult.getArtifact() != null) {
			String fp = prepResult.getArtifact().getDatasetFingerprint();
			if (fp != null && !fp.isEmpty()) {
				return fp;
			}
		}
		// Legacy fallback: hash the .evodata archive file content incrementally.
		java.io.File artifactFile = null;
		if (prepResult != null && prepResult.getArtifact() != null) {
			artifactFile = prepResult.getArtifact().getArtifactFile();
		} else if (prepResult != null && prepResult.getOutputPath() != null && !prepResult.getOutputPath().isEmpty()) {
			artifactFile = new java.io.File(prepResult.getOutputPath());
		}
		if (artifactFile != null && artifactFile.exists()) {
			try (java.io.InputStream in = new java.io.FileInputStream(artifactFile)) {
				java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
				byte[] buf = new byte[8192];
				int n;
				while ((n = in.read(buf)) > 0) {
					md.update(buf, 0, n);
				}
				StringBuilder hex = new StringBuilder();
				for (byte b : md.digest()) {
					hex.append(String.format("%02x", b));
				}
				return "sha256:" + hex;
			} catch (Exception ex) {
				context.log("[FORGE][WARN] Dataset fingerprint fallback failed: " + ex.getMessage());
			}
		}
		return "unknown:" + System.identityHashCode(this);
	}

	private synchronized List<Integer> getOrCreateEncodedCorpus(SimpleBPETokenizer tokenizer, String cleanCorpus) {
		if (cachedEncodedCorpusTokens != null && cachedTokenizer == tokenizer) {
			return cachedEncodedCorpusTokens;
		}
		// No artificial token cap: the complete corpus is encoded. (Bounded-memory
		// streaming is handled by StreamingTrainingData for the final training path.)
		List<Integer> encoded = tokenizer.encode(cleanCorpus);
		this.cachedEncodedCorpusTokens = encoded;
		return encoded;
	}

	private void clearEngineRunCaches() {
		this.cachedTokenizer = null;
		this.cachedTokenizerCorpus = null;
		this.cachedTokenizerVocabSize = -1;
		this.cachedEncodedCorpusTokens = null;
		this.cachedCandidateDatasets.clear();
		this.activeDatasetFingerprint = null;
		this.activeExperimentId = null;
		this.activeEvodataFile = null;
	}

	/**
	 * Immutable, reusable candidate dataset view. All candidates with the same tokenizer/
	 * sequence/sample key share the same TrainingSample instances and split lists; no
	 * per-candidate full dataset copy is created.
	 */
	private synchronized CandidateDatasetView getOrCreateCandidateDataset(
			SimpleBPETokenizer tokenizer,
			List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> normSamples,
			String cleanCorpus, int requestedSeqLen, int maxSamples, int configuredVocabSize) {
		int seqLen = Math.max(1, requestedSeqLen);
		boolean archiveVal = activeEvodataFile != null && activeEvodataFile.isFile();
		String archiveTag = archiveVal ? "|valArchive=" + activeEvodataFile.getAbsolutePath()
				+ ":" + activeEvodataFile.length() : "";
		String cacheKey = configuredVocabSize + "_" + seqLen + "_" + maxSamples + archiveTag;
		CandidateDatasetView cached = cachedCandidateDatasets.get(cacheKey);
		if (cached != null) {
			return cached;
		}
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> samples;
		DatasetBuilder db = new DatasetBuilder();
		boolean corpusFallback = false;
		if (normSamples != null && !normSamples.isEmpty()) {
			samples = db.buildTrainingSamples(normSamples, tokenizer, seqLen, maxSamples);
		} else {
			corpusFallback = true;
			List<Integer> allTokens = getOrCreateEncodedCorpus(tokenizer, cleanCorpus);
			int stride = Math.max(1, seqLen / 2);
			List<DatasetBuilder.Sample> sliding = db.buildSlidingWindow(allTokens, seqLen, stride, maxSamples);
			samples = new ArrayList<>();
			for (DatasetBuilder.Sample sample : sliding) {
				int len = sample.input.size();
				int[] inputIds = new int[len];
				int[] labels = new int[len];
				boolean[] lossMask = new boolean[len];
				float[] attMask = new float[len];
				for (int i = 0; i < len; i++) {
					inputIds[i] = sample.input.get(i);
					labels[i] = (i + 1 < len) ? sample.input.get(i + 1)
							: (sample.target != null ? sample.target : sample.input.get(i));
					lossMask[i] = i < len - 1;
					attMask[i] = 1.0f;
				}
				samples.add(new eu.kalafatic.evolution.forge.data.api.TrainingSample(
						inputIds, labels, lossMask, attMask));
				if (samples.size() >= maxSamples) break;
			}
		}
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> trainList;
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> valList;
		boolean usedArchiveVal = false;
		if (archiveVal && !corpusFallback) {
			int valRecordCap = Math.max(1000, maxSamples);
			List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> valNorms = Collections.emptyList();
			try {
				valNorms = new eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData(
						activeEvodataFile, "val_data.jsonl").sampleBounded(valRecordCap);
			} catch (Exception ex) {
				context.log("[FORGE-DATASET] Candidate validation archive read failed: " + ex.getMessage());
			}
			if (!valNorms.isEmpty()) {
				valList = db.buildTrainingSamples(valNorms, tokenizer, seqLen, Integer.MAX_VALUE);
				usedArchiveVal = !valList.isEmpty();
			} else {
				valList = Collections.emptyList();
			}
			trainList = samples;
			if (!usedArchiveVal) {
				// Explicit fallback when the archive has no val_data entry: split by record
				// boundary (not by window index) so overlapping windows of the same document
				// do not leak between train and validation.
				trainList = new ArrayList<>();
				valList = new ArrayList<>();
				int n = samples.size();
				int trainCount = (int) (n * 0.8);
				if (trainCount <= 0 && n > 0) trainCount = n;
				trainList.addAll(samples.subList(0, trainCount));
				valList.addAll(samples.subList(trainCount, n));
			}
			List<eu.kalafatic.evolution.forge.data.api.TrainingSample> allList = new ArrayList<>(trainList);
			allList.addAll(valList);
			List<eu.kalafatic.evolution.forge.data.api.TrainingSample> all =
					Collections.unmodifiableList(allList);
			trainList = Collections.unmodifiableList(new ArrayList<>(trainList));
			valList = Collections.unmodifiableList(new ArrayList<>(valList));
			CandidateDatasetView view = new CandidateDatasetView(cacheKey, all, trainList, valList);
			cachedCandidateDatasets.put(cacheKey, view);
			context.log("[FORGE-DATASET] Immutable candidate dataset view cached: key=" + cacheKey
					+ " total=" + all.size() + " train=" + trainList.size() + " val=" + valList.size()
					+ " valRecords=" + valNorms.size() + " valRecordCap=" + valRecordCap
					+ " validationSource=" + (usedArchiveVal ? "archive_val_data" : "recordSplitFallback")
					+ " sharedAcrossCandidates=true");
			return view;
		}
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> all =
				Collections.unmodifiableList(new ArrayList<>(samples));
		int total = all.size();
		int trainCount = (int) (total * 0.8);
		if (trainCount <= 0 && total > 0) trainCount = total;
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> train =
				Collections.unmodifiableList(new ArrayList<>(all.subList(0, trainCount)));
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> val =
				Collections.unmodifiableList(new ArrayList<>(all.subList(trainCount, total)));
		CandidateDatasetView view = new CandidateDatasetView(cacheKey, all, train, val);
		cachedCandidateDatasets.put(cacheKey, view);
		context.log("[FORGE-DATASET] Immutable candidate dataset view cached: key=" + cacheKey
				+ " total=" + total + " train=" + train.size() + " val=" + val.size()
				+ " sharedAcrossCandidates=true");
		return view;
	}

	/**
	 * Observes heap pressure at a candidate boundary without manual GC orchestration.
	 * Java's collector reclaims unreachable completed-candidate objects according to
	 * normal allocation pressure; blocking a new candidate on raw heapUsed would treat
	 * normal uncollected garbage as a hard resource failure. This boundary therefore
	 * records the observation and allows candidate allocation to proceed, relying on
	 * the memory-efficient architecture and normal GC; runtime containment during
	 * training remains available for sustained genuine pressure.
	 */
	private boolean ensureHeapCanStartCandidate(String phase) {
		MemoryAdmissionService.Snapshot s = memoryAdmission.snapshotHeapOnly();
		MemoryAdmissionService.PressureState p = memoryAdmission.assessPressure(s);
		context.log(String.format(
				"[FORGE-HEAP-GATE] phase=%s state=OBSERVED pressure=%s heapUsed=%dMB heapMax=%dMB",
				phase, p, s.heapUsed / (1024 * 1024), s.heapMax / (1024 * 1024)));
		return true;
	}

	private static JSONObject candidateConfigJson(CandidateConfig config) {
		JSONObject cfg = new JSONObject();
		cfg.put("vocabSize", config.vocabSize);
		cfg.put("dModel", config.dModel);
		cfg.put("numHeads", config.numHeads);
		cfg.put("numBlocks", config.numBlocks);
		cfg.put("dff", config.dff);
		cfg.put("maxSeqLen", config.maxSeqLen);
		cfg.put("learningRate", (double) config.learningRate);
		cfg.put("effectiveBatch", config.effectiveBatch);
		cfg.put("accumulationSteps", config.accumulationSteps);
		cfg.put("weightDecay", (double) config.weightDecay);
		cfg.put("clipFactor", (double) config.clipFactor);
		return cfg;
	}

	private static JSONObject candidateMetricsJson(SuccessiveHalvingSearch.CandidateMetrics m) {
		JSONObject json = new JSONObject();
		json.put("trainLoss", Double.isFinite(m.trainLoss) ? m.trainLoss : JSONObject.NULL);
		json.put("valLoss", Double.isFinite(m.valLoss) ? m.valLoss : JSONObject.NULL);
		json.put("epochs", m.epochs);
		json.put("steps", m.steps);
		json.put("tokens", m.tokens);
		json.put("diverged", m.diverged);
		json.put("overfit", m.overfit);
		json.put("stopReason", m.stopReason != null ? m.stopReason : JSONObject.NULL);
		json.put("durationMs", m.durationMs);
		json.put("classification", m.failureClass != null ? m.failureClass.name() : "UNKNOWN");
		json.put("started", m.started);
		return json;
	}

	/** Reads only metadata/header/trailer from a candidate checkpoint (no payload allocation). */
	private static TrainingCheckpoint readCheckpointMetadataOnly(Path checkpointPath) throws Exception {
		return TrainingCheckpoint.loadMetadataOnly(checkpointPath);
	}

	private static boolean checkpointMatchesCandidate(TrainingCheckpoint meta, CandidateConfig config,
			int expectedSeqLen, int expectedVocabSize, String datasetFingerprint) {
		if (meta == null) return false;
		if (meta.getDModel() != config.dModel || meta.getNumHeads() != config.numHeads
				|| meta.getNumBlocks() != config.numBlocks || meta.getDff() != config.dff) {
			return false;
		}
		if (expectedSeqLen > 0 && meta.getMaxSeqLen() != expectedSeqLen) return false;
		if (expectedVocabSize > 0 && meta.getVocabSize() != expectedVocabSize) return false;
		if (datasetFingerprint != null && !datasetFingerprint.isBlank()
				&& meta.getDatasetFingerprint() != null && !meta.getDatasetFingerprint().isBlank()
				&& !datasetFingerprint.equals(meta.getDatasetFingerprint())) {
			return false;
		}
		return true;
	}

	/**
	 * Read-only recovery lookup: returns the persisted metrics for a completed candidate
	 * stage (reconstructed from metrics.json or legacy checkpoint header) without loading
	 * weights into heap. Returns null when the stage was not completed or its checkpoint
	 * is missing/corrupt/incompatible. Never modifies the experiment artifacts.
	 */
	public static SuccessiveHalvingSearch.CandidateMetrics loadRecoverableCandidateStage(
			ForgeExperimentStore store, String experimentId, CandidateConfig config,
			SuccessiveHalvingSearch.StageType stage, int requestedEpochs,
			String datasetFingerprint, int expectedSeqLen, int expectedVocabSize) {
		if (store == null || experimentId == null || config == null || stage == null) return null;
		String candidateId = config.signature();
		try {
			if (!store.hasCandidateMetadata(experimentId, candidateId)) return null;
			JSONObject meta = store.loadCandidateMetadata(experimentId, candidateId);
			String state = meta.optString("state", "");
			boolean completed;
			if (stage == SuccessiveHalvingSearch.StageType.SCREEN) {
				completed = "SCREENED".equals(state) || "PROMOTED".equals(state)
						|| "REFINING".equals(state) || "REFINED".equals(state)
						|| "SELECTED".equals(state) || "ELIMINATED".equals(state);
			} else {
				completed = "REFINED".equals(state) || "SELECTED".equals(state);
			}
			if (!completed) return null;

			ForgeExperimentStore.Phase phase = stage == SuccessiveHalvingSearch.StageType.SCREEN
					? ForgeExperimentStore.Phase.SCREENING : ForgeExperimentStore.Phase.REFINEMENT;
			Path cpPath = store.checkpointPathIfExists(experimentId, candidateId, phase,
					ForgeExperimentStore.CheckpointKind.BEST);
			if (cpPath == null) {
				cpPath = store.checkpointPathIfExists(experimentId, candidateId, phase,
						ForgeExperimentStore.CheckpointKind.LATEST);
			}
			if (cpPath == null) return null;
			TrainingCheckpoint header = readCheckpointMetadataOnly(cpPath);
			store.validateIdentity(header, experimentId, candidateId);
			if (!checkpointMatchesCandidate(header, config, expectedSeqLen, expectedVocabSize,
					datasetFingerprint)) {
				return null;
			}

			JSONObject allMetrics = store.loadMetrics(experimentId, candidateId);
			JSONObject phaseMetrics = allMetrics.optJSONObject(phase.name().toLowerCase());
			if (phaseMetrics != null
					&& "SUCCESS".equals(phaseMetrics.optString("classification", ""))
					&& phaseMetrics.optBoolean("started", false)
					&& phaseMetrics.has("trainLoss") && phaseMetrics.has("valLoss")) {
				double trainLoss = phaseMetrics.optDouble("trainLoss", Double.NaN);
				double valLoss = phaseMetrics.optDouble("valLoss", Double.NaN);
				if (Double.isFinite(trainLoss) && Double.isFinite(valLoss)) {
					return new SuccessiveHalvingSearch.CandidateMetrics(trainLoss, valLoss,
							phaseMetrics.optInt("epochs", requestedEpochs),
							phaseMetrics.optLong("steps", 0L),
							phaseMetrics.optLong("tokens", 0L),
							phaseMetrics.optBoolean("diverged", false),
							phaseMetrics.optBoolean("overfit", false),
							phaseMetrics.isNull("stopReason") ? null : phaseMetrics.optString("stopReason", null),
							phaseMetrics.optLong("durationMs", 0L),
							TrainingFailureClass.SUCCESS, true);
				}
			}

			// Legacy/read-only fallback (e.g. original production experiment had durable
			// checkpoints but no metrics.json): reconstruct from checkpoint header/trailer.
			double trainLoss = header.getLastTrainLoss();
			double valLoss = header.getLastValLoss();
			if (!Double.isFinite(trainLoss) || !Double.isFinite(valLoss)) return null;
			int epochsReported = requestedEpochs;
			return new SuccessiveHalvingSearch.CandidateMetrics(trainLoss, valLoss,
					epochsReported, header.getTotalOptimizerSteps(), header.getProcessedTokens(),
					false, false, null, meta.optLong("durationMs", 0L),
					TrainingFailureClass.SUCCESS, true);
		} catch (Exception invalidOrCorrupt) {
			return null;
		}
	}

	private void recordCreatedFile(File file) {
		if (file == null || !file.exists())
			return;
		if (file.isDirectory()) {
			File[] children = file.listFiles();
			if (children != null) {
				for (File child : children) {
					recordCreatedFile(child);
				}
			}
			return;
		}
		try {
			Path projectPath = context.getProjectRoot().toPath().toAbsolutePath().normalize();
			Path filePath = file.toPath().toAbsolutePath().normalize();
			String relPath;
			if (filePath.startsWith(projectPath)) {
				relPath = projectPath.relativize(filePath).toString().replace('\\', '/');
			} else {
				relPath = projectPath.relativize(filePath).toString().replace('\\', '/');
			}
			if (!FileFilterUtil.isSystemFile(relPath)) {
				context.getFileChangeTracker().recordChange(relPath, FileChangeTracker.ChangeType.NEW);
			}
		} catch (Exception e) {
			context.log("[FORGE] Warning recording file change for " + file + ": " + e.getMessage());
		}
	}

	/**
	 * Resolves the training device (AUTO/CPU/CUDA via {@code evo.forge.device}), logs
	 * the selection truthfully, and returns the selected device. The backend reports
	 * the actual execution device separately once a training session is established.
	 */
	private TrainingDevice selectTrainingDevice() {
		ForgeDeviceSelector.Policy policy = ForgeDeviceSelector.resolvePolicy();
		ForgeDeviceSelector.Selection sel = ForgeDeviceSelector.select(policy);
		context.log(String.format(
				"[FORGE-TRAINING] selectedDevice=%s actualDevice=%s backend=%s cudaAvailable=%b%s",
				sel.selected.label(), sel.selected.label(), sel.selected.backendName(), sel.cudaAvailable,
				sel.note != null ? " | note=" + sel.note : ""));
		return sel.selected;
	}

	/**
	 * GPU admission gate for a training phase. Resolves the device policy, runs VRAM
	 * inspection + memory estimation, and admits CUDA only on READY_GPU, CPU only on an
	 * explicit CPU selection. Any other state BLOCKS training (no silent CUDA→CPU fallback):
	 * the admission result is persisted and an explanatory failure is thrown.
	 */
	// Process-wide GPU admission lease: prevents concurrent Forge training jobs from
	// independently passing admission against the same free VRAM.
	private static final GpuAdmissionLease GPU_ADMISSION_LEASE = new GpuAdmissionLease();

	// Single GPU VRAM inspection seam reused by admission, pressure monitoring and
	// lifecycle diagnostics (no duplicate VRAM accounting).
	private final GpuVramInspector gpuVramInspector =
			new FallbackGpuVramInspector(new NvidiaSmiGpuVramInspector(), new CudaDeviceGpuVramInspector());

	// Continuous GPU memory-pressure monitor (warning 512 MiB free, critical 128 MiB free).
	private final GpuVramMonitor gpuVramMonitor =
			new GpuVramMonitor(gpuVramInspector, 512L * 1024 * 1024, 128L * 1024 * 1024);

	// Central memory admission authority (single source of truth for heap / native / system
	// RAM / VRAM). Reuses the existing GPU VRAM inspection seam — no second VRAM accounting.
	private final MemoryAdmissionService memoryAdmission = new MemoryAdmissionService(gpuVramInspector);

	// AUTO sizing/search resource provenance for the active run.
	private volatile long lastAutoSizingBudgetBytes = -1L;
	private volatile TrainingFailureClass lastAutoSizingFailureClass = null;
	private volatile String lastAutoSizingFailureMessage = null;
	private volatile TrainingFailureClass lastSearchFailureClass = null;
	private volatile String lastSearchFailureMessage = null;
	private volatile String lastSearchCandidatesJson = null;
	private volatile TrainingFailureClass lastLegacyFailureClass = null;
	private volatile String lastLegacyFailureMessage = null;
	private volatile boolean lastLegacyStarted = false;
	private volatile boolean lastSearchInterrupted = false;
	private volatile String lastSearchInterruptedCandidatesJson = null;

	/** Logs GPU occupancy/lifecycle state including lease and ENR shared-runtime counters. */
	private void logGpuLifecycle(String phase, String event) {
		try {
			GpuVramSnapshot snap = gpuVramInspector.inspect();
			context.log("[FORGE-GPU-LIFECYCLE] "
					+ GpuMemoryDiagnostics.lifecycleSummary(phase, event, snap, GPU_ADMISSION_LEASE));
		} catch (Exception ex) {
			context.log("[FORGE-GPU-LIFECYCLE] phase=" + phase + " event=" + event
					+ " diagnostics unavailable: " + ex.getMessage());
		}
	}

	/**
	 * Clean pre-training termination. Records the classified outcome (NOT_STARTED), does
	 * not create any model checkpoint/export, and never falls back to CPU silently.
	 */
	private OrchestratorResponse abortForgeBeforeTraining(String sid, IterationManager iterationManager,
			String stage, TrainingFailureClass classification, String reason, JSONObject details) {
		TrainingFailureClass cls = classification == null
				? TrainingFailureClass.RESOURCE_UNAVAILABLE : classification;
		JSONObject outcome = details != null ? new JSONObject(details.toString()) : new JSONObject();
		outcome.put("stage", stage);
		if (!outcome.has("state")) outcome.put("state", "NOT_STARTED");
		outcome.put("classification", cls.name());
		if (!outcome.has("trainingStarted")) outcome.put("trainingStarted", false);
		if (!outcome.has("checkpointCreated")) outcome.put("checkpointCreated", false);
		if (!outcome.has("exportCreated")) outcome.put("exportCreated", false);
		outcome.put("reason", reason == null ? "" : reason);
		context.log("[FORGE-RUN-OUTCOME] " + outcome);
		try {
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance()
					.updateUiState(sid, "forgeRunOutcome", outcome.toString());
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance()
					.updateSessionTerminalStatus(sid, "FAILED");
		} catch (Exception ignored) {
		}
		iterationManager.transition(SystemState.FAILED, context);
		OrchestratorResponse fail = new OrchestratorResponse();
		fail.setResultType(ResultType.CHAT);
		fail.setSummary("FORGE blocked before training: " + cls.name());
		fail.setContent("FORGE aborted before training (stage=" + stage + ", classification=" + cls.name()
				+ "): " + (reason == null ? "" : reason)
				+ ". Training has NOT started; no checkpoint or model was exported or registered in Ollama.");
		return fail;
	}

	// OOM-containment latch for the current evolution run. Set by the refinement
	// heap-pressure gate when it stops training; read by the outer finally block so the
	// terminal workflow status is FAILED (never clobbered back to COMPLETED).
	private volatile String activeValidationRegistrationName = null;
	private volatile String activeValidationOllamaUrl = null;
	private final java.util.concurrent.atomic.AtomicBoolean forgeOomAborted =
			new java.util.concurrent.atomic.AtomicBoolean(false);

	/** Releases the GPU admission lease (idempotent; called from the phase finally blocks). */
	private void releaseGpuAdmissionLease() {
		if (GPU_ADMISSION_LEASE.isHeld()) {
			context.log("[FORGE-GPU-LIFECYCLE] lease released (holder=" + GPU_ADMISSION_LEASE.getHolder() + ")");
		}
		GPU_ADMISSION_LEASE.release();
	}

	/** Polls GPU memory pressure at a training boundary and logs WARNING/CRITICAL. */
	private void checkGpuMemoryPressure(String phase) {
		try {
			GpuVramMonitor.Level level = gpuVramMonitor.check();
			if (level == GpuVramMonitor.Level.WARNING || level == GpuVramMonitor.Level.CRITICAL) {
				context.log("[FORGE-GPU-MONITOR] phase=" + phase + " memory-pressure=" + level);
			}
		} catch (Exception ignored) {
			// monitoring must never break training
		}
	}

	/**
	 * Runtime heap-pressure gate wired into the refinement training loops. On
	 * CRITICAL / RECOVERY_REQUIRED pressure it commands the training loop to stop
	 * (via {@code requestStop}) and returns {@code true} exactly once (the first
	 * transition into the stop state) so the caller can persist an emergency
	 * checkpoint. Non-fatal pressure (ELEVATED / HIGH) is only logged, throttled to
	 * one line per 30s so the gate itself never becomes a log-flood leak.
	 */
	private boolean enforceRefinementHeapPressure(String phase, Runnable requestStop,
			java.util.concurrent.atomic.AtomicBoolean oomAborted, long[] lastLogMillis) {
		try {
			// Heap-only snapshot: this gate runs at per-optimizer-step frequency, so it must
			// not invoke the (expensive) VRAM inspector that a full snapshot() would trigger.
			MemoryAdmissionService.Snapshot s = memoryAdmission.snapshotHeapOnly();
			MemoryAdmissionService.PressureState p = memoryAdmission.assessPressure(s);
			if (p.requiresStop()) {
				if (oomAborted.compareAndSet(false, true)) {
					context.log(String.format(
							"[FORGE-OOM-CONTAINMENT] phase=%s pressure=%s heapUsed=%dMB heapMax=%dMB — stopping refinement, preserving last checkpoint",
							phase, p, s.heapUsed / (1024 * 1024), s.heapMax / (1024 * 1024)));
					if (requestStop != null) {
						try {
							requestStop.run();
						} catch (Exception ignored) {
							// a stop request failure must not break training
						}
					}
					return true;
				}
				return false;
			}
			long now = System.currentTimeMillis();
			if (p != MemoryAdmissionService.PressureState.NORMAL && now - lastLogMillis[0] >= 30_000L) {
				lastLogMillis[0] = now;
				context.log(String.format(
						"[FORGE-HEAP-PRESSURE] phase=%s pressure=%s heapUsed=%dMB heapMax=%dMB",
						phase, p, s.heapUsed / (1024 * 1024), s.heapMax / (1024 * 1024)));
			}
		} catch (Exception ignored) {
			// containment must never itself break training
		}
		return false;
	}

	private TrainingDevice admitTrainingDevice(String phase, int vocabSize, int hiddenSize, int layers,
			int heads, int dff, int seqLen, int batchSize) {
		return admitTrainingDevice(phase, vocabSize, hiddenSize, layers, heads, dff, seqLen,
				batchSize, 1, phase);
	}

	private TrainingDevice admitTrainingDevice(String phase, int vocabSize, int hiddenSize, int layers,
			int heads, int dff, int seqLen, int microBatchSize, int accumulationSteps, String workload) {
		ForgeDeviceSelector.Policy policy = ForgeDeviceSelector.resolvePolicy();
		if (policy == ForgeDeviceSelector.Policy.CPU) {
			context.log("[FORGE-GPU-ADMISSION] phase=" + phase + " policy=CPU (explicit) — admitted to CPU."
					+ " workload=" + workload);
			return TrainingDevice.CPU;
		}

		GpuAdmissionService service = new GpuAdmissionService(gpuVramInspector);
		GpuAdmissionGate gate = new GpuAdmissionGate(service, policy);
		TrainingMemoryRequest request = new TrainingMemoryRequest(
				vocabSize, hiddenSize, layers, heads, dff, seqLen, microBatchSize,
				accumulationSteps, workload);
		GpuAdmissionGate.GateResult gateResult = gate.gate(request);

		if (gateResult.admitted()) {
			if (!GPU_ADMISSION_LEASE.tryAcquire(context.getSessionId())) {
				String msg = "GPU admission blocked: another Forge training job ("
						+ GPU_ADMISSION_LEASE.getHolder() + ") already holds the GPU admission lease.";
				context.log("[FORGE-GPU-ADMISSION] phase=" + phase + " state=ADMISSION_FAILED classification="
						+ TrainingFailureClass.RESOURCE_UNAVAILABLE + " — " + msg);
				throw new GpuAdmissionBlockedException(msg, GpuAdmissionState.ADMISSION_FAILED, null);
			}
			GpuAdmissionResult admitted = gateResult.admission;
			context.log("[FORGE-GPU-ADMISSION] phase=" + phase + " policy=" + policy
					+ " state=READY_GPU classification=SUCCESS — admitted to GPU (lease acquired). "
					+ GpuMemoryDiagnostics.admissionSummary(admitted));
			persistGpuAdmission(phase, admitted);
			return gateResult.admittedDevice;
		}

		GpuAdmissionResult a = gateResult.admission;
		String stateName = a != null ? a.state.name() : "UNKNOWN";
		TrainingFailureClass classification = a != null ? a.failureClass()
				: TrainingFailureClass.RESOURCE_UNAVAILABLE;
		String detail = a != null ? a.message : "admission blocked";
		context.log("[FORGE-GPU-ADMISSION] phase=" + phase + " state=" + stateName
				+ " classification=" + classification + " — " + detail);
		persistGpuAdmission(phase, a);
		throw new GpuAdmissionBlockedException("GPU admission failed (" + stateName + "): " + detail
				+ " Training has NOT started. Release VRAM (unload inference models), reduce batch/seq length, or select CPU mode.",
				a != null ? a.state : GpuAdmissionState.ADMISSION_FAILED, a);
	}

	/** Persists the admission result plus occupancy/lifecycle diagnostics for UI/reports. */
	private void persistGpuAdmission(String phase, GpuAdmissionResult a) {
		try {
			org.json.JSONObject json = GpuMemoryDiagnostics.admissionJson(a);
			json.put("phase", phase);
			json.put("leaseHeld", GPU_ADMISSION_LEASE.isHeld());
			json.put("leaseHolder", GPU_ADMISSION_LEASE.getHolder() != null ? GPU_ADMISSION_LEASE.getHolder() : JSONObject.NULL);
			json.put("enrRuntime", GpuMemoryDiagnostics.enrRuntimeJson());
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance()
					.updateUiState(context.getSessionId(), "gpuAdmission", json.toString());
			if (a != null) {
				context.log("[FORGE-GPU-ADMISSION-DIAG] phase=" + phase + " " + a.diagnosticSummary()
						+ " leaseHeld=" + GPU_ADMISSION_LEASE.isHeld()
						+ " enr=" + GpuMemoryDiagnostics.enrRuntimeJson());
			}
		} catch (Exception ex) {
			context.log("[FORGE-GPU-ADMISSION] WARNING: failed to persist admission state: " + ex.getMessage());
		}
	}

	/** Computes the native model parameter count for a given vocabulary size (matching {@code EvoLlmArchitecture}). */
	private static long parameterCountFor(int vocabSize, int dModel, int numBlocks, int dff) {
		return (long) vocabSize * dModel
				+ (long) numBlocks * (4L * dModel * dModel + 3L * dModel * dff + 2L * dModel)
				+ dModel
				+ (long) dModel * vocabSize;
	}

	/**
	 * Maximum absolute per-weight difference between two ordered parameter lists. Returns
	 * {@link Double#POSITIVE_INFINITY} when the lists differ in size/shape, so a size
	 * mismatch is always reported as a failed parity check.
	 */
	private static double maxTensorAbsDiff(java.util.List<Tensor> a, java.util.List<Tensor> b) {
		if (a == null || b == null || a.size() != b.size()) {
			return Double.POSITIVE_INFINITY;
		}
		double max = 0.0;
		for (int i = 0; i < a.size(); i++) {
			float[] ad = a.get(i) != null ? a.get(i).getData() : null;
			float[] bd = b.get(i) != null ? b.get(i).getData() : null;
			if (ad == null || bd == null || ad.length != bd.length) {
				return Double.POSITIVE_INFINITY;
			}
			for (int j = 0; j < ad.length; j++) {
				max = Math.max(max, Math.abs((double) ad[j] - bd[j]));
			}
		}
		return max;
	}

	/**
	 * Resolves the AUTO architecture via the authoritative {@link AutoSizingService}: build a
	 * preliminary {@link DatasetProfile} from the measured corpus, obtain the current
	 * {@link HardwareProfile} from the admission authority, and select the best resource-
	 * feasible {@link TrainingConfiguration}. Falls back to the legacy
	 * {@link ForgeAutoConfigurator#suggest} only when the intelligent path yields no feasible
	 * candidate (or fails), so the verified baseline is never lost.
	 */
	/**
	 * Resolves the effective epoch count for a Forge run.
	 *
	 * <p>AUTO derives epochs from the dataset, but an explicitly user-set epoch count always
	 * wins: the Settings UI presents the epoch count as user-controlled. Before this fix the
	 * engine ignored the UI value in AUTO mode, so a configuration showing 10 epochs ran 1.
	 * A non-AUTO run keeps the legacy behavior where 64 is the "unconfigured" sentinel.</p>
	 *
	 * @param derivedEpochs  epochs derived by the AUTO configurator or the profile default
	 * @param autoConfigured whether AUTO sizing was used
	 * @param uiState        session UI state
	 */
	/**
	 * Applies an explicit user epoch override to the AUTO configuration so candidate search
	 * and final refinement train for the configured number of epochs. Returns the input
	 * configuration unchanged when there is no override.
	 */
	public static eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator.Config
			applyEpochOverride(eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator.Config autoConfig,
					boolean userEpochOverride, int resolvedEpochs) {
		return applyEpochOverride(autoConfig, userEpochOverride, resolvedEpochs, "explicit-user-setting");
	}

	public static eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator.Config
			applyEpochOverride(eu.kalafatic.evolution.forge.controller.service.impl.ForgeAutoConfigurator.Config autoConfig,
					boolean userEpochOverride, int resolvedEpochs, String source) {
		if (autoConfig == null || !userEpochOverride || autoConfig.epochs == resolvedEpochs) {
			return autoConfig;
		}
		return autoConfig.withEpochOverride(resolvedEpochs, source == null ? "explicit-user-setting" : source);
	}

	public static eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.WarningPolicy resolveForgeWarningPolicy(
			org.json.JSONObject uiState) {
		org.json.JSONObject state = uiState != null ? uiState : new org.json.JSONObject();
		return eu.kalafatic.evolution.forge.data.api.artifact.DatasetAdmissionGate.WarningPolicy.fromForge(
				state.optBoolean("datasetAllowQualifiedWithWarnings", false),
				state.optString("datasetAllowedWarningCategories", ""), "LLMDarwinEngine");
	}

	/** Result of epoch resolution including explicit/default provenance. */
	public static final class EpochDecision {
		public final int effectiveEpochs;
		public final int derivedEpochs;
		public final int requestedEpochs; // -1 when absent
		public final boolean overrideApplied;
		public final String source;

		EpochDecision(int effectiveEpochs, int derivedEpochs, int requestedEpochs,
				boolean overrideApplied, String source) {
			this.effectiveEpochs = effectiveEpochs;
			this.derivedEpochs = derivedEpochs;
			this.requestedEpochs = requestedEpochs;
			this.overrideApplied = overrideApplied;
			this.source = source == null ? "unknown" : source;
		}
	}

	/**
	 * Resolves the effective epoch count and its exact provenance. Only an explicitly
	 * marked user setting overrides AUTO; a persisted/default UI value is reported as
	 * "ui-restored"/"ui-default" and is never silently promoted to an override.
	 */
	public static EpochDecision resolveEpochDecision(int derivedEpochs, boolean autoConfigured,
			org.json.JSONObject uiState) {
		int base = clampEpochs(derivedEpochs);
		if (uiState == null) {
			return new EpochDecision(base, base, -1, false,
					autoConfigured ? "auto-derived" : "profile-default");
		}
		int uiEpochs = uiState.optInt("epochs", -1);
		String declaredSource = uiState.optString("epochsSource", "").trim();
		if (uiState.optBoolean("epochsExplicitlySet", false) && uiEpochs > 0) {
			String source = declaredSource.isEmpty()
					? "uiState.epochs(legacy-explicit)" : declaredSource;
			return new EpochDecision(clampEpochs(uiEpochs), base, uiEpochs, true, source);
		}
		if (!autoConfigured && uiState.has("epochs") && uiEpochs > 0 && uiEpochs != 64) {
			String source = declaredSource.isEmpty()
					? "uiState.epochs(non-auto)" : declaredSource;
			return new EpochDecision(clampEpochs(uiEpochs), base, uiEpochs, true, source);
		}
		return new EpochDecision(base, base, uiEpochs, false,
				autoConfigured ? "auto-derived" : "profile-default");
	}

	public static int resolveEffectiveEpochs(int derivedEpochs, boolean autoConfigured, org.json.JSONObject uiState) {
		return resolveEpochDecision(derivedEpochs, autoConfigured, uiState).effectiveEpochs;
	}

	private static int clampEpochs(int epochs) {
		return Math.max(1, Math.min(100, epochs));
	}

	/**
	 * Aligns the CPU streaming refinement trainer with the GPU refinement policy:
	 * AUTO mode uses the model-size-derived learning rate and the shared dynamic controller
	 * (early stopping / adaptive LR); explicit presets keep the fixed-epoch, fixed-LR path.
	 */
	public static void configureCpuRefinementTraining(EvoLlmTrainer trainer,
			ForgeAutoConfigurator.Config autoConfig, long refineParamCount) {
		configureCpuRefinementTraining(trainer, autoConfig, refineParamCount, Float.NaN);
	}

	/**
	 * AUTO refinement must train at the learning rate selected by candidate search,
	 * falling back to the model-size suggestion only when no finite selected rate exists.
	 */
	public static void configureCpuRefinementTraining(EvoLlmTrainer trainer,
			ForgeAutoConfigurator.Config autoConfig, long refineParamCount,
			float selectedLearningRate) {
		if (trainer == null) {
			return;
		}
		if (autoConfig != null) {
			trainer.setLearningRate(resolveRefinementLearningRate(
					autoConfig, refineParamCount, selectedLearningRate));
			trainer.setEarlyStoppingEnabled(true);
		} else {
			trainer.setEarlyStoppingEnabled(false);
		}
	}

	/** Resolves the AUTO refinement learning rate, honoring the search winner when present. */
	public static float resolveRefinementLearningRate(ForgeAutoConfigurator.Config autoConfig,
			LlmConfig selectedConfig, long refineParamCount) {
		float selected = selectedConfig != null ? selectedConfig.learningRate : Float.NaN;
		return resolveRefinementLearningRate(autoConfig, refineParamCount, selected);
	}

	public static float resolveRefinementLearningRate(ForgeAutoConfigurator.Config autoConfig,
			long refineParamCount, float selectedLearningRate) {
		if (autoConfig == null) {
			return ForgeAutoConfigurator.suggestLearningRate(refineParamCount);
		}
		if (Float.isFinite(selectedLearningRate) && selectedLearningRate > 0f) {
			return selectedLearningRate;
		}
		return ForgeAutoConfigurator.suggestLearningRate(refineParamCount);
	}

	private ForgeAutoConfigurator.Config resolveAutoConfiguration(long estimatedTokens, long memoryBudgetBytes,
			String cleanCorpus, long cleanCorpusChars) {
		return resolveAutoConfiguration(estimatedTokens, memoryBudgetBytes, cleanCorpus, cleanCorpusChars, -1);
	}

	private ForgeAutoConfigurator.Config resolveAutoConfiguration(long estimatedTokens, long memoryBudgetBytes,
			String cleanCorpus, long cleanCorpusChars, int fixedVocabSize) {
		try {
			DatasetProfile profile = DatasetProfiler.profileCorpus(
					cleanCorpus, estimatedTokens, 0L, cleanCorpusChars, 200_000);
			// Always take a FRESH live snapshot: resources can recover between stages/runs,
			// and a stale rejection (or a total-VRAM-sized budget) must never be reused.
			MemoryAdmissionService.Snapshot snap = memoryAdmission.snapshot();
			ForgeDeviceSelector.Policy devicePolicy = ForgeDeviceSelector.resolvePolicy();
			boolean gpu = devicePolicy != ForgeDeviceSelector.Policy.CPU
					&& snap.vramAvailable && snap.vramFree >= 0;
			if (devicePolicy != ForgeDeviceSelector.Policy.CPU && !gpu) {
				lastAutoSizingFailureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
				lastAutoSizingFailureMessage = "GPU inspection/memory unavailable for AUTO sizing: policy="
						+ devicePolicy + ", vramAvailable=" + snap.vramAvailable
						+ ", vramFree=" + snap.vramFree + ", vramTotal=" + snap.vramTotal;
				context.log("[FORGE][AUTO] " + lastAutoSizingFailureMessage
						+ " classification=" + lastAutoSizingFailureClass);
				return null;
			}
			long vramTotal = snap.vramTotal > 0 ? snap.vramTotal : snap.vramFree;
			long vramBudget = 0L;
			long vramReserve = 0L;
			if (gpu) {
				vramBudget = GpuAdmissionService.usableBudgetBytes(vramTotal, snap.vramFree);
				vramReserve = Math.max(0L, snap.vramFree - vramBudget);
			}
			lastAutoSizingBudgetBytes = vramBudget;
			long systemRam = snap.systemRamTotal > 0 ? snap.systemRamTotal : memoryBudgetBytes;
			// AUTO must respect both physical RAM and the JVM heap actually available to this
			// process; using only system RAM can select an architecture that cannot be held
			// in the confined JVM heap.
			long ram = memoryBudgetBytes > 0 ? Math.min(systemRam, memoryBudgetBytes) : systemRam;
			double throughput = gpu ? 3000.0 : 2000.0;
			HardwareProfile hw = new HardwareProfile(gpu, vramBudget, ram, throughput, 0);
			TrainingConfiguration tc = AutoSizingService.selectBest(profile, hw, fixedVocabSize);
			if (tc != null) {
				String sizingPhase = fixedVocabSize < 0
						? "preliminary (preparation token estimate)"
						: "refined (measured tokenizer sample)";
				context.log("[FORGE][AUTO] Intelligent sizing selected (" + sizingPhase + ") cfg=" + tc.configurationId()
						+ " (" + tc + ") profile=" + profile.profileId
						+ " effectiveTokens=" + profile.effectiveTokens
						+ " tokensPerParam=" + String.format(java.util.Locale.ROOT, "%.2f",
						(double) profile.effectiveTokens / Math.max(1, tc.paramCount))
						+ " vramTotalBytes=" + snap.vramTotal + " vramFreeBytes=" + snap.vramFree
						+ " vramReserveBytes=" + vramReserve + " vramBudgetBytes=" + vramBudget
						+ " neededVramBytes=" + tc.estimatedVramBytes
						+ " jvmHeapBudget=" + memoryBudgetBytes + " hardwareRamBudget=" + ram
						+ " classification=SUCCESS");
				lastAutoSizingFailureClass = null;
				lastAutoSizingFailureMessage = null;
				return ForgeAutoConfigurator.Config.fromTrainingConfiguration(tc);
			}
			lastAutoSizingFailureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
			lastAutoSizingFailureMessage = "No feasible AUTO configuration under live resources: "
					+ "gpu=" + gpu + ", vramTotalBytes=" + snap.vramTotal
					+ ", vramFreeBytes=" + snap.vramFree + ", vramReserveBytes=" + vramReserve
					+ ", vramBudgetBytes=" + vramBudget + ", effectiveTokens=" + profile.effectiveTokens
					+ ", jvmHeapBudget=" + memoryBudgetBytes + ", hardwareRamBudget=" + ram;
			context.log("[FORGE][AUTO] No feasible configuration; clean termination before training requested. "
					+ lastAutoSizingFailureMessage + " classification=" + lastAutoSizingFailureClass);
			GpuVramSnapshot live = gpuVramInspector.inspect();
			context.log("[FORGE-GPU-LIFECYCLE] phase=auto-sizing event=no-feasible "
					+ GpuMemoryDiagnostics.lifecycleSummary("auto-sizing", "no-feasible", live, GPU_ADMISSION_LEASE));
		} catch (Exception ex) {
			lastAutoSizingFailureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
			lastAutoSizingFailureMessage = "AUTO sizing failed: " + ex.getClass().getSimpleName()
					+ ": " + ex.getMessage();
			context.log("[FORGE][AUTO] " + lastAutoSizingFailureMessage
					+ " classification=" + lastAutoSizingFailureClass);
		}
		return null;
	}

	/** Formats a loss metric, rendering non-finite or non-measured (<= 0) values as "N/A" (never "NaN" or "0.0000"). */
	private static String fmtLoss(double v) {
		return (Double.isFinite(v) && v > 0.0) ? String.format("%.4f", v) : "N/A";
	}

	/**
	 * Structured memory telemetry at a training lifecycle boundary. Reports all four
	 * memory domains (heap, native/RSS, system RAM, VRAM) via the central admission
	 * authority, so a future OOM can be attributed to a specific phase and domain rather
	 * than guessed from the final stack trace.
	 */
	private void logMemory(String phase) {
		try {
			MemoryAdmissionService.Snapshot s = memoryAdmission.snapshot();
			context.log(String.format(
					"[FORGE-MEMORY] phase=%s heapUsed=%dMB heapCommitted=%dMB heapMax=%dMB rss=%dMB ramFree=%dMB vramFree=%dMB gcCount=%d gcTimeMs=%d",
					phase, s.heapUsed / (1024 * 1024), s.heapCommitted / (1024 * 1024),
					s.heapMax / (1024 * 1024), s.processRss > 0 ? s.processRss / (1024 * 1024) : -1,
					s.systemRamFree > 0 ? s.systemRamFree / (1024 * 1024) : -1,
					s.vramFree >= 0 ? s.vramFree / (1024 * 1024) : -1, s.gcCount, s.gcTimeMs));
		} catch (Exception ex) {
			Runtime rt = Runtime.getRuntime();
			context.log(String.format("[FORGE-MEMORY] phase=%s heapUsed=%dMB heapCommitted=%dMB heapMax=%dMB (admission snapshot failed: %s)",
					phase, (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024),
					rt.totalMemory() / (1024 * 1024), rt.maxMemory() / (1024 * 1024), ex.getMessage()));
		}
	}

	/**
	 * Admits an expensive phase against the JVM heap via the central authority. Returns
	 * {@code true} when admitted (possibly with reduced workspace); logs the decision and,
	 * on rejection, returns {@code false} so the caller can abort/defer without guessing.
	 */
	private MemoryAdmissionService.Admission admitHeapPhase(String operation, long estimatedDemandBytes) {
		MemoryAdmissionService.Admission a = memoryAdmission.admit(operation,
				MemoryAdmissionService.Domain.JVM_HEAP, estimatedDemandBytes);
		context.log("[FORGE-ADMISSION] " + a);
		return a;
	}

	/**
	 * Produces an initial ETA for a training phase, clearly labelled by its basis:
	 * {@code GPU-calibrated} (native benchmark on the actual model/seqLen/batch),
	 * {@code GPU-calibration-failed} (calibration could not run) or {@code CPU-estimated}
	 * (analytical CPU throughput model). Never fabricates GPU numbers.
	 */
	private void logCalibrationEta(GpuTrainingAdapter gpu, TrainingDevice device, int seqLen,
			int batch, int accumulation, long totalTokens, long paramCount, String phase) {
		if (device == TrainingDevice.CUDA && gpu != null) {
			// Backend-neutral result (no direct GPU-bundle class reference here) and a
			// fast calibration (1 warm-up + 3 measured steps) to keep pre-training cost low.
			TrainingCalibrationResult r = gpu.calibrate(seqLen, batch, accumulation, 1, 3);
			if (r != null && r.finite && r.tokensPerSecond > 0) {
				eu.kalafatic.evolution.forge.controller.service.impl.agents.TrainingEtaEstimator.EtaEstimate eta =
						eu.kalafatic.evolution.forge.controller.service.impl.agents.TrainingEtaEstimator
								.initialEstimate(r.tokensPerSecond, totalTokens);
				context.log(String.format(
						"[FORGE-ETA] phase=%s basis=GPU-calibrated tokPerSec=%.1f estSeconds=%.0f confidence=%s | device=%s CC=%d.%d peakVram=%dMB",
						phase, r.tokensPerSecond, eta.isAvailable() ? eta.remainingSeconds : -1.0,
						eta.confidenceLabel, r.gpuName, r.computeCapabilityMajor, r.computeCapabilityMinor,
						r.peakVramBytes / (1024 * 1024)));
				return;
			}
			if (r != null && r.error != null) {
				context.log("[FORGE-ETA] phase=" + phase + " basis=GPU-calibration-failed: " + r.error);
			}
		}
		double tokPerSec = eu.kalafatic.evolution.forge.controller.service.impl.agents.ForgeTrainingEstimationAgent
				.getInstance().getBaselineTokensPerSecond(paramCount > 0 ? paramCount : 48_923_136.0);
		double estSeconds = tokPerSec > 0 ? totalTokens / tokPerSec : -1.0;
		context.log(String.format("[FORGE-ETA] phase=%s basis=CPU-estimated tokPerSec=%.1f estSeconds=%.0f",
				phase, tokPerSec, estSeconds));
	}

	private SimpleBPETokenizer trainTokenizerWithFullVocab(String corpus, int vocabSize) {
		SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
		tokenizer.train(corpus, vocabSize);

		// Ensure vocabulary is complete - log for debugging
		Map<String, Integer> vocab = tokenizer.getVocab();
		System.out.println("[EVO] Trained tokenizer with " + vocab.size() + " vocabulary entries");

		// Log sample entries
		int count = 0;
		for (Map.Entry<String, Integer> entry : vocab.entrySet()) {
			if (count++ < 10) {
				System.out.println("[EVO] Vocab entry: " + entry.getValue() + " -> \"" + entry.getKey() + "\"");
			}
		}

		return tokenizer;
	}

	/**
	 * Helper method to train custom tokenizer and model in Java cleanly.
	 */
	private CandidateTrainingResult runOfflineTraining(String cleanCorpus, List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> normSamples, LlmConfig config, ForgeModelSource modelSource) {
		SimpleBPETokenizer tokenizer = null;
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> samples = null;
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> trainSamples = null;
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> valSamples = null;
		EvoLlmModel model = null;
		EvoLlmTrainer trainer = null;
		long tStart = System.currentTimeMillis();
		// Heap-pressure log throttle for candidate screening (shared by GPU and CPU listeners).
		final long[] candPressureLogMillis = { 0L };
		try {
			long tTokStart = System.currentTimeMillis();
			tokenizer = getOrCreateCachedTokenizer(cleanCorpus, config.vocabSize, modelSource);
			long tTokDuration = System.currentTimeMillis() - tTokStart;

			// Use the representative screening subset prepared by the caller (never
			// silently re-clip it to a smaller fixed sample) and the candidate's full
			// configured context length; the immutable dataset view is shared across
			// candidates instead of duplicated per candidate.
			int seqLen = Math.max(1, config.maxSeqLen);
			int maxScreeningSamples = normSamples != null && !normSamples.isEmpty()
					? normSamples.size() : 500;

			long tDataStart = System.currentTimeMillis();
			CandidateDatasetView datasetView = getOrCreateCandidateDataset(tokenizer, normSamples,
					cleanCorpus, seqLen, maxScreeningSamples, config.vocabSize);
			samples = datasetView.allSamples;

			// Explicit training-eligibility check: no usable training samples means no
			// training can be executed. Fail fast with a clear insufficient-data error
			// rather than allowing a zero-sample run to reach the trainer.
			if (samples == null || samples.isEmpty()) {
				throw new IllegalStateException("Insufficient training data: no training samples could be generated "
						+ "(normalizedSamples=" + (normSamples != null ? normSamples.size() : 0)
						+ ", corpusChars=" + (cleanCorpus != null ? cleanCorpus.length() : 0)
						+ ", seqLen=" + seqLen + ")");
			}

			long tDataDuration = System.currentTimeMillis() - tDataStart;
			int totalCount = samples.size();
			// Shallow list copies only (TrainingSample payloads remain shared/immutable).
			trainSamples = new ArrayList<>(datasetView.trainSamples);
			valSamples = new ArrayList<>(datasetView.valSamples);

			long totalTrainTokens = trainSamples.stream().mapToLong(s -> s.inputIds.length).sum();
			long totalValTokens = valSamples.stream().mapToLong(s -> s.inputIds.length).sum();

			int dff = config.dff;
			// A vocabulary must not be artificially padded with synthetic <pad_N>
			// placeholders merely to satisfy a configured size. Compact to the effective
			// vocabulary produced by the actual corpus so the model embedding/output
			// dimensions match the tokens that can actually occur. Sample token IDs are
			// unaffected (placeholders are never emitted by encoding).
			int presetVocabSize = config.vocabSize;
			int actualVocabSize = tokenizer.compactToRealVocabulary();
			config.vocabSize = actualVocabSize;
			model = modelSource != null ? modelSource.createOrRestoreModel(actualVocabSize, config.embeddingSize, config.heads, config.layers, dff, seqLen)
					: new EvoLlmModel(actualVocabSize, config.embeddingSize, config.heads, config.layers, dff, seqLen);

			long paramCount = 0;
			for (Tensor p : model.parameters()) {
				paramCount += p.getData().length;
			}
			long presetParamCount = parameterCountFor(presetVocabSize, config.embeddingSize, config.layers, dff);
			context.log(String.format(
					"[FORGE-VOCAB] Preset vocab=%d (params=%d) -> Effective vocab=%d (params=%d)",
					presetVocabSize, presetParamCount, actualVocabSize, paramCount));

			int screeningEpochs = Math.min(2, Math.max(1, config.epochs));
			int candMicroBatch = 4;
			int candAccumulation = 2;
			TrainingWorkloadPlan candPlan = TrainingWorkloadPlanner.plan(
					trainSamples, valSamples, candMicroBatch, candAccumulation, screeningEpochs);
			long candEstTokens = (long) trainSamples.size() * seqLen * screeningEpochs;

			context.log(String.format(
					"[FORGE-WORKLOAD-REPORT] Candidate Screening Phase -> Samples (Train/Val/Total): %d/%d/%d | SeqLen: %d | Epochs: %d | MicroBatch: %d | Accumulation: %d | EffectiveBatch: %d | Steps/Epoch: %d | TotalSteps: %d | EstTokenPositions: %d",
					trainSamples.size(), valSamples.size(), totalCount, seqLen, screeningEpochs,
					candMicroBatch, candAccumulation, candMicroBatch * candAccumulation,
					candPlan.optimizerStepsPerEpoch, candPlan.totalOptimizerSteps, candEstTokens));

			context.log(String.format("[FORGE-CANDIDATE-METRICS] VocabSize: %d | Params: %d | Samples (Train/Val/Total): %d/%d/%d | Tokens (Train/Val): %d/%d | TokPrep: %d ms | DataPrep: %d ms",
					actualVocabSize, paramCount, trainSamples.size(), valSamples.size(), totalCount, totalTrainTokens, totalValTokens, tTokDuration, tDataDuration));

			String screeningWorkload = "candidate-screening samples=" + totalCount
					+ " train=" + trainSamples.size() + " val=" + valSamples.size()
					+ " seqLen=" + seqLen + " epochs=" + screeningEpochs
					+ " microBatch=" + candMicroBatch + " accumulation=" + candAccumulation;
			TrainingDevice device = admitTrainingDevice("candidate-screening",
					actualVocabSize, config.embeddingSize, config.layers, config.heads,
					config.dff, seqLen, candMicroBatch, candAccumulation, screeningWorkload);
			double trainLoss = Double.NaN;
			double valLoss = Double.NaN;
			List<Double> candLossHist = null;
			boolean cudaCompleted = false;
			if (device == TrainingDevice.CUDA) {
				try {
					// EVO-CUDA backend: train on GPU; the adapter restores updated weights
					// into the model in place so the candidate snapshot and export below
					// operate on the GPU-trained parameters.
					GpuTrainingAdapter gpu = new GpuTrainingAdapter(model);
					// The candidate-screening split (80/20) has already been performed above;
					// disable the adapter's internal re-split so every training sample is used
					// and the planned step count matches the executed optimizer steps exactly.
					gpu.setValidationSplitRatio(0.0f);
					gpu.setMicroBatchSize(candMicroBatch);
					gpu.setAccumulationSteps(candAccumulation);
					// Register GPU telemetry so the Forge page / Training Monitor receives
					// candidate metrics (the previous GPU path published nothing).
					eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager fsm =
							eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance();
					fsm.registerActiveGpuTrainer(context.getSessionId(), gpu, false);
					try {
						logCalibrationEta(gpu, device, seqLen, candMicroBatch * candAccumulation, candAccumulation,
								candPlan.totalValidTokens, paramCount, "candidate-screening");
						gpu.addProgressListener(new EvoLlmTrainer.ProgressListener() {
							@Override
							public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {}

							@Override
							public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
								// Candidate screening receives the same runtime heap-pressure gate.
								if (enforceRefinementHeapPressure("screening-epoch-" + epoch, gpu::requestStop,
										forgeOomAborted, candPressureLogMillis)) {
									return;
								}
								context.log(String.format(
										"[FORGE-EPOCH] Candidate Evaluation - Epoch %d/%d completed in %s | Train Loss: %.4f | Val Loss: %s",
										epoch, totalEpochs, eu.kalafatic.utils.time.DateUtils.formatDuration(durationMs), trainLoss, fmtLoss(valLoss)));
								logMemory("screening-epoch-" + epoch);
								checkGpuMemoryPressure("screening-epoch-" + epoch);
							}
						});
						if (!trainSamples.isEmpty()) {
							logMemory("screening-start");
							gpu.train(trainSamples, screeningEpochs);
							logMemory("screening-end");
						}
					} finally {
						fsm.unregisterActiveTrainer(context.getSessionId());
					}
					context.log(String.format(
							"[FORGE-TRAINING] selectedDevice=%s actualDevice=%s backend=%s | params=%d | forward=%.1fms backward=%.1fms optimizer=%.1fms (steps=%d)",
							device.label(), gpu.getActualDevice().label(), gpu.getBackendName(), gpu.getParameterCount(),
							gpu.getForwardNanos() / 1e6, gpu.getBackwardNanos() / 1e6, gpu.getOptimizerNanos() / 1e6,
							gpu.getOptimizerStepsExecuted()));
					candLossHist = gpu.getLossHistory();
					if (candLossHist.isEmpty()) {
						throw new IllegalStateException("Candidate GPU training produced no loss history (no training executed)");
					}
					trainLoss = candLossHist.get(candLossHist.size() - 1);
					valLoss = !valSamples.isEmpty() ? gpu.evaluateValidation(valSamples) : Double.NaN;
					cudaCompleted = true;
				} catch (RuntimeException gpuEx) {
					TrainingFailureClass cls = TrainingFailureClassifier.forThrowable(gpuEx, false);
					context.log("[FORGE] CUDA candidate training failed: " + gpuEx.getMessage()
							+ " classification=" + cls + " — no silent CPU fallback.");
					throw gpuEx;
				}
			}
			if (device == TrainingDevice.CPU) {
				trainer = new EvoLlmTrainer(model);
				// Candidate screening already split 80/20 above; disable the trainer's
				// internal re-split and align micro-batch/accumulation with the workload plan.
				trainer.setValidationSplitRatio(0.0f);
				trainer.setMicroBatchSize(candMicroBatch);
				trainer.setAccumulationSteps(candAccumulation);
				final EvoLlmTrainer candTrainer = trainer;
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().registerActiveTrainer(context.getSessionId(), trainer);
				try {
					logCalibrationEta(null, device, seqLen, candMicroBatch * candAccumulation, candAccumulation,
							candPlan.totalValidTokens, paramCount, "candidate-screening");
					trainer.addProgressListener(new EvoLlmTrainer.ProgressListener() {
						@Override
						public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {
							int logInterval = Math.max(1, totalSamples / 10);
							if (sampleIndex % logInterval == 0 || sampleIndex == totalSamples) {
								double pct = (double) sampleIndex / totalSamples * 100.0;
								context.log(String.format(
										"[EVO Training Progress] Candidate Evaluation - Epoch %d/%d | Progress: %d/%d (%.1f%%) | Loss: %.4f",
										epoch + 1, totalEpochs, sampleIndex, totalSamples, pct, currentLoss));
							}
						}

						@Override
						public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
							// Candidate screening receives the same runtime heap-pressure gate.
							if (enforceRefinementHeapPressure("screening-epoch-" + epoch, candTrainer::requestStop,
									forgeOomAborted, candPressureLogMillis)) {
								return;
							}
							context.log(String.format(
									"[FORGE-EPOCH] Candidate Evaluation - Epoch %d/%d completed in %s | Train Loss: %.4f | Val Loss: %s",
									epoch, totalEpochs, eu.kalafatic.utils.time.DateUtils.formatDuration(durationMs), trainLoss, fmtLoss(valLoss)));
						}
					});
					if (!trainSamples.isEmpty()) {
						trainer.train(trainSamples, screeningEpochs);
					}
				} finally {
					eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().unregisterActiveTrainer(context.getSessionId());
				}
				context.log(String.format("[FORGE-TRAINING] selectedDevice=%s actualDevice=%s backend=%s",
						device.label(), trainer.getActualDevice(), trainer.getBackendName()));
				// Honest failure handling: no measured loss without actual training; the
				// caller assigns the documented safe-penalty score on exception.
				if (trainer.getLossHistory().isEmpty()) {
					throw new IllegalStateException("Candidate training produced no loss history (no training executed)");
				}
				trainLoss = trainer.getLossHistory().get(trainer.getLossHistory().size() - 1);
				candLossHist = trainer.getLossHistory();
				valLoss = !valSamples.isEmpty() ? trainer.evaluateValidation(valSamples) : Double.NaN;
			}

			// OOM containment: a pressure stop during candidate screening must abort the
			// search, never produce a silently-degraded candidate as if training succeeded.
			if (forgeOomAborted.get()) {
				throw new IllegalStateException(
						"[FORGE-OOM-CONTAINMENT] Candidate screening aborted due to CRITICAL heap pressure.");
			}

			if (candLossHist != null && !candLossHist.isEmpty()) {
				org.json.JSONArray lossArr = new org.json.JSONArray();
				for (Double l : candLossHist) {
					if (l != null && Double.isFinite(l)) {
						lossArr.put(l);
					}
				}
				eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance().updateUiState(context.getSessionId(), "lossHistory", lossArr.toString());
			}

			if (Double.isNaN(trainLoss) || Double.isInfinite(trainLoss)) {
				throw new IllegalStateException("Non-finite training loss for candidate (no penalty fabrication)");
			}
			if (Double.isNaN(valLoss) || Double.isInfinite(valLoss)) {
				if (!valSamples.isEmpty()) {
					throw new IllegalStateException("Non-finite validation loss for candidate");
				}
			}

			// Combine validation loss (75%) and training loss (25%) with a mild capacity
			// preference (see computeCandidateFitness). When no validation split exists,
			// fitness degrades honestly to the training loss (documented).
			double fitness = computeCandidateFitness(valLoss, trainLoss, paramCount);

			// Snapshot candidate-trained weights safely to preserve candidate independence and survive evaluation
			List<float[]> weightSnapshot = new ArrayList<>();
			for (Tensor p : model.parameters()) {
				float[] pData = p.getData();
				float[] copy = new float[pData.length];
				System.arraycopy(pData, 0, copy, 0, pData.length);
				weightSnapshot.add(copy);
			}

			return new CandidateTrainingResult(valLoss, paramCount, fitness, weightSnapshot);
		} finally {
			if (trainSamples != null)
				trainSamples.clear();
			if (valSamples != null)
				valSamples.clear();
			tokenizer = null;
			samples = null; // shared immutable view; never clear
			trainSamples = null;
			valSamples = null;
			model = null;
			releaseGpuAdmissionLease();
		}
	}

	/**
	 * Resource-aware fallback candidate generation. Uses the authoritative
	 * {@link AutoSizingService} with the live budget and excludes already-attempted
	 * signatures unless resources actually changed and allowRetryOfAttempted is true.
	 * Pure/static so it is deterministically testable.
	 */
	public static List<CandidateConfig> buildResourceAwareFallbackCandidates(
			DatasetProfile profile, HardwareProfile hw, ForgeAutoConfigurator.Config autoConfig,
			boolean allowRetryOfAttempted, java.util.Set<String> attemptedSignatures) {
		List<CandidateConfig> out = new ArrayList<>();
		if (profile == null || hw == null || autoConfig == null) {
			return out;
		}
		List<TrainingConfiguration> tcs = AutoSizingService.generateCandidates(
				profile, hw, 6, autoConfig.vocabSize);
		java.util.Set<String> seen = new java.util.HashSet<>();
		if (!allowRetryOfAttempted && attemptedSignatures != null) {
			seen.addAll(attemptedSignatures);
		}
		for (TrainingConfiguration tc : tcs) {
			ForgeAutoConfigurator.Config base = ForgeAutoConfigurator.Config.fromTrainingConfiguration(tc);
			if (autoConfig.epochOverrideApplied && base.epochs != autoConfig.epochs) {
				base = applyEpochOverride(base, true, autoConfig.epochs, autoConfig.epochOverrideSource);
			}
			CandidateConfig c = new CandidateConfig(tc.vocabSize, tc.dModel, tc.numHeads,
					tc.numBlocks, tc.dff, tc.maxSeqLen, base.epochs, tc.learningRate,
					tc.batchSize, tc.accumulationSteps, 0.01f, 4.0f,
					"resource-fallback " + tc.configurationId() + " " + tc.rationale);
			if (seen.add(c.signature())) {
				out.add(c);
			}
		}
		return out;
	}

	private List<CandidateConfig> resourceAwareFallbackCandidates(String cleanCorpus,
			long autoSizingTokens, long cleanCorpusChars, ForgeAutoConfigurator.Config autoConfig,
			java.util.Set<String> attemptedSignatures) {
		MemoryAdmissionService.Snapshot snap = memoryAdmission.snapshot();
		DatasetProfile profile = DatasetProfiler.profileCorpus(
				cleanCorpus, autoSizingTokens, 0L, cleanCorpusChars, 200_000);
		long memoryBudgetBytes = Runtime.getRuntime().maxMemory();
		long systemRam = snap.systemRamTotal > 0 ? snap.systemRamTotal : memoryBudgetBytes;
		long ram = memoryBudgetBytes > 0 ? Math.min(systemRam, memoryBudgetBytes) : systemRam;
		ForgeDeviceSelector.Policy policy = ForgeDeviceSelector.resolvePolicy();
		HardwareProfile hw;
		long freshBudget;
		if (policy == ForgeDeviceSelector.Policy.CPU) {
			freshBudget = ram;
			hw = HardwareProfile.cpuOnly(ram);
		} else {
			boolean gpu = snap.vramAvailable && snap.vramFree >= 0;
			if (!gpu) {
				context.log("[FORGE][SEARCH] Resource-aware fallback cannot size GPU workload: "
						+ "vramAvailable=" + snap.vramAvailable + " vramFree=" + snap.vramFree);
				return new ArrayList<>();
			}
			long total = snap.vramTotal > 0 ? snap.vramTotal : snap.vramFree;
			freshBudget = GpuAdmissionService.usableBudgetBytes(total, snap.vramFree);
			hw = new HardwareProfile(true, freshBudget, ram, 3000.0, 0);
		}
		long previousBudget = lastAutoSizingBudgetBytes;
		boolean resourcesChanged = previousBudget < 0 || freshBudget > previousBudget;
		if (freshBudget > previousBudget) {
			lastAutoSizingBudgetBytes = freshBudget;
		}
		context.log("[FORGE][SEARCH] Resource-aware fallback sizing: vramTotalBytes=" + snap.vramTotal
				+ " vramFreeBytes=" + snap.vramFree + " freshBudgetBytes=" + freshBudget
				+ " previousBudgetBytes=" + previousBudget
				+ " resourcesChanged=" + resourcesChanged
				+ " attemptedCandidates=" + (attemptedSignatures == null ? 0 : attemptedSignatures.size()));
		return buildResourceAwareFallbackCandidates(profile, hw, autoConfig,
				resourcesChanged, attemptedSignatures);
	}

	private void logStageReport(String stage, JSONObject details) {
		JSONObject json = details != null ? details : new JSONObject();
		json.put("stage", stage);
		json.put("timestampMs", System.currentTimeMillis());
		context.log("[FORGE-STAGE-REPORT] " + json);
	}

	private String buildCandidateReportsJson(SuccessiveHalvingSearch.SearchResult result) {
		JSONArray arr = new JSONArray();
		if (result == null) return arr.toString();
		for (Map.Entry<String, TrainingFailureClass> e : result.classifications.entrySet()) {
			JSONObject c = new JSONObject();
			c.put("candidate", e.getKey());
			c.put("classification", e.getValue() != null ? e.getValue().name() : "UNKNOWN");
			boolean notStarted = e.getValue() != null && e.getValue().isResourceBlocked()
					&& result.notStarted;
			c.put("state", notStarted ? "NOT_STARTED" : "COMPLETED");
			c.put("started", !notStarted);
			arr.put(c);
		}
		return arr.toString();
	}

	private Path findCandidateWeightsCheckpoint(ForgeExperimentStore store, String experimentId,
			String candidateId) {
		if (store == null || experimentId == null || candidateId == null) return null;
		ForgeExperimentStore.Phase[] phases = { ForgeExperimentStore.Phase.REFINEMENT,
				ForgeExperimentStore.Phase.SCREENING };
		ForgeExperimentStore.CheckpointKind[] kinds = { ForgeExperimentStore.CheckpointKind.BEST,
				ForgeExperimentStore.CheckpointKind.LATEST };
		for (ForgeExperimentStore.Phase phase : phases) {
			for (ForgeExperimentStore.CheckpointKind kind : kinds) {
				Path p = store.checkpointPathIfExists(experimentId, candidateId, phase, kind);
				if (p != null) return p;
			}
		}
		return null;
	}

	/**
	 * Builds the compact search winner result and loads ONLY the winner's weights from its
	 * durable checkpoint (moments/variance payloads are skipped). Earlier completed
	 * candidates' checkpoints and weight copies are never retained in heap.
	 */
	private CandidateResult candidateResultFromSearch(SuccessiveHalvingSearch.SearchResult result,
			ForgeExperimentStore store, String experimentId, String datasetFingerprint,
			int expectedVocabSize) {
		if (result == null || result.winner == null) {
			return null;
		}
		CandidateConfig winner = result.winner;
		List<float[]> winnerWeights = null;
		try {
			if (store == null || experimentId == null) {
				context.log("[FORGE][SEARCH] Winner weights unavailable: durable experiment store not configured");
				return null;
			}
			Path cpPath = findCandidateWeightsCheckpoint(store, experimentId, winner.signature());
			if (cpPath == null) {
				context.log("[FORGE][SEARCH] Winner checkpoint missing for " + winner.signature());
				return null;
			}
			TrainingCheckpoint.WeightsOnly w = TrainingCheckpoint.loadWeightsOnly(cpPath);
			boolean identityOk = experimentId.equals(w.experimentId) && winner.signature().equals(w.candidateId);
			boolean archOk = w.dModel == winner.dModel && w.numHeads == winner.numHeads
					&& w.numBlocks == winner.numBlocks && w.dff == winner.dff
					&& (expectedVocabSize <= 0 || w.vocabSize == expectedVocabSize);
			boolean fpOk = datasetFingerprint == null || datasetFingerprint.isBlank()
					|| w.datasetFingerprint == null || w.datasetFingerprint.isBlank()
					|| datasetFingerprint.equals(w.datasetFingerprint);
			if (!identityOk || !archOk || !fpOk) {
				context.log("[FORGE][SEARCH] Winner checkpoint invalid/mismatched at " + cpPath
						+ " identityOk=" + identityOk + " archOk=" + archOk + " fingerprintOk=" + fpOk);
				return null;
			}
			winnerWeights = w.weights;
			context.log("[FORGE][SEARCH] Loaded winner weights-only from durable checkpoint " + cpPath
					+ " tensors=" + winnerWeights.size() + " bytes=" + w.weights.stream()
						.mapToLong(a -> (long) a.length * 4L).sum());
		} catch (Exception ex) {
			context.log("[FORGE][SEARCH] Failed to load winner checkpoint weights: " + ex.getMessage());
			return null;
		}
		context.log("[FORGE][SEARCH] Selected candidate " + winner.signature()
				+ " (" + winner + ") with validation criterion "
				+ String.format("%.4f", result.winnerMetrics.criterion()) + " — " + result.reason);
		LlmConfig winnerLlmConfig = new LlmConfig(winner.vocabSize, winner.dModel, winner.numBlocks,
				winner.numHeads, winner.dff, winner.maxSeqLen, winner.epochs);
		winnerLlmConfig.learningRate = winner.learningRate;
		return new CandidateResult("auto-search-winner",
				winnerLlmConfig,
				result.winnerMetrics.criterion(),
				ForgeAutoConfigurator.countParameters(winner.vocabSize, winner.dModel,
						winner.numHeads, winner.numBlocks, winner.dff),
				result.winnerMetrics.durationMs, result.winnerMetrics.criterion(), false, null,
				winnerWeights, TrainingFailureClass.SUCCESS, true);
	}

	/**
	 * Overwrites the durable experiment metadata with the FINAL gate verdict and the
	 * actual publication outcome. The search-completion placeholder is never a quality
	 * approval.
	 */
	private void recordFinalQualityGate(String experimentId,
			eu.kalafatic.evolution.controller.quality.ForgeQualityGate gate, boolean published) {
		if (experimentId == null || gate == null) {
			return;
		}
		try {
			ForgeExperimentStore store = new ForgeExperimentStore(resolveForgeExperimentsRoot());
			store.markFinalQualityGate(experimentId, gate.getVerdict().name(),
					published ? "PUBLISHED" : "NOT_PUBLISHED");
			context.log("[FORGE][GATE] Experiment " + experimentId + " metadata updated: verdict="
					+ gate.getVerdict().name() + " publicationState="
					+ (published ? "PUBLISHED" : "NOT_PUBLISHED"));
		} catch (Exception ex) {
			context.log("[FORGE][GATE] Warning updating experiment metadata: " + ex.getMessage());
		}
	}

	/** Resolves the durable experiments root under the workspace forge-output directory. */
	private Path resolveForgeExperimentsRoot() {
		File workspaceDir;
		String workspacePathStr = ProjectModelManager.getWorkspacePath();
		if (workspacePathStr != null && !workspacePathStr.isEmpty()) {
			workspaceDir = new File(workspacePathStr);
		} else {
			workspaceDir = context.getProjectRoot();
		}
		return workspaceDir.toPath().resolve("forge-output").resolve("experiments");
	}

	/**
	 * Production AUTO multi-candidate search with resource-aware classification and a
	 * bounded, non-repeating fallback. Every candidate executes real training via the
	 * existing GPU/CPU runner (never silently falling back CUDA→CPU after GPU admission).
	 */
	private JSONObject buildSearchStateJson(SuccessiveHalvingSearch.SearchResult result,
			List<CandidateConfig> initialConfigs, List<CandidateConfig> fallbackConfigs,
			String status, String reason) {
		JSONObject state = new JSONObject();
		state.put("updatedAt", System.currentTimeMillis());
		state.put("status", status);
		state.put("reason", reason != null ? reason : "");
		JSONArray configs = new JSONArray();
		if (initialConfigs != null) for (CandidateConfig c : initialConfigs) configs.put(c.signature());
		state.put("candidateSignatures", configs);
		if (fallbackConfigs != null && !fallbackConfigs.isEmpty()) {
			JSONArray fb = new JSONArray();
			for (CandidateConfig c : fallbackConfigs) fb.put(c.signature());
			state.put("fallbackCandidateSignatures", fb);
		}
		if (result != null) {
			state.put("winner", result.winner != null ? result.winner.signature() : JSONObject.NULL);
			state.put("interrupted", result.interrupted);
			JSONObject cls = new JSONObject();
			for (Map.Entry<String, TrainingFailureClass> e : result.classifications.entrySet()) {
				cls.put(e.getKey(), e.getValue() != null ? e.getValue().name() : "UNKNOWN");
			}
			state.put("classifications", cls);
			JSONArray stages = new JSONArray();
			for (SuccessiveHalvingSearch.Stage stage : result.stages) {
				JSONObject sj = new JSONObject();
				sj.put("name", stage.name);
				JSONObject crit = new JSONObject();
				for (Map.Entry<String, Double> e : stage.criteria.entrySet()) {
					if (e.getValue() != null && Double.isFinite(e.getValue())) crit.put(e.getKey(), e.getValue());
				}
				sj.put("criteria", crit);
				JSONObject cl = new JSONObject();
				for (Map.Entry<String, TrainingFailureClass> e : stage.classifications.entrySet()) {
					cl.put(e.getKey(), e.getValue() != null ? e.getValue().name() : "UNKNOWN");
				}
				sj.put("classifications", cl);
				stages.put(sj);
			}
			state.put("stages", stages);
		}
		return state;
	}

	private void persistInterruptedSearch(ForgeExperimentStore store, String experimentId,
			SuccessiveHalvingSearch.SearchResult result, List<CandidateConfig> configs,
			List<CandidateConfig> fallbackConfigs, String reason) {
		JSONObject searchState = buildSearchStateJson(result, configs, fallbackConfigs, "INTERRUPTED", reason);
		if (store != null && experimentId != null) {
			try {
				store.saveSearchState(experimentId, searchState);
				store.markExperimentInterrupted(experimentId, reason, searchState);
			} catch (Exception ex) {
				context.log("[FORGE][SEARCH] Warning persisting interrupted search state: " + ex.getMessage());
			}
		}
	}

	private CandidateResult runAutonomousCandidateSearch(String cleanCorpus,
			List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> normSamples,
			ForgeAutoConfigurator.Config autoConfig, ForgeModelSource modelSource,
			long autoSizingTokens, long cleanCorpusChars) {
		lastSearchFailureClass = null;
		lastSearchFailureMessage = null;
		lastSearchCandidatesJson = null;
		lastSearchInterrupted = false;
		lastSearchInterruptedCandidatesJson = null;
		List<CandidateConfig> configs = CandidateConfig.generate(autoConfig, 4);
		JSONObject generationReport = new JSONObject();
		generationReport.put("architectureSource", "AUTO");
		generationReport.put("baseConfig", autoConfig.toJson());
		generationReport.put("candidateCount", configs.size());
		JSONArray initialSignatures = new JSONArray();
		for (CandidateConfig c : configs) initialSignatures.put(c.signature());
		generationReport.put("candidates", initialSignatures);
		logStageReport("candidate-search-generate", generationReport);
		context.log("[FORGE][SEARCH] Generated " + configs.size() + " candidate configurations for autonomous search.");

		final String datasetFingerprint = activeDatasetFingerprint != null ? activeDatasetFingerprint
				: Integer.toHexString(cleanCorpus.hashCode());
		ForgeExperimentStore store = null;
		String experimentId = null;
		Path temporaryStoreRoot = null;
		JSONObject baseConfigJson = new JSONObject();
		baseConfigJson.put("vocabSize", autoConfig.vocabSize);
		baseConfigJson.put("dModel", autoConfig.dModel);
		baseConfigJson.put("numHeads", autoConfig.numHeads);
		baseConfigJson.put("numBlocks", autoConfig.numBlocks);
		baseConfigJson.put("dff", autoConfig.dff);
		baseConfigJson.put("maxSeqLen", autoConfig.maxSeqLen);
		baseConfigJson.put("epochs", autoConfig.epochs);
		baseConfigJson.put("autoEpochs", autoConfig.autoEpochs);
		baseConfigJson.put("epochOverrideApplied", autoConfig.epochOverrideApplied);
		baseConfigJson.put("epochOverrideSource", autoConfig.epochOverrideSource);
		baseConfigJson.put("paramCount", autoConfig.paramCount);
		baseConfigJson.put("learningRate", (double) autoConfig.learningRate);
		baseConfigJson.put("batchSize", autoConfig.batchSize);
		baseConfigJson.put("accumulationSteps", autoConfig.accumulationSteps);
		if (autoConfig.epochOverrideApplied) {
			baseConfigJson.put("architectureFromAuto", true);
		}
		try {
			store = new ForgeExperimentStore(resolveForgeExperimentsRoot());
			experimentId = store.resumeOrCreateExperiment(datasetFingerprint, baseConfigJson);
			this.activeExperimentId = experimentId;
			context.log("[FORGE][SEARCH] Durable experiment " + experimentId
					+ " (root=" + store.root() + ")");
		} catch (Exception e) {
			context.log("[FORGE][SEARCH] Durable experiment store unavailable (" + e.getMessage()
					+ "); using isolated temporary store for this search.");
			try {
				temporaryStoreRoot = Files.createTempDirectory("evo-forge-search-");
				store = new ForgeExperimentStore(temporaryStoreRoot);
				experimentId = store.createExperiment(datasetFingerprint, baseConfigJson);
				this.activeExperimentId = experimentId;
			} catch (Exception tempEx) {
				context.log("[FORGE][SEARCH] Temporary experiment store unavailable too: " + tempEx.getMessage());
				store = null;
				experimentId = null;
			}
		}

		final ForgeExperimentStore storeRef = store;
		final String expId = experimentId;
		SuccessiveHalvingSearch.CandidateRunner runner = new SuccessiveHalvingSearch.CandidateRunner() {
			@Override
			public SuccessiveHalvingSearch.CandidateMetrics run(CandidateConfig config, int epochs) {
				return runStage(config, SuccessiveHalvingSearch.StageType.SCREEN, epochs);
			}
			@Override
			public SuccessiveHalvingSearch.CandidateMetrics runStage(CandidateConfig config,
					SuccessiveHalvingSearch.StageType stage, int epochs) {
				// Recovery is read-only and happens BEFORE any model allocation or training.
				try {
					SimpleBPETokenizer tok = getOrCreateCachedTokenizer(cleanCorpus, config.vocabSize, modelSource);
					int seqLen = Math.max(1, config.maxSeqLen);
					int actualVocab = tok.compactToRealVocabulary();
					String fp = activeDatasetFingerprint != null ? activeDatasetFingerprint
							: Integer.toHexString(cleanCorpus.hashCode());
					SuccessiveHalvingSearch.CandidateMetrics recovered = loadRecoverableCandidateStage(
							storeRef, expId, config, stage, epochs, fp, seqLen, actualVocab);
					if (recovered != null) {
						context.log("[FORGE][RECOVERY] Reusing durable candidate stage=" + stage
								+ " candidate=" + config.signature()
								+ " trainLoss=" + recovered.trainLoss + " valLoss=" + recovered.valLoss
								+ " steps=" + recovered.steps + " (no retraining)");
						if (storeRef != null && expId != null) {
							try {
								// Heal legacy/partial metadata by recording the recovered metrics
								// without changing the candidate's authoritative state.
								ForgeExperimentStore.Phase recPhase =
										stage == SuccessiveHalvingSearch.StageType.SCREEN
												? ForgeExperimentStore.Phase.SCREENING
												: ForgeExperimentStore.Phase.REFINEMENT;
								storeRef.recordCandidateStageResult(expId, config.signature(),
										recPhase, candidateMetricsJson(recovered), null,
										"recovered durable stage from checkpoint");
							} catch (Exception healEx) {
								context.log("[FORGE][RECOVERY] Warning persisting recovered metrics: "
										+ healEx.getMessage());
							}
						}
						logCandidateReport(config.signature(),
								stage == SuccessiveHalvingSearch.StageType.SCREEN
										? "candidate-screening" : "candidate-refinement",
								"COMPLETED", recovered.failureClass, recovered.started,
								recovered.steps, recovered.trainLoss, recovered.valLoss,
								recovered.stopReason, recovered.durationMs);
						return recovered;
					}
				} catch (Exception recoveryEx) {
					context.log("[FORGE][RECOVERY] Recovery check failed for " + config.signature()
							+ ": " + recoveryEx.getMessage() + " — proceeding with safe execution path.");
				}
				return trainCandidateForSearchStage(config, stage, epochs, cleanCorpus, normSamples,
						modelSource, storeRef, expId);
			}
		};

		logMemory("candidate-search-start");
		SuccessiveHalvingSearch search = new SuccessiveHalvingSearch(1, 2, 2);
		SuccessiveHalvingSearch.SearchResult result = search.search(configs, runner);
		logMemory("candidate-search-end");
		JSONObject searchReport = new JSONObject();
		searchReport.put("pass", "initial");
		searchReport.put("winner", result.winner != null ? result.winner.signature() : JSONObject.NULL);
		searchReport.put("classificationSummary", result.classificationSummary());
		searchReport.put("allResourceBlocked", result.allResourceBlocked());
		searchReport.put("notStarted", result.notStarted);
		searchReport.put("interrupted", result.interrupted);
		searchReport.put("reason", result.reason);
		logStageReport("candidate-search", searchReport);

		if (result.interrupted) {
			lastSearchInterrupted = true;
			lastSearchFailureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
			lastSearchFailureMessage = result.reason;
			lastSearchCandidatesJson = buildCandidateReportsJson(result);
			lastSearchInterruptedCandidatesJson = lastSearchCandidatesJson;
			persistInterruptedSearch(store, experimentId, result, configs, java.util.List.of(), result.reason);
			this.cachedCandidateDatasets.clear();
			context.log("[FORGE][SEARCH] Search interrupted by transient resource limitation; durable state preserved. "
					+ result.reason);
			return null;
		}

		java.util.Set<String> attempted = new java.util.HashSet<>();
		for (CandidateConfig c : configs) attempted.add(c.signature());
		List<CandidateConfig> fallbackConfigsUsed = java.util.List.of();
		if (result.winner == null) {
			lastSearchFailureClass = result.dominantFailureClass();
			lastSearchFailureMessage = result.reason;
			lastSearchCandidatesJson = buildCandidateReportsJson(result);
			if (result.allResourceBlocked()) {
				List<CandidateConfig> fallbackConfigs = resourceAwareFallbackCandidates(
						cleanCorpus, autoSizingTokens, cleanCorpusChars, autoConfig, attempted);
				fallbackConfigsUsed = fallbackConfigs;
				JSONObject fallbackReport = new JSONObject();
				fallbackReport.put("pass", "resource-fallback");
				fallbackReport.put("candidateCount", fallbackConfigs.size());
				JSONArray fallbackSigs = new JSONArray();
				for (CandidateConfig c : fallbackConfigs) fallbackSigs.put(c.signature());
				fallbackReport.put("candidates", fallbackSigs);
				logStageReport("candidate-search-fallback", fallbackReport);
				if (!fallbackConfigs.isEmpty()) {
					for (CandidateConfig c : fallbackConfigs) attempted.add(c.signature());
					SuccessiveHalvingSearch.SearchResult fallbackResult = search.search(fallbackConfigs, runner);
					JSONObject fallbackOutcome = new JSONObject();
					fallbackOutcome.put("pass", "resource-fallback");
					fallbackOutcome.put("winner", fallbackResult.winner != null
							? fallbackResult.winner.signature() : JSONObject.NULL);
					fallbackOutcome.put("classificationSummary", fallbackResult.classificationSummary());
					fallbackOutcome.put("interrupted", fallbackResult.interrupted);
					fallbackOutcome.put("reason", fallbackResult.reason);
					logStageReport("candidate-search", fallbackOutcome);
					if (fallbackResult.interrupted) {
						lastSearchInterrupted = true;
						lastSearchFailureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
						lastSearchFailureMessage = fallbackResult.reason;
						lastSearchCandidatesJson = buildCandidateReportsJson(fallbackResult);
						lastSearchInterruptedCandidatesJson = lastSearchCandidatesJson;
						persistInterruptedSearch(store, experimentId, fallbackResult, configs,
								fallbackConfigs, fallbackResult.reason);
						this.cachedCandidateDatasets.clear();
						return null;
					}
					if (fallbackResult.winner != null) {
						result = fallbackResult;
						lastSearchFailureClass = null;
						lastSearchFailureMessage = null;
						lastSearchCandidatesJson = buildCandidateReportsJson(fallbackResult);
					} else {
						lastSearchFailureClass = fallbackResult.dominantFailureClass();
						lastSearchFailureMessage = result.reason + "; resource-fallback: "
								+ fallbackResult.reason;
						lastSearchCandidatesJson = buildCandidateReportsJson(fallbackResult);
					}
				} else {
					lastSearchFailureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
					lastSearchFailureMessage = result.reason
							+ "; no new resource-feasible fallback candidates under fresh resource inspection";
				}
			}
		}

		CandidateResult winner = null;
		if (result.winner != null) {
			int expectedVocab = getOrCreateCachedTokenizer(cleanCorpus, result.winner.vocabSize, modelSource)
					.compactToRealVocabulary();
			winner = candidateResultFromSearch(result, store, experimentId, datasetFingerprint, expectedVocab);
			if (winner == null) {
				lastSearchFailureClass = TrainingFailureClass.TRAINING_FAILED;
				lastSearchFailureMessage = "winner selected but durable weights checkpoint is missing or invalid";
			}
		}
		JSONObject finalSearchState = buildSearchStateJson(result, configs, fallbackConfigsUsed,
				winner != null ? "COMPLETED" : "FAILED",
				winner != null ? result.reason : lastSearchFailureMessage);
		if (store != null && experimentId != null) {
			try {
				store.saveSearchState(experimentId, finalSearchState);
				if (winner != null) {
					store.markExperimentComplete(experimentId,
							winner.config != null ? winner.config.toString() : null,
							"PENDING_FINAL_VALIDATION", "NOT_PUBLISHED");
				} else {
					store.markExperimentFailed(experimentId,
							"no usable candidate produced by autonomous search: classification="
									+ (lastSearchFailureClass != null ? lastSearchFailureClass : TrainingFailureClass.TRAINING_FAILED)
									+ "; " + (lastSearchFailureMessage == null ? "" : lastSearchFailureMessage));
				}
			} catch (Exception e) {
				context.log("[FORGE][SEARCH] Failed to finalize durable experiment metadata: " + e.getMessage());
			}
		}
		this.cachedCandidateDatasets.clear();
		if (temporaryStoreRoot != null) {
			try { deleteDirectory(temporaryStoreRoot.toFile()); } catch (Throwable ignored) {}
		}
		return winner;
	}

	private void logCandidateReport(String candidateId, String stage, String state,
			TrainingFailureClass cls, boolean started, long steps, double trainLoss, double valLoss,
			String stopReason, long durationMs) {
		JSONObject json = new JSONObject();
		json.put("candidate", candidateId);
		json.put("stage", stage);
		json.put("state", state);
		json.put("classification", cls != null ? cls.name() : "UNKNOWN");
		json.put("started", started);
		json.put("steps", steps);
		json.put("trainLoss", Double.isFinite(trainLoss) ? trainLoss : JSONObject.NULL);
		json.put("valLoss", Double.isFinite(valLoss) ? valLoss : JSONObject.NULL);
		json.put("stopReason", stopReason != null ? stopReason : JSONObject.NULL);
		json.put("durationMs", durationMs);
		context.log("[FORGE-CANDIDATE-REPORT] " + json);
	}

	/**
	 * Loads the one resume checkpoint needed for the current candidate/stage. Metadata-only
	 * header validation happens first; corrupt/incomplete/incompatible checkpoints are
	 * explicitly logged and never loaded as valid. The returned payload is owned by the
	 * caller and released when the phase completes.
	 */
	private TrainingCheckpoint loadResumeCheckpointForStage(ForgeExperimentStore store,
			String experimentId, String candidateId, SuccessiveHalvingSearch.StageType stage,
			CandidateConfig config, int expectedSeqLen, int expectedVocab,
			String datasetFingerprint) {
		if (store == null || experimentId == null) return null;
		java.util.List<Object[]> candidates = new java.util.ArrayList<>();
		if (stage == SuccessiveHalvingSearch.StageType.REFINE) {
			candidates.add(new Object[]{ForgeExperimentStore.Phase.REFINEMENT, ForgeExperimentStore.CheckpointKind.BEST});
			candidates.add(new Object[]{ForgeExperimentStore.Phase.REFINEMENT, ForgeExperimentStore.CheckpointKind.LATEST});
		}
		candidates.add(new Object[]{ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.BEST});
		candidates.add(new Object[]{ForgeExperimentStore.Phase.SCREENING, ForgeExperimentStore.CheckpointKind.LATEST});
		for (Object[] candidate : candidates) {
			ForgeExperimentStore.Phase phase = (ForgeExperimentStore.Phase) candidate[0];
			ForgeExperimentStore.CheckpointKind kind = (ForgeExperimentStore.CheckpointKind) candidate[1];
			Path cpPath = store.checkpointPathIfExists(experimentId, candidateId, phase, kind);
			if (cpPath == null) continue;
			try {
				TrainingCheckpoint header = TrainingCheckpoint.loadMetadataOnly(cpPath);
				store.validateIdentity(header, experimentId, candidateId);
				if (!checkpointMatchesCandidate(header, config, expectedSeqLen, expectedVocab, datasetFingerprint)) {
					context.log("[FORGE][RESUME] Ignoring incompatible checkpoint " + cpPath
							+ " (architecture/fingerprint mismatch)");
					continue;
				}
				TrainingCheckpoint loaded = store.loadCheckpoint(experimentId, candidateId, phase, kind);
				context.log("[FORGE][RESUME] Loaded " + phase.name().toLowerCase() + "/" + kind.name().toLowerCase()
						+ " checkpoint for " + candidateId + " epochs=" + loaded.getCompletedEpochs()
						+ " steps=" + loaded.getTotalOptimizerSteps() + " retainedBytes="
						+ loaded.getRetainedPayloadBytes());
				return loaded;
			} catch (Exception ex) {
				context.log("[FORGE][RESUME] Invalid/incomplete checkpoint detected at " + cpPath
						+ " (" + ex.getMessage() + "); not loading it as valid. It will be restarted safely.");
			}
		}
		return null;
	}

	private static final class CandidateStageOutcome {
		TrainingFailureClass failureClass;
		String stopReason;
		double trainLoss = Double.NaN;
		double valLoss = Double.NaN;
		long steps = 0;
		boolean diverged = false;
		boolean overfit = false;
		boolean trained = false;
		boolean started = false;
		boolean heapInterrupted = false;
	}

	private static final class ResumeInfo {
		final boolean resuming;
		final int targetEpochs;
		final int priorEpochs;
		final long priorSteps;
		ResumeInfo(boolean resuming, int targetEpochs, int priorEpochs, long priorSteps) {
			this.resuming = resuming;
			this.targetEpochs = targetEpochs;
			this.priorEpochs = priorEpochs;
			this.priorSteps = priorSteps;
		}
	}

	private SuccessiveHalvingSearch.CandidateMetrics trainCandidateForSearchStage(CandidateConfig config,
			SuccessiveHalvingSearch.StageType stage, int epochs, String cleanCorpus,
			List<eu.kalafatic.evolution.forge.data.api.NormalizedSample> normSamples,
			ForgeModelSource modelSource, ForgeExperimentStore store, String experimentId) {
		long candidateStartMs = System.currentTimeMillis();
		String candidateId = config.signature();
		ForgeExperimentStore.Phase storePhase = stage == SuccessiveHalvingSearch.StageType.SCREEN
				? ForgeExperimentStore.Phase.SCREENING : ForgeExperimentStore.Phase.REFINEMENT;
		String stageLabel = stage == SuccessiveHalvingSearch.StageType.SCREEN
				? "candidate-screening" : "candidate-refinement";
		SimpleBPETokenizer tokenizer = getOrCreateCachedTokenizer(cleanCorpus, config.vocabSize, modelSource);
		int seqLen = Math.max(1, config.maxSeqLen);
		int actualVocabSize = tokenizer.compactToRealVocabulary();
		final String datasetFingerprint = activeDatasetFingerprint != null ? activeDatasetFingerprint
				: Integer.toHexString(cleanCorpus.hashCode());

		if (!ensureHeapCanStartCandidate(stageLabel + "-" + candidateId)) {
			long duration = Math.max(0L, System.currentTimeMillis() - candidateStartMs);
			String reason = "FORGE-HEAP-GATE: JVM heap pressure blocked candidate start for " + candidateId;
			SuccessiveHalvingSearch.CandidateMetrics metrics =
					new SuccessiveHalvingSearch.CandidateMetrics(Double.NaN, Double.NaN, epochs, 0, 0,
							false, false, reason, duration,
							TrainingFailureClass.RESOURCE_UNAVAILABLE, false);
			if (store != null && experimentId != null) {
				try {
					store.registerCandidateAttempt(experimentId, candidateId,
							candidateConfigJson(config), stage == SuccessiveHalvingSearch.StageType.SCREEN
									? ForgeExperimentStore.CandidateState.SCREENING
									: ForgeExperimentStore.CandidateState.REFINING);
					store.recordCandidateStageResult(experimentId, candidateId, storePhase,
							candidateMetricsJson(metrics),
							ForgeExperimentStore.CandidateState.INTERRUPTED, reason);
				} catch (Exception ex) {
					context.log("[FORGE][HEAP-GATE] Warning persisting candidate interruption: " + ex.getMessage());
				}
			}
			logCandidateReport(candidateId, stageLabel, "NOT_STARTED",
					TrainingFailureClass.RESOURCE_UNAVAILABLE, false, 0, Double.NaN, Double.NaN,
					reason, duration);
			throw new SuccessiveHalvingSearch.SearchInterruptedException(reason, config,
					TrainingFailureClass.RESOURCE_UNAVAILABLE);
		}

		int candidateSampleCap = normSamples != null && !normSamples.isEmpty()
				? normSamples.size() : 500;
		CandidateDatasetView datasetView = getOrCreateCandidateDataset(tokenizer, normSamples,
				cleanCorpus, seqLen, candidateSampleCap, config.vocabSize);
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> trainSamples = datasetView.trainSamples;
		List<eu.kalafatic.evolution.forge.data.api.TrainingSample> valSamples = datasetView.valSamples;
		int total = datasetView.allSamples.size();
		if (trainSamples == null || trainSamples.isEmpty()) {
			long duration = Math.max(0L, System.currentTimeMillis() - candidateStartMs);
			String reason = "no samples";
			SuccessiveHalvingSearch.CandidateMetrics metrics =
					new SuccessiveHalvingSearch.CandidateMetrics(Double.NaN, Double.NaN, epochs, 0, 0,
							true, false, reason, duration, TrainingFailureClass.TRAINING_FAILED, false);
			if (store != null && experimentId != null) {
				try {
					store.recordCandidateStageResult(experimentId, candidateId, storePhase,
							candidateMetricsJson(metrics),
							ForgeExperimentStore.CandidateState.FAILED, reason);
				} catch (Exception ignored) {}
			}
			logCandidateReport(candidateId, stageLabel, "NOT_STARTED",
					TrainingFailureClass.TRAINING_FAILED, false, 0, Double.NaN, Double.NaN, reason, duration);
			return metrics;
		}

		int micro = Math.max(1, config.effectiveBatch / Math.max(1, config.accumulationSteps));
		if (store != null && experimentId != null) {
			try {
				store.registerCandidateAttempt(experimentId, candidateId, candidateConfigJson(config),
						stage == SuccessiveHalvingSearch.StageType.SCREEN
								? ForgeExperimentStore.CandidateState.SCREENING
								: ForgeExperimentStore.CandidateState.REFINING);
			} catch (Exception ex) {
				context.log("[FORGE][SEARCH] Warning registering candidate attempt: " + ex.getMessage());
			}
		}

		// All model/adapter/trainer/checkpoint-source objects are scoped to this single
		// candidate execution method. When it returns, completed candidate state is
		// ordinary unreachable garbage and is reclaimed by normal Java GC; no per-candidate
		// manual heap cleanup or forced collection is used.
		logMemory(stageLabel + "-start-" + candidateId);
		CandidateStageOutcome outcome = executeCandidateStage(config, stage, epochs, micro,
				seqLen, actualVocabSize, datasetFingerprint, candidateId, stageLabel, store,
				experimentId, storePhase, tokenizer, trainSamples, valSamples,
				config.accumulationSteps, datasetView.cacheKey);
		logMemory(stageLabel + "-end-" + candidateId);

		TrainingFailureClass failureClass = outcome.failureClass;
		boolean started = outcome.started && (outcome.trained || outcome.steps > 0 || outcome.heapInterrupted);
		if (failureClass == null) {
			failureClass = outcome.trained && Double.isFinite(outcome.trainLoss)
					&& (valSamples.isEmpty() || Double.isFinite(outcome.valLoss))
					? TrainingFailureClass.SUCCESS
					: TrainingFailureClassifier.forStopReason(outcome.stopReason, outcome.diverged, started, false);
		}
		if (failureClass == TrainingFailureClass.SUCCESS && !outcome.trained) {
			failureClass = TrainingFailureClass.TRAINING_FAILED;
		}
		long durationMs = Math.max(0L, System.currentTimeMillis() - candidateStartMs);
		long tokens = 0;
		for (eu.kalafatic.evolution.forge.data.api.TrainingSample sample : trainSamples) {
			tokens += sample.inputIds.length;
		}
		SuccessiveHalvingSearch.CandidateMetrics metrics = new SuccessiveHalvingSearch.CandidateMetrics(
				outcome.trainLoss, outcome.valLoss, epochs, outcome.steps, tokens, outcome.diverged,
				outcome.overfit, outcome.stopReason, durationMs, failureClass, started);

		if (store != null && experimentId != null) {
			try {
				ForgeExperimentStore.CandidateState state;
				if (outcome.heapInterrupted) {
					state = ForgeExperimentStore.CandidateState.INTERRUPTED;
				} else if (failureClass == TrainingFailureClass.SUCCESS) {
					state = stage == SuccessiveHalvingSearch.StageType.SCREEN
							? ForgeExperimentStore.CandidateState.SCREENED
							: ForgeExperimentStore.CandidateState.REFINED;
				} else if (started) {
					state = failureClass.isResourceBlocked()
							? ForgeExperimentStore.CandidateState.INTERRUPTED
							: ForgeExperimentStore.CandidateState.FAILED;
				} else {
					state = ForgeExperimentStore.CandidateState.INTERRUPTED;
				}
				store.recordCandidateStageResult(experimentId, candidateId, storePhase,
						candidateMetricsJson(metrics), state, outcome.stopReason);
			} catch (Exception ex) {
				context.log("[FORGE][SEARCH] Warning persisting candidate metrics/state: " + ex.getMessage());
			}
		}
		String stateLabel = outcome.heapInterrupted ? "INTERRUPTED"
				: (failureClass == TrainingFailureClass.SUCCESS ? "COMPLETED"
						: (started ? "FAILED" : "NOT_STARTED"));
		logCandidateReport(candidateId, stageLabel, stateLabel, failureClass, started, outcome.steps,
				outcome.trainLoss, outcome.valLoss, outcome.stopReason, durationMs);
		if (outcome.heapInterrupted) {
			throw new SuccessiveHalvingSearch.SearchInterruptedException(
					"JVM heap pressure interrupted candidate " + candidateId
							+ "; completed durable candidates preserved",
					config, TrainingFailureClass.RESOURCE_UNAVAILABLE);
		}
		return metrics;
	}

	private CandidateStageOutcome executeCandidateStage(CandidateConfig config,
			SuccessiveHalvingSearch.StageType stage, int requestedEpochs, int micro, int seqLen,
			int actualVocabSize, String datasetFingerprint, String candidateId, String stageLabel,
			ForgeExperimentStore store, String experimentId, ForgeExperimentStore.Phase storePhase,
			SimpleBPETokenizer tokenizer, List<eu.kalafatic.evolution.forge.data.api.TrainingSample> trainSamples,
			List<eu.kalafatic.evolution.forge.data.api.TrainingSample> valSamples,
			int accumulationSteps, String datasetCacheKey) {
		CandidateStageOutcome out = new CandidateStageOutcome();
		final long[] searchPressureLogMillis = { 0L };
		String workloadDescription = stageLabel + " candidate=" + candidateId
				+ " samples=" + (trainSamples.size() + valSamples.size())
				+ " train=" + trainSamples.size() + " val=" + valSamples.size()
				+ " seqLen=" + seqLen + " epochs=" + requestedEpochs + " microBatch=" + micro
				+ " accumulation=" + accumulationSteps + " effectiveBatch=" + config.effectiveBatch;

		TrainingDevice device;
		try {
			device = admitTrainingDevice(stageLabel + "-" + candidateId, actualVocabSize,
					config.dModel, config.numBlocks, config.numHeads, config.dff, seqLen,
					micro, accumulationSteps, workloadDescription);
		} catch (GpuAdmissionBlockedException blocked) {
			out.failureClass = blocked.failureClass();
			out.stopReason = blocked.getMessage();
			return out;
		}

		out.started = true;
		try {
			final EvoLlmModel model = new EvoLlmModel(actualVocabSize, config.dModel, config.numHeads,
					config.numBlocks, config.dff, seqLen);
			eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager fsm =
					eu.kalafatic.evolution.controller.orchestration.ForgeSessionManager.getInstance();
			if (device == TrainingDevice.CUDA) {
				final GpuTrainingAdapter gpu = new GpuTrainingAdapter(model);
				gpu.setMicroBatchSize(micro);
				gpu.setAccumulationSteps(accumulationSteps);
				gpu.setValidationSplitRatio(0.0f);
				gpu.setInitialLearningRate(config.learningRate);
				gpu.setEarlyStoppingEnabled(false);
				// Candidate screening/refinement must use the same deterministic per-epoch
				// shuffle as final refinement; without it, a multi-epoch candidate repeatedly
				// sees the same root-ordered sample order.
				gpu.setStreamingShuffleEnabled(true);
				gpu.setCaptureCheckpointEnabled(true);
				ResumeInfo resume = configureGpuResume(gpu, config, stage, requestedEpochs,
						store, experimentId, candidateId, seqLen, actualVocabSize,
						datasetFingerprint, stageLabel);
				int totalEpochTarget = resume.targetEpochs;
				int candStepsPerEpoch = Math.max(1,
						(trainSamples.size() + Math.max(1, config.effectiveBatch) - 1)
								/ Math.max(1, config.effectiveBatch));
				long candTotalSteps = (long) candStepsPerEpoch * Math.max(1, totalEpochTarget);
				long candTokenPositions = 0L;
				for (eu.kalafatic.evolution.forge.data.api.TrainingSample ts : trainSamples) {
					if (ts != null && ts.inputIds != null) candTokenPositions += ts.inputIds.length;
				}
				candTokenPositions *= Math.max(1, totalEpochTarget);
				gpu.setStreamingHorizonHint(candTotalSteps > 0 && candTotalSteps <= Integer.MAX_VALUE
						? (int) candTotalSteps : 0, candTokenPositions);
				logStageWorkload(stageLabel, candidateId, trainSamples.size(), valSamples.size(),
						seqLen, totalEpochTarget, micro, accumulationSteps, config.effectiveBatch,
						datasetCacheKey);
				fsm.registerActiveGpuTrainer(context.getSessionId(), gpu, !resume.resuming);
				try {
					gpu.addProgressListener(new EvoLlmTrainer.ProgressListener() {
						@Override
						public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {}

						@Override
						public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
							enforceRefinementHeapPressure("search-epoch-" + epoch, gpu::requestStop,
									forgeOomAborted, searchPressureLogMillis);
						}

						@Override
						public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
								long processedTokens, long totalTokens, double tokensPerSec, double stepsPerSec,
								double estimatedRemainingSeconds, double currentLoss) {
							enforceRefinementHeapPressure("search-step-" + currentStep, gpu::requestStop,
									forgeOomAborted, searchPressureLogMillis);
						}
					});
					gpu.train(trainSamples, valSamples, totalEpochTarget);
				} finally {
					fsm.unregisterActiveTrainer(context.getSessionId());
				}
				if (forgeOomAborted.get()) {
					out.heapInterrupted = true;
					out.failureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
					out.steps = gpu.getOptimizerStepsExecuted();
					out.stopReason = "JVM heap pressure interrupted candidate search (GPU) under FORGE-OOM-CONTAINMENT";
				} else {
					out.steps = gpu.getOptimizerStepsExecuted();
					if (gpu.getLossHistory().isEmpty()) {
						out.failureClass = TrainingFailureClass.TRAINING_FAILED;
						out.stopReason = "no loss history";
					} else {
						out.trainLoss = gpu.getLossHistory().get(gpu.getLossHistory().size() - 1);
						out.valLoss = validationLossFromGpu(gpu, valSamples);
						out.overfit = gpu.isOverfitDetected();
						out.stopReason = gpu.getEarlyStopReason();
						out.trained = true;
						if (!out.diverged && Double.isFinite(out.trainLoss)) {
							if (!persistGpuCandidateCheckpoint(store, experimentId, candidateId, storePhase,
									config, tokenizer, gpu, gpu.getEpochsTrained(),
									(float) out.trainLoss, (float) out.valLoss, datasetFingerprint)) {
								out.failureClass = TrainingFailureClass.TRAINING_FAILED;
								out.stopReason = "checkpoint persistence/verification failed";
								out.trained = false;
								out.overfit = false;
							}
						}
					}
				}
			} else {
				final EvoLlmTrainer trainer = new EvoLlmTrainer(model);
				trainer.setValidationSplitRatio(0.0f);
				trainer.setLearningRate(config.learningRate);
				trainer.setStreamingShuffleEnabled(true);
				trainer.setTrainingController(TrainingController.fixed());
				ResumeInfo resume = configureCpuResume(trainer, config, stage, requestedEpochs,
						store, experimentId, candidateId, seqLen, actualVocabSize,
						datasetFingerprint, stageLabel);
				int totalEpochTarget = resume.targetEpochs;
				int candStepsPerEpoch = Math.max(1,
						(trainSamples.size() + Math.max(1, config.effectiveBatch) - 1)
								/ Math.max(1, config.effectiveBatch));
				long candTotalSteps = (long) candStepsPerEpoch * Math.max(1, totalEpochTarget);
				long candTokenPositions = 0L;
				for (eu.kalafatic.evolution.forge.data.api.TrainingSample ts : trainSamples) {
					if (ts != null && ts.inputIds != null) candTokenPositions += ts.inputIds.length;
				}
				candTokenPositions *= Math.max(1, totalEpochTarget);
				trainer.setStreamingHorizonHint(candTotalSteps > 0 && candTotalSteps <= Integer.MAX_VALUE
						? (int) candTotalSteps : 0, candTokenPositions);
				logStageWorkload(stageLabel, candidateId, trainSamples.size(), valSamples.size(),
						seqLen, totalEpochTarget, micro, accumulationSteps, config.effectiveBatch,
						datasetCacheKey);
				fsm.registerActiveTrainer(context.getSessionId(), trainer, !resume.resuming);
				try {
					trainer.addProgressListener(new EvoLlmTrainer.ProgressListener() {
						@Override
						public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {}

						@Override
						public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss, long durationMs) {
							enforceRefinementHeapPressure("search-epoch-" + epoch, trainer::requestStop,
									forgeOomAborted, searchPressureLogMillis);
						}

						@Override
						public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
								long processedTokens, long totalTokens, double tokensPerSec, double stepsPerSec,
								double estimatedRemainingSeconds, double currentLoss) {
							enforceRefinementHeapPressure("search-step-" + currentStep, trainer::requestStop,
									forgeOomAborted, searchPressureLogMillis);
						}
					});
					trainer.train(trainSamples, valSamples, totalEpochTarget);
				} finally {
					fsm.unregisterActiveTrainer(context.getSessionId());
				}
				if (forgeOomAborted.get()) {
					out.heapInterrupted = true;
					out.failureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
					TrainingResult tr = trainer.getLastTrainingResult();
					out.steps = tr != null ? tr.getCompletedSteps() : 0;
					out.stopReason = "JVM heap pressure interrupted candidate search (CPU) under FORGE-OOM-CONTAINMENT";
				} else {
					TrainingResult tr = trainer.getLastTrainingResult();
					out.steps = tr != null ? tr.getCompletedSteps() : 0;
					if (trainer.getLossHistory().isEmpty()) {
						out.failureClass = TrainingFailureClass.TRAINING_FAILED;
						out.stopReason = "no loss history";
					} else {
						out.trainLoss = trainer.getLossHistory().get(trainer.getLossHistory().size() - 1);
						out.valLoss = validationLossFromCpu(trainer, tr, valSamples);
						out.trained = true;
						if (!out.diverged && Double.isFinite(out.trainLoss)) {
							if (!persistCpuCandidateCheckpoint(store, experimentId, candidateId, storePhase,
									config, tokenizer, trainer,
									tr != null ? tr.getCompletedEpochs() : totalEpochTarget,
									(float) out.trainLoss, (float) out.valLoss, datasetFingerprint)) {
								out.failureClass = TrainingFailureClass.TRAINING_FAILED;
								out.stopReason = "checkpoint persistence/verification failed";
								out.trained = false;
							}
						}
					}
				}
			}

			if (!out.heapInterrupted) {
				if (!Double.isFinite(out.trainLoss)) {
					if (out.failureClass == null) {
						out.failureClass = TrainingFailureClass.NUMERICAL_DIVERGENCE;
						out.diverged = true;
						out.stopReason = "non-finite training loss";
					}
				} else if (!valSamples.isEmpty() && !Double.isFinite(out.valLoss)) {
					if (out.failureClass == null) {
						out.failureClass = TrainingFailureClass.VALIDATION_FAILED;
						out.stopReason = "non-finite validation loss";
					}
				} else if (out.failureClass == null) {
					out.failureClass = TrainingFailureClass.SUCCESS;
				}
			}
		} catch (RuntimeException ex) {
			if (forgeOomAborted.get()) {
				out.heapInterrupted = true;
				out.failureClass = TrainingFailureClass.RESOURCE_UNAVAILABLE;
				out.stopReason = "JVM heap pressure interrupted candidate search: " + ex.getMessage();
			} else {
				out.failureClass = TrainingFailureClassifier.forThrowable(ex, false);
				out.diverged = out.failureClass == TrainingFailureClass.NUMERICAL_DIVERGENCE;
				out.stopReason = ex.getMessage();
			}
		} finally {
			// External GPU admission lease is a native/process resource and is released
			// deterministically; heap objects are left to ordinary Java reachability/GC.
			releaseGpuAdmissionLease();
		}
		return out;
	}

	private double validationLossFromGpu(GpuTrainingAdapter gpu,
			List<eu.kalafatic.evolution.forge.data.api.TrainingSample> valSamples) {
		if (valSamples == null || valSamples.isEmpty()) return Double.NaN;
		double last = gpu.getLastValLoss();
		if (Double.isFinite(last) && last >= 0.0) return last;
		double best = gpu.getBestValLoss();
		if (Double.isFinite(best) && best >= 0.0) return best;
		return gpu.evaluateValidation(valSamples);
	}

	private double validationLossFromCpu(EvoLlmTrainer trainer, TrainingResult tr,
			List<eu.kalafatic.evolution.forge.data.api.TrainingSample> valSamples) {
		if (valSamples == null || valSamples.isEmpty()) return Double.NaN;
		if (tr != null && Double.isFinite(tr.getValLoss()) && tr.getValLoss() > 0.0) {
			return tr.getValLoss();
		}
		return trainer.evaluateValidation(valSamples);
	}

	private ResumeInfo configureGpuResume(GpuTrainingAdapter gpu, CandidateConfig config,
			SuccessiveHalvingSearch.StageType stage, int requestedEpochs, ForgeExperimentStore store,
			String experimentId, String candidateId, int seqLen, int actualVocabSize,
			String datasetFingerprint, String stageLabel) {
		TrainingCheckpoint prior = loadResumeCheckpointForStage(store, experimentId, candidateId,
				stage, config, seqLen, actualVocabSize, datasetFingerprint);
		return applyResume(gpu, prior, stage, requestedEpochs, candidateId, stageLabel);
	}

	private ResumeInfo configureCpuResume(EvoLlmTrainer trainer, CandidateConfig config,
			SuccessiveHalvingSearch.StageType stage, int requestedEpochs, ForgeExperimentStore store,
			String experimentId, String candidateId, int seqLen, int actualVocabSize,
			String datasetFingerprint, String stageLabel) {
		TrainingCheckpoint prior = loadResumeCheckpointForStage(store, experimentId, candidateId,
				stage, config, seqLen, actualVocabSize, datasetFingerprint);
		return applyResume(trainer, prior, stage, requestedEpochs, candidateId, stageLabel);
	}

	private ResumeInfo applyResume(GpuTrainingAdapter gpu, TrainingCheckpoint prior,
			SuccessiveHalvingSearch.StageType stage, int requestedEpochs, String candidateId,
			String stageLabel) {
		return applyResumeInternal(stage, requestedEpochs, candidateId, stageLabel, prior,
				() -> { if (gpu != null) gpu.setResumeCheckpoint(prior); });
	}

	private ResumeInfo applyResume(EvoLlmTrainer trainer, TrainingCheckpoint prior,
			SuccessiveHalvingSearch.StageType stage, int requestedEpochs, String candidateId,
			String stageLabel) {
		return applyResumeInternal(stage, requestedEpochs, candidateId, stageLabel, prior,
				() -> { if (trainer != null) trainer.setResumeCheckpoint(prior); });
	}

	private ResumeInfo applyResumeInternal(SuccessiveHalvingSearch.StageType stage, int requestedEpochs,
			String candidateId, String stageLabel, TrainingCheckpoint prior, Runnable bind) {
		if (prior == null) {
			return new ResumeInfo(false, Math.max(1, requestedEpochs), 0, 0L);
		}
		int target = stage == SuccessiveHalvingSearch.StageType.SCREEN
				? Math.max(requestedEpochs, prior.getCompletedEpochs())
				: prior.getCompletedEpochs() + Math.max(1, requestedEpochs);
		int priorEpochs = prior.getCompletedEpochs();
		long priorSteps = prior.getTotalOptimizerSteps();
		context.log("[FORGE][SEARCH] Resuming " + stageLabel + " candidate " + candidateId
				+ " from durable checkpoint: priorEpochs=" + priorEpochs
				+ " priorSteps=" + priorSteps + " targetEpochs=" + target);
		bind.run();
		return new ResumeInfo(true, target, priorEpochs, priorSteps);
	}

	private void logStageWorkload(String stageLabel, String candidateId, int trainCount,
			int valCount, int seqLen, int totalEpochTarget, int micro, int accumulationSteps,
			int effectiveBatch, String datasetCacheKey) {
		int total = trainCount + valCount;
		context.log(String.format(
				"[FORGE-WORKLOAD-REPORT] %s Phase -> Candidate: %s | Samples (Train/Val/Total): %d/%d/%d | SeqLen: %d | Epochs: %d | MicroBatch: %d | Accumulation: %d | EffectiveBatch: %d | SharedDatasetView=%s",
				stageLabel, candidateId, trainCount, valCount, total, seqLen,
				totalEpochTarget, micro, accumulationSteps, micro * accumulationSteps,
				datasetCacheKey));
	}

	private boolean persistGpuCandidateCheckpoint(ForgeExperimentStore store, String experimentId,
			String candidateId, ForgeExperimentStore.Phase phase, CandidateConfig config,
			SimpleBPETokenizer tokenizer, GpuTrainingAdapter gpu, int completedEpochs,
			float trainLoss, float valLoss, String fingerprint) {
		if (store == null || experimentId == null) return false;
		try {
			TrainingCheckpoint metadata = gpu.captureCheckpointMetadata(candidateId, "auto-search",
					completedEpochs, trainLoss, valLoss, fingerprint, tokenizer.getVocab());
			TrainingCheckpoint.PayloadSource source = gpu.capturePayloadSource();
			return persistCandidateCheckpointStreaming(store, experimentId, candidateId, phase,
					metadata, source, config);
		} catch (Exception ex) {
			context.log("[FORGE][SEARCH] Failed to persist durable checkpoint for " + candidateId
					+ ": " + ex.getMessage());
			return false;
		}
	}

	private boolean persistCpuCandidateCheckpoint(ForgeExperimentStore store, String experimentId,
			String candidateId, ForgeExperimentStore.Phase phase, CandidateConfig config,
			SimpleBPETokenizer tokenizer, EvoLlmTrainer trainer, int completedEpochs,
			float trainLoss, float valLoss, String fingerprint) {
		if (store == null || experimentId == null) return false;
		try {
			TrainingCheckpoint metadata = trainer.captureCheckpointMetadata(candidateId, "auto-search",
					completedEpochs, trainLoss, valLoss, fingerprint, tokenizer.getVocab());
			TrainingCheckpoint.PayloadSource source = trainer.capturePayloadSource();
			return persistCandidateCheckpointStreaming(store, experimentId, candidateId, phase,
					metadata, source, config);
		} catch (Exception ex) {
			context.log("[FORGE][SEARCH] Failed to persist durable checkpoint for " + candidateId
					+ ": " + ex.getMessage());
			return false;
		}
	}

	/**
	 * Persists a candidate's captured checkpoint to the durable experiment store, binding it
	 * to the experiment + candidate identity and recording the candidate lifecycle state.
	 * Checkpoint write precedes metadata update inside {@link ForgeExperimentStore}, so a
	 * candidate is never marked SCREENED/REFINED before its checkpoint is durable. No-op when
	 * no store is configured (degraded in-memory-only mode).
	 */
	private boolean persistCandidateCheckpointStreaming(ForgeExperimentStore store, String experimentId,
			String candidateId, ForgeExperimentStore.Phase phase, TrainingCheckpoint metadata,
			TrainingCheckpoint.PayloadSource payloadSource, CandidateConfig config) {
		if (store == null || experimentId == null || metadata == null || payloadSource == null) {
			return false;
		}
		JSONObject cfg = candidateConfigJson(config);
		try {
			store.savePhaseCheckpointPairStreaming(experimentId, candidateId, phase,
					metadata, payloadSource, candidateId, cfg);
			store.markCandidateState(experimentId, candidateId,
					phase == ForgeExperimentStore.Phase.REFINEMENT
							? ForgeExperimentStore.CandidateState.REFINED
							: ForgeExperimentStore.CandidateState.SCREENED,
					null);
			context.log("[FORGE][CHECKPOINT] Verified durable " + phase.name().toLowerCase()
					+ " checkpoint for candidate=" + candidateId
					+ " (streamed payload, best+latest linked, metadata identity verified)");
			return true;
		} catch (Exception e) {
			context.log("[FORGE][SEARCH] Failed to persist durable checkpoint for " + candidateId
					+ ": " + e.getMessage());
			return false;
		}
	}

	/**
	 * Atomically persists an incremental refinement checkpoint. The checkpoint is written
	 * via {@link TrainingCheckpoint#saveAtomic} (temp-write + atomic move), so an
	 * interrupted write never corrupts the last valid checkpoint. The {@code latest} name is
	 * overwritten each time; a failure is logged (and recovery falls back to the last valid
	 * checkpoint) but never breaks training.
	 */
	private TrainingCheckpoint loadRefinementResumeCheckpoint(Path dir, EvoLlmModel model, String fp) {
		try {
			Files.createDirectories(dir);
			Path latest = dir.resolve("latest-checkpoint.chk");
			if (!Files.exists(latest)) return null;
			TrainingCheckpoint candidate = TrainingCheckpoint.load(latest);
			if (fp.equals(candidate.getDatasetFingerprint())) {
				try {
					candidate.validateCompatibility(model);
					context.log("[FORGE][REFINE-RESUME] Resuming refinement from checkpoint: epoch="
							+ candidate.getCompletedEpochs() + " steps=" + candidate.getTotalOptimizerSteps()
							+ " processedTokens=" + candidate.getProcessedTokens());
					return candidate;
				} catch (Exception archEx) {
					context.log("[FORGE][REFINE-RESUME] Ignoring incompatible refinement checkpoint (architecture mismatch): " + archEx.getMessage());
				}
			} else {
				context.log("[FORGE][REFINE-RESUME] Ignoring refinement checkpoint: dataset fingerprint mismatch (checkpoint="
						+ candidate.getDatasetFingerprint() + " current=" + fp + "). Starting fresh.");
			}
		} catch (Exception ex) {
			context.log("[FORGE][REFINE-RESUME][WARN] Could not inspect refinement checkpoints: " + ex.getMessage());
		}
		return null;
	}

	private void persistGpuRefinementCheckpoint(GpuTrainingAdapter gpu, String modelName,
			int completedEpochs, float trainLoss, float valLoss, String fingerprint,
			Map<String, Integer> vocab, Path dir, String label) {
		try {
			TrainingCheckpoint metadata = gpu.captureCheckpointMetadata("refine", modelName,
					completedEpochs, trainLoss, valLoss, fingerprint, vocab);
			TrainingCheckpoint.PayloadSource source = gpu.capturePayloadSource();
			persistRefinementCheckpoint(metadata, source, dir, label);
		} catch (Exception ex) {
			context.log("[FORGE][REFINE-CHECKPOINT][WARN] Failed to prepare GPU refinement checkpoint ("
					+ label + "): " + ex.getMessage());
		}
	}

	private void persistCpuRefinementCheckpoint(EvoLlmTrainer trainer, String modelName,
			int completedEpochs, float trainLoss, float valLoss, String fingerprint,
			Map<String, Integer> vocab, Path dir, String label) {
		try {
			TrainingCheckpoint metadata = trainer.captureCheckpointMetadata("refine", modelName,
					completedEpochs, trainLoss, valLoss, fingerprint, vocab);
			TrainingCheckpoint.PayloadSource source = trainer.capturePayloadSource();
			persistRefinementCheckpoint(metadata, source, dir, label);
		} catch (Exception ex) {
			context.log("[FORGE][REFINE-CHECKPOINT][WARN] Failed to prepare CPU refinement checkpoint ("
					+ label + "): " + ex.getMessage());
		}
	}

	private void persistRefinementCheckpoint(TrainingCheckpoint cp, Path dir, String label) {
		if (cp == null || dir == null) return;
		persistRefinementCheckpoint(cp, null, dir, label);
	}

	/**
	 * Streams an incremental refinement checkpoint directly from the live trainer/adapter
	 * source via {@link TrainingCheckpoint#saveAtomic(Path, TrainingCheckpoint.PayloadSource)},
	 * avoiding full-model heap cloning. Atomic temp-write + move preserves the last valid
	 * checkpoint on interruption; persistence failures are logged and never break training.
	 */
	private void persistRefinementCheckpoint(TrainingCheckpoint metadata,
			TrainingCheckpoint.PayloadSource source, Path dir, String label) {
		if (metadata == null || dir == null) return;
		try {
			Files.createDirectories(dir);
			long t0 = System.currentTimeMillis();
			Path target = dir.resolve("latest-checkpoint.chk");
			if (source != null) {
				metadata.saveAtomic(target, source);
			} else {
				metadata.saveAtomic(target);
			}
			long ms = System.currentTimeMillis() - t0;
			context.log(String.format("[FORGE][REFINE-CHECKPOINT] label=%s epoch=%d steps=%d processedTokens=%d sizeBytes=%d durationMs=%d",
					label, metadata.getCompletedEpochs(), metadata.getTotalOptimizerSteps(),
					metadata.getProcessedTokens(), Files.size(target), ms));
		} catch (Exception ex) {
			context.log("[FORGE][REFINE-CHECKPOINT][WARN] Failed to persist refinement checkpoint ("
					+ label + "): " + ex.getMessage());
		}
	}

	/**
	 * Atomically writes weight files by writing to a unique temporary file first,
	 * flushing/closing, and then moving.
	 */
	private void writeWeightsAtomically(Path target, EvoLlmModel model) throws Exception {
		Path parent = target.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path tempFile = parent.resolve("weights.bin." + UUID.randomUUID().toString() + ".tmp");
		try {
			try (DataOutputStream dos = new DataOutputStream(
					new BufferedOutputStream(new FileOutputStream(tempFile.toFile())))) {
				for (Tensor p : model.parameters()) {
					for (float val : p.getData()) {
						dos.writeFloat(val);
					}
				}
				dos.flush();
			}
			try {
				Files.move(tempFile, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
						java.nio.file.StandardCopyOption.ATOMIC_MOVE);
			} catch (java.io.IOException e) {
				Files.move(tempFile, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
			context.log("[FORGE] Weights written atomically to: " + target.toAbsolutePath() + " (size: "
					+ Files.size(target) + " bytes)");
		} catch (Exception e) {
			try {
				Files.deleteIfExists(tempFile);
			} catch (Exception ex) {
				// ignore
			}
			throw e;
		}
	}

	private LlmConfig mutate(LlmConfig winner, int mutationIdx, int gen) {
		int vocabSize = winner.vocabSize;
		int embeddingSize = winner.embeddingSize;
		int layers = winner.layers;
		int heads = winner.heads;
		int dff = winner.dff;
		int maxSeqLen = winner.maxSeqLen;
		int epochs = winner.epochs;

		// Bounded, reproducible seed derived from generation, session, and index
		long seed = (long) gen * 31 + mutationIdx * 17 + context.getSessionId().hashCode();
		Random random = new Random(seed);

		switch (mutationIdx) {
		case 1:
			embeddingSize = Math.max(64, embeddingSize + (random.nextBoolean() ? 64 : -64));
			vocabSize = Math.max(500, vocabSize + (random.nextBoolean() ? 500 : -500));
			dff = embeddingSize * 4;
			break;
		case 2:
			layers = Math.max(1, layers + (random.nextBoolean() ? 1 : -1));
			heads = Math.max(2, heads + (random.nextBoolean() ? 2 : -2));
			break;
		case 3:
			maxSeqLen = Math.max(64, maxSeqLen + (random.nextBoolean() ? 32 : -32));
			epochs = Math.max(1, epochs + (random.nextBoolean() ? 2 : -2));
			break;
		}

		LlmConfig mutated = new LlmConfig(vocabSize, embeddingSize, layers, heads, dff, maxSeqLen, epochs);
		mutated = normalizeCandidateConfig(mutated);

		// Evolve derived Ollama parameters with deltas for active exploration
		mutated.temperature = Math.max(0.1f, Math.min(1.5f, winner.temperature + (random.nextFloat() * 0.2f - 0.1f)));
		mutated.topP = Math.max(0.1f, Math.min(1.0f, winner.topP + (random.nextFloat() * 0.1f - 0.05f)));
		mutated.topK = Math.max(10, Math.min(100, winner.topK + (random.nextBoolean() ? 5 : -5)));
		mutated.repeatPenalty = Math.max(1.0f,
				Math.min(2.0f, winner.repeatPenalty + (random.nextFloat() * 0.1f - 0.05f)));

		return mutated;
	}

	private String queryOllama(String baseUrl, String baseModel, String prompt, LlmConfig config) throws Exception {
		JSONObject jsonObject = new JSONObject();
		jsonObject.put("model", baseModel);
		jsonObject.put("prompt", prompt);
		jsonObject.put("stream", false);

		JSONObject options = new JSONObject();
		options.put("temperature", (double) config.temperature);
		options.put("top_p", (double) config.topP);
		options.put("top_k", config.topK);
		options.put("repeat_penalty", (double) config.repeatPenalty);
		jsonObject.put("options", options);

		String genUrl = baseUrl + (baseUrl.endsWith("/") ? "" : "/") + "api/generate";
		HttpRequest request = HttpRequest.newBuilder().uri(URI.create(genUrl))
				.header("Content-Type", "application/json").timeout(Duration.ofSeconds(60))
				.POST(HttpRequest.BodyPublishers.ofString(jsonObject.toString())).build();

		HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

		if (response.statusCode() != 200) {
			throw new RuntimeException("HTTP " + response.statusCode() + ": " + safePreview(response.body(), 1000));
		}

		JSONObject jsonResponse = new JSONObject(response.body());
		return jsonResponse.optString("response", "");
	}

	public String generateDynamicModelName(TaskContext context, LlmConfig winner, String targetPath) {
		String folderName = "generic";
		if (targetPath != null && !targetPath.isEmpty()) {
			File folder = new File(targetPath);
			folderName = folder.getName().toLowerCase().replaceAll("[^a-zA-Z0-9-]", "-").replaceAll("-+", "-");
		}

		String archSignature = String.format("v%d-e%d-l%d-h%d", winner.vocabSize, winner.embeddingSize, winner.layers,
				winner.heads);

		// Canonical model timestamp: DDMMYYYY-HHmmss (European date order, 4-digit year).
		String timestamp = ModelTimestamp.now();

		return String.format("evo-%s-%s-%s", folderName, archSignature, timestamp);
	}

	@Override
	protected void deleteDirectory(File directory) {
		File[] allContents = directory.listFiles();
		if (allContents != null) {
			for (File file : allContents)
				deleteDirectory(file);
		}
		directory.delete();
	}
}
