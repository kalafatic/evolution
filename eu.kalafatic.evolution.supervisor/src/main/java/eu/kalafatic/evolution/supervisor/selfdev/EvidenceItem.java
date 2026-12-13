package eu.kalafatic.evolution.supervisor.selfdev;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * One immutable, source-linked observation. Evidence is read-only; it records
 * origin, scope, timestamp, integrity hash and a normalized fingerprint used for
 * problem deduplication.
 */
public final class EvidenceItem {

    private String evidenceId;
    private String type;
    private String severity;
    private String source;
    private String location;
    private String summary;
    private String detail;
    private String fingerprint;
    private String integritySha256;
    private String timestamp;
    private Map<String, Object> attributes = new LinkedHashMap<>();

    public EvidenceItem() {
    }

    public static EvidenceItem of(EvidenceType type, String severity, String source, String location,
                                  String summary, String detail, String fingerprint,
                                  String integritySha256, Map<String, Object> attributes) {
        EvidenceItem item = new EvidenceItem();
        item.evidenceId = "evd-" + UUID.randomUUID();
        item.type = type == null ? EvidenceType.MISSING_SOURCE.name() : type.name();
        item.severity = severity == null || severity.isBlank()
                ? (type == null ? "INFO" : type.defaultSeverity()) : severity;
        item.source = source;
        item.location = location;
        item.summary = summary;
        item.detail = detail;
        item.fingerprint = fingerprint;
        item.integritySha256 = integritySha256;
        item.timestamp = Instant.now().toString();
        item.attributes = attributes == null ? new LinkedHashMap<>() : new LinkedHashMap<>(attributes);
        return item;
    }

    public String getEvidenceId() {
        return evidenceId;
    }

    public EvidenceType typeEnum() {
        try {
            return EvidenceType.valueOf(type);
        } catch (Exception e) {
            return EvidenceType.MISSING_SOURCE;
        }
    }

    public String getType() {
        return type;
    }

    public String getSeverity() {
        return severity;
    }

    public String getSource() {
        return source;
    }

    public String getLocation() {
        return location;
    }

    public String getSummary() {
        return summary;
    }

    public String getDetail() {
        return detail;
    }

    public String getFingerprint() {
        return fingerprint;
    }

    public String getIntegritySha256() {
        return integritySha256;
    }

    public String getTimestamp() {
        return timestamp;
    }

    public Map<String, Object> getAttributes() {
        return attributes;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("evidenceId", evidenceId);
        map.put("type", type);
        map.put("severity", severity);
        map.put("source", source);
        map.put("location", location);
        map.put("summary", summary);
        map.put("detail", detail);
        map.put("fingerprint", fingerprint);
        map.put("integritySha256", integritySha256);
        map.put("timestamp", timestamp);
        map.put("attributes", attributes);
        return map;
    }

    @SuppressWarnings("unchecked")
    public static EvidenceItem fromMap(Map<String, Object> map) {
        EvidenceItem item = new EvidenceItem();
        item.evidenceId = string(map.get("evidenceId"));
        item.type = string(map.get("type"));
        item.severity = string(map.get("severity"));
        item.source = string(map.get("source"));
        item.location = string(map.get("location"));
        item.summary = string(map.get("summary"));
        item.detail = string(map.get("detail"));
        item.fingerprint = string(map.get("fingerprint"));
        item.integritySha256 = string(map.get("integritySha256"));
        item.timestamp = string(map.get("timestamp"));
        Object attributes = map.get("attributes");
        if (attributes instanceof Map<?, ?> attributeMap) {
            item.attributes = new LinkedHashMap<>((Map<String, Object>) attributeMap);
        }
        return item;
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
