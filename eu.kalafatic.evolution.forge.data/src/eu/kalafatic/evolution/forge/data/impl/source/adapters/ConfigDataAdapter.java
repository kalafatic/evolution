package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.CanonicalSampleMetadata;
import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;
import eu.kalafatic.evolution.forge.data.api.source.StreamingDatasetSourceAdapter;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Structured configuration/config-like text adapter for YAML, TOML, INI and properties.
 * Preserves field names and hierarchy as structured {@code key.path: value} lines rather
 * than flattening records without keys. (This is a structural key-value extraction, not a
 * full YAML/TOML validator; malformed lines are preserved verbatim with a warning.)
 */
public class ConfigDataAdapter implements StreamingDatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        String ext = AdapterSupport.ext(f);
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        return ext.equals("yaml") || ext.equals("yml") || ext.equals("toml")
                || ext.equals("ini") || ext.equals("properties") || ext.equals("conf")
                || "YAML".equals(type) || "TOML".equals(type);
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        String format = f != null ? AdapterSupport.ext(f) : "yaml";
        return AdapterSupport.inspect(item, "ConfigDataAdapter", format,
                CanonicalSampleMetadata.guessMime(format), true, "Structured config document");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        List<NormalizedSample> samples = new ArrayList<>();
        File file = new File(item.getPath());
        if (!file.isFile()) return samples;
        String ext = AdapterSupport.ext(file);
        boolean tomlIni = ext.equals("toml") || ext.equals("ini") || ext.equals("conf");
        List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder();
        List<String> stackKeys = new ArrayList<>();
        List<Integer> stackIndents = new ArrayList<>();
        String section = "";
        int keys = 0, warnings = 0;
        for (String raw : lines) {
            String line = raw.replace("\r", "");
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) continue;
            if (tomlIni) {
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    section = trimmed.substring(1, trimmed.length() - 1).trim();
                    out.append("\n[").append(section).append("]\n");
                    keys++;
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq > 0) {
                    String key = trimmed.substring(0, eq).trim();
                    String val = trimmed.substring(eq + 1).trim();
                    out.append(section.isEmpty() ? key : section + "." + key).append(": ").append(val).append('\n');
                    keys++;
                } else {
                    out.append(trimmed).append('\n');
                    warnings++;
                }
            } else {
                int indent = 0;
                while (indent < raw.length() && Character.isWhitespace(raw.charAt(indent))) indent++;
                if (trimmed.startsWith("- ")) {
                    String itemVal = trimmed.substring(2).trim();
                    String parent = stackKeys.isEmpty() ? "" : String.join(".", stackKeys);
                    out.append(parent.isEmpty() ? "" : parent + ".").append("[]: ").append(itemVal).append('\n');
                    keys++;
                    continue;
                }
                while (!stackIndents.isEmpty() && indent <= stackIndents.get(stackIndents.size() - 1)) {
                    stackKeys.remove(stackKeys.size() - 1);
                    stackIndents.remove(stackIndents.size() - 1);
                }
                int colon = trimmed.indexOf(':');
                if (colon > 0) {
                    String key = trimmed.substring(0, colon).trim();
                    String val = trimmed.substring(colon + 1).trim();
                    String path = stackKeys.isEmpty() ? key : String.join(".", stackKeys) + "." + key;
                    if (val.isEmpty()) {
                        stackKeys.add(key);
                        stackIndents.add(indent);
                        keys++;
                    } else {
                        out.append(path).append(": ").append(val).append('\n');
                        keys++;
                    }
                } else {
                    String parent = stackKeys.isEmpty() ? "" : String.join(".", stackKeys);
                    out.append(parent.isEmpty() ? "" : parent + ".").append(": ").append(trimmed).append('\n');
                    warnings++;
                }
            }
        }
        String text = out.toString().trim();
        if (text.isEmpty()) return samples;
        NormalizedSample sample = AdapterSupport.textSample(text, file, ext, null, warnings == 0 ? 0.95 : 0.8,
                null, AdapterSupport.map("structure", Map.of("keys", keys, "format", ext)));
        CanonicalSampleMetadata.addTransformation(sample, "config-structure-preserve");
        if (warnings > 0) {
            CanonicalSampleMetadata.addWarning(sample, warnings + " unstructured config line(s) preserved verbatim");
        }
        samples.add(sample);
        context.log("[forge.dataset] [ConfigDataAdapter] Parsed " + file.getName() + ": keys=" + keys
                + " warnings=" + warnings);
        return samples;
    }

    @Override
    public void stream(DatasetItem item, DatasetPreparationContext context,
                       java.util.function.Consumer<NormalizedSample> sink) throws Exception {
        for (NormalizedSample s : convert(item, context)) {
            if (s != null) LargeDocumentChunker.splitAndEmit(s, sink);
        }
    }
}
