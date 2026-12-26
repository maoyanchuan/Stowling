package dev.stowling.v2.model;

import dev.stowling.v2.config.ConfigValidator;
import java.util.List;
import java.util.UUID;

public record AutoEatOptions(
        boolean autoRefill,
        UUID coordinateId,
        int refillCount,
        UUID categoryZoneId,
        Boolean special,
        String sourceRef,
        Boolean stopWhenFull
) {
    public AutoEatOptions(boolean autoRefill, UUID coordinateId, int refillCount,
            UUID categoryZoneId, Boolean special, String sourceRef) {
        this(autoRefill, coordinateId, refillCount, categoryZoneId, special, sourceRef, true);
    }

    public AutoEatOptions(boolean autoRefill, UUID coordinateId, int refillCount,
            UUID categoryZoneId, Boolean special) {
        this(autoRefill, coordinateId, refillCount, categoryZoneId, special, null, true);
    }

    public AutoEatOptions(boolean autoRefill, UUID coordinateId, int refillCount,
            UUID categoryZoneId) {
        this(autoRefill, coordinateId, refillCount, categoryZoneId, true, null, true);
    }

    public AutoEatOptions(boolean autoRefill, UUID coordinateId, int refillCount) {
        this(autoRefill, coordinateId, refillCount, null, true, null, true);
    }

    public static final int DEFAULT_REFILL_COUNT = 64;
    public static final int MAX_REFILL_COUNT = 2304;

    public static boolean isRound(List<TaskStep> steps) {
        return steps.size() == 1 && ConfigValidator.AUTO_EAT.equals(steps.getFirst().moduleId());
    }

    public AutoEatOptions {
        if (special == null) {
            special = true;
        }
        if (stopWhenFull == null) {
            stopWhenFull = true;
        }
        if (refillCount < 1 || refillCount > MAX_REFILL_COUNT) {
            throw new IllegalArgumentException("拿取数量必须在 1 到 2304 之间");
        }
        if (coordinateId != null && categoryZoneId != null) {
            throw new IllegalArgumentException("食物箱和分类区只能选择一个");
        }
        var legacy = coordinateId != null ? ResourceReference.of(ResourceType.COORDINATE, coordinateId)
                : categoryZoneId != null ? ResourceReference.of(ResourceType.CATEGORY_ZONE, categoryZoneId) : null;
        var source = sourceRef == null ? legacy : ResourceReference.parse(sourceRef);
        if (legacy != null && !legacy.equals(source)) {
            throw new IllegalArgumentException("食物来源与原有食物箱或分类区不一致");
        }
        if (source != null) {
            switch (source.type()) {
                case COORDINATE -> coordinateId = source.uuid();
                case CATEGORY_ZONE -> categoryZoneId = source.uuid();
                case REGION, WAREHOUSE, FOLDER -> { }
                default -> throw new IllegalArgumentException("食物来源必须是坐标点、区域、仓库、分类区或文件夹");
            }
            sourceRef = source.encode();
        } else if (autoRefill) {
            throw new IllegalArgumentException("请选择食物来源");
        }
    }
}
