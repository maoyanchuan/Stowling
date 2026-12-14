package dev.stowling.v2.api;

import com.google.gson.JsonObject;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.MaterialRequirements;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.stowling.v2.api.V2ControlServer.invalid;
import static dev.stowling.v2.api.V2ControlServer.jsonObject;
import static dev.stowling.v2.api.V2ControlServer.requireFieldsAny;
import static dev.stowling.v2.api.V2ControlServer.string;

record WebPermissions(Map<String, String> pages, Map<String, String> tasks) {
    enum Module {
        DASHBOARD("pages", "dashboard", "状态概览", null, "none", "view"),
        STORAGE("pages", "storage", "库存管理", null, "none", "view"),
        BACKPACK("pages", "backpack", "背包管理", null, "none", "view", "edit"),
        COORDINATES("pages", "coordinates", "坐标管理", null, "none", "view", "edit"),
        MOVE("tasks", "move", "移动到坐标", ConfigValidator.MOVE_TO_COORDINATE),
        AUTO_CLASSIFY("tasks", "auto_classify", "掉落物拾取与自动分类", null),
        AUTO_EAT("tasks", "auto_eat", "自动进食", null),
        MATERIAL("tasks", "material_collection", "自动收集材料", MaterialRequirements.MODULE),
        ORGANIZE("tasks", "organize_zones", "整理分类区", dev.stowling.v2.model.TaskDefinition.ORGANIZE_ZONES),
        REFRESH("tasks", "refresh_cache", "刷新缓存", ContainerCacheRefresh.MODULE),
        RESTOCK("tasks", "auto_craft_restock", "自动合成补货", dev.stowling.v2.model.TaskDefinition.AUTO_CRAFT_RESTOCK);

        final String group;
        final String id;
        final String label;
        final String action;
        final List<String> levels;

        Module(String group, String id, String label, String action, String... levels) {
            this.group = group;
            this.id = id;
            this.label = label;
            this.action = action;
            this.levels = levels.length == 0 ? List.of("none", "view", "run", "edit") : List.of(levels);
        }

        static Module resolveTaskModule(String action) {
            return Arrays.stream(values()).filter(module -> action.equals(module.action)).findFirst().orElse(null);
        }
    }

    static Map<String, ?> schema() {
        return Map.of("pages", schema("pages"), "tasks", schema("tasks"));
    }

    private static List<?> schema(String group) {
        return Arrays.stream(Module.values()).filter(m -> m.group.equals(group))
                .map(m -> Map.of("id", m.id, "label", m.label, "levels", m.levels)).toList();
    }

    static WebPermissions parse(JsonObject json) {
        requireFieldsAny(json, Set.of("pages", "tasks"), Set.of());
        return new WebPermissions(levels(json, "pages"), levels(json, "tasks"));
    }

    private static Map<String, String> levels(JsonObject json, String group) {
        var input = json.has(group) ? jsonObject(json.get(group), group) : new JsonObject();
        var result = new LinkedHashMap<String, String>();
        for (var module : Module.values()) {
            if (!module.group.equals(group)) continue;
            String level = input.has(module.id) ? string(input, module.id) : "none";
            if (!module.levels.contains(level)) throw invalid("无效权限等级 " + module.id);
            result.put(module.id, level);
        }
        requireFieldsAny(input, result.keySet(), Set.of());
        return Map.copyOf(result);
    }

    boolean allows(Module module, String level) {
        if (module == null) return false;
        var grants = module.group.equals("pages") ? pages : tasks;
        int required = module.levels.indexOf(level);
        return required >= 0 && module.levels.indexOf(grants.getOrDefault(module.id, "none")) >= required;
    }

    boolean hasTasks() {
        return tasks.values().stream().anyMatch(level -> !level.equals("none"));
    }
}
