package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.WorkstationType;
import java.util.Map;
import java.util.Set;

/** targetCount is new production. The root recipe counts as the first level of maxDepth. */
public record CraftingPlanRequest(String targetKey, int targetCount, Map<String, Integer> available,
        Set<WorkstationType> workstations, int maxDepth) {
    static final int DEFAULT_MAX_DEPTH = 16;

    public CraftingPlanRequest(String targetKey, int targetCount, Map<String, Integer> available,
            Set<WorkstationType> workstations) {
        this(targetKey, targetCount, available, workstations, DEFAULT_MAX_DEPTH);
    }

    public CraftingPlanRequest {
        available = Map.copyOf(available);
        workstations = Set.copyOf(workstations);
        if (targetKey.isBlank() || targetCount < 1 || maxDepth < 1
                || available.values().stream().anyMatch(count -> count < 0)) {
            throw new IllegalArgumentException("目标、数量、可用库存或展开深度无效");
        }
    }
}
