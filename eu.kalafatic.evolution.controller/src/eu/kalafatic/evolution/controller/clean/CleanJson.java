package eu.kalafatic.evolution.controller.clean;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Shared JSON/wire helpers for the unified CLEAN contract. JSON keys match the
 * EVO-Code, EVO-Studio and ENR CLEAN APIs so previews, execution results and
 * manifests are interchangeable across the family.
 */
public final class CleanJson {

    public static final int SETTINGS_RETENTION = 10;
    public static final int SCHEMA_VERSION = 1;

    private static final String SAFE_OPERATION_ID =
            "[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}";

    private CleanJson() {
    }

    public static String newOperationId() {
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
                .withZone(ZoneOffset.UTC).format(Instant.now());
        return "clean-" + stamp + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public static void validateOperationId(String operationId) {
        if (operationId == null || !operationId.matches(SAFE_OPERATION_ID)
                || operationId.contains("..")) {
            throw new IllegalArgumentException("Invalid CLEAN operation id");
        }
    }

    public static JSONObject itemJson(String category, String subCategory, String id,
            String location, long sizeBytes, long updatedAtMillis, String action,
            String reason) {
        JSONObject node = new JSONObject();
        node.put("category", category == null ? "" : category);
        node.put("subCategory", subCategory == null ? "" : subCategory);
        node.put("id", id == null ? "" : id);
        node.put("objectId", id == null ? "" : id);
        node.put("location", location == null ? "" : location);
        node.put("originalStorageLocation", location == null ? "" : location);
        node.put("sizeBytes", Math.max(0L, sizeBytes));
        node.put("updatedAtMillis", Math.max(0L, updatedAtMillis));
        node.put("action", action == null ? "" : action);
        node.put("reason", reason == null ? "" : reason);
        return node;
    }

    public static JSONObject itemJson(String category, String subCategory, String id,
            String location, long sizeBytes, long updatedAtMillis, CleanAction action,
            String reason) {
        return itemJson(category, subCategory, id, location, sizeBytes, updatedAtMillis,
                action == null ? "" : action.name(), reason);
    }

    public static JSONObject resultItemJson(String category, String subCategory, String id,
            String location, String action, String result, String failureReason) {
        JSONObject node = new JSONObject();
        node.put("category", category == null ? "" : category);
        node.put("subCategory", subCategory == null ? "" : subCategory);
        node.put("id", id == null ? "" : id);
        node.put("objectId", id == null ? "" : id);
        node.put("location", location == null ? "" : location);
        node.put("originalStorageLocation", location == null ? "" : location);
        node.put("action", action == null ? "" : action);
        node.put("result", result == null ? "" : result);
        node.put("failureReason", failureReason == null ? "" : failureReason);
        return node;
    }

    public static JSONObject categorySummary(String category, JSONArray items) {
        int retained = 0;
        int toDelete = 0;
        int blocked = 0;
        int excluded = 0;
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                switch (item.optString("action", "").toUpperCase(Locale.ROOT)) {
                    case "RETAIN" -> retained++;
                    case "DELETE" -> toDelete++;
                    case "BLOCK" -> blocked++;
                    case "EXCLUDE" -> excluded++;
                    default -> {
                    }
                }
            }
        }
        JSONObject node = new JSONObject();
        node.put("category", category == null ? "" : category);
        int found = retained + toDelete + blocked + excluded;
        node.put("found", found);
        node.put("retained", retained);
        node.put("toDelete", toDelete);
        node.put("blocked", blocked);
        node.put("excluded", excluded);
        node.put("items", items == null ? new JSONArray() : items);
        return node;
    }

    public static JSONObject emptyCategory(String category) {
        return categorySummary(category, new JSONArray());
    }

    /** Deterministic hash over category/item identity, action and location. */
    public static String planHash(String scope, JSONArray categories) {
        List<String> lines = new ArrayList<>();
        if (categories != null) {
            for (int c = 0; c < categories.length(); c++) {
                JSONObject category = categories.optJSONObject(c);
                if (category == null) {
                    continue;
                }
                String categoryName = category.optString("category", "");
                JSONArray items = category.optJSONArray("items");
                if (items == null) {
                    continue;
                }
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    lines.add(categoryName + "|" + item.optString("subCategory", "") + "|"
                            + item.optString("id", item.optString("objectId", "")) + "|"
                            + item.optString("action", "") + "|"
                            + item.optString("location", ""));
                }
            }
        }
        lines.sort(String::compareTo);
        String payload = (scope == null ? "" : scope) + "\n" + String.join("\n", lines);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            return Integer.toHexString(payload.hashCode());
        }
    }

    public static String planHashFromPreview(JSONObject preview) {
        if (preview == null) {
            return "";
        }
        String existing = preview.optString("planHash", "");
        if (!existing.isBlank()) {
            return existing;
        }
        return planHash(preview.optString("scope", "GLOBAL"),
                preview.optJSONArray("categories"));
    }

    /** Normalizes a remote preview payload into the Evolution CLEAN shape. */
    public static JSONObject normalizePreview(JSONObject raw, String expectedApplication) {
        if (raw == null) {
            throw new IllegalArgumentException("Empty CLEAN preview response");
        }
        JSONObject preview = new JSONObject(raw.toString());
        String application = preview.optString("application", expectedApplication);
        if (expectedApplication != null && !expectedApplication.isBlank()
                && !expectedApplication.equalsIgnoreCase(application)) {
            throw new IllegalArgumentException("CLEAN application mismatch: expected "
                    + expectedApplication + " but response was " + application);
        }
        preview.put("application", application);
        preview.put("scope", preview.optString("scope", "GLOBAL"));
        preview.put("settingsRetention", preview.optInt("settingsRetention",
                SETTINGS_RETENTION));
        JSONArray categories = preview.optJSONArray("categories");
        if (categories == null) {
            categories = new JSONArray();
            preview.put("categories", categories);
        }
        for (int c = 0; c < categories.length(); c++) {
            JSONObject category = categories.optJSONObject(c);
            if (category == null) {
                continue;
            }
            JSONArray items = category.optJSONArray("items");
            if (items == null) {
                items = new JSONArray();
                category.put("items", items);
            }
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String id = item.optString("id", item.optString("objectId", ""));
                item.put("id", id);
                item.put("objectId", id);
                String location = item.optString("location",
                        item.optString("originalStorageLocation", ""));
                item.put("location", location);
                item.put("originalStorageLocation", location);
                item.put("subCategory", item.optString("subCategory", ""));
                item.put("sizeBytes", item.optLong("sizeBytes", 0L));
                item.put("updatedAtMillis", item.optLong("updatedAtMillis", 0L));
                item.put("action", item.optString("action", "").toUpperCase(Locale.ROOT));
                item.put("reason", item.optString("reason", ""));
            }
            JSONObject normalized = categorySummary(
                    category.optString("category", ""), items);
            // Preserve any extra remote fields that do not conflict with counts.
            for (Object keyObject : category.keySet()) {
                String key = String.valueOf(keyObject);
                if (!normalized.has(key)) {
                    normalized.put(key, category.get(key));
                }
            }
            categories.put(c, normalized);
        }
        if (preview.optString("planHash", "").isBlank()) {
            preview.put("planHash", planHash(preview.optString("scope", "GLOBAL"), categories));
        }
        if (preview.optString("operationId", "").isBlank()) {
            throw new IllegalArgumentException("CLEAN preview response is missing operationId");
        }
        return preview;
    }

    public static JSONObject normalizeExecutionResult(JSONObject raw,
            String expectedApplication, String operationId) {
        if (raw == null) {
            throw new IllegalArgumentException("Empty CLEAN execute response");
        }
        JSONObject result = new JSONObject(raw.toString());
        String application = result.optString("application", expectedApplication);
        if (expectedApplication != null && !expectedApplication.isBlank()
                && !expectedApplication.equalsIgnoreCase(application)) {
            throw new IllegalArgumentException("CLEAN application mismatch: expected "
                    + expectedApplication + " but response was " + application);
        }
        result.put("application", application);
        if (operationId != null && result.optString("operationId", "").isBlank()) {
            result.put("operationId", operationId);
        }
        result.put("status", mapRemoteStatus(result.optString("status", "FAILED")));
        JSONArray items = result.optJSONArray("items");
        if (items == null) {
            items = new JSONArray();
            result.put("items", items);
        }
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) {
                continue;
            }
            String id = item.optString("id", item.optString("objectId", ""));
            item.put("id", id);
            item.put("objectId", id);
            item.put("subCategory", item.optString("subCategory", ""));
            item.put("location", item.optString("location",
                    item.optString("originalStorageLocation", "")));
            item.put("action", item.optString("action", "").toUpperCase(Locale.ROOT));
            item.put("result", item.optString("result", ""));
            item.put("failureReason", item.optString("failureReason", ""));
        }
        return result;
    }

    /** Maps family backend statuses (COMPLETED/PARTIAL/FAILED) to Evolution report statuses. */
    public static String mapRemoteStatus(String status) {
        if (status == null) {
            return "FAILED";
        }
        return switch (status.trim().toUpperCase(Locale.ROOT)) {
            case "COMPLETED", "SUCCESS" -> "SUCCESS";
            case "PARTIAL", "PARTIAL_SUCCESS" -> "PARTIAL_SUCCESS";
            case "FAILED" -> "FAILED";
            case "BLOCKED" -> "BLOCKED";
            case "UNAVAILABLE" -> "UNAVAILABLE";
            default -> "FAILED";
        };
    }

    /** Parses ISO-8601 / local date-time / epoch millis deterministically; invalid -> 0. */
    public static long parseTimestampMillis(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return 0L;
        }
        if (value instanceof Number number) {
            long millis = number.longValue();
            return millis > 0 ? millis : 0L;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(text));
        } catch (NumberFormatException ignored) {
            // not epoch millis
        }
        try {
            return Instant.parse(text).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // try offset / local
        }
        try {
            return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .toInstant().toEpochMilli();
        } catch (DateTimeParseException ignored) {
            // try local
        }
        try {
            return LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            return 0L;
        }
    }

    public static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second == null ? "" : second;
    }
}
