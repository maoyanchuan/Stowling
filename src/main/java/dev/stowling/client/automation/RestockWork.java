package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.automation.WorkstationType;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;

/** Physical operations settle once, including confirmed partial quantities on failure. */
interface RestockWork {
    record Target(UUID zone, String item, int limit, List<RestockTargets.Candidate> candidates) implements WarehouseHaul.Goods {}
    <T> List<T> route(List<T> visits, java.util.function.Function<T, ContainerTarget> target);
    List<Target> targets();
    default String displayName(String itemId) { return RestockItemNames.fallback(itemId); }
    int stackLimit(String key);
    Set<WorkstationType> stations();
    List<ContainerTarget> sources(List<ContainerTarget> supplies);
    List<ContainerTarget> supplies();
    /** Category-only sources have no spatial range reference. */
    List<ContainerTarget> fixedSources();
    Map<String,Integer> managedItems();
    enum Range { SOURCES, OVERFLOW }
    Optional<WarehouseModule.RangeTransfer> depositRange(Range destination, Map<String,Integer> items);
    boolean needsCheck(ContainerTarget target, String item);
    Optional<RestockStock> reusable(ContainerTarget target);
    default void reportCache(List<ContainerTarget> targets, Set<BlockPosition> reused) {}
    Optional<RestockStock> recorded(ContainerTarget target);
    Function<ContainerTarget, Optional<ContainerStockSnapshot>> observationsFromNow();
    TaskModuleExecutor inspect(List<ContainerTarget> targets, Consumer<Map<BlockPosition, RestockStock>> done);
    CraftingModule crafting();
    RestockPacking.Plan plan(RestockTargets.Gap gap, RestockSources.Ledger stock, CraftingRecipeSnapshot recipes);
    TaskModuleExecutor borrow(ContainerTarget source, String key);
    TaskModuleExecutor borrowBoxes(ContainerTarget source, Map<String,Integer> counts, Consumer<Map<String,Integer>> done);
    TaskModuleExecutor giveBack(ContainerTarget source, String key);
    TaskModuleExecutor supply(List<ContainerTarget> sources, int n, Consumer<Map<String,Integer>> done);
    TaskModuleExecutor place(String key, Consumer<PlacedBox> done);
    default TaskModuleExecutor place(String key, Consumer<PlacedBox> done, Runnable noSite) {
        return place(key, done);
    }
    TaskModuleExecutor placeForMerge(String key, ContainerTarget storage, Consumer<PlacedBox> done, Runnable noSite);
    TaskModuleExecutor unpackNear(String key, ContainerTarget chest, Consumer<PlacedBox> done, Runnable noSite);
    TaskModuleExecutor placeNearChest(String key, ContainerTarget chest, Consumer<PlacedBox> done, Runnable noSite);
    int freeBoxSlots();
    RestockPacking.Space haulSpace();
    int pickupRoom(String key, int limit, int reserveBoxSlots);
    TaskModuleExecutor recover(PlacedBox box, Consumer<RecoveredBox> done);
    TaskModuleExecutor take(ContainerTarget source, String key, int n, IntConsumer done);
    default TaskModuleExecutor deposit(List<ContainerTarget> targets, String key, int n, IntConsumer done) {
        return depositInOrder(route(targets, t -> t), key, n, done);
    }
    TaskModuleExecutor depositInOrder(List<ContainerTarget> targets, String key, int n, IntConsumer done);
    TaskModuleExecutor depositBoxes(ContainerTarget target, Map<String,Integer> counts, Consumer<Map<String,Integer>> done);
    TaskModuleExecutor craft(CraftingRecipeSnapshot book, CraftingPlan plan, Consumer<CraftingExecutionResult> done);
}

