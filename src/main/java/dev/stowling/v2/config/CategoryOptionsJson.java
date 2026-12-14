package dev.stowling.v2.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Set;

/** Shared request/config shape validation; inactive rules remain editable drafts. */
public final class CategoryOptionsJson {
    private CategoryOptionsJson() {
    }

    public static void validate(JsonElement value) {
        if (value == null || value.isJsonNull()) return;
        JsonObject options = object(value, Set.of("scopeMode", "recognitionMode", "storageMethod",
                "noCacheLocation", "cacheDestination", "ignoreSupportBlock", "supportBlock",
                "bulkStacks", "bulkPercent", "arrangement", "ignoreMarkerPositions",
                "ignoredMarkerPositions", "ignoreRepeatedBlocks", "multiItemBindingsEnabled",
                "multiItemBindings", "unstackableOverflowRef",
                "refillLoose", "refillLooseFullBoxes", "perItemLooseStacks"));
        for (String key : Set.of("ignoreSupportBlock", "ignoreMarkerPositions",
                "ignoreRepeatedBlocks", "multiItemBindingsEnabled",
                "refillLoose", "refillLooseFullBoxes")) {
            primitive(options.get(key), "boolean");
        }
        for (String key : Set.of("scopeMode", "recognitionMode", "storageMethod",
                "noCacheLocation", "cacheDestination", "supportBlock", "unstackableOverflowRef")) {
            primitive(options.get(key), "string");
        }
        primitive(options.get("arrangement"), "string");
        integer(options.get("bulkPercent"));
        integer(options.get("bulkStacks"));
        if (present(options.get("bulkStacks"))) {
            int stacks = options.get("bulkStacks").getAsInt();
            if (stacks < 0 || stacks > 54) {
                throw new V2ValidationException("散货占比请填写 0 到 54 之间的整数组数");
            }
        }
        integer(options.get("perItemLooseStacks"));
        JsonElement positions = options.get("ignoredMarkerPositions");
        if (present(positions)) {
            if (!positions.isJsonArray()) fail();
            for (JsonElement point : positions.getAsJsonArray()) {
                if (!present(point)) fail();
                position(point, true);
            }
        }
        JsonElement bindings = options.get("multiItemBindings");
        if (!present(bindings)) return;
        if (!bindings.isJsonArray()) fail();
        for (JsonElement item : bindings.getAsJsonArray()) {
            JsonObject rule = object(item,
                    Set.of("name", "targetType", "markerId", "position", "itemIds", "expanded"));
            for (String key : Set.of("name", "targetType", "markerId", "itemIds")) {
                primitive(rule.get(key), "string");
            }
            primitive(rule.get("expanded"), "boolean");
            position(rule.get("position"), true);
        }
    }

    /** Migrates retired per-item packing and scan options when loading a saved zone. */
    public static void migrateLegacyPerItem(JsonObject zone) {
        JsonObject global = optionsObject(zone);
        boolean zoneEnabled = consumeLegacyBoolean(global, "perItemPackingEnabled");
        migrateOptions(global, zoneEnabled);
        migrateBindingsArray(zone.get("bindings"), zoneEnabled);
        JsonElement scan = zone.get("scan");
        if (scan != null && scan.isJsonObject()) {
            JsonObject scanObject = scan.getAsJsonObject();
            migrateBindingsArray(scanObject.get("templates"), zoneEnabled);
            migrateBindingsArray(scanObject.get("bindings"), zoneEnabled);
        }
    }

    private static void migrateBindingsArray(JsonElement raw, boolean zoneEnabled) {
        if (raw == null || !raw.isJsonArray()) return;
        for (JsonElement element : raw.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            JsonObject local = optionsObject(element.getAsJsonObject());
            consumeLegacyBoolean(local, "perItemPackingEnabled");
            migrateOptions(local, zoneEnabled);
        }
    }

    private static void migrateOptions(JsonObject options, boolean zoneEnabled) {
        consumeLegacyBoolean(options, "scanSkipEmptyMarkerGroups");
        consumeLegacyBoolean(options, "scanRoleSlotRecognition");
        consumeLegacyBoolean(options, "unstackablePerItemPacking");
        boolean selected = consumeLegacyBoolean(options, "perItemPackingSelected");
        if (options != null && zoneEnabled && selected) {
            options.addProperty("storageMethod", "per-item");
        }
    }

    private static boolean consumeLegacyBoolean(JsonObject options, String key) {
        if (options == null || !options.has(key)) return false;
        JsonElement value = options.remove(key);
        primitive(value, "boolean");
        return value != null && !value.isJsonNull() && value.getAsBoolean();
    }

    private static JsonObject optionsObject(JsonObject parent) {
        JsonElement value = parent == null ? null : parent.get("categoryOptions");
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    static JsonObject object(JsonElement value, Set<String> fields) {
        if (!present(value) || !value.isJsonObject()) {
            throw new V2ValidationException("分类区设置必须使用对象");
        }
        JsonObject result = value.getAsJsonObject();
        if (!fields.containsAll(result.keySet())) {
            throw new V2ValidationException("分类区设置包含未知字段");
        }
        return result;
    }

    static void position(JsonElement value, boolean draft) {
        if (!present(value)) return;
        JsonObject point = object(value, Set.of("x", "y", "z"));
        for (String axis : Set.of("x", "y", "z")) {
            if (!draft && !present(point.get(axis))) fail();
            integer(point.get(axis));
        }
    }

    static void integer(JsonElement value) {
        if (!present(value)) return;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) fail();
        try {
            value.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException exception) {
            throw new V2ValidationException("分类区数值必须使用 32 位整数", exception);
        }
    }

    static void primitive(JsonElement value, String type) {
        if (!present(value)) return;
        if (!value.isJsonPrimitive()) fail();
        var primitive = value.getAsJsonPrimitive();
        if ("boolean".equals(type) ? !primitive.isBoolean() : !primitive.isString()) fail();
    }

    private static boolean present(JsonElement value) {
        return value != null && !value.isJsonNull();
    }

    private static void fail() {
        throw new V2ValidationException("分类区设置字段类型无效，请检查规则与整数坐标");
    }
}
