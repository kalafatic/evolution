package eu.kalafatic.evolution.controller.tests;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Assume;
import org.junit.Test;

/**
 * Phase C3: tokenizer suitability on real Cosmopedia validation text, using the exact
 * vocabulary shipped with the evaluated artifact. Measures tokens/word, chars/token,
 * byte-token usage, unknown-token usage, round-trip fidelity and context-window overflow.
 */
public class CosmopediaTokenizerSuitabilityTest {

    private static final String ARTIFACT =
            "/home/petr/workspace/forge-output/evo-aaa-v4736-e512-l3-h8-14122026-083431.evo";
    private static final String DATASET =
            "/home/petr/workspace/datasets/prepared_a53bcdd3bfcb7be0.evodata";

    @Test
    public void measureTokenizerOnCosmopediaValidationDocuments() throws Exception {
        File artifactFile = new File(ARTIFACT);
        File datasetFile = new File(DATASET);
        Assume.assumeTrue("artifact missing", artifactFile.isFile());
        Assume.assumeTrue("dataset missing", datasetFile.isFile());

        EvoModelArtifact artifact = EvoModelArtifact.load(artifactFile.toPath());
        SimpleBPETokenizer tok = new SimpleBPETokenizer();
        tok.setVocabulary(artifact.getTokenizerVocab());

        int byteTokensInVocab = 0;
        for (int id = 0; ; id++) {
            String t = tok.getToken(id);
            if (t == null) break;
            if (t.matches("<0x[0-9A-Fa-f]{2}>")) byteTokensInVocab++;
        }

        long docs = 0, words = 0, chars = 0, tokens = 0, byteTokenUses = 0, unkUses = 0;
        int roundTripFailures = 0;
        int over2048 = 0;
        int unkId = tok.getUnkTokenId();
        int index = 0;
        StreamingNormalizedData data = new StreamingNormalizedData(datasetFile, "val_data.jsonl");
        for (NormalizedSample sample : data) {
            if (sample == null || sample.getType() != TrainingSampleType.TEXT) continue;
            if (index++ % 10 != 0) continue;
            String text = sample.toFullText();
            if (text == null || text.isBlank()) continue;
            List<Integer> ids = tok.encode(text);
            docs++;
            words += text.split("\\s+").length;
            chars += text.length();
            tokens += ids.size();
            if (ids.size() > 2048) over2048++;
            for (int id : ids) {
                String piece = tok.getToken(id);
                if (piece != null && piece.matches("<0x[0-9A-Fa-f]{2}>")) byteTokenUses++;
                if (id == unkId) unkUses++;
            }
            String decoded = tok.decode(ids);
            if (decoded == null || !decoded.replaceAll("\\s+", " ").trim()
                    .equals(text.replaceAll("\\s+", " ").trim())) {
                roundTripFailures++;
            }
            if (docs >= 200) break;
        }
        System.out.printf(Locale.ROOT,
                "[COSMO-TOK] vocab=%d byteTokensInVocab=%d docs=%d words=%d tokens=%d%n"
                        + "[COSMO-TOK] tokens/word=%.3f chars/token=%.2f byteTokenUse=%.2f%% unkUse=%.3f%% "
                        + "docs>2048tok=%.1f%% roundTripFailures=%d/%d%n",
                tok.getVocabSize(), byteTokensInVocab, docs, words, tokens,
                (double) tokens / Math.max(1, words), (double) chars / Math.max(1, tokens),
                100.0 * byteTokenUses / Math.max(1, tokens),
                100.0 * unkUses / Math.max(1, tokens),
                100.0 * over2048 / Math.max(1, docs), roundTripFailures, docs);
    }
}
