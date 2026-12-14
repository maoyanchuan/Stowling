package dev.stowling.v2.model;

import dev.stowling.v2.config.ConfigValidator;
import java.util.List;
import java.util.UUID;

public record AutoEatOptions(
        boolean autoRefill,
        UUID coordinateId,
        int refillCount,
        UUID categoryZoneId,
        Boolean special
) {
    public AutoEatOptions(boolean autoRefill, UUID coordinateId, int refillCount, UUID categoryZoneId) {
        this(autoRefill, coordinateId, refillCount, categoryZoneId, true);
    }

    public AutoEatOptions(boolean autoRefill, UUID coordinateId, int refillCount) {
        this(autoRefill, coordinateId, refillCount, null);
    }

    public static final int DEFAULT_REFILL_COUNT = 64;
    public static final int MAX_REFILL_COUNT = 2304;

    public static boolean isRound(List<TaskStep> steps) {
        return steps.size() == 1 && ConfigValidator.AUTO_EAT.equals(steps.getFirst().moduleId());
    }

    public AutoEatOptions {
        if (special == null) special = true;
        if (refillCount < 1 || refillCount > MAX_REFILL_COUNT) {
            throw new IllegalArgumentException("拿取数量必须在 1 到 2304 之间");
        }
        if (coordinateId != null && categoryZoneId != null) {
            throw new IllegalArgumentException("食物箱和分类区只能选择一个");
        }
        if (autoRefill && coordinateId == null && categoryZoneId == null) {
            throw new IllegalArgumentException("请选择食物箱或分类区");
        }
    }
}
