package dev.stowling.v2.model;

import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import static dev.stowling.v2.model.ResourceType.*;

/** Decodes the string parameters of the AUTO_CRAFT_RESTOCK action. */
public record CraftRestockConfig(List<ResourceReference> targets, List<Source> sources,
        ResourceReference workArea, ResourceReference craftingTable, ResourceReference craftingStand,
        ResourceReference stonecutter, ResourceReference stonecutterStand, ResourceReference boxPlacementArea,
        int maxBoxes, boolean continuous, ResourceReference emptyBoxSource, ResourceReference overflow,
        List<Integer> boxStages, int totalBoxes, boolean refreshOnStart) {
    public static final Set<String> PARAMETERS = Set.of("targetRefs", "sources", "workAreaRef",
            "craftingTableRef", "craftingStandRef", "stonecutterRef", "stonecutterStandRef",
            "boxPlacementAreaRef", "maxBoxes", "totalBoxes", "refreshMinutes", "refreshOnStart", "continuous", "emptyBoxSourceRef", "overflowRef", "boxStages");

    public CraftRestockConfig {
        if (maxBoxes < 1 || totalBoxes < 1) throw new IllegalArgumentException("合成上限必须是正整数");
        boxStages = List.copyOf(boxStages);
        int previous = 0;
        for (int stage : boxStages) {
            if (stage <= previous) throw new IllegalArgumentException("阶段盒数必须是依次递增的正整数");
            previous = stage;
        }
    }

    private static int limit(Map<String, String> params, String name, int fallback) {
        try {
            int value = Integer.parseInt(params.getOrDefault(name, Integer.toString(fallback)));
            if (value > 0) return value;
        } catch (NumberFormatException ignored) {
            // Report the same error for fractional and out-of-range limits.
        }
        throw new IllegalArgumentException(name + " 必须是正整数");
    }

    public CraftRestockConfig(List<ResourceReference> targets, List<Source> sources,
            ResourceReference workArea, ResourceReference craftingTable, ResourceReference craftingStand,
            ResourceReference stonecutter, ResourceReference stonecutterStand, ResourceReference boxPlacementArea,
            int maxBoxes, boolean continuous, ResourceReference emptyBoxSource, ResourceReference overflow) {
        this(targets, sources, workArea, craftingTable, craftingStand, stonecutter, stonecutterStand,
                boxPlacementArea, maxBoxes, continuous, emptyBoxSource, overflow, List.of(), 9);
    }

    public CraftRestockConfig(List<ResourceReference> targets, List<Source> sources,
            ResourceReference workArea, ResourceReference craftingTable, ResourceReference craftingStand,
            ResourceReference stonecutter, ResourceReference stonecutterStand, ResourceReference boxPlacementArea,
            int maxBoxes, boolean continuous, ResourceReference emptyBoxSource, ResourceReference overflow,
            List<Integer> boxStages, int totalBoxes) {
        this(targets, sources, workArea, craftingTable, craftingStand, stonecutter, stonecutterStand,
                boxPlacementArea, maxBoxes, continuous, emptyBoxSource, overflow, boxStages, totalBoxes, false);
    }

    private static List<Integer> readStages(String raw) {
        if (raw == null) return List.of();
        try {
            var stages = JsonParser.parseString(raw).getAsJsonArray();
            if (stages.isEmpty()) throw new IllegalArgumentException();
            var values = new ArrayList<Integer>();
            for (var stage : stages) {
                if (!stage.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException();
                values.add(Integer.parseInt(stage.getAsString()));
            }
            return values;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("阶段盒数必须是非空的正整数列表", e);
        }
    }

    public enum SourceKind {
        CHEST, WAREHOUSE, REGION, CATEGORY_ZONE, FOLDER;

        private static SourceKind legacyKind(ResourceReference ref) {
            return switch (ref.type()) {
                case COORDINATE -> CHEST;
                case REGION -> REGION;
                case WAREHOUSE -> WAREHOUSE;
                default -> throw new IllegalArgumentException("旧原料来源类型无效");
            };
        }
    }

    public record Source(SourceKind kind, ResourceReference ref) {
        public Source {
            boolean valid = switch (kind) {
                case FOLDER -> ref != null && ref.type() == ResourceType.FOLDER;
                case CHEST -> ref != null && ref.type() == COORDINATE;
                case WAREHOUSE -> ref != null && ref.type() == ResourceType.WAREHOUSE;
                case REGION -> ref != null && ref.type() == ResourceType.REGION;
                case CATEGORY_ZONE -> ref != null && ref.type() == ResourceType.CATEGORY_ZONE;
            };
            if (!valid) throw new IllegalArgumentException("原材料来源类型与引用不匹配");
        }
    }

    public static CraftRestockConfig from(Map<String, String> params) {
        var targets = ContainerCacheRefresh.readTargets(params);
        if (targets.isEmpty() || targets.stream().anyMatch(ref -> ref.type() != CATEGORY_ZONE && ref.type() != FOLDER)) {
            throw new IllegalArgumentException("请选择至少一个补货目标分类区");
        }
        var sources = readSources(params.get("sources"));
        var area = optional(params, "workAreaRef", REGION);
        var table = optional(params, "craftingTableRef", COORDINATE);
        var cutter = optional(params, "stonecutterRef", COORDINATE);
        boolean hasStations = table != null || cutter != null;
        if (area == null && !hasStations || area != null && hasStations) {
            throw new IllegalArgumentException("请选择工作区范围，或单独指定工作台、切石机");
        }
        var tableStand = optional(params, "craftingStandRef", COORDINATE);
        var cutterStand = optional(params, "stonecutterStandRef", COORDINATE);
        if (tableStand != null && table == null || cutterStand != null && cutter == null) {
            throw new IllegalArgumentException("工位站位需要对应的工作台或切石机");
        }
        int boxes = limit(params, "maxBoxes", 3);
        int total = limit(params, "totalBoxes", 9);
        // Accept old saved tasks, but a legacy interval never schedules an inventory check.
        if (params.containsKey("refreshMinutes")) limit(params, "refreshMinutes", 1);
        boolean refreshOnStart = switch (params.getOrDefault("refreshOnStart", "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("refreshOnStart 必须是 true 或 false");
        };
        boolean continuous = switch (params.getOrDefault("continuous", "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("continuous 必须是 true 或 false");
        };
        return new CraftRestockConfig(targets, sources, area, table, tableStand, cutter, cutterStand,
                optional(params, "boxPlacementAreaRef", REGION), boxes, continuous,
                params.getOrDefault("emptyBoxSourceRef", "").isBlank() ? null
                        : optional(params, "emptyBoxSourceRef", COORDINATE, REGION),
                optional(params, "overflowRef", COORDINATE, REGION, WAREHOUSE), readStages(params.get("boxStages")), total,
                refreshOnStart);
    }

    private static List<Source> readSources(String encoded) {
        var sources = new ArrayList<Source>();
        boolean hadGlobalSource = false;
        if (encoded != null) {
            try {
                for (var value : JsonParser.parseString(encoded).getAsJsonArray()) {
                    var object = value.getAsJsonObject();
                    if (!Set.of("kind", "ref").containsAll(object.keySet()) || !object.has("kind")) {
                        throw new IllegalArgumentException("原材料来源需要 kind 和可选的 ref");
                    }
                    String name = object.getAsJsonPrimitive("kind").getAsString();
                    boolean legacy = "ROBOT_WAREHOUSE".equals(name);
                    String location = object.has("ref") ? object.getAsJsonPrimitive("ref").getAsString().trim() : "";
                    if (legacy && location.isEmpty()) {
                        hadGlobalSource = true;
                        continue;
                    }
                    var ref = ResourceReference.parse(location);
                    sources.add(new Source(legacy ? SourceKind.legacyKind(ref) : SourceKind.valueOf(name), ref));
                }
            } catch (RuntimeException exception) {
                throw new IllegalArgumentException("原材料来源格式或引用类型无效", exception);
            }
        }
        // A saved global-only task must remain readable so the player can repair it.
        if (sources.isEmpty() && !hadGlobalSource) throw new IllegalArgumentException("请选择至少一个原材料来源");
        return List.copyOf(sources);
    }

    public void requireSources() {
        if (sources.isEmpty()) throw new IllegalArgumentException("全局机器人仓库已停用，请重新选择原材料来源");
        if (emptyBoxSource == null) throw new IllegalArgumentException("请在「补货策略与空盒」里选择打包空盒来源");
    }

    private static ResourceReference optional(Map<String, String> params, String key, ResourceType... types) {
        if (!params.containsKey(key)) return null;
        var ref = ResourceReference.parse(params.get(key));
        if (!List.of(types).contains(ref.type())) throw new IllegalArgumentException(key + " 引用类型无效");
        return ref;
    }

    public Stream<ResourceReference> references() {
        return Stream.concat(Stream.concat(targets.stream(), sources.stream().map(Source::ref)),
                Stream.of(workArea, craftingTable, craftingStand, stonecutter, stonecutterStand,
                        boxPlacementArea, emptyBoxSource, overflow)).filter(Objects::nonNull);
    }
}
