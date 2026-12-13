package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;

import eu.kalafatic.evolution.forge.math.api.Tensor;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

/**
 * Independently recomputes held-out next-token NLL and top-1 accuracy for the latest
 * trained model on the artifact's OWN val_data.jsonl. This checks whether the reported
 * validation loss (3.31) is a real held-out measurement.
 */
public class ForgeHeldOutLossDiagnosticTest {

    private static final String NAME = "evo-aaa-v4736-e512-l3-h8-11122026-194252";
    private static final Path DIR = Path.of("/home/petr/workspace/forge-output/checkpoint/" + NAME);
    private static final Path ARTIFACT = Path.of("/home/petr/workspace/datasets/prepared_a53bcdd3bfcb7be0.evodata");

    private static float[] softmax(float[] l) {
        float m = Float.NEGATIVE_INFINITY;
        for (float x : l) m = Math.max(m, x);
        double s = 0;
        float[] p = new float[l.length];
        for (int i = 0; i < l.length; i++) { p[i] = (float) Math.exp(l[i] - m); s += p[i]; }
        for (int i = 0; i < p.length; i++) p[i] /= s;
        return p;
    }

    @Test
    public void testHeldOutNllAndTop1() throws Exception {
        Assume.assumeTrue(Files.isDirectory(DIR) && Files.isRegularFile(ARTIFACT));
        EvoModelArtifact artifact = EvoModelArtifact.load(DIR);
        EvoLlmModel model = artifact.createModel();
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        Map<String, Integer> vocab = artifact.getTokenizerVocab();
        tok.setVocabulary(vocab);
        model.getIdToToken().putAll(tok.getInvVocab());

        int seqLen = 2048, stride = 2048, maxDocs = 20;
        int vocabSize = model.getVocabSize();
        double nllSum = 0; long nllCount = 0; long top1 = 0; long top5 = 0;
        double unigramNll = 0; long unigramCount = 0;
        long[] counts = new long[vocabSize];

        try (ZipFile zip = new ZipFile(ARTIFACT.toFile())) {
            ZipEntry e = zip.getEntry("val_data.jsonl");
            assertNotNull("val_data.jsonl missing", e);
            try (BufferedReader r = new BufferedReader(new InputStreamReader(zip.getInputStream(e), StandardCharsets.UTF_8))) {
                String line; int docs = 0;
                java.util.List<int[]> windows = new java.util.ArrayList<>();
                while ((line = r.readLine()) != null && docs < maxDocs) {
                    if (line.trim().isEmpty()) continue;
                    JSONObject o = new JSONObject(line);
                    String text = o.optString("text", "");
                    if (text.isEmpty()) continue;
                    List<Integer> ids = tok.encode(text);
                    ids.add(tok.getEosTokenId());
                    int[] arr = ids.stream().mapToInt(Integer::intValue).toArray();
                    int pos = 0;
                    while (pos + 1 < arr.length) {
                        int end = Math.min(pos + seqLen, arr.length);
                        int len = end - pos;
                        if (len < 2) break;
                        int[] w = new int[len];
                        System.arraycopy(arr, pos, w, 0, len);
                        windows.add(w);
                        pos += stride;
                    }
                    docs++;
                }
                // Unigram counts from these val windows is not a training baseline; use a
                // Laplace-smoothed unigram over the same windows only as a sanity reference.
                for (int[] w : windows) for (int i = 0; i + 1 < w.length; i++) counts[w[i]]++;
                long total = 0; for (long c : counts) total += c;
                double unigramDenom = total + (double) vocabSize;

                int wi = 0;
                for (int[] w : windows) {
                    float[] mask = new float[w.length]; java.util.Arrays.fill(mask, 1.0f);
                    Tensor logits = model.forward(w, mask);
                    float[] data = logits.getData();
                    for (int t = 0; t + 1 < w.length; t++) {
                        int target = w[t + 1];
                        int off = t * vocabSize;
                        float[] row = new float[vocabSize];
                        System.arraycopy(data, off, row, 0, vocabSize);
                        float[] p = softmax(row);
                        nllSum += -Math.log(Math.max(1e-12, p[target])); nllCount++;
                        int best = 0; for (int v = 1; v < vocabSize; v++) if (row[v] > row[best]) best = v;
                        if (best == target) top1++;
                        // top5
                        Integer[] idx = new Integer[vocabSize];
                        for (int v = 0; v < vocabSize; v++) idx[v] = v;
                        java.util.Arrays.sort(idx, (a, b) -> Float.compare(row[b], row[a]));
                        for (int k = 0; k < 5; k++) if (idx[k] == target) { top5++; break; }
                        unigramNll += -Math.log(Math.max(1e-12, (counts[target] + 1.0) / unigramDenom));
                        unigramCount++;
                    }
                    wi++;
                }
                System.out.printf("[HELDOUT] docs=%d windows=%d tokens=%d%n", docs, windows.size(), nllCount);
                System.out.printf("[HELDOUT] model NLL/token=%.4f top1=%.4f top5=%.4f%n",
                        nllSum / Math.max(1, nllCount), top1 / (double) Math.max(1, nllCount), top5 / (double) Math.max(1, nllCount));
                System.out.printf("[HELDOUT] val-unigram NLL/token=%.4f (not a train baseline)%n",
                        unigramNll / Math.max(1, unigramCount));
            }
        }
        assertTrue("measurement produced tokens", nllCount > 0);
    }
}
