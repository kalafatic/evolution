package eu.kalafatic.evolution.forge.data.impl.pipeline;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.processor.DataNormalizer;

/**
 * Preprocessing and cleaning stage for NormalizedSample records.
 */
public class DataCleaner implements DataNormalizer {

    private boolean normalizeWhitespace = true;
    private boolean stripHtml = true;
    private int minCharLength = 10;
    /** 0 or negative means no arbitrary maximum length rejection. */
    private int maxCharLength = 0;

    public DataCleaner() {}

    public DataCleaner(boolean normalizeWhitespace, boolean stripHtml, int minCharLength, int maxCharLength) {
        this.normalizeWhitespace = normalizeWhitespace;
        this.stripHtml = stripHtml;
        this.minCharLength = minCharLength;
        this.maxCharLength = maxCharLength;
    }

    @Override
    public NormalizedSample normalize(NormalizedSample sample) {
        return clean(sample);
    }

    public NormalizedSample clean(NormalizedSample sample) {
        if (sample == null) return null;

        boolean isCode = sample.getType() == eu.kalafatic.evolution.forge.data.api.TrainingSampleType.CODE;
        if (!isCode && sample.getCategory() != null) {
            String cat = sample.getCategory().toLowerCase();
            if (cat.contains("code") || cat.contains("java") || cat.contains("prog") || cat.contains("repo") || cat.contains("source")) {
                isCode = true;
            }
        }
        if (!isCode && sample.getSource() != null) {
            String src = sample.getSource().toLowerCase();
            if (src.contains("code") || src.contains("java") || src.endsWith(".java") || src.endsWith(".py") || src.endsWith(".cpp") || src.endsWith(".cs") || src.endsWith(".js") || src.endsWith(".ts")) {
                isCode = true;
            }
        }
        if (!isCode && sample.getLanguage() != null) {
            String lang = sample.getLanguage().toLowerCase();
            if (lang.equals("java") || lang.equals("python") || lang.equals("cpp") || lang.equals("c") || lang.equals("cs") || lang.equals("js") || lang.equals("ts") || lang.equals("go") || lang.equals("rust") || lang.equals("sql")) {
                isCode = true;
            }
        }

        if (sample.getInstruction() != null) {
            sample.setInstruction(cleanString(sample.getInstruction(), false));
        }
        if (sample.getResponse() != null) {
            sample.setResponse(cleanString(sample.getResponse(), false));
        }
        if (sample.getConversationMessages() != null && !sample.getConversationMessages().isEmpty()) {
            for (var msg : sample.getConversationMessages()) {
                if (msg != null && msg.getText() != null) {
                    msg.setText(cleanString(msg.getText(), false));
                }
            }
        }
        if (sample.getMessages() != null && !sample.getMessages().isEmpty()) {
            for (var msg : sample.getMessages()) {
                if (msg != null && msg.getContent() != null) {
                    msg.setContent(cleanString(msg.getContent(), false));
                }
            }
        }
        if (sample.getText() != null) {
            sample.setText(cleanString(sample.getText(), isCode));
        }

        String rawText = sample.toFullText();
        if (rawText == null || rawText.trim().isEmpty()) {
            return null;
        }

        // 4. Length checks (allow short meaningful code statements like "int x = 1;")
        int effMinLength = isCode ? Math.min(3, minCharLength) : minCharLength;
        if (rawText.length() < effMinLength || (maxCharLength > 0 && rawText.length() > maxCharLength)) {
            return null;
        }

        sample.recalculateCountsAndHash();
        return sample;
    }

    private String cleanString(String input, boolean isCode) {
        if (input == null) return null;
        String text = input;

        // 1. Strip non-printable ASCII control characters (preserve \uFFFD so QualityScorer can detect corruption)
        text = text.replaceAll("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]", "");

        // 2. Whitespace normalization
        if (normalizeWhitespace) {
            text = text.replace("\r\n", "\n").replace("\r", "\n");
            // Collapse excessive blank lines
            text = text.replaceAll("\n{3,}", "\n\n").trim();
        }

        // 3. HTML stripping if configured (suppressed for CODE samples to preserve Java generics <T>, XML, JSX).
        //    Useful markup examples in prose (backticks, escaped tags or explicitly described as
        //    examples/snippets) are preserved rather than destroyed.
        String lower = text.toLowerCase(java.util.Locale.ROOT);
        boolean markupExample = text.indexOf('`') >= 0 || text.contains("&lt;")
                || lower.contains("example") || lower.contains("snippet") || lower.contains("sample html");
        if (stripHtml && !isCode && !markupExample
                && (text.contains("<html") || text.contains("<div") || text.contains("<p>") || text.contains("<body") || text.contains("<!DOCTYPE"))) {
            text = text.replaceAll("(?is)<(script|style)[^>]*>.*?</\\1>", " ");
            text = text.replaceAll("<[^>]*>", " ");
            text = text.replaceAll("\\s+", " ").trim();
        }

        return text;
    }

    public boolean isNormalizeWhitespace() { return normalizeWhitespace; }
    public void setNormalizeWhitespace(boolean normalizeWhitespace) { this.normalizeWhitespace = normalizeWhitespace; }

    public boolean isStripHtml() { return stripHtml; }
    public void setStripHtml(boolean stripHtml) { this.stripHtml = stripHtml; }

    public int getMinCharLength() { return minCharLength; }
    public void setMinCharLength(int minCharLength) { this.minCharLength = minCharLength; }

    public int getMaxCharLength() { return maxCharLength; }
    public void setMaxCharLength(int maxCharLength) { this.maxCharLength = maxCharLength; }
}
