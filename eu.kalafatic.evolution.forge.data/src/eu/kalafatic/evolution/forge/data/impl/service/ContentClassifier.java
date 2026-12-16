package eu.kalafatic.evolution.forge.data.impl.service;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.TrainingSampleType;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic, metadata-driven content classification used for dataset diagnostics and
 * qualification. It does not discard data: classification is recorded as metadata and in
 * distribution diagnostics so downstream consumers can evaluate suitability without
 * destroying valid technical, structured, code or conversational training material.
 */
public final class ContentClassifier {

    private ContentClassifier() {}

    public static final String METADATA_KEY = "contentClass";
    public static final String CONFIDENCE_KEY = "contentClassConfidence";
    public static final String REASONS_KEY = "contentClassReasons";

    public static final String NATURAL_LANGUAGE_PROSE = "NATURAL_LANGUAGE_PROSE";
    public static final String TECHNICAL_DOCUMENTATION = "TECHNICAL_DOCUMENTATION";
    public static final String SOURCE_CODE = "SOURCE_CODE";
    public static final String CONFIGURATION = "CONFIGURATION";
    public static final String STRUCTURED_TABLE = "STRUCTURED_TABLE";
    public static final String CONVERSATION = "CONVERSATION";
    public static final String METADATA_ONLY = "METADATA_ONLY";
    public static final String NON_LINGUISTIC_BINARY = "NON_LINGUISTIC_BINARY";
    public static final String UNKNOWN = "UNKNOWN";

    public static final class Result {
        public final String contentClass;
        public final double confidence;
        public final List<String> reasons;

        Result(String contentClass, double confidence, List<String> reasons) {
            this.contentClass = contentClass;
            this.confidence = confidence;
            this.reasons = reasons;
        }
    }

    public static Result classify(NormalizedSample sample) {
        List<String> reasons = new ArrayList<>();
        if (sample == null) return new Result(METADATA_ONLY, 0.0, List.of("null sample"));
        String text = sample.toFullText();
        if (text == null) text = "";
        String trimmed = text.trim();
        Map<String, Object> meta = sample.getMetadata();
        String format = meta.get("sourceFormat") != null
                ? String.valueOf(meta.get("sourceFormat")).toLowerCase(Locale.ROOT) : "";
        String structure = meta.get("structure") != null ? String.valueOf(meta.get("structure")) : "";

        if (trimmed.isEmpty()) {
            return new Result(METADATA_ONLY, 1.0, List.of("empty content"));
        }

        if (looksLikeDialogue(trimmed)) {
            reasons.add("dialogue transcript structure (User/Bot/Assistant/Human turns)");
            return new Result(CONVERSATION, 0.9, reasons);
        }

        // Non-linguistic / binary contamination checks first.
        int control = 0, replacement = 0, letters = 0, digits = 0, spaces = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '\uFFFD') replacement++;
            else if (Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t') control++;
            else if (Character.isLetter(c)) letters++;
            else if (Character.isDigit(c)) digits++;
            else if (Character.isWhitespace(c)) spaces++;
        }
        if (replacement * 100 > trimmed.length() * 2 || control * 100 > trimmed.length() * 2) {
            reasons.add("replacement/control character contamination");
            return new Result(NON_LINGUISTIC_BINARY, 0.9, reasons);
        }

        // Conversations and structured types.
        if (sample.getType() == TrainingSampleType.CONVERSATION || sample.getType() == TrainingSampleType.CHAT
                || ((sample.getConversationMessages() != null && !sample.getConversationMessages().isEmpty())
                    || (sample.getMessages() != null && !sample.getMessages().isEmpty()))) {
            reasons.add("conversation/chat structure");
            return new Result(CONVERSATION, 1.0, reasons);
        }
        if (format.equals("csv") || format.equals("tsv")
                || meta.containsKey("columns") || structure.contains("tableRows") || looksLikePipeTable(trimmed)) {
            reasons.add("tabular/column metadata or pipe-table layout");
            return new Result(STRUCTURED_TABLE, 0.9, reasons);
        }
        if (format.equals("yaml") || format.equals("yml") || format.equals("toml")
                || format.equals("ini") || format.equals("properties") || format.equals("conf")
                || meta.containsKey("structure") && structure.contains("keys")) {
            reasons.add("configuration format/metadata");
            return new Result(CONFIGURATION, 0.95, reasons);
        }
        if (sample.getType() == TrainingSampleType.CODE || isCodeByFormatOrSource(format, sample.getSource(), meta)) {
            reasons.add("code type/format/source");
            return new Result(SOURCE_CODE, 0.95, reasons);
        }
        if (format.equals("html") || format.equals("xml") || format.equals("markdown")
                || format.equals("md") || format.equals("rtf") || format.equals("docx")
                || format.equals("pptx") || format.equals("xlsx") || format.equals("odt")
                || format.equals("ods") || format.equals("odp") || format.equals("epub")
                || format.equals("pdf")) {
            // Structured document formats can still be prose-heavy; preserve format evidence.
            if (isMostlyProse(trimmed, letters, digits, spaces)) {
                reasons.add(format + " document with prose-dominant content");
                return new Result(TECHNICAL_DOCUMENTATION, 0.75, reasons);
            }
            reasons.add(format + " structured document");
            return new Result(TECHNICAL_DOCUMENTATION, 0.9, reasons);
        }

        // Heuristic checks on plain/JSON/unknown text.
        String lower = trimmed.toLowerCase(Locale.ROOT);
        int lines = 1;
        int configLines = 0;
        int codeLines = 0;
        for (int i = 0; i < trimmed.length(); i++) if (trimmed.charAt(i) == '\n') lines++;
        String[] lineArr = trimmed.split("\\r?\\n", 2000);
        for (String rawLine : lineArr) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            if (line.matches("^[A-Za-z0-9_.-]+\\s*[:=]\\s*.+$") || line.startsWith("#") || line.startsWith("[")
                    || line.contains("=") && !line.endsWith(";")) configLines++;
            if (line.matches(".*(\\bclass\\b|\\bdef\\b|\\bfunction\\b|\\breturn\\b|\\bimport\\b|\\bpublic\\b|\\bprivate\\b|\\bconst\\b|\\bvar\\b|\\blet\\b|[{};]).*")
                    || line.startsWith("//") || line.startsWith("/*") || line.startsWith("*")) codeLines++;
        }
        if (codeLines * 10 >= lines * 4 || (lower.contains("function ") && lower.contains("{") && lower.contains("}"))) {
            reasons.add("code syntax density");
            return new Result(SOURCE_CODE, 0.85, reasons);
        }
        if (configLines * 10 >= lines * 6 && lines >= 2) {
            reasons.add("key/value configuration lines");
            return new Result(CONFIGURATION, 0.8, reasons);
        }
        if (looksLikeMetadataOnly(trimmed, meta, letters, digits)) {
            reasons.add("metadata-only/short structured content");
            return new Result(METADATA_ONLY, 0.65, reasons);
        }
        if (isMostlyProse(trimmed, letters, digits, spaces)) {
            if (looksLikeTechnicalDocumentation(trimmed.toLowerCase(Locale.ROOT), lines)) {
                reasons.add("technical/documentation markers");
                return new Result(TECHNICAL_DOCUMENTATION, 0.7, reasons);
            }
            reasons.add("natural-language prose character/sentence pattern");
            return new Result(NATURAL_LANGUAGE_PROSE, 0.85, reasons);
        }
        reasons.add("insufficient unambiguous markers");
        return new Result(UNKNOWN, 0.4, reasons);
    }

    private static boolean isCodeByFormatOrSource(String format, String source, Map<String, Object> meta) {
        if (format.equals("java") || format.equals("py") || format.equals("python") || format.equals("js")
                || format.equals("ts") || format.equals("c") || format.equals("cpp") || format.equals("cs")
                || format.equals("go") || format.equals("rs") || format.equals("rb") || format.equals("sh")
                || format.equals("sql")) return true;
        String s = (source != null ? source : "").toLowerCase(Locale.ROOT);
        return s.endsWith(".java") || s.endsWith(".py") || s.endsWith(".js") || s.endsWith(".ts")
                || s.endsWith(".c") || s.endsWith(".cpp") || s.endsWith(".cs") || s.endsWith(".go")
                || s.endsWith(".rs") || s.endsWith(".sql");
    }

    private static boolean looksLikePipeTable(String text) {
        String[] lines = text.split("\\r?\\n", 5);
        int pipeLines = 0;
        for (String l : lines) {
            String t = l.trim();
            if (t.startsWith("|") && t.endsWith("|") && t.contains(" | ")) pipeLines++;
        }
        return pipeLines >= 2;
    }

    private static boolean looksLikeDialogue(String text) {
        String[] lines = text.split("\\r?\\n", 12);
        int turns = 0;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.matches("(?i)^(user|bot|assistant|human|system|ai|question|answer)\\s*[:>].+")) turns++;
        }
        if (turns >= 2) return true;
        if (turns >= 1 && lines.length <= 6 && text.length() < 300) return true;
        return false;
    }

    private static boolean looksLikeMetadataOnly(String text, Map<String, Object> meta, int letters, int digits) {
        int nonMeta = text.replaceAll("\\s+", "").length();
        if (nonMeta == 0) return true;
        int punctuation = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isLetterOrDigit(c) && !Character.isWhitespace(c)) punctuation++;
        }
        // Structured/JSON/metadata-shaped short content only: prose fragments such as
        // short conversational turns must not be misclassified as metadata.
        boolean structuredShape = punctuation >= Math.max(3, nonMeta / 3)
                || text.trim().startsWith("{") || text.trim().startsWith("[")
                || text.trim().startsWith("<");
        if (nonMeta <= 24 && (letters + digits) >= 4
                && (meta.containsKey("sourceFormat") || meta.containsKey("canonicalSchema"))
                && structuredShape) return true;
        // Mostly JSON punctuation/key prefixes with almost no natural text.
        return punctuation > Math.max(8, text.length() / 2) && letters < 20;
    }

    private static boolean isMostlyProse(String text, int letters, int digits, int spaces) {
        int nonWs = text.length() - spaces;
        if (nonWs <= 0) return false;
        double letterRatio = (double) letters / nonWs;
        if (letterRatio < 0.65) return false;
        int sentenceMarks = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == ':' || c == ',' || c == ';') sentenceMarks++;
        }
        int words = letters / 4 + 1;
        return words >= 8 && (sentenceMarks > 0 || nonWs >= 80);
    }

    private static boolean looksLikeTechnicalDocumentation(String lower, int lines) {
        if (lower.contains("```") || lower.contains("## ") || lower.contains("# ")
                || lower.contains("api") || lower.contains("function") || lower.contains("endpoint")
                || lower.contains("parameter") || lower.contains("configuration")) return true;
        return lines > 5;
    }

    public static void annotate(NormalizedSample sample) {
        if (sample == null) return;
        Result r = classify(sample);
        sample.getMetadata().put(METADATA_KEY, r.contentClass);
        sample.getMetadata().put(CONFIDENCE_KEY, r.confidence);
        sample.getMetadata().put(REASONS_KEY, r.reasons);
    }
}
