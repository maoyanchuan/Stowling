package dev.stowling.automation;

import dev.stowling.domain.BlockPosition;
import java.util.Map;
import java.util.Objects;

/** One item per occupied cell. Stonecutting uses cell 0 and an exact result count per cut. */
public record WorkstationInteractionRequest(String dimension, BlockPosition position,
        WorkstationType type, Map<Integer, String> inputs, String resultKey, int resultPerCraft, int requestedCrafts,
        Integer displayId, boolean hasReturns) {
    public WorkstationInteractionRequest(String dimension, BlockPosition position, WorkstationType type,
            Map<Integer, String> inputs, String resultKey, int resultPerCraft, int requestedCrafts) {
        this(dimension, position, type, inputs, resultKey, resultPerCraft, requestedCrafts, null, false);
    }

    /** Workbench requests use the recipe's observed yield. Cutting requests must specify resultPerCraft. */
    public WorkstationInteractionRequest(String dimension, BlockPosition position, WorkstationType type,
            Map<Integer, String> inputs, String resultKey, int requestedCrafts) {
        this(dimension, position, type, inputs, resultKey, 0, requestedCrafts);
    }

    public WorkstationInteractionRequest {
        Objects.requireNonNull(position);
        Objects.requireNonNull(type);
        inputs = Map.copyOf(inputs);
        if (dimension.isBlank() || resultKey.isBlank() || requestedCrafts < 1 || inputs.isEmpty()
                || inputs.entrySet().stream().anyMatch(e -> e.getKey() < 0 || e.getKey() > 8
                        || e.getValue().isBlank())) {
            throw new IllegalArgumentException("无效的工作站单批请求");
        }
        if (type == WorkstationType.STONECUTTER && (resultPerCraft < 1 || inputs.size() != 1 || !inputs.containsKey(0))) {
            throw new IllegalArgumentException("切石机需要输入格 0 的一种原料和明确的单次产量");
        }
    }
}
