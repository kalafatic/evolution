package eu.kalafatic.evolution.controller.tests;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.model.llm.UnigramBaseline;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.api.TrainingController;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.forge.trainer.impl.llm.EvoLlmTrainer;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Natural-language learning experiment harness (REAL corpus: TinyStories).
 *
 * <p>This is the iterative experiment driver for the natural-language mission. All numeric
 * parameters are overridable via system properties so each experiment is reproducible and
 * individually inspectable:</p>
 *
 * <pre>
 *   -Devolution.nl.trainDocs=2000     training documents (document-level split)
 *   -Devolution.nl.valDocs=250        validation documents
 *   -Devolution.nl.testDocs=250       test documents (untouched until evaluation)
 *   -Devolution.nl.vocab=4096         BPE vocabulary size
 *   -Devolution.nl.seqLen=256         training context length
 *   -Devolution.nl.dModel=256         model width (heads=4, blocks=4, dff=4*dModel)
 *   -Devolution.nl.epochs=5           bounded training epochs
 *   -Devolution.nl.lr=0.001           peak learning rate
 *   -Devolution.nl.genTokens=80       continuation length per probe
 *   -Devolution.nl.requireAcceptance=true|false   enable the final assertions
 * </pre>
 *
 * <p>Training runs on the production EVO-CUDA path ({@link GpuTrainingAdapter}); if no CUDA
 * device is present the experiment is skipped explicitly (never silently downgraded to CPU).
 * Evaluation uses the same production model implementation and the native inference engine.</p>
 */
public class NaturalLanguageExperimentTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    /**
     * Configuration channel: environment variables are inherited by the Tycho/Surefire fork
     * (Maven -D properties are NOT forwarded to the OSGi test runtime). E.g.
     * {@code EVOLUTION_NL_EPOCHS=20}. A JVM system property with the dotted name is honoured
     * first when the runtime does forward it.
     */
    private static String config(String name) {
        String sys = System.getProperty(name);
        if (sys != null && !sys.isEmpty()) {
            return sys;
        }
        String env = System.getenv(name.toUpperCase(Locale.ROOT).replace('.', '_'));
        return env == null || env.isEmpty() ? null : env;
    }

    private static int intProp(String name, int def) {
        String v = config(name);
        return v == null ? def : Integer.parseInt(v.trim());
    }

    private static float floatProp(String name, float def) {
        String v = config(name);
        return v == null ? def : Float.parseFloat(v.trim());
    }

    private static boolean boolProp(String name, boolean def) {
        String v = config(name);
        return v == null ? def : Boolean.parseBoolean(v.trim());
    }

    static List<TrainingSample> windowsFor(SimpleBPETokenizer tok, List<NaturalLanguageCorpus.Document> docs, int seqLen) {
        List<TrainingSample> out = new ArrayList<>();
        int stride = Math.max(1, seqLen / 2);
        for (NaturalLanguageCorpus.Document d : docs) {
            List<Integer> ids = new ArrayList<>(tok.encode(d.text));
            ids.add(tok.getEosTokenId());
            for (int pos = 0; pos + 1 < ids.size(); pos += stride) {
                int end = Math.min(pos + seqLen, ids.size());
                int len = end - pos;
                if (len < 8) {
                    break;
                }
                int[] input = new int[len];
                int[] labels = new int[len];
                boolean[] mask = new boolean[len];
                float[] att = new float[len];
                for (int i = 0; i < len; i++) {
                    input[i] = ids.get(pos + i);
                    labels[i] = (pos + i + 1 < ids.size()) ? ids.get(pos + i + 1) : tok.getEosTokenId();
                    mask[i] = true;
                    att[i] = 1.0f;
                }
                out.add(new TrainingSample(input, labels, mask, att));
            }
        }
        return out;
    }

    /**
     * Builds a prompt that is a prefix of the document AND contains an identifiable
     * character/object, so context retention can actually be measured. Returns null when the
     * document offers no entity (such documents are skipped for contextual evaluation).
     */
    static String buildPromptWithEntity(String docText) {
        String[] w = docText.trim().split("\\s+");
        int limit = Math.min(w.length - 8, 28);
        for (int cut = 6; cut <= limit; cut++) {
            StringBuilder prefix = new StringBuilder();
            for (int i = 0; i < cut; i++) prefix.append(w[i]).append(' ');
            if (!NaturalLanguageQualityMetrics.promptEntities(prefix.toString()).isEmpty()) {
                int extended = Math.min(limit, cut + 6);
                StringBuilder out = new StringBuilder();
                for (int i = 0; i < extended; i++) out.append(w[i]).append(' ');
                return out.toString().trim();
            }
        }
        return null;
    }

    /** Teacher-forced top-1/top-5 accuracy over a bounded number of windows. */
    private static double[] teacherForced(EvoLlmModel model, List<TrainingSample> samples, int maxWindows) {
        int checked = 0, top1 = 0, top5 = 0, windows = 0;
        for (TrainingSample s : samples) {
            if (windows++ >= maxWindows) break;
            eu.kalafatic.evolution.forge.math.api.Tensor logits = model.forward(s.inputIds, s.getAttentionMaskAsFloat());
            float[] data = logits.getData();
            int seqLen = s.inputIds.length;
            int vocab = (int) logits.getShape()[1];
            for (int t = 0; t < seqLen; t++) {
                if (!s.lossMask[t]) continue;
                int target = s.labels[t];
                int row = t * vocab;
                int best = 0;
                for (int v = 1; v < vocab; v++) {
                    if (data[row + v] > data[row + best]) best = v;
                }
                checked++;
                if (best == target) top1++;
                boolean inTop5 = false;
                float cutoff = Float.POSITIVE_INFINITY;
                for (int k = 0; k < 5 && !inTop5; k++) {
                    float max = Float.NEGATIVE_INFINITY;
                    int maxIdx = -1;
                    for (int v = 0; v < vocab; v++) {
                        if (data[row + v] < cutoff && data[row + v] > max) {
                            max = data[row + v];
                            maxIdx = v;
                        }
                    }
                    if (maxIdx < 0) break;
                    if (maxIdx == target) inTop5 = true;
                    cutoff = max;
                }
                if (inTop5) top5++;
            }
        }
        return new double[]{ checked == 0 ? 0 : (double) top1 / checked,
                checked == 0 ? 0 : (double) top5 / checked, checked };
    }

    private static String generate(EvoLlmModel model, SimpleBPETokenizer tok, String prompt, int maxTokens,
                                   float temperature, int topK, float repeatPenalty) {
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        InferenceResult r = engine.generate(model,
                InferenceRequest.builder().prompt(prompt).maxTokens(maxTokens)
                        .temperature(temperature).topP(1.0f).topK(topK).repeatPenalty(repeatPenalty).build(),
                tok);
        return r == null || r.getGeneratedText() == null ? "" : r.getGeneratedText().trim();
    }

    /** Fraction of generated words that occur in the tokenizer vocabulary at word level. */
    private static double wordCoverage(SimpleBPETokenizer tok, String text) {
        String[] words = text.toLowerCase().replaceAll("[^a-z0-9' ]", " ").trim().split("\\s+");
        if (words.length == 0) return 0.0;
        int known = 0;
        for (String w : words) {
            if (w.isEmpty()) continue;
            List<Integer> ids = tok.encode(w);
            if (ids.size() == 1) known++;
        }
        return (double) known / words.length;
    }

    private static double distinctTrigramRatio(String text) {
        String[] w = text.toLowerCase().replaceAll("[^a-z0-9' ]", " ").trim().split("\\s+");
        if (w.length < 3) return 1.0;
        java.util.Set<String> tri = new java.util.HashSet<>();
        int total = 0;
        for (int i = 0; i + 2 < w.length; i++) {
            tri.add(w[i] + " " + w[i + 1] + " " + w[i + 2]);
            total++;
        }
        return total == 0 ? 1.0 : (double) tri.size() / total;
    }

    @Test
    public void naturalLanguageLearningExperiment() throws Exception {
        Assume.assumeTrue("real corpus not available at " + NaturalLanguageCorpus.archiveFile(),
                NaturalLanguageCorpus.available());
        Assume.assumeTrue("no CUDA device", CudaDevice.isAvailable());

        final int trainDocs = intProp("evolution.nl.trainDocs", 2000);
        final int valDocs = intProp("evolution.nl.valDocs", 250);
        final int testDocs = intProp("evolution.nl.testDocs", 250);
        final int vocabSize = intProp("evolution.nl.vocab", 4096);
        final int seqLen = intProp("evolution.nl.seqLen", 256);
        final int dModel = intProp("evolution.nl.dModel", 256);
        final int heads = intProp("evolution.nl.heads", 4);
        final int blocks = intProp("evolution.nl.blocks", 4);
        final int dff = intProp("evolution.nl.dff", dModel * 4);
        final int epochs = intProp("evolution.nl.epochs", 5);
        final float lr = floatProp("evolution.nl.lr", 1e-3f);
        final int genTokens = intProp("evolution.nl.genTokens", 80);
        final boolean requireAcceptance = boolProp("evolution.nl.requireAcceptance", false);
        final int maxDocs = Math.max(trainDocs, Math.max(valDocs, testDocs));

        String runId = String.format("nl-v%d-d%d-h%d-l%d-e%d-td%d-%s",
                vocabSize, dModel, heads, blocks, epochs, trainDocs,
                new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date()));
        System.out.println("[NL-EXP] runId=" + runId);
        System.out.println("[NL-EXP] config: trainDocs=" + trainDocs + " valDocs=" + valDocs
                + " testDocs=" + testDocs + " vocab=" + vocabSize + " seqLen=" + seqLen
                + " dModel=" + dModel + " heads=" + heads + " blocks=" + blocks + " dff=" + dff
                + " epochs=" + epochs + " lr=" + lr);

        // ---------- corpus ----------
        NaturalLanguageCorpus.Split split = NaturalLanguageCorpus.load(maxDocs, 20260213L);
        split = new NaturalLanguageCorpus.Split(
                split.train.subList(0, Math.min(trainDocs, split.train.size())),
                split.validation.subList(0, Math.min(valDocs, split.validation.size())),
                split.test.subList(0, Math.min(testDocs, split.test.size())),
                split.totalDocumentsSeen, split.exactDuplicatesRemoved,
                split.nearDuplicatesRemoved, split.shortDocumentsSkipped);
        System.out.println("[NL-EXP] dataset: seen=" + split.totalDocumentsSeen
                + " exactDup=" + split.exactDuplicatesRemoved + " nearDup=" + split.nearDuplicatesRemoved
                + " | train=" + split.train.size() + " docs/" + split.words(split.train) + " words"
                + " | val=" + split.validation.size() + " docs/" + split.words(split.validation) + " words"
                + " | test=" + split.test.size() + " docs/" + split.words(split.test) + " words");

        // ---------- tokenizer ----------
        long t0 = System.currentTimeMillis();
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.train(split.trainingText(), vocabSize);
        int vocab = tokenizer.compactToRealVocabulary();
        System.out.println("[NL-EXP] tokenizer: vocab=" + vocab + " trained in "
                + (System.currentTimeMillis() - t0) + " ms sampledChars=" + tokenizer.getLastSampledChars());

        List<TrainingSample> trainSamples = windowsFor(tokenizer, split.train, seqLen);
        List<TrainingSample> valSamples = windowsFor(tokenizer, split.validation, seqLen);
        List<TrainingSample> testSamples = windowsFor(tokenizer, split.test, seqLen);
        long trainTokens = 0, valTokens = 0, testTokens = 0;
        for (TrainingSample s : trainSamples) {
            for (boolean m : s.lossMask) if (m) trainTokens++;
        }
        for (TrainingSample s : valSamples) {
            for (boolean m : s.lossMask) if (m) valTokens++;
        }
        for (TrainingSample s : testSamples) {
            for (boolean m : s.lossMask) if (m) testTokens++;
        }
        long positionsPerEpoch = (long) trainSamples.size() * seqLen;
        long optimizerSteps = (long) trainSamples.size() / 32 * epochs;
        System.out.println("[NL-EXP] windows: train=" + trainSamples.size() + " val=" + valSamples.size()
                + " test=" + testSamples.size() + " | unique train tokens=" + trainTokens
                + " | positions/epoch=" + positionsPerEpoch
                + " | total exposures=" + (positionsPerEpoch * epochs)
                + " | optimizer steps~" + optimizerSteps);
        System.out.printf("[NL-EXP] projected training time at 4379 tok/s: %.1f min%n",
                (positionsPerEpoch * (double) epochs) / 4379.0 / 60.0);

        // ---------- model + GPU training ----------
        EvoLlmModel model = new EvoLlmModel(vocab, dModel, heads, blocks, dff, seqLen, "rope");
        long params = model.parameters().stream().mapToLong(t -> t.getSize()).sum();
        System.out.println("[NL-EXP] model params=" + params);

        GpuTrainingAdapter adapter = new GpuTrainingAdapter(model);
        adapter.setMicroBatchSize(32);
        adapter.setAccumulationSteps(1);
        adapter.setInitialLearningRate(lr);
        adapter.setValidationSplitRatio(0.0f);
        adapter.setEarlyStoppingEnabled(false);
        adapter.setAdaptiveLrEnabled(false);

        final List<double[]> lrTrajectory = Collections.synchronizedList(new ArrayList<>());
        adapter.addProgressListener(new EvoLlmTrainer.ProgressListener() {
            @Override
            public void onProgress(int epoch, int totalEpochs, int sampleIndex, int totalSamples, double currentLoss) {
            }

            @Override
            public void onEpochCompleted(int epoch, int totalEpochs, double trainLoss, double valLoss,
                                         long durationMs) {
                long heapUsed = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
                System.out.printf(Locale.ROOT,
                        "[NL-EPOCH] epoch=%d/%d train=%.4f val=%.4f dur=%.1fs heapUsed=%.0fMB "
                                + "gradNorm=%.3f clipThreshold=%.3f clippedSteps=%d%n",
                        epoch, totalEpochs, trainLoss, valLoss, durationMs / 1000.0,
                        heapUsed / (1024.0 * 1024.0), adapter.getLastGradNorm(),
                        adapter.getLastClipThreshold(), adapter.getClippedStepCount());
            }

            @Override
            public void onProgressMetrics(int epoch, int totalEpochs, int currentStep, int totalSteps,
                                          long processedTokens, long totalTokens, double tokensPerSec,
                                          double stepsPerSec, double estimatedRemainingSeconds,
                                          double currentLoss, double learningRate) {
                if (lrTrajectory.size() < 200 && (currentStep == 1 || currentStep % 25 == 0)) {
                    lrTrajectory.add(new double[]{ currentStep, learningRate });
                }
            }
        });

        long trainStart = System.nanoTime();
        adapter.train(trainSamples, epochs);
        long trainMs = (System.nanoTime() - trainStart) / 1_000_000L;
        System.out.printf("[NL-EXP] training: device=%s backend=%s executedSteps=%d wall=%d ms (%.1f min)%n",
                adapter.getActualDevice(), adapter.getBackendName(),
                adapter.getOptimizerStepsExecuted(), trainMs, trainMs / 60000.0);
        System.out.println("[NL-EXP] loss history: " + adapter.getLossHistory());
        System.out.println("[NL-EXP] lr trajectory: " + formatLr(lrTrajectory));

        // ---------- evaluation on CPU (same model object) ----------
        EvoLlmTrainer evaluator = new EvoLlmTrainer(model);
        double valLoss = evaluator.evaluateValidation(valSamples);
        double testLoss = evaluator.evaluateValidation(testSamples);
        int[][] trainSeqs = new int[trainSamples.size()][];
        for (int i = 0; i < trainSamples.size(); i++) trainSeqs[i] = trainSamples.get(i).inputIds;

        java.util.List<Integer> valTargets = new ArrayList<>();
        for (TrainingSample s : valSamples) {
            for (int i = 0; i < s.labels.length; i++) if (s.lossMask[i]) valTargets.add(s.labels[i]);
        }
        double unigramVal = UnigramBaseline.evaluate(trainSeqs,
                valTargets.stream().mapToInt(Integer::intValue).toArray(), vocab);

        double[] tfVal = teacherForced(model, valSamples, 60);
        double[] tfTest = teacherForced(model, testSamples, 60);

        double lastTrainLoss = adapter.getLossHistory().isEmpty() ? Double.NaN
                : adapter.getLossHistory().get(adapter.getLossHistory().size() - 1);
        System.out.printf(Locale.ROOT,
                "[NL-EXP] eval: trainLoss=%.4f valLoss=%.4f testLoss=%.4f unigram(val)=%.4f%n",
                lastTrainLoss, valLoss, testLoss, unigramVal);
        System.out.printf(Locale.ROOT,
                "[NL-EXP] perplexity: val=%.1f test=%.1f | teacherForced val top1=%.3f top5=%.3f (%d tok)"
                        + " | test top1=%.3f top5=%.3f (%d tok)%n",
                Math.exp(Math.min(50, valLoss)), Math.exp(Math.min(50, testLoss)),
                tfVal[0], tfVal[1], (int) tfVal[2], tfTest[0], tfTest[1], (int) tfTest[2]);

        // ---------- generation from held-out (test) documents ----------
        final int longGenTokens = intProp("evolution.nl.longGenTokens", 200);
        List<String> greedyTexts = new ArrayList<>();
        List<String> sampledTexts = new ArrayList<>();
        List<String> references = new ArrayList<>();
        List<String> prompts = new ArrayList<>();
        List<String> longSamples = new ArrayList<>();
        int probeCount = 0;
        int probeTarget = 6;
        for (int i = 0; i < split.test.size() && probeCount < probeTarget; i++) {
            String doc = split.test.get(i).text;
            String promptText = buildPromptWithEntity(doc);
            if (promptText == null) {
                continue;
            }
            probeCount++;
            String[] words = doc.split("\\s+");
            int promptWords = promptText.split("\\s+").length;
            StringBuilder reference = new StringBuilder();
            for (int w = promptWords; w < words.length && w < promptWords + 25; w++) {
                reference.append(words[w]).append(' ');
            }
            String greedy = generate(model, tokenizer, promptText, genTokens, 0.0f, 0, 1.0f);
            String sampled = generate(model, tokenizer, promptText, genTokens, 0.8f, 50, 1.1f);
            String longSampled = generate(model, tokenizer, promptText, longGenTokens, 0.85f, 50, 1.15f);
            prompts.add(promptText);
            greedyTexts.add(greedy);
            sampledTexts.add(sampled);
            references.add(reference.toString().trim());
            longSamples.add(longSampled);
            System.out.println("[NL-OUT] prompt: " + promptText);
            System.out.println("[NL-OUT]   greedy : " + greedy.replace('\n', ' '));
            System.out.println("[NL-OUT]   sampled: " + sampled.replace('\n', ' '));
            System.out.println("[NL-OUT]   ref    : " + reference.toString().trim());
        }

        // Semantic completeness (supporting evidence) and independent text-quality metrics.
        eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.SetReport semantic =
                eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.evaluateSet(greedyTexts, references);

        int entityRetainedGreedy = 0;
        int entityRetainedSampled = 0;
        int entityRetainedLong = 0;
        int foreignNameGreedy = 0;
        int foreignNameSampled = 0;
        double avgCoverage = 0, avgDistinct2 = 0, avgDistinct3 = 0, avgPromptOverlap = 0;
        int avgMax4Repeat = 0, avgCoherentRun = 0, avgLoopOnsetLong = 0;
        for (int i = 0; i < probeCount; i++) {
            String p = prompts.get(i);
            String g = greedyTexts.get(i);
            String sm = sampledTexts.get(i);
            String lg = longSamples.get(i);
            if (NaturalLanguageQualityMetrics.retainsPromptEntity(p, g)) entityRetainedGreedy++;
            if (NaturalLanguageQualityMetrics.retainsPromptEntity(p, sm)) entityRetainedSampled++;
            if (NaturalLanguageQualityMetrics.retainsPromptEntity(p, lg)) entityRetainedLong++;
            if (NaturalLanguageQualityMetrics.introducesForeignName(p, g)) foreignNameGreedy++;
            if (NaturalLanguageQualityMetrics.introducesForeignName(p, sm)) foreignNameSampled++;
            avgCoverage += NaturalLanguageQualityMetrics.wordCoverage(tokenizer, g);
            avgDistinct2 += NaturalLanguageQualityMetrics.distinctN(g, 2);
            avgDistinct3 += NaturalLanguageQualityMetrics.distinctN(g, 3);
            avgPromptOverlap += NaturalLanguageQualityMetrics.promptTopicOverlap(p, sm);
            avgMax4Repeat += NaturalLanguageQualityMetrics.maxNgramRepeat(g, 4);
            avgCoherentRun += NaturalLanguageQualityMetrics.coherentSentenceRun(g);
            avgLoopOnsetLong += NaturalLanguageQualityMetrics.wordsBeforeLoop(lg, 6);
        }
        avgCoverage /= Math.max(1, probeCount);
        avgDistinct2 /= Math.max(1, probeCount);
        avgDistinct3 /= Math.max(1, probeCount);
        avgPromptOverlap /= Math.max(1, probeCount);
        avgMax4Repeat = Math.round((float) avgMax4Repeat / Math.max(1, probeCount));
        avgCoherentRun = Math.round((float) avgCoherentRun / Math.max(1, probeCount));
        avgLoopOnsetLong = Math.round((float) avgLoopOnsetLong / Math.max(1, probeCount));

        System.out.printf(Locale.ROOT,
                "[NL-EVAL] semanticSet=%s | wordCoverage=%.3f distinct2=%.3f distinct3=%.3f "
                        + "promptTopicOverlap(sampled)=%.3f max4gramRepeat=%d coherentSentenceRun=%d%n",
                semantic.status, avgCoverage, avgDistinct2, avgDistinct3, avgPromptOverlap,
                avgMax4Repeat, avgCoherentRun);
        System.out.printf(Locale.ROOT,
                "[NL-METRICS] %s | params=%d steps=%d exposures=%d | entityRetention greedy=%d/%d "
                        + "sampled=%d/%d long=%d/%d | foreignName greedy=%d/%d sampled=%d/%d | "
                        + "longLoopOnsetWords=%d | valLoss=%.4f testLoss=%.4f top1=%.3f distinct3=%.3f%n",
                runId, params, adapter.getOptimizerStepsExecuted(), positionsPerEpoch * epochs,
                entityRetainedGreedy, probeCount, entityRetainedSampled, probeCount,
                entityRetainedLong, probeCount, foreignNameGreedy, probeCount, foreignNameSampled, probeCount,
                avgLoopOnsetLong, valLoss, testLoss, tfVal[0], avgDistinct3);

        // ---------- untrained baseline ----------
        EvoLlmModel untrained = new EvoLlmModel(vocab, dModel, heads, blocks, dff, seqLen, "rope");
        double[] tfUntrained = teacherForced(untrained, valSamples, 20);
        List<String> untrainedTexts = new ArrayList<>();
        for (String promptText : prompts) {
            untrainedTexts.add(generate(untrained, tokenizer, promptText, genTokens, 0.0f, 0, 1.0f));
        }
        System.out.println("[NL-BASELINE] untrained teacher-forced top1=" + tfUntrained[0]
                + " top5=" + tfUntrained[1] + " | first untrained output: "
                + (untrainedTexts.isEmpty() ? "" : untrainedTexts.get(0).replace('\n', ' ')));
        System.out.println("[NL-BASELINE] untrained outputs:");
        for (String t : untrainedTexts) {
            System.out.println("[NL-BASELINE]   " + t.replace('\n', ' '));
        }

        // ---------- export / reload ----------
        Path dir;
        String exportRoot = System.getenv("EVOLUTION_NL_EXPORT_DIR");
        if (exportRoot != null && !exportRoot.isBlank()) {
            // Persistent, uniquely identifiable output directory for inspection/re-evaluation.
            dir = java.nio.file.Paths.get(exportRoot, runId);
            Files.createDirectories(dir);
        } else {
            dir = tempFolder.newFolder("nl-export").toPath();
        }
        System.out.println("[NL-EXPORT] dir=" + dir.toAbsolutePath());
        EvoModelArtifact artifact = new EvoModelArtifact();
        artifact.initializeFromModel("evo-nl-experiment", model, tokenizer.getVocab());
        artifact.save(dir);
        EvoModelArtifact loaded = EvoModelArtifact.load(dir);
        SimpleBPETokenizer reloadedTok = new SimpleBPETokenizer();
        reloadedTok.setVocabulary(loaded.getTokenizerVocab());
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();
        String probe = "Once upon a time";
        InferenceResult mem = engine.generate(model, InferenceRequest.builder().prompt(probe).maxTokens(32)
                .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(), tokenizer);
        InferenceResult rel = engine.generateFromArtifact(loaded, InferenceRequest.builder().prompt(probe).maxTokens(32)
                .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(), null);
        System.out.println("[NL-EXPORT] in-memory: " + mem.getGeneratedText().replace('\n', ' ').trim());
        System.out.println("[NL-EXPORT] reloaded : " + rel.getGeneratedText().replace('\n', ' ').trim());
        assertEquals("reloaded model must reproduce the trained model's greedy token ids",
                java.util.Arrays.toString(mem.getGeneratedTokenIds()),
                java.util.Arrays.toString(rel.getGeneratedTokenIds()));

        // ---------- acceptance (only when explicitly requested) ----------
        if (requireAcceptance) {
            assertTrue("trained validation loss must beat the unigram baseline", valLoss < unigramVal);
            assertTrue("trained teacher-forced accuracy must clearly exceed the untrained model",
                    tfVal[0] > tfUntrained[0] + 0.15);
            assertTrue("word coverage of generated text must be high", avgCoverage > 0.5);
            assertTrue("generated text must not collapse into repetition", avgDistinct3 > 0.6);
            assertTrue("at least one held-out continuation must pass lexical continuity",
                    semantic.reports.size() > 0
                            && semantic.reports.stream().anyMatch(r -> r.status
                            == eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator.Status.VERIFIED));
            assertTrue("export directory must contain the saved model",
                    Files.exists(dir));
            System.out.println("[NL-EXP] ACCEPTANCE ASSERTIONS PASSED");
        } else {
            System.out.println("[NL-EXP] diagnostic run (acceptance assertions disabled)");
        }
    }

    private static String formatLr(List<double[]> trajectory) {
        StringBuilder sb = new StringBuilder();
        for (double[] s : trajectory) {
            sb.append('[').append((long) s[0]).append(':')
                    .append(String.format(Locale.ROOT, "%.2e", s[1])).append(']');
        }
        return sb.toString();
    }
}
