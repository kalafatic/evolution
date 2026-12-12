package eu.kalafatic.evolution.controller.adaptation.data;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.json.JSONArray;
import org.json.JSONObject;

import eu.kalafatic.evolution.forge.data.api.NormalizedMessage;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;

/**
 * Bounded, role-preserving reader for the canonical .evodata archive.
 *
 * <p>The existing scratch streaming readers intentionally preserve their legacy behavior;
 * this reader is the adaptation path. It parses messages, tool-call metadata and
 * provenance so SFT can use the model's actual chat template.</p>
 */
public final class AdaptationDatasetReader {

    public AdaptationDatasetInfo inspect(File evodata) throws Exception {
        AdaptationDatasetInfo info = new AdaptationDatasetInfo();
        if (evodata == null || !evodata.isFile()) {
            info.warnings.add("Dataset artifact does not exist.");
            return info;
        }
        info.path = evodata.getAbsolutePath();
        info.bytes = evodata.length();
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(evodata), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = baseName(entry.getName());
                if ("metadata.json".equals(name)) {
                    JSONObject meta = new JSONObject(new String(zis.readAllBytes(), StandardCharsets.UTF_8));
                    info.formatVersion = meta.optString("formatVersion", "");
                    JSONObject files = meta.optJSONObject("files");
                    if (files != null) {
                        String train = files.optJSONObject("data.jsonl") != null
                                ? files.optJSONObject("data.jsonl").optString("sha256", "") : "";
                        String val = files.optJSONObject("val_data.jsonl") != null
                                ? files.optJSONObject("val_data.jsonl").optString("sha256", "") : "";
                        if (!train.isEmpty()) {
                            try {
                                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                                md.update((train + "|" + val).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                StringBuilder hex = new StringBuilder();
                                for (byte b : md.digest()) hex.append(String.format("%02x", b));
                                info.datasetFingerprint = "sha256:" + hex;
                            } catch (Exception ignored) {}
                        }
                    }
                    info.adaptationMetadata = meta.optJSONObject("adaptation") != null
                            ? meta.optJSONObject("adaptation") : new JSONObject();
                    JSONObject tok = meta.optJSONObject("tokenizer");
                    if (tok != null) {
                        info.tokenizerType = tok.optString("type", "");
                        info.tokenizerVocabSize = tok.optInt("vocabSize", 0);
                    }
                    JSONObject at = info.adaptationMetadata.optJSONObject("tokenizer");
                    if (at != null) {
                        info.tokenizerType = at.optString("type", info.tokenizerType);
                        info.tokenizerVocabSize = at.optInt("vocabSize", info.tokenizerVocabSize);
                        info.chatTemplateAvailable = at.optBoolean("chatTemplatePresent", false);
                    }
                } else if ("data.jsonl".equals(name) || "val_data.jsonl".equals(name)) {
                    boolean val = "val_data.jsonl".equals(name);
                    readEntries(zis, info, val, Integer.MAX_VALUE, null);
                }
                zis.closeEntry();
            }
        }
        return info;
    }

    /** Returns up to max records, preserving roles and tool-call metadata. */
    public List<NormalizedSample> preview(File evodata, int max) throws Exception {
        List<NormalizedSample> out = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(evodata), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = baseName(entry.getName());
                if ("data.jsonl".equals(name) || "val_data.jsonl".equals(name)) {
                    readEntries(zis, null, false, max, out);
                }
                zis.closeEntry();
                if (out.size() >= max) break;
            }
        }
        return out;
    }

    private void readEntries(ZipInputStream zis, AdaptationDatasetInfo info, boolean validation,
                             int max, List<NormalizedSample> out) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(zis, StandardCharsets.UTF_8));
        String line;
        int accepted = 0;
        while ((line = r.readLine()) != null) {
            if (line.trim().isEmpty()) continue;
            if (out != null && out.size() >= max) break;
            try {
                NormalizedSample sample = parseLine(line, "evodata");
                if (sample == null) {
                    if (info != null) info.invalidRecords++;
                    continue;
                }
                accepted++;
                if (info != null) {
                    if (validation) info.validationRecords++; else info.trainRecords++;
                    if (sample.getConversationMessages() != null && !sample.getConversationMessages().isEmpty()) {
                        info.conversationRecords++;
                        info.messageCount += sample.getConversationMessages().size();
                    }
                    if (sample.getMetadata().get("toolCalls") != null) info.toolCallRecords++;
                    info.sampleTypes.merge(sample.getType() != null ? sample.getType().name() : "TEXT", 1, Integer::sum);
                }
                if (out != null) out.add(sample);
            } catch (Exception ex) {
                if (info != null) info.invalidRecords++;
            }
            if (info != null && info.trainRecords + info.validationRecords >= max) break;
        }
    }

    public static NormalizedSample parseLine(String line, String sourceName) {
        JSONObject json = new JSONObject(line.trim());
        NormalizedSample sample = new NormalizedSample();
        if (json.has("id") && !json.isNull("id")) sample.setId(json.optString("id"));
        String typeStr = json.optString("type", json.optString("sampleType", "TEXT"));
        sample.setType(mapType(typeStr));

        String inst = json.has("instruction") && !json.isNull("instruction") ? json.optString("instruction")
                : (json.has("prompt") && !json.isNull("prompt") ? json.optString("prompt") : null);
        String resp = json.has("response") && !json.isNull("response") ? json.optString("response") : null;
        if (inst != null || resp != null) {
            sample.setInstruction(inst);
            sample.setResponse(resp);
        } else {
            sample.setText(json.optString("text", ""));
        }
        if (json.has("conversationId") && !json.isNull("conversationId")) {
            sample.setConversationId(json.optString("conversationId"));
        }
        JSONArray msgArray = json.optJSONArray("messages");
        if (msgArray == null) msgArray = json.optJSONArray("conversationMessages");
        if (msgArray != null && msgArray.length() > 0) {
            List<NormalizedMessage> msgs = new ArrayList<>();
            int toolCalls = 0;
            for (int i = 0; i < msgArray.length(); i++) {
                JSONObject m = msgArray.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", m.optString("from", "user"));
                String text = m.optString("text", m.optString("content", m.optString("value", "")));
                String mid = m.has("messageId") && !m.isNull("messageId") ? m.optString("messageId") : null;
                String pid = m.has("parentMessageId") && !m.isNull("parentMessageId") ? m.optString("parentMessageId") : null;
                NormalizedMessage nm = new NormalizedMessage(role, text, mid, pid);
                if (m.has("name") && !m.isNull("name")) nm.setName(m.optString("name"));
                if (m.has("tool_call_id") && !m.isNull("tool_call_id")) nm.setToolCallId(m.optString("tool_call_id"));
                if (m.has("tool_calls") && !m.isNull("tool_calls")) nm.setToolCallsJson(m.opt("tool_calls").toString());
                msgs.add(nm);
                if (m.has("tool_calls") || m.has("toolCalls")) toolCalls++;
            }
            if (!msgs.isEmpty()) {
                sample.setConversationMessages(msgs);
                if (toolCalls > 0) sample.getMetadata().put("toolCalls", toolCalls);
                // If the archive has a flattened text field, keep it as fallback but do
                // not let it shadow the structured messages.
                if (sample.getText() == null || sample.getText().isBlank()) {
                    sample.setText(sample.toFullText());
                }
            }
        }
        if (json.has("tool_calls")) sample.getMetadata().put("toolCalls", json.opt("tool_calls"));
        sample.setSource(json.optString("source", sourceName));
        sample.setQualityScore(json.optDouble("qualityScore", 1.0));
        sample.setTokenCount(json.optInt("tokenCount", 0));
        sample.setHash(json.optString("hash", null));
        if (json.has("language")) sample.setLanguage(json.optString("language", "en"));
        if (json.has("category")) sample.setCategory(json.optString("category", ""));
        JSONObject meta = json.optJSONObject("metadata");
        if (meta != null) {
            for (Object k : meta.keySet()) sample.getMetadata().put(String.valueOf(k), meta.opt(String.valueOf(k)));
        }
        sample.recalculateCountsAndHash();
        return sample;
    }

    private static TrainingSampleType mapType(String raw) {
        if (raw == null) return TrainingSampleType.TEXT;
        String t = raw.trim().toUpperCase(java.util.Locale.ROOT);
        switch (t) {
            case "CAUSAL_TEXT": return TrainingSampleType.TEXT;
            case "SOURCE_CODE": return TrainingSampleType.CODE;
            case "CHAT_CONVERSATION": return TrainingSampleType.CONVERSATION;
            case "INSTRUCTION_RESPONSE": return TrainingSampleType.INSTRUCTION;
            case "QUESTION_ANSWER": return TrainingSampleType.QA;
            case "TOOL_INTERACTION": return TrainingSampleType.CONVERSATION;
            default: return TrainingSampleType.fromString(t);
        }
    }

    private static String baseName(String path) {
        if (path == null) return "";
        int i = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return i >= 0 ? path.substring(i + 1) : path;
    }
}
