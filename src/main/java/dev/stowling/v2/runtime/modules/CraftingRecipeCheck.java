package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipePort;
import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot.Recipe;
import dev.stowling.v2.runtime.modules.CraftingPlan.Step;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Validates a fixed plan without changing its quantities or replaying any work. */
public final class CraftingRecipeCheck {
    private final CraftingRecipePort source;
    private final CraftingRecipeSnapshot original;
    private final List<Step> steps;
    private CraftingRecipeSnapshot verified;

    CraftingRecipeCheck(CraftingRecipePort source, CraftingRecipeSnapshot original, List<Step> steps) {
        this.source = source;
        this.original = original;
        this.steps = List.copyOf(steps);
        verified = original;
    }

    public boolean canContinue() {
        var latest = source.snapshot();
        if (latest == verified) return true;
        if (!original.session().equals(latest.session())) return false;
        var available = new HashSet<>(latest.recipes());
        // Before a route is selected any original candidate may still be used.
        if (steps.isEmpty()) {
            if (!available.containsAll(original.recipes())) return false;
        } else {
            for (var step : steps) {
                if (original.recipes().stream().noneMatch(recipe ->
                        matches(recipe, step) && available.contains(recipe))) return false;
            }
        }
        verified = latest;
        return true;
    }

    public CraftingRecipeSnapshot verifiedSnapshot() {
        return verified;
    }

    private static boolean matches(Recipe recipe, Step step) {
        if (recipe.layout().workstation() != step.workstation()
                || !Objects.equals(recipe.displayId(), step.displayId())
                || !recipe.result().equals(step.resultPerCraft())
                || !recipe.cells().keySet().equals(step.inputs().keySet())) return false;
        for (var cell : step.inputs().entrySet()) {
            if (!recipe.cells().get(cell.getKey()).alternatives().containsKey(cell.getValue())) return false;
        }
        return CraftingPlanner.returns(recipe, step.inputs(), step.crafts()).equals(step.returned());
    }
}
