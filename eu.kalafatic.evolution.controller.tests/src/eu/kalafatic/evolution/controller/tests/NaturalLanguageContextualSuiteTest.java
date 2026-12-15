package eu.kalafatic.evolution.controller.tests;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import eu.kalafatic.evolution.forge.model.inference.InferenceRequest;
import eu.kalafatic.evolution.forge.model.inference.InferenceResult;
import eu.kalafatic.evolution.forge.model.inference.ReferenceEvoInferenceEngine;
import eu.kalafatic.evolution.forge.model.llm.EvoLlmModel;
import eu.kalafatic.evolution.forge.model.llm.EvoModelArtifact;
import eu.kalafatic.evolution.forge.tokenizer.impl.SimpleBPETokenizer;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * Expanded contextual-fidelity suite (84 cases) for the A/B/C/D artifacts.
 *
 * <p>Categories and measurable criteria (all derived from held-out documents):</p>
 * <ul>
 *   <li><b>ENTITY (24)</b>: a held-out prompt contains a named entity; PASS if the greedy
 *       continuation mentions it (name-aware match).</li>
 *   <li><b>ATTRIBUTE (12)</b>: the prompt attaches a colour/size attribute to an entity;
 *       PASS if the entity is retained AND the continuation does not substitute a different
 *       attribute of the same category.</li>
 *   <li><b>RELATIONSHIP (12)</b>: the prompt names two entities in a relationship; PASS if at
 *       least two of the prompt entities are retained.</li>
 *   <li><b>EVENT CONTINUITY (12)</b>: prompt = first sentence, reference = next sentence;
 *       PASS if the continuation contains a verb and shares content with the reference.</li>
 *   <li><b>CONTEXT DISCRIMINATION (6 pairs)</b>: two different documents/prompts; PASS if
 *       each continuation retains its own entity AND the two continuations differ
 *       (word Jaccard &lt; 0.8) — i.e. the model reacts to the prompt instead of emitting a
 *       fixed template.</li>
 *   <li><b>LONG-RANGE (12)</b>: the entity appears near the beginning / middle / end of a
 *       ~120-word prompt window; PASS if it is retained at each position.</li>
 * </ul>
 *
 * <p>All four saved artifacts are evaluated with identical cases, prompts, decoding settings
 * and denominators. Outputs are printed with blind labels M1..M4; the identity mapping is
 * printed separately. Automated metrics are the evidence; no human panel was used.</p>
 */
public class NaturalLanguageContextualSuiteTest {

    private static final int GEN_TOKENS = 128;
    private static final float TEMP = 0.8f;
    private static final int TOP_K = 50;
    private static final float REP_PENALTY = 1.1f;
    private static final long SAMPLE_SEED = 1234L;

    static final class Case {
        final String category;
        final String prompt;
        final Set<String> entities;
        final String attribute;
        final String reference;

        Case(String category, String prompt, Set<String> entities, String attribute, String reference) {
            this.category = category;
            this.prompt = prompt;
            this.entities = entities;
            this.attribute = attribute;
            this.reference = reference;
        }
    }

    private static String join(String[] w, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to && i < w.length; i++) {
            sb.append(w[i]).append(' ');
        }
        return sb.toString().trim();
    }

    private static int firstAttributeIndex(String[] w, int limit) {
        for (int i = 0; i < Math.min(limit, w.length); i++) {
            String t = w[i].toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
            if (NaturalLanguageQualityMetrics.COLORS.contains(t)
                    || NaturalLanguageQualityMetrics.SIZES.contains(t)) {
                return i;
            }
        }
        return -1;
    }

    private static int firstRelationshipIndex(String[] w, int limit) {
        for (int i = 0; i < Math.min(limit, w.length); i++) {
            String raw = w[i];
            String next = i + 1 < w.length ? w[i + 1] : "";
            if (raw.endsWith("'s") || "and".equalsIgnoreCase(raw) || "with".equalsIgnoreCase(raw)) {
                return i;
            }
        }
        return -1;
    }

    private static int firstEntityWordIndex(String[] w, int limit) {
        for (int i = 1; i < Math.min(limit, w.length); i++) {
            String cleaned = w[i].replaceAll("[^A-Za-z]", "");
            if (cleaned.length() > 1 && Character.isUpperCase(cleaned.charAt(0))) {
                return i;
            }
            if (NaturalLanguageQualityMetrics.promptEntities(w[i]).size() > 0) {
                return i;
            }
        }
        return -1;
    }

    static List<Case> buildCases(NaturalLanguageCorpus.Split split) {
        List<Case> cases = new ArrayList<>();
        List<NaturalLanguageCorpus.Document> docs = split.test;

        // ENTITY (24)
        int n = 0;
        for (NaturalLanguageCorpus.Document d : docs) {
            if (n >= 24) break;
            String p = NaturalLanguageExperimentTest.buildPromptWithEntity(d.text);
            if (p == null) continue;
            Set<String> ents = NaturalLanguageQualityMetrics.promptEntities(p);
            if (ents.isEmpty()) continue;
            cases.add(new Case("entity", p, ents, null, ""));
            n++;
        }

        // ATTRIBUTE (12)
        n = 0;
        for (NaturalLanguageCorpus.Document d : docs) {
            if (n >= 12) break;
            String[] w = d.text.trim().split("\\s+");
            int ai = firstAttributeIndex(w, 120);
            if (ai < 6) continue;
            String prompt = join(w, 0, Math.min(ai + 6, 120));
            Set<String> ents = NaturalLanguageQualityMetrics.promptEntities(prompt);
            if (ents.isEmpty()) continue;
            String attr = w[ai].toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
            cases.add(new Case("attribute", prompt, ents, attr, ""));
            n++;
        }

        // RELATIONSHIP (12)
        n = 0;
        for (NaturalLanguageCorpus.Document d : docs) {
            if (n >= 12) break;
            String[] w = d.text.trim().split("\\s+");
            int ri = firstRelationshipIndex(w, 120);
            if (ri < 5 || ri >= w.length - 4) continue;
            String prompt = join(w, 0, Math.min(ri + 8, 120));
            Set<String> ents = NaturalLanguageQualityMetrics.promptEntities(prompt);
            if (ents.size() < 2) continue;
            cases.add(new Case("relationship", prompt, ents, null, ""));
            n++;
        }

        // EVENT CONTINUITY (12)
        n = 0;
        for (NaturalLanguageCorpus.Document d : docs) {
            if (n >= 12) break;
            String[] sentences = d.text.trim().split("(?<=[.!?])\\s+");
            if (sentences.length < 2) continue;
            String prompt = sentences[0].trim();
            if (prompt.split("\\s+").length < 6) continue;
            String reference = sentences[1].trim();
            if (reference.split("\\s+").length < 5) continue;
            cases.add(new Case("event", prompt,
                    NaturalLanguageQualityMetrics.promptEntities(prompt), null, reference));
            n++;
        }

        // DISCRIMINATION (6 pairs = 12 cases), paired via an encoded marker
        n = 0;
        for (int i = 0; i + 1 < docs.size() && n < 6; i += 2) {
            String p1 = NaturalLanguageExperimentTest.buildPromptWithEntity(docs.get(i).text);
            String p2 = NaturalLanguageExperimentTest.buildPromptWithEntity(docs.get(i + 1).text);
            if (p1 == null || p2 == null) continue;
            Set<String> e1 = NaturalLanguageQualityMetrics.promptEntities(p1);
            Set<String> e2 = NaturalLanguageQualityMetrics.promptEntities(p2);
            if (e1.isEmpty() || e2.isEmpty()) continue;
            cases.add(new Case("discrimination", p1, e1, "pair-" + n, ""));
            cases.add(new Case("discrimination", p2, e2, "pair-" + n, ""));
            n++;
        }

        // LONG-RANGE (12): 4 documents x 3 positions
        n = 0;
        for (NaturalLanguageCorpus.Document d : docs) {
            if (n >= 4) break;
            String[] w = d.text.trim().split("\\s+");
            int ei = firstEntityWordIndex(w, Math.min(160, w.length));
            if (ei < 0 || w.length < ei + 20) continue;
            String[] positions = {"begin", "middle", "end"};
            int[] offsets = {5, 60, 110};
            boolean produced = false;
            for (int k = 0; k < positions.length; k++) {
                int start = Math.max(0, ei - offsets[k]);
                int end = Math.min(w.length, start + 120);
                if (end - start < 60 || ei < start || ei >= end) continue;
                String prompt = join(w, start, end);
                Set<String> ents = NaturalLanguageQualityMetrics.promptEntities(prompt);
                if (ents.isEmpty()) continue;
                cases.add(new Case("longrange-" + positions[k], prompt, ents, null, ""));
                produced = true;
            }
            if (produced) n++;
        }
        return cases;
    }

    private static String generate(EvoLlmModel model, SimpleBPETokenizer tok, String prompt,
                                   int maxTokens, boolean sampled) {
        InferenceRequest.Builder b = InferenceRequest.builder().prompt(prompt).maxTokens(maxTokens)
                .temperature(sampled ? TEMP : 0.0f)
                .topP(1.0f)
                .topK(sampled ? TOP_K : 0)
                .repeatPenalty(sampled ? REP_PENALTY : 1.0f);
        if (sampled) {
            b.seed(SAMPLE_SEED);
        }
        InferenceResult r = new ReferenceEvoInferenceEngine().generate(model, b.build(), tok);
        return r == null || r.getGeneratedText() == null ? "" : r.getGeneratedText().trim();
    }

    private static int retainedCount(String continuation, Set<String> entities) {
        int kept = 0;
        for (String e : entities) {
            if (NaturalLanguageQualityMetrics.retainsPromptEntity(e, continuation)) {
                kept++;
            }
        }
        return kept;
    }

    private static boolean attributeContradiction(String continuation, String expectedAttribute) {
        if (expectedAttribute == null) return false;
        Set<String> attrs = NaturalLanguageQualityMetrics.attributesIn(continuation);
        if (NaturalLanguageQualityMetrics.COLORS.contains(expectedAttribute)) {
            for (String a : attrs) {
                if (NaturalLanguageQualityMetrics.COLORS.contains(a) && !a.equals(expectedAttribute)) {
                    return true;
                }
            }
        }
        if (NaturalLanguageQualityMetrics.SIZES.contains(expectedAttribute)) {
            for (String a : attrs) {
                if (NaturalLanguageQualityMetrics.SIZES.contains(a) && !a.equals(expectedAttribute)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double jaccard(String a, String b) {
        Set<String> wa = new HashSet<>(NaturalLanguageQualityMetrics.words(a));
        Set<String> wb = new HashSet<>(NaturalLanguageQualityMetrics.words(b));
        if (wa.isEmpty() && wb.isEmpty()) return 1.0;
        Set<String> inter = new HashSet<>(wa);
        inter.retainAll(wb);
        Set<String> union = new HashSet<>(wa);
        union.addAll(wb);
        return (double) inter.size() / union.size();
    }

    @Test
    public void evaluateContextualSuiteOnAllArtifacts() throws Exception {
        Assume.assumeTrue("corpus missing", NaturalLanguageCorpus.available());

        List<Path> dirs = new ArrayList<>();
        String list = System.getenv("EVOLUTION_NL_EVAL_DIRS");
        if (list != null && !list.isBlank()) {
            for (String part : list.split(":")) {
                if (!part.isBlank()) dirs.add(Paths.get(part.trim()));
            }
        } else {
            Path root = Paths.get(System.getProperty("user.home"), ".evo", "experiments", "nl");
            if (Files.isDirectory(root)) {
                try (java.util.stream.Stream<Path> stream = Files.list(root)) {
                    stream.filter(Files::isDirectory).sorted().forEach(dirs::add);
                }
            }
        }
        Assume.assumeTrue("no artifacts under ~/.evo/experiments/nl", dirs.size() >= 2);

        NaturalLanguageCorpus.Split split = NaturalLanguageCorpus.load(6000, 20260213L);
        List<Case> cases = buildCases(split);
        System.out.println("[NL-CTX] suite cases=" + cases.size());
        int entityCases = 0, attrCases = 0, relCases = 0, eventCases = 0, discCases = 0, longCases = 0;
        for (Case c : cases) {
            if (c.category.startsWith("entity")) entityCases++;
            else if (c.category.startsWith("attribute")) attrCases++;
            else if (c.category.startsWith("relationship")) relCases++;
            else if (c.category.startsWith("event")) eventCases++;
            else if (c.category.startsWith("discrimination")) discCases++;
            else if (c.category.startsWith("longrange")) longCases++;
        }
        System.out.println("[NL-CTX] categories: entity=" + entityCases + " attribute=" + attrCases
                + " relationship=" + relCases + " event=" + eventCases
                + " discrimination(errors possible)=" + discCases + " longrange=" + longCases);
        assertTrue("suite must contain at least 60 cases", cases.size() >= 60);

        int modelIndex = 0;
        StringBuilder mapping = new StringBuilder();
        for (Path dir : dirs) {
            EvoModelArtifact artifact = EvoModelArtifact.load(dir);
            EvoLlmModel model = artifact.createModel();
            SimpleBPETokenizer tok = new SimpleBPETokenizer();
            tok.setVocabulary(artifact.getTokenizerVocab());
            String label = "M" + (++modelIndex);
            mapping.append(label).append('=').append(dir.getFileName()).append("  ");

            int passEntity = 0, passAttr = 0, passRel = 0, passEvent = 0, passLong = 0;
            int longBegin = 0, longBeginTotal = 0, longMiddle = 0, longMiddleTotal = 0,
                    longEnd = 0, longEndTotal = 0;
            List<String> discOutputs = new ArrayList<>();
            List<Case> discCaseList = new ArrayList<>();

            for (Case c : cases) {
                String out = generate(model, tok, c.prompt, GEN_TOKENS, false);
                if (c.category.startsWith("entity")) {
                    if (retainedCount(out, c.entities) > 0) passEntity++;
                } else if (c.category.startsWith("attribute")) {
                    boolean retained = retainedCount(out, c.entities) > 0;
                    boolean contradiction = attributeContradiction(out, c.attribute);
                    if (retained && !contradiction) passAttr++;
                } else if (c.category.startsWith("relationship")) {
                    if (retainedCount(out, c.entities) >= 2) passRel++;
                } else if (c.category.startsWith("event")) {
                    double overlap = NaturalLanguageQualityMetrics.promptTopicOverlap(c.reference, out);
                    if (NaturalLanguageQualityMetrics.containsVerb(out) && overlap >= 0.03) passEvent++;
                } else if (c.category.startsWith("discrimination")) {
                    discOutputs.add(out);
                    discCaseList.add(c);
                } else if (c.category.startsWith("longrange-")) {
                    boolean ok = retainedCount(out, c.entities) > 0;
                    if (c.category.endsWith("begin")) {
                        longBeginTotal++;
                        if (ok) { longBegin++; passLong++; }
                    } else if (c.category.endsWith("middle")) {
                        longMiddleTotal++;
                        if (ok) { longMiddle++; passLong++; }
                    } else {
                        longEndTotal++;
                        if (ok) { longEnd++; passLong++; }
                    }
                    if (c.category.endsWith("end") && passLong <= 2) {
                        System.out.println("[NL-CTX] " + label + " longrange prompt: " + c.prompt);
                        System.out.println("[NL-CTX] " + label + "   greedy: " + out.replace('\n', ' '));
                    }
                }
            }
            int discPairs = discCases / 2;
            int discPass = 0;
            for (int p = 0; p + 1 < discOutputs.size(); p += 2) {
                String a = discOutputs.get(p);
                String b = discOutputs.get(p + 1);
                boolean bothRetain = retainedCount(a, discCaseList.get(p).entities) > 0
                        && retainedCount(b, discCaseList.get(p + 1).entities) > 0;
                // A pair passes only when BOTH continuations keep their own entity AND the
                // outputs actually differ (the model reacts to the prompt, not a template).
                if (bothRetain && jaccard(a, b) < 0.8) {
                    discPass++;
                }
            }

            // sampled variants for entity cases (fixed seed) — reported separately
            int passEntitySampled = 0;
            for (Case c : cases) {
                if (!c.category.startsWith("entity")) continue;
                String out = generate(model, tok, c.prompt, GEN_TOKENS, true);
                if (retainedCount(out, c.entities) > 0) passEntitySampled++;
            }

            // generation-length behaviour on one entity prompt (64 / 128 / 256; 512 unsupported)
            Case probeCase = null;
            for (Case c : cases) {
                if (c.category.startsWith("entity")) { probeCase = c; break; }
            }
            if (probeCase != null) {
                for (int len : new int[]{ 64, 128, 256 }) {
                    String g = generate(model, tok, probeCase.prompt, len, false);
                    String s = generate(model, tok, probeCase.prompt, len, true);
                    System.out.println("[NL-LEN] " + label + " len=" + len
                            + " greedyWords=" + NaturalLanguageQualityMetrics.words(g).size()
                            + " sampledWords=" + NaturalLanguageQualityMetrics.words(s).size()
                            + " entityGreedy=" + NaturalLanguageQualityMetrics.retainsPromptEntity(probeCase.prompt, g));
                }
                System.out.println("[NL-LEN] " + label + " len=512 UNSUPPORTED (model maxSeqLen="
                        + model.getMaxSeqLen() + ")");
            }

            System.out.printf(Locale.ROOT,
                    "[NL-CTX] %s | entity=%d/%d sampled=%d/%d attribute=%d/%d relationship=%d/%d "
                            + "event=%d/%d discriminationPairs=%d/%d longrange=begin %d/%d middle %d/%d end %d/%d%n",
                    label, passEntity, entityCases, passEntitySampled, entityCases,
                    passAttr, attrCases, passRel, relCases, passEvent, eventCases,
                    discPass, discPairs, longBegin, longBeginTotal, longMiddle, longMiddleTotal,
                    longEnd, longEndTotal);
        }
        System.out.println("[NL-BLIND] mapping: " + mapping);
    }
}
