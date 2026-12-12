package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import eu.kalafatic.evolution.controller.adaptation.data.AdaptationDatasetInfo;
import eu.kalafatic.evolution.controller.adaptation.data.AdaptationDatasetReader;
import eu.kalafatic.evolution.controller.adaptation.detect.AdaptationMemoryEstimator;
import eu.kalafatic.evolution.controller.adaptation.detect.CapabilityStatus;
import eu.kalafatic.evolution.controller.adaptation.detect.Compatibility;
import eu.kalafatic.evolution.controller.adaptation.detect.ModelCompatibilityReport;
import eu.kalafatic.evolution.controller.adaptation.detect.ModelFormat;
import eu.kalafatic.evolution.controller.adaptation.detect.PretrainedModelInspector;
import eu.kalafatic.evolution.controller.adaptation.detect.TrainingMode;
import eu.kalafatic.evolution.controller.adaptation.detect.TrainingModeDetector;
import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationJob;
import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationJobStore;
import eu.kalafatic.evolution.controller.adaptation.orchestration.AdaptationState;
import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats;

public class ForgeAdaptationCoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String DEEPSEEK = "/home/petr/workspace/forge-input/deepseek-coder-6.7b-base";

    @Test
    public void testDeepSeekDenseInspection() {
        org.junit.Assume.assumeTrue("local DeepSeek checkpoint not present", new File(DEEPSEEK).isDirectory());
        ModelCompatibilityReport r = new PretrainedModelInspector().inspect(Path.of(DEEPSEEK));
        assertEquals(ModelFormat.HF_SAFETENSORS, r.modelFormat);
        assertEquals("DeepSeek", r.modelFamily);
        assertEquals("LlamaForCausalLM", r.architecture);
        assertEquals(6_740_512_768L, r.parameterCount);
        assertEquals(32256, r.vocabSize);
        assertEquals(4096, r.hiddenSize);
        assertEquals(32, r.numLayers);
        assertEquals(32, r.numHeads);
        assertTrue(r.precision.toUpperCase().contains("BF16"));
        assertTrue(r.tokenizer.vocabSize >= 32000);
        assertFalse(r.tokenizer.chatTemplatePresent);
        assertFalse(r.remoteCodeRequired);
        assertTrue(r.objectives.get("CPT") == CapabilityStatus.SUPPORTED);
        assertTrue(r.objectives.get("LoRA") == CapabilityStatus.SUPPORTED
                || r.objectives.get("LoRA") == CapabilityStatus.REQUIRES_CONFIGURATION);
        assertTrue(r.objectives.get("SFT") == CapabilityStatus.REQUIRES_CONFIGURATION);
        assertTrue(r.overallCompatibility == Compatibility.COMPATIBLE
                || r.overallCompatibility == Compatibility.PARTIALLY_COMPATIBLE);
    }

    @Test
    public void testGgufIsInferenceOnly() throws Exception {
        File gguf = tmp.newFile("model.gguf");
        Files.writeString(gguf.toPath(), "GGUF", StandardCharsets.UTF_8);
        ModelCompatibilityReport r = new PretrainedModelInspector().inspect(gguf.toPath());
        assertEquals(ModelFormat.GGUF, r.modelFormat);
        assertEquals(Compatibility.INCOMPATIBLE, r.overallCompatibility);
        assertEquals(CapabilityStatus.UNSUPPORTED, r.objectives.get("CPT"));
        assertEquals(CapabilityStatus.UNSUPPORTED, r.objectives.get("LoRA"));
    }

    @Test
    public void testDetectionModes() {
        TrainingModeDetector d = new TrainingModeDetector();
        assertEquals(TrainingMode.TRAIN_FROM_SCRATCH, d.detect("", List.of(), TrainingMode.AUTO).resolved);
        if (new File(DEEPSEEK).isDirectory()) {
            assertEquals(TrainingMode.PRETRAINED_ADAPTATION, d.detect(DEEPSEEK, List.of(), TrainingMode.AUTO).resolved);
            assertTrue(d.detect(DEEPSEEK, List.of(), TrainingMode.AUTO).confirmationRequired);
        }
    }

    @Test
    public void testConversationPreservationInAdaptationReader() throws Exception {
        Path evodata = tmp.newFile("conversation.evodata").toPath();
        List<NormalizedMessage> msgs = List.of(
                new NormalizedMessage("user", "Explain OSGi.", "m1", null),
                new NormalizedMessage("assistant", "OSGi is a module system.", "m2", "m1"));
        NormalizedSample sample = NormalizedSample.createConversationSample("tree-1", msgs, "test");
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(evodata.toFile());
        artifact.save(List.of(sample), new DatasetSourceConfig("LOCAL", "test"), new DatasetSourceStats(), 0.0);

        AdaptationDatasetReader reader = new AdaptationDatasetReader();
        AdaptationDatasetInfo info = reader.inspect(evodata.toFile());
        assertEquals(1, info.trainRecords);
        assertEquals(1, info.conversationRecords);
        assertEquals(2, info.messageCount);

        List<NormalizedSample> preview = reader.preview(evodata.toFile(), 10);
        assertEquals(1, preview.size());
        NormalizedSample p = preview.get(0);
        assertNotNull(p.getConversationMessages());
        assertEquals(2, p.getConversationMessages().size());
        assertEquals("user", p.getConversationMessages().get(0).getRole());
        assertEquals("assistant", p.getConversationMessages().get(1).getRole());
        assertEquals("Explain OSGi.", p.getConversationMessages().get(0).getText());

        // The shared streaming reader must preserve the same structure. This is the
        // regression for the audit defect where parseLine dropped messages.
        eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData stream =
                new eu.kalafatic.evolution.forge.data.impl.StreamingNormalizedData(
                        evodata.toFile(), "data.jsonl", "val_data.jsonl");
        java.util.Iterator<NormalizedSample> it = stream.iterator();
        assertTrue(it.hasNext());
        NormalizedSample streamed = it.next();
        assertNotNull(streamed.getConversationMessages());
        assertEquals(2, streamed.getConversationMessages().size());
        assertEquals("user", streamed.getConversationMessages().get(0).getRole());
        assertEquals("assistant", streamed.getConversationMessages().get(1).getRole());
    }

    @Test
    public void testAdaptationMetadataRoundTrip() throws Exception {
        Path evodata = tmp.newFile("meta.evodata").toPath();
        NormalizedSample sample = NormalizedSample.createTextSample("Java 25 and OSGi", "test");
        JSONObject adaptation = new JSONObject();
        adaptation.put("datasetType", "SOURCE_CODE");
        adaptation.put("objective", "CPT");
        JSONObject tokenizer = new JSONObject();
        tokenizer.put("type", "LlamaTokenizerFast");
        tokenizer.put("vocabSize", 32256);
        tokenizer.put("chatTemplatePresent", false);
        adaptation.put("tokenizer", tokenizer);
        EvoDatasetArtifact artifact = new EvoDatasetArtifact(evodata.toFile());
        artifact.setAdaptationMetadata(adaptation);
        artifact.save(List.of(sample), new DatasetSourceConfig("LOCAL", "test"), new DatasetSourceStats(), 0.0);
        EvoDatasetArtifact loaded = EvoDatasetArtifact.load(evodata.toFile());
        JSONObject meta = loaded.getAdaptationMetadata();
        assertEquals("SOURCE_CODE", meta.optString("datasetType"));
        assertEquals("CPT", meta.optString("objective"));
        assertEquals(32256, meta.optJSONObject("tokenizer").optInt("vocabSize"));
    }

    @Test
    public void testMemoryEstimatorForDenseModel() {
        if (!new File(DEEPSEEK).isDirectory()) return;
        ModelCompatibilityReport r = new PretrainedModelInspector().inspect(Path.of(DEEPSEEK));
        AdaptationMemoryEstimator.Estimate e = new AdaptationMemoryEstimator().estimate(r, "LORA", 512, 1, 8);
        assertTrue(e.weightsBytes > 12L * 1024 * 1024 * 1024);
        assertTrue(e.totalBytes > e.weightsBytes);
        assertEquals("LoRA", e.strategy);
    }

    @Test
    public void testPreparationWritesAdaptationMetadata() throws Exception {
        Path input = tmp.newFolder("corpus").toPath();
        Files.writeString(input.resolve("doc.txt"), "Java 25, Eclipse RCP and OSGi domain text.", StandardCharsets.UTF_8);
        Path out = tmp.newFolder("out").toPath();
        Path evodata = out.resolve("adapt.evodata");
        eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext ctx =
                new eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext(0, m -> {});
        ctx.setTargetOutputFile(evodata.toFile());
        JSONObject adaptation = new JSONObject();
        adaptation.put("datasetType", "SOURCE_CODE");
        adaptation.put("objective", "CPT");
        ctx.setAdaptationMetadata(adaptation);
        eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult res =
                new eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService()
                        .prepareDatasets(List.of(new eu.kalafatic.evolution.forge.data.api.source.DatasetItem(true, input.toString(), "FOLDER")), ctx, out.toFile());
        assertTrue(res.getStatus() == eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult.Status.SUCCESS
                || res.getStatus() == eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult.Status.PARTIAL);
        EvoDatasetArtifact a = EvoDatasetArtifact.load(evodata.toFile());
        assertEquals("SOURCE_CODE", a.getAdaptationMetadata().optString("datasetType"));
        assertEquals("CPT", a.getAdaptationMetadata().optString("objective"));
    }

    @Test
    public void testPretrainedModelDirectoryIsRejectedAsDataset() throws Exception {
        if (!new File(DEEPSEEK).isDirectory()) return;
        Path out = tmp.newFolder("reject-out").toPath();
        eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult res =
                new eu.kalafatic.evolution.forge.data.impl.service.DatasetPreparationService()
                        .prepareDatasets(List.of(new eu.kalafatic.evolution.forge.data.api.source.DatasetItem(true, DEEPSEEK, "FOLDER")),
                                new eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext(0, m -> {}), out.toFile());
        assertEquals(eu.kalafatic.evolution.forge.data.api.service.DatasetPreparationResult.Status.FAILED, res.getStatus());
        assertTrue(res.getErrors().toString().toLowerCase().contains("pretrained model"));
    }

    @Test
    public void testJobStoreRoundTrip() throws Exception {
        Path root = tmp.newFolder("jobs").toPath();
        AdaptationJobStore store = new AdaptationJobStore(root);
        AdaptationJob job = new AdaptationJob();
        job.jobId = "job-1";
        job.name = "test";
        job.state = AdaptationState.PAUSED;
        job.modelPath = DEEPSEEK;
        job.checkpoints.add("checkpoints/checkpoint-10");
        store.save(job);
        AdaptationJob loaded = store.load("job-1");
        assertNotNull(loaded);
        assertEquals(AdaptationState.PAUSED, loaded.state);
        assertEquals(DEEPSEEK, loaded.modelPath);
        assertEquals(1, store.incomplete().size());
    }
}
