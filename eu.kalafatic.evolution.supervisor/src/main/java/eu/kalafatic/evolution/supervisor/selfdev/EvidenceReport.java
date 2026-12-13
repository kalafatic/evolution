package eu.kalafatic.evolution.supervisor.selfdev;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Result of one read-only observation pass. */
public final class EvidenceReport {

    private String reportId;
    private String workspace;
    private String sourceHead;
    private String generatedAt;
    private int scannedFiles;
    private boolean truncated;
    private List<EvidenceItem> items = new ArrayList<>();
    private List<String> missingSources = new ArrayList<>();
    private Map<String, Integer> countsByType = new LinkedHashMap<>();

    public EvidenceReport() {
    }

    public static EvidenceReport empty(String workspace) {
        EvidenceReport report = new EvidenceReport();
        report.reportId = "report-" + Instant.now().toEpochMilli();
        report.workspace = workspace;
        report.generatedAt = Instant.now().toString();
        return report;
    }

    public String getReportId() {
        return reportId;
    }

    public String getWorkspace() {
        return workspace;
    }

    public void setWorkspace(String workspace) {
        this.workspace = workspace;
    }

    public String getSourceHead() {
        return sourceHead;
    }

    public void setSourceHead(String sourceHead) {
        this.sourceHead = sourceHead;
    }

    public String getGeneratedAt() {
        return generatedAt;
    }

    public int getScannedFiles() {
        return scannedFiles;
    }

    public void setScannedFiles(int scannedFiles) {
        this.scannedFiles = scannedFiles;
    }

    public boolean isTruncated() {
        return truncated;
    }

    public void setTruncated(boolean truncated) {
        this.truncated = truncated;
    }

    public List<EvidenceItem> getItems() {
        return items;
    }

    public void setItems(List<EvidenceItem> items) {
        this.items = items == null ? new ArrayList<>() : items;
    }

    public void add(EvidenceItem item) {
        if (item != null) {
            items.add(item);
            countsByType.merge(item.getType(), 1, Integer::sum);
        }
    }

    public List<String> getMissingSources() {
        return missingSources;
    }

    public void addMissingSource(String source) {
        if (source != null && !source.isBlank()) {
            missingSources.add(source);
        }
    }

    public Map<String, Integer> getCountsByType() {
        return countsByType;
    }

    /** Evidence grouped by normalized fingerprint (deduplication input). */
    public Map<String, List<EvidenceItem>> byFingerprint() {
        Map<String, List<EvidenceItem>> grouped = new LinkedHashMap<>();
        for (EvidenceItem item : items) {
            if (item.getFingerprint() == null || item.getFingerprint().isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(item.getFingerprint(), key -> new ArrayList<>()).add(item);
        }
        return grouped;
    }

    public Map<String, Object> summary() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("reportId", reportId);
        map.put("workspace", workspace);
        map.put("sourceHead", sourceHead);
        map.put("generatedAt", generatedAt);
        map.put("scannedFiles", scannedFiles);
        map.put("truncated", truncated);
        map.put("evidenceCount", items.size());
        map.put("countsByType", countsByType);
        map.put("missingSources", missingSources);
        return map;
    }
}
