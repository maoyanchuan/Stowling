package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipeSnapshot.Amount;
import dev.stowling.automation.WorkstationType;
import java.util.List;
import java.util.Map;

/** On shortage, produced is the maximum attainable and steps make exactly that many.
 * Base materials are drawn from opening stock. Leftovers are unused new items, including excess
 * target and unused returns. Returned counts all returns, even those reused by later steps. */
public record CraftingPlan(long generation, String targetKey, int requested, long produced, List<Step> steps,
        Map<String, Long> baseMaterials, Map<String, Long> leftovers, Map<String, Long> returned,
        List<Obstacle> obstacles) {
    public CraftingPlan {
        steps = List.copyOf(steps);
        baseMaterials = Map.copyOf(baseMaterials);
        leftovers = Map.copyOf(leftovers);
        returned = Map.copyOf(returned);
        obstacles = List.copyOf(obstacles);
    }

    public boolean complete() {
        return produced >= requested;
    }

    public long excess() {
        return Math.max(0, produced - requested);
    }

    public record Step(WorkstationType workstation, Map<Integer, String> inputs, Amount resultPerCraft,
            int crafts, Map<String, Long> returned, Integer displayId) {
        public Step(WorkstationType workstation, Map<Integer, String> inputs, Amount resultPerCraft,
                int crafts, Map<String, Long> returned) {
            this(workstation, inputs, resultPerCraft, crafts, returned, null);
        }

        public Step {
            inputs = Map.copyOf(inputs);
            returned = Map.copyOf(returned);
        }

        public long produced() {
            return (long) crafts * resultPerCraft.count();
        }
    }

    public record Obstacle(String itemKey, String reason) {}
}
