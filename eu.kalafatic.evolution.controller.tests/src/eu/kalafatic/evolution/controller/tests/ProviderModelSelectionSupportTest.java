package eu.kalafatic.evolution.controller.tests;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import eu.kalafatic.evolution.controller.orchestration.llm.LocalModelDescriptor;
import eu.kalafatic.evolution.view.editors.pages.aichat.ProviderModelSelectionSupport;

/**
 * Pure UI-selection logic tests for the AI Commander provider/model combos
 * (Test E — visibility/support, Test F — provider switching): provider labels,
 * origin-display formatting, selection preservation and duplicate elimination.
 * No SWT types are involved, so these run headless.
 */
public class ProviderModelSelectionSupportTest {

    private static LocalModelDescriptor ollama(String name) {
        return new LocalModelDescriptor(name, name, LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", true);
    }

    private static LocalModelDescriptor evoNative(String name) {
        return new LocalModelDescriptor("evo-native:" + name, name,
                LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", true);
    }

    private static LocalModelDescriptor llamaCpp(String name) {
        return new LocalModelDescriptor(name, name, LocalModelDescriptor.ORIGIN_LLAMA_CPP,
                "llama-cpp", true);
    }

    @Test
    public void testSupportedProviderItems() {
        assertEquals(Arrays.asList("Ollama", "llama.cpp", "EVO Native ENR"),
                Arrays.asList(ProviderModelSelectionSupport.PROVIDER_ITEMS));
    }

    @Test
    public void testProviderLabelNormalizationIncludingLegacyValues() {
        assertEquals("Ollama", ProviderModelSelectionSupport.normalizeProviderLabel("Ollama"));
        assertEquals("Ollama", ProviderModelSelectionSupport.normalizeProviderLabel("ollama"));
        assertEquals("llama.cpp", ProviderModelSelectionSupport.normalizeProviderLabel("llama.cpp"));
        assertEquals("llama.cpp", ProviderModelSelectionSupport.normalizeProviderLabel("LLAMA-CPP"));
        assertEquals("llama.cpp", ProviderModelSelectionSupport.normalizeProviderLabel("llama_cpp"));
        assertEquals("EVO Native ENR", ProviderModelSelectionSupport.normalizeProviderLabel("EVO Native ENR"));
        assertEquals("EVO Native ENR", ProviderModelSelectionSupport.normalizeProviderLabel("ENR"));
        assertEquals("EVO Native ENR", ProviderModelSelectionSupport.normalizeProviderLabel("ENR-EVO Native"));
        assertEquals("EVO Native ENR", ProviderModelSelectionSupport.normalizeProviderLabel("evo native"));
        assertEquals("EVO Native ENR", ProviderModelSelectionSupport.normalizeProviderLabel("EVO Native"));
        assertEquals("", ProviderModelSelectionSupport.normalizeProviderLabel(null));
        assertEquals("", ProviderModelSelectionSupport.normalizeProviderLabel(""));
        // Unknown values are passed through unchanged, never silently remapped.
        assertEquals("SomethingElse", ProviderModelSelectionSupport.normalizeProviderLabel("SomethingElse"));
    }

    @Test
    public void testDisplayLabelsExposeOriginWithoutLosingIdentifier() {
        assertEquals("[OLLAMA] llama3.2:3b", ProviderModelSelectionSupport.displayLabel(ollama("llama3.2:3b")));
        assertEquals("[EVO NATIVE] my-model.evo",
                ProviderModelSelectionSupport.displayLabel(evoNative("my-model.evo")));
        assertEquals("[LLAMA-CPP] evo", ProviderModelSelectionSupport.displayLabel(llamaCpp("evo")));
    }

    @Test
    public void testSelectionResolutionPreservesModelWhenStillAvailable() {
        List<LocalModelDescriptor> models = new ArrayList<>();
        models.add(ollama("llama3.2:3b"));
        models.add(evoNative("my-model.evo"));

        // Match by exact identifier.
        assertEquals(1, ProviderModelSelectionSupport.resolveSelectionIndex(models, "evo-native:my-model.evo"));
        // Match by plain name (cross-provider switch, e.g. ENR -> Ollama).
        assertEquals(0, ProviderModelSelectionSupport.resolveSelectionIndex(models, "llama3.2:3b"));
        // Match by display label.
        assertEquals(1, ProviderModelSelectionSupport.resolveSelectionIndex(models, "[EVO NATIVE] my-model.evo"));
        // Nothing matches -> no selection carried over.
        assertEquals(-1, ProviderModelSelectionSupport.resolveSelectionIndex(models, "gemma2:2b"));
        assertEquals(-1, ProviderModelSelectionSupport.resolveSelectionIndex(models, ""));
        assertEquals(-1, ProviderModelSelectionSupport.resolveSelectionIndex(models, null));
        assertEquals(-1, ProviderModelSelectionSupport.resolveSelectionIndex(List.of(), "llama3.2:3b"));
    }

    @Test
    public void testDedupeByIdRemovesDuplicatesPreservingOrder() {
        List<LocalModelDescriptor> models = new ArrayList<>();
        models.add(ollama("a"));
        models.add(ollama("a"));
        models.add(evoNative("b.evo"));
        models.add(ollama("a"));
        models.add(ollama("c"));

        List<LocalModelDescriptor> unique = ProviderModelSelectionSupport.dedupeById(models);

        assertEquals(3, unique.size());
        assertEquals("a", unique.get(0).id());
        assertEquals("evo-native:b.evo", unique.get(1).id());
        assertEquals("c", unique.get(2).id());
        assertEquals(List.of(), ProviderModelSelectionSupport.dedupeById(null));
        assertEquals(List.of(), ProviderModelSelectionSupport.dedupeById(List.of()));
    }

    @Test
    public void testDedupeByIdPreservesDistinctIdsSharingADisplayName() {
        // Different providers can register models with the same human-readable name;
        // they are distinct identities and must never be merged by name.
        List<LocalModelDescriptor> models = new ArrayList<>();
        models.add(new LocalModelDescriptor("ollama:my-model", "my-model",
                LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", true));
        models.add(new LocalModelDescriptor("evo-native:my-model", "my-model",
                LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", true));
        models.add(new LocalModelDescriptor("llama-cpp:my-model", "my-model",
                LocalModelDescriptor.ORIGIN_LLAMA_CPP, "llama-cpp", true));

        List<LocalModelDescriptor> unique = ProviderModelSelectionSupport.dedupeById(models);

        assertEquals(3, unique.size());
        assertTrue(unique.stream().anyMatch(m -> "ollama:my-model".equals(m.id())));
        assertTrue(unique.stream().anyMatch(m -> "evo-native:my-model".equals(m.id())));
        assertTrue(unique.stream().anyMatch(m -> "llama-cpp:my-model".equals(m.id())));
    }

    @Test
    public void testDedupeByIdPreservesEntireLargeModelList() {
        int ollamaCount = 44;
        List<LocalModelDescriptor> models = new ArrayList<>();
        for (int i = 0; i < ollamaCount; i++) {
            String id = "ollama:model-" + i;
            models.add(new LocalModelDescriptor(id, "model-" + i,
                    LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", true));
        }
        // Mixed formats and origins must all survive alongside the Ollama set.
        models.add(new LocalModelDescriptor("evo-native:native.evo", "native.evo",
                LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", false));
        models.add(new LocalModelDescriptor("llama-cpp:native.gguf", "native.gguf",
                LocalModelDescriptor.ORIGIN_LLAMA_CPP, "llama-cpp", false));

        List<LocalModelDescriptor> unique = ProviderModelSelectionSupport.dedupeById(models);

        assertEquals(ollamaCount + 2, unique.size());
    }

    @Test
    public void testDedupeByIdNeverFiltersUnavailableModels() {
        // Visibility must not depend on load/readiness state: an unloaded model is
        // still visible in the combo and only fails at the inference layer.
        List<LocalModelDescriptor> models = new ArrayList<>();
        models.add(new LocalModelDescriptor("ollama:loaded", "loaded",
                LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", true));
        models.add(new LocalModelDescriptor("ollama:unloaded", "unloaded",
                LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", false));

        List<LocalModelDescriptor> unique = ProviderModelSelectionSupport.dedupeById(models);

        assertEquals(2, unique.size());
        assertTrue(unique.stream().anyMatch(m -> "ollama:unloaded".equals(m.id()) && !m.available()));
    }

    @Test
    public void testProviderSwitchingDoesNotCarryIncompatibleSelections() {
        // ENR-only native model must not resolve against an Ollama-only list.
        List<LocalModelDescriptor> ollamaModels = List.of(ollama("llama3.2:3b"), ollama("gemma2:2b"));
        assertEquals(-1, ProviderModelSelectionSupport.resolveSelectionIndex(ollamaModels, "evo-native:x.evo"));

        // An Ollama model selected under ENR carries over to the Ollama provider by
        // name — also when the stored id still carries the ENR provider prefix.
        assertEquals(0, ProviderModelSelectionSupport.resolveSelectionIndex(ollamaModels, "ollama:llama3.2:3b"));
        assertEquals(0, ProviderModelSelectionSupport.resolveSelectionIndex(ollamaModels, "llama3.2:3b"));

        List<LocalModelDescriptor> enrModels = List.of(
                new LocalModelDescriptor("ollama:llama3.2:3b", "llama3.2:3b",
                        LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", true),
                evoNative("x.evo"));
        int carried = ProviderModelSelectionSupport.resolveSelectionIndex(enrModels, "llama3.2:3b");
        assertEquals(0, carried);
        assertEquals("ollama:llama3.2:3b", enrModels.get(carried).id());
    }

    @Test
    public void testPlainNameStripsProviderPrefixes() {
        assertEquals("llama3.2:3b", LocalModelDescriptor.plainName("ollama:llama3.2:3b"));
        assertEquals("x.evo", LocalModelDescriptor.plainName("evo-native:x.evo"));
        assertEquals("evo", LocalModelDescriptor.plainName("llama-cpp:evo"));
        assertEquals("plain", LocalModelDescriptor.plainName("plain"));
        assertEquals("", LocalModelDescriptor.plainName(null));
    }

    // ------------------------------------------------------------------
    // Most-used section, separator, provider grouping and date ordering
    // ------------------------------------------------------------------

    private static LocalModelDescriptor dated(String id, String name, String origin,
            String engine, long modifiedAt) {
        return new LocalModelDescriptor(id, name, origin, engine, true, modifiedAt);
    }

    private static ProviderModelSelectionSupport.ModelUsage usage(int count, long lastUsedAt) {
        return new ProviderModelSelectionSupport.ModelUsage(count, lastUsedAt);
    }

    @Test
    public void testUsageKeyNormalizesProviderDiscoveryVariants() {
        assertEquals("ollama|llama3.2:3b",
                LocalModelDescriptor.usageKey("ollama:llama3.2:3b", LocalModelDescriptor.ORIGIN_OLLAMA));
        assertEquals("ollama|llama3.2:3b",
                LocalModelDescriptor.usageKey("llama3.2:3b", LocalModelDescriptor.ORIGIN_OLLAMA));
        assertEquals("ollama|model-a",
                LocalModelDescriptor.usageKey("ollama:model-a:latest", LocalModelDescriptor.ORIGIN_OLLAMA));
        assertEquals("evo-native|foo.evo",
                LocalModelDescriptor.usageKey("evo-native:foo.evo", LocalModelDescriptor.ORIGIN_EVO_NATIVE));
        assertEquals("evo-native|foo.evo",
                LocalModelDescriptor.usageKey("foo.evo", LocalModelDescriptor.ORIGIN_EVO_NATIVE));
        assertEquals("llama-cpp|foo",
                LocalModelDescriptor.usageKey("llama-cpp:foo.gguf", LocalModelDescriptor.ORIGIN_LLAMA_CPP));
        assertEquals("llama-cpp|foo",
                LocalModelDescriptor.usageKey("foo", LocalModelDescriptor.ORIGIN_LLAMA_CPP));
    }

    @Test
    public void testComboOrdersMostUsedThenSeparatorThenGroupedOthersByDate() {
        List<LocalModelDescriptor> models = new ArrayList<>(List.of(
                dated("ollama:used-a", "used-a", LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", 10),
                dated("evo-native:used-b.evo", "used-b.evo", LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", 10),
                dated("ollama:used-c", "used-c", LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", 10),
                dated("ollama:old", "old", LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", 100),
                dated("ollama:new", "new", LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", 300),
                dated("evo-native:n-old.evo", "n-old.evo", LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", 50),
                dated("evo-native:n-new.evo", "n-new.evo", LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", 400),
                dated("llama-cpp:g-old.gguf", "g-old.gguf", LocalModelDescriptor.ORIGIN_LLAMA_CPP, "llama-cpp", 10),
                dated("llama-cpp:g-new.gguf", "g-new.gguf", LocalModelDescriptor.ORIGIN_LLAMA_CPP, "llama-cpp", 200)));
        Map<String, ProviderModelSelectionSupport.ModelUsage> usage = new java.util.HashMap<>();
        usage.put("ollama|used-a", usage(2, 200));
        usage.put("evo-native|used-b.evo", usage(2, 300));
        usage.put("ollama|used-c", usage(1, 100));

        List<ProviderModelSelectionSupport.ComboEntry> entries =
                ProviderModelSelectionSupport.buildComboEntries(models, usage);

        assertEquals(10, entries.size());
        // Most used: count desc, then lastUsed desc.
        assertEquals("[EVO NATIVE] used-b.evo", entries.get(0).label());
        assertEquals("[OLLAMA] used-a", entries.get(1).label());
        assertEquals("[OLLAMA] used-c", entries.get(2).label());
        // Separator.
        assertTrue(entries.get(3).isSeparator());
        assertEquals(ProviderModelSelectionSupport.MODEL_SEPARATOR, entries.get(3).label());
        // Others grouped by provider (OLLAMA, EVO NATIVE, LLAMA-CPP) and newest first.
        assertEquals("[OLLAMA] new", entries.get(4).label());
        assertEquals("[OLLAMA] old", entries.get(5).label());
        assertEquals("[EVO NATIVE] n-new.evo", entries.get(6).label());
        assertEquals("[EVO NATIVE] n-old.evo", entries.get(7).label());
        assertEquals("[LLAMA-CPP] g-new.gguf", entries.get(8).label());
        assertEquals("[LLAMA-CPP] g-old.gguf", entries.get(9).label());
        // Every model appears exactly once across both sections.
        long nonSeparators = entries.stream().filter(e -> !e.isSeparator()).count();
        assertEquals(models.size(), nonSeparators);
    }

    @Test
    public void testComboLimitsMostUsedToFiveAndMovesRemainderToOthers() {
        List<LocalModelDescriptor> models = new ArrayList<>();
        Map<String, ProviderModelSelectionSupport.ModelUsage> usage = new java.util.HashMap<>();
        for (int i = 1; i <= 6; i++) {
            String id = "ollama:model-" + i;
            models.add(dated(id, "model-" + i, LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", i));
            usage.put("ollama|model-" + i, usage(i, i));
        }

        List<ProviderModelSelectionSupport.ComboEntry> entries =
                ProviderModelSelectionSupport.buildComboEntries(models, usage);

        assertEquals(7, entries.size());
        for (int i = 0; i < 5; i++) {
            assertEquals("[OLLAMA] model-" + (6 - i), entries.get(i).label());
        }
        assertTrue(entries.get(5).isSeparator());
        // Sixth most-used model falls into the regular section.
        assertEquals("[OLLAMA] model-1", entries.get(6).label());
    }

    @Test
    public void testComboOrdersOthersByEmbeddedModelNameDateBeforeFileDate() {
        // All files share an identical mtime (e.g. a bulk copy); the embedded
        // canonical model-name timestamps must decide the order (newest first).
        List<LocalModelDescriptor> models = List.of(
                dated("evo-native:evo-aaa-v15000-e512-l8-h8-01122026-193032.evo",
                        "evo-aaa-v15000-e512-l8-h8-01122026-193032.evo",
                        LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", 1000L),
                dated("evo-native:evo-aaa-v4736-e128-l7-h2-09122026-121334.evo",
                        "evo-aaa-v4736-e128-l7-h2-09122026-121334.evo",
                        LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", 1000L),
                dated("evo-native:evo-aaa-v4736-e512-l3-h8-11122026-194252.evo",
                        "evo-aaa-v4736-e512-l3-h8-11122026-194252.evo",
                        LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", 1000L));

        List<ProviderModelSelectionSupport.ComboEntry> entries =
                ProviderModelSelectionSupport.buildComboEntries(models, Map.of());

        assertEquals(3, entries.size());
        assertEquals("[EVO NATIVE] evo-aaa-v4736-e512-l3-h8-11122026-194252.evo",
                entries.get(0).label());
        assertEquals("[EVO NATIVE] evo-aaa-v4736-e128-l7-h2-09122026-121334.evo",
                entries.get(1).label());
        assertEquals("[EVO NATIVE] evo-aaa-v15000-e512-l8-h8-01122026-193032.evo",
                entries.get(2).label());
    }

    @Test
    public void testComboWithoutUsageHasNoMostUsedSectionOrSeparator() {
        List<LocalModelDescriptor> models = List.of(
                dated("ollama:old", "old", LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", 100),
                dated("ollama:new", "new", LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", 300));

        List<ProviderModelSelectionSupport.ComboEntry> entries =
                ProviderModelSelectionSupport.buildComboEntries(models, Map.of());

        assertEquals(2, entries.size());
        assertTrue(entries.stream().noneMatch(ProviderModelSelectionSupport.ComboEntry::isSeparator));
        assertEquals("[OLLAMA] new", entries.get(0).label());
        assertEquals("[OLLAMA] old", entries.get(1).label());
    }

    @Test
    public void testComboSelectionResolutionSkipsSeparatorRow() {
        List<LocalModelDescriptor> models = List.of(
                dated("ollama:used", "used", LocalModelDescriptor.ORIGIN_OLLAMA, "ollama", 10),
                dated("evo-native:other.evo", "other.evo", LocalModelDescriptor.ORIGIN_EVO_NATIVE, "evo native", 20));
        Map<String, ProviderModelSelectionSupport.ModelUsage> usage = Map.of(
                "ollama|used", usage(3, 100));

        List<ProviderModelSelectionSupport.ComboEntry> entries =
                ProviderModelSelectionSupport.buildComboEntries(models, usage);

        assertEquals(3, entries.size());
        assertTrue(entries.get(1).isSeparator());
        assertEquals(0, ProviderModelSelectionSupport.resolveComboSelectionIndex(entries, "ollama:used"));
        // Resolving an "other" model must skip the separator index.
        assertEquals(2, ProviderModelSelectionSupport.resolveComboSelectionIndex(entries, "evo-native:other.evo"));
        assertEquals(2, ProviderModelSelectionSupport.resolveComboSelectionIndex(entries, "[EVO NATIVE] other.evo"));
        // The separator text is never treated as a model selection.
        assertEquals(-1, ProviderModelSelectionSupport.resolveComboSelectionIndex(
                entries, ProviderModelSelectionSupport.MODEL_SEPARATOR));
        assertEquals(0, ProviderModelSelectionSupport.firstSelectableIndex(entries));
    }
}
