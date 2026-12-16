package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.controller.service.impl.ForgeExperimentStore;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.trainer.api.TrainingCheckpoint;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the durable per-experiment store: candidate checkpoint isolation, crash-safe
 * checkpoint/metadata ordering, restart recovery (resume an interrupted experiment), and
 * identity validation preventing a candidate from loading another candidate's checkpoint.
 */
public class ForgeExperimentStoreTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private TrainingCheckpoint makeCheckpoint(float marker) {
        EvoLlmModel model = new EvoLlmModel(64, 32, 2, 1, 64, 16);
        return TrainingCheckpoint.capture("run", "m", model, 2, 10, 3.0f + marker, 3.5f + marker,
                0.001f, 42L, "fp", Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap());
    }

    private JSONObject config() {
        JSONObject cfg = new JSONObject();
        cfg.put("vocabSize", 64);
        cfg.put("dModel", 32);
        return cfg;
    }

    @Test
    public void testCandidateIsolationAndRecovery() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("experiments").toPath());
        String expId = store.createExperiment("fp", config());

        // Persist distinct screening checkpoints for two candidates.
        store.saveCheckpoint(expId, "cand-A", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST, makeCheckpoint(0f), "sigA", config());
        store.saveCheckpoint(expId, "cand-B", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST, makeCheckpoint(100f), "sigB", config());

        TrainingCheckpoint a = store.loadCheckpoint(expId, "cand-A", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST);
        TrainingCheckpoint b = store.loadCheckpoint(expId, "cand-B", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST);
        assertNotNull(a);
        assertNotNull(b);
        assertEquals(3.0f, a.getLastTrainLoss(), 1e-4f);
        assertEquals(103.0f, b.getLastTrainLoss(), 1e-4f);

        // Refine candidate A (modifies only A's directory).
        store.saveCheckpoint(expId, "cand-A", ForgeExperimentStore.Phase.REFINEMENT,
                ForgeExperimentStore.CheckpointKind.LATEST, makeCheckpoint(1f), "sigA", config());
        store.markCandidateState(expId, "cand-A", ForgeExperimentStore.CandidateState.REFINED, null);

        // Candidate B's screening checkpoint must be unchanged.
        TrainingCheckpoint bAfter = store.loadCheckpoint(expId, "cand-B", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST);
        assertEquals(103.0f, bAfter.getLastTrainLoss(), 1e-4f);
        assertNull("candidate B must have no refinement checkpoint", store.loadCheckpoint(expId, "cand-B",
                ForgeExperimentStore.Phase.REFINEMENT, ForgeExperimentStore.CheckpointKind.LATEST));

        // Restart recovery: the experiment is still incomplete and resumes by fingerprint.
        List<String> incomplete = store.listIncompleteExperiments();
        assertTrue(incomplete.contains(expId));
        assertEquals(expId, store.resumeOrCreateExperiment("fp", config()));
        List<String> candidates = store.listCandidates(expId);
        assertTrue(candidates.contains("cand-A"));
        assertTrue(candidates.contains("cand-B"));

        // Completing the experiment removes it from the incomplete set.
        store.markExperimentComplete(expId, "cand-A", "APPROVED", "NOT_PUBLISHED");
        assertFalse(store.listIncompleteExperiments().contains(expId));
    }

    @Test
    public void testIdentityValidationRejectsWrongCandidateCheckpoint() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("identity").toPath());
        String expId = store.createExperiment("fp", config());
        store.saveCheckpoint(expId, "cand-A", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST, makeCheckpoint(0f), "sigA", config());

        TrainingCheckpoint a = store.loadCheckpoint(expId, "cand-A", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST);
        assertNotNull(a);
        assertEquals("cand-A", a.getCandidateId());

        // Direct identity validation against a different candidate must reject.
        boolean rejected = false;
        try {
            store.validateIdentity(a, expId, "cand-B");
        } catch (IllegalStateException expected) {
            rejected = true;
            assertTrue(expected.getMessage().contains("identity mismatch"));
        }
        assertTrue("wrong-candidate identity validation must reject", rejected);

        // A different candidate has no checkpoint, so load returns null (no silent fallback
        // to another candidate's state).
        assertNull(store.loadCheckpoint(expId, "cand-B", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST));
    }

    @Test
    public void testCrashBetweenCheckpointWriteAndMetadataUpdateIsRecoverable() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("crash").toPath());
        String expId = store.createExperiment("fp", config());

        // Simulate a crash between checkpoint write and metadata update: write the
        // checkpoint file directly (as saveCheckpoint does first), but never write the
        // candidate metadata.
        TrainingCheckpoint chk = makeCheckpoint(7f);
        chk.setExperimentIdentity(expId, "cand-C");
        Path target = store.root().resolve(expId).resolve("candidates").resolve("cand-C")
                .resolve("screening").resolve("latest-checkpoint.chk");
        chk.saveAtomic(target);

        // The checkpoint is durable and loadable ...
        assertTrue(store.hasCheckpoint(expId, "cand-C", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST));
        TrainingCheckpoint loaded = store.loadCheckpoint(expId, "cand-C", ForgeExperimentStore.Phase.SCREENING,
                ForgeExperimentStore.CheckpointKind.LATEST);
        assertEquals(10.0f, loaded.getLastTrainLoss(), 1e-4f);

        // ... but the candidate is NOT marked as having durable state (no metadata), so a
        // recovery pass will not falsely trust an uncommitted candidate state.
        assertFalse(store.hasCandidateMetadata(expId, "cand-C"));
        assertFalse(store.listCandidates(expId).contains("cand-C"));
    }

    @Test
    public void finalQualityGateOverwritesSearchCompletionPlaceholder() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("experiments").toPath());
        String expId = store.createExperiment("fp-gate", config());
        // Search completion records a non-approval placeholder.
        store.markExperimentComplete(expId, "cand-A", "PENDING_FINAL_VALIDATION", "NOT_PUBLISHED");
        JSONObject afterSearch = store.loadExperiment(expId);
        assertEquals("PENDING_FINAL_VALIDATION", afterSearch.optString("finalQualityGateResult"));

        // The final gate overwrites it with the authoritative verdict and publication state.
        store.markFinalQualityGate(expId, "FAILED", "NOT_PUBLISHED");
        JSONObject afterGate = store.loadExperiment(expId);
        assertEquals("FAILED", afterGate.optString("finalQualityGateResult"));
        assertEquals("NOT_PUBLISHED", afterGate.optString("publicationState"));
        assertEquals("COMPLETED", afterGate.optString("state"));
    }

    @Test
    public void historicalApprovedIsNotAuthoritativeAndReEvaluationSupersedesIt() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("experiments").toPath());
        String expId = store.createExperiment("fp-legacy", config());
        // Historical record (e.g. search-time) claims APPROVED.
        store.markExperimentComplete(expId, "cand-A", "APPROVED", "NOT_PUBLISHED");

        JSONObject legacyState = store.getAuthoritativeQualityState(expId);
        assertFalse("legacy search-time APPROVED must never be publishable without evidence",
                legacyState.optBoolean("publishable", true));
        assertEquals("NOT_VERIFIED", legacyState.optString("verdict"));
        assertEquals("APPROVED", legacyState.optString("originalHistoricalVerdict"));

        // New authoritative re-evaluation: FAILED.
        JSONObject record = new JSONObject();
        record.put("evaluatorVersion", "semantic-quality-evaluator-v2.1");
        record.put("artifactHash", "sha256:abc123");
        record.put("newVerdict", "FAILED");
        record.put("reason", "8/12 held-out continuations failed topical relevance");
        store.recordQualityReEvaluation(expId, record);
        JSONObject state = store.getAuthoritativeQualityState(expId);
        assertEquals("FAILED", state.optString("verdict"));
        assertEquals("reevaluation", state.optString("source"));
        assertEquals("APPROVED", state.optString("originalHistoricalVerdict"));
        assertEquals("semantic-quality-evaluator-v2.1", state.optString("evaluatorVersion"));
        assertFalse(store.isArtifactPublishable(expId));
        assertTrue("historical experiment metadata must remain unmodified",
                "APPROVED".equals(store.loadExperiment(expId).optString("finalQualityGateResult")));

        // History is append-only and preserved.
        assertEquals(1, store.loadQualityReEvaluations(expId).length());

        // A newer, genuinely verified evaluation can supersede the failed one.
        JSONObject verified = new JSONObject();
        verified.put("evaluatorVersion", "semantic-quality-evaluator-v2.2");
        verified.put("artifactHash", "sha256:abc123");
        verified.put("newVerdict", "QUALITY_VERIFIED");
        verified.put("reason", "all held-out and contextual checks verified");
        store.recordQualityReEvaluation(expId, verified);
        JSONObject latest = store.getAuthoritativeQualityState(expId);
        assertEquals("QUALITY_VERIFIED", latest.optString("verdict"));
        assertTrue(store.isArtifactPublishable(expId));
        assertEquals("append-only history keeps both evaluations", 2,
                store.loadQualityReEvaluations(expId).length());
    }

    @Test
    public void duplicateReEvaluationRecordIsNotAppendedTwice() throws Exception {
        ForgeExperimentStore store = new ForgeExperimentStore(tempFolder.newFolder("experiments").toPath());
        String expId = store.createExperiment("fp-idem", config());
        JSONObject record = new JSONObject();
        record.put("evaluatorVersion", "v2.1");
        record.put("artifactHash", "hash1");
        record.put("newVerdict", "FAILED");
        record.put("reason", "same");
        store.recordQualityReEvaluation(expId, record);
        store.recordQualityReEvaluation(expId, record);
        assertEquals(1, store.loadQualityReEvaluations(expId).length());
    }
}
