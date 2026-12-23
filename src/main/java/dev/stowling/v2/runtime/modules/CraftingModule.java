package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipePort;
import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.WorkstationInteractionPort;
import dev.stowling.automation.WorkstationType;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.OptionalLong;
import java.util.function.ToIntFunction;

public final class CraftingModule {
    private final CraftingRecipePort recipes;
    private final CraftingPlanner planner = new CraftingPlanner();
    private final NavigationPort navigation;
    private final PlayerInventoryManager inventory;
    private final WorkstationInteractionPort workstations;
    private final ToIntFunction<String> stackLimit;

    public CraftingModule(CraftingRecipePort recipes, NavigationPort navigation, PlayerInventoryManager inventory,
            WorkstationInteractionPort workstations, ToIntFunction<String> stackLimit) {
        this.recipes = Objects.requireNonNull(recipes);
        this.navigation = Objects.requireNonNull(navigation);
        this.inventory = Objects.requireNonNull(inventory);
        this.workstations = Objects.requireNonNull(workstations);
        this.stackLimit = Objects.requireNonNull(stackLimit);
    }

    static CraftingModule unavailable(NavigationPort navigation, PlayerInventoryManager inventory) {
        return new CraftingModule(() -> { throw new IllegalStateException("配方查询未接入"); },
                navigation, inventory, request -> { throw new IllegalStateException("工作站交互未接入"); },
                key -> { throw new IllegalStateException("物品堆叠上限未接入"); });
    }

    public CraftingRecipeSnapshot snapshot() {
        return recipes.snapshot();
    }

    public CraftingRecipeCheck watch(CraftingRecipeSnapshot book, List<CraftingPlan.Step> steps) {
        return new CraftingRecipeCheck(recipes, book, steps);
    }

    public CraftingPlanningContext prepare(CraftingRecipeSnapshot snapshot, Map<String, Integer> available,
            Set<WorkstationType> stations) {
        return planner.prepare(snapshot, available, stations);
    }

    public CraftingPlan plan(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request) {
        return planner.plan(snapshot, request);
    }

    /**
     * Plan new production without observing or changing the world. Available stock includes
     * the supplied unlocked stacks, listed individually in withdrawal order. Workspace
     * includes their slots. The production limit counts actual output, including excess.
     */
    public CraftingBatchPlan planBatches(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request,
            int workspace, List<CraftingRecipeSnapshot.Amount> carried, int productionLimit) {
        return CraftingBatchPlan.plan(planner, snapshot, request, workspace, carried, productionLimit, stackLimit);
    }

    /** Convert a shared budget of stacks to whole items, rounding down only at the end. */
    public int remainingProduction(String target, long perItemStacks, long totalStacks, Map<String, Long> confirmed) {
        return CraftingBatchPlan.remaining(target, perItemStacks, totalStacks, confirmed, stackLimit);
    }

    public OptionalLong maximum(CraftingRecipeSnapshot snapshot, CraftingPlanRequest request) {
        return planner.maximum(snapshot, request);
    }

    public WorkstationInteractionPort workstations() {
        return workstations;
    }

    /** Start once, then poll or cancel the same handle on the client thread. */
    public CraftingExecution start(CraftingExecutionRequest request) {
        return new CraftingExecution(request, recipes, navigation, inventory, workstations, stackLimit);
    }
}
