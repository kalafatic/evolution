package eu.kalafatic.evolution.controller.tests;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import eu.kalafatic.evolution.controller.quality.SemanticQualityEvaluator;
import eu.kalafatic.evolution.forge.data.api.TrainingSample;
import eu.kalafatic.evolution.forge.data.impl.StreamingTrainingData;
import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * Re-evaluates an already exported Forge artifact with the CORRECTED held-out semantic
 * verification (no retraining): aligned reference starting at the first predicted token
 * (labels[cut-1]) and truncation-aware sentence-boundary handling. This is the diagnostic
 * used to judge models produced by earlier runs whose gate reported a misleading FAILED.
 *
 * <p>Skipped when the artifact or validation dataset is not present on this machine.</p>
 */
public class ForgeArtifactSemanticReEvaluationTest {

    private static final String ARTIFACT =
            "/home/petr/workspace/forge-output/evo-aaa-v4736-e512-l3-h8-14122026-083431.evo";
    private static final String DATASET =
            "/home/petr/workspace/datasets/prepared_a53bcdd3bfcb7be0.evodata";

    @Test
    public void reEvaluateArtifactWithCorrectedSemanticAlignment() throws Exception {
        File artifactFile = new File(ARTIFACT);
        File datasetFile = new File(DATASET);
        Assume.assumeTrue("artifact not present: " + ARTIFACT, artifactFile.isFile());
        Assume.assumeTrue("dataset not present: " + DATASET, datasetFile.isFile());

        EvoModelArtifact artifact = EvoModelArtifact.load(artifactFile.toPath());
        EvoLlmModel model = artifact.createModel();
        SimpleBPETokenizer tokenizer = new SimpleBPETokenizer();
        tokenizer.setVocabulary(artifact.getTokenizerVocab());
        int seqLen = model.getMaxSeqLen();

        StreamingTrainingData valSource =
                new StreamingTrainingData(datasetFile, "val_data.jsonl", tokenizer, seqLen);

        final int PROMPT_TOKENS = 96;
        final int GEN_TOKENS = 32;
        List<String> gens = new ArrayList<>();
        List<String> refs = new ArrayList<>();
        List<Boolean> truncatedFlags = new ArrayList<>();
        ReferenceEvoInferenceEngine engine = new ReferenceEvoInferenceEngine();

        int cases = 0;
        for (TrainingSample s : valSource) {
            if (cases >= 12) break;
            if (s == null || s.inputIds == null || s.inputIds.length < 24 || s.labels == null) continue;
            int len = s.inputIds.length;
            int cut = Math.min(PROMPT_TOKENS, Math.max(8, len / 2));
            int[] promptIds = java.util.Arrays.copyOfRange(s.inputIds, 0, cut);
            List<Integer> refIds = new ArrayList<>();
            int refStart = cut - 1;
            for (int i = refStart; i < len && i < refStart + GEN_TOKENS; i++) {
                refIds.add(s.labels[i]);
            }
            String reference = tokenizer.decode(refIds);
            InferenceResult r = engine.generate(model,
                    InferenceRequest.builder().inputIds(promptIds).maxTokens(GEN_TOKENS)
                            .temperature(0.0f).topP(1.0f).topK(0).repeatPenalty(1.0f).build(),
                    tokenizer);
            String generated = r != null && r.getGeneratedText() != null ? r.getGeneratedText().trim() : "";
            if (generated.isEmpty() || reference == null || reference.trim().isEmpty()) continue;
            if (r == null || !r.isSemanticEvidenceEligible()) {
                System.out.println("[RE-EVAL] case skipped: ineligible termination "
                        + (r == null ? "null" : r.getTerminationReason()));
                continue;
            }
            boolean truncated = r.isTruncation();
            gens.add(generated);
            refs.add(reference.trim());
            truncatedFlags.add(truncated);
            cases++;
            System.out.println("[RE-EVAL] case " + cases + " truncated=" + truncated);
            System.out.println("[RE-EVAL]   generated: " + generated.replace('\n', ' '));
            System.out.println("[RE-EVAL]   reference: " + reference.trim().replace('\n', ' '));
        }
        assertTrue("at least one validation continuation must be evaluable", cases > 0);

        SemanticQualityEvaluator.SetReport report =
                SemanticQualityEvaluator.evaluateSet(gens, refs, truncatedFlags);
        System.out.printf(Locale.ROOT, "[RE-EVAL] cases=%d verdict=%s%n", cases, report.status);
        for (int i = 0; i < report.reports.size(); i++) {
            System.out.println("[RE-EVAL] case " + (i + 1) + " -> " + report.reports.get(i));
        }
        System.out.println("[RE-EVAL] reasons=" + report.reasons);


        // B3: write an authoritative re-evaluation record for the historical experiment,
        // preserving its original experiment metadata (historical APPROVED marker) untouched.
        try {
            java.nio.file.Path experimentsRoot = java.nio.file.Paths.get(
                    System.getProperty("user.home"), "workspace", "forge-output", "experiments");
            String experimentId = "87a22b6c-6e9b-4278-9e5f-5893fa142144";
            java.nio.file.Path expDir = experimentsRoot.resolve(experimentId);
            if (java.nio.file.Files.isDirectory(expDir)) {
                eu.kalafatic.evolution.forge.controller.service.impl.ForgeExperimentStore store =
                        new eu.kalafatic.evolution.forge.controller.service.impl.ForgeExperimentStore(experimentsRoot);
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                byte[] digest = md.digest(java.nio.file.Files.readAllBytes(artifactFile.toPath()));
                StringBuilder hash = new StringBuilder("sha256:");
                for (byte b : digest) hash.append(String.format("%02x", b));
                org.json.JSONObject rec = new org.json.JSONObject();
                rec.put("evaluatorVersion",
                        SemanticQualityEvaluator.EVALUATOR_VERSION);
                rec.put("artifactIdentity", artifactFile.getName());
                rec.put("artifactHash", hash.toString());
                rec.put("newVerdict", report.status == SemanticQualityEvaluator.Status.VERIFIED
                        ? "QUALITY_VERIFIED" : (report.status == SemanticQualityEvaluator.Status.FAILED
                                ? "FAILED" : "NOT_VERIFIED"));
                rec.put("publicationState", "NOT_PUBLISHED");
                rec.put("reason", "corrected held-out evaluation " + report.reports.size()
                        + " cases: " + report.status + " (" + report.reasons + ")");
                store.recordQualityReEvaluation(experimentId, rec);
                org.json.JSONObject authoritative = store.getAuthoritativeQualityState(experimentId);
                System.out.println("[RE-EVAL] authoritative state=" + authoritative);
                assertTrue("historical APPROVED must not override the authoritative FAILED result",
                        !store.isArtifactPublishable(experimentId));
            }
        } catch (Exception ex) {
            System.out.println("[RE-EVAL] note: could not record authoritative re-evaluation: " + ex.getMessage());
        }
    }
}
