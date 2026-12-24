package eu.kalafatic.evolution.view.editors.pages.aichat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import eu.kalafatic.evolution.controller.orchestration.llm.LlmRouter;
import eu.kalafatic.evolution.controller.orchestration.llm.LocalModelDescriptor;
import eu.kalafatic.evolution.forge.model.llm.ModelTimestamp;

/**
 * Pure selection/support logic for the AI Commander provider/model combos.
 *
 * <p>No SWT types and no UI state: everything here is unit-testable and shared by the
 * {@code ChatMgmtGroup} widgets. Provider selection is the authoritative source for
 * model discovery; this class only maps labels, formats display entries and resolves
 * which previously selected model (if any) survives a provider switch.</p>
 */
public final class ProviderModelSelectionSupport {

    /** Display labels of the supported local providers. */
    public static final String PROVIDER_OLLAMA = "Ollama";
    public static final String PROVIDER_LLAMA_CPP = "llama.cpp";
    public static final String PROVIDER_ENR = "EVO Native ENR";

    public static final String[] PROVIDER_ITEMS = { PROVIDER_OLLAMA, PROVIDER_LLAMA_CPP, PROVIDER_ENR };

    /** Non-selectable separator row between the most-used and other models. */
    public static final String MODEL_SEPARATOR = "------------------------";

    /** Number of models promoted into the most-used section. */
    public static final int MOST_USED_LIMIT = 5;

    /** Canonical provider grouping order for the non-most-used section. */
    private static final List<String> ORIGIN_GROUP_ORDER = List.of(
            LocalModelDescriptor.ORIGIN_OLLAMA,
            LocalModelDescriptor.ORIGIN_EVO_NATIVE,
            LocalModelDescriptor.ORIGIN_LLAMA_CPP);

    private ProviderModelSelectionSupport() {
    }

    /** Persisted usage counters for one model. */
    public record ModelUsage(int count, long lastUsedAt) {
    }

    /**
     * One combo row: either a model entry or the non-selectable separator
     * ({@code model == null}).
     */
    public record ComboEntry(String label, LocalModelDescriptor model) {
        public boolean isSeparator() {
            return model == null;
        }
    }

    /**
     * Maps a persisted provider value onto one of the current provider combo items.
     * Handles the canonical labels, the lowercase engine ids produced by
     * {@code LlamaService#detectInferenceEngine} and legacy values persisted by
     * earlier AI Commander versions ({@code ENR}, {@code ENR-EVO Native},
     * {@code EVO Native}, {@code LLAMA-CPP}, {@code ollama}, …).
     *
     * @return The canonical provider label, or the input unchanged when unknown.
     */
    public static String normalizeProviderLabel(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        if (LlmRouter.isEnrEngine(value)) {
            return PROVIDER_ENR;
        }
        String lower = value.trim().toLowerCase();
        if (lower.contains("llama-cpp") || lower.contains("llama_cpp") || lower.contains("llama.cpp")
                || lower.equals("cpp")) {
            return PROVIDER_LLAMA_CPP;
        }
        if (lower.contains("evo native") || lower.contains("evo-native")
                || lower.contains("evo_native") || lower.equals("native")) {
            // Native EVO models are selected through the unified ENR provider.
            return PROVIDER_ENR;
        }
        if (lower.contains("ollama")) {
            return PROVIDER_OLLAMA;
        }
        return value;
    }

    /**
     * The canonical provider key ("ollama", "llama-cpp", "enr") for a provider label.
     */
    public static String providerKey(String label) {
        return LlmRouter.normalizeProviderKey(label);
    }

    /**
     * Builds the display entry for a discovered model, making its origin
     * distinguishable without losing the underlying identifier (kept in the
     * descriptor list parallel to the combo items).
     */
    public static String displayLabel(LocalModelDescriptor model) {
        if (model == null) {
            return "";
        }
        String rawOrigin = model.origin() == null ? "" : model.origin();
        String origin;
        switch (rawOrigin.toLowerCase(Locale.ROOT)) {
            case LocalModelDescriptor.ORIGIN_OLLAMA -> origin = "OLLAMA";
            case LocalModelDescriptor.ORIGIN_EVO_NATIVE -> origin = "EVO NATIVE";
            case LocalModelDescriptor.ORIGIN_LLAMA_CPP -> origin = "LLAMA-CPP";
            default -> origin = rawOrigin.toUpperCase(Locale.ROOT);
        }
        String name = model.name() == null || model.name().isBlank() ? model.id() : model.name();
        return "[" + origin + "] " + name;
    }

    /**
     * Builds the combo rows for the given discovered models:
     * <ol>
     *   <li>up to {@link #MOST_USED_LIMIT} most-used models (highest persisted usage
     *       count first, then most recently used, then newest),</li>
     *   <li>{@link #MODEL_SEPARATOR} when both sections are non-empty,</li>
     *   <li>the remaining models grouped by provider origin and ordered by model date
     *       (newest first) within each group.</li>
     * </ol>
     *
     * <p>When no model has persisted usage, the most-used section and separator are
     * omitted and all models appear in the grouped/date-ordered section.</p>
     *
     * @param models discovered models (deduplicated internally)
     * @param usageByKey persisted usage keyed by {@link LocalModelDescriptor#usageKey}
     * @return combo entries (model entries plus at most one separator)
     */
    public static List<ComboEntry> buildComboEntries(List<LocalModelDescriptor> models,
            Map<String, ModelUsage> usageByKey) {
        return buildComboEntries(models, usageByKey, MOST_USED_LIMIT);
    }

    /**
     * Same as {@link #buildComboEntries(List, Map)} with an explicit most-used limit.
     */
    public static List<ComboEntry> buildComboEntries(List<LocalModelDescriptor> models,
            Map<String, ModelUsage> usageByKey, int mostUsedLimit) {
        List<LocalModelDescriptor> unique = dedupeById(models);
        List<LocalModelDescriptor> mostUsed = new ArrayList<>();
        List<LocalModelDescriptor> others = new ArrayList<>();
        for (LocalModelDescriptor model : unique) {
            if (usageOf(model, usageByKey) != null) {
                mostUsed.add(model);
            } else {
                others.add(model);
            }
        }

        mostUsed.sort((a, b) -> {
            ModelUsage ua = usageOf(a, usageByKey);
            ModelUsage ub = usageOf(b, usageByKey);
            int cmp = Integer.compare(ub.count(), ua.count());
            if (cmp != 0) return cmp;
            cmp = Long.compare(ub.lastUsedAt(), ua.lastUsedAt());
            if (cmp != 0) return cmp;
            cmp = Long.compare(modelDateMillis(b), modelDateMillis(a));
            if (cmp != 0) return cmp;
            cmp = modelName(a).compareToIgnoreCase(modelName(b));
            if (cmp != 0) return cmp;
            return compareIds(a, b);
        });

        int limit = Math.max(0, mostUsedLimit);
        if (mostUsed.size() > limit) {
            // Models beyond the top limit are regular "other" models.
            others.addAll(mostUsed.subList(limit, mostUsed.size()));
            mostUsed = new ArrayList<>(mostUsed.subList(0, limit));
        }

        Map<String, List<LocalModelDescriptor>> byOrigin = new LinkedHashMap<>();
        for (LocalModelDescriptor model : others) {
            String origin = normalizeOrigin(model);
            byOrigin.computeIfAbsent(origin, k -> new ArrayList<>()).add(model);
        }

        List<String> groupOrder = new ArrayList<>(ORIGIN_GROUP_ORDER);
        List<String> extraOrigins = new ArrayList<>();
        for (String origin : byOrigin.keySet()) {
            if (!groupOrder.contains(origin)) {
                extraOrigins.add(origin);
            }
        }
        extraOrigins.sort(String.CASE_INSENSITIVE_ORDER);
        groupOrder.addAll(extraOrigins);

        List<LocalModelDescriptor> orderedOthers = new ArrayList<>();
        for (String origin : groupOrder) {
            List<LocalModelDescriptor> group = byOrigin.get(origin);
            if (group == null || group.isEmpty()) {
                continue;
            }
            group.sort((a, b) -> {
                int cmp = Long.compare(modelDateMillis(b), modelDateMillis(a));
                if (cmp != 0) return cmp;
                cmp = modelName(a).compareToIgnoreCase(modelName(b));
                if (cmp != 0) return cmp;
                return compareIds(a, b);
            });
            orderedOthers.addAll(group);
        }

        List<ComboEntry> entries = new ArrayList<>(mostUsed.size() + orderedOthers.size() + 1);
        for (LocalModelDescriptor model : mostUsed) {
            entries.add(new ComboEntry(displayLabel(model), model));
        }
        if (!mostUsed.isEmpty() && !orderedOthers.isEmpty()) {
            entries.add(new ComboEntry(MODEL_SEPARATOR, null));
        }
        for (LocalModelDescriptor model : orderedOthers) {
            entries.add(new ComboEntry(displayLabel(model), model));
        }
        return entries;
    }

    private static ModelUsage usageOf(LocalModelDescriptor model,
            Map<String, ModelUsage> usageByKey) {
        if (model == null || usageByKey == null || usageByKey.isEmpty()) {
            return null;
        }
        ModelUsage usage = usageByKey.get(
                LocalModelDescriptor.usageKey(model.id(), model.origin()));
        return usage != null && usage.count() > 0 ? usage : null;
    }

    private static String normalizeOrigin(LocalModelDescriptor model) {
        String origin = model == null || model.origin() == null
                ? "" : model.origin().trim().toLowerCase(Locale.ROOT);
        return origin.isEmpty() ? "unknown" : origin;
    }

    private static String modelName(LocalModelDescriptor model) {
        if (model == null) {
            return "";
        }
        return model.name() == null || model.name().isBlank() ? model.id() : model.name();
    }

    /**
     * Ordering date for a model: the timestamp embedded in the artifact name when
     * present (the canonical EVO model-name timestamp), otherwise the discovered
     * modified date (file mtime / Ollama {@code modified_at}).
     */
    private static long modelDateMillis(LocalModelDescriptor model) {
        if (model == null) {
            return 0L;
        }
        String name = model.name() == null || model.name().isBlank() ? model.id() : model.name();
        long embedded = ModelTimestamp.extractEpochMillis(name);
        return embedded > 0L ? embedded : model.modifiedAt();
    }

    private static int compareIds(LocalModelDescriptor a, LocalModelDescriptor b) {
        String idA = a == null || a.id() == null ? "" : a.id();
        String idB = b == null || b.id() == null ? "" : b.id();
        return idA.compareToIgnoreCase(idB);
    }

    /**
     * Resolves which combo row corresponds to a previously selected value, skipping
     * the non-selectable separator. Matching order: exact identifier, plain name,
     * display label.
     *
     * @return the index into {@code entries}, or -1 when nothing matches.
     */
    public static int resolveComboSelectionIndex(List<ComboEntry> entries,
            String previousSelection) {
        if (entries == null || entries.isEmpty()
                || previousSelection == null || previousSelection.isBlank()) {
            return -1;
        }
        String previous = previousSelection.trim();
        String previousPlain = LocalModelDescriptor.plainName(previous);
        for (int i = 0; i < entries.size(); i++) {
            ComboEntry entry = entries.get(i);
            if (entry == null || entry.model() == null) {
                continue;
            }
            LocalModelDescriptor model = entry.model();
            if (previous.equals(model.id()) || previous.equals(model.name())
                    || previous.equals(entry.label())
                    || previousPlain.equals(model.id()) || previousPlain.equals(model.name())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Returns the first selectable (non-separator) combo row index, or -1.
     */
    public static int firstSelectableIndex(List<ComboEntry> entries) {
        if (entries == null) {
            return -1;
        }
        for (int i = 0; i < entries.size(); i++) {
            ComboEntry entry = entries.get(i);
            if (entry != null && entry.model() != null) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Resolves which discovered model corresponds to a previously selected value.
     * Matching order: exact identifier, plain name, display label.
     *
     * @return The index into {@code models}, or -1 when nothing matches.
     */
    public static int resolveSelectionIndex(List<LocalModelDescriptor> models, String previousSelection) {
        if (models == null || models.isEmpty() || previousSelection == null || previousSelection.isBlank()) {
            return -1;
        }
        String previous = previousSelection.trim();
        String previousPlain = LocalModelDescriptor.plainName(previous);
        for (int i = 0; i < models.size(); i++) {
            LocalModelDescriptor m = models.get(i);
            if (previous.equals(m.id()) || previous.equals(m.name())
                    || previous.equals(displayLabel(m))
                    || previousPlain.equals(m.id()) || previousPlain.equals(m.name())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Removes duplicate model entries by identifier, preserving first-occurrence order.
     */
    public static List<LocalModelDescriptor> dedupeById(List<LocalModelDescriptor> models) {
        if (models == null || models.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, LocalModelDescriptor> unique = new LinkedHashMap<>();
        for (LocalModelDescriptor m : models) {
            if (m == null || m.id() == null || m.id().isBlank()) {
                continue;
            }
            unique.putIfAbsent(m.id(), m);
        }
        return new ArrayList<>(unique.values());
    }
}
