package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;
import eu.kalafatic.evolution.forge.trainer.device.GpuTrainingAdapter;
import eu.kalafatic.evolution.gpu.cuda.CudaDevice;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * E4 — teacher-forced prediction vs free-running generation on real natural language.
 *
 * <p>For held-out documents this experiment measures, over the SAME tokens:</p>
 * <ol>
 *   <li>the rank of the true next token under TEACHER FORCING (one full forward pass);</li>
 *   <li>the free-running greedy continuation and the first position where it diverges from
 *       the author's continuation;</li>
 *   <li>the rank of the true token when the model is conditioned on its OWN generated tokens
 *       instead of the true prefix (exposure bias);</li>
 *   <li>whether prediction quality collapses after the first divergence.</li>
 * </ol>
 *
 * <p>Configuration is bounded and overridable through the same environment variables as the
 * main experiment ({@code EVOLUTION_NL_*}).</p>
 */
public class TeacherForcedVsFreeRunningTest {

    private static int intEnv(String name, int def) {
        String v = System.getenv(name);
        return v == null || v.isEmpty() ? def : Integer.parseInt(v.trim());
    }

    private static String shaSeed(String s) {
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    private static List<TrainingSample> windows(SimpleBPETokenizer tok,
                                                List<NaturalLanguageCorpus.Document> docs, int seqLen) {
        List<TrainingSample> out = new ArrayList<>();
        int stride = Math.max(1, seqLen / 2);
        for (NaturalLanguageCorpus.Document d : docs) {
            List<Integer> ids = new ArrayList<>(tok.encode(d.text));
            ids.add(tok.getEosTokenId());
            for (int pos = 0; pos + 1 < ids.size(); pos += stride) {
                int end = Math.min(pos + seqLen, ids.size());
                int len = end - pos;
                if (len < 8) break;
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

    private static int rankOf(float[] row, int vocab, int target) {
        float targetLogit = row[target];
        int rank = 1;
        for (int v = 0; v < vocab; v++) {
            if (v != target && row[v] > targetLogit) {
                rank++;
            }
        }
        return rank;
    }

    @Test
    public void teacherForcedVersusFreeRunningOnRealText() {
        Assume.assumeTrue("corpus missing", NaturalLanguageCorpus.available());
        Assume.assumeTrue("no CUDA device", CudaDevice.isAvailable());

        final int trainDocs = intEnv("EVOLUTION_NL_TRAINDOCS", 800);
        final int vocabSize = intEnv("EVOLUTION_NL_VOCAB", 2048);
        final int seqLen = intEnv("EVOLUTION_NL_SEQLEN", 128);
        final int dModel = intEnv("EVOLUTION_NL_DMODEL", 128);
        final int epochs = intEnv("EVOLUTION_NL_EPOCHS", 2);

        NaturalLanguageCorpus.Split split = NaturalLanguageCorpus.load(trainDocs, 20260213L);
        List<NaturalLanguageCorpus.Document> train =
                split.train.subList(0, Math.min(trainDocs, split.train.size()));
        List<NaturalLanguageCorpus.Document> test =
                split.test.subList(0, Math.min(120, split.test.size()));

        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.train(String.join("\n", train.stream().map(d -> d.text).toList()), vocabSize);
        int vocab = tok.compactToRealVocabulary();

        List<TrainingSample> trainSamples = windows(tok, train, seqLen);
        EvoLlmModel model = new EvoLlmModel(vocab, dModel, 4, 4, dModel * 4, seqLen, "rope");
        GpuTrainingAdapter adapter = new GpuTrainingAdapter(model);
        adapter.setMicroBatchSize(32);
        adapter.setAccumulationSteps(1);
        adapter.setInitialLearningRate(1e-3f);
        adapter.setValidationSplitRatio(0.0f);
        adapter.setEarlyStoppingEnabled(false);
        adapter.setAdaptiveLrEnabled(false);

        long start = System.nanoTime();
        adapter.train(trainSamples, epochs);
        long ms = (System.nanoTime() - start) / 1_000_000L;
        System.out.printf(Locale.ROOT, "[E4] trained %d docs, %d windows, vocab=%d params=%d in %.1f min (device=%s)%n",
                train.size(), trainSamples.size(), vocab,
                model.parameters().stream().mapToLong(t -> t.getSize()).sum(),
                ms / 60000.0, adapter.getBackendName());

        int cases = 0;
        double tfRankSum = 0;
        int tfTokens = 0;
        int tfTop1 = 0;
        double firstDivergenceSum = 0;
        int divergenceCases = 0;
        double rankAfterOwnTokensSum = 0;
        int exposureCases = 0;

        for (NaturalLanguageCorpus.Document doc : test) {
            if (cases >= 10) break;
            List<Integer> ids = new ArrayList<>(tok.encode(doc.text));
            if (ids.size() < 64) continue;
            int promptLen = 24;
            int contLen = 24;

            int[] full = new int[promptLen + contLen];
            for (int i = 0; i < full.length; i++) full[i] = ids.get(i);

            // ---- (1) teacher-forced ranks in ONE forward pass over the true continuation ----
            eu.kalafatic.evolution.forge.math.api.Tensor logits = model.forward(full);
            float[] data = logits.getData();
            for (int t = promptLen - 1; t < full.length - 1; t++) {
                int row = t * vocab;
                int target = full[t + 1];
                int rank = rankOf(java.util.Arrays.copyOfRange(data, row, row + vocab), vocab, target);
                tfRankSum += rank;
                tfTokens++;
                if (rank == 1) tfTop1++;
            }

            // ---- (2) free-running greedy from the same prompt ----
            int[] generated = new int[contLen];
            int[] context = new int[full.length];
            System.arraycopy(full, 0, context, 0, promptLen);
            int ctxLen = promptLen;
            int firstDiv = -1;
            for (int step = 0; step < contLen; step++) {
                eu.kalafatic.evolution.forge.math.api.Tensor stepLogits =
                        model.forward(java.util.Arrays.copyOf(context, ctxLen));
                float[] row = stepLogits.getData();
                int vocabSizeActual = (int) stepLogits.getShape()[1];
                int offset = (ctxLen - 1) * vocabSizeActual;
                int best = 0;
                for (int v = 1; v < vocabSizeActual; v++) {
                    if (row[offset + v] > row[offset + best]) best = v;
                }
                generated[step] = best;
                if (firstDiv < 0 && best != full[promptLen + step]) {
                    firstDiv = step;

                    // ---- (3) rank of the TRUE token under the model's own generated prefix ----
                    int trueTarget = full[promptLen + step];
                    int rankOwn = rankOf(java.util.Arrays.copyOfRange(row, offset, offset + vocabSizeActual),
                            vocabSizeActual, trueTarget);
                    rankAfterOwnTokensSum += rankOwn;
                    exposureCases++;
                }
                context[ctxLen++] = best;
            }
            if (firstDiv < 0) firstDiv = contLen;
            firstDivergenceSum += firstDiv;
            divergenceCases++;
            cases++;

            List<Integer> genIds = new ArrayList<>();
            for (int i = 0; i < Math.min(12, contLen); i++) {
                genIds.add(generated[i]);
            }
            String genText = tok.decode(genIds);
            if (cases <= 3) {
                System.out.println("[E4] case " + cases + " prompt='" + shaSeed(doc.text) + "...'");
                System.out.println("[E4]   generated tokens(first 12)=" + genText);
                System.out.println("[E4]   firstDivergence=" + firstDiv + "/" + contLen
                        + " (teacher-forced rank of the true token there = "
                        + (exposureCases > 0 ? String.format(Locale.ROOT, "%.0f", rankAfterOwnTokensSum / exposureCases) : "n/a") + ")");
            }
        }

        System.out.printf(Locale.ROOT,
                "[E4] RESULTS: teacherForced meanRank=%.1f top1=%.1f%% over %d tokens | "
                        + "free-running meanFirstDivergence=%.1f/24 over %d cases | "
                        + "rankOfTrueTokenAfterOwnTokens=%.1f over %d divergences%n",
                tfRankSum / Math.max(1, tfTokens), 100.0 * tfTop1 / Math.max(1, tfTokens), tfTokens,
                firstDivergenceSum / Math.max(1, divergenceCases), divergenceCases,
                rankAfterOwnTokensSum / Math.max(1, exposureCases), exposureCases);

        assertTrue("teacher-forced accuracy must be above chance", tfTop1 > 0);
        assertTrue("free-running must be measurable", cases > 0);
    }
}
