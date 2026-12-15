package dev.stowling.automation;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Immutable recipes from one world's recipe synchronization. No menu button indices are retained. */
public record CraftingRecipeSnapshot(long generation, List<Recipe> recipes, List<Skipped> skipped, UUID session) {
    /** A source without session tracking must never reuse a previous world's plans. */
    public CraftingRecipeSnapshot(long generation, List<Recipe> recipes, List<Skipped> skipped) {
        this(generation, recipes, skipped, UUID.randomUUID());
    }

    public CraftingRecipeSnapshot {
        java.util.Objects.requireNonNull(session);
        recipes = List.copyOf(recipes);
        skipped = List.copyOf(skipped);
    }

    public enum Layout {
        SHAPED(WorkstationType.CRAFTING_TABLE), SHAPELESS(WorkstationType.CRAFTING_TABLE),
        STONECUTTING(WorkstationType.STONECUTTER);

        private final WorkstationType workstation;

        Layout(WorkstationType workstation) {
            this.workstation = workstation;
        }

        public WorkstationType workstation() {
            return workstation;
        }
    }

    public record Amount(String itemKey, int count) {}

    /** Keys are alternative full input identities. A value is the return for choosing that input once. */
    public record Slot(Map<String, Optional<Amount>> alternatives) {
        public Slot {
            alternatives = Map.copyOf(alternatives);
        }
    }

    /** Occupied cells use workstation numbering (0..8 with row stride 3, or cell 0 for a cut). */
    public record Recipe(Layout layout, int width, int height, Map<Integer, Slot> cells, Amount result, Integer displayId) {
        public Recipe(Layout layout, int width, int height, Map<Integer, Slot> cells, Amount result) {
            this(layout, width, height, cells, result, null);
        }

        public Recipe {
            cells = Map.copyOf(cells);
        }
    }

    public record Skipped(Layout layout, Optional<String> resultKey, String reason) {}

    public enum Status {
        KNOWN("有已知方案"), NO_KNOWN_PLAN("当前无已知方案");

        private final String message;

        Status(String message) {
            this.message = message;
        }

        public String message() {
            return message;
        }
    }

    public record Lookup(List<Recipe> candidates, List<Skipped> skipped) {
        public Lookup {
            candidates = List.copyOf(candidates);
            skipped = List.copyOf(skipped);
        }

        public Status status() {
            return candidates.isEmpty() ? Status.NO_KNOWN_PLAN : Status.KNOWN;
        }
    }

    public Lookup find(String resultKey) {
        return new Lookup(recipes.stream().filter(recipe -> recipe.result().itemKey().equals(resultKey)).toList(),
                skipped.stream().filter(entry -> entry.resultKey().filter(resultKey::equals).isPresent()).toList());
    }
}
