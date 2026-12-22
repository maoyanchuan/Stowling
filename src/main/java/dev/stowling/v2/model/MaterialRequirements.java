package dev.stowling.v2.model;

import com.google.gson.JsonParser;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static dev.stowling.v2.model.ResourceType.CATEGORY_ZONE;
import static dev.stowling.v2.model.ResourceType.FOLDER;
import static dev.stowling.v2.model.ResourceType.REGION;
import static dev.stowling.v2.model.ResourceType.WAREHOUSE;

public final class MaterialRequirements {
    public static final String MODULE = "COLLECT_SCHEMATIC_MATERIALS";
    public static final String SOURCE_ZONE_REF = "sourceZoneRef";
    public static final String SOURCE_ZONE_REFS = "sourceZoneRefs";
    public static final java.util.Set<ResourceType> MATERIAL_SOURCES =
            java.util.Set.of(REGION, CATEGORY_ZONE, FOLDER, WAREHOUSE);

    public static List<ResourceReference> sources(Map<String, String> parameters) {
        String single = parameters.get(SOURCE_ZONE_REF);
        String multiple = parameters.get(SOURCE_ZONE_REFS);
        if (single != null && multiple != null) throw new IllegalArgumentException("取货来源重复设置");
        var refs = multiple != null ? ContainerCacheRefresh.readReferences(multiple)
                : single == null || single.isBlank() ? List.<ResourceReference>of()
                : List.of(ResourceReference.parse(single));
        if (refs.stream().anyMatch(ref -> !MATERIAL_SOURCES.contains(ref.type()))) {
            throw new IllegalArgumentException("材料取货来源必须是分类区、普通区域、仓库或文件夹");
        }
        return refs;
    }

    public static final String DELIVERY_MODE = "deliveryMode";
    public enum DeliveryMode { INDEPENDENT, TOP_UP, APPEND }

    public static DeliveryMode deliveryMode(Map<String, String> parameters) {
        try {
            return DeliveryMode.valueOf(parameters.getOrDefault(DELIVERY_MODE, "TOP_UP"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("材料交付模式无效", e);
        }
    }

    public static final String MANUAL = "manualMaterials";
    public static final String PARAMETER = "materials";
    public static final String BOXED_DELIVERY = "boxedDelivery";
    public static final String SINGLE_MATERIAL_BOXES = "singleMaterialBoxes";

    public static RegionStorageMode defaultStorageMode(Map<String, String> parameters) {
        if (!Boolean.parseBoolean(parameters.get(BOXED_DELIVERY))) return RegionStorageMode.NORMAL;
        return Boolean.parseBoolean(parameters.get(SINGLE_MATERIAL_BOXES))
                ? RegionStorageMode.BOX_PURE : RegionStorageMode.BOX_MIXED;
    }
    public static final String ICE_INSTEAD_OF_WATER = "iceInsteadOfWater";
    public static final String SKIP_WATER_BUCKETS = "skipWaterBuckets";
    public static final String SKIP_LAVA = "skipLava";
    public static final String COLLECT_SHULKER_BOXES = "collectShulkerBoxes";
    public static final String COLLECT_MINECARTS = "collectMinecarts";
    public static final String WATER_BOTTLE = "minecraft:potion[water]";
    private static final Pattern ITEM_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final int MAX_LENGTH = 56_000;

    private MaterialRequirements() {
    }

    public static boolean isCollectionTask(List<TaskStep> steps) {
        return steps.size() == 1 && MODULE.equals(steps.getFirst().moduleId());
    }

    public static Map<String, Integer> forCollection(Map<String, String> parameters) {
        String manual = parameters.get(MANUAL);
        String projection = parameters.get(PARAMETER);
        if (manual == null) return filtered(parameters, parse(projection));
        var items = new LinkedHashMap<>(filtered(parameters,
                "{}".equals(projection) ? Map.of() : parse(projection)));
        try {
            parse(manual).forEach((id, count) -> {
                if (id.equals(WATER_BOTTLE) || dev.stowling.automation.ItemIdentity.isBox(id)) {
                    throw new IllegalArgumentException("手动清单不支持投影水瓶或潜影盒");
                }
                items.merge(id, count, Math::addExact);
            });
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("材料合计数量过大", e);
        }
        return java.util.Collections.unmodifiableMap(items);
    }

    private static Map<String, Integer> filtered(Map<String, String> parameters, Map<String, Integer> original) {
        boolean ice = Boolean.parseBoolean(parameters.get(ICE_INSTEAD_OF_WATER));
        boolean skipWater = Boolean.parseBoolean(parameters.get(SKIP_WATER_BUCKETS));
        // Older tasks used a single setting for the ice substitution and the lava exclusion.
        boolean skipLava = Boolean.parseBoolean(
                parameters.getOrDefault(SKIP_LAVA, Boolean.toString(ice)));
        boolean collectShulkerBoxes = Boolean.parseBoolean(
                parameters.getOrDefault(COLLECT_SHULKER_BOXES, "true"));
        boolean collectMinecarts = Boolean.parseBoolean(
                parameters.getOrDefault(COLLECT_MINECARTS, "true"));
        if (ice && skipWater) {
            throw new IllegalArgumentException("用普通冰代替水桶和不收集水桶不能同时开启");
        }
        if (!ice && !skipWater && !skipLava && collectShulkerBoxes && collectMinecarts) {
            return original;
        }
        Map<String, Integer> requested = new LinkedHashMap<>(original);
        Integer waterBuckets = ice || skipWater ? requested.remove("minecraft:water_bucket") : null;
        if (skipLava) {
            requested.remove("minecraft:lava_bucket");
        }
        if (!collectShulkerBoxes) {
            requested.keySet().removeIf(id -> id.equals("minecraft:shulker_box")
                    || id.startsWith("minecraft:") && id.endsWith("_shulker_box"));
        }
        if (!collectMinecarts) {
            requested.keySet().removeIf(id -> id.equals("minecraft:minecart")
                    || id.startsWith("minecraft:") && id.endsWith("_minecart"));
        }
        if (ice && waterBuckets != null) {
            try {
                requested.merge("minecraft:ice", waterBuckets, Math::addExact);
            } catch (ArithmeticException exception) {
                throw new IllegalArgumentException("替换后的普通冰数量过大", exception);
            }
        }
        return java.util.Collections.unmodifiableMap(requested);
    }

    public static int reserveBoxes(Map<String, Integer> remaining, Map<String, Integer> contents,
            int available) {
        if (contents.isEmpty()) {
            return 0;
        }
        int count = available;
        for (var entry : contents.entrySet()) {
            count = Math.min(count, remaining.getOrDefault(entry.getKey(), 0) / entry.getValue());
        }
        int reserved = count;
        contents.forEach((material, amount) -> remaining.computeIfPresent(material,
                (ignored, left) -> left - amount * reserved));
        return reserved;
    }

    public static boolean canDeliverBox(String material, Map<String, Integer> remaining,
            Map<String, Integer> contents, boolean full, boolean hasLooseOrPartial) {
        if (contents.size() != 1 || !contents.containsKey(material)) {
            return false;
        }
        int count = contents.get(material);
        int needed = remaining.getOrDefault(material, 0);
        return full ? count <= needed : !hasLooseOrPartial && count == needed;
    }

    public static Map<String, Integer> parse(String value) {
        try {
            if (value == null || value.length() > MAX_LENGTH) {
                throw new IllegalArgumentException();
            }
            var object = JsonParser.parseString(value).getAsJsonObject();
            Map<String, Integer> items = new LinkedHashMap<>();
            for (var entry : object.entrySet()) {
                String id = entry.getKey();
                var count = entry.getValue().getAsJsonPrimitive();
                if ((!ITEM_ID.matcher(id).matches() && !WATER_BOTTLE.equals(id))
                        || !count.isNumber() || count.getAsBigDecimal().intValueExact() < 1) {
                    throw new IllegalArgumentException();
                }
                items.put(id, count.getAsInt());
            }
            if (!items.isEmpty()) {
                return java.util.Collections.unmodifiableMap(items);
            }
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("投影材料清单无效或过大");
        }
        throw new IllegalArgumentException("投影材料清单为空");
    }
}
