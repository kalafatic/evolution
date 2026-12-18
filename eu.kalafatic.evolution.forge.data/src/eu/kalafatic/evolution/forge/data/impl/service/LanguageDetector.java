package eu.kalafatic.evolution.forge.data.impl.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic language identification independent of script detection. Returns a language
 * code with confidence, an explicit {@link #UNKNOWN} state and mixed-language diagnostics.
 *
 * <p>Script detection classifies writing systems (Latin, Cyrillic, Arabic, Han, Kana, Hangul,
 * ...). Language identification then uses script evidence plus function-word and diacritic
 * evidence for Latin-script languages (en, de, fr, es, cs, sk, pl) and Cyrillic
 * disambiguation (ru/uk). Insufficient evidence yields UNKNOWN rather than a forced guess.
 * This is a transparent deterministic heuristic, not a statistical language model.</p>
 */
public final class LanguageDetector {

    private LanguageDetector() {}

    public static final String UNKNOWN = "unknown";

    public static final class Result {
        public final String language;
        public final double confidence;
        public final boolean mixed;
        public final String script;
        public final List<String> alternatives;

        Result(String language, double confidence, boolean mixed, String script, List<String> alternatives) {
            this.language = language;
            this.confidence = confidence;
            this.mixed = mixed;
            this.script = script;
            this.alternatives = alternatives;
        }

        @Override
        public String toString() {
            return "language=" + language + " confidence=" + String.format(Locale.ROOT, "%.2f", confidence)
                    + " script=" + script + (mixed ? " mixed=" + alternatives : "");
        }
    }

    private static final Map<String, Set<String>> STOPWORDS = new HashMap<>();
    static {
        STOPWORDS.put("en", new HashSet<>(Arrays.asList(
                "the", "and", "of", "to", "in", "is", "that", "it", "for", "on", "with", "as",
                "was", "are", "this", "be", "by", "from", "or", "an", "not", "have", "has", "you", "we",
                "they", "their", "there", "which", "will", "would", "could", "should", "can", "at", "he",
                "she", "his", "her", "but", "if", "when", "what", "who", "how", "also", "into", "than",
                "then", "these", "those", "such", "about", "more", "some", "any", "all", "each", "been")));
        STOPWORDS.put("de", new HashSet<>(Arrays.asList(
                "der", "die", "das", "und", "ist", "nicht", "ein", "eine", "mit", "für", "auf",
                "von", "zu", "den", "dem", "des", "sich", "auch", "werden", "wird", "im", "einem",
                "einer", "einen", "als", "aber", "bei", "aus", "nach", "über", "unter", "durch", "nur",
                "noch", "schon", "sehr", "kann", "muss", "soll", "haben", "hat", "sind", "war", "waren",
                "diese", "dieser", "dieses", "wenn", "dass", "wie", "wir", "sie", "ich", "es", "man")));
        STOPWORDS.put("fr", new HashSet<>(Arrays.asList(
                "le", "la", "les", "de", "des", "du", "et", "est", "un", "une", "dans", "que",
                "qui", "pour", "pas", "sur", "avec", "sont", "au", "aux", "par", "plus",
                "ce", "cette", "ces", "il", "elle", "ils", "elles", "nous", "vous", "je", "tu",
                "mais", "ou", "où", "donc", "ni", "car", "comme", "tout", "tous", "toute", "être",
                "avoir", "fait", "faites", "peut", "doit", "sera", "était", "aussi", "très", "entre")));
        STOPWORDS.put("es", new HashSet<>(Arrays.asList(
                "el", "la", "los", "las", "de", "del", "que", "y", "en", "un", "una", "es",
                "por", "con", "para", "se", "su", "sus", "al", "lo", "como", "más", "pero",
                "este", "esta", "estos", "estas", "ese", "esa", "son", "fue", "ser", "está",
                "también", "cuando", "donde", "quien", "todo", "todos", "tiene", "puede", "debe",
                "entre", "sin", "sobre", "hasta", "desde", "muy", "nos", "le", "les")));
        STOPWORDS.put("cs", new HashSet<>(Arrays.asList(
                "a", "je", "se", "na", "v", "to", "že", "z", "do", "pro", "s", "jsou", "jsem",
                "není", "který", "která", "které", "kteří", "ale", "jako", "při", "od", "po", "tak",
                "také", "nebo", "protože", "když", "bylo", "být", "bude", "může", "musí", "velmi",
                "mezi", "bez", "nad", "pod", "před", "za", "přes", "podle", "jeho", "její", "jejich",
                "tento", "tato", "toto", "pouze", "již", "ještě", "však", "všechny", "každý", "této", "tomto", "také", "jsme", "byl", "byla", "byli", "mají", "má", "můžeme")));
        STOPWORDS.put("sk", new HashSet<>(Arrays.asList(
                "a", "je", "sa", "na", "v", "to", "že", "z", "do", "pre", "s", "sú", "som",
                "nie", "ktorý", "ktorá", "ktoré", "ktorí", "ale", "ako", "pri", "od", "po", "tak",
                "tiež", "alebo", "keby", "keď", "bolo", "byť", "bude", "môže", "musí", "veľmi",
                "medzi", "bez", "nad", "pod", "pred", "za", "cez", "podľa", "jeho", "jej", "ich",
                "tento", "táto", "toto", "iba", "už", "ešte", "však", "všetky", "každý", "tejto", "tomto", "sme", "bol", "bola", "boli", "majú", "má", "môžeme", "si", "by")));
        STOPWORDS.put("pl", new HashSet<>(Arrays.asList(
                "i", "w", "na", "z", "to", "jest", "nie", "się", "że", "do", "dla", "jako",
                "oraz", "przez", "od", "po", "tak", "są", "który", "która", "które", "którzy",
                "ale", "lub", "gdy", "kiedy", "było", "być", "będzie", "może", "musi", "bardzo",
                "między", "bez", "nad", "pod", "przed", "za", "przez", "według", "jego", "jej",
                "ich", "ten", "ta", "to", "tylko", "już", "jeszcze", "jednak", "wszystkie", "każdy",
                "tym", "tej", "tego", "jesteśmy", "był", "była", "byli", "mają", "ma", "możemy", "przy")));
    }

    private static final Map<String, String[]> WORD_LANGS = new HashMap<>();
    static {
        for (Map.Entry<String, Set<String>> e : STOPWORDS.entrySet()) {
            for (String w : e.getValue()) {
                WORD_LANGS.merge(w, new String[]{e.getKey()}, (a, b) -> {
                    String[] n = Arrays.copyOf(a, a.length + b.length);
                    System.arraycopy(b, 0, n, a.length, b.length);
                    return n;
                });
            }
        }
    }

    private static final Set<String> UK_WORDS = new HashSet<>(Arrays.asList(
            "що", "це", "як", "для", "та", "не", "на", "з", "і", "його", "вона", "вони", "буде",
            "може", "але", "або", "також", "коли", "де", "який", "яка", "яке", "які", "ми", "ви",
            "є", "було", "була", "були", "тільки", "вже", "ще", "дуже", "між", "без", "над", "під",
            "перед", "за", "через", "за", "цього", "ця", "цей", "ці", "свої", "його", "її", "їх"));
    private static final Set<String> RU_WORDS = new HashSet<>(Arrays.asList(
            "что", "это", "как", "для", "и", "не", "на", "с", "его", "она", "они", "будет",
            "может", "но", "или", "также", "когда", "где", "который", "которая", "которое",
            "которые", "мы", "вы", "есть", "было", "была", "были", "только", "уже", "еще",
            "очень", "между", "без", "над", "под", "перед", "за", "через", "этого", "эта",
            "этот", "эти", "свои", "его", "ее", "их", "является", "также", "при"));

    public static Result detect(String text) {
        if (text == null || text.isBlank()) {
            return new Result(UNKNOWN, 0.0, false, "unknown", new ArrayList<>());
        }
        String trimmed = text.trim();
        String script = PreparationDiagnostics.detectScript(trimmed);
        if ("cyrillic".equals(script)) return detectCyrillic(trimmed);
        if ("arabic".equals(script)) return new Result("ar", 0.9, false, script, new ArrayList<>());
        if ("han".equals(script) || "kana".equals(script)) {
            boolean hasKana = false;
            for (int i = 0; i < trimmed.length(); ) {
                int cp = trimmed.codePointAt(i);
                i += Character.charCount(cp);
                Character.UnicodeScript sc = Character.UnicodeScript.of(cp);
                if (sc == Character.UnicodeScript.HIRAGANA || sc == Character.UnicodeScript.KATAKANA) {
                    hasKana = true;
                    break;
                }
            }
            // Japanese uses kana; Han-only is classified Chinese.
            return new Result(hasKana ? "ja" : "zh", 0.9, false, script, new ArrayList<>());
        }
        if ("hangul".equals(script)) return new Result("ko", 0.95, false, script, new ArrayList<>());
        if (!"latin".equals(script) && !"unknown".equals(script)) {
            return new Result(UNKNOWN, 0.2, false, script, new ArrayList<>());
        }

        // Single-pass Latin-script evidence scan: tokens (stop-words) + diacritics.
        Map<String, Integer> scores = new HashMap<>();
        Map<String, Integer> stopHits = new HashMap<>();
        Map<String, Integer> exclusiveScores = new HashMap<>();
        Map<String, Integer> exclusiveStops = new HashMap<>();
        Set<String> singleCharStopwordsSeen = new HashSet<>();
        int latinLetters = 0;
        StringBuilder token = new StringBuilder();
        for (int i = 0; i < trimmed.length(); ) {
            int cp = trimmed.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetter(cp)) {
                latinLetters++;
                int lc = Character.toLowerCase(cp);
                switch (lc) {
                    case 'ä': case 'ö': case 'ü': case 'ß':
                        scores.merge("de", 2, Integer::sum);
                        break;
                    case 'é': case 'è': case 'ê': case 'à': case 'â': case 'î':
                        scores.merge("fr", 1, Integer::sum);
                        break;
                    case 'ù': case 'œ': case 'ç':
                        scores.merge("fr", 2, Integer::sum);
                        break;
                    case 'ô':
                        scores.merge("fr", 1, Integer::sum);
                        scores.merge("sk", 2, Integer::sum);
                        break;
                    case 'ñ': case '¿': case '¡':
                        scores.merge("es", 2, Integer::sum);
                        break;
                    case 'ř': case 'ě': case 'ů':
                        scores.merge("cs", 2, Integer::sum);
                        break;
                    case 'ľ': case 'ĺ': case 'ŕ':
                        scores.merge("sk", 2, Integer::sum);
                        break;
                    case 'č': case 'š': case 'ž':
                        scores.merge("cs", 1, Integer::sum);
                        scores.merge("sk", 1, Integer::sum);
                        break;
                    case 'ł': case 'ą': case 'ę': case 'ś': case 'ź': case 'ż': case 'ń':
                        scores.merge("pl", 2, Integer::sum);
                        break;
                    default:
                        break;
                }
                token.appendCodePoint(lc);
            } else if (cp == '\'') {
                token.append('\'');
            } else if (token.length() > 0) {
                String w = token.toString();
                String[] langs = isLanguageStopwordCandidate(w)
                        && !(w.length() == 1 && !singleCharStopwordsSeen.add(w))
                        ? WORD_LANGS.get(w) : null;
                if (langs != null) {
                    int weight = stopwordWeight(w, langs);
                    if (weight > 0) {
                        for (String lang : langs) {
                            scores.merge(lang, weight, Integer::sum);
                            stopHits.merge(lang, 1, Integer::sum);
                            if (langs.length == 1) {
                                exclusiveScores.merge(lang, weight, Integer::sum);
                                exclusiveStops.merge(lang, 1, Integer::sum);
                            }
                        }
                    }
                }
                scoreOrthographicCues(w, scores);
                token.setLength(0);
            }
        }
        if (token.length() > 0) {
            String w = token.toString();
            String[] langs = isLanguageStopwordCandidate(w)
                    && !(w.length() == 1 && !singleCharStopwordsSeen.add(w))
                    ? WORD_LANGS.get(w) : null;
            if (langs != null) {
                int weight = stopwordWeight(w, langs);
                if (weight > 0) {
                    for (String lang : langs) {
                        scores.merge(lang, weight, Integer::sum);
                        stopHits.merge(lang, 1, Integer::sum);
                        if (langs.length == 1) {
                            exclusiveScores.merge(lang, weight, Integer::sum);
                            exclusiveStops.merge(lang, 1, Integer::sum);
                        }
                    }
                }
            }
            scoreOrthographicCues(w, scores);
        }

        String best = null;
        int bestScore = 0, secondScore = 0;
        String second = null;
        for (Map.Entry<String, Integer> e : scores.entrySet()) {
            int v = e.getValue() == null ? 0 : e.getValue();
            if (v > bestScore) {
                secondScore = bestScore;
                second = best;
                bestScore = v;
                best = e.getKey();
            } else if (v > secondScore) {
                secondScore = v;
                second = e.getKey();
            }
        }
        int bestStops = best != null && stopHits.get(best) != null ? stopHits.get(best) : 0;
        int secondStops = second != null && stopHits.get(second) != null ? stopHits.get(second) : 0;
        int secondExclusiveStops = second != null && exclusiveStops.get(second) != null
                ? exclusiveStops.get(second) : 0;
        int secondExclusiveScore = second != null && exclusiveScores.get(second) != null
                ? exclusiveScores.get(second) : 0;
        if (best == null || bestScore < 4 || bestStops < 2 || latinLetters < 8) {
            return new Result(UNKNOWN, bestScore == 0 ? 0.0 : Math.min(0.4, bestScore * 0.08), false, script, new ArrayList<>());
        }
        int sum = 0;
        for (Integer v : scores.values()) sum += v == null ? 0 : v;
        double confidence = (double) bestScore / Math.max(1, sum);
        // Ambiguous close scores on short text are not a reliable confident language label.
        if (second != null && secondScore * 10 >= bestScore * 8 && bestStops < 4 && trimmed.length() < 120) {
            return new Result(UNKNOWN, Math.min(0.45, confidence), false, script, new ArrayList<>());
        }
        // Require genuine language-exclusive evidence for the second language. Shared
        // stopwords (e.g. French/Spanish "de", "la", "un") inflate both scores and must not
        // by themselves make a monolingual document look mixed.
        boolean mixed = second != null && secondScore >= 4 && secondScore * 10 >= bestScore * 4
                && bestStops >= 2 && secondStops >= 2
                && secondExclusiveStops >= 2 && secondExclusiveScore >= 4
                && trimmed.length() >= 40;
        List<String> alternatives = new ArrayList<>();
        if (mixed) alternatives.add(second);
        return new Result(best, Math.round(confidence * 100.0) / 100.0, mixed, script, alternatives);
    }

    // Single-letter mathematical variables and mathematical function names collide with
    // short foreign-language function words (e.g. `i`/`w` pl, `y`/`sin` es, `a`/`s`/`v`
    // cs/sk). They are not reliable language evidence in technical/LaTeX documents.
    private static final Set<String> MATH_TOKEN_COLLISIONS = Set.of(
            "sin", "cos", "tan", "cot", "sec", "csc", "log", "ln", "exp", "lim",
            "sup", "inf", "max", "min", "det", "dim", "ker", "deg", "gcd", "lcm",
            // LaTeX command \hat produces token "hat", which is also a German stopword.
            "hat");

    private static boolean isLanguageStopwordCandidate(String word) {
        if (word == null || word.isEmpty()) return false;
        return !MATH_TOKEN_COLLISIONS.contains(word);
    }

    private static void scoreOrthographicCues(String word, Map<String, Integer> scores) {
        if (word == null || word.length() < 4) {
            // A medial long-u (not at word start) is characteristic of Slovak orthography
            // (e.g. "prúd", "súčet"), whereas Czech normally writes ů inside native words.
            if (word != null && word.length() >= 3 && word.indexOf('\u00fa') > 0) {
                scores.merge("sk", 1, Integer::sum);
            }
            return;
        }
        if (word.endsWith("\u00e1n\u00ed") || word.endsWith("\u011bn\u00ed")
                || word.endsWith("uj\u00ed")) {
            scores.merge("cs", 2, Integer::sum);
        } else if (word.endsWith("uj\u00fa") || word.endsWith("aj\u00fa")
                || word.endsWith("ova\u0165")) {
            scores.merge("sk", 2, Integer::sum);
        }
        if (word.indexOf('\u00fa') > 0) {
            scores.merge("sk", 1, Integer::sum);
        }
    }

    private static int stopwordWeight(String word, String[] langs) {
        if (word == null || word.isEmpty() || langs == null) return 0;
        // Single-character function words are weak evidence in isolation and collide with
        // math variables, but are still useful for short prose sentences when weighted low.
        if (word.length() == 1) return 1;
        if (langs.length == 1) return word.length() >= 4 ? 4 : 3;
        if (langs.length == 2) return word.length() >= 4 ? 2 : 1;
        return 0; // shared by 3+ languages: not discriminative
    }

    private static Result detectCyrillic(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        int ukChars = countAny(lower, 'і', 'ї', 'є', 'ґ', 'ь') * 0; // ь is shared; keep distinct letters
        ukChars = countAny(lower, 'і', 'ї', 'є', 'ґ') * 3;
        int ruChars = countAny(lower, 'ы', 'ъ', 'э', 'ё') * 3;
        int ukHits = 0, ruHits = 0, ukExclusiveHits = 0, ruExclusiveHits = 0;
        StringBuilder token = new StringBuilder();
        for (int i = 0; i <= lower.length(); i++) {
            char ch = i < lower.length() ? lower.charAt(i) : ' ';
            if (Character.isLetter(ch) || ch == '\'') {
                token.append(ch);
            } else if (token.length() > 0) {
                String t = token.toString();
                token.setLength(0);
                boolean ukWord = UK_WORDS.contains(t);
                boolean ruWord = RU_WORDS.contains(t);
                if (ukWord) { ukHits++; if (!ruWord) ukExclusiveHits++; }
                if (ruWord) { ruHits++; if (!ukWord) ruExclusiveHits++; }
            }
        }
        int ukScore = ukChars + ukHits;
        int ruScore = ruChars + ruHits;
        if (ukScore == 0 && ruScore == 0) {
            return new Result(UNKNOWN, 0.3, false, "cyrillic", new ArrayList<>());
        }
        if (ukScore == ruScore) {
            if (ukHits >= 2 && ruHits >= 2) {
                return new Result(UNKNOWN, 0.35, true, "cyrillic", new ArrayList<>(Arrays.asList("ru", "uk")));
            }
            return new Result(UNKNOWN, 0.3, false, "cyrillic", new ArrayList<>());
        }
        boolean uk = ukScore > ruScore;
        double confidence = (double) Math.max(ukScore, ruScore) / Math.max(1, ukScore + ruScore);
        boolean mixed = Math.min(ukHits, ruHits) >= 2
                && Math.min(ukExclusiveHits, ruExclusiveHits) >= 2
                && Math.min(ukHits, ruHits) * 10 >= Math.max(ukHits, ruHits) * 4;
        List<String> alt = new ArrayList<>();
        if (mixed) alt.add(uk ? "ru" : "uk");
        return new Result(uk ? "uk" : "ru", Math.round(confidence * 100.0) / 100.0, mixed, "cyrillic", alt);
    }

    private static int countAny(String text, char... chars) {
        int c = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            for (char x : chars) if (ch == x) { c++; break; }
        }
        return c;
    }

    private static int countPattern(String text, String... patterns) {
        int c = 0;
        for (String x : patterns) {
            int idx = 0;
            while ((idx = text.indexOf(x, idx)) >= 0) { c++; idx += x.length(); }
        }
        return c;
    }
}
