package eu.kalafatic.evolution.controller.adaptation.detect;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Identity of the tokenizer that is authoritative for a pretrained model. */
public final class TokenizerIdentity {
    public String family = "";
    public String modelId = "";
    public String revision = "";
    public String type = "";
    public int vocabSize;
    public boolean chatTemplatePresent;
    public String chatTemplateHash = "";
    public String tokenizerHash = "";
    public final List<String> specialTokens = new ArrayList<>();

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        o.put("family", family);
        o.put("modelId", modelId);
        o.put("revision", revision);
        o.put("type", type);
        o.put("vocabSize", vocabSize);
        o.put("chatTemplatePresent", chatTemplatePresent);
        o.put("chatTemplateHash", chatTemplateHash);
        o.put("tokenizerHash", tokenizerHash);
        o.put("specialTokens", new JSONArray(specialTokens));
        return o;
    }

    public static TokenizerIdentity fromJson(JSONObject o) {
        TokenizerIdentity t = new TokenizerIdentity();
        if (o == null) return t;
        t.family = o.optString("family", "");
        t.modelId = o.optString("modelId", "");
        t.revision = o.optString("revision", "");
        t.type = o.optString("type", "");
        t.vocabSize = o.optInt("vocabSize", 0);
        t.chatTemplatePresent = o.optBoolean("chatTemplatePresent", false);
        t.chatTemplateHash = o.optString("chatTemplateHash", "");
        t.tokenizerHash = o.optString("tokenizerHash", "");
        JSONArray arr = o.optJSONArray("specialTokens");
        if (arr != null) for (int i = 0; i < arr.length(); i++) t.specialTokens.add(arr.optString(i));
        return t;
    }
}
