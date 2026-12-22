package dev.stowling.v2.model;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static dev.stowling.v2.config.ConfigValidator.AUTO_EAT;
import static dev.stowling.v2.model.ResourceType.CATEGORY_ZONE;
import static dev.stowling.v2.model.ResourceType.FOLDER;
import static dev.stowling.v2.model.ResourceType.REGION;
import static dev.stowling.v2.model.ResourceType.WAREHOUSE;

/** Resolve saved folder choices once per run, without changing the saved task. */
public final class TaskAreaSelection {
    public static final Set<ResourceType> AREAS = Set.of(REGION, CATEGORY_ZONE, WAREHOUSE, FOLDER);
    private static final Set<ResourceType> ZONES = Set.of(CATEGORY_ZONE);
    private static final Set<ResourceType> STOCK = Set.of(REGION, CATEGORY_ZONE, WAREHOUSE);
    private final AppConfig directory;
    private final Map<UUID, List<ResourceReference>> members = new HashMap<>();

    public TaskAreaSelection(AppConfig config) {
        directory = config;
        var catalog = config.coordinateCatalog();
        catalog.folders().forEach(folder -> members.put(folder.id(), new ArrayList<>()));
        if (members.isEmpty()) {
            return;
        }
        var order = new LinkedHashSet<>(catalog.order());
        order.addAll(config.coordinateBookmarkIds());
        for (var key : order) {
            var group = members.get(catalog.placements().get(key));
            if (group != null) {
                group.add(ResourceReference.parse(key));
            }
        }
    }

    private List<ResourceReference> expand(List<ResourceReference> selection, Set<ResourceType> allowed) {
        var result = new LinkedHashSet<ResourceReference>();
        for (var ref : selection) {
            if (ref.type() != FOLDER) {
                result.add(ref);
                continue;
            }
            var group = members.get(ref.uuid());
            if (group == null) {
                throw new IllegalArgumentException("所选坐标文件夹不存在，请重新选择");
            }
            group.stream().filter(child -> allowed.contains(child.type())).forEach(result::add);
        }
        return List.copyOf(result);
    }

    public List<ResourceReference> classificationZones(AutoClassifyDefinition definition) {
        return expand(definition.classificationAreas().stream()
                .map(area -> ResourceReference.parse(area.categoryZoneRef())).toList(), ZONES);
    }

    public static List<ResourceReference> references(TaskStep step) {
        return switch (step.moduleId()) {
            case TaskDefinition.ORGANIZE_ZONES -> {
                var refs = new ArrayList<>(ContainerCacheRefresh.readTargets(step.parameters()));
                for (String key : List.of("overflowRef", "emptyBoxRef")) {
                    if (step.parameters().containsKey(key)) refs.add(ResourceReference.parse(step.parameters().get(key)));
                }
                yield List.copyOf(refs);
            }
            case TaskDefinition.AUTO_CRAFT_RESTOCK ->
                    CraftRestockConfig.from(step.parameters()).references().toList();
            case ContainerCacheRefresh.MODULE, AutoClassifyDefinition.CLASSIFICATION_MODULE, AUTO_EAT ->
                    ContainerCacheRefresh.readTargets(step.parameters());
            case MaterialRequirements.MODULE -> MaterialRequirements.sources(step.parameters());
            default -> List.of();
        };
    }

    private static String encode(List<ResourceReference> refs, String description) {
        if (refs.isEmpty()) {
            throw new IllegalArgumentException("所选文件夹中没有可用的" + description);
        }
        var values = new JsonArray();
        refs.forEach(ref -> values.add(ref.encode()));
        return values.toString();
    }

    public TaskStep resolve(TaskStep step) {
        if (TaskDefinition.ORGANIZE_ZONES.equals(step.moduleId())
                && Boolean.parseBoolean(step.parameters().get("allZones"))) {
            var order = new LinkedHashSet<>(directory.coordinateCatalog().order());
            directory.categoryZones().forEach(zone -> order.add("category-zone:" + zone.id()));
            var allZones = order.stream().filter(key -> key.startsWith("category-zone:"))
                    .map(ResourceReference::parse).toList();
            if (allZones.isEmpty()) throw new IllegalArgumentException("目前没有可整理的分类区");
            var resolved = new LinkedHashMap<>(step.parameters());
            resolved.remove("allZones");
            resolved.put(ContainerCacheRefresh.TARGET_REFS, encode(allZones, "分类区"));
            return TaskStep.action(step.id(), step.moduleId(), resolved);
        }
        var restock = TaskDefinition.AUTO_CRAFT_RESTOCK.equals(step.moduleId())
                ? CraftRestockConfig.from(step.parameters()) : null;
        if (restock != null) restock.requireSources();
        var refs = restock == null ? references(step).stream() : restock.references();
        if (refs.noneMatch(ref -> ref.type() == FOLDER)) {
            return step;
        }
        var params = new LinkedHashMap<>(step.parameters());
        if (AUTO_EAT.equals(step.moduleId())) {
            var sources = expand(references(step), STOCK);
            params.remove(ContainerCacheRefresh.TARGET_REF);
            params.put(ContainerCacheRefresh.TARGET_REFS, encode(sources, "食物来源（区域、仓库或分类区）"));
        } else if (MaterialRequirements.MODULE.equals(step.moduleId())) {
            var sources = expand(MaterialRequirements.sources(params), MaterialRequirements.MATERIAL_SOURCES);
            params.remove(MaterialRequirements.SOURCE_ZONE_REF);
            params.put(MaterialRequirements.SOURCE_ZONE_REFS, encode(sources, "取货区域或分类区"));
        } else {
            boolean refresh = ContainerCacheRefresh.MODULE.equals(step.moduleId());
            var targets = expand(ContainerCacheRefresh.readTargets(params), refresh ? AREAS : ZONES);
            params.remove(ContainerCacheRefresh.TARGET_REF);
            params.put(ContainerCacheRefresh.TARGET_REFS, encode(targets, refresh ? "区域、仓库或分类区" : "目标分类区"));
            if (restock != null) {
                params.put("sources", stockSources(restock.sources()));
            }
        }
        return TaskStep.action(step.id(), step.moduleId(), params);
    }

    private String stockSources(List<CraftRestockConfig.Source> choices) {
        var sources = new JsonArray();
        var seen = new HashSet<ResourceReference>();
        for (var choice : choices) {
            for (var ref : expand(List.of(choice.ref()), STOCK)) {
                if (!seen.add(ref)) {
                    continue;
                }
                var entry = new JsonObject();
                var kind = choice.kind() == CraftRestockConfig.SourceKind.FOLDER
                        ? ref.type().name() : choice.kind().name();
                entry.addProperty("kind", kind);
                entry.addProperty("ref", ref.encode());
                sources.add(entry);
            }
        }
        if (sources.isEmpty()) {
            throw new IllegalArgumentException("所选文件夹中没有可用的原材料来源");
        }
        return sources.toString();
    }
}
