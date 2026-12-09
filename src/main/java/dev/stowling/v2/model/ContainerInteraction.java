package dev.stowling.v2.model;

import dev.stowling.automation.WithdrawalPlacement;
import java.util.Set;

/** One request for one physical container. */
public record ContainerInteraction(Operation operation, ResourceReference target,
        String itemId, int count, WithdrawalPlacement placement) {
    public ContainerInteraction(Operation operation, ResourceReference target, String itemId, int count) {
        this(operation, target, itemId, count, WithdrawalPlacement.CARGO);
    }

    public enum Operation { OPEN, DEPOSIT, WITHDRAW }

    public static ContainerInteraction from(TaskStep step) {
        if (step.kind() != TaskStepKind.ACTION || !step.steps().isEmpty()
                || !step.otherwise().isEmpty()) {
            throw new IllegalArgumentException("容器交互只接受单个动作");
        }
        var parameters = step.parameters();
        String value = parameters.get("operation");
        if (!Set.of("OPEN", "DEPOSIT", "WITHDRAW").contains(value == null ? "" : value)) {
            throw new IllegalArgumentException("请选择打开容器、存入物品或取出物品");
        }
        Operation operation = Operation.valueOf(value);
        boolean open = operation == Operation.OPEN;
        var keys = open ? Set.of("operation", "targetRef")
                : Set.of("operation", "targetRef", "itemId", "count");
        if (!parameters.keySet().equals(keys)) {
            throw new IllegalArgumentException("容器操作参数不完整或包含多余参数");
        }
        var target = ResourceReference.parse(parameters.get("targetRef"));
        if (target.type() != ResourceType.COORDINATE && !(target.type() == ResourceType.OUTPUT
                && Set.of("container", "marker", "storage").contains(target.key()))) {
            throw new IllegalArgumentException("请选择一个容器坐标或前面选中的容器");
        }
        if (open) {
            return new ContainerInteraction(operation, target, "", 0);
        }
        String item = parameters.get("itemId").trim();
        if (!item.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")) {
            throw new IllegalArgumentException("物品 ID 无效");
        }
        int count;
        try {
            count = Integer.parseInt(parameters.get("count").trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("数量必须是正整数");
        }
        if (count <= 0) {
            throw new IllegalArgumentException("数量必须是正整数");
        }
        return new ContainerInteraction(operation, target, item, count);
    }
}
