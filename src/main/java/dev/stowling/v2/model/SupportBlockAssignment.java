package dev.stowling.v2.model;

import dev.stowling.domain.BlockPosition;
import java.util.LinkedHashMap;
import java.util.List;

/** An absolute cell in one dimension, never a template offset or a display label. */
public record SupportBlockAssignment(String itemId, String dimension, BlockPosition position) {
    public SupportBlockAssignment {
        if (position == null || itemId == null || dimension == null
                || !itemId.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
            throw new IllegalArgumentException("请提供支撑方块种类、维度和完整坐标");
        }
    }

    public static List<SupportBlockAssignment> normalize(List<SupportBlockAssignment> values) {
        if (values == null) return List.of();
        var selections = new LinkedHashMap<String, SupportBlockAssignment>();
        for (var value : values) {
            if (value == null) throw new IllegalArgumentException("支撑方块指定位置不能为空");
            var previous = selections.putIfAbsent(value.itemId(), value);
            if (previous != null && !previous.equals(value)) {
                throw new IllegalArgumentException("同一种支撑方块只能指定一个位置：" + value.itemId());
            }
        }
        return List.copyOf(selections.values());
    }
}
