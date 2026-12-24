package eu.kalafatic.evolution.controller.tests;

import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;
import eu.kalafatic.evolution.forge.data.api.artifact.EvoDatasetArtifact;
import eu.kalafatic.evolution.forge.data.impl.source.OasstConverter;
import eu.kalafatic.evolution.forge.data.impl.source.OasstDatasetSource;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests verifying structured conversations, NormalizedSample CONVERSATION model extensions,
 * .evodata artifact backward compatibility, and OASST1 message tree conversions.
 */
public class StructuredConversationAndOasstTest {

    @Test
    public void testNormalizedMessageRoleNormalization() {
        assertEquals("user", NormalizedMessage.normalizeRole("prompter"));
        assertEquals("user", NormalizedMessage.normalizeRole("HUMAN"));
        assertEquals("assistant", NormalizedMessage.normalizeRole("assistant"));
        assertEquals("assistant", NormalizedMessage.normalizeRole("bot"));
        assertEquals("system", NormalizedMessage.normalizeRole("system"));
        assertEquals("tool", NormalizedMessage.normalizeRole("tool"));
        assertEquals("custom_role", NormalizedMessage.normalizeRole("custom_role"));
    }

    @Test
    public void testNormalizedSampleConversationSerializationAndDeserialization() {
        List<NormalizedMessage> msgs = new ArrayList<>();
        msgs.add(new NormalizedMessage("prompter", "Hello, can you help me?", "msg_1", null));
        msgs.add(new NormalizedMessage("assistant", "Yes, I am happy to assist you!", "msg_2", "msg_1"));

        NormalizedSample sample = NormalizedSample.createConversationSample("tree_101", msgs, "OASST1_TEST");

        assertEquals(TrainingSampleType.CONVERSATION, sample.getType());
        assertEquals("tree_101", sample.getConversationId());
        assertEquals(2, sample.getConversationMessages().size());
        assertTrue(sample.getTokenCount() > 0);
        assertTrue(sample.getCharCount() > 0);

        String jsonLine = sample.toJsonLine();
        assertTrue(jsonLine.contains("\"type\":\"CONVERSATION\""));
        assertTrue(jsonLine.contains("\"conversationId\":\"tree_101\""));
        assertTrue(jsonLine.contains("\"role\":\"user\""));
        assertTrue(jsonLine.contains("\"role\":\"assistant\""));
        assertTrue(jsonLine.contains("\"messageId\":\"msg_1\""));
        assertTrue(jsonLine.contains("\"parentMessageId\":\"msg_1\""));

        JSONObject json = new JSONObject(jsonLine);
        assertEquals("CONVERSATION", json.getString("type"));
        assertEquals("tree_101", json.getString("conversationId"));
        JSONArray msgArray = json.getJSONArray("messages");
        assertEquals(2, msgArray.length());
        assertEquals("user", msgArray.getJSONObject(0).getString("role"));
        assertEquals("Hello, can you help me?", msgArray.getJSONObject(0).getString("text"));
        assertEquals("msg_1", msgArray.getJSONObject(0).getString("messageId"));
        assertTrue(msgArray.getJSONObject(0).isNull("parentMessageId"));
    }

    @Test
    public void testEvoDatasetArtifactWithConversationAndLegacySamples() throws Exception {
        File tempFile = File.createTempFile("test_convo_artifact", ".evodata");
        tempFile.deleteOnExit();

        List<NormalizedSample> samples = new ArrayList<>();
        // 1. Legacy TEXT sample
        samples.add(NormalizedSample.createTextSample("Legacy wiki text sample content block.", "wikitext"));

        // 2. Legacy INSTRUCTION sample
        samples.add(NormalizedSample.createInstructionSample("Write a python function", "def foo(): pass", "alpaca"));

        // 3. New CONVERSATION sample
        List<NormalizedMessage> msgs = new ArrayList<>();
        msgs.add(new NormalizedMessage("user", "Explain quantum computing in simple terms.", "m1", null));
        msgs.add(new NormalizedMessage("assistant", "Quantum computing uses qubits instead of classical bits.", "m2", "m1"));
        samples.add(NormalizedSample.createConversationSample("q_comp_1", msgs, "OASST1"));

        EvoDatasetArtifact artifact = new EvoDatasetArtifact(tempFile);
        artifact.save(samples, null, null, 0.0);

        EvoDatasetArtifact loaded = EvoDatasetArtifact.load(tempFile);
        assertEquals(3, loaded.getTrainSamples().size());

        // save() applies a deterministic shuffle (seed 42) before the train/val split,
        // so samples are located by type rather than by position.
        NormalizedSample loadedText = null;
        NormalizedSample loadedInst = null;
        NormalizedSample loadedConvo = null;
        for (NormalizedSample s : loaded.getTrainSamples()) {
            if (s.getType() == TrainingSampleType.TEXT) loadedText = s;
            else if (s.getType() == TrainingSampleType.INSTRUCTION) loadedInst = s;
            else if (s.getType() == TrainingSampleType.CONVERSATION) loadedConvo = s;
        }

        assertNotNull("TEXT sample must round-trip", loadedText);
        assertNull(loadedText.getConversationId());

        assertNotNull("INSTRUCTION sample must round-trip", loadedInst);
        assertEquals("Write a python function", loadedInst.getInstruction());

        assertNotNull("CONVERSATION sample must round-trip", loadedConvo);
        assertEquals("q_comp_1", loadedConvo.getConversationId());
        assertEquals(2, loadedConvo.getConversationMessages().size());
        assertEquals("user", loadedConvo.getConversationMessages().get(0).getRole());
        assertEquals("m1", loadedConvo.getConversationMessages().get(0).getMessageId());
        assertEquals("m2", loadedConvo.getConversationMessages().get(1).getMessageId());
        assertEquals("m1", loadedConvo.getConversationMessages().get(1).getParentMessageId());
    }

    @Test
    public void testOasstConverterFlatMessagesBranchingTree() {
        List<JSONObject> rawFlat = new ArrayList<>();

        // Root user prompt
        JSONObject root = new JSONObject();
        root.put("message_id", "root1");
        root.put("parent_id", (Object) null);
        root.put("role", "prompter");
        root.put("text", "What is the capital of France?");
        rawFlat.add(root);

        // Branch A assistant reply
        JSONObject branchA = new JSONObject();
        branchA.put("message_id", "b_a");
        branchA.put("parent_id", "root1");
        branchA.put("role", "assistant");
        branchA.put("text", "The capital of France is Paris.");
        rawFlat.add(branchA);

        // Branch B assistant reply
        JSONObject branchB = new JSONObject();
        branchB.put("message_id", "b_b");
        branchB.put("parent_id", "root1");
        branchB.put("role", "assistant");
        branchB.put("text", "Paris is the capital city of France.");
        rawFlat.add(branchB);

        // User follow-up on Branch A
        JSONObject followUpA = new JSONObject();
        followUpA.put("message_id", "f_a");
        followUpA.put("parent_id", "b_a");
        followUpA.put("role", "prompter");
        followUpA.put("text", "What is its population?");
        rawFlat.add(followUpA);

        // Assistant follow-up on Branch A
        JSONObject followUpAnsA = new JSONObject();
        followUpAnsA.put("message_id", "f_ans_a");
        followUpAnsA.put("parent_id", "f_a");
        followUpAnsA.put("role", "assistant");
        followUpAnsA.put("text", "The population of Paris is around 2.1 million residents.");
        rawFlat.add(followUpAnsA);

        List<NormalizedSample> samples = OasstConverter.convertFlatMessages(rawFlat, "OASST1_FLAT_TEST");

        // Expect two independent conversation paths (root -> B, and root -> A -> f_a -> f_ans_a)
        assertEquals(2, samples.size());

        NormalizedSample sample1 = samples.get(0);
        assertEquals(TrainingSampleType.CONVERSATION, sample1.getType());
        assertEquals(4, sample1.getConversationMessages().size());
        assertEquals("user", sample1.getConversationMessages().get(0).getRole());
        assertEquals("assistant", sample1.getConversationMessages().get(1).getRole());
        assertEquals("user", sample1.getConversationMessages().get(2).getRole());
        assertEquals("assistant", sample1.getConversationMessages().get(3).getRole());

        NormalizedSample sample2 = samples.get(1);
        assertEquals(TrainingSampleType.CONVERSATION, sample2.getType());
        assertEquals(2, sample2.getConversationMessages().size());
        assertEquals("user", sample2.getConversationMessages().get(0).getRole());
        assertEquals("assistant", sample2.getConversationMessages().get(1).getRole());
    }

    @Test
    public void testOasstConverterDropsIncompleteUserFinalConversation() {
        JSONObject root = new JSONObject();
        root.put("message_id", "u_root");
        root.put("role", "prompter");
        root.put("text", "Explain gravity briefly.");
        JSONArray replies = new JSONArray();
        JSONObject completeAnswer = new JSONObject();
        completeAnswer.put("message_id", "a1");
        completeAnswer.put("role", "assistant");
        completeAnswer.put("text", "Gravity is the attraction between masses.");
        completeAnswer.put("replies", new JSONArray());
        replies.put(completeAnswer);
        JSONObject answer = new JSONObject();
        answer.put("message_id", "a2");
        answer.put("role", "assistant");
        answer.put("text", "It is described by general relativity.");
        JSONObject followUp = new JSONObject();
        followUp.put("message_id", "u2");
        followUp.put("role", "prompter");
        followUp.put("text", "Can you give an equation?");
        answer.put("replies", new JSONArray().put(followUp));
        replies.put(answer);
        root.put("replies", replies);
        List<NormalizedSample> samples = OasstConverter.convertTreeObject(root, "OASST1_TREE_INCOMPLETE");
        assertEquals("user-final incomplete branch must not become a supervised sample",
                1, samples.size());
        List<NormalizedMessage> msgs = samples.get(0).getConversationMessages();
        assertEquals("assistant", msgs.get(msgs.size() - 1).getRole());
    }

    @Test
    public void testOasstConverterNestedTreeAndUnknownRoleRejection() {
        JSONObject root = new JSONObject();
        root.put("message_id", "root_node");
        root.put("role", "prompter");
        root.put("text", "Hello system");

        JSONArray replies = new JSONArray();

        // Valid assistant reply
        JSONObject validAssistant = new JSONObject();
        validAssistant.put("message_id", "ans_node");
        validAssistant.put("role", "assistant");
        validAssistant.put("text", "Hello user, how can I help?");
        replies.put(validAssistant);

        // Invalid reply with unknown role
        JSONObject unknownRole = new JSONObject();
        unknownRole.put("message_id", "unknown_node");
        unknownRole.put("role", "alien_entity");
        unknownRole.put("text", "Bleep bloop");
        replies.put(unknownRole);

        root.put("replies", replies);

        List<NormalizedSample> samples = OasstConverter.convertTreeObject(root, "OASST1_TREE_TEST");

        // Only valid root->validAssistant path should be converted; unknown role branch is discarded
        assertEquals(1, samples.size());
        NormalizedSample convo = samples.get(0);
        assertEquals(2, convo.getConversationMessages().size());
        assertEquals("user", convo.getConversationMessages().get(0).getRole());
        assertEquals("assistant", convo.getConversationMessages().get(1).getRole());
    }

    @Test
    public void testOasstDatasetSourceReadingGzipJsonl() throws Exception {
        File tempGzFile = File.createTempFile("oasst_ready_trees", ".jsonl.gz");
        tempGzFile.deleteOnExit();

        JSONObject tree1 = new JSONObject();
        tree1.put("message_id", "tree1_root");
        tree1.put("role", "prompter");
        tree1.put("text", "Can you write a poem about evolution?");

        JSONArray replies1 = new JSONArray();
        JSONObject reply1 = new JSONObject();
        reply1.put("message_id", "tree1_ans");
        reply1.put("role", "assistant");
        reply1.put("text", "Code evolves, adapted to survive, algorithms thriving alive.");
        replies1.put(reply1);
        tree1.put("replies", replies1);

        try (GZIPOutputStream gzos = new GZIPOutputStream(new FileOutputStream(tempGzFile))) {
            gzos.write((tree1.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        }

        try (OasstDatasetSource source = new OasstDatasetSource(tempGzFile)) {
            source.initialize();
            assertTrue(source.hasNext());
            NormalizedSample sample = source.next();
            assertNotNull(sample);
            assertEquals(TrainingSampleType.CONVERSATION, sample.getType());
            assertEquals(2, sample.getConversationMessages().size());
            assertEquals("Code evolves, adapted to survive, algorithms thriving alive.", sample.getConversationMessages().get(1).getText());
        }
    }

    @Test
    public void testOpenAssistantAttachedFileRegression() throws Exception {
        // Resolve the repo-relative fixture path regardless of the test working directory.
        File inputFile = new File("forge-input/OpenAssistant/oasst_top1_2023-08-25_train-eng.jsonl");
        File probe = inputFile;
        for (int i = 0; i < 5 && !probe.exists(); i++) {
            probe = new File("..", probe.getPath());
        }
        inputFile = probe;
        assertTrue("Input file must exist", inputFile.exists());

        eu.kalafatic.evolution.forge.data.impl.source.adapters.JSONLAdapter adapter =
            new eu.kalafatic.evolution.forge.data.impl.source.adapters.JSONLAdapter();

        eu.kalafatic.evolution.forge.data.api.source.DatasetItem item =
            new eu.kalafatic.evolution.forge.data.api.source.DatasetItem(true, inputFile.getAbsolutePath(), "JSONL");

        eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext context =
            new eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext(0, null);
        List<NormalizedSample> samples = adapter.convert(item, context);
        assertEquals(4353, samples.size());

        // Check Italian Dobermann conversation
        NormalizedSample dobber = samples.get(0);
        assertEquals(TrainingSampleType.CONVERSATION, dobber.getType());
        assertEquals(2, dobber.getConversationMessages().size());
        assertEquals("user", dobber.getConversationMessages().get(0).getRole());
        assertTrue(dobber.getConversationMessages().get(0).getText().contains("Consigliami 5 nomi"));
        assertEquals("assistant", dobber.getConversationMessages().get(1).getRole());
        assertTrue(dobber.getConversationMessages().get(1).getText().contains("Ecco 5 nomi"));

        // Check Empire State Building multi-turn conversation
        NormalizedSample empire = samples.get(2);
        assertEquals(TrainingSampleType.CONVERSATION, empire.getType());
        assertEquals(4, empire.getConversationMessages().size());
        assertEquals("user", empire.getConversationMessages().get(0).getRole());
        assertTrue(empire.getConversationMessages().get(0).getText().contains("empire state building"));
        assertEquals("assistant", empire.getConversationMessages().get(1).getRole());
        assertEquals("user", empire.getConversationMessages().get(2).getRole());
        assertEquals("assistant", empire.getConversationMessages().get(3).getRole());
        assertEquals("1454 feet", empire.getConversationMessages().get(3).getText());

        // Roundtrip save and reload artifact
        File tempEvodata = File.createTempFile("openassistant_test", ".evodata");
        tempEvodata.deleteOnExit();

        EvoDatasetArtifact artifact = new EvoDatasetArtifact(tempEvodata);
        eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig config =
            new eu.kalafatic.evolution.forge.data.api.source.DatasetSourceConfig("LOCAL", inputFile.getName());
        eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats stats =
            new eu.kalafatic.evolution.forge.data.api.source.DatasetSourceStats();

        artifact.save(samples, config, stats, 0.02);

        EvoDatasetArtifact loaded = EvoDatasetArtifact.load(tempEvodata);
        assertEquals(4266, loaded.getTrainSamples().size());
        assertEquals(87, loaded.getValSamples().size());

        // Verify loaded Italian sample (locate by content: save() shuffles before splitting)
        NormalizedSample loadedDobber = null;
        for (NormalizedSample s : loaded.getTrainSamples()) {
            if (s.getType() == TrainingSampleType.CONVERSATION
                    && s.getConversationMessages() != null
                    && !s.getConversationMessages().isEmpty()
                    && s.getConversationMessages().get(0).getText().contains("Consigliami 5 nomi")) {
                loadedDobber = s;
                break;
            }
        }
        assertNotNull("Dobermann conversation must round-trip", loadedDobber);
        assertEquals(TrainingSampleType.CONVERSATION, loadedDobber.getType());
        assertEquals(2, loadedDobber.getConversationMessages().size());
        assertTrue(loadedDobber.getConversationMessages().get(0).getText().contains("Consigliami 5 nomi"));
    }

    @Test
    public void testJsonlAdapterDetailedCases() throws Exception {
        eu.kalafatic.evolution.forge.data.impl.source.adapters.JSONLAdapter adapter =
            new eu.kalafatic.evolution.forge.data.impl.source.adapters.JSONLAdapter();

        // Case 1: Italian user/assistant conversation
        JSONObject italianJson = new JSONObject("{\"text\":\"<|im_start|>user\\nConsigliami 5 nomi per il mio cucciolo di dobberman<|im_end|>\\n<|im_start|>assistant\\n- Zeus\\n- Apollo<|im_end|>\\n\"}");
        NormalizedSample italianSample = adapter.parseJsonObject(italianJson, "test_source", 1);
        assertNotNull(italianSample);
        assertEquals(TrainingSampleType.CONVERSATION, italianSample.getType());
        assertEquals("user", italianSample.getConversationMessages().get(0).getRole());
        assertEquals("Consigliami 5 nomi per il mio cucciolo di dobberman", italianSample.getConversationMessages().get(0).getText());
        assertEquals("assistant", italianSample.getConversationMessages().get(1).getRole());
        assertEquals("- Zeus\n- Apollo", italianSample.getConversationMessages().get(1).getText());

        // Case 2: Multi-turn conversation with exact role/order
        JSONObject multiTurnJson = new JSONObject("{\"text\":\"<|im_start|>user\\nTurn 1<|im_end|>\\n<|im_start|>assistant\\nReply 1<|im_end|>\\n<|im_start|>user\\nTurn 2<|im_end|>\\n<|im_start|>assistant\\nReply 2<|im_end|>\\n\"}");
        NormalizedSample multiTurnSample = adapter.parseJsonObject(multiTurnJson, "test_source", 2);
        assertNotNull(multiTurnSample);
        assertEquals(4, multiTurnSample.getConversationMessages().size());
        assertEquals("user", multiTurnSample.getConversationMessages().get(0).getRole());
        assertEquals("assistant", multiTurnSample.getConversationMessages().get(1).getRole());
        assertEquals("user", multiTurnSample.getConversationMessages().get(2).getRole());
        assertEquals("assistant", multiTurnSample.getConversationMessages().get(3).getRole());

        // Case 3 & 4: Multiline content and code indentation preservation
        String multilineCode = "def hello():\n    print(\"World\")\n    return True";
        JSONObject codeJson = new JSONObject("{\"text\":\"<|im_start|>user\\nWrite python code<|im_end|>\\n<|im_start|>assistant\\n" + multilineCode.replace("\n", "\\n").replace("\"", "\\\"") + "<|im_end|>\\n\"}");
        NormalizedSample codeSample = adapter.parseJsonObject(codeJson, "test_source", 3);
        assertNotNull(codeSample);
        assertEquals(multilineCode, codeSample.getConversationMessages().get(1).getText());

        // Case 5: Malformed conversation with missing <|im_end|> -> MUST BE REJECTED (null)
        JSONObject missingEndJson = new JSONObject("{\"text\":\"<|im_start|>user\\nHello without end\\n<|im_start|>assistant\\nReply<|im_end|>\\n\"}");
        NormalizedSample missingEndSample = adapter.parseJsonObject(missingEndJson, "test_source", 4);
        assertNull("Malformed conversation missing im_end must be rejected", missingEndSample);

        // Case 6: Malformed header -> MUST BE REJECTED (null)
        JSONObject badHeaderJson = new JSONObject("{\"text\":\"<|im_start|>invalid_role_xyz\\nHello<|im_end|>\\n<|im_start|>assistant\\nReply<|im_end|>\\n\"}");
        NormalizedSample badHeaderSample = adapter.parseJsonObject(badHeaderJson, "test_source", 5);
        assertNull("Malformed conversation with unknown role must be rejected", badHeaderSample);

        // Case 7: Plain text without conversation markers
        JSONObject plainTextJson = new JSONObject("{\"text\":\"This is a plain text passage without markers.\"}");
        NormalizedSample plainTextSample = adapter.parseJsonObject(plainTextJson, "test_source", 6);
        assertNotNull(plainTextSample);
        assertEquals(TrainingSampleType.TEXT, plainTextSample.getType());
        assertEquals("This is a plain text passage without markers.", plainTextSample.getText());

        // Case 8: Valid instruction-response schema
        JSONObject instRespJson = new JSONObject("{\"instruction\":\"What is 2+2?\",\"response\":\"4\"}");
        NormalizedSample instRespSample = adapter.parseJsonObject(instRespJson, "test_source", 7);
        assertNotNull(instRespSample);
        assertEquals(TrainingSampleType.INSTRUCTION, instRespSample.getType());
        assertEquals("What is 2+2?", instRespSample.getInstruction());
        assertEquals("4", instRespSample.getResponse());

        // Case 9: CRLF header handling
        JSONObject crlfJson = new JSONObject("{\"text\":\"<|im_start|>user\\r\\nCRLF prompt<|im_end|>\\r\\n<|im_start|>assistant\\r\\nCRLF reply<|im_end|>\\r\\n\"}");
        NormalizedSample crlfSample = adapter.parseJsonObject(crlfJson, "test_source", 8);
        assertNotNull(crlfSample);
        assertEquals(TrainingSampleType.CONVERSATION, crlfSample.getType());
        assertEquals("CRLF prompt", crlfSample.getConversationMessages().get(0).getText());

        // Case 10: .evodata roundtrip equality test for CONVERSATION
        File tempEvodata = File.createTempFile("jsonl_test_roundtrip", ".evodata");
        tempEvodata.deleteOnExit();

        List<NormalizedSample> roundtripList = new ArrayList<>();
        roundtripList.add(multiTurnSample);

        EvoDatasetArtifact artifact = new EvoDatasetArtifact(tempEvodata);
        artifact.save(roundtripList, null, null, 0.0);

        EvoDatasetArtifact loadedArtifact = EvoDatasetArtifact.load(tempEvodata);
        assertEquals(1, loadedArtifact.getTrainSamples().size());

        NormalizedSample reloadedSample = loadedArtifact.getTrainSamples().get(0);
        assertEquals(TrainingSampleType.CONVERSATION, reloadedSample.getType());
        assertEquals(4, reloadedSample.getConversationMessages().size());
        assertEquals(multiTurnSample.getConversationMessages().get(0).getRole(), reloadedSample.getConversationMessages().get(0).getRole());
        assertEquals(multiTurnSample.getConversationMessages().get(0).getText(), reloadedSample.getConversationMessages().get(0).getText());
        assertEquals(multiTurnSample.getConversationMessages().get(1).getText(), reloadedSample.getConversationMessages().get(1).getText());
    }
}
