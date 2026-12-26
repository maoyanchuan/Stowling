package dev.stowling.client.modules;

import com.stowling.modules.scheduler.PreemptionMode;
import com.stowling.modules.warehouse.WarehouseScope;
import java.util.List;
import java.util.Objects;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

public record AutoEatParameters(
        String foodItemId,
        int foodLevelThreshold,
        boolean stopWhenFull,
        boolean autoRefill,
        int refillCount,
        boolean special,
        PreemptionMode preemptionMode,
        Identifier dimension,
        List<BlockPos> directContainers,
        WarehouseScope refillScope
) {
    public AutoEatParameters {
        if (foodItemId == null || foodItemId.isBlank()) {
            throw new IllegalArgumentException("目标食物不能为空");
        }
        foodItemId = foodItemId.strip();
        if (foodLevelThreshold < 0 || foodLevelThreshold >= 20) {
            throw new IllegalArgumentException("饱食度阈值必须在 0 到 19 之间");
        }
        if (refillCount < 1) {
            throw new IllegalArgumentException("补给数量必须大于 0");
        }
        Objects.requireNonNull(preemptionMode, "preemptionMode");
        directContainers = directContainers == null ? List.of() : List.copyOf(directContainers);
    }
}
