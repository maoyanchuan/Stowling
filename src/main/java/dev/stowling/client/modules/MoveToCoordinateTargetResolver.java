package dev.stowling.client.modules;

import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskStepKind;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;

public final class MoveToCoordinateTargetResolver {
    private MoveToCoordinateTargetResolver() {
    }

    public static boolean isMoveTask(TaskDefinition task) {
        if (task == null || task.steps().size() != 1) {
            return false;
        }
        TaskStep step = task.steps().getFirst();
        return step.kind() == TaskStepKind.ACTION
                && ConfigValidator.MOVE_TO_COORDINATE.equals(step.moduleId())
                && step.steps().isEmpty()
                && step.otherwise().isEmpty();
    }

    public static MoveToCoordinateParameters resolve(AppConfig config, TaskDefinition task,
            Identifier currentDimension) {
        if (currentDimension == null) {
            throw new IllegalStateException("请先进入游戏世界后再执行移动任务");
        }
        if (!isMoveTask(task)) {
            throw new IllegalArgumentException("不是有效的移动到坐标任务");
        }

        TaskStep step = task.steps().getFirst();
        var params = step.parameters();
        if (params.containsKey(ConfigValidator.X)
                || params.containsKey(ConfigValidator.Y)
                || params.containsKey(ConfigValidator.Z)) {
            int x = parseManualCoordinate(params.get(ConfigValidator.X));
            int y = parseManualCoordinate(params.get(ConfigValidator.Y));
            int z = parseManualCoordinate(params.get(ConfigValidator.Z));
            return new MoveToCoordinateParameters(
                    new BlockPos(x, y, z).below(), currentDimension, false,
                    "(" + x + ", " + y + ", " + z + ")");
        }

        ResourceReference reference = parseCoordinateReference(
                params.get(ConfigValidator.TARGET_REF), params.get(ConfigValidator.COORDINATE_ID));
        if (reference.type() != ResourceType.COORDINATE) {
            throw new IllegalArgumentException("移动目标坐标引用无效");
        }
        CoordinatePoint point = config.coordinates().stream()
                .filter(item -> item.id().equals(reference.uuid()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("目标坐标点不存在"));
        if (point.dimension() != null && !point.dimension().isBlank()
                && !point.dimension().equals(currentDimension.toString())) {
            throw new IllegalArgumentException("目标坐标点与当前维度不一致");
        }

        boolean moveToContainer = Boolean.parseBoolean(
                params.get(ConfigValidator.INTERACT_WITH_TARGET));
        BlockPos pointPosition = new BlockPos(point.x(), point.y(), point.z());
        BlockPos target = moveToContainer ? pointPosition : pointPosition.below();
        return new MoveToCoordinateParameters(target, currentDimension, moveToContainer,
                point.name());
    }

    private static int parseManualCoordinate(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("手动坐标必须是三个有效整数");
        }
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("手动坐标必须是三个有效整数", exception);
        }
    }

    private static ResourceReference parseCoordinateReference(String targetRef,
            String coordinateId) {
        String raw = targetRef != null && !targetRef.isBlank() ? targetRef : coordinateId;
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("移动目标坐标引用无效");
        }
        try {
            String value = raw.strip();
            if (value.indexOf(':') < 0) {
                return ResourceReference.of(ResourceType.COORDINATE, UUID.fromString(value));
            }
            return ResourceReference.parse(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("移动目标坐标引用无效", exception);
        }
    }
}
