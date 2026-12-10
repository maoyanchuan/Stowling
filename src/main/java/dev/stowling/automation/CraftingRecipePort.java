package dev.stowling.automation;

/** Read the current world's recipes on the client thread, without opening a workstation. */
public interface CraftingRecipePort {
    CraftingRecipeSnapshot snapshot();

    default boolean isCurrent(CraftingRecipeSnapshot previous) {
        return snapshot() == previous;
    }
}
