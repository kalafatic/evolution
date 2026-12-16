package eu.kalafatic.evolution.forge.data.impl.source.adapters;

import eu.kalafatic.evolution.forge.data.api.NormalizedSample;
import eu.kalafatic.evolution.forge.data.api.source.DatasetInspection;
import eu.kalafatic.evolution.forge.data.api.source.DatasetItem;
import eu.kalafatic.evolution.forge.data.api.source.DatasetPreparationContext;
import eu.kalafatic.evolution.forge.data.api.source.DatasetSourceAdapter;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Explicit placeholder for legacy binary Office formats (DOC/PPT/XLS). These formats require
 * a binary compound-file parser that is not part of the Java SE runtime; rather than reading
 * them as garbage UTF-8 text (the previous generic-text behaviour), this adapter recognizes
 * the formats and reports them as unsupported with a clear diagnostic. Structure-preserving
 * extraction is NOT implemented for these formats.
 */
public class LegacyOfficeAdapter implements DatasetSourceAdapter {

    @Override
    public boolean supports(DatasetItem item) {
        if (item == null || item.getPath() == null) return false;
        File f = new File(item.getPath());
        if (f.exists() && f.isDirectory()) return false;
        String ext = AdapterSupport.ext(f);
        String type = item.getType() != null ? item.getType().trim().toUpperCase(Locale.ROOT) : "";
        return ext.equals("doc") || ext.equals("ppt") || ext.equals("xls")
                || "DOC".equals(type) || "PPT".equals(type) || "XLS".equals(type);
    }

    @Override
    public DatasetInspection inspect(DatasetItem item) {
        File f = item != null && item.getPath() != null ? new File(item.getPath()) : null;
        boolean exists = f != null && f.isFile();
        return AdapterSupport.inspect(item, "LegacyOfficeAdapter",
                f != null ? AdapterSupport.ext(f) : "legacy-office", "application/msword", false,
                "Legacy binary Office format (doc/ppt/xls) is not supported: structure-preserving parser unavailable");
    }

    @Override
    public List<NormalizedSample> convert(DatasetItem item, DatasetPreparationContext context) throws Exception {
        context.log("[forge.dataset] [LegacyOfficeAdapter] Unsupported legacy binary Office file: "
                + item.getPath() + " (DOC/PPT/XLS extraction is not implemented; convert to DOCX/PPTX/XLSX)");
        return new ArrayList<>();
    }
}
