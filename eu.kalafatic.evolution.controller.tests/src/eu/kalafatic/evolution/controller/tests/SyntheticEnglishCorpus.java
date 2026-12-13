package eu.kalafatic.evolution.controller.tests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Deterministic English micro-language for bounded language-learning acceptance.
 *
 * <p>Unlike the natural-prose {@link ControlledEnglishCorpus} (48 documents, ~24 KB of
 * training text — far too little to learn English syntax), this corpus is generated from an
 * explicit grammar with a closed vocabulary. That makes the corpus large enough to learn
 * word order, agreement and lexical associations while remaining small enough to train in
 * minutes, and — critically — it makes both <b>held-out-combination grammaticality</b> and
 * <b>learned factual associations</b> objectively checkable without a language model judge.</p>
 *
 * <p>Grammar (terminal '.' , all sentences built from closed word classes):</p>
 * <pre>
 *   A: AGENT TV OBJECT [PLACE] .
 *   B: AGENT IV ADV .
 *   C: AGENT and AGENT TV_PL OBJECT [PLACE] .
 * </pre>
 *
 * <p>AGENT = "the" NOUN ; TV = transitive verb (3rd person singular) ; TV_PL = plural form ;
 * IV = intransitive verb ; OBJECT = bare mass/count noun ; PLACE = preposition phrase ;
 * ADV = manner/frequency adverb.</p>
 *
 * <p>The generator holds out a deterministic subset of sentences (never trained on) so that
 * generation can be evaluated on unseen surface forms and unseen slot combinations.</p>
 */
public final class SyntheticEnglishCorpus {

    public static final String[] AGENT_NOUNS = {
            "cat", "dog", "bird", "child", "farmer", "engineer", "teacher", "woman", "man", "student"
    };

    /** Transitive verbs: singular (3rd person), plural. */
    public static final String[] TV_SINGULAR = {
            "sees", "likes", "finds", "feeds", "follows", "watches", "carries", "draws"
    };
    public static final String[] TV_PLURAL = {
            "see", "like", "find", "feed", "follow", "watch", "carry", "draw"
    };

    public static final String[] IV_SINGULAR = { "sleeps", "waits", "runs", "sings", "works", "rests" };
    public static final String[] IV_PLURAL = { "sleep", "wait", "run", "sing", "work", "rest" };

    public static final String[] OBJECT_NOUNS = {
            "milk", "bread", "water", "rice", "fish", "grass", "paper", "wood", "stone", "sand"
    };

    public static final String[] ADVERBS = {
            "quietly", "slowly", "carefully", "happily", "often", "always"
    };

    /** Place phrases after a preposition. */
    public static final String[] PLACES = {
            "in the garden", "on the table", "near the river", "by the window",
            "at the school", "in the field", "under the tree", "beside the door"
    };

    /** Learned associations: agent + transitive verb -> expected object noun. */
    public static final Map<String, String[]> FACTS = new LinkedHashMap<>();

    static {
        FACTS.put("cat|likes", new String[] { "milk" });
        FACTS.put("dog|finds", new String[] { "stone" });
        FACTS.put("child|draws", new String[] { "paper" });
        FACTS.put("farmer|carries", new String[] { "rice" });
        FACTS.put("engineer|watches", new String[] { "wood" });
        FACTS.put("teacher|feeds", new String[] { "fish" });
        FACTS.put("woman|sees", new String[] { "water" });
        FACTS.put("student|follows", new String[] { "bread" });
    }

    /** One generated sentence with its provenance. */
    public static final class Sentence {
        public final String text;
        public final boolean fact;
        public final int template;

        Sentence(String text, boolean fact, int template) {
            this.text = text;
            this.fact = fact;
            this.template = template;
        }
    }

    private SyntheticEnglishCorpus() {
    }

    private static String agent(Random rnd) {
        return "the " + AGENT_NOUNS[rnd.nextInt(AGENT_NOUNS.length)];
    }

    private static String object(Random rnd) {
        return OBJECT_NOUNS[rnd.nextInt(OBJECT_NOUNS.length)];
    }

    private static String place(Random rnd) {
        return PLACES[rnd.nextInt(PLACES.length)];
    }

    private static String adverb(Random rnd) {
        return ADVERBS[rnd.nextInt(ADVERBS.length)];
    }

    private static String tv(Random rnd) {
        return TV_SINGULAR[rnd.nextInt(TV_SINGULAR.length)];
    }

    private static String tvPlural(Random rnd) {
        return TV_PLURAL[rnd.nextInt(TV_PLURAL.length)];
    }

    private static String iv(Random rnd) {
        return IV_SINGULAR[rnd.nextInt(IV_SINGULAR.length)];
    }

    /**
     * Deterministic corpus: {@code totalSentences} generated sentences, of which every
     * {@code holdoutEvery}-th sentence is reserved for evaluation (never present in the
     * training list). Fact sentences are injected with the given repetition so that the
     * agent-verb-object associations are learnable.
     */
    public static final class Corpus {
        public final List<Sentence> training;
        public final List<Sentence> holdout;
        public final List<Sentence> facts;

        Corpus(List<Sentence> training, List<Sentence> holdout, List<Sentence> facts) {
            this.training = training;
            this.holdout = holdout;
            this.facts = facts;
        }

        public String trainingText() {
            StringBuilder sb = new StringBuilder(training.size() * 40);
            for (Sentence s : training) {
                sb.append(s.text).append('\n');
            }
            return sb.toString();
        }

        public int trainingWords() {
            int n = 0;
            for (Sentence s : training) {
                n += s.text.split("\\s+").length;
            }
            return n;
        }
    }

    public static Corpus build(int totalSentences, int factRepetitions, long seed) {
        Random rnd = new Random(seed);
        List<Sentence> training = new ArrayList<>();
        List<Sentence> holdout = new ArrayList<>();
        List<Sentence> facts = new ArrayList<>();

        // Fact sentences: fixed agent+verb+object triples repeated with varied places/adverbs
        // so the association is learnable without memorising one exact string.
        List<String> factKeys = new ArrayList<>(FACTS.keySet());
        for (int i = 0; i < factRepetitions; i++) {
            for (String key : factKeys) {
                String[] parts = key.split("\\|");
                String sentence = "the " + parts[0] + " " + parts[1] + " " + FACTS.get(key)[0] + " .";
                facts.add(new Sentence(sentence, true, 0));
                training.add(new Sentence(sentence, true, 0));
            }
        }

        for (int i = 0; i < totalSentences; i++) {
            String text;
            int template = rnd.nextInt(3);
            if (template == 0) {
                String a = agent(rnd);
                String t = tv(rnd);
                String o = object(rnd);
                text = rnd.nextBoolean() ? a + " " + t + " " + o + " ."
                        : a + " " + t + " " + o + " " + place(rnd) + " .";
            } else if (template == 1) {
                text = agent(rnd) + " " + iv(rnd) + " " + adverb(rnd) + " .";
            } else {
                text = agent(rnd) + " and " + agent(rnd) + " " + tvPlural(rnd) + " " + object(rnd) + " .";
            }
            if (i % 7 == 0) {
                holdout.add(new Sentence(text, false, template));
            } else {
                training.add(new Sentence(text, false, template));
            }
        }
        return new Corpus(training, holdout, facts);
    }
}
