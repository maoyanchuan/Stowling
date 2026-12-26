package dev.stowling.client.modules;

import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

public record MoveToCoordinateParameters(
        BlockPos target,
        Identifier dimension,
        boolean moveToContainer,
        String targetLabel
) {
    public MoveToCoordinateParameters {
        target = Objects.requireNonNull(target, "target");
        dimension = Objects.requireNonNull(dimension, "dimension");
        if (targetLabel == null || targetLabel.isBlank()) {
            throw new IllegalArgumentException("移动目标名称不能为空");
        }
        targetLabel = targetLabel.strip();
    }
}
