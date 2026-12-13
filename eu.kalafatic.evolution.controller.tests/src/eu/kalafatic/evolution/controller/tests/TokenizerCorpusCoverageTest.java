package eu.kalafatic.evolution.controller.tests;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression tests for corpus-coverage defect R4: BPE statistics used to be accumulated
 * from the corpus PREFIX only (stop after {@code maxSamplingChars} in corpus order), and the
 * tokenizer's caller additionally passed a 5M-character prefix of the dataset. A 299.6M-char
 * corpus was therefore tokenizer-trained on its first ~1M characters.
 *
 * <p>These tests prove the repaired behaviour: deterministic word-aligned slices spread
 * across the whole corpus (early / middle / late regions), determinism, reorder robustness,
 * no starvation of later documents by an early huge document, bounded memory, and
 * representative document-level sampling in {@link StreamingNormalizedData}.</p>
 */
public class TokenizerCorpusCoverageTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    /** Word repeated n times, separated by spaces. */
    private static String repeat(String word, int n) {
        StringBuilder sb = new StringBuilder(word.length() * (n + 1));
        for (int i = 0; i < n; i++) {
            sb.append(word).append(' ');
        }
        return sb.toString();
    }

    /** A word unique to a corpus region: distinct characters so merges are observable. */
    private static String regionWord(char c, int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static Set<String> vocabSet(SimpleBPETokenizer tok) {
        Set<String> set = new LinkedHashSet<>();
        for (int id = 0; ; id++) {
            String token = tok.getToken(id);
            if (token == null) {
                break;
            }
            set.add(token);
        }
        return set;
    }

    private static boolean containsTokenWith(Set<String> vocab, String chars) {
        for (String tok : vocab) {
            if (tok.length() > 1 && tok.contains(chars)) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void earlyMiddleAndLateCorpusRegionsAllContributeToTheVocabulary() {
        // Three regions with disjoint alphabets: 'a' words, 'b' words, 'c' words.
        String regionA = repeat(regionWord('a', 6), 20_000);   // early
        String regionB = repeat(regionWord('b', 6), 20_000);   // middle
        String regionC = repeat(regionWord('c', 6), 20_000);   // late
        String corpus = regionA + regionB + regionC;

        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.setMaxSamplingChars(30_000);   // far smaller than the corpus
        tok.train(corpus, 2_000);

        // Sampling statistics must be observable and bounded.
        assertTrue("sampling budget must be respected, got " + tok.getLastSampledChars(),
                tok.getLastSampledChars() <= 30_000 + 8 * 16);
        assertTrue("every corpus region must contribute a slice, got " + tok.getLastSampleSlices(),
                tok.getLastSampleSlices() >= 3);

        Set<String> vocab = vocabSet(tok);
        // With the old prefix implementation the 'b' and 'c' regions never reached the pair
        // statistics, so no multi-character 'b'/'c' merge could exist.
        assertTrue("early-region merges must be learned", containsTokenWith(vocab, "aa"));
        assertTrue("middle-region merges must be learned (old defect: prefix bias)", containsTokenWith(vocab, "bb"));
        assertTrue("late-region merges must be learned (old defect: prefix bias)", containsTokenWith(vocab, "cc"));
    }

    @Test
    public void repeatedTrainingOnTheSameCorpusIsDeterministic() {
        String corpus = repeat(regionWord('a', 5), 30_000) + repeat(regionWord('b', 5), 30_000);
        SimpleBPETokenizer first = new SimpleBPETokenizer();
        first.setMaxSamplingChars(20_000);
        first.train(corpus, 1_000);
        SimpleBPETokenizer second = new SimpleBPETokenizer();
        second.setMaxSamplingChars(20_000);
        second.train(corpus, 1_000);

        assertEquals("sample size must be identical", first.getLastSampledChars(), second.getLastSampledChars());
        assertEquals("slice count must be identical", first.getLastSampleSlices(), second.getLastSampleSlices());
        assertEquals("vocabulary must be identical across runs", vocabSet(first), vocabSet(second));
        assertEquals("encoding must be identical across runs",
                first.encode("aaaaa bbbbb aaaaa"), second.encode("aaaaa bbbbb aaaaa"));
    }

    @Test
    public void documentOrderDoesNotMateriallyChangeTheVocabulary() {
        List<String> docs = new ArrayList<>();
        char[] alphabet = {'a', 'b', 'c', 'd'};
        for (char c : alphabet) {
            docs.add(repeat(regionWord(c, 5), 8_000));
        }
        String ordered = String.join(" ", docs);

        List<String> shuffled = new ArrayList<>(docs);
        Collections.shuffle(shuffled, new Random(7));
        String reordered = String.join(" ", shuffled);

        SimpleBPETokenizer a = new SimpleBPETokenizer();
        a.setMaxSamplingChars(20_000);
        a.train(ordered, 1_000);
        SimpleBPETokenizer b = new SimpleBPETokenizer();
        b.setMaxSamplingChars(20_000);
        b.train(reordered, 1_000);

        Set<String> va = vocabSet(a);
        Set<String> vb = vocabSet(b);
        Set<String> intersection = new HashSet<>(va);
        intersection.retainAll(vb);
        double jaccard = (double) intersection.size() / (double) (va.size() + vb.size() - intersection.size());
        assertTrue("vocabulary must not depend materially on document order (Jaccard=" + jaccard + ")",
                jaccard > 0.9);
    }

    @Test
    public void aHugeEarlyDocumentDoesNotStarveLaterDocuments() {
        // 60% of the corpus is one repetitive document; the remaining 40% consists of small
        // documents with a disjoint alphabet. The old prefix budget was consumed inside the
        // huge document, so the late documents could never contribute a merge.
        String huge = repeat(regionWord('x', 8), 60_000);
        StringBuilder late = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            late.append(repeat(regionWord('z', 7), 100)).append(' ');
        }
        String corpus = huge + late;

        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.setMaxSamplingChars(20_000);
        tok.train(corpus, 2_000);

        Set<String> vocab = vocabSet(tok);
        assertTrue("late small documents must still contribute merges (starvation defect)",
                containsTokenWith(vocab, "zz"));
        assertTrue("the huge early document must still be covered", containsTokenWith(vocab, "xx"));
    }

    @Test
    public void largeCorpusIsProcessedWithBoundedStatistics() {
        // 4M characters, budget 50k: must complete quickly, respect the budget and still
        // cover the tail of the corpus.
        StringBuilder sb = new StringBuilder(4_000_000);
        char[] alphabet = {'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h'};
        for (char c : alphabet) {
            sb.append(repeat(regionWord(c, 4), 120_000));
        }
        String corpus = sb.toString();
        assertTrue(corpus.length() > 4_000_000);

        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.setMaxSamplingChars(50_000);
        tok.train(corpus, 1_500);

        assertTrue("statistics must stay within the sampling budget", tok.getLastSampledChars() <= 50_000 + 512);
        Set<String> vocab = vocabSet(tok);
        assertTrue("last region must be covered", containsTokenWith(vocab, "hh"));
        assertFalse("vocabulary must not be empty", vocab.isEmpty());
    }

    @Test
    public void streamingTextSampleIsRepresentativeAcrossTheWholeArchive() throws Exception {
        // The archive is written by hand so record order is known exactly (the production
        // preparation service may shuffle). 200 records: the first 20 use alphabet 'a', the
        // middle 80 'b', the last 100 'c'. The budget fits far fewer records than the archive,
        // so only uniform striding can make all three regions visible.
        File archive = new File(tempFolder.getRoot(), "coverage.evodata");
        StringBuilder jsonl = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            char c = i < 20 ? 'a' : (i < 100 ? 'b' : 'c');
            jsonl.append("{\"id\":\"doc-").append(i)
                    .append("\",\"type\":\"TEXT\",\"text\":\"")
                    .append(repeat(regionWord(c, 4), 100))
                    .append("\"}\n");
        }
        try (java.util.zip.ZipOutputStream zos =
                     new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(archive))) {
            zos.putNextEntry(new java.util.zip.ZipEntry("data.jsonl"));
            zos.write(jsonl.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        StreamingNormalizedData data = new StreamingNormalizedData(archive, "data.jsonl");
        StreamingNormalizedData.TextSample sample = data.sampleTextBounded(4_000);

        assertEquals("record count must be measured over the whole archive", 200L, sample.totalRecords);
        assertTrue("sample must be non-empty", sample.text.length() > 0);
        assertTrue("sample must respect the character budget, got " + sample.text.length(),
                sample.text.length() < 8_000);
        assertTrue("early documents must be represented", sample.text.contains("aaaa"));
        assertTrue("middle documents must be represented", sample.text.contains("bbbb"));
        assertTrue("late documents must be represented (old defect: prefix sample)",
                sample.text.contains("cccc"));
    }
}
