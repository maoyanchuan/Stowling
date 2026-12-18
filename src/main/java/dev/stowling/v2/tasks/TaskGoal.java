package dev.stowling.v2.tasks;

/** Saved action identifiers. A goal has no execution context, inventory or action API. */
public enum TaskGoal {
    MOVE_TO_COORDINATE,
    AUTO_EAT,
    DROPPED_ITEM_PICKUP,
    CLASSIFY_ITEMS,
    ORGANIZE_CATEGORY_ZONES,
    REFRESH_CONTAINER_CACHE,
    COLLECT_SCHEMATIC_MATERIALS,
    AUTO_CRAFT_RESTOCK
}
