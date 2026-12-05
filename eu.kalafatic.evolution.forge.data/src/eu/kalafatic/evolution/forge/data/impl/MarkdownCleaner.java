package eu.kalafatic.evolution.forge.data.impl;

public class MarkdownCleaner {
    public String clean(String corpus) {
        if (corpus == null) return "";
        
        // Remove HTML comments
        String cleaned = corpus.replaceAll("(?s)<!--.*?-->", "");
        
        // Remove repeated empty lines
        cleaned = cleaned.replaceAll("(?m)^\\s*$\\n{2,}", "\n\n");
        
        // Remove duplicate spaces (but preserve leading indentation for lists/code)
        cleaned = cleaned.replaceAll("([^\\S\\n])\\s+", "$1");

        // Strip control characters (C0/C1 and DEL) that survived the source data.
        // The OASST-derived corpus contains literal control characters (e.g. U+0006);
        // if left in place they become single-code-point vocabulary tokens that the
        // tokenizer must then spend capacity on and the model can later emit. Common
        // structural whitespace (\\n, \\r, \\t) is preserved.
        cleaned = stripControlCharacters(cleaned);
        
        return cleaned.trim();
    }

    /**
     * Removes C0 controls (except {@code \n}, {@code \r}, {@code \t}), C1 controls, DEL
     * and unpaired UTF-16 surrogates from the input. Valid surrogate pairs are preserved
     * so supplementary-plane characters (emoji, CJK extension, …) are never split into
     * replacement characters.
     */
    static String stripControlCharacters(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t') {
                sb.append(c);
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                    sb.append(c).append(s.charAt(i + 1));
                    i++;
                }
                // else: drop the unpaired surrogate
            } else if (Character.isLowSurrogate(c)) {
                // drop unpaired low surrogate
            } else if (Character.isISOControl(c)) {
                // drop C0 control and C1 control / DEL characters
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
