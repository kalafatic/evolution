package eu.kalafatic.evolution.controller.adaptation.data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Summary of an adaptation dataset artifact. */
public final class AdaptationDatasetInfo {
    public String path = "";
    public long bytes;
    public int trainRecords;
    public int validationRecords;
    public int invalidRecords;
    public int conversationRecords;
    public int messageCount;
    public int toolCallRecords;
    public String formatVersion = "";
    public String datasetFingerprint = "";
    public String tokenizerType = "";
    public int tokenizerVocabSize;
    public boolean chatTemplateAvailable;
    public JSONObject adaptationMetadata = new JSONObject();
    public final Map<String, Integer> sampleTypes = new LinkedHashMap<>();
    public final List<String> warnings = new ArrayList<>();

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("path", path);
        o.put("bytes", bytes);
        o.put("trainRecords", trainRecords);
        o.put("validationRecords", validationRecords);
        o.put("invalidRecords", invalidRecords);
        o.put("conversationRecords", conversationRecords);
        o.put("messageCount", messageCount);
        o.put("toolCallRecords", toolCallRecords);
        o.put("formatVersion", formatVersion);
        o.put("datasetFingerprint", datasetFingerprint);
        o.put("tokenizerType", tokenizerType);
        o.put("tokenizerVocabSize", tokenizerVocabSize);
        o.put("chatTemplateAvailable", chatTemplateAvailable);
        o.put("adaptationMetadata", adaptationMetadata);
        o.put("sampleTypes", new JSONObject(sampleTypes));
        o.put("warnings", new JSONArray(warnings));
        return o;
    }
}
