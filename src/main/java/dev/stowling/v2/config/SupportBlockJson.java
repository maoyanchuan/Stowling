package dev.stowling.v2.config;

import com.google.gson.JsonObject;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.SupportBlockAssignment;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public final class SupportBlockJson {
    private SupportBlockJson() {}

    /** Missing means keep the previous selection. Only an explicit empty array clears it. */
    public static List<SupportBlockAssignment> read(JsonObject zone) {
        var value = zone.get("supportBlockAssignments");
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonArray()) throw new V2ValidationException("支撑方块指定位置必须是列表");
        var result = new ArrayList<SupportBlockAssignment>();
        try {
            for (var entry : value.getAsJsonArray()) {
                var object = CategoryOptionsJson.object(entry, Set.of("itemId", "dimension", "position"));
                for (String key : List.of("itemId", "dimension", "position")) {
                    if (!object.has(key) || object.get(key).isJsonNull()) {
                        throw new V2ValidationException("支撑方块指定位置缺少 " + key);
                    }
                }
                CategoryOptionsJson.primitive(object.get("itemId"), "string");
                CategoryOptionsJson.primitive(object.get("dimension"), "string");
                CategoryOptionsJson.position(object.get("position"), false);
                var p = object.getAsJsonObject("position");
                result.add(new SupportBlockAssignment(object.get("itemId").getAsString(),
                        object.get("dimension").getAsString(),
                        new BlockPosition(p.get("x").getAsInt(), p.get("y").getAsInt(), p.get("z").getAsInt())));
            }
            return SupportBlockAssignment.normalize(result);
        } catch (IllegalArgumentException e) {
            throw new V2ValidationException(e.getMessage(), e);
        }
    }
}
